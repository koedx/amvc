# Estimation

Terms: before a run the figure is the "estimated duration"; during a run it is "time remaining" (ETA); afterwards it is "elapsed (wall-clock) time". Learning from past runs is runtime prediction. Speed relative to playback is "x realtime".

## Model
estimated time = output frames / predicted frames per second.

Predictions are grouped by source codec, bit depth, resolution, hardware or software decoding, number of parallel jobs, and device.

## Inputs, in order of weight for long jobs
1. **History**: median speed of matching finished runs in the `runs` table.
2. **Sample run**: encode three slices (start, middle, end) within a time limit (default 15 seconds). Also produces a preview frame and a projected output size.
3. **Live**: a smoothed recent speed (exponentially weighted moving average) blended with the prediction so time remaining does not jump.

A cold device runs faster than one that has been working a while, so history outweighs the sample on long jobs.

## Pre-sample setting: Off / Auto / Always
- Auto (default): sample only when no matching history exists. A batch samples one file per group of similar files.
- Off: start immediately; time remaining shows "Estimating..." for roughly the first 30 seconds, seeded by history if any.
- Per-job Start now skips the sample.
- The sample's opening slice is kept as the start of the real output.
