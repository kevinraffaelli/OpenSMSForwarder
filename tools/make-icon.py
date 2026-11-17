#!/usr/bin/env python3
"""Make the launcher icon's foreground layer from icon.jpeg (docs/DECISIONS.md D10).

A developer tool: it needs Pillow and is not part of the Gradle build.

    python3 tools/make-icon.py [--source icon.jpeg] [--out app/src/main/res]
                               [--preview <dir outside the repo>]

The source is a dark rounded square on a light grey background. An adaptive icon
is a 108 dp canvas of which a launcher shows the middle 72 dp under its own mask
(a circle on a Pixel), and only the middle 66 dp circle is safe under every mask.
So the picture is scaled until the arrows, the plane and the text sit inside that
circle, and everything outside the dark square is filled with the square's own
edge colour. The square is a gradient, not one colour, so the fill follows it: the
colours at the square's edge are carried outwards and settle into a linear model
of the square's background.

Output: ic_launcher_foreground.png in mipmap-mdpi .. mipmap-xxxhdpi under --out,
and, with --preview, pictures of the icon under three masks. The geometry is
detected, not hard-coded, so a later version of the picture works too.
"""

from __future__ import annotations

import argparse
import math
import random
import sys
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFilter, ImageFont

REPO = Path(__file__).resolve().parent.parent

# Adaptive icon geometry, in dp.
CANVAS_DP = 108
VIEWPORT_DP = 72  # what a launcher shows, before its mask
SAFE_DP = 66  # diameter of the circle no mask cuts
CONTENT_RADIUS_DP = 32  # the content circle's radius: 1 dp inside the safe circle
DENSITIES = (("mdpi", 108), ("hdpi", 162), ("xhdpi", 216), ("xxhdpi", 324), ("xxxhdpi", 432))

# Source analysis, in source pixels and 8-bit levels.
DARK_BELOW = 148  # luminance: the square's bevel is <= 135, its drop shadow >= 162
INSET_PX = 14  # how far inside the square's edge the kept area starts (clears the bevel)
FEATHER_PX = 6  # blur radius of the kept area's soft edge
CONTENT_DELTA = 45  # a pixel this far from the background model is content
FIT_GRID = 8  # the background model is fitted on a copy scaled down by this
FIT_REJECT = (80, 40, 20, 14, 14, 14)  # per round: drop samples further than this from the fit
MODEL_GRID = 16  # the model is drawn at this spacing, then scaled up
CONTENT_GROW_PX = 6  # the content's soft edges, kept out of the fill
SPREAD_PX = (64, 48, 32, 24, 16, 12, 8, 6, 4, 3, 2)  # blur radii that carry the edge outwards

PREVIEW_PX = 288  # the 72 dp viewport of the xxxhdpi layer
LAUNCHER_PX = (158, 126)  # about 60 dp and 48 dp on a 420 dpi screen


def fail(message: str) -> None:
    sys.exit(f"make-icon: {message}")


def unimodal(values: list[int]) -> list[int]:
    """The largest "falls, then rises" sequence below `values`.

    A convex shape's left edge falls and then rises from top to bottom. Rows where
    a white line reaches the edge give a value that is too large: this removes them.
    """
    before, low = [], math.inf
    for value in values:
        low = min(low, value)
        before.append(low)
    after, low = [], math.inf
    for value in reversed(values):
        low = min(low, value)
        after.append(low)
    after.reverse()
    return [max(a, b) for a, b in zip(before, after)]


def find_square(lum: Image.Image) -> tuple[Image.Image, tuple[int, int, int, int]]:
    """The dark square as a mask, and its bounds (left, top, right, bottom), inclusive."""
    dark = lum.point(lambda v: 255 if v < DARK_BELOW else 0).filter(ImageFilter.MedianFilter(5))
    width, height = dark.size
    spans = []
    for y in range(height):
        box = dark.crop((0, y, width, y + 1)).getbbox()
        spans.append((box[0], box[2] - 1) if box else None)

    top = end = 0  # the longest run of rows that hold dark pixels
    start = None
    for y, span in enumerate(spans + [None]):
        if span is not None and start is None:
            start = y
        elif span is None and start is not None:
            if y - start > end - top:
                top, end = start, y
            start = None
    if end == top:
        fail("no dark square found in the source")

    rows = range(top, end)
    lefts = unimodal([spans[y][0] for y in rows])
    rights = [-v for v in unimodal([-spans[y][1] for y in rows])]
    mask = Image.new("L", dark.size, 0)
    draw = ImageDraw.Draw(mask)
    for i, y in enumerate(rows):
        draw.line([(lefts[i], y), (rights[i], y)], fill=255)

    bounds = (min(lefts), top, max(rights), end - 1)
    side_x, side_y = bounds[2] - bounds[0] + 1, bounds[3] - bounds[1] + 1
    if not 0.95 < side_x / side_y < 1.05:
        fail(f"the dark area is not square: {side_x}x{side_y}")
    if not 0.6 < side_x / width < 0.8:
        fail(f"the dark square is {side_x} of {width} px wide: expected 60-80 %")
    return mask, bounds


