#!/usr/bin/env python3
"""Deterministic official application icon compiler for RustedWarfare-Reforge (S1).

Single source of truth for the official S1 geometric emblem:
- 14.3 deg (k = 0.255) sheared industrial stencil "R" + left parallel NASA-Punk tri-color stripe;
- Two optical LOD profiles (Standard >= 32px, Micro 16px/24px);
- Console variant with high-contrast amber ">_" badge (solid amber corner block at 16px);
- Deterministic PNG, 7-frame Windows ICO (16/24/32/48/64/128/256), SVG, and Android Adaptive/Monochrome XML.

Usage:
    python -B Decompile/tools/build_app_icons.py
    python -B Decompile/tools/build_app_icons.py --check
    python -B Decompile/tools/build_app_icons.py --preview-sheet <out.png>
"""

from __future__ import annotations

import argparse
import hashlib
import io
import math
import re
import struct
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Sequence, Tuple

from PIL import Image, ImageDraw, ImageFont

# Official S1 exact palette (hex & RGBA)
HEX_BG = "#161A1E"
HEX_BEVEL = "#323C46"
HEX_BONE = "#F2EDE0"
HEX_STRIPE_TOP = "#D94426"
HEX_STRIPE_MID = "#E6AA2D"
HEX_STRIPE_BOT = "#4D7899"
HEX_RUST_ORANGE = "#DC5A22"
HEX_CONSOLE_BG = "#101418"
HEX_WHITE = "#FFFFFF"

Point = Tuple[float, float]
Polygon = List[Point]


def hex_to_rgba(color_hex: str, alpha: int = 255) -> Tuple[int, int, int, int]:
    cleaned = color_hex.lstrip("#")
    return (
        int(cleaned[0:2], 16),
        int(cleaned[2:4], 16),
        int(cleaned[4:6], 16),
        alpha,
    )


RGBA_BG = hex_to_rgba(HEX_BG)
RGBA_BEVEL = hex_to_rgba(HEX_BEVEL)
RGBA_BONE = hex_to_rgba(HEX_BONE)
RGBA_STRIPE_TOP = hex_to_rgba(HEX_STRIPE_TOP)
RGBA_STRIPE_MID = hex_to_rgba(HEX_STRIPE_MID)
RGBA_STRIPE_BOT = hex_to_rgba(HEX_STRIPE_BOT)
RGBA_CONSOLE_BG = hex_to_rgba(HEX_CONSOLE_BG)
RGBA_WHITE = hex_to_rgba(HEX_WHITE)

PC_PNG_SIZES: Tuple[int, ...] = (16, 24, 32, 48, 64, 128, 256)
ICO_SIZES: Tuple[int, ...] = (16, 24, 32, 48, 64, 128, 256)
ANDROID_MIPMAP_SIZES: Tuple[Tuple[str, int], ...] = (
    ("mipmap-mdpi", 48),
    ("mipmap-hdpi", 72),
    ("mipmap-xhdpi", 96),
    ("mipmap-xxhdpi", 144),
    ("mipmap-xxxhdpi", 192),
)

ANDROID_VIEWPORT = 108.0
ANDROID_CENTER = 54.0
ANDROID_SAFE_CIRCLE_RADIUS = 33.0
ANDROID_TARGET_SAFE_RADIUS = 32.2  # Leaves crisp margin inside the 66dp safe circle


@dataclass(frozen=True)
class LodProfile:
    name: str
    shear_k: float
    glyph_h: float
    width_ratio: float
    stroke_scale: float
    bowl_h_ratio: float
    top_bar_ratio: float
    bot_bar_ratio: float
    chamfer_tr_ratio: float
    chamfer_br_ratio: float
    gap_h: float
    gap_v: float
    stripe_w: float
    stripe_gap: float
    seg_gap: float
    optical_shift_x: float
    bevel_w: float
    corner_radius: float


LOD_STANDARD = LodProfile(
    name="standard",
    shear_k=0.255,
    glyph_h=158.0,
    width_ratio=0.78,
    stroke_scale=1.0,
    bowl_h_ratio=0.555,
    top_bar_ratio=0.180,
    bot_bar_ratio=0.172,
    chamfer_tr_ratio=0.155,
    chamfer_br_ratio=0.140,
    gap_h=6.2,
    gap_v=6.2,
    stripe_w=17.5,
    stripe_gap=12.5,
    seg_gap=3.6,
    optical_shift_x=1.5,
    bevel_w=5.0,
    corner_radius=34.0,
)

LOD_MICRO = LodProfile(
    name="micro",
    shear_k=0.255,
    glyph_h=172.0,
    width_ratio=0.78,
    stroke_scale=0.98,
    bowl_h_ratio=0.555,
    top_bar_ratio=0.180,
    bot_bar_ratio=0.172,
    chamfer_tr_ratio=0.155,
    chamfer_br_ratio=0.140,
    gap_h=7.8,
    gap_v=7.8,
    stripe_w=19.5,
    stripe_gap=11.5,
    seg_gap=4.5,
    optical_shift_x=1.5,
    bevel_w=11.0,
    corner_radius=36.0,
)


@dataclass(frozen=True)
class ColoredPolygon:
    role: str
    color_hex: str
    points: Tuple[Point, ...]


def select_lod(size_px: int) -> LodProfile:
    return LOD_MICRO if size_px <= 24 else LOD_STANDARD


def _rect_poly(u0: float, v0: float, u1: float, v1: float) -> Polygon:
    return [(u0, v0), (u1, v0), (u1, v1), (u0, v1)]


