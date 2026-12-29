"""Independent tool examples; actual Session/PC runs are verified separately."""
from platform_windows import validate_windows_plan
import unittest
import copy
from platform_scenario import compare_intent, compare_run, PlatformError, validate_history_action, validate_launch_appearance
import json
from pathlib import Path
import tempfile


class PlatformIntentTest(unittest.TestCase):
    def test_attack_requires_a_unique_real_enemy_with_the_fixed_identity(self):
        public = Path(__file__).resolve().parents[1]/'public/platform'
        intent = next(i for i in json.loads((public/'scenarios/production.json').read_text())['intents'] if i['kind']=='attack')
        rule = next(i for i in json.loads((public/'contracts/production.json').read_text())['rules'] if i['actionType']=='AttackAction')
        sample = dict(worldId='w', stepIndex=0, simulationTime=0,
                      units=[dict(unitId='a', ownerPlayerId='p1', typeId='c_tank', attackTargetId='b'),
                             dict(unitId='b', ownerPlayerId='p2', typeId='c_tank', health=210)])
        rows = [dict(sequence=2, kind='observation', phase='before-action', sample=copy.deepcopy(sample)),
                dict(sequence=3, kind='action', type='AttackAction', unitId='a', actorPlayerId='p1',targetUnitId='b',
                     result=dict(actionId='click', accepted=True)),
                dict(sequence=4, kind='observation', phase='after-action', sample=copy.deepcopy(sample))]
        self.assertEqual(0, compare_intent(rows, intent, rule, 1)['exitCode'])
        for index in (0, 2):
            for fault in ('missing','duplicate','owner','type','dead'):
                changed=copy.deepcopy(rows);units=changed[index]['sample']['units']
                if fault=='missing': units.pop()
                elif fault=='duplicate': units.append(copy.deepcopy(units[-1]))
                elif fault=='owner': units[-1]['ownerPlayerId']='p1'
                elif fault=='type': units[-1]['typeId']='builder'
                else: units[-1]['health']=0
                with self.subTest(index=index,fault=fault), self.assertRaises(PlatformError):
                    compare_intent(changed, intent, rule, 1)

    def test_fixed_self_selection_contracts_bind_observed_owner_before_and_after(self):
        public = Path(__file__).resolve().parents[1]/'public/platform'
        for scene in ('production', 'construction', 'upgrade'):
            plan = json.loads((public/'scenarios'/(scene+'.json')).read_text(encoding='utf8'))
            contract = json.loads((public/'contracts'/(scene+'.json')).read_text(encoding='utf8'))
            for intent, rule in zip(plan['intents'], contract['rules']):
                if intent['kind'] != 'select':
                    continue
                sample = dict(worldId='w', stepIndex=0, simulationTime=0,
                              units=[dict(unitId=rule['unitId'], typeId=rule['assertions'][0]['value'], ownerPlayerId='p1')])
                rows = [dict(sequence=2, kind='observation', phase='before-action', sample=copy.deepcopy(sample)),
                        dict(sequence=3, kind='action', type='SelectAction', unitId=rule['unitId'], actorPlayerId='p1',
                             result=dict(actionId='click', accepted=True)),
                        dict(sequence=4, kind='observation', phase='after-action', sample=copy.deepcopy(sample))]
                self.assertEqual(0, compare_intent(rows, intent, rule, 1)['exitCode'])
                for index in (0, 2):
                    changed = copy.deepcopy(rows)
                    changed[index]['sample']['units'][0]['ownerPlayerId'] = 'p2'
                    with self.subTest(scene=scene, unit=rule['unitId'], observation=index), self.assertRaises(PlatformError):
                        compare_intent(changed, intent, rule, 1)

    def test_an_explicit_foreign_selection_contract_keeps_legal_enemy_selection(self):
        intent=dict(intentId='enemy',kind='select',unitId='b',actor='p1')
        rule=dict(intentId='enemy',actionType='SelectAction',unitId='b',accepted=True,
                  unitIdentity=dict(ownerPlayerId='p2',typeId='c_tank'),
                  assertions=[dict(path='units.b.typeId',operator='equals',value='c_tank')])
        sample=dict(worldId='w',stepIndex=0,simulationTime=0,units=[dict(unitId='b',ownerPlayerId='p2',typeId='c_tank')])
        rows=[dict(sequence=2,kind='observation',phase='before-action',sample=sample),
              dict(sequence=3,kind='action',type='SelectAction',unitId='b',actorPlayerId='p1',result=dict(actionId='click',accepted=True)),
              dict(sequence=4,kind='observation',phase='after-action',sample=sample)]
        self.assertEqual(0,compare_intent(rows,intent,rule,1)['exitCode'])

    def test_archive_with_empty_file_manifest_cannot_claim_complete_evidence(self):
        from platform_scenario import compare_archive
        with tempfile.TemporaryDirectory(prefix='platform-empty-archive-') as folder:
            root = Path(folder)
            (root/'archive.json').write_text(json.dumps(dict(complete=True, backend='session', files=[])))
            with self.assertRaises(PlatformError) as caught:
                compare_archive(root)
            self.assertEqual('archive-identity', caught.exception.category)

    def test_platform_archive_rejects_viewport_changes_after_input_delivery(self):
        intent = dict(intentId='choose', kind='select', unitId='f')
        rule = dict(intentId='choose', actionType='SelectAction', unitId='f', accepted=True,
                    assertions=[dict(path='units.f.typeId', operator='equals', value='landFactory')])
        sample = dict(worldId='w', stepIndex=0, simulationTime=0, units=[dict(unitId='f', ownerPlayerId='p1', typeId='landFactory')])
        records = [dict(sequence=0, kind='resize', width=1200, height=800, screenWidth=1200, screenHeight=800),
                   dict(sequence=1, kind='observation', phase='initial', sample=sample),
                   dict(sequence=2, kind='observation', phase='before-action', sample=sample),
                   dict(sequence=3, kind='action', type='SelectAction', unitId='f', actorPlayerId='p1',
                        result=dict(actionId='click', accepted=True)),
                   dict(sequence=4, kind='observation', phase='after-action', sample=sample),
                   dict(sequence=5, kind='resize', width=960, height=640, screenWidth=960, screenHeight=640),
                   dict(sequence=6, kind='observation', phase='before-close', sample=sample),
                   dict(sequence=7, kind='closed'),dict(sequence=8,kind='match-exit'),
                   dict(sequence=9,kind='presentation-released'),dict(sequence=10,kind='application-disposed'),
                   dict(sequence=11,kind='process-completed',status='normal')]
        with self.assertRaises(PlatformError) as caught:
            compare_run(records, dict(scenarioId='s', intents=[intent]), dict(scenarioId='s', rules=[rule]),
                        [dict(intentId='choose', afterSequence=1, endSequence=4)],
                        dict(worldWidth=600, worldHeight=400))
        self.assertEqual('input-geometry', caught.exception.category)

    def test_platform_click_uses_one_pixel_from_real_geometry_but_state_matches_the_exact_action(self):
        intent = dict(intentId='move', kind='move', unitId='a', position=dict(x=450, y=200))
        rule = dict(intentId='move', actionType='MoveAction', unitId='a', accepted=True, targetFromIntent=True,
                    assertions=[dict(path='units.a.moveTarget', operator='equalsActionTarget')])
        geometry = dict(worldWidth=600, worldHeight=400,
                        viewport=dict(width=1200, height=800, screenWidth=1200, screenHeight=800))
        def rows(x, observed=None):
            target = dict(x=x, y=200)
            base = dict(worldId='w', stepIndex=0, simulationTime=0, units=[dict(unitId='a', ownerPlayerId='p1', moveTarget=None)])
            after = copy.deepcopy(base)
            after['units'][0]['moveTarget'] = target if observed is None else observed
            return [dict(sequence=2, kind='observation', phase='before-action', sample=base),
                    dict(sequence=3, kind='action', type='MoveAction', unitId='a', actorPlayerId='p1', target=target,
                         result=dict(actionId='click-1', accepted=True)),
                    dict(sequence=4, kind='observation', phase='after-action', sample=after)]
        self.assertEqual(0, compare_intent(rows(449.9), intent, rule, 1, geometry)['exitCode'])
        for evidence, context in ((rows(449), geometry), (rows(449.9, dict(x=450, y=200)), geometry),
                                  (rows(449.9), None)):
            with self.assertRaises(PlatformError) as caught:
                compare_intent(evidence, intent, rule, 1, context)
            self.assertEqual(2, caught.exception.exit_code)

    def test_stop_requires_the_fixed_stable_tail_after_the_actual_command(self):
        intent = dict(intentId='stop', kind='stop', unitId='a')
        rule = dict(intentId='stop', actionType='StopAction', unitId='a', accepted=True,
                    assertions=[dict(path='units.a.moveTarget', operator='equals', value=None)],
                    tail=dict(samples=2, assertions=[dict(path='units.a.speed', operator='equals', value=0),
                                                    dict(path='units.a.position', operator='stable')]))
        def observation(sequence, phase, speed, x):
            return dict(sequence=sequence, kind='observation', phase=phase,
                        sample=dict(worldId='w', stepIndex=sequence, simulationTime=sequence,
                                    units=[dict(unitId='a', ownerPlayerId='p1', moveTarget=None, speed=speed, position=dict(x=x, y=0))]))
        rows = [observation(2, 'before-action', 1, 0),
                dict(sequence=3, kind='action', type='StopAction', unitId='a', actorPlayerId='p1',
                     result=dict(actionId='click-1', accepted=True)), observation(4, 'after-action', 1, 0),
                observation(5, 'step', 0, 1), observation(6, 'step', 0, 2)]
        rows[2]['sample'].update(stepIndex=2, simulationTime=2)
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows, intent, rule, 1)
        self.assertEqual('tail-assertion', caught.exception.category)
        rows[4]['sample']['units'][0]['position']['x'] = 1
        self.assertEqual(0, compare_intent(rows, intent, rule, 1)['exitCode'])
        del rows[-1]
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows, intent, rule, 1)
        self.assertEqual('missing-tail', caught.exception.category)

    def test_a_wrong_upgrade_branch_is_not_accepted_by_a_matching_money_delta(self):
        intent = dict(intentId='upgrade', kind='upgrade', unitId='t')
        rule = dict(intentId='upgrade', actionType='UpgradeAction', unitId='t', accepted=True,
                    actionFields=dict(upgradeId='upgrade_gun'),
                    assertions=[dict(path='balance', operator='deltaEquals', value=-1000)])
        rows = [dict(sequence=2, kind='observation', phase='before-action',
                     sample=dict(worldId='w', stepIndex=0, simulationTime=0, balance=1750)),
                dict(sequence=3, kind='action', type='UpgradeAction', unitId='t', actorPlayerId='p1',
                     upgradeId='upgrade_artillery', result=dict(actionId='click-1', accepted=True)),
                dict(sequence=4, kind='observation', phase='after-action',
                     sample=dict(worldId='w', stepIndex=0, simulationTime=0, balance=750))]
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows, intent, rule, 1)
        self.assertEqual('action-fields', caught.exception.category)

    def test_build_acceptance_requires_one_fresh_real_creation_of_the_fixed_type_and_site(self):
        intent = dict(intentId='build', kind='build', unitId='worker')
        rule = dict(intentId='build', actionType='BuildAction', unitId='worker', accepted=True,
                    assertions=[dict(path='units.worker.typeId', operator='equals', value='builder')],
                    created=dict(event='construction-created', typeId='extractorT1',
                                 position=dict(x=190, y=290), constructionProgress=0))
        sample = dict(worldId='w', stepIndex=0, simulationTime=0,
                      units=[dict(unitId='worker', ownerPlayerId='p1', typeId='builder')], events=[])
        rows = [dict(sequence=2, kind='observation', phase='before-action', sample=copy.deepcopy(sample)),
                dict(sequence=3, kind='action', type='BuildAction', unitId='worker', actorPlayerId='p1',
                     result=dict(actionId='click-1', accepted=True)),
                dict(sequence=4, kind='observation', phase='after-action', sample=copy.deepcopy(sample))]
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows, intent, rule, 1)
        self.assertEqual('missing-creation', caught.exception.category)
        created = copy.deepcopy(sample)
        created.update(stepIndex=1, simulationTime=1)
        created['units'].append(dict(unitId='unchanged-runtime-id', ownerPlayerId='p1', typeId='extractorT1',
                                     position=dict(x=190, y=290), constructionProgress=0))
        created['events'] = [dict(kind='construction-created', unitId='unchanged-runtime-id')]
        rows.append(dict(sequence=5, kind='observation', phase='step', sample=created))
        self.assertEqual('unchanged-runtime-id', compare_intent(rows, intent, rule, 1)['createdUnitId'])
        created['units'][-1]['typeId'] = 'fabricatorT1'
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows, intent, rule, 1)
        self.assertEqual(2, caught.exception.exit_code)

    def test_empty_or_unknown_assertion_contracts_are_rejected_before_judgment(self):
        intent = dict(intentId='choose', kind='select', unitId='f')
        valid = dict(intentId='choose', actionType='SelectAction', unitId='f', accepted=True,
                     assertions=[dict(path='units.f.typeId', operator='equals', value='landFactory')])
        rows = [dict(sequence=2, kind='observation', phase='before-action',
                     sample=dict(worldId='w', stepIndex=0, simulationTime=0, units=[dict(unitId='f', ownerPlayerId='p1', typeId='landFactory')])),
                dict(sequence=3, kind='action', type='SelectAction', unitId='f', actorPlayerId='p1',
                     result=dict(actionId='click-1', accepted=True)),
                dict(sequence=4, kind='observation', phase='after-action',
                     sample=dict(worldId='w', stepIndex=0, simulationTime=0, units=[dict(unitId='f', ownerPlayerId='p1', typeId='landFactory')]))]
        for assertions in ([], [dict(path='units.f.typeId', operator='guess', value='landFactory')],
                           [dict(path='units.f.typeId', value='landFactory')]):
            with self.subTest(assertions=assertions):
                rule = dict(valid, assertions=assertions)
                with self.assertRaises(PlatformError) as caught:
                    compare_intent(rows, intent, rule, 1)
                self.assertEqual('input-contract', caught.exception.category)

    def test_fixed_production_plan_requires_a_complete_ordered_set_of_real_calls(self):
        public = Path(__file__).resolve().parents[1] / 'public/platform'
        plan = json.loads((public / 'scenarios/production.json').read_text(encoding='utf8'))
        contract = json.loads((public / 'contracts/production.json').read_text(encoding='utf8'))
        with self.assertRaises(PlatformError) as caught:
            compare_run([], plan, contract, [])
        self.assertEqual('incomplete-run', caught.exception.category)

    def test_immediate_payment_is_judged_from_the_same_call_not_absolute_starting_money(self):
        intent = dict(intentId='produce', kind='produce', unitId='f')
        rule = dict(intentId='produce', actionType='ProduceAction', unitId='f', accepted=True,
                    assertions=[dict(path='balance', operator='deltaEquals', value=-350)])
        def rows(balance):
            return [dict(sequence=2, kind='observation', phase='before-action',
                         sample=dict(worldId='w', stepIndex=99, simulationTime=99, balance=2017, units=[dict(unitId='f', ownerPlayerId='p1')])),
                    dict(sequence=3, kind='action', type='ProduceAction', unitId='f', actorPlayerId='p1',
                         result=dict(actionId='click-2', accepted=True)),
                    dict(sequence=4, kind='observation', phase='after-action',
                         sample=dict(worldId='w', stepIndex=99, simulationTime=99, balance=balance, units=[dict(unitId='f', ownerPlayerId='p1')]))]
        self.assertEqual(0, compare_intent(rows(1667), intent, rule, 1)['exitCode'])
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows(1668), intent, rule, 1)
        self.assertEqual(2, caught.exception.exit_code)

    def test_an_unrelated_call_cannot_supply_the_after_action_sample(self):
        intent = dict(intentId='choose', kind='select', unitId='f')
        rule = dict(intentId='choose', actionType='SelectAction', unitId='f', accepted=True,
                    assertions=[dict(path='units.f.typeId', operator='equals', value='landFactory')])
        def observation(sequence, phase):
            return dict(sequence=sequence, kind='observation', phase=phase,
                        sample=dict(worldId='world-one', simulationTime=0, stepIndex=0,
                                    units=[dict(unitId='f', ownerPlayerId='p1', typeId='landFactory')]))
        rows = [observation(2, 'before-action'),
                dict(sequence=3, kind='action', type='SelectAction', unitId='f', actorPlayerId='p1',
                     result=dict(actionId='click-1', accepted=True)),
                observation(4, 'before-action'),
                dict(sequence=5, kind='action', type='StopAction', unitId='a', actorPlayerId='p1',
                     result=dict(actionId='click-2', accepted=True)), observation(6, 'after-action')]
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows, intent, rule, after_sequence=1)
        self.assertEqual('call-boundary', caught.exception.category)

    def test_a_new_world_cannot_supply_the_postcondition_of_an_accepted_action(self):
        intent = dict(intentId='choose', kind='select', unitId='f')
        rule = dict(intentId='choose', actionType='SelectAction', unitId='f', accepted=True,
                    assertions=[dict(path='units.f.typeId', operator='equals', value='landFactory')])
        def observation(sequence, phase, world):
            return dict(sequence=sequence, kind='observation', phase=phase,
                        sample=dict(worldId=world, simulationTime=0, stepIndex=0,
                                    units=[dict(unitId='f', ownerPlayerId='p1', typeId='landFactory')]))
        rows = [observation(2, 'before-action', 'world-one'),
                dict(sequence=3, kind='action', type='SelectAction', unitId='f', actorPlayerId='p1',
                     result=dict(actionId='click-1', accepted=True)), observation(4, 'after-action', 'world-two')]
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows, intent, rule, after_sequence=1)
        self.assertEqual(3, caught.exception.exit_code)
        self.assertEqual('world-identity', caught.exception.category)

    def test_prior_acceptance_cannot_satisfy_a_new_input_intent(self):
        intent = dict(intentId='choose-again', kind='select', unitId='f')
        rule = dict(intentId='choose-again', actionType='SelectAction', unitId='f', accepted=True,
                    assertions=[dict(path='units.f.typeId', operator='equals', value='landFactory')])
        rows = [dict(sequence=3, kind='action', type='SelectAction', unitId='f', actorPlayerId='p1',
                     result=dict(actionId='old-click', accepted=True)),
                dict(sequence=4, kind='observation', phase='after-action',
                     sample=dict(worldId='world-one', simulationTime=0, stepIndex=0,
                                 units=[dict(unitId='f', ownerPlayerId='p1', typeId='landFactory')]))]
        with self.assertRaises(PlatformError) as caught:
            compare_intent(rows, intent, rule, after_sequence=4)
        self.assertEqual(3, caught.exception.exit_code)
        self.assertEqual('action-identity', caught.exception.category)

    def test_fresh_formal_selection_binds_its_own_after_action_sample(self):
        intent = dict(intentId='choose', kind='select', unitId='f')
        rule = dict(intentId='choose', actionType='SelectAction', unitId='f', accepted=True,
                    assertions=[dict(path='units.f.typeId', operator='equals', value='landFactory')])
        def observation(sequence, phase):
            return dict(sequence=sequence, kind='observation', phase=phase,
                        sample=dict(worldId='world-one', simulationTime=0, stepIndex=0,
                                    units=[dict(unitId='f', ownerPlayerId='p1', typeId='landFactory')]))
        rows = [observation(2, 'before-action'),
                dict(sequence=3, kind='action', type='SelectAction', unitId='f', actorPlayerId='p1',
                     result=dict(actionId='click-1', accepted=True)), observation(4, 'after-action')]
        result = compare_intent(rows, intent, rule, after_sequence=1)
        self.assertEqual(0, result['exitCode'])
        self.assertEqual('click-1', result['actionId'])
        self.assertEqual(3, result['actionSequence'])
        self.assertEqual(4, result['sampleSequence'])

