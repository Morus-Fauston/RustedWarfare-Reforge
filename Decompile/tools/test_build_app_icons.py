#!/usr/bin/env python3
"""Unit tests for Decompile/tools/build_app_icons.py (deterministic S1 official app icon compiler)."""

from __future__ import annotations

import hashlib
import io
import math
import re
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

from PIL import Image

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import build_app_icons as icons  # noqa: E402

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


class BuildAppIconsTest(unittest.TestCase):
    def test_twice_generation_is_byte_for_byte_deterministic(self) -> None:
        first = icons.generate_all_artifacts()
        second = icons.generate_all_artifacts()
        self.assertEqual(set(first.keys()), set(second.keys()))
        self.assertEqual(len(first), 26)
        for rel_path in sorted(first.keys()):
            h1 = hashlib.sha256(first[rel_path]).hexdigest()
            h2 = hashlib.sha256(second[rel_path]).hexdigest()
            self.assertEqual(h1, h2, f"Non-deterministic output for {rel_path}")

    def test_disk_artifacts_match_check_mode_zero_drift(self) -> None:
        repo_root = icons.default_repo_root()
        rc = icons.main(["--root", str(repo_root), "--check"])
        self.assertEqual(rc, 0)

    def test_check_mode_detects_missing_and_drifted_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_root = Path(tmp)
            self.assertEqual(icons.main(["--root", str(tmp_root)]), 0)
            self.assertEqual(icons.main(["--root", str(tmp_root), "--check"]), 0)

            target = tmp_root / "Engine/pc/src/main/resources/icons/app-icon-32.png"
            target.write_bytes(target.read_bytes() + b"\x00")
            self.assertEqual(icons.main(["--root", str(tmp_root), "--check"]), 1)

            target.unlink()
            self.assertEqual(icons.main(["--root", str(tmp_root), "--check"]), 1)

    def test_ico_contains_all_seven_resolutions_and_console_differs(self) -> None:
        artifacts = icons.generate_all_artifacts()
        main_ico = artifacts["Engine/pc/src/main/resources/icons/app-icon.ico"]
        console_ico = artifacts["Engine/pc/src/main/resources/icons/app-console.ico"]
        self.assertNotEqual(main_ico, console_ico)

        expected_sizes = [16, 24, 32, 48, 64, 128, 256]
        main_entries = icons.parse_ico_entries(main_ico)
        console_entries = icons.parse_ico_entries(console_ico)
        self.assertEqual([w for w, _h, _ in main_entries], expected_sizes)
        self.assertEqual([h for _w, h, _ in main_entries], expected_sizes)
        self.assertEqual([w for w, _h, _ in console_entries], expected_sizes)
        self.assertEqual([h for _w, h, _ in console_entries], expected_sizes)

        # Verify every frame decodes cleanly to valid RGBA pixels and Pillow reads both ICO containers
        for name, raw in (("app-icon.ico", main_ico), ("app-console.ico", console_ico)):
            with Image.open(io.BytesIO(raw)) as pil_ico:
                self.assertEqual(pil_ico.format, "ICO", name)
                pil_sizes = sorted(pil_ico.info.get("sizes", set()))
                self.assertEqual(pil_sizes, [(s, s) for s in expected_sizes], name)

        main_frames = icons.decode_ico_frames(main_ico)
        console_frames = icons.decode_ico_frames(console_ico)
        for sz in expected_sizes:
            m_im = main_frames[sz]
            c_im = console_frames[sz]
            self.assertEqual(m_im.mode, "RGBA")
            self.assertEqual(m_im.size, (sz, sz))
            self.assertEqual(c_im.size, (sz, sz))
            # Bottom-right quadrant must visibly differ due to console amber badge / 16px amber block
            m_br = m_im.crop((sz // 2, sz // 2, sz, sz)).tobytes()
            c_br = c_im.crop((sz // 2, sz // 2, sz, sz)).tobytes()
            self.assertNotEqual(m_br, c_br, f"Console badge missing in {sz}x{sz} frame")

            # Verify amber pixels (#E6AA2D) exist in console bottom-right corner
            br_crop = c_im.crop((sz // 2, sz // 2, sz, sz)).convert("RGBA")
            raw_rgba = br_crop.tobytes()
            amber_count = sum(
                1
                for i in range(0, len(raw_rgba), 4)
                if raw_rgba[i + 3] > 180 and raw_rgba[i] > 180 and raw_rgba[i + 1] > 120 and raw_rgba[i + 2] < 90
            )
            self.assertGreater(amber_count, 0, f"Console amber badge not visible in {sz}x{sz} frame")

    def test_all_png_dimensions_and_rgba_channels(self) -> None:
        artifacts = icons.generate_all_artifacts()
        expected_pngs = {
            "Engine/client/src/main/resources/icons/app-icon-128.png": (128, 128),
            **{f"Engine/pc/src/main/resources/icons/app-icon-{s}.png": (s, s) for s in icons.PC_PNG_SIZES},
            **{f"Engine/android/src/main/res/{folder}/ic_launcher.png": (s, s) for folder, s in icons.ANDROID_MIPMAP_SIZES},
            **{
                f"Engine/android/src/main/res/{folder}/ic_launcher_round.png": (s, s)
                for folder, s in icons.ANDROID_MIPMAP_SIZES
            },
        }
        for rel_path, expected_size in expected_pngs.items():
            self.assertIn(rel_path, artifacts)
            with Image.open(io.BytesIO(artifacts[rel_path])) as im:
                self.assertEqual(im.format, "PNG", rel_path)
                self.assertEqual(im.mode, "RGBA", rel_path)
                self.assertEqual(im.size, expected_size, rel_path)
                # Verify rounded corners are transparent/anti-aliased at (0, 0) and opaque chassis near center
                corner_alpha = im.getpixel((0, 0))[3]
                if expected_size[0] >= 32:
                    self.assertEqual(corner_alpha, 0, f"Corner should be fully transparent in {rel_path}")
                else:
                    self.assertLess(corner_alpha, 96, f"Corner should be anti-aliased transparent in {rel_path}")
                cx, cy = expected_size[0] // 2, expected_size[1] // 2
                self.assertEqual(im.getpixel((cx, cy))[3], 255, f"Center should be opaque in {rel_path}")

    def test_svg_and_android_vector_xml_validity_and_safe_zone(self) -> None:
        artifacts = icons.generate_all_artifacts()

        # Client SVG validity & palette presence
        svg_root = ET.fromstring(artifacts["Engine/client/src/main/resources/icons/app-icon.svg"])
        self.assertTrue(svg_root.tag.endswith("svg"))
        svg_text = artifacts["Engine/client/src/main/resources/icons/app-icon.svg"].decode("utf-8")
        for expected_hex in (
            icons.HEX_BG,
            icons.HEX_BEVEL,
            icons.HEX_BONE,
            icons.HEX_STRIPE_TOP,
            icons.HEX_STRIPE_MID,
            icons.HEX_STRIPE_BOT,
        ):
            self.assertIn(expected_hex, svg_text)

        # Android adaptive-icon XMLs
        for rel_path in (
            "Engine/android/src/main/res/mipmap-anydpi-v26/ic_launcher.xml",
            "Engine/android/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml",
        ):
            root = ET.fromstring(artifacts[rel_path])
            self.assertEqual(root.tag, "adaptive-icon")
            tags = {child.tag: child.attrib.get(f"{ANDROID_NS}drawable") for child in root}
            self.assertEqual(tags.get("background"), "@drawable/ic_launcher_background")
            self.assertEqual(tags.get("foreground"), "@drawable/ic_launcher_foreground")
            self.assertEqual(tags.get("monochrome"), "@drawable/ic_launcher_monochrome")

        # Background vector XML
        bg_root = ET.fromstring(artifacts["Engine/android/src/main/res/drawable/ic_launcher_background.xml"])
        self.assertEqual(bg_root.tag, "vector")
        self.assertEqual(bg_root.attrib.get(f"{ANDROID_NS}viewportWidth"), "108")
        self.assertEqual(bg_root.attrib.get(f"{ANDROID_NS}viewportHeight"), "108")

        # Foreground & Monochrome vector XMLs: every vertex strictly inside 66dp safe circle (radius 33dp around 54,54)
        coord_re = re.compile(r"[ML]\s*([-0-9.]+)\s*,\s*([-0-9.]+)")
        for rel_path, expect_mono in (
            ("Engine/android/src/main/res/drawable/ic_launcher_foreground.xml", False),
            ("Engine/android/src/main/res/drawable/ic_launcher_monochrome.xml", True),
        ):
            root = ET.fromstring(artifacts[rel_path])
            self.assertEqual(root.tag, "vector")
            paths = root.findall("path")
            self.assertEqual(len(paths), 6, f"Expected 6 S1 polygons in {rel_path}")
            colors = [p.attrib.get(f"{ANDROID_NS}fillColor") for p in paths]
            if expect_mono:
                self.assertTrue(all(c == "#FFFFFF" for c in colors), colors)
            else:
                self.assertIn(icons.HEX_STRIPE_TOP, colors)
                self.assertIn(icons.HEX_STRIPE_MID, colors)
                self.assertIn(icons.HEX_STRIPE_BOT, colors)
                self.assertEqual(colors.count(icons.HEX_BONE), 3)
            for p in paths:
                d = p.attrib.get(f"{ANDROID_NS}pathData", "")
                coords = [(float(x), float(y)) for x, y in coord_re.findall(d)]
                self.assertGreaterEqual(len(coords), 4)
                for vx, vy in coords:
                    dist = math.hypot(vx - 54.0, vy - 54.0)
                    self.assertLessEqual(
                        dist,
                        33.0,
                        f"Vertex ({vx}, {vy}) in {rel_path} exceeds 66dp safe circle (r={dist:.2f}dp)",
                    )

    def test_preview_contact_sheet_generation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sheet_path = Path(tmp) / "preview.png"
            rc = icons.main(["--root", str(icons.default_repo_root()), "--check", "--preview-sheet", str(sheet_path)])
            self.assertEqual(rc, 0)
            self.assertTrue(sheet_path.is_file())
            with Image.open(sheet_path) as im:
                self.assertEqual(im.format, "PNG")
                self.assertGreaterEqual(im.width, 1000)
                self.assertGreaterEqual(im.height, 800)


if __name__ == "__main__":
    unittest.main()
