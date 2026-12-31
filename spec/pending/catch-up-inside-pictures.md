---
kind: question
added: 2026-12-31T07:42Z
waits: user
---
# Share the decoder's work inside each picture while catching up?
On the tablet (build 61 or 62, 2026-12-31 UTC) D07's catch-up from about 60% still took about 60 s;
about 40 s was expected from a PC. Skipping pictures nobody refers to halves the work (24.0 to 12.1 s
on one core), but those left refer to each other, so whole pictures can't be decoded side by side as
well: on 2 cores the wait fell only from 11.6 to 7.1 s, with 80% of the cores busy instead of 97%. That
four cores lose the rest of the gain is an inference, not measured.
Proposed: slice threads instead of frame threads for a resumed run when the HEVC stream has wavefronts
(x265 writes them by default; D07 has them): 6.4 s and 97% busy on 2 cores; uninterrupted decoding
takes the same time either way (12.8 against 12.5 s). Without wavefronts slice threads would use one
core, so the stream's PPS has to be checked first. Test: D07 on the tablet, pause at 60%, resume.
