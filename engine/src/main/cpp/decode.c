// Decode front ends; see decode.h.
#include "decode.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavcodec/bsf.h>
#include <libavformat/avformat.h>
#include <libavutil/bprint.h>
#include <libavutil/channel_layout.h>
#include <libavutil/cpu.h>
#include <libavutil/display.h>
#include <libavutil/dovi_meta.h>
#include <libavutil/downmix_info.h>
#include <libavutil/intreadwrite.h>
#include <libavutil/mastering_display_metadata.h>
#include <libavutil/pixdesc.h>
#include <libavutil/samplefmt.h>
#include <libswresample/swresample.h>

// Demux errors in a row after which a reader gives up and treats the source as ended.
#define MAX_DEMUX_ERRORS 64

void amv_free(void *p) { av_free(p); }

// ---- Shared -------------------------------------------------------------------------------

static int open_input(AVFormatContext **out, int fd, const char *path) {
    AVFormatContext *fmt = NULL;
    AVDictionary *opts = NULL;
    const char *url = path;
    if (fd >= 0) {
        // The fd protocol duplicates the descriptor; the caller may close its own copy.
        av_dict_set_int(&opts, "fd", fd, 0);
        url = "fd:";
    }
    if (!url) return AVERROR(EINVAL);
    int ret = avformat_open_input(&fmt, url, NULL, &opts);
    av_dict_free(&opts);
    if (ret < 0) return ret;
    ret = avformat_find_stream_info(fmt, NULL);
    if (ret < 0) {
        avformat_close_input(&fmt);
        return ret;
    }
    *out = fmt;
    return 0;
}

// Index of the requested stream of `type`, or the first one when want < 0.
static int pick_stream(AVFormatContext *fmt, int want, enum AVMediaType type) {
    if (want >= 0) {
        if (want >= (int)fmt->nb_streams || fmt->streams[want]->codecpar->codec_type != type) return AVERROR_STREAM_NOT_FOUND;
        return want;
    }
    for (unsigned i = 0; i < fmt->nb_streams; i++) {
        AVStream *st = fmt->streams[i];
        if (st->codecpar->codec_type == type && !(st->disposition & AV_DISPOSITION_ATTACHED_PIC)) return (int)i;
    }
    return AVERROR_STREAM_NOT_FOUND;
}

static void discard_others(AVFormatContext *fmt, int keep) {
    for (unsigned i = 0; i < fmt->nb_streams; i++)
        fmt->streams[i]->discard = (int)i == keep ? AVDISCARD_DEFAULT : AVDISCARD_ALL;
}

// Reads the next packet of `stream`. Demux errors are counted; after MAX_DEMUX_ERRORS in a
// row the source is treated as ended. Returns 0 or AVERROR_EOF.
static int read_stream_packet(AVFormatContext *fmt, int stream, AVPacket *pkt, int64_t *errors) {
    int run = 0;
    for (;;) {
        int ret = av_read_frame(fmt, pkt);
        if (ret == AVERROR_EOF) return AVERROR_EOF;
        if (ret == AVERROR(EAGAIN)) continue;
        if (ret < 0) {
            (*errors)++;
            if (++run >= MAX_DEMUX_ERRORS || avio_feof(fmt->pb)) return AVERROR_EOF;
            continue;
        }
        run = 0;
        if (pkt->stream_index == stream) return 0;
        av_packet_unref(pkt);
    }
}

static int64_t to_us(int64_t ts, AVRational tb) {
    return ts == AV_NOPTS_VALUE ? AV_NOPTS_VALUE : av_rescale_q(ts, tb, AV_TIME_BASE_Q);
}

// Downscale layout of a pixel format: fills bits, sample_bytes, shift, chroma, subsampling.
// Returns -1 for RGB, palette, packed, big-endian or other layouts the downscale cannot read.
static int pix_layout(enum AVPixelFormat pf, AmvFrameInfo *f) {
    const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(pf);
    f->subsampling = -1;
    if (!d) return -1;
    if (d->flags & (AV_PIX_FMT_FLAG_RGB | AV_PIX_FMT_FLAG_PAL | AV_PIX_FMT_FLAG_HWACCEL | AV_PIX_FMT_FLAG_BITSTREAM |
                    AV_PIX_FMT_FLAG_BAYER | AV_PIX_FMT_FLAG_FLOAT | AV_PIX_FMT_FLAG_BE | AV_PIX_FMT_FLAG_XYZ))
        return -1;
    const AVComponentDescriptor *y = &d->comp[0];
    int bytes = y->depth > 8 ? 2 : 1;
    if (y->depth < 8 || y->depth > 12 || y->step != bytes || y->offset != 0) return -1;
    f->bits = y->depth;
    f->sample_bytes = bytes;
    f->shift = y->shift;
    f->chroma = AMV_CHROMA_PLANAR;
    if (d->nb_components <= 2) {          // grey, or grey with alpha in its own plane
        if (d->nb_components == 2 && d->comp[1].plane == 0) return -1;
        f->subsampling = AMV_SUB_GRAY;
        return 0;
    }
    const AVComponentDescriptor *u = &d->comp[1], *v = &d->comp[2];
    if (u->plane == 0 || v->plane == 0 || u->depth != y->depth || u->shift != y->shift) return -1;   // packed
    int w = d->log2_chroma_w, h = d->log2_chroma_h;
    if (w == 1 && h == 1) f->subsampling = AMV_SUB_420;
    else if (w == 1 && h == 0) f->subsampling = AMV_SUB_422;
    else if (w == 0 && h == 0) f->subsampling = AMV_SUB_444;
    else if (w == 2 && h == 0) f->subsampling = AMV_SUB_411;
    else if (w == 0 && h == 1) f->subsampling = AMV_SUB_440;
    else return -1;                       // 4:1:0 and others
    if (u->plane == v->plane) {           // semi-planar: 4:2:0 only (NV12, NV21, P010)
        if (f->subsampling != AMV_SUB_420 || u->step != 2 * bytes) { f->subsampling = -1; return -1; }
        f->chroma = u->offset < v->offset ? AMV_CHROMA_NV12 : AMV_CHROMA_NV21;
    } else if (u->step != bytes || v->step != bytes) {
        f->subsampling = -1;
        return -1;
    }
    return 0;
}

static int matrix_of(enum AVColorSpace cs) {
    switch (cs) {
        case AVCOL_SPC_BT709: return AMV_MATRIX_BT709;
        case AVCOL_SPC_BT2020_NCL: case AVCOL_SPC_BT2020_CL: return AMV_MATRIX_BT2020;
        case AVCOL_SPC_BT470BG: case AVCOL_SPC_SMPTE170M: case AVCOL_SPC_SMPTE240M: case AVCOL_SPC_FCC:
            return AMV_MATRIX_BT601;
        default: return -1;
    }
}

static int transfer_of(enum AVColorTransferCharacteristic trc) {
    return trc == AVCOL_TRC_SMPTE2084 ? AMV_TRANSFER_PQ : trc == AVCOL_TRC_ARIB_STD_B67 ? AMV_TRANSFER_HLG : AMV_TRANSFER_SDR;
}

// ---- Probe ----------------------------------------------------------------------------------

// Appends key=value; newlines in values become spaces.
static void kv(AVBPrint *b, int stream, const char *key, const char *fmtstr, ...) {
    char value[1024];
    va_list ap;
    va_start(ap, fmtstr);
    vsnprintf(value, sizeof value, fmtstr, ap);
    va_end(ap);
    for (char *p = value; *p; p++)
        if (*p == '\n' || *p == '\r') *p = ' ';
    if (stream >= 0) av_bprintf(b, "s%d.%s=%s\n", stream, key, value);
    else av_bprintf(b, "%s=%s\n", key, value);
}

static const char *field_order_name(enum AVFieldOrder f) {
    switch (f) {
        case AV_FIELD_PROGRESSIVE: return "progressive";
        case AV_FIELD_TT: return "tt";
        case AV_FIELD_BB: return "bb";
        case AV_FIELD_TB: return "tb";
        case AV_FIELD_BT: return "bt";
        default: return "unknown";
    }
}

static const char *chroma_name_of(enum AVPixelFormat pf) {
    const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(pf);
    if (!d) return "unknown";
    if (d->flags & AV_PIX_FMT_FLAG_PAL) return "pal";
    if (d->flags & AV_PIX_FMT_FLAG_RGB) return "rgb";
    AmvFrameInfo f;
    if (pix_layout(pf, &f) < 0) return "other";
    static const char *names[] = {"420", "422", "444", "411", "440", "gray"};
    return names[f.subsampling];
}

static const char *const_or(const char *s, const char *fallback) { return s ? s : fallback; }

