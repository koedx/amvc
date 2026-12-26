---
kind: unverified
added: 2026-12-26T08:13Z
waits: tablet
---
# Resumes match on the tablet in every container
Bench tab, plan `resume` (about 3 min): all 12 runs as expected. rs-D19 is the one that matters
most: it must stay on the hardware decoder. In the `step6` plan it ended in software (18.6 fps
instead of 64); why the decoder failed was not recorded, the seek between key pictures is the
likely cause.
