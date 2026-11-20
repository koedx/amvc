# AMV format requirements

Source: FFmpeg `libavformat/amvenc.c`, `libavcodec/mjpegenc.c`, `libavcodec/adpcmenc.c`, read 2026-11-19.

## Container
- A fixed, non-standard subset of AVI: `RIFF 'AMV '` with `hdrl`, a `LIST movi`, no index.
- Several size fields are deliberately written as 0 because some players break when they are correct.
- Exactly two streams: video first, audio second.
- Chunks are strictly interleaved video, audio, video, audio. Two videos or two audios in a row can crash players.
- Video frame sizes may vary. Audio block sizes must not.
- Maximum video frame rate is 63 fps.
- The file ends with the trailer `AMV_END_`. The duration (seconds, minutes, hours) is patched into the header only at finish, so a file missing the trailer and holding a zero duration is unfinished.

## Video
- Motion-JPEG: every frame is an independent JPEG (all-intra, so every frame boundary is a valid cut point).
- JPEG frames carry only the start marker, with no tables in the header; the player has fixed tables.
- Pixel format `yuvj420p` (full-range 4:2:0).
- Frames are stored upside-down. FFmpeg's AMV encoder performs the flip itself, so frames are supplied upright.
- Width and height are multiples of 16 in every profile, so FFmpeg's strict-height check never triggers.

## Audio
- IMA ADPCM (AMV variant), 22050 Hz, mono.
- One audio block per video frame. Samples per block = 22050 x frame duration (882 at 25 fps, 735 at 30 fps); 22050 must divide evenly by it.
- Block layout: 8-byte header (16-bit predictor, 8-bit step index, one zero byte, 32-bit sample count) followed by the packed 4-bit samples, `8 + ceil(samples / 2)` bytes in all.
- Every block carries its own decoder state, so decoding can start at any block boundary.
- If audio is shorter than video the player pads with silence; if video is shorter, the last frame repeats.
