---
kind: unverified
added: 2026-12-25T08:01Z
waits: tablet
---
# The Convert tab's conversion survives what Android does to it
Confirmed by the user on the tablet with D07, build 57, 2026-12-28 UTC: Resume of the failed item,
Pause and Resume, Pause from the notification, the screen off, the `.part` name while converting,
`adb shell am crash app.softfog.amvc`, Cancel then Resume, Discard.
Still to check: an update install during a conversion (with the first build after 57; before 57 the
app always refused it), and a reboot, on the phone (a reboot of the tablet loses its adb access).
