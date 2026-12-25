# Status

v0.1 steps 1 to 5 are done and checked on the tablet (`04-engine.md`, Measurements). Step 6, the job with the Convert tab (v0.0.11), is built and its tests pass; nothing of it has run on the tablet yet. The next check is the `step6` bench plan (`pending/run-step6-plan.md`).

The items below date from before `pending/`; each moves there when it is next touched.

## UNVERIFIED claims
- The player shows a "format error" at the end of the calibration clips instead of returning to the list or advancing. Cause unknown (firmware quirk or something in the file). Test: play a file made by the original script; the clips' structure (250 video and 250 audio chunks, `AMV_END_` trailer, header duration 10 s) was checked and looks normal.
- The 2x offset (x = 64) was not separately measured; 2x is no longer a built-in profile.
- Write-ahead logging memory overhead is acceptable on the tablet.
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
- Whether the Clip Sport player resumes cleanly from truncated-and-continued files (expected, since it plays finished files only).
- Whether native 64-bit builds are needed beyond the tablet's 32-bit target (included anyway, see D-004).
