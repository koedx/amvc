# Status

Spec version 0.9.11 · Revision date 2026-12-03. The app is a decode benchmark only (v0.0.8, with bench plans, D-061, and a storage check); no converter exists yet. v0.1 step 1 (FFmpeg and dav1d in `libamvc.so`) is done and verified on the tablet (v0.0.3 shows "FFmpeg 9.1 · dav1d 1.5.5 · 53 decoders"); step 2 (the AMV encoders through JNI, checked byte for byte against the command line in CI and on the tablet) is done; step 3 (the AMV muxer in Kotlin, byte-identical to FFmpeg's with resume, and keep-size reservation) is done; step 4 (the native downscale, checked against a reference in CI and NEON against scalar under qemu) is done; step 5 (the decode front ends: FFmpeg probe and demux, MediaCodec fed from FFmpeg's packets, software decoding into the downscale with the added pixel layouts, the audio reader with downmix, resample, timeline and limiter, the decoder rule) is built in v0.0.7 (D-060) and its checks pass on both ABIs under qemu-user; on the tablet it is not yet run. The native downscale's tablet speed was measured with v0.0.6 (`04-engine.md`, Measurements: 3.2 ms per 720p frame, 6.2 ms per 1080p frame, NEON). Input test clips are built in CI (`12-test-media.md`). The local layout (clone in `repo/`, `keys/` and `testclips/` beside it, D-058) is in use on the tablet; `getclips.fish` found all 52 clips intact in `~/dev/amvc/testclips` with no network (2026-12-02).

## UNVERIFIED claims
- The player shows a "format error" at the end of the calibration clips instead of returning to the list or advancing. Cause unknown (firmware quirk or something in the file). Test: play a file made by the original script; the clips' structure (250 video and 250 audio chunks, `AMV_END_` trailer, header duration 10 s) was checked and looks normal.
- The 2x offset (x = 64) was not separately measured; 2x is no longer a built-in profile.
- Checkpointing costs under 1% of runtime on the tablet's storage.
- Write-ahead logging memory overhead is acceptable on the tablet.
- A resumed file has no audible audio discontinuity at the resume point.
- The 64:45 side-trim target, capped at 20% of the width, matches what the user wants on the player (inherited from the original script; check with D03 and E05).
- All files access is enough to read and write the user's folders on the tablet.
- JDK 17 in Termux creates a PKCS12 keystore by default and ignores a separate key password.
- The Ruizu firmware plays AMV files whose picture is centred with black borders inside the window without issue.
- Real video averages 2 to 4 KB per frame at 160 x 128, giving 310 to 440 MB per hour. Measured so far: 1.93-1.98 KB per frame on the NASA camera footage of D02, D03 and D05 (v0.0.6 bench, 2026-11-28), just under the range; the user's usual sources (anime, film) are not measured yet.
- The player accepts frame rates other than 25 and 30.
- On 1080p HEVC, VP9 and H.264 at release bitrates, where one hardware decoder beats software alone, a hardware plus software mix beats either alone. Test: `concurrency.fish` on D03, D05, D08.
- The tablet's MediaCodec decoders refuse 8-bit 2160p as well as 10-bit 2160p (only 10-bit was tested; no 8-bit 2160p clip exists).
- amvc's own FFmpeg build decodes as fast as Termux's ffmpeg, on which all software measurements were made. Test: bench tab, Native with FFmpeg software, on the D clips; compare with `suite.fish`'s software column (`04-engine.md`, Measurements).
- Where the bitrate band edges of auto-tune source classes lie (1080p H.264: software wins at 1 Mbps, hardware at 5 Mbps); two bands per resolution are assumed.
- Full conversion with software decoding (decode, downscale and encode sharing the four cores) stays well above the hardware decoder's 95-105 fps on 720p H.264. Test: bench tab, Native + encode with FFmpeg software on D02.
- `fallocate` in keep-size mode on the tablet's SD card (FAT32/exFAT). Internal shared storage refuses it (ENOTSUP, measured 2026-11-27); the SD card is reached through the same sdcardfs layer, so the same result is expected. Test: bench tab, Storage check on an SD card folder.
- The player decodes AMV frames as BT.601, so converting BT.709 sources to BT.601 gives correct colours. Test: a colour-bars clip from a BT.709 source, converted, against the same bars from a BT.601 source.
- The GPU path could reach the decode limit with pipelining (several frames in flight); not pursued while the CPU path is at the limit.
- The mono downmix keeps dialogue clear and the peak limiter is inaudible on the player (D03, E19-E28: beep on the centre channel audible).
- Damaged sources (E30, E32) convert up to the damage or around it with sync intact, and the decode-error count reflects what is visible.
- Tone-mapped HDR sources (D07, E18) look natural on the player: brightness, skin tones, no washed-out or clipped highlights.
- A 15 fps floor and a light-denoise cap are watchable on the player; denoise saves a useful share of bytes.
- The decoder rule's H.264 threshold (0.04 bits per pixel per frame) picks the faster decoder on the tablet. Test: bench both decoders on 1080p H.264 near the threshold.
- Above 1080p, the tablet's hardware decoder is worth trying for 8-bit sources it advertises.
- The tablet's MediaTek decoder gives interlaced H.264 as woven frames, so reading one field is correct. Test: D19.
- Outside the tablet, hardware-first is the better default (no other device measured).
- Hardware AV1 decoders accept FFmpeg's AV1 packets without a bitstream filter (the tablet has no hardware AV1).
- On Android 13 and later, hardware 10-bit decoding with P010 output works with the downscale.
- The tablet's MediaTek decoders accept FFmpeg's packets (Annex B, H.264 parameter sets split into `csd-0` and `csd-1`) and decode as fast as through Android's extractor. Test: bench tab, Native and Native + encode with the hardware decoder on D02, D03, D05, D08 and D19; compare with the v0.0.6 figures (`04-engine.md`, Measurements).
- The hand-over to software works on the tablet: a hardware decoder that gives no picture (D04, D06 with the hardware decoder picked on the bench) is replaced within 5 s, and the report names the reason.
- The decoder list matches MediaTek's advertised profiles and levels: no "may not support this file" on D02, D03, D05 and D08.
- Software decoding stays within the tablet's memory at 2160p with one thread per core (D07, D12): peak resident memory in the bench report.
- The audio front end runs well above real time on the tablet for the heaviest audio (TrueHD, DTS, FLAC 7.1 at 96 kHz, PCM 24-bit 96 kHz: E21-E25). Test: bench tab, Audio only.
- Bench plans (D-061) run end to end on the tablet: the built-in `step5` plan finds the clips, the results file is written and synced after every run, Copy results works, and the stall watchdog stops a hung hardware decoder. Test: Run plan with `step5`.
- The tablet's Termux file provider grants a persisted folder (tree) on `~/dev/amvc/testclips` that amvc can list, read and create the results file in (`07-ui.md`, Bench plans). Fallback: a copy of the clips in a shared folder.
- The per-run `dev-*` pre-releases (D-062) install as deltas with `apkdelta amvc` (the first one seeded from the v0.0.7 installed from the old rolling `dev` release, same key), and CI's pruning keeps 5.
- The tablet's system file picker opens at the location passed (`DocumentsContract.EXTRA_INITIAL_URI`) for both bench pickers (D-059).

## Open questions
- Whether the Clip Sport player resumes cleanly from truncated-and-continued files (expected, since it plays finished files only).
- Whether native 64-bit builds are needed beyond the tablet's 32-bit target (included anyway, see D-004).
