# Conversion engine

## Pipeline (default: CPU path)
1. Demux with FFmpeg (libavformat), for hardware and software decoding alike (Decode front ends).
2. Decode video into CPU memory, with a hardware `MediaCodec` decoder (`Image` planes) or with FFmpeg (Decoder rule).
3. Frame-rate conversion: each decoded frame is assigned the output slot nearest its timestamp. A frame landing in an already-filled slot is released without further work; an empty slot before a frame is filled by repeating the previous encoded frame.
4. Native code (NEON) reduces the frame straight to the output size in one pass: trim, area-average downscale, conversion to full-range BT.601, black borders (see `03-geometry.md` and Native downscale below). It reads the decoder's planes in place with their strides and writes the encoder's YUV 4:2:0 picture.
5. Encode with FFmpeg's AMV encoder through JNI.
6. Audio: decode, downmix to mono, resample to 22050 Hz, encode with FFmpeg's AMV ADPCM encoder. Downmix: the file's own downmix levels when it carries them (AC-3 and E-AC-3; FFmpeg 9.1 exports none for DTS); otherwise the ITU BS.775 downmix folded to mono (centre 0.707, front left and right 0.5 each, surrounds 0.354 each; in 7.1 each side and back surround 0.25), stereo as (L + R) / 2. LFE is dropped. The mix is not scaled down to rule out clipping (that would leave dialogue at about 30%); amvc's own peak limiter catches the rare peaks instead (Decode front ends).
7. Write interleaved chunks with amvc's own AMV muxer (see below).

Interlaced sources are not deinterlaced by a filter. Each field is a picture of its own with its own timestamp (twice the frame rate, e.g. 59.94 for 29.97i); step 4 reads only that field's lines, and step 3 keeps the field nearest each output slot. One field still has far more lines than the output (240 for DVD, 540 for 1080i, against at most 128), so nothing visible is lost and motion has no double image, and the downscale reads half the lines. Interlacing is taken from the flags: the stream's field order from the probe, and the per-frame flag where the software decoder supplies one; content is not analysed. Soft-telecined film (flagged progressive) is treated as progressive.

The downscale reads 8-bit and 10-bit planes. HDR sources (PQ or HLG transfer, BT.2020 colour) are always tone-mapped to SDR BT.709, with no option, after the downscale at output size, so the cost per frame is negligible: Y'CbCr to R'G'B', the source curve (PQ, or HLG with its system gamma for a 1000-nit display) to linear light, the BT.2390 EETF from the source peak (HDR10 metadata MaxCLL or mastering-display peak; 1000 nits when absent) to 100 nits, BT.2020 to BT.709 with gamut clipping, BT.709 curve, back to Y'CbCr. The curves are lookup tables. Dolby Vision with an HDR10 or HLG base layer is converted from that base layer; Dolby Vision without one (profile 5) stops with a message. Whether the result looks right on the player is UNVERIFIED (D07, E18).

Audio track: the job's preferred language (default English) wins: among tracks in that language, the one flagged default, otherwise the first. A file with a single audio track uses it whatever its language. When several tracks exist and none is in the preferred language (untagged tracks count as not matching), the choice goes to the preflight review (`06-batch-naming.md`), which offers the file's default track (or the first) as the suggested answer. Commentary and audio-description tracks (by their disposition flags) are never picked automatically. The Analyze screen can override the track per file, and the log records which track was used and why (language match, single track, review answer, manual pick).

The decoder for each source comes from the Decoder rule (v0.1) and later from auto-tune (below), unless the user's engine tuning or per-file override says otherwise (`11-profiles-tuning.md`).

