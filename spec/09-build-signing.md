# Build and signing

## Project layout
- Application id and package `app.softfog.amvc` (chosen by the user; never change it without asking). Engine module namespace `app.softfog.amvc.engine`. The GitHub repository stays `koedx/amvc`.
- `:app` — Android UI (Compose); depends on `:engine`.
- `:engine` — Android library holding everything that converts: probing, geometry, GPU pipeline, later the native code. Pure logic is covered by JVM unit tests.
- `tools/` — `calib/` (calibration clip generator), `testclips/` (input test clip generator), `bench/` (`baseline.fish`, `concurrency.fish` and `suite.fish` Termux benchmarks, `getclips.fish` test clip download).

## Toolchain
- Kotlin, Jetpack Compose, Room, WorkManager.
- Android Gradle Plugin 9.5 with built-in Kotlin, Kotlin 2.4, Gradle 9.8, compileSdk and targetSdk 37, Java 17.
- Release builds are shrunk with R8.
- Native code (FFmpeg pieces and the AMV muxer) built with the NDK through JNI.
- minSdk 29 (matches the tablet; performance-point codec queries need API 29).
- ABIs: `armeabi-v7a` and `arm64-v8a` in one APK, so other devices run native 64-bit code.

## CI (GitHub Actions)
- `android.yml`: unit tests, lint, signed release APK (later preceded by the minimal FFmpeg build). The tablet cannot build on-device.
  - Push to `main`: refreshes the rolling `dev` pre-release with `amvc-dev.apk`.
  - Tag `v*`: publishes a normal release, which ObtainX can track.
  - Pull requests build unsigned.
- `calibration.yml`: regenerates the calibration clips when `tools/calib/` changes and publishes them on the `calibration` pre-release.
- `testclips.yml`: regenerates the input test clips when `tools/testclips/` changes and publishes them on the `testclips` pre-release (`12-test-media.md`). The source video is cached between runs.

## Signing
- A dedicated keystore for amvc, separate from any other app's.
- Keystore type PKCS12. The store password and key password are the same value, because PKCS12 does not support separate ones.
- Repository secrets: `SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_PASSWORD`, `SIGNING_KEY_ALIAS`.
- The keystore file and its password are backed up off the device. Losing either means no future update can install over an existing copy.

## Permissions
- All files access (`MANAGE_EXTERNAL_STORAGE`), for scanning whole folders and mirroring trees. The app is sideloaded, so Play Store policy does not apply.
- Foreground service for long conversions, notifications.
- No network permission is needed.

## Versioning
`APP_VERSION` (semantic) and `REVISION_DATE` (ISO date) are separate constants, shown together in the HUD.
