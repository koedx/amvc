---
supersedes: []
---
# amvc moves to SoftFog Core 0.9.0, and the spec to one file per decision
What: The submodule goes from core 0.6.0 to 0.9.0 (softfog D-012 to D-015): the main screens show core's version line with the CI run (`version.hud`), the app tries to reopen after an in-app update, updates can optionally install through Shizuku without Android's confirmation, and an installer over adb asks amvc to pause its work first. amvc keeps core's `SYSTEM_ALERT_WINDOW` permission (Display over other apps). Decisions are now one file each in `spec/decisions/` and open items one file each in `spec/pending/`; `decisions.md` is closed at D-072, the items left in `status.md` move when they are next touched, and the spec has no version line.
Why: Approved by the user ("lgtm", 2026-12-25T07:48Z). amvc built its own version line without the run number, so two dev builds of one version looked the same. The permission does nothing until the user allows it, and is used only to reopen amvc after an update. The file layout is the user's global spec workflow, which a repo adopts at its next decision; numbers and version lines are shared counters that parallel sessions clash on.
