// Check tool for the native downscale (engine/src/main/cpp/scale.c), run by
// engine/src/test/native/check-scale.sh: on the CI host (scalar code against a double-precision
// reference) and per ARM ABI under qemu-user (also NEON against scalar, byte for byte).
// Prints one line per case and exits non-zero on any failure.
#include "scale.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int failures = 0;
static int cases = 0;

#define CHECK(cond, ...) do { if (!(cond)) { printf("FAIL "); printf(__VA_ARGS__); printf("\n"); failures++; } } while (0)

// ---- Synthetic source -------------------------------------------------------------------

typedef struct {
    int w, h, bits, sample_bytes, shift, chroma, sub;
    int cw, ch, sx, sy;            // chroma plane size and subsampling shifts
    uint8_t *y, *u, *v;            // planes (u is the interleaved plane for NV12/NV21; none for grey)
    ptrdiff_t y_stride, c_stride;
} Source;

static const int SHIFT_X[] = {1, 1, 0, 2, 0, 0}, SHIFT_Y[] = {1, 0, 0, 0, 1, 0};

static uint32_t rng = 12345;
static uint32_t next_rand(void) { rng ^= rng << 13; rng ^= rng >> 17; rng ^= rng << 5; return rng; }

// Code value (0 .. 2^bits - 1) at plane p (0 Y, 1 U, 2 V), position (x, y): gradients, sharp
// bars, a checkerboard and noise, so fractional weights matter.
static int pattern(int p, int x, int y, int bits, int w, int h) {
    int max = (1 << bits) - 1;
    double g = (double)(x * 3 + y * 2 + p * 37) / (3.0 * w + 2.0 * h);
    double v = g;
    if ((x / 7 + y / 5) % 9 == 0) v = 1 - v;
    if (x % 2 == y % 2 && x < w / 3) v = v * 0.5 + 0.4;
    v += ((int)(next_rand() % 64) - 32) / 1024.0;
    if (v < 0) v = 0;
    if (v > 1) v = 1;
    return (int)(v * max + 0.5);
}

static void put(uint8_t *row, int i, int bytes, int shift, int value) {
    if (bytes == 1) row[i] = (uint8_t)value;
    else ((uint16_t *)row)[i] = (uint16_t)(value << shift);
}

static int get(const uint8_t *row, int i, int bytes, int shift, int bits) {
    if (bytes == 1) return row[i];
    return (((const uint16_t *)row)[i] >> shift) & ((1 << bits) - 1);
}

static Source make_source_sub(int w, int h, int bits, int sample_bytes, int shift, int chroma, int sub) {
    Source s;
    memset(&s, 0, sizeof(s));
    s.w = w; s.h = h; s.bits = bits; s.sample_bytes = sample_bytes; s.shift = shift; s.chroma = chroma; s.sub = sub;
    s.sx = SHIFT_X[sub]; s.sy = SHIFT_Y[sub];
    s.cw = (w + (1 << s.sx) - 1) >> s.sx;
    s.ch = (h + (1 << s.sy) - 1) >> s.sy;
    s.y_stride = (ptrdiff_t)(w * sample_bytes + 64);
    s.c_stride = (ptrdiff_t)((chroma == AMV_CHROMA_PLANAR ? s.cw : 2 * s.cw) * sample_bytes + 32);
    s.y = calloc((size_t)h, (size_t)s.y_stride);
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) put(s.y + y * s.y_stride, x, sample_bytes, shift, pattern(0, x, y, bits, w, h));
    if (sub == AMV_SUB_GRAY) return s;
    s.u = calloc((size_t)s.ch, (size_t)s.c_stride);
    s.v = chroma == AMV_CHROMA_PLANAR ? calloc((size_t)s.ch, (size_t)s.c_stride) : NULL;
    for (int y = 0; y < s.ch; y++)
        for (int x = 0; x < s.cw; x++) {
            int u = pattern(1, x, y, bits, s.cw, s.ch), v = pattern(2, x, y, bits, s.cw, s.ch);
            if (chroma == AMV_CHROMA_PLANAR) {
                put(s.u + y * s.c_stride, x, sample_bytes, shift, u);
                put(s.v + y * s.c_stride, x, sample_bytes, shift, v);
            } else {
                int first = chroma == AMV_CHROMA_NV12 ? u : v, second = chroma == AMV_CHROMA_NV12 ? v : u;
                put(s.u + y * s.c_stride, 2 * x, sample_bytes, shift, first);
                put(s.u + y * s.c_stride, 2 * x + 1, sample_bytes, shift, second);
            }
        }
    return s;
}

