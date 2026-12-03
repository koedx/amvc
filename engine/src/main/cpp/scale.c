// Native downscale; see scale.h.
#include "scale.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define AMV_NEON 1
#else
#define AMV_NEON 0
#endif

#define WBITS 14
#define WONE (1 << WBITS)
#define LUT_N 4096

// ---- Weight tables ----------------------------------------------------------------------

typedef struct {
    int first;   // first source index
    int count;   // taps
    int offset;  // into Axis.w
} Bin;

typedef struct {
    int n;          // bins
    Bin *bins;
    uint16_t *w;    // weights, summing to WONE per bin
    int lo, hi;     // source indices used: [lo, hi)
} Axis;

static void axis_free(Axis *a) {
    free(a->bins);
    free(a->w);
    memset(a, 0, sizeof(*a));
}

// Bins of equal width over [start, start + len), clamped to [0, limit), with exact coverage
// weights quantised to WONE per bin (the rounding remainder goes to the largest tap).
static int axis_build(Axis *a, double start, double len, int n, int limit) {
    memset(a, 0, sizeof(*a));
    if (n <= 0 || limit <= 0) return -1;
    if (start < 0) { len += start; start = 0; }
    if (start + len > limit) len = limit - start;
    if (!(len > 0)) return -1;
    int per = (int)ceil(len / n) + 2;
    a->n = n;
    a->bins = calloc((size_t)n, sizeof(Bin));
    a->w = calloc((size_t)n * per, sizeof(uint16_t));
    if (!a->bins || !a->w) { axis_free(a); return -1; }
    a->lo = limit;
    a->hi = 0;
    int used = 0;
    for (int i = 0; i < n; i++) {
        double b0 = start + len * i / n, b1 = start + len * (i + 1) / n;
        int k0 = (int)floor(b0), k1 = (int)ceil(b1) - 1;
        if (k0 < 0) k0 = 0;
        if (k1 > limit - 1) k1 = limit - 1;
        if (k1 < k0) k1 = k0;
        double span = b1 - b0;
        int total = 0, best = 0, count = 0;
        uint16_t *w = a->w + used;
        for (int k = k0; k <= k1 && count < per; k++) {
            double cov = fmin(b1, k + 1.0) - fmax(b0, (double)k);
            int q = cov > 0 ? (int)floor(cov / span * WONE + 0.5) : 0;
            w[count] = (uint16_t)q;
            if (q > w[best]) best = count;
            total += q;
            count++;
        }
        w[best] = (uint16_t)(w[best] + (WONE - total));
        // Drop zero-weight taps at either end (pixels touched only at their edge).
        int first = 0, last = count - 1;
        while (first < last && w[first] == 0) first++;
        while (last > first && w[last] == 0) last--;
        if (first > 0) memmove(w, w + first, (size_t)(last - first + 1) * sizeof(uint16_t));
        a->bins[i].first = k0 + first;
        a->bins[i].count = last - first + 1;
        a->bins[i].offset = used;
        used += a->bins[i].count;
        if (a->bins[i].first < a->lo) a->lo = a->bins[i].first;
        if (a->bins[i].first + a->bins[i].count > a->hi) a->hi = a->bins[i].first + a->bins[i].count;
    }
    return 0;
}

// ---- Scaler -----------------------------------------------------------------------------

enum { MODE_SIMPLE, MODE_MATRIX, MODE_HDR };

struct AmvScaler {
    AmvScaleConfig c;
    int neon;
    int gray;                // no chroma planes
    int bx, by;              // luma grid columns, rows (source orientation)
    Axis lx, cx;             // horizontal: luma, chroma
    Axis ly[3], cy[3];       // vertical: progressive, top field, bottom field
    int norm_shift;          // accumulator >> norm_shift = 16-bit normalised value
    uint32_t *acc_y, *acc_u, *acc_v;
    uint16_t *gy, *gu, *gv;
    // Final stage
    int mode;
    float y_scale, y_bias, c_scale, c_bias;   // normalised value -> Y [0,1], C [-0.5,0.5]
    float src_kr, src_kb;                     // source matrix
    float m01, m02, m11, m12, m21, m22;       // source Y'CbCr -> BT.601 Y'CbCr (MODE_MATRIX)
    float *lut_lin;                           // HDR: signal -> linear, 1.0 = 100 nits (PQ) or scene light (HLG)
    float *lut_hlg_tm;                        // HLG: display light / 1000, sqrt-indexed -> linear (1.0 = 100 nits)
    float *lut_out;                           // linear, sqrt-indexed -> BT.1886 inverse
};

