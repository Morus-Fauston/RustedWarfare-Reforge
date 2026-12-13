"""Exercise real host samples, including interruption and damaged attempt history."""
import gzip
import hashlib
import json
import os
import shutil
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rwre_client import RwreResearchClient, batch
from rwre_client.batch import plan, run, read_record
from rwre_client.paired import compare, distribution


class BatchTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.lock_dir = self.root / "locks"
        env_patch = patch.dict(os.environ, {"RWRE_WORKFLOW_LOCK_DIR": str(self.lock_dir)})
        env_patch.start()
        self.addCleanup(env_patch.stop)
        self.request = dict(scene="open", seed=19, configuration="default", steps=5, round=0)
        self.plan = self.root / "plan.json"
        self.results = self.root / "out"

    def test_interruption_retry_and_replay(self):
        plan(self.plan, [self.request, dict(self.request, round=1)])
        entries = read_record(self.plan)["samples"]
        a, b = (s["key"] for s in entries)
        self.assertNotEqual(a, b)
        sample = RwreResearchClient.sample

        def interrupt(worker, **request):
            if worker.sample_output and request["round"] == 1:
                raise KeyboardInterrupt()
            return sample(worker, **request)

        with patch.object(RwreResearchClient, "sample", interrupt), self.assertRaises(KeyboardInterrupt):
            run(self.plan, self.results)

        def fail(worker, **request):
            if worker.sample_output:
                raise RuntimeError("stopped")
            return sample(worker, **request)

        with patch.object(RwreResearchClient, "sample", fail):
            result = run(self.plan, self.results)
        self.assertEqual(["complete", "failed"], [s["status"] for s in result])
        self.assertEqual(result, run(self.plan, self.results))
        self.assertEqual(["interrupted", "failed"], [t["status"] for t in result[1]["attempts"]])
        final = run(self.plan, self.results, retry={b})
        self.assertEqual([1, 3], [len(s["attempts"]) for s in final])
        self.assertEqual(["complete", "complete"], [s["status"] for s in final])
        self.assertEqual(final, run(self.plan, self.results))
        replay, = run(self.plan, self.root / "again", only=b)
        self.assertEqual(final[1]["final"], replay["final"])
        with self.assertRaises(ValueError):
            run(self.plan, self.results, retry={a})
        with self.assertRaises(ValueError):
            run(self.plan, self.results, only="missing")
        trace = next(self.results.rglob("match-0.jsonl.gz"))
        trace.write_bytes(trace.read_bytes()[:-1])
        with self.assertRaises(ValueError):
            run(self.plan, self.results)

    def test_generator_reusing_one_request(self):
        def requests():
            for seed in (11, 23):
                self.request["seed"] = seed
                yield self.request

        entries = plan(self.plan, requests())
        samples = read_record(self.plan)["samples"]
        self.assertEqual([11, 23], [s["request"]["seed"] for s in samples])
        self.assertEqual([11, 23], [s["input"]["effective"]["seed"] for s in samples])
        replay, = run(self.plan, self.results, only=entries[0]["key"])
        self.assertEqual("complete", replay["status"])
        self.assertEqual(11, replay["request"]["seed"])

    def test_conflicts_and_incomplete_marker(self):
        with self.assertRaises(ValueError):
            plan(self.plan, [self.request] * 2)
        plan(self.plan, [self.request])
        run(self.plan, self.results)
        other = self.root / "different.json"
        plan(other, [dict(self.request, seed=20)])
        with self.assertRaises(ValueError):
            run(other, self.results)
        marker = next(self.results.rglob("end.json"))
        marker.write_text("{", encoding="utf8")
        with self.assertRaises(ValueError):
            run(self.plan, self.results)
        data = json.loads(self.plan.read_bytes())
        data["samples"][0]["request"]["steps"] += 1
        self.plan.write_text(json.dumps(data), encoding="utf8")
        with self.assertRaises(ValueError):
            run(self.plan, self.root / "copy")

    def test_rejects_old_format_wrong_build_bad_checksum_and_missing_artifacts(self):
        plan(self.plan, [self.request])
        base_doc = read_record(self.plan)

        # 1. Valid checksum but unsupported legacy format must be refused before creating destination.
        legacy_plan = self.root / "legacy-plan.json"
        batch._write(legacy_plan, dict(format="march/0", samples=base_doc["samples"]))
        legacy_dest = self.root / "legacy-out"
        with self.assertRaisesRegex(ValueError, "Plan conflicts"):
            run(legacy_plan, legacy_dest)
        self.assertFalse(legacy_dest.exists())

        # 2. Valid checksum and march/1 format but wrong build identity must be refused cleanly.
        wrong_build_doc = json.loads(json.dumps(base_doc))
        wrong_build_doc["samples"][0]["input"]["effective"]["gitSha"] = "0" * 40
        wrong_build_doc["samples"][0]["key"] = batch._key(wrong_build_doc["samples"][0]["input"])
        wrong_build_plan = self.root / "wrong-build-plan.json"
        batch._write(wrong_build_plan, wrong_build_doc)
        wrong_build_dest = self.root / "wrong-build-out"
        with self.assertRaisesRegex(ValueError, "Plan conflicts"):
            run(wrong_build_plan, wrong_build_dest)
        self.assertFalse(wrong_build_dest.exists())

        # 3. Valid JSON with tampered checksum in start.json / end.json must be refused.
        run(self.plan, self.results)
        attempt_dir = self.results / "samples/000000/000001"
        for marker_name in ("start.json", "end.json"):
            marker_path = attempt_dir / marker_name
            original = marker_path.read_bytes()
            tampered = json.loads(original)
            tampered["checksum"] = "0" * 64
            marker_path.write_text(json.dumps(tampered), encoding="utf8")
            try:
                with self.assertRaisesRegex(ValueError, "Invalid record"):
                    run(self.plan, self.results)
            finally:
                marker_path.write_bytes(original)

        # 4. Missing any required result artifact must be refused on resume.
        result_dir = attempt_dir / "result"
        for artifact_name in ("ExperimentManifest.json", "match-0.jsonl.gz", "metrics.jsonl", "summary.csv"):
            artifact_path = result_dir / artifact_name
            backup = self.root / f"backup-{artifact_name}"
            artifact_path.rename(backup)
            try:
                with self.assertRaises(FileNotFoundError):
                    run(self.plan, self.results)
            finally:
                backup.rename(artifact_path)


