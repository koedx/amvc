// AMV video and audio encoding through FFmpeg's `amv` and `adpcm_ima_amv` encoders.
// Plain C with no JNI, so the same code also builds into the CI check tool
// (engine/src/test/native/amv_encode_check.c). Each encoder is for one thread.
// Functions returning int give 0 or a byte count on success, a negative AVERROR on failure.
#ifndef AMVC_AMV_ENCODERS_H
#define AMVC_AMV_ENCODERS_H

#include <stddef.h>
#include <stdint.h>

#define AMV_AUDIO_RATE 22050

typedef struct AmvVideoEncoder AmvVideoEncoder;
typedef struct AmvAudioEncoder AmvAudioEncoder;

// Video: width and height are multiples of 16, fps 1..63 (spec/02-amv-format.md).
// The encoder owns one YUV 4:2:0 full-range input picture. The caller fills its planes
// upright (the encoder flips) and calls amv_video_encode, which copies the picture,
// so the planes may be refilled as soon as it returns.
int amv_video_open(AmvVideoEncoder **out, int width, int height, int fps);
uint8_t *amv_video_plane(AmvVideoEncoder *enc, int plane, int *stride); // 0 = Y, 1 = U, 2 = V
int amv_video_max_packet(const AmvVideoEncoder *enc);
int amv_video_encode(AmvVideoEncoder *enc, uint8_t *dst, int capacity); // returns packet size
void amv_video_close(AmvVideoEncoder **enc);

// Audio: mono 16-bit PCM at 22050 Hz, samples_per_block = 22050 / fps.
// Every block holds samples_per_block samples except the last, which may be shorter and
// is padded with silence; after a short block the encoder accepts no more input.
int amv_audio_open(AmvAudioEncoder **out, int samples_per_block);
int amv_audio_block_bytes(const AmvAudioEncoder *enc);
int amv_audio_encode(AmvAudioEncoder *enc, const int16_t *pcm, int count, uint8_t *dst, int capacity);
void amv_audio_close(AmvAudioEncoder **enc);

// FFmpeg's message for an error code.
void amv_error_string(int err, char *buf, size_t size);

#endif