static Source make_source(int w, int h, int bits, int sample_bytes, int shift, int chroma) {
    return make_source_sub(w, h, bits, sample_bytes, shift, chroma, AMV_SUB_420);
}

static void fill_flat(Source *s, int yv, int uv, int vv) {
    for (int y = 0; y < s->h; y++)
        for (int x = 0; x < s->w; x++) put(s->y + y * s->y_stride, x, s->sample_bytes, s->shift, yv);
    for (int y = 0; y < s->ch; y++)
        for (int x = 0; x < s->cw; x++) {
            if (s->chroma == AMV_CHROMA_PLANAR) {
                put(s->u + y * s->c_stride, x, s->sample_bytes, s->shift, uv);
                put(s->v + y * s->c_stride, x, s->sample_bytes, s->shift, vv);
            } else {
                int nv21 = s->chroma == AMV_CHROMA_NV21;
                put(s->u + y * s->c_stride, 2 * x, s->sample_bytes, s->shift, nv21 ? vv : uv);
                put(s->u + y * s->c_stride, 2 * x + 1, s->sample_bytes, s->shift, nv21 ? uv : vv);
            }
        }
}

static void free_source(Source *s) { free(s->y); free(s->u); free(s->v); }

static AmvSourceFrame frame_of(const Source *s) {
    AmvSourceFrame f = {s->y, s->y_stride, s->u, s->v, s->c_stride};
    return f;
}

// Sample of plane p at (x, y) in plane coordinates.
static int sample(const Source *s, int p, int x, int y) {
    if (p == 0) return get(s->y + y * s->y_stride, x, s->sample_bytes, s->shift, s->bits);
    if (s->chroma == AMV_CHROMA_PLANAR)
        return get((p == 1 ? s->u : s->v) + y * s->c_stride, x, s->sample_bytes, s->shift, s->bits);
    int second = (p == 2) == (s->chroma == AMV_CHROMA_NV12);
    return get(s->u + y * s->c_stride, 2 * x + second, s->sample_bytes, s->shift, s->bits);
}

// ---- Reference: exact area average in double precision ------------------------------------

// Normalised (value << (16 - bits)) average of plane p over the bin (bx, by) of an n_x x n_y
// grid laid over [x0, x0 + xw) x [y0, y0 + yh) of a picture of lim_x x lim_y samples, rows
// mapped to stored rows as r * rstep + roff.
static double ref_bin(const Source *s, int p, double x0, double xw, double y0, double yh, int lim_x, int lim_y,
                      int nx, int ny, int bx, int by, int rstep, int roff) {
    if (x0 + xw > lim_x) xw = lim_x - x0;
    if (y0 + yh > lim_y) yh = lim_y - y0;
    double a0 = x0 + xw * bx / nx, a1 = x0 + xw * (bx + 1) / nx;
    double b0 = y0 + yh * by / ny, b1 = y0 + yh * (by + 1) / ny;
    double sum = 0, area = 0;
    for (int r = (int)floor(b0); r < (int)ceil(b1) && r < lim_y; r++) {
        double cy = fmin(b1, r + 1.0) - fmax(b0, (double)r);
        if (cy <= 0) continue;
        for (int k = (int)floor(a0); k < (int)ceil(a1) && k < lim_x; k++) {
            double cx = fmin(a1, k + 1.0) - fmax(a0, (double)k);
            if (cx <= 0) continue;
            sum += sample(s, p, k, r * rstep + roff) * cx * cy;
            area += cx * cy;
        }
    }
    return sum / area * (double)(1 << (16 - s->bits));
}

// ---- One case -------------------------------------------------------------------------------

typedef struct { uint8_t *p[3]; int stride[3]; } Out;

