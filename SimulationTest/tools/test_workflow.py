"""Host integration checks for the public workflow/process and receipt boundary."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import workflow
import workflow_inputs


class WorkflowChecks(unittest.TestCase):
    def test_known_suite_cli_outcomes_preserve_real_exit_and_separate_summary(self):
        expected={0:'passed',2:'failed',3:'evidence-insufficient',4:'execution-error',64:'blocked',7:'execution-error'}
        with tempfile.TemporaryDirectory() as temp:
            rows={}
            for code,status in expected.items():
                receipt=workflow.execute_step([sys.executable,'-c',f'raise SystemExit({code})'],temp,Path(temp)/str(code))
                outcome=workflow.suite_cli_outcome(receipt)
                self.assertEqual(outcome['status'],status)
                self.assertEqual(outcome['exitCode'],code)
                self.assertEqual(receipt['firstError']['kind'] if code else None,'process-exit' if code else None)
                rows[str(code)]=outcome
            self.assertEqual(workflow.target_summary(rows)['evidence-insufficient'],1)
            self.assertEqual(workflow.target_summary(rows)['execution-error'],2)
            self.assertEqual(workflow.suite_cli_outcome({'exitCode':2,'timedOut':True,'preservationErrors':[]})['status'],'execution-error')
    def test_external_output_cannot_append_to_a_frozen_ticket_batch(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp);base=root/'.scratch/开发票据/测试系统/P003-工作流整合改进/evidence/TEST-P003-001'
            base.mkdir(parents=True);plan={'root':temp,'evidenceRoot':str(base)}
            (root/'AGENTS.md').write_text('fixture')
            self.assertEqual(workflow.cli_output_domain(plan,base/'new-batch'),base/'new-batch')
            with self.assertRaisesRegex(ValueError,'never a child'):
                workflow.cli_output_domain(plan,base/'old-batch/new-result.json')
    def test_actual_source_drift_stops_before_build_and_has_end_receipt(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp);subprocess.run(['git','init','-q',temp],check=True)
            (root/'Engine/core/src/main').mkdir(parents=True)
            guard=root/'Decompile/tools/workspace_layout.py';guard.parent.mkdir(parents=True)
            guard.write_text('from pathlib import Path\nr=Path(__file__).parents[2]\np=r/"Engine/core/src/main/Drift.kt"\np.write_text(p.read_text()+"x" if p.exists() else "first")\nprint("{\\"ok\\":true}")\n')
            plan=dict(root=temp,java=sys.executable,gradleUserHome=temp,owner='fixture',targets=['core-pc-headless'],inputs={})
            actual_check_output=subprocess.check_output
            # This owned fixture has no commit. Only the irrelevant Git label
            # is substituted; layout subprocesses and file drift are real.
            def git_metadata(argv,**kwargs):
                return 'fixture-without-commit\n' if argv==['git','rev-parse','HEAD'] else actual_check_output(argv,**kwargs)
            with patch.dict(workflow.os.environ, {workflow.LOCK_DIR_ENV: str(root / 'locks')}), \
                 patch.object(workflow.subprocess,'check_output',side_effect=git_metadata):
                result=workflow.run_plan(plan,root/'attempt')
            self.assertFalse(result['passed'])
            self.assertIn('Source drift',result['failureContext'])
            self.assertEqual([r['name'] for r in result['stages']],['layout'])
            self.assertTrue(result['endedUnix'])
            self.assertTrue((root/'attempt/result.json').is_file())
    def test_formal_performance_refuses_functional_overlap_in_both_orders(self):
        # This fixture models both resource states; the enclosing CI task may
        # legitimately own a real machine-wide functional lease throughout.
        with tempfile.TemporaryDirectory(prefix='workflow-qualification-') as temp:
            lock_root = str(Path(temp) / 'locks')
            with patch.dict(workflow.os.environ, {workflow.LOCK_DIR_ENV: lock_root}):
                with workflow.resources(['qualification-functional']):
                    with self.assertRaisesRegex(ValueError,'never queues'):
                        with workflow.resources([],formal=True):self.fail('must not enter formal window')
                with workflow.resources([],formal=True):
                    with self.assertRaisesRegex(ValueError,'formal performance'):
                        with workflow.resources(['qualification-functional']):self.fail('must not enter functional window')
    def test_manifest_cannot_omit_seed_or_transitive_reference(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            with self.assertRaises(ValueError):
                workflow_inputs.prepare({'schemaVersion':1,'seeds':['missing.tmx'],'files':[]},root,root)
            (root/'map.tmx').write_text('<map><tileset source="tile.tsx"/></map>')
            (root/'tile.tsx').write_text('<tileset/>')
            m=workflow_inputs.freeze(root,['map.tmx'])
            m['files']=[r for r in m['files'] if r['path']!='tile.tsx']
            with self.assertRaisesRegex(ValueError,'omits'):
                workflow_inputs.verify(m,root)

    def test_required_task_missing_is_not_hidden_by_another_passing_task(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp);task=root/'_core_test';task.mkdir();(task/'xml').mkdir()
            (task/'started.json').write_text('{}')
            (task/'completed.json').write_text(json.dumps({'task':':core:test','tests':1,'skipped':0}))
            (task/'xml/TEST-one.xml').write_text('<testsuite tests="1"/>')
            self.assertEqual(workflow.test_evidence(root,[':core:test'])['status'],'passed')
            self.assertEqual(workflow.test_evidence(root,[':core:test',':pc:test'])['status'],'failed')

    def test_new_untracked_product_source_is_part_of_execution_identity(self):
        # Windows can lose empty Git config values in implicit inheritance after patch.dict restores os.environ.
        from functools import partial
        launch = partial(subprocess.Popen, env=dict(workflow.os.environ))
        with tempfile.TemporaryDirectory() as temp, patch.object(subprocess, 'Popen', launch):
            root=Path(temp);subprocess.run(['git','init','-q',temp],check=True)
            before=workflow.source_identity(root)
            p=root/'Engine/core/src/main/kotlin/Untracked.kt';p.parent.mkdir(parents=True);p.write_text('new source')
            after=workflow.source_identity(root)
            self.assertNotEqual(before,after)
            self.assertIn('Engine/core/src/main/kotlin/Untracked.kt',after)

    def test_output_outside_registered_domain_is_refused_without_side_effects(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            # A workspace root itself may never become the output batch.
            with self.assertRaises(ValueError):workflow.output_domain(root,root)

    def test_cleanup_timeout_preserves_the_first_timeout_and_end_receipt(self):
        with tempfile.TemporaryDirectory() as temp:
            cleanup = (patch.object(workflow.subprocess,'run',side_effect=subprocess.TimeoutExpired('taskkill',30))
                       if sys.platform=='win32' else
                       patch.object(workflow.os,'killpg',side_effect=OSError('owned process group termination unavailable')))
            with cleanup:
                r=workflow.execute_step([sys.executable,'-c','import time;time.sleep(.3)'],temp,Path(temp)/'attempt',timeout=.03)
            self.assertEqual(r['exitCode'],124)
            self.assertEqual(r['firstError']['kind'],'timeout')
            self.assertTrue(r['preservationErrors'])
            self.assertTrue(r['endedUnix'])
    def test_timeout_is_preserved_and_does_not_look_successful(self):
        with tempfile.TemporaryDirectory() as temp:
            r = workflow.execute_step([sys.executable,'-c','import time;time.sleep(20)'], temp, Path(temp)/'timeout', timeout=.15)
            self.assertEqual(r['exitCode'],124)
            self.assertEqual(r['firstError']['kind'],'timeout')
            self.assertFalse(r['passed'])

    def test_managed_resource_is_not_taken_over_by_another_process(self):
        with tempfile.TemporaryDirectory() as temp:
            lock_root = str(Path(temp) / 'locks')
            name = 'test-resource:unit-check'
            child_env = {**workflow.os.environ, workflow.LOCK_DIR_ENV: lock_root}
            with patch.dict(workflow.os.environ, {workflow.LOCK_DIR_ENV: lock_root}):
                with workflow.resources([name]):
                    script = 'import workflow;\nwith workflow.resources(['+repr(name)+']): print("taken")'
                    r = subprocess.run([sys.executable,'-B','-c',script], cwd=Path(workflow.__file__).parent,
                                       capture_output=True, env=child_env)
                    self.assertNotEqual(r.returncode,0)
                    self.assertIn(b'Resource occupied',r.stderr)
                with workflow.resources([name]):
                    pass

    def test_bounded_parallel_jobs_keep_separate_results_and_continue_assertion_failure(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            jobs=[{'name':str(i),'argv':[sys.executable,'-c',f'import time;time.sleep(.1);raise SystemExit({2 if i==1 else 0})'],
                   'cwd':temp,'workers':1,'resources':[]} for i in range(4)]
            with patch.dict(workflow.os.environ, {workflow.LOCK_DIR_ENV: str(root / 'locks')}):
                rows=workflow.run_jobs(jobs,root,workers=4)
                self.assertEqual([r['exitCode'] for r in rows],[0,2,0,0])
                self.assertTrue(all((root/str(i)/'result.json').is_file() for i in range(4)))
                with self.assertRaisesRegex(ValueError,'budget'):
                    workflow.run_jobs(jobs,root,workers=5)
    def test_scenario_content_references_are_relative_to_scenario_directory(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); (root/'scenes').mkdir()
            (root/'input.bin').write_bytes(b'fixed')
            import hashlib
            digest = hashlib.sha256(b'fixed').hexdigest()
            (root/'scenes/scenario.json').write_text(json.dumps({'kind':'scenario', 'content': {
                'map': {'path':'../input.bin','sha256':digest}}}))
            frozen = workflow_inputs.freeze(root, ['scenes/scenario.json'])
            self.assertEqual([r['path'] for r in frozen['files']], ['input.bin','scenes/scenario.json'])
    def test_old_xml_is_not_evidence_without_this_attempt_task_receipts(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root/'TEST-old.xml').write_text('<testsuite tests="8" failures="0" errors="0" skipped="0"/>')
            self.assertEqual(workflow.test_evidence(root)['status'], 'not-executed')
    def test_noncanonical_output_is_rejected_before_creating_files(self):
        with tempfile.TemporaryDirectory() as temp:
            output = str(Path(temp)/'missing'/'..'/'attempt')
            with self.assertRaisesRegex(ValueError, 'canonical'):
                workflow.execute_step([sys.executable, '-c', 'print(1)'], temp, output)
            self.assertFalse((Path(temp)/'missing').exists())

    def test_receipt_failure_keeps_process_failure_and_end_record(self):
        with tempfile.TemporaryDirectory() as temp:
            receipt = workflow.execute_step(
                [sys.executable, '-c', 'from pathlib import Path; Path("result.json").mkdir(); raise SystemExit(7)'],
                Path(temp)/'attempt', Path(temp)/'attempt', cwd_is_output=True)
            self.assertEqual(receipt['exitCode'], 7)
            self.assertEqual(receipt['firstError']['kind'], 'process-exit')
            self.assertTrue(receipt['endedUnix'])
            self.assertEqual(len(receipt['preservationErrors']), 1)
            self.assertTrue((Path(temp)/'attempt/receipt-fallback.json').is_file())
    def test_prepare_finds_transitive_image_and_refuses_conflicting_destination(self):
        with tempfile.TemporaryDirectory(prefix='rw inputs ') as temp:
            root = Path(temp)/'source'; root.mkdir()
            (root/'map.tmx').write_text('<map><tileset source="tiles.tsx"/></map>')
            (root/'tiles.tsx').write_text('<tileset><image source="图.png"/></tileset>', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, '图.png'):
                workflow_inputs.freeze(root, ['map.tmx'])
            (root/'图.png').write_bytes(b'fixed-image')
            manifest = workflow_inputs.freeze(root, ['map.tmx'])
            target = Path(temp)/'target'; target.mkdir()
            (target/'图.png').write_bytes(b'old-data')
            with self.assertRaisesRegex(ValueError, 'conflict'):
                workflow_inputs.prepare(manifest, root, target)
            self.assertFalse((target/'map.tmx').exists())
            self.assertEqual((target/'图.png').read_bytes(), b'old-data')
    def test_arguments_and_failure_are_preserved_without_shell_parsing(self):
        with tempfile.TemporaryDirectory(prefix='rw workflow ') as temp:
            root = Path(temp)
            args = ['space here', '-Pkotlin.compiler.execution.strategy=in-process', '汉字', '$literal']
            receipt = workflow.execute_step(
                [sys.executable, '-c', 'import json,sys;print(json.dumps(sys.argv[1:]));sys.exit(7)', *args],
                root, root/'attempt', expected=0)
            self.assertEqual(receipt['exitCode'], 7)
            self.assertFalse(receipt['passed'])
            self.assertEqual(json.loads((root/'attempt/stdout.log').read_text()), args)
            self.assertEqual(json.loads((root/'attempt/result.json').read_text())['exitCode'], 7)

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