def solve3(a: list[list[float]], b: list[float]) -> list[float]:
    """Gauss-Jordan elimination for the 3x3 normal equations."""
    m = [row[:] + [b[i]] for i, row in enumerate(a)]
    for col in range(3):
        pivot = max(range(col, 3), key=lambda r: abs(m[r][col]))
        m[col], m[pivot] = m[pivot], m[col]
        for r in range(3):
            if r != col:
                factor = m[r][col] / m[col][col]
                m[r] = [x - factor * y for x, y in zip(m[r], m[col])]
    return [m[i][3] / m[i][i] for i in range(3)]


class Background:
    """The square's background as one linear gradient per channel.

    Outside `clamp` (the kept area's bounds) it repeats the colour of the nearest
    point inside, so the fill never leaves the square's own range of colours.
    """

    def __init__(self, coefficients, origin, scale, clamp):
        self.coefficients = coefficients
        self.origin = origin
        self.scale = scale
        self.clamp = clamp

    def at(self, x: float, y: float) -> tuple[float, float, float]:
        left, top, right, bottom = self.clamp
        u = (min(max(x, left), right) - self.origin[0]) / self.scale
        v = (min(max(y, top), bottom) - self.origin[1]) / self.scale
        return tuple(c[0] + c[1] * u + c[2] * v for c in self.coefficients)

    def image(self, size: tuple[int, int], offset: tuple[int, int]) -> Image.Image:
        """The model over `size` pixels whose top left is source pixel `offset`."""
        cells = (math.ceil(size[0] / MODEL_GRID), math.ceil(size[1] / MODEL_GRID))
        small = Image.new("RGB", cells)
        pixels = small.load()
        for j in range(cells[1]):
            for i in range(cells[0]):
                # The cell's centre, so that scaling up by MODEL_GRID lands exactly.
                colour = self.at(
                    offset[0] + (i + 0.5) * MODEL_GRID - 0.5,
                    offset[1] + (j + 0.5) * MODEL_GRID - 0.5,
                )
                pixels[i, j] = tuple(min(255, max(0, round(c))) for c in colour)
        full = small.resize((cells[0] * MODEL_GRID, cells[1] * MODEL_GRID), Image.BILINEAR)
        return full.crop((0, 0, size[0], size[1]))


