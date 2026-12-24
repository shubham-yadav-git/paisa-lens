"""Frames raw 1080x2400 captures into 1080x1920 branded Play Store screenshots."""
import sys
from PIL import Image, ImageDraw, ImageFont, ImageFilter
src, out = sys.argv[1], sys.argv[2]
shots = [(a, b) for a, b in (x.split("=", 1) for x in sys.argv[3:])]
TEAL_A, TEAL_B, PAPER, MINT = (18, 114, 112), (10, 63, 62), (250, 248, 243), (61, 220, 151)
def font(sz):
    try: return ImageFont.truetype("/System/Library/Fonts/Supplemental/Arial Bold.ttf", sz)
    except OSError: return ImageFont.load_default()
W, H = 1080, 1920
for i, (fname, caption) in enumerate(shots, 1):
    bg = Image.new("RGB", (W, H)); px = bg.load()
    for y in range(H):
        t = y / H
        c = tuple(int(a + (b - a) * t) for a, b in zip(TEAL_A, TEAL_B))
        for x in range(W): px[x, y] = c
    d = ImageDraw.Draw(bg)
    f = font(64)
    lines = caption.split("|")
    y = 90
    for ln in lines:
        w = d.textlength(ln, font=f); d.text(((W - w) / 2, y), ln, font=f, fill=PAPER); y += 80
    shot = Image.open(f"{src}/{fname}").convert("RGB")
    sh = 1480; sw = int(shot.width * sh / shot.height)
    shot = shot.resize((sw, sh), Image.LANCZOS)
    x0, y0 = (W - sw) // 2, H - sh - 60
    mask = Image.new("L", (sw, sh), 0); ImageDraw.Draw(mask).rounded_rectangle((0, 0, sw, sh), 44, fill=255)
    shadow = Image.new("RGBA", (sw + 80, sh + 80), (0, 0, 0, 0))
    ImageDraw.Draw(shadow).rounded_rectangle((40, 40, sw + 40, sh + 40), 44, fill=(0, 0, 0, 110))
    bg.paste(shadow.filter(ImageFilter.GaussianBlur(22)), (x0 - 40, y0 - 30), shadow.filter(ImageFilter.GaussianBlur(22)))
    bg.paste(shot, (x0, y0), mask)
    bg.save(f"{out}/{i:02d}.png")
print("framed", len(shots))
