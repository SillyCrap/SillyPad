# Draws store/icon-512.png and store/feature-graphic.png. Needs Pillow and the Inter font.
# Usage: python3 store/make_store_art.py store
# If the app is renamed, change the texts below so the art keeps matching the store name.
import sys
from PIL import Image, ImageDraw, ImageFont, ImageFilter
OUT = sys.argv[1]
A, B = (0x3A, 0x7B, 0xFF), (0x9B, 0x4D, 0xFF)

def gradient(w, h):
    img = Image.new("RGB", (w, h)); px = img.load()
    for y in range(h):
        for x in range(w):
            t = (x / w + y / h) / 2
            px[x, y] = tuple(int(A[i] + (B[i] - A[i]) * t) for i in range(3))
    return img.convert("RGBA")

def gamepad(d, ox, oy, k, body=(255, 255, 255, 255), acc=(0x5B, 0x5E, 0xFF, 255), signal=True):
    """The app icon's gamepad in 108-unit icon coordinates, scaled by k and offset."""
    s = lambda v: v * k
    p = lambda x, y: (ox + s(x), oy + s(y))
    d.rounded_rectangle((*p(28, 44), *p(80, 66)), radius=s(11), fill=body)
    for cx in (36, 72):
        d.ellipse((*p(cx - 9, 57), *p(cx + 9, 75)), fill=body)
    d.rectangle((*p(34, 53), *p(46, 57)), fill=acc); d.rectangle((*p(38, 49), *p(42, 61)), fill=acc)
    for x, y in ((68, 50), (73, 55), (68, 60), (63, 55)):
        d.ellipse((*p(x - 2.6, y - 2.6), *p(x + 2.6, y + 2.6)), fill=acc)
    if signal:
        for r in (10, 16):
            d.arc((*p(54 - r, 46 - r), *p(54 + r, 46 + r)), start=225, end=315, fill=body, width=max(1, int(s(3.2))))

# --- 512x512 store icon (full square; Google Play rounds the corners itself) ---
S = 512
icon = gradient(S, S)
k = S / 72                       # show the icon's visible 72-unit area
gamepad(ImageDraw.Draw(icon), -18 * k, -18 * k, k)
icon.convert("RGB").save(f"{OUT}/icon-512.png")

# --- 1024x500 feature graphic ---
W, H = 1024, 500
fg = gradient(W, H)
d = ImageDraw.Draw(fg)
# soft glow behind the gamepad
glow = Image.new("RGBA", (W, H), (0, 0, 0, 0)); gd = ImageDraw.Draw(glow)
gd.ellipse((70, 60, 450, 440), fill=(255, 255, 255, 60)); glow = glow.filter(ImageFilter.GaussianBlur(40))
fg = Image.alpha_composite(fg, glow); d = ImageDraw.Draw(fg)
gamepad(d, 260 - 54 * 6.2, 250 - 55 * 6.2, 6.2)
# Same words as the store name: "SillyPad – Touchpad & Gamepad"
bold = ImageFont.truetype("/usr/share/fonts/opentype/inter/Inter-Bold.otf", 84)
semi = ImageFont.truetype("/usr/share/fonts/opentype/inter/Inter-SemiBold.otf", 44)
small = ImageFont.truetype("/usr/share/fonts/opentype/inter/Inter-Medium.otf", 26)
d.text((500, 120), "SillyPad", font=bold, fill="white")
d.text((504, 228), "Touchpad & Gamepad", font=semi, fill="white")
d.text((506, 300), "for your PC and Steam Deck", font=small, fill=(255, 255, 255, 215))
fg.convert("RGB").save(f"{OUT}/feature-graphic.png")
print("ok", icon.size, fg.size)
