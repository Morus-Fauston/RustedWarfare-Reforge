#!/usr/bin/env python3
"""One-click Android APK packager for RustedWarfare-Reforge.

Supports two clean editions from the same script:
  - Private original-assets build (`--original-assets <dir>`):
      Verifies the local Steam installation (`game-lib.jar` + source image SHA-256s),
      renders & stages original unit/terrain sprites and skirmish maps/tilesets into a
      temporary staging directory, builds an Android APK via Gradle
      `-PprivateOriginalVisualsDir=...`, validates `assets/bundled-original-visuals.zip`
      (including nested `manifest.json`) and all packaged WAV sounds BEFORE copying to
      the output destination, removes the temp staging directory, and restores a clean
      public variant in the Gradle build output (including on error).
  - Public self-owned distribution build (`--public`, or default when `--original-assets` is omitted):
      Builds a strictly self-owned Android APK without any third-party/original assets
      and runs `Engine/android/tools/verify_apk.py` to enforce `no_original_sandbox_assets`
      BEFORE copying to the output destination.

Automatically picks up whatever launcher icons (`mipmap-*/ic_launcher*`) are configured
in `Engine/android/src/main/res/` and `AndroidManifest.xml`, derives monotonic
`versionCode` / `versionName` from `ReforgeVersion.kt`, and defaults to outputting into
the current Windows user's Desktop (`%USERPROFILE%\\Desktop\\`).
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path
from typing import Any

APP_NAME = "RustedWarfare-Reforge"
EXPECTED_PACKAGE_ID = "com.rustedwarfare.reforge.android"
BUNDLED_ORIGINAL_ZIP_ENTRY = "assets/bundled-original-visuals.zip"
BUNDLED_ORIGINAL_SHA_ENTRY = "assets/bundled-original-visuals.sha256"
EXPECTED_MIN_WAV_COUNT = 36
MAX_ANDROID_VERSION_CODE = 2_100_000_000

EXPECTED_LAUNCHER_ADAPTIVE_XMLS = (
    ("mipmap-anydpi-v26", "ic_launcher.xml"),
    ("mipmap-anydpi-v26", "ic_launcher_round.xml"),
    ("drawable", "ic_launcher_background.xml"),
    ("drawable", "ic_launcher_foreground.xml"),
    ("drawable", "ic_launcher_monochrome.xml"),
)
EXPECTED_LAUNCHER_MIPMAP_DENSITIES = ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
EXPECTED_LAUNCHER_MIPMAP_NAMES = ("ic_launcher.png", "ic_launcher_round.png")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def detect_display_version(repo: Path) -> str:
    ver_file = (
        repo
        / "Engine"
        / "client"
        / "src"
        / "main"
        / "kotlin"
        / "com"
        / "rustedwarfare"
        / "reforge"
        / "client"
        / "ReforgeVersion.kt"
    )
    if ver_file.is_file():
        text = ver_file.read_text(encoding="utf-8")
        m = re.search(r'DISPLAY_VERSION\s*:\s*String\s*=\s*"([^"]+)"', text)
        if m:
            return m.group(1).strip()
    return "dev"


def format_android_version_name(display_version: str) -> str:
    cleaned = display_version.strip()
    if cleaned.startswith(("v", "V")) and len(cleaned) > 1 and cleaned[1].isdigit():
        cleaned = cleaned[1:]
    return cleaned or "0.1.0"


def compute_android_version_code(display_version: str) -> int:
    """Derives a strictly monotonic Android versionCode from SemVer display strings.

    Formula: `major * 1_000_000 + minor * 10_000 + patch * 100` (minimum 1, requires minor/patch < 100).
    Examples:
      - `v0.8.49` -> `84900`
      - `v0.8.50` -> `85000`
      - `v1.0.0`  -> `1000000`
    """
    m = re.match(r"[vV]?(-?\d+)(?:\.(-?\d+))?(?:\.(-?\d+))?", display_version.strip())
    if not m:
        return 1
    major = int(m.group(1))
    minor = int(m.group(2)) if m.group(2) is not None else 0
    patch = int(m.group(3)) if m.group(3) is not None else 0
    if major < 0 or not 0 <= minor < 100 or not 0 <= patch < 100:
        raise ValueError(f"versionCode requires major >= 0 and minor, patch in 0..99: {display_version}")
    code = major * 1_000_000 + minor * 10_000 + patch * 100
    if code > MAX_ANDROID_VERSION_CODE:
        raise ValueError(f"versionCode exceeds {MAX_ANDROID_VERSION_CODE}: {display_version}")
    return max(1, code)


def default_output_parent(repo: Path, userprofile: str | None = None) -> Path:
    """Prefers current Windows user Desktop when present; falls back to Engine/android/build/outputs/apk/packaged."""
    if os.name == "nt":
        profile_str = userprofile if userprofile is not None else os.environ.get("USERPROFILE")
        if profile_str:
            desktop = Path(profile_str) / "Desktop"
            if desktop.is_dir():
                return desktop.resolve()
        home_desktop = Path.home() / "Desktop"
        if home_desktop.is_dir():
            return home_desktop.resolve()
    return (repo / "Engine" / "android" / "build" / "outputs" / "apk" / "packaged").resolve()


def _parse_local_properties_sdk_dir(local_props: Path) -> Path | None:
    if not local_props.is_file():
        return None
    for raw_line in local_props.read_text(encoding="utf-8", errors="ignore").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or not line.startswith("sdk.dir="):
            continue
        val = line.split("=", 1)[1].strip()
        val = val.replace("\\\\", "\\").replace("\\:", ":")
        if val:
            return Path(val)
    return None


def _is_valid_sdk_dir(path: Path) -> bool:
    return path.is_dir() and ((path / "build-tools").is_dir() or (path / "platforms").is_dir())


def resolve_android_sdk(
    repo: Path,
    explicit: str | None = None,
    env: dict[str, str] | None = None,
) -> Path:
    if explicit is not None:
        explicit_path = Path(explicit)
        if not _is_valid_sdk_dir(explicit_path):
            raise RuntimeError(f"Explicit --android-sdk directory is invalid: {explicit_path}")
        return explicit_path.resolve()

    env_map = env if env is not None else dict(os.environ)
    candidates: list[Path] = []
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = env_map.get(key)
        if val:
            candidates.append(Path(val))
    local_sdk = _parse_local_properties_sdk_dir(repo / "Engine" / "local.properties")
    if local_sdk is not None:
        candidates.append(local_sdk)
    if os.name == "nt":
        local_app_data = env_map.get("LOCALAPPDATA")
        if local_app_data:
            candidates.append(Path(local_app_data) / "Android" / "Sdk")
    candidates.append(Path.home() / "Android" / "Sdk")

    for cand in candidates:
        if _is_valid_sdk_dir(cand):
            return cand.resolve()
    raise RuntimeError(
        "Unable to locate Android SDK (tried --android-sdk, ANDROID_HOME, ANDROID_SDK_ROOT, "
        "Engine/local.properties, %LOCALAPPDATA%\\Android\\Sdk)."
    )


def _build_tools_version_key(version_dir_name: str) -> tuple[tuple[int, ...], int, str]:
    """Sorts Android build-tools numerically with stable releases ahead of pre-releases (e.g. -rc1)."""
    m = re.match(r"^(\d+(?:\.\d+)*)(.*)$", version_dir_name.strip())
    if not m:
        return ((0,), 0, version_dir_name)
    nums = tuple(int(part) for part in m.group(1).split("."))
    suffix = m.group(2).strip()
    is_stable = 1 if not suffix else 0
    return (nums, is_stable, suffix)


def find_aapt2(sdk_root: Path) -> Path:
    ext = ".exe" if os.name == "nt" else ""
    build_tools = sdk_root / "build-tools"
    if build_tools.is_dir():
        matches = [p for p in build_tools.glob(f"*/aapt2{ext}") if p.is_file()]
        matches.sort(key=lambda p: _build_tools_version_key(p.parent.name), reverse=True)
        if matches:
            return matches[0].resolve()
    in_path = shutil.which(f"aapt2{ext}")
    if in_path:
        return Path(in_path).resolve()
    raise RuntimeError(f"Unable to locate aapt2 under {build_tools} or PATH.")


def find_adb(sdk_root: Path) -> Path:
    ext = ".exe" if os.name == "nt" else ""
    cand = sdk_root / "platform-tools" / f"adb{ext}"
    if cand.is_file():
        return cand.resolve()
    in_path = shutil.which(f"adb{ext}")
    if in_path:
        return Path(in_path).resolve()
    raise RuntimeError(f"Unable to locate adb under {sdk_root / 'platform-tools'} or PATH.")


def _blend_over(src_rgba: tuple[int, int, int, int], dst_rgba: tuple[int, int, int, int]) -> tuple[int, int, int, int]:
    sr, sg, sb, sa = src_rgba
    dr, dg, db, da = dst_rgba
    denom = sa * 255 + da * (255 - sa)
    if denom == 0:
        return (0, 0, 0, 0)
    out_a = (denom + 127) // 255
    out_r = (sr * sa * 255 + dr * da * (255 - sa) + denom // 2) // denom
    out_g = (sg * sa * 255 + dg * da * (255 - sa) + denom // 2) // denom
    out_b = (sb * sa * 255 + db * da * (255 - sa) + denom // 2) // denom
    return (out_r, out_g, out_b, out_a)


def _paint(output_img: Any, images: dict[str, Any], recipe: dict[str, Any], offset_x: int, blend: bool) -> None:
    src_img = images[recipe["source"]]
    rx, ry, rw, rh = recipe["rect"]
    tw, th = recipe["target"]
    rot = recipe.get("rotate", 0)
    if rot not in (0, 90):
        raise ValueError(f"Unsupported rotation: {rot}")
    src_px = src_img.load()
    out_px = output_img.load()
    for y in range(th):
        for x in range(tw):
            if rot == 90:
                sx = (y * rw) // th
                sy = rh - 1 - (x * rh) // tw
            else:
                sx = (x * rw) // tw
                sy = (y * rh) // th
            c = src_px[rx + sx, ry + sy]
            if blend:
                out_px[offset_x + x, y] = _blend_over(c, out_px[offset_x + x, y])
            else:
                out_px[offset_x + x, y] = c


def _render_recipe(recipe: dict[str, Any], images: dict[str, Any], image_cls: Any) -> Any:
    tw, th = recipe["target"]
    out = image_cls.new("RGBA", (tw, th), (0, 0, 0, 0))
    op = recipe["operation"]
    if op == "crop":
        _paint(out, images, recipe, 0, False)
    elif op == "alpha-shadow":
        _paint(out, images, recipe, 0, False)
        px = out.load()
        for y in range(th):
            for x in range(tw):
                _, _, _, a = px[x, y]
                px[x, y] = (0, 0, 0, a)
    elif op == "compose-strip":
        if recipe.get("blend") != "source-over":
            raise ValueError(f"Unsupported compose-strip blend: {recipe.get('blend')}")
        x = 0
        for cell in recipe["cells"]:
            _paint(out, images, recipe["background"], x, False)
            _paint(out, images, cell, x, True)
            x += cell["target"][0]
        if x != tw:
            raise ValueError(f"compose-strip width mismatch: {x} != {tw}")
    else:
        raise ValueError(f"Unsupported recipe operation: {op}")
    return out


def stage_private_original_visuals(repo: Path, original_game_dir: Path, out_dir: Path) -> dict[str, int]:
    """Verifies local original game assets and renders staged visuals + skirmish maps into `out_dir`."""
    try:
        from PIL import Image
    except ImportError as exc:
        raise RuntimeError(
            "Pillow (`PIL`) is required to stage original-assets Android builds. Install it with `pip install Pillow`."
        ) from exc

    orig_profile = json.loads(
        (repo / "Engine/pc/src/main/resources/visuals/original-profile.json").read_text(encoding="utf-8")
    )
    pc_profile = json.loads(
        (repo / "Engine/pc/src/main/resources/visuals/pc-original-images-profile.json").read_text(encoding="utf-8")
    )

    jar_path = original_game_dir / pc_profile["identity"]["jarPath"]
    if not jar_path.is_file():
        raise RuntimeError(f"Original game-lib.jar not found: {jar_path}")
    jar_bytes = jar_path.read_bytes()
    if len(jar_bytes) != pc_profile["identity"]["jarBytes"] or sha256_bytes(jar_bytes) != pc_profile["identity"]["jarSha256"]:
        raise RuntimeError(f"Original game-lib.jar identity check failed: {jar_path}")

    by_path = {row["path"]: row for row in pc_profile["images"]}
    sources = list(orig_profile["sources"]) + list(pc_profile.get("mappingSources", []))
    unit_outputs = dict(orig_profile["unitOutputs"])
    unit_outputs.update(pc_profile.get("mappingUnitOutputs", {}))
    terrain_outputs = dict(orig_profile["terrainOutputs"])
    unit_bindings = dict(orig_profile["unitBindings"])
    unit_bindings.update(pc_profile.get("mappingUnitBindings", {}))

    loaded_sources: dict[str, Any] = {}
    for src in sources:
        sid = src["id"]
        rel_path = src["path"]
        if pc_profile["mappedSourceIds"].get(sid) != rel_path:
            raise RuntimeError(f"Mapped source id mismatch for {sid}")
        pc_meta = by_path[rel_path]
        f = original_game_dir / rel_path
        if not f.is_file():
            raise RuntimeError(f"Missing original source image: {f}")
        raw = f.read_bytes()
        if len(raw) != pc_meta["bytes"] or sha256_bytes(raw) != pc_meta["sha256"]:
            raise RuntimeError(f"Source image identity mismatch: {rel_path}")
        with Image.open(f) as src_im:
            img = src_im.convert("RGBA")
        if img.width != src["width"] or img.height != src["height"]:
            raise RuntimeError(f"Source image dimension mismatch: {rel_path}")
        loaded_sources[sid] = img

    out_dir.mkdir(parents=True, exist_ok=False)

    all_recipes: dict[str, Any] = {}
    all_recipes.update(unit_outputs)
    all_recipes.update(terrain_outputs)

    files_entries = []
    for fid, recipe in all_recipes.items():
        rendered = _render_recipe(recipe, loaded_sources, Image)
        rel_file = recipe["file"]
        dest = out_dir / rel_file
        dest.parent.mkdir(parents=True, exist_ok=True)
        rendered.save(dest, format="PNG", optimize=True)
        raw_out = dest.read_bytes()
        files_entries.append({
            "id": fid,
            "resource": rel_file,
            "bytes": len(raw_out),
            "width": rendered.width,
            "height": rendered.height,
            "frames": recipe.get("frames", 1),
            "sha256": sha256_bytes(raw_out),
        })

    manifest = {
        "schemaVersion": 1,
        "profileId": pc_profile["profileId"] + ".mapped",
        "files": files_entries,
        "unitBindings": unit_bindings,
        "terrain": {k: k for k in terrain_outputs.keys()},
    }
    (out_dir / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    copied_maps = 0
    for sub in ("assets/maps/skirmish", "assets/tilesets"):
        src_sub = original_game_dir / sub
        if src_sub.is_dir():
            for f in src_sub.rglob("*"):
                if f.is_file():
                    rel = f.relative_to(original_game_dir)
                    dest = out_dir / rel
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(f, dest)
                    if sub == "assets/maps/skirmish" and f.suffix.lower() == ".tmx":
                        copied_maps += 1

    return {
        "units": len(unit_bindings),
        "visual_files": len(files_entries),
        "skirmish_maps": copied_maps,
    }


SIGN_PATH = "RWRE_ANDROID_KEYSTORE_PATH"
SIGN_ALIAS = "RWRE_ANDROID_KEY_ALIAS"
STORE_PASS = "RWRE_ANDROID_KEYSTORE_PASSWORD"
KEY_PASS = "RWRE_ANDROID_KEY_PASSWORD"
ABIS = ("armeabi-v7a", "arm64-v8a", "x86", "x86_64")


def check_key_location(path: Path, repo: Path) -> Path:
    target = path.expanduser().resolve()
    if target.is_relative_to(repo.resolve()) or target.is_relative_to(Path(tempfile.gettempdir()).resolve()):
        raise ValueError("Use a persistent signing directory outside the workspace and temporary directories")
    if any((parent / ".git").exists() for parent in (target, *target.parents)):
        raise ValueError("Signing credentials cannot be kept in a checkout")
    return target


def signing_identity(repo: Path) -> tuple[Path, str, str, str]:
    """Read an explicit signing identity or initialize the user-local identity once.

    Overrides: RWRE_ANDROID_KEYSTORE_PATH, RWRE_ANDROID_KEY_ALIAS and
    RWRE_ANDROID_KEYSTORE_PASSWORD, optionally RWRE_ANDROID_KEY_PASSWORD.
    """
    supplied = os.environ
    if any(k in supplied for k in (SIGN_PATH, SIGN_ALIAS, STORE_PASS, KEY_PASS)):
        if not all(supplied.get(k) for k in (SIGN_PATH, SIGN_ALIAS, STORE_PASS)):
            raise ValueError("Incomplete Android signing environment")
        key = check_key_location(Path(supplied[SIGN_PATH]), repo)
        if not key.is_file():
            raise FileNotFoundError("Configured signing keystore is missing")
        password = supplied[STORE_PASS]
        return key, supplied[SIGN_ALIAS], password, supplied.get(KEY_PASS) or password

    config = Path(supplied["LOCALAPPDATA"]) if os.name == "nt" else Path.home() / ".config"
    directory = check_key_location(config / "rw-reforge-signing", repo)
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    key = directory / "android.p12"
    secret = directory / "store.pass"
    alias = "rw-reforge"
    if key.is_symlink() or secret.is_symlink():
        raise ValueError("Signing files must be regular files")
    if key.exists() or secret.exists():
        if not (key.is_file() and secret.is_file()):
            raise ValueError("Incomplete signing identity. Restore it from the original backup")
        password = secret.read_text("ascii").strip()
        if not password:
            raise ValueError("Empty signing secret")
    else:
        password = secrets.token_urlsafe(36)
        with os.fdopen(os.open(secret, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="ascii") as out:
            out.write(password)
        subprocess.run([
            "keytool", "-genkeypair", "-noprompt", "-keystore", str(key), "-storetype", "PKCS12",
            "-alias", alias, "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000",
            "-dname", "CN=RW Reforge local build", "-storepass:env", STORE_PASS,
        ], check=True, env={**os.environ, STORE_PASS: password}, stdin=subprocess.DEVNULL)
        if os.name != "nt":
            key.chmod(0o600)
    return key, alias, password, password


def sign_apk(repo: Path, aapt2: Path, source: Path, output: Path) -> None:
    key, alias, password, key_password = signing_identity(repo)
    subprocess.run([
        "java", "-jar", str(aapt2.parent / "lib/apksigner.jar"), "sign", "--ks", str(key),
        "--ks-key-alias", alias, "--ks-pass", "env:" + STORE_PASS, "--key-pass", "env:" + KEY_PASS,
        "--v2-signing-enabled", "true", "--v3-signing-enabled", "true", "--v4-signing-enabled", "false",
        "--out", str(output), str(source),
    ], env={**os.environ, STORE_PASS: password, KEY_PASS: key_password}, check=True, stdin=subprocess.DEVNULL)



def build_gradle_command(
    gradlew: Path,
    *,
    private_visuals_dir: Path | None,
    version_code: int | None,
    version_name: str | None,
    variant: str = "release",
    abi: str | None = None,
) -> list[str]:
    if variant not in ("debug", "release", "profileable") or abi not in (None, *ABIS):
        raise ValueError("Invalid Android variant or ABI")
    cmd = [str(gradlew), ":android:assemble" + variant.capitalize(), ":core:testFixturesJar",
           ":client:testFixturesJar", "verifyRuntimePurity", "--max-workers=4"]
    if abi:
        cmd.append(f"-PandroidAbi={abi}")
    if private_visuals_dir is not None:
        cmd.append(f"-PprivateOriginalVisualsDir={private_visuals_dir}")
    if version_code is not None:
        cmd.append(f"-PandroidVersionCode={version_code}")
    if version_name is not None:
        cmd.append(f"-PandroidVersionName={version_name}")
    return cmd


def _has_packaged_res(names: set[str], folder_prefix: str, filename: str) -> bool:
    pat = re.compile(rf"^res/{re.escape(folder_prefix)}(?:-[^/]+)?/{re.escape(filename)}$")
    return any(pat.match(n) for n in names)


def validate_apk_archive(apk_path: Path, *, expect_original: bool, aapt2: Path | None = None) -> dict[str, Any]:
    if not apk_path.is_file():
        raise RuntimeError(f"APK file not found: {apk_path}")
    with zipfile.ZipFile(apk_path, "r") as zf:
        names = set(zf.namelist())
        has_orig_zip = BUNDLED_ORIGINAL_ZIP_ENTRY in names
        has_orig_sha = BUNDLED_ORIGINAL_SHA_ENTRY in names
        wav_count = sum(1 for n in names if n.startswith("sounds/") and n.endswith(".wav"))

        missing_icons: list[str] = []
        for folder, fname in EXPECTED_LAUNCHER_ADAPTIVE_XMLS:
            if not _has_packaged_res(names, folder, fname):
                missing_icons.append(f"res/{folder}/{fname}")
        for density in EXPECTED_LAUNCHER_MIPMAP_DENSITIES:
            for fname in EXPECTED_LAUNCHER_MIPMAP_NAMES:
                if not _has_packaged_res(names, f"mipmap-{density}", fname):
                    missing_icons.append(f"res/mipmap-{density}/{fname}")
        if missing_icons and aapt2:
            # Physical resource paths may be shortened. Verify their logical names and densities.
            import runpy
            verifier = runpy.run_path(str(Path(__file__).resolve().parents[2] / "Engine/android/tools/verify_apk.py"))
            badging = subprocess.run([str(aapt2), "dump", "badging", str(apk_path)], text=True,
                                     capture_output=True, encoding="utf8", check=True).stdout
            verifier["resource_icons"](aapt2, apk_path, badging, names)
        elif missing_icons:
            raise RuntimeError(
                f"APK missing official S1 launcher icon resource(s): {missing_icons[:6]} (total missing={len(missing_icons)})"
            )

        if expect_original:
            if not has_orig_zip or not has_orig_sha:
                raise RuntimeError(
                    f"Expected bundled original visuals inside private APK, got zip={has_orig_zip}, sha={has_orig_sha}"
                )
            nested_bytes = zf.read(BUNDLED_ORIGINAL_ZIP_ENTRY)
            try:
                with zipfile.ZipFile(io.BytesIO(nested_bytes), "r") as nested_zf:
                    nested_names = set(nested_zf.namelist())
            except zipfile.BadZipFile as exc:
                raise RuntimeError("Nested bundled-original-visuals.zip is corrupted") from exc
            if "manifest.json" not in nested_names:
                raise RuntimeError("Nested bundled-original-visuals.zip is missing manifest.json")
        else:
            if has_orig_zip or has_orig_sha:
                raise RuntimeError("Public distribution APK must NOT contain bundled original visuals!")
    if wav_count < EXPECTED_MIN_WAV_COUNT:
        raise RuntimeError(f"Expected >= {EXPECTED_MIN_WAV_COUNT} packaged WAV sounds, found {wav_count}")
    return {
        "bytes": apk_path.stat().st_size,
        "sha256": sha256_file(apk_path),
        "has_bundled_original_visuals": has_orig_zip,
        "wav_count": wav_count,
        "launcher_icon_entries": len(EXPECTED_LAUNCHER_ADAPTIVE_XMLS)
        + len(EXPECTED_LAUNCHER_MIPMAP_DENSITIES) * len(EXPECTED_LAUNCHER_MIPMAP_NAMES),
    }


def verify_apk_badging(
    aapt2: Path,
    apk_path: Path,
    expected_version_code: int | None,
    expected_version_name: str | None,
) -> str:
    proc = subprocess.run(
        [str(aapt2), "dump", "badging", str(apk_path)],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=120,
        check=True,
    )
    lines = proc.stdout.splitlines()
    first_line = next((ln for ln in lines if ln.startswith("package:")), "")
    if f"name='{EXPECTED_PACKAGE_ID}'" not in first_line:
        raise RuntimeError(f"Unexpected APK package line: {first_line}")
    if expected_version_code is not None and f"versionCode='{expected_version_code}'" not in first_line:
        raise RuntimeError(f"Expected versionCode='{expected_version_code}', got: {first_line}")
    if expected_version_name is not None and f"versionName='{expected_version_name}'" not in first_line:
        raise RuntimeError(f"Expected versionName='{expected_version_name}', got: {first_line}")
    if "sym_def_app_icon" in proc.stdout:
        raise RuntimeError("APK still references legacy Android default @android:drawable/sym_def_app_icon")
    if not any(ln.startswith("application-icon") and "res/" in ln for ln in lines):
        raise RuntimeError("APK badging missing official ic_launcher application-icon entries")
    return first_line


def verify_package(repo: Path, aapt2: Path, apk_path: Path, variant: str, abi: str | None, private: bool) -> None:
    verify_script = repo / "Engine" / "android" / "tools" / "verify_apk.py"
    if not verify_script.is_file():
        raise RuntimeError(f"Missing verify_apk.py: {verify_script}")
    subprocess.run(
        [sys.executable, "-B", str(verify_script), "--aapt2", str(aapt2), "--variant", variant,
         *(["--abi", abi] if abi else []), *(["--private"] if private else []), str(apk_path)],
        cwd=str(repo),
        check=True,
    )


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Package RustedWarfare-Reforge Android APK (self-owned public or private original-assets)."
    )
    parser.add_argument(
        "--repo",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Repository/worktree root path (defaults to repo containing this script).",
    )
    variant_group = parser.add_mutually_exclusive_group()
    parser.set_defaults(variant="release")
    variant_group.add_argument("--debug", dest="variant", action="store_const", const="debug")
    variant_group.add_argument("--profileable", dest="variant", action="store_const", const="profileable")
    parser.add_argument("--abi", choices=ABIS, help="Package one ABI instead of all four.")
    edition_group = parser.add_mutually_exclusive_group()
    edition_group.add_argument(
        "--public",
        action="store_true",
        help="Force a strictly self-owned public distribution APK (zero original assets).",
    )
    edition_group.add_argument(
        "--original-assets",
        type=Path,
        default=None,
        help="Local verified Steam Rusted Warfare directory for private original-assets APK. Omit for public self-owned APK.",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="Output directory for the packaged APK (defaults to Windows Desktop or Engine/android/build/outputs/apk/packaged).",
    )
    parser.add_argument(
        "--android-sdk",
        type=str,
        default=None,
        help="Explicit Android SDK path (auto-detected if omitted; fails fast if explicit path is invalid).",
    )
    parser.add_argument(
        "--version-code",
        type=int,
        default=None,
        help="Override Android versionCode (defaults to monotonic code derived from ReforgeVersion.kt; must be 1..2100000000).",
    )
    parser.add_argument(
        "--version-name",
        type=str,
        default=None,
        help="Override Android versionName (defaults to ReforgeVersion.DISPLAY_VERSION without leading 'v').",
    )
    parser.add_argument(
        "--install",
        action="store_true",
        help="Run `adb install -r` on the packaged APK after verification.",
    )
    parser.add_argument(
        "--keep-daemon",
        action="store_true",
        help="Keep Gradle daemon running after build completes (by default stops daemon for clean hygiene).",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    repo = args.repo.resolve()
    engine_dir = repo / "Engine"
    gradlew = engine_dir / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if not gradlew.is_file():
        raise RuntimeError(f"Gradle wrapper not found: {gradlew}")

    if args.version_code is not None and not (1 <= args.version_code <= MAX_ANDROID_VERSION_CODE):
        raise ValueError(f"--version-code must be in 1..{MAX_ANDROID_VERSION_CODE}, got {args.version_code}")

    explicit_ver_name = args.version_name.strip() if args.version_name is not None else None
    if args.version_name is not None and not explicit_ver_name:
        raise ValueError("--version-name must not be blank")

    display_version = detect_display_version(repo)
    derived_code = compute_android_version_code(display_version)
    sdk_root = resolve_android_sdk(repo, explicit=args.android_sdk)
    aapt2 = find_aapt2(sdk_root)
    env = dict(os.environ, ANDROID_HOME=str(sdk_root), ANDROID_SDK_ROOT=str(sdk_root))

    for name in (STORE_PASS, KEY_PASS):
        env.pop(name, None)
    variant = args.variant
    include_original = (not args.public) and (args.original_assets is not None)
    edition = "original" if include_original else "public"
    version_name = explicit_ver_name if explicit_ver_name is not None else format_android_version_name(display_version)
    version_code = args.version_code if args.version_code is not None else derived_code

    out_dir = args.output.resolve() if args.output is not None else default_output_parent(repo)
    suffix = ("" if variant == "release" else "-" + variant) + ("-" + args.abi if args.abi else "")
    dest_apk = out_dir / f"{APP_NAME}-{display_version}-android-{edition}{suffix}.apk"
    public_build = engine_dir / "android/build"
    filename = f"android-{variant}" + ("" if variant == "debug" else "-unsigned") + ".apk"
    relative = Path("outputs/apk") / variant / filename

    print(f"[RustedWarfare-Reforge] Repo:        {repo}")
    print(f"[RustedWarfare-Reforge] Edition:     {edition}")
    print(f"[RustedWarfare-Reforge] Version:     {display_version} (versionCode={version_code}, versionName={version_name})")
    print(f"[RustedWarfare-Reforge] Android SDK: {sdk_root}")
    print(f"[RustedWarfare-Reforge] Output APK:  {dest_apk}")

    def assemble_and_check(build: Path, stage: Path | None, scratch: Path) -> Path:
        command = build_gradle_command(
            gradlew, private_visuals_dir=stage, version_code=version_code,
            version_name=version_name, variant=variant, abi=args.abi,
        )
        if stage is not None:
            command.extend(["-PprivateBuildId=" + build.name, "--no-build-cache"])
        print(f"Building {variant} ({args.abi or 'universal'}) ...", flush=True)
        subprocess.run(command, cwd=str(engine_dir), env=env, check=True)
        source = build / relative
        if not source.is_file():
            raise RuntimeError(f"Expected Gradle APK missing: {source}")
        signed = source
        if variant != "debug":
            signed = scratch / ("private.apk" if stage is not None else "public.apk")
            sign_apk(repo, aapt2, source, signed)
        print(verify_apk_badging(aapt2, signed, version_code, version_name))
        summary = validate_apk_archive(signed, expect_original=stage is not None, aapt2=aapt2)
        verify_package(repo, aapt2, signed, variant, args.abi, stage is not None)
        print(json.dumps(summary))
        return signed

    public_build.mkdir(parents=True, exist_ok=True)
    try:
        with tempfile.TemporaryDirectory(prefix="rwre-android-") as temp:
            scratch = Path(temp)
            if include_original:
                stage = scratch / "original"
                print(stage_private_original_visuals(repo, args.original_assets.resolve(), stage))
                with tempfile.TemporaryDirectory(prefix="rwre-private-", dir=public_build) as private:
                    try:
                        result = assemble_and_check(Path(private), stage, scratch)
                        if variant == "debug":
                            result = Path(shutil.copy2(result, scratch / "private.apk"))
                    finally:
                        # No private output is published unless the public variant is verified too.
                        assemble_and_check(public_build, None, scratch)
            else:
                result = assemble_and_check(public_build, None, scratch)

            out_dir.mkdir(parents=True, exist_ok=True)
            with tempfile.TemporaryDirectory(prefix="rwre-output-", dir=out_dir) as folder:
                staged = Path(shutil.copy2(result, Path(folder) / dest_apk.name))
                if sha256_file(staged) != sha256_file(result):
                    raise RuntimeError("APK changed during publication")
                staged.replace(dest_apk)
    finally:
        if not args.keep_daemon:
            subprocess.run([str(gradlew), "--stop"], cwd=str(engine_dir), env=env, check=False)

    if args.install:
        adb = find_adb(sdk_root)
        print(f"[ADB] Installing {dest_apk.name} via {adb} ...")
        subprocess.run([str(adb), "install", "-r", str(dest_apk)], check=True)

    print(f"[DONE] Android APK ready: {dest_apk}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