static void probe_stream(AVBPrint *b, AVFormatContext *fmt, int i) {
    AVStream *st = fmt->streams[i];
    AVCodecParameters *par = st->codecpar;
    const char *type = av_get_media_type_string(par->codec_type);
    kv(b, i, "type", "%s", const_or(type, "unknown"));
    kv(b, i, "codec", "%s", avcodec_get_name(par->codec_id));
    if (par->profile != AV_PROFILE_UNKNOWN) {
        kv(b, i, "profile", "%s", const_or(avcodec_profile_name(par->codec_id, par->profile), "unknown"));
        kv(b, i, "profile_id", "%d", par->profile);
    }
    if (par->level != AV_LEVEL_UNKNOWN) kv(b, i, "level", "%d", par->level);
    if (par->bit_rate > 0) kv(b, i, "bitrate", "%" PRId64, par->bit_rate);
    if (st->duration != AV_NOPTS_VALUE) kv(b, i, "duration_us", "%" PRId64, to_us(st->duration, st->time_base));
    if (st->start_time != AV_NOPTS_VALUE) kv(b, i, "start_us", "%" PRId64, to_us(st->start_time, st->time_base));
    if (st->nb_frames > 0) kv(b, i, "frames", "%" PRId64, st->nb_frames);

    if (par->codec_type == AVMEDIA_TYPE_VIDEO) {
        kv(b, i, "width", "%d", par->width);
        kv(b, i, "height", "%d", par->height);
        AVRational sar = par->sample_aspect_ratio;
        if (st->sample_aspect_ratio.num > 0) sar = st->sample_aspect_ratio;
        if (sar.num > 0 && sar.den > 0) kv(b, i, "sar", "%d:%d", sar.num, sar.den);
        enum AVPixelFormat pf = par->format;
        if (pf != AV_PIX_FMT_NONE) {
            const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(pf);
            kv(b, i, "pix_fmt", "%s", const_or(av_get_pix_fmt_name(pf), "unknown"));
            if (d) kv(b, i, "bits", "%d", d->comp[0].depth);
            kv(b, i, "chroma", "%s", chroma_name_of(pf));
        } else if (par->bits_per_raw_sample > 0) {
            kv(b, i, "bits", "%d", par->bits_per_raw_sample);
        }
        kv(b, i, "field_order", "%s", field_order_name(par->field_order));
        if (st->avg_frame_rate.num > 0 && st->avg_frame_rate.den > 0)
            kv(b, i, "fps", "%d/%d", st->avg_frame_rate.num, st->avg_frame_rate.den);
        if (st->r_frame_rate.num > 0 && st->r_frame_rate.den > 0)
            kv(b, i, "r_fps", "%d/%d", st->r_frame_rate.num, st->r_frame_rate.den);
        kv(b, i, "color_range", "%s", par->color_range == AVCOL_RANGE_JPEG ? "pc" : par->color_range == AVCOL_RANGE_MPEG ? "tv" : "unknown");
        kv(b, i, "color_space", "%s", const_or(av_color_space_name(par->color_space), "unknown"));
        kv(b, i, "color_primaries", "%s", const_or(av_color_primaries_name(par->color_primaries), "unknown"));
        kv(b, i, "color_trc", "%s", const_or(av_color_transfer_name(par->color_trc), "unknown"));

        const AVPacketSideData *sd;
        sd = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data, AV_PKT_DATA_DISPLAYMATRIX);
        if (sd && sd->size >= 9 * sizeof(int32_t)) {
            double ccw = av_display_rotation_get((const int32_t *)sd->data);
            if (!isnan(ccw)) {
                int cw = ((int)lround(-ccw / 90.0) % 4 + 4) % 4 * 90;
                kv(b, i, "rotation", "%d", cw);
            }
        }
        double peak = 0;
        sd = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data, AV_PKT_DATA_CONTENT_LIGHT_LEVEL);
        if (sd && sd->size >= sizeof(AVContentLightMetadata)) peak = ((const AVContentLightMetadata *)sd->data)->MaxCLL;
        if (peak <= 0) {
            sd = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data, AV_PKT_DATA_MASTERING_DISPLAY_METADATA);
            if (sd && sd->size >= sizeof(AVMasteringDisplayMetadata)) {
                const AVMasteringDisplayMetadata *m = (const AVMasteringDisplayMetadata *)sd->data;
                if (m->has_luminance) peak = av_q2d(m->max_luminance);
            }
        }
        if (peak > 0) kv(b, i, "hdr_peak", "%.0f", peak);
        sd = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data, AV_PKT_DATA_DOVI_CONF);
        if (sd && sd->size >= sizeof(AVDOVIDecoderConfigurationRecord)) {
            const AVDOVIDecoderConfigurationRecord *dv = (const AVDOVIDecoderConfigurationRecord *)sd->data;
            kv(b, i, "dovi_profile", "%d", dv->dv_profile);
            kv(b, i, "dovi_compat", "%d", dv->dv_bl_signal_compatibility_id);
        }
        if (par->extradata_size > 0) kv(b, i, "extradata", "%d", par->extradata_size);
    } else if (par->codec_type == AVMEDIA_TYPE_AUDIO) {
        char layout[128] = "unknown";
        av_channel_layout_describe(&par->ch_layout, layout, sizeof layout);
        kv(b, i, "channels", "%d", par->ch_layout.nb_channels);
        kv(b, i, "layout", "%s", layout);
        kv(b, i, "sample_rate", "%d", par->sample_rate);
        if (par->format >= 0) kv(b, i, "sample_fmt", "%s", const_or(av_get_sample_fmt_name(par->format), "unknown"));
    }

    static const struct { int flag; const char *name; } dispositions[] = {
        {AV_DISPOSITION_DEFAULT, "default"}, {AV_DISPOSITION_FORCED, "forced"}, {AV_DISPOSITION_COMMENT, "comment"},
        {AV_DISPOSITION_VISUAL_IMPAIRED, "visual_impaired"}, {AV_DISPOSITION_HEARING_IMPAIRED, "hearing_impaired"},
        {AV_DISPOSITION_DESCRIPTIONS, "descriptions"}, {AV_DISPOSITION_ORIGINAL, "original"}, {AV_DISPOSITION_DUB, "dub"},
        {AV_DISPOSITION_ATTACHED_PIC, "attached_pic"},
    };
    char disp[256] = "";
    for (size_t k = 0; k < sizeof dispositions / sizeof dispositions[0]; k++)
        if (st->disposition & dispositions[k].flag) {
            if (disp[0]) av_strlcat(disp, ",", sizeof disp);
            av_strlcat(disp, dispositions[k].name, sizeof disp);
        }
    if (disp[0]) kv(b, i, "disposition", "%s", disp);
    const AVDictionaryEntry *e = av_dict_get(st->metadata, "language", NULL, 0);
    if (e && e->value[0]) kv(b, i, "language", "%s", e->value);
    e = av_dict_get(st->metadata, "title", NULL, 0);
    if (e && e->value[0]) kv(b, i, "title", "%s", e->value);
}

char *amv_probe(int fd, const char *path, int *err) {
    AVFormatContext *fmt = NULL;
    int ret = open_input(&fmt, fd, path);
    if (ret < 0) {
        if (err) *err = ret;
        return NULL;
    }
    AVBPrint b;
    av_bprint_init(&b, 0, AV_BPRINT_SIZE_UNLIMITED);
    kv(&b, -1, "format", "%s", fmt->iformat->name);
    if (fmt->duration != AV_NOPTS_VALUE) kv(&b, -1, "duration_us", "%" PRId64, fmt->duration);
    if (fmt->start_time != AV_NOPTS_VALUE) kv(&b, -1, "start_us", "%" PRId64, fmt->start_time);
    if (fmt->bit_rate > 0) kv(&b, -1, "bitrate", "%" PRId64, fmt->bit_rate);
    int64_t size = fmt->pb ? avio_size(fmt->pb) : -1;
    if (size > 0) kv(&b, -1, "size", "%" PRId64, size);
    kv(&b, -1, "streams", "%u", fmt->nb_streams);
    for (unsigned i = 0; i < fmt->nb_streams; i++) probe_stream(&b, fmt, (int)i);
    avformat_close_input(&fmt);
    char *out = NULL;
    if (av_bprint_finalize(&b, &out) < 0 || !out) {
        if (err) *err = AVERROR(ENOMEM);
        return NULL;
    }
    if (err) *err = 0;
    return out;
}

// ---- Video reader ---------------------------------------------------------------------------

