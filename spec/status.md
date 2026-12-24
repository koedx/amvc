# Status

Spec version 0.10.1 · Revision date 2026-12-08. The app is a decode benchmark only (v0.0.10, with bench plans, D-061, a storage check, the in-app updater, About and licences from softfog core, D-065, D-066, verified on the tablet 2026-12-07 by updating from build 31 to 33 in the app, and changelogs with What's new, D-067); no converter exists yet. v0.1 step 1 (FFmpeg and dav1d in `libamvc.so`) is done and verified on the tablet (v0.0.3 shows "FFmpeg 9.1 · dav1d 1.5.5 · 53 decoders"); step 2 (the AMV encoders through JNI, checked byte for byte against the command line in CI and on the tablet) is done; step 3 (the AMV muxer in Kotlin, byte-identical to FFmpeg's with resume, and keep-size reservation) is done; step 4 (the native downscale, checked against a reference in CI and NEON against scalar under qemu) is done; step 5 (the decode front ends: FFmpeg probe and demux, MediaCodec fed from FFmpeg's packets, software decoding into the downscale with the added pixel layouts, the audio reader with downmix, resample, timeline and limiter, the decoder rule) is built in v0.0.7 (D-060), its checks pass on both ABIs under qemu-user, and it ran on the tablet with the `step5` bench plan in v0.0.8 (2026-12-04, `04-engine.md`, Measurements): all 31 runs completed without decode errors. Step 6 (job) is designed (D-068) and built in v0.0.11 (6a to 6e): the job loop with its JVM tests (stopped, crashed and resumed output byte-identical to an uninterrupted run), the pre-rolled audio resume (bit-identical in CI), Room, the worker and the Convert tab; the `step6` bench plan (converting the clip set with kill-and-resume runs, peak memory) is still to come, and nothing of step 6 has run on the tablet yet. The native downscale's tablet speed was measured with v0.0.6 (`04-engine.md`, Measurements: 3.2 ms per 720p frame, 6.2 ms per 1080p frame, NEON). Input test clips are built in CI (`12-test-media.md`). The local layout (clone in `repo/`, `keys/` and `testclips/` beside it, D-058) is in use on the tablet; `getclips.fish` found all 52 clips intact in `~/dev/amvc/testclips` with no network (2026-12-02).

## UNVERIFIED claims
- Step 6 on the tablet: a conversion from the Convert tab plays on the player; Pause, Cancel (Resume and Discard), a reboot and an update install resume from the last checkpoint; the notification's actions work; the foreground service survives with the screen off.
- The `.part` file name is kept by the tablet's storage providers (`createDocument` with `application/octet-stream` may append an extension on some providers).
- The player shows a "format error" at the end of the calibration clips instead of returning to the list or advancing. Cause unknown (firmware quirk or something in the file). Test: play a file made by the original script; the clips' structure (250 video and 250 audio chunks, `AMV_END_` trailer, header duration 10 s) was checked and looks normal.
- The 2x offset (x = 64) was not separately measured; 2x is no longer a built-in profile.
- Checkpointing costs under 1% of runtime on the tablet's storage.
- Write-ahead logging memory overhead is acceptable on the tablet.
- A resumed file has no audible audio discontinuity at the resume point. With 500 ms of pre-roll the resumed samples equal the uninterrupted ones bit for bit in CI (FLAC and AAC below the limiter's ceiling, both ABIs, 2026-12-08); a loud passage at the resume point (limiter acting) and the player are UNVERIFIED.
- The `onTimeout` pause on Android 15 and later (6 h per 24 h for `dataSync` and `mediaProcessing`) leaves a resumable item. Test: shorten the limit with `adb shell device_config put activity_manager media_processing_fgs_timeout_duration <ms>` on an Android 15+ device.
- The 64:45 side-trim target, capped at 20% of the width, matches what the user wants on the player (inherited from the original script; check with D03 and E05).
- All files access is enough to read and write the user's folders on the tablet.
- JDK 17 in Termux creates a PKCS12 keystore by default and ignores a separate key password.
- The Ruizu firmware plays AMV files whose picture is centred with black borders inside the window without issue.
- Real video averages 2 to 4 KB per frame at 160 x 128, giving 310 to 440 MB per hour. Measured so far: 1.93-1.98 KB per frame on the NASA camera footage of D02, D03 and D05 (v0.0.6 bench, 2026-11-28), just under the range; the user's usual sources (anime, film) are not measured yet.
- The player accepts frame rates other than 25 and 30.
- On 1080p HEVC, VP9 and H.264 at release bitrates, where one hardware decoder beats software alone, a hardware plus software mix beats either alone. Test: `concurrency.fish` on D03, D05, D08.
- Where the bitrate band edges of auto-tune source classes lie (1080p H.264: software wins at 1 Mbps, hardware at 5 Mbps); two bands per resolution are assumed.
- `fallocate` in keep-size mode on the tablet's SD card (FAT32/exFAT). Internal shared storage refuses it (ENOTSUP, measured 2026-11-27); the SD card is reached through the same sdcardfs layer, so the same result is expected. Test: bench tab, Storage check on an SD card folder.
- The player decodes AMV frames as BT.601, so converting BT.709 sources to BT.601 gives correct colours. Test: a colour-bars clip from a BT.709 source, converted, against the same bars from a BT.601 source.
- The GPU path could reach the decode limit with pipelining (several frames in flight); not pursued while the CPU path is at the limit.
- The mono downmix keeps dialogue clear and the peak limiter is inaudible on the player (D03, E19-E28: beep on the centre channel audible).
- Damaged sources (E30, E32) convert up to the damage or around it with sync intact, and the decode-error count reflects what is visible.
- Tone-mapped HDR sources (D07, E18) look natural on the player: brightness, skin tones, no washed-out or clipped highlights.
- A 15 fps floor and a light-denoise cap are watchable on the player; denoise saves a useful share of bytes.
- The decoder rule's H.264 threshold (0.04 bits per pixel per frame) picks the faster decoder on the tablet. Measured: hardware wins at 0.103 (D03), ties at 0.160 (Jellyfin 1080p 20 Mbps 60 fps, but at a quarter of the CPU). Test: bench both decoders on 1080p H.264 near the threshold.
- The tablet's MediaTek decoder gives interlaced H.264 as woven frames, so reading one field is correct. Test: D19.
- Outside the tablet, hardware-first is the better default (no other device measured).
- Hardware AV1 decoders accept FFmpeg's AV1 packets without a bitstream filter (the tablet has no hardware AV1).
- On Android 13 and later, hardware 10-bit decoding with P010 output works with the downscale.
- The 5 s first-frame deadline replaces a hardware decoder that gives neither a picture nor an error. On the tablet amvc's path gets an `IllegalStateException` on 10-bit and hands over at once (D04, D06, 2026-12-04), so the deadline itself has not run.
- The decoder list matches MediaTek's advertised profiles and levels: no "may not support this file" on D02, D03, D05 and D08.
- The bench plan's stall watchdog stops a hung run (the `step5` plan ran end to end on the tablet, 2026-12-04, with no stall to stop).
- v0.0.10's What's new: the update card shows the next build's highlights and commit, ⓘ opens the notes of every build since the installed one, links in them open, and About shows What's new in 0.0.10 (unreleased) and the full changelog. Test: update to the first 0.0.10 build in the app, then to the next one.
- The busy rule holds: an update started during a bench run stops with "a benchmark is running", and Run is disabled while an update installs.
- `release.yml` promotes a dev build to a stable `v*` release, and its fallback dispatch builds the tag (no stable release exists yet).
- The per-run `dev-*` pre-releases (D-062) install as deltas with `apd upgrade amvc`, and CI's pruning keeps 5. The first one (`dev-d897d50-run29`, 2026-12-04) was a full download: apkdelta found nothing reusable in the v0.0.7 installed from the old rolling `dev` release. Test: the next build.
- The tablet's system file picker opens at the location passed (`DocumentsContract.EXTRA_INITIAL_URI`) for both bench pickers (D-059).

## Open questions
- Why resident memory stayed near 400-450 MiB into the run after a 2160p software run (392 MiB at the start of sw-D08 after D07, 449 MiB at au-E20 after D12, peak 462 MiB) before dropping to about 80 MiB, and whether a job releases a software decoder's memory when it ends. The bench reports the peak since the app started, so per-run peaks are not visible yet.
- Whether the Clip Sport player resumes cleanly from truncated-and-continued files (expected, since it plays finished files only).
- Whether native 64-bit builds are needed beyond the tablet's 32-bit target (included anyway, see D-004).
