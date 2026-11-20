# Resume and state

## Approach
One output file per source, written in place as `name.amv.part` and checkpointed. No separate chunk files. AMV frames are independent, so every frame boundary is a valid cut point.

## Checkpoint
About every 5 seconds of output (a profile setting):
1. Finish writing a complete video+audio pair.
2. Force the `.part` data to disk (fsync).
3. Only then write the checkpoint row to the database: frame number, byte offset, source timestamp, output frame count.

Invariant: the database never points past what is on disk.

## Resume
1. Verify the source fingerprint (size, modified time, hash of the first and last blocks). A mismatch stops the resume and asks the user.
2. Truncate the `.part` file to the checkpoint's byte offset.
3. Seek the source to the keyframe at or before the checkpoint time, decode and discard up to the checkpoint frame.
4. Continue appending pairs, then write the trailer and duration.
5. Rename `.part` to the final name (no-clobber rules apply, see `06-batch-naming.md`).

Pause, cancel, app crash and device reboot all use this same path. Pause = checkpoint then release decoders.

## Database (Room, SQLite, write-ahead logging forced on)
- `jobs`: settings, naming template, profile.
- `items`: one row per source file: state, fingerprint, expected output path, checkpoint.
- `runs`: finished runs with media facts and measured speed (feeds `08-estimation.md`).
- `device_profile`: cached hardware probe.

Write-ahead logging is requested explicitly because Room's automatic mode falls back to the classic journal on low-RAM devices such as the tablet. Losing the most recent row after a power cut is safe: resume then starts from the previous checkpoint.

## Android execution
Long work runs as a WorkManager job promoted to a foreground service, with a progress notification offering Pause and Cancel. Unfinished jobs are rescheduled after a reboot.

## Partial output detection (batch scan)
Each source maps to one expected output path via the naming template.
- `name.amv.part` present: resume it.
- `name.amv` present but missing the `AMV_END_` trailer and with a zero duration: treat as a partial.
- `name.amv` complete: skip.

Pairing a partial with its source:
1. Database record present: use its fingerprint and checkpoint.
2. No record: walk the file's chunks to the last complete pair, check the header size, frame rate and audio settings against the current profile, then render the source frame at that position and compare it to the file's last frame.
3. All checks pass: resume automatically. Otherwise mark a conflict with the choices Restart, Skip, Delete.

`.part` files with no matching source are listed as orphans for cleanup.
