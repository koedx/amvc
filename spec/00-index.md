# amvc — spec index

Each topic file states the **current design only** and is edited in place. The spec has no version of its own; a state is named by its commit. Anything not yet confirmed is marked UNVERIFIED where stated and has an item in `pending/` (older ones are still listed in `status.md`).

| File | Topic |
|---|---|
| `01-target-devices.md` | Player and tablet hardware the app is optimized for |
| `02-amv-format.md` | What the AMV container and codecs require |
| `03-geometry.md` | Output frame size, visible window, scaling rules |
| `04-engine.md` | Conversion pipeline, device probing, concurrency |
| `05-resume-state.md` | Checkpoints, `.part` files, storage preflight and reservation, database, recovery |
| `06-batch-naming.md` | Batch scan, no-clobber rules, naming template |
| `07-ui.md` | Screens, progress readouts, log panel, look and feel |
| `08-estimation.md` | Analyze panel, sampling, runtime prediction |
| `09-build-signing.md` | Toolchain, CI, ABIs, signing, permissions |
| `10-size-quality.md` | Why there is no quality slider; size model and size levers |
| `11-profiles-tuning.md` | Output profiles and engine tuning as editable data; import and export |
| `12-test-media.md` | Input test clips: what each checks, how they are built and used |
| `decisions/` | Decisions, one file each, never edited afterwards |
| `decisions.md` | Closed log, D-001 to D-072 |
| `pending/` | Open items, one file each, deleted when closed |
| `status.md` | UNVERIFIED claims and open questions from before `pending/`; each moves there when next touched |

## Phases
- v0.0.x: decode benchmark, Termux baseline, calibration clips, input test clips (current)
- v0.1: engine, single file, resume, progress. Build order, one commit per step with CI green before the next:
  1. FFmpeg + dav1d build in CI (pinned latest stable, SHA-256 checked; armeabi-v7a and arm64-v8a with NEON; LGPL; static into `libamvc.so`; cached by build-script hash); report APK size.
  2. JNI to FFmpeg's AMV video and audio encoders; CI checks byte-identical output against the ffmpeg command line.
  3. AMV muxer in Kotlin (header, interleaved chunks, duration, trailer, reopen and truncate to a checkpoint); native `fallocate` keep-size; JVM tests byte-compare with FFmpeg's AMV muxer.
  4. Native NEON downscale (8/10-bit planes, strides, rotation, pixel shape, field selection, capped trim, borders, limited to full range, HDR tone-map at output size) with a scalar C version tested on the CI host; tablet timing in the app's bench screen.
  5. Decode front ends: FFmpeg probes and demuxes everything; hardware video through MediaCodec, fed from that demuxer; software video decoded natively; audio always through FFmpeg (downmix, resample, limiter) (`04-engine.md`, Decode front ends).
  6. Job: frame-rate conversion, interleave, 5 s checkpoints (fsync before the row), Room resume, foreground service with Pause and Cancel, single-file preflight (storage, audio track, damage policy), minimal screen (file, output folder, Start, Pause, Resume, progress) beside the bench tab. Design D-068 (`04-engine.md`, Job), built as 6a (file access, pre-rolled audio seek, gap rule), 6b (job loop), 6c (database, fingerprint, preflight), 6d (worker and service), 6e (Convert tab); APP_VERSION 0.0.11. The `step6` bench plan (the clip set converted, crash-and-resume runs, peak memory per run) ran on the tablet 2026-12-25 UTC (`04-engine.md`, Measurements); its three resume faults are fixed, confirmed there with the `resume` plan. Next: the checks by hand and on the player (`pending/`).
  Between 5 and 6: bench plans (D-061), one tap runs the tablet checks over the clips folder and writes a results file (`07-ui.md`, Bench plans).
  Also between 5 and 6, v0.0.9: in-app updater and About from softfog core (D-065, D-066); verified on the tablet 2026-12-07.
  v0.0.10: changelog and release notes (D-067, softfog core 0.2.0); built, tablet check pending.
  Then the tablet verification: convert the clip set and play it on the player. Decoder choice in v0.1 is a rule (`04-engine.md`, Decoder rule) with a per-file override; timed auto-tune comes with v0.2. Not in v0.1: batch, naming, queue, Analyze, GPU path, several files at once.
- v0.2: batch, naming templates, job queue, timed pipeline auto-tune, concurrency
- v0.3: Analyze panel and estimates
- v0.4: polish