int amv_scale_has_neon(void) { return AMV_NEON; }

static void matrix_k(int m, float *kr, float *kb) {
    switch (m) {
        case AMV_MATRIX_BT709: *kr = 0.2126f; *kb = 0.0722f; break;
        case AMV_MATRIX_BT2020: *kr = 0.2627f; *kb = 0.0593f; break;
        default: *kr = 0.299f; *kb = 0.114f; break;
    }
}

// ---- HDR curves (BT.2100 PQ and HLG, BT.2390 EETF, BT.1886) ---------------------------------

static const double PQ_M1 = 2610.0 / 16384, PQ_M2 = 2523.0 / 4096 * 128;
static const double PQ_C1 = 3424.0 / 4096, PQ_C2 = 2413.0 / 4096 * 32, PQ_C3 = 2392.0 / 4096 * 32;

static double pq_eotf(double e) {   // signal -> nits
    if (e <= 0) return 0;
    double p = pow(e, 1.0 / PQ_M2);
    double num = p - PQ_C1;
    if (num < 0) num = 0;
    return 10000.0 * pow(num / (PQ_C2 - PQ_C3 * p), 1.0 / PQ_M1);
}

static double pq_inverse(double nits) {   // nits -> signal
    if (nits <= 0) nits = 0;
    double y = pow(nits / 10000.0, PQ_M1);
    return pow((PQ_C1 + PQ_C2 * y) / (1 + PQ_C3 * y), PQ_M2);
}

static double hlg_inverse_oetf(double e) {   // signal -> scene light [0,1]
    const double a = 0.17883277, b = 1 - 4 * a, c = 0.5 - a * log(4 * a);
    if (e <= 0) return 0;
    return e <= 0.5 ? e * e / 3 : (exp((e - c) / a) + b) / 12;
}

typedef struct { double pq_black, pq_peak, max_lum, ks; int identity; } Eetf;

static Eetf eetf_setup(double peak_nits) {
    Eetf t;
    t.pq_black = pq_inverse(0);
    t.pq_peak = pq_inverse(peak_nits);
    t.max_lum = (pq_inverse(100) - t.pq_black) / (t.pq_peak - t.pq_black);
    t.ks = 1.5 * t.max_lum - 0.5;
    t.identity = t.max_lum >= 1.0;
    return t;
}

// BT.2390 EETF on a PQ signal: source black..peak onto black..100 nits.
static double eetf(const Eetf *t, double e) {
    if (t->identity) return e;
    double e1 = (e - t->pq_black) / (t->pq_peak - t->pq_black);
    if (e1 < 0) e1 = 0;
    if (e1 > 1) e1 = 1;
    double e2 = e1;
    if (e1 > t->ks) {
        double x = (e1 - t->ks) / (1 - t->ks), x2 = x * x, x3 = x2 * x;
        e2 = (2 * x3 - 3 * x2 + 1) * t->ks + (x3 - 2 * x2 + x) * (1 - t->ks) + (-2 * x3 + 3 * x2) * t->max_lum;
    }
    return e2 * (t->pq_peak - t->pq_black) + t->pq_black;
}

// Table lookup with linear interpolation; x in [0, 1].
static inline float lut_at(const float *lut, float x) {
    if (x <= 0) return lut[0];
    if (x >= 1) return lut[LUT_N];
    float f = x * LUT_N;
    int i = (int)f;
    return lut[i] + (lut[i + 1] - lut[i]) * (f - (float)i);
}

