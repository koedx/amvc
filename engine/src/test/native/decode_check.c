// Check tool for the decode front ends (engine/src/main/cpp/decode.c), run by
// engine/src/test/native/check-decode.sh per ABI under qemu-user on generated files.
//   decode_check probe FILE                 the probe's key=value lines
//   decode_check frames FILE [THREADS]      software decode: one line per picture, MD5 of its planes
//   decode_check packets FILE               packets mode: extradata and packets, Annex B check
//   decode_check scale FILE                 software decode into the downscale: NEON against scalar
//   decode_check resume FILE [STEP]         seeks to every STEPth picture: the pictures that follow must
//                                           be those of an uninterrupted decode, from a key packet on
//   decode_check audio FILE ORIGIN_US [SEEK_US]   audio reader: length, onset, level, stats
//   decode_check matrix                     downmix coefficients for common layouts
//   decode_check limiter                    limiter checks on synthetic signals
#include "decode.h"
#include "scale.h"

#include <inttypes.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavutil/channel_layout.h>
#include <libavutil/downmix_info.h>
#include <libavutil/error.h>
#include <libavutil/imgutils.h>
#include <libavutil/md5.h>
#include <libavutil/pixdesc.h>

static int fail(const char *what, int err) {
    char buf[128];
    av_strerror(err, buf, sizeof buf);
    fprintf(stderr, "%s: %s\n", what, buf);
    return 1;
}

static void md5_hex(const uint8_t *data, size_t size, char out[33]) {
    uint8_t d[16];
    av_md5_sum(d, data, size);
    for (int i = 0; i < 16; i++) snprintf(out + 2 * i, 3, "%02x", d[i]);
}

static int cmd_probe(const char *file) {
    int err = 0;
    char *s = amv_probe(-1, file, &err);
    if (!s) return fail("probe", err);
    fputs(s, stdout);
    amv_free(s);
    return 0;
}

// Same bytes as the ffmpeg command line's framemd5 of rawvideo: planes packed, alignment 1.
static int cmd_frames(const char *file, int threads) {
    AmvVideoReader *r;
    int ret = amv_vr_open(&r, -1, file, -1, AMV_VR_SOFTWARE, threads);
    if (ret < 0) return fail("open", ret);
    AmvFrameInfo info;
    uint8_t *buf = NULL;
    int n = 0;
    while ((ret = amv_vr_next_frame(r, &info)) == 0) {
        const uint8_t *planes[4];
        const int *ls;
        int pf;
        amv_vr_planes(r, planes, &ls, &pf);
        int size = av_image_get_buffer_size(pf, info.width, info.height, 1);
        buf = av_realloc(buf, (size_t)size);
        av_image_copy_to_buffer(buf, size, planes, ls, pf, info.width, info.height, 1);
        char hex[33];
        md5_hex(buf, (size_t)size, hex);
        printf("frame %d pts %" PRId64 " %dx%d %s sub %d bits %d range %d peak %d flags %d md5 %s\n", n++, info.pts_us,
               info.width, info.height, av_get_pix_fmt_name(pf), info.subsampling, info.bits, info.full_range,
               info.peak_nits, info.flags, hex);
    }
    av_free(buf);
    printf("frames %d errors %" PRId64 " threads %d\n", n, amv_vr_errors(r), amv_vr_threads(r));
    amv_vr_close(&r);
    return ret == AVERROR_EOF ? 0 : fail("decode", ret);
}

static int annexb(const uint8_t *p, int n) {
    return (n >= 4 && p[0] == 0 && p[1] == 0 && p[2] == 0 && p[3] == 1) || (n >= 3 && p[0] == 0 && p[1] == 0 && p[2] == 1);
}

