# amvc
Resumable batch AMV converter for Android.

Converts video to the AMV format used by small Chinese-firmware MP3/MP4 players (target: SanDisk Clip Sport running Ruizu firmware). Optimized for a low-RAM 32-bit Android 10 tablet and adapts to the hardware it finds on other devices.

**Status:** v0.0.8 — decode benchmark (the converter's decode front ends, hardware and software, the native downscale, audio) with bench plans, and storage check; converter in progress (v0.1). See `spec/00-index.md` for the design.

- APK: a `dev-<sha>-run<N>` pre-release on every push to `main` (the newest 5 are kept): `amvc-VERSION-SHA.apk` (universal) or `amvc-VERSION-SHA-armeabi-v7a.apk` (32-bit ARM only, about 7 MB smaller). On the tablet: `apd upgrade amvc`.
- Calibration clips: the `calibration` pre-release.
- Termux benchmarks: `fish tools/bench/baseline.fish [-t SECONDS] VIDEO` and `fish tools/bench/concurrency.fish [-t SECONDS] VIDEO`.

## License
MIT (`LICENSE`). The APK also contains FFmpeg (LGPL 2.1 or later) and dav1d (BSD 2-Clause); their texts and source locations are in `app/src/main/assets/licenses/`.
