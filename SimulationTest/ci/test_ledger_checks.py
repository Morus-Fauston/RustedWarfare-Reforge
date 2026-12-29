import unittest
from ledger_checks import inventory, partition, reconcile, coverage

DIGEST = 'a'*64
NODE = '[engine:junit-jupiter]/[class:example.Tests]/[method:works()]'
KEY = 'example.Tests#works()'

def plan(template=False, tag=''):
    mode = 'template' if template else 'test'
    text = f'compiled\t{KEY}\ndiscovered\t{KEY}\texample.Tests\t{NODE}\t{mode}\t{tag}\t\n'
    return inventory('core',text)

def result(uid=NODE,parent='',case='',status='SUCCESSFUL',run='run'):
    return f'{run}\t{DIGEST}\t{uid}\t{parent}\t{case}\t{status}\t25'

class LedgerTest(unittest.TestCase):
    def test_public_timings_cover_registered_sources(self):
        from refresh_public_timings import check_timings, load, TIMINGS
        check_timings(load(TIMINGS))

    def test_public_timings_reject_missing_stale_and_invalid_weights(self):
        from refresh_public_timings import check_timings, load, TIMINGS
        table = load(TIMINGS)
        module = next(iter(table['jvmSeconds']))
        owners = table['jvmSeconds'][module]
        with self.assertRaisesRegex(ValueError, 'missing .* JVM'):
            check_timings(dict(table, jvmSeconds={}))
        with self.assertRaisesRegex(ValueError, 'missing Python'):
            check_timings(dict(table, pythonSeconds={}))
        stale = dict(table['pythonSeconds'], **{'SimulationTest/tools/test_removed.py': 1})
        with self.assertRaisesRegex(ValueError, 'extra'):
            check_timings(dict(table, pythonSeconds=stale))
        for times in (table['pythonSeconds'], owners):
            key = next(iter(times))
            original = times[key]
            for invalid in (0, -1, float('nan'), float('inf'), True, '2'):
                with self.subTest(key=key, invalid=invalid), self.assertRaisesRegex(ValueError, 'invalid duration'):
                    times[key] = invalid
                    check_timings(table)
            times[key] = original

    def test_local_fingerprint_reuses_only_an_unchanged_tree(self):
        import os
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from unittest.mock import patch
        import public_batch as batch
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = root/'inputs'
            folder.mkdir()
            item = folder/'input.bin'
            item.write_bytes(b'abc')
            cache = root/'memo'
            with patch.object(batch, 'PUBLIC', root):
                original = batch.input_digest()
                with patch.object(batch, 'input_digest', wraps=batch.input_digest) as full:
                    self.assertEqual(original, batch.quick_digest(cache)[0])
                    self.assertEqual(original, batch.quick_digest(cache)[0])
                    self.assertEqual(1, full.call_count)
                    stamp = item.stat().st_mtime_ns + 2_000_000_000
                    item.write_bytes(b'def')
                    os.utime(item, ns=(stamp, stamp))
                    changed = batch.quick_digest(cache)[0]
                    self.assertNotEqual(original, changed)
                    item.write_bytes(b'defg')
                    os.utime(item, ns=(stamp, stamp))
                    larger = batch.quick_digest(cache)[0]
                    self.assertNotEqual(changed, larger)
                    other = folder/'second'
                    other.write_bytes(b'')
                    self.assertNotEqual(larger, batch.quick_digest(cache)[0])
                    other.unlink()
                    self.assertEqual(larger, batch.quick_digest(cache)[0])
                    item.rename(other)
                    self.assertNotEqual(larger, batch.quick_digest(cache)[0])
                    cache.write_text('truncated', encoding='utf8')
                    batch.quick_digest(cache)
                    self.assertEqual(7, full.call_count)

    def test_quick_path_is_local_and_requires_a_single_fixture_group(self):
        from unittest.mock import patch
        from argparse import Namespace
        import public_batch as batch
        args = Namespace(kind='pr', all_formats=False, suite=[], shards=1, shard=None, prepare=False, mechanism_shards=None,
                         **{m: [] for m in batch.MODULES})
        with patch.dict('os.environ', {}, clear=True):
            for args.kind in ('all', 'pr', 'long'):
                self.assertIsNone(batch.quick_group(args))
                self.assertFalse(batch.local_filter(args))
            args.kind = 'pr'
            args.core = ['CoreSeamAndLazyObservationTest']
            self.assertEqual((batch.BASE, 'jvm', 'regular'), batch.quick_group(args))
            with patch.dict('os.environ', CI='1'):
                self.assertIsNone(batch.quick_group(args))
            with patch.dict('os.environ', GITHUB_ACTIONS='true'):
                self.assertIsNone(batch.quick_group(args))
            args.core.append('ThreeFormatCombatContentTest')
            self.assertIsNone(batch.quick_group(args))
            self.assertTrue(batch.local_filter(args))
            args.all_formats = True
            self.assertFalse(batch.local_filter(args))
            args.all_formats = False
            args.core = ['ThreeFormatCombatContentTest']
            self.assertEqual((batch.FORMATS, 'jvm', 'regular'), batch.quick_group(args))
            args.prepare = True
            self.assertIsNone(batch.quick_group(args))

    def test_pool_drains_before_exclusive_and_keeps_failure_trace(self):
        from threading import Barrier, Lock
        from tempfile import TemporaryDirectory
        from pathlib import Path
        import public_batch as batch
        sources = ['short', 'SimulationTest/tools/test_workflow.py', 'heavy', 'medium']
        active = set()
        lock, barrier = Lock(), Barrier(2, timeout=1)
        def execute(index, source):
            with lock:
                if source == sources[1]:
                    self.assertFalse(active)
                active.add(source)
            if source in ('heavy', 'medium'):
                barrier.wait()
            with lock:
                active.remove(source)
            if source == 'medium':
                raise RuntimeError('nonzero exit')
            return {'status':'passed'}
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with self.assertRaisesRegex(ValueError, 'nonzero exit'):
                batch.dispatch_python(sources, {'heavy':3,'medium':2}, 2, execute, root)
            trace = batch.load(root/'trace.json')
            self.assertEqual(['heavy','medium','short',sources[1]], [r['source'] for r in trace])
            self.assertEqual([True,False,True,True], [r['ok'] for r in trace])
            self.assertLessEqual(max(r['end'] for r in trace[:-1]),trace[-1]['start'])

    def test_unconfirmed_exit_preserves_scratch_and_blocks_remaining_slots(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from types import SimpleNamespace
        from unittest.mock import patch
        import public_batch as batch
        sources = ['SimulationTest/ci/test_ledger_checks.py', 'SimulationTest/ci/test_host_budget.py',
                   'SimulationTest/tools/test_workflow.py']
        from itertools import product
        failures = [
            dict(passed=False, timedOut=True, exitCode=124, pid=1),
            dict(passed=False, error='PermissionError: child registration', exitCode=125),
            dict(passed=False, exitCode=None),
        ]
        for workers, failure in product((1, 2), failures):
            with self.subTest(workers=workers, failure=failure), TemporaryDirectory() as tmp:
                root = Path(tmp)
                instance = SimpleNamespace(out=root, env={'TEMP':tmp}, id='run')
                profile = dict.fromkeys(['maxTestWorkers','maxScenarioWorkers','maxResidentJvms',
                                         'hardMaxResidentJvms'],workers)
                args = SimpleNamespace(suite=['probe'],schedule_mode='unified',command_timeout=1,profile=profile)
                def failed_step(cmd, cwd, output, **kwargs):
                    output.mkdir()
                    (output/'stderr.log').touch()
                    return failure
                with patch.object(batch, 'suite', return_value={'pythonTests':sources}), \
                        patch.object(batch, 'Batch', return_value=instance), \
                        patch.object(batch.wf, 'execute_step', side_effect=failed_step) as execute:
                    with self.assertRaisesRegex(ValueError, 'unconfirmed exit'):
                        batch.python_tests(args, None)
                trace = batch.load(root/'trace.json')
                self.assertEqual(3,len(trace))
                self.assertLessEqual(execute.call_count,workers)
                self.assertEqual(execute.call_count,len(list(root.glob('py-*'))))
                self.assertFalse(next(row for row in trace if row['source']==sources[-1])['dispatched'])

    def test_exact_python_receipts(self):
        import public_batch as batch
        record = dict(invocation='run', status='passed', tests=2, skipped=0,
                      inventory=['a','b'], cases=['b','a'], sourceUnchanged=True, failures=0, errors=0)
        pair = ('x',record)
        self.assertEqual({'x':2}, batch.verify_python(['x'], [pair], 'run'))
        for rows in ([], [pair,pair], [('y',record)], *(
                [('x',dict(record,**bad))] for bad in (
                    dict(invocation='old'), dict(skipped=1), dict(cases=['a','a']),
                    dict(cases=['a']), dict(tests=0), dict(errors=1)))):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                batch.verify_python(['x'],rows,'run')

    def test_order_uses_the_slowest_fork_and_stable_ties(self):
        from public_batch import task_cost
        nodes = [dict(module='core',owner=n,cases=[]) for n in ['X','Y','Y','Z']]
        weights = {'core/X/':200,'core/Y/':120,'core/Z/':100}
        self.assertEqual(220, task_cost(nodes,weights,2))
        self.assertEqual(420, task_cost(list(reversed(nodes)),weights,1))
        self.assertEqual(310, task_cost([dict(nodes[0], scenario=True, cases=['a','b'])],
                                       {'core/X/a':210, 'core/X/b':100}, 2))

    def test_missing_class(self):
        with self.assertRaisesRegex(ValueError,'compiled only'):
            inventory('core','compiled\t'+KEY)
        with self.assertRaisesRegex(ValueError,'missing'):
            reconcile(plan(),[], 'run',DIGEST)
    def test_zero_template_expansion_or_partial(self):
        with self.assertRaisesRegex(ValueError,'zero expansion'):
            reconcile(plan(True),[], 'run',DIGEST)
        with self.assertRaisesRegex(ValueError,'undeclared case'):
            reconcile(plan(True),[result('child',NODE,'north')],'run',DIGEST)
        item = dict(plan(True)[0], cases=['north','south'])
        with self.assertRaisesRegex(ValueError,'missing'):
            reconcile([item],[result('child',NODE,'north')],'run',DIGEST)
    def test_duplicate(self):
        with self.assertRaisesRegex(ValueError,'duplicate execution'):
            reconcile(plan(),[result(),result()],'run',DIGEST)
        with self.assertRaisesRegex(ValueError,'duplicate case'):
            reconcile(plan(True),[result('1',NODE,'north'),result('2',NODE,'north')],'run',DIGEST)
    def test_disabled_aborted_and_failed(self):
        for state in ('SKIPPED','ABORTED','FAILED'):
            with self.assertRaisesRegex(ValueError,state):
                reconcile(plan(),[result(status=state)],'run',DIGEST)
    def test_unknown_tags(self):
        with self.assertRaisesRegex(ValueError,'unknown tags'):
            plan(tag='typo')
    def test_stale(self):
        with self.assertRaisesRegex(ValueError,'stale'):
            reconcile(plan(),[result(run='old')],'run',DIGEST)
    def test_merge_binds_the_shard_to_its_own_plan_and_invocation(self):
        from public_batch import checked_shard, fingerprint, group_invocation
        rows = [dict(plan()[0],fixture='public',environment='host')]
        selection = dict(plan=rows, shards=[rows], batch=['head','id','1',''])
        worker = group_invocation('a'*32,selection,0,('public','host','regular'))
        record = dict(index=0, id='a'*32, fingerprint=fingerprint(selection),
                      actual=reconcile(rows,[result(run=worker)],worker,DIGEST))
        self.assertEqual(0, checked_shard(selection, record, 'a'*32))
        with self.assertRaisesRegex(ValueError,'stale shard'):
            checked_shard(selection, record, 'b'*32)
        with self.assertRaisesRegex(ValueError,'stale shard'):
            checked_shard(dict(selection,batch=['head','id','2','']), record, 'a'*32)
        for stale in [None,'0'*32,group_invocation('a'*32,selection,1,('public','host','regular'))]:
            with self.assertRaisesRegex(ValueError,'stale execution'):
                checked_shard(selection,dict(record,actual=[dict(record['actual'][0],invocation=stale)]),'a'*32)
        with self.assertRaisesRegex(ValueError,'FAILED'):
            checked_shard(selection, dict(record, actual=[dict(record['actual'][0],status='FAILED')]), 'a'*32)

    def test_distinct_mechanism_and_case_shards(self):
        from public_batch import schedule
        rows = [dict(plan()[0], owner=k, uid=NODE+k, fixture='public', environment='host') for k in 'abc']
        rows.append(dict(plan(True)[0], owner='scenario', fixture='public', environment='host',
                         scenario=True, cases=['a','b','c']))
        groups, costs = schedule(rows, 4, 2, {})
        self.assertEqual([200, 100, 200, 100], costs)
        for i, group in enumerate(groups):
            self.assertTrue(all(bool(n.get('scenario')) == (i >= 2) for n in group))
        coverage(rows, [dict(n, status='SUCCESSFUL',case=c)
                        for group in groups for n in group for c in n['cases'] or ['']])
        with self.assertRaises(ValueError):
            schedule(rows, 4, 4, {})

    def test_real_gradle_arguments_keep_the_shared_host_budget(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from types import SimpleNamespace
        from unittest.mock import patch
        from public_batch import Batch, resolve_test_intensity, wf

        def command(profile, tasks, execution):
            with TemporaryDirectory() as tmp, patch.object(wf,'execute_step') as execute:
                batch = Batch.__new__(Batch)
                batch.run = Path(tmp)
                batch.id, batch.job, batch.env = 'a'*32, None, {}
                batch.args = SimpleNamespace(gradle_workers=16, test_forks=4, profile=profile, command_timeout=60)
                (batch.run/'probe').mkdir()
                (batch.run/'probe/stdout.log').touch()
                execute.return_value = {'passed':True}
                batch.gradle('probe', tasks, execution=execution)
                return [str(x) for x in execute.call_args.args[0]]

        tests = [':core:test', ':research:test', ':client:test', ':pc:test', ':scenario-test:test']
        for total, free, mode, max_workers, max_forks, concurrent, peak in (
                (12, 9, 'full', 2, 1, 1, 1), (32, 4, 'full', 1, 1, 1, 1),
                (32, 18, 'balanced', 6, 3, 2, 4), (32, 18, 'full', 8, 4, 3, 8)):
            with self.subTest(total=total, free=free, mode=mode):
                profile = resolve_test_intensity(mode, cloud=False, memory_gib=total, avail_memory_gib=free,
                                                 on_battery=False, power_saver=False, allow_overcommit=False)
                discover = command(profile, [':core:discoverTests', ':client:discoverTests', 'printTestMemoryBudget'], None)
                test = command(profile, tests, 'b'*32)
                for argv,limit in [(discover, min(profile['maxBuildWorkers'],profile['maxResidentJvms'])), (test,max_workers)]:
                    workers, = [int(x.split('=')[1]) for x in argv if x.startswith('--max-workers=')]
                    self.assertLessEqual(workers, limit)
                forks = [int(x.split('=')[1]) for x in test if '.test.maxParallelForks=' in x]
                self.assertEqual(4,len(forks))
                self.assertTrue(all(1 <= n <= max_forks for n in forks))
                self.assertLessEqual(sum(sorted(forks+[1,1],reverse=True)[:concurrent]), peak)
                self.assertIn(f'-Preforge.test.maxConcurrentTasks={concurrent}',test)

    def test_v2_local_domain_mismatch_contention_and_reentry(self):
        import tempfile
        from pathlib import Path
        from public_batch import wf
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            peer = wf.lock_domain_identity(lock_dir=path)
            self.assertEqual(2, peer['lockProtocolVersion'])
            args = dict(lock_dir=path, expected_domain_id=peer['domainId'])
            resource = [wf.HOST_HEAVY_LOCK]
            with self.assertRaisesRegex(ValueError, 'identity mismatch'):
                with wf.resources(resource, lock_dir=path, expected_domain_id='other'):
                    self.fail('domain mismatch allowed')
            with wf.resources(resource, **args):
                with self.assertRaises(wf.LockTimeoutError):
                    with wf.resources(resource, **args):
                        self.fail('contention allowed')
            with wf.resources(resource, **args):
                self.assertEqual(peer, wf.lock_domain_identity(lock_dir=path))

    def test_reject_contaminated_nested_jar_or_apk(self):
        from io import BytesIO
        import sys
        from pathlib import Path
        from zipfile import ZipFile
        sys.path.insert(0,str(Path(__file__).resolve().parents[2]/'Engine'))
        from verify_release import check_archive, check_names, dex_classes
        for prefix in ('org/junit/Foo','kotlin/test/Test','org/opentest4j/Error',
                       'com/rustedwarfare/reforge/core/BayAssertions$Case',
                       'com/rustedwarfare/reforge/testing/Any', 'some/package/Fixture'):
            with self.subTest(prefix=prefix):
                lib = BytesIO()
                with ZipFile(lib,'w') as z:
                    z.writestr(prefix+'.class',b'')
                desktop = BytesIO()
                with ZipFile(desktop,'w') as z:
                    z.writestr('bundle/app/lib/module.jar',lib.getvalue())
                with self.assertRaisesRegex(ValueError,'forbidden'):
                    check_archive(desktop, {'some/package/Fixture'}, 'desktop')
                with self.assertRaisesRegex(ValueError,'forbidden'):
                    check_names({prefix}, {'some/package/Fixture'})
        with self.assertRaises(ValueError):
            list(dex_classes(bytes(112)))
        for name in ['app/client-test-fixtures.jar','scenario-test.jar','testFixtures/foo.txt']:
            blob = BytesIO()
            with ZipFile(blob,'w') as z:
                z.writestr(name, b'')
            with self.assertRaisesRegex(ValueError, 'forbidden'):
                check_archive(blob, set(), 'apk')

    def test_lpt_and_success(self):
        rows = [dict(plan()[0], owner=k, uid=NODE+k, fixture='public',environment='host') for k in 'abcd']
        shards, loads = partition(rows,2,{'core/a/':300,'core/b/':200})
        self.assertEqual([400,300],loads)
        observed = [r for group in shards for r in reconcile(group,[result(n['uid']) for n in group],'run',DIGEST)]
        coverage(rows, observed)
        with self.assertRaisesRegex(ValueError,'duplicate case'):
            coverage(rows, observed+observed)
        with self.assertRaisesRegex(ValueError,'missing'):
            coverage(rows, observed[:-1])

if __name__ == '__main__':
    unittest.main()
