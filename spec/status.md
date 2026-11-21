# Status

Spec version 0.5.0 · Revision date 2026-11-21. The app is a decode benchmark only (v0.0.2); no converter exists yet.

## UNVERIFIED claims
- The player shows a "format error" at the end of the calibration clips instead of returning to the list or advancing. Cause unknown (firmware quirk or something in the file). Test: play a file made by the original script; the clips' structure (250 video and 250 audio chunks, `AMV_END_` trailer, header duration 10 s) was checked and looks normal.
- The 2x offset (x = 64) was not separately measured; 2x is no longer a built-in profile.
- Checkpointing costs under 1% of runtime on the tablet's storage.
- Write-ahead logging memory overhead is acceptable on the tablet.
- A resumed file has no audible audio discontinuity at the resume point.
- The 64:45 side-trim target matches what the user wants (inherited from the original script).
- All files access is enough to read and write the user's folders on the tablet.
- JDK 17 in Termux creates a PKCS12 keystore by default and ignores a separate key password.
- The Ruizu firmware plays AMV files whose picture is centred with black borders inside the window without issue.
- amvc's JNI encoder path ignores quality options exactly as the ffmpeg command line does.
- Real video averages 2 to 4 KB per frame at 160 x 128, giving 310 to 440 MB per hour (synthetic patterns measured only).
- The player accepts frame rates other than 25 and 30.
- Running several decoders at once (extra hardware instances, or software decoders on idle cores) raises total throughput on the tablet. Settled by `tools/bench/concurrency.fish`.
- A native NEON downscale from the decoder's planes costs only a few milliseconds per 720p frame on the tablet, keeping the CPU path at the decode limit.
- The GPU path could reach the decode limit with pipelining (several frames in flight); not pursued while the CPU path is at the limit.
- A 15 fps floor and a light-denoise cap are watchable on the player; denoise saves a useful share of bytes.

## Open questions
- Whether the Clip Sport player resumes cleanly from truncated-and-continued files (expected, since it plays finished files only).
- Whether native 64-bit builds are needed beyond the tablet's 32-bit target (included anyway, see D-004).
