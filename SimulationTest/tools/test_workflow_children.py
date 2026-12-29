"""Host integration checks for the public workflow/process and receipt boundary."""
import unittest
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch
import workflow


class ChildLifecycleTest(unittest.TestCase):
    def test_v2_orphan_live_child_blocks_takeover_until_child_exits(self):
        import os
        import time
        with tempfile.TemporaryDirectory(prefix='rw-v2-orphan-') as temp:
            lock_root = Path(temp) / 'locks'
            child_env = {**os.environ, workflow.LOCK_DIR_ENV: str(lock_root)}

            # Parent acquires lock, spawns a short-lived managed child registered in lock file,
            # prints child PID, then gets killed abruptly while child stays alive ~1.2s.
            parent_code = (
                'import json, subprocess, sys, time, workflow\n'
                'with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0) as lease:\n'
                '    lease.begin_child_spawn()\n'
                '    child = subprocess.Popen([sys.executable, "-B", "-c", "import time; time.sleep(2.2)"])\n'
                '    lease.register_child(child.pid)\n'
                '    lease.end_child_spawn()\n'
                '    print(json.dumps({"parent": workflow.os.getpid(), "child": child.pid}), flush=True)\n'
                '    time.sleep(10)\n'
            )
            parent = subprocess.Popen(
                [sys.executable, '-B', '-c', parent_code],
                cwd=Path(workflow.__file__).parent,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                env=child_env,
            )
            child_pid = None
            try:
                ready = parent.stdout.readline().strip()
                if not ready:
                    parent.kill()
                    self.fail(parent.stderr.read())
                info = json.loads(ready)
                child_pid = info['child']

                # Abruptly kill parent while child is still alive.
                parent.kill()
                parent.wait(timeout=5)

                # Immediately check status & contention: orphan live child must block takeover.
                status = workflow.inspect_resource_status(lock_dir=lock_root)
                self.assertEqual('occupied', status['hostHeavy']['state'])
                self.assertEqual('orphan_children_active', status['hostHeavy']['reason'])

                with self.assertRaisesRegex(ValueError, 'Resource occupied: host:heavy-verification'):
                    with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0, lock_dir=lock_root):
                        self.fail('Must not reclaim lock while registered child process is alive')

                # Waiting caller blocks until child finishes, then reclaims cleanly.
                t0 = time.monotonic()
                with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=6, lock_dir=lock_root):
                    acquired_after = time.monotonic() - t0
                self.assertGreaterEqual(acquired_after, 0.3)
                self.assertEqual('dead', workflow.probe_process_state(child_pid))
            finally:
                if parent.poll() is None:
                    parent.kill()
                    parent.wait(timeout=5)
                if parent.stdout:
                    parent.stdout.close()
                if parent.stderr:
                    parent.stderr.close()
                if child_pid is not None and workflow.probe_process_state(child_pid) == 'alive':
                    deadline = time.monotonic() + 5.0
                    while time.monotonic() < deadline and workflow.probe_process_state(child_pid) == 'alive':
                        time.sleep(0.05)

    def test_aborted_owner_retains_registered_children_until_exit(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            child = subprocess.Popen([sys.executable, '-c', 'import sys;sys.stdin.read()'], stdin=subprocess.PIPE)
            try:
                with self.assertRaises(KeyboardInterrupt):
                    with workflow.resources([workflow.HOST_HEAVY_LOCK], lock_dir=directory) as lease:
                        lease.register_child(child.pid)
                        raise KeyboardInterrupt()
                status = workflow.inspect_resource_status(lock_dir=directory)
                self.assertEqual('orphan_children_active', status['hostHeavy']['reason'])
                for formal in (False, True):
                    with self.assertRaisesRegex(ValueError, 'Resource occupied'):
                        with workflow.resources([workflow.HOST_HEAVY_LOCK], formal=formal, lock_dir=directory):
                            self.fail('Live child lost its reservation')
            finally:
                child.stdin.close()
                child.wait(timeout=10)
            with workflow.resources([workflow.HOST_HEAVY_LOCK], formal=True, lock_dir=directory):
                self.assertEqual('occupied', workflow.inspect_resource_status(lock_dir=directory)['hostHeavy']['state'])

    def test_v2_unverifiable_liveness_spawn_window_concurrent_cleanup_and_cancel_race(self):
        import os
        import time
        with tempfile.TemporaryDirectory(prefix='rw-v2-races-') as temp:
            lock_root = Path(temp) / 'locks'
            workflow.lock_domain_identity(lock_dir=lock_root)
            lock_file = lock_root / 'host-heavy-verification.lock'

            # 1. Unverifiable liveness ('unknown') is never treated as dead.
            rec_unknown = {
                'lockProtocolVersion': 2,
                'resource': workflow.HOST_HEAVY_LOCK,
                'mode': 'functional',
                'pid': 424242,
                'processCreateTime': 111,
                'childProcesses': [],
                'holderTag': 'unk01',
                'startedUnix': time.time(),
            }
            with patch.object(workflow, '_probe_process_state_raw', return_value=('unknown', None)):
                occupied, reason = workflow.evaluate_lock_record(rec_unknown)
                self.assertTrue(occupied)
                self.assertEqual('owner_unverifiable', reason)

            # 2. Real parent killed between begin_child_spawn and register_child is protected by spawn_window_active.
            spawn_env = {**os.environ, workflow.LOCK_DIR_ENV: str(lock_root)}
            stop = Path(temp) / 'stop'
            worker = (
                'from pathlib import Path;import time\n'
                'deadline=time.monotonic()+10\n'
                f'while not Path({str(stop)!r}).exists() and time.monotonic()<deadline:time.sleep(.02)'
            )
            spawn_parent_code = (
                'import time, workflow, subprocess, sys\n'
                'with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0) as lease:\n'
                '    lease.begin_child_spawn()\n'
                f'    child=subprocess.Popen([sys.executable,"-c",{worker!r}],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)\n'
                '    print(child.pid, flush=True)\n'
                '    time.sleep(10)\n'
            )
            spawn_parent = subprocess.Popen(
                [sys.executable, '-B', '-c', spawn_parent_code],
                cwd=Path(workflow.__file__).parent,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                env=spawn_env,
            )
            try:
                ready = spawn_parent.stdout.readline().strip()
                if not ready.isdigit():
                    spawn_parent.kill()
                    self.fail(spawn_parent.stderr.read())
                spawn_parent.kill()
                spawn_parent.wait(timeout=5)
                spawn_status = workflow.inspect_resource_status(lock_dir=lock_root)
                self.assertEqual('occupied', spawn_status['hostHeavy']['state'])
                self.assertEqual('spawn_window_active', spawn_status['hostHeavy']['reason'])
                with self.assertRaisesRegex(ValueError, 'incomplete child registration'):
                    with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0, lock_dir=lock_root):
                        self.fail('Must not take over lock during active spawn window')
                # Age alone cannot prove that a child with no recorded PID has exited.
                old_ts = time.time() - 60
                for lf in (lock_file, *lock_root.glob('functional-*.lease')):
                    os.utime(lf, (old_ts, old_ts))
                    with self.assertRaisesRegex(ValueError, "verify process exit"):
                        workflow._try_cleanup_orphan_lock(lf)
                self.assertIsNotNone(workflow.process_create_time(int(ready)))
            finally:
                stop.touch()
                if ready.isdigit():
                    deadline = time.monotonic() + 12
                    while workflow.process_create_time(int(ready)) is not None and time.monotonic() < deadline:
                        time.sleep(.02)
                    self.assertIsNone(workflow.process_create_time(int(ready)))
                if spawn_parent.poll() is None:
                    spawn_parent.kill()
                    spawn_parent.wait(timeout=5)
                if spawn_parent.stdout:
                    spawn_parent.stdout.close()
                if spawn_parent.stderr:
                    spawn_parent.stderr.close()

            # 3. Concurrent cleanup under guard must NEVER move or unlink a new live owner's lock.
            lock_root = Path(temp) / "cleanup"
            workflow.lock_domain_identity(lock_dir=lock_root)
            lock_file = lock_root / "host-heavy-verification.lock"
            dead_rec = dict(rec_unknown, pid=99999997, holderTag='dead-tag')
            live_rec = dict(
                rec_unknown,
                pid=os.getpid(),
                processCreateTime=workflow.process_create_time(os.getpid()),
                holderTag='live-new-owner',
            )
            lock_file.write_text(json.dumps(dead_rec), encoding='utf-8')
            real_guard = workflow._acquire_cleanup_guard
            swapped = {'done': False}

            def racing_guard(guard_path, holder_tag):
                acquired = real_guard(guard_path, holder_tag)
                if acquired and not swapped['done']:
                    swapped['done'] = True
                    # Simulate a new live owner replacing lock_file right before guard re-check.
                    lock_file.write_text(json.dumps(live_rec), encoding='utf-8')
                return acquired

            with patch.object(workflow, '_acquire_cleanup_guard', side_effect=racing_guard):
                cleaned = workflow._try_cleanup_orphan_lock(lock_file)
            self.assertFalse(cleaned)
            self.assertTrue(lock_file.is_file())
            self.assertEqual('live-new-owner', json.loads(lock_file.read_text(encoding='utf-8'))['holderTag'])

            # 4. Delayed release must not unlink a lock owned by another tag OR in 'writing' state.
            workflow._unlink_if_owned(lock_file, 'stale-other-holder')
            self.assertTrue(lock_file.is_file())
            writing_file = lock_root / 'writing-check.lock'
            writing_file.write_text('', encoding='utf-8')
            with patch.object(workflow.time, 'sleep', return_value=None):
                workflow._unlink_if_owned(writing_file, 'stale-other-holder')
            self.assertTrue(writing_file.is_file())
            writing_file.unlink()
            workflow._unlink_if_owned(lock_file, 'live-new-owner')
            self.assertFalse(lock_file.exists())

            # 5. Cancellation racing with acquisition executes zero body lines and leaves zero lock files.
            cancel_state = {'flag': False}
            executed = {'count': 0}
            real_create_check = {'calls': 0}

            def flip_on_acquire():
                real_create_check['calls'] += 1
                # Flip to cancelled right after lock creation (3rd check is post-acquisition guard).
                if real_create_check['calls'] >= 3:
                    cancel_state['flag'] = True
                return cancel_state['flag']

            with self.assertRaises(workflow.LockCancelledError):
                with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=1,
                                        cancel_check=flip_on_acquire, lock_dir=lock_root):
                    executed['count'] += 1
            self.assertEqual(0, executed['count'])
            self.assertFalse(lock_file.exists())
            self.assertEqual([], list(lock_root.glob('functional-*.lease')))


if __name__ == '__main__':
    unittest.main()
