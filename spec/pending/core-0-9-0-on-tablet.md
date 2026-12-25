---
kind: unverified
added: 2026-12-25T07:56Z
waits: tablet
---
# Core 0.9.0 works in amvc on the tablet
Built in CI only. To check: the main screens show the build number; after an in-app update amvc
reopens, or the "updated" notification has an Open button; "Install silently with Shizuku" on
the update card installs without Android's confirmation; `apd upgrade amvc` during a conversion
pauses it first, and it continues in the new version.
