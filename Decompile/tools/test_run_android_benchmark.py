"""Offline host contract. Never use a connected device."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import sys
sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_android_benchmark as bench


class BenchmarkTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name)
        self.calls = []
        self.ready = False

    def adb(self, *args, **kwargs):
        self.calls.append(args)
        if args == ("devices",):
            return "List of devices attached\nunit\tdevice\n"
        if "dumpsys" in args:
            return f"versionName={bench.version()}\n"
        if "start" in args:
            self.run_id = args[args.index("runId")+1]
            self.fps = int(args[args.index("fps")+1])
            return "Starting: Intent"
        if "cat" in args:
            if not self.ready:
                self.ready = True
                return ""
            return json.dumps(dict(runId=self.run_id, ok=True))
        if "pull" in args:
            self.assertTrue(args[-2].endswith(self.run_id + ".zip"))
            with zipfile.ZipFile(args[-1], "w") as z:
                z.writestr("match.rwrereplay", b"test")
                z.writestr("environment.json", json.dumps(dict(scene="public", fps=self.fps, seed=12345,
                    target=6000, step=6003, startStep=600, elapsedNs=11341309824, steadyRate=7.94, thermalStatus=None, processors=8,
                    deviceModel="Xiaomi Pad 8 Pro", socModel="Qualcomm SM8750-AB", osVersion="Android 16 (API 36)",
                    version=bench.version())))
                z.writestr("hotspot-summary.json", json.dumps(dict(frameWorkMs=dict(p50=4, p95=9, p99=13),
                    pacing=dict(lastStepIndex=6003), renderCalls=dict(p50=99), resources=dict(gcCountDelta=None))))
        return "Success"

    def run_batch(self, *extra):
        with patch.object(bench, "adb", self.adb), patch.object(bench.time, "sleep"):
            return bench.main(["--output", str(self.out), *extra])

    def test_two_runs_poll_and_collect_without_install(self):
        self.assertEqual(0, self.run_batch("--fps", "60", "120"))
        self.assertEqual(2, len(list(self.out.glob("*.zip"))))
        report = (self.out/"summary.md").read_text("utf8")
        for value in ("7.94", "Xiaomi Pad 8 Pro", "Qualcomm SM8750-AB", "Android 16 (API 36)"):
            self.assertIn(value, report)
        self.assertFalse(any("install" in a for a in self.calls))
        self.assertEqual(3, sum("cat" in a for a in self.calls))
        self.assertEqual([60, 120], [int(a[a.index("fps")+1]) for a in self.calls if "start" in a])

    def test_reject_inconsistent_speed(self):
        self.assertEqual(0, self.run_batch())
        target = next(self.out.glob("*.zip"))
        with zipfile.ZipFile(target) as source:
            entries = {key: source.read(key) for key in source.namelist()}
        env = json.loads(entries["environment.json"])
        env["elapsedNs"] *= 2
        entries["environment.json"] = json.dumps(env).encode()
        with zipfile.ZipFile(target, "w") as dest:
            for key, data in entries.items():
                dest.writestr(key, data)
        with self.assertRaises(ValueError):
            bench.summarize(target, "public", 60, 12345, 6000)

    def test_explicit_install_once(self):
        apk = self.out/"app.apk"
        apk.touch()
        self.assertEqual(0, self.run_batch("--install-apk", str(apk), "--fps", "60", "120"))
        self.assertEqual(1, sum("install" in a for a in self.calls))

    def test_dry_run_has_no_side_effects(self):
        self.assertEqual(0, self.run_batch("--dry-run", "--install-apk", "missing.apk"))
        self.assertFalse(self.calls)

    def test_no_device_and_wrong_version(self):
        for value in ("", "bad"):
            with patch.object(bench, "adb", side_effect=[value and "unit\tdevice", value]) as call:
                self.assertNotEqual(0, bench.main([]))
                self.assertLessEqual(call.call_count, 2)

    def test_timeout_and_stale_receipt(self):
        with patch.object(bench, "adb", return_value='{"runId":"other","ok":true}'):
            with self.assertRaises(ValueError):
                bench.wait_for_run("unit", "a"*32, 3)
        with patch.object(bench.time, "monotonic", side_effect=[0, 4]):
            with self.assertRaises(TimeoutError):
                bench.wait_for_run("unit", "a"*32, 3)


if __name__ == "__main__":
    unittest.main()