def build_s1_foreground_polygons(
    profile: LodProfile,
    center: Point = (128.0, 128.0),
    apply_optical_shift: bool = True,
) -> List[ColoredPolygon]:
    """Build the 6 sheared polygons of S1 in 256x256 canonical coordinates."""
    h = profile.glyph_h
    w = profile.width_ratio * h
    ss = profile.stroke_scale

    v_top = -0.5 * h
    v_bot = 0.5 * h

    # Left parallel tri-color stripe (u in [0, stripe_w], v in [-h/2, +h/2])
    seg_h = (h - 2.0 * profile.seg_gap) / 3.0
    s0_v0 = v_top
    s0_v1 = s0_v0 + seg_h
    s1_v0 = s0_v1 + profile.seg_gap
    s1_v1 = s1_v0 + seg_h
    s2_v0 = s1_v1 + profile.seg_gap
    s2_v1 = v_bot

    raw_shapes: List[Tuple[str, str, Polygon]] = [
        ("stripe_top", HEX_STRIPE_TOP, _rect_poly(0.0, s0_v0, profile.stripe_w, s0_v1)),
        ("stripe_mid", HEX_STRIPE_MID, _rect_poly(0.0, s1_v0, profile.stripe_w, s1_v1)),
        ("stripe_bot", HEX_STRIPE_BOT, _rect_poly(0.0, s2_v0, profile.stripe_w, s2_v1)),
    ]

    # Industrial stencil "R"
    u0 = profile.stripe_w + profile.stripe_gap
    stem_w = (21.5 / 79.0) * w * ss
    bowl_h = profile.bowl_h_ratio * h
    top_t = profile.top_bar_ratio * h * ss
    bot_t = profile.bot_bar_ratio * h * ss
    c_tr = profile.chamfer_tr_ratio * h
    c_br = profile.chamfer_br_ratio * h

    # 1. Left stem
    raw_shapes.append(("r_stem", HEX_BONE, _rect_poly(u0, v_top, u0 + stem_w, v_bot)))

    # 2. Chamfered hollow upper bowl (12-vertex C-loop matching RWRE-logo.svg topology)
    u_bowl_l = u0 + stem_w + profile.gap_h
    u_bowl_r = u0 + (76.0 / 79.0) * w
    right_wall = (20.5 / 79.0) * w * ss
    u_inner_r = u_bowl_r - right_wall

    v_bowl_bot = v_top + bowl_h
    v_in_top = v_top + top_t
    v_in_bot = v_bowl_bot - bot_t
    inner_h = max(4.0, v_in_bot - v_in_top)
    c_in = min(0.052 * h, inner_h * 0.28)

    bowl_poly: Polygon = [
        (u_bowl_l, v_top),
        (u_bowl_r - c_tr, v_top),
        (u_bowl_r, v_top + c_tr),
        (u_bowl_r, v_bowl_bot - c_br),
        (u_bowl_r - c_br, v_bowl_bot),
        (u_bowl_l, v_bowl_bot),
        (u_bowl_l, v_in_bot),
        (u_inner_r - c_in, v_in_bot),
        (u_inner_r, v_in_bot - c_in),
        (u_inner_r, v_in_top + c_in),
        (u_inner_r - c_in, v_in_top),
        (u_bowl_l, v_in_top),
    ]
    raw_shapes.append(("r_bowl", HEX_BONE, bowl_poly))

    # 3. Detached diagonal leg
    v_leg_top = v_bowl_bot + profile.gap_v
    v_leg_bot = v_bot
    leg_w = (22.0 / 79.0) * w * ss
    u_leg_tl = u0 + (43.0 / 79.0) * w
    u_leg_tr = u_leg_tl + leg_w
    # Extend bottom foot slightly rightwards so even after right-leaning shear (-k * v),
    # the leg clearly thrusts down-right like a bold italicized industrial R.
    u_leg_bl = u0 + (62.5 / 79.0) * w
    u_leg_br = u_leg_bl + leg_w

    leg_poly: Polygon = [
        (u_leg_tl, v_leg_top),
        (u_leg_tr, v_leg_top),
        (u_leg_br, v_leg_bot),
        (u_leg_bl, v_leg_bot),
    ]
    raw_shapes.append(("r_leg", HEX_BONE, leg_poly))

    # Apply unified horizontal shear: x = u - k * v, y = v
    k = profile.shear_k
    sheared: List[Tuple[str, str, Polygon]] = []
    min_x = float("inf")
    max_x = float("-inf")
    min_y = float("inf")
    max_y = float("-inf")
    for role, color_hex, poly in raw_shapes:
        sp = [(u - k * v, v) for (u, v) in poly]
        for px, py in sp:
            min_x = min(min_x, px)
            max_x = max(max_x, px)
            min_y = min(min_y, py)
            max_y = max(max_y, py)
        sheared.append((role, color_hex, sp))

    cx, cy = center
    shift_x = profile.optical_shift_x if apply_optical_shift else 0.0
    dx = cx + shift_x - 0.5 * (min_x + max_x)
    dy = cy - 0.5 * (min_y + max_y)

    result: List[ColoredPolygon] = []
    for role, color_hex, sp in sheared:
        pts = tuple((round(px + dx, 4), round(py + dy, 4)) for (px, py) in sp)
        result.append(ColoredPolygon(role=role, color_hex=color_hex, points=pts))
    return result


