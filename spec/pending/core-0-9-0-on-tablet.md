---
kind: unverified
added: 2026-12-25T07:56Z
waits: tablet
---
# Core 0.9.0 works in amvc on the tablet
Seen on the tablet: the version line has the build number (bench results of run 53), and on
2026-12-26 UTC `apd` 0.12.1 got "ready to be updated" from the running app, installed run 54 and
reopened it. No conversion was running then. An update from inside the app
during a conversion pauses and continues it (62 to 64, 2026-12-31 UTC). Still to check: `apd upgrade amvc` during a
conversion pauses it first, and it continues in the new version; after an update from inside the
app amvc reopens, or the "updated" notification has an Open button; "Install silently with
Shizuku" on the update card installs without Android's confirmation.
