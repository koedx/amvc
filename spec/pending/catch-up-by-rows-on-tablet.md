---
kind: unverified
added: 2026-12-31T09:56Z
waits: tablet
---
# Decoding by rows shortens the catch-up on the tablet
D07 paused at about 60% took 50 s to catch up on the tablet (build 62 or 64, 2026-12-31 UTC), about 60 s in
an earlier try. On 2 cores of a PC the same way took 6.4 s by rows against 7.1 s by whole pictures; the
gain on the tablet's four cores is not known. Also compare the speed after the catch-up with that of an
uninterrupted run (about 3.7 fps), because a resumed run stays in this mode to its end (PC: 12.8 against
12.5 s). Test: D07, pause at 60%, Resume, time until "Catching up" disappears, then read the fps.
