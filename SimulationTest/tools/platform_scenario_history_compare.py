"""Top-level history and run comparator orchestration for platform_scenario."""
import math
import spider_platform
from platform_scenario_contracts import *
from platform_scenario_history_checks import *
from platform_scenario_unit_history import *

def compare_history(records, plan, policy, native_anchors=None, geometry=None):
    """Check a declared ledger at every observation, including call boundaries."""
    allowed={'initialBalance','spend','noActionIntents','projectileBirthsRequired','mechLegs',
             'ownerPlayerId','initialOwnedTypes','finalUnits','unitsAfterIntents','minimumBirths',
             'productionOrder','completedUpgradeTypes','initialIncome','producedIncome','transportStages','unitActionStages',
             'bunkerStages','reclaimRefunds','nautilusTerrain','nuclearHistory','navalAmmoHistory',
             'spiderOpening','spiderWeaponModules','spiderUtilityModules','spiderDefenseModules','spiderBlink',
             'spiderMixedModules', 'productionSession', 'afterburnPairs', 'blinkTypes', 'blinkCompletions', 'transportTypes',
             'transportPassengerSlots', 'transportUnloadSteps'}
    if not isinstance(policy,dict) or set(policy)-allowed:
        raise PlatformError('input-contract', 'Unknown or malformed history obligations', 1)
    pairs = afterburn_pairs(policy)
    if 'testScene' in plan and pairs != afterburn_pairs(plan):
        raise PlatformError('input-contract', 'Core and Session afterburn pair contracts differ', 1)
    aa_types = pairs.keys() | set(pairs.values())
    blink_types=policy.get('blinkTypes',[])
    if (not isinstance(blink_types,list) or any(not isinstance(name,str) or not name for name in blink_types) or
            len(set(blink_types))!=len(blink_types) or blink_types!=plan.get('blinkTypes',[])):
        raise PlatformError('input-contract','Core and Session Blink type declarations differ',1)
    transport_types=policy.get('transportTypes',{})
    supported_transport={unit['id'] for unit in plan.get('content',{}).get('unitVariants',[]) if unit.get('loader')=='hover-tank'}
    if (not isinstance(transport_types,dict) or transport_types!=plan.get('transportTypes',{}) or
            any(name not in supported_transport or not isinstance(settings,dict) or
                set(settings)!={'capacity','unloadTicks'} or type(settings['capacity']) is not int or
                type(settings['unloadTicks']) is not int or not 1<=settings['capacity']<=1000 or
                not 1<=settings['unloadTicks']<=36000 for name,settings in transport_types.items())):
        raise PlatformError('input-contract','Core and Session authored transport declarations differ',1)
    authored_passenger_slots=policy.get('transportPassengerSlots',{})
    owner=policy.get('ownerPlayerId','p1')
    declared_passengers={unit['unitId'] for unit in plan.get('units',[]) if unit.get('owner')==owner and
                         unit.get('type') not in transport_types}
    if (not isinstance(authored_passenger_slots,dict) or bool(transport_types)!=bool(authored_passenger_slots) or
            any(name not in declared_passengers or type(slots) is not int or not 0<=slots<=1000
                for name,slots in authored_passenger_slots.items())):
        raise PlatformError('input-contract','Expected fixed authored passenger identities and slot costs',1)
    unload_steps=policy.get('transportUnloadSteps',{})
    authored_carriers={unit['unitId']:unit['type'] for unit in plan.get('units',[]) if unit.get('owner')==owner and
              unit.get('type') in transport_types}
    if (not isinstance(unload_steps,dict) or any(identity not in authored_carriers or not isinstance(check,list) or
            len(check)!=2 or any(type(step) is not int or step<0 for step in check) or
            check[1]-check[0]+1!=transport_types[authored_carriers[identity]]['unloadTicks']
            for identity,check in unload_steps.items())):
        raise PlatformError('input-contract','Invalid fixed authored unload windows',1)
    checked_unload_steps=set()
    unit_checkpoints = policy.get('unitsAfterIntents', {})
    intent_ids = {intent['intentId'] for intent in plan['intents']}
    if (not isinstance(unit_checkpoints, dict) or set(unit_checkpoints)-intent_ids or
            any(not isinstance(rows, list) or not rows for rows in unit_checkpoints.values())):
        raise PlatformError('input-contract', 'Expected unit checks at declared intent boundaries', 1)
    balance = policy.get('initialBalance')
    if type(balance) not in (int, float) or not math.isfinite(balance):
        raise PlatformError('input-contract', 'History requires a finite initial balance', 1)
    spider_checks = {field for field in ('spiderOpening', 'spiderWeaponModules', 'spiderUtilityModules',
                                        'spiderDefenseModules', 'spiderBlink', 'spiderMixedModules') if field in policy}
    if len(spider_checks) > 1 or any(policy[field] is not True for field in spider_checks):
        raise PlatformError('input-contract', 'Expected one explicit Modular Spider history contract', 1)
    slot_credits = {}
    if 'spiderUtilityModules' in spider_checks:
        slot_credits = spider_platform.utility_adjustments(records)
    elif 'spiderDefenseModules' in spider_checks:
        slot_credits = spider_platform.defense_adjustments(records)
    elif 'spiderBlink' in spider_checks:
        spider_platform.validate_blink_history(records)
    elif 'spiderMixedModules' in spider_checks:
        slot_credits = spider_platform.mixed_adjustments(records)
    elif spider_checks:
        slot_credits = spider_platform.opening_refunds(records, 'spiderWeaponModules' in spider_checks)
    income=policy.get('initialIncome')
    if income is not None and (not isinstance(income,dict) or set(income)!={'unitId','typeId','period','credits'} or
            any(not isinstance(income[k],str) or not income[k] for k in ('unitId','typeId')) or
            type(income['period']) is not int or income['period']<=0 or
            type(income['credits']) not in (int,float) or not math.isfinite(income['credits']) or income['credits']<=0):
        raise PlatformError('input-contract', 'Expected a fixed initial income source, positive integer period and finite credits', 1)
    produced_income=policy.get('producedIncome',[])
    if (not isinstance(produced_income,list) or any(not isinstance(source,dict) or
            set(source)!={'typeId','period','credits'} or not isinstance(source['typeId'],str) or not source['typeId'] or
            type(source['period']) is not int or source['period']<=0 or
            type(source['credits']) not in (int,float) or not math.isfinite(source['credits']) or source['credits']<=0
            for source in produced_income) or len({source['typeId'] for source in produced_income})!=len(produced_income)):
        raise PlatformError('input-contract','Expected unique fixed produced income types with finite positive coefficients',1)
    income_types={source['typeId']:source for source in produced_income}
    income_phases={};income_seen=set()
    charges = {}
    intents = {i['intentId']: i for i in plan['intents']}
    ids = set(intents)
    refunds={}
    declarations=policy.get('reclaimRefunds',[])
    if not isinstance(declarations,list):raise PlatformError('input-contract','Expected fixed reclaim refund declarations',1)
    for refund in declarations:
        if (not isinstance(refund,dict) or set(refund)!={'intentId','typeId','price'} or
                not isinstance(refund['intentId'],str) or refund['intentId'] not in ids or refund['intentId'] in refunds or
                intents[refund['intentId']].get('kind')!='reclaim' or not isinstance(refund['typeId'],str) or not refund['typeId'] or
                type(refund['price']) is not int or refund['price']<0):
            raise PlatformError('input-contract','Invalid fixed native reclaim refund',1)
        refunds[refund['intentId']]=refund
    pending_refunds={};refunded=set()
    action_stages={}
    bunker_stages={}
    declarations=policy.get('bunkerStages',[])
    if not isinstance(declarations,list):raise PlatformError('input-contract','Expected fixed bunker stages',1)
    for stage in declarations:
        if (not isinstance(stage,dict) or set(stage)!={'intentId','typeId'} or
                not isinstance(stage['intentId'],str) or stage['intentId'] not in ids or stage['intentId'] in bunker_stages or
                stage['typeId'] not in ('mechBunker','mechBunkerDeployed')):
            raise PlatformError('input-contract','Invalid fixed bunker stage',1)
        bunker_stages[stage['intentId']]=stage
    declarations=policy.get('unitActionStages',[])
    if not isinstance(declarations,list):
        raise PlatformError('input-contract','Unit action stages must be a fixed list',1)
    for stage in declarations:
        if (not isinstance(stage,dict) or set(stage)!={'intentId','typeId','cooldown'} or
                not isinstance(stage['intentId'],str) or stage['intentId'] not in ids or stage['intentId'] in action_stages or
                not isinstance(stage['typeId'],str) or stage['typeId'] not in aa_types or
                stage['cooldown'] not in ('active','ready')):
            raise PlatformError('input-contract','Invalid fixed unit action stage',1)
        action_stages[stage['intentId']]=stage
    transport_stages={}
    known_carriers={'hovercraft','dropship','nautilusSubmarine','nautilusSubmarineSurface','nautilusSubmarineLand'} | transport_types.keys()
    declarations=policy.get('transportStages',[])
    if not isinstance(declarations,list):
        raise PlatformError('input-contract','Transport stages must be a fixed list',1)
    for stage in declarations:
        if (not isinstance(stage,dict) or set(stage)-{'intentId','typeId','passengerCount','unloading','minimumX','maximumX'} or
                not {'intentId','passengerCount','unloading'}<=set(stage) or stage['intentId'] not in ids or
                not isinstance(stage.get('typeId','hovercraft'),str) or
                stage.get('typeId','hovercraft') not in known_carriers or
                stage['intentId'] in transport_stages or type(stage['passengerCount']) is not int or stage['passengerCount']<0 or
                type(stage['unloading']) is not bool or any(type(stage[k]) not in (int,float) or not math.isfinite(stage[k])
                    for k in ('minimumX','maximumX') if k in stage) or
                stage.get('minimumX',-math.inf)>stage.get('maximumX',math.inf)):
            raise PlatformError('input-contract','Invalid fixed transport stage',1)
        transport_stages[stage['intentId']]=stage
    paired_intents={item['coreActionId']:item for item in intents.values() if 'coreActionId' in item}
    for action in plan.get('actions',[]):
        identity=action.get('unitId')
        if identity not in authored_carriers or action.get('kind')!='unload' or action.get('unloading') is not True:
            continue
        intent=paired_intents.get(action['actionId'],{})
        stage=transport_stages.get(intent.get('intentId'))
        if stage is not None and stage['passengerCount']==0 and not stage['unloading']:
            window=unload_steps.get(identity)
            if window is None or not action['atStep']<=window[0]<=window[1]<action['atStep']+intent['waitSteps']:
                raise PlatformError('input-contract','Authored unload completion requires a fixed clock window in its intent',1)
    no_actions = policy.get('noActionIntents', [])
    if (not isinstance(no_actions, list) or len(no_actions) != len(set(no_actions)) or
            any(i not in ids or intents[i].get('kind') != 'select' for i in no_actions)):
        raise PlatformError('input-contract', 'Only fixed empty selections may declare no formal action', 1)
    require_births = policy.get('projectileBirthsRequired', False)
    if type(require_births) is not bool:
        raise PlatformError('input-contract', 'Projectile birth coverage must be explicitly boolean', 1)
    known_projectiles = set()
    launch_appearances = {}
    spider_births = {}
    units = {}
    observed_dead_units = {}
    births=policy.get('minimumBirths',[])
    if (not isinstance(births,list) or any(not isinstance(b,dict) or
            set(b)!={'ownerPlayerId','typeId','weaponNames','targetUnitId'} or
            not isinstance(b['weaponNames'],list) or not b['weaponNames'] for b in births)):
        raise PlatformError('input-contract', 'Expected fixed firing source/type/weapon/target obligations', 1)
    fired=[False]*len(births)
    declared_charges=policy.get('spend',[])
    if not isinstance(declared_charges,list):
        raise PlatformError('input-contract', 'History spend must be a list', 1)
    for charge in declared_charges:
        if (not isinstance(charge,dict) or set(charge)!={'intentId','amount','at'} or
                not isinstance(charge['intentId'],str)):
            raise PlatformError('input-contract', 'Expected a fixed history charge with intentId, amount and at', 1)
        identity = charge.get('intentId'); amount = charge.get('amount')
        if (identity not in ids or identity in charges or type(amount) not in (int, float) or
                not math.isfinite(amount) or amount <= 0 or charge.get('at') not in ('action', 'first-step', 'construction-created') or
                charge.get('at')=='construction-created' and intents[identity].get('kind')!='build'):
            raise PlatformError('input-contract', 'Invalid or duplicate fixed history charge', 1)
        if intents[identity].get('actionName')==SCOUT_LAUNCH and (amount!=250 or charge['at']!='action'):
            raise PlatformError('input-contract', 'Scout launch reserves or refunds 250 credits at the action', 1)
        charges[identity] = charge
        if charge['at']=='construction-created':
            target=intents[identity].get('position')
            if (not isinstance(intents[identity].get('typeId'),str) or not intents[identity]['typeId'] or
                    not isinstance(target,dict) or set(target)!={'x','y'} or
                    any(type(v) not in (int,float) or not math.isfinite(v) for v in target.values())):
                raise PlatformError('input-contract', 'Construction charge requires a fixed building type and target', 1)
    active, pending, observations = None, 0, 0
    completed, steps, intent_steps, initial_step, action_count = 0, 0, 0, None, 0
    action_ids = set()
    accepted_blink = {}
    pending_blink = {}
    construction_charges, construction_ids, seen_units = {}, set(), set()
    stream=records
    intent_end_sequences = {}
    if native_anchors is not None:
        if ([a.get('intentId') for a in native_anchors]!=[i['intentId'] for i in plan['intents']] or
                any(type(a.get(k)) is not int for a in native_anchors for k in ('afterSequence','endSequence')) or
                any(a['afterSequence']>=a['endSequence'] for a in native_anchors) or
                any(a['endSequence']>=b['afterSequence'] for a,b in zip(native_anchors,native_anchors[1:])) or
                any(a['afterSequence']<0 or a['endSequence']>=len(records) for a in native_anchors)):
            raise PlatformError('history-intent','Invalid recorded native input boundaries',1)
        starts={a['afterSequence']+1:a['intentId'] for a in native_anchors}
        ends={a['endSequence']:a['intentId'] for a in native_anchors}
        intent_end_sequences = {intent_id: sequence for sequence, intent_id in ends.items()}
        def _native_stream():
            for item in records:
                if item['sequence'] in starts:
                    yield dict(kind='intent-start', intentId=starts[item['sequence']])
                yield item
                if item['sequence'] in ends:
                    yield dict(kind='intent-end', intentId=ends[item['sequence']])
        stream = _native_stream()
    for row in stream:
        if row.get('kind') == 'intent-start':
            if (active is not None or completed >= len(plan['intents']) or
                    row.get('intentId') != plan['intents'][completed]['intentId']):
                raise PlatformError('history-intent', 'Missing or reordered fixed client intention')
            active = row.get('intentId')
            intent_steps = 0; action_count = 0
        elif row.get('kind') == 'intent-end':
            if active in construction_charges:
                raise PlatformError('history-construction', 'Build intention lacks its unique new construction site', 2)
            if (active is None or row.get('intentId') != active or
                    (intent_steps < intents[active].get('waitSteps', 0) if native_anchors is not None
                     else intent_steps != intents[active].get('waitSteps', 0)) or
                    action_count != (0 if active in no_actions else 1)):
                raise PlatformError('history-intent', 'Unfinished intention or wrong explicit step count')
            if active in unit_checkpoints:
                validate_history_units(units.values(), unit_checkpoints[active], observed_dead_units)
            stage=bunker_stages.get(active)
            if stage is not None:
                candidates=[u for u in units.values() if u.get('ownerPlayerId')==policy.get('ownerPlayerId','p1') and
                            u.get('typeId') in ('mechBunker','mechBunkerDeployed')]
                if len(candidates)!=1 or candidates[0]['typeId']!=stage['typeId']:
                    raise PlatformError('history-bunker','Missing or wrong form at fixed stage',2)
            stage=transport_stages.get(active)
            if stage is not None:
                carriers=[u for u in units.values() if u.get('typeId')==stage.get('typeId','hovercraft') and u.get('ownerPlayerId')==policy.get('ownerPlayerId','p1')]
                if len(carriers)!=1:
                    raise PlatformError('history-transport-stage','Missing or ambiguous stage carrier',2)
                carrier=carriers[0];cargo=carrier.get('transport') or {};x=(carrier.get('position') or {}).get('x')
                if (cargo.get('passengerCount')!=stage['passengerCount'] or cargo.get('unloading') is not stage['unloading'] or
                        type(x) not in (int,float) or not math.isfinite(x) or
                        not stage.get('minimumX',-math.inf)<=x<=stage.get('maximumX',math.inf)):
                    raise PlatformError('history-transport-stage','Cargo or shore position differs from declared stage',2)
            stage=action_stages.get(active)
            if stage is not None:
                candidates=[u for u in units.values() if u.get('ownerPlayerId')==policy.get('ownerPlayerId','p1') and
                            u.get('typeId') in aa_types]
                if len(candidates)!=1 or candidates[0]['typeId']!=stage['typeId']:
                    raise PlatformError('history-unit-action-stage','Missing, ambiguous or wrong unit form at fixed boundary',2)
                action=candidates[0]['unitActions']['actions']['afterBurn']
                if ((action['cooldownRemaining']>0)!=(stage['cooldown']=='active') or
                        action['available']!=(stage['cooldown']=='ready') or action['queueIndex'] is not None):
                    raise PlatformError('history-unit-action-stage','Action cooldown or availability differs from fixed boundary',2)
            active = None
            completed += 1
        elif row.get('kind') == 'action':
            outcome = row.get('result', {})
            action_id = outcome.get('actionId')
            if (outcome.get('accepted') is not True or not isinstance(action_id, str) or
                    not action_id or action_id in action_ids):
                raise PlatformError('history-action', 'Missing, rejected or reused formal action', 2)
            action_ids.add(action_id); action_count += 1
            expected_type = {'select':'SelectAction', 'build':'BuildAction', 'upgrade':'UpgradeAction',
                'produce':'ProduceAction', 'move':'MoveAction', 'stop':'StopAction', 'attack':'AttackAction',
                'submarine-depth':'SubmarineDepthAction','amphibious-flight':'AmphibiousFlightAction',
                'load':'LoadAction','unload':'UnloadAction','unit-action':'UnitAction','repair':'RepairUnitAction','reclaim':'ReclaimUnitAction'}.get(
                    intents.get(active, {}).get('kind'))
            if expected_type is None or row.get('type') != expected_type:
                raise PlatformError('history-action', 'Action type differs from the fixed client intention', 2)
            context=None
            if geometry is not None:
                viewport=next((r for r in reversed(records) if r.get('kind')=='resize' and r['sequence']<row['sequence']),None)
                if viewport is None:raise PlatformError('input-geometry','History lacks a formal viewport')
                context=dict(geometry,viewport=viewport)
            validate_history_action(records,row,intents[active],context,paired='testScene' in plan,
                                    end_sequence=intent_end_sequences.get(active))
            intent=intents[active]
            if intent.get('actionName') in ('addBlink','blink'):
                before=records[row['sequence']-1]['sample']
                caster=next(unit for unit in before['units'] if unit['unitId']==row['unitId'])
                if caster['typeId'] in blink_types:
                    key=(row['unitId'],row['actionName'])
                    if intent.get('cancelQueued',False):
                        cancelled=pending_blink.pop(key,None)
                        if cancelled is None:
                            raise PlatformError('history-blink','Blink cancellation is missing its accepted order',2)
                        accepted_blink[cancelled]=None
                    else:
                        identifier=intent.get('coreActionId')
                        if not identifier:
                            raise PlatformError('input-contract','Authored Blink requires a paired action identity',1)
                        pending_blink[key]=identifier
                        accepted_blink[identifier]=(before['simulationTime'],caster['position'],blink_target(row['target']))
            if active in refunds:
                target=row.get('targetUnitId')
                before=records[row['sequence']-1]['sample']
                matches=[u for u in before.get('units',[]) if u.get('unitId')==target and
                         u.get('typeId')==refunds[active]['typeId'] and u.get('ownerPlayerId')==row.get('actorPlayerId')]
                if len(matches)!=1 or target in pending_refunds or target in refunded:
                    raise PlatformError('history-reclaim','Refund must bind one fresh owned target',2)
                pending_refunds[target]=refunds[active]
            charge = charges.get(active)
            name=intents[active].get('actionName')
            naval_ammo=name==NAVAL_AMMO and any(u.get('unitId')==row.get('unitId') and
                u.get('typeId') in NAUTILUS_ACTIONS for u in records[row['sequence']-1]['sample'].get('units',[]))
            spider_paid=name in spider_platform.PAID and any(u.get('unitId')==row.get('unitId') and
                u.get('typeId')==spider_platform.CHASSIS for u in records[row['sequence']-1]['sample'].get('units',[]))
            if naval_ammo and (charge is None or charge['amount']!=6000 or charge['at']!='action'):
                raise PlatformError('input-contract','Naval ammunition reserves or refunds 6000 credits at the action',1)
            if charge:
                if charge['at'] == 'action':
                    refund=(name in (SCOUT_LAUNCH,'addBlink') or naval_ammo or spider_paid) and intents[active].get('cancelQueued') is True
                    balance += charge['amount'] if refund else -charge['amount']
                elif charge['at'] == 'first-step': pending += charge['amount']
                else: construction_charges[active] = dict(charge=charge, action=row)
        elif row.get('kind') == 'observation':
            sample = row['sample']
            index, simulation_time = sample.get('stepIndex'), sample.get('simulationTime')
            if initial_step is None:
                if row.get('phase') != 'initial' or type(index) is not int or index not in (-1, 0):
                    raise PlatformError('history-step', 'History must start at a fresh initial observation')
                initial_step = index
                if 'initialOwnedTypes' in policy:
                    actual=sorted(u.get('typeId') for u in sample.get('units',[]) if u.get('ownerPlayerId')==policy.get('ownerPlayerId','p1'))
                    if actual!=sorted(policy['initialOwnedTypes']):
                        raise PlatformError('history-initial', 'Initial owned units differ from the fixed starting chain', 2)
            if row.get('phase') == 'step':
                if (active is None and native_anchors is None) or index != steps:
                    raise PlatformError('history-step', 'Missing or reordered simulation step')
                steps += 1; intent_steps += 1
            elif index != max(initial_step, steps-1):
                raise PlatformError('history-step', 'Call observation differs from its simulation boundary')
            if type(simulation_time) not in (int, float) or simulation_time != steps:
                raise PlatformError('history-step', 'Simulation time differs from explicit steps')
            previous_units = units
            units = {u['unitId']: u for u in sample.get('units', [])}
            for _uid, _u in units.items():
                if _u.get('alive') is False:
                    observed_dead_units[_uid] = _u
            if income_types:
                if len(units)!=len(sample.get('units',[])):
                    raise PlatformError('history-income','Repeated unit identity in income evidence',2)
                if row.get('phase')=='step':
                    for event in sample.get('events',[]):
                        if event.get('kind')!='unit-produced':continue
                        unit=units.get(event.get('unitId'),{})
                        if unit.get('typeId') not in income_types or unit.get('ownerPlayerId')!=policy.get('ownerPlayerId','p1'):continue
                        identity=unit['unitId']
                        if identity in income_phases:
                            raise PlatformError('history-income','Repeated produced income birth',2)
                        income_phases[identity]=dict(typeId=unit['typeId'],birth=index,elapsed=0)
                        income_seen.add(unit['typeId'])
                for identity,state in income_phases.items():
                    unit=units.get(identity)
                    if unit is None or unit.get('typeId')!=state['typeId'] or unit.get('ownerPlayerId')!=policy.get('ownerPlayerId','p1'):
                        raise PlatformError('history-income','Produced income source identity disappeared or changed',2)
                if any(u.get('ownerPlayerId')==policy.get('ownerPlayerId','p1') and u.get('typeId') in income_types and
                        u.get('unitId') not in income_phases for u in units.values()):
                    raise PlatformError('history-income','Produced income requires its observed fresh birth',2)
            if income is not None:
                sources=[u for u in sample.get('units',[]) if u.get('unitId')==income['unitId']]
                if (len(sources)!=1 or sources[0].get('typeId')!=income['typeId'] or
                        sources[0].get('ownerPlayerId')!=policy.get('ownerPlayerId','p1') or
                        sources[0].get('alive') is not True or sources[0].get('constructionProgress')!=1):
                    raise PlatformError('history-income', 'Fixed initial income source changed or is not a live completed owned unit', 2)
            validate_history_poses(units.values(), policy)
            if transport_types:
                carried=set()
                for unit in units.values():
                    if unit['typeId'] not in transport_types or unit['ownerPlayerId']!=owner:
                        continue
                    cargo=unit['transport']
                    passengers=cargo['passengerIds']
                    if (any(passenger not in authored_passenger_slots or passenger in carried or
                            passenger not in seen_units for passenger in passengers) or
                            sum(authored_passenger_slots[p] for p in passengers)!=cargo['occupiedSlots']):
                        raise PlatformError('history-transport','Authored manifest differs from observed passenger identities or slot costs',2)
                    carried.update(passengers)
                if row.get('phase')=='step':
                    released_ids={event.get('unitId') for event in sample['events'] if event.get('kind')=='unit-unloaded'}
                    for identity in authored_carriers.keys()-unload_steps.keys():
                        before=previous_units.get(identity,{}).get('transport')
                        if before and released_ids.intersection(before['passengerIds']):
                            raise PlatformError('history-transport','Authored release requires a fixed clock window',2)
                    for identity,(start,end) in unload_steps.items():
                        if not start<=index<=end:
                            continue
                        current=units.get(identity)
                        previous=previous_units.get(identity)
                        if (not current or not previous or current['position']!=previous['position'] or
                                any(unit.get('ownerPlayerId')!=owner or unit.get('typeId')!=authored_carriers[identity]
                                    for unit in (current,previous))):
                            raise PlatformError('history-transport','Missing a stationary authored unload sample',2)
                        cargo, before=current['transport'],previous['transport']
                        if index<end:
                            valid=(cargo['unloading'] and cargo['passengerIds']==before['passengerIds'] and
                                   cargo['unloadRemaining']==end-index)
                        else:
                            released=before['passengerIds'][-1:]  # native order is last in, first out
                            passenger=units.get(released[0],{}) if released else {}
                            exit_state=passenger.get('transportExit') or {}
                            valid=(bool(released) and passenger.get('ownerPlayerId')==owner and passenger.get('alive') is True and
                                   exit_state.get('previousCarrierId')==identity and
                                   cargo['passengerIds']==before['passengerIds'][:-1] and
                                   cargo['unloadRemaining']==transport_types[authored_carriers[identity]]['unloadTicks'] and
                                   released[0] in released_ids)
                        if not valid:
                            raise PlatformError('history-transport','Authored unload clock or release differs from the fixed window',2)
                        checked_unload_steps.add((identity,index))
            destroyed_slots = {event.get('unitId') for event in sample.get('events', [])
                               if event.get('kind') == 'attachment-slot-destroyed'}
            reclaimed_slots = {event.get('unitId') for event in sample.get('events', [])
                               if event.get('kind') == 'attachment-slot-emptied'}
            for event in sample.get('projectileEvents',[]):
                token=event.get('token')
                source_id=event.get('sourceUnitId')
                born=event.get('kind')=='born'
                launch_units=units
                proof=spider_births.get(token)
                if proof is not None and born and index!=proof[0]:
                    raise PlatformError('history-projectile','Spider projectile birth moved to a different step',2)
                source_profile=SPIDER_LAUNCH_SOURCES.get(event.get('appearance'))
                emptied = source_id in destroyed_slots or (
                    event.get('appearance') == 'INTERCEPTOR' and source_id in reclaimed_slots)
                if (born and proof is None and source_profile and
                        emptied and units.get(source_id,{}).get('typeId')=='modularSpider_emptySlot' and
                        previous_units.get(source_id,{}).get('typeId')==source_profile[0] and
                        previous_units.get(source_id,{}).get('constructionProgress')==1):
                    # The module scans before lifecycle conversion and can launch before its reclaim completes.
                    launch_units=previous_units
                source=launch_units.get(source_id,{})
                style=validate_launch_appearance(event,launch_units,proof[1] if proof else None,pairs)
                if born:
                    if token in launch_appearances and launch_appearances[token]!=style:
                        raise PlatformError('history-projectile','Repeated birth changed launch appearance',2)
                    launch_appearances[token]=style
                    if source_profile and source.get('typeId')==source_profile[0]:
                        spider_births[token]=(index,(style,(source_id,source_profile[1])))
                elif token in launch_appearances and launch_appearances[token]!=style:
                    raise PlatformError('history-projectile','Projectile event changed launch appearance',2)
                for i,expected in enumerate(births):
                    if (event.get('kind')=='born' and source.get('ownerPlayerId')==expected['ownerPlayerId'] and
                            source.get('typeId')==expected['typeId'] and event.get('sourceWeaponName') in expected['weaponNames'] and
                            event.get('targetUnitId')==expected['targetUnitId']):fired[i]=True
            for projectile in sample.get('projectiles',[]):
                style=validate_launch_appearance(projectile,units,pairs=pairs)
                token=projectile.get('token')
                if token in launch_appearances and launch_appearances[token]!=style:
                    raise PlatformError('history-projectile','Observed projectile changed launch appearance',2)
            if require_births:
                for event in sample.get('projectileEvents', []):
                    if event.get('kind') == 'born':
                        token = event.get('token')
                        if not isinstance(token, str) or not token:
                            raise PlatformError('history-projectile', 'Missing actual birth token', 2)
                        known_projectiles.add(token)
                for projectile in sample.get('projectiles', []):
                    if projectile.get('token') not in known_projectiles:
                        raise PlatformError('history-projectile', 'Observed projectile has no declared visible birth', 2)
            for weapon in row['sample'].get('weapons', []):
                unit = units.get(weapon.get('unitId'))
                if unit is None or unit.get('alive') is not True:
                    raise PlatformError('history-weapons', 'An absent or dead unit retains a weapon observation', 2)
            if row.get('phase') == 'step':
                balance -= pending; pending = 0
                balance += slot_credits.get(row['sequence'], 0)
                if income is not None and steps % income['period']==0:balance+=income['credits']
                for identity,state in income_phases.items():
                    source=units[identity]
                    if (index>state['birth'] and source.get('alive') is True and source.get('constructionProgress')==1 and
                            source.get('carriedBy') is None):
                        state['elapsed']+=1
                        profile=income_types[state['typeId']]
                        if state['elapsed']==profile['period']:
                            state['elapsed']=0;balance+=profile['credits']
                events=sample.get('events',[])
                removals=[e.get('unitId') for e in events if e.get('kind')=='building-reclaimed']
                if len(removals)!=len(set(removals)) or any(target not in pending_refunds for target in removals):
                    raise PlatformError('history-reclaim','Missing or repeated target-bound reclaim',2)
                for target in removals:
                    if target in units or any(e.get('kind')=='unit-died' and e.get('unitId')==target for e in events):
                        raise PlatformError('history-reclaim','Native reclaim must remove its target without combat death',2)
                    # Native default is Double(price) * Double(Float(.8)), not a rounded percentage.
                    balance+=pending_refunds.pop(target)['price']*0.800000011920929
                    refunded.add(target)
                if construction_ids and any(event.get('kind')=='construction-created' and event.get('unitId') in construction_ids for event in events):
                    raise PlatformError('history-construction', 'A charged construction site was created again', 2)
                for identity, entry in list(construction_charges.items()):
                    action=entry['action'];intent=intents[identity]
                    matches=[event['unitId'] for event in events if event.get('kind')=='construction-created' and
                        (unit:=units.get(event.get('unitId'))) is not None and
                        unit.get('typeId')==intent.get('typeId') and unit.get('ownerPlayerId')==action.get('actorPlayerId') and
                        unit.get('position')==intent.get('position')]
                    if matches:
                        if len(matches)!=1 or matches[0] in seen_units or identity!=active:
                            raise PlatformError('history-construction', 'Construction charge is not bound to one new owned site in its build intention', 2)
                        balance-=entry['charge']['amount'];construction_ids.add(matches[0]);del construction_charges[identity]
            observed = row['sample'].get('balance')
            expected_balance=math.trunc(balance) if income is not None or income_types else balance
            if type(observed) not in (int, float) or not math.isfinite(observed) or observed != expected_balance:
                raise PlatformError('history-ledger', 'Balance differs at observation '+str(row['sequence']), 2)
            if (income is not None or income_types) and (type(sample.get('credits')) not in (int,float) or
                    not math.isfinite(sample['credits']) or sample['credits']!=balance):
                raise PlatformError('history-ledger', 'Precise credits differ at observation '+str(row['sequence']), 2)
            observations += 1
            seen_units.update(units)
    if income_seen!=set(income_types):
        raise PlatformError('history-income','A declared produced income type never completed a real birth',2)
    if not observations or pending or construction_charges or pending_refunds or active is not None or completed != len(plan['intents']):
        raise PlatformError('incomplete-run', 'Missing history observations or a pending first-step charge')
    validate_history_units(units.values(), policy.get('finalUnits', []), observed_dead_units)
    validate_production_history(records,policy)
    if len(checked_unload_steps)!=sum(end-start+1 for start,end in unload_steps.values()):
        raise PlatformError('history-transport','Missing steps from the fixed authored unload windows',2)
    validate_blink_completions(records,plan,policy,accepted_blink)
    if 'productionSession' in policy and native_anchors is None:
        from production_session_assertions import validate_production_session
        validate_production_session(records, policy['productionSession'], PlatformError)
    if 'unitActionStages' in policy:validate_unit_action_history(records,policy,plan.get('units',[]))
    if 'bunkerStages' in policy:validate_bunker_history(records,policy)
    if 'nautilusTerrain' in policy:validate_nautilus_history(records,policy)
    if 'navalAmmoHistory' in policy:
        if policy['navalAmmoHistory'] is not True:raise PlatformError('input-contract','Expected an explicit naval ammo contract',1)
        validate_naval_ammo_history(records,policy.get('ownerPlayerId','p1'))
    if 'nuclearHistory' in policy:
        if type(policy['nuclearHistory']) is not bool:raise PlatformError('input-contract','Expected explicit nuclear history flag',1)
        from nuclear_platform import validate_nuclear_history
        validate_nuclear_history(records,policy)
    if any(intent.get('actionName')=='buildAntiNuke' for intent in plan['intents']):
        from nuclear_platform import validate_interceptor_history
        validate_interceptor_history(records,policy)
    if not all(fired):raise PlatformError('history-firing', 'Missing independently required named weapon birth/target', 2)
    return dict(exitCode=0, status='passed', scenarioId=plan['scenarioId'], history=dict(observations=observations, balance=balance))


