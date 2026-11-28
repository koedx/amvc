# Size and quality

## No quantizer control
FFmpeg's AMV encoder gave byte-identical output for every quality option tried: default, `-q:v 2`, `-q:v 31`, `-qscale:v 31`, `-global_quality` with `-flags +qscale`, `-qmin/-qmax 20`, `-b:v 100k`, `-b:v 400k`, and `-b:v` with `-maxrate/-bufsize` (100 frames of a detailed test pattern, 347,438 bytes each time). AMV files carry no quantization tables, so the player's decoder uses its own fixed ones and the encoder has to match them. A quality slider built on the quantizer therefore does not exist for this format. `-intra_matrix` is also ignored for AMV in the encoder source.

The reason, in `libavcodec/mpegvideo_enc.c` (FFmpeg 9.1): for AMV the encoder replaces the quantization matrices with the fixed SP5X tables (`sp5x_qscale_five_quant_table`, luma DC 13, chroma DC 14) and forces the quantizer scale to 8 on every frame, whatever the rate control chose. amvc's encoder path (the same encoder through JNI) was checked to give the same bytes as the command line with and without `-q:v 3` (`04-engine.md`, Encoders).

## Size model
size = audio + video.
- Audio is fixed: 22050 Hz, 4 bits per sample, plus an 8-byte header per frame. About 11.2 KB/s, roughly 40 MB per hour of output, whatever the picture or the sound.
- Video is frames x bytes per frame. Measured on synthetic patterns (real video UNVERIFIED):

| Frame | Pattern | Bytes per frame |
|---|---|---|
| 160 x 128 | detailed fractal | about 3.0 KB |
| 160 x 128 | calibration clip | about 4.4 KB |
| 320 x 256 | calibration clip | about 9.7 KB |

The 2x profile is about 2.2 times the size of native, not 4 times, because JPEG compresses larger frames more efficiently per pixel.

At 25 fps, one hour of native output is roughly 270 to 400 MB of video plus 40 MB of audio (about 310 to 440 MB). One hour at 2x is roughly 880 MB of video plus audio. These are estimates until measured on real video; the Analyze panel's sample run reports actual bytes per frame.

## Size levers
All are cheap, and none lengthens a conversion.
1. **Profile size**: native or 2x.
2. **Frame rate**: video bytes scale with fps; audio stays constant. Rates where 22050 divides evenly by fps are possible (10, 15, 18, 21, 25, 30). Player acceptance of rates other than 25 and 30 is UNVERIFIED. Fewer fps also shortens conversion, since fewer frames are rendered and encoded; decode cost is unchanged.
3. **Pre-filter**: light softening in the native downscale's final stage, at output size. Detailed sources compress better at no meaningful time cost, at the price of a softer picture. The area average already removes most source noise, so savings are smaller than with full-size encoders; they are UNVERIFIED, and the filter is not built yet (D-052).

## Presets (no continuous slider)
- Best: 25 fps, no filter.
- Balanced: 25 fps, light denoise.
- Small: 15 fps, light denoise.

Quality floor: nothing below 15 fps and no filter stronger than light. Both values are UNVERIFIED until judged on the player.

The New Job and Analyze screens show the estimated output size per preset and per profile, so the user sees the saving before starting. A preset is offered as "smaller" only when it saves a meaningful share of the file (the 40 MB/h audio floor limits what is possible).
