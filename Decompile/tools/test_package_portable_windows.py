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


if __name__ == "__main__":
    unittest.main()
