# Conversion engine

## Pipeline (fast path)
1. Demux with `MediaExtractor`.
2. Decode video with a hardware `MediaCodec` decoder, rendering onto a GPU surface.
3. On the GPU: drop frames to the profile rate, scale, trim, pad (see `03-geometry.md`).
4. Read back only the small final frame (160 x 128 or 320 x 256) to the CPU.
5. Convert to full-range YUV 4:2:0 and encode with FFmpeg's AMV encoder through JNI.
6. Audio: decode, resample to 22050 Hz mono, encode with FFmpeg's AMV ADPCM encoder.
7. Write interleaved chunks with amvc's own AMV muxer (see below).

The hardware decoder chooses H.264, HEVC, VP8, VP9 or AV1 by what the device lists as supported. Full-size frames never pass through CPU memory.

## Software fallback
Used when no hardware decoder exists or one fails (for example 10-bit HEVC on the tablet). FFmpeg demuxes and decodes in software, scales with swscale, and feeds the same AMV encoders.

## Own AMV muxer
FFmpeg's AMV muxer writes the header first and the sizes and duration only at the end, and it cannot reopen a partial file. amvc therefore writes the container itself (a small, fixed format), so a `.part` file can be truncated to a checkpoint and continued. FFmpeg supplies codecs, software decode and resampling only.

## FFmpeg build
One minimal build produced in CI containing only the pieces above (AMV video and audio encoders, MJPEG pieces they need, software decoders for the supported inputs, swscale, swresample, and demuxers for the software fallback). AMV is a frozen format, so the app has no FFmpeg updater; Settings shows build information only.

## Device probing (first launch, cached, refreshed on app update)
- Codec list: name, type, hardware or software, supported profiles and levels, maximum concurrent instances, and performance points (API 29+).
- CPU core count, ABI, low-RAM flag, total memory.
- Thermal status, sampled while running.

## Concurrency
- Speed modes (Medium, Fast, Turbo) set upper limits on parallel files.
- Within the limit the engine adds one job at a time while total frames per second keeps rising, and backs off when it stops rising or thermal status worsens.
- Parallel decoders never exceed the device's reported maximum instances.

## Performance claim
That this pipeline is faster than the original ffmpeg-in-tmux script is UNVERIFIED. The first v0.1 task is a benchmark on the tablet comparing the two.
