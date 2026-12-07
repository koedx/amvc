# Build and signing

## Project layout
- Application id and package `app.softfog.amvc` (chosen by the user; never change it without asking). Engine module namespace `app.softfog.amvc.engine`. The GitHub repository stays `koedx/amvc`.
- `:app` — Android UI (Compose); depends on `:engine`.
- `:engine` — Android library holding everything that converts: probing, geometry, GPU pipeline, native code. Pure logic is covered by JVM unit tests.
  - `engine/ffmpeg/` — the FFmpeg and dav1d build: `versions.env` (pinned versions, SHA-256s, NDK version), `components.sh` (enabled FFmpeg components), `build.sh` (static libraries per ABI into `engine/ffmpeg/out/`, ignored by git). It lives beside the module it feeds, not in `tools/`, because it shapes the APK and `android.yml` ignores `tools/`.
  - `engine/src/main/cpp/` — `libamvc.so`: amvc's C code (JNI entry points, the encoders' glue, the downscale, the decode front ends), linked with the static FFmpeg and dav1d libraries by CMake through Gradle's `externalNativeBuild`. Only `Java_*` symbols are exported.
- `softfog/` — git submodule of koedx/softfog (public, MIT): softfog core (`app.softfog:core`), the in-app updater, About and licences screens shared by SoftFog apps (D-065). Included as a composite build (`includeBuild("softfog")` in `settings.gradle.kts`); the commit amvc records pins the version. A fresh clone, and a pull that moves the pointer, needs `git submodule update --init`.
- `tools/` — `calib/` (calibration clip generator), `testclips/` (input test clip generator), `bench/` (`baseline.fish`, `concurrency.fish` and `suite.fish` Termux benchmarks, `getclips.fish` test clip download).

## Toolchain
- Kotlin, Jetpack Compose, Room, WorkManager.
- softfog core (submodule) with AboutLibraries' Android plugin (`com.mikepenz.aboutlibraries.plugin.android`), which collects the Maven libraries for the licences screen; `res/raw/keep.xml` keeps its list through resource shrinking. AGP, Kotlin and AboutLibraries versions equal softfog's catalog (softfog D-004).
- `BuildConfig`: `APP_VERSION`, `REVISION_DATE`, `BUILD_RUN` (`GITHUB_RUN_NUMBER`, 0 locally), `COMMIT` (`GITHUB_SHA`, empty locally), `FFMPEG_VERSION` and `DAV1D_VERSION` (from `versions.env`).
- Android Gradle Plugin 9.5 with built-in Kotlin, Kotlin 2.4, Gradle 9.8, compileSdk and targetSdk 37, Java 17.
- Release builds are shrunk with R8.
- Native code built with the NDK (version pinned in `engine/ffmpeg/versions.env`, read by Gradle too) and called through JNI. The AMV muxer is Kotlin (D-045).
- FFmpeg and dav1d: pinned stable releases, linked statically into `libamvc.so` (`04-engine.md`, FFmpeg build).
- minSdk 29 (matches the tablet; performance-point codec queries need API 29).
- ABIs: `armeabi-v7a` and `arm64-v8a`. Each build makes two APKs from an ABI split: universal (both ABIs, so other devices run native 64-bit code) and armeabi-v7a only (for the tablet, which never loads the 64-bit library). Same version code and signature, so either installs over the other. x86 and x86_64 copies of AndroidX libraries are excluded.

## CI (GitHub Actions)
- `android.yml`: checks out the softfog submodule, checks that AGP, Kotlin and AboutLibraries match softfog's catalog and (on pushes to `main`) that `v<appVersion>` is not already a stable release, installs the pinned NDK, restores or builds the static FFmpeg and dav1d libraries (cached by a hash of `engine/ffmpeg/`'s three inputs), checks the AMV encoders and makes the muxer's reference files, the native downscale, and the decode front ends against files made by the runner's own ffmpeg (`04-engine.md`), then unit tests, lint, signed release APK, a unit test summary (tests and skips per class) and an APK size report in the job summary (both APKs against the previous dev build, native libraries per ABI). The tablet cannot build on-device.
  - Push to `main`: publishes a pre-release tagged `dev-<sha7>-run<N>` (N the workflow run number) with both APKs (`amvc-VERSION-SHA.apk`, `amvc-VERSION-SHA-armeabi-v7a.apk`) and the encoder check archive, then deletes all but the newest 5 `dev-*` pre-releases with their tags (D-062). A re-run of the same run replaces its assets. On the tablet `apkdelta amvc` installs the newest as a delta (`apps/amvc.toml` in koedx/apkdelta: asset `amvc-*-armeabi-v7a.apk`, rule `run-number`).
  - Stable releases (D-066; koedx/apkdelta `docs/design.md`, Release conventions): pushing a tag `vX.Y.Z` runs `release.yml`, which checks the tag against `appVersion` at that commit and promotes the commit's `dev-*` pre-release: its two APKs are copied unchanged into a normal release (marked latest), which the in-app updater's Stable channel and ObtainX track (filter on `armeabi-v7a` for the tablet). If that pre-release was already pruned, `release.yml` dispatches `android.yml` on the tag, which builds and publishes it. The first commit after a stable tag bumps `appVersion`.
  - Pull requests build unsigned.
- Release notes (D-067; koedx/softfog `spec/04-changelog.md`): `CHANGELOG.md` at the repository root (Keep a Changelog, highlights first) is bundled into the APK as `assets/changelog/CHANGELOG.md` and feeds every release's notes through `softfog/tools/release_notes.py`. A dev pre-release gets the Unreleased highlights and the commits since the previous dev build; a stable release gets its version's section, and `release.yml` refuses a tag whose version has none. The licence footer follows the notes' end marker, so the app doesn't show it. `android.yml` builds when `CHANGELOG.md` changes, though not for other Markdown files.
- Releasing: rename Unreleased to `[X.Y.Z] - date` (with an empty Unreleased above) in its own commit, test that commit's dev build, tag it `vX.Y.Z`, then bump `appVersion` in the next commit.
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
- From softfog core's manifest (in-app updater, D-065): `INTERNET` (release checks and the update download only), `REQUEST_INSTALL_PACKAGES` (Android asks the user once), `POST_NOTIFICATIONS` (update progress and "updated"; asked at the first install on Android 13+).

## Licensing
- FFmpeg is built under the LGPL 2.1 or later, with no GPL or nonfree parts (`build.sh` fails otherwise), and linked statically into `libamvc.so`. dav1d is BSD-2-Clause.
- amvc's own code is MIT licensed (`LICENSE`). The repository and its releases are public, so every published APK is distributed under the LGPL's conditions (D-064).
- Each APK carries `assets/licenses/`: FFmpeg's LGPL 2.1 text and `LICENSE.md`, dav1d's BSD-2-Clause text, and `NOTICE.txt` naming both versions, their source tarballs and how to relink (amvc's MIT source with the build scripts; the MIT terms allow the modification and reverse engineering the LGPL requires). Each release's notes name both libraries too. The licences screen (About → Open-source licences) shows these files and amvc's own `LICENSE`, which the build copies into the APK's assets as `licenses/amvc-LICENSE.txt`.

## Versioning
`APP_VERSION` (semantic) and `REVISION_DATE` (ISO date) are separate constants, shown together in the HUD.