// ---- Open / close ------------------------------------------------------------------------

void amv_scaler_close(AmvScaler *s) {
    if (!s) return;
    axis_free(&s->lx);
    axis_free(&s->cx);
    for (int i = 0; i < 3; i++) { axis_free(&s->ly[i]); axis_free(&s->cy[i]); }
    free(s->acc_y); free(s->acc_u); free(s->acc_v);
    free(s->gy); free(s->gu); free(s->gv);
    free(s->lut_lin); free(s->lut_hlg_tm); free(s->lut_out);
    free(s);
}

#define FAIL(msg) do { if (error) *error = (msg); amv_scaler_close(s); return NULL; } while (0)

AmvScaler *amv_scaler_open(const AmvScaleConfig *config, int use_neon, const char **error) {
    AmvScaler *s = calloc(1, sizeof(*s));
    if (error) *error = NULL;
    if (!s) { if (error) *error = "out of memory"; return NULL; }
    if (!config) FAIL("no configuration");
    s->c = *config;
    const AmvScaleConfig *c = &s->c;
    s->neon = use_neon && AMV_NEON;

    if (c->width < 1 || c->height < 1) FAIL("empty source picture");
    if (c->subsampling < AMV_SUB_420 || c->subsampling > AMV_SUB_GRAY) FAIL("unknown chroma subsampling");
    if (c->chroma != AMV_CHROMA_PLANAR && c->subsampling != AMV_SUB_420) FAIL("interleaved chroma is 4:2:0 only");
    if (c->bits < 8 || c->bits > 12) FAIL("bits must be 8 to 12");
    if (c->sample_bytes != 1 && c->sample_bytes != 2) FAIL("sample size must be 1 or 2 bytes");
    if (c->sample_bytes == 1 && c->bits != 8) FAIL("1-byte samples are 8-bit");
    if (c->sample_bytes == 2 && (c->shift < 0 || c->shift + c->bits > 16)) FAIL("bad sample shift");
    if (c->chroma < AMV_CHROMA_PLANAR || c->chroma > AMV_CHROMA_NV21) FAIL("unknown chroma layout");
    if (c->rotation != 0 && c->rotation != 90 && c->rotation != 180 && c->rotation != 270) FAIL("rotation must be 0, 90, 180 or 270");
    if (c->out_w < 2 || c->out_h < 2 || (c->out_w | c->out_h) & 1) FAIL("output size must be even");
    if (c->dst_w < 2 || c->dst_h < 2 || ((c->dst_x | c->dst_y | c->dst_w | c->dst_h) & 1)) FAIL("destination must be even");
    if (c->dst_x < 0 || c->dst_y < 0 || c->dst_x + c->dst_w > c->out_w || c->dst_y + c->dst_h > c->out_h) FAIL("destination outside the frame");
    if (!(c->src_w > 0 && c->src_h > 0) || c->src_x < 0 || c->src_y < 0 ||
        c->src_x + c->src_w > c->width + 1e-6 || c->src_y + c->src_h > c->height + 1e-6) FAIL("source rectangle outside the picture");
    if (c->matrix < AMV_MATRIX_BT601 || c->matrix > AMV_MATRIX_BT2020) FAIL("unknown matrix");
    if (c->transfer < AMV_TRANSFER_SDR || c->transfer > AMV_TRANSFER_HLG) FAIL("unknown transfer");

    int rotated = c->rotation % 180 != 0;
    s->bx = rotated ? c->dst_h : c->dst_w;
    s->by = rotated ? c->dst_w : c->dst_h;
    s->gray = c->subsampling == AMV_SUB_GRAY;
    // Chroma plane size: the luma size divided by the subsampling, rounded up.
    static const int shift_x[] = {1, 1, 0, 2, 0, 0}, shift_y[] = {1, 0, 0, 0, 1, 0};
    int sx = shift_x[c->subsampling], sy = shift_y[c->subsampling];
    double dx = (double)(1 << sx), dy = (double)(1 << sy);
    int cw = (c->width + (1 << sx) - 1) >> sx, ch = (c->height + (1 << sy) - 1) >> sy;

    if (axis_build(&s->lx, c->src_x, c->src_w, s->bx, c->width)) FAIL("bad horizontal range");
    if (axis_build(&s->ly[0], c->src_y, c->src_h, s->by, c->height)) FAIL("bad vertical range");
    if (!s->gray) {
        if (axis_build(&s->cx, c->src_x / dx, c->src_w / dx, s->bx / 2, cw)) FAIL("bad horizontal range");
        if (axis_build(&s->cy[0], c->src_y / dy, c->src_h / dy, s->by / 2, ch)) FAIL("bad vertical range");
    }
    for (int f = 0; f < 2; f++) {
        // Field f holds stored rows f, f + 2, ... of each plane: (rows - f + 1) / 2 of them.
        int lfr = (c->height - f + 1) / 2;
        if (lfr < 1 || axis_build(&s->ly[1 + f], c->src_y / 2, c->src_h / 2, s->by, lfr)) FAIL("bad field range");
        if (s->gray) continue;
        int cfr = (ch - f + 1) / 2;
        if (cfr < 1 || axis_build(&s->cy[1 + f], c->src_y / dy / 2, c->src_h / dy / 2, s->by / 2, cfr)) FAIL("bad field range");
    }

    s->norm_shift = c->bits - 2;
    int inter = c->chroma != AMV_CHROMA_PLANAR;
    size_t cgrid = (size_t)(s->bx / 2) * (s->by / 2);
    s->acc_y = malloc(sizeof(uint32_t) * (size_t)(s->lx.hi - s->lx.lo));
    s->gy = malloc(sizeof(uint16_t) * (size_t)s->bx * s->by);
    s->gu = malloc(sizeof(uint16_t) * cgrid);
    s->gv = malloc(sizeof(uint16_t) * cgrid);
    if (!s->acc_y || !s->gy || !s->gu || !s->gv) FAIL("out of memory");
    if (s->gray) {
        // Neutral chroma (code 2^(bits - 1)) in normalised units, for both ranges.
        for (size_t i = 0; i < cgrid; i++) s->gu[i] = s->gv[i] = 32768;
    } else {
        s->acc_u = malloc(sizeof(uint32_t) * (size_t)(s->cx.hi - s->cx.lo) * (inter ? 2 : 1));
        s->acc_v = inter ? NULL : malloc(sizeof(uint32_t) * (size_t)(s->cx.hi - s->cx.lo));
        if (!s->acc_u || (!inter && !s->acc_v)) FAIL("out of memory");
    }

    // Normalised value n = code << (16 - bits) to Y in [0,1] and C in [-0.5,0.5] (H.273).
    double unit = (double)(1 << (16 - c->bits));          // n per code value
    double code8 = (double)(1 << (c->bits - 8));           // code values per 8-bit step
    if (c->full_range) {
        double max = (double)((1 << c->bits) - 1);
        s->y_scale = (float)(1.0 / (unit * max)); s->y_bias = 0;
        s->c_scale = (float)(1.0 / (unit * max)); s->c_bias = (float)(-(double)(1 << (c->bits - 1)) / max);
    } else {
        s->y_scale = (float)(1.0 / (unit * code8 * 219)); s->y_bias = (float)(-16.0 / 219);
        s->c_scale = (float)(1.0 / (unit * code8 * 224)); s->c_bias = (float)(-128.0 / 224);
    }
    matrix_k(c->matrix, &s->src_kr, &s->src_kb);

    if (c->transfer != AMV_TRANSFER_SDR) {
        s->mode = MODE_HDR;
        s->lut_lin = malloc(sizeof(float) * (LUT_N + 1));
        s->lut_out = malloc(sizeof(float) * (LUT_N + 1));
        if (c->transfer == AMV_TRANSFER_HLG) s->lut_hlg_tm = malloc(sizeof(float) * (LUT_N + 1));
        if (!s->lut_lin || !s->lut_out || (c->transfer == AMV_TRANSFER_HLG && !s->lut_hlg_tm)) FAIL("out of memory");
        // HLG is shown as on a 1000-nit display; PQ from its own peak.
        Eetf t = eetf_setup(c->transfer == AMV_TRANSFER_HLG ? 1000.0 : (c->peak_nits > 0 ? c->peak_nits : 1000.0));
        for (int i = 0; i <= LUT_N; i++) {
            double x = (double)i / LUT_N;
            if (c->transfer == AMV_TRANSFER_PQ) {
                s->lut_lin[i] = (float)(pq_eotf(eetf(&t, x)) / 100.0);
            } else {
                s->lut_lin[i] = (float)hlg_inverse_oetf(x);
                double nits = x * x * 1000.0;   // sqrt-indexed display light
                s->lut_hlg_tm[i] = (float)(pq_eotf(eetf(&t, pq_inverse(nits))) / 100.0);
            }
            s->lut_out[i] = (float)pow(x * x, 1.0 / 2.4);   // sqrt-indexed BT.1886 inverse
        }
    } else if (c->matrix != AMV_MATRIX_BT601) {
        s->mode = MODE_MATRIX;
        // Source Y'CbCr -> R'G'B' -> BT.601 Y'CbCr. Luma rows of the chroma columns only:
        // a grey (Cb = Cr = 0) stays grey, so chroma does not depend on Y.
        float kr = s->src_kr, kb = s->src_kb, kg = 1 - kr - kb;
        float r_cr = 2 * (1 - kr), b_cb = 2 * (1 - kb);
        float g_cb = -kb * b_cb / kg, g_cr = -kr * r_cr / kg;
        // Unit Cb: (R, G, B) = (0, g_cb, b_cb); unit Cr: (r_cr, g_cr, 0).
        const float qr = 0.299f, qb = 0.114f, qg = 1 - qr - qb;
        float ycb = qg * g_cb + qb * b_cb, ycr = qr * r_cr + qg * g_cr;
        s->m01 = ycb; s->m02 = ycr;
        s->m11 = (b_cb - ycb) / (2 * (1 - qb)); s->m12 = (0 - ycr) / (2 * (1 - qb));
        s->m21 = (0 - ycb) / (2 * (1 - qr));    s->m22 = (r_cr - ycr) / (2 * (1 - qr));
    } else {
        s->mode = MODE_SIMPLE;
    }
    return s;
}