class PublishedGeometryTest(unittest.TestCase):
    """Archive comparison is also used outside JUnit by the Windows input tool."""

    def test_resource_must_be_the_public_sources_normal_form(self):
        pairs = {'escort': 'escort_boosted', 'patrol': 'patrol_boosted'}
        units = {'aa': {'typeId': 'escort_boosted'}}
        line = dict(end=dict(x=300, y=150), endHeight=35, textureOffset=2)
        beam = dict(line, resourceUnitType='escort')
        active = dict(appearance='AA_BEAM', beam=dict(beam, visibleSourceUnitId='aa'))
        event = dict(kind='rearmed', appearance='AA_BEAM', sourceUnitId='aa', sourceWeaponName='1', beam=beam)

        def check(row, sources):
            self.assertEqual('AA_BEAM', validate_launch_appearance(row, sources, pairs=pairs))

        for row in (active, event):
            check(row, units)
            with self.assertRaises(PlatformError):
                check(row, {})
            for resource in ('patrol', 'escort_boosted', None, []):
                with self.subTest(resource=resource), self.assertRaises(PlatformError):
                    check(dict(row, beam=dict(row['beam'], resourceUnitType=resource)), units)
        check(dict(active, beam=line), {})
        with self.assertRaises(PlatformError):
            check(dict(active, beam=beam), {})
        for bad in (dict(event, sourceWeaponName='2'), dict(event, beam=dict(beam, textureOffset=-1)),
                    dict(event, beam=dict(beam, targetUnitId='hidden')), dict(event, lightning=line)):
            with self.assertRaises(PlatformError):
                check(bad, units)


    def test_silo_limit_controls_admission_even_above_capacity(self):
        from nuclear_platform import validate_nuclear_state

        for kind, limit, build in (('nukeLauncherC', 4, 'buildNuke'), ('antiNukeLauncherC', 12, 'buildAntiNuke')):
            for stock in (limit - 1, limit, limit + 1):
                card = dict(queueIndex=None, progress=None, cooldownRemaining=0, available=stock < limit)
                controls = {build: card}
                if build == 'buildNuke':
                    controls['launchNuke'] = dict(card, available=True)
                state = dict(stockpile=stock, queue=[], actions=controls, automaticCooldown=0)
                unit = dict(typeId=kind, ownerPlayerId='p1', nuclearDoors=0, unitActions=state,
                            alive=True, constructionProgress=1)
                validate_nuclear_state(unit, 'p1')
                for bad in (dict(unit, unitActions=dict(state, extra=0)), dict(unit, ownerPlayerId='p2'),
                            dict(unit, nuclearDoors=-1), dict(unit, unitActions=dict(state, stockpile=True))):
                    with self.subTest(kind=kind, stock=stock, bad=bad), self.assertRaises(PlatformError):
                        validate_nuclear_state(bad, 'p1')
                card['available'] = not card['available']
                with self.assertRaises(PlatformError):
                    validate_nuclear_state(unit, 'p1')

    def test_ground_action_payloads_and_paid_cancellation(self):
        from platform_scenario import validate_unit_action_intent

        for name in ('launchNuke', 'launchScoutBot'):
            base = dict(intentId='launch', kind='unit-action', actionName=name, waitSteps=0)
            valid = dict(base, target=dict(x=32, y=48))
            validate_unit_action_intent(valid)
            if name == 'launchScoutBot':
                validate_unit_action_intent(dict(base, cancelQueued=True))
            for bad in (base, dict(valid, cancelQueued=True), dict(valid, extra=1), dict(valid, actionName='unknown'),
                        dict(valid, target={}), dict(valid, target=dict(x=True, y=0)),
                        dict(valid, target=dict(x=float('nan'), y=0)), dict(valid, target=dict(x=0, y=float('inf')))):
                with self.subTest(name=name, bad=bad), self.assertRaises(PlatformError):
                    validate_unit_action_intent(bad)


