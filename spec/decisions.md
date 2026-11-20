# Decision log

Append-only. Each entry: what, why, what it supersedes. Entries are never edited afterwards; a later entry supersedes an earlier one.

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
