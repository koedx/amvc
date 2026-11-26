// CI check tool for amvc's AMV encoders (engine/src/main/cpp/amv_encoders.c), built as a
// static executable per ABI by engine/ffmpeg/check-encoders.sh and also published for a
// run on the tablet.
//
//   amv_encode_check gen DIR W H FPS FRAMES EXTRA
//       Writes DIR/video.yuv (FRAMES pictures, yuvj420p, tightly packed) and DIR/audio.s16
//       (mono 16-bit, FRAMES * 22050/FPS + EXTRA samples) from fixed synthetic patterns.
//   amv_encode_check enc DIR W H FPS
//       Encodes those files with amvc's encoders and prints one line per packet,
//       "stream,size,md5", video (stream 0) first, then audio (stream 1); the same columns
//       ffmpeg's framemd5 muxer reports, so the two lists can be compared directly.
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavutil/md5.h>

#include "amv_encoders.h"

static int fail(const char *what, int err) {
    char msg[128];
    amv_error_string(err, msg, sizeof msg);
    fprintf(stderr, "amv_encode_check: %s: %s\n", what, msg);
    return 1;
}

static void print_packet(int stream, const uint8_t *data, int size) {
    uint8_t md5[16];
    av_md5_sum(md5, data, size);
    printf("%d,%d,", stream, size);
    for (int i = 0; i < 16; i++) printf("%02x", md5[i]);
    printf("\n");
}

// ---- Synthetic input: deterministic, and covers what JPEG and ADPCM find hard --------

static uint32_t rng = 0x9e3779b9u;
static uint32_t next_random(void) { // xorshift32
    rng ^= rng << 13; rng ^= rng >> 17; rng ^= rng << 5;
    return rng;
}

static uint8_t clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : (uint8_t)v; }

// Four quadrants: smooth gradient, moving fine checkerboard, noise, and sharp bars plus a
// moving diagonal; the full 0..255 range appears in every frame.
static void fill_picture(uint8_t *y, uint8_t *u, uint8_t *v, int w, int h, int t) {
    for (int r = 0; r < h; r++) {
        for (int c = 0; c < w; c++) {
            int left = c < w / 2, top = r < h / 2, val;
            if (top && left)       val = (c * 510 / w + r * 255 / h + t * 3) & 255;
            else if (top)          val = (((c + t) >> 1) ^ (r >> 1)) & 1 ? 255 : 0;
            else if (left)         val = next_random() & 255;
            else                   val = ((c / 3) & 1) ? 235 : 16;
            if (!top && !left && ((c + r + 2 * t) % 23) == 0) val = 255;
            y[r * w + c] = (uint8_t)val;
        }
    }
    for (int r = 0; r < h / 2; r++) {
        for (int c = 0; c < w / 2; c++) {
            u[r * (w / 2) + c] = clamp8(c * 255 / (w / 2 - 1) - t);
            v[r * (w / 2) + c] = r < h / 4 ? clamp8(r * 510 / (h / 2) + t) : (uint8_t)(next_random() & 255);
        }
    }
}

// Chirp 100 Hz to 8 kHz, white noise, silence, full-scale square wave, quiet sine.
static int16_t audio_sample(long n, long total) {
    double t = (double)n / AMV_AUDIO_RATE, part = (double)n / total;
    if (part < 0.30) {
        double span = 0.30 * total / AMV_AUDIO_RATE;
        double phase = 2 * M_PI * (100 * t + (8000 - 100) * t * t / (2 * span));
        return (int16_t)lrint(26000 * sin(phase));
    }
    if (part < 0.50) return (int16_t)((int32_t)(next_random() & 0xffff) - 32768) / 2;
    if (part < 0.60) return 0;
    if (part < 0.80) return (n / 25) & 1 ? 32767 : -32768;
    return (int16_t)lrint(300 * sin(2 * M_PI * 440 * t));
}

static int write_file(const char *dir, const char *name, const void *data, size_t size, const char *mode) {
    char path[1024];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    FILE *f = fopen(path, mode);
    if (!f || fwrite(data, 1, size, f) != size || fclose(f) != 0) {
        perror(path);
        return 1;
    }
    return 0;
}

