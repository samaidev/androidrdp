#!/usr/bin/env python3
"""Generate LiteRDP launcher icons (monitor + link motif) at several densities."""
from PIL import Image, ImageDraw

SIZES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
}

BG = (37, 99, 171, 255)      # #2563AB
DARK = (26, 76, 140, 255)
LIGHT = (233, 240, 250, 255)
ACCENT = (132, 204, 255, 255)


def draw_icon(size: int) -> Image.Image:
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    # rounded background
    r = size // 5
    d.rounded_rectangle([0, 0, size - 1, size - 1], radius=r, fill=BG)
    # monitor screen
    m = size // 8
    screen = [m, m, size - m, size - m - m // 2]
    d.rounded_rectangle(screen, radius=size // 12, fill=DARK)
    inner = [screen[0] + m // 2, screen[1] + m // 2, screen[2] - m // 2, screen[3] - m // 2]
    d.rounded_rectangle(inner, radius=size // 16, fill=LIGHT)
    # stand
    cx = size // 2
    sy = screen[3] + 1
    d.rectangle([cx - m // 2, sy, cx + m // 2, sy + m // 2], fill=DARK)
    d.rounded_rectangle([cx - m * 2 // 2, sy + m // 2, cx + m * 2 // 2, sy + m // 2 + m // 3],
                        radius=size // 24, fill=DARK)
    # remote link: two arrows
    aw = size // 6
    ax1, ay = inner[0] + m // 2, (inner[1] + inner[3]) // 2 - aw // 2
    d.polygon([(ax1, ay), (ax1 + aw * 0.6, ay), (ax1 + aw * 0.6, ay - aw * 0.3),
               (ax1 + aw, ay + aw * 0.2), (ax1 + aw * 0.6, ay + aw * 0.7),
               (ax1 + aw * 0.6, ay + aw * 0.4), (ax1, ay + aw * 0.4)], fill=ACCENT)
    ax2 = inner[2] - m // 2
    d.polygon([(ax2, ay + aw * 0.4), (ax2 - aw * 0.6, ay + aw * 0.4), (ax2 - aw * 0.6, ay + aw * 0.7),
               (ax2 - aw, ay + aw * 0.2), (ax2 - aw * 0.6, ay - aw * 0.3),
               (ax2 - aw * 0.6, ay), (ax2, ay)], fill=ACCENT)
    return img


import os
base = os.path.join(os.path.dirname(__file__), "..", "LiteRDP", "app", "res")
for folder, px in SIZES.items():
    out_dir = os.path.join(base, folder)
    os.makedirs(out_dir, exist_ok=True)
    img = draw_icon(px)
    img.save(os.path.join(out_dir, "ic_launcher.png"))
    print(f"{folder}/ic_launcher.png {px}x{px}")
