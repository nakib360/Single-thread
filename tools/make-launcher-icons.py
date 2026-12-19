#!/usr/bin/env python3
"""Generate legacy PNG launcher mipmaps (all densities) from the same
design as res/drawable/ic_launcher_foreground.xml + background.

Why: some OEM Settings special-access lists (Usage access, VPN,
Always-on) fail to load an adaptive-icon-only app and show the generic
Android icon. Density PNGs beside mipmap-anydpi-v26 fix that. The PNGs
are generated at build time (build-apk.sh) so the repo stays text-only.
Needs python3 + Pillow; if Pillow is missing the build continues with
the adaptive icon only.
"""
import os
import sys

try:
    from PIL import Image, ImageDraw
except ImportError:
    print("warning: Pillow not available; skipping legacy PNG mipmaps",
          file=sys.stderr)
    sys.exit(0)

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
RES = os.path.join(ROOT, "app", "src", "main", "res")


def render(size, round_icon=False):
    s = size * 4  # supersample, design space is 108 units
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    u = s / 108.0
    navy = (0x16, 0x21, 0x3E, 255)
    teal = (0x14, 0xC8, 0xA0, 255)
    grey = (0x8A, 0x94, 0xA0, 255)
    green = (0x2E, 0xE6, 0xA8, 255)
    if round_icon:
        d.ellipse([0, 0, s - 1, s - 1], fill=navy)
    else:
        d.rectangle([0, 0, s, s], fill=navy)

    def line(pts, color, w):
        d.line([(x * u, y * u) for x, y in pts], fill=color,
               width=int(w * u), joint="curve")
        for x, y in (pts[0], pts[-1]):
            r = w * u / 2
            d.ellipse([x * u - r, y * u - r, x * u + r, y * u + r],
                      fill=color)

    def quad(p0, p1, p2, n=30):
        return [((1 - t) ** 2 * p0[0] + 2 * (1 - t) * t * p1[0] + t * t * p2[0],
                 (1 - t) ** 2 * p0[1] + 2 * (1 - t) * t * p1[1] + t * t * p2[1])
                for t in (i / n for i in range(n + 1))]

    # Green line first so the shield covers it (same as the vector).
    line([(54, 54), (92, 54)], green, 4.5)
    line([(16 + 26 * t, 32 + 14 * (t * t * (3 - 2 * t)))
          for t in (i / 40 for i in range(41))], grey, 4)
    line([(16, 54), (40, 54)], grey, 4)
    line([(16 + 26 * t, 76 - 14 * (t * t * (3 - 2 * t)))
          for t in (i / 40 for i in range(41))], grey, 4)
    # Shield: M38,40.5 Q54,35.6 70,40.5 L70,53.1 Q70,67.5 54,76.5
    #         Q38,67.5 38,53.1 Z
    pts = (quad((38, 40.5), (54, 35.6), (70, 40.5)) + [(70, 53.1)] +
           quad((70, 53.1), (70, 67.5), (54, 76.5)) +
           quad((54, 76.5), (38, 67.5), (38, 53.1)))
    d.polygon([(x * u, y * u) for x, y in pts], fill=teal)
    img = img.resize((size, size), Image.LANCZOS)
    return img  # truecolor RGBA: palette PNGs confuse some OEM icon loaders


for name, size in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96),
                   ("xxhdpi", 144), ("xxxhdpi", 192)]:
    folder = os.path.join(RES, "mipmap-" + name)
    os.makedirs(folder, exist_ok=True)
    # Legacy ic_launcher stays palette-quantized (unused by the
    # manifest now; keeps APK size down).
    render(size).quantize(colors=64, method=Image.FASTOCTREE).save(
        os.path.join(folder, "ic_launcher.png"), optimize=True)
    render(size, True).quantize(colors=64, method=Image.FASTOCTREE).save(
        os.path.join(folder, "ic_launcher_round.png"), optimize=True)
    # ic_app is what the manifest references: PNG-only at every
    # density, no anydpi adaptive variant, so Settings lists that
    # cannot render vector/adaptive icons still get a bitmap.
    render(size).save(os.path.join(folder, "ic_app.png"), optimize=True)
    render(size, True).save(os.path.join(folder, "ic_app_round.png"),
                            optimize=True)
print("legacy PNG mipmaps generated")
