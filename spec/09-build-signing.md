# Build and signing

## Toolchain
- Kotlin, Jetpack Compose, Room, WorkManager.
- Native code (FFmpeg pieces and the AMV muxer) built with the NDK through JNI.
- minSdk 29 (matches the tablet; performance-point codec queries need API 29).
- ABIs: `armeabi-v7a` and `arm64-v8a` in one APK, so other devices run native 64-bit code.

## CI (GitHub Actions)
- Builds the minimal FFmpeg, then the signed release APK. The tablet cannot build on-device.
- Release APKs are published on GitHub Releases so ObtainX can track updates.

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
