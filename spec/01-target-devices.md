# Target devices

## Playback target: SanDisk Clip Sport running Ruizu firmware
- Physical panel: 1.44 inch, 128 x 128 pixels.
- The player runs third-party Ruizu X10 firmware, flashed over the stock firmware (same ATJ212X chip family). It plays video only as AMV.
- The firmware draws a wider frame than the panel shows, so part of the left edge is off-screen. The user's original script padded a 64 px black bar on the left of a 320 px frame for this reason (the bar is deliberate).
- Frame width 160 and visible window starting at x = 32 (at native size) are UNVERIFIED; they are inferred from a forum command and from the original script. A calibration clip settles them on the device (see `03-geometry.md`).

## Development and primary conversion host: Keefe Score 7T tablet
- MediaTek MT8168B, 4 x Cortex-A53, 32-bit userspace only (`armeabi-v7a`), Android 10 (API 29).
- About 1.9 GiB RAM, `ro.config.low_ram=true`, no Google services.
- Hardware HEVC decode fails on 10-bit (Main10) input; software decode plus hardware encode works. Hardware H.264 decode is the expected fast path.
- No on-device Gradle builds; APKs are built in GitHub Actions and installed with `pm install` through rish.

## Other hosts
Any Android device on API 29 or later. The app probes the host and adapts (see `04-engine.md`); nothing in the design assumes the tablet's limits except the defaults.