def compute_android_adaptive_scale(polygons: Sequence[ColoredPolygon]) -> float:
    """Compute Adaptive Icon scale factor (<= 0.70) guaranteeing every vertex lies strictly inside 66dp safe circle."""
    base_factor = ANDROID_VIEWPORT / 256.0
    max_r_dp = 0.0
    for poly in polygons:
        for px, py in poly.points:
            dx_dp = (px - 128.0) * base_factor
            dy_dp = (py - 128.0) * base_factor
            max_r_dp = max(max_r_dp, math.hypot(dx_dp, dy_dp))
    if max_r_dp <= 1e-6:
        return 0.70
    fit_scale = ANDROID_TARGET_SAFE_RADIUS / max_r_dp
    return min(0.70, round(fit_scale, 4))


def build_android_adaptive_polygons() -> Tuple[float, List[ColoredPolygon]]:
    """Map standard-LOD S1 foreground polygons into Android 108dp viewport inside the 66dp safe circle."""
    std_polys = build_s1_foreground_polygons(LOD_STANDARD, center=(128.0, 128.0), apply_optical_shift=True)
    scale = compute_android_adaptive_scale(std_polys)
    factor = (ANDROID_VIEWPORT / 256.0) * scale

    mapped: List[ColoredPolygon] = []
    for poly in std_polys:
        pts = tuple(
            (
                round(ANDROID_CENTER + (px - 128.0) * factor, 2),
                round(ANDROID_CENTER + (py - 128.0) * factor, 2),
            )
            for (px, py) in poly.points
        )
        mapped.append(ColoredPolygon(role=poly.role, color_hex=poly.color_hex, points=pts))
    return scale, mapped


def _polygon_to_path_data(points: Sequence[Point]) -> str:
    parts = [f"M{points[0][0]:.2f},{points[0][1]:.2f}"]
    for px, py in points[1:]:
        parts.append(f"L{px:.2f},{py:.2f}")
    parts.append("Z")
    return "".join(parts)


def _draw_console_badge(draw: ImageDraw.ImageDraw, scale: float, size_px: int) -> None:
    """Overlay the high-contrast amber terminal badge in the bottom-right corner without clipping bevel."""
    if size_px <= 16:
        # Micro 16x16 LOD: crisp solid amber corner block strictly inside bevel (bevel=11 -> inner edge 245)
        sep_box = [148.0 * scale, 154.0 * scale, 240.0 * scale, 240.0 * scale]
        draw.rounded_rectangle(sep_box, radius=14.0 * scale, fill=RGBA_BG)
        blk_box = [164.0 * scale, 170.0 * scale, 232.0 * scale, 232.0 * scale]
        draw.rounded_rectangle(blk_box, radius=8.0 * scale, fill=RGBA_STRIPE_MID)
        return

    # Standard / 24px+ terminal badge: positioned strictly inside the outer metal bevel (#323C46)
    x0, y0, x1, y1 = 142.0, 152.0, 240.0, 240.0
    moat = 7.0
    border_w = 5.0 if size_px <= 32 else (3.5 if size_px <= 64 else 2.5)
    radius = 13.0

    draw.rounded_rectangle(
        [(x0 - moat) * scale, (y0 - moat) * scale, (x1 + moat) * scale, (y1 + moat) * scale],
        radius=(radius + moat) * scale,
        fill=RGBA_BG,
    )
    draw.rounded_rectangle(
        [x0 * scale, y0 * scale, x1 * scale, y1 * scale],
        radius=radius * scale,
        fill=RGBA_STRIPE_MID,
    )
    draw.rounded_rectangle(
        [
            (x0 + border_w) * scale,
            (y0 + border_w) * scale,
            (x1 - border_w) * scale,
            (y1 - border_w) * scale,
        ],
        radius=max(2.0, radius - border_w) * scale,
        fill=RGBA_CONSOLE_BG,
    )

    # Geometric ">_" glyph centered inside the badge with generous breathing margin even at 24px
    stroke = 9.5 if size_px <= 32 else 8.5
    cx_l = 160.0
    cx_r = 185.0
    cy_mid = 196.0
    cy_half = 17.5

    dx = cx_r - cx_l
    dy = cy_half
    hyp = math.hypot(dx, dy)
    h_shift = stroke * (hyp / dy)
    chevron_poly: Polygon = [
        (cx_l, cy_mid - cy_half),
        (cx_l + h_shift * 0.80, cy_mid - cy_half),
        (cx_r + h_shift * 0.16, cy_mid),
        (cx_l + h_shift * 0.80, cy_mid + cy_half),
        (cx_l, cy_mid + cy_half),
        (cx_r - h_shift * 0.62, cy_mid),
    ]
    draw.polygon([(px * scale, py * scale) for (px, py) in chevron_poly], fill=RGBA_STRIPE_MID)

    # Underscore "_" bar with clear right padding inside amber border
    u_x0 = 193.0
    u_x1 = 221.0
    u_y1 = cy_mid + cy_half
    u_y0 = u_y1 - stroke * 0.95
    draw.rectangle(
        [u_x0 * scale, u_y0 * scale, u_x1 * scale, u_y1 * scale],
        fill=RGBA_STRIPE_MID,
    )