static int cmd_packets(const char *file) {
    AmvVideoReader *r;
    int ret = amv_vr_open(&r, -1, file, -1, AMV_VR_PACKETS, 0);
    if (ret < 0) return fail("open", ret);
    int es;
    const uint8_t *ex = amv_vr_extradata(r, &es);
    printf("extradata %d annexb %d\n", es, ex && es > 0 ? annexb(ex, es) : 0);
    int cap = 16, size, flags, n = 0, all_annexb = 1, keys = 0;
    int64_t pts;
    uint8_t *buf = malloc((size_t)cap);
    for (;;) {
        ret = amv_vr_next_packet(r, buf, cap, &size, &pts, &flags);
        if (ret == AVERROR(ENOSPC)) {   // the packet is kept; grow and ask again
            cap = size;
            buf = realloc(buf, (size_t)cap);
            continue;
        }
        if (ret < 0) break;
        if (!annexb(buf, size)) all_annexb = 0;
        if (flags & AMV_FRAME_KEY) keys++;
        n++;
    }
    printf("packets %d keys %d annexb %d errors %" PRId64 "\n", n, keys, all_annexb, amv_vr_errors(r));
    free(buf);
    amv_vr_close(&r);
    return ret == AVERROR_EOF ? 0 : fail("packets", ret);
}

// Each software picture through the downscale, scalar and NEON, into a 160 x 128 frame.
static int cmd_scale(const char *file) {
    AmvVideoReader *r;
    int ret = amv_vr_open(&r, -1, file, -1, AMV_VR_SOFTWARE, 0);
    if (ret < 0) return fail("open", ret);
    uint8_t *out[2][3];
    int stride[3] = {160, 80, 80};
    for (int k = 0; k < 2; k++) {
        out[k][0] = malloc(160 * 128);
        out[k][1] = malloc(80 * 64);
        out[k][2] = malloc(80 * 64);
    }
    AmvFrameInfo info;
    int n = 0, differ = 0;
    struct AVMD5 *md5 = av_md5_alloc();
    av_md5_init(md5);
    while ((ret = amv_vr_next_frame(r, &info)) == 0) {
        if (info.subsampling < 0) { printf("unsupported layout\n"); ret = AVERROR_PATCHWELCOME; break; }
        AmvScaleConfig c;
        memset(&c, 0, sizeof(c));
        c.width = info.width; c.height = info.height;
        c.src_x = 0; c.src_y = 0; c.src_w = info.width; c.src_h = info.height;
        c.dst_x = 32; c.dst_y = 16; c.dst_w = 128; c.dst_h = 96; c.out_w = 160; c.out_h = 128;
        c.full_range = info.full_range > 0; c.matrix = info.matrix < 0 ? AMV_MATRIX_BT601 : info.matrix;
        c.transfer = info.transfer < 0 ? AMV_TRANSFER_SDR : info.transfer; c.peak_nits = 1000;
        int field = (info.flags & AMV_FRAME_INTERLACED) ? 0 : -1;
        for (int k = 0; k < 2; k++) {
            const char *err = NULL;
            if (amv_vr_scale(r, &c, k, field, out[k], stride, &err)) { printf("scale: %s\n", err); ret = -1; goto done; }
        }
        for (int p = 0; p < 3; p++) {
            size_t size = p ? 80 * 64 : 160 * 128;
            if (memcmp(out[0][p], out[1][p], size)) differ++;
            av_md5_update(md5, out[0][p], size);
        }
        n++;
    }
done:;
    uint8_t d[16];
    av_md5_final(md5, d);
    av_free(md5);
    printf("scaled %d pictures · NEON %s · output md5 ", n, amv_scale_has_neon() ? (differ ? "DIFFERS" : "identical") : "not built");
    for (int i = 0; i < 16; i++) printf("%02x", d[i]);
    printf("\n");
    for (int k = 0; k < 2; k++)
        for (int p = 0; p < 3; p++) free(out[k][p]);
    amv_vr_close(&r);
    if (differ) return 1;
    return ret == AVERROR_EOF ? 0 : fail("scale", ret);
}