static Out make_out(int w, int h) {
    Out o;
    o.stride[0] = w + 32;
    o.stride[1] = o.stride[2] = w / 2 + 16;
    o.p[0] = malloc((size_t)o.stride[0] * h);
    o.p[1] = malloc((size_t)o.stride[1] * h / 2);
    o.p[2] = malloc((size_t)o.stride[2] * h / 2);
    memset(o.p[0], 0x55, (size_t)o.stride[0] * h);
    memset(o.p[1], 0x55, (size_t)o.stride[1] * h / 2);
    memset(o.p[2], 0x55, (size_t)o.stride[2] * h / 2);
    return o;
}

static void free_out(Out *o) { free(o->p[0]); free(o->p[1]); free(o->p[2]); }

static int out_equal(const Out *a, const Out *b, int w, int h) {
    for (int y = 0; y < h; y++)
        if (memcmp(a->p[0] + y * a->stride[0], b->p[0] + y * b->stride[0], (size_t)w)) return 0;
    for (int p = 1; p < 3; p++)
        for (int y = 0; y < h / 2; y++)
            if (memcmp(a->p[p] + y * a->stride[p], b->p[p] + y * b->stride[p], (size_t)w / 2)) return 0;
    return 1;
}

static const char *chroma_name(int c) { return c == AMV_CHROMA_PLANAR ? "planar" : c == AMV_CHROMA_NV12 ? "NV12" : "NV21"; }

static const char *sub_name(int s) {
    static const char *n[] = {"4:2:0", "4:2:2", "4:4:4", "4:1:1", "4:4:0", "grey"};
    return n[s];
}

// Scales src with cfg (scalar), compares the grids with the reference and the output with the
// output of the reference grids; with NEON built, also NEON against scalar.
static void run_case(const char *name, Source *src, AmvScaleConfig cfg, int field) {
    cases++;
    const char *err = NULL;
    AmvScaler *sc = amv_scaler_open(&cfg, 0, &err);
    if (!sc) { CHECK(0, "%s: open: %s", name, err); return; }
    AmvSourceFrame f = frame_of(src);
    Out o = make_out(cfg.out_w, cfg.out_h);
    CHECK(amv_scale(sc, &f, field, o.p, o.stride) == 0, "%s: scale failed", name);

    const uint16_t *gy, *gu, *gv;
    int rows, cols;
    amv_scaler_grids(sc, &gy, &gu, &gv, &rows, &cols);
    uint16_t *ry = malloc(sizeof(uint16_t) * rows * cols);
    uint16_t *ru = malloc(sizeof(uint16_t) * rows * cols / 4), *rv = malloc(sizeof(uint16_t) * rows * cols / 4);
    int rstep = field < 0 ? 1 : 2, roff = field < 0 ? 0 : field;
    int lim_y = field < 0 ? src->h : (src->h - field + 1) / 2;
    int lim_cy = field < 0 ? src->ch : (src->ch - field + 1) / 2;
    double fy = field < 0 ? 1 : 2, dx = 1 << src->sx, dy = 1 << src->sy;
    double worst = 0;
    for (int r = 0; r < rows; r++)
        for (int c = 0; c < cols; c++) {
            double v = ref_bin(src, 0, cfg.src_x, cfg.src_w, cfg.src_y / fy, cfg.src_h / fy, src->w, lim_y,
                               cols, rows, c, r, rstep, roff);
            double d = fabs(v - gy[r * cols + c]);
            if (d > worst) worst = d;
            ry[r * cols + c] = (uint16_t)floor(v + 0.5);
        }
    for (int p = 1; p < 3; p++)
        for (int r = 0; r < rows / 2; r++)
            for (int c = 0; c < cols / 2; c++) {
                double v = src->sub == AMV_SUB_GRAY ? 32768 :
                    ref_bin(src, p, cfg.src_x / dx, cfg.src_w / dx, cfg.src_y / dy / fy, cfg.src_h / dy / fy,
                            src->cw, lim_cy, cols / 2, rows / 2, c, r, rstep, roff);
                const uint16_t *g = p == 1 ? gu : gv;
                double d = fabs(v - g[r * (cols / 2) + c]);
                if (d > worst) worst = d;
                (p == 1 ? ru : rv)[r * (cols / 2) + c] = (uint16_t)floor(v + 0.5);
            }
    // 64 = a quarter of an 8-bit step in 16-bit normalised units.
    CHECK(worst <= 64, "%s: grid off the reference by %.1f (16-bit units)", name, worst);

    Out ref = make_out(cfg.out_w, cfg.out_h);
    amv_scale_finish(sc, ry, ru, rv, ref.p, ref.stride);
    int max_diff = 0;
    for (int p = 0; p < 3; p++) {
        int w = p ? cfg.out_w / 2 : cfg.out_w, h = p ? cfg.out_h / 2 : cfg.out_h;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int d = abs(o.p[p][y * o.stride[p] + x] - ref.p[p][y * ref.stride[p] + x]);
                if (d > max_diff) max_diff = d;
            }
    }
    CHECK(max_diff <= 1, "%s: output off the reference by %d", name, max_diff);

    const char *neon = "no NEON in this build";
    if (amv_scale_has_neon()) {
        AmvScaler *sn = amv_scaler_open(&cfg, 1, &err);
        Out on = make_out(cfg.out_w, cfg.out_h);
        CHECK(sn && amv_scale(sn, &f, field, on.p, on.stride) == 0, "%s: NEON scale failed", name);
        const uint16_t *ny, *nu, *nv;
        int nr, nc;
        amv_scaler_grids(sn, &ny, &nu, &nv, &nr, &nc);
        int same = !memcmp(ny, gy, sizeof(uint16_t) * rows * cols) &&
                   !memcmp(nu, gu, sizeof(uint16_t) * rows * cols / 4) &&
                   !memcmp(nv, gv, sizeof(uint16_t) * rows * cols / 4) && out_equal(&o, &on, cfg.out_w, cfg.out_h);
        CHECK(same, "%s: NEON differs from scalar", name);
        neon = same ? "NEON identical" : "NEON DIFFERS";
        free_out(&on);
        amv_scaler_close(sn);
    }
    printf("%-44s grid error %5.1f · output error %d · %s\n", name, worst, max_diff, neon);
    free(ry); free(ru); free(rv);
    free_out(&ref);
    free_out(&o);
    amv_scaler_close(sc);
}