// ---- Pass 1: accumulate source rows (scalar and NEON give identical sums) ---------------

static void acc_u8_c(uint32_t *acc, const uint8_t *row, int n, uint32_t w) {
    for (int x = 0; x < n; x++) acc[x] += row[x] * w;
}

static void acc_u16_c(uint32_t *acc, const uint8_t *row, int n, uint32_t w, int shift, uint32_t mask) {
    const uint16_t *r = (const uint16_t *)row;
    for (int x = 0; x < n; x++) acc[x] += ((uint32_t)(r[x] >> shift) & mask) * w;
}

#if AMV_NEON
static void acc_u8_neon(uint32_t *acc, const uint8_t *row, int n, uint32_t w) {
    int x = 0;
    uint16_t w16 = (uint16_t)w;
    for (; x + 16 <= n; x += 16) {
        uint8x16_t p = vld1q_u8(row + x);
        uint16x8_t lo = vmovl_u8(vget_low_u8(p)), hi = vmovl_u8(vget_high_u8(p));
        uint32x4_t a0 = vld1q_u32(acc + x), a1 = vld1q_u32(acc + x + 4);
        uint32x4_t a2 = vld1q_u32(acc + x + 8), a3 = vld1q_u32(acc + x + 12);
        a0 = vmlal_n_u16(a0, vget_low_u16(lo), w16);
        a1 = vmlal_n_u16(a1, vget_high_u16(lo), w16);
        a2 = vmlal_n_u16(a2, vget_low_u16(hi), w16);
        a3 = vmlal_n_u16(a3, vget_high_u16(hi), w16);
        vst1q_u32(acc + x, a0); vst1q_u32(acc + x + 4, a1);
        vst1q_u32(acc + x + 8, a2); vst1q_u32(acc + x + 12, a3);
    }
    acc_u8_c(acc + x, row + x, n - x, w);
}

