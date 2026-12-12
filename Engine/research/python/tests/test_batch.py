"""Exercise real host samples, including interruption and damaged attempt history."""
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rwre_client import RwreResearchClient
from rwre_client.batch import plan, run, read_record


class BatchTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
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
