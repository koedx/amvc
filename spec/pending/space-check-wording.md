---
kind: question
added: 2026-12-31T09:56Z
waits: user
---
# Say in the preflight which part of the space is only kept free?
D07 needs about 2 MB, but the check shows about 66 MB "needed with margin", which reads as space used.
The margin (64 MiB, or 10% of the output when that is more; `Preflight.kt`) stays free, and a running
job pauses below 64 MiB. Proposed: keep the margin and split the text, "about 2 MB for the video,
64 MB kept free".
