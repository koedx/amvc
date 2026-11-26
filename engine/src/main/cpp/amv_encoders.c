// See amv_encoders.h. The settings mirror what the ffmpeg command line sets for
//   ffmpeg ... -c:v amv -pix_fmt yuvj420p -c:a adpcm_ima_amv -ar 22050 -ac 1 -block_size N
// CI checks that both produce byte-identical packets (engine/ffmpeg/check-encoders.sh).
#include "amv_encoders.h"

#include <errno.h>
#include <stdio.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/dict.h>
#include <libavutil/error.h>
#include <libavutil/imgutils.h>
#include <libavutil/mem.h>

struct AmvVideoEncoder {
    AVCodecContext *ctx;
    AVFrame *frame;   // not reference counted: libavcodec copies it on every send
    uint8_t *pixels;  // owns frame->data
    AVPacket *pkt;
    int64_t next_pts;
};

struct AmvAudioEncoder {
    AVCodecContext *ctx;
    AVFrame *frame;   // points at the caller's samples; libavcodec copies them
    AVPacket *pkt;
    int64_t next_pts;
    int finished;     // a short (last) block was sent
};

void amv_error_string(int err, char *buf, size_t size) {
    if (err == AVERROR(ENOSPC)) {
        snprintf(buf, size, "output buffer too small");
    } else if (av_strerror(err, buf, size) < 0) {
        snprintf(buf, size, "error %d", err);
    }
}

// Sends one frame and receives its packet; both encoders emit one packet per frame.
static int encode_one(AVCodecContext *ctx, AVFrame *frame, AVPacket *pkt, uint8_t *dst, int capacity) {
    int ret = avcodec_send_frame(ctx, frame);
    if (ret < 0) return ret;
    ret = avcodec_receive_packet(ctx, pkt);
    if (ret < 0) return ret;
    if (pkt->size > capacity) {
        av_packet_unref(pkt);
        return AVERROR(ENOSPC);
    }
    int size = pkt->size;
    memcpy(dst, pkt->data, size);
    av_packet_unref(pkt);
    return size;
}

// ---- Video -------------------------------------------------------------------------

int amv_video_open(AmvVideoEncoder **out, int width, int height, int fps) {
    *out = NULL;
    if (width <= 0 || height <= 0 || (width & 15) || (height & 15) || fps < 1 || fps > 63)
        return AVERROR(EINVAL);
    const AVCodec *codec = avcodec_find_encoder(AV_CODEC_ID_AMV);
    if (!codec) return AVERROR_ENCODER_NOT_FOUND;

    AmvVideoEncoder *e = av_mallocz(sizeof *e);
    if (!e) return AVERROR(ENOMEM);
    int ret = AVERROR(ENOMEM);
    e->ctx = avcodec_alloc_context3(codec);
    e->frame = av_frame_alloc();
    e->pkt = av_packet_alloc();
    if (!e->ctx || !e->frame || !e->pkt) goto fail;

    e->ctx->width = width;
    e->ctx->height = height;
    e->ctx->pix_fmt = AV_PIX_FMT_YUVJ420P;
    e->ctx->color_range = AVCOL_RANGE_JPEG;
    e->ctx->time_base = (AVRational){1, fps};
    e->ctx->framerate = (AVRational){fps, 1};
    e->ctx->sample_aspect_ratio = (AVRational){1, 1};
    if ((ret = avcodec_open2(e->ctx, codec, NULL)) < 0) goto fail;

    e->frame->format = AV_PIX_FMT_YUVJ420P;
    e->frame->width = width;
    e->frame->height = height;
    e->frame->color_range = AVCOL_RANGE_JPEG;
    ret = av_image_alloc(e->frame->data, e->frame->linesize, width, height, AV_PIX_FMT_YUVJ420P, 32);
    if (ret < 0) goto fail;
    e->pixels = e->frame->data[0];
    *out = e;
    return 0;

fail:
    amv_video_close(&e);
    return ret;
}