def fit_background(src: Image.Image, inner: Image.Image, bounds) -> Background:
    """Least-squares fit of the gradient, dropping the content round by round."""
    left, top, right, bottom = bounds
    origin = ((left + right) / 2, (top + bottom) / 2)
    scale = (right - left) / 2
    clamp = (left + INSET_PX, top + INSET_PX, right - INSET_PX, bottom - INSET_PX)

    small_size = (src.width // FIT_GRID, src.height // FIT_GRID)
    colours = src.resize(small_size, Image.BOX).load()
    inside = inner.resize(small_size, Image.BOX).load()
    samples = []
    for j in range(small_size[1]):
        for i in range(small_size[0]):
            if inside[i, j] == 255:
                x = (i + 0.5) * FIT_GRID - 0.5
                y = (j + 0.5) * FIT_GRID - 0.5
                samples.append(((x - origin[0]) / scale, (y - origin[1]) / scale, colours[i, j]))

    def fit(chosen):
        coefficients = []
        for channel in range(3):
            a = [[0.0] * 3 for _ in range(3)]
            b = [0.0] * 3
            for u, v, colour in chosen:
                basis = (1.0, u, v)
                for r in range(3):
                    b[r] += basis[r] * colour[channel]
                    for c in range(3):
                        a[r][c] += basis[r] * basis[c]
            coefficients.append(solve3(a, b))
        return coefficients

    chosen = samples
    coefficients = fit(chosen)
    for limit in FIT_REJECT:
        chosen = [
            (u, v, colour)
            for u, v, colour in samples
            if max(abs(colour[k] - (c[0] + c[1] * u + c[2] * v)) for k, c in enumerate(coefficients))
            < limit
        ]
        if len(chosen) < len(samples) // 4:
            fail("the square's background could not be fitted (too little of it is plain)")
        coefficients = fit(chosen)
    return Background(coefficients, origin, scale, clamp)


def peak_difference(a: Image.Image, b: Image.Image) -> Image.Image:
    """Per pixel, the largest channel difference between two RGB images."""
    red, green, blue = ImageChops.difference(a, b).split()
    return ImageChops.lighter(ImageChops.lighter(red, green), blue)


def enclosing_circle(points: list[tuple[float, float]]) -> tuple[float, float, float]:
    """The smallest circle around the points (incremental algorithm, fixed order)."""

    def holds(circle, p):
        return math.hypot(p[0] - circle[0], p[1] - circle[1]) <= circle[2] + 1e-7

    def through2(p, q):
        return ((p[0] + q[0]) / 2, (p[1] + q[1]) / 2, math.dist(p, q) / 2)

    def through3(p, q, r):
        d = 2 * (p[0] * (q[1] - r[1]) + q[0] * (r[1] - p[1]) + r[0] * (p[1] - q[1]))
        if abs(d) < 1e-9:  # on one line: the widest pair decides
            return max((through2(p, q), through2(p, r), through2(q, r)), key=lambda c: c[2])
        pp, qq, rr = (p[0] ** 2 + p[1] ** 2), (q[0] ** 2 + q[1] ** 2), (r[0] ** 2 + r[1] ** 2)
        x = (pp * (q[1] - r[1]) + qq * (r[1] - p[1]) + rr * (p[1] - q[1])) / d
        y = (pp * (r[0] - q[0]) + qq * (p[0] - r[0]) + rr * (q[0] - p[0])) / d
        return (x, y, math.dist((x, y), p))

    pts = list(points)
    random.Random(0).shuffle(pts)  # a fixed seed: the same picture gives the same icon
    circle = None
    for i, p in enumerate(pts):
        if circle is not None and holds(circle, p):
            continue
        circle = (p[0], p[1], 0.0)
        for j, q in enumerate(pts[:i]):
            if holds(circle, q):
                continue
            circle = through2(p, q)
            for r in pts[:j]:
                if not holds(circle, r):
                    circle = through3(p, q, r)
    return circle


def find_content(src: Image.Image, background_image: Image.Image, inner: Image.Image) -> Image.Image:
    """A mask of the arrows, the plane and the text: what stands out from the background."""
    content = peak_difference(src, background_image).point(lambda v: 255 if v > CONTENT_DELTA else 0)
    return ImageChops.darker(content, inner).filter(ImageFilter.MedianFilter(5))


def content_circle(content: Image.Image, bounds) -> tuple[float, float, float]:
    """The smallest circle around the content."""
    points = []
    for y in range(bounds[1], bounds[3] + 1):
        box = content.crop((0, y, content.width, y + 1)).getbbox()
        if box:  # a row's two ends are enough: every corner of the hull is one of them
            points += [(box[0], y), (box[2] - 1, y)]
    if not points:
        fail("no content found inside the square")
    x, y, radius = enclosing_circle(points)

    side = bounds[2] - bounds[0] + 1
    centre = ((bounds[0] + bounds[2]) / 2, (bounds[1] + bounds[3]) / 2)
    if not 0.3 * side < radius < 0.6 * side:
        fail(f"content radius {radius:.0f} px does not fit a {side} px square")
    if max(abs(x - centre[0]), abs(y - centre[1])) > side / 4:
        fail(f"the content's centre ({x:.0f}, {y:.0f}) is far from the square's centre")
    return x, y, radius


def compose(src: Image.Image):
    """The full 108 dp canvas in source resolution, and what was measured."""
    lum = src.convert("L")
    square, bounds = find_square(lum)

    inner = square.filter(ImageFilter.MinFilter(2 * INSET_PX + 1))
    # Soft on the inside only: nothing outside the kept area shows, bevel included.
    soft = inner.filter(ImageFilter.GaussianBlur(FEATHER_PX)).point(
        lambda v: min(255, max(0, (v - 128) * 2))
    )
    soft = ImageChops.darker(soft, inner)

    background = fit_background(src, inner, bounds)
    content = find_content(src, background.image(src.size, (0, 0)), inner)
    cx, cy, radius = content_circle(content, bounds)

    px_per_dp = radius / CONTENT_RADIUS_DP
    side = round(CANVAS_DP * px_per_dp)
    offset = (round(cx - side / 2), round(cy - side / 2))
    place = (-offset[0], -offset[1])

    # The fill starts as the model. The square's plain background is then put back
    # and blurred, with a smaller radius each round, so its real edge colours run
    # outwards (and under the content) and no outline of the square is left.
    plain = ImageChops.subtract(inner, content.filter(ImageFilter.MaxFilter(2 * CONTENT_GROW_PX + 1)))
    model = background.image((side, side), offset)
    fill = model.copy()
    for spread in SPREAD_PX:
        fill.paste(src, place, plain)
        fill = fill.filter(ImageFilter.GaussianBlur(spread))
    canvas = fill.copy()
    canvas.paste(src, place, soft)

    # Outside the safe circle only background may be left. Against the fill, a
    # difference is content; against the model, it is light grey or bevel that got
    # into the fill. (The content circle itself is a pixel or two tight: soft edges
    # fall below the threshold.)
    centre = (cx - offset[0], cy - offset[1])
    reach = px_per_dp * SAFE_DP / 2
    worst = 0
    for reference in (fill, model):
        stray = peak_difference(canvas, reference)
        ImageDraw.Draw(stray).ellipse(
            [centre[0] - reach, centre[1] - reach, centre[0] + reach, centre[1] + reach], fill=0
        )
        worst = max(worst, stray.getextrema()[1])
    if worst > CONTENT_DELTA:
        fail(f"something {worst} levels off the background is left outside the safe circle")

    middle = background.at(*background.origin)
    measured = {
        "square": bounds,
        "circle": (cx, cy, radius),
        "px_per_dp": px_per_dp,
        "side": side,
        "stray": worst,
        "background": "#" + "".join(f"{min(255, max(0, round(c))):02X}" for c in middle),
    }
    return canvas, measured


def write_icons(canvas: Image.Image, out: Path) -> list[tuple[str, int, int]]:
    written = []
    for density, pixels in DENSITIES:
        folder = out / f"mipmap-{density}"
        folder.mkdir(parents=True, exist_ok=True)
        target = folder / "ic_launcher_foreground.png"
        canvas.resize((pixels, pixels), Image.LANCZOS).save(target, "PNG", optimize=True)
        written.append((str(target), pixels, target.stat().st_size))
    return written


def shape_mask(shape: str, size: int) -> Image.Image:
    """A launcher mask, drawn four times larger and scaled down for smooth edges."""
    big = size * 4
    mask = Image.new("L", (big, big), 0)
    draw = ImageDraw.Draw(mask)
    if shape == "circle":
        draw.ellipse([0, 0, big - 1, big - 1], fill=255)
    elif shape == "rounded":
        draw.rounded_rectangle([0, 0, big - 1, big - 1], radius=big * 0.2, fill=255)
    else:  # squircle: |x|^4 + |y|^4 = 1
        half = (big - 1) / 2
        outline = []
        for step in range(720):
            angle = math.tau * step / 720
            cos, sin = math.cos(angle), math.sin(angle)
            outline.append(
                (
                    half + half * math.copysign(abs(cos) ** 0.5, cos),
                    half + half * math.copysign(abs(sin) ** 0.5, sin),
                )
            )
        draw.polygon(outline, fill=255)
    return mask.resize((size, size), Image.LANCZOS)


def preview_font(size: int):
    try:
        return ImageFont.load_default(size=size)
    except TypeError:  # Pillow < 10.1 has only the small bitmap font
        return ImageFont.load_default()


def write_previews(canvas: Image.Image, preview: Path) -> list[str]:
    preview.mkdir(parents=True, exist_ok=True)
    layer = canvas.resize((432, 432), Image.LANCZOS)  # the xxxhdpi layer, as shipped
    edge = (432 - PREVIEW_PX) // 2
    viewport = layer.crop((edge, edge, edge + PREVIEW_PX, edge + PREVIEW_PX))
    font = preview_font(15)
    written = []

    def save(image: Image.Image, name: str) -> None:
        image.save(preview / name, "PNG")
        written.append(str(preview / name))

    def masked(shape: str, size: int = PREVIEW_PX) -> Image.Image:
        icon = viewport if size == PREVIEW_PX else viewport.resize((size, size), Image.LANCZOS)
        icon = icon.convert("RGBA")
        icon.putalpha(shape_mask(shape, size))
        return icon

    def with_safe_circle() -> Image.Image:
        icon = masked("circle")
        inset = PREVIEW_PX * (VIEWPORT_DP - SAFE_DP) / VIEWPORT_DP / 2
        ImageDraw.Draw(icon).ellipse(
            [inset, inset, PREVIEW_PX - 1 - inset, PREVIEW_PX - 1 - inset],
            outline=(0, 230, 118, 255),
            width=2,
        )
        return icon

    for shape in ("circle", "squircle", "rounded"):
        save(masked(shape), f"preview-{shape}.png")

    # The whole 108 dp layer with the viewport and both circles drawn on it.
    guides = layer.resize((864, 864), Image.LANCZOS)
    draw = ImageDraw.Draw(guides)
    for dp, colour in ((VIEWPORT_DP, (255, 82, 82)), (SAFE_DP, (0, 230, 118))):
        inset = 864 * (CANVAS_DP - dp) / CANVAS_DP / 2
        draw.ellipse([inset, inset, 863 - inset, 863 - inset], outline=colour, width=2)
    inset = 864 * (CANVAS_DP - VIEWPORT_DP) / CANVAS_DP / 2
    draw.rectangle([inset, inset, 863 - inset, 863 - inset], outline=(255, 82, 82), width=1)
    save(guides, "preview-canvas.png")

    # One sheet: every mask, the safe circle and the launcher sizes, on light and dark.
    columns = [
        ("circle (Pixel)", lambda: masked("circle")),
        ("squircle", lambda: masked("squircle")),
        ("rounded square", lambda: masked("rounded")),
        ("green = safe circle", with_safe_circle),
    ] + [(f"launcher size, {px} px", lambda px=px: masked("circle", px)) for px in LAUNCHER_PX]
    gap, label_height = 32, 28
    widths = [PREVIEW_PX] * 4 + list(LAUNCHER_PX)
    sheet_width = sum(widths) + gap * (len(widths) + 1)
    row_height = label_height + PREVIEW_PX + gap * 2
    sheet = Image.new("RGB", (sheet_width, row_height * 2))
    draw = ImageDraw.Draw(sheet)
    for row, (backdrop, ink) in enumerate((((236, 239, 241), (40, 40, 40)), ((24, 26, 30), (220, 220, 220)))):
        y = row * row_height
        draw.rectangle([0, y, sheet_width, y + row_height], fill=backdrop)
        x = gap
        for (label, make), width in zip(columns, widths):
            draw.text((x, y + gap - 6), label, fill=ink, font=font)
            icon = make()
            sheet.paste(icon, (x, y + gap + label_height + (PREVIEW_PX - icon.height) // 2), icon)
            x += width + gap
    save(sheet, "preview-sheet.png")
    return written


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--source", type=Path, default=REPO / "icon.jpeg")
    parser.add_argument("--out", type=Path, default=REPO / "app/src/main/res")
    parser.add_argument("--preview", type=Path, help="a directory outside the repo")
    args = parser.parse_args()

    if args.preview and args.preview.resolve().is_relative_to(REPO):
        fail("--preview must be outside the repo")
    if not args.source.is_file():
        fail(f"no source picture at {args.source}")

    canvas, measured = compose(Image.open(args.source).convert("RGB"))
    left, top, right, bottom = measured["square"]
    cx, cy, radius = measured["circle"]
    print(f"square   x {left}-{right}, y {top}-{bottom}")
    print(f"content  centre ({cx:.1f}, {cy:.1f}), radius {radius:.1f} px -> {CONTENT_RADIUS_DP} dp")
    print(f"canvas   {measured['side']} source px ({measured['px_per_dp']:.2f} px per dp)")
    print(f"check    at most {measured['stray']} levels off the background outside the safe circle")
    total = 0
    for path, pixels, size in write_icons(canvas, args.out):
        total += size
        print(f"wrote    {path} ({pixels} px, {size} B)")
    print(f"total    {total} B")
    if args.preview:
        for path in write_previews(canvas, args.preview):
            print(f"preview  {path}")
    print(f"ic_launcher_background  {measured['background']}")


if __name__ == "__main__":
    main()