static AmvScaleConfig config_for(const Source *s, double sx, double sy, double sw, double sh, int rot,
                                 int dx, int dy, int dw, int dh) {
    AmvScaleConfig c;
    memset(&c, 0, sizeof(c));
    c.width = s->w; c.height = s->h; c.bits = s->bits; c.sample_bytes = s->sample_bytes; c.shift = s->shift;
    c.chroma = s->chroma;
    c.subsampling = s->sub;
    c.src_x = sx; c.src_y = sy; c.src_w = sw; c.src_h = sh;
    c.rotation = rot;
    c.dst_x = dx; c.dst_y = dy; c.dst_w = dw; c.dst_h = dh;
    c.out_w = 160; c.out_h = 128;
    c.matrix = AMV_MATRIX_BT601; c.transfer = AMV_TRANSFER_SDR; c.peak_nits = 1000;
    return c;
}

// ---- Value checks ---------------------------------------------------------------------------

// Scales a flat picture and returns the output's centre Y, U, V.
static void flat(int bits, int bytes, int shift, int full, int matrix, int transfer, int yv, int uv, int vv, int out[3]) {
    Source s = make_source(64, 48, bits, bytes, shift, AMV_CHROMA_NV12);
    fill_flat(&s, yv, uv, vv);
    AmvScaleConfig c = config_for(&s, 0, 0, 64, 48, 0, 32, 32, 64, 48);
    c.full_range = full; c.matrix = matrix; c.transfer = transfer;
    const char *err = NULL;
    AmvScaler *sc = amv_scaler_open(&c, 1, &err);
    Out o = make_out(c.out_w, c.out_h);
    AmvSourceFrame f = frame_of(&s);
    if (!sc || amv_scale(sc, &f, -1, o.p, o.stride)) { CHECK(0, "flat: %s", err ? err : "scale failed"); out[0] = out[1] = out[2] = -1; }
    else {
        out[0] = o.p[0][64 * o.stride[0] + 64];
        out[1] = o.p[1][32 * o.stride[1] + 32];
        out[2] = o.p[2][32 * o.stride[2] + 32];
    }
    amv_scaler_close(sc);
    free_out(&o);
    free_source(&s);
}

