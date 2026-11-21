# Conversion engine

## Pipeline (default: CPU path)
1. Demux with `MediaExtractor`.
2. Decode video with a hardware `MediaCodec` decoder into CPU memory (`Image` planes, flexible YUV 4:2:0).
3. Frame-rate conversion: each decoded frame is assigned the output slot nearest its timestamp. A frame landing in an already-filled slot is released without further work; an empty slot before a frame is filled by repeating the previous encoded frame.
4. Native code (NEON) reduces the frame straight to the output size in one pass: trim, area-average downscale, optional pre-filter, black borders (see `03-geometry.md`). It reads the decoder's planes with their strides and writes YUV 4:2:0 for the encoder, so no colour conversion is needed.
5. Encode with FFmpeg's AMV encoder through JNI.
6. Audio: decode, resample to 22050 Hz mono, encode with FFmpeg's AMV ADPCM encoder.
7. Write interleaved chunks with amvc's own AMV muxer (see below).

The decoder for each source is chosen per source class by auto-tune (below) from what the device lists for the codec, hardware or software, unless the user's engine tuning says otherwise (`11-profiles-tuning.md`).

## Input coverage
The goal is maximum compatibility: any file that amvc's FFmpeg build can demux and decode converts, whatever its codec, bit depth, resolution or container. The user will usually pick the cheapest available source (8-bit H.264 at 720p or 360p), but 1080p and 2160p 10-bit AV1 or HEVC, legacy formats (MPEG-2, Xvid, WMV, H.263, MJPEG) and odd files must work too, only slower. `12-test-media.md` lists the clips that check this.

## Optional GPU path
The decoder renders onto a GPU surface; a shader trims and area-averages (an N x N grid of bilinear taps per output pixel); only the small frame is read back. On the tablet it measured less than half the speed of the CPU path (see Measurements), so it is not the default. It stays available for devices where auto-tune finds it faster.

## Pipeline auto-tune
On first use of each source class (codec, bit depth, resolution band), the engine runs a short timed trial of each candidate pipeline and decoder, and caches the fastest in `device_profile`. The user can override the choice in engine tuning.

## Software decoding
FFmpeg demuxes and decodes in software and feeds the same downscale and encoders. It is used when no hardware decoder exists for the codec or profile (on the tablet: AV1, 10-bit H.264, 10-bit HEVC; see `01-target-devices.md`), when a hardware decoder fails, and whenever auto-tune finds it faster. On the tablet, software H.264 decoding on all four cores ran twice as fast as the hardware decoder on 720p H.264 (see Measurements). Whether software stays ahead at 1080p, at higher bitrates and for HEVC is UNVERIFIED; `tools/bench/suite.fish` measures it per test clip.

## Own AMV muxer
FFmpeg's AMV muxer writes the header first and the sizes and duration only at the end, and it cannot reopen a partial file. amvc therefore writes the container itself (a small, fixed format), so a `.part` file can be truncated to a checkpoint and continued. FFmpeg supplies codecs, software decode and resampling only.

## FFmpeg build
One build produced in CI containing only what amvc uses: the AMV video and audio encoders and the MJPEG pieces they need, swresample, and software decoders and demuxers for the whole input range (`12-test-media.md`):
- video: H.264 (8 and 10-bit), HEVC (8 and 10-bit), VP8, VP9 (profiles 0 and 2), AV1 through dav1d (FFmpeg's own AV1 decoder needs hardware acceleration), MPEG-1/2, MPEG-4 Part 2, H.263, WMV 1/2/3, VC-1, MJPEG;
- audio: AAC, AC-3, E-AC-3, DTS, TrueHD, MP3, MP2, Vorbis, Opus, FLAC, ALAC, WMA, PCM;
- containers: Matroska/WebM, MP4/MOV/3GP, AVI, ASF, MPEG-TS, MPEG-PS (VOB), Ogg, FLV, raw audio files.
The size this adds to the APK is UNVERIFIED. AMV is a frozen format, so the app has no FFmpeg updater; Settings shows build information only.

## Device probing (first launch, cached, refreshed on app update)
- Codec list: name, type, hardware or software, supported profiles and levels, maximum concurrent instances, and performance points (API 29+).
- CPU core count, ABI, low-RAM flag, total memory.
- Thermal status, sampled while running.

## Concurrency
Conversion is limited by decoding, not encoding (see Measurements), and hardware decoding leaves most CPU cores idle. Throughput is therefore raised by running several files at once:
- extra hardware decoder instances, if the decoder block has spare capacity (UNVERIFIED);
- software decoders on the idle cores, in parallel with the hardware decoder (UNVERIFIED gain).

Measured on 720p H.264 (2026-11-21, see Measurements): one software decoder on all cores gave the highest total; two hardware decoders gave 49% more than one but still less than software alone, and every hardware plus software mix was slower than software alone (the hardware path's copy to CPU memory competes for CPU time and memory bandwidth). Whether this holds for heavier sources is UNVERIFIED.

Speed modes (Medium, Fast, Turbo) set upper limits. Within them the engine adds one job at a time while total frames per second keeps rising, and backs off when it stops rising or thermal status worsens. Parallel hardware decoders never exceed the device's reported maximum instances. `tools/bench/concurrency.fish` measures what the device gains from each combination.

## Measurements (tablet)
Single stream, 2026-11-20. Source: 720p H.264, 24 fps, 30:39. 60 s app runs, 30 s Termux runs.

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

Decode only through Termux ffmpeg, several streams at once (`concurrency.fish`, 20 s per test, 2026-11-21). Same source.

| Test | fps per stream | Total fps | x realtime |
|---|---|---|---|
| hardware x1 | 94.5 | 94.5 | 3.94 |
| software x1, all cores | 193.1 | 193.1 | 8.04 |
| software x1, 2 threads | 117.4 | 117.4 | 4.89 |
| hardware x2 | 77 + 70.3 | 140.5 | 5.86 |
| hardware + software (3 threads) | 65.4 + 101.3 | 130.9 | 5.46 |
| hardware x2 + software (2 threads) | 46 + 45.7 + 45.1 | 135.3 | 5.64 |

The source is light (720p, about 1 Mbps, x264 with 2 reference frames), close to the best case for software decoding, whose cost grows with resolution and bitrate. Heavier sources are measured with the test clips.

Conclusions:
- The hardware decoder limits one stream to about 95-105 fps for 720p H.264 (about 4.3x realtime for 24 fps video). Software decoding on all cores reaches about 193 fps on the same file, decode only; full conversion with downscale and encode on the same cores is UNVERIFIED.
- Encoding is not a bottleneck at either size.
- The original script with amvc's geometry runs at the hardware decoder's limit. A single-stream speed-up over it is available on light sources by decoding in software on all cores. The app's other gains come from resume, batch handling and fewer wasted frames on high-frame-rate sources.
- The GPU path, as implemented, stalls on the per-frame GPU round trip.
