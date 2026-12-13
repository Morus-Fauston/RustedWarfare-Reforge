"""Managed task lifecycle, cross-repo v2 lock integration, cancellation, and read-only status tests."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rwre_client import RwreResearchClient, batch, index, locks


def _tree_hashes(root: Path):
    return {
        p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
        for p in sorted(root.rglob("*"))
        if p.is_file()
    }


class BatchTaskAndLockTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="rwre-batch-tasks-")
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.lock_dir = self.tmp / "locks"
        self.lock_dir.mkdir()
        self.py_root = Path(__file__).resolve().parents[1]
        self.repo_root = locks.default_repo_root()
        self.tools_dir = self.repo_root / "SimulationTest" / "tools"
        env_patch = patch.dict(os.environ, {"RWRE_WORKFLOW_LOCK_DIR": str(self.lock_dir)})
        env_patch.start()
        self.addCleanup(env_patch.stop)
        self.req_a = dict(scene="open", configuration="default", seed=11, steps=5, round=0)
        self.req_b = dict(scene="open", configuration="soft", seed=11, steps=5, round=0)
        self.plan_path = self.tmp / "plan.json"

    def test_reentry_is_limited_to_the_lease_owner_thread(self):
        from concurrent.futures import ThreadPoolExecutor

        def acquire(formal):
            with locks.managed_heavy_resources(formal=formal, wait_seconds=0, lock_dir=self.lock_dir):
                self.fail("A different thread borrowed the caller's lease")

        with ThreadPoolExecutor(max_workers=1) as executor:
            for held in (True, False):
                with locks.managed_heavy_resources(formal=held, lock_dir=self.lock_dir) as owner:
                    with locks.managed_heavy_resources(formal=held, lock_dir=self.lock_dir) as nested:
                        self.assertIs(nested, owner)
                    for requested in (True, False):
                        with self.subTest(owner=held, requested=requested):
                            with self.assertRaisesRegex(ValueError, "Resource occupied"):
                                executor.submit(acquire, requested).result(timeout=3)

    def test_wrong_build_cannot_remove_unrelated_or_successor_files(self):
        from contextlib import contextmanager

        batch._write(self.plan_path, dict(format="march/1", samples=[dict(key="a", request=self.req_a)]))
        dest = self.tmp / "new"
        original = batch._exclusive

        @contextmanager
        def handoff(root):
            try:
                with original(root) as state:
                    yield state
            finally:
                # Let the next writer finish immediately after the old lease closes.
                with original(root):
                    (dest / "successor").write_bytes(b"next")

        def mismatch(requests):
            (dest / "unrelated").write_bytes(b"keep")
            return []

        with patch.object(batch, "_exclusive", handoff), patch.object(batch, "_describe", mismatch):
            with self.assertRaisesRegex(ValueError, "Plan conflicts"):
                batch.run_task(self.plan_path, dest, lock_dir=self.lock_dir)
        self.assertEqual(b"next", (dest / "successor").read_bytes())
        self.assertEqual(b"keep", (dest / "unrelated").read_bytes())

        empty = self.tmp / "empty"
        with patch.object(batch, "_describe", return_value=[]), self.assertRaisesRegex(ValueError, "Plan conflicts"):
            batch.run_task(self.plan_path, empty, lock_dir=self.lock_dir)
        self.assertFalse(empty.exists())

    def test_task_pointer_and_task_directory_cannot_be_overwritten(self):
        root = self.tmp / "ledger"
        tasks = root / batch.TASKS_DIR_NAME
        tasks.mkdir(parents=True)
        batch._write(self.plan_path, dict(format="march/1", samples=[dict(key="a", request=self.req_a)]))
        (tasks / "detail.json").write_text("{}", encoding="utf8")
        prior = _tree_hashes(root)
        for name in ("latest", "LATEST", "Latest"):
            with self.subTest(name=name), patch.object(batch, "_describe", return_value=[]):
                with self.assertRaisesRegex(ValueError, "task_id"):
                    batch.run_task(self.plan_path, root, task_id=name, lock_dir=self.lock_dir)
                self.assertEqual(prior, _tree_hashes(root))
        for target in (tasks, tasks / "latest.json", tasks / "detail.json", tasks / "nested/db"):
            with self.subTest(target=target):
                with self.assertRaisesRegex(ValueError, "directory|task"):
                    index.rebuild_index(root, target)
                self.assertEqual(prior, _tree_hashes(root))

    def _spawn_lock_holder(self, *, formal=False):
        env = {
            **os.environ,
            "RWRE_WORKFLOW_LOCK_DIR": str(self.lock_dir),
            "PYTHONPATH": str(self.tools_dir),
        }
        code = (
            "import sys, workflow\n"
            f"with workflow.resources([workflow.HOST_HEAVY_LOCK], formal={formal!r}, wait_seconds=0):\n"
            "    print('LOCKED', flush=True)\n"
            "    sys.stdin.readline()\n"
        )
        proc = subprocess.Popen(
            [sys.executable, "-B", "-c", code],
            cwd=str(self.tools_dir),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=env,
        )
        ready = proc.stdout.readline().strip()
        if ready != "LOCKED":
            proc.kill()
            self.fail(f"Holder failed: {proc.stderr.read()}")
        return proc

    def _release_holder(self, proc):
        if proc.stdin and not proc.stdin.closed:
            try:
                proc.stdin.write("release\n")
                proc.stdin.flush()
                proc.stdin.close()
            except OSError:
                pass
        if proc.poll() is None:
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
        if proc.stdout:
            proc.stdout.close()
        if proc.stderr:
            proc.stderr.close()

    def test_same_output_directory_refuses_immediately_before_host_wait_or_jvm(self):
        batch.plan(self.plan_path, [self.req_a], lock_dir=self.lock_dir)
        dest = self.tmp / "occupied-dest"
        dest.mkdir()

        # Hold output directory lock in a separate process.
        code = (
            "import sys\n"
            "from pathlib import Path\n"
            f"sys.path.insert(0, {str(self.py_root)!r})\n"
            "from rwre_client import batch\n"
            f"with batch._exclusive(Path({str(dest)!r})):\n"
            "    print('DIR_LOCKED', flush=True)\n"
            "    sys.stdin.readline()\n"
        )
        proc = subprocess.Popen(
            [sys.executable, "-B", "-c", code],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        try:
            ready = proc.stdout.readline().strip()
            if ready != "DIR_LOCKED":
                proc.kill()
                self.fail(proc.stderr.read())

            def forbid_jvm(*args, **kwargs):
                raise AssertionError("Must not start JVM when destination directory is locked")

            started = time.monotonic()
            with patch.object(RwreResearchClient, "__init__", forbid_jvm):
                with self.assertRaises(batch.OutputDirectoryLockedError):
                    batch.run_task(self.plan_path, dest, wait_seconds=10, lock_dir=self.lock_dir)
            self.assertLess(time.monotonic() - started, 1.0)
        finally:
            self._release_holder(proc)

    def test_host_lock_queuing_formal_exclusivity_and_inproc_reentrancy(self):
        batch.plan(self.plan_path, [self.req_a], lock_dir=self.lock_dir)

        # 1. Functional lock blocks plan/run with wait_seconds=0 and blocks --formal immediately without JVM.
        holder = self._spawn_lock_holder(formal=False)
        try:
            def forbid_jvm(*args, **kwargs):
                raise AssertionError("Must not launch JVM while refused by host lock")

            with patch.object(RwreResearchClient, "__init__", forbid_jvm):
                with self.assertRaisesRegex(ValueError, "Resource occupied"):
                    batch.plan(self.tmp / "blocked-plan.json", [self.req_a], wait_seconds=0, lock_dir=self.lock_dir)
                with self.assertRaisesRegex(ValueError, "Resource occupied"):
                    batch.run_task(self.plan_path, self.tmp / "blocked-fn", wait_seconds=0, lock_dir=self.lock_dir)
                with self.assertRaisesRegex(ValueError, "never queues"):
                    batch.run_task(self.plan_path, self.tmp / "blocked-formal", formal=True, lock_dir=self.lock_dir)
        finally:
            self._release_holder(holder)

        # 2. Formal window blocks functional run immediately even with positive wait_seconds.
        formal_holder = self._spawn_lock_holder(formal=True)
        try:
            def forbid_jvm(*args, **kwargs):
                raise AssertionError("Must not launch JVM during formal window")

            started = time.monotonic()
            with patch.object(RwreResearchClient, "__init__", forbid_jvm):
                with self.assertRaisesRegex(ValueError, "formal performance"):
                    batch.run_task(self.plan_path, self.tmp / "blocked-by-formal", wait_seconds=5, lock_dir=self.lock_dir)
            self.assertLess(time.monotonic() - started, 1.0)
        finally:
            self._release_holder(formal_holder)

        # 3. Same-process parent holding heavy lock does not self-deadlock, but enforces domain/dir/mode checks.
        dest_reentrant = self.tmp / "reentrant"
        other_lock_dir = self.tmp / "other-locks"
        with locks.managed_heavy_resources(formal=False, wait_seconds=0, lock_dir=self.lock_dir) as active_lease:
            outcome = batch.run_task(self.plan_path, dest_reentrant, wait_seconds=0, lock_dir=self.lock_dir)
            self.assertEqual("completed", outcome["task"]["status"])
            with self.assertRaisesRegex(ValueError, "formal exclusive window"):
                batch.run_task(self.plan_path, self.tmp / "upgrade", formal=True, lock_dir=self.lock_dir)
            with self.assertRaisesRegex(ValueError, "Lock domain identity mismatch"):
                with locks.managed_heavy_resources(
                    formal=False, wait_seconds=0, lock_dir=self.lock_dir, expected_domain_id="wrong-domain-id"
                ):
                    pass
            with locks.managed_heavy_resources(formal=False, wait_seconds=0, lock_dir=other_lock_dir) as other_lease:
                self.assertEqual(other_lock_dir.resolve(), other_lease.directory)
                self.assertNotEqual(active_lease.domain_id, other_lease.domain_id)

        # Duplicate task_id in the same destination must be refused.
        with self.assertRaisesRegex(ValueError, "already exists"):
            batch.run_task(self.plan_path, dest_reentrant, task_id=outcome["task"]["taskId"], lock_dir=self.lock_dir)

        # 4. Standalone formal run succeeds cleanly when idle.
        dest_formal = self.tmp / "formal-ok"
        formal_out = batch.run_task(self.plan_path, dest_formal, formal=True, lock_dir=self.lock_dir)
        self.assertEqual("completed", formal_out["task"]["status"])
        self.assertEqual("formal", formal_out["task"]["mode"])
        self.assertIsNotNone(formal_out["task"]["lockAcquiredMonotonic"])
        self.assertIsNotNone(formal_out["task"]["releasedMonotonic"])
        self.assertLessEqual(formal_out["task"]["lockAcquiredMonotonic"], formal_out["task"]["releasedMonotonic"])

    def test_worker_daemon_registered_as_managed_child_and_unregistered_on_close(self):
        lock_file = self.lock_dir / "host-heavy-verification.lock"
        with locks.managed_heavy_resources(formal=False, wait_seconds=0, lock_dir=self.lock_dir):
            with RwreResearchClient(samples=True) as host:
                worker_pid = host.process.pid
                rec = json.loads(lock_file.read_text(encoding="utf-8"))
                child_pids = [c["pid"] for c in rec["childProcesses"]]
                self.assertIn(worker_pid, child_pids)
                self.assertEqual(0, rec["spawningChildren"])
            rec_after = json.loads(lock_file.read_text(encoding="utf-8"))
            self.assertEqual([], rec_after["childProcesses"])

    def test_cancel_while_waiting_does_not_revive_after_lock_release(self):
        batch.plan(self.plan_path, [self.req_a], lock_dir=self.lock_dir)
        dest = self.tmp / "wait-cancel"
        holder = self._spawn_lock_holder(formal=False)
        env = {**os.environ, "RWRE_WORKFLOW_LOCK_DIR": str(self.lock_dir)}
        waiter = subprocess.Popen(
            [
                sys.executable, "-B", "-m", "rwre_client.batch", "run",
                str(self.plan_path), str(dest),
                "--lock-wait-seconds", "30", "--task-id", "wait-cancel-01",
            ],
            cwd=str(self.py_root),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=env,
        )
        try:
            # Wait until the waiter registers its waiting_resource task record.
            task_file = dest / ".rwre_tasks" / "wait-cancel-01.json"
            deadline = time.monotonic() + 10.0
            while time.monotonic() < deadline and not task_file.is_file():
                time.sleep(0.05)
            self.assertTrue(task_file.is_file(), "Waiter never wrote task record")

            cancel_receipt = batch.request_cancel(dest, task_id="wait-cancel-01")
            self.assertTrue(cancel_receipt["cancelRequested"])

            rc = waiter.wait(timeout=10)
            self.assertEqual(2, rc, waiter.stderr.read())
        finally:
            self._release_holder(holder)
            if waiter.poll() is None:
                waiter.kill()
                waiter.wait(timeout=5)
            if waiter.stdout:
                waiter.stdout.close()
            if waiter.stderr:
                waiter.stderr.close()

        # Verify task ended cancelled with zero executed attempts and no samples run.
        status = batch.read_status(dest, task_id="wait-cancel-01")
        self.assertEqual("cancelled", status["task"]["status"])
        self.assertEqual("cancelled_while_waiting", status["task"]["reason"])
        self.assertEqual(0, status["task"]["executedAttempts"])
        self.assertFalse((dest / "samples").exists())

    def test_cancel_at_sample_boundary_resumes_without_reexecuting_complete_and_isolates_peer_dir(self):
        batch.plan(self.plan_path, [self.req_a, self.req_b], lock_dir=self.lock_dir)
        dest_a = self.tmp / "boundary-a"
        dest_b = self.tmp / "peer-b"
        batch.run_task(self.plan_path, dest_b, task_id="peer-task", lock_dir=self.lock_dir)
        peer_hashes_before = _tree_hashes(dest_b)

        real_attempt = batch._attempt
        cancel_triggered = {"done": False}

        def attempt_then_cancel(folder, sample, number):
            res = real_attempt(folder, sample, number)
            if not cancel_triggered["done"]:
                cancel_triggered["done"] = True
                batch.request_cancel(dest_a, task_id="boundary-task-1")
            return res

        with patch.object(batch, "_attempt", side_effect=attempt_then_cancel):
            first = batch.run_task(self.plan_path, dest_a, task_id="boundary-task-1", lock_dir=self.lock_dir)

        self.assertEqual("cancelled", first["task"]["status"])
        self.assertEqual("cancelled_at_sample_boundary", first["task"]["reason"])
        self.assertEqual(1, first["task"]["executedAttempts"])
        self.assertEqual(1, first["task"]["completedCount"])
        self.assertEqual(1, first["task"]["notRunCount"])
        # Peer directory untouched by cancel of dest_a.
        self.assertEqual(peer_hashes_before, _tree_hashes(dest_b))

        # Resume executes only the remaining not-run sample; completed sample is never re-executed.
        resumed = batch.run_task(self.plan_path, dest_a, task_id="boundary-task-2", lock_dir=self.lock_dir)
        self.assertEqual("completed", resumed["task"]["status"])
        self.assertEqual(1, resumed["task"]["skippedCompleteCount"])
        self.assertEqual(1, resumed["task"]["executedAttempts"])
        self.assertEqual(2, resumed["task"]["completedCount"])
        self.assertEqual([1, 1], [len(r["attempts"]) for r in resumed["results"]])

        # Offline SQLite index stays consistent with resumed ledger.
        idx = index.rebuild_index(dest_a, self.tmp / "resumed.sqlite")
        self.assertEqual(2, idx["completeCount"])

    def test_readonly_status_and_resources_zero_jvm_zero_lock_zero_mutation_and_sanitized(self):
        batch.plan(self.plan_path, [self.req_a], lock_dir=self.lock_dir)
        dest = self.tmp / "readonly-dest"
        batch.run_task(self.plan_path, dest, task_id="ro-task", lock_dir=self.lock_dir)
        before_hashes = _tree_hashes(dest)

        # Even while a formal exclusive window is occupied, read-only status & resources must succeed with zero JVM.
        formal_holder = self._spawn_lock_holder(formal=True)
        try:
            def forbid_jvm(*args, **kwargs):
                raise AssertionError("Read-only status/resources must never start JVM")

            with patch.object(RwreResearchClient, "__init__", forbid_jvm):
                st = batch.read_status(dest, task_id="ro-task")
                res = batch.read_resources(lock_dir=self.lock_dir)

            self.assertEqual("completed", st["task"]["status"])
            self.assertEqual({"complete": 1}, st["ledger"]["statusCounts"])
            self.assertFalse(st["liveWriterDetected"])
            self.assertEqual("occupied", res["formalWindow"]["state"])

            # Sanitization check: status & resources contain zero host path and zero peer PID.
            res_json = json.dumps(res, sort_keys=True)
            st_json = json.dumps(st, sort_keys=True)
            self.assertNotIn(str(formal_holder.pid), res_json)
            self.assertNotIn(str(self.lock_dir), res_json)
            self.assertNotIn(str(dest), st_json)
            self.assertNotIn(str(formal_holder.pid), st_json)

            # CLI status & resources work strictly read-only.
            env = {**os.environ, "RWRE_WORKFLOW_LOCK_DIR": str(self.lock_dir)}
            c_st = subprocess.run(
                [sys.executable, "-B", "-m", "rwre_client.batch", "status", str(dest)],
                cwd=str(self.py_root), capture_output=True, text=True, timeout=15, env=env,
            )
            self.assertEqual(0, c_st.returncode, c_st.stderr)
            c_res = subprocess.run(
                [sys.executable, "-B", "-m", "rwre_client.batch", "resources"],
                cwd=str(self.py_root), capture_output=True, text=True, timeout=15, env=env,
            )
            self.assertEqual(0, c_res.returncode, c_res.stderr)
            self.assertEqual("occupied", json.loads(c_res.stdout)["formalWindow"]["state"])
        finally:
            self._release_holder(formal_holder)

        # Directory bytes 100% unchanged before and after all read-only queries.
        self.assertEqual(before_hashes, _tree_hashes(dest))

    def test_two_concurrent_batch_processes_serialize_with_zero_overlap_and_zero_leak(self):
        secret_plan_a = self.tmp / "PLAN_ALPHA_SECRET_5512.json"
        secret_plan_b = self.tmp / "PLAN_BETA_SECRET_6623.json"
        batch.plan(secret_plan_a, [self.req_a], lock_dir=self.lock_dir)
        batch.plan(secret_plan_b, [self.req_b], lock_dir=self.lock_dir)
        dest_a = self.tmp / "OUT_ALPHA_SECRET_5512"
        dest_b = self.tmp / "OUT_BETA_SECRET_6623"
        env = {**os.environ, "RWRE_WORKFLOW_LOCK_DIR": str(self.lock_dir)}

        p_a = subprocess.Popen(
            [
                sys.executable, "-B", "-m", "rwre_client.batch", "run",
                str(secret_plan_a), str(dest_a), "--lock-wait-seconds", "60", "--task-id", "queue-a",
            ],
            cwd=str(self.py_root), stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env,
        )
        # Wait until A actually holds the host lock so B is guaranteed to contend and queue.
        deadline = time.monotonic() + 15.0
        while time.monotonic() < deadline:
            st_a = (dest_a / ".rwre_tasks" / "queue-a.json")
            if st_a.is_file() and json.loads(st_a.read_text(encoding="utf-8")).get("lockAcquiredMonotonic") is not None:
                break
            time.sleep(0.05)
        p_b = subprocess.Popen(
            [
                sys.executable, "-B", "-m", "rwre_client.batch", "run",
                str(secret_plan_b), str(dest_b), "--lock-wait-seconds", "60", "--task-id", "queue-b",
            ],
            cwd=str(self.py_root), stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env,
        )
        try:
            out_a, err_a = p_a.communicate(timeout=90)
            out_b, err_b = p_b.communicate(timeout=90)
        finally:
            for p in (p_a, p_b):
                if p.poll() is None:
                    p.kill()
                    p.wait(timeout=5)
        self.assertEqual(0, p_a.returncode, err_a)
        self.assertEqual(0, p_b.returncode, err_b)

        task_a = batch.read_status(dest_a, task_id="queue-a")["task"]
        task_b = batch.read_status(dest_b, task_id="queue-b")["task"]
        self.assertEqual("completed", task_a["status"])
        self.assertEqual("completed", task_b["status"])
        self.assertEqual(1, task_a["executedAttempts"])
        self.assertEqual(1, task_b["executedAttempts"])
        # Held lock windows must be strictly non-overlapping on the same host monotonic clock.
        self.assertIsNotNone(task_a["executionEndedMonotonic"])
        self.assertLessEqual(task_a["executionEndedMonotonic"], task_b["lockAcquiredMonotonic"])
        # Peer stderr must not leak opposite plan/output secret names.
        self.assertNotIn("ALPHA_SECRET_5512", err_b)
        self.assertNotIn("BETA_SECRET_6623", err_a)

    def test_keyboard_interrupt_marks_task_failed_and_terminal_for_cancel(self):
        batch.plan(self.plan_path, [self.req_a], lock_dir=self.lock_dir)
        dest = self.tmp / "kb-interrupt"
        real_sample = RwreResearchClient.sample

        def interrupt_on_exec(worker, **req):
            if worker.sample_output:
                raise KeyboardInterrupt("simulated ctrl-c")
            return real_sample(worker, **req)

        with patch.object(RwreResearchClient, "sample", interrupt_on_exec):
            with self.assertRaises(KeyboardInterrupt):
                batch.run_task(self.plan_path, dest, task_id="kb-task-1", lock_dir=self.lock_dir)

        st = batch.read_status(dest, task_id="kb-task-1")
        self.assertEqual("failed", st["task"]["status"])
        self.assertIn("KeyboardInterrupt", st["task"]["reason"])
        self.assertIsNotNone(st["task"]["finishedUnix"])
        cancel_res = batch.request_cancel(dest, task_id="kb-task-1")
        self.assertTrue(cancel_res["alreadyTerminal"])
        self.assertFalse(cancel_res["cancelRequested"])


if __name__ == "__main__":
    unittest.main()
