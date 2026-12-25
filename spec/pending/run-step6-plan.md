---
kind: task
added: 2026-12-25T08:01Z
waits: tablet
---
# Run the `step6` bench plan on the tablet
Bench tab, plan step6, clips folder `~/dev/amvc/testclips`. It settles, or gives the numbers for:
- every clip converts, and E11, E12 and E31 are refused (`expect` on each run);
- resumed files have the same video as uninterrupted ones, with every decoder (`compare`); E32 is damaged where its resume starts, so a difference there is not a fault by itself;
- forced writes cost under 1% of the time (`disk`; the database row per checkpoint isn't included);
- peak memory per run, above all D07 and D12 (2160p in software).
Then record the measurements in `04-engine.md` and delete this file.
