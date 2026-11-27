# Resume and state

## Approach
One output file per source, written in place as `name.amv.part` and checkpointed. No separate chunk files. AMV frames are independent, so every frame boundary is a valid cut point.

## Checkpoint
About every 5 seconds of output (a profile setting):
1. Finish writing a complete video+audio pair.
2. Force the `.part` data to disk (fsync).
3. Only then write the checkpoint row to the database: frame number, source timestamp, and the muxer's checkpoint (byte offset, video frames, audio samples, padding counts, offset of the last video chunk; `04-engine.md`, Own AMV muxer).

Invariant: the database never points past what is on disk.

## Resume
1. Verify the source fingerprint (size, modified time, hash of the first and last blocks). A mismatch sets the item aside as "needs attention" (the batch carries on; `06-batch-naming.md`), and the user chooses Restart or Skip there.
2. Truncate the `.part` file to the checkpoint's byte offset.
3. Seek the source to the keyframe at or before the checkpoint time, decode and discard up to the checkpoint frame.
4. Continue appending pairs, then write the trailer and duration.
5. Rename `.part` to the final name (no-clobber rules apply, see `06-batch-naming.md`).

Pause, cancel, app crash and device reboot all use this same path. Pause = checkpoint then release decoders.

## Storage
The tablet has little free space, so running out mid-job is designed against, not just handled.
- **Preflight.** Before a job or batch starts, amvc estimates each output's size from its duration and the profile's bytes per second (`10-size-quality.md`; a sample run gives the real figure) and compares the total still to write, plus a margin, with the free space on the output volume. The batch view shows the estimate and the free space; a total of 1 GiB or more is stated before starting. If it does not fit, amvc says how much is missing and offers to start only the items that fit.
- **Reservation.** When a `.part` file is opened, new or resumed, amvc reserves the estimated remaining size with `fallocate` in keep-size mode, so a full disk shows up at the start, not hours in. The file's size, and therefore checkpoint and truncation, is unaffected. Truncating on resume releases the reservation past the new end, so it is taken again after each resume. `Reservation.reserve` (native `fallocate`) reports reserved, no space, or unsupported (EOPNOTSUPP, ENOSYS); `Reservation.truncate` is a real `ftruncate`, because Java's `FileChannel.truncate` does nothing when the size does not shrink. On the tablet's internal shared storage (Android 10, served through sdcardfs) keep-size `fallocate` is refused with ENOTSUP (Storage check in Downloads, 2026-11-27); the SD card is UNVERIFIED. The bench tab's Storage check measures this on any folder, and on volumes that support it, whether truncating releases the reservation. Where reservation is unsupported, the free-space checks are the only guard; amvc does not fill files with zeros to reserve space (D-051).
- **Running low.** While writing, amvc checks free space at every checkpoint. If it falls below the margin, the job pauses through the normal pause path (checkpoint, release decoders) with a "storage full" reason, instead of failing on a write error. A write that fails anyway is treated like a crash: resume from the last checkpoint.
- **No intermediates.** Decoding, scaling and encoding stream through memory; the `.part` file is the only file written per item. Orphan `.part` files are offered for cleanup (below), and a finished item's reservation is released by its final truncate and rename.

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
2. No record: walk the file's chunks to the last complete pair (`AmvReader`), check the header size, frame rate and audio settings against the current profile, then render the source frame at that position and compare it to the file's last frame.
3. All checks pass: resume automatically. Otherwise the conflict goes to the preflight review with the choices Restart, Skip, Delete.

`.part` files with no matching source are listed as orphans for cleanup.
