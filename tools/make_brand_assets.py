#!/usr/bin/env python3
"""Render launcher icons and TV banners from the Android home screen's vector mark.

Run from any directory with Pillow, CairoSVG and fonts-noto-cjk installed.
Use --app-only to update Android resources without regenerating store listings.
"""
import argparse
import io
import math
import pathlib
import xml.etree.ElementTree as ET

import cairosvg
from PIL import Image, ImageColor, ImageDraw, ImageFont


ROOT = pathlib.Path(__file__).resolve().parent.parent
RES = ROOT / "app/src/main/res"
STORE = ROOT / "fastlane/metadata/android/en-US/images"
ANDROID = "{http://schemas.android.com/apk/res/android}"
FONT_DIR = pathlib.Path("/usr/share/fonts/opentype/noto")


def mark(side):
    vector = ET.parse(RES / "drawable/lc_cast_mark.xml").getroot()
    svg = ET.Element("svg", xmlns="http://www.w3.org/2000/svg", viewBox="0 0 24 24")
    for path in vector.findall("path"):
        attrs = {"d": path.attrib[ANDROID + "pathData"], "fill": "none"}
        for name, svg_name in (("fillColor", "fill"), ("strokeColor", "stroke"),
                               ("strokeWidth", "stroke-width"), ("strokeLineCap", "stroke-linecap"),
                               ("strokeLineJoin", "stroke-linejoin")):
            if ANDROID + name in path.attrib:
                attrs[svg_name] = path.attrib[ANDROID + name]
        ET.SubElement(svg, "path", attrs)
    png = cairosvg.svg2png(bytestring=ET.tostring(svg), output_width=side, output_height=side)
    return Image.open(io.BytesIO(png)).convert("RGBA")


def backdrop(w, h, cx, cy, radius):
    gradient = ET.parse(RES / "drawable/lc_ic_launcher_background.xml").find(".//gradient")
    center, edge = [ImageColor.getrgb("#" + item.attrib[ANDROID + "color"][-6:]) for item in gradient]
    ramp = [tuple(round(a + (b - a) * i / 255) for a, b in zip(center, edge)) for i in range(256)]
    img = Image.new("RGB", (w, h))
    img.putdata([ramp[min(255, round(255 * math.hypot(x - cx, y - cy) / radius))]
                 for y in range(h) for x in range(w)])
    return img.convert("RGBA")


def legacy_icon(px, circular=False):
    size = px * 3
    # The legacy icon shows the central 72 units of the adaptive icon's 108-unit design space.
    img = backdrop(size, size, size * 21/72, size * 27/72, size * 78/72)
    symbol = mark(round(size * (108/72) * .52))
    offset = (size - symbol.width) // 2
    img.alpha_composite(symbol, (offset, offset))
    mask = Image.new("L", img.size)
    draw = ImageDraw.Draw(mask)
    bounds = (0, 0, size - 1, size - 1)
    if circular:
        draw.ellipse(bounds, fill=255)
    else:
        draw.rounded_rectangle(bounds, radius=round(size * .22), fill=255)
    img.putalpha(mask)
    return img.resize((px, px), Image.Resampling.LANCZOS)


def banner(w, h):
    img = backdrop(w, h, w * .26, h * .43, w * .80)
    symbol = mark(round(h * .48))
    img.alpha_composite(symbol, (round(w * .30 - symbol.width / 2), (h - symbol.height) // 2))
    draw = ImageDraw.Draw(img)
    title = ImageFont.truetype(str(FONT_DIR / "NotoSansCJK-Bold.ttc"), round(h * .285), index=2)
    sub = ImageFont.truetype(str(FONT_DIR / "NotoSansCJK-Regular.ttc"), round(h * .118), index=2)
    draw.text((w * .48, h * .30), "轻投", font=title, fill="#EDF1F5", anchor="lt")
    draw.text((w * .485, h * .64), "LiteCast", font=sub, fill="#B4BFC8", anchor="lt")
    return img.convert("RGB")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app-only", action="store_true")
    args = parser.parse_args()
    for qualifier, px in (("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)):
        folder = RES / f"mipmap-{qualifier}"
        legacy_icon(px).save(folder / "lc_ic_launcher.png", optimize=True)
        legacy_icon(px, circular=True).save(folder / "ic_launcher_round.png", optimize=True)
    for qualifier, scale in (("xhdpi", 2), ("xxhdpi", 3)):
        banner(320 * scale, 180 * scale).save(RES / f"drawable-{qualifier}/lc_banner.png", optimize=True)
    if not args.app_only:
        STORE.mkdir(parents=True, exist_ok=True)
        legacy_icon(512).save(STORE / "icon.png", optimize=True)
        banner(1280, 720).save(STORE / "tvBanner.png", optimize=True)
        banner(1024, 500).save(STORE / "featureGraphic.png", optimize=True)


if __name__ == "__main__":
    main()