struct AmvVideoReader {
    AVFormatContext *fmt;
    AVStream *st;
    int stream, mode, threads;
    int thread_type;          // FF_THREAD_*: how the software decoder shares its work
    AVPacket *pkt, *out_pkt;
    AVBSFContext *bsf;
    int bsf_eof_sent, packet_pending, demux_eof, decoder_eof_sent, send_pending;
    AVPacket *held;           // the key packet a seek found, read before anything else
    int have_held;
    AVCodecContext *dec;
    AVFrame *frame;
    int have_frame;
    int64_t errors;
    int64_t last_pts_us, last_dur_us;
    int64_t catch_up_us;      // software: before this time only pictures that others need are decoded
    int64_t target_us, key_us, errors_at_seek;   // the last seek: its target and the key picture found
    AmvScaler *scaler;
    AmvScaleConfig cfg;
    int cfg_neon;
};

void amv_vr_close(AmvVideoReader **pr) {
    AmvVideoReader *r = pr ? *pr : NULL;
    if (!r) return;
    av_packet_free(&r->pkt);
    av_packet_free(&r->out_pkt);
    av_packet_free(&r->held);
    av_bsf_free(&r->bsf);
    avcodec_free_context(&r->dec);
    av_frame_free(&r->frame);
    amv_scaler_close(r->scaler);
    avformat_close_input(&r->fmt);
    av_free(r);
    *pr = NULL;
}

// ---- HEVC wavefronts: can one picture's rows be decoded side by side? --------------------------

typedef struct { const uint8_t *p, *end; int bit, zeros; } Bits;

static int bit(Bits *b) {
    if (b->p >= b->end) return -1;
    int v = (*b->p >> (7 - b->bit)) & 1;
    if (++b->bit == 8) {
        b->bit = 0;
        b->zeros = *b->p ? 0 : b->zeros + 1;
        b->p++;
        if (b->zeros >= 2 && b->p < b->end && *b->p == 3) { b->p++; b->zeros = 0; }   // emulation prevention
    }
    return v;
}

static int skip_n(Bits *b, int n) {
    while (n-- > 0) if (bit(b) < 0) return -1;
    return 0;
}

static int skip_ue(Bits *b) {   // Exp-Golomb; se(v) has the same length
    int n = 0, v;
    while ((v = bit(b)) == 0) if (++n > 32) return -1;
    return v < 0 ? -1 : skip_n(b, n);
}

// entropy_coding_sync_enabled_flag without tiles, the case FFmpeg decodes in parallel.
static int pps_has_wavefronts(const uint8_t *nal, int size) {
    if (size < 3) return 0;
    Bits b = { nal + 2, nal + size, 0, 0 };
    if (skip_ue(&b) || skip_ue(&b)) return 0;                    // pps and sps id
    if (skip_n(&b, 1 + 1 + 3 + 1 + 1)) return 0;             // dependent slices .. cabac_init_present
    if (skip_ue(&b) || skip_ue(&b) || skip_ue(&b)) return 0;     // reference counts, init_qp
    if (skip_n(&b, 2)) return 0;                             // constrained intra, transform skip
    int delta = bit(&b);                                         // cu_qp_delta_enabled
    if (delta < 0 || (delta && skip_ue(&b))) return 0;
    if (skip_ue(&b) || skip_ue(&b)) return 0;                    // chroma QP offsets
    if (skip_n(&b, 4)) return 0;                             // slice offsets, weighted (bi)pred, bypass
    int tiles = bit(&b), sync = bit(&b);
    return tiles == 0 && sync == 1;
}

// True when every picture parameter set in [p] has wavefronts: a stream's header, or a packet
// with start codes.
static int has_wavefronts(const uint8_t *p, int size) {
    enum { PPS = 34 };
    if (!p || size < 5) return 0;
    const uint8_t *end = p + size;
    int found = 0;
    if (p[0] == 1) {                                             // hvcC (MP4, Matroska)
        if (end - p < 23) return 0;
        int arrays = p[22];
        for (p += 23; arrays > 0 && end - p >= 3; arrays--) {
            int type = p[0] & 0x3f, count = AV_RB16(p + 1);
            for (p += 3; count > 0 && end - p >= 2; count--) {
                int len = AV_RB16(p);
                if (end - (p += 2) < len) return 0;
                if (type == PPS) { if (!pps_has_wavefronts(p, len)) return 0; found = 1; }
                p += len;
            }
        }
        return found;
    }
    while (end - p >= 5) {                                       // start codes (transport streams)
        if (p[0] || p[1] || p[2] != 1) { p++; continue; }
        const uint8_t *nal = p += 3, *q = p;
        while (end - q >= 3 && (q[0] || q[1] || q[2] > 1)) q++;
        if (end - q < 3) q = end;
        if (((nal[0] >> 1) & 0x3f) == PPS) { if (!pps_has_wavefronts(nal, (int)(q - nal))) return 0; found = 1; }
        p = q;
    }
    return found;
}

// (Re)opens the software decoder; r->dec stays as it was when that fails.
static int open_decoder(AmvVideoReader *r, int thread_type) {
    const AVCodec *codec = avcodec_find_decoder(r->st->codecpar->codec_id);
    if (!codec) return AVERROR_DECODER_NOT_FOUND;
    AVCodecContext *dec = avcodec_alloc_context3(codec);
    if (!dec) return AVERROR(ENOMEM);
    int ret = avcodec_parameters_to_context(dec, r->st->codecpar);
    if (ret >= 0) {
        dec->pkt_timebase = r->st->time_base;
        dec->thread_count = r->threads;
        dec->thread_type = thread_type;
        ret = avcodec_open2(dec, codec, NULL);
    }
    if (ret < 0) { avcodec_free_context(&dec); return ret; }
    avcodec_free_context(&r->dec);
    r->dec = dec;
    r->thread_type = thread_type;
    return 0;
}

int amv_vr_open(AmvVideoReader **pr, int fd, const char *path, int stream, int mode, int threads) {
    *pr = NULL;
    AmvVideoReader *r = av_mallocz(sizeof(*r));
    if (!r) return AVERROR(ENOMEM);
    r->mode = mode;
    r->last_pts_us = r->catch_up_us = AV_NOPTS_VALUE;
    int ret = open_input(&r->fmt, fd, path);
    if (ret < 0) goto fail;
    ret = r->stream = pick_stream(r->fmt, stream, AVMEDIA_TYPE_VIDEO);
    if (ret < 0) goto fail;
    r->st = r->fmt->streams[r->stream];
    discard_others(r->fmt, r->stream);
    r->pkt = av_packet_alloc();
    r->out_pkt = av_packet_alloc();
    r->held = av_packet_alloc();
    r->frame = av_frame_alloc();
    if (!r->pkt || !r->out_pkt || !r->held || !r->frame) { ret = AVERROR(ENOMEM); goto fail; }
    const AVCodecParameters *par = r->st->codecpar;

    if (mode == AMV_VR_PACKETS) {
        const char *filter = par->codec_id == AV_CODEC_ID_H264 ? "h264_mp4toannexb"
                           : par->codec_id == AV_CODEC_ID_HEVC ? "hevc_mp4toannexb" : NULL;
        if (filter) {
            const AVBitStreamFilter *f = av_bsf_get_by_name(filter);
            if (!f) { ret = AVERROR_BSF_NOT_FOUND; goto fail; }
            if ((ret = av_bsf_alloc(f, &r->bsf)) < 0) goto fail;
            if ((ret = avcodec_parameters_copy(r->bsf->par_in, par)) < 0) goto fail;
            r->bsf->time_base_in = r->st->time_base;
            if ((ret = av_bsf_init(r->bsf)) < 0) goto fail;
        }
    } else {
        r->threads = threads > 0 ? threads : av_cpu_count();
        if ((ret = open_decoder(r, FF_THREAD_FRAME | FF_THREAD_SLICE)) < 0) goto fail;
    }
    *pr = r;
    return 0;
fail:
    amv_vr_close(&r);
    return ret;
}

const uint8_t *amv_vr_extradata(const AmvVideoReader *r, int *size) {
    const AVCodecParameters *par = r->bsf ? r->bsf->par_out : r->st->codecpar;
    *size = par->extradata_size;
    return par->extradata;
}

// The next packet of the video stream: the one a seek holds, else from the file.
static int next_demuxed(AmvVideoReader *r, AVPacket *pkt) {
    if (r->have_held) {
        r->have_held = 0;
        av_packet_move_ref(pkt, r->held);
        return 0;
    }
    return read_stream_packet(r->fmt, r->stream, pkt, &r->errors);
}

