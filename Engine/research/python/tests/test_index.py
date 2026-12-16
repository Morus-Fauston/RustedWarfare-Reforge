"""Offline SQLite derived index rebuild, parity, fault isolation, and live-writer tests."""
import hashlib
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rwre_client import RwreResearchClient, batch, index, paired


def _tree_hashes(root: Path):
    return {
        p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
        for p in sorted(root.rglob("*"))
        if p.is_file()
    }


def _normalize_paired(doc):
    copied = json.loads(json.dumps(doc, sort_keys=True))
    copied.pop("batchId", None)
    return copied


class OfflineIndexTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._shared_tmp = tempfile.TemporaryDirectory(prefix="rwre-index-fixture-")
        cls.fixture_root = Path(cls._shared_tmp.name)
        cls._lock_env = patch.dict(os.environ, {"RWRE_WORKFLOW_LOCK_DIR": str(cls.fixture_root / "locks")})
        cls._lock_env.start()
        cls.plan_path = cls.fixture_root / "plan.json"
        cls.batch_dir = cls.fixture_root / "results"
        requests = [
            dict(scene=scene, configuration=cfg, seed=seed, steps=6, round=0)
            for scene in ("open", "gates")
            for cfg in ("default", "soft")
            for seed in (11, 23)
        ]
        batch.plan(cls.plan_path, requests)
        batch.run(cls.plan_path, cls.batch_dir)
        cls.plan_doc = batch.read_record(cls.plan_path)
        cls.current_build = {
            "gitSha": cls.plan_doc["samples"][0]["input"]["effective"]["gitSha"],
            "coreClasses": cls.plan_doc["samples"][0]["input"]["effective"]["coreClasses"],
            "researchClasses": cls.plan_doc["samples"][0]["input"]["effective"]["researchClasses"],
            "contentSha256": cls.plan_doc["samples"][0]["input"]["contentSha256"],
        }

    @classmethod
    def tearDownClass(cls):
        cls._lock_env.stop()
        cls._shared_tmp.cleanup()

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="rwre-index-case-")
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)

    def _copy_fixture(self, name="copy"):
        dest = self.tmp / name
        shutil.copytree(self.batch_dir, dest)
        return dest

    def test_legacy_database_rejected_and_archive_is_filterable(self):
        other = self._copy_fixture()
        for manifest in other.glob("samples/*/*/result/ExperimentManifest.json"):
            manifest.write_text(json.dumps(dict(json.loads(manifest.read_bytes()), engineVersion="v9.8.7")), "utf8")
            end = manifest.parent.parent / "end.json"
            entry = batch.read_record(end)
            end.unlink()
            batch._write(end, dict(entry, files=batch._artifacts(manifest.parent)))
        db = self.tmp / "versions.sqlite"
        for audit in (False, True):
            index.rebuild_index([self.batch_dir, other], db, audit=audit)
            self.assertEqual(8, index.query_summary(db, engine_version="v9.8.7")["completeCount"])
            with self.assertRaises(ValueError):
                index.paired_summary(db, "default", "soft")
        for sql in ("UPDATE meta SET value='1' WHERE key='schema_version'",
                    "UPDATE samples SET engine_version='one context per match, close in finally'"):
            index.rebuild_index(self.batch_dir, db)
            conn = sqlite3.connect(db)
            try:
                conn.execute(sql)
                conn.commit()
            finally:
                conn.close()
            for fn in (index.dump_snapshot, index.query_summary, lambda p: index.paired_summary(p, "default", "soft")):
                with self.assertRaisesRegex(ValueError, "rebuild"):
                    fn(db)

    def test_manifest_version_is_distinct_from_release_and_mixed_builds_are_rejected(self):
        source = self._copy_fixture()
        db = self.tmp / "manifest.sqlite"
        slot = source / "samples/000000/000001"
        path = slot / "result/ExperimentManifest.json"
        original = json.loads(path.read_bytes())
        before = _tree_hashes(source)
        sample = index.rebuild_index(source, db)["samples"][0]
        self.assertEqual(original["engineVersion"], sample["engine_version"])
        self.assertNotEqual(self.plan_doc["samples"][0]["input"]["release"], sample["engine_version"])
        self.assertEqual(original["gitSha"], sample["git_sha"])
        self.assertRegex(sample["git_sha"], "^[0-9a-f]{40}$")
        self.assertEqual(before, _tree_hashes(source))
        prior = db.read_bytes()
        for field, value in (("gitSha", None), ("gitSha", "ab123456"), ("gitSha", "1" * 40),
                             ("engineVersion", None), ("engineVersion", "  "), ("engineVersion", "v9.8.7")):
            with self.subTest(field=field, value=value):
                changed = dict(original)
                if value is None:
                    del changed[field]
                else:
                    changed[field] = value
                path.write_text(json.dumps(changed), encoding="utf8")
                end = slot / "end.json"
                entry = batch.read_record(end)
                end.unlink()
                batch._write(end, dict(entry, files=batch._artifacts(slot / "result")))
                hashes = _tree_hashes(source)
                with self.assertRaisesRegex(ValueError, field):
                    index.rebuild_index(source, db)
                with self.assertRaisesRegex(ValueError, field):
                    paired.compare(source, "default", "soft")
                self.assertEqual(prior, db.read_bytes())
                self.assertEqual(hashes, _tree_hashes(source))


    def test_idempotent_rebuild_no_jvm_no_mutation_and_paired_parity(self):
        source = self._copy_fixture("source")
        before = _tree_hashes(source)
        db1 = self.tmp / "index-a.sqlite"
        db2 = self.tmp / "nested/index-b.sqlite"

        def forbid_jvm(*args, **kwargs):
            raise AssertionError("Offline index must never start ResearchWorkerDaemon")

        with patch.object(RwreResearchClient, "__init__", forbid_jvm):
            summary1 = index.rebuild_index(source, db1)
            snap1 = index.dump_snapshot(db1)

            self.assertEqual(8, summary1["sampleCount"])
            self.assertEqual(8, summary1["completeCount"])
            self.assertEqual("unverified", summary1["plans"][0]["build_verification_mode"])
            self.assertTrue(all(s["build_match_status"] == "unverified" for s in summary1["samples"]))

            # Delete SQLite and rebuild to same path & alternate path; snapshots must match 100%.
            db1.unlink()
            index.rebuild_index(source, db1)
            snap2 = index.dump_snapshot(db1)
            index.rebuild_index(source, db2)
            snap3 = index.dump_snapshot(db2)
            self.assertEqual(snap1, snap2)
            self.assertEqual(snap1, snap3)

            # Verify exact field-for-field parity against rwre_client.paired.
            from_disk = _normalize_paired(paired.compare(source, "default", "soft"))
            from_db = _normalize_paired(index.paired_summary(db1, "default", "soft"))
            self.assertEqual(from_disk, from_db)

            # Deleting index files leaves source archive untouched and usable by batch/paired.
            db1.unlink()
            db2.unlink()
            self.assertEqual(before, _tree_hashes(source))

        resumed = batch.run(self.plan_path, source)
        self.assertEqual(8, len(resumed))
        self.assertTrue(all(r["status"] == "complete" and len(r["attempts"]) == 1 for r in resumed))
        self.assertEqual(from_disk, _normalize_paired(paired.compare(source, "default", "soft")))

    def test_expected_build_verification_and_db_path_guard(self):
        source = self._copy_fixture("build-check")
        db = self.tmp / "verified.sqlite"
        summary = index.rebuild_index(source, db, expected_build=self.current_build)
        self.assertEqual("verified", summary["plans"][0]["build_verification_mode"])
        self.assertTrue(all(s["build_match_status"] == "matched" for s in summary["samples"]))

        with self.assertRaisesRegex(ValueError, "non-empty"):
            index.rebuild_index(source, db, expected_build={})
        with self.assertRaisesRegex(ValueError, "Unsupported expected build"):
            index.rebuild_index(source, db, expected_build={"unknownField": "x"})
        with self.assertRaisesRegex(ValueError, "inside samples/"):
            index.rebuild_index(source, source / "samples/bad.sqlite")
        with self.assertRaisesRegex(ValueError, "ledger file"):
            index.rebuild_index(source, source / "plan.json")
        with self.assertRaisesRegex(ValueError, "must not be a directory"):
            index.rebuild_index(source, source)

    def test_paired_summary_rejects_duplicate_slot_undeclared_difference_and_plan_anomalies(self):
        # 1. Duplicate (scene, seed, round, configuration) slot with same group_identity but distinct sample_key
        dup_root = self.tmp / "dup-slot"
        (dup_root / "samples").mkdir(parents=True)
        a_sample = json.loads(json.dumps(self.plan_doc["samples"][0]))
        b_sample = json.loads(json.dumps(self.plan_doc["samples"][0]))
        b_sample["input"]["sceneSha256"] = "2" * 64
        b_sample["key"] = batch._key(b_sample["input"])
        batch._write(dup_root / "plan.json", dict(format="march/1", samples=[a_sample, b_sample]))
        dup_db = self.tmp / "dup.sqlite"
        index.rebuild_index(dup_root, dup_db)
        with self.assertRaisesRegex(ValueError, "Duplicate sample in pair"):
            index.paired_summary(dup_db, "default", "soft")

        # 2. Same scene, valid keys, different gitSha (undeclared input difference)
        diff_root = self.tmp / "undeclared-diff"
        (diff_root / "samples").mkdir(parents=True)
        s0 = json.loads(json.dumps(self.plan_doc["samples"][0]))  # open default 11
        s2 = json.loads(json.dumps(self.plan_doc["samples"][2]))  # open soft 11
        s2["input"]["effective"]["gitSha"] = "1" * 40
        s2["key"] = batch._key(s2["input"])
        batch._write(diff_root / "plan.json", dict(format="march/1", samples=[s0, s2]))
        diff_db = self.tmp / "diff.sqlite"
        index.rebuild_index(diff_root, diff_db)
        with self.assertRaisesRegex(ValueError, "Undeclared input difference in open"):
            index.paired_summary(diff_db, "default", "soft")

        # 3. Audit-mode batch with unexpected samples/ directory cannot be silently paired
        anom_root = self._copy_fixture("plan-anom")
        (anom_root / "samples/unexpected").mkdir()
        anom_db = self.tmp / "anom.sqlite"
        index.rebuild_index(anom_root, anom_db, audit=True)
        with self.assertRaisesRegex(ValueError, "plan-level anomalies"):
            index.paired_summary(anom_db, "default", "soft")

    def test_non_directory_slot_missing_start_and_altered_units_isolated(self):
        import gzip

        # 1. samples/000000 is a regular file instead of directory
        file_slot = self._copy_fixture("file-slot")
        shutil.rmtree(file_slot / "samples/000000")
        (file_slot / "samples/000000").write_text("not a dir", encoding="utf-8")
        db_file_slot = self.tmp / "file-slot.sqlite"
        with self.assertRaisesRegex(ValueError, "not a directory"):
            index.rebuild_index(file_slot, db_file_slot, audit=False)
        audit_fs = index.rebuild_index(file_slot, db_file_slot, audit=True)
        row0, = [s for s in audit_fs["samples"] if s["slot_index"] == 0]
        self.assertEqual("invalid", row0["status"])
        self.assertIsNone(row0["effective_attempt"])

        # 2. Missing start.json while end.json exists
        no_start = self._copy_fixture("no-start")
        (no_start / "samples/000000/000001/start.json").unlink()
        db_no_start = self.tmp / "no-start.sqlite"
        with self.assertRaisesRegex(ValueError, "Missing start.json"):
            index.rebuild_index(no_start, db_no_start, audit=False)
        audit_ns = index.rebuild_index(no_start, db_no_start, audit=True)
        row0_ns, = [s for s in audit_ns["samples"] if s["slot_index"] == 0]
        self.assertEqual("invalid", row0_ns["status"])

        # 3. Altered trace header units with recomputed footer and end.json file checksums
        bad_units = self._copy_fixture("bad-units")
        attempt_dir = bad_units / "samples/000000/000001"
        result_dir = attempt_dir / "result"
        trace_p = result_dir / "match-0.jsonl.gz"
        lines = gzip.decompress(trace_p.read_bytes()).splitlines(keepends=True)
        header, footer = json.loads(lines[0]), json.loads(lines[-1])
        header["units"] = "seconds"
        body = json.dumps(header).encode() + b"\n" + b"".join(lines[1:-1])
        footer["sha256"] = hashlib.sha256(body + footer["finalObservation"].encode()).hexdigest()
        trace_p.write_bytes(gzip.compress(body + json.dumps(footer).encode() + b"\n"))
        end_p = attempt_dir / "end.json"
        end_data = batch.read_record(end_p)
        end_p.unlink()
        batch._write(end_p, dict(end_data, files=batch._artifacts(result_dir)))
        db_units = self.tmp / "bad-units.sqlite"
        with self.assertRaisesRegex(ValueError, "Unexpected trace units"):
            index.rebuild_index(bad_units, db_units, audit=False)
        audit_bu = index.rebuild_index(bad_units, db_units, audit=True)
        row0_bu, = [s for s in audit_bu["samples"] if s["slot_index"] == 0]
        self.assertEqual("invalid", row0_bu["status"])
        self.assertIsNone(row0_bu["effective_attempt"])

    def test_mid_scan_live_writer_reprobe_prevents_interrupted_misclassification(self):
        dest = self._copy_fixture("toctou-live")
        (dest / "samples/000000/000001/end.json").unlink()
        # Simulate initial scan seeing no live writer, then a writer acquiring batch.lock before missing end.json is classified.
        probe_sequence = iter([False, True])
        with patch.object(index, "_probe_batch_lock_active", side_effect=lambda _root: next(probe_sequence)):
            summary = index.rebuild_index(dest, self.tmp / "toctou.sqlite")
        self.assertEqual(1, summary["plans"][0]["live_writer_detected"])
        slot0, = [s for s in summary["samples"] if s["slot_index"] == 0]
        self.assertEqual("in_progress", slot0["status"])
        self.assertIsNone(slot0["effective_attempt"])

    def test_cli_rejects_empty_expected_build_and_blank_git_sha(self):
        source = self._copy_fixture("cli-empty-build")
        db = self.tmp / "cli-empty.sqlite"
        empty_json = self.tmp / "empty.json"
        empty_json.write_text("{}", encoding="utf-8")
        py_root = Path(__file__).resolve().parents[1]

        r1 = subprocess.run(
            [sys.executable, "-B", "-m", "rwre_client.index", "rebuild", str(source),
             "--db", str(db), "--expected-build", str(empty_json)],
            cwd=py_root, capture_output=True, text=True, timeout=30,
        )
        self.assertNotEqual(0, r1.returncode)
        self.assertIn("non-empty", r1.stderr)
        self.assertFalse(db.exists())

        r2 = subprocess.run(
            [sys.executable, "-B", "-m", "rwre_client.index", "rebuild", str(source),
             "--db", str(db), "--expected-git-sha", "   "],
            cwd=py_root, capture_output=True, text=True, timeout=30,
        )
        self.assertNotEqual(0, r2.returncode)
        self.assertIn("non-empty", r2.stderr)
        self.assertFalse(db.exists())

    def test_interrupted_failed_timeout_and_retry_counts_success_once(self):
        dest = self.tmp / "retry-batch"
        req_a = dict(scene="open", configuration="default", seed=11, steps=5, round=0)
        req_b = dict(scene="open", configuration="soft", seed=11, steps=5, round=0)
        plan_file = self.tmp / "retry-plan.json"
        keys = batch.plan(plan_file, [req_a, req_b])
        key_b = keys[1]["key"]

        real_sample = RwreResearchClient.sample

        def interrupt_b(worker, **req):
            if worker.sample_output and req["configuration"] == "soft":
                raise KeyboardInterrupt()
            return real_sample(worker, **req)

        with patch.object(RwreResearchClient, "sample", interrupt_b), self.assertRaises(KeyboardInterrupt):
            batch.run(plan_file, dest)

        def fail_b(worker, **req):
            if worker.sample_output and req["configuration"] == "soft":
                raise RuntimeError("injected failure")
            return real_sample(worker, **req)

        with patch.object(RwreResearchClient, "sample", fail_b):
            batch.run(plan_file, dest)

        # Before retry: sample B has [interrupted, failed] and 0 effective completion.
        db = self.tmp / "retry.sqlite"
        mid = index.rebuild_index(dest, db)
        self.assertEqual(1, mid["completeCount"])
        self.assertEqual({"complete": 1, "failed": 1}, mid["statusCounts"])
        b_attempts = [a for a in mid["attempts"] if a["sample_key"] == key_b]
        self.assertEqual(["interrupted", "failed"], [a["status"] for a in b_attempts])

        # Inject a timeout attempt via retry to confirm explicit timeout classification vs ordinary failure.
        def timeout_b(worker, **req):
            if worker.sample_output and req["configuration"] == "soft":
                raise TimeoutError("step timed out")
            return real_sample(worker, **req)

        with patch.object(RwreResearchClient, "sample", timeout_b):
            batch.run(plan_file, dest, retry={key_b})

        mid_timeout = index.rebuild_index(dest, db)
        self.assertEqual({"complete": 1, "timeout": 1}, mid_timeout["statusCounts"])
        b_attempts = [a for a in mid_timeout["attempts"] if a["sample_key"] == key_b]
        self.assertEqual(["interrupted", "failed", "timeout"], [a["status"] for a in b_attempts])

        # Explicit retry succeeds: all 4 attempts remain queryable, effective success counted exactly once.
        batch.run(plan_file, dest, retry={key_b})
        final = index.rebuild_index(dest, db)
        self.assertEqual(2, final["completeCount"])
        self.assertEqual({"complete": 2}, final["statusCounts"])
        b_attempts = [a for a in final["attempts"] if a["sample_key"] == key_b]
        self.assertEqual(["interrupted", "failed", "timeout", "complete"], [a["status"] for a in b_attempts])
        b_eff, = [s for s in final["samples"] if s["sample_key"] == key_b]
        self.assertEqual(4, b_eff["effective_attempt"])
        self.assertEqual(4, b_eff["attempt_count"])
        self.assertEqual(
            _normalize_paired(paired.compare(dest, "default", "soft")),
            _normalize_paired(index.paired_summary(db, "default", "soft")),
        )

    def test_fault_isolation_strict_preserves_prior_db_and_audit_marks_invalid(self):
        # Create a valid existing index first to verify atomic replacement protection on strict failures.
        good = self._copy_fixture("good")
        db = self.tmp / "protected.sqlite"
        index.rebuild_index(good, db)
        original_db_bytes = db.read_bytes()

        # Case 1: Extra attempt directory after a successful attempt.
        extra_attempt = self._copy_fixture("extra-attempt")
        shutil.copytree(extra_attempt / "samples/000000/000001", extra_attempt / "samples/000000/000002")

        # Case 2: Truncated/corrupt end.json.
        bad_end = self._copy_fixture("bad-end")
        (bad_end / "samples/000000/000001/end.json").write_text("{truncated", encoding="utf-8")

        # Case 3: Result artifact bytes altered (hash mismatch against end.json.files).
        bad_artifact = self._copy_fixture("bad-artifact")
        trace_p = bad_artifact / "samples/000000/000001/result/match-0.jsonl.gz"
        trace_p.write_bytes(trace_p.read_bytes()[:-2])

        # Case 4: ExperimentManifest input disagrees with plan.json (even if end.json file hashes updated).
        bad_manifest = self._copy_fixture("bad-manifest")
        attempt_dir = bad_manifest / "samples/000000/000001"
        manifest_p = attempt_dir / "result/ExperimentManifest.json"
        manifest_data = json.loads(manifest_p.read_text(encoding="utf-8"))
        manifest_data["matchInputs"] = []
        manifest_p.write_text(json.dumps(manifest_data), encoding="utf-8")
        end_p = attempt_dir / "end.json"
        end_data = batch.read_record(end_p)
        end_p.unlink()
        batch._write(end_p, dict(end_data, files=batch._artifacts(attempt_dir / "result")))

        # Case 5: Expected build identity mismatch (wrong gitSha).
        wrong_build = dict(self.current_build, gitSha="0" * 40)

        cases = [
            ("extra-attempt", extra_attempt, None, "Attempt after success"),
            ("bad-end", bad_end, None, "Invalid 000001/end.json"),
            ("bad-artifact", bad_artifact, None, "Changed artifacts"),
            ("bad-manifest", bad_manifest, None, "Executed inputs differ"),
            ("wrong-build", good, wrong_build, "Build identity mismatch"),
        ]
        for label, target_root, exp_build, pattern in cases:
            with self.subTest(case=label):
                with self.assertRaisesRegex(ValueError, pattern):
                    index.rebuild_index(target_root, db, expected_build=exp_build, audit=False)
                # Prior valid DB remains byte-for-byte intact and no temp file leaks.
                self.assertEqual(original_db_bytes, db.read_bytes())
                self.assertEqual([], list(db.parent.glob(".rwre-index-*.tmp")))

                # Audit mode isolates the damaged sample(s) as invalid and never admits them as complete.
                audit_db = self.tmp / f"audit-{label}.sqlite"
                audit_summary = index.rebuild_index(target_root, audit_db, expected_build=exp_build, audit=True)
                if label == "wrong-build":
                    self.assertEqual(0, audit_summary["completeCount"])
                    self.assertEqual({"invalid": 8}, audit_summary["statusCounts"])
                else:
                    self.assertEqual(7, audit_summary["completeCount"])
                    self.assertEqual({"complete": 7, "invalid": 1}, audit_summary["statusCounts"])
                    bad_row, = [s for s in audit_summary["samples"] if s["slot_index"] == 0]
                    self.assertEqual("invalid", bad_row["status"])
                    self.assertIsNone(bad_row["effective_attempt"])
                    self.assertIn(pattern, bad_row["anomaly_reason"])

    def test_live_writer_distinguished_from_interrupted_without_mutating_lock(self):
        dest = self._copy_fixture("live-writer")
        # Remove end.json from slot 0 attempt 1 to simulate an active attempt without completion marker.
        (dest / "samples/000000/000001/end.json").unlink()
        lock_file = dest / "batch.lock"
        lock_before = lock_file.read_bytes() if lock_file.exists() else None

        holder_code = (
            "import sys, time\n"
            "from pathlib import Path\n"
            f"sys.path.insert(0, {str(Path(__file__).resolve().parents[1])!r})\n"
            "from rwre_client import batch\n"
            f"with batch._exclusive(Path({str(dest)!r})):\n"
            "    print('LOCKED', flush=True)\n"
            "    sys.stdin.readline()\n"
        )
        proc = subprocess.Popen(
            [sys.executable, "-B", "-c", holder_code],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        try:
            ready = proc.stdout.readline().strip()
            if ready != "LOCKED":
                proc.kill()
                self.fail(f"Lock holder failed to acquire lock: {proc.stderr.read()}")
            db_live = self.tmp / "live.sqlite"
            live_summary = index.rebuild_index(dest, db_live)
            self.assertEqual(1, live_summary["plans"][0]["live_writer_detected"])
            slot0, = [s for s in live_summary["samples"] if s["slot_index"] == 0]
            self.assertEqual("in_progress", slot0["status"])
            self.assertIsNone(slot0["effective_attempt"])
        finally:
            if proc.stdin and not proc.stdin.closed:
                proc.stdin.write("release\n")
                proc.stdin.flush()
                proc.stdin.close()
            proc.wait(timeout=10)
            if proc.stdout:
                proc.stdout.close()
            if proc.stderr:
                proc.stderr.close()

        if lock_before is not None:
            self.assertEqual(lock_before, lock_file.read_bytes())
        db_after = self.tmp / "after.sqlite"
        after_summary = index.rebuild_index(dest, db_after)
        self.assertEqual(0, after_summary["plans"][0]["live_writer_detected"])
        slot0_after, = [s for s in after_summary["samples"] if s["slot_index"] == 0]
        self.assertEqual("interrupted", slot0_after["status"])

    def test_multi_batch_isolation_prevents_cross_run_overwrite(self):
        run_a = self._copy_fixture("run-a")
        run_b = self._copy_fixture("run-b")
        # Make run_b partial (remove slot 0 attempt folder) so the two runs differ while sharing plan_key.
        shutil.rmtree(run_b / "samples/000000")

        db = self.tmp / "multi.sqlite"
        summary = index.rebuild_index([run_a, run_b], db, batch_ids=["task-alpha", "task-beta"])
        self.assertEqual(2, len(summary["plans"]))
        self.assertEqual(16, summary["sampleCount"])
        self.assertEqual(15, summary["completeCount"])

        alpha = index.query_summary(db, batch_id="task-alpha")
        beta = index.query_summary(db, batch_id="task-beta")
        self.assertEqual({"complete": 8}, alpha["statusCounts"])
        self.assertEqual({"complete": 7, "not-run": 1}, beta["statusCounts"])

        with self.assertRaisesRegex(ValueError, "multiple batches"):
            index.paired_summary(db, "default", "soft")
        alpha_paired = index.paired_summary(db, "default", "soft", batch_id="task-alpha")
        beta_paired = index.paired_summary(db, "default", "soft", batch_id="task-beta")
        self.assertEqual([2, 2], [g["paired"] for g in alpha_paired["groups"]])
        self.assertEqual([2, 1], [g["paired"] for g in beta_paired["groups"]])

    def test_cli_rebuild_dump_query_and_paired(self):
        source = self._copy_fixture("cli-src")
        db = self.tmp / "cli.sqlite"
        py_root = Path(__file__).resolve().parents[1]

        def invoke(*args):
            proc = subprocess.run(
                [sys.executable, "-B", "-m", "rwre_client.index", *args],
                cwd=py_root,
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(0, proc.returncode, proc.stderr)
            return json.loads(proc.stdout)

        rebuilt = invoke("rebuild", str(source), "--db", str(db), "--expected-git-sha", self.current_build["gitSha"])
        self.assertEqual(8, rebuilt["completeCount"])
        self.assertEqual("verified", rebuilt["plans"][0]["build_verification_mode"])
        dumped = invoke("dump", "--db", str(db))
        self.assertEqual(8, len(dumped["effective_results"]))
        queried = invoke("query", "--db", str(db), "--scene", "gates", "--configuration", "soft")
        self.assertEqual(2, queried["sampleCount"])
        paired_cli = invoke("paired", "--db", str(db), "default", "soft")
        self.assertEqual(
            _normalize_paired(paired.compare(source, "default", "soft")),
            _normalize_paired(paired_cli),
        )


if __name__ == "__main__":
    unittest.main()