def render_desktop_icon(size_px: int, console: bool = False) -> Image.Image:
    """Render a square rounded desktop icon with #323C46 bevel at exact size_px."""
    profile = select_lod(size_px)
    oversample = 16 if size_px <= 32 else 8
    hi = size_px * oversample
    scale = hi / 256.0

    img = Image.new("RGBA", (hi, hi), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    # Outer metal bevel (#323C46) + inner steel chassis (#161A1E)
    bevel = profile.bevel_w
    rad_out = profile.corner_radius
    rad_in = max(4.0, rad_out - bevel)
    draw.rounded_rectangle(
        [0.0, 0.0, float(hi - 1), float(hi - 1)],
        radius=rad_out * scale,
        fill=RGBA_BEVEL,
    )
    draw.rounded_rectangle(
        [bevel * scale, bevel * scale, (256.0 - bevel) * scale, (256.0 - bevel) * scale],
        radius=rad_in * scale,
        fill=RGBA_BG,
    )

    # S1 foreground polygons.
    # For the Console variant, slightly scale & nudge the emblem top-left so the R diagonal leg
    # stays boldly legible and the bottom-right terminal badge never leaves a sliver artifact.
    polygons = build_s1_foreground_polygons(profile, center=(128.0, 128.0), apply_optical_shift=True)
    if console:
        fg_scale = 0.85 if size_px <= 16 else 0.84
        shift_x, shift_y = (-13.0, -13.0) if size_px <= 16 else (-15.0, -14.0)
        for poly in polygons:
            pts = [
                (
                    (128.0 + shift_x + (px - 128.0) * fg_scale) * scale,
                    (128.0 + shift_y + (py - 128.0) * fg_scale) * scale,
                )
                for (px, py) in poly.points
            ]
            draw.polygon(pts, fill=hex_to_rgba(poly.color_hex))
        _draw_console_badge(draw, scale=scale, size_px=size_px)
    else:
        for poly in polygons:
            pts = [(px * scale, py * scale) for (px, py) in poly.points]
            draw.polygon(pts, fill=hex_to_rgba(poly.color_hex))

    # Exact area-averaging (BOX) over 8x/16x oversampling eliminates Lanczos ringing halos.
    return img.resize((size_px, size_px), resample=Image.Resampling.BOX)


def render_android_round_icon(size_px: int) -> Image.Image:
    """Render a circular legacy Android launcher icon (mipmap-*/ic_launcher_round.png)."""
    oversample = 8 if size_px <= 96 else 4
    hi = size_px * oversample
    scale = hi / 256.0

    img = Image.new("RGBA", (hi, hi), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    bevel = 5.0
    draw.ellipse([0.0, 0.0, float(hi - 1), float(hi - 1)], fill=RGBA_BEVEL)
    draw.ellipse(
        [bevel * scale, bevel * scale, (256.0 - bevel) * scale, (256.0 - bevel) * scale],
        fill=RGBA_BG,
    )

    # Scale standard polygons comfortably inside the circle with clear breathing room
    std_polys = build_s1_foreground_polygons(LOD_STANDARD, center=(128.0, 128.0), apply_optical_shift=True)
    circle_scale = 0.84
    for poly in std_polys:
        pts = [
            ((128.0 + (px - 128.0) * circle_scale) * scale, (128.0 + (py - 128.0) * circle_scale) * scale)
            for (px, py) in poly.points
        ]
        draw.polygon(pts, fill=hex_to_rgba(poly.color_hex))

    return img.resize((size_px, size_px), resample=Image.Resampling.BOX)


def encode_png_deterministic(img: Image.Image) -> bytes:
    buf = io.BytesIO()
    img.convert("RGBA").save(buf, format="PNG", optimize=False, compress_level=9)
    return buf.getvalue()


def _encode_ico_dib_frame(img: Image.Image) -> bytes:
    """Encode an RGBA image as a 32-bit BGRA DIB (BITMAPINFOHEADER + pixels + AND mask) for Windows ICO."""
    rgba = img.convert("RGBA")
    w, h = rgba.size
    raw = rgba.tobytes("raw", "BGRA")
    row_bytes = w * 4
    # DIB stores scanlines bottom-to-top
    flipped = b"".join(raw[y * row_bytes : (y + 1) * row_bytes] for y in range(h - 1, -1, -1))
    # 1-bit AND mask padded to 32-bit boundary per row (bottom-up; 1 = fully transparent pixel)
    and_row_bytes = ((w + 31) // 32) * 4
    and_rows: List[bytes] = []
    for y in range(h - 1, -1, -1):
        row_arr = bytearray(and_row_bytes)
        base = y * row_bytes
        for x in range(w):
            if raw[base + x * 4 + 3] == 0:
                row_arr[x >> 3] |= 0x80 >> (x & 7)
        and_rows.append(bytes(row_arr))
    and_mask = b"".join(and_rows)
    # BITMAPINFOHEADER: height is doubled (XOR + AND)
    header = struct.pack(
        "<IIIHHIIIIII",
        40,  # biSize
        w,  # biWidth
        h * 2,  # biHeight (XOR + AND)
        1,  # biPlanes
        32,  # biBitCount
        0,  # biCompression (BI_RGB)
        len(flipped) + len(and_mask),  # biSizeImage
        0,
        0,
        0,
        0,
    )
    return header + flipped + and_mask


def encode_ico_deterministic(frames: Sequence[Tuple[int, Image.Image]]) -> bytes:
    """Pack explicit multi-resolution frames into a deterministic Windows .ico container.

    Uses 32-bit BGRA DIB for <= 128px frames and PNG for 256px frame for maximal Windows Shell /
    JDK jpackage / Pillow compatibility while preserving per-size optical LOD exactly.
    """
    count = len(frames)
    header = struct.pack("<HHH", 0, 1, count)
    payloads: List[Tuple[int, bytes]] = []
    for size_px, img in frames:
        if size_px >= 256:
            data = encode_png_deterministic(img)
        else:
            data = _encode_ico_dib_frame(img)
        payloads.append((size_px, data))

    entries: List[bytes] = []
    offset = 6 + 16 * count
    for size_px, data in payloads:
        dim = 0 if size_px >= 256 else size_px
        entries.append(
            struct.pack(
                "<BBBBHHII",
                dim,  # bWidth (0 means 256)
                dim,  # bHeight (0 means 256)
                0,  # bColorCount
                0,  # bReserved
                1,  # wPlanes
                32,  # wBitCount
                len(data),  # dwBytesInRes
                offset,  # dwImageOffset
            )
        )
        offset += len(data)
    return header + b"".join(entries) + b"".join(data for _, data in payloads)


def render_app_icon_svg() -> bytes:
    """Render deterministic standalone SVG (viewBox 0 0 256 256) for README & Showcase favicon."""
    profile = LOD_STANDARD
    polygons = build_s1_foreground_polygons(profile, center=(128.0, 128.0), apply_optical_shift=True)
    bevel = profile.bevel_w
    rad_out = profile.corner_radius
    rad_in = max(4.0, rad_out - bevel)
    inner_size = 256.0 - 2.0 * bevel

    lines = [
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256" width="256" height="256">',
        f'  <rect x="0" y="0" width="256" height="256" rx="{rad_out:.1f}" fill="{HEX_BEVEL}"/>',
        (
            f'  <rect x="{bevel:.1f}" y="{bevel:.1f}" width="{inner_size:.1f}" '
            f'height="{inner_size:.1f}" rx="{rad_in:.1f}" fill="{HEX_BG}"/>'
        ),
    ]
    for poly in polygons:
        pts_attr = " ".join(f"{px:.2f},{py:.2f}" for (px, py) in poly.points)
        lines.append(f'  <polygon points="{pts_attr}" fill="{poly.color_hex}"/>')
    lines.append("</svg>\n")
    return "\n".join(lines).encode("utf-8")


def render_android_background_xml() -> bytes:
    content = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    android:width="108dp"\n'
        '    android:height="108dp"\n'
        '    android:viewportWidth="108"\n'
        '    android:viewportHeight="108">\n'
        f'    <path\n'
        f'        android:fillColor="{HEX_BG}"\n'
        f'        android:pathData="M0,0H108V108H0Z" />\n'
        '</vector>\n'
    )
    return content.encode("utf-8")


def render_android_foreground_xml(monochrome: bool = False) -> bytes:
    _, polygons = build_android_adaptive_polygons()
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
        '    android:width="108dp"',
        '    android:height="108dp"',
        '    android:viewportWidth="108"',
        '    android:viewportHeight="108">',
    ]
    for poly in polygons:
        fill_color = HEX_WHITE if monochrome else poly.color_hex
        path_data = _polygon_to_path_data(poly.points)
        lines.extend(
            [
                "    <path",
                f'        android:fillColor="{fill_color}"',
                f'        android:pathData="{path_data}" />',
            ]
        )
    lines.append("</vector>\n")
    return "\n".join(lines).encode("utf-8")


def render_android_adaptive_launcher_xml() -> bytes:
    content = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@drawable/ic_launcher_background" />\n'
        '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
        '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
        '</adaptive-icon>\n'
    )
    return content.encode("utf-8")