// Resuming (VideoFrontEnd.seek): after a seek to a picture's time, dropping what comes before
// it must leave exactly the pictures of an uninterrupted decode. Packets mode (hardware
// decoders) must start at a key packet no later than the target.
typedef struct { int64_t pts; char md5[33]; } Pic;

static int next_pic(AmvVideoReader *r, Pic *p) {
    AmvFrameInfo info;
    int ret = amv_vr_next_frame(r, &info);
    if (ret < 0) return ret;
    const uint8_t *planes[4];
    const int *ls;
    int pf;
    amv_vr_planes(r, planes, &ls, &pf);
    int size = av_image_get_buffer_size(pf, info.width, info.height, 1);
    uint8_t *buf = av_malloc((size_t)size);
    if (!buf) return AVERROR(ENOMEM);
    av_image_copy_to_buffer(buf, size, planes, ls, pf, info.width, info.height, 1);
    md5_hex(buf, (size_t)size, p->md5);
    av_free(buf);
    p->pts = info.pts_us;
    return 0;
}

static int cmd_resume(const char *file, int step) {
    enum { FOLLOW = 12 };   // pictures compared after each seek
    AmvVideoReader *r, *k;
    int ret = amv_vr_open(&r, -1, file, -1, AMV_VR_SOFTWARE, 0);
    if (ret < 0) return fail("open", ret);
    Pic *all = NULL;
    int n = 0, cap = 0;
    for (;;) {
        if (n == cap) { cap = cap ? 2 * cap : 256; all = realloc(all, sizeof(Pic) * (size_t)cap); }
        if ((ret = next_pic(r, &all[n])) < 0) break;
        n++;
    }
    if (ret != AVERROR_EOF) return fail("decode", ret);
    amv_vr_close(&r);
    if ((ret = amv_vr_open(&r, -1, file, -1, AMV_VR_SOFTWARE, 0)) < 0) return fail("open", ret);
    if ((ret = amv_vr_open(&k, -1, file, -1, AMV_VR_PACKETS, 0)) < 0) return fail("open", ret);
    int cap_pkt = 1 << 24, seeks = 0, bad = 0, bad_key = 0;
    int64_t extra = 0;
    uint8_t *pkt = malloc((size_t)cap_pkt);
    for (int i = 0; i < n; i += step, seeks++) {
        int64_t us = all[i].pts;
        if ((ret = amv_vr_seek(r, us)) < 0) return fail("seek", ret);
        int j = i, want = n - i < FOLLOW ? n - i : FOLLOW, same = 1;
        while (j < i + want) {
            Pic p;
            if ((ret = next_pic(r, &p)) < 0) { same = 0; break; }
            if (p.pts < us) { extra++; continue; }
            if (p.pts != all[j].pts || strcmp(p.md5, all[j].md5)) { same = 0; break; }
            j++;
        }
        if (!same) {
            if (!bad++) printf("first: picture %d of %d at %" PRId64 " us, %d after it\n", i, n, us, j - i);
        }
        int size = 0, flags = 0;
        int64_t pts = 0;
        if ((ret = amv_vr_seek(k, us)) < 0) return fail("seek", ret);
        ret = amv_vr_next_packet(k, pkt, cap_pkt, &size, &pts, &flags);
        if (ret < 0 || !(flags & AMV_FRAME_KEY) || pts > us) bad_key++;
    }
    printf("resume %d pictures, %d seeks: %d wrong, %d not from a key packet; %.1f pictures decoded before the target; %s\n",
           n, seeks, bad, bad_key, seeks ? (double)extra / seeks : 0.0,
           amv_vr_shares_pictures(r) ? "rows of a picture side by side" : "pictures side by side");
    free(pkt);
    free(all);
    amv_vr_close(&r);
    amv_vr_close(&k);
    return bad || bad_key;
}

