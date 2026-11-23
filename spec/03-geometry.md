# Output geometry

## Profiles
| Profile | Frame (W x H) | Visible window | Window x offset | Frame rate |
|---|---|---|---|---|
| Native (default, the only built-in) | 160 x 128 | 128 x 128 | 32 | 25 fps |
| 2x (optional custom profile) | 320 x 256 | 256 x 256 | 64 | 25 fps |

Frame rate is a profile parameter. 30 fps is allowed (735-sample audio blocks).

Verified on the Clip Sport (calibration clips, 2026-11-21): the yellow window box lines up with the panel edges at both sizes, so the window starts at x = 32 on a 160-wide frame, and audio and picture stay in sync. The 2x profile plays without stutter but shows no clear quality gain over native, so only native ships built in; 2x remains available as a custom profile.

## Rules
0. Rotation: a display-rotation tag (90, 180 or 270 degrees) is always applied, with no option to ignore it. Rules 4 and 5 work on the upright picture, so a portrait source (9:16, narrower than 64:45) is not trimmed and is pillarboxed. The downscale pass reads the source planes in rotated order, so rotation costs no extra pass.
1. Pixel shape: a source with non-square pixels (sample aspect ratio other than 1:1, e.g. DVD 720 x 480, HDV 1440 x 1080) is handled at its display shape, stored size times the sample aspect ratio, always and with no option; rules 3 and 4 work on that shape. When the container and the video stream disagree, the container's value wins. The downscale pass scales width and height by separate factors, so this costs nothing extra.
2. The output frame size never changes within a profile.
3. Everything outside the visible window is black.
4. The source is scaled to fit inside the visible window, keeping its aspect ratio. Remaining space is black (letterbox above and below, pillarbox at the sides).
5. Sources wider than 64:45 (about 1.42:1) have their sides trimmed down to 64:45 before fitting. For 16:9 this removes 20% of the width. This reproduces the original script's behavior and is a profile setting.
6. Frame rate is reduced to the profile rate before scaling, so no work is spent on frames that will be dropped.
7. Scaling: area average, in native NEON code on the CPU path (hardware and software decoding alike) or in a shader on the optional GPU path (see `04-engine.md`).

## Calibration clip
A 10-second AMV per profile, generated in CI by `tools/calib/make_calibration.py` and published on the `calibration` pre-release (later also built into the app):
- Top and bottom rulers of numbered blocks, 0 to 9 from the frame's left edge (16 px wide at native size, 32 px at 2x). The leftmost visible number times the block width is the window's x offset.
- Tick marks every 4 px (native) under the top ruler, for partly visible blocks.
- Red outline on the frame's outer edge; yellow outline where the window is currently expected.
- Frame counter, plus a white square flashing with a 1 kHz beep once a second for audio/video sync.