int amv_vr_next_packet(AmvVideoReader *r, uint8_t *dst, int capacity, int *size, int64_t *pts_us, int *flags) {
    if (r->mode != AMV_VR_PACKETS) return AVERROR(EINVAL);
    while (!r->packet_pending) {
        if (r->bsf) {
            int ret = av_bsf_receive_packet(r->bsf, r->out_pkt);
            if (ret == 0) { r->packet_pending = 1; break; }
            if (ret == AVERROR_EOF) return AVERROR_EOF;
            if (ret != AVERROR(EAGAIN)) { r->errors++; continue; }
            if (r->bsf_eof_sent) return AVERROR_EOF;
            if (next_demuxed(r, r->pkt) < 0) {
                av_bsf_send_packet(r->bsf, NULL);
                r->bsf_eof_sent = 1;
                continue;
            }
            ret = av_bsf_send_packet(r->bsf, r->pkt);
            if (ret < 0) { r->errors++; av_packet_unref(r->pkt); }
        } else {
            if (next_demuxed(r, r->out_pkt) < 0) return AVERROR_EOF;
            r->packet_pending = 1;
        }
    }
    AVPacket *p = r->out_pkt;
    *size = p->size;
    if (p->size > capacity) return AVERROR(ENOSPC);
    memcpy(dst, p->data, (size_t)p->size);
    int64_t ts = p->pts != AV_NOPTS_VALUE ? p->pts : p->dts;
    *pts_us = to_us(ts, r->st->time_base);
    *flags = (p->flags & AV_PKT_FLAG_KEY) ? AMV_FRAME_KEY : 0;
    av_packet_unref(p);
    r->packet_pending = 0;
    return 0;
}

static void fill_info(AmvVideoReader *r, AmvFrameInfo *info) {
    AVFrame *f = r->frame;
    memset(info, 0, sizeof(*info));
    int64_t ts = f->best_effort_timestamp != AV_NOPTS_VALUE ? f->best_effort_timestamp : f->pts;
    int64_t dur = f->duration > 0 ? to_us(f->duration, r->st->time_base) : 0;
    if (dur <= 0 && r->st->avg_frame_rate.num > 0 && r->st->avg_frame_rate.den > 0)
        dur = av_rescale_q(1, av_inv_q(r->st->avg_frame_rate), AV_TIME_BASE_Q);
    int64_t pts = to_us(ts, r->st->time_base);
    if (pts == AV_NOPTS_VALUE) pts = r->last_pts_us == AV_NOPTS_VALUE ? 0 : r->last_pts_us + r->last_dur_us;
    r->last_pts_us = pts;
    r->last_dur_us = dur;
    info->pts_us = pts;
    info->duration_us = dur;
    info->width = f->width;
    info->height = f->height;
    AVRational sar = f->sample_aspect_ratio.num > 0 ? f->sample_aspect_ratio : r->st->sample_aspect_ratio;
    if (sar.num <= 0 || sar.den <= 0) sar = r->st->codecpar->sample_aspect_ratio;
    if (sar.num <= 0 || sar.den <= 0) sar = (AVRational){1, 1};
    av_reduce(&info->sar_num, &info->sar_den, sar.num, sar.den, 1 << 16);
    pix_layout((enum AVPixelFormat)f->format, info);
    const AVPixFmtDescriptor *d = av_pix_fmt_desc_get((enum AVPixelFormat)f->format);
    int jpeg = d && strncmp(d->name, "yuvj", 4) == 0;
    info->full_range = f->color_range == AVCOL_RANGE_JPEG ? 1 : f->color_range == AVCOL_RANGE_MPEG ? 0 : jpeg ? 1 : -1;
    info->matrix = matrix_of(f->colorspace);
    info->transfer = f->color_trc == AVCOL_TRC_UNSPECIFIED ? -1 : transfer_of(f->color_trc);
    if (f->flags & AV_FRAME_FLAG_INTERLACED) info->flags |= AMV_FRAME_INTERLACED;
    if (f->flags & AV_FRAME_FLAG_TOP_FIELD_FIRST) info->flags |= AMV_FRAME_TOP_FIRST;
    if (f->flags & AV_FRAME_FLAG_KEY) info->flags |= AMV_FRAME_KEY;
    const AVFrameSideData *sd = av_frame_get_side_data(f, AV_FRAME_DATA_CONTENT_LIGHT_LEVEL);
    if (sd && sd->size >= sizeof(AVContentLightMetadata)) info->peak_nits = (int)((const AVContentLightMetadata *)sd->data)->MaxCLL;
    if (info->peak_nits <= 0 && (sd = av_frame_get_side_data(f, AV_FRAME_DATA_MASTERING_DISPLAY_METADATA)) &&
        sd->size >= sizeof(AVMasteringDisplayMetadata)) {
        const AVMasteringDisplayMetadata *m = (const AVMasteringDisplayMetadata *)sd->data;
        if (m->has_luminance) info->peak_nits = (int)lrint(av_q2d(m->max_luminance));
    }
    if ((f->flags & AV_FRAME_FLAG_CORRUPT) || f->decode_error_flags) {
        info->flags |= AMV_FRAME_CORRUPT;
        r->errors++;
    }
}

// Sends r->pkt to the decoder. After a seek, pictures well before the target are only decoded for
// those that follow, so the ones nothing refers to (most B-frames) are skipped. A packet without
// a display time is always decoded.
static int send_packet(AmvVideoReader *r) {
    int64_t t = r->pkt->pts != AV_NOPTS_VALUE ? to_us(r->pkt->pts, r->st->time_base) : AV_NOPTS_VALUE;
    int skip = r->catch_up_us != AV_NOPTS_VALUE && t != AV_NOPTS_VALUE && t < r->catch_up_us;
    r->dec->skip_frame = skip ? AVDISCARD_NONREF : AVDISCARD_DEFAULT;
    return avcodec_send_packet(r->dec, r->pkt);
}

static int seek_to_key(AmvVideoReader *r, int64_t us);

// A decoder patches damaged pictures from their neighbours, so with some skipped it would patch
// them differently than an uninterrupted run did. Damage between the key picture and the target
// therefore means catching up once more with nothing skipped. (Errors on pictures shown before
// the key picture are normal: those refer to pictures before it.)
static int damaged_catch_up(AmvVideoReader *r) {
    if (r->catch_up_us == AV_NOPTS_VALUE) return 0;
    if (r->last_pts_us >= r->target_us) { r->catch_up_us = AV_NOPTS_VALUE; return 0; }
    if (r->last_pts_us < r->key_us) { r->errors_at_seek = r->errors; return 0; }
    return r->errors > r->errors_at_seek;
}

int amv_vr_next_frame(AmvVideoReader *r, AmvFrameInfo *info) {
    if (r->mode != AMV_VR_SOFTWARE) return AVERROR(EINVAL);
    av_frame_unref(r->frame);
    r->have_frame = 0;
    int run = 0;
    for (;;) {
        int ret = avcodec_receive_frame(r->dec, r->frame);
        if (ret == 0) {
            r->have_frame = 1;
            fill_info(r, info);
            if (damaged_catch_up(r)) {
                if ((ret = seek_to_key(r, r->target_us)) < 0) return ret;
                continue;
            }
            return 0;
        }
        if (ret == AVERROR_EOF) return AVERROR_EOF;
        if (ret != AVERROR(EAGAIN)) {
            r->errors++;
            if (++run >= MAX_DEMUX_ERRORS) return ret;
            continue;
        }
        if (r->send_pending) {
            ret = send_packet(r);
            if (ret == AVERROR(EAGAIN)) continue;
            r->send_pending = 0;
            if (ret < 0) r->errors++;
            av_packet_unref(r->pkt);
            continue;
        }
        if (r->demux_eof) {
            if (r->decoder_eof_sent) return AVERROR_EOF;
            avcodec_send_packet(r->dec, NULL);
            r->decoder_eof_sent = 1;
            continue;
        }
        if (next_demuxed(r, r->pkt) < 0) {
            r->demux_eof = 1;
            continue;
        }
        ret = send_packet(r);
        if (ret == AVERROR(EAGAIN)) { r->send_pending = 1; continue; }
        if (ret < 0) r->errors++;
        av_packet_unref(r->pkt);
    }
}

