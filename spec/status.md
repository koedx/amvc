# Status

Spec version 0.2.0 · Revision date 2026-11-20. The app is a decode benchmark only (v0.0.1); no converter exists yet.

## UNVERIFIED claims
- The Ruizu firmware frame is 160 x 128 and the visible window starts at x = 32 (native) or x = 64 (2x). Settled by the calibration clip.
- Native 160 x 128 is the better default than 2x on the player.
- The 2x profile may cause stutter because the player's chip must downscale it.
- The hardware-decode pipeline is faster than the original script. Settled by the first benchmark on the tablet.
- GPU readback of the small frame is cheap on the tablet's graphics chip.
- Checkpointing costs under 1% of runtime on the tablet's storage.
- Write-ahead logging memory overhead is acceptable on the tablet.
- A resumed file has no audible audio discontinuity at the resume point.
- The 64:45 side-trim target matches what the user wants (inherited from the original script).
- All files access is enough to read and write the user's folders on the tablet.
- JDK 17 in Termux creates a PKCS12 keystore by default and ignores a separate key password.
- The tablet's GPU supports high-precision fragment shaders (needed for exact texture addressing at 1920+ px).
- Reading back the small frame (glReadPixels) is cheap enough not to stall the decoder on the tablet.
- The Ruizu firmware plays AMV files whose picture is centred with black borders inside the window without issue.

## Open questions
- Whether the Clip Sport player resumes cleanly from truncated-and-continued files (expected, since it plays finished files only).
- Whether native 64-bit builds are needed beyond the tablet's 32-bit target (included anyway, see D-004).
