"""Fixed public layer CLI contracts; listing never starts a build or writes output."""
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import os


def _populate_minimal_batch_repo(repo):
    from public_check import REPO, _EXPLICIT_BUILD_FILES, _EXPLICIT_TOOL_NAMES, _EXPLICIT_DEC_TOOL_NAMES
    ci = repo / 'SimulationTest/ci'
    ci.mkdir(parents=True, exist_ok=True)
    for filename in ('public_batch.py', 'public_check.py', 'development_check.py', 'public_distribution.py', 'public_scenarios.py'):
        shutil.copyfile(REPO / 'SimulationTest/ci' / filename, ci / filename)
    for name in ('workflow.py', 'workflow_inputs.py', 'host_memory_limits.py'):
        target = repo / 'SimulationTest/tools' / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(REPO / 'SimulationTest/tools' / name, target)
    for rel in _EXPLICIT_BUILD_FILES:
        target = repo / rel
        if not target.exists():
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text('', encoding='utf8')
    for name in _EXPLICIT_TOOL_NAMES:
        target = repo / 'SimulationTest/tools' / name
        if not target.exists():
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text('', encoding='utf8')
    for name in _EXPLICIT_DEC_TOOL_NAMES:
        target = repo / 'Decompile/tools' / name
        if not target.exists():
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text('', encoding='utf8')


