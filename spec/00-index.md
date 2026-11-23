# amvc — spec index

Spec version: 0.8.1 · Revision date: 2026-11-23

Note: the app tracks `APP_VERSION` (semantic) and `REVISION_DATE` (ISO date) as two separate constants and shows both together in the HUD. The line above is the spec's own version, not the app's.

Each topic file states the **current design only** and is edited in place. History lives in `decisions.md` (append-only). Anything not yet confirmed is marked UNVERIFIED where stated and listed in `status.md`.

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
| `decisions.md` | Append-only dated decision log |
| `status.md` | UNVERIFIED claims and open questions |

## Phases
- v0.0.x: decode benchmark, Termux baseline, calibration clips, input test clips (current)
- v0.1: engine, single file, resume, progress
- v0.2: batch, naming templates, job queue
- v0.3: Analyze panel and estimates
- v0.4: polish