int amv_vr_scale(AmvVideoReader *r, const AmvScaleConfig *plan, int use_neon, int field,
                 uint8_t *const out[3], const int out_stride[3], const char **error) {
    *error = NULL;
    if (!r->have_frame) { *error = "no current picture"; return -1; }
    AVFrame *f = r->frame;
    AmvFrameInfo layout;
    if (pix_layout((enum AVPixelFormat)f->format, &layout) < 0) { *error = "RGB, palette or unsupported pixel layout"; return -1; }
    if (plan->width != f->width || plan->height != f->height) { *error = "plan does not match the picture size"; return -1; }
    AmvScaleConfig c;
    memset(&c, 0, sizeof(c));
    c = *plan;
    c.bits = layout.bits;
    c.sample_bytes = layout.sample_bytes;
    c.shift = layout.shift;
    c.chroma = layout.chroma;
    c.subsampling = layout.subsampling;
    if (!r->scaler || r->cfg_neon != use_neon || memcmp(&c, &r->cfg, sizeof(c)) != 0) {
        amv_scaler_close(r->scaler);
        r->scaler = amv_scaler_open(&c, use_neon, error);
        if (!r->scaler) return -1;
        r->cfg = c;
        r->cfg_neon = use_neon;
    }
    AmvSourceFrame src = {
        .y = f->data[0], .y_stride = f->linesize[0],
        .u = layout.subsampling == AMV_SUB_GRAY ? NULL : f->data[1],
        .v = layout.subsampling == AMV_SUB_GRAY || layout.chroma != AMV_CHROMA_PLANAR ? NULL : f->data[2],
        .c_stride = layout.subsampling == AMV_SUB_GRAY ? 0 : f->linesize[1],
    };
    if (amv_scale(r->scaler, &src, field, out, out_stride)) { *error = "bad downscale arguments"; return -1; }
    return 0;
}

int amv_vr_planes(const AmvVideoReader *r, const uint8_t *planes[4], const int **linesizes, int *pix_fmt) {
    if (!r->have_frame) return -1;
    for (int i = 0; i < 4; i++) planes[i] = r->frame->data[i];
    *linesizes = r->frame->linesize;
    *pix_fmt = r->frame->format;
    return 0;
}

static int seek_stream(AmvVideoReader *r, int64_t us) {
    int64_t ts = av_rescale_q(us, AV_TIME_BASE_Q, r->st->time_base);
    int ret = av_seek_frame(r->fmt, r->stream, ts, AVSEEK_FLAG_BACKWARD);
    return ret < 0 ? avformat_seek_file(r->fmt, r->stream, INT64_MIN, ts, ts, 0) : ret;
}

// Reads on from where a seek landed until a key packet shown at or before `us`, and holds it.
// Returns 0 when the stream passes `us` or ends first. Read errors are not counted here: the
// same packets are read again.
static int hold_key(AmvVideoReader *r, int64_t us) {
    int64_t ignored = 0;
    av_packet_unref(r->held);
    r->have_held = 0;
    while (read_stream_packet(r->fmt, r->stream, r->held, &ignored) == 0) {
        int64_t dts = to_us(r->held->dts, r->st->time_base);
        int64_t pts = r->held->pts != AV_NOPTS_VALUE ? to_us(r->held->pts, r->st->time_base) : dts;
        int key = r->held->flags & AV_PKT_FLAG_KEY;
        // Without display times (AVI), a key picture of a reordered stream is shown after the
        // B-frames that follow it, however many: a second is more than any encoder makes.
        if (r->held->pts == AV_NOPTS_VALUE && pts != AV_NOPTS_VALUE && r->st->codecpar->video_delay > 0) pts += AV_TIME_BASE;
        if (key && pts != AV_NOPTS_VALUE && pts <= us) return r->have_held = 1;
        int past = (key && pts != AV_NOPTS_VALUE) || (dts != AV_NOPTS_VALUE && dts > us);
        av_packet_unref(r->held);
        if (past) return 0;
    }
    return 0;
}

// Decoding must start at a key picture shown at or before the target. A container without an
// index of key pictures (MPEG-TS, MPEG-PS) seeks to any packet, and MP4 seeks by decoding time,
// so the key picture it finds can be shown after the target. So: check what the seek landed on,
// and go back further (0.5 s, 1 s, 2 s, ...) until a key picture fits or the file starts.
static int seek_to_key(AmvVideoReader *r, int64_t us) {
    int64_t start = r->st->start_time != AV_NOPTS_VALUE ? to_us(r->st->start_time, r->st->time_base)
                  : r->fmt->start_time != AV_NOPTS_VALUE ? r->fmt->start_time : 0;
    for (int64_t back = 0;; back = back ? 2 * back : AV_TIME_BASE / 2) {
        int64_t at = us - back > start ? us - back : start;
        int ret = seek_stream(r, at);
        if (ret < 0) return ret;
        if (hold_key(r, us)) break;
        if (at <= start) {        // no key picture before the target: from the start, as a first run
            // In MPEG-TS and MPEG-PS a search by time misses the file's first pictures.
            const char *name = r->fmt->iformat->name;
            ret = !strcmp(name, "mpegts") || !strcmp(name, "mpeg") ? av_seek_frame(r->fmt, -1, 0, AVSEEK_FLAG_BYTE) : -1;
            if (ret < 0 && (ret = seek_stream(r, start)) < 0) return ret;
            break;
        }
    }
    if (r->dec && r->thread_type == FF_THREAD_SLICE) {
        // Without frame threads, FFmpeg 9.1's HEVC decoder keeps finished pictures through a flush
        // (after the end of the file, or several at once) and would return them first.
        int ret = open_decoder(r, FF_THREAD_SLICE);
        if (ret < 0) return ret;
    } else if (r->dec) avcodec_flush_buffers(r->dec);
    if (r->bsf) av_bsf_flush(r->bsf);
    av_packet_unref(r->pkt);
    av_packet_unref(r->out_pkt);
    av_frame_unref(r->frame);
    r->have_frame = r->packet_pending = r->send_pending = 0;
    r->demux_eof = r->decoder_eof_sent = r->bsf_eof_sent = 0;
    r->last_pts_us = AV_NOPTS_VALUE;
    r->catch_up_us = AV_NOPTS_VALUE;
    return 0;
}

int amv_vr_seek(AmvVideoReader *r, int64_t us) {
    int ret = seek_to_key(r, us);
    if (ret < 0) return ret;
    // The pictures that remain on the way back need each other, so the cores can't take one each;
    // with wavefronts they share every picture instead. It stays so for the rest of the run:
    // changing back would lose the pictures the next ones refer to.
    r->target_us = us;
    r->key_us = r->have_held && r->held->pts != AV_NOPTS_VALUE ? to_us(r->held->pts, r->st->time_base) : AV_NOPTS_VALUE;
    const AVCodecParameters *par = r->st->codecpar;
    if (r->dec && par->codec_id == AV_CODEC_ID_HEVC && r->threads > 1 && r->thread_type != FF_THREAD_SLICE) {
        // Transport streams have no header; the parameter sets come with the key picture, which
        // the seek holds, except where it went to the start of the file.
        if (!par->extradata_size && !r->have_held)
            r->have_held = read_stream_packet(r->fmt, r->stream, r->held, &r->errors) == 0;
        const uint8_t *sets = par->extradata_size ? par->extradata : r->have_held ? r->held->data : NULL;
        if (has_wavefronts(sets, par->extradata_size ? par->extradata_size : r->held->size) &&
            (ret = open_decoder(r, FF_THREAD_SLICE)) < 0) return ret;
    }
    r->errors_at_seek = r->errors;
    // Half a second of margin: a picture's own time can differ a little from its packet's.
    r->catch_up_us = us - AV_TIME_BASE / 2;
    return 0;
}

int64_t amv_vr_errors(const AmvVideoReader *r) { return r->errors; }
int amv_vr_shares_pictures(const AmvVideoReader *r) { return r->dec && r->thread_type == FF_THREAD_SLICE; }
int amv_vr_threads(const AmvVideoReader *r) { return r->dec ? r->threads : 0; }

// ---- Downmix --------------------------------------------------------------------------------

