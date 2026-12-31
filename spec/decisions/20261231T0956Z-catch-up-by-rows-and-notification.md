---
supersedes: []
---
# Catch up by rows, a notification that isn't cut off, the version opens About
What: After a seek, HEVC with wavefronts decodes with slice threads instead of frame threads, to the end of that run. The notification's title carries state, percent and time left; the file name, then speed and decoder follow. The version line in both tabs is softfog core 0.12.0's `VersionLabel` and opens About.
Why: The user measured about 60 s for D07's catch-up where 40 s was expected, saw the notification's text cut at the screen's edge, and asked for tbdm's version tap; all approved ("lgtm", 2026-12-31 UTC). Changing back to frame threads after the catch-up would lose the pictures the next ones refer to, and uninterrupted decoding takes nearly the same time either way (12.8 against 12.5 s on 2 cores).
