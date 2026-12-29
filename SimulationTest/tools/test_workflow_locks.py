"""Host integration checks for the public workflow/process and receipt boundary."""
import unittest
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch
import workflow


class ResourceLockTest(unittest.TestCase):
    def test_host_heavy_lock_queues_across_worktrees_refuses_zero_wait_and_cleans_dead_or_reused_pids(self):
        import os
        import time
        from concurrent.futures import ThreadPoolExecutor

        with tempfile.TemporaryDirectory(prefix='rw-host-lock-') as temp:
            lock_root = Path(temp) / 'rw-reforge-workflow-locks'
            lock_root.mkdir()
            lock_file = lock_root / 'host-heavy-verification.lock'
            child_env = {**os.environ, workflow.LOCK_DIR_ENV: str(lock_root)}
            with patch.dict(os.environ, {workflow.LOCK_DIR_ENV: str(lock_root)}):
                # 1. Dead PID orphan lock is cleaned up and taken over automatically
                lock_file.write_text(json.dumps({
                    'lockProtocolVersion': 2,
                    'resource': workflow.HOST_HEAVY_LOCK,
                    'mode': 'functional',
                    'pid': 99999999,
                    'processCreateTime': 123456789,
                    'childProcesses': [],
                    'holderTag': 'dead0001',
                    'startedUnix': time.time() - 60,
                }), encoding='utf-8')
                with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0):
                    active_record = json.loads(lock_file.read_text(encoding='utf-8'))
                    self.assertEqual(2, active_record['lockProtocolVersion'])
                    self.assertEqual(os.getpid(), active_record['pid'])
                    self.assertIsNotNone(active_record['processCreateTime'])
                    self.assertNotIn('cwd', active_record)
                self.assertFalse(lock_file.exists())

                # 2. Reused PID (live PID, mismatched processCreateTime) is cleaned up safely
                my_ctime = workflow.process_create_time(os.getpid())
                lock_file.write_text(json.dumps({
                    'lockProtocolVersion': 2,
                    'resource': workflow.HOST_HEAVY_LOCK,
                    'mode': 'functional',
                    'pid': os.getpid(),
                    'processCreateTime': (my_ctime or 0) + 1,
                    'childProcesses': [],
                    'holderTag': 'reused01',
                    'startedUnix': time.time() - 60,
                }), encoding='utf-8')
                with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0):
                    reclaimed = json.loads(lock_file.read_text(encoding='utf-8'))
                    self.assertEqual(my_ctime, reclaimed['processCreateTime'])

                # 3. Live owner is never deleted; wait_seconds=0 immediately raises Resource occupied
                child_script = (
                    'import sys, time, workflow\n'
                    'with workflow.resources([workflow.HOST_HEAVY_LOCK, "build:D:/wt-a/Engine"], wait_seconds=0):\n'
                    '    print("LOCKED", flush=True)\n'
                    '    time.sleep(0.6)\n'
                )
                holder = subprocess.Popen(
                    [sys.executable, '-B', '-c', child_script],
                    cwd=Path(workflow.__file__).parent,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                    env=child_env,
                )
                try:
                    self.assertEqual('LOCKED', holder.stdout.readline().strip())
                    with self.assertRaisesRegex(ValueError, 'Resource occupied: host:heavy-verification'):
                        with workflow.resources([workflow.HOST_HEAVY_LOCK, 'build:D:/wt-b/Engine'], wait_seconds=0):
                            self.fail('wait_seconds=0 must refuse immediately')
                    holder_released_before = time.monotonic()
                    with workflow.resources([workflow.HOST_HEAVY_LOCK, 'build:D:/wt-b/Engine'], wait_seconds=5):
                        acquired_at = time.monotonic()
                    self.assertEqual(0, holder.wait(timeout=5))
                    self.assertGreaterEqual(acquired_at - holder_released_before, 0.2)
                finally:
                    if holder.poll() is None:
                        holder.kill()
                        holder.wait(timeout=5)
                    if holder.stdout:
                        holder.stdout.close()
                    if holder.stderr:
                        holder.stderr.close()

                # 4. Two distinct worktrees requesting host:heavy-verification serialize with zero overlap
                worker_prog = (
                    'import json, sys, time, workflow\n'
                    'wt = sys.argv[1]\n'
                    'with workflow.resources([workflow.HOST_HEAVY_LOCK, "build:" + wt], wait_seconds=10):\n'
                    '    s = time.monotonic(); time.sleep(0.25); e = time.monotonic()\n'
                    '    print(json.dumps({"wt": wt, "start": s, "end": e}), flush=True)\n'
                )
                def launch(wt):
                    proc = subprocess.run(
                        [sys.executable, '-B', '-c', worker_prog, wt],
                        cwd=Path(workflow.__file__).parent,
                        capture_output=True,
                        text=True,
                        timeout=15,
                        env=child_env,
                    )
                    self.assertEqual(0, proc.returncode, proc.stderr)
                    return json.loads(proc.stdout.strip())

                with ThreadPoolExecutor(max_workers=2) as pool:
                    first, second = sorted(
                        pool.map(launch, ['D:/wt-one', 'D:/wt-two']),
                        key=lambda r: r['start'],
                    )
                self.assertGreaterEqual(second['start'], first['end'] - 0.01)

    def test_resources_retries_windows_transient_permission_error_on_unlink(self):
        import os
        with tempfile.TemporaryDirectory() as temp:
            lock_root = Path(temp) / 'rw-reforge-workflow-locks'
            real_unlink = Path.unlink
            attempts = {'count': 0}

            def flaky_unlink(path_self, missing_ok=False):
                if path_self.name == 'host-heavy-verification.lock' and attempts['count'] < 2:
                    attempts['count'] += 1
                    raise PermissionError(32, 'sharing violation', str(path_self))
                return real_unlink(path_self, missing_ok=missing_ok)

            with patch.dict(os.environ, {workflow.LOCK_DIR_ENV: str(lock_root)}), \
                 patch.object(Path, 'unlink', flaky_unlink):
                with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=2):
                    pass
            self.assertEqual(2, attempts['count'])
            self.assertFalse((lock_root / 'host-heavy-verification.lock').exists())

    def test_resources_retries_windows_transient_permission_error_on_open(self):
        import os
        with tempfile.TemporaryDirectory() as temp:
            lock_dir = Path(temp) / 'rw-reforge-workflow-locks'
            lock_dir.mkdir(parents=True, exist_ok=True)
            lock_file = lock_dir / 'host-heavy-verification.lock'
            lock_file.write_text('{"pid": 999999}', encoding='utf-8')
            real_link = os.link
            attempts = {'count': 0}

            def flaky_link(src, dst):
                if Path(dst).name == 'host-heavy-verification.lock' and attempts['count'] < 2:
                    attempts['count'] += 1
                    raise PermissionError(32, 'sharing violation', str(dst))
                if Path(dst).name == 'host-heavy-verification.lock' and lock_file.exists():
                    lock_file.unlink()
                return real_link(src, dst)

            with patch.dict(os.environ, {workflow.LOCK_DIR_ENV: str(lock_dir)}), \
                 patch.object(workflow.os, 'link', flaky_link):
                with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=2):
                    pass
            self.assertEqual(2, attempts['count'])

    def test_resources_raises_permanent_permission_error_without_spinning(self):
        import os
        import time
        with tempfile.TemporaryDirectory() as temp:
            lock_dir = Path(temp) / 'rw-reforge-workflow-locks'
            real_link = os.link

            def denied_link(src, dst):
                if Path(dst).name == 'host-heavy-verification.lock':
                    raise PermissionError(13, 'Access is denied', str(dst))
                return real_link(src, dst)

            started = time.monotonic()
            with patch.dict(os.environ, {workflow.LOCK_DIR_ENV: str(lock_dir)}), \
                 patch.object(workflow.os, 'link', denied_link):
                with self.assertRaises(PermissionError):
                    with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0):
                        pass
            self.assertLess(time.monotonic() - started, 1.0)

    def test_v2_default_lock_root_ignores_tmp_and_recognizes_across_different_temp_envs(self):
        import os
        with tempfile.TemporaryDirectory(prefix='rw-fixed-user-') as temp:
            base = Path(temp)
            fixed_local = base / 'LocalAppData'
            fixed_local.mkdir()
            tmp_a = base / 'tmp-a'
            tmp_b = base / 'tmp-b'
            tmp_a.mkdir()
            tmp_b.mkdir()

            def build_env(tmp_dir):
                env = dict(os.environ)
                env.pop(workflow.LOCK_DIR_ENV, None)
                env['TMP'] = str(tmp_dir)
                env['TEMP'] = str(tmp_dir)
                env['TMPDIR'] = str(tmp_dir)
                if os.name == 'nt':
                    env['LOCALAPPDATA'] = str(fixed_local)
                else:
                    env['XDG_RUNTIME_DIR'] = str(fixed_local)
                return env

            # Process A holds host lock under TMP=tmp_a; Process B under TMP=tmp_b must share same domainId and see conflict.
            holder_code = (
                'import json, sys, workflow\n'
                'ident = workflow.lock_domain_identity()\n'
                'with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0):\n'
                '    print(json.dumps(ident), flush=True)\n'
                '    sys.stdin.readline()\n'
            )
            holder = subprocess.Popen(
                [sys.executable, '-B', '-c', holder_code],
                cwd=Path(workflow.__file__).parent,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                env=build_env(tmp_a),
            )
            try:
                line = holder.stdout.readline().strip()
                if not line:
                    holder.kill()
                    self.fail(holder.stderr.read())
                ident_a = json.loads(line)
                self.assertEqual(2, ident_a['lockProtocolVersion'])

                probe_code = (
                    'import json, sys, workflow\n'
                    'ident = workflow.lock_domain_identity()\n'
                    'status = workflow.inspect_resource_status()\n'
                    'refused = False\n'
                    'try:\n'
                    '    with workflow.resources([workflow.HOST_HEAVY_LOCK], wait_seconds=0):\n'
                    '        pass\n'
                    'except ValueError:\n'
                    '    refused = True\n'
                    'print(json.dumps({"ident": ident, "status": status, "refused": refused}))\n'
                )
                r = subprocess.run(
                    [sys.executable, '-B', '-c', probe_code],
                    cwd=Path(workflow.__file__).parent,
                    capture_output=True,
                    text=True,
                    timeout=10,
                    env=build_env(tmp_b),
                )
                self.assertEqual(0, r.returncode, r.stderr)
                out = json.loads(r.stdout)
                self.assertEqual(ident_a['domainId'], out['ident']['domainId'])
                self.assertTrue(out['refused'])
                self.assertEqual('occupied', out['status']['hostHeavy']['state'])
            finally:
                if holder.stdin and not holder.stdin.closed:
                    try:
                        holder.stdin.write('release\n')
                        holder.stdin.flush()
                        holder.stdin.close()
                    except OSError:
                        pass
                if holder.poll() is None:
                    try:
                        holder.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        holder.terminate()
                        holder.wait(timeout=5)
                if holder.stdout:
                    holder.stdout.close()
                if holder.stderr:
                    holder.stderr.close()

    def test_v2_refuses_unreachable_root_protocol_mismatch_domain_mismatch_and_active_legacy_domain(self):
        import os
        import time
        with tempfile.TemporaryDirectory(prefix='rw-v2-guards-') as temp:
            base = Path(temp)
            # 1. Lock root pointing to a regular file fails hard without fallback (resources & inspect).
            not_a_dir = base / 'file-not-dir'
            not_a_dir.write_text('blocked', encoding='utf-8')
            with patch.dict(os.environ, {workflow.LOCK_DIR_ENV: str(not_a_dir)}):
                with self.assertRaisesRegex(ValueError, 'not a directory'):
                    with workflow.resources([workflow.HOST_HEAVY_LOCK]):
                        pass
                with self.assertRaisesRegex(ValueError, 'not a directory'):
                    workflow.inspect_resource_status()

            # 2. Incompatible lockProtocolVersion fails hard without overwriting.
            bad_proto_dir = base / 'bad-proto'
            bad_proto_dir.mkdir()
            (bad_proto_dir / 'protocol.json').write_text(
                json.dumps({'lockProtocolVersion': 99, 'domainId': 'future'}), encoding='utf-8'
            )
            with patch.dict(os.environ, {workflow.LOCK_DIR_ENV: str(bad_proto_dir)}):
                with self.assertRaisesRegex(ValueError, 'Incompatible lock protocol version'):
                    with workflow.resources([workflow.HOST_HEAVY_LOCK]):
                        pass

            # 3. Same protocol v2 in two different writable roots rejected by domainId handshake.
            dir_a = base / 'domain-a'
            dir_b = base / 'domain-b'
            ident_a = workflow.lock_domain_identity(lock_dir=dir_a)
            ident_b = workflow.lock_domain_identity(lock_dir=dir_b)
            self.assertNotEqual(ident_a['domainId'], ident_b['domainId'])
            with self.assertRaisesRegex(ValueError, 'Lock domain identity mismatch'):
                with workflow.resources([workflow.HOST_HEAVY_LOCK], lock_dir=dir_b,
                                        expected_domain_id=ident_a['domainId']):
                    pass

            # 4. Active workload in legacy TMP lock root refuses split-domain execution.
            fixed_dir = base / 'fixed-root'
            legacy_tmp = base / 'legacy-tmp'
            legacy_locks = legacy_tmp / workflow.LEGACY_LOCK_DIR_NAME
            legacy_locks.mkdir(parents=True)
            (legacy_locks / 'host-heavy-verification.lock').write_text(
                json.dumps({
                    'resource': workflow.HOST_HEAVY_LOCK,
                    'pid': os.getpid(),
                    'processCreateTime': workflow.process_create_time(os.getpid()),
                    'startedUnix': time.time(),
                }),
                encoding='utf-8',
            )
            clean_env = {k: v for k, v in os.environ.items() if k != workflow.LOCK_DIR_ENV}
            with patch.dict(os.environ, clean_env, clear=True), \
                 patch.object(workflow, 'resolve_lock_directory', return_value=fixed_dir), \
                 patch.object(workflow.tempfile, 'gettempdir', return_value=str(legacy_tmp)):
                with self.assertRaisesRegex(ValueError, 'Legacy temporary lock domain has active workload'):
                    with workflow.resources([workflow.HOST_HEAVY_LOCK]):
                        pass

    def test_v2_sanitization_leaks_zero_cwd_path_command_or_pid_to_peer(self):
        import os
        with tempfile.TemporaryDirectory(prefix='rw-v2-sanitize-') as temp:
            lock_root = Path(temp) / 'locks'
            secret_marker = 'UNIQUE_REPO_MARKER_7391'
            secret_cwd = Path(temp) / secret_marker / 'sub'
            secret_cwd.mkdir(parents=True)
            build_res = f'build:{secret_cwd}/Engine'
            child_env = {
                **os.environ,
                workflow.LOCK_DIR_ENV: str(lock_root),
                'PYTHONPATH': str(Path(workflow.__file__).parent),
            }

            holder_code = (
                'import sys, workflow\n'
                f'with workflow.resources([workflow.HOST_HEAVY_LOCK, {build_res!r}], wait_seconds=0):\n'
                '    print("HELD", flush=True)\n'
                '    sys.stdin.readline()\n'
            )
            holder = subprocess.Popen(
                [sys.executable, '-B', '-c', holder_code],
                cwd=str(secret_cwd),
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                env=child_env,
            )
            try:
                ready = holder.stdout.readline().strip()
                if ready != 'HELD':
                    holder.kill()
                    self.fail(holder.stderr.read())
                holder_pid_str = str(holder.pid)
                # Inspect every lock/lease file on disk: zero cwd, zero secret path marker.
                for item in lock_root.iterdir():
                    if item.is_file():
                        body = item.read_text(encoding='utf-8')
                        self.assertNotIn(secret_marker, body)
                        self.assertNotIn('"cwd"', body)
                        self.assertNotIn(str(secret_cwd), body)

                # Inspect public status output: zero secret marker, zero PID, zero processCreateTime.
                status_json = json.dumps(
                    workflow.inspect_resource_status(names=[build_res], lock_dir=lock_root),
                    sort_keys=True,
                )
                self.assertNotIn(secret_marker, status_json)
                self.assertNotIn(holder_pid_str, status_json)
                self.assertNotIn('processCreateTime', status_json)
                self.assertNotIn('childProcesses', status_json)
                self.assertIn('build:workspace', status_json)

                # Waiter from a peer workspace must see zero holder secret marker and zero holder PID.
                waiter_code = (
                    'import sys, workflow\n'
                    'try:\n'
                    '    with workflow.resources([workflow.HOST_HEAVY_LOCK, "build:D:/peer-repo/Engine"], wait_seconds=0.3):\n'
                    '        pass\n'
                    'except ValueError as exc:\n'
                    '    print("ERR:" + str(exc), flush=True)\n'
                    '    raise SystemExit(1)\n'
                )
                waiter = subprocess.run(
                    [sys.executable, '-B', '-c', waiter_code],
                    cwd=Path(workflow.__file__).parent,
                    capture_output=True,
                    text=True,
                    timeout=10,
                    env=child_env,
                )
                self.assertNotEqual(0, waiter.returncode)
                combined = waiter.stdout + '\n' + waiter.stderr
                self.assertIn('[workflow-lock] Waiting for host:heavy-verification', combined)
                self.assertIn('ERR:Resource occupied: host:heavy-verification', combined)
                self.assertNotIn(secret_marker, combined)
                self.assertNotIn(holder_pid_str, combined)
                self.assertNotIn('cwd=', combined)

                # Direct contention on a build: path resource also redacts the path in the exception text.
                with self.assertRaises(ValueError) as ctx:
                    with workflow.resources([build_res], wait_seconds=0, lock_dir=lock_root):
                        pass
                self.assertEqual('Resource occupied: build:workspace', str(ctx.exception))
                self.assertNotIn(secret_marker, str(ctx.exception))
            finally:
                if holder.stdin and not holder.stdin.closed:
                    try:
                        holder.stdin.write('release\n')
                        holder.stdin.flush()
                        holder.stdin.close()
                    except OSError:
                        pass
                if holder.poll() is None:
                    try:
                        holder.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        holder.terminate()
                        holder.wait(timeout=5)
                if holder.stdout:
                    holder.stdout.close()
                if holder.stderr:
                    holder.stderr.close()


if __name__ == '__main__':
    unittest.main()
