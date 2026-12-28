---
kind: unverified
added: 2026-12-25T08:01Z
waits: tablet
---
# The Convert tab's conversion survives what Android does to it
To check on the tablet with a source of several minutes: Pause and Resume; Cancel, then Resume and
Discard; the notification's Pause and Cancel; the screen off; the app's process crashing
(`adb shell am crash app.softfog.amvc`): the conversion continues from its last checkpoint; an
update install. The reboot check belongs on the phone (a reboot of the tablet loses its adb access).
Up to build 55 every conversion from the tab failed after a second (a wrong format string in the
progress notification). Since build 56 Pause, Resume, Cancel, Discard, the notification's buttons,
resuming a waiting or failed item, an update's pause, an existing output and a folder that can't
rename work in a simulated Android 10 (`convert-tab-test-in-ci`); the tablet still has to confirm.
Also: the `.part` file keeps that name in the tablet's own storage while converting.
