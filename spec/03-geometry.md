# Output geometry

## Profiles
| Profile | Frame (W x H) | Visible window | Window x offset | Frame rate |
|---|---|---|---|---|
| Native (default, the only built-in) | 160 x 128 | 128 x 128 | 32 | 25 fps |
| 2x (optional custom profile) | 320 x 256 | 256 x 256 | 64 | 25 fps |

Frame rate is a profile parameter. 30 fps is allowed (735-sample audio blocks).

Verified on the Clip Sport (calibration clips, 2026-11-21): the yellow window box lines up with the panel edges at both sizes, so the window starts at x = 32 on a 160-wide frame, and audio and picture stay in sync. The 2x profile plays without stutter but shows no clear quality gain over native, so only native ships built in; 2x remains available as a custom profile.

## Rules
1. Rotation: a display-rotation tag (90, 180 or 270 degrees) is always applied, with no option to ignore it. Rules 5 and 6 work on the upright picture, so a portrait source (9:16, narrower than 64:45) is not trimmed and is pillarboxed. The downscale pass reads the source planes in rotated order, so rotation costs no extra pass.
2. Pixel shape: a source with non-square pixels (sample aspect ratio other than 1:1, e.g. DVD 720 x 480, HDV 1440 x 1080) is handled at its display shape, stored size times the sample aspect ratio, always and with no option; rules 5 and 6 work on that shape. When the container and the video stream disagree, the container's value wins. The downscale pass scales width and height by separate factors, so this costs nothing extra.
3. The output frame size never changes within a profile.
4. Everything outside the visible window is black.
5. The source is scaled to fit inside the visible window, keeping its aspect ratio. Remaining space is black (letterbox above and below, pillarbox at the sides).
6. Sources wider than 64:45 (about 1.42:1) have their sides trimmed toward 64:45 before fitting, removing at most 20% of the width (exactly the 16:9 amount); anything still wider is letterboxed for the rest. A 2.40:1 source thus loses 20% of its width, not 41%, and shows as about 128 x 67 in the native window. The target aspect and the cap are profile settings; the target reproduces the original script.
7. Black bars baked into the source (letterbox or pillarbox) are kept, not detected or cropped. In the square window they cost no picture area: a letterboxed 16:9 frame and the same picture stored without bars give the same output, and side bars are what the side trim removes first.
8. Frame rate is reduced to the profile rate before scaling, so no work is spent on frames that will be dropped.
9. Scaling: area average, in native NEON code on the CPU path (hardware and software decoding alike) or in a shader on the optional GPU path (see `04-engine.md`, Native downscale).
10. The picture's size and offset in the frame are even, so 4:2:0 chroma lines up: centring rounds the offset down to even (a 16:9 picture sits at y = 18 in the native frame, not 19), and window offsets and sizes must be even.

## Calibration clip
A 10-second AMV per profile, generated in CI by `tools/calib/make_calibration.py` and published on the `calibration` pre-release (later also built into the app):
- Top and bottom rulers of numbered blocks, 0 to 9 from the frame's left edge (16 px wide at native size, 32 px at 2x). The leftmost visible number times the block width is the window's x offset.
- Tick marks every 4 px (native) under the top ruler, for partly visible blocks.
- Red outline on the frame's outer edge; yellow outline where the window is currently expected.
- Frame counter, plus a white square flashing with a 1 kHz beep once a second for audio/video sync.
