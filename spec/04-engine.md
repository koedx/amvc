# Conversion engine

## Pipeline (default: CPU path)
1. Demux with `MediaExtractor`.
2. Decode video with a hardware `MediaCodec` decoder into CPU memory (`Image` planes, flexible YUV 4:2:0).
3. Frame-rate conversion: each decoded frame is assigned the output slot nearest its timestamp. A frame landing in an already-filled slot is released without further work; an empty slot before a frame is filled by repeating the previous encoded frame.
4. Native code (NEON) reduces the frame straight to the output size in one pass: trim, area-average downscale, optional pre-filter, black borders (see `03-geometry.md`). It reads the decoder's planes with their strides and writes YUV 4:2:0 for the encoder, so no colour conversion is needed.
5. Encode with FFmpeg's AMV encoder through JNI.
6. Audio: decode, resample to 22050 Hz mono, encode with FFmpeg's AMV ADPCM encoder.
7. Write interleaved chunks with amvc's own AMV muxer (see below).

The hardware decoder is chosen from what the device lists for the source codec (H.264, HEVC, VP8, VP9, AV1), unless the user's engine tuning says otherwise (`11-profiles-tuning.md`).

## Optional GPU path
The decoder renders onto a GPU surface; a shader trims and area-averages (an N x N grid of bilinear taps per output pixel); only the small frame is read back. On the tablet it measured less than half the speed of the CPU path (see Measurements), so it is not the default. It stays available for devices where auto-tune finds it faster.

## Pipeline auto-tune
On first use of each source class (codec, bit depth, resolution band), the engine runs a short timed trial of each candidate pipeline and decoder, and caches the fastest in `device_profile`. The user can override the choice in engine tuning.

## Software fallback
Used when no hardware decoder exists or one fails (for example 10-bit HEVC on the tablet). FFmpeg demuxes and decodes in software and feeds the same downscale and encoders.

## Own AMV muxer
FFmpeg's AMV muxer writes the header first and the sizes and duration only at the end, and it cannot reopen a partial file. amvc therefore writes the container itself (a small, fixed format), so a `.part` file can be truncated to a checkpoint and continued. FFmpeg supplies codecs, software decode and resampling only.

## FFmpeg build
One minimal build produced in CI containing only the pieces above (AMV video and audio encoders, MJPEG pieces they need, software decoders for the supported inputs, swresample, and demuxers for the software fallback). AMV is a frozen format, so the app has no FFmpeg updater; Settings shows build information only.

## Device probing (first launch, cached, refreshed on app update)
- Codec list: name, type, hardware or software, supported profiles and levels, maximum concurrent instances, and performance points (API 29+).
- CPU core count, ABI, low-RAM flag, total memory.
- Thermal status, sampled while running.

## Concurrency
Conversion is limited by decoding, not encoding (see Measurements), and hardware decoding leaves most CPU cores idle. Throughput is therefore raised by running several files at once:
- extra hardware decoder instances, if the decoder block has spare capacity (UNVERIFIED);
- software decoders on the idle cores, in parallel with the hardware decoder (UNVERIFIED gain).

Speed modes (Medium, Fast, Turbo) set upper limits. Within them the engine adds one job at a time while total frames per second keeps rising, and backs off when it stops rising or thermal status worsens. Parallel hardware decoders never exceed the device's reported maximum instances. `tools/bench/concurrency.fish` measures what the device gains from each combination.

## Measurements (tablet, 2026-11-20)
Source: 720p H.264, 24 fps, 30:39. 60 s app runs, 30 s Termux runs.

| Test | fps | x realtime | Cores busy |
|---|---|---|---|
| App: MediaCodec decode + CPU copy | 107 | 4.46 | 0.68 |
| App: MediaCodec decode + GPU path to 160x128 | 47 | 1.97 | 0.72 |
| ffmpeg: decode only (MediaCodec) | 103 | 4.3 | 0.59 |
| ffmpeg: original script command (320 wide) | 96 | 3.85 | 2.11 |
| ffmpeg: original + `fps=25` first | 95 | 3.82 | 2.15 |
| ffmpeg: amvc geometry 160x128 in software, full encode | 108 | 4.31 | 1.78 |
| ffmpeg: AMV encode only, 160x128 | 886 | 35.4 | 3 |
| ffmpeg: AMV encode only, 320x256 | 246 | 9.85 | 2.48 |

Conclusions:
- One stream is limited by the hardware decoder at about 105 fps for 720p H.264 (about 4.3x realtime for 24 fps video, about 7 minutes per 30-minute episode).
- Encoding is not a bottleneck at either size.
- The original script with amvc's geometry already runs at that limit, so a single-stream speed-up over the script is not available on this tablet. The app's gains come from parallel files, resume, batch handling and fewer wasted frames on high-frame-rate sources.
- The GPU path, as implemented, stalls on the per-frame GPU round trip.
