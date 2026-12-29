#!/usr/bin/env python3
"""Unit tests for Decompile/tools/package_android_apk.py and 一键打包安卓版.bat."""

from __future__ import annotations

import io
import os
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import package_android_apk as pkg  # noqa: E402


def _add_fake_launcher_icons(zf: zipfile.ZipFile, *, skip: str | None = None) -> None:
    entries = [
        "res/mipmap-anydpi-v26/ic_launcher.xml",
        "res/mipmap-anydpi-v26/ic_launcher_round.xml",
        "res/drawable/ic_launcher_background.xml",
        "res/drawable/ic_launcher_foreground.xml",
        "res/drawable/ic_launcher_monochrome.xml",
    ]
    for density in pkg.EXPECTED_LAUNCHER_MIPMAP_DENSITIES:
        entries.append(f"res/mipmap-{density}-v4/ic_launcher.png")
        entries.append(f"res/mipmap-{density}-v4/ic_launcher_round.png")
    for name in entries:
        if name == skip:
            continue
        zf.writestr(name, b"<xml/>" if name.endswith(".xml") else b"\x89PNG\r\n\x1a\n")


def _make_fake_nested_original_zip(include_manifest: bool = True) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as nested:
        if include_manifest:
            nested.writestr("manifest.json", '{"schemaVersion": 1}\n')
        nested.writestr("units/tank.png", b"\x89PNG\r\n\x1a\n")
    return buf.getvalue()