static int cmd_audio(const char *file, int64_t origin, int64_t seek) {
    AmvAudioReader *r;
    int ret = amv_ar_open(&r, -1, file, -1, origin);
    if (ret < 0) return fail("open", ret);
    if (seek >= 0 && (ret = amv_ar_seek(r, seek)) < 0) return fail("seek", ret);
    int16_t buf[4096];
    int64_t total = 0, onset = -1;
    double sum2 = 0;
    int64_t counted = 0;
    int peak = 0;
    int16_t *all = NULL;
    int64_t cap = 0;
    while ((ret = amv_ar_read(r, buf, 4096)) > 0) {
        if (total + ret > cap) { cap = (total + ret) * 2; all = realloc(all, (size_t)cap * sizeof(int16_t)); }
        memcpy(all + total, buf, (size_t)ret * sizeof(int16_t));
        total += ret;
    }
    if (ret < 0) return fail("read", ret);
    for (int64_t i = 0; i < total; i++) {
        int a = abs(all[i]);
        if (onset < 0 && a > 300) onset = i;
        if (a > peak) peak = a;
    }
    // RMS over the middle half (steady tones), relative to full scale.
    for (int64_t i = total / 4; i < total * 3 / 4; i++) { sum2 += (double)all[i] * all[i]; counted++; }
    double rms = counted ? sqrt(sum2 / counted) / 32768.0 : 0;
    AmvAudioStats st;
    amv_ar_stats(r, &st);
    printf("samples %" PRId64 "\nonset %" PRId64 "\npeak %d\nrms %.4f\n", total, onset, peak, rms);
    printf("errors %" PRId64 "\ngaps %" PRId64 " %" PRId64 "\noverlaps %" PRId64 " %" PRId64 "\ndiscontinuities %" PRId64 "\nlimited %" PRId64 "\npeak_in %.4f\n",
           st.decode_errors, st.gaps, st.gap_samples, st.overlaps, st.overlap_samples, st.discontinuities,
           st.limited_samples, st.peak_in);
    printf("downmix %s\n", amv_ar_downmix(r));
    char hex[33];
    md5_hex((const uint8_t *)all, (size_t)total * sizeof(int16_t), hex);
    printf("md5 %s\n", hex);
    free(all);
    amv_ar_close(&r);
    return 0;
}

// Reads the whole stream, then again from output sample `at` after amv_ar_seek_sample with
// `preroll`, and compares the resumed samples with the same samples of the uninterrupted read.
static int read_all(AmvAudioReader *r, int16_t **all, int64_t *total) {
    int16_t buf[4096];
    int64_t cap = 0;
    int ret;
    *all = NULL;
    *total = 0;
    while ((ret = amv_ar_read(r, buf, 4096)) > 0) {
        if (*total + ret > cap) { cap = (*total + ret) * 2; *all = realloc(*all, (size_t)cap * sizeof(int16_t)); }
        memcpy(*all + *total, buf, (size_t)ret * sizeof(int16_t));
        *total += ret;
    }
    return ret;
}

static int cmd_audio_resume(const char *file, int64_t origin, int64_t at, int64_t preroll) {
    AmvAudioReader *r;
    int16_t *whole, *tail;
    int64_t n_whole, n_tail;
    int ret = amv_ar_open(&r, -1, file, -1, origin);
    if (ret < 0) return fail("open", ret);
    if ((ret = read_all(r, &whole, &n_whole)) < 0) return fail("read", ret);
    amv_ar_close(&r);
    if ((ret = amv_ar_open(&r, -1, file, -1, origin)) < 0) return fail("open", ret);
    if ((ret = amv_ar_seek_sample(r, at, preroll)) < 0) return fail("seek", ret);
    if ((ret = read_all(r, &tail, &n_tail)) < 0) return fail("read", ret);
    amv_ar_close(&r);
    int64_t differ = 0;
    int maxdiff = 0;
    int64_t n = n_whole - at < n_tail ? n_whole - at : n_tail;
    for (int64_t i = 0; i < n; i++) {
        int d = abs(whole[at + i] - tail[i]);
        if (d) differ++;
        if (d > maxdiff) maxdiff = d;
    }
    printf("whole %" PRId64 "\ntail %" PRId64 " (expected %" PRId64 ")\ndiffer %" PRId64 "\nmaxdiff %d\n",
           n_whole, n_tail, n_whole - at, differ, maxdiff);
    free(whole);
    free(tail);
    return 0;
}

