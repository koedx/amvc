# Output geometry

## Profiles
| Profile | Frame (W x H) | Visible window | Window x offset | Frame rate |
|---|---|---|---|---|
| Native (default, pending device test) | 160 x 128 | 128 x 128 | 32 | 25 fps |
| 2x | 320 x 256 | 256 x 256 | 64 | 25 fps |

Frame rate is a profile parameter. 30 fps is allowed (735-sample audio blocks).

The offsets and the 160-wide frame are UNVERIFIED until the calibration clip has been played on the device.

## Rules
1. The output frame size never changes within a profile.
2. Everything outside the visible window is black.
3. The source is scaled to fit inside the visible window, keeping its aspect ratio. Remaining space is black (letterbox above and below, pillarbox at the sides).
4. Sources wider than 64:45 (about 1.42:1) have their sides trimmed down to 64:45 before fitting. For 16:9 this removes 20% of the width. This reproduces the original script's behavior and is a profile setting.
5. Frame rate is reduced to the profile rate before scaling, so no work is spent on frames that will be dropped.
6. Scaling filter: bicubic.

## Calibration clip
A built-in 5-second AMV with numbered columns along the frame edges and a centered box. Playing it on the player shows which columns are visible, which sets the window offset and confirms the frame width.
