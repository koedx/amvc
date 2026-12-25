# amvc — project instructions

Principles and invariants only. Details live in `spec/`: read `spec/00-index.md` first, then the open items in
`spec/pending/` and `spec/status.md`. Decisions are in `spec/decisions/`; `spec/decisions.md` is the closed log.

## Global rules
The user's global workflow is canonical in koedx/dotfiles `docs/workflow/` and applies here. If
Claude's memory of it (`/preferences.md` and the `/rules/*.md` modules) isn't visible in this
session, read that folder before starting. A candidate for a global rule or reference file (a
preference, glossary, wordlist or proper-name entry) goes to koedx/dotfiles as one
`docs/inbox/` fragment (format in its README), not into this repo.

## amvc
- The tablet can't build the app (no Android/Gradle toolchain there): APKs build in GitHub CI (`android.yml`, `spec/09-build-signing.md`).
- The database never points past what is on disk: fsync output data before writing a checkpoint row.
- Never overwrite an existing output by default. Never delete an original unless the job opted in and the output was verified.
- Never rename or modify source files.
- Pause, cancel, crash and reboot recover through one resume path.
- A batch never waits for user input mid-run: every decision it needs is collected in a preflight review before it starts, and anything that arises later follows a policy chosen up front or sets that file aside while the batch continues.
- The tablet (armeabi-v7a, low RAM, API 29) is the primary target; other devices are detected and optimized for at runtime.
- The app itself is storage-aware: it checks free space before a job, states what it needs, reserves large outputs ahead, streams instead of writing intermediate files, and deletes temporary files as soon as they are no longer needed.
- Application id and package: `app.softfog.amvc`. Never change it without asking the user.
- Signing uses amvc's own keystore only. Never commit keys or passwords.
- Local layout: `~/dev/amvc/` holds the clone in `repo/` and, beside it, `keys/` and `testclips/`; nothing outside git goes inside `repo/`. APKs live only in apkdelta's central cache.
- When a change needs a new build on the tablet, give the snippet that installs it (`apd upgrade amvc`; koedx/apkdelta `docs/design.md`).
- The updater, About and licences come from softfog core (submodule `softfog/`); fix them in koedx/softfog, never by copying its code into amvc. Stable releases promote a tested dev build; bump `appVersion` right after a stable tag.