static void acc_u16_neon(uint32_t *acc, const uint8_t *row, int n, uint32_t w, int shift, uint32_t mask) {
    const uint16_t *r = (const uint16_t *)row;
    int x = 0;
    uint16_t w16 = (uint16_t)w;
    int16x8_t sh = vdupq_n_s16((int16_t)-shift);
    uint16x8_t m = vdupq_n_u16((uint16_t)mask);
    for (; x + 8 <= n; x += 8) {
        uint16x8_t p = vandq_u16(vshlq_u16(vld1q_u16(r + x), sh), m);
        uint32x4_t a0 = vld1q_u32(acc + x), a1 = vld1q_u32(acc + x + 4);
        a0 = vmlal_n_u16(a0, vget_low_u16(p), w16);
        a1 = vmlal_n_u16(a1, vget_high_u16(p), w16);
        vst1q_u32(acc + x, a0); vst1q_u32(acc + x + 4, a1);
    }
    acc_u16_c(acc + x, row + 2 * (size_t)x, n - x, w, shift, mask);
}
#endif

static void accumulate(const AmvScaler *s, uint32_t *acc, const uint8_t *row, int n, uint32_t w) {
    uint32_t mask = (1u << s->c.bits) - 1;
#if AMV_NEON
    if (s->neon) {
        if (s->c.sample_bytes == 1) acc_u8_neon(acc, row, n, w);
        else acc_u16_neon(acc, row, n, w, s->c.shift, mask);
        return;
    }
#endif
    if (s->c.sample_bytes == 1) acc_u8_c(acc, row, n, w);
    else acc_u16_c(acc, row, n, w, s->c.shift, mask);
}

