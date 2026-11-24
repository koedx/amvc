# Profiles and engine tuning

Encoder and pipeline settings are data, editable in the app without rebuilding it, and portable through JSON import and export.

## Two kinds of settings
1. **Output profiles** (portable between devices): what the file looks like.
   - Frame size, visible window (x, y, width, height), frame rate, side-trim aspect and maximum trim share, pre-filter strength, size preset.
   - The built-in profile (Native) ships read-only; 2x is an optional custom profile. The user duplicates one to edit it.
2. **Engine tuning** (belongs to one device): how the device produces it.
   - Pipeline per source class: Auto, CPU, GPU.
   - Decoder preference per codec: an ordered list, plus decoders never to use; "force software" per codec or bit depth.
   - Parallel limits: hardware decoders, software decoders, total jobs.
   - Downscale tap limit (GPU path), checkpoint interval, sample-run length, log level.
   - Defaults come from the device probe and auto-tune; each field shows whether it is automatic or overridden, with Reset.

Not editable, because the format fixes them: audio codec, sample rate and channels; JPEG quantization (see `10-size-quality.md`); the container layout.

## Editing
- Settings has a Profiles screen and an Engine tuning screen. Common fields are shown; the rest sit behind an Advanced toggle.
- Every field is validated as it is edited, against the format's rules: frame sides multiples of 16, window inside the frame, at most 63 fps, 22050 divisible by the frame rate. Invalid values cannot be saved.
- "Test" on a profile encodes a 5-second sample and a calibration clip with it.

## Import and export
- Format: JSON with a `schema` version number and a `kind` (`profile` or `tuning`). Data only; nothing in it is executed.
- Export through the system share sheet or save dialog. Import through the file picker or by opening a `.json` shared to the app.
- Import validates, then shows a summary of what would change before applying it.
- Unknown fields are kept, so files from newer versions survive a round trip; older schema versions are migrated.
- Tuning files name decoders. When a named decoder does not exist on this device, import warns and that entry falls back to automatic.