class PublicBatchTest(unittest.TestCase):
    def test_batch_mechanisms_keep_class_and_script_owners_with_distinct_fixtures(self):
        from development_check import plan_mechanisms

        selections = [
            ('one', dict(inputScope='public', fixture='a', tests={'core': ['Shared', 'OnlyOne']}, pythonTests=['first.py'])),
            ('two', dict(inputScope='public', fixture='a', tests={'core': ['Shared']}, pythonTests=['first.py', 'second.py'])),
            ('three', dict(inputScope='public', fixture='b', tests={'core': ['Shared']}, pythonTests=['second.py'])),
        ]
        plan = plan_mechanisms(selections)
        self.assertEqual([('a', {'core': ['Shared', 'OnlyOne']}), ('b', {'core': ['Shared']})],
                         [(group['fixture'], group['tests']) for group in plan['groups']])
        self.assertEqual({'Shared': ['one', 'two'], 'OnlyOne': ['one']}, plan['groups'][0]['owners']['core'])
        self.assertEqual({'Shared': ['three']}, plan['groups'][1]['owners']['core'])
        self.assertEqual({'first.py': ['one', 'two'], 'second.py': ['two', 'three']}, plan['pythonOwners'])

    def test_bounded_command_timeout_kills_the_spawned_tree_and_stops_the_batch(self):
        with tempfile.TemporaryDirectory(prefix='reforge-layer-timeout-') as tmp:
            repo=Path(tmp)
            _populate_minimal_batch_repo(repo)
            suites=repo/'SimulationTest/public/suites';suites.mkdir(parents=True)
            for name in ['content-movement-knowledge','production-combat','build-economy','maintenance-defense','platform-basics','content-three-formats','tooling']:
                (suites/(name+'.json')).write_text(json.dumps(dict(schemaVersion=1,suiteId=name,inputScope='public',tests={'tools':['ProbeTest']})),encoding='utf8')
            worker=repo/'worker.py'
            worker.write_text("import subprocess,sys,time\nfrom pathlib import Path\np=subprocess.Popen([sys.executable,'-c','import time;time.sleep(30)'])\nPath(__file__).with_name('child.pid').write_text(str(p.pid))\ntime.sleep(30)\n",encoding='utf8')
            (repo/'SimulationTest/gradlew.bat').write_text('@echo off\n"'+sys.executable+'" -B "'+str(worker)+'"\n',encoding='utf8')
            (repo/'SimulationTest/gradlew').write_text('#!/bin/sh\nexec "'+sys.executable+'" -B "'+str(worker)+'"\n',encoding='utf8')
            output=repo/'batch';pid=None
            def alive(pid):
                if os.name=='nt':
                    import ctypes
                    k=ctypes.WinDLL('kernel32',use_last_error=True)
                    k.OpenProcess.restype=ctypes.c_void_p;k.WaitForSingleObject.argtypes=[ctypes.c_void_p,ctypes.c_ulong];k.CloseHandle.argtypes=[ctypes.c_void_p]
                    h=k.OpenProcess(0x100000,False,pid)
                    if not h:return False
                    try:return k.WaitForSingleObject(h,0)==258
                    finally:k.CloseHandle(h)
                status=Path('/proc')/str(pid)/'stat'
                if status.exists() and status.read_text().rsplit(')',1)[1].split()[0]=='Z':return False
                try:os.kill(pid,0);return True
                except ProcessLookupError:return False
            try:
                result=subprocess.run([sys.executable,'-B',str(repo/'SimulationTest/ci/public_batch.py'),'--kind','mechanism','--command-timeout','1','--output',str(output)],capture_output=True,text=True,timeout=35)
                if (repo/'child.pid').exists():pid=int((repo/'child.pid').read_text())
                self.assertEqual(1,result.returncode,result.stderr)
                self.assertIsNotNone(pid,'The timeout must happen after the real child was spawned')
                batch=json.loads((output/'result.json').read_bytes());self.assertEqual(1,len(batch['suites']))
                child=json.loads((output/'content-movement-knowledge/result.json').read_bytes())
                self.assertEqual(124,child['commands'][0]['exitCode'])
                receipt=json.loads((output/'content-movement-knowledge/test-execution/command/result.json').read_bytes())
                self.assertEqual('timeout',receipt['firstError']['kind'])
                self.assertEqual(1,receipt['timeoutSeconds'])
                self.assertFalse(receipt['passed'])
                self.assertEqual(1,child['commandTimeoutSeconds'])
                self.assertFalse(alive(pid),'Timed-out child escaped process-tree cleanup')
                self.assertFalse((output/'production-combat').exists())
            finally:
                if pid and alive(pid):
                    if os.name=='nt':subprocess.run(['taskkill','/PID',str(pid),'/T','/F'],capture_output=True,timeout=10)
                    else:
                        import signal
                        os.kill(pid,signal.SIGKILL)

    def test_explicit_budget_is_bounded_without_changing_the_selected_contract(self):
        with tempfile.TemporaryDirectory(prefix='reforge-command-budget-') as tmp:
            output=Path(tmp)/'must-not-exist'
            for filename,scope in [('public_batch.py',['--kind','pr']),('public_check.py',['--suite','production-combat','--kind','pr'])]:
                argv=[sys.executable,'-B',str(Path(__file__).with_name(filename)),*scope,'--list','--output',str(output)]
                baseline=subprocess.run(argv,capture_output=True,text=True,timeout=20)
                extended=subprocess.run(argv+['--command-timeout','1800'],capture_output=True,text=True,timeout=20)
                self.assertEqual(0,baseline.returncode,baseline.stderr);self.assertEqual(0,extended.returncode,extended.stderr)
                self.assertEqual(json.loads(baseline.stdout),json.loads(extended.stdout))
                for invalid in ['0','-1','nan','inf','3601']:
                    rejected=subprocess.run(argv+['--command-timeout',invalid],capture_output=True,text=True,timeout=20)
                    self.assertEqual(2,rejected.returncode)
                with_lock_wait=subprocess.run(argv+['--lock-wait-seconds','0'],capture_output=True,text=True,timeout=20)
                self.assertEqual(0,with_lock_wait.returncode,with_lock_wait.stderr)
                self.assertEqual(json.loads(baseline.stdout),json.loads(with_lock_wait.stdout))
                for invalid_wait in ['-1','nan','inf','86401']:
                    rejected_wait=subprocess.run(argv+['--lock-wait-seconds',invalid_wait],capture_output=True,text=True,timeout=20)
                    self.assertEqual(2,rejected_wait.returncode)
                self.assertFalse(output.exists())
    def test_pr_and_long_select_all_applicable_suites_without_private_or_legacy_duplicates(self):
        entry = Path(__file__).with_name('public_batch.py')
        with tempfile.TemporaryDirectory(prefix='reforge-public-layer-') as tmp:
            output = Path(tmp) / 'must-not-exist'
            for kind, names in [
                ('pr', ['content-movement-knowledge', 'production-combat', 'build-economy',
                        'maintenance-defense', 'platform-basics', 'content-three-formats', 'tooling']),
                ('long', ['content-movement-knowledge', 'production-combat', 'build-economy',
                          'maintenance-defense']),
            ]:
                result = subprocess.run([sys.executable, '-B', str(entry), '--kind', kind,
                    '--list', '--output', str(output)], capture_output=True, text=True)
                self.assertEqual(0, result.returncode, result.stderr)
                plan = json.loads(result.stdout)
                self.assertEqual(names, [row['name'] for row in plan['suites']])
                self.assertTrue(all(row['plan']['inputScope'] == 'public' for row in plan['suites']))
                for row in plan['suites']:
                    self.assertEqual(kind if row['name'] != 'tooling' else 'mechanism', row['plan']['kind'])
                self.assertFalse(output.exists())

    def test_child_build_failure_preserves_receipts_and_does_not_run_later_suites(self):
        with tempfile.TemporaryDirectory(prefix='reforge-layer-failure-') as tmp:
            repo = Path(tmp)
            _populate_minimal_batch_repo(repo)
            ci = repo/'SimulationTest/ci'
            public = repo/'SimulationTest/public'
            (public/'suites').mkdir(parents=True)
            for name in ['content-movement-knowledge', 'production-combat', 'build-economy',
                         'maintenance-defense', 'platform-basics', 'content-three-formats', 'tooling']:
                (public/'suites'/(name+'.json')).write_text(json.dumps(dict(schemaVersion=1,
                    suiteId=name, inputScope='public', tests={'tools': ['ProbeTest']})), encoding='utf8')
            (repo/'SimulationTest/gradlew').write_text('#!/bin/sh\nexit 9\n', encoding='utf8')
            (repo/'SimulationTest/gradlew.bat').write_text('@exit /b 9\n', encoding='utf8')
            output=repo/'batch'
            result=subprocess.run([sys.executable, '-B', str(ci/'public_batch.py'),
                '--kind', 'mechanism', '--output', str(output)], capture_output=True, text=True, timeout=30)
            self.assertEqual(1, result.returncode, result.stderr)
            batch=json.loads((output/'result.json').read_text(encoding='utf8'))
            self.assertEqual('execution-failed', batch['status'])
            self.assertEqual(1, len(batch['suites']))
            child=json.loads((output/'content-movement-knowledge/result.json').read_text(encoding='utf8'))
            self.assertEqual(9, child['commands'][0]['exitCode'])
            self.assertFalse((output/'production-combat').exists())
            original=(output/'result.json').read_bytes()
            retry=subprocess.run([sys.executable, '-B', str(ci/'public_batch.py'),
                '--kind', 'mechanism', '--output', str(output)], capture_output=True, text=True)
            self.assertEqual(2, retry.returncode)
            self.assertEqual(original, (output/'result.json').read_bytes())
            pr_output = repo/'pr-batch'
            prepared_failure = subprocess.run([sys.executable, '-B', str(ci/'public_batch.py'),
                '--kind', 'pr', '--output', str(pr_output)], capture_output=True, text=True, timeout=30)
            self.assertEqual(1, prepared_failure.returncode, prepared_failure.stderr)
            pr_batch = json.loads((pr_output/'result.json').read_text(encoding='utf8'))
            self.assertEqual(9, pr_batch['sharedBuild']['exitCode'])
            self.assertEqual([], pr_batch['suites'], 'Preparation failure must precede every suite')
            self.assertFalse((pr_output/'content-movement-knowledge').exists())
            for name in ['content-movement-knowledge', 'production-combat', 'build-economy',
                         'maintenance-defense', 'platform-basics', 'content-three-formats']:
                (public/'suites'/(name+'.json')).write_text(json.dumps(dict(schemaVersion=1,
                    suiteId=name, inputScope='public', short=[dict(id=name+'-s', scenario='s.json', contract='c.json')])), encoding='utf8')
            (public/'s.json').write_text('{}', encoding='utf8')
            (public/'c.json').write_text('{}', encoding='utf8')
            short_output = repo/'short-batch'
            short_failure = subprocess.run([sys.executable, '-B', str(ci/'public_batch.py'),
                '--kind', 'short', '--output', str(short_output)], capture_output=True, text=True, timeout=30)
            self.assertEqual(1, short_failure.returncode, short_failure.stderr)
            short_batch = json.loads((short_output/'result.json').read_text(encoding='utf8'))
            self.assertEqual(9, short_batch['sharedBuild']['exitCode'])
            self.assertEqual([], short_batch['suites'], 'Short shared build failure must precede all 6 suites')

    def test_short_cross_suite_dispatch_overlaps_suites_and_preserves_deterministic_order(self):
        import threading
        import time
        from unittest import mock
        import public_batch
        import public_check
        from public_distribution import publish_sealed_cache, toolchain_identity

        with tempfile.TemporaryDirectory(prefix='reforge-cross-suite-short-') as tmp:
            repo = Path(tmp).resolve()
            _populate_minimal_batch_repo(repo)
            public = repo / 'SimulationTest/public'
            (public / 'suites').mkdir(parents=True)
            (public / 's.json').write_text('{}', encoding='utf8')
            (public / 'c.json').write_text('{}', encoding='utf8')
            suite_names = list(public_batch.LAYERS['short'])
            for name in suite_names:
                (public / 'suites' / f'{name}.json').write_text(json.dumps(dict(
                    schemaVersion=1, suiteId=name, inputScope='public',
                    short=[dict(id=name + '-s1', scenario='s.json', contract='c.json')],
                )), encoding='utf8')

            package = repo / 'seed-pkg'
            (package / 'bin').mkdir(parents=True)
            (package / 'lib').mkdir(parents=True)
            (package / 'lib/simulation-test.jar').write_bytes(b'owned-pkg-bytes')
            source = public_check.identities(repo)
            tc = toolchain_identity()
            publish_sealed_cache(repo / 'SimulationTest/build/public-sealed-distribution',
                                 package, source, tc, kind='short')

            lock = threading.Lock()
            active = [0]
            peak = [0]
            barrier_reached = threading.Event()

            def fake_run_suite(repo_arg, child, suite_plan, prepared, timeout, forks, workers,
                               *, scenarios_only=False, lock_wait=1800, workers_gradle=None,
                               pinned_source=None, shared_worker_pool=None, lock_held=False,
                               log_stream=None, intensity=None):
                child.mkdir(parents=True, exist_ok=False)
                with lock:
                    active[0] += 1
                    peak[0] = max(peak[0], active[0])
                    if active[0] >= 2:
                        barrier_reached.set()
                try:
                    barrier_reached.wait(timeout=1.5)
                    time.sleep(0.02)
                finally:
                    with lock:
                        active[0] -= 1
                case = suite_plan['scenarios'][0]
                archive = dict(id=case['id'], kind='short', path=str(child / case['id']))
                scen_exec = dict(
                    status='passed', requestedWorkers=workers, peakRunning=1,
                    items=[dict(id=case['id'], status='passed', startedUnix=10.0, commands=[], archive=archive)],
                )
                (child / 'scenario-execution.json').write_text(json.dumps(scen_exec), encoding='utf8')
                (child / 'result.json').write_text(json.dumps(dict(
                    status='passed', selection=suite_plan, source=pinned_source[0],
                    commands=[], scenarioExecution=scen_exec, archives=[archive], elapsedSeconds=0.02,
                )), encoding='utf8')
                return 0

            plan = public_batch.plan_layer(repo, 'short')
            out = repo / 'short-batch-out'
            with mock.patch.object(public_check, 'run', side_effect=fake_run_suite):
                code = public_batch.run_layer(repo, out, plan, False, 30, forks=2, workers=4, lock_wait=30)
            self.assertEqual(0, code)
            self.assertGreaterEqual(peak[0], 2, 'Short suites must execute concurrently across suites')
            batch = json.loads((out / 'result.json').read_text(encoding='utf8'))
            self.assertEqual('passed', batch['status'])
            self.assertTrue(batch['sharedBuild']['reused'])
            self.assertIn('intensityProfile', batch)
            self.assertIn('cpuCapApplied', batch)
            self.assertIn('cpuCapReason', batch)
            self.assertEqual(suite_names, [row['name'] for row in batch['suites']])

    def test_short_and_long_fold_to_representative_counts_and_all_formats_expands(self):
        entry = Path(__file__).with_name('public_batch.py')
        for kind, expected_folded, expected_all in [('short', 93, 213), ('long', 17, 33)]:
            folded_proc = subprocess.run(
                [sys.executable, '-B', str(entry), '--kind', kind, '--list'],
                capture_output=True, text=True, check=True,
            )
            folded = json.loads(folded_proc.stdout)
            folded_ids = [c['id'] for row in folded['suites'] for c in row['plan']['scenarios']]
            self.assertEqual(expected_folded, len(folded_ids), kind)
            self.assertNotIn('allFormats', folded)

            expanded_proc = subprocess.run(
                [sys.executable, '-B', str(entry), '--kind', kind, '--all-formats', '--list'],
                capture_output=True, text=True, check=True,
            )
            expanded = json.loads(expanded_proc.stdout)
            expanded_ids = [c['id'] for row in expanded['suites'] for c in row['plan']['scenarios']]
            self.assertEqual(expected_all, len(expanded_ids), kind)
            self.assertTrue(expanded.get('allFormats'))
            self.assertTrue(set(folded_ids).issubset(set(expanded_ids)))
            if kind == 'short':
                for smoke in ('content-three-formats-ini', 'content-three-formats-json',
                              'content-three-formats-hjson', 'phase-five-mixed-start-short'):
                    self.assertIn(smoke, folded_ids)
            else:
                for guard in ('phase-five-mixed-core-chain', 'phase-five-mixed-session-chain'):
                    self.assertIn(guard, folded_ids)


if __name__ == '__main__':
    unittest.main()