class WindowsInputContractTest(unittest.TestCase):
    """Input plans and native clicks only. Session observations are covered by JUnit."""

    def test_windows_accepts_only_the_two_normal_action_names_and_no_queue_cancellation(self):
        plan=dict(scenarioId='afterburn',contentPack=dict(directory='package',unitId='commandCenter'),
                  intents=[dict(intentId='burn',kind='unit-action',actionName='afterBurn',waitSteps=1)])
        contract=dict(scenarioId='afterburn',history=dict(initialBalance=0),rules=[dict(intentId='burn')])
        self.assertEqual('UnitAction',validate_windows_plan(plan,contract)[0]['actionType'])
        for field,value in [('actionName','autoSwitchBack'),('actionName',True),('actionName',[]),
                            ('cancelQueued',True),('cancelQueued',False),('unknown',0)]:
            changed=copy.deepcopy(plan);changed['intents'][0][field]=value
            with self.subTest(field=field,value=value),self.assertRaises(PlatformError):
                validate_windows_plan(changed,contract)

    def test_windows_planner_binds_a_strict_flying_boolean_to_the_action(self):
        intent = dict(intentId="fly", kind="amphibious-flight", flying=True, unitId="jet")
        plan=dict(scenarioId='jet',contentPack=dict(directory='package',unitId='amphibiousJet'),intents=[intent])
        contract=dict(scenarioId='jet',history=dict(initialBalance=0),rules=[dict(intentId='fly')])
        self.assertEqual('AmphibiousFlightAction',validate_windows_plan(plan,contract)[0]['actionType'])
        for value in (None,'true',1,0):
            bad=copy.deepcopy(plan);bad['intents'][0]['flying']=value
            with self.subTest(value=value),self.assertRaises(PlatformError):validate_windows_plan(bad,contract)

    def test_native_ground_click_uses_existing_pixel_footprint_and_keeps_the_formal_queue_point_exact(self):
        def silo():
            return dict(unitId='silo', typeId='nukeLauncherC', ownerPlayerId='p1', alive=True, constructionProgress=1,
                        carriedBy=None, nuclearDoors=0, unitActions=dict(automaticCooldown=0, stockpile=0,
                            queue=[], actions=dict(
                                buildNuke=dict(queueIndex=None, progress=None, cooldownRemaining=0, available=True),
                                launchNuke=dict(queueIndex=None, progress=None, cooldownRemaining=0, available=False))))
        intent=dict(intentId='launch',kind='unit-action',actionName='launchNuke',target=dict(x=540,y=300),waitSteps=0)
        before=silo();before['unitActions']['stockpile']=1
        after=copy.deepcopy(before);after['unitActions']['stockpile']=0
        actual=dict(x=540.4,y=300.2)
        after['unitActions']['queue']=[dict(name='launchNuke',progress=0,target=copy.deepcopy(actual))]
        call=dict(sequence=1,kind='action',type='UnitAction',actorPlayerId='p1',unitId='silo',
            actionName='launchNuke',cancelQueued=False,target=actual,result=dict(accepted=True))
        def sample(unit):return dict(worldId='w',stepIndex=0,simulationTime=1,units=[unit])
        rows=[dict(sequence=0,kind='observation',phase='before-action',sample=sample(before)),call,
            dict(sequence=2,kind='observation',phase='after-action',sample=sample(after))]
        geometry=dict(worldWidth=600,worldHeight=400,viewport=dict(width=960,height=640,screenWidth=960,screenHeight=640))
        validate_history_action(rows,call,intent,geometry)
        with self.assertRaises(PlatformError):validate_history_action(rows,call,intent)
        changed=copy.deepcopy(rows);changed[1]['target']['x']=542
        with self.assertRaises(PlatformError):validate_history_action(changed,changed[1],intent,geometry)
        changed=copy.deepcopy(rows);changed[2]['sample']['units'][0]['unitActions']['queue'][0]['target']['x']=540
        with self.assertRaises(PlatformError):validate_history_action(changed,changed[1],intent,geometry)

    def test_windows_planner_binds_each_finite_depth_intent_to_the_formal_action(self):
        intent = dict(intentId="raise", kind="submarine-depth", surface=True, unitId="sub")
        plan=dict(scenarioId='submarine',contentPack=dict(directory='package',unitId='attackSubmarine'),intents=[intent])
        contract=dict(scenarioId='submarine',history=dict(initialBalance=0),rules=[dict(intentId='raise')])
        self.assertEqual('SubmarineDepthAction',validate_windows_plan(plan,contract)[0]['actionType'])
        for value in (None,'true',1,0):
            bad=copy.deepcopy(plan);bad['intents'][0]['surface']=value
            with self.subTest(value=value),self.assertRaises(PlatformError):validate_windows_plan(bad,contract)

    def test_windows_pause_is_explicit_known_zero_wait_intents_only(self):
        plan=dict(scenarioId='transport',contentPack=dict(directory='package',unitId='commandCenter'),
            intents=[dict(intentId='start',kind='unload',unloading=True,waitSteps=0)],windowsPausedIntents=['start'])
        contract=dict(scenarioId='transport',history=dict(initialBalance=0),rules=[dict(intentId='start')])
        self.assertEqual('UnloadAction',validate_windows_plan(plan,contract)[0]['actionType'])
        for paused in ('start',['missing'],['start','start'],[True],None):
            bad=copy.deepcopy(plan);bad['windowsPausedIntents']=paused
            with self.subTest(paused=paused),self.assertRaises(PlatformError):validate_windows_plan(bad,contract)
        bad=copy.deepcopy(plan);bad['intents'][0]['waitSteps']=1
        with self.assertRaises(PlatformError):validate_windows_plan(bad,contract)

    def test_windows_plan_requires_actual_load_direction_and_unload_boolean(self):
        for intent, expected in [(dict(intentId='board',kind='load',direction='UP',position=dict(x=300,y=200)), 'LoadAction'),
                                 (dict(intentId='release',kind='unload',unloading=True), 'UnloadAction')]:
            plan=dict(scenarioId='transport',contentPack=dict(directory='package',unitId='commandCenter'),intents=[intent])
            contract=dict(scenarioId='transport',history=dict(initialBalance=0),rules=[dict(intentId=intent['intentId'])])
            self.assertEqual(expected,validate_windows_plan(plan,contract)[0]['actionType'])
            key='direction' if intent['kind']=='load' else 'unloading'
            for value in (None,1,'true','INVALID'):
                bad=copy.deepcopy(plan);bad['intents'][0][key]=value
                with self.subTest(kind=intent['kind'],value=value),self.assertRaises(PlatformError):
                    validate_windows_plan(bad,contract)


if __name__ == '__main__':
    unittest.main()
