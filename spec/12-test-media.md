# Input test media

## Purpose
amvc must convert whatever file it is given (`04-engine.md`, Input coverage). The test clips check that, one variable at a time: which decoders a device has, how fast each format family decodes, and how the engine handles awkward inputs.

## Source
All pictures come from one public-domain source: NASA Scientific Visualization Studio, "Ultra-High-Definition Video from the International Space Station" (svs.gsfc.nasa.gov/30623), 3840 x 1920 H.264 at 25 fps, 133 s, pinned by SHA-256 in the generator. It is real camera footage with scene cuts. Clips are re-encoded from it, so only the format changes between clips. Audio is synthetic.

## Marks in every clip
- The clip id in large type at the top centre (readable inside the player's 128 x 128 window) and a short description under it on larger frames.
- A white square at the bottom centre that flashes for 0.1 s once a second, with a 1 kHz beep at the same moment, for checking audio/video sync on the player.
- Layouts with a centre channel carry the beep on the centre only; the other channels carry quiet low tones. A downmix that drops the centre loses the beep.

## Tiers
- **D (decoder) clips**, published as separate files: one per format family. 30 s each (15 s at 2160p), cut from 23-53 s of the source (four scene cuts). They cover 8-bit H.264 at 360p, 720p (about 1 Mbps, like the user's usual source) and 1080p; 10-bit H.264; HEVC 8-bit, 10-bit and 10-bit HDR10 at 2160p; VP9 profiles 0 and 2; AV1 8-bit, 10-bit and 10-bit at 2160p; DVD MPEG-2 (interlaced, anamorphic); Xvid AVI; WMV; H.263 3GP; MJPEG AVI; VP8 WebM; and interlaced H.264 in MPEG-TS. Bitrates follow typical releases of each kind.
- **E (edge-case) clips**, packed into one tar: 10 s each from 48-58 s of the source. Rotation tag and native portrait; anamorphic HDV; baked-in letterbox and 2.40:1 frames; variable frame rate, 23.976 and 59.94 fps; full-range YUV; no audio, audio only, MP3 with cover art; several audio tracks with a non-first default; subtitles and an attached font; audio starting 1 s late; an odd frame size (718 x 402) and a frame smaller than the output; iPhone-style HEVC 10-bit HLG with a rotation tag; one clip per audio codec (AC-3, DTS, TrueHD, FLAC 7.1 96 kHz, PCM 24-bit 96 kHz, Vorbis 5.1, MP2, AAC 7.1, AAC mono 22.05 kHz, Opus 7.1, ALAC); a truncated Matroska file, an MP4 cut before its index, an MPEG-TS with garbage in the middle; a file name with accents, CJK, an emoji and spaces.

`testclips.md`, published with the clips, lists every clip with its streams, what it tests and what to check.

## Build and delivery
- `tools/testclips/make_testclips.py` downloads and verifies the source, builds every clip with ffmpeg, checks each against ffprobe (codec, profile, pixel format, size, channel counts, rotation tag) and decodes it end to end (damaged clips excepted), then writes the manifest, `files.txt` and `SHA256SUMS`.
- CI (`testclips.yml`) runs it when `tools/testclips/` changes and publishes everything on the `testclips` pre-release. `--quick` builds 2-second clips for checking the script; `--only` builds chosen ids.

## Storage
Everything together is about 270 MB on the device (D clips about 227 MB, E clips about 43 MB). `tools/bench/getclips.fish [ID_PREFIX...]` keeps the clips in `testclips/` beside the clone (`~/dev/amvc/testclips/`; inside the clone's folder only when that folder is not named `repo`). It works offline first: it checks the clips on disk against the local manifest (`testclips.json`, `SHA256SUMS`, and the edge set's own `SHA256SUMS`; older sets without it are checked by size) and stops without using the network if everything selected is there and intact. It goes online only for missing or damaged clips, or with `--update` (replace clips when the release has a newer build; fetching single clips from a newer build than the ones on disk asks first, since it would mix builds). When it downloads, it checks free space first (selected size plus a 64 MiB margin) and stops if short, resumes interrupted downloads from `NAME.part`, unpacks the E tar while downloading so the tar never sits on disk (the tar carries its own `SHA256SUMS` for this), verifies checksums and deletes failed files. Peak use equals the final size. `getclips.fish --remove` deletes the clips. `suite.fish` writes nothing to disk.

## Use
- Timings need an otherwise idle device: other apps closed, screen on with Termux in front, tablet cool. `suite.fish` reports the CPU load before starting, holds a Termux wake lock while it runs and asks before starting (`-y` skips the question).
- `tools/bench/suite.fish DIR` on a device: for each clip, the MediaCodec decoder's fps (ffmpeg's `*_mediacodec` wrapper, if it has one for the codec: hardware for most codecs, Android's software decoder for AV1 on a device without hardware AV1), the software decoder's fps on all cores, and whether the audio decodes; FAIL with the error otherwise. A decode shows live progress, a hang (watchdog, including one that needed KILL) or a killed or crashed ffmpeg is reported as a FAIL naming the cause and the run continues, each result is printed as soon as it is done, full failure reasons are listed under the summary, and `-s N` restarts at file N. Results on the tablet are in `04-engine.md`, Measurements. This is how a device's decoder coverage and speed per format are measured.
- Converting the clips with amvc and playing them on the player checks the picture (upright, not squeezed, sensible HDR brightness) and sync (flash and beep together, beep audible).
- What the engine should do with several of the edge cases is not decided yet (see `status.md`, Open questions); the clips' "check" column describes what to look at, not a pass criterion, for those.
