# Batch and naming

## Batch
- The user picks an input folder; subfolders are included.
- The output folder mirrors the input tree.
- Files are scanned by content type, not by a fixed extension list; existing `.amv` files are skipped.
- Audio-only files are skipped entirely, with no option to convert them: files with no video stream, and files whose only picture is cover art (an attached picture, as in MP3 and M4A). They are never copied or touched; the preflight review lists them as skipped so the user is told.
- Delete-originals is opt-in per job, off by default, and applies only after a verified successful conversion; never to a file that finished with warnings (damaged source).
- Source files are never renamed.

## Preflight review
Before a job or batch starts, amvc reads every file's metadata (streams, codecs, flags, languages, duration; no decoding, seconds per file) and collects everything that needs the user into one review screen, so the run afterwards needs no input:
- audio track choices that need confirmation (`04-engine.md`, Audio track);
- files that cannot be opened (for example an MP4 cut before its index) or are unsupported (for example Dolby Vision profile 5), listed as skipped;
- audio-only files, listed for information as skipped (no answer needed);
- outputs that already exist, under the job's conflict policy;
- the storage estimate (`05-resume-state.md`).

Files with the same situation (for example a season of episodes with the same track layout) are grouped and answered once, with per-file exceptions possible. Answers are stored with the job, so resume never asks again. When a file's turn comes it is checked again; if it changed since preflight (fingerprint, `05-resume-state.md`) and the stored answer no longer fits, it is set aside as "needs attention" and the batch carries on. Problems that only appear during conversion follow a policy chosen up front or set the file aside the same way. Damaged sources (decode errors, garbage, data ending early) follow the job's damaged-source policy: "Convert what is readable" (default) or "Set aside". Convert what is readable drops broken frames (frame-rate conversion repeats the previous good frame, so timing and sync hold), fills audio gaps with silence, ends a truncated file where its data ends, and finishes the item as "done with warnings" with the share converted and the number of decode errors (for example "41:10 of 45:00, 12 decode errors"); the output keeps its normal name. Set aside marks the item "needs attention" and deletes its partial output. Repairing files that cannot be opened is out of scope. Running out of storage pauses the batch, since no other file could continue on that volume.

## No clobbering
Default policy is Skip when the expected output exists. The other policies are Number (append a counter) and Overwrite, chosen per job.

## Naming template
yt-dlp style.

- Syntax: `%(field)s`, padded numbers such as `%(episode)02d`, fallbacks such as `%(series|Unknown)s`.
- Default template: `[AMV] %(filename)s.%(ext)s`.
- Fields: `filename` (source name without extension), `ext` (output extension, `amv`), `src_ext`, `parent` (parent folder name), `reldir` (relative directory), `series`, `season`, `episode` (parsed from patterns such as `S01E02`), `size`, `duration`.
- Without a `/` in the template, the source's relative directory is mirrored automatically. With a `/`, the template's path is used as written, relative to the output root.
- Characters illegal on the target filesystem are replaced; the New Job screen shows a live preview of the resulting names before the job starts.
