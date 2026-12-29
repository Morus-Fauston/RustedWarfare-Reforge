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


ABIS = ("armeabi-v7a", "arm64-v8a", "x86", "x86_64")


def resource_icons(aapt2: Path, apk: Path, badging: str, entries: set[str]) -> dict:
    # AGP optimizes physical resource filenames. Resolve logical names through resources.arsc.
    dump = subprocess.run([str(aapt2), "dump", "resources", str(apk)], capture_output=True,
                          text=True, encoding="utf8", errors="replace", check=True, timeout=120).stdout
    icons = {}
    current = None
    for line in dump.splitlines():
        if line.strip().startswith(("resource ", "type ")):
            current = None
            match = re.search(r"resource 0x[0-9a-f]+ ((?:mipmap|drawable)/ic_launcher\w*)", line)
            if match:
                current = match.group(1)
        if current:
            match = re.search(r"\(([^)]*)\) \(file\) (res/\S+)", line)
            if match and match.group(2) in entries:
                qualifier = match.group(1).split('-')[0]
                icons[current, qualifier] = match.group(2)
    adaptive = all(icons.get((folder.split('-')[0] + '/' + Path(name).stem,
                              'anydpi' if folder.startswith('mipmap') else ''), '').endswith('.xml')
                   for folder, name in EXPECTED_ADAPTIVE_XMLS)
    legacy = all(icons.get(('mipmap/' + Path(name).stem, density), '').endswith('.png')
                 for density in EXPECTED_MIPMAP_DENSITIES for name in EXPECTED_MIPMAP_NAMES)
    launcher = {path for (key, _), path in icons.items() if key == 'mipmap/ic_launcher'}
    paths = set(re.findall(r"^application-icon[^:]*:'([^']+)'", badging, re.M))
    if not adaptive or not legacy or not paths or not paths.issubset(launcher):
        raise ValueError('Official launcher icons missing from the packaged resource table')
    return icons


def verify_signature(apk: Path, aapt2: Path, optimized: bool) -> str:
    result = subprocess.run([
        "java", "-jar", str(aapt2.parent / "lib/apksigner.jar"), "verify", "--verbose", "--print-certs", str(apk),
    ], capture_output=True, text=True, encoding="utf8", errors="replace", check=True, timeout=120)
    for version in (("v2", "v3") if optimized else ("v2",)):
        if not re.search(rf"^Verified using {version} scheme .*: true\s*$", result.stdout, re.M):
            raise ValueError("APK signature missing " + version)
    hashes = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$", result.stdout, re.M)
    if len(hashes) != 1:
        raise ValueError("Expected one verified signing identity")
    return hashes[0].lower()


def verify_variant(apk: Path, aapt2: Path, variant: str):
    xml = subprocess.run([str(aapt2), "dump", "xmltree", str(apk), "--file", "AndroidManifest.xml"],
                         capture_output=True, text=True, encoding="utf8", errors="replace", check=True, timeout=120).stdout
    def enabled(attr, body):
        return bool(re.search(rf":{attr}\([^)]*\)=(?:true|0xffffffff)\s*$", body, re.M))

    if "E: application" not in xml or enabled("debuggable", xml) != (variant == "debug"):
        raise ValueError("Unexpected debuggable manifest state")
    application = xml.split("E: application", 1)[1].split("E:", 1)[0]
    if not enabled("isGame", application) or not re.search(
            r":appCategory\([^)]*\)=(?:0|0x0+|game)\s*$", application, re.M):
        raise ValueError("Expected application game category and isGame=true")
    _, tag, attrs = xml.partition("E: profileable")
    attrs = attrs.split("E:", 1)[0]
    if bool(tag) != (variant == "profileable") or (tag and not (enabled("shell", attrs) and enabled("enabled", attrs))):
        raise ValueError("Unexpected shell profiling state")


