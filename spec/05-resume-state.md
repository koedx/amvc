# Resume and state

## Approach
One output file per source, written in place as `name.amv.part` and checkpointed. No separate chunk files. AMV frames are independent, so every frame boundary is a valid cut point.

The file is renamed when it is finished. Where the folder's provider can't rename (Termux's documents provider), it is written under its final name from the start, or the first free number after it; it then counts as partial until it has its trailer (Partial output detection, below).

## Checkpoint
About every 5 seconds of output (a profile setting):
1. Finish writing a complete video+audio pair.
2. Force the `.part` data to disk (fsync).
3. Only then write the checkpoint row to the database: the muxer's checkpoint (byte offset, video frames, audio samples, padding counts, offset of the last video chunk; `04-engine.md`, Own AMV muxer), the frame-rate conversion's state (origin timestamp, slots shifted by discontinuities, last slot, timestamp of the last emitted picture), the decoder in use and the counters (decode errors, repeats, drops, audio counters).

Invariant: the database never points past what is on disk.

## Resume
1. Verify the source fingerprint (size, modified time, hash of the first and last blocks). A mismatch sets the item aside as "needs attention" (the batch carries on; `06-batch-naming.md`), and the user chooses Restart or Skip there.
2. Truncate the `.part` file to the checkpoint's byte offset (`AmvMuxer.resume`: header checked against the profile, last frame reread; a refusal sets the item aside with Restart).
3. Reserve the remaining size again (Storage, below).
4. Video: open the decoder stored in the checkpoint (a hardware-to-software fallback sticks), seek to a key picture shown at or before the last emitted picture (checked, and further back when a container seeks elsewhere; `04-engine.md`, Decode front ends), and drop every picture up to and including it by timestamp (meanwhile the progress says how far it has caught up, and a stop request is honoured with the checkpoint unchanged); the restored frame-rate conversion continues the same timeline.
5. Audio: seek to the checkpoint's audio sample count with 500 ms of pre-roll (`04-engine.md`, Decode front ends, Audio).
6. Continue appending pairs, then write the trailer and duration, release the reservation with a real truncate.
7. Rename `.part` to the final name (no-clobber rules apply, see `06-batch-naming.md`).

Pause, cancel, app crash, device reboot, the system's foreground-service time limit and an update install all use this same path. Pause = checkpoint then release decoders. Cancel is the same stop; the item is then cancelled with its `.part` kept, and offers Resume or Discard (with confirmation), so no notification action deletes anything.

## Storage
The tablet has little free space, so running out mid-job is designed against, not just handled.
- **Preflight.** Before a job or batch starts, amvc estimates each output's size from its duration and the profile's bytes per second (`10-size-quality.md`; a sample run gives the real figure) and compares the total still to write, plus a margin, with the free space on the output volume. The batch view shows the estimate and the free space; a total of 1 GiB or more is stated before starting. If it does not fit, amvc says how much is missing and offers to start only the items that fit.
- **Reservation.** When a `.part` file is opened, new or resumed, amvc reserves the estimated remaining size with `fallocate` in keep-size mode, so a full disk shows up at the start, not hours in. The file's size, and therefore checkpoint and truncation, is unaffected. Truncating on resume releases the reservation past the new end, so it is taken again after each resume. `Reservation.reserve` (native `fallocate`) reports reserved, no space, or unsupported (EOPNOTSUPP, ENOSYS); `Reservation.truncate` is a real `ftruncate`, because Java's `FileChannel.truncate` does nothing when the size does not shrink. On the tablet's internal shared storage (Android 10, served through sdcardfs) keep-size `fallocate` is refused with ENOTSUP (Storage check in Downloads, 2026-11-27); the SD card is UNVERIFIED. The bench tab's Storage check measures this on any folder, and on volumes that support it, whether truncating releases the reservation. Where reservation is unsupported, the free-space checks are the only guard; amvc does not fill files with zeros to reserve space (D-051).
- **Running low.** While writing, amvc checks free space at every checkpoint. If it falls below the margin, the job pauses through the normal pause path (checkpoint, release decoders) with a "storage full" reason, instead of failing on a write error. A write that fails anyway is treated like a crash: resume from the last checkpoint.
- **No intermediates.** Decoding, scaling and encoding stream through memory; the `.part` file is the only file written per item. Orphan `.part` files are offered for cleanup (below), and a finished item's reservation is released by its final truncate and rename.

## Database (Room, SQLite, write-ahead logging forced on)
- `jobs`: settings (profile, output folder, damage policy, audio language, conflict policy, naming template), created time.
- `items`: one row per source file: source and fingerprint (size, modified time, SHA-256 of the first and last 64 KiB), audio track choice and why, decoder override, output and `.part` documents, state (queued, running, paused, interrupted, cancelled, done, done with warnings, needs attention, failed) and reason, checkpoint, decoder in use, counters, start and finish times (UTC).
- `runs`: finished runs with media facts and measured speed (feeds `08-estimation.md`).
- `device_profile`: cached hardware probe; from v0.2 (nothing reads it in v0.1, D-068).

The schema is exported into the repository (`app/schemas/`) for migrations; Room's code is generated at build time by KSP.

Write-ahead logging is requested explicitly because Room's automatic mode falls back to the classic journal on low-RAM devices such as the tablet. Losing the most recent row after a power cut is safe: resume then starts from the previous checkpoint.

## Android execution
Long work runs as unique WorkManager work per item, promoted to a foreground service at once, with a progress notification (updated at most once a second) offering Pause and Cancel. Its title is the state with percent and time left ("42% · 0:58 left", "Catching up 42% · 0:35 left", "Paused"), since Android 10 shows only the title beside a collapsed progress bar; the file name is the text, and the expanded view adds one line each for what comes next and for speed and decoder. After a pause a quiet notification offers Resume and Cancel; not during an update, nor at the 6-hour limit, which only opening the app resets. Unfinished jobs are rescheduled after a reboot and resume through the path above.
- Foreground service type: `dataSync` on Android 10 to 14, `mediaProcessing` (meant for media conversion) on Android 15 and later. On Android 15 and later each of these types may run 6 hours in total per 24 hours; the system then calls `Service.onTimeout`, and amvc pauses through the normal path with a notice that opening amvc continues (opening the app resets the limit). The tablet (Android 10) has no limit. amvc does not switch types to get more time.
- Update installs (softfog core's busy hook): `prepareForInstall` waits until the running item has paused at its next checkpoint; `installAbandoned` enqueues it again (D-066).
- One conversion runs at a time per process: a replaced or cancelled worker finishes its checkpoint before the next one opens the file. A worker stopped while starting is paused or cancelled, not failed. A progress notification that cannot be shown is logged and never stops the job.
- Progress reaches the screen through an in-process flow; the database holds durable state only.

## Partial output detection (batch scan)
Each source maps to one expected output path via the naming template.
- `name.amv.part` present: resume it.
- `name.amv` present but missing the `AMV_END_` trailer and with a zero duration: treat as a partial.
- `name.amv` complete: skip.

Pairing a partial with its source:
1. Database record present: use its fingerprint and checkpoint.
2. No record: walk the file's chunks to the last complete pair (`AmvReader`), check the header size, frame rate and audio settings against the current profile, then render the source frame at that position and compare it to the file's last frame.
3. All checks pass: resume automatically. Otherwise the conflict goes to the preflight review with the choices Restart, Skip, Delete.

`.part` files with no matching source are listed as orphans for cleanup.
