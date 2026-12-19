"""Check the packaged launcher contract. This does not run an Android device."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import zipfile

EXPECTED_ADAPTIVE_XMLS = (
    ("mipmap-anydpi-v26", "ic_launcher.xml"),
    ("mipmap-anydpi-v26", "ic_launcher_round.xml"),
    ("drawable", "ic_launcher_background.xml"),
    ("drawable", "ic_launcher_foreground.xml"),
    ("drawable", "ic_launcher_monochrome.xml"),
)
EXPECTED_MIPMAP_DENSITIES = ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
EXPECTED_MIPMAP_NAMES = ("ic_launcher.png", "ic_launcher_round.png")


def _has_res_entry(entries: set[str], folder_prefix: str, filename: str) -> bool:
    """Match an AAPT2 packaged resource entry allowing optional version qualifiers (e.g. -v4)."""
    pattern = re.compile(rf"^res/{re.escape(folder_prefix)}(?:-[^/]+)?/{re.escape(filename)}$")
    return any(pattern.match(entry) for entry in entries)


def load_protected_original_hashes(repo_root: Path) -> set[str]:
    """Load SHA-256 digests of protected original images, audio, and derived profiles."""
    vis_dir = repo_root / "Engine" / "pc" / "src" / "main" / "resources" / "visuals"
    hashes: set[str] = set()

    img_profile = vis_dir / "pc-original-images-profile.json"
    if img_profile.is_file():
        data = json.loads(img_profile.read_text(encoding="utf-8"))
        for row in data.get("images", []):
            if isinstance(row, dict) and row.get("sha256"):
                hashes.add(str(row["sha256"]).lower())
        for row in data.get("mappingSources", []):
            if isinstance(row, dict) and row.get("sha256"):
                hashes.add(str(row["sha256"]).lower())

    res_profile = vis_dir / "pc-original-resources-profile.json"
    if res_profile.is_file():
        data = json.loads(res_profile.read_text(encoding="utf-8"))
        for key in ("sounds", "knownExcludedMusic"):
            for row in data.get(key, []):
                if isinstance(row, dict) and row.get("sha256"):
                    hashes.add(str(row["sha256"]).lower())

    indep_basis = vis_dir / "independent-output-basis-v1.json"
    if indep_basis.is_file():
        data = json.loads(indep_basis.read_text(encoding="utf-8"))
        for prof in data.get("profiles", []):
            if not isinstance(prof, dict):
                continue
            for key in ("images", "sounds"):
                for row in prof.get(key, []):
                    if isinstance(row, dict) and row.get("sha256"):
                        hashes.add(str(row["sha256"]).lower())

    return hashes


def verify(apk: Path, aapt2: Path, repo_root: Path | None = None) -> dict:
    badging = subprocess.run(
        [str(aapt2), "dump", "badging", str(apk)],
        capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120,
    )
    if badging.returncode != 0:
        raise RuntimeError(badging.stdout + badging.stderr)
    resolved_repo = (repo_root or Path(__file__).resolve().parents[3]).resolve()
    protected_hashes = load_protected_original_hashes(resolved_repo)
    collisions: list[dict[str, str]] = []

    # Android's packager writes UTF-8 asset names without always setting the ZIP UTF-8 flag.
    with zipfile.ZipFile(apk, metadata_encoding="utf-8") as archive:
        entries = set(archive.namelist())
        dex = b"".join(archive.read(name) for name in entries if name.endswith(".dex"))

        adaptive_icons_ok = all(
            _has_res_entry(entries, folder, fname) for folder, fname in EXPECTED_ADAPTIVE_XMLS
        )
        legacy_mipmaps_ok = all(
            _has_res_entry(entries, f"mipmap-{density}", fname)
            for density in EXPECTED_MIPMAP_DENSITIES
            for fname in EXPECTED_MIPMAP_NAMES
        )
        badging_has_custom_icon = (
            "sym_def_app_icon" not in badging.stdout
            and any(
                line.startswith("application-icon") and "ic_launcher" in line
                for line in badging.stdout.splitlines()
            )
        )

        if protected_hashes:
            for name in sorted(entries):
                if name.endswith("/") or name.endswith(".dex") or name == "resources.arsc" or name.startswith("META-INF/"):
                    continue
                digest = hashlib.sha256(archive.read(name)).hexdigest().lower()
                if digest in protected_hashes:
                    collisions.append({"entry": name, "sha256": digest})

        checks = {
            "launcher": "launchable-activity: name='com.rustedwarfare.reforge.android.AndroidLauncher'" in badging.stdout,
            "android_entry_dex": b"Lcom/rustedwarfare/reforge/android/AndroidLauncher;" in dex,
            "shared_screen_dex": b"Lcom/rustedwarfare/reforge/client/BootstrapScreen;" in dex,
            "core_dex": b"Lcom/rustedwarfare/reforge/core/sim/SimulationContext;" in dex,
            "font_asset": "com/badlogic/gdx/utils/lsans-15.fnt" in entries,
            "font_texture": "com/badlogic/gdx/utils/lsans-15.png" in entries,
            "license_asset": "assets/licenses/Apache-2.0.txt" in entries,
            "third_party_notices": "assets/licenses/THIRD-PARTY-NOTICES.txt" in entries,
            "owned_sandbox_assets": all(
                f"assets/p001/TestLab/local/{phase}/{asset}" in entries
                for phase in ("P001-移动沙盒输入", "P002-知识沙盒输入")
                for asset in ("maps/p001-controlled.tmx", "assets/ground.png", "assets/rock.png", "assets/unit.png")
            ),
            "no_original_sandbox_assets": not any("/Rusted Warfare/" in entry or entry.endswith("/game-lib.jar")
                                                   for entry in entries),
            "official_launcher_icon_badging": badging_has_custom_icon,
            "official_adaptive_and_monochrome_icons": adaptive_icons_ok,
            "official_legacy_mipmap_icons": legacy_mipmaps_ok,
            "zero_original_protected_hash_collisions": len(protected_hashes) >= 700 and len(collisions) == 0,
        }
        for abi in ("armeabi-v7a", "arm64-v8a", "x86", "x86_64"):
            checks[f"native_{abi}"] = f"lib/{abi}/libgdx.so" in entries
    return {
        "apk": str(apk.resolve()), "sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
        "size": apk.stat().st_size, "checks": checks,
        "protectedOriginalHashCount": len(protected_hashes),
        "originalHashCollisions": collisions,
        "passed": all(checks.values()), "badging": badging.stdout,
        "boundary": "Packaged launcher contract only; no device launch or gameplay proof.",
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--aapt2", type=Path, required=True)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    result = verify(args.apk, args.aapt2)
    rendered = json.dumps(result, indent=2)
    if args.output:
        args.output.write_text(rendered, encoding="utf-8")
    print(rendered)
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