// ---- Pass 2: reduce an accumulated row horizontally ---------------------------------------

static void reduce(const AmvScaler *s, const uint32_t *acc, int step, int offset, const Axis *ax, uint16_t *out) {
    const int sh = s->norm_shift;
    const uint32_t half = 1u << (sh - 1);
    for (int i = 0; i < ax->n; i++) {
        const Bin *b = &ax->bins[i];
        const uint16_t *w = ax->w + b->offset;
        const uint32_t *a = acc + (size_t)(b->first - ax->lo) * step + offset;
        uint32_t sum = 0;
        for (int k = 0; k < b->count; k++) sum += ((a[(size_t)k * step] + half) >> sh) * w[k];
        uint32_t v = (sum + (1u << (WBITS - 1))) >> WBITS;
        out[i] = (uint16_t)(v > 65535 ? 65535 : v);
    }
}

// One plane through both passes. units: samples per source row in the used span (x2 when
// interleaved); rows map to stored rows as row * rstep + roff.
static void plane(const AmvScaler *s, const uint8_t *base, ptrdiff_t stride, const Axis *ay, const Axis *ax,
                  int interleaved, int rstep, int roff, uint32_t *acc, uint16_t *grid0, uint16_t *grid1,
                  int swap) {
    const int sb = s->c.sample_bytes;
    const int units = (ax->hi - ax->lo) * (interleaved ? 2 : 1);
    const uint8_t *start = base + (size_t)ax->lo * (interleaved ? 2 : 1) * sb;
    for (int i = 0; i < ay->n; i++) {
        const Bin *b = &ay->bins[i];
        memset(acc, 0, sizeof(uint32_t) * (size_t)units);
        for (int k = 0; k < b->count; k++) {
            int r = (b->first + k) * rstep + roff;
            accumulate(s, acc, start + (ptrdiff_t)r * stride, units, ay->w[b->offset + k]);
        }
        if (interleaved) {
            reduce(s, acc, 2, swap, ax, grid0 + (size_t)i * ax->n);
            reduce(s, acc, 2, 1 - swap, ax, grid1 + (size_t)i * ax->n);
        } else {
            reduce(s, acc, 1, 0, ax, grid0 + (size_t)i * ax->n);
        }
    }
}

