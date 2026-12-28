---
kind: task
added: 2026-12-28T10:00Z
waits: none
---
# Run the Convert tab's test in CI
Bench plans run the job without the worker, the view model and the notification, so nothing
automatic covered them until 2026-12-28. A Robolectric test (simulated Android 10, software
decoding, a stand-in for the folder provider) drives the tab through nine scenarios with the real
worker, database and native library. It lives in koedx/scratch `amvc/convert-tab-test/` with setup
notes. To run in CI it needs FFmpeg and `libamvc.so` built for the runner itself (cacheable) and a
generated clip in place of D13.