static int cmd_matrix(void) {
    struct { const char *name; AVChannelLayout layout; } cases[] = {
        {"mono", AV_CHANNEL_LAYOUT_MONO}, {"stereo", AV_CHANNEL_LAYOUT_STEREO},
        {"5.1", AV_CHANNEL_LAYOUT_5POINT1_BACK}, {"5.1(side)", AV_CHANNEL_LAYOUT_5POINT1},
        {"6.1", AV_CHANNEL_LAYOUT_6POINT1}, {"7.1", AV_CHANNEL_LAYOUT_7POINT1},
    };
    double c[64];
    for (size_t i = 0; i < sizeof cases / sizeof cases[0]; i++) {
        int n = amv_downmix_coeffs(&cases[i].layout, NULL, c, 64);
        printf("%s", cases[i].name);
        for (int k = 0; k < n; k++) {
            char ch[16];
            av_channel_name(ch, sizeof ch, av_channel_layout_channel_from_index(&cases[i].layout, (unsigned)k));
            printf(" %s=%.3f", ch, c[k]);
        }
        printf("\n");
    }
    AVDownmixInfo dm = {.center_mix_level = 0.5946, .surround_mix_level = 0.5};
    AVChannelLayout l51 = AV_CHANNEL_LAYOUT_5POINT1;
    int n = amv_downmix_coeffs(&l51, &dm, c, 64);
    printf("5.1(side)+ac3(clev 0.595 slev 0.5)");
    for (int k = 0; k < n; k++) printf(" %.3f", c[k]);
    printf("\n");
    AVChannelLayout unspec = {.order = AV_CHANNEL_ORDER_UNSPEC, .nb_channels = 2};
    n = amv_downmix_coeffs(&unspec, NULL, c, 64);
    printf("unspec2 %.3f %.3f\n", c[0], c[1]);
    return 0;
}

static int limiter_failures = 0;
#define LCHECK(cond, ...) do { if (!(cond)) { printf("FAIL "); printf(__VA_ARGS__); printf("\n"); limiter_failures++; } \
                               else { printf("ok   "); printf(__VA_ARGS__); printf("\n"); } } while (0)

// Runs the whole signal through a fresh limiter; returns output (same length).
static float *run_limiter(const float *in, int n) {
    AmvLimiter *l = amv_limiter_new(AMV_AUDIO_RATE);
    float *out = malloc(sizeof(float) * (size_t)n);
    int k = amv_limiter_process(l, in, n, out);
    k += amv_limiter_flush(l, out + k);
    if (k != n) printf("FAIL limiter returned %d of %d samples\n", k, n), limiter_failures++;
    amv_limiter_free(&l);
    return out;
}

