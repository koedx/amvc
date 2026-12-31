// Decode front ends (spec/04-engine.md, Decode front ends): FFmpeg probes and demuxes every
// source; video is either handed out as packets for a hardware MediaCodec decoder (H.264 and
// HEVC in Annex B) or decoded in software here; audio is always decoded here and returned as
// 22050 Hz mono 16-bit samples on the video's timeline. No JNI here, so the same file builds
// into the CI check tool; JNI entry points are in media_jni.c.
//
// Every reader opens the source through its own file descriptor (FFmpeg's fd protocol
// duplicates it, and a duplicate shares the file position, so readers must not share one).
// Timestamps are microseconds on the container's timeline.
#ifndef AMVC_DECODE_H
#define AMVC_DECODE_H

#include <stddef.h>
#include <stdint.h>

#include "scale.h"

struct AVChannelLayout;
struct AVDownmixInfo;

// ---- Probe ----------------------------------------------------------------------------------

// Reads the source behind fd (or path, when fd < 0) and returns its description as key=value
// lines (malloc'd; free with amv_free), or NULL with *err set to an AVERROR code.
// Keys: format, duration_us, start_us, bitrate, streams, then per stream "s<N>.<key>":
// type, codec, profile, profile_id, level, width, height, sar, pix_fmt, bits, chroma,
// field_order, fps, color_range, color_space, color_primaries, color_trc, hdr_peak,
// rotation, dovi_profile, dovi_compat, bitrate, duration_us, frames, channels, layout,
// sample_rate, disposition, language, title, extradata.
char *amv_probe(int fd, const char *path, int *err);
void amv_free(void *p);

// ---- Video reader ---------------------------------------------------------------------------

enum { AMV_VR_PACKETS = 0, AMV_VR_SOFTWARE = 1 };

// Frame flags (AmvFrameInfo.flags) and packet flags.
enum {
    AMV_FRAME_INTERLACED = 1, AMV_FRAME_TOP_FIRST = 2, AMV_FRAME_CORRUPT = 4, AMV_FRAME_KEY = 8,
};

typedef struct {
    int64_t pts_us;           // presentation time
    int64_t duration_us;      // 0 when unknown
    int width, height;        // picture size as decoded (cropping applied)
    int sar_num, sar_den;     // sample aspect ratio (1:1 when unknown)
    int bits, sample_bytes, shift;
    int chroma;               // AMV_CHROMA_*
    int subsampling;          // AMV_SUB_*; -1: RGB, palette or another layout the downscale cannot read
    int full_range;           // 1 full, 0 limited, -1 when the stream does not say
    int matrix;               // AMV_MATRIX_*, -1 when the stream does not say
    int transfer;             // AMV_TRANSFER_*, -1 when the stream does not say
    int flags;                // AMV_FRAME_*
    int peak_nits;            // HDR peak from the picture's own metadata (MaxCLL or mastering), 0 if none
} AmvFrameInfo;

typedef struct AmvVideoReader AmvVideoReader;

// Opens video stream `stream` (or the first video stream, if -1) of fd/path. mode: packets
// for a hardware decoder, or software decoding with `threads` threads (0: one per core).
int amv_vr_open(AmvVideoReader **r, int fd, const char *path, int stream, int mode, int threads);

// Packets mode: codec configuration as the hardware decoder wants it (Annex B parameter sets
// for H.264 and HEVC, the stream's own for the others); may be empty.
const uint8_t *amv_vr_extradata(const AmvVideoReader *r, int *size);

// Packets mode: copies the next packet into dst. Returns 0, AVERROR_EOF at the end,
// AVERROR(ENOSPC) when capacity is too small (*size is then the size needed and the packet
// is kept for the next call), or another AVERROR. *flags: AMV_FRAME_KEY.
int amv_vr_next_packet(AmvVideoReader *r, uint8_t *dst, int capacity, int *size, int64_t *pts_us, int *flags);

// Software mode: decodes the next picture. Returns 0, AVERROR_EOF, or another AVERROR.
int amv_vr_next_frame(AmvVideoReader *r, AmvFrameInfo *info);

// Software mode: scales the current picture with `plan`, whose layout fields (bits,
// sample_bytes, shift, chroma, subsampling) are taken from the picture. Tables are rebuilt
// only when the configuration changes. Returns 0, or -1 with *error set.
int amv_vr_scale(AmvVideoReader *r, const AmvScaleConfig *plan, int use_neon, int field,
                 uint8_t *const out[3], const int out_stride[3], const char **error);

