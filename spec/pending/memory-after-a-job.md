---
kind: question
added: 2026-12-25T08:01Z
waits: run-step6-plan
---
# Does a job give back a software decoder's memory when it ends?
In the `step5` plan resident memory stayed near 400-450 MiB into the run after a 2160p software run
(392 MiB at the start of sw-D08 after D07, 449 MiB at au-E20 after D12, peak 462 MiB) before dropping
to about 80 MiB. The `step6` plan shows it per run: "at end" is read after the decoders are closed.