def verify_delivery(apk: Path, aapt2: Path, variant: str, abi: str | None, private: bool) -> dict:
    import importlib.util
    path = Path(__file__).resolve().parents[2] / "verify_release.py"
    spec = importlib.util.spec_from_file_location("verify_release", path)
    release = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(release)
    optimized = variant != "debug"
    verify_variant(apk, aapt2, variant)
    certificate = verify_signature(apk, aapt2, optimized)
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)) or archive.testzip() is not None:
            raise ValueError("Corrupt or duplicate APK entries")
        actual = {n.split('/')[1] for n in names if n.startswith('lib/') and n.endswith('.so')}
        if actual != ({abi} if abi else set(ABIS)):
            raise ValueError(f"Wrong ABI set {actual}")
        for suffix in ("zip", "sha256"):
            if ("assets/bundled-original-visuals." + suffix in names) != private:
                raise ValueError("Unexpected private assets")
        required = ("fonts/JetBrainsMono-Regular.ttf", "fonts/NotoSansSC-Bold.otf", "fonts/NotoSansSC-Regular.otf",
                    "assets/licenses/OFL-1.1-JetBrainsMono.txt", "assets/licenses/OFL-1.1-NotoSansSC.txt",
                    "com/badlogic/gdx/utils/lsans-15.fnt", "com/badlogic/gdx/utils/lsans-15.png",
                    "assets/licenses/Apache-2.0.txt", "assets/licenses/THIRD-PARTY-NOTICES.txt")
        if any(not archive.getinfo(name).file_size for name in required):
            raise ValueError("Empty font or license")
        sounds = [name for name in names if name.startswith("sounds/") and name.endswith(".wav")]
        if len(sounds) < 36 or any(not archive.read(name).startswith(b"RIFF") for name in sounds):
            raise ValueError("Missing packaged sound")
    classes = release.check_archive(apk, release.fixture_classes(), "apk", optimized=optimized)
    return {"certificateSha256": certificate, "variant": variant, "classes": classes,
            "gameCategory": True, "reflectionPoolConstructors": len(release.POOL_CLASSES) if optimized else None,
            "abis": sorted(actual), "r8AndBaseline": optimized}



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


def clean_package_paths(archive: zipfile.ZipFile) -> bool:
    # Binary Android XML also stores strings as UTF-16.
    forbidden = re.compile(rb"TestLab|\.scratch|Docs[\\/]|46[3]48|\.codex[\\/]|RustedWarfare-Reforge-P\d+|[DEF]:[\\/]SteamLibrary")
    for info in archive.infolist():
        if forbidden.search(info.filename.encode("utf-8")):
            return False
        if "manifest" in info.filename.lower() and forbidden.search(archive.read(info).replace(b"\0", b"")):
            return False
    return True


def verify(apk: Path, aapt2: Path, repo_root: Path | None = None, *,
           variant: str = "release", abi: str | None = None, private: bool = False) -> dict:
    delivery = verify_delivery(apk, aapt2, variant, abi, private)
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

        icons = resource_icons(aapt2, apk, badging.stdout, entries)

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
            "clean_package_paths": clean_package_paths(archive),
            "owned_sandbox_assets": all(
                f"assets/p001/sandbox-inputs/{phase}/{asset}" in entries
                for phase in ("P001-移动沙盒输入", "P002-知识沙盒输入")
                for asset in ("maps/p001-controlled.tmx", "assets/ground.png", "assets/rock.png", "assets/unit.png")
            ),
            "no_original_sandbox_assets": not any("/Rusted Warfare/" in entry or entry.endswith("/game-lib.jar")
                                                   for entry in entries),
            "official_launcher_icon_badging": bool(icons),
            "official_adaptive_and_monochrome_icons": bool(icons),
            "official_legacy_mipmap_icons": bool(icons),
            "zero_original_protected_hash_collisions": len(protected_hashes) >= 700 and len(collisions) == 0,
        }
        for abi in delivery["abis"]:
            checks[f"native_{abi}"] = f"lib/{abi}/libgdx.so" in entries
    return {
        "delivery": delivery,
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
    parser.add_argument("--variant", choices=("debug", "release", "profileable"), default="release")
    parser.add_argument("--abi", choices=ABIS)
    parser.add_argument("--private", action="store_true")
    args = parser.parse_args()
    result = verify(args.apk, args.aapt2, variant=args.variant, abi=args.abi, private=args.private)
    rendered = json.dumps(result, indent=2)
    if args.output:
        args.output.write_text(rendered, encoding="utf-8")
    print(rendered)
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