#define NEAR(a, b, tol) (abs((a) - (b)) <= (tol))

static void expect(const char *name, int got[3], int y, int u, int v, int tol) {
    cases++;
    int ok = NEAR(got[0], y, tol) && NEAR(got[1], u, tol) && NEAR(got[2], v, tol);
    CHECK(ok, "%s: got %d %d %d, expected %d %d %d (±%d)", name, got[0], got[1], got[2], y, u, v, tol);
    printf("%-44s %3d %3d %3d (expected %d %d %d ±%d)\n", name, got[0], got[1], got[2], y, u, v, tol);
}

static void value_checks(void) {
    int o[3];
    flat(8, 1, 0, 0, AMV_MATRIX_BT601, AMV_TRANSFER_SDR, 16, 128, 128, o);
    expect("limited black -> 0", o, 0, 128, 128, 0);
    // Chroma 16 is -0.5, half a code below full-range 1: 0 or 1 both round correctly.
    flat(8, 1, 0, 0, AMV_MATRIX_BT601, AMV_TRANSFER_SDR, 235, 240, 16, o);
    expect("limited extremes -> full", o, 255, 255, 0, 1);
    flat(8, 1, 0, 1, AMV_MATRIX_BT601, AMV_TRANSFER_SDR, 77, 200, 33, o);
    expect("full range passes through", o, 77, 200, 33, 0);
    flat(10, 2, 6, 0, AMV_MATRIX_BT601, AMV_TRANSFER_SDR, 940, 512, 512, o);
    expect("P010 limited white -> 255", o, 255, 128, 128, 0);
    flat(10, 2, 0, 0, AMV_MATRIX_BT601, AMV_TRANSFER_SDR, 64, 512, 512, o);
    expect("10-bit LSB limited black -> 0", o, 0, 128, 128, 0);
    // BT.709 red (R' = 1, limited 8-bit 63, 102, 240) is BT.601 full-range red 76, 85, 255.
    flat(8, 1, 0, 0, AMV_MATRIX_BT709, AMV_TRANSFER_SDR, 63, 102, 240, o);
    expect("BT.709 red -> BT.601 red", o, 76, 85, 255, 2);
    // BT.709 grey stays grey.
    flat(8, 1, 0, 0, AMV_MATRIX_BT709, AMV_TRANSFER_SDR, 126, 128, 128, o);
    expect("BT.709 grey stays grey", o, 128, 128, 128, 1);
    // PQ: 1000-nit white at a 1000-nit peak -> SDR white; black -> black.
    int pq1000 = (int)(64 + 876 * 0.7518 + 0.5);
    flat(10, 2, 6, 0, AMV_MATRIX_BT2020, AMV_TRANSFER_PQ, pq1000, 512, 512, o);
    expect("PQ peak white -> 255", o, 255, 128, 128, 1);
    flat(10, 2, 6, 0, AMV_MATRIX_BT2020, AMV_TRANSFER_PQ, 64, 512, 512, o);
    expect("PQ black -> 0", o, 0, 128, 128, 1);
    flat(10, 2, 6, 0, AMV_MATRIX_BT2020, AMV_TRANSFER_HLG, 940, 512, 512, o);
    expect("HLG white -> 255", o, 255, 128, 128, 1);
    flat(10, 2, 6, 0, AMV_MATRIX_BT2020, AMV_TRANSFER_HLG, 64, 512, 512, o);
    expect("HLG black -> 0", o, 0, 128, 128, 1);

    // PQ grey ramp: output never darker for a brighter input, and stays grey.
    cases++;
    int prev = -1, mono = 1, grey = 1;
    for (int code = 64; code <= 940; code += 12) {
        flat(10, 2, 6, 0, AMV_MATRIX_BT2020, AMV_TRANSFER_PQ, code, 512, 512, o);
        if (o[0] < prev) mono = 0;
        if (!NEAR(o[1], 128, 1) || !NEAR(o[2], 128, 1)) grey = 0;
        prev = o[0];
    }
    CHECK(mono && grey, "PQ ramp: monotonic %d, grey %d", mono, grey);
    printf("%-44s monotonic %s, grey %s\n", "PQ grey ramp", mono ? "yes" : "NO", grey ? "yes" : "NO");
}