static int cmd_limiter(void) {
    const int rate = AMV_AUDIO_RATE, n = rate * 4;
    const float C = (float)AMV_LIMITER_CEILING;
    float *in = malloc(sizeof(float) * n);
    // 1. Below the ceiling: output identical to the input, sample for sample.
    for (int i = 0; i < n; i++) in[i] = 0.85f * sinf(2 * (float)M_PI * 440 * i / rate) * (i % 997 == 0 ? 1.04f : 1.0f);
    float *out = run_limiter(in, n);
    LCHECK(!memcmp(in, out, sizeof(float) * n), "below the ceiling (peaks 0.884): output identical");
    free(out);
    // 2. A loud burst (+6 dBFS, 1 kHz) from 1 s to 1.2 s in a quiet tone.
    for (int i = 0; i < n; i++) {
        float t = (float)i / rate;
        in[i] = 0.2f * sinf(2 * (float)M_PI * 220 * t);
        if (t >= 1.0f && t < 1.2f) in[i] = 2.0f * sinf(2 * (float)M_PI * 1000 * t);
    }
    out = run_limiter(in, n);
    float peak = 0;
    for (int i = 0; i < n; i++) peak = fmaxf(peak, fabsf(out[i]));
    LCHECK(peak <= C + 1e-6f, "burst at +6 dBFS: output peak %.4f <= ceiling %.4f", peak, C);
    int pre = rate - rate / 100;   // 10 ms before the burst: untouched (5 ms look-ahead)
    int same_before = !memcmp(in, out, sizeof(float) * (size_t)pre);
    LCHECK(same_before, "untouched until 10 ms before the burst");
    // Gain back to exactly 1 within 1.5 s after the burst.
    int after = (int)(rate * 2.7);
    LCHECK(!memcmp(in + after, out + after, sizeof(float) * (size_t)(n - after)), "gain exactly 1 again 1.5 s after the burst");
    // Release: 40 ms after the burst the quiet tone is already above half level.
    int i0 = (int)(rate * 1.24), i1 = (int)(rate * 1.26);
    double rin = 0, rout = 0;
    for (int i = i0; i < i1; i++) { rin += in[i] * in[i]; rout += out[i] * out[i]; }
    double ratio = sqrt(rout / rin);
    LCHECK(ratio > 0.3 && ratio < 1.0, "release: level 40 ms after the burst is %.2f of the input", ratio);
    free(out);
    // 3. Streaming in odd chunks gives the same output as one call.
    for (int i = 0; i < n; i++) in[i] = 1.5f * sinf(2 * (float)M_PI * 50 * i / rate) * sinf((float)i / 3000);
    out = run_limiter(in, n);
    AmvLimiter *l = amv_limiter_new(rate);
    float *out2 = malloc(sizeof(float) * n);
    int k = 0;
    for (int i = 0; i < n;) {
        int c = 1 + (i * 7 + 13) % 517;
        if (c > n - i) c = n - i;
        k += amv_limiter_process(l, in + i, c, out2 + k);
        i += c;
    }
    k += amv_limiter_flush(l, out2 + k);
    LCHECK(k == n && !memcmp(out, out2, sizeof(float) * n), "chunked processing identical (%d samples)", k);
    LCHECK(amv_limiter_delay(l) == 110, "look-ahead %d samples (5 ms at 22050 Hz)", amv_limiter_delay(l));
    amv_limiter_free(&l);
    free(out);
    free(out2);
    free(in);
    printf("limiter: %d failed\n", limiter_failures);
    return limiter_failures ? 1 : 0;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: decode_check probe|frames|packets|resume|scale|audio|matrix|limiter ...\n");
        return 2;
    }
    const char *cmd = argv[1];
    if (!strcmp(cmd, "probe") && argc == 3) return cmd_probe(argv[2]);
    if (!strcmp(cmd, "frames") && argc >= 3) return cmd_frames(argv[2], argc > 3 ? atoi(argv[3]) : 0);
    if (!strcmp(cmd, "packets") && argc == 3) return cmd_packets(argv[2]);
    if (!strcmp(cmd, "resume") && argc >= 3) return cmd_resume(argv[2], argc > 3 && atoi(argv[3]) > 0 ? atoi(argv[3]) : 1);
    if (!strcmp(cmd, "scale") && argc == 3) return cmd_scale(argv[2]);
    if (!strcmp(cmd, "audio") && argc >= 4)
        return cmd_audio(argv[2], strtoll(argv[3], NULL, 10), argc > 4 ? strtoll(argv[4], NULL, 10) : -1);
    if (!strcmp(cmd, "audio-resume") && argc == 6)
        return cmd_audio_resume(argv[2], strtoll(argv[3], NULL, 10), strtoll(argv[4], NULL, 10), strtoll(argv[5], NULL, 10));
    if (!strcmp(cmd, "matrix")) return cmd_matrix();
    if (!strcmp(cmd, "limiter")) return cmd_limiter();
    fprintf(stderr, "bad arguments\n");
    return 2;
}