// ---- Final stage --------------------------------------------------------------------------

static inline uint8_t q_y(float y) {
    float v = y * 255.0f + 0.5f;
    return (uint8_t)(v <= 0 ? 0 : v >= 255 ? 255 : (int)v);
}

static inline uint8_t q_c(float c) {
    float v = c * 255.0f + 128.5f;
    return (uint8_t)(v <= 0 ? 0 : v >= 255 ? 255 : (int)v);
}

// Grid (row, col) of output pixel (x, y) in a w x h destination, for a grid of rows x cols.
static inline size_t grid_at(int rot, int x, int y, int rows, int cols) {
    switch (rot) {
        case 90: return (size_t)(rows - 1 - x) * cols + y;
        case 180: return (size_t)(rows - 1 - y) * cols + (cols - 1 - x);
        case 270: return (size_t)x * cols + (cols - 1 - y);
        default: return (size_t)y * cols + x;
    }
}

static void hdr_pixel(const AmvScaler *s, float yv, float cb, float cr, float *oy, float *ocb, float *ocr) {
    float kr = s->src_kr, kb = s->src_kb, kg = 1 - kr - kb;
    float r = yv + 2 * (1 - kr) * cr, b = yv + 2 * (1 - kb) * cb;
    float g = (yv - kr * r - kb * b) / kg;
    r = r < 0 ? 0 : r > 1 ? 1 : r;
    g = g < 0 ? 0 : g > 1 ? 1 : g;
    b = b < 0 ? 0 : b > 1 ? 1 : b;
    float lr = lut_at(s->lut_lin, r), lg = lut_at(s->lut_lin, g), lb = lut_at(s->lut_lin, b);
    if (s->c.transfer == AMV_TRANSFER_HLG) {
        // BT.2100 OOTF for a 1000-nit display (system gamma 1.2), then the EETF to 100 nits.
        float ys = 0.2627f * lr + 0.6780f * lg + 0.0593f * lb;
        float gain = ys > 0 ? powf(ys, 0.2f) : 0;
        lr = lut_at(s->lut_hlg_tm, sqrtf(lr * gain));
        lg = lut_at(s->lut_hlg_tm, sqrtf(lg * gain));
        lb = lut_at(s->lut_hlg_tm, sqrtf(lb * gain));
    }
    // BT.2020 to BT.709 primaries (BT.2087), clipped to the SDR gamut.
    float r7 = 1.6605f * lr - 0.5876f * lg - 0.0728f * lb;
    float g7 = -0.1246f * lr + 1.1329f * lg - 0.0083f * lb;
    float b7 = -0.0182f * lr - 0.1006f * lg + 1.1187f * lb;
    r7 = lut_at(s->lut_out, sqrtf(r7 < 0 ? 0 : r7 > 1 ? 1 : r7));
    g7 = lut_at(s->lut_out, sqrtf(g7 < 0 ? 0 : g7 > 1 ? 1 : g7));
    b7 = lut_at(s->lut_out, sqrtf(b7 < 0 ? 0 : b7 > 1 ? 1 : b7));
    float y6 = 0.299f * r7 + 0.587f * g7 + 0.114f * b7;
    *oy = y6;
    *ocb = (b7 - y6) / 1.772f;
    *ocr = (r7 - y6) / 1.402f;
}

