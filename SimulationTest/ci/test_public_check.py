"""Public CLI selection checks; no build, private input or test-runner mocking."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
from contextlib import contextmanager


_CACHED_REPO_SOURCE_NAMES = None
_CACHED_REPO_META = None
_CACHED_PRODUCTION_COMBAT_PR = None


def setUpModule():
    global _CACHED_REPO_SOURCE_NAMES, _CACHED_REPO_META, _CACHED_PRODUCTION_COMBAT_PR
    from public_check import REPO, plan_suite, repo_metadata_snapshot
    _CACHED_REPO_META = repo_metadata_snapshot(REPO)
    _CACHED_REPO_SOURCE_NAMES = {row[0] for row in _CACHED_REPO_META}
    _CACHED_PRODUCTION_COMBAT_PR = plan_suite(REPO, 'production-combat', 'pr', _CACHED_REPO_SOURCE_NAMES)


def tearDownModule():
    global _CACHED_REPO_SOURCE_NAMES, _CACHED_REPO_META, _CACHED_PRODUCTION_COMBAT_PR
    _CACHED_REPO_SOURCE_NAMES = None
    _CACHED_REPO_META = None
    _CACHED_PRODUCTION_COMBAT_PR = None


def _populate_minimal_repo(repo):
    from public_check import _EXPLICIT_BUILD_FILES, _EXPLICIT_TOOL_NAMES, _EXPLICIT_DEC_TOOL_NAMES
    dirs = {repo / 'SimulationTest/tools', repo / 'Decompile/tools'}
    dirs.update((repo / rel).parent for rel in _EXPLICIT_BUILD_FILES)
    for d in dirs:
        d.mkdir(parents=True, exist_ok=True)
    for rel in _EXPLICIT_BUILD_FILES:
        (repo / rel).write_bytes(b'')
    for name in _EXPLICIT_TOOL_NAMES:
        (repo / 'SimulationTest/tools' / name).write_bytes(b'')
    for name in _EXPLICIT_DEC_TOOL_NAMES:
        (repo / 'Decompile/tools' / name).write_bytes(b'')


@contextmanager
def owned_scenario_processes(specs):
    """Control only external scenario processes; use the actual public executor and receipts."""
    import shlex
    from public_check import identities
    from public_distribution import seal
    with tempfile.TemporaryDirectory(prefix='reforge-scenario-queue-') as temporary:
        repo=Path(temporary)
        _populate_minimal_repo(repo)
        package=repo/'package';(package/'bin').mkdir(parents=True)
        program='''import json,pathlib,subprocess,sys,time
args=sys.argv[1:]
def value(key): return args[args.index(key)+1]
if args[0]=='compare':
 out=pathlib.Path(value('--run')); row=json.loads((out/'lifecycle.json').read_text())
 assert row['ended']>row['started']; row['compared']=time.time()
 (out/'lifecycle.json').write_text(json.dumps(row)); raise SystemExit(0)
spec=json.loads(pathlib.Path(value('--scenario')).read_text())
out=pathlib.Path(value('--output'));out.mkdir(parents=True)
row={'started':time.time()};(out/'lifecycle.json').write_text(json.dumps(row))
if spec.get('barrier'):
 stop=time.monotonic()+3
 while len(list(out.parent.glob('*/lifecycle.json')))<2 and time.monotonic()<stop: time.sleep(.01)
if spec.get('child'):
 child=subprocess.Popen([sys.executable,'-c','import time;time.sleep(30)'])
 (out/'child.pid').write_text(str(child.pid))
if spec.get('delay'): time.sleep(spec['delay'])
row['ended']=time.time();(out/'lifecycle.json').write_text(json.dumps(row))
if spec.get('mutate'): pathlib.Path(__file__).with_name('changed-package.txt').write_text('owned mutation')
if spec.get('mutatePackageSameStat'):
 target=pathlib.Path(__file__)
 raw=target.read_bytes()
 assert len(raw)>0
 edited=(b'#' if raw[0:1]!=b'#' else b' ')+raw[1:]
 assert len(edited)==len(raw)
 st=target.stat()
 target.write_bytes(edited)
 import os
 os.utime(target, ns=(st.st_atime_ns, st.st_mtime_ns))
if spec.get('mutateContract'):
 target=pathlib.Path(value('--contract')); timestamps=target.stat()
 target.write_bytes(b'[]')
 import os
 os.utime(target, ns=(timestamps.st_atime_ns, timestamps.st_mtime_ns))
if spec.get('mutateComparator'):
 pathlib.Path(__file__).with_name('spider_platform.py').write_text('changed', encoding='utf8')
if spec.get('fail'): raise SystemExit(7)
if spec.get('noarchive'): raise SystemExit(0)
if args[0]=='session':
 row['compared']=time.time();(out/'lifecycle.json').write_text(json.dumps(row))
 (out/'result.json').write_text(json.dumps({'status':'passed','exitCode':0}))
else:
 run=out/'run-owned';(run/'comparison').mkdir(parents=True)
 (run/'comparison/result.json').write_text(json.dumps({'exitCode':0}))
 (run/'manifest.json').write_text(json.dumps({'complete':not spec.get('incomplete',False)}))
'''
        (package/'bin/fixture.py').write_text(program,encoding='utf8')
        (package/'bin/simulation-test.bat').write_text('@echo off\n"'+sys.executable+'" -B "%~dp0fixture.py" %*\n',encoding='utf8')
        (package/'bin/simulation-test').write_text('#!/bin/sh\nexec '+shlex.quote(sys.executable)+' -B "$(dirname "$0")/fixture.py" "$@"\n',encoding='utf8')
        (repo/'SimulationTest/tools/platform_scenario.py').write_text(program,encoding='utf8')
        cases=[]
        for index,spec in enumerate(specs):
            relative='scenarios/owned-'+str(index)+'.json';path=repo/'SimulationTest/public'/relative
            path.parent.mkdir(parents=True,exist_ok=True);path.write_text(json.dumps(spec),encoding='utf8')
            contract=path.with_name('contract-'+str(index)+'.json');contract.write_text('{}',encoding='utf8')
            cases.append(dict(id='owned-'+str(index),kind='long',backend=spec.get('backend','core'),
                              scenario=relative,contract=contract.relative_to(repo/'SimulationTest/public').as_posix()))
        plan=dict(suiteId='owned-processes',kind='long',inputScope='public',fixture=None,tests={},pythonTests=[],scenarios=cases)
        receipt=repo/'distribution.json';pin=seal(package,receipt,identities(repo))
        yield repo,plan,(receipt,pin)


class PublicSelectionTest(unittest.TestCase):
    def test_missing_representative_cross_backend_and_unregistered_equivalence_are_rejected_and_all_formats_expands(self):
        from public_check import plan_suite

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            public = root/'SimulationTest/public'
            (public/'suites').mkdir(parents=True)
            (public/'scenario.json').write_text('{}', encoding='utf8')
            (public/'contract.json').write_text('{}', encoding='utf8')
            (public/'scenario-equivalence.json').write_text('{"families":[]}', encoding='utf8')
            case = dict(id='example', scenario='scenario.json', contract='contract.json')
            # Missing representative rejected for both short and long
            for kind in ('long', 'short'):
                suite = dict(schemaVersion=1, suiteId='owned', **{kind: [dict(case, equivalentTo='representative')]})
                (public/'suites/owned.json').write_text(json.dumps(suite), encoding='utf8')
                with self.subTest(missing_rep=kind), self.assertRaisesRegex(ValueError, 'Invalid scenario equivalence'):
                    plan_suite(root, 'owned', kind, set())
            # Cross-backend equivalence rejected
            cross = dict(schemaVersion=1, suiteId='owned', short=[
                dict(case, id='representative', backend='core'),
                dict(case, id='example', backend='session', equivalentTo='representative'),
            ])
            (public/'suites/owned.json').write_text(json.dumps(cross), encoding='utf8')
            with self.assertRaisesRegex(ValueError, 'Invalid scenario equivalence'):
                plan_suite(root, 'owned', 'short', set())
            # Unregistered valid-shape equivalence rejected
            unreg = dict(schemaVersion=1, suiteId='owned', long=[
                dict(case, id='representative', backend='session'),
                dict(case, id='example', backend='session', equivalentTo='representative'),
            ])
            (public/'suites/owned.json').write_text(json.dumps(unreg), encoding='utf8')
            with self.assertRaisesRegex(ValueError, 'Unregistered scenario equivalence'):
                plan_suite(root, 'owned', 'long', set())
            # Registered Session + Long + Core-with-recompare folding passes and --all-formats restores aliases
            rep_s = dict(case, id='rep-s', backend='session')
            alias_s = dict(case, id='alias-s', backend='session')
            rep_c = dict(case, id='rep-c', backend='core', recompare=True, archiveAssertions='aa-beam')
            alias_c = dict(case, id='alias-c', backend='core')
            (public/'scenario-equivalence.json').write_text(json.dumps(dict(families=[
                dict(name='owned-session-long', suite='owned', category='long', backend='session', members=[rep_s, alias_s]),
                dict(name='owned-core-short', suite='owned', category='short', backend='core', members=[rep_c, alias_c]),
            ])), encoding='utf8')
            valid_suite = dict(
                schemaVersion=1, suiteId='owned',
                short=[rep_c, dict(alias_c, equivalentTo='rep-c')],
                long=[rep_s, dict(alias_s, equivalentTo='rep-s')],
            )
            (public/'suites/owned.json').write_text(json.dumps(valid_suite), encoding='utf8')
            folded_short = plan_suite(root, 'owned', 'short', set())
            self.assertEqual(['rep-c'], [c['id'] for c in folded_short['scenarios']])
            expanded_short = plan_suite(root, 'owned', 'short', set(), all_formats=True)
            self.assertEqual(['rep-c', 'alias-c'], [c['id'] for c in expanded_short['scenarios']])
            self.assertTrue(expanded_short['allFormats'])
            folded_long = plan_suite(root, 'owned', 'long', set())
            self.assertEqual(['rep-s'], [c['id'] for c in folded_long['scenarios']])
            expanded_long = plan_suite(root, 'owned', 'long', set(), all_formats=True)
            self.assertEqual(['rep-s', 'alias-s'], [c['id'] for c in expanded_long['scenarios']])

    def test_failure_and_dispatch_share_a_boundary_and_queued_work_does_not_start_after_failure(self):
        import threading
        import time
        from concurrent.futures import ThreadPoolExecutor
        from types import SimpleNamespace
        from unittest.mock import patch
        import public_scenarios

        submitting_second = threading.Event()
        failure_recorded = threading.Event()
        late_submissions, calls = [], []

        class StopSignal:
            def is_set(self):
                return failure_recorded.is_set()

            def set(self):
                failure_recorded.set()

        class DelayedAcceptancePool:
            """Exercise a slow executor acceptance and a submitted, not-yet-started job."""
            def __init__(self, max_workers):
                self.pool = ThreadPoolExecutor(max_workers=max_workers)
                self.count = 0

            def __enter__(self):
                self.pool.__enter__()
                return self

            def __exit__(self, *args):
                return self.pool.__exit__(*args)

            def submit(self, work, index):
                self.count += 1
                if self.count == 2:
                    submitting_second.set()
                    # If failure can win while this acceptance is pending, record it.
                    # A synchronized dispatch keeps failure outside this boundary;
                    # the timeout only bounds that deliberately blocked interleaving.
                    if failure_recorded.wait(0.1):
                        late_submissions.append(index)

                    def start_after_failure():
                        if not failure_recorded.wait(5):
                            raise AssertionError('The controlled first failure was not recorded')
                        return work(index)
                    return self.pool.submit(start_after_failure)
                return self.pool.submit(work, index)

        def execute(output, name, argv, cwd, timeout):
            calls.append(name)
            if name == 'first':
                if not submitting_second.wait(5):
                    raise AssertionError('The controlled second acceptance did not begin')
                return dict(argv=argv, passed=False, exitCode=7, elapsedSeconds=0,
                    startedUnix=time.time(), endedUnix=time.time(),
                    firstError=dict(kind='process-exit', exitCode=7))
            run = output/name/'run-owned'
            (run/'comparison').mkdir(parents=True)
            (run/'comparison/result.json').write_text('{"exitCode":0}', encoding='utf8')
            (run/'manifest.json').write_text('{"complete":true}', encoding='utf8')
            return dict(argv=argv, passed=True, exitCode=0, elapsedSeconds=0,
                startedUnix=time.time(), endedUnix=time.time(), firstError=None)

        with tempfile.TemporaryDirectory(prefix='reforge-stop-dispatch-boundary-') as temporary:
            output = Path(temporary)
            cases = [dict(id=name, kind='long', scenario='owned.json', contract='owned.json')
                     for name in ('first', 'later')]
            signals = SimpleNamespace(Lock=threading.Lock, Event=StopSignal)
            with patch.object(public_scenarios, 'threading', signals), \
                    patch.object(public_scenarios, 'ThreadPoolExecutor', DelayedAcceptancePool):
                result = public_scenarios.run_scenarios(output, output, cases, output, 2, 5, lambda case: None, execute)
            self.assertEqual(['failed', 'not-started'], [r['status'] for r in result['items']])
            self.assertEqual(['first'], calls)
            self.assertEqual([], late_submissions, 'An executor accepted work after the first failure was recorded')
            self.assertEqual([], result['items'][1]['commands'])
            self.assertFalse((output/'later').exists())
            self.assertEqual(7, result['firstError']['cause']['exitCode'])

    def test_cli_releases_build_locks_before_python_consumers_without_bypassing_other_owners(self):
        import shutil
        from public_check import REPO, identities, plan_suite, source_files
        from public_distribution import artifact_identities, seal
        sys.path.insert(0,str(REPO/'SimulationTest/tools'))
        from workflow import resources
        with tempfile.TemporaryDirectory(prefix='reforge-python-lock-phase-') as temporary:
            repo=Path(temporary).resolve()
            _populate_minimal_repo(repo)
            ci=repo/'SimulationTest/ci';ci.mkdir(parents=True,exist_ok=True)
            for name in ('public_check.py','public_distribution.py','development_check.py','python_check.py','public_scenarios.py'):
                shutil.copyfile(REPO/'SimulationTest/ci'/name,ci/name)
            for name in ('workflow.py','workflow_inputs.py','host_memory_limits.py'):
                shutil.copyfile(REPO/'SimulationTest/tools'/name,repo/'SimulationTest/tools'/name)
            (ci/'test_owned_lock.py').write_text(
                'import pathlib,sys,unittest\n'
                'root=pathlib.Path(__file__).resolve().parents[2]\n'
                'sys.path.insert(0,str(root/"SimulationTest/tools"))\n'
                'from workflow import resources\n'
                'class OwnLock(unittest.TestCase):\n'
                ' def test_real_nested_consumer(self):\n'
                '  with resources(["build:"+str(root/"Engine"),"build:"+str(root/"SimulationTest")]): pass\n',encoding='utf8')
            registry=repo/'SimulationTest/public/suites';registry.mkdir(parents=True,exist_ok=True)
            (registry/'owned-lock.json').write_text(json.dumps(dict(schemaVersion=1,suiteId='owned-lock',
                tests={},pythonTests=['SimulationTest/ci/test_owned_lock.py'])),encoding='utf8')
            plan=plan_suite(repo,'owned-lock','pr')
            package=repo/'package';package.mkdir();(package/'owned.jar').write_bytes(b'owned')
            compiled=repo/'compiled.bin';compiled.write_bytes(b'owned compiled fixture')
            receipt=repo/'prepared.json'
            pin=seal(package,receipt,identities(repo),kind='pr',preparation=dict(repo=str(repo),
                selection=[plan],tasks=[':installDist'],executions=[dict(task=':installDist',failure=None)],
                artifacts=artifact_identities([compiled])))
            entry=[sys.executable,'-B',str(ci/'public_check.py'),'--suite','owned-lock','--kind','pr']
            lock_tmp=repo/'lock-tmp';lock_tmp.mkdir()
            child_env={**os.environ,'TEMP':str(lock_tmp),'TMP':str(lock_tmp),'TMPDIR':str(lock_tmp),
                       'RWRE_WORKFLOW_LOCK_DIR':str(lock_tmp/'rw-reforge-workflow-locks')}
            accepted=repo/'accepted'
            result=subprocess.run(entry+['--output',str(accepted),'--distribution-receipt',str(receipt),
                '--distribution-sha256',pin],capture_output=True,timeout=30,env=child_env)
            self.assertEqual(0,result.returncode,result.stdout+result.stderr)
            measured=json.loads((accepted/'result.json').read_text(encoding='utf8'))
            self.assertEqual(1,measured['pythonCoverage'][0]['tests'])
            # A different live owner must still prevent the actual build phase.
            refused=repo/'refused'
            with mock.patch.dict(os.environ,{'RWRE_WORKFLOW_LOCK_DIR':str(lock_tmp/'rw-reforge-workflow-locks')}):
                with resources(['build:'+str(repo/'Engine'),'build:'+str(repo/'SimulationTest')]):
                    result=subprocess.run(entry+['--output',str(refused)],capture_output=True,timeout=30,env=child_env)
            self.assertNotEqual(0,result.returncode)
            saved=refused/'result.json'
            diagnostic=saved.read_text(encoding='utf8') if saved.exists() else (result.stdout+result.stderr).decode('utf8',errors='replace')
            self.assertIn('Resource occupied',diagnostic)
            if saved.exists():self.assertEqual([],json.loads(diagnostic)['commands'])

    def test_successful_process_without_complete_archive_is_a_failed_scenario(self):
        from public_check import run
        for spec in ({'noarchive':True},{'incomplete':True}):
            with self.subTest(spec=spec),owned_scenario_processes([spec,{}]) as (repo,plan,prepared):
                output=repo/'result'
                self.assertEqual(1,run(repo,output,plan,prepared,10,1,1))
                result=json.loads((output/'result.json').read_text(encoding='utf8'))
                self.assertEqual(['failed','not-started'],[r['status'] for r in result['scenarioExecution']['items']])
                self.assertEqual(0,result['scenarioExecution']['items'][0]['commands'][0]['exitCode'])
                self.assertEqual([],result['archives'])

    def test_timeout_cleans_real_owned_child_and_never_starts_remaining_scenario(self):
        import os
        from public_check import run
        def alive(pid):
            if os.name=='nt':
                import ctypes
                k=ctypes.WinDLL('kernel32',use_last_error=True)
                k.OpenProcess.restype=ctypes.c_void_p
                k.WaitForSingleObject.argtypes=[ctypes.c_void_p,ctypes.c_ulong]
                k.CloseHandle.argtypes=[ctypes.c_void_p]
                handle=k.OpenProcess(0x100000,False,pid)
                if not handle:return False
                try:return k.WaitForSingleObject(handle,0)==258
                finally:k.CloseHandle(handle)
            stat=Path('/proc')/str(pid)/'stat'
            if stat.exists() and stat.read_text().rsplit(')',1)[1].split()[0]=='Z':return False
            try:os.kill(pid,0);return True
            except ProcessLookupError:return False
        with owned_scenario_processes([{'delay':30,'child':True},{'delay':30},{}]) as (repo,plan,prepared):
            output=repo/'result';pid=None
            try:
                self.assertEqual(1,run(repo,output,plan,prepared,0.3,1,2))
                queue=json.loads((output/'scenario-execution.json').read_text(encoding='utf8'))
                self.assertEqual('timeout',queue['firstError']['cause']['kind'])
                self.assertEqual(['failed','failed','not-started'],[r['status'] for r in queue['items']])
                pid=int((output/'owned-0/child.pid').read_text())
                self.assertFalse(alive(pid),'The real scenario child escaped timeout tree cleanup')
                self.assertFalse((output/'owned-2').exists())
            finally:
                if pid and alive(pid):
                    if os.name=='nt':subprocess.run(['taskkill','/PID',str(pid),'/T','/F'],capture_output=True,timeout=10)
                    else:
                        import signal
                        os.kill(pid,signal.SIGKILL)

    def test_conflicting_session_outputs_are_refused_before_any_process_and_package_drift_stops_dispatch(self):
        from public_check import run
        with owned_scenario_processes([{'backend':'session'},{}]) as (repo,plan,prepared):
            plan['scenarios'][0]['recompare']=True
            plan['scenarios'][1]['id']='owned-0-recompare'
            output=repo/'conflict'
            self.assertEqual(1,run(repo,output,plan,prepared,10,1,2))
            result=json.loads((output/'result.json').read_text(encoding='utf8'))
            self.assertEqual([],result['commands'])
            self.assertEqual(['not-started','not-started'],[r['status'] for r in result['scenarioExecution']['items']])
        with owned_scenario_processes([{'delay':.01,'mutate':True,'barrier':True},
                                       {'delay':.05,'barrier':True},{}]) as (repo,plan,prepared):
            output=repo/'changed'
            self.assertEqual(1,run(repo,output,plan,prepared,10,1,2))
            result=json.loads((output/'result.json').read_text(encoding='utf8'))
            self.assertIn('members or dependency bytes',result['scenarioExecution']['firstError']['error'])
            self.assertEqual('not-started',result['scenarioExecution']['items'][2]['status'])
            self.assertFalse((output/'owned-2').exists())

    def test_scenario_receipt_measures_identity_checks_and_archive_work(self):
        from public_check import run
        from public_scenarios import session_timeout_seconds
        self.assertEqual(300, session_timeout_seconds({'kind': 'long'}, 900))
        self.assertEqual(300, session_timeout_seconds({'kind': 'long'}, 600))
        self.assertEqual(180, session_timeout_seconds({'kind': 'short'}, 600))
        self.assertEqual(10, session_timeout_seconds({'kind': 'long'}, 10))
        with owned_scenario_processes([{'backend': 'session'}]) as (repo, plan, prepared):
            output = repo/'timed'
            self.assertEqual(0, run(repo, output, plan, prepared, 10, 1, 1))
            result = json.loads((output/'result.json').read_text(encoding='utf8'))
            self.assertIn('--timeout', result['commands'][0]['argv'])
            self.assertIn('--read-only-inputs', result['commands'][0]['argv'])
            self.assertEqual(['owned-0'], [cmd['name'] for cmd in result['commands']])
            self.assertGreater(result['identityChecks']['scenario']['count'], 0)
            self.assertGreaterEqual(result['identityChecks']['scenario']['elapsedSeconds'], 0)
            queue = result['scenarioExecution']
            self.assertGreater(queue['elapsedSeconds'], 0)
            row, = queue['items']
            self.assertGreaterEqual(row['archiveSeconds'], 0)
            self.assertGreater(row['commands'][0]['elapsedSeconds'], 0)

    def test_same_length_and_timestamp_contract_drift_stops_next_scenario(self):
        from public_check import run
        with owned_scenario_processes([{'mutateContract': True}, {}]) as (repo, plan, prepared):
            output = repo/'changed'
            self.assertEqual(1, run(repo, output, plan, prepared, 10, 1, 1))
            result = json.loads((output/'result.json').read_text(encoding='utf8'))
            queue = result['scenarioExecution']
            self.assertIn('Public scenario input changed', queue['firstError']['error'])
            self.assertEqual(['failed', 'not-started'], [row['status'] for row in queue['items']])
            self.assertEqual(0, queue['items'][0]['commands'][0]['exitCode'])

    def test_changed_session_comparator_dependency_prevents_independent_recompare(self):
        from public_check import run
        with owned_scenario_processes([{'backend': 'session', 'mutateComparator': True}, {}]) as (repo, plan, prepared):
            output = repo/'changed'
            self.assertEqual(1, run(repo, output, plan, prepared, 10, 1, 1))
            queue = json.loads((output/'scenario-execution.json').read_text(encoding='utf8'))
            self.assertIn('Public Session comparator changed: spider_platform.py', queue['firstError']['error'])
            self.assertEqual(['failed', 'not-started'], [row['status'] for row in queue['items']])
            self.assertEqual(['owned-0'], [command['name'] for command in queue['items'][0]['commands']])

    def test_standalone_package_drift_after_build_prevents_first_dispatch(self):
        import shutil
        from public_check import run
        with owned_scenario_processes([{}]) as (repo, plan, _):
            project = repo/'SimulationTest'
            package = project/'build/install/simulation-test'
            shutil.copytree(repo/'package', package)
            package_member = package/'bin/fixture.py'
            python_case = project/'ci/test_replace_package.py'
            python_case.parent.mkdir()
            python_case.write_text(
                'import unittest\nfrom pathlib import Path\n'
                'class ReplacePackage(unittest.TestCase):\n'
                f' def test_publish_replacement(self): Path({str(package_member)!r}).write_bytes(b"replacement")\n',
                encoding='utf8')
            from public_check import REPO
            shutil.copyfile(REPO/'SimulationTest/ci/python_check.py', project/'ci/python_check.py')
            (project/'gradlew').write_text('#!/bin/sh\nexit 0\n', encoding='utf8')
            (project/'gradlew.bat').write_text('@exit /b 0\n', encoding='utf8')
            plan['pythonTests'] = ['SimulationTest/ci/test_replace_package.py']
            output = repo/'changed'
            self.assertEqual(1, run(repo, output, plan, None, 10, 1, 1))
            queue = json.loads((output/'scenario-execution.json').read_text(encoding='utf8'))
            self.assertIn('Scenario distribution changed', queue['firstError']['error'])
            self.assertEqual('not-started', queue['items'][0]['status'])
            self.assertEqual([], queue['items'][0]['commands'])

    def test_standalone_same_stat_package_mutation_during_scenario_fails_final_byte_closeout(self):
        from public_check import run
        with owned_scenario_processes([{'mutatePackageSameStat': True}]) as (repo, plan, _):
            project = repo/'SimulationTest'
            package = project/'build/install/simulation-test'
            shutil.copytree(repo/'package', package)
            (project/'gradlew').write_text('#!/bin/sh\nexit 0\n', encoding='utf8')
            (project/'gradlew.bat').write_text('@exit /b 0\n', encoding='utf8')
            output = repo/'same-stat-package-tamper'
            self.assertEqual(1, run(repo, output, plan, None, 10, 1, 1))
            saved = json.loads((output/'result.json').read_text(encoding='utf8'))
            self.assertEqual('execution-failed', saved['status'])
            self.assertIn('Scenario distribution changed during verification', saved['error'])
            self.assertGreaterEqual(saved['identityChecks']['final-package']['count'], 1)

    def test_source_closure_and_metadata_snapshot_reject_symlinks_and_junctions(self):
        from unittest.mock import patch
        from public_check import identities, python_source_closure, repo_metadata_snapshot, source_files
        with tempfile.TemporaryDirectory(prefix='reforge-symlink-guard-') as tmp:
            base = Path(tmp)
            repo = base/'repo'
            _populate_minimal_repo(repo)
            outside = base/'outside'
            outside.mkdir()
            secret_py = outside/'injected.py'
            secret_py.write_text('# outside\n', encoding='utf8')
            ci_dir = repo/'SimulationTest/ci'
            ci_dir.mkdir(parents=True, exist_ok=True)
            (ci_dir/'legit.py').write_text('# ok\n', encoding='utf8')
            p003_dir = repo/'Decompile/tools/p003'
            p003_dir.mkdir(parents=True, exist_ok=True)
            (p003_dir/'legit_p003.py').write_text('# ok\n', encoding='utf8')

            # Verify baseline clean repo passes all four functions
            self.assertTrue(source_files(repo))
            self.assertTrue(identities(repo))
            self.assertTrue(repo_metadata_snapshot(repo))
            self.assertIn('SimulationTest/ci/legit.py', python_source_closure(repo))

            # 1) Real filesystem link/junction check (junction on Windows requires zero elevation; os.symlink on POSIX/DevMode)
            link_dir = ci_dir/'linked_subdir'
            created_real_link = False
            try:
                os.symlink(outside, link_dir, target_is_directory=True)
                created_real_link = True
            except OSError:
                if os.name == 'nt':
                    proc = subprocess.run(['cmd', '/c', 'mklink', '/J', str(link_dir), str(outside)], capture_output=True)
                    created_real_link = (proc.returncode == 0)
            if created_real_link:
                try:
                    for fn in (source_files, identities, repo_metadata_snapshot, python_source_closure):
                        with self.assertRaisesRegex(ValueError, 'symlink'):
                            fn(repo)
                finally:
                    if os.name == 'nt' and link_dir.exists():
                        os.rmdir(link_dir)
                    else:
                        link_dir.unlink(missing_ok=True)

            # 2) Deterministic entry-level & root-level symlink rejection across _SOURCE_TREE_ROOTS, p003, and explicit files
            real_is_symlink = Path.is_symlink
            for target_rel in ('SimulationTest/ci', 'Decompile/tools/p003', 'SimulationTest/tools/workflow.py'):
                target_path = repo / target_rel
                with patch.object(Path, 'is_symlink', autospec=True,
                                  side_effect=lambda self_p, tp=target_path: True if self_p == tp else real_is_symlink(self_p)):
                    for fn in (source_files, identities, repo_metadata_snapshot, python_source_closure):
                        with self.assertRaisesRegex(ValueError, 'symlink'):
                            fn(repo)
            build_path = repo / 'SimulationTest/build.gradle.kts'
            with patch.object(Path, 'is_symlink', autospec=True,
                              side_effect=lambda self_p, tp=build_path: True if self_p == tp else real_is_symlink(self_p)):
                for fn in (source_files, identities, repo_metadata_snapshot):
                    with self.assertRaisesRegex(ValueError, 'symlink'):
                        fn(repo)

    def test_scenario_failure_stops_dispatch_preserves_inflight_success_and_original_exit(self):
        from public_check import run
        with owned_scenario_processes([{'delay':.01,'fail':True,'barrier':True},
                                       {'delay':.05,'barrier':True},{}]) as (repo,plan,prepared):
            output=repo/'result'
            self.assertEqual(1,run(repo,output,plan,prepared,20,1,2))
            result=json.loads((output/'result.json').read_text(encoding='utf8'))
            queue=result['scenarioExecution']
            self.assertEqual(['failed','passed','not-started'],[r['status'] for r in queue['items']])
            self.assertEqual(7,queue['firstError']['cause']['exitCode'])
            self.assertEqual('process-exit',queue['firstError']['cause']['kind'])
            self.assertFalse((output/'owned-2').exists())
            self.assertEqual(['owned-1'],[r['id'] for r in result['archives']])

    def test_parallel_scenarios_keep_registration_order_and_session_compare_inside_its_item(self):
        from public_check import run
        with owned_scenario_processes([{'delay':.05,'barrier':True},
                                       {'delay':.01,'barrier':True,'backend':'session'}]) as (repo,plan,prepared):
            output=repo/'result'
            self.assertEqual(0,run(repo,output,plan,prepared,20,1,2))
            result=json.loads((output/'result.json').read_text(encoding='utf8'))
            self.assertEqual(['owned-0','owned-1'],[r['id'] for r in result['archives']])
            first=json.loads((output/'owned-0/lifecycle.json').read_text())
            second=json.loads((output/'owned-1/lifecycle.json').read_text())
            self.assertLess(second['started'],first['ended'],'Independent scenario processes must overlap')
            self.assertGreaterEqual(second['compared'],second['ended'])
            self.assertEqual(['passed','passed'],[r['status'] for r in result['scenarioExecution']['items']])
            self.assertEqual(2,result['scenarioExecution']['peakRunning'])

    def test_scenario_workers_are_bounded_and_listing_keeps_build_and_scenario_phases_separate(self):
        from contextlib import redirect_stderr, redirect_stdout
        import io
        from unittest.mock import patch
        import public_batch
        import public_check
        expected_default_forks = public_check.default_test_forks()

        def invoke_inproc(mod, argv):
            out, err = io.StringIO(), io.StringIO()
            with patch.object(sys, 'argv', [mod.__file__, *argv]), redirect_stdout(out), redirect_stderr(err):
                try:
                    code = mod.main()
                except SystemExit as exc:
                    code = exc.code if isinstance(exc.code, int) else 1
            return code, out.getvalue(), err.getvalue()

        with tempfile.TemporaryDirectory(prefix='reforge-scenario-workers-') as temporary:
            output=Path(temporary)/'must-not-exist'
            scopes = [
                ('public_check.py', public_check, ['--suite','production-combat','--kind','pr']),
                ('public_batch.py', public_batch, ['--kind','pr']),
            ]
            # Real subprocess CLI contract smoke on public_batch.py (public_check.py real CLI is covered below)
            proc = subprocess.run(
                [sys.executable, '-B', str(Path(__file__).with_name('public_batch.py')), '--kind', 'pr', '--list'],
                capture_output=True, text=True,
            )
            self.assertEqual(0, proc.returncode, proc.stderr)
            self.assertEqual(
                public_batch.default_scenario_workers('pr', None),
                json.loads(proc.stdout)['scenarioConcurrency']['requested'],
            )
            ac_kw = dict(avail_memory_gib=18.0, on_battery=False, power_saver=False)
            self.assertEqual(2, public_batch.default_scenario_workers('pr', None, cloud=True, cpu_count=16, memory_gib=32.0))
            self.assertEqual(4, public_batch.default_scenario_workers('pr', None, cloud=False, cpu_count=16, memory_gib=32.0, **ac_kw))
            self.assertEqual(4, public_batch.default_scenario_workers('long', None, cloud=False, cpu_count=16, memory_gib=32.0, **ac_kw))
            self.assertEqual(8, public_batch.default_scenario_workers('pr', None, cloud=False, cpu_count=16, memory_gib=32.0, intensity='full', **ac_kw))
            self.assertEqual(6, public_batch.default_scenario_workers('long', None, cloud=False, cpu_count=16, memory_gib=32.0, intensity='full', **ac_kw))
            self.assertEqual(6, public_batch.default_scenario_workers('pr', None, cloud=False, cpu_count=12, memory_gib=32.0, intensity='full', **ac_kw))
            self.assertEqual(4, public_batch.default_scenario_workers('pr', None, cloud=False, cpu_count=8, memory_gib=32.0, **ac_kw))
            self.assertEqual(2, public_batch.default_scenario_workers('pr', None, cloud=False, cpu_count=4, memory_gib=32.0, **ac_kw))
            self.assertEqual(2, public_batch.default_scenario_workers('pr', None, cloud=False, cpu_count=16, memory_gib=32.0, intensity='eco', **ac_kw))
            for filename, mod, scope in scopes:
                for workers in (1,2,4,6,8):
                    code, stdout_text, stderr_text = invoke_inproc(
                        mod, [*scope, '--list', '--output', str(output), '--scenario-workers', str(workers)])
                    self.assertEqual(0, code, stderr_text)
                    plan = json.loads(stdout_text)
                    self.assertEqual(workers, plan['scenarioConcurrency']['requested'])
                    self.assertEqual('after-build-and-tests', plan['scenarioConcurrency']['phase'])
                    self.assertEqual(expected_default_forks, plan['testConcurrency']['requested'])
                for invalid in ('0','3','5','7','9','-1','two'):
                    code, _, _ = invoke_inproc(
                        mod, [*scope, '--output', str(output), '--scenario-workers', invalid])
                    self.assertEqual(2, code)
                self.assertFalse(output.exists())

    def test_prepared_pr_still_executes_selected_python_and_rejects_a_long_package(self):
        from public_check import run, identities
        from public_distribution import seal, artifact_identities
        with tempfile.TemporaryDirectory(prefix='reforge-pr-consumer-') as temporary:
            repo = Path(temporary)
            _populate_minimal_repo(repo)
            ci = repo/'SimulationTest/ci'
            ci.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(Path(__file__).with_name('python_check.py'), ci/'python_check.py')
            test = ci/'test_owned.py'
            test.write_text('import unittest\nclass Current(unittest.TestCase):\n def test_current(self): self.assertEqual(2,1+1)\n', encoding='utf8')
            package = repo/'package'; package.mkdir()
            (package/'app.jar').write_bytes(b'owned package fixture; no JVM launch')
            compiled = repo/'compiled'; compiled.mkdir()
            (compiled/'owned.bin').write_bytes(b'owned preparation identity fixture')
            plan = dict(suiteId='owned', kind='pr', inputScope='public', fixture=None,
                        tests={}, pythonTests=['SimulationTest/ci/test_owned.py'], scenarios=[])
            preparation = dict(repo=str(repo.resolve()), selection=[plan], tasks=[':installDist'],
                executions=[dict(task=':installDist', failure=None)], artifacts=artifact_identities([compiled]))
            source = identities(repo)
            pr = repo/'pr.json'; pr_pin = seal(package, pr, source, kind='pr', preparation=preparation)
            output = repo/'accepted'
            self.assertEqual(0, run(repo, output, plan, (pr, pr_pin)))
            result = json.loads((output/'result.json').read_text(encoding='utf8'))
            self.assertEqual(1, result['pythonCoverage'][0]['tests'])
            self.assertTrue(result['commands'][0]['argv'])
            long = repo/'long.json'; long_pin = seal(package, long, source)
            refused = repo/'refused'
            self.assertEqual(1, run(repo, refused, plan, (long, long_pin)))
            self.assertEqual([], json.loads((refused/'result.json').read_text(encoding='utf8'))['commands'])

    def test_native_driver_and_capture_contract_are_in_the_isolated_source_closure(self):
        names=_CACHED_REPO_SOURCE_NAMES
        self.assertTrue('SimulationTest/tools/platform_windows.py' in names,'Shared native driver missing')
        self.assertTrue('SimulationTest/tools/owned_window.py' in names,'Owned capture/input guard missing')
        self.assertTrue('SimulationTest/tools/test_owned_window.py' in names,'Owned capture contract missing')
        self.assertTrue('SimulationTest/tools/action_layout.py' in names,'Drawn action locator missing')
        self.assertTrue('SimulationTest/tools/test_action_layout.py' in names,'Drawn action contract missing')

    def test_transport_contract_survives_an_isolated_source_copy(self):
        names=_CACHED_REPO_SOURCE_NAMES
        self.assertIn('SimulationTest/tools/test_transport_platform.py',names)

    def test_air_transport_uses_registered_public_mechanisms_and_all_three_format_scenarios(self):
        from public_check import REPO, plan_suite
        plan=_CACHED_PRODUCTION_COMBAT_PR
        all_plan=plan_suite(REPO, 'production-combat', 'pr', _CACHED_REPO_SOURCE_NAMES, all_formats=True)
        self.assertIn('com.rustedwarfare.reforge.core.content.DropshipContentFailureTest',plan['tests']['core'])
        self.assertIn('com.rustedwarfare.reforge.client.DropshipProductionSandboxTest',plan['tests']['client'])
        self.assertIn('com.rustedwarfare.reforge.pc.DropshipOriginalProfileTest',plan['tests']['pc'])
        self.assertNotIn('com.rustedwarfare.reforge.testing.DropshipProductionSessionTest',plan['tests']['tools'])
        cases={row['id']:row for row in plan['scenarios']}
        all_cases={row['id']:row for row in all_plan['scenarios']}
        eq_families={f['name']: [m['id'] for m in f['members']] for f in json.loads((REPO/'SimulationTest/public/scenario-equivalence.json').read_bytes())['families']}
        self.assertEqual('core', cases['air-transport-json-short']['backend'])
        self.assertEqual('session', cases['air-transport-json-production-chain']['backend'])
        self.assertEqual(['air-transport-json-short', 'air-transport-ini-short', 'air-transport-hjson-short'], eq_families['air-transport-short'])
        self.assertEqual(['air-transport-json-production-chain', 'air-transport-ini-production-chain', 'air-transport-hjson-production-chain'], eq_families['air-transport-production-chain'])
        for fmt in ('ini','json','hjson'):
            self.assertEqual('core',all_cases['air-transport-'+fmt+'-short']['backend'])
            self.assertEqual('session',all_cases['air-transport-'+fmt+'-production-chain']['backend'])
            contract = REPO/'SimulationTest/public'/all_cases['air-transport-'+fmt+'-production-chain']['contract']
            self.assertEqual('air-transport', json.loads(contract.read_bytes())['history']['productionSession'])
        names=_CACHED_REPO_SOURCE_NAMES
        for name in ('air_transport_fixture.py','air_transport_scenarios.py'):
            self.assertIn('SimulationTest/tools/'+name,names)

    def test_aa_beam_uses_the_public_mechanisms_and_three_format_core_and_session_contracts(self):
        from public_check import REPO, plan_suite
        plan=_CACHED_PRODUCTION_COMBAT_PR
        all_plan=plan_suite(REPO, 'production-combat', 'pr', _CACHED_REPO_SOURCE_NAMES, all_formats=True)
        for module,name in [('core','core.sim.AaBeamBehaviorAndCombatTest'),('client','client.AaBeamClientAndSandboxTest'),
                            ('pc','pc.AaBeamOriginalProfileTest')]:
            self.assertIn('com.rustedwarfare.reforge.'+name,plan['tests'][module])
        cases={row['id']:row for row in plan['scenarios']}
        all_cases={row['id']:row for row in all_plan['scenarios']}
        eq_families={f['name']: [m['id'] for m in f['members']] for f in json.loads((REPO/'SimulationTest/public/scenario-equivalence.json').read_bytes())['families']}
        for family, test in [('aa-beam', 'AaBeam'), ('air-transport', 'Dropship'), ('transport', 'LandingCraft')]:
            self.assertNotIn('com.rustedwarfare.reforge.testing.'+test+'ArchiveTest', plan['tests']['tools'])
            self.assertEqual(family, cases[family+'-json-short']['archiveAssertions'])
            self.assertIs(cases[family+'-json-short']['recompare'], True)
            self.assertEqual([family+'-json-short', family+'-ini-short', family+'-hjson-short'], eq_families[family+'-short'])
        for fmt in ('ini','json','hjson'):
            self.assertEqual('core',all_cases['aa-beam-'+fmt+'-short']['backend'])
            aa = 'aa-beam-'+fmt+'-production-chain'
            afterburn = all_cases['afterburn-'+fmt+'-production-chain']
            self.assertNotIn(aa, all_cases)
            public = REPO/'SimulationTest/public'
            old = json.loads((public/'platform/scenarios'/(aa+'.json')).read_bytes())
            new = json.loads((public/afterburn['scenario']).read_bytes())
            self.assertEqual(23, len(old['intents']))
            self.assertEqual(old['intents'], new['intents'][:23])
            self.assertEqual(old['inputs'], new['inputs'])
            self.assertEqual(old['waitPlan'], {name: new['waitPlan'][name] for name in old['waitPlan']})
            old_contract = json.loads((public/'platform/contracts'/(aa+'.json')).read_bytes())
            new_contract = json.loads((public/afterburn['contract']).read_bytes())
            self.assertEqual(old_contract['rules'], new_contract['rules'][:23])
            self.assertEqual(old_contract['history']['finalUnits'],
                             new_contract['history']['unitsAfterIntents']['stop-home'])
        names=_CACHED_REPO_SOURCE_NAMES
        for name in ('aa_beam_fixture.py','aa_beam_scenarios.py','test_aa_beam_archive.py'):
            self.assertIn('SimulationTest/tools/'+name,names)

    def test_afterburn_registers_actions_trail_and_all_three_normal_production_contracts(self):
        from public_check import REPO, plan_suite
        plan=_CACHED_PRODUCTION_COMBAT_PR
        all_plan=plan_suite(REPO, 'production-combat', 'pr', _CACHED_REPO_SOURCE_NAMES, all_formats=True)
        for module,names in {
            'core':['core.content.AfterburnContentTest','core.sim.AfterburnActionTest','core.sim.AfterburnLifecycleTest'],
            'client':['client.AfterburnInputTest','client.AfterburnTrailTest'],
            'tools':['testing.AfterburnArchiveTest']}.items():
            for name in names:self.assertIn('com.rustedwarfare.reforge.'+name,plan['tests'][module])
        cases={row['id']:row for row in plan['scenarios']}
        all_cases={row['id']:row for row in all_plan['scenarios']}
        eq_families={f['name']: [m['id'] for m in f['members']] for f in json.loads((REPO/'SimulationTest/public/scenario-equivalence.json').read_bytes())['families']}
        self.assertEqual('core', cases['afterburn-json-short']['backend'])
        self.assertEqual('session', cases['afterburn-json-production-chain']['backend'])
        self.assertEqual(['afterburn-json-short', 'afterburn-ini-short', 'afterburn-hjson-short'], eq_families['afterburn-short'])
        self.assertEqual(['afterburn-json-production-chain', 'afterburn-ini-production-chain', 'afterburn-hjson-production-chain'], eq_families['afterburn-production-chain'])
        for fmt in ('ini','json','hjson'):
            self.assertEqual('core',all_cases['afterburn-'+fmt+'-short']['backend'])
            self.assertEqual('session',all_cases['afterburn-'+fmt+'-production-chain']['backend'])
            contract = REPO/'SimulationTest/public'/all_cases['afterburn-'+fmt+'-production-chain']['contract']
            self.assertEqual('aa-afterburn', json.loads(contract.read_bytes())['history']['productionSession'])
        self.assertIn('SimulationTest/tools/test_afterburn_platform.py',plan['pythonTests'])
        names=_CACHED_REPO_SOURCE_NAMES
        self.assertIn('SimulationTest/tools/afterburn_scenarios.py',names)

    def test_bunker_registers_three_format_core_and_normal_session_chains_and_independent_checks(self):
        from public_check import REPO, plan_suite
        plan=_CACHED_PRODUCTION_COMBAT_PR
        all_plan=plan_suite(REPO, 'production-combat', 'pr', _CACHED_REPO_SOURCE_NAMES, all_formats=True)
        for module,names in {
            'core':['core.content.BunkerContentTest','core.sim.BunkerActionTest','core.sim.BunkerWeaponTest',
                    'core.sim.BunkerFootprintTest','core.sim.BunkerHeightTest','core.sim.BunkerLifecycleTest',
                    'core.sim.BunkerProductionTest','core.sim.BunkerTransactionTest','core.sim.BunkerValidationTest'],
            'client':['client.BunkerProjectionTest','client.BunkerSandboxTest'],
            'pc':['pc.BunkerOriginalProfileTest'],
            'tools':['testing.BunkerArchiveTest','testing.BunkerProductionSessionTest']}.items():
            for name in names:self.assertIn('com.rustedwarfare.reforge.'+name,plan['tests'][module])
        cases={row['id']:row for row in plan['scenarios']}
        all_cases={row['id']:row for row in all_plan['scenarios']}
        equivalence = json.loads((REPO/'SimulationTest/public/scenario-equivalence.json').read_bytes())
        bunker = next(row for row in equivalence['families'] if row['name'] == 'bunker-short')
        bunker_sess = next(row for row in equivalence['families'] if row['name'] == 'bunker-production-chain')
        self.assertEqual('core', cases['bunker-json-short']['backend'])
        self.assertEqual('session', cases['bunker-json-production-chain']['backend'])
        self.assertEqual(['bunker-json-short', 'bunker-ini-short', 'bunker-hjson-short'],
                         [member['id'] for member in bunker['members']])
        self.assertEqual(['bunker-json-production-chain', 'bunker-ini-production-chain', 'bunker-hjson-production-chain'],
                         [member['id'] for member in bunker_sess['members']])
        for fmt in ('ini','json','hjson'):
            self.assertEqual('session',all_cases['bunker-'+fmt+'-production-chain']['backend'])
        self.assertIn('SimulationTest/tools/test_bunker_platform.py',plan['pythonTests'])
        names=_CACHED_REPO_SOURCE_NAMES
        for name in ('bunker_fixture.py','bunker_scenarios.py','test_bunker_platform.py'):
            self.assertIn('SimulationTest/tools/'+name,names)

    def test_the_shared_live_reader_and_its_contract_survive_an_isolated_source_copy(self):
        names=_CACHED_REPO_SOURCE_NAMES
        self.assertTrue('SimulationTest/tools/diagnostic_reader.py' in names,'Shared live reader missing from isolated source')
        self.assertTrue('SimulationTest/tools/test_diagnostic_reader.py' in names,'Live reader contract missing from isolated source')

    def test_public_record_chain_fixture_is_in_the_isolated_source_closure(self):
        from public_check import REPO, python_source_closure
        names=_CACHED_REPO_SOURCE_NAMES
        self.assertIn('SimulationTest/fixtures/record-chain/scenario.json',names)
        self.assertIn('SimulationTest/fixtures/record-chain/contract.json',names)
        meta_names = [row[0] for row in _CACHED_REPO_META]
        self.assertEqual(sorted(names), meta_names)
        py_names = python_source_closure(REPO)
        self.assertTrue(py_names.issubset(names))
        for p in names:
            if p.startswith(('SimulationTest/ci/', 'SimulationTest/tools/', 'Decompile/tools/', 'Engine/research/python/')) and p.endswith('.py'):
                self.assertIn(p, py_names)
        # Verify :Engine:research and all 8 packaging/icon/audio build scripts & unit tests are tracked
        self.assertIn('Engine/research/build.gradle.kts', names)
        self.assertTrue(any(p.startswith('Engine/research/src/') for p in names))
        self.assertIn('Engine/research/python/tests/test_rwre_client.py', py_names)
        for dec_script in (
            'package_portable_windows.py', 'test_package_portable_windows.py',
            'package_android_apk.py', 'test_package_android_apk.py',
            'build_app_icons.py', 'test_build_app_icons.py',
            'build_cc0_sfx.py', 'test_build_cc0_sfx.py',
        ):
            self.assertIn('Decompile/tools/' + dec_script, names)
            self.assertIn('Decompile/tools/' + dec_script, py_names)

    def test_portable_corner_and_failure_preservation_mechanisms_are_not_left_out(self):
        from contextlib import redirect_stdout
        import io
        from unittest.mock import patch
        import public_check
        for name, module, classes in [
            ('content-movement-knowledge', 'core', ['com.rustedwarfare.reforge.core.sim.CornerCaptureTest']),
            ('platform-basics', 'pc', ['com.rustedwarfare.reforge.pc.EvidenceInitializationFailureTest',
                                     'com.rustedwarfare.reforge.pc.FailurePreservationTest']),
        ]:
            out = io.StringIO()
            with patch.object(sys, 'argv', [public_check.__file__, '--suite', name, '--kind', 'mechanism', '--list']), redirect_stdout(out):
                self.assertEqual(0, public_check.main())
            for cls in classes:
                self.assertIn(cls, json.loads(out.getvalue())['tests'][module])

    def test_tooling_includes_complete_layer_contract_tests(self):
        from contextlib import redirect_stdout
        import io
        from unittest.mock import patch
        import public_check
        out = io.StringIO()
        with patch.object(sys, 'argv', [public_check.__file__, '--suite', 'tooling', '--kind', 'mechanism', '--list']), redirect_stdout(out):
            self.assertEqual(0, public_check.main())
        self.assertIn('SimulationTest/ci/test_public_batch.py', json.loads(out.getvalue())['pythonTests'])

    def test_tooling_plan_names_python_and_jvm_mechanisms_without_specialist_execution(self):
        from contextlib import redirect_stdout
        import io
        from unittest.mock import patch
        import public_check
        out = io.StringIO()
        with patch.object(sys, 'argv', [public_check.__file__, '--suite', 'tooling', '--kind', 'mechanism', '--list']), redirect_stdout(out):
            self.assertEqual(0, public_check.main())
        plan = json.loads(out.getvalue())
        self.assertIn('com.rustedwarfare.reforge.testing.cross.CrossComparisonTest', plan['tests']['tools'])
        self.assertIn('SimulationTest/tools/test_workflow.py', plan['pythonTests'])
        self.assertIn('Decompile/tools/p003/test_original_input_transform.py', plan['pythonTests'])
        self.assertNotIn('SimulationTest/tools/test_original_preparation_v2.py', plan['pythonTests'])
        self.assertEqual([], plan['scenarios'])

    def test_named_plan_lists_mechanisms_and_continuous_scenario_without_running(self):
        entry = Path(__file__).with_name('public_check.py')
        with tempfile.TemporaryDirectory(prefix='reforge-suite-cli-') as tmp:
            output = Path(tmp) / 'must-not-be-created'
            result = subprocess.run([sys.executable, '-B', str(entry), '--suite',
                                     'content-movement-knowledge', '--kind', 'all', '--list',
                                     '--output', str(output)], capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            plan = json.loads(result.stdout)
            self.assertEqual('public.content-movement-knowledge.v1', plan['suiteId'])
            self.assertIn('com.rustedwarfare.reforge.core.content.LoadFailureTest', plan['tests']['core'])
            self.assertIn('movement-knowledge-chain', [case['id'] for case in plan['scenarios']])
            self.assertFalse(output.exists(), 'Listing must not execute or create evidence')

    def test_invalid_or_missing_inputs_fail_before_any_build_or_output(self):
        import shutil
        entry = Path(__file__).with_name('public_check.py')
        with tempfile.TemporaryDirectory(prefix='reforge-invalid-suite-') as tmp:
            repo = Path(tmp)
            copied = repo / 'SimulationTest/ci/public_check.py'
            copied.parent.mkdir(parents=True)
            shutil.copyfile(entry, copied)
            copied_limits = repo / 'SimulationTest/tools/host_memory_limits.py'
            copied_limits.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(Path(__file__).resolve().parents[1] / 'tools' / 'host_memory_limits.py', copied_limits)
            registry = repo / 'SimulationTest/public/suites'
            registry.mkdir(parents=True)
            for filename in ('scenario.json', 'contract.json'):
                (registry.parent / filename).write_text('{}', encoding='utf8')
            cases = [
                ('empty', {'tests': {}}),
                ('invalid-module', {'tests': {'shell': ['Run']}}),
                ('python-private', {'pythonTests': ['SimulationTest/tools/test_original_preparation_v2.py']}),
                ('python-escape', {'pythonTests': ['../private/test_original.py']}),
                ('python-duplicate', {'pythonTests': ['SimulationTest/ci/test_public_check.py'] * 2}),
                ('missing-scenario', {'short': [{'id': 'missing', 'scenario': 'absent.json', 'contract': 'absent-contract.json'}]}),
                ('escaping-fixture', {'fixture': '../../../secret', 'tests': {'core': ['ValidTest']}}),
                ('invalid-backend', {'short': [{'id': 'unsupported', 'backend': 'windows-input',
                    'scenario': 'scenario.json', 'contract': 'contract.json'}]}),
            ]
            from contextlib import redirect_stderr, redirect_stdout
            import io
            from unittest.mock import patch
            import public_check

            for name, fields in cases:
                manifest = dict(schemaVersion=1, suiteId=name, inputScope='public', **fields)
                (registry / (name + '.json')).write_text(json.dumps(manifest), encoding='utf8')
                output = repo / ('must-not-create-' + name)
                out, err = io.StringIO(), io.StringIO()
                with (patch.object(public_check, 'REPO', repo),
                      patch.object(sys, 'argv', [str(copied), '--suite', name, '--kind', 'all', '--list', '--output', str(output)]),
                      redirect_stdout(out), redirect_stderr(err)):
                    with self.assertRaises(SystemExit) as ctx:
                        public_check.main()
                self.assertEqual(2, ctx.exception.code, name + out.getvalue() + err.getvalue())
                self.assertFalse(output.exists())
            # Also verify real subprocess entrypoint rejection on path escape
            escaped = subprocess.run([sys.executable, '-B', str(copied), '--suite', '../escape', '--list'], capture_output=True)
            self.assertEqual(2, escaped.returncode)

    def test_core_long_scenarios_forward_extended_cooperative_timeout_ms_while_short_keeps_default(self):
        from public_scenarios import core_long_timeout_ms, run_scenarios, session_timeout_seconds

        self.assertIsNone(core_long_timeout_ms({'id': 's', 'kind': 'short'}, 600))
        self.assertIsNone(core_long_timeout_ms({'id': 'l', 'kind': 'long'}, 120))
        self.assertEqual(570_000, core_long_timeout_ms({'id': 'l', 'kind': 'long'}, 600))
        self.assertEqual(600_000, core_long_timeout_ms({'id': 'l', 'kind': 'long'}, 900))
        self.assertEqual(300, session_timeout_seconds({'id': 'l', 'kind': 'long'}, 900))
        self.assertEqual(180, session_timeout_seconds({'id': 's', 'kind': 'short'}, 600))

        with tempfile.TemporaryDirectory(prefix='reforge-long-timeout-') as tmp:
            root = Path(tmp)
            project = root / 'SimulationTest'
            (project / 'public').mkdir(parents=True)
            (project / 'public/s.json').write_text('{}', encoding='utf8')
            (project / 'public/c.json').write_text('{}', encoding='utf8')
            dist = root / 'dist'
            (dist / 'bin').mkdir(parents=True)
            (dist / 'lib').mkdir(parents=True)
            (dist / 'lib/simulation-test.jar').write_bytes(b'stub')
            cases = [
                {'id': 'short-core', 'kind': 'short', 'scenario': 's.json', 'contract': 'c.json'},
                {'id': 'long-core', 'kind': 'long', 'scenario': 's.json', 'contract': 'c.json'},
            ]
            seen_by_name = {}

            class FakePool:
                def execute_core_step(self, output, name, logical_argv, payload, timeout, *, priority=0.0):
                    seen_by_name[name] = (list(logical_argv), dict(payload))
                    batch = Path(output) / name / 'run-fixed'
                    (batch / 'comparison').mkdir(parents=True)
                    (batch / 'comparison/result.json').write_text('{"exitCode":0}', encoding='utf8')
                    (batch / 'manifest.json').write_text('{"complete":true}', encoding='utf8')
                    return dict(argv=[str(a) for a in logical_argv], exitCode=0, elapsedSeconds=0.01,
                                startedUnix=1.0, endedUnix=1.01, firstError=None, passed=True)

            out = root / 'out'
            out.mkdir()
            res = run_scenarios(root, out, cases, dist, 1, 900, lambda _: None, lambda *a: None,
                                shared_worker_pool=FakePool())
            self.assertEqual('passed', res['status'], res)
            self.assertEqual(['short-core', 'long-core'], [r['id'] for r in res['items']])
            self.assertNotIn('--timeout-ms', seen_by_name['short-core'][0])
            self.assertNotIn('timeoutMs', seen_by_name['short-core'][1])
            self.assertEqual(['--timeout-ms', '600000'], seen_by_name['long-core'][0][-2:])
            self.assertEqual(600_000, seen_by_name['long-core'][1]['timeoutMs'])

    def test_all_jvm_and_tool_tests_are_registered_in_public_suites_specialist_or_gl_visual(self):
        import re
        from public_batch import SUITES
        from public_check import REPO

        suites_dir = REPO / 'SimulationTest/public/suites'
        registered_jvm = set()
        registered_py = set()
        for suite_name in SUITES:
            manifest = json.loads((suites_dir / f'{suite_name}.json').read_text(encoding='utf8'))
            for mod, classes in manifest.get('tests', {}).items():
                for cls in classes:
                    registered_jvm.add((mod, cls))
            registered_py.update(manifest.get('pythonTests', []))

        specialist_doc = json.loads((REPO / 'SimulationTest/public/specialist-entries.json').read_text(encoding='utf8'))
        specialist_jvm = set()
        specialist_py = set()
        for entry in specialist_doc.get('entries', []):
            for mod, classes in entry.get('classes', {}).items():
                for cls in classes:
                    specialist_jvm.add((mod, cls))
            for token in entry.get('commandTemplate', []):
                if isinstance(token, str) and token.endswith('.py'):
                    specialist_py.add(token)

        mod_roots = {
            'core': REPO / 'Engine/core/src/test/kotlin',
            'client': REPO / 'Engine/client/src/test/kotlin',
            'pc': REPO / 'Engine/pc/src/test/kotlin',
            'research': REPO / 'Engine/research/src/test/kotlin',
            'tools': REPO / 'SimulationTest/src/test/kotlin',
        }
        top_test_cls_re = re.compile(
            r'^((?:@[A-Za-z_][\w.]*(?:\([^\n]*\))?[ \t]*\r?\n)*)(?:internal\s+)?class\s+(\w+(?:Test|Retest))\b',
            re.M,
        )

        def scan_kotlin_test_source(text, rel_path):
            pkg_m = re.search(r'^package\s+([\w.]+)', text, re.M)
            self.assertIsNotNone(pkg_m, f'Missing package declaration in {rel_path}')
            indented_tags = re.findall(r'^[ \t]+@Tag\b[^\n]*', text, re.M)
            self.assertEqual(
                [],
                indented_tags,
                f'Method-level or indented @Tag is forbidden (class-level isolation required): {rel_path} -> {indented_tags}',
            )
            cls_matches = list(top_test_cls_re.finditer(text))
            self.assertTrue(
                len(cls_matches) >= 1,
                f'Test source file declared zero top-level *Test/*Retest classes: {rel_path}',
            )
            rows = []
            for m in cls_matches:
                annot_block = m.group(1) or ''
                fqcn = f'{pkg_m.group(1)}.{m.group(2)}'
                is_gl = bool(re.search(r'^@Tag\("gl-visual"\)', annot_block, re.M))
                is_heavy = bool(re.search(r'^@Tag\("heavy-bench"\)', annot_block, re.M))
                rows.append((fqcn, is_gl, is_heavy))
            return rows

        # Self-check the scanner against helper-class shadowing and illegal indented method-level @Tag.
        sample_rows = scan_kotlin_test_source(
            'package demo.pkg\n\ninternal class HelperProxy\n\n@Tag("heavy-bench")\nclass RealHeavyStressTest {\n}\n',
            'SampleHeavyStressTest.kt',
        )
        self.assertEqual([('demo.pkg.RealHeavyStressTest', False, True)], sample_rows)
        with self.assertRaises(AssertionError):
            scan_kotlin_test_source(
                'package demo.pkg\nclass MixedTagTest {\n    @Tag("heavy-bench")\n    fun slow() {}\n}\n',
                'MixedTagTest.kt',
            )
        with self.assertRaises(AssertionError):
            scan_kotlin_test_source('package demo.pkg\ninternal class OnlyHelper\n', 'EmptyTest.kt')

        discovered = {}
        gl_tagged = set()
        heavy_tagged = set()
        for mod, mroot in mod_roots.items():
            for path in sorted(mroot.rglob('*.kt')):
                if not (path.name.endswith('Test.kt') or path.name.endswith('Retest.kt')):
                    continue
                rel = path.relative_to(REPO).as_posix()
                text = path.read_text(encoding='utf8')
                for fqcn, is_gl, is_heavy in scan_kotlin_test_source(text, rel):
                    discovered[(mod, fqcn)] = rel
                    if is_gl:
                        gl_tagged.add((mod, fqcn))
                    if is_heavy:
                        heavy_tagged.add((mod, fqcn))

        expected_heavy = {
            ('core', 'com.rustedwarfare.reforge.core.ai.EngP022005DifficultyMatrixHeavyStressTest'),
            ('core', 'com.rustedwarfare.reforge.core.ai.EngP025009Maritime7pHeavyStressTest'),
            ('core', 'com.rustedwarfare.reforge.core.navigation.EngP023005PlanningTerrainPerfHeavyStressTest'),
            ('core', 'com.rustedwarfare.reforge.core.sim.EngP024005BlueprintHeavyStressTest'),
            ('core', 'com.rustedwarfare.reforge.core.sim.EngP026003MassNavBenchmarkHeavyStressTest'),
            ('core', 'com.rustedwarfare.reforge.core.sim.EngP027006MultiCoreSoaHeavyStressTest'),
            ('core', 'com.rustedwarfare.reforge.core.sim.ExhibitionAndBayHeavyStressTest'),
            ('core', 'com.rustedwarfare.reforge.core.sim.PathfindingCorridorHeavyStressTest'),
        }
        self.assertTrue(expected_heavy.issubset(heavy_tagged), f'Missing expected heavy-bench classes: {expected_heavy - heavy_tagged}')

        stale_public = sorted(registered_jvm - set(discovered))
        stale_specialist = sorted(specialist_jvm - set(discovered))
        orphans = sorted(set(discovered) - registered_jvm - specialist_jvm - gl_tagged - heavy_tagged)
        self.assertEqual([], stale_public, f'Stale JVM classes in public suites: {stale_public}')
        self.assertEqual([], stale_specialist, f'Stale JVM classes in specialist-entries.json: {stale_specialist}')
        self.assertEqual([], sorted(registered_jvm & specialist_jvm), 'Overlap between public suites and specialist-entries.json')
        self.assertEqual([], sorted(registered_jvm & gl_tagged), 'GL-visual tagged classes must not be registered in public headless suites')
        self.assertEqual([], sorted(registered_jvm & heavy_tagged), 'Heavy-bench tagged classes must not be registered in public headless PR suites')
        self.assertEqual(
            [],
            orphans,
            'Unregistered JVM test classes detected; register in SimulationTest/public/suites/*.json, '
            f'specialist-entries.json, or tag @Tag("gl-visual") / @Tag("heavy-bench"): {orphans}',
        )

        # Also guard SimulationTest/tools/test_*.py, SimulationTest/ci/test_*.py, and Engine/research/python/tests/test_*.py
        py_orphans = []
        for folder in ('SimulationTest/ci', 'SimulationTest/tools', 'Engine/research/python/tests'):
            for path in sorted((REPO / folder).glob('test_*.py')):
                rel = path.relative_to(REPO).as_posix()
                if rel not in registered_py and rel not in specialist_py:
                    py_orphans.append(rel)
        self.assertEqual([], py_orphans, f'Unregistered Python test files: {py_orphans}')

    def test_detekt_config_in_source_closure_and_research_worker_classpath_overwrites_stale_without_gl_pollution(self):
        from public_check import REPO, prepare_research_worker_classpath

        self.assertIn('Engine/config/detekt/detekt.yml', _CACHED_REPO_SOURCE_NAMES)

        with tempfile.TemporaryDirectory() as tmp:
            fake_repo = Path(tmp) / 'repo'
            stale_jar = Path(tmp) / 'stale-research-0.9.0.jar'
            stale_jar.write_bytes(b'stale')
            cp_file = fake_repo / 'Engine/research/build/research-worker.classpath'
            cp_file.parent.mkdir(parents=True)
            # Pre-seed an existing valid-on-disk stale classpath to verify unconditional overwrite.
            cp_file.write_text(str(stale_jar), encoding='utf8')

            # 1. Source A: effective.json from :research:test strips test dirs/JUnit/GL jars and overwrites stale file.
            res_main = fake_repo / 'SimulationTest/build/research/classes/kotlin/main'
            res_test = fake_repo / 'SimulationTest/build/research/classes/kotlin/test'
            core_jar = fake_repo / 'SimulationTest/build/core/libs/core.jar'
            hjson_jar = Path(tmp) / 'hjson-3.1.0.jar'
            stdlib_jar = Path(tmp) / 'kotlin-stdlib-2.3.20.jar'
            junit_jar = Path(tmp) / 'junit-jupiter-api-5.11.0.jar'
            gdx_jar = Path(tmp) / 'gdx-1.13.1.jar'
            lwjgl_jar = Path(tmp) / 'lwjgl-3.3.3.jar'
            for d in (res_main, res_test, core_jar.parent):
                d.mkdir(parents=True, exist_ok=True)
            for f in (core_jar, hjson_jar, stdlib_jar, junit_jar, gdx_jar, lwjgl_jar):
                f.write_bytes(b'PK')

            eff = {
                'tests': [
                    {
                        'task': ':research:test',
                        'testClasspath': [
                            str(res_test),
                            str(res_main),
                            str(core_jar),
                            str(hjson_jar),
                            str(stdlib_jar),
                            str(junit_jar),
                            str(gdx_jar),
                            str(lwjgl_jar),
                        ],
                    }
                ]
            }
            prepare_research_worker_classpath(fake_repo, effective_records=[eff], lock_already_held=True)
            written_a = cp_file.read_text(encoding='utf8')
            self.assertNotIn('stale-research', written_a)
            self.assertNotIn('classes/kotlin/test', written_a.replace('\\', '/'))
            for forbidden in ('junit-', 'gdx-', 'lwjgl-'):
                self.assertNotIn(forbidden, written_a)
            for required in ('classes/kotlin/main', 'core.jar', 'hjson-3.1.0.jar', 'kotlin-stdlib-2.3.20.jar'):
                self.assertIn(required, written_a.replace('\\', '/'))

            # 2. Source B: shard without :research:test overwrites stale cp using precompiled libs + pure headless dist jars.
            cp_file.write_text(str(stale_jar), encoding='utf8')
            res_jar = fake_repo / 'SimulationTest/build/research/libs/research.jar'
            res_jar.parent.mkdir(parents=True, exist_ok=True)
            res_jar.write_bytes(b'PK')
            dist = Path(tmp) / 'package'
            (dist / 'lib').mkdir(parents=True)
            for name in ('hjson-3.1.0.jar', 'kotlin-stdlib-2.3.20.jar', 'annotations-13.0.jar',
                         'client.jar', 'pc.jar', 'simulation-test.jar', 'gdx-1.13.1.jar', 'lwjgl-3.3.3.jar'):
                (dist / 'lib' / name).write_bytes(b'PK')
            prepare_research_worker_classpath(
                fake_repo, effective_records=(), session_distribution=dist, lock_already_held=True,
            )
            written_b = cp_file.read_text(encoding='utf8')
            self.assertNotIn('stale-research', written_b)
            for forbidden in ('client.jar', 'pc.jar', 'simulation-test.jar', 'gdx-', 'lwjgl-'):
                self.assertNotIn(forbidden, written_b)
            for required in ('research.jar', 'core.jar', 'hjson-3.1.0.jar', 'kotlin-stdlib-2.3.20.jar'):
                self.assertIn(required, written_b)


if __name__ == '__main__':
    unittest.main()