// Orientation: a bright stored top-left quadrant must land where each rotation puts it.
static void rotation_checks(void) {
    static const struct { int rot; const char *where; int qx, qy; } want[] = {
        {0, "top-left", 0, 0}, {90, "top-right", 1, 0}, {180, "bottom-right", 1, 1}, {270, "bottom-left", 0, 1},
    };
    for (int i = 0; i < 4; i++) {
        cases++;
        Source s = make_source(64, 64, 8, 1, 0, AMV_CHROMA_PLANAR);
        fill_flat(&s, 16, 128, 128);
        for (int y = 0; y < 32; y++) memset(s.y + y * s.y_stride, 235, 32);
        AmvScaleConfig c = config_for(&s, 0, 0, 64, 64, want[i].rot, 32, 0, 128, 128);
        const char *err = NULL;
        AmvScaler *sc = amv_scaler_open(&c, 1, &err);
        Out o = make_out(c.out_w, c.out_h);
        AmvSourceFrame f = frame_of(&s);
        amv_scale(sc, &f, -1, o.p, o.stride);
        int bright = -1;
        for (int q = 0; q < 4; q++) {
            int x = 32 + 32 + 64 * (q & 1), y = 32 + 64 * (q >> 1);
            if (o.p[0][y * o.stride[0] + x] > 200) bright = q;
        }
        int expected = want[i].qx + 2 * want[i].qy;
        CHECK(bright == expected, "rotation %d: bright quadrant %d, expected %s", want[i].rot, bright, want[i].where);
        printf("%-44s bright quadrant %s\n", want[i].rot == 0 ? "rotation 0" : want[i].rot == 90 ? "rotation 90" :
               want[i].rot == 180 ? "rotation 180" : "rotation 270", bright == expected ? want[i].where : "WRONG");
        amv_scaler_close(sc);
        free_out(&o);
        free_source(&s);
    }
}

// Borders stay black, and every output pixel is written (whatever was there before).
static void border_check(void) {
    cases++;
    Source s = make_source(1280, 720, 8, 1, 0, AMV_CHROMA_NV12);
    AmvScaleConfig c = config_for(&s, 128, 0, 1024, 720, 0, 32, 18, 128, 90);
    const char *err = NULL;
    AmvScaler *sc = amv_scaler_open(&c, 1, &err);
    Out o = make_out(c.out_w, c.out_h), o2 = make_out(c.out_w, c.out_h);
    for (int p = 0; p < 3; p++) memset(o2.p[p], 0xaa, (size_t)o2.stride[p] * (p ? c.out_h / 2 : c.out_h));
    AmvSourceFrame f = frame_of(&s);
    amv_scale(sc, &f, -1, o.p, o.stride);
    amv_scale(sc, &f, -1, o2.p, o2.stride);
    int bad = out_equal(&o, &o2, c.out_w, c.out_h) ? 0 : 1;
    for (int y = 0; y < c.out_h; y++)
        for (int x = 0; x < c.out_w; x++) {
            int inside = x >= c.dst_x && x < c.dst_x + c.dst_w && y >= c.dst_y && y < c.dst_y + c.dst_h;
            if (!inside && o.p[0][y * o.stride[0] + x] != 0) bad++;
        }
    for (int y = 0; y < c.out_h / 2; y++)
        for (int x = 0; x < c.out_w / 2; x++) {
            int inside = x >= c.dst_x / 2 && x < (c.dst_x + c.dst_w) / 2 && y >= c.dst_y / 2 && y < (c.dst_y + c.dst_h) / 2;
            if (!inside && (o.p[1][y * o.stride[1] + x] != 128 || o.p[2][y * o.stride[2] + x] != 128)) bad++;
        }
    CHECK(bad == 0, "borders: %d wrong pixels", bad);
    printf("%-44s %s\n", "borders black, every pixel written", bad ? "WRONG" : "ok");
    amv_scaler_close(sc);
    free_out(&o);
    free_out(&o2);
    free_source(&s);
}