def generate_all_artifacts() -> Dict[str, bytes]:
    """Generate the complete whitelist of 26 public icon artifacts in memory."""
    artifacts: Dict[str, bytes] = {}

    # 1. Client & facade layer (2 files)
    svg_bytes = render_app_icon_svg()
    png_by_size: Dict[int, Image.Image] = {}
    console_by_size: Dict[int, Image.Image] = {}
    for size_px in PC_PNG_SIZES:
        png_by_size[size_px] = render_desktop_icon(size_px, console=False)
        console_by_size[size_px] = render_desktop_icon(size_px, console=True)

    artifacts["Engine/client/src/main/resources/icons/app-icon.svg"] = svg_bytes
    artifacts["Engine/client/src/main/resources/icons/app-icon-128.png"] = encode_png_deterministic(
        png_by_size[128]
    )

    # 2. Windows desktop & packaging layer (9 files)
    for size_px in PC_PNG_SIZES:
        artifacts[f"Engine/pc/src/main/resources/icons/app-icon-{size_px}.png"] = encode_png_deterministic(
            png_by_size[size_px]
        )
    artifacts["Engine/pc/src/main/resources/icons/app-icon.ico"] = encode_ico_deterministic(
        [(s, png_by_size[s]) for s in ICO_SIZES]
    )
    artifacts["Engine/pc/src/main/resources/icons/app-console.ico"] = encode_ico_deterministic(
        [(s, console_by_size[s]) for s in ICO_SIZES]
    )

    # 3. Android launcher layer (15 files: 3 vector drawables + 2 anydpi-v26 adaptive XMLs + 10 legacy PNGs)
    artifacts["Engine/android/src/main/res/drawable/ic_launcher_background.xml"] = (
        render_android_background_xml()
    )
    artifacts["Engine/android/src/main/res/drawable/ic_launcher_foreground.xml"] = (
        render_android_foreground_xml(monochrome=False)
    )
    artifacts["Engine/android/src/main/res/drawable/ic_launcher_monochrome.xml"] = (
        render_android_foreground_xml(monochrome=True)
    )
    adaptive_xml = render_android_adaptive_launcher_xml()
    artifacts["Engine/android/src/main/res/mipmap-anydpi-v26/ic_launcher.xml"] = adaptive_xml
    artifacts["Engine/android/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml"] = adaptive_xml

    for folder, size_px in ANDROID_MIPMAP_SIZES:
        sq = render_desktop_icon(size_px, console=False)
        rd = render_android_round_icon(size_px)
        artifacts[f"Engine/android/src/main/res/{folder}/ic_launcher.png"] = encode_png_deterministic(sq)
        artifacts[f"Engine/android/src/main/res/{folder}/ic_launcher_round.png"] = encode_png_deterministic(rd)

    return artifacts