int amv_downmix_coeffs(const AVChannelLayout *in, const AVDownmixInfo *dm, double *coeffs, int max) {
    AVChannelLayout layout = {0};
    int n = in->nb_channels;
    if (n <= 0 || n > max) return -1;
    if (in->order == AV_CHANNEL_ORDER_UNSPEC) av_channel_layout_default(&layout, n);
    else av_channel_layout_copy(&layout, in);
    const double clev = dm ? dm->center_mix_level : M_SQRT1_2;
    const double slev = dm ? dm->surround_mix_level : M_SQRT1_2;
    int has_side = av_channel_layout_index_from_channel(&layout, AV_CHAN_SIDE_LEFT) >= 0 ||
                   av_channel_layout_index_from_channel(&layout, AV_CHAN_SIDE_RIGHT) >= 0;
    int has_back = av_channel_layout_index_from_channel(&layout, AV_CHAN_BACK_LEFT) >= 0 ||
                   av_channel_layout_index_from_channel(&layout, AV_CHAN_BACK_RIGHT) >= 0;
    int has_front = av_channel_layout_index_from_channel(&layout, AV_CHAN_FRONT_LEFT) >= 0 ||
                    av_channel_layout_index_from_channel(&layout, AV_CHAN_FRONT_RIGHT) >= 0;
    // Mono is the mean of the stereo downmix: Lo = L + clev C + slev Ls (Ro likewise).
    // With side and back pairs both present, each pair carries half the surround power.
    double surround = 0.5 * slev * (has_side && has_back ? M_SQRT1_2 : 1.0);
    double total = 0;
    for (int i = 0; i < n; i++) {
        enum AVChannel ch = av_channel_layout_channel_from_index(&layout, (unsigned)i);
        double c;
        if (n == 1) c = 1.0;
        else switch (ch) {
            case AV_CHAN_FRONT_LEFT: case AV_CHAN_FRONT_RIGHT: c = 0.5; break;
            case AV_CHAN_FRONT_CENTER: c = clev; break;
            case AV_CHAN_LOW_FREQUENCY: case AV_CHAN_LOW_FREQUENCY_2: c = 0; break;
            case AV_CHAN_SIDE_LEFT: case AV_CHAN_SIDE_RIGHT: case AV_CHAN_BACK_LEFT: case AV_CHAN_BACK_RIGHT:
                c = surround; break;
            case AV_CHAN_BACK_CENTER: c = slev * M_SQRT1_2; break;
            case AV_CHAN_STEREO_LEFT: case AV_CHAN_STEREO_RIGHT: c = has_front ? 0 : 0.5; break;
            default: c = 0.5 * M_SQRT1_2; break;   // front centre pair, wide, top and others
        }
        coeffs[i] = c;
        total += c;
    }
    if (total <= 0)   // e.g. LFE only
        for (int i = 0; i < n; i++) coeffs[i] = 1.0 / n;
    av_channel_layout_uninit(&layout);
    return n;
}

// ---- Limiter --------------------------------------------------------------------------------

struct AmvLimiter {
    int L;                    // look-ahead samples
    double release;           // per-sample release coefficient
    float *x;                 // input delay line, L + 1
    int64_t *dq_idx;          // monotonic deque of required gains (window minimum), L + 2
    float *dq_val;
    int dq_head, dq_len, dq_cap;
    float *e;                 // gain envelope, last L values
    double sum;
    int below;                // envelope values below 1 in the window
    double e_prev;            // envelope state in double: in float the release stalls short of 1
    int64_t n, emitted;
    int64_t limited;
};

AmvLimiter *amv_limiter_new(int rate) {
    AmvLimiter *l = av_mallocz(sizeof(*l));
    if (!l) return NULL;
    l->L = (int)lround(rate * 0.005);
    if (l->L < 1) l->L = 1;
    l->release = exp(-1.0 / (0.080 * rate));
    l->dq_cap = l->L + 2;
    l->x = av_calloc((size_t)l->L + 1, sizeof(float));
    l->dq_idx = av_calloc((size_t)l->dq_cap, sizeof(int64_t));
    l->dq_val = av_calloc((size_t)l->dq_cap, sizeof(float));
    l->e = av_calloc((size_t)l->L, sizeof(float));
    if (!l->x || !l->dq_idx || !l->dq_val || !l->e) { amv_limiter_free(&l); return NULL; }
    for (int i = 0; i < l->L; i++) l->e[i] = 1.0f;
    l->sum = l->L;
    l->e_prev = 1.0;
    return l;
}

void amv_limiter_free(AmvLimiter **pl) {
    AmvLimiter *l = pl ? *pl : NULL;
    if (!l) return;
    av_free(l->x); av_free(l->dq_idx); av_free(l->dq_val); av_free(l->e);
    av_free(l);
    *pl = NULL;
}

int amv_limiter_delay(const AmvLimiter *l) { return l->L; }
int64_t amv_limiter_limited(const AmvLimiter *l) { return l->limited; }

// One input sample; returns 1 and writes *y when a delayed sample comes out.
static int limiter_step(AmvLimiter *l, float v, float *y) {
    const float C = (float)AMV_LIMITER_CEILING;
    const int L = l->L;
    float a = fabsf(v);
    float g = a > C ? C / a : 1.0f;
    // Window minimum of the required gain over [n - L, n].
    while (l->dq_len > 0 && l->dq_val[(l->dq_head + l->dq_len - 1) % l->dq_cap] >= g) l->dq_len--;
    int tail = (l->dq_head + l->dq_len) % l->dq_cap;
    l->dq_idx[tail] = l->n;
    l->dq_val[tail] = g;
    l->dq_len++;
    while (l->dq_idx[l->dq_head] < l->n - L) { l->dq_head = (l->dq_head + 1) % l->dq_cap; l->dq_len--; }
    float m = l->dq_val[l->dq_head];
    // Envelope: follows the minimum down at once, recovers toward 1 with the release time.
    double rel = 1.0 - (1.0 - l->e_prev) * l->release;
    if (1.0 - rel < 1e-6) rel = 1.0;      // -120 dB from unity: snap to exactly 1
    double ed = m < rel ? m : rel;
    l->e_prev = ed;
    float e = (float)ed;
    // Moving average of the last L envelope values: a linear attack ending at the peak.
    int slot = (int)(l->n % L);
    float old = l->e[slot];
    if (old < 1.0f) l->below--;
    if (e < 1.0f) l->below++;
    l->e[slot] = e;
    if (l->below == 0) l->sum = L;
    else l->sum += (double)e - old;
    l->x[l->n % (L + 1)] = v;
    int out = 0;
    if (l->n >= L) {
        float xk = l->x[(l->n - L) % (L + 1)];
        if (l->below == 0) {
            *y = xk;
        } else {
            float gain = (float)(l->sum / L);
            float o = xk * gain;
            if (o > C) o = C;
            if (o < -C) o = -C;
            *y = o;
            if (gain < 1.0f) l->limited++;
        }
        out = 1;
    }
    l->n++;
    return out;
}

int amv_limiter_process(AmvLimiter *l, const float *in, int n, float *out) {
    int k = 0;
    for (int i = 0; i < n; i++) k += limiter_step(l, in[i], out + k);
    l->emitted += k;
    return k;
}

int amv_limiter_flush(AmvLimiter *l, float *out) {
    int64_t real = l->n;   // samples actually fed
    int k = 0;
    while (l->emitted + k < real) {
        float y;
        if (limiter_step(l, 0.0f, &y)) out[k++] = y;
    }
    l->emitted += k;
    return k;
}

// ---- Audio reader ---------------------------------------------------------------------------

struct AmvAudioReader {
    AVFormatContext *fmt;
    AVStream *st;
    int stream;
    AVCodecContext *dec;
    AVPacket *pkt;
    AVFrame *frame;
    int demux_eof, decoder_eof_sent, decoder_eof, swr_drained, done;
    SwrContext *swr;
    int in_rate;
    enum AVSampleFormat in_fmt;
    AVChannelLayout in_layout;
    int64_t origin_us, target_us;
    int64_t target_out;        // >= 0: place at this output sample (exact on the input grid); else target_us
    int64_t discard;           // output samples still to drop after a pre-rolled seek
    int exact;                 // next audio placed exactly at the target (start, after a seek)
    int64_t expected;          // next input sample position (absolute, input rate)
    int64_t grid_start;        // where a frame started in the uninterrupted run (absolute, input rate)
    int grid_size;             // its size, when the frame before it had the same; 0: not known
    int last_nb;
    int settling;              // no frame decoded yet since the last seek
    int64_t errors_at_seek;
    AmvLimiter *lim;
    float *fbuf, *lbuf;
    int fcap, lcap;
    int16_t *pend;
    int pend_n, pend_off, pend_cap;
    uint8_t **silence;
    int silence_cap;
    AmvAudioStats stats;
    char downmix[640];
};

void amv_ar_close(AmvAudioReader **pr) {
    AmvAudioReader *r = pr ? *pr : NULL;
    if (!r) return;
    avcodec_free_context(&r->dec);
    av_packet_free(&r->pkt);
    av_frame_free(&r->frame);
    swr_free(&r->swr);
    av_channel_layout_uninit(&r->in_layout);
    amv_limiter_free(&r->lim);
    av_free(r->fbuf); av_free(r->lbuf); av_free(r->pend);
    if (r->silence) av_freep(&r->silence[0]);
    av_freep(&r->silence);
    avformat_close_input(&r->fmt);
    av_free(r);
    *pr = NULL;
}

