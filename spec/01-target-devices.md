# Target devices

## Playback target: SanDisk Clip Sport running Ruizu firmware
- Physical panel: 1.44 inch, 128 x 128 pixels.
- The player runs third-party Ruizu X10 firmware, flashed over the stock firmware (same ATJ212X chip family). It plays video only as AMV.
- The firmware draws a wider frame than the panel shows, so part of the left edge is off-screen. The user's original script padded a 64 px black bar on the left of a 320 px frame for this reason (the bar is deliberate).
- Frame width 160 and visible window starting at x = 32 (at native size) are UNVERIFIED; they are inferred from a forum command and from the original script. A calibration clip settles them on the device (see `03-geometry.md`).

## Development and primary conversion host: Keefe Score 7T tablet
- MediaTek MT8168B, 4 x Cortex-A53, 32-bit userspace only (`armeabi-v7a`), Android 10 (API 29). Android reports the hardware name `mt8168` (`ro.hardware`), which the Decoder rule matches (`04-engine.md`).
- About 1.9 GiB RAM, `ro.config.low_ram=true`, no Google services.
- Video decoders listed in `/vendor/etc/media_codecs*.xml` (2026-11-21): hardware (MediaTek `OMX.MTK.VIDEO.DECODER.*`) for H.264, HEVC, VP9, VP8, MPEG-2, MPEG-4 (including Xvid), H.263, VC-1 and HEIF; software (`c2.android.*`, `OMX.google.*`) for the same families plus AV1. No hardware AV1.
- No MediaCodec decoder on the device decodes 10-bit video: H.264 High 10, HEVC Main 10, VP9 profile 2 and 10-bit AV1 produce no frame and no error (`suite.fish`, 2026-11-22). 2160p streams fail to open; only 10-bit 2160p (HEVC, AV1) was tested, so whether 8-bit 2160p opens is UNVERIFIED. AV1 through MediaCodec is Android's software decoder, about half dav1d's speed.
- ffmpeg's software decoders on all four cores beat the hardware decoder at 720p and below, on legacy codecs and on low-bitrate 1080p H.264; the hardware decoder wins on 1080p HEVC, VP9 and H.264 at release bitrates (`04-engine.md`, Measurements).
- No on-device Gradle builds; APKs are built in GitHub Actions and installed with `adb install` over the tablet's loopback adb connection (device `emulator-5554`).

## Other hosts
Any Android device on API 29 or later. The app probes the host and adapts (see `04-engine.md`); nothing in the design assumes the tablet's limits except the defaults.