def parse_ico_entries(ico_bytes: bytes) -> List[Tuple[int, int, bytes]]:
    """Parse raw ICO container into (width, height, payload_bytes) tuples."""
    if len(ico_bytes) < 6:
        raise ValueError("ICO payload too short")
    reserved, img_type, count = struct.unpack_from("<HHH", ico_bytes, 0)
    if reserved != 0 or img_type != 1:
        raise ValueError(f"Invalid ICO header: reserved={reserved}, type={img_type}")
    if len(ico_bytes) < 6 + count * 16:
        raise ValueError("ICO directory truncated")
    entries: List[Tuple[int, int, bytes]] = []
    for idx in range(count):
        off = 6 + idx * 16
        b_w, b_h, _cc, _res, _planes, _bpp, size_res, img_off = struct.unpack_from("<BBBBHHII", ico_bytes, off)
        if img_off + size_res > len(ico_bytes):
            raise ValueError(f"ICO entry {idx} exceeds container bounds")
        w = 256 if b_w == 0 else b_w
        h = 256 if b_h == 0 else b_h
        entries.append((w, h, ico_bytes[img_off : img_off + size_res]))
    return entries


def decode_ico_frames(ico_bytes: bytes) -> Dict[int, Image.Image]:
    """Decode every frame in an ICO container into an RGBA PIL Image keyed by pixel width."""
    frames: Dict[int, Image.Image] = {}
    for w, h, payload in parse_ico_entries(ico_bytes):
        if payload.startswith(b"\x89PNG\r\n\x1a\n"):
            with Image.open(io.BytesIO(payload)) as im:
                frames[w] = im.convert("RGBA")
        else:
            # 32-bit BGRA DIB
            bi_size = struct.unpack_from("<I", payload, 0)[0]
            px_data = payload[bi_size : bi_size + w * h * 4]
            row_bytes = w * 4
            top_down = b"".join(px_data[y * row_bytes : (y + 1) * row_bytes] for y in range(h - 1, -1, -1))
            frames[w] = Image.frombytes("RGBA", (w, h), top_down, "raw", "BGRA")
    return frames


def _parse_vector_paths(xml_bytes: bytes) -> List[Tuple[str, Polygon]]:
    """Parse M/L/Z paths from our generated Android VectorDrawable XML."""
    ns = {"android": "http://schemas.android.com/apk/res/android"}
    root = ET.fromstring(xml_bytes)
    paths: List[Tuple[str, Polygon]] = []
    coord_re = re.compile(r"([ML])\s*([-0-9.]+)\s*,\s*([-0-9.]+)")
    for elem in root.findall("path"):
        color = elem.attrib.get(f"{{{ns['android']}}}fillColor", "#FFFFFF")
        d = elem.attrib.get(f"{{{ns['android']}}}pathData", "")
        pts: Polygon = []
        for _cmd, sx, sy in coord_re.findall(d):
            pts.append((float(sx), float(sy)))
        if pts:
            paths.append((color, pts))
    return paths


def _render_adaptive_from_xml(
    fg_xml: bytes,
    size_px: int,
    bg_rgba: Tuple[int, int, int, int],
    tint_rgba: Tuple[int, int, int, int] | None = None,
    mask_kind: str = "full",
    draw_guides: bool = False,
) -> Image.Image:
    """Render an Android Adaptive Icon preview directly from the emitted VectorDrawable XML."""
    oversample = 4
    hi = size_px * oversample
    # Adaptive visible viewport is the center 72dp of 108dp when masked; full shows all 108dp
    if mask_kind == "full":
        vp_origin = 0.0
        vp_span = ANDROID_VIEWPORT
    else:
        vp_origin = (ANDROID_VIEWPORT - 72.0) * 0.5  # 18dp
        vp_span = 72.0

    canvas = Image.new("RGBA", (hi, hi), bg_rgba)
    draw = ImageDraw.Draw(canvas)

    scale = hi / vp_span
    for color_hex, pts in _parse_vector_paths(fg_xml):
        mapped = [((px - vp_origin) * scale, (py - vp_origin) * scale) for (px, py) in pts]
        fill = tint_rgba if tint_rgba is not None else hex_to_rgba(color_hex)
        draw.polygon(mapped, fill=fill)

    if draw_guides and mask_kind == "full":
        # Draw 72dp visible box & 66dp safe circle guides
        s = hi / ANDROID_VIEWPORT
        draw.rectangle([18 * s, 18 * s, 90 * s, 90 * s], outline=(90, 180, 255, 190), width=max(2, oversample))
        draw.ellipse([21 * s, 21 * s, 87 * s, 87 * s], outline=(230, 170, 45, 220), width=max(2, oversample))

    if mask_kind != "full":
        mask = Image.new("L", (hi, hi), 0)
        md = ImageDraw.Draw(mask)
        if mask_kind == "circle":
            md.ellipse([0, 0, hi - 1, hi - 1], fill=255)
        elif mask_kind == "squircle":
            # Superellipse |x|^4 + |y|^4 <= r^4
            pts: Polygon = []
            half = hi * 0.5
            r = half - 1.0
            steps = 128
            for i in range(steps):
                ang = 2.0 * math.pi * i / steps
                ca = math.cos(ang)
                sa = math.sin(ang)
                sx = math.copysign(abs(ca) ** 0.5, ca)
                sy = math.copysign(abs(sa) ** 0.5, sa)
                pts.append((half + r * sx, half + r * sy))
            md.polygon(pts, fill=255)
        elif mask_kind == "rounded_square":
            md.rounded_rectangle([0, 0, hi - 1, hi - 1], radius=hi * 0.22, fill=255)
        elif mask_kind == "teardrop":
            # Smooth Android teardrop mask: 3 circular quadrants + tangent bottom-right rounded corner
            md.ellipse([0, 0, hi - 1, hi - 1], fill=255)
            half = hi * 0.5
            br_rad = hi * 0.14
            # Tangent polygon fills from exact equator (hi-1, half) and south pole (half, hi-1)
            md.polygon(
                [
                    (half, half),
                    (hi - 1, half),
                    (hi - 1, hi - 1 - br_rad),
                    (hi - 1 - br_rad, hi - 1),
                    (half, hi - 1),
                ],
                fill=255,
            )
            md.ellipse(
                [hi - 1 - 2.0 * br_rad, hi - 1 - 2.0 * br_rad, hi - 1, hi - 1],
                fill=255,
            )
        out = Image.new("RGBA", (hi, hi), (0, 0, 0, 0))
        out.paste(canvas, (0, 0), mask)
        canvas = out

    return canvas.resize((size_px, size_px), resample=Image.Resampling.LANCZOS)