int amv_ar_open(AmvAudioReader **pr, int fd, const char *path, int stream, int64_t origin_us) {
    *pr = NULL;
    AmvAudioReader *r = av_mallocz(sizeof(*r));
    if (!r) return AVERROR(ENOMEM);
    int ret = open_input(&r->fmt, fd, path);
    if (ret < 0) goto fail;
    ret = r->stream = pick_stream(r->fmt, stream, AVMEDIA_TYPE_AUDIO);
    if (ret < 0) goto fail;
    r->st = r->fmt->streams[r->stream];
    discard_others(r->fmt, r->stream);
    const AVCodec *codec = avcodec_find_decoder(r->st->codecpar->codec_id);
    if (!codec) { ret = AVERROR_DECODER_NOT_FOUND; goto fail; }
    r->dec = avcodec_alloc_context3(codec);
    r->pkt = av_packet_alloc();
    r->frame = av_frame_alloc();
    r->lim = amv_limiter_new(AMV_AUDIO_RATE);
    if (!r->dec || !r->pkt || !r->frame || !r->lim) { ret = AVERROR(ENOMEM); goto fail; }
    if ((ret = avcodec_parameters_to_context(r->dec, r->st->codecpar)) < 0) goto fail;
    r->dec->pkt_timebase = r->st->time_base;
    r->dec->thread_count = 1;
    if ((ret = avcodec_open2(r->dec, codec, NULL)) < 0) goto fail;
    r->origin_us = r->target_us = origin_us;
    r->target_out = 0;
    r->exact = 1;
    snprintf(r->downmix, sizeof r->downmix, "no audio decoded yet");
    *pr = r;
    return 0;
fail:
    amv_ar_close(&r);
    return ret;
}

static int grow(void **buf, int *cap, int need, size_t elem) {
    if (need <= *cap) return 0;
    int n = need + need / 2 + 1024;
    void *p = av_realloc_array(*buf, (size_t)n, elem);
    if (!p) return AVERROR(ENOMEM);
    *buf = p;
    *cap = n;
    return 0;
}

// Resampled float samples through the limiter into the pending 16-bit buffer.
static int emit(AmvAudioReader *r, const float *in, int n, int flush) {
    int ret = grow((void **)&r->lbuf, &r->lcap, n + amv_limiter_delay(r->lim), sizeof(float));
    if (ret < 0) return ret;
    for (int i = 0; i < n; i++) {
        float a = fabsf(in[i]);
        if (a > r->stats.peak_in) r->stats.peak_in = a;
    }
    int k = amv_limiter_process(r->lim, in, n, r->lbuf);
    if (flush) k += amv_limiter_flush(r->lim, r->lbuf + k);
    if (r->pend_off > 0 && r->pend_off == r->pend_n) r->pend_off = r->pend_n = 0;
    if ((ret = grow((void **)&r->pend, &r->pend_cap, r->pend_n + k, sizeof(int16_t))) < 0) return ret;
    for (int i = 0; i < k; i++) {
        long v = lrintf(r->lbuf[i] * 32768.0f);
        r->pend[r->pend_n++] = (int16_t)(v > 32767 ? 32767 : v < -32768 ? -32768 : v);
    }
    return 0;
}

// Runs in_count input samples (NULL: drain) through the resampler and onward.
static int resample(AmvAudioReader *r, const uint8_t **in, int in_count) {
    for (;;) {
        int want = swr_get_out_samples(r->swr, in_count);
        if (want < 0) return want;
        if (want == 0 && !in) return 0;
        int ret = grow((void **)&r->fbuf, &r->fcap, want + 16, sizeof(float));
        if (ret < 0) return ret;
        uint8_t *out[1] = {(uint8_t *)r->fbuf};
        int got = swr_convert(r->swr, out, want + 16, in, in_count);
        if (got < 0) return got;
        if (got > 0 && (ret = emit(r, r->fbuf, got, 0)) < 0) return ret;
        if (in) return 0;          // one call consumes all input
        if (got == 0) return 0;    // drained
    }
}

static void describe_downmix(AmvAudioReader *r, const AVChannelLayout *layout, const double *c, int n, int from_file) {
    char name[96] = "unknown";
    av_channel_layout_describe(layout, name, sizeof name);
    int len = snprintf(r->downmix, sizeof r->downmix, "%s -> mono (%s):", name,
                       n == 1 ? "as is" : from_file ? "file's downmix levels" : "BS.775");
    for (int i = 0; i < n && len < (int)sizeof r->downmix - 32; i++) {
        char ch[32] = "?";
        av_channel_name(ch, sizeof ch, av_channel_layout_channel_from_index(layout, (unsigned)i));
        len += snprintf(r->downmix + len, sizeof r->downmix - (size_t)len, " %s %.3f", ch, c[i]);
    }
}

// (Re)creates the resampler for the frame's format, rate and layout, with the mono downmix.
static int setup_swr(AmvAudioReader *r, const AVFrame *f) {
    if (r->swr && f->sample_rate == r->in_rate && f->format == r->in_fmt &&
        !av_channel_layout_compare(&f->ch_layout, &r->in_layout))
        return 0;
    int ret;
    if (r->swr) {
        if ((ret = resample(r, NULL, 0)) < 0) return ret;   // drain the old one first
        swr_free(&r->swr);
        if (r->in_rate > 0 && f->sample_rate != r->in_rate)
            r->expected = av_rescale(r->expected, f->sample_rate, r->in_rate);
    }
    AVChannelLayout layout = {0};
    if (f->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC) av_channel_layout_default(&layout, f->ch_layout.nb_channels);
    else if ((ret = av_channel_layout_copy(&layout, &f->ch_layout)) < 0) return ret;
    double coeffs[64];
    const AVFrameSideData *sd = av_frame_get_side_data(f, AV_FRAME_DATA_DOWNMIX_INFO);
    const AVDownmixInfo *dm = sd ? (const AVDownmixInfo *)sd->data : NULL;
    int n = amv_downmix_coeffs(&layout, dm, coeffs, 64);
    if (n < 0) { av_channel_layout_uninit(&layout); return AVERROR_PATCHWELCOME; }
    describe_downmix(r, &layout, coeffs, n, dm != NULL);
    AVChannelLayout mono = AV_CHANNEL_LAYOUT_MONO;
    ret = swr_alloc_set_opts2(&r->swr, &mono, AV_SAMPLE_FMT_FLT, AMV_AUDIO_RATE,
                              &layout, (enum AVSampleFormat)f->format, f->sample_rate, 0, NULL);
    if (ret >= 0) ret = swr_set_matrix(r->swr, coeffs, n);
    if (ret >= 0) ret = swr_init(r->swr);
    av_channel_layout_uninit(&layout);
    if (ret < 0) { swr_free(&r->swr); return ret; }
    r->in_rate = f->sample_rate;
    r->in_fmt = (enum AVSampleFormat)f->format;
    av_channel_layout_uninit(&r->in_layout);
    av_channel_layout_copy(&r->in_layout, &f->ch_layout);
    return 0;
}

static int feed_silence(AmvAudioReader *r, int64_t count) {
    int ch = r->in_layout.nb_channels;
    const int chunk = 4096;
    if (!r->silence || r->silence_cap < chunk) {
        if (r->silence) av_freep(&r->silence[0]);
        av_freep(&r->silence);
        int ret = av_samples_alloc_array_and_samples(&r->silence, NULL, ch, chunk, r->in_fmt, 0);
        if (ret < 0) return ret;
        av_samples_set_silence(r->silence, 0, chunk, ch, r->in_fmt);
        r->silence_cap = chunk;
    }
    while (count > 0) {
        int n = count > chunk ? chunk : (int)count;
        int ret = resample(r, (const uint8_t **)r->silence, n);
        if (ret < 0) return ret;
        count -= n;
    }
    return 0;
}

// Places one decoded frame on the output timeline: trims audio before the target or overlapping
// what was already written, fills gaps with silence, follows jumps over 30 s without filling.
// Input samples per tick of the container's clock: 48 for Matroska's 1 ms at 48 kHz.
static int64_t tick_samples(const AmvAudioReader *r, int rate) {
    return av_rescale_q(1, r->st->time_base, (AVRational){1, rate});
}

// A first run places one frame by its timestamp and counts samples from there; a resume places
// one by its timestamp again. Containers with a coarse clock round every timestamp, so the two
// differ by up to a tick or so (1 ms, heard as a tick). Frames of one size start on a grid:
// p moves to the nearest frame start of the first run when that is within the rounding.
static int64_t snap_to_grid(const AmvAudioReader *r, int64_t p, int rate) {
    int64_t size = r->grid_size, d = p - r->grid_start;
    int64_t k = d >= 0 ? (d + size / 2) / size : -((-d + size / 2) / size);
    int64_t snapped = r->grid_start + k * size;
    return llabs(snapped - p) * 2 <= 3 * tick_samples(r, rate) ? snapped : p;
}

