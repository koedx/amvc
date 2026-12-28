---
kind: question
added: 2026-12-28T09:41Z
waits: user
---
# Shorten and show the catch-up after a resume?
A resume decodes again from the last key picture to the resume point (nothing is scaled or encoded
again). D07 has 359 pictures with key pictures only at 0 and 10.4 s, and the tablet decodes it at
3.7 pictures/s, so the wait grows with the position, to about 68 s just before 10.4 s.
Proposed: skip pictures no other picture depends on while catching up (`skip_frame` noref; D07's
first 14 s decode in 7.3 s instead of 11.0 s on a PC), and show "Catching up" with its progress.
Not proposed: keeping the decoder open while paused (about 400 MB for D07).
