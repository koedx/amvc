# Batch and naming

## Batch
- The user picks an input folder; subfolders are included.
- The output folder mirrors the input tree.
- Files are scanned by content type, not by a fixed extension list; existing `.amv` files are skipped.
- Delete-originals is opt-in per job, off by default, and applies only after a verified successful conversion.
- Source files are never renamed.

## No clobbering
Default policy is Skip when the expected output exists. The other policies are Number (append a counter) and Overwrite, chosen per job.

## Naming template
yt-dlp style.

- Syntax: `%(field)s`, padded numbers such as `%(episode)02d`, fallbacks such as `%(series|Unknown)s`.
- Default template: `[AMV] %(filename)s.%(ext)s`.
- Fields: `filename` (source name without extension), `ext` (output extension, `amv`), `src_ext`, `parent` (parent folder name), `reldir` (relative directory), `series`, `season`, `episode` (parsed from patterns such as `S01E02`), `size`, `duration`.
- Without a `/` in the template, the source's relative directory is mirrored automatically. With a `/`, the template's path is used as written, relative to the output root.
- Characters illegal on the target filesystem are replaced; the New Job screen shows a live preview of the resulting names before the job starts.
