# Output geometry

## Profiles
| Profile | Frame (W x H) | Visible window | Window x offset | Frame rate |
|---|---|---|---|---|
| Native (default, the only built-in) | 160 x 128 | 128 x 128 | 32 | 25 fps |
| 2x (optional custom profile) | 320 x 256 | 256 x 256 | 64 | 25 fps |

Frame rate is a profile parameter. 30 fps is allowed (735-sample audio blocks).

Verified on the Clip Sport (calibration clips, 2026-11-21): the yellow window box lines up with the panel edges at both sizes, so the window starts at x = 32 on a 160-wide frame, and audio and picture stay in sync. The 2x profile plays without stutter but shows no clear quality gain over native, so only native ships built in; 2x remains available as a custom profile.

## Rules
1. The output frame size never changes within a profile.
2. Everything outside the visible window is black.
3. The source is scaled to fit inside the visible window, keeping its aspect ratio. Remaining space is black (letterbox above and below, pillarbox at the sides).
4. Sources wider than 64:45 (about 1.42:1) have their sides trimmed down to 64:45 before fitting. For 16:9 this removes 20% of the width. This reproduces the original script's behavior and is a profile setting.
5. Frame rate is reduced to the profile rate before scaling, so no work is spent on frames that will be dropped.
6. Scaling: area average on the GPU path (see `04-engine.md`); bicubic in the software fallback.

## Calibration clip
A 10-second AMV per profile, generated in CI by `tools/calib/make_calibration.py` and published on the `calibration` pre-release (later also built into the app):
- Top and bottom rulers of numbered blocks, 0 to 9 from the frame's left edge (16 px wide at native size, 32 px at 2x). The leftmost visible number times the block width is the window's x offset.
- Tick marks every 4 px (native) under the top ruler, for partly visible blocks.
- Red outline on the frame's outer edge; yellow outline where the window is currently expected.
- Frame counter, plus a white square flashing with a 1 kHz beep once a second for audio/video sync.
