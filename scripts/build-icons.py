"""Build the full Kestrel icon set from the generated crimson/gold mark.

Two things matter here:
  1. The web icons need the rounded-square plate baked in (browsers won't round
     it for us). The maskable one needs *no* rounding and full bleed, because
     Android/Chrome apply their own mask.
  2. The Android adaptive foreground must be TRANSPARENT and small enough to sit
     inside the 66% safe zone — the previous version baked a rounded square into
     the foreground, so the launcher's mask double-framed it.
"""
from PIL import Image, ImageDraw

SRC = "docs/icon-source.png"
OUT = "kestrel/static"

src = Image.open(SRC).convert("RGB")

# The generated art has a hairline border near the edges; crop in slightly so the
# icon reads as a full-bleed plate rather than a framed picture.
W, H = src.size
M = int(W * 0.012)
art = src.crop((M, M, W - M, H - M))

PLATE = (10, 7, 8)          # obsidian warm black, matches the art's background

def rounded(size, radius_pct=0.225, maskable=False):
    im = art.resize((size, size), Image.LANCZOS)
    if maskable:
        return im  # full bleed, no rounding
    r = int(size * radius_pct)
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, size - 1, size - 1], radius=r, fill=255)
    out = Image.new("RGB", (size, size), PLATE)
    out.paste(im, (0, 0), mask)
    # keep corners transparent so the page background shows through
    rgba = out.convert("RGBA")
    rgba.putalpha(mask)
    return rgba

# ---- web / PWA icons ----
icon192 = rounded(192)
icon512 = rounded(512)
icon192.save(f"{OUT}/icon-192.png", optimize=True)
icon512.save(f"{OUT}/icon-512.png", optimize=True)

# maskable: full bleed square, art scaled down so nothing important is clipped
# maskable: inset the art so nothing important is clipped by the 80% circle
m512 = Image.new("RGB", (512, 512), PLATE)
inner = art.resize((int(512 * 0.80),) * 2, Image.LANCZOS)
off = (512 - inner.width) // 2
m512.paste(inner, (off, off))
m512.save(f"{OUT}/icon-maskable.png", optimize=True)

# apple touch icon: no transparency, square (iOS rounds it itself)
rounded(180).convert("RGB").save(f"{OUT}/apple-touch-icon.png", optimize=True)

# favicon
rounded(64).save(f"{OUT}/favicon-64.png", optimize=True)

print("web icons written")

# ---- Android adaptive foreground: transparent, inside the safe zone ----
# Canvas 108dp; the visible area is the inner 72dp, safe zone 66dp (~61%).
DEN = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
for name, px in DEN.items():
    canvas = Image.new("RGBA", (px, px), (0, 0, 0, 0))
    art_px = int(px * 0.72)                      # comfortably inside the mask
    art_img = art.resize((art_px, art_px), Image.LANCZOS).convert("RGBA")

    # knock the dark plate out to transparency so only the mark floats
    px_data = art_img.load()
    for y in range(art_px):
        for x in range(art_px):
            r, g, b, _ = px_data[x, y]
            lum = max(r, g, b)
            if lum < 42:                          # background, not the mark
                px_data[x, y] = (r, g, b, 0)

    off = (px - art_px) // 2
    canvas.paste(art_img, (off, off), art_img)
    canvas.save(f"android/app/src/main/res/mipmap-{name}/ic_launcher_foreground.png")
    print(f"  foreground {name}: {px}x{px} (art {art_px}px)")

# ---- legacy launcher icons (pre-API 26): square with baked rounding ----
LEG = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
for name, px in LEG.items():
    rounded(px, radius_pct=0.16).convert("RGB").save(
        f"android/app/src/main/res/mipmap-{name}/ic_launcher.png"
    )
    print(f"  legacy {name}: {px}x{px}")

# adaptive background colour in colors.xml
print("done")
