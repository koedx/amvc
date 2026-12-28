---
supersedes: []
---
# Faster, visible catch-up after a resume; buttons on the paused notification; the Convert tab tested in CI
What: On the way from the key picture to the resume point the software decoder skips pictures no other picture refers to, unless damage appears there. The tab and the notification show "Catching up N%", and Pause and Cancel work meanwhile. The notification after a pause has Resume and Cancel. `ConvertTabTest` runs the whole tab in a simulated Android 10 in its own CI job; publishing is a separate job that needs it and the build, and alone may write to the repository.
Why: The user found that a restart takes longer the further a conversion is (D07: key pictures at 0 and 10.4 s, 3.7 pictures/s on the tablet), and that the paused notification only opens the app; approved ("lgtm", 2026-12-28 UTC) with the test, after a notification bug that no bench plan could show broke every conversion from the tab. Keeping the decoder open while paused would avoid the wait but hold about 400 MB for D07.