class PackageAndroidApkTest(unittest.TestCase):
    def test_version_name_and_monotonic_version_code(self) -> None:
        self.assertEqual(pkg.format_android_version_name("v0.8.49"), "0.8.49")
        self.assertEqual(pkg.format_android_version_name("v0.8.47-touch"), "0.8.47-touch")
        self.assertEqual(pkg.format_android_version_name("1.2.3"), "1.2.3")
        self.assertEqual(pkg.format_android_version_name(""), "0.1.0")

        c49 = pkg.compute_android_version_code("v0.8.49")
        c50 = pkg.compute_android_version_code("v0.8.50")
        c100 = pkg.compute_android_version_code("v1.0.0")
        self.assertEqual(c49, 84900)
        self.assertEqual(c50, 85000)
        self.assertEqual(c100, 1_000_000)
        self.assertLess(c49, c50)
        self.assertLess(c50, c100)
        self.assertEqual(pkg.compute_android_version_code("dev"), 1)

    def test_version_code_rejects_decimal_slot_collisions(self) -> None:
        code = pkg.compute_android_version_code
        self.assertEqual((code("v0.9.88"), code("v0.10.0")), (98_800, 100_000))
        self.assertLess(code("v0.9.99"), code("v0.10.0"))
        self.assertLess(code("v0.99.99"), code("v1.0.0"))
        for version in ("v0.100.0", "v0.9.100", "v-1.0.0", "v1.-1.0", "v1.0.-1", "v2100.0.1"):
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, "versionCode"):
                code(version)

    def test_explicit_code_does_not_bypass_invalid_display_version(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            engine = root / "Engine"
            engine.mkdir()
            (engine / ("gradlew.bat" if os.name == "nt" else "gradlew")).touch()
            with (
                mock.patch.object(pkg, "detect_display_version", return_value="v0.9.100"),
                mock.patch.object(pkg, "resolve_android_sdk", side_effect=AssertionError("validation must precede SDK access")),
                self.assertRaisesRegex(ValueError, "versionCode"),
            ):
                pkg.main(["--repo", str(root), "--version-code", "100001", "--public"])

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
                    (fake_repo / "Engine" / "android" / "build" / "outputs" / "apk" / "packaged").resolve(),
                )

    def test_resolve_android_sdk_fail_fast_explicit_and_numeric_aapt2_sort(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fake_repo = root / "repo"
            (fake_repo / "Engine").mkdir(parents=True)
            sdk = root / "AndroidSdk"
            aapt2_name = "aapt2.exe" if os.name == "nt" else "aapt2"
            for ver in ("35.0.0", "36.0.0-rc1", "36.0.0"):
                bt = sdk / "build-tools" / ver
                bt.mkdir(parents=True)
                (bt / aapt2_name).write_bytes(b"")

            # Explicit invalid path must fail fast instead of falling back to env
            with self.assertRaises(RuntimeError):
                pkg.resolve_android_sdk(fake_repo, explicit=str(root / "does-not-exist"), env={"ANDROID_HOME": str(sdk)})

            resolved_env = pkg.resolve_android_sdk(fake_repo, env={"ANDROID_HOME": str(sdk)})
            self.assertEqual(resolved_env, sdk.resolve())
            # Stable 36.0.0 must win over 36.0.0-rc1 and 35.0.0
            self.assertEqual(pkg.find_aapt2(resolved_env), (sdk / "build-tools" / "36.0.0" / aapt2_name).resolve())

            escaped = str(sdk).replace("\\", "\\\\").replace(":", "\\:")
            (fake_repo / "Engine" / "local.properties").write_text(f"sdk.dir={escaped}\n", encoding="utf-8")
            resolved_props = pkg.resolve_android_sdk(fake_repo, env={})
            self.assertEqual(resolved_props, sdk.resolve())

    def test_build_gradle_command_public_vs_private(self) -> None:
        gradlew = Path("Engine/gradlew.bat")
        pub_cmd = pkg.build_gradle_command(
            gradlew,
            private_visuals_dir=None,
            version_code=84900,
            version_name="0.8.49",
        )
        self.assertIn(":android:assembleRelease", pub_cmd)
        self.assertEqual("release", pkg.parse_args([]).variant)
        self.assertEqual("profileable", pkg.parse_args(["--profileable"]).variant)
        self.assertEqual("debug", pkg.parse_args(["--debug"]).variant)
        with self.assertRaises(SystemExit):
            pkg.parse_args(["--profileable", "--debug"])
        with self.assertRaises(SystemExit):
            pkg.parse_args(["--abi", "other"])
        cmd = pkg.build_gradle_command(gradlew, private_visuals_dir=None, version_code=None, version_name=None,
                                       variant="profileable", abi="arm64-v8a")
        self.assertIn(":android:assembleProfileable", cmd)
        self.assertIn("-PandroidAbi=arm64-v8a", cmd)
        self.assertFalse(any(a.startswith("-PprivateOriginalVisualsDir=") for a in pub_cmd))
        self.assertIn("-PandroidVersionCode=84900", pub_cmd)
        self.assertIn("-PandroidVersionName=0.8.49", pub_cmd)

        stage = Path("C:/temp/orig-stage")
        priv_cmd = pkg.build_gradle_command(
            gradlew,
            private_visuals_dir=stage,
            version_code=84900,
            version_name="0.8.49",
        )
        self.assertIn(f"-PprivateOriginalVisualsDir={stage}", priv_cmd)

    def test_validate_apk_archive_enforces_public_purity_icons_and_nested_manifest(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pub_apk = root / "public.apk"
            with zipfile.ZipFile(pub_apk, "w") as zf:
                for i in range(pkg.EXPECTED_MIN_WAV_COUNT):
                    zf.writestr(f"sounds/s{i:02d}.wav", b"RIFF")
                _add_fake_launcher_icons(zf)
            pub_info = pkg.validate_apk_archive(pub_apk, expect_original=False)
            self.assertFalse(pub_info["has_bundled_original_visuals"])
            self.assertEqual(pub_info["wav_count"], pkg.EXPECTED_MIN_WAV_COUNT)
            self.assertEqual(pub_info["launcher_icon_entries"], 15)
            with self.assertRaises(RuntimeError):
                pkg.validate_apk_archive(pub_apk, expect_original=True)

            # Missing even a single monochrome/adaptive icon must fail validation
            missing_icon_apk = root / "missing-mono.apk"
            with zipfile.ZipFile(missing_icon_apk, "w") as zf:
                for i in range(pkg.EXPECTED_MIN_WAV_COUNT):
                    zf.writestr(f"sounds/s{i:02d}.wav", b"RIFF")
                _add_fake_launcher_icons(zf, skip="res/drawable/ic_launcher_monochrome.xml")
            with self.assertRaises(RuntimeError):
                pkg.validate_apk_archive(missing_icon_apk, expect_original=False)

            priv_apk = root / "private.apk"
            with zipfile.ZipFile(priv_apk, "w") as zf:
                for i in range(pkg.EXPECTED_MIN_WAV_COUNT):
                    zf.writestr(f"sounds/s{i:02d}.wav", b"RIFF")
                _add_fake_launcher_icons(zf)
                zf.writestr(pkg.BUNDLED_ORIGINAL_ZIP_ENTRY, _make_fake_nested_original_zip(include_manifest=True))
                zf.writestr(pkg.BUNDLED_ORIGINAL_SHA_ENTRY, b"deadbeef\n")
            priv_info = pkg.validate_apk_archive(priv_apk, expect_original=True)
            self.assertTrue(priv_info["has_bundled_original_visuals"])
            with self.assertRaises(RuntimeError):
                pkg.validate_apk_archive(priv_apk, expect_original=False)

            bad_nested = root / "private-no-manifest.apk"
            with zipfile.ZipFile(bad_nested, "w") as zf:
                for i in range(pkg.EXPECTED_MIN_WAV_COUNT):
                    zf.writestr(f"sounds/s{i:02d}.wav", b"RIFF")
                _add_fake_launcher_icons(zf)
                zf.writestr(pkg.BUNDLED_ORIGINAL_ZIP_ENTRY, _make_fake_nested_original_zip(include_manifest=False))
                zf.writestr(pkg.BUNDLED_ORIGINAL_SHA_ENTRY, b"deadbeef\n")
            with self.assertRaises(RuntimeError):
                pkg.validate_apk_archive(bad_nested, expect_original=True)

    def test_verify_apk_badging_rejects_legacy_sym_def_app_icon_and_requires_ic_launcher(self) -> None:
        good_out = (
            "package: name='com.rustedwarfare.reforge.android' versionCode='85300' versionName='0.8.53'\n"
            "application-icon-160:'res/mipmap-mdpi-v4/ic_launcher.png'\n"
            "application-icon-65534:'res/mipmap-anydpi-v26/ic_launcher.xml'\n"
        )
        with mock.patch.object(
            pkg.subprocess,
            "run",
            return_value=subprocess.CompletedProcess(["aapt2"], 0, stdout=good_out, stderr=""),
        ):
            line = pkg.verify_apk_badging(Path("aapt2"), Path("app.apk"), 85300, "0.8.53")
            self.assertIn("versionCode='85300'", line)

        bad_legacy_out = (
            "package: name='com.rustedwarfare.reforge.android' versionCode='85300' versionName='0.8.53'\n"
            "application-icon-160:'@android:drawable/sym_def_app_icon'\n"
        )
        with mock.patch.object(
            pkg.subprocess,
            "run",
            return_value=subprocess.CompletedProcess(["aapt2"], 0, stdout=bad_legacy_out, stderr=""),
        ):
            with self.assertRaises(RuntimeError):
                pkg.verify_apk_badging(Path("aapt2"), Path("app.apk"), 85300, "0.8.53")

    def test_verify_apk_enforces_s1_icons_and_zero_original_protected_hash_collisions(self) -> None:
        import importlib.util

        repo_root = Path(__file__).resolve().parents[2]
        verify_path = repo_root / "Engine" / "android" / "tools" / "verify_apk.py"
        spec = importlib.util.spec_from_file_location("verify_apk_mod", verify_path)
        assert spec is not None and spec.loader is not None
        verify_mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(verify_mod)

        protected = verify_mod.load_protected_original_hashes(repo_root)
        self.assertGreaterEqual(len(protected), 886)

        table = ""
        for name in ("ic_launcher_background", "ic_launcher_foreground", "ic_launcher_monochrome"):
            table += f"resource 0x100 drawable/{name}\n () (file) res/drawable/{name}.xml\n"
        for name in ("ic_launcher", "ic_launcher_round"):
            table += f"resource 0x101 mipmap/{name}\n (anydpi) (file) res/mipmap-anydpi-v26/{name}.xml\n"
            for density in pkg.EXPECTED_LAUNCHER_MIPMAP_DENSITIES:
                table += f" ({density}) (file) res/mipmap-{density}-v4/{name}.png\n"
        good_badging = (
            "package: name='com.rustedwarfare.reforge.android' versionCode='85300' versionName='0.8.53'\n"
            "launchable-activity: name='com.rustedwarfare.reforge.android.AndroidLauncher'\n"
            "application-icon-160:'res/mipmap-mdpi-v4/ic_launcher.png'\n"
            "application-icon-65534:'res/mipmap-anydpi-v26/ic_launcher.xml'\n"
        )

        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "test.apk"
            with zipfile.ZipFile(apk, "w") as zf:
                zf.writestr(
                    "classes.dex",
                    b"Lcom/rustedwarfare/reforge/android/AndroidLauncher;"
                    b"Lcom/rustedwarfare/reforge/client/BootstrapScreen;"
                    b"Lcom/rustedwarfare/reforge/core/sim/SimulationContext;",
                )
                zf.writestr("com/badlogic/gdx/utils/lsans-15.fnt", b"fnt")
                zf.writestr("com/badlogic/gdx/utils/lsans-15.png", b"png")
                zf.writestr("assets/licenses/Apache-2.0.txt", b"apache")
                zf.writestr("assets/licenses/THIRD-PARTY-NOTICES.txt", b"notices")
                for phase in ("P001-移动沙盒输入", "P002-知识沙盒输入"):
                    for asset in ("maps/p001-controlled.tmx", "assets/ground.png", "assets/rock.png", "assets/unit.png"):
                        zf.writestr(f"assets/p001/sandbox-inputs/{phase}/{asset}", b"owned")
                for abi in ("armeabi-v7a", "arm64-v8a", "x86", "x86_64"):
                    zf.writestr(f"lib/{abi}/libgdx.so", b"so")
                _add_fake_launcher_icons(zf)

            with mock.patch.object(verify_mod, "verify_delivery", return_value={"abis": pkg.ABIS}), mock.patch.object(
                verify_mod.subprocess,
                "run",
                return_value=subprocess.CompletedProcess(["aapt2"], 0, stdout=good_badging + table, stderr=""),
            ):
                res = verify_mod.verify(apk, Path("aapt2"), repo_root=repo_root)
                self.assertTrue(res["passed"], res)
                self.assertTrue(res["checks"]["official_launcher_icon_badging"])
                self.assertTrue(res["checks"]["official_adaptive_and_monochrome_icons"])
                self.assertTrue(res["checks"]["official_legacy_mipmap_icons"])
                self.assertTrue(res["checks"]["zero_original_protected_hash_collisions"])
                self.assertEqual(res["originalHashCollisions"], [])

                with zipfile.ZipFile(apk, "a") as zf:
                    zf.writestr("assets/manifest.json", ("TestLab" + "/legacy").encode("utf-16-le"))
                rejected = verify_mod.verify(apk, Path("aapt2"), repo_root=repo_root)
                self.assertFalse(rejected["checks"]["clean_package_paths"])
                self.assertFalse(rejected["passed"])

            # Inject a fake collision entry whose hash matches a protected original asset
            sample_hash = next(iter(protected))
            with mock.patch.object(verify_mod, "verify_delivery", return_value={"abis": pkg.ABIS}), mock.patch.object(
                verify_mod.subprocess,
                "run",
                return_value=subprocess.CompletedProcess(["aapt2"], 0, stdout=good_badging + table, stderr=""),
            ), mock.patch.object(
                verify_mod,
                "load_protected_original_hashes",
                return_value=protected | {pkg.sha256_bytes(b"owned")},
            ):
                bad_res = verify_mod.verify(apk, Path("aapt2"), repo_root=repo_root)
                self.assertFalse(bad_res["passed"])
                self.assertFalse(bad_res["checks"]["zero_original_protected_hash_collisions"])
                self.assertGreater(len(bad_res["originalHashCollisions"]), 0)
            self.assertTrue(len(sample_hash) == 64)

    def test_main_validates_before_copy_and_restores_clean_build_plus_stops_daemon_on_failure(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            engine = repo / "Engine"
            gradlew = engine / ("gradlew.bat" if os.name == "nt" else "gradlew")
            gradlew.parent.mkdir(parents=True)
            gradlew.write_text("", encoding="utf-8")
            built_apk = engine / "android" / "build" / "outputs" / "apk" / "debug" / "android-debug.apk"
            built_apk.parent.mkdir(parents=True)
            sdk = root / "sdk"
            bt = sdk / "build-tools" / "36.0.0"
            bt.mkdir(parents=True)
            aapt2_name = "aapt2.exe" if os.name == "nt" else "aapt2"
            (bt / aapt2_name).write_bytes(b"")
            orig_dir = root / "steam"
            orig_dir.mkdir()
            out_dir = root / "desktop"
            out_dir.mkdir()

            recorded_cmds: list[list[str]] = []

            def fake_run(cmd: list[str], **kwargs: object) -> subprocess.CompletedProcess[str]:
                recorded_cmds.append(list(cmd))
                if ":android:assembleDebug" in cmd:
                    # Produce a broken APK (missing bundled-original-visuals.zip) to trigger validation failure
                    target = built_apk
                    for flag in cmd:
                        if flag.startswith("-PprivateBuildId="):
                            target = engine / "android/build" / flag.partition("=")[2] / "outputs/apk/debug/android-debug.apk"
                            target.parent.mkdir(parents=True)
                    with zipfile.ZipFile(target, "w") as zf:
                        for i in range(pkg.EXPECTED_MIN_WAV_COUNT):
                            zf.writestr(f"sounds/s{i:02d}.wav", b"RIFF")
                        _add_fake_launcher_icons(zf)
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            with (
                mock.patch.object(pkg, "verify_package"),
                mock.patch.object(pkg, "stage_private_original_visuals", return_value={"units": 1, "visual_files": 1, "skirmish_maps": 0}),
                mock.patch.object(pkg, "verify_apk_badging", return_value="package: name='com.rustedwarfare.reforge.android' versionCode='1' versionName='0.1.0'"),
                mock.patch.object(pkg.subprocess, "run", side_effect=fake_run),
            ):
                with self.assertRaises(RuntimeError):
                    pkg.main([
                        "--repo", str(repo), "--debug",
                        "--original-assets", str(orig_dir),
                        "--output", str(out_dir),
                        "--android-sdk", str(sdk),
                    ])

            # Failed validation MUST NOT publish anything into out_dir
            self.assertEqual(list(out_dir.iterdir()), [])
            # Must have attempted clean restore assembleDebug (without -PprivateOriginalVisualsDir) AND --stop
            assemble_cmds = [c for c in recorded_cmds if ":android:assembleDebug" in c]
            self.assertEqual(len(assemble_cmds), 2)
            self.assertTrue(any(a.startswith("-PprivateOriginalVisualsDir=") for a in assemble_cmds[0]))
            self.assertFalse(any(a.startswith("-PprivateOriginalVisualsDir=") for a in assemble_cmds[1]))
            self.assertTrue(any("--stop" in c for c in recorded_cmds))

    def test_signing_rejects_checkout_temp_and_partial_overrides(self) -> None:
        repo = Path(__file__).resolve().parents[2]
        for target in (repo / "test.p12", Path(tempfile.gettempdir()) / "test.p12"):
            with self.assertRaises(ValueError):
                pkg.check_key_location(target, repo)
        with mock.patch.dict(os.environ, {pkg.SIGN_ALIAS: "local"}, clear=True), self.assertRaises(ValueError):
            pkg.signing_identity(repo)

    def test_art_profile_rejects_empty_corrupt_and_dex_mismatch(self) -> None:
        import runpy
        import struct
        import zlib
        verify = runpy.run_path(str(Path(__file__).resolve().parents[2] / "Engine/verify_release.py"))

        def compressed(header, payload):
            body = zlib.compress(payload)
            return header + struct.pack("<II", len(payload), len(body)) + body

        profile = compressed(b"pro\000010\0\1", struct.pack("<HHIII", 11, 0, 4, 42, 0) + b"classes.dex" + bytes(4))
        meta = compressed(b"prm\000002\0\1\0", struct.pack("<HH", 0, 11) + b"classes.dex" + bytes(6))
        for prof, metadata in ((b"", meta), (profile[:-1], meta), (profile, b""), (profile, meta)):
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as archive:
                archive.writestr("classes.dex", bytes(112))
                archive.writestr("assets/dexopt/baseline.prof", prof)
                archive.writestr("assets/dexopt/baseline.profm", metadata)
            with zipfile.ZipFile(buf) as archive, self.assertRaises(ValueError):
                verify["check_profiles"](archive)

    def test_reflection_pool_requires_executable_direct_no_arg_constructor(self):
        import runpy
        import struct
        release = runpy.run_path(str(Path(__file__).resolve().parents[2] / "Engine/verify_release.py"))
        owner = "com/badlogic/gdx/graphics/g2d/GlyphLayout$GlyphRun"

        def sample(*, direct=1, flags=1, code=240, instructions=1, parameters=0):
            # One class, one method. Keep the method id even when its definition is missing.
            data = bytearray(400)
            data[:8] = b"dex\n035\0"
            struct.pack_into("<I", data, 32, len(data))
            struct.pack_into("<12I", data, 56, 3, 112, 2, 124, 1, 132, 0, 0, 1, 144, 1, 152)
            struct.pack_into("<3I", data, 112, 280, 355, 360)
            for pos, value in [(280, "L" + owner + ";"), (355, "V"), (360, "<init>")]:
                data[pos:pos+1+len(value)] = bytes([len(value)]) + value.encode()
            struct.pack_into("<5I", data, 124, 0, 1, 1, 1, parameters)
            struct.pack_into("<HHI", data, 144, 0, 0, 2)
            struct.pack_into("<I", data, 152+24, 200)
            data[200:209] = bytes([0, 0, direct, 1-direct, 0, 128+flags, 128, 4, code % 128 + 128])
            data[209] = code // 128
            struct.pack_into("<I", data, 220, 1)
            struct.pack_into("<HHHHIIH", data, 240, 1, 1, 0, 0, 0, instructions, 14)
            return bytes(data)

        verify = release["verify_pool_constructors"]
        verify([sample()], {owner})
        for invalid in ([], [sample(direct=0)], [sample(flags=8)], [sample(code=0)],
                        [sample(instructions=0)], [sample(parameters=220)], [sample(instructions=200)]):
            with self.assertRaisesRegex(ValueError, "GlyphRun"):
                verify(invalid, {owner})

    def test_compiled_game_category_belongs_to_application(self):
        import runpy
        check = runpy.run_path(str(Path(__file__).resolve().parents[2] / "Engine/android/tools/verify_apk.py"))
        game = "A: android:appCategory(0x01010545)=0\nA: android:isGame(0x010103f4)=true\n"
        def verify(xml):
            with mock.patch.object(subprocess, "run", return_value=mock.Mock(stdout="E: application\n" + xml)):
                check["verify_variant"](Path("game.apk"), Path("aapt2"), "release")
        verify(game)
        for invalid in ("", "E: activity\n" + game, game.replace("=0", "=1"), game.replace("true", "false")):
            with self.assertRaises(ValueError):
                verify(invalid)

    def test_signature_verification_requires_both_schemes_and_single_identity(self) -> None:
        import runpy
        verify = runpy.run_path(str(Path(__file__).resolve().parents[2] / "Engine/android/tools/verify_apk.py"))
        v2 = "Verified using v2 scheme (APK Signature Scheme v2): true\n"
        v3 = "Verified using v3 scheme (APK Signature Scheme v3): true\n"
        cert = "Signer #1 certificate SHA-256 digest: " + "a" * 64 + "\n"
        for report in (v2 + cert, v3 + cert, v2 + v3, v2 + v3 + cert + cert):
            with mock.patch.object(subprocess, "run", return_value=mock.Mock(stdout=report)), self.assertRaises(ValueError):
                verify["verify_signature"](Path("x.apk"), Path("aapt2"), True)
        with mock.patch.object(subprocess, "run", return_value=mock.Mock(stdout=v2 + v3 + cert)):
            self.assertEqual("a" * 64, verify["verify_signature"](Path("x.apk"), Path("aapt2"), True))

    def test_one_click_bat_crlf_and_safe_cmd_argument_forwarding(self) -> None:
        bat = Path(__file__).resolve().parent / "一键打包安卓版.bat"
        raw = bat.read_bytes()
        # Windows batch file MUST use CRLF line endings
        self.assertIn(b"\r\n", raw)
        self.assertNotIn(b"\n", raw.replace(b"\r\n", b""))
        text = raw.decode("utf-8")
        self.assertIn("package_android_apk.py", text)
        self.assertIn("--public", text)
        self.assertIn("--original-assets", text)
        self.assertIn("%*", text)

        if os.name == "nt":
            # 1. Standard --help must not print both mode lines (guards against unescaped ')' inside if block)
            proc = subprocess.run(
                ["cmd", "/c", str(bat), "--help"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=30,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            mode_lines = [ln for ln in proc.stdout.splitlines() if "Android build mode:" in ln]
            self.assertEqual(len(mode_lines), 1, f"Expected exactly 1 mode line, got: {mode_lines}")

            # 2. Quoted path containing '&' must NEVER trigger command injection or argument truncation
            inj = subprocess.run(
                ["cmd", "/c", str(bat), "--public", "--output", r"C:\Dir & echo INJECTED_MARKER", "--help"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=30,
                check=False,
            )
            self.assertEqual(inj.returncode, 0, inj.stdout + inj.stderr)
            self.assertNotIn("INJECTED_MARKER", inj.stdout + inj.stderr)

            # 3. Manual --original-assets must NOT inject a second auto-detected --original-assets
            manual = subprocess.run(
                ["cmd", "/c", str(bat), "--original-assets", r"C:\Custom Dir & Pack", "--help"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=30,
                check=False,
            )
            self.assertEqual(manual.returncode, 0, manual.stdout + manual.stderr)
            self.assertIn("manual --original-assets", manual.stdout)


if __name__ == "__main__":
    unittest.main()
