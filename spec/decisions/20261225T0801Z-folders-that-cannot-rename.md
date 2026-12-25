---
supersedes: []
---
# Where a folder's provider can't rename files, the output gets its final name from the start
What: `SafFiles.createOutput` creates `name.part` and asks its provider whether it can be renamed. If not, it writes to the final name at once (the first free number after it when the name is taken). Such an unfinished file is told by its missing trailer, as `05-resume-state.md` already defines.
Why: Termux's documents provider doesn't support renaming (read in termux-app's `TermuxDocumentsProvider.java`, master, 2026-12-25 UTC: no `FLAG_SUPPORTS_RENAME`, no `renameDocument`). Renaming there throws, so a conversion into a Termux folder would have finished and then failed on its last step. Copying to a new name would need the space twice on a tablet that is short of it.
