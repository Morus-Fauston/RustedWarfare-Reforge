"""Admission failures for the public CI matrix."""
from contextlib import nullcontext
from copy import deepcopy
from unittest.mock import patch
import zipfile
import json
from pathlib import Path
import tempfile
import unittest

from public_parallel import (
    allocate, aggregate, copy_distribution, verify_distribution, write_json,
    inspect_raw_evidence, gradle_version, run_shard,
)
from public_distribution import digest, package_files


class PublicParallelTest(unittest.TestCase):
    def test_production_uses_largest_first_and_backend_medians(self):
        cases = [dict(suite='production-combat', id=name, backend=backend)
                 for name, backend in [('a', 'core'), ('b', 'core'), ('c', 'session'),
                                       ('d', 'core'), ('e', 'session'), ('f', 'core')]]
        cases += [dict(suite='content-three-formats', id='format'), dict(suite='platform-basics', id='platform')]
        timing = {'core': {'a': 12, 'b': 5, 'd': 3}, 'session': {'c': 8}}
        jobs = allocate(cases, timing)
        self.assertEqual(['a', 'd'], [row['id'] for row in jobs['production-1']])
        self.assertEqual(['c', 'b'], [row['id'] for row in jobs['production-2']])
        self.assertEqual(['e', 'f'], [row['id'] for row in jobs['production-3']])
        self.assertEqual(['format'], [row['id'] for row in jobs['content-three-formats']])
        self.assertEqual(['platform'], [row['id'] for row in jobs['other-short']])

    def test_package_relocation_verifies_relative_names_and_bytes(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            package = base/'first'
            (package/'lib').mkdir(parents=True)
            (package/'lib/probe.jar').write_bytes(b'original')
            files = package_files(package)
            archive = base/'transfer.tar'
            copy_distribution(package, archive, files)
            relocated = base/'second'
            self.assertEqual(relocated, verify_distribution(archive, digest(archive), relocated, files))
            self.assertEqual(files, package_files(relocated))
            with self.assertRaises(ValueError):
                verify_distribution(archive, '0'*64, base/'rejected', files)
            with self.assertRaises(ValueError):
                verify_distribution(archive, digest(archive), base/'tampered',
                                    [dict(files[0], path='../escape')])

    def test_actual_gradle_version_uses_stable_distribution_fields(self):
        text = '''
------------------------------------------------------------
Gradle 9.3.1
------------------------------------------------------------

Build time:    2026-01-29 14:15:42 UTC
Revision:      26a13fa2aede8c42a9a389d8d5c1f73292c1b1e9

Kotlin:        2.2.21
Groovy:        4.0.29
Ant:           Apache Ant(TM) version 1.10.15
Launcher JVM: 25
Daemon JVM: /different/worktree/jdk
OS: Linux
'''
        result = gradle_version(text)
        self.assertEqual('9.3.1', result['version'])
        self.assertEqual(40, len(result['Revision']))
        self.assertNotEqual(result, gradle_version(text.replace('9.3.1', '9.3.2')))
        with self.assertRaises(ValueError):
            gradle_version(text.replace('Revision:', ''))

    def test_mechanism_input_drift_stops_before_the_next_operation(self):
        identity, tools = {'event':'local'}, {'python': '3.13'}
        plan = dict(identity=identity, source=[{'path':'input','sha256':'a'}],
                    toolchain=tools, gradle={'version':'9.3.1'}, archiveSha256='d'*64, files=[],
                    shards={'mechanisms':[]}, mechanisms={})
        source = plan['source']
        group = dict(fixture=None, tests={'core':['Probe']},
                     owners={'core':{'Probe':['production-combat']}})
        plan['mechanisms'] = dict(groups=[group, group], pythonTests=[], pythonOwners={})
        result = dict(command={'passed':True}, tests=dict(status='passed', coverage=[],
            tasks=[dict(task=':core:compileTestKotlin', didWork=True), dict(task=':core:test', didWork=True)]))
        process = dict(pythonCoverage=[], groups=[dict(selection=group, methodOwners=[])]*2)
        with (tempfile.TemporaryDirectory() as tmp,
              patch('public_parallel.candidate', return_value=identity),
              patch('public_parallel.toolchain', return_value=tools),
              patch('public_parallel.identities', return_value=source) as identity_check,
              patch('development_check.identities', return_value=source),
              patch('public_parallel.measure_gradle', return_value=plan['gradle']),
              patch('public_parallel.verify_distribution', return_value=Path(tmp)/'portable'),
              patch('public_parallel.package_files', return_value=[]),
              patch('public_parallel.verify_mechanism_receipt', return_value=process),
              patch('development_check.resources', side_effect=lambda names: nullcontext()),
              patch('development_check.execute_test_group', side_effect=lambda *args, **kwargs: deepcopy(result)) as execute):
            repo = Path(tmp)
            success = run_shard(repo, plan, '0'*64, 'mechanisms', None, repo/'success')
            self.assertEqual('passed', success['status'], success.get('error'))
            self.assertEqual(2, execute.call_count)
            from development_check import run_development
            self.assertEqual(1, run_development(repo, repo/'prepared', plan['mechanisms'], False,
                                               admit=lambda: None, prepared=True))
            self.assertIn('Prepared compilation', json.loads((repo/'prepared/result.json').read_bytes())['error'])
            execute.reset_mock()
            identity_check.side_effect = [source, source, [{'path':'input','sha256':'b'}]]
            drift = run_shard(repo, plan, '0'*64, 'mechanisms', None, repo/'drift')
            self.assertEqual('execution-failed', drift['status'])
            self.assertEqual(1, execute.call_count)

    def test_raw_archive_must_exist_match_digest_and_contain_one_current_result(self):
        receipt = dict(shard='production-1')
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp)/'raw.zip'
            with self.assertRaises(FileNotFoundError):
                inspect_raw_evidence(archive, '0'*64, receipt, {})
            with zipfile.ZipFile(archive, 'w') as output:
                output.writestr('other.json','{}')
            with self.assertRaises(ValueError):
                inspect_raw_evidence(archive, '0'*64, receipt, {})
            with self.assertRaises(ValueError):
                inspect_raw_evidence(archive, digest(archive), receipt, {})
            case = dict(id='probe', kind='short', suite='production-combat', backend='session')
            raw = dict(id='probe', kind='short', status='passed', startedUnix=1, endedUnix=2,
                       archive=dict(id='probe', kind='short', path='/actual/archive'),
                       commands=[dict(name='probe', exitCode=0, firstError=None)])
            payload = dict(status='passed', firstError=None, requestedWorkers=4, peakRunning=1, items=[raw])
            with zipfile.ZipFile(archive, 'w') as output:
                output.writestr('scenario-execution.json', json.dumps(payload))
            bundle = dict(shards={'production-1': [case]})
            receipt['coverage'] = dict(scenarios=[dict(id='probe', kind='short', suite='production-combat',
                status='passed', elapsedSeconds=1, archive=raw['archive'], commands=['probe'])])
            inspect_raw_evidence(archive, digest(archive), receipt, bundle)
            raw['commands'].append(dict(name='probe-recompare', exitCode=0, firstError=None))
            with zipfile.ZipFile(archive, 'w') as output:
                output.writestr('scenario-execution.json', json.dumps(payload))
            with self.assertRaises(ValueError):
                inspect_raw_evidence(archive, digest(archive), receipt, bundle)

    def test_aggregation_failures_are_closed_and_keep_other_receipts(self):
        identity = dict(run='100', attempt='2', head='a'*40, checkout='b'*40, tree='c'*40)
        bundle = dict(identity=identity, toolchain={'jdk': '25'}, gradle={'version': '9.3.1'}, archiveSha256='d'*64,
                      shards={'mechanisms': [], 'production-1': [dict(suite='production-combat', id='a', kind='short')]},
                      mechanisms=dict(groups=[], pythonTests=[], pythonOwners={}))
        plan_sha = 'e'*64
        mechanism = dict(groups=[], python=[])
        scenario = dict(suite='production-combat', id='a', kind='short', status='passed',
                        elapsedSeconds=10, commands=['a'], archive=dict(id='a', kind='short'))
        good = {shard: dict(identity=identity, planSha256=plan_sha, toolchain=bundle['toolchain'],
                            archiveSha256=bundle['archiveSha256'], status='passed',
                            gradle=None if cases else bundle['gradle'],
                            shard=shard, coverage=dict(scenarios=[scenario]) if cases else mechanism)
                for shard, cases in bundle['shards'].items()}
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            pins = {}
            for shard, row in good.items():
                path = folder/f'public-receipt-2-{shard}'/'receipt.json'
                path.parent.mkdir()
                write_json(path, row)
                pins[shard] = digest(path)
            jobs = dict(prepare='success', detekt='success', mechanism='success', scenarios='success')
            def result(results=None):
                verified = {key: '1'*64 for key in good}
                return aggregate(bundle, plan_sha, folder, pins, results or jobs, verified,
                                 lambda key, row: self.assertEqual(key, row['shard']))

            self.assertEqual('passed', result()['status'])
            self.assertEqual('execution-failed', result({k: v for k, v in jobs.items() if k != 'detekt'})['status'])
            bundle['dependencySha256'] = '7'*64
            self.assertTrue(any('dependency digest' in error for error in result()['errors']))
            del bundle['dependencySha256']
            for bad in ('cancelled', 'failure', 'skipped'):
                self.assertEqual('execution-failed', result(dict(jobs, scenarios=bad))['status'])
            artifacts = {key: '1'*64 for key in good if key != 'production-1'}
            self.assertEqual('execution-failed', aggregate(bundle, plan_sha, folder, pins, jobs, artifacts, lambda key, row: None)['status'])
            path = folder/'public-receipt-2-production-1'/'receipt.json'
            clean = path.read_bytes()
            for key, value in [('identity', dict(identity, head='f'*40)),
                               ('identity', dict(identity, attempt='1')),
                               ('status', 'execution-failed'),
                               ('archiveSha256', '0'*64),
                               ('coverage', dict(scenarios=[])),
                               ('coverage', dict(scenarios=[scenario, scenario]))]:
                with self.subTest(key=key, value=value):
                    bad = deepcopy(good['production-1'])
                    bad[key] = value
                    path.write_text(json.dumps(bad), encoding='utf8')
                    self.assertEqual('execution-failed', result()['status'])
                    pins['production-1'] = digest(path)
                    self.assertEqual('execution-failed', result()['status'])
            path.write_bytes(clean)
            pins['production-1'] = digest(path)
            duplicate = folder/'public-receipt-2-copy'
            duplicate.mkdir()
            (duplicate/'receipt.json').write_bytes(clean)
            self.assertEqual('execution-failed', result()['status'])
            (duplicate/'receipt.json').unlink()
            duplicate.rmdir()
            path.unlink()
            failed = result()
            self.assertEqual('execution-failed', failed['status'])
            self.assertIn('mechanisms', failed['receipts'])

    def test_long_layer_balances_all_scenarios_across_three_shards_and_enforces_conservation(self):
        from public_check import REPO
        from public_batch import plan_layer
        from public_parallel import LONG_SHARDS, new_plan

        expected_layer = plan_layer(REPO, 'long')
        expected_ids = [case['id'] for row in expected_layer['suites'] for case in row['plan']['scenarios']]
        plan = new_plan(REPO, layer_kind='long')
        self.assertIsNone(plan['mechanisms'])
        self.assertEqual(set(LONG_SHARDS), set(plan['shards']))
        sharded_ids = [case['id'] for shard in LONG_SHARDS for case in plan['shards'][shard]]
        self.assertEqual(len(expected_ids), len(sharded_ids))
        self.assertEqual(set(expected_ids), set(sharded_ids))
        counts = [len(plan['shards'][shard]) for shard in LONG_SHARDS]
        self.assertLessEqual(max(counts) - min(counts), 1)

        identity = dict(run='200', attempt='1', head='a'*40, checkout='b'*40, tree='c'*40)
        bundle = dict(plan, identity=identity, toolchain={'jdk': '25'}, gradle={'version': '9.3.1'}, archiveSha256='d'*64)
        plan_sha = 'f'*64
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            pins = {}
            for shard, cases in bundle['shards'].items():
                scenarios = [dict(suite=c['suite'], id=c['id'], kind=c['kind'], status='passed',
                                  elapsedSeconds=1.0,
                                  commands=[c['id']] + ([c['id']+'-recompare'] if c.get('recompare') else []),
                                  archive=dict(id=c['id'], kind=c['kind']))
                             for c in cases]
                row = dict(identity=identity, planSha256=plan_sha, toolchain=bundle['toolchain'],
                           archiveSha256=bundle['archiveSha256'], status='passed', gradle=None,
                           shard=shard, coverage=dict(scenarios=scenarios))
                path = folder/f'public-long-receipt-1-{shard}'/'receipt.json'
                path.parent.mkdir()
                write_json(path, row)
                pins[shard] = digest(path)
            artifacts = {shard: '2'*64 for shard in LONG_SHARDS}
            ok = aggregate(bundle, plan_sha, folder, pins, dict(prepare='success', scenarios='success'),
                           artifacts, lambda k, r: None, receipt_prefix='public-long-receipt', layer_kind='long')
            self.assertEqual('passed', ok['status'], ok['errors'])
            bad_job = aggregate(bundle, plan_sha, folder, pins, dict(prepare='success', scenarios='cancelled'),
                                artifacts, lambda k, r: None, receipt_prefix='public-long-receipt', layer_kind='long')
            self.assertEqual('execution-failed', bad_job['status'])
            (folder/'public-long-receipt-1-long-3'/'receipt.json').unlink()
            missing = aggregate(bundle, plan_sha, folder, pins, dict(prepare='success', scenarios='success'),
                                artifacts, lambda k, r: None, receipt_prefix='public-long-receipt', layer_kind='long')
            self.assertEqual('execution-failed', missing['status'])

    def test_workflows_enable_repo_wide_parallel_pr_and_sharded_long_with_fallbacks(self):
        import re
        from public_check import REPO
        from public_parallel import MECHANISMS
        pr_yml = (REPO/'.github/workflows/public-pr.yml').read_text(encoding='utf8')
        self.assertNotIn('codex/phase-six-asp-test', pr_yml)
        self.assertIn("vars.PUBLIC_PR_PARALLEL == 'false'", pr_yml)
        self.assertIn("inputs.execution == 'serial'", pr_yml)
        for shard in MECHANISMS:
            self.assertIn(shard, pr_yml)
            self.assertIn(f'{shard.replace("-", "_")}_artifact', pr_yml)

        long_yml = (REPO/'.github/workflows/public-long.yml').read_text(encoding='utf8')
        for token in ('public-long-prepare:', 'public-long-scenarios:', 'public-long-coverage:',
                      'public-final-candidate:', 'long-1', 'long-2', 'long-3',
                      "vars.PUBLIC_LONG_PARALLEL == 'false'", 'all_formats:', '--all-formats'):
            self.assertIn(token, long_yml)
        self.assertIn('all_formats:', pr_yml)
        self.assertIn('--all-formats', pr_yml)

        from public_parallel import LONG_SHARDS, SCENARIOS, new_plan
        expanded_pr = new_plan(REPO, layer_kind='pr', all_formats=True)
        self.assertTrue(expanded_pr['allFormats'])
        self.assertEqual(213, sum(len(expanded_pr['shards'][s]) for s in SCENARIOS))
        expanded_long = new_plan(REPO, layer_kind='long', all_formats=True)
        self.assertTrue(expanded_long['allFormats'])
        self.assertEqual(33, sum(len(expanded_long['shards'][s]) for s in LONG_SHARDS))
        long_counts = [len(expanded_long['shards'][s]) for s in LONG_SHARDS]
        self.assertLessEqual(max(long_counts) - min(long_counts), 1)

        draft_yml = (REPO/'SimulationTest/ci/public-pr.yml').read_text(encoding='utf8')
        versions = []
        for path_label, content in (('.github/workflows/public-pr.yml', pr_yml),
                                    ('.github/workflows/public-long.yml', long_yml),
                                    ('SimulationTest/ci/public-pr.yml', draft_yml)):
            blocks = re.findall(r'uses:\s*actions/setup-java@[^\r\n]+\r?\n\s+with:\r?\n\s+distribution:\s*(\S+)\r?\n\s+java-version:\s*[\'"]?([^\'"\r\n]+)[\'"]?', content)
            self.assertGreaterEqual(len(blocks), 1, path_label)
            for dist, ver in blocks:
                self.assertEqual('temurin', dist, path_label)
                self.assertRegex(ver, r'^25\.\d+\.\d+(?:\.\d+)?\+\d+$', f'{path_label} uses floating JDK version: {ver}')
                versions.append(ver)
        self.assertEqual(1, len(set(versions)), f'Workflows disagree on pinned Temurin version: {set(versions)}')

    def test_toolchain_mismatch_is_rejected_and_mechanisms_shard_with_strict_conservation(self):
        from public_check import REPO
        from public_parallel import MECHANISMS, SCENARIOS, aggregate, new_plan, run_shard, write_json

        plan = new_plan(REPO, layer_kind='pr')
        self.assertEqual(6, len(MECHANISMS))
        self.assertEqual({*MECHANISMS, *SCENARIOS}, set(plan['shards']))
        self.assertEqual(set(MECHANISMS), set(plan['mechanismShards']))

        full_mech = plan['mechanisms']
        expected_pairs = {(g['fixture'], mod, cls): tuple(g['owners'][mod][cls])
                          for g in full_mech['groups'] for mod, classes in g['tests'].items() for cls in classes}
        sharded_pairs = []
        for shard in MECHANISMS:
            sub = plan['mechanismShards'][shard]
            shard_class_count = sum(len(classes) for g in sub['groups'] for classes in g['tests'].values())
            self.assertGreater(shard_class_count, 0, shard)
            self.assertLessEqual(shard_class_count, 400, f'{shard} exceeds safe single-job class budget: {shard_class_count}')
            for g in sub['groups']:
                for mod, classes in g['tests'].items():
                    for cls in classes:
                        sharded_pairs.append(((g['fixture'], mod, cls), tuple(g['owners'][mod][cls])))
        self.assertEqual(len(expected_pairs), len(sharded_pairs))
        self.assertEqual(expected_pairs, dict(sharded_pairs))

        sharded_py = [p for shard in MECHANISMS for p in plan['mechanismShards'][shard]['pythonTests']]
        self.assertEqual(len(full_mech['pythonTests']), len(sharded_py))
        self.assertEqual(set(full_mech['pythonTests']), set(sharded_py))
        py_shards_used = [shard for shard in MECHANISMS if plan['mechanismShards'][shard]['pythonTests']]
        self.assertGreater(len(py_shards_used), 1, 'LPT should distribute pythonTests across multiple mechanism shards')

        weights = plan['mechanismWeights']
        self.assertEqual(set(MECHANISMS), set(weights))
        self.assertLessEqual(max(weights.values()) - min(weights.values()), 45.0,
                             f'LPT mechanism shard weight spread too wide: {weights}')

        from public_parallel import load_mechanism_timings
        pc_map = load_mechanism_timings(REPO).get('jvmSeconds', {}).get('pc', {})
        pc_weights = {
            shard: sum(pc_map.get(cls, 1.0) for g in plan['mechanismShards'][shard]['groups']
                       for cls in g['tests'].get('pc', ()))
            for shard in MECHANISMS
        }
        self.assertLessEqual(max(pc_weights.values()) - min(pc_weights.values()), 30.0,
                             f'Serial :pc:test weight spread too wide across mechanism shards: {pc_weights}')

        # Toolchain drift check in run_shard (e.g., 25.0.5+8 vs 25.0.5.1+2)
        identity = dict(run='300', attempt='1', head='a'*40, checkout='b'*40, tree='c'*40)
        base_tools = {'javaVersion': ['SEMANTIC_VERSION="25.0.5+8"']}
        drifted_tools = {'javaVersion': ['SEMANTIC_VERSION="25.0.5.1+2"']}
        bundle = dict(plan, identity=identity, source=[{'path': 'in', 'sha256': '1'}],
                      toolchain=base_tools, gradle={'version': '9.3.1'}, archiveSha256='d'*64, files=[])
        with (tempfile.TemporaryDirectory() as tmp,
              patch('public_parallel.candidate', return_value=identity),
              patch('public_parallel.identities', return_value=bundle['source']),
              patch('public_parallel.toolchain', return_value=drifted_tools)):
            mismatch = run_shard(Path(tmp), bundle, '0'*64, MECHANISMS[0], None, Path(tmp)/'mismatch')
            self.assertEqual('execution-failed', mismatch['status'])
            self.assertEqual('Shard toolchain differs', mismatch['error'])

        # Conservation check in aggregate across all 4 mechanism shards + scenario shards
        plan_sha = '9'*64
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            pins = {}
            for shard in bundle['shards']:
                if shard in MECHANISMS:
                    sub = bundle['mechanismShards'][shard]
                    cov = dict(
                        groups=[dict(fixture=g['fixture'], methods=[
                            dict(module=mod, className=cls, method='test_case()', suites=g['owners'][mod][cls])
                            for mod, classes in g['tests'].items() for cls in classes
                        ]) for g in sub['groups']],
                        python=[dict(path=p, suites=sub['pythonOwners'][p], tests=1) for p in sub['pythonTests']]
                    )
                    gradle_val = bundle['gradle']
                else:
                    cases = bundle['shards'][shard]
                    cov = dict(scenarios=[dict(suite=c['suite'], id=c['id'], kind=c['kind'], status='passed',
                                               elapsedSeconds=1.0,
                                               commands=[c['id']] + ([c['id']+'-recompare'] if c.get('recompare') else []) + ([c['id']+'-assertions'] if c.get('archiveAssertions') else []),
                                               archive=dict(id=c['id'], kind=c['kind'])) for c in cases])
                    gradle_val = None
                row = dict(identity=identity, planSha256=plan_sha, toolchain=base_tools,
                           archiveSha256=bundle['archiveSha256'], status='passed', gradle=gradle_val,
                           shard=shard, coverage=cov)
                p = folder/f'public-receipt-1-{shard}'/'receipt.json'
                p.parent.mkdir()
                write_json(p, row)
                pins[shard] = digest(p)
            artifacts = {shard: '3'*64 for shard in bundle['shards']}
            jobs = dict(prepare='success', detekt='success', mechanism='success', scenarios='success')
            ok = aggregate(bundle, plan_sha, folder, pins, jobs, artifacts, lambda k, r: None)
            self.assertEqual('passed', ok['status'], ok['errors'])

            # Tamper: duplicate a class from mechanisms-1 into mechanisms-2 -> must fail conservation
            m2_path = folder/f'public-receipt-1-{MECHANISMS[1]}'/'receipt.json'
            m2_orig = m2_path.read_bytes()
            m1_row = json.loads((folder/f'public-receipt-1-{MECHANISMS[0]}'/'receipt.json').read_bytes())
            m2_bad = json.loads(m2_orig)
            m2_bad['coverage']['groups'][0]['methods'].append(m1_row['coverage']['groups'][0]['methods'][0])
            m2_path.write_text(json.dumps(m2_bad), encoding='utf8')
            pins[MECHANISMS[1]] = digest(m2_path)
            dup_res = aggregate(bundle, plan_sha, folder, pins, jobs, artifacts, lambda k, r: None)
            self.assertEqual('execution-failed', dup_res['status'])
            m2_path.write_bytes(m2_orig)
            pins[MECHANISMS[1]] = digest(m2_path)

    def test_saturation_timing_has_a_dedicated_gradle_invocation(self):
        from public_check import REPO
        from public_parallel import new_plan

        benchmark = 'com.rustedwarfare.reforge.core.sim.EngP029002FactoryRowSaturationAndEscapeTest'
        plan = new_plan(REPO, layer_kind='pr')
        assigned = [g for shard in plan['mechanismShards'].values() for g in shard['groups']
                    if benchmark in g['tests'].get('core', [])]
        self.assertEqual(1, len(assigned))
        group, = assigned
        self.assertEqual({'core': [benchmark]}, group['tests'])
        original, = [g for g in plan['mechanisms']['groups'] if benchmark in g['tests'].get('core', [])]
        self.assertEqual(original['fixture'], group['fixture'])
        self.assertEqual(original['owners']['core'][benchmark], group['owners']['core'][benchmark])

    def test_lpt_mechanism_allocation_supports_short_name_fallback_module_median_and_tie_break(self):
        from public_parallel import MECHANISMS, allocate_mechanisms

        synthetic = dict(
            groups=[
                dict(
                    fixture=None,
                    tests={
                        'core': [
                            'com.rustedwarfare.reforge.core.sim.subpkg.AlphaMovedTest',
                            'com.rustedwarfare.reforge.core.sim.BrandNewUnknownTest',
                            'com.rustedwarfare.reforge.core.sim.ExactKnownTest',
                        ],
                        'research': [
                            'com.rustedwarfare.reforge.research.EngP027007ResearchPlatformAndTrackATest',
                        ],
                    },
                    suites=['tooling'],
                    owners={
                        'core': {
                            'com.rustedwarfare.reforge.core.sim.subpkg.AlphaMovedTest': ['tooling'],
                            'com.rustedwarfare.reforge.core.sim.BrandNewUnknownTest': ['tooling'],
                            'com.rustedwarfare.reforge.core.sim.ExactKnownTest': ['tooling'],
                        },
                        'research': {
                            'com.rustedwarfare.reforge.research.EngP027007ResearchPlatformAndTrackATest': ['tooling'],
                        },
                    },
                )
            ],
            pythonTests=['Engine/research/python/tests/test_rwre_client.py', 'SimulationTest/ci/test_new_unknown.py'],
            pythonOwners={
                'Engine/research/python/tests/test_rwre_client.py': ['tooling'],
                'SimulationTest/ci/test_new_unknown.py': ['tooling'],
            },
            deduplicated=[],
        )
        timings = dict(
            source='unit-test-lpt',
            jvmSeconds={
                # Original root-package FQCN for AlphaMovedTest=20.0; ExactKnownTest=10.0; Probe3=4.0 -> median=10.0
                'core': {
                    'com.rustedwarfare.reforge.core.sim.AlphaMovedTest': 20.0,
                    'com.rustedwarfare.reforge.core.sim.ExactKnownTest': 10.0,
                    'com.rustedwarfare.reforge.core.sim.ProbeThreeTest': 4.0,
                },
                'research': {
                    'com.rustedwarfare.reforge.research.EngP027007ResearchPlatformAndTrackATest': 15.0,
                },
            },
            pythonSeconds={
                'Engine/research/python/tests/test_rwre_client.py': 12.0,
                'SimulationTest/ci/test_other.py': 6.0,  # median = 9.0 for unknown Python script
            },
        )
        shards, weights = allocate_mechanisms(synthetic, timings, return_weights=True)
        # Expected item weights: AlphaMovedTest=20 (short-name fallback), Research=15, rwre_client=12,
        # BrandNewUnknownTest=10 (core median), ExactKnownTest=10, test_new_unknown.py=9 (python median).
        # Total = 76.0 across 6 shards (1 item per shard in descending LPT order).
        self.assertAlmostEqual(76.0, sum(weights.values()), places=3)
        self.assertEqual(set(MECHANISMS), set(shards))
        self.assertEqual(20.0, weights['mechanisms-1'])
        self.assertEqual(15.0, weights['mechanisms-2'])
        self.assertEqual(12.0, weights['mechanisms-3'])
        self.assertEqual(10.0, weights['mechanisms-4'])
        self.assertEqual(10.0, weights['mechanisms-5'])
        self.assertEqual(9.0, weights['mechanisms-6'])

        for bad_val in (0.0, -1.5, float('nan'), float('inf'), True):
            with self.assertRaises(ValueError):
                allocate_mechanisms(synthetic, dict(jvmSeconds={'core': {'A': bad_val}}, pythonSeconds={}))

    def test_precompiled_test_build_transfer_verifies_digests_and_rejects_path_escape_or_tampering(self):
        from public_parallel import (
            aggregate, copy_distribution, install_precompiled_test_build, stage_precompiled_test_build,
        )

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src_build = root / 'src-build'
            (src_build / 'core/classes/kotlin/test').mkdir(parents=True)
            (src_build / 'core/classes/kotlin/test/ProbeTest.class').write_bytes(b'\xca\xfe\xba\xbe\x01')
            (src_build / 'research/libs').mkdir(parents=True)
            (src_build / 'research/libs/research.jar').write_bytes(b'PK-research')
            # Untrusted test-results directory must NOT be staged into precompiled transfer
            (src_build / 'core/test-results/test').mkdir(parents=True)
            (src_build / 'core/test-results/test/TEST-stale.xml').write_bytes(b'<testsuite/>')

            stage = root / 'stage'
            files = stage_precompiled_test_build(src_build, stage)
            rels = [r['path'] for r in files]
            self.assertIn('core/classes/kotlin/test/ProbeTest.class', rels)
            self.assertIn('research/libs/research.jar', rels)
            self.assertTrue(all('test-results' not in r for r in rels))

            archive = root / 'test-build.tar'
            copy_distribution(stage, archive, files)
            archive_sha = digest(archive)

            dst_build = root / 'dst-build'
            (dst_build / 'public-transfer').mkdir(parents=True)
            (dst_build / 'public-transfer/keep.txt').write_text('keep', encoding='utf8')
            install_precompiled_test_build(archive, archive_sha, root / 'unpack-ok', dst_build, files)
            self.assertEqual(b'\xca\xfe\xba\xbe\x01', (dst_build / 'core/classes/kotlin/test/ProbeTest.class').read_bytes())
            self.assertEqual('keep', (dst_build / 'public-transfer/keep.txt').read_text(encoding='utf8'))

            with self.assertRaises(ValueError):
                install_precompiled_test_build(archive, '0' * 64, root / 'unpack-bad-sha', dst_build, files)
            with self.assertRaises(ValueError):
                install_precompiled_test_build(
                    archive, archive_sha, root / 'unpack-bad-prefix', dst_build,
                    [dict(files[0], path='core/test-results/test/TEST-stale.xml')],
                )

            # Verify aggregate rejects mismatched testArchiveSha256 on mechanism shards
            identity = dict(run='10', attempt='1', head='a' * 40, checkout='b' * 40, tree='c' * 40)
            bundle = dict(
                identity=identity, toolchain={'jdk': '25'}, gradle={'version': '9.3.1'},
                archiveSha256='d' * 64, testArchiveSha256=archive_sha,
                shards={'mechanisms': []},
                mechanisms=dict(groups=[], pythonTests=[], pythonOwners={}),
            )
            plan_sha = 'e' * 64
            receipt_dir = root / 'receipts'
            r_path = receipt_dir / 'public-receipt-1-mechanisms/receipt.json'
            r_path.parent.mkdir(parents=True)
            bad_receipt = dict(
                identity=identity, planSha256=plan_sha, toolchain=bundle['toolchain'],
                archiveSha256=bundle['archiveSha256'], testArchiveSha256='f' * 64,
                status='passed', gradle=bundle['gradle'], shard='mechanisms',
                coverage=dict(groups=[], python=[]),
            )
            write_json(r_path, bad_receipt)
            agg = aggregate(
                bundle, plan_sha, receipt_dir, {'mechanisms': digest(r_path)},
                dict(prepare='success', detekt='success', mechanism='success', scenarios='success'),
                {'mechanisms': '1' * 64}, lambda k, r: None,
            )
            self.assertEqual('execution-failed', agg['status'])
            self.assertTrue(any('precompiled test-build digest' in err for err in agg['errors']))

    def test_gradle_transfer_follows_prepare_dependency(self):
        import re
        from public_check import REPO

        workflow = (REPO/'.github/workflows/public-pr.yml').read_text(encoding='utf8')
        jobs = dict(re.findall(r'^  (public-[\w-]+):\n(.*?)(?=^  public-|\Z)', workflow, re.M | re.S))
        artifact = 'name: public-gradle-dependencies-${{ github.run_attempt }}'
        self.assertEqual(['public-prepare', 'public-mechanisms'],
                         [job for job, body in jobs.items() if artifact in body])
        prepare, shards = jobs['public-prepare'], jobs['public-mechanisms']
        self.assertIn('needs: public-prepare', shards)
        self.assertIn('--transfer-gradle', prepare)
        self.assertIn('if-no-files-found: error', prepare.split(artifact)[1].split('      - uses:')[0])
        self.assertIn('shard: [' + ', '.join(f'mechanisms-{i}' for i in range(1, 7)) + ']', shards)
        self.assertNotIn('cold_gradle_artifact', workflow)
        self.assertNotIn('actions/cache/restore@', shards)
        self.assertIn('GRADLE_USER_HOME:', shards)
        self.assertLess(shards.index('name: public-plan-'), shards.index(artifact))
        self.assertLess(shards.index(artifact), shards.index('public_parallel.py shard'))
        for name in ('public-mechanisms', 'public-scenarios', 'public-coverage'):
            self.assertIn("steps.plan.outcome == 'failure'", jobs[name])
            self.assertIn('same SHA', jobs[name])

    def test_missing_attempt_plan_is_not_replaced_by_previous_attempt(self):
        from public_parallel import checked_plan
        with tempfile.TemporaryDirectory() as tmp:
            previous = Path(tmp)/'public-plan-1'
            previous.mkdir()
            write_json(previous/'plan.json', {'identity': {'attempt':'1'}})
            pin = digest(previous/'plan.json')
            with self.assertRaisesRegex(ValueError, 'same SHA'):
                checked_plan(Path(tmp)/'public-plan-2', pin)
            with self.assertRaisesRegex(ValueError, 'digest differs'):
                checked_plan(previous, '0'*64)

    def test_same_attempt_dependencies_cover_cold_hot_and_partial_cache(self):
        from public_parallel import pack_gradle, install_gradle
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            module = Path('caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-test/2.3.20/h/kotlin-test-2.3.20.pom')
            wrapper = Path('wrapper/dists/gradle-9.3.1-bin/hash')
            launcher = wrapper/'gradle-9.3.1/lib/gradle-launcher-9.3.1.jar'
            marker = wrapper/'gradle-9.3.1-bin.zip.ok'
            def supply(rel):
                (home/rel).parent.mkdir(parents=True, exist_ok=True)
                (home/rel).write_bytes(b'fixture')

            for state in ('cold', 'hot', 'partial'):
                home = root/state
                archive = root/(state+'.tar')
                if state != 'cold':
                    supply(launcher)
                    supply(marker)
                    supply(Path('caches/modules-2/metadata-2.107/descriptors/data.bin'))
                    if state == 'hot':
                        supply(module)
                # Model prepare resolving the missing test runtime files before packaging.
                missing = [rel for rel in (launcher, marker, module) if not (home/rel).exists()]
                self.assertEqual({'cold': 3, 'hot': 0, 'partial': 1}[state], len(missing))
                if state == 'partial':
                    with self.assertRaisesRegex(ValueError, 'modules-2'):
                        pack_gradle(home, root/'incomplete.tar', '9.3.1')
                for rel in missing + [Path('gradle.properties'), Path('init.d/user.gradle'),
                                      Path('caches/modules-2/modules-2.lock')]:
                    supply(rel)
                sha = pack_gradle(home, archive, '9.3.1')
                isolated = root/(state+'-isolated')
                install_gradle(archive, sha, isolated, '9.3.1')
                self.assertEqual(b'fixture', (isolated/module).read_bytes())
                self.assertFalse((isolated/'gradle.properties').exists())
                self.assertFalse((isolated/'init.d').exists())
                self.assertFalse(list(isolated.rglob('*.lock')))
            with self.assertRaisesRegex(ValueError, 'digest'):
                install_gradle(archive, '0'*64, root/'bad', '9.3.1')
            with self.assertRaisesRegex(ValueError, 'missing'):
                install_gradle(root/'absent', sha, root/'none', '9.3.1')
            (home/wrapper/'gradle-9.3.1-bin.zip.ok').unlink()
            with self.assertRaisesRegex(ValueError, 'wrapper'):
                pack_gradle(home, root/'broken.tar', '9.3.1')

    def test_workflows_enforce_readonly_pr_gradle_cache_and_main_only_cache_save(self):
        import re
        from public_check import REPO

        for rel in ('.github/workflows/public-pr.yml', '.github/workflows/public-long.yml'):
            text = (REPO / rel).read_text(encoding='utf8')
            # Forbid combined read+write actions/cache@ (must explicitly split restore vs main-only save)
            self.assertEqual([], re.findall(r'uses:\s*actions/cache@[0-9a-f]+', text), rel)
            self.assertGreaterEqual(len(re.findall(r'uses:\s*actions/cache/restore@[0-9a-f]+', text)), 2, rel)
            # Every actions/cache/save step must carry a strict main-branch & non-PR guard right next to it
            lines = text.splitlines()
            save_indices = [idx for idx, line in enumerate(lines) if 'actions/cache/save@' in line]
            self.assertGreaterEqual(len(save_indices), 1, rel)
            for idx in save_indices:
                window = '\n'.join(lines[max(0, idx - 3): min(len(lines), idx + 4)])
                self.assertIn("github.event_name != 'pull_request'", window, f'{rel} line {idx+1} missing non-PR guard')
                self.assertIn("github.ref == 'refs/heads/main'", window, f'{rel} line {idx+1} missing main-ref guard')

        pr_text = (REPO / '.github/workflows/public-pr.yml').read_text(encoding='utf8')
        self.assertIn('name: public-test-build-${{ github.run_attempt }}', pr_text)
        self.assertIn('SimulationTest/build/public-parallel/transfer/test-build.tar', pr_text)
        self.assertIn('public-detekt:', pr_text)
        self.assertIn('"detekt":"${{ needs.public-detekt.result }}"', pr_text)


if __name__ == '__main__':
    unittest.main()
