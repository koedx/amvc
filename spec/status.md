# Status

Spec version 0.8.0 · Revision date 2026-11-22. The app is a decode benchmark only (v0.0.2); no converter exists yet. Input test clips are built in CI (`12-test-media.md`).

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
- On 1080p HEVC, VP9 and broadcast H.264, where one hardware decoder beats software alone, a hardware plus software mix beats either alone. Test: `concurrency.fish` on D05, D08, D19.
- The MediaCodec failures on the 10-bit clips (D04, D06, D09, D11, E18) are hangs, not out-of-memory kills. The summary said KILLED (signal 9) because the watchdog's KILL after TERM gives the same exit code; the fixed `suite.fish` tells them apart. Test: rerun those five clips.
- The tablet's MediaCodec decoders refuse 8-bit 2160p as well as 10-bit 2160p (only 10-bit was tested; no 8-bit 2160p clip exists).
- The AV1 clips' audio decodes cleanly (the check flagged only dav1d's harmless frame-size notice). Test: rerun D10-D12 with the fixed `suite.fish`.
- 8-bit H.264 at 360p, 720p and 1080p (D01-D03) follows the pattern of the other H.264 clips; not yet run in the suite.
- amvc's own FFmpeg build decodes as fast as Termux's ffmpeg, on which all software measurements were made.
- Whether bitrate or interlacing must split auto-tune source classes (broadcast 1080i H.264 favoured hardware, lighter 1080p H.264 favoured software).
- Full conversion with software decoding (decode, downscale and encode sharing the four cores) stays well above the hardware decoder's 95-105 fps on 720p H.264.
- The extra software decoders and demuxers keep the APK at an acceptable size.
- `fallocate` in keep-size mode works on the tablet's internal shared storage and on its SD card (FAT32/exFAT); otherwise only the free-space checks guard against a full disk.
- A native NEON downscale from the decoder's planes costs only a few milliseconds per 720p frame on the tablet, keeping the CPU path at the decode limit.
- The GPU path could reach the decode limit with pipelining (several frames in flight); not pursued while the CPU path is at the limit.
- A 15 fps floor and a light-denoise cap are watchable on the player; denoise saves a useful share of bytes.

## Open questions
- Whether the Clip Sport player resumes cleanly from truncated-and-continued files (expected, since it plays finished files only).
- Whether native 64-bit builds are needed beyond the tablet's 32-bit target (included anyway, see D-004).
- Input handling the test clips exercise but the spec does not settle yet:
  - display-rotation tags (E01, E18): rotate to upright, presumably;
  - anamorphic pixels (D13, E03): use the display aspect ratio, presumably;
  - interlaced sources (D13, D19): which deinterlacer, and whether to detect interlacing or trust the flags;
  - HDR sources (D07, E18): tone-map to SDR, and with what;
  - downmix of 5.1 and 7.1 to mono: coefficients, and keeping the centre channel;
  - several audio tracks (E13): the default track, the first, or a language preference;
  - baked-in black bars (E04): detect and crop, or keep;
  - audio-only files and MP3s with cover art (E11, E12): reject, or convert with a black or still picture;
  - damaged files (E30-E32): convert what is readable, or stop with a message.
