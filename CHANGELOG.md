# Changelog

Changes to amvc, the resumable batch AMV converter. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/); versions are semantic. Each section
starts with its highlights; changes land in Unreleased with the commit that makes them
(softfog spec `04-changelog.md`).

## [Unreleased]

### Highlights
- Updates: after allowing installs, tap Continue to finish the update, even if Android closed amvc meanwhile
- Convert tab: pick a video and an output folder, check, Start; Pause, Resume and Cancel at any time without losing work
- Conversions keep going in the background and pick up where they stopped after a crash, a reboot or an update

### Added
- Convert tab beside Bench (bottom bar, or a rail on wide screens): one source file, an output folder, the damaged-source choice, and a check before starting (audio track, an existing output, decoder, space needed against free space) (D-068).
- After a resume, "Catching up" with its progress until the output goes on, on the tab and in the notification; Pause and Cancel work meanwhile.
- A paused conversion's notification offers Resume and Cancel.
- Conversions run in the background with a notification showing progress, Pause and Cancel; they continue after a reboot or a crash from their last checkpoint (D-068).
- An update waits until a running conversion has paused, and the conversion continues afterwards.
- Bench plans can run whole conversions (`convert`), interrupt them with crashes and pauses, and compare the resumed files; the built-in plan `step6` does this with all test clips, `resume` with six in about 3 minutes.

### Fixed
- While a resume catches up, the card shows its speed and the time left; it only said "estimating…".
- Conversions from the Convert tab no longer stop after about a second with "UnknownFormatConversionException" (since build 52; bench plans were not affected).
- An update started during a conversion pauses it as intended; it was always refused with "a conversion did not pause".
- Resume starts at once after an interrupted attempt instead of waiting for Android's next retry; Pause and Cancel work then too.
- A failed conversion can be resumed from its last checkpoint, or discarded together with its unfinished file.
- Resuming a conversion of a transport stream or DVD file (.ts, .vob, .mpg) no longer loses or damages pictures after the resume point; the same could happen now and then with MP4, FLV and AVI files.
- A resumed conversion of a DVD file no longer ends "with warnings" when nothing was wrong.
- Sound no longer shifts by up to 1 ms at a resume point (Matroska and WebM).
- When the hardware decoder fails right after a resume, software continues there instead of decoding the file from its start.
- Converting into a folder that can't rename files (Termux's) no longer fails at the very end.

### Changed
- The conversion's notification no longer cuts off what matters: state, percent and time left are its title, the file name follows, and speed and decoder show when it is expanded.
- Tap the version at the top of a tab to open About (⋮ → About stays).
- Resuming an HEVC file whose pictures can be decoded in rows (x265 writes them so by default) gets back to its place faster.
- SoftFog Core 0.12.0: an update no longer ends as "cancelled" when Shizuku is slow to answer, and says why Android asks after all; the full changelog opens as one line per release.
- SoftFog Core 0.10.0: updates from inside the app download only what really changed, about 0.5 MB instead of 9.9 MB (on armeabi-v7a devices).
- Resuming gets back to its place faster with software decoding: pictures that no other picture needs are skipped on the way.
- Every bench run reports its own memory peak, and the memory left at its end.
- softfog core 0.9.0: the version line on the main screens shows the build number; after an update amvc tries to reopen by itself; updates can install without Android's confirmation when Shizuku is running (switch on the update card); an update installed over adb pauses a running conversion first.
- softfog core 0.6.0: after allowing installs in Android's setting, one tap continues the update, even if Android closed the app meanwhile; leftover files of an unfinished update are removed at startup; an update can no longer hang (getting ready gives up after 30 seconds; while Android's confirmation is awaited it can be reopened or cancelled); the update card and notifications show how much a delta update saves; About no longer links to the source repository.
- Gaps in a source's timestamps up to 30 s are now filled the same way for picture and sound (the picture used to stop filling after 10 s, which would have put sound out of sync after a longer gap) (D-068).

## [0.0.10] - 2026-12-07

### Highlights
- What's new: tap ⓘ next to an available update to read its changes, including those of builds you skipped
- About shows what's new in the installed version and the full changelog

### Added
- Release notes on every build, written from this changelog and the build's commits (D-067).
- About → What's new in this version (collapsed), and Full changelog.

### Changed
- softfog core 0.2.0.

## [0.0.9] - 2026-12-06

### Highlights
- In-app updates: ⋮ → About → Check now; updates download only what changed and are checked against GitHub's SHA-256 before Android installs them
- About and open-source licences screens

### Added
- softfog core 0.1.0: update card, update banner on the bench tab, notifications for progress and "amvc updated" (D-065, D-066).
- Update channels: Stable by default; Dev in hidden Developer options (tap the version on About 7 times).
- No update installs while a benchmark runs.
- Copy device info on About, for bug reports.
- Permissions for the updater: internet, installing updates, notifications.

### Changed
- Cards use amvc's blue-grey surface tones; the Developer options card is a muted tint of the same hue.
- Stable releases promote the tested dev build's APKs unchanged.

### Known issues
- On Android 10, the first in-app check after updating from 0.0.8 can fail with "socket failed: EPERM": reinstall or reboot once (softfog spec `02-updates.md`).

## Before 0.0.9

### Highlights
- Development builds 0.0.2 to 0.0.8 (2026-11-19 to 2026-12-05): the conversion engine's parts and the decode bench, not yet a converter

### Added
- FFmpeg 9.1 and dav1d 1.5.5, built for armeabi-v7a and arm64-v8a and linked statically (D-046).
- AMV video and audio encoders from FFmpeg, and amvc's own AMV muxer, byte for byte the same as FFmpeg's (D-049, D-051).
- Native downscale with NEON: display rotation, non-square pixels, interlaced fields, 4:2:2 and 4:4:4 sources (D-053, D-055).
- Decoding: FFmpeg demuxing with software or MediaCodec hardware decoding, chosen per source by the measured rule for the tablet's chip; audio downmix to mono and resampling (D-054, D-057, D-060).
- Decode bench with JSON run plans, cool-down and results files; pickers reopen the last folder used (D-059, D-061).
- A dev pre-release for every build, installed on the tablet with `apkdelta amvc` (D-062).
- Open-source licences in every APK; amvc's own code is MIT licensed (D-064).