static int place_frame(AmvAudioReader *r, AVFrame *f) {
    int ret = setup_swr(r, f);
    if (ret < 0) return ret;
    if (f->ch_layout.nb_channels != r->in_layout.nb_channels) return AVERROR_INVALIDDATA;
    const int rate = f->sample_rate;
    const int64_t nb = f->nb_samples;
    const int64_t tol = rate / 50;            // 20 ms of timestamp jitter is ignored
    const int64_t jump = (int64_t)rate * 30;  // beyond 30 s a jump is a discontinuity
    int64_t ts = f->best_effort_timestamp != AV_NOPTS_VALUE ? f->best_effort_timestamp : f->pts;
    int64_t skip = 0, silence = 0;
    int resync = 0;
    if (r->exact)
        r->expected = r->target_out >= 0
            ? av_rescale(r->origin_us, rate, AV_TIME_BASE) + av_rescale(r->target_out, rate, AMV_AUDIO_RATE)
            : av_rescale(r->target_us, rate, AV_TIME_BASE);
    if (ts != AV_NOPTS_VALUE) {
        int64_t p = av_rescale_q(ts, r->st->time_base, (AVRational){1, rate});
        if (r->exact && r->grid_size > 0) p = snap_to_grid(r, p, rate);
        int64_t diff = p - r->expected;
        if (diff > jump || -diff > jump) {
            if (!r->exact) { r->stats.discontinuities++; r->expected = p; }
            else if (diff > 0) { silence = diff; resync = 1; }       // a late start is filled however long
            else { skip = -diff; resync = 1; }
        } else if (r->exact || diff > tol || -diff > tol) {
            if (diff > 0) { silence = diff; if (!r->exact) { r->stats.gaps++; r->stats.gap_samples += diff; } }
            else if (diff < 0) { skip = -diff; if (!r->exact) { r->stats.overlaps++; r->stats.overlap_samples += -diff; } }
            resync = 1;
        }
        if (skip >= nb) return 0;   // nothing of this frame is kept
        if (resync) r->expected = p + skip;   // where the kept part of this frame starts
    }
    if (silence > 0 && (ret = feed_silence(r, silence)) < 0) return ret;
    if (silence > 0 && !resync) r->expected += silence;   // (resync already placed expected at the frame)
    const uint8_t *in[64];
    int planar = av_sample_fmt_is_planar((enum AVSampleFormat)f->format);
    int bps = av_get_bytes_per_sample((enum AVSampleFormat)f->format);
    int planes = planar ? f->ch_layout.nb_channels : 1;
    if (planes > 64) return AVERROR_PATCHWELCOME;
    for (int i = 0; i < planes; i++)
        in[i] = f->extended_data[i] + skip * bps * (planar ? 1 : f->ch_layout.nb_channels);
    if ((ret = resample(r, in, (int)(nb - skip))) < 0) return ret;
    r->expected += nb - skip;
    r->exact = 0;
    if (nb == r->last_nb) {
        r->grid_start = r->expected - nb;
        r->grid_size = (int)nb;
    }
    r->last_nb = (int)nb;
    return 0;
}

// One step of the pipeline: decode a frame, read a packet, or finish.
static int step(AmvAudioReader *r) {
    if (!r->decoder_eof) {
        int ret = avcodec_receive_frame(r->dec, r->frame);
        if (ret == 0) {
            // A seek can land inside an audio frame (MPEG-PS): the rest of it fails to decode,
            // in the pre-roll that is discarded. That is not damage; more than that is.
            if (r->settling && r->stats.decode_errors - r->errors_at_seek <= 2) r->stats.decode_errors = r->errors_at_seek;
            r->settling = 0;
            ret = place_frame(r, r->frame);
            av_frame_unref(r->frame);
            if (ret < 0) r->stats.decode_errors++;
            return 0;
        }
        if (ret == AVERROR_EOF) { r->decoder_eof = 1; return 0; }
        if (ret != AVERROR(EAGAIN)) { r->stats.decode_errors++; return 0; }
        if (r->demux_eof) {
            if (!r->decoder_eof_sent) { avcodec_send_packet(r->dec, NULL); r->decoder_eof_sent = 1; }
            else r->decoder_eof = 1;
            return 0;
        }
        if (read_stream_packet(r->fmt, r->stream, r->pkt, &r->stats.decode_errors) < 0) { r->demux_eof = 1; return 0; }
        ret = avcodec_send_packet(r->dec, r->pkt);
        if (ret < 0 && ret != AVERROR(EAGAIN)) r->stats.decode_errors++;
        av_packet_unref(r->pkt);
        return 0;
    }
    if (!r->swr_drained) {
        r->swr_drained = 1;
        if (r->swr) return resample(r, NULL, 0);
        return 0;
    }
    r->done = 1;
    return emit(r, NULL, 0, 1);
}

int amv_ar_read(AmvAudioReader *r, int16_t *dst, int max) {
    int n = 0;
    while (n < max) {
        if (r->discard > 0 && r->pend_off < r->pend_n) {   // pre-roll after a seek
            int64_t k = r->pend_n - r->pend_off;
            if (k > r->discard) k = r->discard;
            r->pend_off += (int)k;
            r->discard -= k;
            continue;
        }
        if (r->pend_off < r->pend_n) {
            int k = r->pend_n - r->pend_off;
            if (k > max - n) k = max - n;
            memcpy(dst + n, r->pend + r->pend_off, (size_t)k * sizeof(int16_t));
            r->pend_off += k;
            n += k;
            continue;
        }
        r->pend_off = r->pend_n = 0;
        if (r->done) break;
        int ret = step(r);
        if (ret < 0) {
            if (n > 0) break;
            return ret;
        }
    }
    r->stats.output_samples += n;
    r->stats.limited_samples = amv_limiter_limited(r->lim);
    return n;
}

static int seek_to(AmvAudioReader *r, int64_t us) {
    int64_t ts = av_rescale_q(us, AV_TIME_BASE_Q, r->st->time_base);
    int ret = av_seek_frame(r->fmt, r->stream, ts, AVSEEK_FLAG_BACKWARD);
    if (ret < 0) ret = avformat_seek_file(r->fmt, r->stream, INT64_MIN, ts, ts, 0);
    if (ret < 0) return ret;
    avcodec_flush_buffers(r->dec);
    av_packet_unref(r->pkt);
    swr_free(&r->swr);
    amv_limiter_free(&r->lim);
    r->lim = amv_limiter_new(AMV_AUDIO_RATE);
    if (!r->lim) return AVERROR(ENOMEM);
    r->pend_n = r->pend_off = 0;
    r->demux_eof = r->decoder_eof_sent = r->decoder_eof = r->swr_drained = r->done = 0;
    r->target_us = us;
    r->target_out = -1;
    r->discard = 0;
    r->exact = 1;
    r->settling = 1;
    r->errors_at_seek = r->stats.decode_errors;
    return 0;
}

int amv_ar_seek(AmvAudioReader *r, int64_t us) { return seek_to(r, us); }

static int64_t gcd64(int64_t a, int64_t b) {
    while (b) { int64_t t = a % b; a = b; b = t; }
    return a;
}

int amv_ar_seek_sample(AmvAudioReader *r, int64_t sample, int64_t preroll) {
    if (sample < 0 || preroll < 0) return AVERROR(EINVAL);
    // Start of the pre-roll, rounded down to an output sample that falls exactly on an input
    // sample (every 147 at 48 kHz), so the resampler restarts in phase with the original run.
    int rate = r->st->codecpar->sample_rate;
    if (r->grid_size == 0 && r->exact && r->target_out == 0 && rate > 0 && tick_samples(r, rate) > 1) {
        // A reader just opened: decode the first frames, as the first run did, for the grid.
        AmvAudioStats stats = r->stats;
        for (int i = 0; i < 2000 && r->grid_size == 0 && !r->done; i++)
            if (step(r) < 0) break;
        r->stats = stats;
    }
    int64_t grain = rate > 0 ? AMV_AUDIO_RATE / gcd64(rate, AMV_AUDIO_RATE) : 1;
    int64_t start = sample - preroll;
    if (start < 0) start = 0;
    start -= start % grain;
    int ret = seek_to(r, r->origin_us + av_rescale(start, AV_TIME_BASE, AMV_AUDIO_RATE));
    if (ret < 0) return ret;
    r->target_out = start;
    r->discard = sample - start;
    return 0;
}

void amv_ar_stats(const AmvAudioReader *r, AmvAudioStats *stats) {
    *stats = r->stats;
    stats->limited_samples = amv_limiter_limited(r->lim);
}

const char *amv_ar_downmix(const AmvAudioReader *r) { return r->downmix; }
