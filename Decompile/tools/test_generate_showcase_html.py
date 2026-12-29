#!/usr/bin/env python3
"""Unit tests for Decompile/tools/generate_showcase_html.py (TEST-P015-004)."""

from __future__ import annotations

import json
import os
import re
import struct
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
REPO_ROOT = TOOLS_DIR.parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import generate_showcase_html as gsh  # noqa: E402


def _make_minimal_png(width: int = 32, height: int = 24) -> bytes:
    """Creates a minimal valid PNG header + IHDR chunk sufficient for IHDR parsing."""
    ihdr_data = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + struct.pack(">I", len(ihdr_data)) + b"IHDR" + ihdr_data + b"\x00\x00\x00\x00"


class GenerateShowcaseHtmlTest(unittest.TestCase):
    def test_library_file_and_explicit_overrides(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, {"ProgramFiles": tmp, "HOME": tmp, "USERPROFILE": tmp}, clear=True):
            root = Path(tmp)
            vdf = root / "Steam/steamapps/libraryfolders.vdf"
            vdf.parent.mkdir(parents=True)
            library = root / "another library"
            vdf.write_text('"path" ' + json.dumps(str(library), ensure_ascii=False), encoding="utf-8")
            game = library / "steamapps/common/Rusted Warfare"
            for path in (game, root / "one", root / "two"):
                (path / "assets").mkdir(parents=True)
                (path / "res").mkdir()
                (path / "game-lib.jar").touch()
            self.assertEqual(game, gsh.detect_original_assets_dir())
            os.environ["RWRE_SEA_ORIGINAL"] = str(root / "one")
            self.assertEqual(root / "one", gsh.detect_original_assets_dir())
            os.environ["RWRE_STEAM_ORIGINAL"] = str(root / "two")
            self.assertEqual(root / "two", gsh.detect_original_assets_dir())
            self.assertEqual(game, gsh.detect_original_assets_dir(game))
            self.assertIsNone(gsh.detect_original_assets_dir(game, public_only=True))

    def test_public_mode_generates_complete_offline_board_without_original_leak(self) -> None:
        with tempfile.TemporaryDirectory(prefix="reforge-showcase-public-") as tmp:
            out_dir = Path(tmp) / "showcase"
            receipt = gsh.generate_showcase(
                repo=REPO_ROOT,
                output_dir=out_dir,
                original_assets=None,
                public_only=True,
            )
            self.assertEqual(receipt["status"], "ok")
            self.assertFalse(receipt["hasOriginalAssets"])
            self.assertEqual(receipt["missingAssets"], [])
            self.assertGreaterEqual(receipt["unitCount"], 112)
            self.assertEqual(receipt["soundCount"], 36)
            self.assertGreaterEqual(receipt["capsuleUnitCount"], 12)

            index_html = (out_dir / "index.html").read_text(encoding="utf-8")
            self.assertIn("<!DOCTYPE html>", index_html)
            self.assertIn('id="showcase-data"', index_html)
            self.assertIn("Tab 1", index_html)
            self.assertIn("Tab 2", index_html)
            self.assertIn("Tab 3", index_html)
            self.assertIn("Tab 4", index_html)
            # Zero Steam / original-asset host path leak in public output
            self.assertNotIn("SteamLibrary", index_html)
            self.assertNotIn("assets/original/", index_html)
            self.assertFalse((out_dir / "assets" / "original").exists())
            # Anti-XSS & exact engine-parity offset guards (B2/B3)
            self.assertNotIn(".innerHTML = `", index_html)
            self.assertIn("function safeMediaSrc(", index_html)
            self.assertIn("const bodyOffY = -u.imageOffsetY * u.imageScale * zoom;", index_html)
            self.assertIn("sc.soundIds", index_html)

            # Validate embedded JSON payload parses cleanly
            m = re.search(
                r'<script id="showcase-data" type="application/json">(.*?)</script>',
                index_html,
                re.S,
            )
            self.assertIsNotNone(m, "Embedded showcase-data JSON block must be present and well-formed")
            embedded = json.loads(m.group(1).replace("<\\/", "</"))
            self.assertEqual(embedded["meta"]["unitCount"], receipt["unitCount"])
            self.assertEqual(embedded["meta"]["soundCount"], 36)
            self.assertTrue(embedded["meta"]["publicOnly"])
            self.assertFalse(embedded["meta"]["hasOriginalAssets"])

            # Verify JSON sidecar files exist and match
            units = json.loads((out_dir / "data" / "units.json").read_text(encoding="utf-8"))
            sounds = json.loads((out_dir / "data" / "sounds.json").read_text(encoding="utf-8"))
            mv_slot = json.loads((out_dir / "data" / "movement-showcase.json").read_text(encoding="utf-8"))
            ui_slot = json.loads((out_dir / "data" / "ui-showcase.json").read_text(encoding="utf-8"))

            self.assertEqual(len(units), receipt["unitCount"])
            self.assertEqual(len(sounds), 36)
            self.assertEqual(sum(1 for s in sounds if s["group"] == "world"), 21)
            self.assertEqual(sum(1 for s in sounds if s["group"] == "ui"), 15)
            self.assertEqual(len(ui_slot["linkedUiSounds"]), 15)
            self.assertEqual(mv_slot["schemaVersion"], 1)

            # Spot-check ENG-TEST015-002 calibrated units and arrow-suppression rules
            by_id = {u["id"]: u for u in units}
            self.assertIn("experiementalCarrier", by_id)
            carrier = by_id["experiementalCarrier"]
            self.assertEqual(carrier["collisionShape"], "capsule")
            self.assertAlmostEqual(carrier["collisionLength"], 140.0)
            self.assertAlmostEqual(carrier["collisionWidth"], 44.0)
            self.assertAlmostEqual(carrier["imageOffsetY"], -8.0)
            self.assertTrue(carrier["showHeadingArrow"])

            self.assertEqual(receipt["capsuleUnitCount"], 23)
            self.assertEqual(carrier["hardCoreShape"], "capsule")
            self.assertAlmostEqual(carrier["hardCoreScale"], 0.68)

            self.assertEqual(by_id["heavyArtillery"]["collisionShape"], "capsule")
            self.assertAlmostEqual(by_id["heavyArtillery"]["collisionLength"], 44.0)
            self.assertAlmostEqual(by_id["heavyArtillery"]["collisionWidth"], 32.0)
            self.assertEqual(by_id["heavyArtillery"]["hardCoreShape"], "circle")
            self.assertAlmostEqual(by_id["heavyArtillery"]["hardCoreScale"], 0.72)
            self.assertTrue(by_id["heavyArtillery"]["canTurnInPlace"])

            for eg_id in ("experimentalGunship", "experimentalGunshipLanded"):
                self.assertEqual(by_id[eg_id]["collisionShape"], "capsule")
                self.assertAlmostEqual(by_id[eg_id]["collisionLength"], 92.0)
                self.assertAlmostEqual(by_id[eg_id]["collisionWidth"], 58.0)

            # Building tile footprint geometry matches ConstructionPlacement 20px grid
            cc_fp = by_id["commandCenter"]["buildingFootprint"]
            self.assertIsNotNone(cc_fp)
            self.assertEqual((cc_fp["cols"], cc_fp["rows"]), (3, 3))
            self.assertAlmostEqual(cc_fp["minX"], -30.0)
            self.assertAlmostEqual(cc_fp["width"], 60.0)
            tur_fp = by_id["c_turret_t1"]["buildingFootprint"]
            self.assertEqual((tur_fp["cols"], tur_fp["rows"]), (2, 2))
            self.assertAlmostEqual(tur_fp["minX"], -20.0)
            self.assertAlmostEqual(tur_fp["width"], 40.0)
            sea_fp = by_id["seaFactory"]["buildingFootprint"]
            self.assertEqual((sea_fp["cols"], sea_fp["rows"]), (3, 4))
            self.assertAlmostEqual(sea_fp["minY"], -30.0)
            self.assertAlmostEqual(sea_fp["height"], 80.0)

            self.assertEqual(by_id["nautilusSubmarine"]["collisionShape"], "capsule")
            self.assertAlmostEqual(by_id["nautilusSubmarine"]["collisionLength"], 86.0)
            self.assertAlmostEqual(by_id["nautilusSubmarine"]["collisionWidth"], 34.0)
            self.assertTrue(by_id["nautilusSubmarine"]["canDive"])

            self.assertEqual(by_id["mechBunker"]["collisionShape"], "circle")
            self.assertAlmostEqual(by_id["mechBunker"]["radius"], 21.0)
            # All mobile units (including mechs) show heading arrows; only static buildings / MovementType.NONE suppress them
            self.assertTrue(by_id["mechBunker"]["showHeadingArrow"])
            self.assertTrue(by_id["mechGun"]["showHeadingArrow"])
            self.assertTrue(by_id["mechMinigun"]["showHeadingArrow"])
            self.assertTrue(by_id["mechEngineer"]["showHeadingArrow"])
            self.assertTrue(by_id["scout"]["showHeadingArrow"])
            self.assertFalse(by_id["commandCenter"]["showHeadingArrow"])
            self.assertFalse(by_id["seaFactory"]["showHeadingArrow"])
            self.assertFalse(by_id["mechBunkerDeployed"]["showHeadingArrow"])

            # Every unit must have a valid copied built-in body sprite
            for u in units:
                body = u["layers"]["builtin"]["body"]
                self.assertIsNotNone(body, f"Missing builtin body sprite for {u['id']}")
                self.assertTrue((out_dir / body["src"]).is_file(), f"Missing copied file for {u['id']}: {body['src']}")

            # Every sound has a valid copied built-in WAV and null original track in public mode
            for s in sounds:
                self.assertIsNotNone(s["builtinFile"], f"Missing builtin WAV for {s['eventId']}")
                self.assertTrue((out_dir / s["builtinFile"]).is_file())
                self.assertIsNone(s["originalFile"])
                self.assertIsNone(s["originalSourceRel"])

    def test_preserves_populated_tab3_and_tab4_slot_json_files(self) -> None:
        with tempfile.TemporaryDirectory(prefix="reforge-showcase-slots-") as tmp:
            out_dir = Path(tmp) / "showcase"
            data_dir = out_dir / "data"
            data_dir.mkdir(parents=True, exist_ok=True)
            custom_mv = {
                "schemaVersion": 1,
                "title": "自定义多向移动槽",
                "items": [{"id": "sample-1", "title": "火炮 8 向测试", "media": "assets/movement/artillery.png"}],
            }
            custom_ui = {
                "schemaVersion": 1,
                "title": "自定义界面槽",
                "screens": [{"id": "main-menu", "title": "主菜单", "image": "assets/ui/main.png", "soundIds": ["reforge:events/ui-click"]}],
            }
            (out_dir / "assets" / "ui").mkdir(parents=True, exist_ok=True)
            (out_dir / "assets" / "ui" / "main.png").write_bytes(_make_minimal_png(64, 48))
            (data_dir / "movement-showcase.json").write_text(json.dumps(custom_mv, ensure_ascii=False), encoding="utf-8")
            (data_dir / "ui-showcase.json").write_text(json.dumps(custom_ui, ensure_ascii=False), encoding="utf-8")

            receipt = gsh.generate_showcase(repo=REPO_ROOT, output_dir=out_dir, public_only=True)
            self.assertEqual(receipt["status"], "ok")
            self.assertEqual(receipt["missingAssets"], [])

            reloaded_mv = json.loads((data_dir / "movement-showcase.json").read_text(encoding="utf-8"))
            reloaded_ui = json.loads((data_dir / "ui-showcase.json").read_text(encoding="utf-8"))
            self.assertEqual(len(reloaded_mv["items"]), 1)
            self.assertEqual(reloaded_mv["items"][0]["id"], "sample-1")
            self.assertEqual(len(reloaded_ui["screens"]), 1)
            self.assertEqual(reloaded_ui["screens"][0]["id"], "main-menu")
            self.assertEqual(len(reloaded_ui["linkedUiSounds"]), 15)

            # Missing uiSlot.screens[*].image must be detected in missingAssets
            (out_dir / "assets" / "ui" / "main.png").unlink()
            broken_receipt = gsh.generate_showcase(repo=REPO_ROOT, output_dir=out_dir, public_only=True)
            self.assertEqual(broken_receipt["status"], "missing-assets")
            self.assertIn("assets/ui/main.png", broken_receipt["missingAssets"])

    def test_dual_track_with_synthetic_original_assets_directory(self) -> None:
        with tempfile.TemporaryDirectory(prefix="reforge-showcase-dual-") as tmp:
            root = Path(tmp)
            fake_orig = root / "fake-rw"
            (fake_orig / "assets" / "drawable").mkdir(parents=True, exist_ok=True)
            (fake_orig / "res" / "raw").mkdir(parents=True, exist_ok=True)
            (fake_orig / "game-lib.jar").write_bytes(b"PK\x05\x06" + b"\x00" * 18)

            # Populate one image source + one sound source from real profile definitions
            sources, _, _ = gsh._load_merged_original_image_profile(REPO_ROOT)
            first_img_rel = next(iter(sources.values()))["path"]
            img_target = fake_orig / first_img_rel
            img_target.parent.mkdir(parents=True, exist_ok=True)
            img_target.write_bytes(_make_minimal_png(64, 48))

            res_prof = json.loads(
                (REPO_ROOT / "Engine" / "pc" / "src" / "main" / "resources" / "visuals" / "pc-original-resources-profile.json")
                .read_text(encoding="utf-8")
            )
            first_snd_rel = res_prof["events"][0]["sourcePath"]
            snd_target = fake_orig / first_snd_rel
            snd_target.parent.mkdir(parents=True, exist_ok=True)
            snd_target.write_bytes(b"OggS\x00\x02")

            out_dir = root / "out"
            with mock.patch.dict(os.environ, {}, clear=False):
                receipt = gsh.generate_showcase(
                    repo=REPO_ROOT,
                    output_dir=out_dir,
                    original_assets=fake_orig,
                    public_only=False,
                )
            self.assertEqual(receipt["status"], "ok")
            self.assertTrue(receipt["hasOriginalAssets"])
            self.assertEqual(receipt["missingAssets"], [])
            self.assertTrue((out_dir / "assets" / "original" / first_img_rel).is_file())
            self.assertTrue((out_dir / "assets" / "original" / first_snd_rel).is_file())

            # Re-running in --public mode over the same directory must purge stale assets/original/
            pub_receipt = gsh.generate_showcase(repo=REPO_ROOT, output_dir=out_dir, public_only=True)
            self.assertEqual(pub_receipt["status"], "ok")
            self.assertFalse(pub_receipt["hasOriginalAssets"])
            self.assertFalse((out_dir / "assets" / "original").exists())

    def test_read_png_dimensions_handles_valid_and_invalid_bytes(self) -> None:
        with tempfile.TemporaryDirectory(prefix="reforge-png-dim-") as tmp:
            p_ok = Path(tmp) / "ok.png"
            p_ok.write_bytes(_make_minimal_png(128, 64))
            self.assertEqual(gsh.read_png_dimensions(p_ok), (128, 64))

            p_bad = Path(tmp) / "bad.png"
            p_bad.write_bytes(b"not-a-png")
            self.assertIsNone(gsh.read_png_dimensions(p_bad))

    def test_generated_html_inlines_public_svg_favicon_data_uri(self) -> None:
        import base64

        svg_path = REPO_ROOT / gsh.OFFICIAL_APP_ICON_SVG_REL
        self.assertTrue(svg_path.is_file(), f"Missing public SVG icon: {svg_path}")
        expected_svg = svg_path.read_bytes()

        with tempfile.TemporaryDirectory(prefix="reforge-showcase-favicon-") as tmp:
            out_dir = Path(tmp) / "showcase"
            receipt = gsh.generate_showcase(
                repo=REPO_ROOT,
                output_dir=out_dir,
                original_assets=None,
                public_only=True,
            )
            self.assertEqual(receipt["status"], "ok")
            html = (out_dir / "index.html").read_text(encoding="utf-8")
            m = re.search(
                r'<link rel="icon" type="image/svg\+xml" href="data:image/svg\+xml;base64,([A-Za-z0-9+/=]+)">',
                html,
            )
            self.assertIsNotNone(m, "Generated Showcase index.html must contain an inline SVG favicon Data URI")
            decoded = base64.b64decode(m.group(1))
            self.assertEqual(decoded, expected_svg)


if __name__ == "__main__":
    unittest.main()
