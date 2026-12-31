---
kind: unverified
added: 2026-12-28T11:42Z
waits: tablet
---
# In-app updates by patch work on the tablet
`apd` rebuilt build 61 from the same kind of patch on the tablet in 1.0 s (0.6 MB, 2026-12-31 UTC); the app's
own updater hasn't been tried yet, because `apd` installed build 62 first. Next try: 62 to 64.
SoftFog Core 0.10.0 fetches a release patch when there is one from the installed build. Tested in a
simulated Android 10 and with four real amvc patches on a PC. Update from the first build with it to
the next from inside the app (61 to 62, the same code: about 20 KiB; usually about 0.5 MB): the "updated" notification says
"Downloaded … instead of 9.4 MiB", and the rebuild takes a few seconds at most. Done while a
conversion runs, this also covers the update item in `step6-by-hand`.