void amv_scale_finish(AmvScaler *s, const uint16_t *gy, const uint16_t *gu, const uint16_t *gv,
                      uint8_t *const out[3], const int out_stride[3]) {
    const AmvScaleConfig *c = &s->c;
    for (int y = 0; y < c->out_h; y++) memset(out[0] + (size_t)y * out_stride[0], 0, (size_t)c->out_w);
    for (int y = 0; y < c->out_h / 2; y++) {
        memset(out[1] + (size_t)y * out_stride[1], 128, (size_t)c->out_w / 2);
        memset(out[2] + (size_t)y * out_stride[2], 128, (size_t)c->out_w / 2);
    }
    const int rot = c->rotation, rows = s->by, cols = s->bx, crows = s->by / 2, ccols = s->bx / 2;
    for (int cyy = 0; cyy < c->dst_h / 2; cyy++) {
        uint8_t *ou = out[1] + (size_t)(c->dst_y / 2 + cyy) * out_stride[1] + c->dst_x / 2;
        uint8_t *ov = out[2] + (size_t)(c->dst_y / 2 + cyy) * out_stride[2] + c->dst_x / 2;
        for (int cxx = 0; cxx < c->dst_w / 2; cxx++) {
            size_t ci = grid_at(rot, cxx, cyy, crows, ccols);
            float cb = gu[ci] * s->c_scale + s->c_bias, cr = gv[ci] * s->c_scale + s->c_bias;
            float sum_cb = 0, sum_cr = 0;
            for (int d = 0; d < 4; d++) {
                int x = 2 * cxx + (d & 1), y = 2 * cyy + (d >> 1);
                float yv = gy[grid_at(rot, x, y, rows, cols)] * s->y_scale + s->y_bias;
                float yo = yv;
                if (s->mode == MODE_MATRIX) {
                    yo = yv + s->m01 * cb + s->m02 * cr;
                } else if (s->mode == MODE_HDR) {
                    float pcb, pcr;
                    hdr_pixel(s, yv, cb, cr, &yo, &pcb, &pcr);
                    sum_cb += pcb;
                    sum_cr += pcr;
                }
                out[0][(size_t)(c->dst_y + y) * out_stride[0] + c->dst_x + x] = q_y(yo);
            }
            if (s->mode == MODE_SIMPLE) {
                ou[cxx] = q_c(cb);
                ov[cxx] = q_c(cr);
            } else if (s->mode == MODE_MATRIX) {
                ou[cxx] = q_c(s->m11 * cb + s->m12 * cr);
                ov[cxx] = q_c(s->m21 * cb + s->m22 * cr);
            } else {
                ou[cxx] = q_c(sum_cb * 0.25f);
                ov[cxx] = q_c(sum_cr * 0.25f);
            }
        }
    }
}

// ---- Scale --------------------------------------------------------------------------------

int amv_scale(AmvScaler *s, const AmvSourceFrame *in, int field, uint8_t *const out[3], const int out_stride[3]) {
    if (!s || !in || !in->y || (!s->gray && !in->u) || !out || !out[0] || !out[1] || !out[2]) return -1;
    if (field < -1 || field > 1) return -1;
    const AmvScaleConfig *c = &s->c;
    int t = field + 1;                       // table set: 0 progressive, 1 top, 2 bottom
    int rstep = field < 0 ? 1 : 2, roff = field < 0 ? 0 : field;
    plane(s, in->y, in->y_stride, &s->ly[t], &s->lx, 0, rstep, roff, s->acc_y, s->gy, NULL, 0);
    if (s->gray) {
        // gu and gv hold neutral chroma from open.
    } else if (c->chroma == AMV_CHROMA_PLANAR) {
        if (!in->v) return -1;
        plane(s, in->u, in->c_stride, &s->cy[t], &s->cx, 0, rstep, roff, s->acc_u, s->gu, NULL, 0);
        plane(s, in->v, in->c_stride, &s->cy[t], &s->cx, 0, rstep, roff, s->acc_u, s->gv, NULL, 0);
    } else {
        plane(s, in->u, in->c_stride, &s->cy[t], &s->cx, 1, rstep, roff, s->acc_u, s->gu, s->gv,
              c->chroma == AMV_CHROMA_NV21);
    }
    amv_scale_finish(s, s->gy, s->gu, s->gv, out, out_stride);
    return 0;
}

void amv_scaler_grids(const AmvScaler *s, const uint16_t **y, const uint16_t **u, const uint16_t **v,
                      int *rows, int *cols) {
    *y = s->gy; *u = s->gu; *v = s->gv;
    *rows = s->by; *cols = s->bx;
}
