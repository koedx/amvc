# Build and signing

## Project layout
- Application id and package `app.softfog.amvc` (chosen by the user; never change it without asking). Engine module namespace `app.softfog.amvc.engine`. The GitHub repository stays `koedx/amvc`.
- `:app` — Android UI (Compose); depends on `:engine`.
- `:engine` — Android library holding everything that converts: probing, geometry, GPU pipeline, native code. Pure logic is covered by JVM unit tests.
  - `engine/ffmpeg/` — the FFmpeg and dav1d build: `versions.env` (pinned versions, SHA-256s, NDK version), `components.sh` (enabled FFmpeg components), `build.sh` (static libraries per ABI into `engine/ffmpeg/out/`, ignored by git). It lives beside the module it feeds, not in `tools/`, because it shapes the APK and `android.yml` ignores `tools/`.
  - `engine/src/main/cpp/` — `libamvc.so`: amvc's C code (JNI entry points, the encoders' glue, the downscale, the decode front ends), linked with the static FFmpeg and dav1d libraries by CMake through Gradle's `externalNativeBuild`. Only `Java_*` symbols are exported.
- `tools/` — `calib/` (calibration clip generator), `testclips/` (input test clip generator), `bench/` (`baseline.fish`, `concurrency.fish` and `suite.fish` Termux benchmarks, `getclips.fish` test clip download).

## Toolchain
- Kotlin, Jetpack Compose, Room, WorkManager.
- Android Gradle Plugin 9.5 with built-in Kotlin, Kotlin 2.4, Gradle 9.8, compileSdk and targetSdk 37, Java 17.
- Release builds are shrunk with R8.
- Native code built with the NDK (version pinned in `engine/ffmpeg/versions.env`, read by Gradle too) and called through JNI. The AMV muxer is Kotlin (D-045).
- FFmpeg and dav1d: pinned stable releases, linked statically into `libamvc.so` (`04-engine.md`, FFmpeg build).
- minSdk 29 (matches the tablet; performance-point codec queries need API 29).
- ABIs: `armeabi-v7a` and `arm64-v8a`. Each build makes two APKs from an ABI split: universal (both ABIs, so other devices run native 64-bit code) and armeabi-v7a only (for the tablet, which never loads the 64-bit library). Same version code and signature, so either installs over the other. x86 and x86_64 copies of AndroidX libraries are excluded.

## CI (GitHub Actions)
- `android.yml`: installs the pinned NDK, restores or builds the static FFmpeg and dav1d libraries (cached by a hash of `engine/ffmpeg/`'s three inputs), checks the AMV encoders and makes the muxer's reference files, the native downscale, and the decode front ends against files made by the runner's own ffmpeg (`04-engine.md`), then unit tests, lint, signed release APK, a unit test summary (tests and skips per class) and an APK size report in the job summary (both APKs against the previous dev build, native libraries per ABI). The tablet cannot build on-device.
  - Push to `main`: publishes a pre-release tagged `dev-<sha7>-run<N>` (N the workflow run number) with both APKs (`amvc-VERSION-SHA.apk`, `amvc-VERSION-SHA-armeabi-v7a.apk`) and the encoder check archive, then deletes all but the newest 5 `dev-*` pre-releases with their tags (D-062). A re-run of the same run replaces its assets. On the tablet `apkdelta amvc` installs the newest as a delta (`apps/amvc.toml` in koedx/apkdelta: asset `amvc-*-armeabi-v7a.apk`, rule `run-number`).
  - Tag `v*`: publishes a normal release with both APKs (`amvc-VERSION-SHA.apk` and `amvc-VERSION-SHA-armeabi-v7a.apk`), which ObtainX can track (filter on `armeabi-v7a` for the tablet).
  - Pull requests build unsigned.
- `calibration.yml`: regenerates the calibration clips when `tools/calib/` changes and publishes them on the `calibration` pre-release.
- `testclips.yml`: regenerates the input test clips when `tools/testclips/` changes and publishes them on the `testclips` pre-release (`12-test-media.md`). The source video is cached between runs.

## Local layout (tablet, Termux home)
- `~/dev/amvc/` is the project folder. The git clone is `~/dev/amvc/repo/`. Everything outside git sits beside it: `keys/` (signing keystore), `testclips/` (input test clips, `12-test-media.md`).
- No APKs are kept in the project folder: apkdelta caches every app's APKs centrally in `~/dev/apkdelta/apks/<app>/`.

## Signing
- A dedicated keystore for amvc, separate from any other app's.
- Keystore type PKCS12. The store password and key password are the same value, because PKCS12 does not support separate ones.
- Repository secrets: `SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_PASSWORD`, `SIGNING_KEY_ALIAS`.
- On the tablet the keystore lives at `~/dev/amvc/keys/amvc-release.jks`: in the project folder, outside the git clone, mode 700.
- The keystore file and its password are backed up off the device. Losing either means no future update can install over an existing copy.

## Permissions
- All files access (`MANAGE_EXTERNAL_STORAGE`), for scanning whole folders and mirroring trees. The app is sideloaded, so Play Store policy does not apply.
- Foreground service for long conversions, notifications.
- No network permission is needed.

## Licensing
- FFmpeg is built under the LGPL 2.1 or later, with no GPL or nonfree parts (`build.sh` fails otherwise), and linked statically into `libamvc.so`. dav1d is BSD-2-Clause.
- amvc's own code is MIT licensed (`LICENSE`). The repository and its releases are public, so every published APK is distributed under the LGPL's conditions (D-064).
- Each APK carries `assets/licenses/`: FFmpeg's LGPL 2.1 text and `LICENSE.md`, dav1d's BSD-2-Clause text, and `NOTICE.txt` naming both versions, their source tarballs and how to relink (amvc's MIT source with the build scripts; the MIT terms allow the modification and reverse engineering the LGPL requires). Each release's notes name both libraries too. The About screen will show these files.

## Versioning
`APP_VERSION` (semantic) and `REVISION_DATE` (ISO date) are separate constants, shown together in the HUD.