def render_preview_contact_sheet(artifacts: Dict[str, bytes]) -> Image.Image:
    """Create a comprehensive visual review contact sheet PNG from the generated artifacts."""
    sheet_w, sheet_h = 1480, 1120
    sheet = Image.new("RGBA", (sheet_w, sheet_h), (24, 28, 33, 255))
    draw = ImageDraw.Draw(sheet)
    font = ImageFont.load_default()

    # Header
    draw.rectangle([0, 0, sheet_w, 54], fill=(16, 20, 24, 255))
    draw.text(
        (24, 18),
        "RustedWarfare-Reforge Official App Icon (S1) Visual Inspection Sheet  |  14.3 deg Stencil R + NASA-Punk Tri-Color Stripe",
        fill=(242, 237, 224, 255),
        font=font,
    )

    main_frames = decode_ico_frames(artifacts["Engine/pc/src/main/resources/icons/app-icon.ico"])
    console_frames = decode_ico_frames(artifacts["Engine/pc/src/main/resources/icons/app-console.ico"])

    # Section 1: Main App Icon (dark Win11 taskbar #1C1C1E & light strip)
    draw.text((24, 72), "1. MAIN APP ICON (app-icon.ico 7 frames + 16px/24px/32px pixel zoom)", fill=(230, 170, 45, 255), font=font)
    # Dark taskbar strip
    draw.rectangle([24, 96, 1456, 404], fill=(28, 28, 30, 255), outline=(56, 64, 74, 255), width=1)
    # Light strip on right half bottom for bevel contrast check (clear below zoom labels)
    draw.rectangle([948, 266, 1446, 392], fill=(236, 238, 242, 255), outline=(180, 186, 194, 255), width=1)

    x = 42
    for sz in (256, 128, 64, 48, 32, 24, 16):
        fr = main_frames[sz]
        y = 114 + (256 - sz) // 2
        sheet.alpha_composite(fr, (x, y))
        draw.text((x, 382), f"{sz}px", fill=(200, 206, 214, 255), font=font)
        x += sz + 26

    # Zoomed pixel-grid views of 16px, 24px, 32px
    zoom_specs = [
        (16, 8, 960, 108, "16px x8 (Micro LOD)"),
        (24, 5, 1120, 112, "24px x5 (Micro LOD)"),
        (32, 4, 1272, 108, "32px x4 (Std LOD)"),
    ]
    for sz, mul, zx, zy, label in zoom_specs:
        zoomed = main_frames[sz].resize((sz * mul, sz * mul), resample=Image.Resampling.NEAREST)
        sheet.alpha_composite(zoomed, (zx, zy))
        draw.rectangle([zx - 1, zy - 1, zx + sz * mul, zy + sz * mul], outline=(90, 102, 116, 255), width=1)
        draw.text((zx, 244), label, fill=(210, 216, 224, 255), font=font)

    # Light background check for 64 / 32 / 24 / 16
    lx = 968
    for sz in (64, 32, 24, 16):
        ly = 286 + (64 - sz) // 2
        sheet.alpha_composite(main_frames[sz], (lx, ly))
        draw.text((lx, 366), f"{sz}px light", fill=(36, 42, 50, 255), font=font)
        lx += sz + 44

    # Section 2: Console Icon (app-console.ico 7 frames + zoom)
    draw.text((24, 420), "2. CONSOLE APP ICON (app-console.ico 7 frames + >_ amber badge / 16px corner block)", fill=(230, 170, 45, 255), font=font)
    draw.rectangle([24, 444, 1456, 734], fill=(28, 28, 30, 255), outline=(56, 64, 74, 255), width=1)
    x = 42
    for sz in (256, 128, 64, 48, 32, 24, 16):
        fr = console_frames[sz]
        y = 460 + (256 - sz) // 2
        sheet.alpha_composite(fr, (x, y))
        draw.text((x, 718), f"{sz}px", fill=(200, 206, 214, 255), font=font)
        x += sz + 26

    for sz, mul, zx, zy, label in [
        (16, 8, 960, 472, "Console 16px x8"),
        (24, 5, 1120, 476, "Console 24px x5"),
        (32, 4, 1272, 472, "Console 32px x4"),
    ]:
        zoomed = console_frames[sz].resize((sz * mul, sz * mul), resample=Image.Resampling.NEAREST)
        sheet.alpha_composite(zoomed, (zx, zy))
        draw.rectangle([zx - 1, zy - 1, zx + sz * mul, zy + sz * mul], outline=(230, 170, 45, 200), width=1)
        draw.text((zx, 608), label, fill=(230, 170, 45, 255), font=font)

    # Section 3: Android Adaptive & Monochrome (rendered directly from emitted VectorDrawable XMLs)
    draw.text(
        (24, 752),
        "3. ANDROID ADAPTIVE 108dp SAFE ZONE & MONOCHROME THEME MASKS (rendered directly from XML VectorDrawables)",
        fill=(230, 170, 45, 255),
        font=font,
    )
    draw.rectangle([24, 776, 1456, 1098], fill=(34, 39, 46, 255), outline=(56, 64, 74, 255), width=1)

    fg_xml = artifacts["Engine/android/src/main/res/drawable/ic_launcher_foreground.xml"]
    mono_xml = artifacts["Engine/android/src/main/res/drawable/ic_launcher_monochrome.xml"]

    android_cards = [
        ("108dp + 72dp/66dp Guides", _render_adaptive_from_xml(fg_xml, 180, RGBA_BG, None, "full", draw_guides=True)),
        ("Circle Mask (72dp)", _render_adaptive_from_xml(fg_xml, 180, RGBA_BG, None, "circle")),
        ("Squircle Mask (72dp)", _render_adaptive_from_xml(fg_xml, 180, RGBA_BG, None, "squircle")),
        ("Rounded Sq Mask", _render_adaptive_from_xml(fg_xml, 180, RGBA_BG, None, "rounded_square")),
        ("Teardrop Mask", _render_adaptive_from_xml(fg_xml, 180, RGBA_BG, None, "teardrop")),
        (
            "Mono Material You (Dark)",
            _render_adaptive_from_xml(mono_xml, 180, (44, 52, 62, 255), (218, 232, 248, 255), "circle"),
        ),
        (
            "Mono Material You (Light)",
            _render_adaptive_from_xml(mono_xml, 180, (226, 234, 242, 255), (30, 48, 66, 255), "circle"),
        ),
    ]

    ax = 44
    for title, card_img in android_cards:
        sheet.alpha_composite(card_img, (ax, 804))
        draw.text((ax, 996), title, fill=(224, 228, 234, 255), font=font)
        ax += 200

    # Legacy round mipmap-xxxhdpi preview note
    draw.text(
        (44, 1036),
        "Guides: Cyan box = 72dp visible aperture, Amber circle = 66dp absolute safe circle (all vertices strictly inside).",
        fill=(180, 192, 206, 255),
        font=font,
    )
    return sheet


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def write_artifacts(repo_root: Path, artifacts: Dict[str, bytes]) -> List[str]:
    written: List[str] = []
    for rel_path, content in sorted(artifacts.items()):
        target = repo_root / rel_path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(content)
        written.append(rel_path)
    return written


