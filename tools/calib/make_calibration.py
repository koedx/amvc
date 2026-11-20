#!/usr/bin/env python3
"""Generate AMV calibration clips for finding the player's visible window.

Each clip is a 10-second test pattern drawn at 160x128 (and a pixel-doubled 320x256 copy):

* A ruler along the top and bottom: 16-pixel blocks (32 at 2x), each a distinct colour and
  numbered 0-9 from the left edge of the frame. The leftmost number you can see on the
  player, times the block width, is the window's x offset.
* Tick marks every 4 pixels under the top ruler, to read partly visible blocks.
* A red line on the frame's outermost columns and rows, and a yellow box drawn exactly
  where amvc currently expects the visible window (x = 32, 128 x 128 at native size).
  If the yellow box sits exactly on the screen's edges, the expected window is right.
* A frame counter and a white square that flashes once a second together with a short
  beep, to check audio/video sync.

Requires Pillow and an ffmpeg with the amv and adpcm_ima_amv encoders on PATH.
Usage: make_calibration.py [--out DIR] [--seconds N]
"""

import argparse
import subprocess
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

W, H = 160, 128          # native frame
WIN_X, WIN_W = 32, 128   # expected visible window (UNVERIFIED, this clip checks it)
BLOCK = 16
FPS = 25

# Ten clearly distinct block colours (index = block number).
PALETTE = [
    (230, 25, 75), (245, 130, 48), (255, 225, 25), (60, 180, 75), (70, 240, 240),
    (0, 130, 200), (145, 30, 180), (240, 50, 230), (210, 245, 60), (250, 190, 212),
]


def font(size: int):
    for name in ("DejaVuSansMono-Bold.ttf", "/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            pass
    return ImageFont.load_default(size=size)


DIGIT_FONT = font(12)
TEXT_FONT = font(10)


def text_dark(rgb) -> bool:
    """Whether black text reads better than white on this colour."""
    r, g, b = rgb
    return 0.299 * r + 0.587 * g + 0.114 * b > 140


def draw_ruler(d: ImageDraw.ImageDraw, y0: int):
    for i in range(W // BLOCK):
        x0 = i * BLOCK
        colour = PALETTE[i % len(PALETTE)]
        d.rectangle([x0, y0, x0 + BLOCK - 1, y0 + 15], fill=colour)
        ink = (0, 0, 0) if text_dark(colour) else (255, 255, 255)
        d.text((x0 + BLOCK / 2, y0 + 8), str(i), font=DIGIT_FONT, fill=ink, anchor="mm")


def frame(n: int) -> Image.Image:
    img = Image.new("RGB", (W, H), (40, 40, 40))
    d = ImageDraw.Draw(img)
    draw_ruler(d, 0)
    draw_ruler(d, H - 16)

    # Ticks under the top ruler: every 4 px short, every 8 px longer, every 16 px longest.
    for x in range(0, W, 4):
        length = 8 if x % 16 == 0 else 5 if x % 8 == 0 else 3
        d.line([x, 16, x, 16 + length - 1], fill=(220, 220, 220))

    # Frame edges in red, expected window in yellow.
    d.rectangle([0, 0, W - 1, H - 1], outline=(255, 0, 0))
    d.rectangle([WIN_X, 0, WIN_X + WIN_W - 1, H - 1], outline=(255, 255, 0))

    # Centre text, inside the expected window.
    cx = WIN_X + WIN_W // 2
    secs = n / FPS
    d.text((cx, 40), "amvc calibration", font=TEXT_FONT, fill=(255, 255, 255), anchor="mm")
    d.text((cx, 54), f"frame {n:03d}", font=TEXT_FONT, fill=(255, 255, 255), anchor="mm")
    d.text((cx, 66), f"{secs:4.2f} s", font=TEXT_FONT, fill=(200, 200, 200), anchor="mm")
    d.text((cx, 80), f"window x={WIN_X}", font=TEXT_FONT, fill=(255, 255, 0), anchor="mm")

    # Sync flash: first two frames of every second, matching the beep.
    if n % FPS < 2:
        d.rectangle([cx - 8, 88, cx + 7, 103], fill=(255, 255, 255))
    else:
        d.rectangle([cx - 8, 88, cx + 7, 103], outline=(120, 120, 120))
    return img


def encode(out: Path, scale: int, seconds: int):
    w, h = W * scale, H * scale
    samples = 22050 // FPS
    cmd = [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{w}x{h}", "-r", str(FPS), "-i", "-",
        "-f", "lavfi", "-i", f"aevalsrc='if(lt(mod(t,1),0.08),0.6*sin(2*PI*1000*t),0)':s=22050:c=mono:d={seconds}",
        "-map", "0:v", "-map", "1:a",
        "-c:v", "amv", "-pix_fmt", "yuvj420p", "-q:v", "3",
        "-c:a", "adpcm_ima_amv", "-ar", "22050", "-ac", "1", "-block_size", str(samples),
        "-t", str(seconds), str(out),
    ]
    print(f"[calib] encoding {out.name} ({w}x{h}, {seconds} s)", flush=True)
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE)
    try:
        for n in range(seconds * FPS):
            img = frame(n)
            if scale != 1:
                img = img.resize((w, h), Image.NEAREST)
            proc.stdin.write(img.tobytes())
    finally:
        proc.stdin.close()
    if proc.wait() != 0:
        sys.exit(f"ffmpeg failed for {out}")


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--out", default=str(Path(__file__).parent / "out"))
    ap.add_argument("--seconds", type=int, default=10)
    args = ap.parse_args()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    ref = out / "amvc-calibration-reference.png"
    frame(0).resize((W * 4, H * 4), Image.NEAREST).save(ref)
    print(f"[calib] wrote {ref.name} (reference frame at 4x)", flush=True)

    encode(out / "amvc-calibration-160x128.amv", 1, args.seconds)
    encode(out / "amvc-calibration-320x256.amv", 2, args.seconds)
    print("[calib] done", flush=True)


if __name__ == "__main__":
    main()
