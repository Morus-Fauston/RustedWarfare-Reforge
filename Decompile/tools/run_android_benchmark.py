"""Collect bounded, serial cross-sea runs. Installation requires explicit opt-in."""
import argparse
import json
import math
from pathlib import Path
import re
import subprocess
import sys
import time
import uuid
from zipfile import ZipFile, BadZipFile

PACKAGE = "com.rustedwarfare.reforge.android"
REMOTE = f"/sdcard/Android/data/{PACKAGE}/files/diagnostics"


def version():
    src = Path(__file__).resolve().parents[2] / "Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client"
    text = (src / "ReforgeVersion.kt").read_text("utf8")
    return re.search(r'DISPLAY_VERSION: String = "v([\d.]+)"', text)[1]


def adb(*args, timeout=10, polling=False):
    result = subprocess.run(["adb", *map(str, args)], capture_output=True, timeout=timeout,
                            text=True, errors="replace")
    if result.returncode:
        if polling and "No such file" in result.stderr + result.stdout:
            return ""
        raise RuntimeError(result.stderr or result.stdout or "adb failed")
    return result.stdout


def device(serial):
    found = [row.split()[0] for row in adb("devices").splitlines() if row.split()[1:] == ["device"]]
    if serial is not None:
        found = [item for item in found if item == serial]
    if len(found) != 1:
        raise RuntimeError("Connect one authorized device or specify --serial")
    return found[0]


def command(scene, fps, seed, steps, key):
    return ["shell", "am", "start", "-n", PACKAGE + "/.Benchmark", "-a", PACKAGE + ".BENCHMARK",
            "--es", "runId", key, "--es", "scene", scene, "--ei", "fps", str(fps),
            "--el", "seed", str(seed), "--ei", "steps", str(steps)]


def wait_for_run(serial, key, timeout):
    end = time.monotonic() + timeout
    while (remaining := end - time.monotonic()) > 0:
        response = adb("-s", serial, "shell", "cat", f"{REMOTE}/{key}.json",
                       timeout=min(10, remaining), polling=True)
        if response.strip():
            receipt = json.loads(response)
            if not isinstance(receipt, dict) or receipt.get("runId") != key or receipt.get("ok") is not True:
                raise ValueError("Benchmark failed or mismatched receipt. Check the mounted map and return to menu.")
            return
        time.sleep(min(1, remaining))
    raise TimeoutError("Timed out waiting for benchmark receipt")


def number(value):
    if type(value) not in (int, float) or not math.isfinite(value) or value < 0:
        raise ValueError("Invalid measurement")
    return str(round(value, 3))


def summarize(path, scene, fps, seed, steps):
    with ZipFile(path) as z:
        if sorted(z.namelist()) != ["environment.json", "hotspot-summary.json", "match.rwrereplay"]:
            raise ValueError("Unexpected bundle contents")
        for entry in z.infolist():
            limit = 134217728 if entry.filename == "match.rwrereplay" else 4194304
            if not 0 < entry.file_size <= limit:
                raise ValueError("Invalid entry size")
        if z.testzip():
            raise ValueError("Damaged bundle")
        env = json.loads(z.read("environment.json"))
        summary = json.loads(z.read("hotspot-summary.json"))
    if (env["version"], env["scene"], env["fps"], env["seed"], env["target"]) != (
            version(), scene, fps, seed, steps):
        raise ValueError("Wrong benchmark configuration")
    step = env["step"]
    if step != summary["pacing"]["lastStepIndex"] or not steps <= step < steps + 12:
        raise ValueError("Incomplete recording")
    start, elapsed = env["startStep"], env["elapsedNs"]
    if not 600 <= start < 612 or not elapsed > 0 or not math.isclose(
            env["steadyRate"], (step - start) * 1e9 / (60 * elapsed), rel_tol=1e-6):
        raise ValueError("Inconsistent measurement window")
    frame = summary["frameWorkMs"]
    stats = [step, env["steadyRate"], frame["p50"], frame["p95"], frame["p99"],
             summary["renderCalls"]["p50"], summary["resources"]["gcCountDelta"],
             env["processors"], env["thermalStatus"]]
    def hardware(key):
        value = env.get(key)
        if not isinstance(value, str) or not value.strip():
            return "n/a"
        return re.sub(r"[^\w .()+,:/-]", " ", " ".join(value.split())[:96]).strip() or "n/a"

    details = " | ".join(hardware(k) for k in ("osVersion", "deviceModel", "socModel"))
    return f"| {scene} | {fps or 'native'} | " + " | ".join(
        "n/a" if v is None and i in (6, 8) else number(v) for i, v in enumerate(stats)) + f" | {details} |"


def run(args):
    runs = [(s, f, uuid.uuid4().hex) for s in args.scene for f in args.fps]
    def seed_for(scene):
        return args.seed if args.seed is not None else (73 if scene == "shore" else 12345)

    if args.dry_run:
        for s, f, key in runs:
            print("adb", *command(s, f, seed_for(s), args.steps, key))
        return
    serial = device(args.serial)
    if args.install_apk:
        apk = args.install_apk.resolve(strict=True)
        if apk.suffix.lower() != ".apk" or not apk.is_file():
            raise ValueError("Expected APK file")
        if "Success" not in adb("-s", serial, "install", "-r", apk, timeout=180):
            raise RuntimeError("Installation not confirmed")
    info = adb("-s", serial, "shell", "dumpsys", "package", PACKAGE)
    if version() not in re.findall(r"^\s*versionName=(\S+)", info, re.M):
        raise ValueError(f"Install the matching package {version()} before running")
    out = args.output
    out.mkdir(exist_ok=True, parents=True)
    rows = ["| Scene | FPS | Step | Speed × | P50 ms | P95 ms | P99 ms | Calls P50 | GC Δ | CPUs | Thermal | OS | Device | SoC |",
            "|" + "---|" * 14]
    for scene, fps, key in runs:
        response = adb("-s", serial, *command(scene, fps, seed_for(scene), args.steps, key))
        if "Error:" in response or "Exception" in response:
            raise RuntimeError(response)
        wait_for_run(serial, key, args.timeout)
        target = out / f"{key}.zip"
        adb("-s", serial, "pull", f"{REMOTE}/{key}.zip", target, timeout=90)
        rows.append(summarize(target, scene, fps, seed_for(scene), args.steps))
        print(key, rows[-1])
        (out/"summary.md").write_text("\n".join(rows) + "\n", encoding="utf8")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--install-apk", type=Path)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--scene", choices=["public", "shore"], nargs="+", default=["public"])
    parser.add_argument("--fps", type=int, choices=[30, 60, 120, 0], nargs="+", default=[60], help="0 = native")
    parser.add_argument("--steps", type=int, default=6000)
    parser.add_argument("--seed", type=int, help="Default 12345 (public) or 73 (shore)")
    parser.add_argument("--timeout", type=int, default=180)
    parser.add_argument("--output", type=Path, default=Path.home()/"rwre-benchmarks"/uuid.uuid4().hex)
    args = parser.parse_args(argv)
    if not (1200 <= args.steps <= 60000 and (args.seed is None or 0 <= args.seed <= 2147483647) and 1 <= args.timeout <= 3600):
        parser.error("Expected 1200..60000 steps, nonnegative 31-bit seed and 1..3600 seconds")
    try:
        run(args)
        return 0
    except (OSError, ValueError, KeyError, TypeError, RuntimeError, BadZipFile, subprocess.TimeoutExpired) as err:
        print(err, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