def compare_run(records, plan, contract, anchors, geometry=None):
    intents, rules = plan['intents'], contract['rules']
    ids = [intent['intentId'] for intent in intents]
    total_records = len(records)
    close_sequences = []
    sequence_ok = True
    world_has_generation = False
    world_generations = set()
    load_ready_generations = set()
    worlds = set()
    has_app_error = False
    actions = []
    resizes = []
    for idx, row in enumerate(records):
        if row.get('sequence') != idx:
            sequence_ok = False
        kind = row.get('kind', '')
        if kind == 'closed':
            close_sequences.append(row.get('sequence'))
        if kind in ('observation', 'action', 'closed'):
            if 'generation' in row:
                world_has_generation = True
            world_generations.add(row.get('generation'))
        elif kind == 'load-ready':
            load_ready_generations.add(row.get('generation'))
        elif kind == 'resize':
            resizes.append(row)
        if kind == 'observation':
            worlds.add(row['sample'].get('worldId'))
        elif kind == 'action':
            actions.append(row)
        if isinstance(kind, str) and ('error' in kind or kind in ('load-failed', 'capture-failed')):
            has_app_error = True
    if not total_records or not ids or len(anchors) != len(ids) or not close_sequences:
        raise PlatformError('incomplete-run', 'Missing calls or normal Session closing tail')
    if (len(set(ids)) != len(ids) or [rule['intentId'] for rule in rules] != ids or
            [anchor['intentId'] for anchor in anchors] != ids or
            plan.get('scenarioId') != contract.get('scenarioId')):
        raise PlatformError('input-contract', 'Plan, contract, and intent boundaries differ', 1)
    if 'testScene' in plan:
        validate_paired_schedule(plan)
    if not sequence_ok:
        raise PlatformError('record-sequence', 'Diagnostic records are truncated or out of order')
    # Old Session archives did not label observations. Keep that reader, but a
    # labelled run must never mix unlabelled or stale observations from a reopen.
    if world_has_generation:
        if (any(type(g) is not int or g < 1 for g in world_generations) or
                len(world_generations) != 1 or
                load_ready_generations - world_generations):
            raise PlatformError('world-generation', 'Current observations, actions and closing tail must share one loaded generation')
    if len(worlds) != 1 or not next(iter(worlds), None):
        raise PlatformError('world-identity', 'A short scenario must remain in one nonempty world')
    if has_app_error:
        raise PlatformError('closing-tail', 'An application or capture error invalidates the completed scenario')
    if len(close_sequences) != 1 or close_sequences[0] <= anchors[-1]['endSequence']:
        raise PlatformError('closing-tail', 'Exactly one closing record must follow the final intent')
    close_index = close_sequences[0]
    before_close = records[close_index-1] if close_index >= 1 else {}
    if (close_index < 1 or before_close.get('phase') != 'before-close' or
            before_close.get('kind') != 'observation'):
        raise PlatformError('closing-tail', 'Session close lacks its adjacent final observation')
    if geometry is not None:
        lifecycle = ['match-exit', 'presentation-released', 'application-disposed', 'process-completed']
        tail = records[close_index+1:]
        if ([row.get('kind') for row in tail] != lifecycle or tail[-1].get('status') != 'normal'):
            raise PlatformError('closing-tail', 'Windows process did not finish its normal lifecycle in order')
        first_start = anchors[0]['afterSequence']
        viewport = next((row for row in reversed(resizes) if row['sequence'] <= first_start), None)
        if (viewport is None or (viewport.get('width'), viewport.get('height')) not in ((1200, 800), (960, 640)) or
                viewport.get('screenWidth') != viewport['width'] or viewport.get('screenHeight') != viewport['height']):
            raise PlatformError('input-geometry', 'No registered actual viewport before input delivery')
        keys = ('width', 'height', 'screenWidth', 'screenHeight', 'screenX', 'screenY')
        if any(any(row.get(key) != viewport.get(key) for key in keys) for row in resizes
               if row['sequence'] > first_start):
            raise PlatformError('input-geometry', 'Viewport changed during the fixed platform scenario')
    elif close_index != total_records - 1:
        raise PlatformError('closing-tail', 'Unexpected records after Session close')
    if 'history' in contract:
        return compare_history(records, plan, contract['history'], anchors if geometry is not None else None, geometry)
    judgments = []
    previous_end = -1
    for intent, rule, anchor in zip(intents, rules, anchors):
        start, end = anchor['afterSequence'], anchor['endSequence']
        if type(start) is not int or type(end) is not int or not previous_end < start < end < total_records:
            raise PlatformError('intent-boundary', 'Invalid or overlapping intent boundaries')
        window = records[start + 1:end + 1]
        context = None
        if geometry is not None:
            viewport = next((row for row in reversed(resizes) if row['sequence'] <= start), None)
            if viewport is None:
                raise PlatformError('input-geometry', 'No actual viewport before platform delivery')
            context = dict(geometry, viewport=viewport)
        judgment = compare_intent(window, intent, rule, start, context)
        judgments.append(dict(intentId=intent['intentId'], **judgment))
        previous_end = end
    if ({row['sequence'] for row in actions} != {j['actionSequence'] for j in judgments} or
            len({j['actionId'] for j in judgments}) != len(judgments)):
        raise PlatformError('action-identity', 'Unclaimed or reused formal actions')
    result = dict(exitCode=0, status='passed', scenarioId=plan['scenarioId'], judgments=judgments)
    if 'resourcePacks' in plan or 'resourceImages' in contract:
        result['resourceImages'] = compare_resource_images(records, contract.get('resourceImages'))
    if 'resourceSounds' in contract:
        result['resourceSounds'] = compare_resource_sounds(records, contract['resourceSounds'])
    return result