## Decode front ends
Step 5; not built yet.
- **Probe.** FFmpeg (native) reads every source: streams, codec, profile, level, pixel format, size, pixel shape, rotation, field order, colour description, HDR peak, Dolby Vision profile, duration, bitrate, audio languages and disposition flags, cover art. It replaces the `MediaExtractor` probe.
- **Reading.** The video and audio readers each open the source themselves, with their own file descriptor (FFmpeg's `fd` protocol duplicates the descriptor, so two readers must not share one open file). One demuxer family gives one timeline and one seek for audio and video, hardware or software.
- **Video.** Both back ends offer the same operations: next frame with its timestamp, scale into the encoder (one field or the whole frame), seek, close. Hardware: FFmpeg packets go to `MediaCodec`, H.264 and HEVC through the `h264_mp4toannexb` and `hevc_mp4toannexb` bitstream filters; hardware decoding covers H.264, HEVC, VP8, VP9 and AV1 (AV1 packets as they are, UNVERIFIED). Software: decoded frames stay in native memory and feed `scale.c` directly. An interlaced frame yields two field pictures, the second half a frame duration later. A change of size, pixel format or pixel shape mid-file replans the downscale; the output frame size stays.
- **Audio.** The reader returns 22050 Hz mono 16-bit samples on the video's timeline (zero at the first video picture): gaps become silence, overlaps and audio before zero are trimmed. Chain: FFmpeg decoder, libswresample (the downmix matrix and the resample, in float), limiter, 16-bit. The limiter is amvc's own, since libavfilter is not built: about 5 ms look-ahead, ceiling -1 dBFS, release about 80 ms, gain exactly 1 below the ceiling.
- **Damage.** Both readers count decode errors for the damaged-source policy (`06-batch-naming.md`).
- **Checks.** CI runs a native check tool per ABI under qemu-user on generated files: probe fields, video frame hashes against the ffmpeg command line for bit-exact codecs, the downmix matrix, resampled length, the limiter, and the added pixel formats. The bench tab gains software decode, an audio-only mode and peak memory.

## Decoder rule
v0.1. Hardware means a vendor hardware `MediaCodec` decoder whose advertised capabilities cover the exact stream (codec, profile, level, size, bit depth); otherwise software. A hardware decoder that fails to open, fails, or gives no frame within 5 s is replaced by software. A per-file override beats the rule.

On the measured chip (Android hardware name `mt8168`, the Score 7T):

| Source | Decoder |
|---|---|
| 10-bit or more, not 4:2:0, AV1, codecs other than H.264, HEVC and VP9 | Software |
| 720p and below | Software |
| Above 720p, HEVC or VP9 | Hardware |
| Above 720p, H.264 at 0.04 bits per pixel per frame or more (about 2 Mbps at 1080p25) | Hardware |
| Above 720p, H.264 below that | Software |

The threshold, and everything above 1080p, are UNVERIFIED. Where the container gives no video bitrate it is estimated from file size and duration.

On every other device: hardware whenever it covers the stream, in H.264, HEVC, VP8, VP9 or AV1; otherwise software. 10-bit goes to hardware only on Android 13 (API 33) or later with 10-bit (P010) output; on older versions it is decoded in software. All of this is UNVERIFIED, since only the tablet has been measured. The timed trials of v0.2 replace both lists.

## Native downscale
`engine/src/main/cpp/scale.c` (no JNI; `NativeScaler` in `app.softfog.amvc.engine.scale` is the Kotlin side, and the software decode path will call the C directly). Kotlin plans once per job (`ScalePlan`): the source rectangle in stored luma pixels (trim and display rotation applied, `03-geometry.md`), the destination rectangle, rotation, bit depth, range and matrix. Per frame the caller passes the field (-1 progressive, 0 top, 1 bottom).
- Step 5 extends the input from 4:2:0 with even sides to 4:2:2, 4:4:4, 4:1:1, grey and odd sizes (not built yet). RGB and palette video is not converted: the file is set aside with a message.
- Input: Y plus planar (I420), NV12 or NV21 chroma, given by pointer and row stride; 1-byte samples or 2-byte samples shifted right (P010: 6; LSB-aligned 10-bit: 0), 8 to 12 bits. `NativeScaler` reads the layout from the decoder's `Image` (pixel stride and the U and V addresses) and honours its crop offset.
- Area average with exact edge coverage: per output pixel, every source pixel under its footprint, weighted by the covered fraction; weights are 14-bit fixed point summing exactly to one per output pixel. Pass 1 streams the source rows of each output row's footprint and accumulates them (NEON where built: 16 8-bit or 8 16-bit samples per step; interleaved chroma accumulates U and V together); pass 2 reduces the accumulated row horizontally into a 16-bit grid. Both passes work in source order, so rotation costs nothing extra: the final stage reads the small grids rotated. A field is every other stored line. Upscaling (tiny sources) falls out as box sampling.
- Final stage at output size: limited or full range of the source to full range (H.273 formulas), BT.709 and BT.2020 sources converted to BT.601 Y'CbCr (the player decodes its JPEG frames as BT.601; that it does is UNVERIFIED), HDR tone mapping, black borders (Y 0, chroma 128) and every output pixel rewritten each frame. Chroma siting (MPEG left-sited against JPEG centred) is ignored: the difference is a fraction of a source pixel inside a footprint of many.
- Tone mapping per luma pixel (with its block's chroma), chroma output as the mean of its four pixels: R'G'B' from the source matrix, the source curve to light through a table (PQ with the BT.2390 EETF folded in, from the source peak to 100 nits per channel in the PQ domain; HLG through its inverse OETF, the BT.2100 OOTF for a 1000-nit display with system gamma 1.2, then the same EETF from 1000 nits), BT.2020 to BT.709 primaries (BT.2087) with clipping, the inverse of BT.1886 (gamma 2.4) through a square-root-indexed table, BT.601 Y'CbCr.
- One thread per frame; slices only if the tablet bench shows the need. No pre-filter yet (`10-size-quality.md`).
- The check (`engine/src/test/native/check-scale.sh`, every CI run, also locally before CI): 48 scaling cases (1080p, 720p, DVD, 360p, a 64 x 48 upscale and a 160 x 90 picture with odd chroma field heights; 8-bit planar, NV12, NV21, P010 and LSB 10-bit; trim, fractional crop, every rotation, both fields) against a double-precision reference: grids within a quarter of an 8-bit step, output within 1. Value checks: limited black and white, full range unchanged, BT.709 red to BT.601 red, grey stays grey, PQ and HLG black and white, a PQ grey ramp monotonic and neutral; rotation orientation; borders. Per ABI under qemu-user the NDK build's NEON pass gives the same bytes as the scalar pass in all 48 cases (2026-11-28, both ABIs).
- Tablet speed: the bench tab's Native and Native + encode modes report milliseconds per frame for the scale and the encode (UNVERIFIED until run).

## Input coverage
The goal is maximum compatibility: any file that amvc's FFmpeg build can demux and decode converts, whatever its codec, bit depth, resolution or container (RGB and palette video excepted, Native downscale). The user will usually pick the cheapest available source (8-bit H.264 at 720p or 360p), but 1080p and 2160p 10-bit AV1 or HEVC, legacy formats (MPEG-2, Xvid, WMV, H.263, MJPEG) and odd files must work too, only slower. Audio-only files are out of scope (`06-batch-naming.md`). `12-test-media.md` lists the clips that check this.

## Optional GPU path
The decoder renders onto a GPU surface; a shader trims and area-averages (an N x N grid of bilinear taps per output pixel); only the small frame is read back. On the tablet it measured less than half the speed of the CPU path (see Measurements), so it is not the default. It stays available for devices where auto-tune finds it faster.

## Pipeline auto-tune
From v0.2; v0.1 uses the Decoder rule above. On first use of each source class (codec, bit depth, resolution band), the engine runs a short timed trial of each candidate pipeline and decoder, and caches the fastest in `device_profile`. The user can override the choice in engine tuning.

A hardware decoder is skipped without a trial when its advertised capabilities (profiles and levels, supported sizes) do not cover the source. Every trial has a first-frame deadline of a few seconds: on the tablet, a 10-bit stream given to a hardware decoder produces neither a frame nor an error. A decoder that fails to open or misses the deadline is recorded as unusable for that source class, so the trial is not repeated. On the tablet the expected winners differ by class (Measurements), which is why the choice is made per class and not once per device. A source class is codec, bit depth, resolution band and bitrate band (bits per pixel per frame): at 1080p H.264 the winner flips with bitrate (software at about 1 Mbps, hardware at 5 and 8 Mbps). Where the band edges lie is UNVERIFIED; two bands per resolution are assumed until more sources are measured.

## Software decoding
FFmpeg demuxes and decodes in software and feeds the same downscale and encoders. It is used when no hardware decoder handles the source (on the tablet: every 10-bit source, 2160p, AV1, and codecs without a hardware decoder such as WMV 1/2 and MJPEG; see `01-target-devices.md`), when a hardware decoder fails, and whenever auto-tune finds it faster. On the tablet, which path is faster depends on the source (see Measurements): software on all four cores wins by 1.5 to 4 times at 720p and below and on legacy codecs, and by about 1.2 times on 1080p H.264 at about 1 Mbps; the hardware decoder wins on 1080p HEVC (2.6 times), 1080p VP9 (1.2 times) and 1080p H.264 at release bitrates (1.3 times at 5 Mbps, 1.4 times for 8 Mbps broadcast 1080i). AV1 is decoded with dav1d, which ran twice as fast as Android's own software AV1 decoder. The measurements are from Termux's ffmpeg; whether amvc's own build decodes as fast is UNVERIFIED.

## Own AMV muxer
FFmpeg's AMV muxer writes the header first and the duration only at the end, and it cannot reopen a partial file. amvc therefore writes the container itself (a small, fixed format; `02-amv-format.md`), so a `.part` file can be truncated to a checkpoint and continued. FFmpeg supplies codecs, software decode and resampling only.

`AmvMuxer` (Kotlin, `app.softfog.amvc.engine.amv`) gives the same bytes as FFmpeg's muxer for the same packets, its padding included (D-050):
- `create` truncates the file and writes the header; `writeVideo` and `writeAudio` append chunks through a 64 KiB buffer; `finish` adds any final silent block, the pad byte and `AMV_END_`, patches the duration and forces the file to disk. The job supplies pairs; counters report silent blocks and repeated frames the muxer had to insert.
- Audio blocks must have exactly the block size for the frame rate (8 + samples / 2, rounded up); anything else is refused, since players crash on it (FFmpeg only warns).
- `checkpoint` is allowed only after a complete pair: it forces the data to disk and returns the byte offset, video frame and audio sample counts, padding counts and the offset of the last video chunk, for the job to store in the checkpoint row.
- `resume` checks that the file's header is the one the current profile gives with a zero duration (so a changed profile or a finished file is refused), that the file reaches the checkpoint, truncates it there, and rereads the last video chunk so a frame can still be repeated. A refusal sends the item to Restart.
- `AmvReader` reads the header and walks the chunks, stopping at the trailer or at the first cut-off or unknown chunk, and reports the end of the last complete pair; the tests use it, and so will the batch scan's partial detection (`05-resume-state.md`).
- The file is reached through a `FileChannel` (positional reads and writes), from the output's file descriptor on the device.

The check: CI's encoder step also has the test-only ffmpeg 9.1 (same source, `amv` muxer enabled only there) write six reference files under qemu-user: 160 x 128 at 25 fps (odd 449-byte blocks) and 30 fps, 320 x 256 at 25 fps, audio shorter than video (short last block, then silent blocks), video shorter than audio (repeated frames), and 61.5 s (minutes field). JVM tests remux each one's chunks and require identical bytes, and do the same with two crashes and resumes on the way; more tests cover padding, the trailer's pad byte, large packets, refused resumes and cut-off files. All passed against FFmpeg 9.1 in CI and, locally, against FFmpeg 6.1's muxer (2026-11-27).

## FFmpeg build
One build produced in CI containing only what amvc uses, linked statically into `libamvc.so` (`09-build-signing.md`): FFmpeg 9.1 and dav1d 1.5.5, pinned by SHA-256 in `engine/ffmpeg/versions.env`, under the LGPL. It holds libavcodec, libavformat, libavutil and libswresample. libswscale, libavfilter, libavdevice, networking and the command-line programs are left out: amvc's own downscale, pipeline and file handling replace them. Threading (pthreads), zlib and NEON assembly are on for both ABIs, and the build fails if any of them, the AMV encoders, dav1d or the LGPL license is missing. Beside the libraries, `build.sh` builds a test-only static `ffmpeg` program per ABI from the same source (raw input, `framemd5` output, the AMV encoders), the reference for the encoder check below; it is never shipped.

Components (`engine/ffmpeg/components.sh`):
- encoders: AMV video and IMA ADPCM AMV audio;
- video decoders: H.264 (8 and 10-bit), HEVC (8 and 10-bit), VP8, VP9 (profiles 0 and 2), AV1 through dav1d (FFmpeg's own AV1 decoder needs hardware acceleration), MPEG-1/2, MPEG-4 Part 2, MS-MPEG-4 v1-3 (DivX 3), H.263 and Sorenson H.263 (FLV), WMV 1/2/3, VC-1, MJPEG;
- audio decoders: AAC (including LATM), AC-3, E-AC-3, DTS, TrueHD/MLP, MP1, MP2, MP3, Vorbis, Opus, FLAC, ALAC, WMA 1/2/Pro, PCM (integer and float, A-law, mu-law, DVD and Blu-ray);
- demuxers: Matroska/WebM, MP4/MOV/3GP, AVI, ASF, MPEG-TS, MPEG-PS (VOB), Ogg, FLV, raw video streams (H.264, HEVC, MPEG-4, MPEG video, H.263, VC-1, MJPEG, IVF, AV1 OBU) and raw audio files (AAC/LOAS, AC-3, E-AC-3, DTS, TrueHD, MP3, FLAC, WAV, W64);
- bitstream filters (added in step 5): `h264_mp4toannexb`, `hevc_mp4toannexb`;
- protocols: file, fd (file descriptors from content URIs), pipe.

Size (2026-11-25): `libamvc.so` is 6.50 MB for armeabi-v7a and 6.85 MB for arm64-v8a after stripping. Native libraries are stored uncompressed and page-aligned in the APK, so Android loads them in place and extracts nothing at install; the APK grew from 2.01 MB to 15.37 MB, which is also what the app takes on the device. On the tablet the arm64-v8a copy is unused, so an armeabi-v7a-only APK is published beside the universal one (D-049): 8.52 MB against 15.40 MB on 2026-11-27, saving 6.88 MB (45%) of download and of storage on the device. Whether amvc's build decodes as fast as Termux's ffmpeg is UNVERIFIED (Software decoding). AMV is a frozen format, so the app has no FFmpeg updater; Settings shows build information only.

## Encoders
`engine/src/main/cpp/amv_encoders.c` wraps FFmpeg's `amv` and `adpcm_ima_amv` encoders with the settings the ffmpeg command line uses (`yuvj420p` full range, time base 1/fps; 22050 Hz mono, `block_size` = 22050 / fps). It has no JNI of its own, so the same file builds into the CI check tool; `AmvVideoEncoder` and `AmvAudioEncoder` (`app.softfog.amvc.engine.amv`) are the Kotlin side, one instance per thread.
- Video: the encoder owns one upright input picture (the encoder flips it), exposed to Kotlin as direct ByteBuffers over native memory and, from step 4, filled by the native downscale. Encoding copies the picture once inside libavcodec (30 KB at 160 x 128), so it can be refilled at once. The AMV encoder has no threading, so the core count cannot change its output.
- Audio: one block per call; only the last block may be short, and libavcodec pads it with silence. With an odd block (735 samples at 30 fps) the encoder drops each block's last sample, as the command line does.
- The forward DCT is chosen per CPU, as on the command line: plain C on armeabi-v7a (the tablet), NEON on arm64, SSE2 on x86. Video bytes therefore differ between architectures (every frame differed between armeabi-v7a and arm64 in the check); audio is identical. Both are valid for the player, and a job resumes only on the device that started it.

The check (`engine/ffmpeg/check-encoders.sh`, every CI run): per ABI, a static check tool built from the same module and libraries and a test-only static `ffmpeg` built from the same source run under qemu-user on synthetic input (gradients, fine checkerboard, noise, sharp bars; chirp, noise, silence, full-scale square wave, quiet sine), at 160 x 128 and 320 x 256, 25 and 30 fps, with audio ending in a short block. Every packet's size and MD5 must equal the command line's `framemd5`, both for the calibration script's `-q:v 3` and for default options: 16 comparisons, all identical on 2026-11-26. On the tablet's own CPU (2026-11-27, published check tools `amvc-encode-check-armeabi-v7a.tar.xz`), all 16 comparisons were identical against both the test-only ffmpeg and Termux's ffmpeg 9.1, so qemu-user matches the hardware and CI's check stands for the tablet.

## Device probing (first launch, cached, refreshed on app update)
- Codec list: name, type, hardware or software, supported profiles and levels, maximum concurrent instances, and performance points (API 29+).
- CPU core count, ABI, low-RAM flag, total memory.
- Thermal status, sampled while running.

## Concurrency
Conversion is limited by decoding, not encoding (see Measurements), and hardware decoding leaves most CPU cores idle. Throughput is therefore raised by running several files at once:
- extra hardware decoder instances, if the decoder block has spare capacity (UNVERIFIED);
- software decoders on the idle cores, in parallel with the hardware decoder (UNVERIFIED gain).

Measured on 720p H.264 (2026-11-21, see Measurements): one software decoder on all cores gave the highest total; two hardware decoders gave 49% more than one but still less than software alone, and every hardware plus software mix was slower than software alone (the hardware path's copy to CPU memory competes for CPU time and memory bandwidth). On 1080p HEVC, VP9 and H.264 at release bitrates, where one hardware decoder beats software alone, a hardware plus software mix may beat either; UNVERIFIED (`concurrency.fish` on clips D03, D05, D08).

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

The source is light (720p, about 1 Mbps, x264 with 2 reference frames), close to the best case for software decoding, whose cost grows with resolution and bitrate. Heavier sources are measured with the test clips (next table).

Decode only per test clip (`suite.fish`, first 10 s of each clip, 2026-11-22; D01-D04, D06, D09-D12 and E18 rerun 2026-11-23, rerun figures shown). "MediaCodec" is ffmpeg's `*_mediacodec` wrapper: the MediaTek hardware decoder, except for AV1, where Android hands it its own software decoder. "No frame" means a hang: no frame and no error in 30 s, and ffmpeg ignored TERM. Software figures repeated within 5% between runs, except D04 (16.1 fps in the first run, likely not yet idle or cool).

| Clip | Source | MediaCodec fps (x realtime) | Software fps, all cores (x realtime) |
|---|---|---|---|
| D01 | H.264, 640 x 360, 0.7 Mbps | 92.9 (3.9) | 251.1 (10.5) |
| D02 | H.264, 720p, 1 Mbps | 73.8 (3.1) | 112.8 (4.7) |
| D03 | H.264, 1080p, 5 Mbps | 54.8 (2.3) | 42.4 (1.8) |
| D04 | H.264 High 10, 1080p | no frame | 21.3 (0.9) |
| D05 | HEVC Main, 1080p | 56.6 (2.4) | 22 (0.9) |
| D06 | HEVC Main 10, 1080p | no frame | 16.7 (0.7) |
| D07 | HEVC Main 10 HDR10, 2160p | fails to open | 3.7 (0.2) |
| D08 | VP9 profile 0, 1080p | 52 (2.2) | 42.4 (1.8) |
| D09 | VP9 profile 2 (10-bit), 1080p | no frame | 33.5 (1.4) |
| D10 | AV1 8-bit, 1080p | 9 (0.4), Android software | 20.1 (0.8), dav1d |
| D11 | AV1 10-bit, 1080p | about 3, Android software (85 frames in 30 s) | 14.6 (0.6) |
| D12 | AV1 10-bit, 2160p | fails to open | 3.6 (0.2) |
| D13 | MPEG-2 DVD, 720 x 480 interlaced | 80.4 (2.7) | 296.4 (9.9) |
| D14 | Xvid, 640 x 352 | 101.1 (4) | 428.8 (17.2) |
| D15 | WMV 8, 640 x 360 | none | 242.3 (9.7) |
| D16 | H.263, 176 x 144 | none in ffmpeg | 439.8 (29.3) |
| D17 | MJPEG, 640 x 480 | none | 227.1 (7.6) |
| D18 | VP8, 640 x 360 | 96.9 (3.9) | 359.8 (14.4) |
| D19 | H.264 High, 1080i broadcast TS, 8 Mbps | 59.3 (2) | 42.8 (1.4) |
| E03 | H.264, 1440 x 1080 anamorphic, 1 Mbps | 66.7 (2.7) | 88.1 (3.5) |
| E04 | H.264, 1080p with baked-in letterbox, 1 Mbps | 58.5 (2.3) | 71.6 (2.9) |
| E05 | H.264, 1920 x 800, 1 Mbps | 67 (2.7) | 86.1 (3.4) |
| E07 | H.264, 854 x 480, 23.976 fps | 92.1 (3.8) | 201 (8.4) |
| E08 | H.264, 854 x 480, 59.94 fps | 111.5 (1.9) | 312.6 (5.2) |
| E18 | HEVC Main 10 HLG, 1080p, iPhone style | no frame | 14.7 (0.5) |
| E19-E29 | H.264, VP8 or MPEG-2 at 320 x 180 | 118-122 (4.8) | 486-593 (19-24) |

Audio decoded on every clip, for every codec in the set (AAC up to 7.1, AC-3, E-AC-3, DTS, TrueHD, FLAC 7.1 96 kHz, PCM 24-bit 96 kHz, Vorbis 5.1, MP2, MP3, Opus 7.1, ALAC). dav1d logs a notice at error level on 32-bit ARM that it lowers the frame-size limit; it is harmless and amvc's log treats it as information. Damaged clips: E30 (truncated) decodes up to the cut and reports the premature end; E31 (MP4 without its index) cannot be opened; E32 (garbage in the middle) decodes without a reported error.

Conclusions:
- The hardware decoder limits one stream to about 75-105 fps for 720p H.264 (3.1-4.3x realtime for 24 fps video), about 120 fps even at 320 x 180 (a fixed cost per frame), and 52-67 fps at 1080p. Software decoding on all cores reaches about 193 fps on the 720p file, decode only; full conversion with downscale and encode on the same cores is UNVERIFIED.
- Software decoding is faster at 720p and below, on every legacy codec and on low-bitrate 1080p H.264; the hardware decoder is faster on 1080p HEVC, VP9 and H.264 at release bitrates. Auto-tune per source class, with a bitrate band in the class, captures both.
- 10-bit and 2160p sources decode in software only. 1080p 10-bit runs at 0.5-0.7x realtime for H.264, HEVC and AV1 (VP9 profile 2: 1.4x), and 2160p at 0.2x: a one-hour 2160p file takes about five hours to decode alone. These convert, slowly, as D-025 intends.
- Encoding is not a bottleneck at either size.
- The original script with amvc's geometry runs at the hardware decoder's limit. A single-stream speed-up over it is available on light sources by decoding in software on all cores. The app's other gains come from resume, batch handling and fewer wasted frames on high-frame-rate sources.
- The GPU path, as implemented, stalls on the per-frame GPU round trip.