int main(void) {
    printf("scale_check · NEON %s\n", amv_scale_has_neon() ? "built" : "not built");

    struct { const char *name; int w, h, bits, bytes, shift, chroma, sub; } src[] = {
        {"1080p 8-bit", 1920, 1080, 8, 1, 0, AMV_CHROMA_PLANAR, AMV_SUB_420},
        {"1080p 8-bit", 1920, 1080, 8, 1, 0, AMV_CHROMA_NV12, AMV_SUB_420},
        {"720p 8-bit", 1280, 720, 8, 1, 0, AMV_CHROMA_NV21, AMV_SUB_420},
        {"720p P010", 1280, 720, 10, 2, 6, AMV_CHROMA_NV12, AMV_SUB_420},
        {"360p 10-bit LSB", 640, 360, 10, 2, 0, AMV_CHROMA_PLANAR, AMV_SUB_420},
        {"DVD 8-bit", 720, 480, 8, 1, 0, AMV_CHROMA_NV12, AMV_SUB_420},
        {"tiny 8-bit (upscale)", 64, 48, 8, 1, 0, AMV_CHROMA_PLANAR, AMV_SUB_420},
        {"odd chroma rows 8-bit", 160, 90, 8, 1, 0, AMV_CHROMA_NV12, AMV_SUB_420},
        // Software decoder layouts (D-054).
        {"1080p 10-bit LSB", 1920, 1080, 10, 2, 0, AMV_CHROMA_PLANAR, AMV_SUB_422},
        {"720p 8-bit", 1280, 720, 8, 1, 0, AMV_CHROMA_PLANAR, AMV_SUB_444},
        {"DV 8-bit", 720, 480, 8, 1, 0, AMV_CHROMA_PLANAR, AMV_SUB_411},
        {"480p 8-bit", 640, 480, 8, 1, 0, AMV_CHROMA_PLANAR, AMV_SUB_440},
        {"360p 8-bit", 640, 360, 8, 1, 0, AMV_CHROMA_PLANAR, AMV_SUB_GRAY},
        {"odd 719x405 8-bit", 719, 405, 8, 1, 0, AMV_CHROMA_PLANAR, AMV_SUB_420},
        {"odd 853x481 12-bit LSB", 853, 481, 12, 2, 0, AMV_CHROMA_PLANAR, AMV_SUB_422},
        {"odd 177x145 8-bit", 177, 145, 8, 1, 0, AMV_CHROMA_PLANAR, AMV_SUB_411},
    };
    char name[96];
    for (size_t i = 0; i < sizeof(src) / sizeof(src[0]); i++) {
        Source s = make_source_sub(src[i].w, src[i].h, src[i].bits, src[i].bytes, src[i].shift, src[i].chroma, src[i].sub);
        double w = s.w, h = s.h;
        const char *layout = src[i].sub == AMV_SUB_420 ? chroma_name(src[i].chroma) : sub_name(src[i].sub);
        // 16:9-style fit with 10% side trim, at native size.
        snprintf(name, sizeof name, "%s %s trim", src[i].name, layout);
        run_case(name, &s, config_for(&s, w * 0.1, 0, w * 0.8, h, 0, 32, 18, 128, 90), -1);
        // Whole picture, odd fractional crop, every rotation.
        for (int rot = 90; rot < 360; rot += 90) {
            snprintf(name, sizeof name, "%s %s rot %d", src[i].name, layout, rot);
            run_case(name, &s, config_for(&s, w * 0.031, h * 0.017, w * 0.93, h * 0.95, rot, 40, 4, 112, 120), -1);
        }
        for (int field = 0; field < 2; field++) {
            snprintf(name, sizeof name, "%s %s field %d", src[i].name, layout, field);
            run_case(name, &s, config_for(&s, 0, 0, w, h, 0, 32, 16, 128, 96), field);
        }
        free_source(&s);
    }
    value_checks();
    rotation_checks();
    border_check();
    printf("%d checks, %d failed\n", cases, failures);
    return failures ? 1 : 0;
}
