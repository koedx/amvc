# amvc — project instructions

Principles and invariants only. Details live in `spec/`.

- Spec workflow: small topic files in `spec/`, edited in place, each stating the current design only. Every decision gets one dated entry appended to `spec/decisions.md` (what, why, what it supersedes), never edited afterwards. Mark unverified claims UNVERIFIED where stated and list them in `spec/status.md`. No dated addenda.
- Versioning: `APP_VERSION` (semantic) and `REVISION_DATE` (ISO date) are separate constants, shown together in the HUD.
- Timestamps that are stored or written (database, files, logs, result file names, docs, spec) are UTC with a `Z` suffix. Times shown in the app's UI use the device's time zone and locale (global workflow rule, 2026-12-04).
- The database never points past what is on disk: fsync output data before writing a checkpoint row.
- Never overwrite an existing output by default. Never delete an original unless the job opted in and the output was verified.
- Never rename or modify source files.
- Pause, cancel, crash and reboot recover through one resume path.
- A batch never waits for user input mid-run: every decision it needs is collected in a preflight review before it starts, and anything that arises later follows a policy chosen up front or sets that file aside while the batch continues.
- Look and feel: current Material 3 conventions, stable releases only.
- The tablet (armeabi-v7a, low RAM, API 29) is the primary target; other devices are detected and optimized for at runtime.
- Storage is scarce on the tablet. Anything that writes a lot (the app, tools, scripts) checks free space before starting and states what it needs (up front when 1 GiB or more; a qualified estimate when the exact figure is unknown), reserves large outputs ahead, streams instead of writing intermediate files, and deletes temporary files as soon as they are no longer needed.
- Benchmarks say when they need an otherwise idle device for valid timings.
- Internet is not always available. Tools and scripts work offline whenever the job allows, and check or use the network only for the step that needs it, never as an up-front gate.
- Application id and package: `app.softfog.amvc`. Never change it, or choose a namespace for a new app, without asking the user.
- Signing uses amvc's own keystore only. Never commit keys or passwords.
- Local layout: project folder `~/dev/amvc/` holds the clone in `repo/` and, beside it, `keys/` and `testclips/`; nothing outside git goes inside `repo/`. APKs live only in apkdelta's central cache. Shell snippets are fish, copy/paste ready, wrapped in `tmark` / `tgrab` when the user should paste the result back.
- For large or structural code changes, confirm understanding with the user before writing code.