static int generate(const char *dir, int w, int h, int fps, int frames, int extra) {
    size_t luma = (size_t)w * h, pic = luma * 3 / 2;
    uint8_t *buf = malloc(pic);
    char path[1024];
    snprintf(path, sizeof path, "%s/video.yuv", dir);
    remove(path);
    for (int t = 0; t < frames; t++) {
        fill_picture(buf, buf + luma, buf + luma + luma / 4, w, h, t);
        if (write_file(dir, "video.yuv", buf, pic, "ab")) return 1;
    }
    free(buf);
    long total = (long)frames * (AMV_AUDIO_RATE / fps) + extra;
    int16_t *pcm = malloc(total * sizeof *pcm);
    for (long n = 0; n < total; n++) pcm[n] = audio_sample(n, total);
    int ret = write_file(dir, "audio.s16", pcm, total * sizeof *pcm, "wb");
    free(pcm);
    return ret;
}

// ---- Encoding ----------------------------------------------------------------------

static void *read_file(const char *dir, const char *name, long *size) {
    char path[1024];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    FILE *f = fopen(path, "rb");
    if (!f) { perror(path); return NULL; }
    fseek(f, 0, SEEK_END);
    *size = ftell(f);
    fseek(f, 0, SEEK_SET);
    void *data = malloc(*size);
    if (fread(data, 1, *size, f) != (size_t)*size) { perror(path); fclose(f); free(data); return NULL; }
    fclose(f);
    return data;
}

static int encode(const char *dir, int w, int h, int fps) {
    long vsize, asize;
    uint8_t *video = read_file(dir, "video.yuv", &vsize);
    int16_t *audio = read_file(dir, "audio.s16", &asize);
    if (!video || !audio) return 1;

    AmvVideoEncoder *venc;
    int ret = amv_video_open(&venc, w, h, fps);
    if (ret < 0) return fail("open video encoder", ret);
    int cap = amv_video_max_packet(venc);
    uint8_t *packet = malloc(cap);
    size_t pic = (size_t)w * h * 3 / 2;
    for (long off = 0; off + (long)pic <= vsize; off += pic) {
        const uint8_t *src[3] = {video + off, video + off + w * h, video + off + w * h * 5 / 4};
        int cw[3] = {w, w / 2, w / 2}, ch[3] = {h, h / 2, h / 2};
        for (int p = 0; p < 3; p++) {
            int stride;
            uint8_t *dst = amv_video_plane(venc, p, &stride);
            for (int r = 0; r < ch[p]; r++) memcpy(dst + r * stride, src[p] + r * cw[p], cw[p]);
        }
        if ((ret = amv_video_encode(venc, packet, cap)) < 0) return fail("encode video", ret);
        print_packet(0, packet, ret);
    }
    amv_video_close(&venc);

    AmvAudioEncoder *aenc;
    int block = AMV_AUDIO_RATE / fps;
    if ((ret = amv_audio_open(&aenc, block)) < 0) return fail("open audio encoder", ret);
    int bytes = amv_audio_block_bytes(aenc);
    long samples = asize / (long)sizeof(int16_t);
    for (long n = 0; n < samples; n += block) {
        int count = samples - n < block ? (int)(samples - n) : block;
        if ((ret = amv_audio_encode(aenc, audio + n, count, packet, cap)) < 0) return fail("encode audio", ret);
        if (ret != bytes) { fprintf(stderr, "amv_encode_check: audio block of %d bytes, expected %d\n", ret, bytes); return 1; }
        print_packet(1, packet, ret);
    }
    amv_audio_close(&aenc);
    free(packet);
    free(video);
    free(audio);
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 8 && !strcmp(argv[1], "gen"))
        return generate(argv[2], atoi(argv[3]), atoi(argv[4]), atoi(argv[5]), atoi(argv[6]), atoi(argv[7]));
    if (argc == 6 && !strcmp(argv[1], "enc"))
        return encode(argv[2], atoi(argv[3]), atoi(argv[4]), atoi(argv[5]));
    fprintf(stderr, "usage: %s gen DIR W H FPS FRAMES EXTRA | enc DIR W H FPS\n", argv[0]);
    return 2;
}
