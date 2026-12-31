# Conversion engine

## Pipeline (default: CPU path)
1. Demux with FFmpeg (libavformat), for hardware and software decoding alike (Decode front ends).
2. Decode video into CPU memory, with a hardware `MediaCodec` decoder (`Image` planes) or with FFmpeg (Decoder rule).
3. Frame-rate conversion (`FrameDecimator`): each decoded frame is assigned the output slot nearest its timestamp. A frame landing in an already-filled slot is released without further work; empty slots before a frame (a gap of up to 30 s) are filled by repeating the previous encoded frame, so real time is kept. A jump of more than 30 s either way is a discontinuity (timestamp reset, wraparound, damage): nothing is filled and the timeline re-anchors so the frame takes the next slot. The audio reader applies the same 30 s rule to the same timestamps, so the two stay in sync (D-068).
4. Native code (NEON) reduces the frame straight to the output size in one pass: trim, area-average downscale, conversion to full-range BT.601, black borders (see `03-geometry.md` and Native downscale below). It reads the decoder's planes in place with their strides and writes the encoder's YUV 4:2:0 picture.
5. Encode with FFmpeg's AMV encoder through JNI.
6. Audio: decode, downmix to mono, resample to 22050 Hz, encode with FFmpeg's AMV ADPCM encoder. Downmix: the file's own downmix levels when it carries them (AC-3 and E-AC-3; FFmpeg 9.1 exports none for DTS); otherwise the ITU BS.775 downmix folded to mono (centre 0.707, front left and right 0.5 each, surrounds 0.354 each; in 7.1 each side and back surround 0.25), stereo as (L + R) / 2. LFE is dropped. The mix is not scaled down to rule out clipping (that would leave dialogue at about 30%); amvc's own peak limiter catches the rare peaks instead (Decode front ends).
7. Write interleaved chunks with amvc's own AMV muxer (see below).

Interlaced sources are not deinterlaced by a filter. Each field is a picture of its own with its own timestamp (twice the frame rate, e.g. 59.94 for 29.97i); step 4 reads only that field's lines, and step 3 keeps the field nearest each output slot. One field still has far more lines than the output (240 for DVD, 540 for 1080i, against at most 128), so nothing visible is lost and motion has no double image, and the downscale reads half the lines. Interlacing is taken from the flags: the stream's field order from the probe, and the per-frame flag where the software decoder supplies one; content is not analysed. Soft-telecined film (flagged progressive) is treated as progressive.

The downscale reads 8-bit and 10-bit planes. HDR sources (PQ or HLG transfer, BT.2020 colour) are always tone-mapped to SDR BT.709, with no option, after the downscale at output size, so the cost per frame is negligible: Y'CbCr to R'G'B', the source curve (PQ, or HLG with its system gamma for a 1000-nit display) to linear light, the BT.2390 EETF from the source peak (HDR10 metadata MaxCLL or mastering-display peak; 1000 nits when absent) to 100 nits, BT.2020 to BT.709 with gamut clipping, BT.709 curve, back to Y'CbCr. The curves are lookup tables. Dolby Vision with an HDR10 or HLG base layer is converted from that base layer; Dolby Vision without one (profile 5) stops with a message. Whether the result looks right on the player is UNVERIFIED (D07, E18).

Audio track: the job's preferred language (default English) wins: among tracks in that language, the one flagged default, otherwise the first. A file with a single audio track uses it whatever its language. When several tracks exist and none is in the preferred language (untagged tracks count as not matching), the choice goes to the preflight review (`06-batch-naming.md`), which offers the file's default track (or the first) as the suggested answer. Commentary and audio-description tracks (by their disposition flags) are never picked automatically. The Analyze screen can override the track per file, and the log records which track was used and why (language match, single track, review answer, manual pick).

The decoder for each source comes from the Decoder rule (v0.1) and later from auto-tune (below), unless the user's engine tuning or per-file override says otherwise (`11-profiles-tuning.md`).

