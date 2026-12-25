# Decision log

Closed at D-072. Newer decisions are one file each in `decisions/`; the numbers here stay valid citations.

Each entry: what, why, what it supersedes. Entries are never edited afterwards; a later decision supersedes an earlier one.

## D-001 · 2026-11-19
What: Build a native Android AMV converter app, optimized for the Keefe Score 7T tablet, adapting to other hosts.
Why: Replace the ffmpeg-in-tmux Termux script with a resumable, batch-capable app.
Supersedes: nothing.

## D-002 · 2026-11-19
What: Hybrid engine: hardware MediaCodec decode with GPU scaling, FFmpeg for the AMV encoders and software fallback.
Why: Android has no hardware AMV encoder; the speed gain comes from zero-copy decode and scaling, as in the Compressor app (which uses Media3 for H.265/AV1 output).
Supersedes: nothing.

## D-003 · 2026-11-19
What: Resume by checkpointing a single `.part` file (about every 5 seconds), not by chunk files.
Why: AMV is all-intra, so every frame boundary is a cut point; chunking would only add disk use and a stitching pass.
Supersedes: nothing.

## D-004 · 2026-11-19
What: Storage access via All files access; ship `armeabi-v7a` and `arm64-v8a` in one APK; repo name `amvc`; phased plan v0.1 to v0.4.
Why: User choices on the open questions.
Supersedes: nothing.

## D-005 · 2026-11-19
What: Drop the original fallback filter. One geometry rule with a fixed frame and fixed visible window; the player's left-edge offset is kept.
Why: The fallback produced a different, odd-width size and masked a geometry failure on narrow sources. The player is a Clip Sport with Ruizu firmware, whose frame is wider than its 128 x 128 panel.
Supersedes: the two-filter chain in the original `setup_sh_v2` script.

## D-006 · 2026-11-19
What: Offer both a native 160 x 128 profile and a 2x 320 x 256 profile; default native pending a device test.
Why: Native is about four times less work and smaller output; 2x may look smoother.
Supersedes: nothing.

## D-007 · 2026-11-19
What: Partially converted outputs found during a batch scan are paired with their sources and resumed automatically when checks pass.
Why: User requirement ("do the right thing").
Supersedes: nothing.

## D-008 · 2026-11-19
What: amvc uses its own new signing keystore, not InExact's.
Why: One leaked key would compromise both apps, a shared certificate links the covert app to a public one, and shared signatures allow signature-level trust between apps.
Supersedes: nothing.

## D-009 · 2026-11-19
What: Pre-sampling is optional (Off / Auto / Always) with a per-job Start now.
Why: User wants to start immediately and let the estimate settle during the run.
Supersedes: nothing.

## D-010 · 2026-11-20
What: Write the AMV container with amvc's own muxer rather than FFmpeg's; the AMV encoders stay FFmpeg's.
Why: FFmpeg's AMV muxer cannot reopen a partial file, which resume requires. The format is small and fixed.
Supersedes: the earlier plan implying FFmpeg would also do the muxing.

## D-011 · 2026-11-20
What: FFmpeg's AMV encoder flips frames itself, so frames are supplied upright; no GPU flip.
Why: `amv_encode_picture` flips the picture internally.
Supersedes: the earlier statement that the upside-down flip would come free from the GPU readback.

## D-012 · 2026-11-20
What: Use stable Material 3 (1.4.x) only; defer Expressive APIs until stable. minSdk 29.
Why: Expressive APIs are in pre-release; minSdk 29 matches the tablet and the performance-point API.
Supersedes: the earlier plan to use Expressive components where they help.

## D-013 · 2026-11-20
What: Force write-ahead logging in Room.
Why: Automatic mode would pick the slower classic journal on the low-RAM tablet; checkpoint writes are frequent while the UI reads.
Supersedes: nothing.

## D-014 · 2026-11-20
What: Benchmark before building the engine: an in-app decode benchmark (GPU path vs CPU copy, any decoder) plus a Termux script timing the original ffmpeg command, its variants and AMV encode alone.
Why: The speed advantage of the planned pipeline is the main unverified claim the design rests on.
Supersedes: nothing.

## D-015 · 2026-11-20
What: Two Gradle modules: `:app` (UI) and `:engine` (all conversion code, later the native code). Package `io.github.koedx.amvc`.
Why: Keeps Android UI and the native/media code isolated and lets pure logic be unit-tested on the JVM.
Supersedes: nothing.

## D-016 · 2026-11-20
What: GPU downscale in one pass averaging an N x N grid of bilinear taps per output pixel.
Why: Plain bilinear at ratios like 1920 to 128 skips most source pixels and aliases; one pass avoids an intermediate texture.
Supersedes: nothing.

## D-017 · 2026-11-20
What: Frame-rate conversion assigns each frame to its nearest output slot, drops frames landing in a filled slot before rendering, and repeats the previous frame for empty slots.
Why: Decided from the current timestamp alone, so dropped frames cost no GPU work, and repeats are cheap in AMV.
Supersedes: nothing.

## D-018 · 2026-11-20
What: Calibration clips are generated in CI (Pillow + ffmpeg) and published on a `calibration` pre-release; APKs from `main` go to a rolling `dev` pre-release; release builds use R8.
Why: Lets the user test on the player and tablet before the engine exists, and keeps the APK small.
Supersedes: the "built-in" calibration clip as the only delivery route.

## D-019 · 2026-11-20
What: No quantizer-based quality slider. Size is controlled by profile size, frame rate and a GPU pre-filter, offered as three presets (Best, Balanced, Small) with a floor of 15 fps and a light-filter cap, plus estimated size shown per choice.
Why: FFmpeg's AMV encoder produced identical output for every quality option tried; AMV carries no quantization tables. Audio is a fixed 40 MB/h, so only the video share can shrink.
Supersedes: the assumption that a quality/size slider could drive the encoder's quantizer.

## D-020 · 2026-11-20
What: Treat native 160 x 128 as about 4 times less encode and GPU work and about half the file size of 2x.
Why: Measured output of the 2x calibration clip is about 2.2 times the native clip, not 4 times.
Supersedes: the size claim in D-006 (the work claim stands).

