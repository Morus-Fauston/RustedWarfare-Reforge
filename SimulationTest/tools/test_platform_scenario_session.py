"""Independent tool examples; actual Session/PC runs are verified separately."""
import unittest
import copy
from platform_scenario import compare_run, PlatformError
import json
from pathlib import Path
import tempfile


class SessionArchiveTest(unittest.TestCase):
    def test_session_uses_one_unicode_wildcard_and_a_short_working_directory(self):
        from unittest.mock import patch
        from types import SimpleNamespace
        from platform_scenario import run_session, save
        with tempfile.TemporaryDirectory(prefix='platform-argument-file-') as temporary:
            root=Path(temporary); (root/'inputs').mkdir()
            (root/'inputs/owned.txt').write_text('owned',encoding='utf8')
            lib=root/'distribution with spaces/lib';lib.mkdir(parents=True)
            for name in ('owned-one.jar','owned-two.jar'):
                (lib/name).write_bytes(b'Owned non-executable process-boundary fixture')
            save(root/'scenario.json',dict(inputs='inputs'));save(root/'contract.json',{})
            with patch('platform_scenario.subprocess.run',return_value=SimpleNamespace(returncode=1)) as process:
                run_session(root/'scenario.json',root/'contract.json',lib.parent,root/'output')
            argv=process.call_args.args[0]
            self.assertIn('-cp',argv)
            self.assertFalse(any(a.startswith('@') for a in argv))
            wildcard=argv[argv.index('-cp')+1]
            expected=str(lib.resolve()/'*')
            if __import__('os').name=='nt':expected='\\\\?\\'+expected
            self.assertEqual(expected,wildcard)
            self.assertEqual(Path(tempfile.gettempdir()).resolve(),process.call_args.kwargs['cwd'])
            manifest=json.loads((root/'output/manifest.json').read_text(encoding='utf8'))
            self.assertEqual(['owned-one.jar','owned-two.jar'],[p['path'] for p in manifest['packageFiles']])
            self.assertEqual(str(Path(tempfile.gettempdir()).resolve()),manifest['commandCwd'])

    def test_session_timeout_preserves_separate_execution_and_incomplete_archive(self):
        from unittest.mock import patch
        import subprocess
        from platform_scenario import run_session, save, compare_archive
        with tempfile.TemporaryDirectory(prefix='platform-timeout-preservation-') as temporary:
            root=Path(temporary); (root/'inputs').mkdir(); (root/'inputs/owned.txt').write_text('owned',encoding='utf8')
            (root/'dist/lib').mkdir(parents=True); (root/'dist/lib/owned.jar').write_bytes(b'Owned non-executable fixture')
            save(root/'scenario.json',dict(inputs='inputs'));save(root/'contract.json',{})
            with patch('platform_scenario.subprocess.run',side_effect=subprocess.TimeoutExpired('owned external boundary',1)):
                result=run_session(root/'scenario.json',root/'contract.json',root/'dist',root/'output',timeout=1)
            self.assertEqual('timed-out',result['execution']['status'])
            self.assertEqual('not-run',result['consumption']['status'])
            self.assertEqual('preserved-incomplete',result['sealing']['status'])
            self.assertTrue((root/'output/stdout.log').is_file())
            self.assertIs(False,json.loads((root/'output/archive.json').read_text(encoding='utf8'))['complete'])
            with self.assertRaises(PlatformError):
                compare_archive(root/'output')

    def test_reused_world_text_does_not_hide_an_old_or_missing_generation(self):
        sample = dict(worldId='reused-world-text', stepIndex=-1, simulationTime=0,
                      units=[dict(unitId='f', ownerPlayerId='p1', typeId='landFactory')])
        intent = dict(intentId='choose', kind='select', unitId='f')
        rule = dict(intentId='choose', actionType='SelectAction', unitId='f', accepted=True,
                    assertions=[dict(path='units.f.typeId', operator='equals', value='landFactory')])
        rows = [dict(sequence=0, kind='load-ready', generation=2),
                dict(sequence=1, kind='observation', generation=2, phase='initial', sample=sample),
                dict(sequence=2, kind='intent-start', generation=2, intentId='choose'),
                dict(sequence=3, kind='observation', generation=2, phase='before-action', sample=sample),
                dict(sequence=4, kind='action', generation=2, type='SelectAction', unitId='f',
                     actorPlayerId='p1', result=dict(actionId='a', accepted=True)),
                dict(sequence=5, kind='observation', generation=2, phase='after-action', sample=sample),
                dict(sequence=6, kind='intent-end', generation=2, intentId='choose'),
                dict(sequence=7, kind='observation', generation=2, phase='before-close', sample=sample),
                dict(sequence=8, kind='closed', generation=2)]
        plan = dict(scenarioId='s', intents=[intent]); contract = dict(scenarioId='s', rules=[rule])
        anchors = [dict(intentId='choose', afterSequence=2, endSequence=5)]
        self.assertEqual(0, compare_run(rows, plan, contract, anchors)['exitCode'])
        for generation in (1, None, True, -1):
            changed = copy.deepcopy(rows); changed[5]['generation'] = generation
            with self.subTest(generation=generation), self.assertRaises(PlatformError):
                compare_run(changed, plan, contract, anchors)
        changed = copy.deepcopy(rows); del changed[5]['generation']
        with self.assertRaises(PlatformError):
            compare_run(changed, plan, contract, anchors)
        legacy = [{k:v for k,v in row.items() if k != 'generation' or row['kind']=='load-ready'} for row in rows]
        self.assertEqual(0, compare_run(legacy, plan, contract, anchors)['exitCode'])

    def test_session_forwards_its_explicit_process_budget_to_the_actual_java_load_boundary(self):
        from unittest.mock import patch
        from types import SimpleNamespace
        from platform_scenario import run_session, save
        with tempfile.TemporaryDirectory(prefix='platform-budget-') as folder:
            root=Path(folder);(root/'inputs').mkdir();(root/'inputs/input.txt').write_text('owned',encoding='utf8')
            (root/'dist/lib').mkdir(parents=True);(root/'dist/lib/owned.jar').write_bytes(b'owned')
            save(root/'plan.json',dict(inputs='inputs'));save(root/'contract.json',{})
            with patch('platform_scenario.subprocess.run',return_value=SimpleNamespace(returncode=1)) as process:
                result=run_session(root/'plan.json',root/'contract.json',root/'dist',root/'out',timeout=180)
            self.assertEqual('adapter-process',result['category'])
            self.assertEqual('180',process.call_args.args[0][-1])
            self.assertEqual(180,process.call_args.kwargs['timeout'])
            self.assertEqual('failed',result['execution']['status'])
            self.assertEqual(1,result['execution']['exitCode'])
            self.assertEqual('not-run',result['consumption']['status'])
            self.assertEqual('preserved-incomplete',result['sealing']['status'])
            self.assertIs(False,json.loads((root/'out/archive.json').read_text(encoding='utf8'))['complete'])
            for invalid in (0,-1,601):
                with self.subTest(timeout=invalid),self.assertRaises(PlatformError):
                    run_session(root/'plan.json',root/'contract.json',root/'dist',root/('invalid-'+str(invalid)),timeout=invalid)
                self.assertFalse((root/('invalid-'+str(invalid))).exists())

    def test_weighted_sound_contract_checks_exact_tables_and_only_legal_actual_choices_without_sample_quotas(self):
        from platform_scenario import compare_resource_sounds
        event = 'reforge:events/tank-fire'
        candidates = [dict(sound='owned:sounds/a', weight=2, providerId='owned:upper'),
                      dict(sound='owned:sounds/b', weight=1, providerId='owned:lower')]
        tables = {event: dict(providerId='owned:upper', totalWeight=3, candidates=candidates),
                  'owned:events/other': dict(providerId='owned:lower', totalWeight=1,
                      candidates=[dict(sound='owned:sounds/b', weight=1, providerId='owned:lower')])}
        expected = dict(eventId=event, events=tables, minimumRequests=1)
        stack = dict(events=copy.deepcopy(tables), resources={
            'owned:sounds/a': dict(path='a.wav', sha256='a'*64),
            'owned:sounds/b': dict(path='b.wav', sha256='b'*64)})
        request = dict(kind='sound-play-requested', eventId=event, resourceId='owned:sounds/b',
            path='b.wav', sha256='b'*64, volume=.3, pitch=1., pan=0., frame=1, serial=1, step=0, voice=1)
        rows = [dict(kind='visual-assets-ready', soundStack=stack),
                dict(kind='sound-backend-ready', backend='device-free'), request]
        self.assertEqual(['owned:sounds/b'], compare_resource_sounds(rows, expected)['selectedResources'])
        for field, value in [('weight', 1), ('providerId', 'owned:wrong'), ('sound', 'owned:sounds/missing')]:
            changed = copy.deepcopy(rows); changed[0]['soundStack']['events'][event]['candidates'][0][field] = value
            with self.subTest(field=field), self.assertRaises(PlatformError): compare_resource_sounds(changed, expected)
        changed = copy.deepcopy(rows); del changed[0]['soundStack']['events']['owned:events/other']
        with self.assertRaises(PlatformError): compare_resource_sounds(changed, expected)
        for field, value in [('resourceId', 'owned:sounds/outside'), ('path', 'a.wav'), ('position', [1, 2])]:
            changed = copy.deepcopy(rows); changed[-1][field] = value
            with self.subTest(field=field), self.assertRaises(PlatformError): compare_resource_sounds(changed, expected)
        with self.assertRaises(PlatformError): compare_resource_sounds(rows+[request], expected)

    def test_sound_contract_requires_authorized_requests_and_rejects_duplicates_failures_or_wrong_bindings(self):
        from platform_scenario import compare_resource_sounds
        expected = dict(eventId='reforge:events/tank-fire', resourceId='owned:sounds/shot',
                        providerId='owned:sound-wav', minimumRequests=1)
        stack = dict(events={expected['eventId']:dict(sound=expected['resourceId'], providerId=expected['providerId'])},
                     resources={expected['resourceId']:dict(path='fixed.wav', sha256='a'*64)})
        request = dict(kind='sound-play-requested', eventId=expected['eventId'], resourceId=expected['resourceId'],
                       path='fixed.wav', sha256='a'*64, volume=.3, pitch=1., pan=0., frame=1, serial=1, step=0, voice=1)
        rows = [dict(kind='visual-assets-ready', soundStack=stack),
                dict(kind='sound-backend-ready', backend='device-free'), request]
        self.assertEqual(1, compare_resource_sounds(rows, expected)['requests'])
        for key, value in [('resourceId', 'wrong:resource'), ('volume', 2.), ('pitch', 2.), ('pan', 1.),
                           ('position', [1, 2]), ('path', 'other.wav'), ('sha256', 'b'*64), ('voice', -1), ('frame', True)]:
            changed = copy.deepcopy(rows); changed[-1][key] = value
            with self.subTest(key=key), self.assertRaises(PlatformError): compare_resource_sounds(changed, expected)
        for changed in (rows[:-1], rows+[request], rows+[dict(kind='sound-play-failed')],
                        [rows[0], dict(kind='sound-backend-ready', backend='actual'), request]):
            with self.subTest(changed=changed), self.assertRaises(PlatformError): compare_resource_sounds(changed, expected)

        current=[dict(kind='load-ready',generation=1),*[dict(row,generation=1) for row in rows]]
        self.assertEqual(1,compare_resource_sounds(current,expected)['requests'])
        with self.assertRaises(PlatformError):compare_resource_sounds([current[0],*current],expected)
        for index in range(len(current)):
            for wrong in (2,True,None):
                changed=copy.deepcopy(current)
                if wrong is None:del changed[index]['generation']
                else:changed[index]['generation']=wrong
                with self.subTest(index=index,generation=wrong),self.assertRaises(PlatformError):
                    compare_resource_sounds(changed,expected)
        legacy=[dict(kind='load-ready',generation=1),dict(rows[0],generation=1),*rows[1:],dict(kind='closed')]
        self.assertEqual(1,compare_resource_sounds(legacy,expected)['requests'])
        for fault in ('missing-preparation','wrong-preparation','labelled-world','labelled-playback','duplicate-load'):
            changed=copy.deepcopy(legacy)
            if fault=='missing-preparation':del changed[1]['generation']
            elif fault=='wrong-preparation':changed[0]['generation']=2
            elif fault=='labelled-world':changed[-1]['generation']=1
            elif fault=='labelled-playback':changed[-2]['generation']=1
            else:changed.insert(0,copy.deepcopy(changed[0]))
            with self.subTest(legacy=fault),self.assertRaises(PlatformError):compare_resource_sounds(changed,expected)
        with self.assertRaises(PlatformError):compare_resource_sounds([*current,dict(kind='closed',generation=2)],expected)

    def test_resource_stack_contract_rejects_wrong_winners_layout_or_missing_preparation(self):
        from platform_scenario import compare_resource_images
        expectation = dict(packOrder=['owned:amber','owned:blue','reforge:base'], resources={
            'reforge:units/c_tank/body':dict(providerId='owned:amber',frameWidth=20,frameHeight=20,
                totalFrames=3,pixelWidth=120,pixelHeight=40,bound=True)})
        row = dict(kind='visual-assets-ready',resourceStack=copy.deepcopy(expectation))
        self.assertEqual(expectation['packOrder'],compare_resource_images([row],expectation)['packOrder'])
        for field,value in [('providerId','owned:blue'),('frameWidth',40),('pixelWidth',60),('bound',False)]:
            changed=copy.deepcopy(row)
            changed['resourceStack']['resources']['reforge:units/c_tank/body'][field]=value
            with self.subTest(field=field),self.assertRaises(PlatformError):compare_resource_images([changed],expectation)
        for rows in ([],[row,row]):
            with self.subTest(rows=len(rows)),self.assertRaises(PlatformError):compare_resource_images(rows,expectation)
        for bad in ({},dict(expectation,resources={}),dict(expectation,packOrder=[]),
                    dict(expectation,resources={'reforge:units/c_tank/body':dict(unknown=1)})):
            with self.subTest(bad=bad),self.assertRaises(PlatformError):compare_resource_images([row],bad)

    def test_input_manifest_uses_case_sensitive_posix_order_on_every_host(self):
        from platform_scenario import tree
        with tempfile.TemporaryDirectory(prefix='platform-manifest-') as folder:
            root = Path(folder)
            for name in ('extractor_back.ini', 'extractorT2.ini'):
                (root/name).write_text(name, encoding='utf8')
            self.assertEqual(['extractorT2.ini', 'extractor_back.ini'], [row['path'] for row in tree(root)])

    def test_archive_input_identity_survives_platform_order_but_rejects_changed_members(self):
        from platform_scenario import compare_archive, save, sha, tree
        with tempfile.TemporaryDirectory(prefix='platform-order-') as folder:
            root = Path(folder)
            from test_platform_session_cli import archive_fixture
            manifest=archive_fixture(root)
            original=tree(root/'inputSnapshot')
            for identities in (original, list(reversed(original))):
                manifest['inputFiles']=identities
                (root/'manifest.json').write_text(json.dumps(manifest),encoding='utf8')
                (root/'archive.json').write_text(json.dumps(dict(complete=True,backend='session',
                    files=[row for row in tree(root) if row['path']!='archive.json'])),encoding='utf8')
                # The independent reader checks the byte identity and consumes the
                # same captured content. Count real opens at the filesystem boundary.
                import subprocess
                import sys
                check = """
import collections, pathlib, sys
from platform_scenario import compare_archive
root = pathlib.Path(sys.argv[1]).resolve()
reads = collections.Counter()
def audit(event, args):
    if event == 'open' and isinstance(args[0], str):
        path = pathlib.Path(args[0])
        if path.is_relative_to(root):
            reads[path.relative_to(root).as_posix()] += 1
sys.addaudithook(audit)
assert compare_archive(root)['exitCode'] == 0
assert all(count == 1 for count in reads.values()), reads
"""
                executed = subprocess.run([sys.executable, '-B', '-c', check, str(root)],
                                          cwd=Path(__file__).parent, capture_output=True, text=True)
                self.assertEqual(0, executed.returncode, executed.stderr)
            for identities in (original[:-1],original+[original[0]],
                               [dict(original[0],sha256='changed'),original[1]]):
                manifest['inputFiles']=identities
                (root/'manifest.json').write_text(json.dumps(manifest),encoding='utf8')
                (root/'archive.json').write_text(json.dumps(dict(complete=True,backend='session',
                    files=[row for row in tree(root) if row['path']!='archive.json'])),encoding='utf8')
                with self.assertRaises(PlatformError):
                    compare_archive(root)

    def test_session_closed_does_not_hide_a_failed_windows_process_tail(self):
        intent=dict(intentId='choose',kind='select',unitId='f')
        rule=dict(intentId='choose',actionType='SelectAction',unitId='f',accepted=True,
                  assertions=[dict(path='units.f.typeId',operator='equals',value='landFactory')])
        sample=dict(worldId='w',stepIndex=0,simulationTime=0,units=[dict(unitId='f',ownerPlayerId='p1',typeId='landFactory')])
        rows=[dict(sequence=0,kind='resize',width=1200,height=800,screenWidth=1200,screenHeight=800),
              dict(sequence=1,kind='observation',phase='initial',sample=sample),
              dict(sequence=2,kind='observation',phase='before-action',sample=sample),
              dict(sequence=3,kind='action',type='SelectAction',unitId='f',actorPlayerId='p1',result=dict(actionId='click',accepted=True)),
              dict(sequence=4,kind='observation',phase='after-action',sample=sample),
              dict(sequence=5,kind='observation',phase='before-close',sample=sample),dict(sequence=6,kind='closed'),
              dict(sequence=7,kind='match-exit'),dict(sequence=8,kind='presentation-released'),
              dict(sequence=9,kind='application-disposed'),dict(sequence=10,kind='process-completed',status='normal')]
        args=(dict(scenarioId='s',intents=[intent]),dict(scenarioId='s',rules=[rule]),
              [dict(intentId='choose',afterSequence=1,endSequence=4)],dict(worldWidth=600,worldHeight=400))
        self.assertEqual(0,compare_run(rows,*args)['exitCode'])
        for fault in ('failed','missing-dispose','error','missing-process','out-of-order'):
            changed=copy.deepcopy(rows)
            if fault=='failed':changed[-1]['status']='failed'
            elif fault=='missing-dispose':changed[-2]['kind']='other'
            elif fault=='error':changed[-2]['kind']='application-error'
            elif fault=='missing-process':changed[-1]['kind']='other'
            else:changed[-2]['kind'],changed[-3]['kind']=changed[-3]['kind'],changed[-2]['kind']
            with self.subTest(fault=fault),self.assertRaises(PlatformError):compare_run(changed,*args)

    def test_streaming_jsonl_record_sequence_bounds_cache_and_rejects_truncated_tail(self):
        from platform_scenario import JsonlRecordSequence, iter_jsonl_records, session_anchors

        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'diagnostic.jsonl'
            rows = [
                dict(sequence=0, kind='observation', phase='initial', sample=dict(worldId='w', stepIndex=0, simulationTime=0, units=[])),
                dict(sequence=1, kind='intent-start', intentId='i1'),
                dict(sequence=2, kind='observation', phase='before-action', sample=dict(worldId='w', stepIndex=0, simulationTime=0, units=[dict(unitId='u1', ownerPlayerId='p1', typeId='builder')])),
                dict(sequence=3, kind='action', type='SelectAction', unitId='u1', actorPlayerId='p1', result=dict(actionId='a1', accepted=True)),
                dict(sequence=4, kind='observation', phase='after-action', sample=dict(worldId='w', stepIndex=0, simulationTime=0, units=[dict(unitId='u1', ownerPlayerId='p1', typeId='builder')])),
                dict(sequence=5, kind='intent-end', intentId='i1'),
                dict(sequence=6, kind='observation', phase='before-close', sample=dict(worldId='w', stepIndex=0, simulationTime=0, units=[])),
                dict(sequence=7, kind='closed'),
            ]
            path.write_text(''.join(json.dumps(r) + '\n' for r in rows), encoding='utf8')
            anchors = session_anchors(iter_jsonl_records(path))
            self.assertEqual([dict(intentId='i1', afterSequence=1, endSequence=4)], anchors)

            seq = JsonlRecordSequence(path, cache_size=3)
            self.assertEqual(len(rows), len(seq))
            for idx in range(len(rows)):
                self.assertEqual(rows[idx], seq[idx])
                self.assertLessEqual(len(seq._cache), 3)
            self.assertEqual(rows[-1], seq[-1])
            self.assertEqual(rows[2:5], seq[2:5])
            self.assertEqual(list(reversed(rows)), list(reversed(seq)))
            plan = dict(scenarioId='s1', intents=[dict(intentId='i1', kind='select', unitId='u1', waitSteps=0)])
            contract = dict(scenarioId='s1', rules=[dict(
                intentId='i1', actionType='SelectAction', unitId='u1', accepted=True,
                assertions=[dict(path='units.u1.typeId', operator='equals', value='builder')],
            )])
            self.assertEqual('passed', compare_run(seq, plan, contract, anchors)['status'])

            truncated = Path(folder) / 'truncated.jsonl'
            truncated.write_text('{"sequence":0}', encoding='utf8')
            with self.assertRaisesRegex(PlatformError, 'truncated'):
                JsonlRecordSequence(truncated)
            with self.assertRaisesRegex(PlatformError, 'truncated'):
                list(iter_jsonl_records(truncated))


if __name__ == '__main__':
    unittest.main()
