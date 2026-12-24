#!/usr/bin/env python3
"""Unit tests for Decompile/tools/package_portable_windows.py (`ENG-P025-007`)."""

from __future__ import annotations

import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import package_portable_windows as pkg  # noqa: E402


class PackagePortableWindowsTest(unittest.TestCase):
    def test_format_jpackage_app_version(self) -> None:
        self.assertEqual(pkg.format_jpackage_app_version("v0.8.18"), "0.8.18")
        self.assertEqual(pkg.format_jpackage_app_version("1.0.0-rc1"), "1.0.0")
        self.assertEqual(pkg.format_jpackage_app_version("dev"), "1.0.0")
        self.assertEqual(pkg.format_jpackage_app_version("v0.0.0"), "1.0.0")

    def test_default_output_parent_prefers_desktop_and_falls_back(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fake_repo = root / "repo"
            fake_repo.mkdir()
            if os.name == "nt":
                fake_profile = root / "user"
                fake_desktop = fake_profile / "Desktop"
                fake_desktop.mkdir(parents=True)
                self.assertEqual(
                    pkg.default_output_parent(fake_repo, userprofile=str(fake_profile)),
                    fake_desktop.resolve(),
                )
            else:
                self.assertEqual(
                    pkg.default_output_parent(fake_repo),
                    (fake_repo / "Engine" / "pc" / "build" / "portable").resolve(),
                )

    def test_find_main_jar(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            lib = Path(tmp)
            (lib / "core.jar").write_bytes(b"")
            (lib / "client.jar").write_bytes(b"")
            (lib / "pc.jar").write_bytes(b"")
            self.assertEqual(pkg.find_main_jar(lib), "pc.jar")

            (lib / "pc.jar").unlink()
            (lib / "pc-0.8.18.jar").write_bytes(b"")
            self.assertEqual(pkg.find_main_jar(lib), "pc-0.8.18.jar")

    def test_build_jpackage_command_contains_native_exe_and_portable_options(self) -> None:
        cmd = pkg.build_jpackage_command(
            jpackage_bin=Path("C:/jdk/bin/jpackage.exe"),
            dest_dir=Path("C:/stage/dest"),
            input_dir=Path("C:/stage/input"),
            runtime_dir=Path("C:/stage/runtime"),
            main_jar="pc.jar",
            app_version="0.8.18",
            console_props_path=Path("C:/stage/console-launcher.properties"),
            icon_path=Path("C:/stage/app-icon.ico"),
        )
        self.assertIn("--type", cmd)
        self.assertEqual(cmd[cmd.index("--type") + 1], "app-image")
        self.assertEqual(cmd[cmd.index("--name") + 1], "RustedWarfare-Reforge")
        self.assertEqual(cmd[cmd.index("--main-jar") + 1], "pc.jar")
        self.assertEqual(cmd[cmd.index("--main-class") + 1], pkg.MAIN_CLASS)
        self.assertIn("-Dreforge.portable=true", cmd)
        self.assertIn("--enable-native-access=ALL-UNNAMED", cmd)
        self.assertIn("--add-launcher", cmd)
        self.assertTrue(
            cmd[cmd.index("--add-launcher") + 1].startswith("RustedWarfare-Reforge-Console=")
        )
        self.assertIn("--icon", cmd)
        self.assertEqual(cmd[cmd.index("--icon") + 1], str(Path("C:/stage/app-icon.ico")))

    def test_console_launcher_properties_uses_forward_slash_icon_path_and_repo_icons_resolve(self) -> None:
        repo_root = Path(__file__).resolve().parents[2]
        main_ico, console_ico = pkg.resolve_app_icons(repo_root)
        self.assertTrue(main_ico.is_file())
        self.assertTrue(console_ico.is_file())
        self.assertNotEqual(main_ico.read_bytes(), console_ico.read_bytes())

        props = pkg.format_console_launcher_properties(console_ico)
        self.assertIn("win-console=true\n", props)
        self.assertIn("icon=", props)
        self.assertNotIn("\\", props, "Java .properties must not contain unescaped Windows backslashes")
        self.assertIn("app-console.ico", props)

    def test_pe_icon_resource_parser_extracts_all_seven_frames_and_rejects_identical_icons(self) -> None:
        import struct

        def build_minimal_pe_with_ico(ico_path: Path) -> bytes:
            raw_ico = ico_path.read_bytes()
            _res, _tp, count = struct.unpack_from("<HHH", raw_ico, 0)
            payloads = []
            for i in range(count):
                _w, _h, _cc, _r, _p, _b, sz, off = struct.unpack_from("<BBBBHHII", raw_ico, 6 + i * 16)
                payloads.append(raw_ico[off : off + sz])

            # Minimal PE32+ image with one .rsrc section at RVA=0x1000, raw_ptr=0x200
            rsrc_rva = 0x1000
            raw_ptr = 0x200
            rsrc = bytearray()

            # Root dir: 2 ID entries (type 3 = RT_ICON, type 14 = RT_GROUP_ICON)
            # Layout:
            # 0: root dir (16 + 2*8 = 32)
            # 32: type-3 dir (16 + count*8)
            # type3_end: type-14 dir (16 + 1*8 = 24)
            # lang dirs: (count + 1) * (16 + 8)
            # data entries: (count + 1) * 16
            # raw payloads
            root_size = 16 + 2 * 8
            type3_off = root_size
            type3_size = 16 + count * 8
            type14_off = type3_off + type3_size
            type14_size = 16 + 1 * 8
            lang_base = type14_off + type14_size
            leaf_base = lang_base + (count + 1) * 24
            data_base = leaf_base + (count + 1) * 16

            rsrc.extend(struct.pack("<IIHHHH", 0, 0, 0, 0, 0, 2))
            rsrc.extend(struct.pack("<II", 3, 0x80000000 | type3_off))
            rsrc.extend(struct.pack("<II", 14, 0x80000000 | type14_off))

            # Type 3 dir (IDs 1..count)
            rsrc.extend(struct.pack("<IIHHHH", 0, 0, 0, 0, 0, count))
            for i in range(count):
                rsrc.extend(struct.pack("<II", i + 1, 0x80000000 | (lang_base + i * 24)))

            # Type 14 dir (ID 1)
            rsrc.extend(struct.pack("<IIHHHH", 0, 0, 0, 0, 0, 1))
            rsrc.extend(struct.pack("<II", 1, 0x80000000 | (lang_base + count * 24)))

            # Lang dirs (count icons + 1 group icon)
            for i in range(count + 1):
                rsrc.extend(struct.pack("<IIHHHH", 0, 0, 0, 0, 0, 1))
                rsrc.extend(struct.pack("<II", 0x0409, leaf_base + i * 16))

            # Leaf entries & payload bytes
            blob = bytearray()
            for p in payloads:
                rsrc.extend(struct.pack("<IIII", rsrc_rva + data_base + len(blob), len(p), 0, 0))
                blob.extend(p)
            grp_dummy = b"\x00\x00\x01\x00"
            rsrc.extend(struct.pack("<IIII", rsrc_rva + data_base + len(blob), len(grp_dummy), 0, 0))
            blob.extend(grp_dummy)
            rsrc.extend(blob)

            dos = bytearray(0x80)
            dos[0:2] = b"MZ"
            struct.pack_into("<I", dos, 0x3C, 0x80)
            pe_sig = b"PE\x00\x00"
            opt_size = 240
            coff = struct.pack("<HHIIIHH", 0x8664, 1, 0, 0, 0, opt_size, 0x0022)
            opt = bytearray(opt_size)
            struct.pack_into("<H", opt, 0, 0x20B)  # PE32+
            struct.pack_into("<II", opt, 112 + 2 * 8, rsrc_rva, len(rsrc))
            sec = struct.pack(
                "<8sIIIIIIHHI",
                b".rsrc\x00\x00\x00",
                len(rsrc),
                rsrc_rva,
                len(rsrc),
                raw_ptr,
                0,
                0,
                0,
                0,
                0x40000040,
            )
            header = bytes(dos) + pe_sig + coff + bytes(opt) + sec
            self.assertLessEqual(len(header), raw_ptr)
            return header + b"\x00" * (raw_ptr - len(header)) + bytes(rsrc)

        repo_root = Path(__file__).resolve().parents[2]
        main_ico, console_ico = pkg.resolve_app_icons(repo_root)
        with tempfile.TemporaryDirectory() as tmp:
            bundle = Path(tmp) / "bundle"
            (bundle / "app").mkdir(parents=True)
            (bundle / "runtime").mkdir(parents=True)
            (bundle / pkg.MAIN_EXE_NAME).write_bytes(build_minimal_pe_with_ico(main_ico))
            (bundle / pkg.CONSOLE_EXE_NAME).write_bytes(build_minimal_pe_with_ico(console_ico))
            pkg.write_portable_metadata_and_readme(bundle, "v0.8.52", include_original=False)

            info = pkg.validate_bundle_structure(
                bundle, include_original=False, check_pe_icons=True, repo=repo_root
            )
            self.assertIsNotNone(info)
            assert info is not None
            self.assertEqual(info["mainExe"]["sizes"], list(pkg.EXPECTED_ICO_SIZES))
            self.assertEqual(info["consoleExe"]["sizes"], list(pkg.EXPECTED_ICO_SIZES))
            self.assertTrue(info["distinct"])

            # Replacing console exe with main icon must fail validation
            (bundle / pkg.CONSOLE_EXE_NAME).write_bytes(build_minimal_pe_with_ico(main_ico))
            with self.assertRaises(RuntimeError):
                pkg.validate_bundle_structure(
                    bundle, include_original=False, check_pe_icons=True, repo=repo_root
                )

    def test_validate_bundle_structure_rejects_bat_launchers_and_accepts_native_exes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            bundle = Path(tmp) / "RustedWarfare-Reforge-v0.8.18-win64-public"
            (bundle / "app").mkdir(parents=True)
            (bundle / "runtime").mkdir(parents=True)
            (bundle / pkg.MAIN_EXE_NAME).write_bytes(b"MZ")
            (bundle / pkg.CONSOLE_EXE_NAME).write_bytes(b"MZ")
            pkg.write_portable_metadata_and_readme(bundle, "v0.8.18", include_original=False)
            pkg.validate_bundle_structure(bundle, include_original=False)

            readme = (bundle / "启动说明.txt").read_text(encoding="utf-8")
            self.assertIn(pkg.MAIN_EXE_NAME, readme)
            self.assertIn(pkg.CONSOLE_EXE_NAME, readme)
            self.assertNotIn("启动游戏.bat", readme)

            # Any .bat inside bundle MUST fail validation
            (bundle / "legacy.bat").write_text("@echo off\n", encoding="utf-8")
            with self.assertRaises(RuntimeError):
                pkg.validate_bundle_structure(bundle, include_original=False)

    def test_one_click_bat_omits_default_zip_flag(self) -> None:
        bat = Path(__file__).resolve().parent / "一键打包绿色版.bat"
        text = bat.read_text(encoding="utf-8")
        self.assertIn("package_portable_windows.py", text)
        self.assertIn("--smoke-test", text)
        self.assertNotIn(" --zip ", text)

    def test_clear_readonly_tree_and_remove_tree_force(self) -> None:
        import os
        import stat
        import shutil

        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "jpackage-out"
            nested = src / "app"
            nested.mkdir(parents=True)
            exe = src / pkg.MAIN_EXE_NAME
            cfg = nested / "app.cfg"
            exe.write_bytes(b"MZ")
            cfg.write_text("k=v\n", encoding="utf-8")
            os.chmod(exe, stat.S_IREAD)
            os.chmod(cfg, stat.S_IREAD)

            pkg._clear_readonly_tree(src)
            self.assertTrue(bool(exe.stat().st_mode & stat.S_IWRITE))
            self.assertTrue(bool(cfg.stat().st_mode & stat.S_IWRITE))

            # Simulate cross-drive move fallback (copytree + plain rmtree) succeeding after _clear_readonly_tree
            dst = Path(tmp) / "target-dir"
            shutil.copytree(src, dst)
            shutil.rmtree(src)
            self.assertFalse(src.exists())

            # Re-lock files read-only and verify _remove_tree_force removes target cleanly
            os.chmod(dst / pkg.MAIN_EXE_NAME, stat.S_IREAD)
            os.chmod(dst / "app" / "app.cfg", stat.S_IREAD)
            pkg._remove_tree_force(dst)
            self.assertFalse(dst.exists())

    def test_portable_slot_requires_an_intact_quick_save_and_isolated_location(self) -> None:
        import hashlib
        import json
        import struct
        import zlib

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            saves = root / "userdata" / "RustedWarfare-Reforge" / "saves"
            saves.mkdir(parents=True)
            file = saves / "slot-1.sav"
            header = json.dumps({"slotId": "slot-1", "stepIndex": 37}).encode()

            def signed_save(version: int) -> bytes:
                data = b"RWRESAVE" + struct.pack(">II", version, len(header)) + header
                data += struct.pack(">I", 20) + bytes(20)
                data += struct.pack(">I", zlib.crc32(data))
                return data + hashlib.sha256(data).digest()

            file.write_bytes(signed_save(2))
            with self.assertRaisesRegex(RuntimeError, "Invalid quick save header"):
                pkg.portable_save_step(file)
            signed = signed_save(3)
            file.write_bytes(signed)
            self.assertEqual(37, pkg.portable_save_step(file))
            pkg.check_save_locations(root)
            (root / "other.sav.bak").write_bytes(signed)
            with self.assertRaises(RuntimeError):
                pkg.check_save_locations(root)
            for bad in (signed[:-1], signed[:24], b"", signed[:-1] + bytes([signed[-1] ^ 1])):
                file.write_bytes(bad)
                with self.assertRaises(RuntimeError):
                    pkg.portable_save_step(file)

    def test_advance_main_menu_dismisses_touch_onboarding_and_retries_skirmish_with_throttle(self) -> None:
        now = [0.0]
        sent_actions: list[dict[str, object]] = []
        phase = ["onboarding"]
        skirmish_clicks = [0]

        def fake_clock() -> float:
            return now[0]

        def fake_sleep(dt: float) -> None:
            now[0] += dt

        def fake_send(payload: dict[str, object]) -> dict[str, object]:
            sent_actions.append(dict(payload))
            if payload["action"] == "click":
                if int(payload["x"]) == 410:
                    phase[0] = "main_menu"
                elif int(payload["x"]) == 640:
                    skirmish_clicks[0] += 1
                    # First click simulated as swallowed by stage relayout; second click enters lobby
                    if skirmish_clicks[0] >= 2:
                        phase[0] = "lobby"
                return {"ok": True}
            if phase[0] == "onboarding":
                return {
                    "generation": 1,
                    "visualBusy": False,
                    "canStart": False,
                    "uiButtons": {
                        "touch-onboarding-modern": {"x": 410, "y": 520},
                        "touch-onboarding-classic": {"x": 860, "y": 520},
                    },
                }
            if phase[0] == "main_menu":
                return {
                    "generation": 2,
                    "visualBusy": False,
                    "canStart": False,
                    "uiButtons": {"skirmish-setup": {"x": 640, "y": 360}},
                }
            return {
                "generation": 3,
                "visualBusy": False,
                "canStart": True,
                "uiButtons": {"start-match": {"x": 1520, "y": 940}},
            }

        gen, start_btn = pkg.advance_main_menu_to_skirmish_lobby(
            fake_send,
            timeout_sec=10.0,
            retry_interval_sec=1.0,
            poll_interval_sec=0.25,
            clock_fn=fake_clock,
            sleep_fn=fake_sleep,
        )
        self.assertEqual(gen, 3)
        self.assertEqual(start_btn, {"x": 1520, "y": 940})
        clicks = [a for a in sent_actions if a["action"] == "click"]
        # 1 click on touch-onboarding-modern + 2 throttled clicks on skirmish-setup (>= 1.0s apart)
        self.assertEqual([(c["x"], c["y"]) for c in clicks], [(410, 520), (640, 360), (640, 360)])

        # Timeout diagnostic reports lastButtons cleanly
        now_timeout = [0.0]

        def stuck_send(_payload: dict[str, object]) -> dict[str, object]:
            return {"generation": 1, "visualBusy": True, "canStart": False, "uiButtons": {"skirmish-setup": {"x": 1, "y": 2}}}

        with self.assertRaisesRegex(TimeoutError, "skirmish-setup"):
            pkg.advance_main_menu_to_skirmish_lobby(
                stuck_send,
                timeout_sec=1.0,
                clock_fn=lambda: now_timeout[0],
                sleep_fn=lambda dt: now_timeout.__setitem__(0, now_timeout[0] + dt),
            )


if __name__ == "__main__":
    unittest.main()