## D-021 · 2026-11-20
What: Application id and package `app.softfog.amvc` (engine namespace `app.softfog.amvc.engine`); app version 0.0.2.
Why: The user's chosen namespace. A new application id installs as a separate app, so the old one is uninstalled by hand.
Supersedes: the package `io.github.koedx.amvc` in D-015.

## D-022 · 2026-11-20
What: The default pipeline decodes into CPU memory and downscales in native NEON code; the GPU path becomes optional, chosen per source class by a timed auto-tune trial. Throughput gains are sought from running several files at once (extra hardware decoder instances and software decoders on idle cores).
Why: On the tablet, decode plus CPU copy ran at 107 fps while the GPU path ran at 47 fps; one stream is decode-limited at about 105 fps and AMV encoding runs at 886 fps, so single-stream work beyond decoding is cheap.
Supersedes: the GPU steps of D-002 as the default fast path, and D-016's role as the default downscale.

## D-023 · 2026-11-20
What: Output profiles (portable) and engine tuning (per device) are data, edited in the app with validation, and exported or imported as versioned JSON.
Why: Encoder and pipeline settings must be adjustable without rebuilding the app, and device-specific tuning must not travel to devices where it does not apply.
Supersedes: nothing.

## D-024 · 2026-11-21
What: Native 160 x 128 (window x = 32, 128 x 128) is the only built-in profile and the default; 2x stays only as an optional custom profile. The window offset and frame width count as verified.
Why: Calibration clips on the Clip Sport lined the yellow box up with the panel at both sizes, audio and picture stayed in sync, and 2x showed no stutter but no clear gain for about 2.2 times the size.
Supersedes: D-006's native-or-2x built-in pair, and the pending-test status of the offsets in D-005.

## D-025 · 2026-11-21
What: Input coverage is maximum compatibility: any file amvc's FFmpeg build can demux and decode must convert, including 1080p and 2160p 10-bit AV1 and HEVC, HDR, legacy codecs and damaged files. The FFmpeg build therefore carries software decoders and demuxers for the whole input range (AV1 through dav1d), not only for formats without a hardware decoder.
Why: The user wants the app to handle whatever source it is given; they will usually pick the cheapest source (8-bit H.264 at 720p or 360p) for speed, but anything else must still work.
Supersedes: the "minimal build" scope in `04-engine.md` limited to software-fallback inputs.

## D-026 · 2026-11-21
What: Input test clips are generated in CI from one public-domain NASA source (ISS 4K footage, SVS 30623, pinned by SHA-256) with synthetic audio, in two tiers (D: one file per codec family; E: edge cases in one tar), and published on a `testclips` pre-release. `tools/bench/suite.fish` measures hardware and software decode speed and audio decode per clip on a device.
Why: The 720p H.264 benchmark file is close to the best case for software decoding and says nothing about formats the device cannot decode in hardware. One source keeps clips comparable; public domain lets them be published.
Supersedes: nothing.

