// Native downscale: one decoded Y'CbCr picture (4:2:0, 4:2:2, 4:4:4, 4:1:1, 4:4:0 or grey) to the AMV encoder's full-range picture,
// in one pass (spec/03-geometry.md, spec/04-engine.md). No JNI here, so the same file builds
// into the CI check tool; JNI entry points are in amvc_jni.c.
//
// Area average: every output pixel is the weighted mean of every source pixel under its
// footprint, edge pixels weighted by the fraction covered (14-bit fixed-point weights).
// Pass 1 streams source rows and accumulates each output row's footprint (NEON where built);
// pass 2 reduces the accumulated row horizontally. Both work in source orientation into small
// grids; the final stage writes them to the output with the rotation applied, converting to
// full-range BT.601 (range, matrix, HDR tone mapping) and filling the black borders.
#ifndef AMVC_SCALE_H
#define AMVC_SCALE_H

#include <stddef.h>
#include <stdint.h>

enum { AMV_CHROMA_PLANAR = 0, AMV_CHROMA_NV12 = 1, AMV_CHROMA_NV21 = 2 };
enum { AMV_MATRIX_BT601 = 0, AMV_MATRIX_BT709 = 1, AMV_MATRIX_BT2020 = 2 };
enum { AMV_TRANSFER_SDR = 0, AMV_TRANSFER_PQ = 1, AMV_TRANSFER_HLG = 2 };
// Chroma subsampling of the source. Interleaved chroma (NV12, NV21) is 4:2:0 only; grey has
// no chroma planes (the output chroma is neutral).
enum { AMV_SUB_420 = 0, AMV_SUB_422 = 1, AMV_SUB_444 = 2, AMV_SUB_411 = 3, AMV_SUB_440 = 4, AMV_SUB_GRAY = 5 };

typedef struct {
    int width, height;        // stored luma size (odd sizes allowed; chroma planes round up)
    int bits;                 // sample bits, 8 to 12
    int sample_bytes;         // 1 (8-bit only) or 2
    int shift;                // right shift of 2-byte samples (P010: 6)
    int chroma;               // AMV_CHROMA_*
    int subsampling;          // AMV_SUB_* (0: 4:2:0)
    double src_x, src_y, src_w, src_h;   // source rectangle, stored luma pixels, frame lines
    int rotation;             // clockwise display rotation: 0, 90, 180, 270
    int dst_x, dst_y, dst_w, dst_h;      // destination in the upright output frame, all even
    int out_w, out_h;         // output frame size, even
    int full_range;           // source range: 0 limited, 1 full
    int matrix;               // AMV_MATRIX_*
    int transfer;             // AMV_TRANSFER_*
    double peak_nits;         // HDR source peak (1000 when unknown)
} AmvScaleConfig;

typedef struct {
    const uint8_t *y;         // first luma sample
    ptrdiff_t y_stride;       // bytes per luma row
    const uint8_t *u, *v;     // planar: U and V; NV12/NV21: u = first byte of the interleaved plane, v unused;
                              // grey: both unused (may be NULL)
    ptrdiff_t c_stride;       // bytes per chroma row
} AmvSourceFrame;

typedef struct AmvScaler AmvScaler;

// Precomputes weight tables and buffers. use_neon selects the NEON pass where built (ignored
// elsewhere). Returns NULL and sets *error (static text) for an invalid configuration.
AmvScaler *amv_scaler_open(const AmvScaleConfig *config, int use_neon, const char **error);

// Scales one picture into the output planes (Y full size, U and V half size), borders
// included. field: -1 progressive, 0 top field (even lines), 1 bottom field (odd lines).
// Returns 0, or -1 for a bad argument.
int amv_scale(AmvScaler *s, const AmvSourceFrame *in, int field, uint8_t *const out[3], const int out_stride[3]);

void amv_scaler_close(AmvScaler *s);

// 1 when this build has the NEON pass.
int amv_scale_has_neon(void);

// ---- For the check tool -------------------------------------------------------------------

// The grids after both passes (source orientation, 16-bit normalised: value << (16 - bits)):
// luma rows x cols, chroma rows / 2 x cols / 2 each (grey: neutral 32768). Valid after amv_scale.
void amv_scaler_grids(const AmvScaler *s, const uint16_t **y, const uint16_t **u, const uint16_t **v,
                      int *rows, int *cols);

// Runs only the final stage on caller-supplied grids (same layout as amv_scaler_grids).
void amv_scale_finish(AmvScaler *s, const uint16_t *gy, const uint16_t *gu, const uint16_t *gv,
                      uint8_t *const out[3], const int out_stride[3]);

#endif