## Decode front ends
Step 5 (v0.0.7). Native side `engine/src/main/cpp/decode.c` (no JNI, so the CI check tool builds it too) with JNI in `media_jni.c`; Kotlin side in `app.softfog.amvc.engine.media`.
- **Probe.** FFmpeg (native, `SourceProbe`) reads every source: streams, codec, profile, level, pixel format (bit depth and chroma layout), size, pixel shape, rotation (display matrix, clockwise), field order, frame rate, colour description, HDR peak (MaxCLL, else the mastering peak), Dolby Vision profile and base-layer compatibility, duration, bitrate, file size, audio layout and rate, languages, titles and disposition flags (default, commentary, descriptions, cover art). It replaces the `MediaExtractor` probe. Unsupported video is named before decoding: RGB and palette video, other pixel layouts the downscale cannot read, and Dolby Vision profile 5.
- **Reading.** The video and audio readers each open the source themselves, with their own file descriptor (FFmpeg's `fd` protocol duplicates the descriptor, and a duplicate shares the file position, so two readers must not share one open file). One demuxer family gives one timeline and one seek for audio and video, hardware or software. Other streams are discarded at the demuxer. Demux errors are counted; 64 in a row end the stream.
- **Video.** `VideoSource` is the one interface of both back ends: next picture with its timestamp, scale into the encoder (one field or the whole frame), seek, close, decode errors.
  - Hardware (`HardwareVideoSource`): FFmpeg packets go to `MediaCodec`, H.264 and HEVC through the `h264_mp4toannexb` and `hevc_mp4toannexb` bitstream filters (which pass Annex B input through unchanged). The codec configuration comes from the filters: for H.264 the parameter sets split into `csd-0` (SPS) and `csd-1` (PPS), for HEVC all of them in `csd-0`, for AV1 the stream's own configuration record (AV1 packets as they are, UNVERIFIED); VP8 and VP9 need none. The input buffer is sized for 1.5 bytes per pixel up to 1080p (at least 1 MiB); a packet that does not fit hands over to software. Pictures are `Image` planes read in place by the native downscale, as in step 4. A packet without a timestamp gets the previous one plus a frame; output timestamps that do not increase are moved one frame past the last.
  - Software (`SoftwareVideoSource`): FFmpeg's decoder with frame and slice threads (one per core by default; HEVC after a seek: see Seeking); pictures stay in native memory and feed `scale.c` directly, its layout (bit depth, chroma subsampling, planar or semi-planar) read from the pixel format. Per picture: timestamp (best effort), duration, size, pixel shape, range, matrix and transfer where the stream states them, interlace and field-order flags, corrupt flag, and the HDR peak from the picture's own metadata (used when the container carries none).
  - `VideoFrontEnd` opens the back end the rule chose. A hardware decoder that cannot be set up, fails, gives no picture within 5 s of its first packet or stalls for 5 s is replaced by software, which seeks to the last picture given and drops pictures up to it; the reason is reported. An interlaced frame yields two field pictures, the second half a frame duration later; the per-frame flags of the software decoder decide (a frame not flagged interlaced is progressive, so soft-telecined film stays progressive), and hardware pictures, which carry no flags, follow the probe's field order. A change of size, pixel format or pixel shape mid-file replans the downscale (the replans are counted); the output frame size stays. Picture metadata absent from the decoder falls back to the probe, then to H.273 practice (BT.709 from 720 lines up, limited range, 1000-nit HDR peak).
  - Seeking (`amv_vr_seek`): decoding must start at a key picture shown at or before the target. MPEG-TS and MPEG-PS have no index and seek to any packet, MP4 and FLV seek by decoding time, AVI has no display times. So the reader looks for the key picture after each seek and goes back 0.5 s, 1 s, 2 s and so on until one fits or the file starts. Streams that never mark a key picture decode from the start. The pictures from the key picture to the target are decoded again and dropped by the job; in software, those no other picture refers to are skipped (`skip_frame` noref) up to 0.5 s before the target. Those that remain refer to each other, so frame threads would leave cores idle: when every picture parameter set of an HEVC stream has wavefronts and no tiles, the decoder is reopened with slice threads only, which share each picture's rows, and stays so to the end of the run (`decisions/20261231T0956Z-catch-up-by-rows-and-notification.md`). In that mode each seek reopens the decoder, because FFmpeg 9.1 keeps finished pictures through a flush. A decoder patches damage from neighbouring pictures, so an error between key picture and target repeats the way there with nothing skipped, and the pictures after the target are those of an uninterrupted run (checked in 19 files, E32 included).
- **Audio.** `AudioReader` returns 22050 Hz mono 16-bit samples on the video's timeline: sample 0 is at the first video picture. Chain: FFmpeg decoder, libswresample (the downmix matrix and the resample, in float), limiter, 16-bit. Placement: the first audio after the start (and after a seek) is placed exactly, so audio before zero is trimmed and a late start is filled with silence, however long. Afterwards timestamp jitter up to 20 ms is ignored (samples stay contiguous), a larger gap is filled with silence and a larger overlap is trimmed, both counted; a jump over 30 s is followed without filling (counted as a discontinuity), so a damaged or wrapping timestamp cannot add hours of silence; video uses the same rule (Pipeline, step 3). A change of rate, sample format or layout mid-stream drains the old resampler and builds a new one. The downmix matrix is chosen from the first frame's layout and the file's downmix levels (Pipeline, step 6); the report shows it per channel. The limiter is amvc's own, since libavfilter is not built: look-ahead 110 samples (5 ms), ceiling -1 dBFS, release time constant 80 ms; the gain follows the window minimum of the required gain down at once and is averaged over the look-ahead (a linear attack ending at the peak), so no sample exceeds the ceiling; the output equals the input bit for bit while nothing within the look-ahead is above the ceiling, and the gain returns to exactly 1 once its release is within -120 dB of unity. Counters: decode errors, gaps, overlaps, discontinuities, limited samples, peak before the limiter. Resume seeks by output sample (`seekToSample`, D-068): decoding restarts 500 ms earlier (rounded down to an output sample that falls exactly on an input sample, every 147 at 48 kHz, so the resampler restarts in phase) and that output is discarded, so the decoder's overlap, the resampler and the limiter have settled by the resume point. Placement on resume is by timestamp, so audio that had drifted within the 20 ms jitter tolerance before the checkpoint is placed back on its timestamps (a shift of at most 20 ms at the resume point).
  - A resume continues on the first run's samples: where the container's clock is coarse (1 ms in Matroska and WebM), the first frame after the seek moves to the nearest frame start of the first run, if within 1.5 ticks. A file whose timestamps drift slowly against its sound (under the 20 ms that are ignored) can still resume a few ms off.
- **Audio track.** `AudioTrackChooser` applies the rule in Pipeline (Audio track above); language codes are compared in their three-letter form (two-letter and bibliographic codes mapped).
- **Damage.** Both readers count decode errors (packets the decoder refuses, pictures flagged corrupt, demux errors) for the damaged-source policy (`06-batch-naming.md`).
- **Convert tab test.** `app/src/test/.../ConvertTabTest.kt` (every CI run, job `convert-tab`; a build is published only if it passes) drives the tab's view model in a simulated Android 10 (Robolectric) through the real worker, database, notification and native code to the finished file: ten scenarios with Pause, Resume, Cancel and Discard from the tab and the notification, waiting and failed items, an update's pause, an existing output, a folder that can't rename and a missing source. Locally: `engine/src/test/native/build-host-lib.sh OUT`, then `AMVC_HOST_LIB=OUT ./gradlew :app:testDebugUnitTest`; without the variable it is skipped. Not covered: hardware decoders, AV1, Android's job scheduling, process death.
- **Checks.** `engine/src/test/native/check-decode.sh` (every CI run, also locally) builds `decode_check.c` per ABI and runs it under qemu-user on files made by the host's ffmpeg: resuming at many points in six containers, video and audio against an uninterrupted decode; probe fields (rotation, pixel shape, language, chroma, bit depth, field order, PQ and BT.2020, RGB, AC-3 layout, MPEG-TS); software decoding of H.264 (4:2:0 with B-frames, 4:2:2 10-bit interlaced, 4:4:4 at 319 x 241, grey), HEVC (4:2:0, HDR10), VP9 profile 2 and AV1 with every picture's MD5 equal to the host ffmpeg's `framemd5`; MPEG-2 (interlaced, MPEG-TS) and MJPEG (4:2:2, odd 4:2:0) by picture count, since their inverse DCT differs per CPU; the HDR10 peak from in-stream metadata; Annex B parameter sets and packets for H.264 in MP4 and HEVC in Matroska; every layout through the downscale with NEON identical to scalar, and RGB refused; the downmix matrices (5.1, 7.1, 6.1, AC-3 levels); a centre-only 5.1 tone at the expected level; AC-3 using the file's levels; 10 s at 48 kHz giving exactly 220500 samples; a seek; a 1 s late start; trimming before the first picture; a 300 ms gap; a resume at output sample 77910 (106 blocks at 30 fps) with 500 ms of pre-roll giving the uninterrupted samples within 2 LSB for FLAC and AAC (D-068; on both ABIs, 2026-12-08: bit-identical, while without pre-roll 13 FLAC samples differed by up to 179 and 178 AAC samples by up to 2065, an audible click); full-scale stereo held at -1 dBFS; and the limiter on synthetic signals (unchanged below the ceiling, ceiling held, untouched before the attack, gain exactly 1 again after release, chunked processing identical). All passed on both ABIs (2026-12-03). The bench tab gains software decoding, an audio-only mode and peak memory (`07-ui.md`, Bench tab).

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

"720p and below" means at most 1280 x 720 pixels. The threshold is UNVERIFIED. The tablet advertises no hardware decoder for 2160p (8-bit H.264 and HEVC at 60 fps, 2026-12-04), so 2160p goes to software. Where the container gives no video bitrate it is estimated from file size and duration, less the audio streams' stated bitrates. Hardware decoders are matched to the stream through `MediaCodecInfo.isFormatSupported` with the size and, where FFmpeg's profile and level map onto MediaCodec's (H.264, HEVC main tier, VP9, AV1), the profile and level. `DecoderRule` (pure, JVM-tested) holds the decision; `DeviceDecoders` asks the device.

On every other device: hardware whenever it covers the stream, in H.264, HEVC, VP8, VP9 or AV1, and the stream is 4:2:0 (hardware pictures reach the downscale as 4:2:0); otherwise software. 10-bit goes to hardware only on Android 13 (API 33) or later with 10-bit (P010) output; on older versions it is decoded in software. All of this is UNVERIFIED, since only the tablet has been measured. The timed trials of v0.2 replace both lists.

## Native downscale
`engine/src/main/cpp/scale.c` (no JNI; `NativeScaler` in `app.softfog.amvc.engine.scale` is the Kotlin side, and the software decode path will call the C directly). Kotlin plans once per job (`ScalePlan`): the source rectangle in stored luma pixels (trim and display rotation applied, `03-geometry.md`), the destination rectangle, rotation, bit depth, range and matrix. Per frame the caller passes the field (-1 progressive, 0 top, 1 bottom).
- Input layouts: 4:2:0 (planar, NV12, NV21), and from software decoders 4:2:2, 4:4:4, 4:1:1, 4:4:0 and grey (planar), at any size including odd ones (chroma planes round up). Grey gives neutral chroma. RGB and palette video is not converted: the file is set aside with a message.
- Input: Y plus planar (I420), NV12 or NV21 chroma, given by pointer and row stride; 1-byte samples or 2-byte samples shifted right (P010: 6; LSB-aligned 10-bit: 0), 8 to 12 bits. `NativeScaler` reads the layout from the decoder's `Image` (pixel stride and the U and V addresses) and honours its crop offset.
- Area average with exact edge coverage: per output pixel, every source pixel under its footprint, weighted by the covered fraction; weights are 14-bit fixed point summing exactly to one per output pixel. Pass 1 streams the source rows of each output row's footprint and accumulates them (NEON where built: 16 8-bit or 8 16-bit samples per step; interleaved chroma accumulates U and V together); pass 2 reduces the accumulated row horizontally into a 16-bit grid. Both passes work in source order, so rotation costs nothing extra: the final stage reads the small grids rotated. A field is every other stored line. Upscaling (tiny sources) falls out as box sampling.
- Final stage at output size: limited or full range of the source to full range (H.273 formulas), BT.709 and BT.2020 sources converted to BT.601 Y'CbCr (the player decodes its JPEG frames as BT.601; that it does is UNVERIFIED), HDR tone mapping, black borders (Y 0, chroma 128) and every output pixel rewritten each frame. Chroma siting (MPEG left-sited against JPEG centred) is ignored: the difference is a fraction of a source pixel inside a footprint of many.
- Tone mapping per luma pixel (with its block's chroma), chroma output as the mean of its four pixels: R'G'B' from the source matrix, the source curve to light through a table (PQ with the BT.2390 EETF folded in, from the source peak to 100 nits per channel in the PQ domain; HLG through its inverse OETF, the BT.2100 OOTF for a 1000-nit display with system gamma 1.2, then the same EETF from 1000 nits), BT.2020 to BT.709 primaries (BT.2087) with clipping, the inverse of BT.1886 (gamma 2.4) through a square-root-indexed table, BT.601 Y'CbCr.
- One thread per frame; slices only if the tablet bench shows the need. No pre-filter yet (`10-size-quality.md`).
- The check (`engine/src/test/native/check-scale.sh`, every CI run, also locally before CI): 96 scaling cases (1080p, 720p, DVD, 360p, a 64 x 48 upscale and a 160 x 90 picture with odd chroma field heights; 8-bit planar, NV12, NV21, P010 and LSB 10-bit; 4:2:2 10-bit, 4:4:4, 4:1:1, 4:4:0 and grey; odd sizes 719 x 405 4:2:0, 853 x 481 12-bit 4:2:2 and 177 x 145 4:1:1; trim, fractional crop, every rotation, both fields) against a double-precision reference: grids within a quarter of an 8-bit step, output within 1. Value checks: limited black and white, full range unchanged, BT.709 red to BT.601 red, grey stays grey, PQ and HLG black and white, a PQ grey ramp monotonic and neutral; rotation orientation; borders. Per ABI under qemu-user the NDK build's NEON pass gives the same bytes as the scalar pass in all 96 cases (2026-12-03, both ABIs).
- Tablet speed (v0.0.6 bench, 2026-11-28, Measurements): 3.15-3.28 ms per frame for 720p and 5.98-6.39 ms for 1080p (NEON), encoding 1.26-1.35 ms per frame at 160 x 128. With one picture kept per output slot at 25 fps that is well inside the 40 ms of real time per frame, and the hardware decoder stays the limit.

## Input coverage
The goal is maximum compatibility: any file that amvc's FFmpeg build can demux and decode converts, whatever its codec, bit depth, resolution or container (RGB and palette video excepted, Native downscale). The user will usually pick the cheapest available source (8-bit H.264 at 720p or 360p), but 1080p and 2160p 10-bit AV1 or HEVC, legacy formats (MPEG-2, Xvid, WMV, H.263, MJPEG) and odd files must work too, only slower. Audio-only files are out of scope (`06-batch-naming.md`). `12-test-media.md` lists the clips that check this.

## Optional GPU path
The decoder renders onto a GPU surface; a shader trims and area-averages (an N x N grid of bilinear taps per output pixel); only the small frame is read back. On the tablet it measured less than half the speed of the CPU path (see Measurements), so it is not the default. It stays available for devices where auto-tune finds it faster.

## Pipeline auto-tune
From v0.2; v0.1 uses the Decoder rule above. On first use of each source class (codec, bit depth, resolution band), the engine runs a short timed trial of each candidate pipeline and decoder, and caches the fastest in `device_profile`. The user can override the choice in engine tuning.

A hardware decoder is skipped without a trial when its advertised capabilities (profiles and levels, supported sizes) do not cover the source. Every trial has a first-frame deadline of a few seconds: on the tablet, a 10-bit stream given to a hardware decoder through ffmpeg's wrapper produced neither a frame nor an error (amvc's own path gets an `IllegalStateException` instead and hands over at once, 2026-12-04). A decoder that fails to open or misses the deadline is recorded as unusable for that source class, so the trial is not repeated. On the tablet the expected winners differ by class (Measurements), which is why the choice is made per class and not once per device. A source class is codec, bit depth, resolution band and bitrate band (bits per pixel per frame): at 1080p H.264 the winner flips with bitrate (software at about 1 Mbps, hardware at 5 and 8 Mbps). Where the band edges lie is UNVERIFIED; two bands per resolution are assumed until more sources are measured.

## Software decoding
FFmpeg demuxes and decodes in software and feeds the same downscale and encoders. It is used when no hardware decoder handles the source (on the tablet: every 10-bit source, 2160p, AV1, and codecs without a hardware decoder such as WMV 1/2 and MJPEG; see `01-target-devices.md`), when a hardware decoder fails, and whenever auto-tune finds it faster. On the tablet, which path is faster depends on the source (see Measurements): software on all four cores wins by 1.5 to 4 times at 720p and below and on legacy codecs, and by about 1.2 times on 1080p H.264 at about 1 Mbps; the hardware decoder wins on 1080p HEVC (2.6 times), 1080p VP9 (1.2 times) and 1080p H.264 at release bitrates (1.3 times at 5 Mbps, 1.4 times for 8 Mbps broadcast 1080i). AV1 is decoded with dav1d, which ran twice as fast as Android's own software AV1 decoder. These measurements are from Termux's ffmpeg; amvc's own build decodes as fast or faster (app bench v0.0.8, Measurements).

## Own AMV muxer
FFmpeg's AMV muxer writes the header first and the duration only at the end, and it cannot reopen a partial file. amvc therefore writes the container itself (a small, fixed format; `02-amv-format.md`), so a `.part` file can be truncated to a checkpoint and continued. FFmpeg supplies codecs, software decode and resampling only.

`AmvMuxer` (Kotlin, `app.softfog.amvc.engine.amv`) gives the same bytes as FFmpeg's muxer for the same packets, its padding included (D-050):
- `create` truncates the file and writes the header; `writeVideo` and `writeAudio` append chunks through a 64 KiB buffer; `finish` adds any final silent block, the pad byte and `AMV_END_`, patches the duration and forces the file to disk. The job supplies pairs; counters report silent blocks and repeated frames the muxer had to insert.
- Audio blocks must have exactly the block size for the frame rate (8 + samples / 2, rounded up); anything else is refused, since players crash on it (FFmpeg only warns).
- `checkpoint` is allowed only after a complete pair: it forces the data to disk and returns the byte offset, video frame and audio sample counts, padding counts and the offset of the last video chunk, for the job to store in the checkpoint row.
- `resume` checks that the file's header is the one the current profile gives with a zero duration (so a changed profile or a finished file is refused), that the file reaches the checkpoint, truncates it there, and rereads the last video chunk so a frame can still be repeated. A refusal sends the item to Restart.
- `AmvReader` reads the header and walks the chunks, stopping at the trailer or at the first cut-off or unknown chunk, and reports the end of the last complete pair; the tests use it, and so will the batch scan's partial detection (`05-resume-state.md`).
- The file is reached through `RandomAccessIo` (positional read and write, size, a real ftruncate, fdatasync): `FdIo` on the output's file descriptor on the device (`android.system.Os`), since a stream's channel over a descriptor is read-only or write-only and resume needs both; `ChannelIo` over a `FileChannel` in tests (D-068).

The check: CI's encoder step also has the test-only ffmpeg 9.1 (same source, `amv` muxer enabled only there) write six reference files under qemu-user: 160 x 128 at 25 fps (odd 449-byte blocks) and 30 fps, 320 x 256 at 25 fps, audio shorter than video (short last block, then silent blocks), video shorter than audio (repeated frames), and 61.5 s (minutes field). JVM tests remux each one's chunks and require identical bytes, and do the same with two crashes and resumes on the way; more tests cover padding, the trailer's pad byte, large packets, refused resumes and cut-off files. All passed against FFmpeg 9.1 in CI and, locally, against FFmpeg 6.1's muxer (2026-11-27).

## Job
v0.1 step 6 (D-068). `ConvertJob` (`app.softfog.amvc.engine.job`) converts one source into one `.part` file, from the start or from a checkpoint, and has no Android service code: it works through small interfaces (video input, audio input, the two encoders, the output file, the checkpoint store, a stop signal), so JVM tests run it with fakes. The app runs it in a WorkManager worker promoted to a foreground service (`05-resume-state.md`, Android execution).
- **Loop**, one thread: next picture, damage policy, decimator; an emitted picture first writes its repeats (the previous JPEG again, each with its audio block), then is scaled, encoded and written, followed by exactly one audio block (`samplesPerBlock` samples, encoded). A decode-ahead thread is added only if the tablet shows the job below decode-only speed.
- **Ends**: when audio ends first the muxer inserts silent blocks; when video ends first the remaining audio is written with repeated frames (the muxer's rule), up to the probed duration plus 1 s. A source without audio gets silent blocks throughout.
- **Checkpoint** every 5 s of output (125 pairs at 25 fps): after a complete pair the muxer forces the data to disk, then the checkpoint row is written (`05-resume-state.md`), then free space is checked.
- **Damage**: under Convert what is readable a corrupt picture is dropped (the decimator repeats the previous one) and audio gaps are already silent; the item finishes as done with warnings when there were decode errors or the output ends more than 1 s short of the probed duration. Under Set aside the first counted error stops the item, deletes the `.part` and marks it needs attention. Errors before the first clean picture (recordings cut mid-stream start with frames whose references were cut off) are logged but do not count as damage under either policy.
- **Resume**: the muxer reopens the `.part` at the checkpoint, video and audio seek back (`05-resume-state.md`, Resume) and the job continues the same timeline; JVM tests check that output stopped and resumed at many points, or cut off after a crash and resumed from the last checkpoint, is byte-identical to an uninterrupted run (with deterministic fakes for decoders and encoders). On the device the ADPCM encoder starts afresh at the resume block: each block header carries the predictor and step index, so players decode it, and the step size re-adapts within about a millisecond.
- **Stop reasons**: pause, cancel (the same stop; the item keeps its `.part` and offers Resume or Discard), storage full, the system's foreground-service time limit, an update install, set aside, done.
- **Progress** (every picture, published at most 4 times a second): output frames of the expected total, elapsed, speed (EWMA), bytes written against the projection, decoder (hardware or software), counters.

## FFmpeg build
One build produced in CI containing only what amvc uses, linked statically into `libamvc.so` (`09-build-signing.md`): FFmpeg 9.1 and dav1d 1.5.5, pinned by SHA-256 in `engine/ffmpeg/versions.env`, under the LGPL. It holds libavcodec, libavformat, libavutil and libswresample. libswscale, libavfilter, libavdevice, networking and the command-line programs are left out: amvc's own downscale, pipeline and file handling replace them. Threading (pthreads), zlib and NEON assembly are on for both ABIs, and the build fails if any of them, the AMV encoders, dav1d or the LGPL license is missing. Beside the libraries, `build.sh` builds a test-only static `ffmpeg` program per ABI from the same source (raw input, `framemd5` output, the AMV encoders), the reference for the encoder check below; it is never shipped.

Components (`engine/ffmpeg/components.sh`):
- encoders: AMV video and IMA ADPCM AMV audio;
- video decoders: H.264 (8 and 10-bit), HEVC (8 and 10-bit), VP8, VP9 (profiles 0 and 2), AV1 through dav1d (FFmpeg's own AV1 decoder needs hardware acceleration), MPEG-1/2, MPEG-4 Part 2, MS-MPEG-4 v1-3 (DivX 3), H.263 and Sorenson H.263 (FLV), WMV 1/2/3, VC-1, MJPEG;
- audio decoders: AAC (including LATM), AC-3, E-AC-3, DTS, TrueHD/MLP, MP1, MP2, MP3, Vorbis, Opus, FLAC, ALAC, WMA 1/2/Pro, PCM (integer and float, A-law, mu-law, DVD and Blu-ray);
- demuxers: Matroska/WebM, MP4/MOV/3GP, AVI, ASF, MPEG-TS, MPEG-PS (VOB), Ogg, FLV, raw video streams (H.264, HEVC, MPEG-4, MPEG video, H.263, VC-1, MJPEG, IVF, AV1 OBU) and raw audio files (AAC/LOAS, AC-3, E-AC-3, DTS, TrueHD, MP3, FLAC, WAV, W64);
- bitstream filters: `h264_mp4toannexb`, `hevc_mp4toannexb` (for MediaCodec);
- protocols: file, fd (file descriptors from content URIs), pipe.

Size (2026-11-25): `libamvc.so` is 6.50 MB for armeabi-v7a and 6.85 MB for arm64-v8a after stripping. Native libraries are stored uncompressed and page-aligned in the APK, so Android loads them in place and extracts nothing at install; the APK grew from 2.01 MB to 15.37 MB, which is also what the app takes on the device. On the tablet the arm64-v8a copy is unused, so an armeabi-v7a-only APK is published beside the universal one (D-049): 8.52 MB against 15.40 MB on 2026-11-27, saving 6.88 MB (45%) of download and of storage on the device. With the step 5 front ends and bitstream filters (v0.0.7, 2026-12-03) the armeabi-v7a APK is 8.65 MB (+0.11 MB) and the universal one 15.61 MB. amvc's build decodes as fast as Termux's ffmpeg or faster (Measurements, v0.0.8). AMV is a frozen format, so the app has no FFmpeg updater; Settings shows build information only.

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

App bench, v0.0.6 (2026-11-28): the tablet's MediaTek hardware decoder through MediaExtractor (the step 4 path), the native downscale to 160 x 128 at 25 fps (128 x 90 picture, sides trimmed 20%), whole 30 s clips. Native + encode adds the AMV encoder.

| Clip | Mode | Decoded fps | x realtime | Scale ms/frame | Encode ms/frame | KB/frame | Cores busy |
|---|---|---|---|---|---|---|---|
| D02 H.264 720p, 1 Mbps | Native | 102.2 | 4.26 | 3.28 | | | 1.23 |
| D02 | Native + encode | 107.5 | 4.48 | 3.15 | 1.26 | 1.93 | 1.09 |
| D03 H.264 1080p, 5 Mbps | Native | 75.7 | 3.15 | 6.16 | | | 0.95 |
| D03 | Native + encode | 73.6 | 3.07 | 6.39 | 1.35 | 1.98 | 1.03 |
| D05 HEVC 1080p | Native | 75.5 | 3.15 | 6.17 | | | 0.88 |
| D05 | Native + encode | 76.1 | 3.17 | 5.98 | 1.35 | 1.93 | 0.97 |

Encoding costs no measurable throughput: Native and Native + encode differ within run-to-run noise. The hardware decoder sets the pace (about 75 fps at 1080p H.264 and HEVC, 102-108 fps at 720p), the downscale and encoder keep about one of four cores busy. Whole-clip hardware rates are higher than `suite.fish`'s 10 s figures through ffmpeg's wrapper (54.8 and 56.6 fps at 1080p). Thermal state stayed "none".

App bench, v0.0.8 (2026-12-04, built-in plan `step5`, 31 runs in 12 min, thermal state "none" throughout, no decode errors): the step 5 front ends. FFmpeg demuxes every source; hardware decoders are fed its packets. Downscale to 160 x 128 at 25 fps (128 x 90 picture, sides trimmed 20%). "Decoded fps" counts source frames; the output keeps one picture per 25 fps slot.

Decoder rule, whole 30 s clips (Native, then Native + encode):

| Clip | Decoder | Decoded fps | x realtime | Scale ms/frame | Encode ms/frame | KB/frame | Cores busy |
|---|---|---|---|---|---|---|---|
| D02 H.264 720p, 1 Mbps | software (rule) | 110.1 / 112.6 | 4.59 / 4.69 | 3.12 / 3.11 | 1.33 | 1.93 | 3.45 / 3.39 |
| D03 H.264 1080p, 5 Mbps | hardware | 69.9 / 74.8 | 2.91 / 3.11 | 6.31 / 6.18 | 1.35 | 1.98 | 1.41 / 1.24 |
| D05 HEVC 1080p | hardware | 76.4 / 74.0 | 3.18 / 3.08 | 6.27 / 6.62 | 1.35 | 1.93 | 0.95 / 1.05 |
| D08 VP9 1080p | hardware | 74.4 / 77.8 | 3.10 / 3.24 | 6.46 / 6.05 | 1.38 | 1.93 | 0.92 / 0.99 |
| D19 H.264 1080i TS, 8 Mbps | hardware | 77.1 / 77.4 | 2.57 / 2.58 | 4.95 / 4.74 | 1.44 | 2.02 | 0.78 / 0.85 |

FFmpeg software forced (Native, first 30 s; D04 and D06 also with the hardware decoder forced, whole clip), against `suite.fish`'s software column:

| Clip | Decoded fps | x realtime | Scale ms/frame | Cores busy | suite.fish |
|---|---|---|---|---|---|
| D02 | 118.8 | 4.95 | 3.14 | 3.37 | 112.8 |
| D03 | 44.8 | 1.87 | 6.22 | 3.46 | 42.4 |
| D04 (hardware forced, fallback) | 21.6 | 0.90 | 10.62 | 3.49 | 21.3 |
| D05 | 22.9 | 0.95 | 5.56 | 2.78 | 22 |
| D06 / with fallback | 15.6 / 14.9 | 0.65 / 0.62 | 9.23 / 9.28 | 3.04 / 2.99 | 16.7 |
| D07 HDR10 2160p | 3.7 | 0.15 | 30.07 | 3.65 | 3.7 |
| D08 | 43.0 | 1.79 | 5.84 | 3.17 | 42.4 |
| D10 AV1 | 23.0 | 0.96 | 6.29 | 2.33 | 20.1 |
| D11 AV1 10-bit | 16.2 | 0.68 | 11.03 | 2.31 | 14.6 |
| D12 AV1 10-bit 2160p | 4.3 | 0.18 | 34.28 | 2.58 | 3.6 |

Jellyfin test clips (H.264 and HEVC High/Main 8-bit, 60 fps, 1797 source frames to 749 output frames; not in the repository):

| Clip | Mode | Decoder | Decoded fps | x realtime | Scale ms/frame | KB/frame | Cores busy |
|---|---|---|---|---|---|---|---|
| 1080p AVC 20 Mbps | Native + encode | hardware (rule) | 73.6 | 1.23 | 7.17 | 2.97 | 1.00 |
| 1080p AVC 20 Mbps | Native | software (forced) | 75.8 | 1.26 | 5.43 | | 3.61 |
| 2160p AVC 40 Mbps | Native + encode | software (no hardware advertised) | 17.1 | 0.28 | 22.36 | 2.97 | 3.65 |
| 2160p HEVC 40 Mbps | Native + encode | software (no hardware advertised) | 12.4 | 0.21 | 21.55 | 2.97 | 3.70 |

Audio only, E20-E25 (DTS 5.1, TrueHD 5.1, FLAC 7.1 96 kHz, PCM 24-bit 96 kHz, Vorbis 5.1, MP2): 8.4x (FLAC 7.1) to 39.1x realtime, 1.3-1.8 cores busy, peak before the limiter -5.5 to -6.9 dBFS, limiter active on 0% of samples, no timeline gaps or overlaps.

Peak resident memory (the app's peak since it started, not per run): 109-118 MiB through the hardware runs, 169-188 MiB with 1080p 10-bit software, 403 MiB with 2160p HEVC 10-bit (D07), 462 MiB overall. Two runs started with memory still held: sw-D08 at 392 MiB right after D07, and au-E20 at 449 MiB right after D12; the next runs started at 80-91 MiB.

Findings:
- Feeding the MediaTek decoders FFmpeg's packets costs nothing against MediaExtractor (D03 69.9-74.8 against 73.6-75.7 fps, D05 74.0-76.4 against 75.5-76.1, v0.0.6). D02 was not run on hardware, since the rule picks software for it.
- amvc's FFmpeg and dav1d build decodes as fast as Termux's ffmpeg or faster (within 5%, AV1 10-20% faster); D06 (7% lower) is within D04/D06's known run-to-run spread.
- With 10-bit input amvc's hardware path gets an `IllegalStateException` and hands over to software at once (D04, D06); the 5 s first-frame deadline was not exercised.
- 1080p H.264 at 20 Mbps and 60 fps: hardware (73.6 fps) and software (75.8 fps) decode at the same rate, but hardware uses one core against 3.6. Software is faster on this clip than on D03 at 5 Mbps, so content matters as much as bitrate; the rule's threshold stays.
- 2160p 8-bit at 40 Mbps converts at 0.2-0.3x realtime; the downscale takes 21-34 ms per 2160p frame, 9-15% of the time per frame at those rates.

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
- The hardware decoder limits one stream to about 75-105 fps for 720p H.264 (3.1-4.3x realtime for 24 fps video), about 120 fps even at 320 x 180 (a fixed cost per frame), and 52-67 fps at 1080p. Software decoding on all cores reaches about 193 fps on the 720p file, decode only. Full conversion with software decoding, downscale and encode on the same cores runs at 112.6 fps on D02 (v0.0.8), 5-10% above the hardware path, using 3.4 cores against about 1.1.
- Software decoding is faster at 720p and below, on every legacy codec and on low-bitrate 1080p H.264; the hardware decoder is faster on 1080p HEVC, VP9 and H.264 at release bitrates. Auto-tune per source class, with a bitrate band in the class, captures both.
- 10-bit and 2160p sources decode in software only. 1080p 10-bit runs at 0.5-0.7x realtime for H.264, HEVC and AV1 (VP9 profile 2: 1.4x), and 2160p at 0.2x: a one-hour 2160p file takes about five hours to decode alone. These convert, slowly, as D-025 intends.
- Encoding is not a bottleneck at either size.
- The original script with amvc's geometry runs at the hardware decoder's limit. A single-stream speed-up over it is available on light sources by decoding in software on all cores. The app's other gains come from resume, batch handling and fewer wasted frames on high-frame-rate sources.
- The GPU path, as implemented, stalls on the per-frame GPU round trip.

Whole conversions, v0.0.11 run 53 (2026-12-25 UTC, built-in plan `step6`, 65 runs in 13 min, thermal state "none" throughout): 62 runs as expected. All 49 convertible clips gave complete files, E11, E12 and E31 were refused, E30 and E32 finished with warnings. Three resumed files differed (D13, D19, E32; fixed since, `decisions/`).

| Clip | Decoder | Output fps | x realtime | Peak memory |
|---|---|---|---|---|
| D01 H.264 360p | software | 194 | 7.8 | 120 MiB |
| D02 H.264 720p | software | 106 | 4.2 | 135 MiB |
| D03 H.264 1080p | hardware | 71 | 2.8 | 157 MiB |
| D04 H.264 10-bit 1080p | software | 24 | 0.95 | 193 MiB |
| D05 HEVC 1080p | hardware | 78 | 3.1 | 143 MiB |
| D06 HEVC 10-bit 1080p | software | 15.5 | 0.62 | 207 MiB |
| D07 HEVC 10-bit 2160p | software | 3.7 | 0.15 | 417 MiB |
| D08 VP9 1080p | hardware | 76 | 3.0 | 221 MiB |
| D09 VP9 10-bit 1080p | software | 30 | 1.2 | 130 MiB |
| D10 AV1 1080p | software | 27 | 1.1 | 143 MiB |
| D11 AV1 10-bit 1080p | software | 18 | 0.71 | 200 MiB |
| D12 AV1 10-bit 2160p | software | 4.5 | 0.18 | 404 MiB |
| D13 MPEG-2 480i | software | 106 | 4.2 | 86 MiB |
| D19 H.264 1080i | hardware | 64 | 2.6 | 103 MiB |

- Checkpoints: a forced write takes 3 to 12 ms on average, at worst 43 ms; under 0.6% of the time on every conversion of 5 s or more (the database row is not included).
- Memory: a software decoder's memory is still resident when its job ends (411 MiB after D07) and goes back within the next run (221 MiB at the start of D08, 88 at its end); after 65 runs the app was at 95 MiB, so nothing leaks. Peaks include what the run before left behind (D08 after D07).
- Size: 2.0 to 2.5 KB per frame with sound on the D clips, 2.2 to 3.2 on the E clips.
- Audio: resumed sound differed by at most 3 of 32768 levels with AC-3 and AAC (decoder state); with Opus it was 1 ms off, fixed since.

Resumes after the fix, v0.0.11 run 54 (2026-12-27 UTC, built-in plan `resume`, 12 runs in 2 min): video identical in all six resumed files (D03, D08, D13, D14, D19, E32), and D19 stayed on the hardware decoder. Differing audio blocks: Opus 1 of 750 (224 before), Xvid's file 0, D19 10; AC-3 341 and E-AC-3 220, whose decoders add noise from their own state (at most 3 levels, measured on a PC). rs-D13 still ended with warnings: a seek in MPEG-PS lands inside an AC-3 frame, and its cut-off rest counted as a decode error at each resume; up to two errors before the first frame after a seek are no longer counted. Three interruptions cost 2 s (software) to 9 s (hardware decoder, D19) on a 30 s clip.