class PairedResultsTest(unittest.TestCase):
    def test_paired_reduction_checks_history_and_trace_before_counting(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        env_patch = patch.dict(os.environ, {"RWRE_WORKFLOW_LOCK_DIR": str(Path(tmp.name) / "locks")})
        env_patch.start()
        self.addCleanup(env_patch.stop)
        spec = Path(tmp.name) / "plan.json"
        root = Path(tmp.name) / "samples"
        requests = [dict(scene="open", configuration=c, seed=s, steps=4, round=0)
                    for c in ("default", "delegate") for s in (23, 11)]
        keys = plan(spec, requests)
        retry = keys[-1]["key"]
        execute = batch._execute

        def time_out(sample, folder):
            if sample["key"] == retry:
                raise TimeoutError("no result")
            return execute(sample, folder)

        with patch.object(batch, "_execute", time_out):
            run(spec, root)
        partial = compare(root, "default", "delegate")
        group, = partial["groups"]
        self.assertEqual((1, 1), (group["paired"], group["missing"]))
        self.assertEqual("timeout", partial["rows"][0]["right"]["status"])
        run(spec, root, retry={retry})
        full = compare(root, "default", "delegate")
        self.assertEqual([11, 23], [x["seed"] for x in full["rows"]])
        self.assertEqual(["policy"], full["factors"])
        self.assertEqual(0, full["rows"][0]["delta"]["arrivalEvents"])
        self.assertIsNone(full["rows"][0]["delta"]["firstArrival"])
        self.assertEqual(["timeout", "complete"], full["rows"][0]["right"]["history"])
        group, = full["groups"]
        self.assertEqual((2, 0), (group["paired"], group["missing"]))
        self.assertEqual(0, group["metrics"]["arrivedUnits"]["delta"]["p95"])
        self.assertEqual(2, group["metrics"]["firstArrival"]["left"]["censored"])
        self.assertEqual(0, group["metrics"]["firstArrival"]["delta"]["n"])
        self.assertIsNone(group["metrics"]["firstArrival"]["delta"]["p50"])
        self.assertNotIn("forwardTrips", group["metrics"])
        with self.assertRaises(ValueError):
            compare(root, "default", "default")

        attempts = root / "samples/000003"
        attempts.rename(root / "hold")
        group, = compare(root, "default", "delegate")["groups"]
        self.assertEqual((1, 1), (group["paired"], group["missing"]))
        (root / "hold").rename(attempts)
        duplicate = attempts / "000003"
        shutil.copytree(attempts / "000002", duplicate)
        with self.assertRaises(ValueError):
            compare(root, "default", "delegate")
        duplicate.rename(root / "duplicate")

        # Even a ledger with recomputed file checksums must not accept other units.
        marker = attempts / "000002/end.json"
        result = marker.parent / "result"
        trace = result / "match-0.jsonl.gz"
        original = trace.read_bytes()
        trace.write_bytes(original[:-4])
        with self.assertRaises(ValueError):
            compare(root, "default", "delegate")
        trace.write_bytes(original)
        lines = gzip.decompress(original).splitlines(keepends=True)
        header, footer = json.loads(lines[0]), json.loads(lines[-1])
        header["units"] = "seconds"
        body = json.dumps(header).encode() + b"\n" + b"".join(lines[1:-1])
        footer["sha256"] = hashlib.sha256(body + footer["finalObservation"].encode()).hexdigest()
        trace.write_bytes(gzip.compress(body + json.dumps(footer).encode() + b"\n"))
        entry = read_record(marker)
        marker.rename(root / "original-end.json")
        batch._write(marker, dict(entry, files=batch._artifacts(result)))
        with self.assertRaisesRegex(ValueError, "units"):
            compare(root, "default", "delegate")

    def test_conflicting_inputs_and_duplicate_plan_slots(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        env_patch = patch.dict(os.environ, {"RWRE_WORKFLOW_LOCK_DIR": str(Path(tmp.name) / "locks")})
        env_patch.start()
        self.addCleanup(env_patch.stop)
        base = Path(tmp.name)
        spec = base / "plan.json"
        req = dict(scene="gates", seed=7, steps=3, round=1)
        plan(spec, [dict(req, configuration=c) for c in ("default", "soft")])
        a, b = read_record(spec)["samples"]

        def read(name, samples):
            root = base / name
            (root / "samples").mkdir(parents=True)
            batch._write(root / "plan.json", dict(format="march/1", samples=samples))
            return compare(root, "default", "soft")

        item, = read("missing", [a])["rows"]
        self.assertEqual("not-run", item["left"]["status"])
        self.assertEqual("not-planned", item["right"]["status"])
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            read("duplicate", [a, b, a])
        b["input"]["effective"]["gitSha"] = "other"
        b["key"] = batch._key(b["input"])
        with self.assertRaisesRegex(ValueError, "Undeclared"):
            read("changed", [a, b])

    def test_nearest_rank_on_paired_differences(self):
        self.assertEqual(dict(n=4, censored=1, p50=-2, p95=5, p99=5),
                         distribution([None, -2, 5, 0, -10]))