def check_artifacts(repo_root: Path, artifacts: Dict[str, bytes]) -> List[str]:
    mismatches: List[str] = []
    for rel_path, expected in sorted(artifacts.items()):
        target = repo_root / rel_path
        if not target.is_file():
            mismatches.append(f"MISSING: {rel_path}")
            continue
        actual = target.read_bytes()
        if actual != expected:
            mismatches.append(
                f"DRIFT: {rel_path} (disk={sha256_hex(actual)[:12]}, expected={sha256_hex(expected)[:12]})"
            )
    return mismatches


def default_repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Compile deterministic RustedWarfare-Reforge S1 official app icons.")
    parser.add_argument(
        "--root",
        type=Path,
        default=default_repo_root(),
        help="Repository root directory (defaults to repo containing this script).",
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="Verify disk artifacts match in-memory deterministic output byte-for-byte without writing.",
    )
    parser.add_argument(
        "--preview-sheet",
        type=Path,
        default=None,
        help="Optional output PNG path for the visual inspection contact sheet.",
    )
    args = parser.parse_args(argv)

    repo_root = args.root.resolve()
    artifacts = generate_all_artifacts()

    if args.preview_sheet is not None:
        sheet = render_preview_contact_sheet(artifacts)
        args.preview_sheet.parent.mkdir(parents=True, exist_ok=True)
        args.preview_sheet.write_bytes(encode_png_deterministic(sheet))
        print(f"Preview contact sheet written: {args.preview_sheet}")

    if args.check:
        mismatches = check_artifacts(repo_root, artifacts)
        if mismatches:
            print(f"Icon drift detected ({len(mismatches)} file(s)):", file=sys.stderr)
            for item in mismatches:
                print(f"  - {item}", file=sys.stderr)
            return 1
        print(f"OK: all {len(artifacts)} official app icon artifacts match deterministic output byte-for-byte.")
        return 0

    written = write_artifacts(repo_root, artifacts)
    print(f"Generated {len(written)} official app icon artifacts under {repo_root}.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
