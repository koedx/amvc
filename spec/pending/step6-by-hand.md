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
Also: the `.part` file keeps that name in the tablet's own storage while converting.