## D-027 · 2026-11-21
What: Software decoding is a full candidate in pipeline auto-tune for every source class, including classes with a hardware decoder, and the single-stream default is no longer assumed to be the hardware decoder.
Why: On the tablet, ffmpeg's software H.264 decoder on all cores ran 720p H.264 at 193 fps against 94.5 fps for the hardware decoder, and every mix of hardware and software decoders gave a lower total than software alone.
Supersedes: the conclusion in `04-engine.md` (from D-022's measurements) that no single-stream speed-up over the hardware decoder is available on the tablet.

## D-028 · 2026-11-21
What: Storage is treated as scarce everywhere. The app preflights each job and batch against free space (estimate from duration and profile bytes per second, plus a margin; 1 GiB or more stated up front), reserves each `.part` file's remaining size with `fallocate` (keep-size), checks free space at every checkpoint and pauses with a "storage full" reason when low, and writes no intermediate files. Tools follow the same rule: `getclips.fish` preflights, resumes and unpacks the edge tar while downloading; `suite.fish` writes nothing to disk. Benchmarks state that they need an idle device and check the load before starting.
Why: The tablet has little free space and the test suite crowded it. Running out of space hours into a batch wastes the work; checking first and reserving ahead turns that into a clear message at the start.
Supersedes: nothing (adds a project principle in CLAUDE.md).

## D-029 · 2026-11-21
What: Tools work offline whenever the job allows and use the network only for the step that needs it. `getclips.fish` verifies the clips on disk first and finishes without the network when the selected set is complete; it goes online only for missing or damaged clips or with `--update`, and keeps older clip sets (without the edge checksums) usable, checked by size.
Why: The tablet is often without internet, and the clips were already downloaded with an earlier script; a script that checks the network or the release first would fail for no reason.
Supersedes: nothing (adds a project principle in CLAUDE.md).

## D-030 · 2026-11-22
What: `suite.fish` shows live progress for every decode (frame count and video time, read from ffmpeg's `-progress` output in memory), runs each decode under a watchdog (`timeout`, 40 x the test length + 60 s) so a hang becomes a FAIL, reports a killed or crashed ffmpeg (signal 9 as probably out of memory, other signals by number) as a FAIL and carries on with the next clip, prints each file's result as soon as it is finished, shows free RAM per file, and has `-s N` to restart at file N.
Why: The first run on the tablet stopped at the 4th clip and gave no sign of life during a decode, so a crash could not be told from a slow clip, and the results of finished clips were lost with it.
Supersedes: nothing (extends D-026).

## D-031 · 2026-11-22
What: In `suite.fish`, hardware decodes (ffmpeg `*_mediacodec`) use a short watchdog, 3 x the test length (at least 30 s), instead of the general 40 x + 60 s.
Why: On the tablet the hardware H.264 decoder given a High 10 clip (D04) never produced a frame or an error, so the first run sat for the full general limit with no output. A stream the hardware cannot decode shows up as a hang, and a working decoder needs only a few seconds.
Supersedes: the single watchdog length in D-030.

## D-032 · 2026-11-22
What: On the tablet the decoder choice is expected to differ by source class: software at 720p and below and for legacy codecs, the hardware decoder for 1080p HEVC, VP9 and broadcast H.264, software only for every 10-bit and 2160p source, and dav1d (not Android's software decoder) for AV1. Auto-tune skips hardware decoders whose advertised capabilities do not cover the source, gives every trial a first-frame deadline, and records a decoder that fails to open or misses the deadline as unusable for that class. 10-bit and 2160p sources stay in scope at 0.2-0.7x realtime.
Why: `suite.fish` on the test clips (decode only, 2026-11-22): software won by 2 to 4 times on 480p H.264, DVD MPEG-2, Xvid and VP8, but lost to the hardware decoder on 1080p HEVC (22 vs 56.6 fps), VP9 (42.4 vs 52) and 1080i H.264 (42.8 vs 59.3). Every MediaCodec decoder produced no frame on 10-bit input and refused 2160p. dav1d decoded 1080p AV1 at 20 fps against 9.5 fps for Android's decoder. 1080p 10-bit decodes at 14-17 fps in software and 2160p at under 4 fps.
Supersedes: the expectation in D-027 that software decoding generally beats the hardware decoder on the tablet (D-027's rule that software is a full auto-tune candidate stands).

## D-033 · 2026-11-22
What: `suite.fish` reports an ffmpeg killed by the watchdog (exit 137 at or after the limit) as HUNG, keeping KILLED for kills before the limit; ignores dav1d's 32-bit frame-size notice when checking for errors; labels the hardware column "MediaCodec"; and lists full failure reasons under the summary.
Why: In the first full run every 10-bit MediaCodec hang was reported as "KILLED (signal 9, probably out of memory)", because `timeout -k` exits 137 when it has to follow TERM with KILL; the AV1 clips' audio was flagged as failed by a harmless notice; on a device without hardware AV1 the "hardware" column showed Android's software decoder; and the summary cut failure reasons to 18 characters.
Supersedes: the exit-code handling in D-030.

## D-034 · 2026-11-23
What: An auto-tune source class is codec, bit depth, resolution band and bitrate band (bits per pixel per frame), with two bitrate bands per resolution until more sources are measured.
Why: The `suite.fish` rerun added D01-D03 and confirmed the 10-bit MediaCodec failures as hangs (frame 0, ffmpeg ignored TERM). At 1080p H.264 the faster decoder flips with bitrate: software won at about 1 Mbps (E03-E05, 1.2-1.3 times) and hardware at 5 Mbps (D03, 54.8 vs 42.4 fps) and 8 Mbps (D19), so interlacing was not the cause and a class without bitrate would cache the wrong decoder for half these files.
Supersedes: the source class (codec, bit depth, resolution band) in D-032 and `04-engine.md`.

## D-035 · 2026-11-23
What: Display-rotation tags are always applied (picture upright, no option to ignore them); trimming and fitting work on the upright picture, and the rotation happens inside the downscale pass.
Why: Phone videos (E01, E18) store landscape frames with a rotation tag; ignoring it shows them sideways, and no use for a sideways picture is known. Reading the planes in rotated order during the downscale costs nothing extra.
Supersedes: nothing (settles an open question in `status.md`).

## D-036 · 2026-11-23
What: Sources with non-square pixels are always handled at their display shape (stored size times sample aspect ratio), with no option; the container's sample aspect ratio wins over the stream's when they disagree.
Why: DVD (D13) and HDV (E03) store frames narrower than they display; using the stored shape squeezes the picture. The downscale already scales each axis separately, so it costs nothing. Preferring the container's value follows ffmpeg and common players.
Supersedes: nothing (settles an open question in `status.md`).

## D-037 · 2026-11-23
What: Interlaced sources are handled as fields: each field is a picture with its own timestamp, the downscale reads only that field's lines, and frame-rate conversion keeps the field nearest each output slot. No deinterlacing filter; interlacing is taken from the stream and frame flags, not detected from content.
Why: Downscaling a woven frame blends two moments into a double image on motion. A single field has 240 (DVD) or 540 (1080i) lines against at most 128 output rows, so a quality deinterlacer (yadif, bwdif) would add CPU cost with no visible gain, and reading one field halves the lines read. Content detection costs CPU and the clips' flags are reliable.
Supersedes: nothing (settles an open question in `status.md`).

## D-038 · 2026-11-23
What: HDR sources are always tone-mapped to SDR BT.709 after the downscale, using the BT.2390 EETF from the source peak (HDR10 metadata, 1000 nits by default) to 100 nits, with gamut conversion and clipping from BT.2020; HLG gets its 1000-nit system gamma first. Dolby Vision uses its HDR10 or HLG base layer; profile 5 (no base layer) is unsupported. The downscale reads 10-bit planes.
Why: The player and AMV are SDR; HDR shown as-is looks grey and washed out. BT.2390 is the ITU reference curve and the default in libplacebo and mpv, keeping midtones natural and rolling highlights off. At output size (about 16,000 pixels per frame) the per-pixel work is negligible. Profile 5 needs Dolby's reshaping, which amvc does not carry.
Supersedes: nothing (settles an open question in `status.md`).

## D-039 · 2026-11-23
What: Multichannel audio is downmixed to mono with the file's own downmix levels when present, otherwise ITU BS.775 folded to mono (centre 0.707, fronts 0.5, surrounds 0.354, 7.1 surrounds 0.25 each); LFE is dropped; no normalising scale-down, a fast peak limiter instead.
Why: AMV audio is mono, and film dialogue sits mostly in the centre channel. Normalising the matrix to its coefficient sum (about 2.4) would cut dialogue to about 30% of its level; peaks that sum past full scale are rare, so limiting only those keeps dialogue loud. The player's earbuds cannot reproduce LFE rumble.
Supersedes: nothing (settles an open question in `status.md`).

## D-040 · 2026-11-23
What: A batch never waits for user input mid-run. A preflight review reads every file's metadata before the start and collects all decisions (audio tracks, unreadable or unsupported files, existing outputs, storage) on one screen, grouped by identical situation; answers are stored with the job. Files that changed since preflight, and problems found during conversion, follow a policy chosen up front or are set aside as "needs attention" while the batch continues. Storage running out still pauses the batch. Added to CLAUDE.md as a principle.
Why: The user wants to answer everything once and leave a long batch running; a question that appears hours in would stall it while nobody is watching. Metadata reads take seconds per file, so asking up front is cheap.
Supersedes: nothing.

## D-041 · 2026-11-23
What: Audio track choice: the job's preferred language (default English), and among those the default-flagged track, otherwise the first; a single-track file uses its track whatever the language; with several tracks and none matching (untagged counts as not matching), the preflight review asks, suggesting the default track. Commentary and audio-description tracks are never picked automatically; Analyze can override per file.
Why: The user watches in English and wants to confirm any file without an English track instead of silently getting another language. Single-track files have no choice to make, and many rips leave the language untagged, so asking for them would only add noise.
Supersedes: nothing (settles an open question in `status.md`).

## D-042 · 2026-11-24
What: Baked-in black bars are kept (no detection or cropping), and the side trim toward 64:45 removes at most 20% of the width (a profile setting), letterboxing anything wider.
Why: The uncapped trim would cut 41% of a 2.40:1 picture's width and could cut people out of frame; cropping detected bars first would make letterboxed films hit that too. In the square window, bars already in the frame take no area the picture could use, so with the cap a letterboxed 16:9 file and a bare 2.40:1 file give the same output, and detection (CPU cost, misfires on dark scenes) gains nothing.
Supersedes: the uncapped side trim in `03-geometry.md` (inherited from the original script).

## D-043 · 2026-11-24
What: Audio-only files (no video stream, or only cover art as an attached picture) are skipped entirely, with no option to convert them; the preflight review lists them as skipped.
Why: The user's MP3s and cover art are already handled outside amvc; an AMV of an audio file would only be a worse copy (22 kHz mono ADPCM). Listing them keeps a skip from going unnoticed.
Supersedes: nothing (settles an open question in `status.md`; narrows D-025's "any file" to files with real video).

## D-044 · 2026-11-24
What: Damaged files: those that cannot be opened are listed in the preflight review and skipped (no repair). Readable damaged sources follow a per-job policy, default "Convert what is readable": broken frames dropped with the previous frame repeated, audio gaps filled with silence, truncated files ending where the data ends, the item finishing as "done with warnings" with converted share and decode-error count, output under its normal name. The alternative "Set aside" marks the item needs-attention and deletes the partial output. Delete-originals never applies after warnings.
Why: Under D-040 damage found mid-run cannot wait for an answer, so the response is chosen up front. Most damage (E30 truncated, E32 garbage in the middle) still leaves most of the file watchable; reporting the converted share keeps it visible. An output from a damaged source is not a verified complete conversion, so the original must stay. Repairing an MP4 without its index needs a reference file from the same device and is out of scope.
Supersedes: nothing (settles the last input-handling question in `status.md`).

## D-045 · 2026-11-24
What: v0.1 plan as listed in `00-index.md` (six steps in order, one commit each with CI green before the next, then tablet verification). v0.1 chooses the decoder by rule with a per-file override; the timed auto-tune and concurrency move to v0.2 with batch. The muxer is written in Kotlin; audio always goes through FFmpeg; FFmpeg is linked statically under the LGPL.
Why: Confirmed by the user. A rule built on the measured winners covers single files well; the timed trial pays off with batches of similar files. Android's audio decoders lack DTS and TrueHD. Static linking lets the linker drop unused FFmpeg code.
Supersedes: nothing.

## D-046 · 2026-11-25
What: v0.1 step 1. FFmpeg 9.1 (released 2026-11-20) and dav1d 1.5.5, pinned by SHA-256, built for armeabi-v7a and arm64-v8a with NDK r30 (30.0.16248370) by `engine/ffmpeg/build.sh`, and linked statically into `libamvc.so` by CMake. FFmpeg is configured with `--disable-everything` plus the components in `engine/ffmpeg/components.sh`; the spec's list is extended with what it implied (parsers, MS-MPEG-4 v1-3, Sorenson H.263, AAC-LATM, MP1, WMA Pro, the common PCM variants, raw-stream and raw-audio demuxers, the file, fd and pipe protocols). Threading, zlib and NEON are on and checked; swscale, avfilter, avdevice, networking and programs are off. Only `Java_*` symbols are exported, and the link fails on text relocations. CI caches the static libraries by a hash of the three build inputs. The build lives in `engine/ffmpeg/`, not `tools/`, because it feeds the APK and `android.yml` ignores `tools/`. Measured: `libamvc.so` 6.50 MB (armeabi-v7a) and 6.85 MB (arm64-v8a) stripped; APK 15.37 MB, up from 2.01 MB. The app module pins the same NDK, without which the Gradle plugin could not strip the library (7.28 and 7.75 MB). The bench screen's header shows the library's build information. License texts wait for the v0.4 Settings screen while nothing is distributed.
Why: Confirmed by the user (newest stable releases; 9.0.2 stays a two-line fallback if 9.1.0 shows a regression). A 9.1 release four days old was preferred to 9.0.2 because AMV's encoders have not changed in years and decoder regressions would show in the step 5 measurements. The implied components are needed to cover `12-test-media.md` and common legacy files; without threading (which `--disable-autodetect` would turn off), software decoding would use one core.
Supersedes: nothing (settles "The size this adds to the APK" in `04-engine.md` and its entry in `status.md`).

## D-047 · 2026-11-25
What: Commands for the tablet (installs, checks, benchmarks driven from Termux) use adb over the tablet's loopback connection (device `emulator-5554`) instead of rish; APKs are installed with `adb install`.
Why: The user's measurements on 2026-11-25: about 110 ms per adb call against about 1,000 ms for rish, and adb's binary reads matched their hashes while rish lost bytes and mixed stdout with stderr. Shizuku and loopback adb share one bootstrap, so rish is no fallback when adb is down.
Supersedes: "installed with `pm install` through rish" in `01-target-devices.md`.

## D-048 · 2026-11-26
What: v0.1 step 2. `amv_encoders.c` (no JNI) wraps FFmpeg's `amv` and `adpcm_ima_amv` encoders with the command line's settings; JNI entry points in `amvc_jni.c`; Kotlin `AmvVideoEncoder` (encoder-owned input planes as direct ByteBuffers) and `AmvAudioEncoder` (one block per call, short last block padded). CI checks every packet against the ffmpeg command line per ABI: a static check tool and a test-only static `ffmpeg` (built by `build.sh` from the same source) run under qemu-user, 4 frame size and rate cases, each against `-q:v 3` and default options. All 16 comparisons were identical. The forward DCT stays FFmpeg's per-CPU default (C on armeabi-v7a, NEON on arm64) rather than forcing the C version everywhere. The armeabi-v7a check tools are published on the dev release for a one-time run on the tablet. APP_VERSION 0.0.4.
Why: Confirmed by the user. A byte-for-byte check is only meaningful against a reference on the same CPU code paths, since the DCT differs per architecture (video bytes differed on every frame between armeabi-v7a and arm64); qemu-user runs ARM code on the x86 runner, and the tablet run settles whether emulation matches hardware. Forcing the C DCT would buy identical bytes across devices, which nothing needs (resume stays on one device), at the cost of arm64's NEON speed. Reading the encoder source settled why quality options do nothing: fixed SP5X matrices and a quantizer scale forced to 8.
Supersedes: nothing (settles both UNVERIFIED items in `10-size-quality.md`).

## D-049 · 2026-11-27
What: Each build publishes two APKs from an ABI split: universal (armeabi-v7a and arm64-v8a) and armeabi-v7a only, on the dev pre-release (`amvc-dev.apk`, `amvc-dev-armeabi-v7a.apk`) and on tagged releases. Same version code and signature. The ABI list lives in `:engine`; the app excludes AndroidX's x86 and x86_64 libraries, which the split would otherwise pull into the universal APK. Measured: 8.52 MB against 15.40 MB (universal unchanged).
Why: Confirmed by the user. The tablet never loads the 64-bit `libamvc.so` (6.85 MB), and native libraries are stored uncompressed and used in place, so the smaller APK saves 6.88 MB of download and of the tablet's scarce storage. The universal APK stays for other devices.
Supersedes: "both ABIs in one APK" in `09-build-signing.md`.

## D-050 · 2026-11-27
What: v0.1 step 3. `AmvMuxer` in Kotlin writes the same bytes as FFmpeg's AMV muxer for the same packets, including its padding (silent block after video-video, repeated frame after audio-audio, a silent block at an ending on video, the pad byte before `AMV_END_`) and its duration rule; audio blocks of the wrong size are refused. `checkpoint` (after a complete pair only) forces the data and returns offset, counts and the last video chunk's offset; `resume` checks the header against the profile, truncates and rereads the last frame. `AmvReader` walks chunks for tests and partial detection. Native `fallocate` keep-size through JNI (`storage.c`); release by a real `ftruncate`. Reference files come from the pinned test-only ffmpeg (its build gains the `amv` muxer) under qemu-user in CI; JVM tests compare bytes, with and without resumes. The bench tab gains a Storage check (reserve 64 MiB, truncate as resume and finish do, report). APP_VERSION 0.0.5.
Why: Confirmed by the user. Mirroring FFmpeg's padding keeps byte identity testable and the output safe for players even if the job's interleave slips; refusing odd-sized audio blocks prevents files that crash players, where FFmpeg only warns. The pinned build is the reference because Ubuntu's ffmpeg version is not pinned. Java's `FileChannel.truncate` ignores sizes that do not shrink, so it cannot release a reservation at finish. The Storage check settles the reservation questions on the tablet's own volumes before the job depends on them.
Supersedes: "the player pads" in `02-amv-format.md` (the muxer pads); the checkpoint row's "byte offset, output frame count" in `05-resume-state.md` (now the muxer's checkpoint).

## D-051 · 2026-11-27
What: Where keep-size `fallocate` is refused (the tablet's internal shared storage: ENOTSUP), amvc relies on the free-space checks alone (preflight for the whole batch, then every checkpoint, pausing with "storage full"). No zero-filled reservation. Reservation stays wherever a volume supports it.
Why: Confirmed by the user. Zero-filling (aria2's `prealloc`) is the only real reservation through sdcardfs, but it would write every output twice (about 310 to 440 MB more per hour of output on scarce flash) and only claim the same space earlier. The pause path already loses no work, and the preflight check covers the whole batch where a per-file reservation would not. The remaining gap, another app filling the disk mid-batch, costs a pause, not data.
Supersedes: nothing (settles how amvc guards storage where reservation is unsupported).

## D-052 · 2026-11-28
What: v0.1 step 4. Native downscale in C (`scale.c`, no JNI): Kotlin plans once per job (source rectangle in stored pixels with the capped trim, display rotation and pixel shape; destination; range and matrix); C does an exact-coverage area average in two passes in source order (rows accumulated, NEON where built; then reduced horizontally), and a final stage at output size: range to full, BT.709 and BT.2020 to BT.601, HDR tone mapping (D-038, with BT.1886 as the output curve), borders, rotation. NEON and scalar give identical bytes. One thread per frame; no pre-filter yet; chroma siting ignored. Centred offsets are rounded down to even. Checked in CI on the host against a double-precision reference and per ABI under qemu-user. Bench gains Native and Native + encode modes (Native is the default). APP_VERSION 0.0.6.
Why: Confirmed by the user. The player decodes JPEG frames as BT.601, so HD sources need the matrix change, which costs nothing at output size. Accumulating whole rows keeps memory reads sequential for every rotation and makes the hot loop a plain multiply-accumulate that NEON does 16 samples at a time; the horizontal pass then runs once per output row. Decode already uses the cores, so threads wait for a measurement. The pre-filter's savings are unverified and it was not in the v0.1 list. Odd offsets would misalign 4:2:0 chroma by half a pixel.
Supersedes: "no colour conversion is needed" in `04-engine.md` step 4; the pre-filter "in the GPU shader" in `10-size-quality.md`; odd centring offsets (a 16:9 picture at y = 19).

## D-053 · 2026-11-29
What: FFmpeg demuxes every source, for hardware and software decoding alike; hardware video decoding is MediaCodec fed from FFmpeg's packets (H.264 and HEVC through the mp4toannexb bitstream filters). MediaExtractor is not used by the converter.
Why: Confirmed by the user. Audio always goes through FFmpeg, so one demuxer gives one timeline and one seek for audio, video and resume, with no per-file timestamp offset to reconcile. Android's format list marks MPEG-TS as not seekable and does not list AVI, ASF or MPEG-PS. Cost: two bitstream filters in the build.
Supersedes: "hardware video via MediaExtractor + MediaCodec" in D-045 and `00-index.md`; "Demux with MediaExtractor" in `04-engine.md`.

## D-054 · 2026-11-29
What: The native downscale also takes 4:2:2, 4:4:4, 4:1:1, grey and odd sizes, and is replanned when size, pixel format or pixel shape change mid-file. RGB and palette video is set aside with a message.
Why: Confirmed by the user. Step 4's scaler takes only 4:2:0 with even sides, while software decoders output more, and libswscale is not built. RGB video is rare and would need a separate conversion path.
Supersedes: nothing (narrows D-025's "any file" for RGB and palette video).

## D-055 · 2026-11-29
What: DTS is downmixed with the ITU BS.775 matrix; the file's own downmix levels are used for AC-3 and E-AC-3 only.
Why: Confirmed by the user. In the FFmpeg 9.1 source only the AC-3 / E-AC-3 decoder exports downmix side data; the DTS decoder was not found to export any.
Supersedes: DTS in the list of codecs whose own downmix levels are used, in `04-engine.md`.

## D-056 · 2026-11-29
What: v0.1 decoder rule. On the measured chip (hardware name mt8168): software for 10-bit and above, non-4:2:0, AV1, codecs other than H.264, HEVC and VP9, and everything at 720p and below; hardware above 720p for HEVC, VP9 and H.264 at 0.04 bits per pixel per frame or more. On every other device: hardware whenever a vendor decoder advertises the exact stream (H.264, HEVC, VP8, VP9, AV1; 10-bit only on API 33 or later with P010 output), otherwise software. Everywhere: a 5 s first-frame deadline, software fallback, per-file override.
Why: Confirmed by the user, who asked whether the rule served stronger hardware. The tablet's winners do not carry to newer chips, where applying them would leave capable hardware decoders (AV1, 10-bit, small sources) unused. Keying the table to the measured chip avoids extrapolating from it. Hardware-first elsewhere is unmeasured; v0.2's timed trials replace both lists.
Supersedes: the rule of D-045 (advertised capabilities and the D-032 and D-034 winners on every device).

## D-057 · 2026-11-29
What: v0.1 step 5 design. Native FFmpeg probe for everything; separate video and audio readers, each with its own file descriptor; one interface for both video back ends (next frame, scale, seek); interlaced frames as two timed fields; audio returned as 22050 Hz mono on the video's timeline (gaps silent, overlaps trimmed), through libswresample and amvc's own limiter (about 5 ms look-ahead, -1 dBFS, about 80 ms release); decode errors counted; CI check tool under qemu-user; bench gains software decode, audio-only and peak memory. Frame-rate conversion, muxing and the job stay in step 6.
Why: Confirmed by the user. libavfilter is not built, so the limiter is amvc's; giving audio and both video back ends one timeline and one interface keeps the step 6 job independent of the decoder used.
Supersedes: nothing.

## D-058 · 2026-12-02
What: Local layout on the tablet is `~/dev/amvc/` as the project folder with the clone in `~/dev/amvc/repo/`; the signing keystore is `~/dev/amvc/keys/amvc-release.jks`; test clips are `~/dev/amvc/testclips/`; no APKs in the project folder (apkdelta's central cache, `~/dev/apkdelta/apks/<app>/`). `getclips.fish` uses `<project>/testclips` when the clone folder is named `repo`.
Why: User decisions of 2026-12-02: per-project key folders outside the clone, project-level modularity, and one central APK cache. A key inside the working tree is one bad `git add` from being committed.
Supersedes: the shared `~/dev/keys/` for amvc, and the clone being the project folder itself (with `testclips/` inside it).

## D-059 · 2026-12-03
What: The bench's pickers open where they were last used: the video picker at the folder of the last video picked (derived from the document id on Android's external storage provider; elsewhere the last document itself is passed), the folder picker at the last folder checked, through `DocumentsContract.EXTRA_INITIAL_URI`, kept in the app's preferences. The converter's pickers will follow the same rule.
Why: User request (the picker started from its default place every time). The extra is a hint the system picker may ignore; whether the tablet's picker honours it is UNVERIFIED.
Supersedes: nothing.

## D-060 · 2026-12-03
What: v0.1 step 5 built as designed in D-053 to D-057, with these choices made while building: "720p and below" in the decoder rule means at most 1280 x 720 pixels; non-4:2:0 sources go to software on every device, since hardware pictures reach the downscale as 4:2:0; hardware decoders are matched with the stream's size, profile and level where FFmpeg's values map onto MediaCodec's; a failed hardware decoder hands over to software from the last picture it gave; the software decoder's per-frame interlace flags beat the probe's field order, which applies to hardware pictures; the HDR peak falls back from the container to the picture's own metadata; audio is placed exactly at the start and after a seek, then ignores timestamp jitter up to 20 ms, fills larger gaps with silence, trims larger overlaps, and follows jumps over 30 s without filling; the limiter's gain envelope runs in double precision (in float its release stalled short of 1, so the gain never returned to exactly 1). The decode check compares picture MD5s for H.264, HEVC, VP9 and AV1 only, and picture counts for MPEG-2 and MJPEG, whose inverse DCT differs per CPU. APP_VERSION 0.0.7.
Why: Each closes a point the design left open or that the checks showed (the limiter's release, the per-CPU IDCT). The 30 s limit keeps a damaged or wrapping timestamp from adding hours of silence, while a late audio start is still filled however long.
Supersedes: nothing.

## D-061 · 2026-12-03
What: Bench plans. The bench tab runs a JSON plan (`amvc-bench-plan/1`: clip globs over one clips folder, mode, decoder, audio track, profile, time limit, stall, cool-down, pause, repeat, expectation) one run after another with one tap, and writes `bench-<plan>-<UTC>.json` (`amvc-bench-results/1`: summary line and full report per run) into the clips folder after every run, with a Copy button. Plans are built in (`app/src/main/assets/bench-plans/`, starting with `step5`), imported or pasted. Missing clips and unusable choices are recorded, not asked about; a stalled run is stopped, a hung one ends the plan. APP_VERSION 0.0.8.
Why: User request: the tablet checks were many manual picks and copy-pastes per step. A plan written alongside the code turns a verification into pick, Run, paste back. JSON with org.json needs no new runtime dependency. Results are rewritten per run so a crash or a kill loses at most the current run.
Supersedes: nothing (the single-run controls stay).

## D-062 · 2026-12-03
What: Every push to `main` publishes a pre-release tagged `dev-<sha7>-run<N>` with the versioned APK names; CI keeps the newest 5 and deletes older ones with their tags, and deletes the old rolling `dev` release. apkdelta installs amvc with `apps/amvc.toml` (rule `run-number`, private repo). apkdelta itself is unchanged.
Why: Confirmed by the user. Deltas never depended on the tag format (apkdelta seeds from the installed APK), but apkdelta's cache is per tag and assumes a tag never changes: a rolling tag would make each update look like a re-upload, overwrite the cached copy and lose offline reinstalls of earlier builds; its run-number rule orders builds by the `-runN` suffix. Pruning keeps the release list short. Note: under `run-number`, a `v*` release (no suffix) sorts below every dev build.
Supersedes: the rolling `dev` pre-release with `amvc-dev.apk` and `amvc-dev-armeabi-v7a.apk`.

## D-063 · 2026-12-04
What: Times the UI shows use the device's time zone and locale. Stored and written timestamps (database, result files such as `bench-<plan>-<UTC time>.json`, logs, docs) stay UTC with a `Z` suffix.
Why: User preference (2026-12-04), applied to all projects: UTC suits files and logs, but users expect app UX in local time. amvc shows no wall-clock times in its UI yet, so nothing in the code changes now.
Supersedes: nothing (amvc had no written rule).


## D-064 · 2026-12-05
What: The repository `koedx/amvc` becomes public, and amvc's own code is MIT licensed. Every APK carries `assets/licenses/` (FFmpeg's LGPL 2.1 text and `LICENSE.md`, dav1d's BSD-2-Clause text, a `NOTICE.txt` with versions, source tarballs and relinking), and release notes name both libraries. apkdelta's `apps/amvc.toml` no longer needs a token.
Why: Confirmed by the user (option A, then MIT). The planned in-app updater finds releases with an unauthenticated GitHub request, which cannot see a private repository. Public releases distribute the statically linked FFmpeg, so the LGPL's conditions apply now: its text and a notice ship with the binary, and recipients must be allowed to modify amvc and relink, which the MIT terms and the public source with its build scripts provide. A secrets scan of the full history (45 commits, trufflehog, 2026-12-05) found nothing.
Supersedes: "the repository and its releases are private, so nothing is distributed now" and the license texts arriving with v0.4 in `09-build-signing.md`; the private repo in D-062.

## D-065 · 2026-12-05
What: amvc gets its in-app updater, About screen and open-source licences screen from softfog core (`koedx/softfog`, public, MIT; Gradle module `core`, package `app.softfog.core`), included as a git submodule at `softfog/` and built with the app. The updater is tbdm's (delta from the installed APK, digest-checked, rate-limited unauthenticated release checks) moved into the shared library. Placement: ⋮ → About while amvc has no Settings screen; the About screen holds version, revision date, build run and commit, the update card, source link, licence and the licences screen; the update schedule sits there until Settings exists, then moves to Settings. Busy rule: no install during a bench run; once jobs exist, a running job is paused at a checkpoint first. Ships as v0.0.9, between steps 5 and 6. Copyright holder for amvc and softfog: SoftFog Studios.
Why: Confirmed by the user. Every softfog app will use the same updater and About page, so one library avoids copying fixes between apps; a submodule needs no package publishing and CI only has to check it out. apkdelta stays the command-line tool and keeps the release rules both follow. About inside Settings (or the overflow menu) is the Android convention; the update check sits with the version, as in browsers' About pages.
Supersedes: nothing.

## D-066 · 2026-12-06
What: v0.0.9 adopts softfog core 0.1.0 as designed in D-065, with these choices made while building: softfog has Stable and Dev update channels (softfog D-003). The in-app updater offers stable `vX.Y.Z` releases by default; Dev (every `dev-*` build) is chosen in the hidden Developer options on About (tap the version 7 times). Stable releases are made by `release.yml` on a `v*` tag, which promotes the tagged commit's dev pre-release (APKs copied unchanged) and only builds the tag when that pre-release was pruned; `android.yml` no longer runs on tags itself. The first commit after a stable tag bumps `appVersion`, and CI refuses a dev build whose version is already a stable release. AGP, Kotlin and AboutLibraries must match softfog's catalog, checked in CI. The busy hook says Busy while a bench run or plan runs, and Run is disabled while an update installs; jobs, when they exist, are paused at a checkpoint and resume by themselves if the update is abandoned. BuildConfig gains BUILD_RUN, COMMIT, FFMPEG_VERSION and DAV1D_VERSION; amvc's LICENSE is copied into the APK's assets. APP_VERSION 0.0.9.
Why: Confirmed by the user (2026-12-06): shipped apps update from stable releases with a hidden dev channel for development and troubleshooting; promoting the tested build and bumping the version after a release were recommended and accepted, and make one release order work for both channels. Automatic resume of paused jobs and the version check were accepted recommendations. Until amvc has a stable release, the tablet's in-app updater needs the Dev channel; `apkdelta amvc` still follows dev builds.
Supersedes: "Tag `v*`: publishes a normal release" (a rebuild) in `09-build-signing.md`; "No network permission is needed".

## D-067 · 2026-12-07
What: v0.0.10 adopts softfog core 0.2.0's changelog support (softfog D-006). `CHANGELOG.md` (Keep a Changelog, each section opening with Highlights; history before 0.0.9 summarised in one section) is bundled into the APK and passed as `changelogAsset`; `android.yml` writes each dev pre-release's notes with `softfog/tools/release_notes.py` (Unreleased highlights, then the commits since the previous dev build from GitHub's compare API), and stable releases (promoted or built from the tag) carry their version's section, which `release.yml` requires. `android.yml` now uses a `paths` filter so `CHANGELOG.md` changes build. The release commit renames Unreleased to the version before the tag.
Why: User request (2026-12-07) and accepted design: an executive summary and full changelog for every build, shown from the updater's ⓘ and kept on About. Earlier versions' commits were squashed when the repository went public, so per-version history before 0.0.9 can't be rebuilt.
Supersedes: the fixed one-line release notes of D-062 and D-066.

## D-068 · 2026-12-08
What: v0.1 step 6 (job) design. `ConvertJob` in `:engine` (`app.softfog.amvc.engine.job`) over small interfaces, one thread; repeats written with their audio blocks; checkpoints every 5 s of output (muxer force, then the row, then a free-space check); the frame-rate conversion's state (origin, shift, last slot, last emitted timestamp) stored in the checkpoint. Video gaps up to 30 s are filled and longer jumps either way re-anchor without filling, as the audio reader already did (the decimator's 250-repeat cap goes). Audio resumes with `seekToSample` and 500 ms of pre-roll, started on an output sample that falls on the input grid. The muxer and reader work through `RandomAccessIo` (`FdIo` on `android.system.Os`, `ChannelIo` for tests). The decoder in use is stored and reused on resume. Cancel keeps the `.part` and offers Resume or Discard. WorkManager unique work per item promoted to a foreground service of type `dataSync` (Android 10 to 14) or `mediaProcessing` (Android 15 and later), `onTimeout` pausing through the normal path; the busy hook waits for a checkpoint. Room (KSP, write-ahead logging forced, schema exported) with `jobs`, `items`, `runs`; `device_profile` from v0.2. Single-file preflight (blockers; audio track and existing output as questions; storage estimate at 4.4 KB per frame plus audio, margin the larger of 64 MiB and 10%). Errors before the first clean picture don't count as damage. A Convert tab beside Bench. Built in five commits (6a to 6e); APP_VERSION 0.0.11 for the step, 0.1.0 as the first stable release after the tablet verification.
Why: Confirmed by the user (lgtm, 2026-12-08); the leading-errors rule was recommended afterwards and is built unless the user objects. The 250-repeat video cap against the reader's 30 s of silence would leave everything after a 10 to 30 s gap out of sync, and a jump over 30 s desynced too. After a seek the AAC decoder's MDCT overlap, the resampler and the limiter start empty, which can click at every resume point; 500 ms covers codec pre-roll (Opus asks for 80 ms) and about five of the limiter's 80 ms release constants. A stream's channel over a descriptor is read-only or write-only, and resume needs both. A reused decoder keeps a failed hardware decoder from being retried at every resume. Keeping the `.part` on Cancel keeps one resume path and puts nothing destructive on a notification. Android 15 limits both foreground service types to 6 h per 24 h, and `mediaProcessing` is the type meant for conversions. Recordings cut mid-stream nearly always begin with undecodable frames, which would set aside every such file under that policy.
Supersedes: the frame-rate conversion's repeat cap (`FrameDecimator.MAX_REPEAT`); "decode and discard up to the checkpoint frame" and the checkpoint row's "frame number, source timestamp" in `05-resume-state.md`; the `FileChannel` in `04-engine.md`, Own AMV muxer.

## D-069 · 2026-12-08
What: amvc moves to softfog core 0.5.0 (from 0.2.0) and stays current from now on: the submodule follows softfog's `release` branch (`branch = release` in `.gitmodules`) and Dependabot's `gitsubmodule` updates (daily) open a PR for each new core version, merged by hand with a CHANGELOG line. No code change was needed for 0.3.0 to 0.5.0; amvc doesn't pass `SoftFogConfig.log` (it has no diagnostics log yet).
Why: amvc was three core versions behind and lacked D-009's fixes, found while tracing an in-app update that didn't finish (2026-12-08). Accepted recommendation (lgtm): softfog D-010.
Supersedes: nothing.

## D-070 · 2026-12-08
What: amvc moves to softfog core 0.6.0 (softfog D-011): one-tap continue of an update after the install permission is granted, leftover install sessions abandoned at startup. No code change. Moved by hand rather than through Dependabot's PR so the tablet can test it today.
Why: The in-app update on the tablet closed the app when the user allowed installs and never finished (2026-12-08).
Supersedes: nothing.

## D-071 · 2026-12-09
What: A manual run of the Android workflow (`gh workflow run android.yml`) on `main` publishes a dev release like a push does.
Why: A manual run built the APK but published nothing, so a test that needed a newer build to update to had none (2026-12-09).
Supersedes: publishing on push only.

## D-072 · 2026-12-24
What: `android.yml` gets a `patches` job that adds bsdiff update patches from the 4 older dev builds to each new dev release, through koedx/apkdelta's reusable workflow. armeabi-v7a APK only; the job never has the signing key. The install command is corrected everywhere to `apd upgrade amvc`.
Why: Approved by the user (lgtm, 2026-12-24). A patch from the previous build is 0.03 MB where the range delta is 3.0 MB and the APK 9.8 MB (run 46 → run 49). `apd update` was renamed `apd upgrade` in apd 0.7.0, so the old command no longer works.
Supersedes: range deltas as the only way to update by apd (they remain the fallback).
