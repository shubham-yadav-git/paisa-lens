"""Renders Play Store / README brand assets from the same geometry as the launcher icon."""
import sys
from PIL import Image, ImageDraw, ImageFont

TEAL_A, TEAL_B = (18, 114, 112), (10, 63, 62)
MINT, PAPER, INK = (61, 220, 151), (250, 248, 243), (28, 35, 33)
OUT = sys.argv[1] if len(sys.argv) > 1 else "."

def gradient(w, h):
    img = Image.new("RGB", (w, h))
    px = img.load()
    for y in range(h):
        for x in range(w):
            t = (x / w + y / h) / 2
            px[x, y] = tuple(int(a + (b - a) * t) for a, b in zip(TEAL_A, TEAL_B))
    return img

def bezier(p0, p1, p2, p3, n=40):
    pts = []
    for i in range(n + 1):
        t = i / n
        x = (1-t)**3*p0[0] + 3*(1-t)**2*t*p1[0] + 3*(1-t)*t**2*p2[0] + t**3*p3[0]
        y = (1-t)**3*p0[1] + 3*(1-t)**2*t*p1[1] + 3*(1-t)*t**2*p2[1] + t**3*p3[1]
        pts.append((x, y))
    return pts

def stroke(d, pts, width, color):
    d.line(pts, fill=color, width=int(width), joint="curve")
    r = width / 2
    for x, y in (pts[0], pts[-1]):
        d.ellipse((x - r, y - r, x + r, y + r), fill=color)

def mark(d, ox, oy, s):
    """Draw the lens mark; (ox, oy) is the top-left of a 108-unit box scaled by s."""
    P = lambda x, y: (ox + x * s, oy + y * s)
    stroke(d, [P(63, 63), P(74, 74)], 8 * s, MINT)
    cx, cy, r, w = ox + 50 * s, oy + 50 * s, 18 * s, 5.5 * s
    d.ellipse((cx - r - w/2, cy - r - w/2, cx + r + w/2, cy + r + w/2), outline=MINT, width=int(w))
    gw = 3 * s
    stroke(d, [P(43, 40.5), P(57, 40.5)], gw, PAPER)
    stroke(d, [P(43, 46), P(57, 46)], gw, PAPER)
    curve = bezier(P(47, 40.5), P(55, 40.5), P(55, 51.5), P(47, 51.5))
    stroke(d, curve + [P(43, 51.5)], gw, PAPER)
    stroke(d, [P(43, 51.5), P(54, 61)], gw, PAPER)

def font(size, bold=True):
    for f in ["/System/Library/Fonts/Supplemental/Arial Bold.ttf" if bold else "/System/Library/Fonts/Supplemental/Arial.ttf",
              "/System/Library/Fonts/Helvetica.ttc"]:
        try: return ImageFont.truetype(f, size)
        except OSError: pass
    return ImageFont.load_default()

SS = 4  # supersampling

# 512x512 Play icon (full-bleed square; Play applies its own mask)
big = gradient(512 * SS, 512 * SS)
# Play icons have no adaptive-icon padding, so the mark is drawn larger than on the launcher.
sc = 512 * SS / 80
mark(ImageDraw.Draw(big), -12 * sc, -12 * sc, sc)
big.resize((512, 512), Image.LANCZOS).save(f"{OUT}/icon-512.png")

# 1024x500 feature graphic
W, H = 1024 * SS, 500 * SS
fg = gradient(W, H)
d = ImageDraw.Draw(fg)
mark(d, 40 * SS, 70 * SS, 360 * SS / 108)
x0 = 430 * SS
d.text((x0, 120 * SS), "Paisa Lens", font=font(84 * SS), fill=PAPER)
d.text((x0, 222 * SS), "Your money patterns.", font=font(40 * SS, False), fill=PAPER)
d.text((x0, 270 * SS), "Your phone only.", font=font(40 * SS, False), fill=PAPER)
tag = "🔒  Offline · No internet · No ads · No tracking".replace("🔒  ", "")
tf = font(24 * SS)
tw = d.textlength(tag, font=tf)
d.rounded_rectangle((x0, 350 * SS, x0 + tw + 48 * SS, 398 * SS), radius=24 * SS, fill=MINT)
d.text((x0 + 24 * SS, 360 * SS), tag, font=tf, fill=TEAL_B)
fg.resize((1024, 500), Image.LANCZOS).save(f"{OUT}/feature-graphic.png")
print("ok")
