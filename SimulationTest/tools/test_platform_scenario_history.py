"""Independent tool examples; actual Session/PC runs are verified separately."""
import unittest
from platform_windows import validate_windows_plan
import copy
from platform_scenario import compare_history, compare_intent, compare_run, PlatformError, validate_history_action
import json
from pathlib import Path
import tempfile


class HistoryComparisonTest(unittest.TestCase):
    def test_windows_empty_release_binds_through_the_real_generation_filtered_reader(self):
        from platform_windows import wait_for_input
        from diagnostic_reader import DiagnosticReader
        sample=dict(worldId='w',stepIndex=100)
        events=[dict(kind='selection',generation=1,selectedId=None,selectedIds=[]),
            dict(kind='map-release',button=0,intent='Click',selectedIds=[]),
            dict(kind='observation',generation=1,phase='step',sample=sample)]
        with tempfile.TemporaryDirectory() as folder:
            path=Path(folder)/'diagnostic.jsonl'
            records=[dict(format='p001.windows-diagnostic.v1',runId='r',sequence=i,**r) for i,r in enumerate(events)]
            path.write_text(''.join(json.dumps(r)+'\n' for r in records),encoding='utf8')
            reader=DiagnosticReader(path)
            class Process:
                def poll(self):return None
            def wait(label,predicate):
                return reader.wait(label,predicate,Process(),generation=1,timeout=.1,sleep=lambda _:None)
            release,observed=wait_for_input(wait,reader,'empty',dict(noFormalAction=True),-1)
            self.assertEqual(records[1],release)
            self.assertEqual(sample,observed)

    def test_windows_empty_selection_wait_keeps_the_explicit_no_action_contract(self):
        from platform_windows import validate_windows_plan
        plan=dict(scenarioId='s',contentPack={},intents=[dict(intentId='empty',kind='select',waitSteps=600)])
        contract=dict(scenarioId='s',rules=[dict(intentId='empty')],
            history=dict(initialBalance=100,noActionIntents=['empty']))
        self.assertEqual([dict(intentId='empty',actionType='SelectAction',noFormalAction=True)],
            validate_windows_plan(plan,contract))
        for fault in ('unknown','duplicate','not-select','not-list'):
            p=copy.deepcopy(plan);c=copy.deepcopy(contract)
            if fault=='unknown':c['history']['noActionIntents']=['other']
            elif fault=='duplicate':c['history']['noActionIntents']=['empty','empty']
            elif fault=='not-select':p['intents'][0]['kind']='stop'
            else:c['history']['noActionIntents']='empty'
            with self.subTest(fault=fault),self.assertRaises(PlatformError):validate_windows_plan(p,c)

    def test_windows_empty_selection_requires_the_current_release_and_observation_without_any_formal_action(self):
        from platform_windows import input_receipt
        rule=dict(actionType='SelectAction',noFormalAction=True)
        sample=dict(worldId='w',stepIndex=100)
        rows=[dict(sequence=20,kind='selection',selectedId=None,selectedIds=[]),
            dict(sequence=21,kind='map-release',button=0,intent='Click',selectedIds=[]),
            dict(sequence=22,kind='observation',phase='step',sample=sample)]
        self.assertEqual((rows[1],sample),input_receipt(rows,rule,19))
        self.assertIsNone(input_receipt(rows,rule,22))
        for missing in (0,1,2):
            with self.subTest(missing=missing):self.assertIsNone(input_receipt(rows[:missing]+rows[missing+1:],rule,19))
        for fault in ('formal-action','selected-unit','wrong-button'):
            changed=copy.deepcopy(rows)
            if fault=='formal-action':changed.append(dict(sequence=23,kind='action',type='SelectAction'))
            elif fault=='selected-unit':changed[0].update(selectedId='a',selectedIds=['a'])
            else:changed[1]['button']=1
            if fault=='wrong-button':self.assertIsNone(input_receipt(changed,rule,19))
            else:
                with self.subTest(fault=fault),self.assertRaises(PlatformError):input_receipt(changed,rule,19)
        formal=[dict(sequence=30,kind='action',type='StopAction'),
            dict(sequence=31,kind='observation',phase='after-action',sample=sample)]
        self.assertEqual((formal[0],sample),input_receipt(formal,dict(actionType='StopAction'),29))
        self.assertIsNone(input_receipt(formal,dict(actionType='StopAction'),30))

    def test_windows_history_accepts_normal_content_menu_and_keeps_wait_bounds(self):
        from platform_windows import validate_windows_plan
        plan=dict(scenarioId='hover',contentPack=dict(directory='package',unitId='commandCenter'),
            intents=[dict(intentId='worker',kind='produce',typeId='builder',waitSteps=600)],
            windowsWaits=dict(worker=dict(rate=4,progressOnly=True,maximumSimulationSteps=720,
                maximumWallSeconds=10,stallSeconds=4)))
        contract=dict(scenarioId='hover',rules=[dict(intentId='worker')],history=dict(initialBalance=5000))
        self.assertEqual([dict(intentId='worker',actionType='ProduceAction')],validate_windows_plan(plan,contract))
        for fault in ('no-entry','wait-bound','unknown-action'):
            changed=copy.deepcopy(plan)
            if fault=='no-entry':changed.pop('contentPack')
            elif fault=='wait-bound':changed['windowsWaits']['worker']['maximumSimulationSteps']=1201
            else:changed['intents'][0]['kind']='invented'
            with self.subTest(fault=fault),self.assertRaises(PlatformError):validate_windows_plan(changed,contract)

    def test_default_windows_startup_uses_no_content_override_and_keeps_evidence_isolated(self):
        from platform_windows import startup_arguments
        snapshot=Path('owned-snapshot');evidence=Path('owned-evidence')
        plan = dict(testScene={}, windowsDefaultStart=True, scenarioId='public.phase-six-a-command-json.v1')
        args,title=startup_arguments(plan,snapshot,evidence)
        self.assertEqual(['--development','true','--evidence',str(evidence),'--visuals','placeholder'],args)
        self.assertEqual('RustedWarfare-Reforge | Phase VI A sandbox',title)
        explicit,title=startup_arguments({},snapshot,evidence)
        self.assertEqual(['--mode','sandbox','--inputs',str(snapshot),'--evidence',str(evidence),'--visuals','placeholder'],explicit)
        self.assertEqual('RustedWarfare-Reforge | P002 Windows sandbox',title)
        for invalid in (dict(plan, windowsDefaultStart='true'),dict(windowsDefaultStart=True),
                        dict(plan, scenarioId='public.phase-five-sandbox.v1'), dict(plan, windowsSpiderStart=True)):
            with self.subTest(plan=invalid),self.assertRaises(PlatformError):startup_arguments(invalid,snapshot,evidence)

    def test_progress_only_four_times_wait_is_explicit_and_keeps_all_existing_bounds(self):
        from platform_windows import validate_windows_plan
        plan=dict(scenarioId='s',testScene={},intents=[dict(intentId='wait',kind='select',waitSteps=600)],
            windowsWaits=dict(wait=dict(rate=4,progressOnly=True,maximumSimulationSteps=720,maximumWallSeconds=10,stallSeconds=4)))
        contract=dict(scenarioId='s',rules=[dict(intentId='wait')],history=dict(initialBalance=100))
        self.assertEqual([dict(intentId='wait',actionType='SelectAction')],validate_windows_plan(plan,contract))
        for fault in ('implicit','too-few-steps','unbounded','wall','stall','event-ambiguity'):
            changed=copy.deepcopy(plan);wait=changed['windowsWaits']['wait']
            if fault=='implicit':wait.pop('progressOnly')
            elif fault=='too-few-steps':wait['maximumSimulationSteps']=599
            elif fault=='unbounded':wait['maximumSimulationSteps']=1201
            elif fault=='wall':wait['maximumWallSeconds']=61
            elif fault=='stall':wait['stallSeconds']=11
            else:wait['eventKind']='unit-produced';wait['unitType']='builder'
            with self.subTest(fault=fault),self.assertRaises(PlatformError):validate_windows_plan(changed,contract)

    def test_windows_history_dispatches_the_existing_stop_action_and_rejects_unknown_intents(self):
        from platform_windows import validate_windows_plan
        plan=dict(scenarioId='s',testScene={},intents=[dict(intentId='stop',kind='stop')])
        contract=dict(scenarioId='s',rules=[dict(intentId='stop')],history=dict(initialBalance=100))
        self.assertEqual([dict(intentId='stop',actionType='StopAction')],validate_windows_plan(plan,contract))
        changed=copy.deepcopy(plan);changed['intents'][0]['kind']='invented'
        with self.assertRaises(PlatformError):validate_windows_plan(changed,contract)

    def test_history_checks_fractional_periodic_income_and_its_live_owned_source_at_every_boundary(self):
        from platform_scenario import compare_history
        source=dict(unitId='center',ownerPlayerId='p1',typeId='commandCenter',alive=True,
                    constructionProgress=1,position=dict(x=1,y=2))
        def sample(step,precise):
            return dict(worldId='w',stepIndex=step,simulationTime=step+1,balance=int(precise),credits=precise,
                        units=[copy.deepcopy(source)])
        rows=[dict(sequence=0,kind='observation',phase='initial',sample=sample(-1,100)),
              dict(sequence=1,kind='observation',phase='step',sample=sample(0,100)),
              dict(sequence=2,kind='observation',phase='before-action',sample=sample(0,100)),
              dict(sequence=3,kind='action',type='SelectAction',unitId='center',actorPlayerId='p1',
                   result=dict(actionId='select',accepted=True)),
              dict(sequence=4,kind='observation',phase='after-action',sample=sample(0,100)),
              dict(sequence=5,kind='observation',phase='step',sample=sample(1,104.5)),
              dict(sequence=6,kind='observation',phase='step',sample=sample(2,104.5)),
              dict(sequence=7,kind='observation',phase='before-close',sample=sample(2,104.5))]
        plan=dict(scenarioId='s',intents=[dict(intentId='select',kind='select',position=dict(x=1,y=2),waitSteps=1)])
        policy=dict(initialBalance=100,initialIncome=dict(unitId='center',typeId='commandCenter',period=2,credits=4.5))
        anchors=[dict(intentId='select',afterSequence=1,endSequence=6)]
        self.assertEqual(0,compare_history(rows,plan,policy,anchors)['exitCode'])
        for fault in ('early','missing','imprecise','double','dead','foreign','wrong-type','duplicate','incomplete'):
            changed=copy.deepcopy(rows)
            if fault=='early':changed[1]['sample'].update(balance=104,credits=104.5)
            elif fault=='missing':changed[5]['sample'].update(balance=100,credits=100)
            elif fault=='imprecise':changed[5]['sample']['credits']=104.4
            elif fault=='double':changed[6]['sample'].update(balance=109,credits=109)
            elif fault=='dead':changed[5]['sample']['units'][0]['alive']=False
            elif fault=='foreign':changed[5]['sample']['units'][0]['ownerPlayerId']='p2'
            elif fault=='wrong-type':changed[5]['sample']['units'][0]['typeId']='builder'
            elif fault=='duplicate':changed[5]['sample']['units'].append(copy.deepcopy(source))
            else:changed[5]['sample']['units'][0]['constructionProgress']=.5
            with self.subTest(fault=fault),self.assertRaises(PlatformError):compare_history(changed,plan,policy,anchors)
        for invalid in (dict(period=0),dict(credits=float('nan')),dict(extra=True),dict(period=True)):
            changed=copy.deepcopy(policy);changed['initialIncome'].update(invalid)
            with self.subTest(invalid=invalid),self.assertRaises(PlatformError):compare_history(rows,plan,changed,anchors)

    def test_native_history_targets_use_the_approved_pixel_footprint_only(self):
        from platform_scenario import validate_history_action
        sample=dict(worldId='w',stepIndex=0,simulationTime=1,
            units=[dict(unitId='a',ownerPlayerId='p1',alive=True,moveTarget=dict(x=170.3125,y=150.00007))])
        rows=[dict(sequence=0,kind='observation',phase='before-action',sample=sample),
              dict(sequence=1,kind='action',unitId='a',actorPlayerId='p1',target=dict(x=170.3125,y=150.00007)),
              dict(sequence=2,kind='observation',phase='after-action',sample=sample)]
        intent=dict(kind='move',position=dict(x=170,y=150))
        geometry=dict(worldWidth=800,worldHeight=600,viewport=dict(width=1200,height=800,screenWidth=1200,screenHeight=800))
        validate_history_action(rows,rows[1],intent,geometry)
        with self.assertRaises(PlatformError):validate_history_action(rows,rows[1],intent)
        for value in (171,float('nan')):
            changed=copy.deepcopy(rows);changed[1]['target']['x']=value
            with self.assertRaises(PlatformError):validate_history_action(changed,changed[1],intent,geometry)
        for value in (None,dict(x=999,y=999),dict(x=170.3125,y=150.00008)):
            changed=copy.deepcopy(rows)
            changed[2]['sample']['units'][0]['moveTarget']=value
            with self.subTest(moveTarget=value),self.assertRaises(PlatformError):
                validate_history_action(changed,changed[1],intent,geometry)

    def test_move_receipt_and_exact_route_are_verified_at_their_own_steps(self):
        target = dict(x=170, y=150)
        unit = dict(unitId='a', ownerPlayerId='p1', alive=True, position=dict(x=120, y=150),
                    moveTarget=None, pathPoints=[], tasks=[])
        task = dict(kind='move', target=target)

        def observation(sequence, phase, state, events=()):
            return dict(sequence=sequence, kind='observation', phase=phase,
                        sample=dict(worldId='w', stepIndex=max(0, sequence-2),
                                    simulationTime=max(0, sequence-2), units=[state], events=list(events)))

        action = dict(sequence=1, kind='action', type='MoveAction', unitId='a', actorPlayerId='p1',
                      target=target, result=dict(actionId='click-1', accepted=True, events=[]))
        rows = [observation(0, 'before-action', unit), action,
                observation(2, 'after-action', dict(unit, tasks=[task])),
                observation(3, 'step', dict(unit, tasks=[task])),
                observation(4, 'step', dict(unit, moveTarget=target, pathPoints=[target], tasks=[task]),
                            (dict(kind='movement-started', unitId='a'),))]
        intent = dict(intentId='move', kind='move', unitId='a', position=target)
        rule = dict(intentId='move', actionType='MoveAction', unitId='a', accepted=True, targetFromIntent=True,
                    assertions=[dict(path='units.a.moveTarget', operator='equalsActionTarget')])
        validate_history_action(rows, action, intent)
        self.assertEqual(4, compare_intent(rows, intent, rule, -1)['movePlanSampleSequence'])

        mutations = (
            lambda history: history[2]['sample']['units'][0]['tasks'].clear(),
            lambda history: history[2]['sample']['units'][0].update(position=dict(x=121, y=150)),
            lambda history: history[3].update(kind='intent-end'),
            lambda history: history[4]['sample']['events'][0].update(unitId='other'),
            lambda history: history[4]['sample']['units'][0].update(moveTarget=dict(x=171, y=150)),
            lambda history: history[4]['sample'].update(worldId='other'),
        )
        for mutate in mutations:
            changed = copy.deepcopy(rows)
            mutate(changed)
            with self.assertRaises(PlatformError):
                validate_history_action(changed, changed[1], intent)
        failed = rows[:4] + [observation(4, 'step', unit, (
            dict(kind='movement-cancelled', unitId='a'), dict(kind='path-unreachable', unitId='a')))]
        validate_history_action(failed, action, dict(intent, pathUnreachable=True))
        with self.assertRaises(PlatformError):
            validate_history_action(failed, action, intent)
        missing_target = rows[:4] + [observation(4, 'step', unit, (
            dict(kind='movement-started', unitId='a'), dict(kind='movement-arrived', unitId='a')))]
        with self.assertRaises(PlatformError):
            validate_history_action(missing_target, action, intent)

        stop = dict(x=160, y=150)
        planned = observation(4, 'step', dict(unit, moveTarget=stop, pathPoints=[stop], tasks=[task]),
                              (dict(kind='movement-started', unitId='a'),))
        arrival = dict(originalTarget=target, stoppedAt=stop, distance=4, stepIndex=3, group=False)
        finished = observation(5, 'step', dict(unit, position=stop, moveArrival=arrival, speed=0,
                                               angularVelocity=0, heading=90, movementState='idle'),
                               tuple(dict(kind=kind, unitId='a') for kind in ('movement-arrived', 'movement-nearest-reached')))
        tail = observation(6, 'step', dict(finished['sample']['units'][0], moveArrival=None))
        nearest_rows = rows[:4] + [planned, finished, tail]
        nearest_intent = dict(intent, pathNearest=dict(stoppedAt=stop, distance=4))
        validate_history_action(nearest_rows, action, nearest_intent)
        for mutate in (
            lambda history: history[5]['sample']['events'].pop(),
            lambda history: history[5]['sample']['units'][0]['moveArrival'].update(originalTarget=stop),
            lambda history: history[5]['sample']['units'][0].update(speed=.1),
            lambda history: history[5]['sample'].update(worldId='other'),
            lambda history: history[6]['sample']['units'][0].update(position=dict(x=161, y=150)),
            lambda history: history[6]['sample']['units'][0].update(heading=91),
            lambda history: history.pop(),
        ):
            changed = copy.deepcopy(nearest_rows)
            mutate(changed)
            with self.assertRaises(PlatformError):
                validate_history_action(changed, changed[1], nearest_intent)

    def test_production_history_requires_the_declared_fifo_and_completed_upgrade(self):
        from platform_scenario import validate_production_history
        def event(identity,typ,kind):
            return dict(kind='observation',phase='step',sample=dict(units=[dict(unitId=identity,typeId=typ,ownerPlayerId='p1')],
                events=[dict(kind=kind,unitId=identity)]))
        rows=[event('dock','spdockt2','upgrade-completed'),event('one','spcorvette','unit-produced'),event('two','spfrigate','unit-produced')]
        policy=dict(productionOrder=['spcorvette','spfrigate'],completedUpgradeTypes=['spdockt2'])
        validate_production_history(rows,policy)
        for changed in [rows[:1]+rows[1:][::-1],rows[1:],rows+rows[2:],rows[:-1]]:
            with self.subTest(rows=changed),self.assertRaises(PlatformError):validate_production_history(changed,policy)

    def test_native_history_uses_recorded_input_boundaries_and_continuous_steps(self):
        from platform_scenario import compare_history
        def sample(step):return dict(worldId='w',stepIndex=step,simulationTime=step+1,balance=100,
            units=[dict(unitId='a',ownerPlayerId='p1',typeId='builder',alive=True,position=dict(x=1,y=2))])
        rows=[dict(sequence=0,kind='observation',phase='initial',sample=sample(-1)),
              dict(sequence=1,kind='observation',phase='step',sample=sample(0)),
              dict(sequence=2,kind='observation',phase='before-action',sample=sample(0)),
              dict(sequence=3,kind='action',type='SelectAction',unitId='a',actorPlayerId='p1',
                   result=dict(actionId='select',accepted=True)),
              dict(sequence=4,kind='observation',phase='after-action',sample=sample(0)),
              dict(sequence=5,kind='observation',phase='step',sample=sample(1)),
              dict(sequence=6,kind='observation',phase='step',sample=sample(2)),
              dict(sequence=7,kind='observation',phase='before-close',sample=sample(2))]
        plan=dict(scenarioId='s',intents=[dict(intentId='select',kind='select',position=dict(x=1,y=2),waitSteps=1)])
        policy=dict(initialBalance=100)
        anchors=[dict(intentId='select',afterSequence=1,endSequence=6)]
        self.assertEqual(0,compare_history(rows,plan,policy,anchors)['exitCode'])
        for changed in ([dict(anchors[0],endSequence=4)], [dict(anchors[0],afterSequence=3)],
                        [dict(anchors[0],intentId='wrong')]):
            with self.subTest(anchors=changed),self.assertRaises(PlatformError):compare_history(rows,plan,policy,changed)

    def test_history_charges_the_formal_build_when_its_new_site_is_created(self):
        actor=dict(unitId='a',ownerPlayerId='p1',typeId='builder',health=100,maxHealth=100,alive=True)
        site=dict(unitId='site',ownerPlayerId='p1',typeId='dock',position=dict(x=5,y=6),health=10,maxHealth=100,alive=True)
        def sample(step,balance,created=False,event=False):
            return dict(worldId='w',stepIndex=step,simulationTime=max(step+1,0),balance=balance,
                units=copy.deepcopy([actor,site] if created else [actor]),events=[dict(kind='construction-created',unitId='site')] if event else [],
                weapons=[],projectiles=[],projectileEvents=[])
        before=sample(-1,100);first=sample(0,100);created=sample(1,90,True,True);tail=sample(2,90,True)
        rows=[dict(sequence=0,kind='observation',phase='initial',sample=before),
              dict(sequence=1,kind='intent-start',intentId='build'),
              dict(sequence=2,kind='observation',phase='before-action',sample=before),
              dict(sequence=3,kind='action',type='BuildAction',unitId='a',actorPlayerId='p1',buildingTypeId='dock',target=dict(x=5,y=6),append=False,result=dict(actionId='click-1',accepted=True)),
              dict(sequence=4,kind='observation',phase='after-action',sample=before),
              dict(sequence=5,kind='observation',phase='step',sample=first),
              dict(sequence=6,kind='observation',phase='step',sample=created),
              dict(sequence=7,kind='observation',phase='step',sample=tail),
              dict(sequence=8,kind='intent-end',intentId='build'),
              dict(sequence=9,kind='observation',phase='before-close',sample=tail),dict(sequence=10,kind='closed')]
        plan=dict(scenarioId='s',intents=[dict(intentId='build',kind='build',typeId='dock',position=dict(x=5,y=6),waitSteps=3)])
        contract=dict(scenarioId='s',rules=[dict(intentId='build')],history=dict(initialBalance=100,spend=[dict(intentId='build',amount=10,at='construction-created')]))
        anchors=[dict(intentId='build',afterSequence=1,endSequence=7)]
        self.assertEqual(0,compare_run(rows,plan,contract,anchors)['exitCode'])
        for fault in ['early-debit','missing-debit','missing-event','free-without-event','repeated-event',
                      'wrong-owner','wrong-type','wrong-position','preexisting-site','two-sites']:
            changed=copy.deepcopy(rows)
            if fault=='early-debit':changed[5]['sample']['balance']=90
            elif fault=='missing-debit':changed[6]['sample']['balance']=100
            elif fault in ('missing-event','free-without-event'):
                changed[6]['sample']['events']=[]
                if fault=='free-without-event':
                    for row in changed:
                        if 'sample' in row:row['sample']['balance']=100
            elif fault=='repeated-event':changed[7]['sample']['events']=[dict(kind='construction-created',unitId='site')]
            elif fault in ('wrong-owner','wrong-type','wrong-position'):
                unit=changed[6]['sample']['units'][1]
                unit.update({'ownerPlayerId':'p2'} if fault=='wrong-owner' else {'typeId':'other'} if fault=='wrong-type' else {'position':dict(x=6,y=6)})
            elif fault=='preexisting-site':
                for index in (0,2,4,5):changed[index]['sample']['units']=copy.deepcopy([actor,site])
            elif fault=='two-sites':
                changed[6]['sample']['units'].append(dict(site,unitId='second-site'))
                changed[6]['sample']['events'].append(dict(kind='construction-created',unitId='second-site'))
            with self.subTest(fault=fault),self.assertRaises(PlatformError):compare_run(changed,plan,contract,anchors)
        for field in ('typeId','position'):
            changed=copy.deepcopy(plan);del changed['intents'][0][field]
            with self.subTest(missing=field),self.assertRaises(PlatformError):compare_run(rows,changed,contract,anchors)
        for spend in (None,{},'charges',[None],[[]],[dict(intentId=[],amount=10,at='construction-created')],
                      [dict(intentId='build',amount=10,at='construction-created',unknown=True)]):
            changed=copy.deepcopy(contract);changed['history']['spend']=spend
            with self.subTest(spend=spend):
                with self.assertRaises(PlatformError) as error:compare_run(rows,plan,changed,anchors)
                self.assertEqual(('input-contract',1),(error.exception.category,error.exception.exit_code))

    def test_windows_geometry_uses_the_frozen_loaded_map_dimensions_not_an_old_filename(self):
        from platform_scenario import windows_geometry
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);maps=root/'inputSnapshot/maps';maps.mkdir(parents=True)
            import os
            filename = 'naval-shore.TMX' if os.name == 'nt' else 'naval-shore.tmx'
            (maps/filename).write_text('<map width="40" height="30" tilewidth="20" tileheight="20"/>')
            records=[dict(kind='load-graphics-ready',generation=1,worldWidth=800,worldHeight=600),
                     dict(kind='load-ready',generation=1,mapWidth=40,mapHeight=30)]
            self.assertEqual(dict(worldWidth=800,worldHeight=600),windows_geometry(root,records))
            for changed in ([dict(records[0],worldWidth=900),records[1]],
                            [records[0],dict(records[1],generation=2)],
                            [records[0],dict(records[1],mapWidth=41)]):
                with self.assertRaises(PlatformError):windows_geometry(root,changed)

    def test_legacy_windows_geometry_uses_verified_map_bytes_with_native_path_matching(self):
        import os
        from platform_scenario import windows_geometry
        filename = 'P001-Controlled.TMX' if os.name == 'nt' else 'p001-controlled.tmx'
        maps = {filename: b'<map width="40" height="30" tilewidth="20" tileheight="20"/>'}
        self.assertEqual(dict(worldWidth=800, worldHeight=600), windows_geometry(None, [], maps))

    def test_attack_history_distinguishes_the_fixed_ground_position_from_the_flight_click_point(self):
        from platform_scenario import validate_history_action
        sample=dict(worldId='w',stepIndex=0,simulationTime=1,units=[
            dict(unitId='a',ownerPlayerId='p1',alive=True),
            dict(unitId='air',ownerPlayerId='p2',alive=True,position=dict(x=750,y=650),height=20)])
        action=dict(sequence=1,kind='action',type='AttackAction',unitId='a',actorPlayerId='p1',
                    targetUnitId='air',result=dict(accepted=True))
        rows=[dict(sequence=0,kind='observation',phase='before-action',sample=copy.deepcopy(sample)),action,
              dict(sequence=2,kind='observation',phase='after-action',sample=copy.deepcopy(sample))]
        intent=dict(kind='attack',targetUnitId='air',position=dict(x=750,y=630),targetGroundPosition=dict(x=750,y=650))
        validate_history_action(rows,action,intent)
        for fault in ('wrong-ground','wrong-id','dead','friendly'):
            changed=copy.deepcopy(rows)
            if fault=='wrong-ground':changed[0]['sample']['units'][1]['position']['y']=651
            elif fault=='wrong-id':changed[1]['targetUnitId']='other'
            elif fault=='dead':changed[0]['sample']['units'][1]['alive']=False
            else:changed[0]['sample']['units'][1]['ownerPlayerId']='p1'
            with self.subTest(fault=fault),self.assertRaises(PlatformError):
                validate_history_action(changed,changed[1],intent)

    def test_history_binds_formal_action_identity_parameters_and_production_fifo(self):
        from platform_scenario import session_anchors
        sample=dict(worldId='w',stepIndex=-1,simulationTime=0,balance=100,weapons=[],
            units=[dict(unitId='a',ownerPlayerId='p1',typeId='owned',alive=True,position=dict(x=0,y=0)),
                   dict(unitId='f',ownerPlayerId='p1',typeId='owned_factory',alive=True,position=dict(x=2,y=2)),
                   dict(unitId='b',ownerPlayerId='p2',typeId='enemy',alive=True,position=dict(x=3,y=4))],
            factoryQueues=[dict(factoryId='f',items=[dict(typeId='old_product',progress=.25)])])
        cases=[('build','BuildAction',dict(typeId='new_factory',position=dict(x=1,y=2)),
                dict(buildingTypeId='new_factory',target=dict(x=1,y=2))),
               ('upgrade','UpgradeAction',dict(upgradeId='upgrade_t2'),dict(upgradeId='upgrade_t2')),
               ('move','MoveAction',dict(position=dict(x=1,y=2)),dict(target=dict(x=1,y=2))),
               ('attack','AttackAction',dict(targetUnitId='b',position=dict(x=3,y=4)),dict(targetUnitId='b')),
               ('produce','ProduceAction',dict(typeId='new_product'),{})]
        for kind,action_type,parameters,fields in cases:
            before=copy.deepcopy(sample);after=copy.deepcopy(sample)
            if kind=='move':after['units'][0]['moveTarget']=copy.deepcopy(fields['target'])
            if kind=='produce':after['factoryQueues'][0]['items'].append(dict(typeId='new_product',progress=0))
            action=dict(kind='action',sequence=3,type=action_type,unitId='f' if kind=='produce' else 'a',
                        actorPlayerId='p1',result=dict(actionId='one',accepted=True),**fields)
            rows=[dict(sequence=0,kind='observation',phase='initial',sample=before),
                  dict(sequence=1,kind='intent-start',intentId='one'),
                  dict(sequence=2,kind='observation',phase='before-action',sample=before),action,
                  dict(sequence=4,kind='observation',phase='after-action',sample=after),
                  dict(sequence=5,kind='intent-end',intentId='one'),
                  dict(sequence=6,kind='observation',phase='before-close',sample=after),dict(sequence=7,kind='closed')]
            plan=dict(scenarioId='s',intents=[dict(intentId='one',kind=kind,**parameters)])
            contract=dict(scenarioId='s',rules=[dict(intentId='one')],history=dict(initialBalance=100))
            anchors=session_anchors(rows)
            self.assertEqual(0,compare_run(rows,plan,contract,anchors)['exitCode'])
            faults=['actor','absent-unit','foreign-unit','boundary']
            if kind=='build':faults+=['building-type','position']
            elif kind=='upgrade':faults+=['upgrade']
            elif kind=='move':faults+=['position']
            elif kind=='attack':faults+=['target','target-position']
            else:faults+=['factory-binding','fifo-prefix','extra-product','product-type']
            for fault in faults:
                changed=copy.deepcopy(rows)
                if fault=='actor':changed[3]['actorPlayerId']='p2'
                elif fault=='absent-unit':changed[3]['unitId']='missing'
                elif fault=='foreign-unit':changed[3]['unitId']='b'
                elif fault=='boundary':changed[2]['phase']='unrelated'
                elif fault=='building-type':changed[3]['buildingTypeId']='wrong_factory'
                elif fault=='position':changed[3]['target']=dict(x=9,y=9)
                elif fault=='upgrade':changed[3]['upgradeId']='wrong_upgrade'
                elif fault=='target':changed[3]['targetUnitId']='f'
                elif fault=='target-position':changed[2]['sample']['units'][2]['position']=dict(x=9,y=9)
                elif fault=='factory-binding':changed[4]['sample']['factoryQueues'][0]['factoryId']='another_factory'
                elif fault=='fifo-prefix':changed[4]['sample']['factoryQueues'][0]['items'][0]['progress']=.5
                elif fault=='extra-product':changed[4]['sample']['factoryQueues'][0]['items'].append(dict(typeId='new_product',progress=0))
                else:changed[4]['sample']['factoryQueues'][0]['items'][-1]['typeId']='wrong_product'
                with self.subTest(kind=kind,fault=fault),self.assertRaises(PlatformError):
                    compare_run(changed,plan,contract,anchors)

    def test_declared_mech_pose_rejects_incomplete_or_private_leg_fields(self):
        from platform_scenario import validate_history_poses
        pose=dict(forwardHeading=90,angularVelocity=0,reversing=False,legs=[
            dict(index=i,anchor=dict(x=0,y=0),foot=dict(x=2,y=3),height=0,heading=90,phase='PLANTED')
            for i in range(2)])
        unit=dict(typeId='owned_mech',mechPose=pose);policy=dict(mechLegs=dict(owned_mech=2))
        validate_history_poses([unit],policy)
        for fault in ('missing-pose','null-pose','missing-leg','duplicate-index','wrong-phase','missing-foot',
                      'string-height','missing-body-spin','string-reverse','private-target'):
            changed=copy.deepcopy(unit);p=changed['mechPose']
            if fault=='missing-pose':del changed['mechPose']
            elif fault=='null-pose':changed['mechPose']=None
            elif fault=='missing-leg':p['legs'].pop()
            elif fault=='duplicate-index':p['legs'][1]['index']=0
            elif fault=='wrong-phase':p['legs'][0]['phase']='HOVERING'
            elif fault=='missing-foot':del p['legs'][0]['foot']
            elif fault=='string-height':p['legs'][0]['height']='0'
            elif fault=='missing-body-spin':del p['angularVelocity']
            elif fault=='string-reverse':p['reversing']='false'
            else:p['predictedFootTarget']=dict(x=1,y=2)
            with self.subTest(fault=fault),self.assertRaises(PlatformError):
                validate_history_poses([changed],policy)

    def test_history_checks_every_balance_and_the_declared_first_step_charge(self):
        def sample(step, balance):
            return dict(worldId='w', stepIndex=step, simulationTime=max(step+1,0), balance=balance,
                units=[dict(unitId='a',ownerPlayerId='p1',typeId='builder',health=100,maxHealth=100,alive=True)],
                weapons=[],projectiles=[],projectileEvents=[])
        before=sample(-1,100);after=sample(0,90)
        rows=[dict(sequence=0,kind='observation',phase='initial',sample=before),
              dict(sequence=1,kind='intent-start',intentId='build'),
              dict(sequence=2,kind='observation',phase='before-action',sample=before),
              dict(sequence=3,kind='action',type='BuildAction',unitId='a',actorPlayerId='p1',result=dict(actionId='click-1',accepted=True)),
              dict(sequence=4,kind='observation',phase='after-action',sample=before),
              dict(sequence=5,kind='observation',phase='step',sample=after),
              dict(sequence=6,kind='intent-end',intentId='build'),
              dict(sequence=7,kind='observation',phase='before-close',sample=after),dict(sequence=8,kind='closed')]
        plan=dict(scenarioId='s',intents=[dict(intentId='build',kind='build',waitSteps=1)])
        contract=dict(scenarioId='s',rules=[dict(intentId='build')],history=dict(initialBalance=100,
            spend=[dict(intentId='build',amount=10,at='first-step')]))
        anchors=[dict(intentId='build',afterSequence=1,endSequence=5)]
        self.assertEqual(0,compare_run(rows,plan,contract,anchors)['exitCode'])
        for index in (4,5,7):
            changed=copy.deepcopy(rows);changed[index]['sample']['balance']-=1
            with self.subTest(index=index),self.assertRaises(PlatformError):
                compare_run(changed,plan,contract,anchors)
        changed=copy.deepcopy(rows);changed[3]['type']='UpgradeAction'
        with self.assertRaises(PlatformError):
            compare_run(changed,plan,contract,anchors)
        dead=copy.deepcopy(rows)
        for index in (5,7):
            dead[index]['sample']['units'][0].update(alive=False,health=0)
        self.assertEqual(0,compare_run(dead,plan,contract,anchors)['exitCode'])
        dead[5]['sample']['weapons']=[dict(unitId='a',weaponName='main')]
        with self.assertRaises(PlatformError):
            compare_run(dead,plan,contract,anchors)
        wrong_step=copy.deepcopy(rows);wrong_step[5]['sample']['stepIndex']=42
        with self.assertRaises(PlatformError):
            compare_run(wrong_step,plan,contract,anchors)
        unclosed=copy.deepcopy(rows);unclosed[6]['kind']='note'
        with self.assertRaises(PlatformError):
            compare_run(unclosed,plan,contract,anchors)
        free=copy.deepcopy(rows);free_contract=copy.deepcopy(contract);free_contract['history']['spend']=[]
        for row in free:
            if 'sample' in row:row['sample']['balance']=100
        self.assertEqual(0,compare_run(free,plan,free_contract,anchors)['exitCode'])
        free[3]['kind']='note'
        with self.assertRaises(PlatformError):
            compare_run(free,plan,free_contract,anchors)


if __name__ == '__main__':
    unittest.main()