uint8_t *amv_video_plane(AmvVideoEncoder *enc, int plane, int *stride) {
    if (plane < 0 || plane > 2) return NULL;
    if (stride) *stride = enc->frame->linesize[plane];
    return enc->frame->data[plane];
}

int amv_video_max_packet(const AmvVideoEncoder *enc) {
    // A JPEG frame is far smaller than the raw picture; this bound is never reached.
    return enc->ctx->width * enc->ctx->height * 3 + 1024;
}

int amv_video_encode(AmvVideoEncoder *enc, uint8_t *dst, int capacity) {
    enc->frame->pts = enc->next_pts++;
    return encode_one(enc->ctx, enc->frame, enc->pkt, dst, capacity);
}

void amv_video_close(AmvVideoEncoder **enc) {
    AmvVideoEncoder *e = *enc;
    if (!e) return;
    avcodec_free_context(&e->ctx);
    av_frame_free(&e->frame);
    av_packet_free(&e->pkt);
    av_freep(&e->pixels);
    av_freep(enc);
}

// ---- Audio -------------------------------------------------------------------------

int amv_audio_open(AmvAudioEncoder **out, int samples_per_block) {
    *out = NULL;
    if (samples_per_block <= 0 || AMV_AUDIO_RATE % samples_per_block) return AVERROR(EINVAL);
    const AVCodec *codec = avcodec_find_encoder(AV_CODEC_ID_ADPCM_IMA_AMV);
    if (!codec) return AVERROR_ENCODER_NOT_FOUND;

    AmvAudioEncoder *e = av_mallocz(sizeof *e);
    if (!e) return AVERROR(ENOMEM);
    int ret = AVERROR(ENOMEM);
    e->ctx = avcodec_alloc_context3(codec);
    e->frame = av_frame_alloc();
    e->pkt = av_packet_alloc();
    if (!e->ctx || !e->frame || !e->pkt) goto fail;

    e->ctx->sample_fmt = AV_SAMPLE_FMT_S16;
    e->ctx->sample_rate = AMV_AUDIO_RATE;
    e->ctx->time_base = (AVRational){1, AMV_AUDIO_RATE};
    av_channel_layout_default(&e->ctx->ch_layout, 1);
    AVDictionary *opts = NULL;
    av_dict_set_int(&opts, "block_size", samples_per_block, 0);
    ret = avcodec_open2(e->ctx, codec, &opts);
    av_dict_free(&opts);
    if (ret < 0) goto fail;
    if (e->ctx->frame_size != samples_per_block) { ret = AVERROR_BUG; goto fail; }

    e->frame->format = AV_SAMPLE_FMT_S16;
    e->frame->sample_rate = AMV_AUDIO_RATE;
    if ((ret = av_channel_layout_copy(&e->frame->ch_layout, &e->ctx->ch_layout)) < 0) goto fail;
    *out = e;
    return 0;

fail:
    amv_audio_close(&e);
    return ret;
}

int amv_audio_block_bytes(const AmvAudioEncoder *enc) {
    return enc->ctx->block_align; // 8-byte header + ceil(samples / 2)
}

int amv_audio_encode(AmvAudioEncoder *enc, const int16_t *pcm, int count, uint8_t *dst, int capacity) {
    if (enc->finished || count <= 0 || count > enc->ctx->frame_size) return AVERROR(EINVAL);
    AVFrame *f = enc->frame;
    f->nb_samples = count;
    f->data[0] = f->extended_data[0] = (uint8_t *)pcm;
    f->linesize[0] = count * (int)sizeof(int16_t);
    f->pts = enc->next_pts;
    enc->next_pts += count;
    if (count < enc->ctx->frame_size) enc->finished = 1;
    int ret = encode_one(enc->ctx, f, enc->pkt, dst, capacity);
    f->data[0] = f->extended_data[0] = NULL;
    return ret;
}

void amv_audio_close(AmvAudioEncoder **enc) {
    AmvAudioEncoder *e = *enc;
    if (!e) return;
    avcodec_free_context(&e->ctx);
    av_frame_free(&e->frame);
    av_packet_free(&e->pkt);
    av_freep(enc);
}
