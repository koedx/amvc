# amvc
Resumable batch AMV converter for Android.

Converts video to the AMV format used by small Chinese-firmware MP3/MP4 players (target: SanDisk Clip Sport running Ruizu firmware). Optimized for a low-RAM 32-bit Android 10 tablet and adapts to the hardware it finds on other devices.

**Status:** v0.0.2 — decode benchmark only. See `spec/00-index.md` for the design.

- APK: the `dev` pre-release (`amvc-dev.apk`), rebuilt on every push to `main`.
- Calibration clips: the `calibration` pre-release.
- Termux benchmarks: `fish tools/bench/baseline.fish [-t SECONDS] VIDEO` and `fish tools/bench/concurrency.fish [-t SECONDS] VIDEO`.