// Software mode: the current picture's planes (for the check tool).
int amv_vr_planes(const AmvVideoReader *r, const uint8_t *planes[4], const int **linesizes, int *pix_fmt);

// Continues from a key frame shown at or before us, in any container; the caller drops pictures
// before its target.
int amv_vr_seek(AmvVideoReader *r, int64_t us);
// After a seek: whether the threads decode one picture together (HEVC with wavefronts), not one each.
int amv_vr_shares_pictures(const AmvVideoReader *r);

// Decode errors so far (failed packets, corrupt pictures, demux errors).
int64_t amv_vr_errors(const AmvVideoReader *r);

// Threads the software decoder runs (0 in packets mode).
int amv_vr_threads(const AmvVideoReader *r);

void amv_vr_close(AmvVideoReader **r);

// ---- Audio reader ---------------------------------------------------------------------------

#define AMV_AUDIO_RATE 22050

typedef struct AmvAudioReader AmvAudioReader;

// Opens audio stream `stream` (or the first audio stream, if -1). Output sample 0 is at
// origin_us (the first video picture): audio before it is trimmed, a late start becomes silence.
int amv_ar_open(AmvAudioReader **r, int fd, const char *path, int stream, int64_t origin_us);

// Up to max samples (22050 Hz mono, 16-bit). Returns the count, 0 at the end, or an AVERROR.
int amv_ar_read(AmvAudioReader *r, int16_t *dst, int max);

// Continues from us (on the source timeline): the next sample read is output sample
// round((us - origin_us) * 22050 / 1e6).
int amv_ar_seek(AmvAudioReader *r, int64_t us);

// Continues so that the next sample read is output sample `sample` (sample-exact). Decoding
// restarts about `preroll` samples earlier and that output is discarded, so the decoder (MDCT
// overlap), the resampler and the limiter have settled by `sample` (D-068).
int amv_ar_seek_sample(AmvAudioReader *r, int64_t sample, int64_t preroll);

typedef struct {
    int64_t decode_errors;     // failed packets and demux errors
    int64_t gaps, gap_samples; // timestamp gaps filled with silence (input samples)
    int64_t overlaps, overlap_samples; // overlapping audio trimmed (input samples)
    int64_t discontinuities;   // timestamp jumps over 30 s, followed without filling
    int64_t limited_samples;   // output samples the limiter turned down
    int64_t output_samples;
    float peak_in;             // largest absolute sample before the limiter (1.0 = full scale)
} AmvAudioStats;

void amv_ar_stats(const AmvAudioReader *r, AmvAudioStats *stats);

// The downmix used: "<layout> -> mono: <channel> <coefficient> ...", plus its source.
const char *amv_ar_downmix(const AmvAudioReader *r);

void amv_ar_close(AmvAudioReader **r);

// ---- Building blocks (for the check tool) -----------------------------------------------------

// Mono downmix coefficients for layout (one per channel, in layout order), using the file's
// own levels from dm when given (AC-3 and E-AC-3), otherwise the ITU BS.775 levels. Returns
// the channel count, or -1 when there are more than max.
int amv_downmix_coeffs(const struct AVChannelLayout *layout, const struct AVDownmixInfo *dm, double *coeffs, int max);

// Peak limiter: look-ahead about 5 ms, ceiling -1 dBFS, release about 80 ms, gain exactly 1
// while nothing within the look-ahead window exceeds the ceiling. Output lags input by
// amv_limiter_delay() samples; flush emits the rest.
typedef struct AmvLimiter AmvLimiter;
AmvLimiter *amv_limiter_new(int rate);
int amv_limiter_delay(const AmvLimiter *l);
// Processes n samples; writes up to n delayed samples to out and returns how many.
int amv_limiter_process(AmvLimiter *l, const float *in, int n, float *out);
// Writes the delayed tail (amv_limiter_delay() samples at most) and returns how many.
int amv_limiter_flush(AmvLimiter *l, float *out);
int64_t amv_limiter_limited(const AmvLimiter *l);
void amv_limiter_free(AmvLimiter **l);

#define AMV_LIMITER_CEILING 0.8912509381337456   // -1 dBFS

#endif
