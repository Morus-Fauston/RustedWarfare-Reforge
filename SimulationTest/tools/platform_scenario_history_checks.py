"""Blink, pose, bunker, nautilus, and per-action history validators for platform_scenario."""
import math
import re
import struct
import time
import spider_platform
from platform_scenario_contracts import (
    NAUTILUS_ACTIONS,
    NAVAL_AMMO,
    PlatformError,
    SCOUT_LAUNCH,
    input_footprint,
    move_plan_observation,
    validate_unit_action_intent,
    value_at,
)

ORIGINAL_AFTERBURN_PAIR = {'aaBeamGunship': 'aaBeamGunship_afterburn'}


def afterburn_pairs(policy):
    if 'afterburnPairs' not in policy:
        return ORIGINAL_AFTERBURN_PAIR
    rows = policy['afterburnPairs']
    pairs = {}
    names = set()
    if not isinstance(rows, list):
        raise PlatformError('input-contract', 'Expected a fixed afterburn pair list', 1)
    for row in rows:
        if not isinstance(row, dict) or set(row) != {'normalForm', 'boostedForm'}:
            raise PlatformError('input-contract', 'Invalid afterburn pair', 1)
        normal, boosted = row['normalForm'], row['boostedForm']
        if (any(not isinstance(name, str) or not re.fullmatch(r'[A-Za-z0-9_.-]+', name)
                for name in (normal, boosted)) or normal == boosted or {normal, boosted} & names):
            raise PlatformError('input-contract', 'Afterburn form identities must be distinct', 1)
        pairs[normal] = boosted
        names.update((normal, boosted))
    return pairs


def blink_target(target):
    if target is None:
        return None
    return {axis:struct.unpack('<f',struct.pack('<f',value))[0] for axis,value in target.items()}


def validate_blink_completions(records, plan, policy, accepted):
    declarations=policy.get('blinkCompletions',[])
    if not isinstance(declarations,list):
        raise PlatformError('input-contract','Expected fixed Blink completions',1)
    commands={action['actionId']:action for action in plan.get('actions',[])}
    spawns={unit['unitId']:unit for unit in plan.get('units',[])}
    by_step={}
    used=set()
    charges=[]
    for item in declarations:
        fields={'unitId','actionId','completionStepIndex'}
        if (not isinstance(item,dict) or item.keys()-{'cooldownTicks'}!=fields or
                any(not isinstance(item[key],str) for key in ('unitId','actionId')) or
                type(item['completionStepIndex']) is not int):
            raise PlatformError('input-contract','Invalid Blink completion declaration',1)
        identity=item['unitId']; action_id=item['actionId']; step=item['completionStepIndex']
        command=commands.get(action_id,{})
        spawn=spawns.get(identity,{})
        if (action_id in used or spawn.get('type') not in policy['blinkTypes'] or
                command.get('unitId')!=identity or command.get('actor')!=spawn.get('owner') or
                command.get('kind')!='unit-action' or command.get('actionName') not in ('addBlink','blink') or
                command.get('cancelQueued') is not False or not command['atStep']<=step<len(plan['termination']['steps'])):
            raise PlatformError('input-contract','Blink completion is detached from a declared command',1)
        jumping=command['actionName']=='blink'
        cooldown=item.get('cooldownTicks')
        if ((jumping and (type(cooldown) is not int or cooldown<=0)) or
                (not jumping and 'cooldownTicks' in item)):
            raise PlatformError('input-contract','A Blink jump must declare its exact cooldown ticks',1)
        if accepted.get(action_id) is None:
            raise PlatformError('history-blink','Missing accepted Blink command',2)
        time, origin, target=accepted[action_id]
        # Native input can spend additional steps between calls. Bind each expected
        # completion to the actual accepted command and keep its declared duration.
        completion=time+step-command['atStep']+1
        if jumping:
            charges.append((identity,time,completion,origin,cooldown))
        used.add(action_id)
        by_step.setdefault(completion,[]).append((command,target,cooldown))
    if {key for key,value in accepted.items() if value is not None}-used:
        raise PlatformError('input-contract','Each accepted non-cancelled Blink action needs a fixed completion',1)
    if not used:
        return
    for row in records:
        if row.get('kind')!='observation' or row.get('phase')!='step':
            continue
        sample=row['sample'];time=sample['simulationTime']
        units={u['unitId']:u for u in sample['units']}
        expected=by_step.pop(time,[])
        events=[(e.get('kind'),e.get('unitId')) for e in sample.get('events',[]) if e.get('unitId') in units and
                units[e['unitId']]['typeId'] in policy['blinkTypes']]
        completions=sorted(identity for kind,identity in events if kind=='unit-action-completed')
        teleports=sorted(identity for kind,identity in events if kind=='teleported')
        if (completions!=sorted(command['unitId'] for command,_,_ in expected) or
                teleports!=sorted(command['unitId'] for command,_,_ in expected if command['actionName']=='blink')):
            raise PlatformError('history-blink','Blink completion differs from the fixed step',2)
        for command,target,cooldown in expected:
            name=command['actionName']
            unit=units[command['unitId']]
            actions=unit['unitActions']['actions']
            if name=='blink':
                if unit['position']!=target or actions['blink']['cooldownRemaining']!=math.ceil(cooldown*1000/60):
                    raise PlatformError('history-blink','Teleport destination or cooldown is missing',2)
            elif 'blink' not in actions or 'addBlink' in actions:
                raise PlatformError('history-blink','Paid completion did not unlock Blink',2)
        for identity,start,end,origin,cooldown in charges:
            if start<time<end and (identity not in units or units[identity]['position']!=origin):
                raise PlatformError('history-blink','Blink moved the unit before charge completion',2)
            if end<time<=end+cooldown and identity in units and units[identity].get('alive'):
                actual=units[identity]['unitActions']['actions'].get('blink',{})
                if actual.get('cooldownRemaining')!=math.ceil((end+cooldown-time)*1000/60):
                    raise PlatformError('history-blink','Blink cooldown differs from the fixed simulation clock',2)
    if by_step:
        raise PlatformError('history-blink','Missing declared Blink completion',2)


def validate_blink_state(unit, owner):
    state = unit.get('unitActions')
    if unit.get('ownerPlayerId') != owner:
        if state is not None:
            raise PlatformError('history-blink','Enemy Blink state must remain private',2)
        return
    if not isinstance(state,dict) or set(state)-{'queue'} != {'actions','automaticCooldown'} or state['automaticCooldown'] != 0:
        raise PlatformError('history-blink','Missing or invalid Blink action state',2)
    actions=state['actions'];queue=state.get('queue',[])
    if not isinstance(actions,dict) or len(actions)!=1 or not isinstance(queue,list) or len(queue)>1:
        raise PlatformError('history-blink','Invalid Blink action or queue',2)
    name,action=next(iter(actions.items()))
    if (name not in ('blink','addBlink') or not isinstance(action,dict) or
            set(action)!={'queueIndex','progress','cooldownRemaining','available'} or
            type(action['available']) is not bool or type(action['cooldownRemaining']) is not int or action['cooldownRemaining']<0):
        raise PlatformError('history-blink','Invalid Blink action fields',2)
    if queue:
        item=queue[0]
        if (not isinstance(item,dict) or set(item)!={'name','progress','target'} or item['name']!=name or
                type(item['progress']) not in (int,float) or not 0<=item['progress']<1 or
                action['queueIndex']!=0 or action['progress']!=item['progress'] or action['available']):
            raise PlatformError('history-blink','Invalid queued Blink action',2)
        target=item['target']
        if (name=='blink' and (not isinstance(target,dict) or set(target)!={'x','y'} or
                any(type(v) not in (int,float) or not math.isfinite(v) for v in target.values())) or
                name=='addBlink' and target is not None):
            raise PlatformError('history-blink','Invalid Blink target',2)
    elif action['queueIndex'] is not None or action['progress'] is not None:
        raise PlatformError('history-blink','Unqueued Blink has queue fields',2)


def validate_history_poses(units, policy):
    pairs = afterburn_pairs(policy)
    boosted = set(pairs.values())
    flight_types = pairs.keys() | boosted | {'bomber'}
    counts = policy.get('mechLegs', {})
    if not isinstance(counts, dict) or any(type(n) is not int or n < 1 for n in counts.values()):
        raise PlatformError('input-contract', 'Expected declared positive mech leg counts', 1)
    def number(value):
        return type(value) in (int, float) and math.isfinite(value)
    def point(value):
        return isinstance(value, dict) and set(value) == {'x','y'} and all(number(v) for v in value.values())
    for unit in units:
        if unit.get('typeId') in flight_types:
            bomber = unit['typeId'] == 'bomber'
            category = 'history-bomber' if bomber else 'history-aa-beam'
            maximum = 3 if bomber else 6
            shot_cost = 1 if bomber else .5
            energy=unit.get('energy');pose=unit.get('flightPose')
            if (not isinstance(energy,dict) or set(energy)!={'current','maximum','recharging'} or
                    not number(energy.get('current')) or not 0<=energy['current']<=maximum or
                    not number(energy.get('maximum')) or energy['maximum']!=maximum or type(energy.get('recharging')) is not bool or
                    unit['typeId'] not in boosted and
                    (energy['recharging'] and energy['current']>=maximum or not energy['recharging'] and energy['current']<shot_cost)):
                raise PlatformError(category,'Missing or inconsistent weapon energy and recharge lock',2)
            if (not isinstance(pose,dict) or set(pose)!={'velocity','height','heightPhase','rotorPhase','rotorHeading','rotorHeightOffset','fall'} or
                    not point(pose.get('velocity')) or any(not number(pose.get(k)) for k in
                        ('height','heightPhase','rotorPhase','rotorHeading','rotorHeightOffset')) or
                    not number(unit.get('height')) or pose['height']!=unit['height'] or pose['rotorHeightOffset']!=0):
                raise PlatformError(category,'Missing or invalid rotorless flight pose',2)
            fall=pose['fall']
            if (not isinstance(fall,dict) or set(fall)!={'speed','landed','landedInWater','settled'} or
                    not number(fall.get('speed')) or fall['speed']<0 or
                    any(type(fall.get(k)) is not bool for k in ('landed','landedInWater','settled')) or
                    not fall['landed'] and (fall['landedInWater'] or fall['settled']) or
                    unit.get('alive') is True and (fall['landed'] or fall['speed']!=0)):
                raise PlatformError(category,'Missing or inconsistent fall state',2)
            state=unit.get('unitActions')
            if bomber:
                if state is not None: raise PlatformError('history-unit-action','Bomber has no unit actions',2)
            elif unit.get('ownerPlayerId')!=policy.get('ownerPlayerId','p1'):
                if state is not None:raise PlatformError('history-unit-action','Enemy action controls must be private',2)
            else:
                names={'afterBurn','cancelBurn'} if unit['typeId'] in boosted else {'afterBurn'}
                if (not isinstance(state,dict) or set(state)!={'actions','automaticCooldown'} or
                        not number(state.get('automaticCooldown')) or not 0<=state['automaticCooldown']<=60 or
                        not isinstance(state.get('actions'),dict) or set(state['actions'])!=names):
                    raise PlatformError('history-unit-action','Missing or invalid finite unit actions',2)
                indexes=[]
                for name,action in state['actions'].items():
                    if (not isinstance(action,dict) or set(action)!={'queueIndex','progress','cooldownRemaining','available'} or
                            type(action.get('cooldownRemaining')) is not int or not 0<=action['cooldownRemaining']<=25000 or
                            name=='cancelBurn' and action['cooldownRemaining']!=0):
                        raise PlatformError('history-unit-action','Invalid action cooldown or fields',2)
                    index=action['queueIndex'];progress=action['progress']
                    if index is None:
                        if progress is not None:raise PlatformError('history-unit-action','Unqueued action progress',2)
                    else:
                        if type(index) is not int or not 0<=index<=1 or not number(progress) or not 0<=progress<1:
                            raise PlatformError('history-unit-action','Invalid action queue index or progress',2)
                        indexes.append(index)
                    available=(unit.get('alive') is True and unit.get('constructionProgress',0)>=1 and
                               unit.get('carriedBy') is None and index is None and action['cooldownRemaining']==0)
                    if type(action['available']) is not bool or action['available']!=available:
                        raise PlatformError('history-unit-action','Action availability differs from its state',2)
                if sorted(indexes)!=list(range(len(indexes))):
                    raise PlatformError('history-unit-action','Action queue indexes must be unique and contiguous',2)
        elif unit.get('typeId') in policy.get('blinkTypes', ()):
            validate_blink_state(unit, policy.get('ownerPlayerId','p1'))
        elif unit.get('typeId') == spider_platform.CHASSIS:
            spider_platform.validate_state(unit, policy.get('ownerPlayerId','p1'))
        elif unit.get('typeId') in ('mechBunker','mechBunkerDeployed'):
            validate_bunker_state(unit, policy.get('ownerPlayerId','p1'))
        elif unit.get('typeId') in {'nautilusSubmarine','nautilusSubmarineSurface','nautilusSubmarineLand'}:
            validate_nautilus_state(unit,policy.get('ownerPlayerId','p1'))
        elif unit.get('typeId') in ('robotCrab','robotCrabWater'):
            energy=unit.get('energy')
            if (not isinstance(energy,dict) or set(energy)!={'current','maximum','recharging'} or
                    not number(energy['current']) or not 0<=energy['current']<=1 or
                    energy['maximum']!=1 or energy['recharging'] is not False):
                raise PlatformError('history-scout','Invalid scout lifetime energy',2)
            state=unit.get('unitActions')
            if unit.get('ownerPlayerId')==policy.get('ownerPlayerId','p1'):
                if (not isinstance(state,dict) or set(state)!={'actions','automaticCooldown'} or state['actions'] or
                        not number(state['automaticCooldown']) or not 0<=state['automaticCooldown']<=60):
                    raise PlatformError('history-scout','Invalid scout conversion state',2)
            elif state is not None:
                raise PlatformError('history-scout','Enemy scout action state must remain private',2)
        elif unit.get('typeId') in ('nukeLauncherC','antiNukeLauncherC'):
            from nuclear_platform import validate_nuclear_state
            validate_nuclear_state(unit,policy.get('ownerPlayerId','p1'))
        elif unit.get('energy') is not None:
            raise PlatformError('history-aa-beam','Weapon energy on an unsupported unit',2)
        elif unit.get('unitActions') is not None:
            raise PlatformError('history-unit-action','Unit actions on an unsupported type',2)
        if unit.get('carriedBy') is not None:
            raise PlatformError('history-transport','Carried passenger in a player sample',2)
        transport=unit.get('transport')
        nautilus=unit.get('typeId') in {'nautilusSubmarine','nautilusSubmarineSurface','nautilusSubmarineLand'}
        authored=policy.get('transportTypes',{}).get(unit.get('typeId'))
        if (nautilus or authored is not None or unit.get('typeId') in {'hovercraft','dropship'}) and unit.get('ownerPlayerId')==policy.get('ownerPlayerId','p1'):
            capacity=authored['capacity'] if authored is not None else 3 if nautilus else 4
            unload_ticks=authored['unloadTicks'] if authored is not None else 30
            slot_limit=4 if nautilus else capacity
            if (not isinstance(transport,dict) or set(transport)!={'passengerIds','passengerCount','occupiedSlots','capacity','unloading','unloadRemaining','canUnload'} or
                    not number(unit.get('height'))):
                raise PlatformError('history-transport','Missing or unapproved owner cargo fields',2)
            passengers=transport['passengerIds']
            if (not isinstance(passengers,list) or any(not isinstance(p,str) or not p for p in passengers) or
                    len(passengers)!=len(set(passengers)) or any(p==u.get('unitId') for p in passengers for u in units) or
                    type(transport['passengerCount']) is not int or transport['passengerCount']!=len(passengers) or
                    type(transport['occupiedSlots']) is not int or not 0<=transport['occupiedSlots']<=slot_limit or
                    (not passengers and transport['occupiedSlots']!=0) or type(transport['capacity']) is not int or transport['capacity']!=capacity or
                    type(transport['unloading']) is not bool or type(transport['canUnload']) is not bool or
                    not number(transport['unloadRemaining']) or not 0<=transport['unloadRemaining']<=unload_ticks or
                    transport['canUnload'] and (not passengers or transport['unloading'] or unit.get('alive') is not True)):
                raise PlatformError('history-transport','Invalid cargo count, capacity or unload state',2)
            if nautilus and (transport['occupiedSlots']!=len(passengers) or unit['typeId']!='nautilusSubmarineSurface' and (transport['unloading'] or
                    transport['canUnload'])):
                raise PlatformError('history-nautilus','Submerged production must retain its single-slot products',2)
        elif transport is not None:
            raise PlatformError('history-transport','Enemy or unsupported cargo state',2)
        exit_state=unit.get('transportExit')
        if exit_state is not None and (unit.get('ownerPlayerId')!=policy.get('ownerPlayerId','p1') or
                not isinstance(exit_state,dict) or set(exit_state)!={'previousCarrierId','remaining'} or
                not isinstance(exit_state['previousCarrierId'],str) or not exit_state['previousCarrierId'] or
                not number(exit_state['remaining']) or not 0<exit_state['remaining']<=45):
            raise PlatformError('history-transport','Invalid exit reference or lifetime',2)
        if unit.get('typeId')=='amphibiousJet':
            state=unit.get('amphibiousJet');height=unit.get('height')
            fields={'flyingIntent','verticalSpeed','underwater','surfacePresentation','movementType',
                    'maximumSpeed','attackRange','wingFold','phase','sinkSpeed','settled','canDive'}
            if (not isinstance(state,dict) or set(state)!=fields or not number(height) or
                    type(state.get('underwater')) is not bool or state['underwater']!=(height < -1) or
                    any(type(state.get(k)) is not bool for k in ('surfacePresentation','settled')) or
                    state.get('movementType') not in ('AIR','WATER') or
                    not number(state.get('maximumSpeed')) or state['maximumSpeed']!=(.4 if height < -1 else 1.4) or
                    not number(state.get('attackRange')) or state['attackRange']!=(100 if state['movementType']=='WATER' else 170) or
                    any(not number(state.get(k)) for k in ('wingFold','phase','sinkSpeed')) or
                    not 0<=state['wingFold']<=1 or not 0<=state['phase']<=360 or state['sinkSpeed']<0 or
                    any(unit.get(k) is not None for k in ('flightPose','waterPose','submarine'))):
                raise PlatformError('history-amphibious','Missing or inconsistent physical amphibious state',2)
            if unit.get('ownerPlayerId')==policy.get('ownerPlayerId','p1'):
                if (any(type(state.get(k)) is not bool for k in ('flyingIntent','canDive')) or
                        not number(state.get('verticalSpeed')) or not 0<=state['verticalSpeed']<=.6 or
                        (state['movementType']=='WATER')!=(not state['flyingIntent'] or height<0) or
                        state['canDive'] and (not state['flyingIntent'] or unit.get('alive') is not True or
                                             not number(unit.get('constructionProgress')) or unit['constructionProgress']<1)):
                    raise PlatformError('history-amphibious','Missing or inconsistent owner amphibious controls',2)
            elif any(state.get(k) is not None for k in ('flyingIntent','verticalSpeed','canDive')):
                raise PlatformError('history-amphibious','Enemy amphibious controls must be redacted',2)
        elif unit.get('amphibiousJet') is not None:
            raise PlatformError('history-amphibious','Unsupported amphibious capability in the archive',2)
        if unit.get('typeId')=='attackSubmarine':
            state=unit.get('submarine');height=unit.get('height')
            if (not isinstance(state,dict) or set(state)!={'surfaceIntent','verticalSpeed','underwater','surfacePresentation','maximumSpeed','attackRange'} or
                    not number(height) or type(state.get('underwater')) is not bool or state['underwater']!=(height < -1) or
                    type(state.get('surfacePresentation')) is not bool or
                    not number(state.get('maximumSpeed')) or state['maximumSpeed']!=(.45 if height < -1 else .8) or
                    not number(state.get('attackRange')) or state['attackRange']!=(180 if height < -1 else 250)):
                raise PlatformError('history-submarine','Missing or inconsistent physical submarine state',2)
            if unit.get('ownerPlayerId')==policy.get('ownerPlayerId','p1'):
                if (type(state.get('surfaceIntent')) is not bool or not number(state.get('verticalSpeed')) or
                        not 0<=state['verticalSpeed']<=.08):
                    raise PlatformError('history-submarine','Missing or invalid owner submarine control state',2)
            elif state['surfaceIntent'] is not None or state['verticalSpeed'] is not None:
                raise PlatformError('history-submarine','Enemy submarine control state must be redacted',2)
        elif unit.get('submarine') is not None:
            raise PlatformError('history-submarine','Unsupported submarine capability in the archive',2)
        expected = counts.get(unit.get('typeId'))
        if expected is None:
            if 'mechPose' in unit:
                raise PlatformError('input-contract', 'Missing independent leg count for '+str(unit.get('typeId')), 1)
            continue
        pose = unit.get('mechPose')
        if (not isinstance(pose, dict) or set(pose) != {'forwardHeading','angularVelocity','reversing','legs'} or
                not number(pose.get('forwardHeading')) or not number(pose.get('angularVelocity')) or
                type(pose.get('reversing')) is not bool or not isinstance(pose.get('legs'), list) or
                len(pose['legs']) != expected):
            raise PlatformError('history-pose', 'Missing or invalid complete mech pose', 2)
        for index, leg in enumerate(pose['legs']):
            if (not isinstance(leg, dict) or set(leg) != {'index','anchor','foot','height','heading','phase'} or
                    type(leg.get('index')) is not int or leg['index'] != index or
                    not point(leg.get('anchor')) or not point(leg.get('foot')) or
                    not number(leg.get('height')) or not number(leg.get('heading')) or
                    leg.get('phase') not in ('PLANTED','WARMING_UP','LIFTING','SWINGING','LOWERING')):
                raise PlatformError('history-pose', 'Missing, duplicate or invalid mech leg', 2)


def validate_nautilus_state(unit,owner):
    def invalid(message):raise PlatformError('history-nautilus',message,2)
    def number(value):return type(value) in (int,float) and math.isfinite(value)
    energy=unit.get('energy')
    if (not isinstance(energy,dict) or set(energy)!={'current','maximum','recharging'} or
            not number(energy['current']) or not 0<=energy['current']<=6 or
            not number(energy['maximum']) or energy['maximum']!=6 or type(energy['recharging']) is not bool or
            energy['recharging'] and energy['current']>=6 or not energy['recharging'] and energy['current']<1 or
            unit.get('flightPose') is not None):invalid('Invalid energy or recharge lock')
    state=unit.get('unitActions')
    if unit.get('ownerPlayerId')!=owner:
        if state is not None:invalid('Enemy action state must remain private')
        return
    names=NAUTILUS_ACTIONS[unit['typeId']]
    if (not isinstance(state,dict) or set(state)!={'actions','automaticCooldown','queue','stockpile'} or
            not number(state['automaticCooldown']) or not 0<=state['automaticCooldown']<=60 or
            not isinstance(state['actions'],dict) or set(state['actions'])!=names):invalid('Invalid player action set')
    queue=state['queue'];stock=state['stockpile']
    if not isinstance(queue,list) or type(stock) is not int or not 0<=stock<=4:invalid('Invalid paid queue or stockpile')
    paid={NAVAL_AMMO:[],SCOUT_LAUNCH:[]}
    for item in queue:
        if (not isinstance(item,dict) or set(item)!={'name','progress','target'} or
                not isinstance(item['name'],str) or item['name'] not in paid or
                not number(item['progress']) or not 0<=item['progress']<1):
            invalid('Invalid paid queue item')
        target=item['target']
        if (item['name']==NAVAL_AMMO and target is not None or item['name']==SCOUT_LAUNCH and
                (not isinstance(target,dict) or set(target)!={'x','y'} or not all(number(v) for v in target.values()))):
            invalid('Invalid paid queue target')
        paid[item['name']].append(item)
    if stock+len(paid[NAVAL_AMMO])>4 or len(paid[SCOUT_LAUNCH])>1:invalid('Invalid paid queue limit')
    indexes=set()
    for name,action in state['actions'].items():
        if (not isinstance(action,dict) or set(action)!={'queueIndex','progress','cooldownRemaining','available'} or
                type(action['cooldownRemaining']) is not int or not 0<=action['cooldownRemaining']<=(29999 if name=='launchScoutBot' else 0) or
                type(action['available']) is not bool):invalid('Invalid action fields')
        index=action['queueIndex'];progress=action['progress']
        if index is None:
            if progress is not None:invalid('Unqueued progress')
        elif (type(index) is not int or not 0<=index<=len(queue) or index in indexes or
                not number(progress) or not 0<=progress<1):invalid('Invalid queued action')
        else:indexes.add(index)
        if name in paid and (bool(paid[name])!=(index is not None) or paid[name] and progress!=paid[name][0]['progress']):
            invalid('First paid action does not match its queue')
        has_room=stock+len(paid[NAVAL_AMMO])<4 if name==NAVAL_AMMO else index is None
        available=(unit.get('alive') is True and unit.get('constructionProgress',0)>=1 and unit.get('carriedBy') is None and
                   has_room and action['cooldownRemaining']==0)
        if action['available']!=available and not (name in ('dive',NAVAL_AMMO) and action['available'] is False):
            invalid('Invalid action availability')


def validate_bunker_state(unit, owner):
    def invalid(message):raise PlatformError('history-bunker',message,2)
    if unit.get('energy') is not None:invalid('Bunker cannot expose weapon energy')
    state=unit.get('unitActions')
    if unit.get('ownerPlayerId')!=owner:
        if state is not None:invalid('Enemy action controls must remain private')
        return
    name='deploy' if unit['typeId']=='mechBunker' else 'undeploy'
    if (not isinstance(state,dict) or set(state)!={'actions','automaticCooldown'} or state['automaticCooldown']!=0 or
            not isinstance(state['actions'],dict) or set(state['actions'])!={name}):invalid('Invalid finite bunker action state')
    action=state['actions'][name]
    if (not isinstance(action,dict) or set(action)!={'queueIndex','progress','cooldownRemaining','available'} or
            type(action['cooldownRemaining']) is not int or action['cooldownRemaining']!=0):invalid('Invalid bunker action fields')
    index=action['queueIndex'];progress=action['progress']
    if index is None:
        if progress is not None:invalid('Unqueued progress')
    elif type(index) is not int or index!=0 or type(progress) not in (float,int) or not 0<=progress<1:
        invalid('Invalid queued progress')
    available=(unit.get('alive') is True and unit.get('constructionProgress',0)>=1 and unit.get('carriedBy') is None and index is None)
    if type(action['available']) is not bool or action['available']!=available:invalid('Invalid bunker action availability')


def validate_history_action(records, row, intent, geometry=None, paired=False, end_sequence=None):
    """Bind a fixed intention to its existing exported call and owned object."""
    index=row['sequence']
    if not 0 < index < len(records)-1:
        raise PlatformError('history-action-boundary','Missing adjacent action observations')
    before,after=records[index-1],records[index+1]
    if (before.get('kind')!='observation' or before.get('phase')!='before-action' or
            after.get('kind')!='observation' or after.get('phase')!='after-action' or
            before.get('sequence')+1!=index or after.get('sequence')!=index+1):
        raise PlatformError('history-action-boundary','Action lacks its immediate before/after observations')
    left,right=before['sample'],after['sample']
    if (not left.get('worldId') or any(left.get(k)!=right.get(k) for k in
            ('worldId','stepIndex','simulationTime')) or
            any('generation' in r for r in (before,row,after)) and
            (type(row.get('generation')) is not int or row['generation']<1 or
             any(r.get('generation')!=row['generation'] for r in (before,after)))):
        raise PlatformError('history-action-boundary','World, generation or simulation boundary changed inside a call')
    actor=intent.get('actor','p1');identity=row.get('unitId');kind=intent['kind']
    if not isinstance(actor,str) or not actor:
        raise PlatformError('input-contract','Fixed actor must be a nonempty player identity',1)
    if row.get('actorPlayerId')!=actor or 'unitId' in intent and identity!=intent['unitId']:
        raise PlatformError('history-action-identity','Formal actor or unit differs from the fixed intention',2)
    for sample in (left,right):
        units=[u for u in sample.get('units',[]) if u.get('unitId')==identity]
        if (sample is right and not units and kind=='load' and intent.get('direction')=='INTO' and
                any(u.get('unitId')==row.get('targetUnitId') and identity in (u.get('transport') or {}).get('passengerIds',[])
                    for u in sample.get('units',[]))):
            continue
        if (len(units)!=1 or units[0].get('alive') is not True or
                kind!='select' and units[0].get('ownerPlayerId')!=actor):
            raise PlatformError('history-action-identity','Formal object is absent, ambiguous, dead or not owned',2)
    fields={}
    if kind=='unit-action':
        validate_unit_action_intent(intent, paired)
        old=next(u for u in left['units'] if u['unitId']==identity)
        new=next(u for u in right['units'] if u['unitId']==identity)
        name=intent['actionName']
        if old.get('typeId') == spider_platform.CHASSIS:
            spider_platform.validate_call(old, new, row, intent, input_footprint(geometry))
            return
        naval_ammo=name==NAVAL_AMMO and old.get('typeId') in NAUTILUS_ACTIONS
        if name in ('buildNuke','launchNuke','buildAntiNuke') and not naval_ammo:
            from nuclear_platform import validate_nuclear_call
            validate_nuclear_call(old,new,row,intent,input_footprint(geometry))
            return
        if name in ('addBlink','blink'):
            cancel=intent.get('cancelQueued',False);target=row.get('target');expected=intent.get('target')
            limits=input_footprint(geometry)
            matches=(target is None and expected is None or isinstance(target,dict) and isinstance(expected,dict) and
                     set(target)==set(expected)=={'x','y'} and all(type(target[k]) in (int,float) and
                     math.isfinite(target[k]) and abs(target[k]-expected[k])<=limits[k] for k in ('x','y')))
            first=(old.get('unitActions') or {});last=(new.get('unitActions') or {})
            before=first.get('queue',[]);after=last.get('queue',[])
            # The diagnostic records the clicked point, while Core queues single-precision positions.
            try:
                position=blink_target(target) if matches else None
            except OverflowError:
                matches=False
                position=None
            pending=dict(name=name,progress=0,target=position)
            if (row.get('actionName')!=name or row.get('cancelQueued') is not cancel or not matches or
                    any(old.get(k)!=new.get(k) for k in set(old)|set(new) if k!='unitActions') or
                    (cancel and (len(before)!=1 or before[0]['name']!=name or after) or
                    not cancel and (before or after!=[pending] or not first.get('actions',{}).get(name,{}).get('available')))):
                raise PlatformError('history-blink','Blink order or cancellation lacks the exact queue receipt',2)
            return
        if naval_ammo or name==SCOUT_LAUNCH:
            actual=row.get('target'); expected=intent.get('target')
            cancel=intent.get('cancelQueued',False);limits=input_footprint(geometry)
            matches=(actual is None and expected is None or isinstance(actual,dict) and isinstance(expected,dict) and
                     set(actual)==set(expected)=={'x','y'} and all(type(actual[k]) in (int,float) and math.isfinite(actual[k]) and
                         abs(actual[k]-expected[k])<=limits[k] for k in ('x','y')))
            before=old['unitActions']['queue']
            after=new['unitActions']['queue']
            indexes=[i for i,item in enumerate(before) if item['name']==name]
            expected_queue=(before[:indexes[-1]]+before[indexes[-1]+1:] if indexes else None) if cancel else [
                *before,dict(name=name,progress=0,target=actual)]
            if (row.get('actionName')!=name or row.get('cancelQueued') is not cancel or not matches or
                    any(old.get(k)!=new.get(k) for k in set(old)|set(new) if k!='unitActions') or
                    old['unitActions']['stockpile']!=new['unitActions']['stockpile'] or
                    not cancel and old['unitActions']['actions'].get(name,{}).get('available') is not True or
                    after!=expected_queue):
                raise PlatformError('history-action-fields','Paid action or cancellation differs from its exact queue receipt',2)
            return
        if row.get('actionName')!=intent['actionName'] or row.get('cancelQueued') is not False:
            raise PlatformError('history-action-fields','Normal unit action name or queue cancellation differs',2)
        old_actions=(old.get('unitActions') or {}).get('actions',{})
        new_actions=(new.get('unitActions') or {}).get('actions',{})
        name=intent['actionName']
        if (name not in old_actions or name not in new_actions or old_actions[name].get('available') is not True or
                old_actions[name].get('queueIndex') is not None or
                new_actions[name].get('queueIndex')!=sum(a.get('queueIndex') is not None for a in old_actions.values()) or
                new_actions[name].get('progress')!=0 or new_actions[name].get('available') is not False or
                any(old.get(k)!=new.get(k) for k in old if k!='unitActions') or
                old['unitActions']['automaticCooldown']!=new['unitActions']['automaticCooldown'] or
                set(old_actions)!=set(new_actions) or any(
                    old_actions[k]!=new_actions[k] for k in old_actions if k!=name) or
                old_actions[name].get('cooldownRemaining')!=new_actions[name].get('cooldownRemaining')):
            raise PlatformError('history-action-fields','Unit action must append its queue item without synchronous conversion or resource edits',2)
    if kind=='build' and 'typeId' in intent:fields['buildingTypeId']=intent['typeId']
    if 'upgradeId' in intent:fields['upgradeId']=intent['upgradeId']
    if 'targetUnitId' in intent:fields['targetUnitId']=intent['targetUnitId']
    if any(row.get(key)!=value for key,value in fields.items()):
        raise PlatformError('history-action-fields','Formal action parameters differ from the fixed intention',2)
    if kind=='load' and (intent.get('direction') not in ('INTO','UP') or row.get('direction')!=intent['direction']):
        raise PlatformError('history-action-fields','Load direction differs from fixed intention',2)
    if kind=='unload' and (type(intent.get('unloading')) is not bool or type(row.get('unloading')) is not bool or row['unloading']!=intent['unloading']):
        raise PlatformError('history-action-fields','Unload action differs from strict fixed boolean',2)
    if kind=='amphibious-flight':
        if type(intent.get('flying')) is not bool or type(row.get('flying')) is not bool or row['flying']!=intent['flying']:
            raise PlatformError('history-action-fields','Flight action differs from the fixed flying boolean',2)
        old=next(u for u in left['units'] if u['unitId']==identity)
        new=next(u for u in right['units'] if u['unitId']==identity)
        state_old,state_new=old.get('amphibiousJet'),new.get('amphibiousJet')
        if (old.get('typeId')!='amphibiousJet' or not isinstance(state_old,dict) or not isinstance(state_new,dict) or
                type(state_old.get('flyingIntent')) is not bool or state_old['flyingIntent']==intent['flying'] or
                type(state_new.get('flyingIntent')) is not bool or state_new['flyingIntent']!=intent['flying'] or
                set(state_old)!=set(state_new) or
                any(state_old[k]!=state_new[k] for k in state_old if k not in ('flyingIntent','movementType','attackRange','canDive')) or
                state_new.get('movementType')!=('WATER' if not intent['flying'] or old.get('height',0)<0 else 'AIR') or
                state_new.get('attackRange')!=(100 if state_new.get('movementType')=='WATER' else 170) or
                any(k not in old or k not in new or old[k]!=new[k] for k in ('height','position','moveTarget','tasks'))):
            raise PlatformError('history-action-fields','Flight intention must preserve physical state and the existing route',2)
    if kind=='submarine-depth':
        if type(intent.get('surface')) is not bool or type(row.get('surface')) is not bool or row['surface']!=intent['surface']:
            raise PlatformError('history-action-fields','Submarine action differs from the fixed surface boolean',2)
        old=next(u for u in left['units'] if u['unitId']==identity)
        new=next(u for u in right['units'] if u['unitId']==identity)
        state_old,state_new=old.get('submarine'),new.get('submarine')
        if (old.get('typeId')!='attackSubmarine' or not isinstance(state_old,dict) or not isinstance(state_new,dict) or
                type(state_old.get('surfaceIntent')) is not bool or state_old['surfaceIntent']==intent['surface'] or
                type(state_new.get('surfaceIntent')) is not bool or state_new['surfaceIntent']!=intent['surface'] or
                set(state_old)!=set(state_new) or
                any(state_old[k]!=state_new[k] for k in state_old if k!='surfaceIntent') or
                any(k not in old or k not in new or old[k]!=new[k] for k in ('height','position','moveTarget','tasks'))):
            raise PlatformError('history-action-fields','Depth intention must preserve physical state and the existing route',2)
    def same_point(actual,expected,limits=None):
        return all(isinstance(p,dict) and set(p)=={'x','y'} and all(
            type(p[k]) in (int,float) and math.isfinite(p[k]) for k in ('x','y'))
            for p in (actual,expected)) and all(abs(actual[k]-expected[k])<=(limits or dict(x=0,y=0))[k] for k in ('x','y'))
    if kind in ('build','move') and 'position' in intent and not same_point(row.get('target'),intent['position'],input_footprint(geometry)):
        raise PlatformError('history-action-fields','Formal destination differs from the fixed Session point',2)
    if kind=='move':
        if 'pathUnreachable' in intent and type(intent['pathUnreachable']) is not bool:
            raise PlatformError('input-contract','Expected strict unreachable-path boolean',1)
        unreachable = intent.get('pathUnreachable') is True
        nearest = intent.get('pathNearest')
        if 'pathNearest' in intent and (unreachable or not isinstance(nearest, dict) or
                set(nearest) != {'stoppedAt', 'distance'} or
                not same_point(nearest['stoppedAt'], nearest['stoppedAt']) or
                type(nearest['distance']) not in (int, float) or not math.isfinite(nearest['distance']) or
                nearest['distance'] <= 0):
            raise PlatformError('input-contract', 'Expected a fixed nearest stop pose and positive hull distance', 1)
        resolved, events = move_plan_observation(records, row, before, after, unreachable, end_sequence)
        unit = next(u for u in resolved['sample']['units'] if u['unitId'] == identity)
        if unreachable:
            if (unit.get('moveTarget') is not None or unit.get('tasks')!=[] or
                    any(sum(e.get('kind')==kind and e.get('unitId')==identity for e in events)!=1
                        for kind in ('movement-cancelled','path-unreachable'))):
                raise PlatformError('history-action-fields','Unreachable Move must cancel its route with explicit receipts',2)
        elif nearest is not None:
            stop = nearest['stoppedAt']
            if not same_point(unit.get('moveTarget'), stop) or same_point(stop, row.get('target')):
                raise PlatformError('history-action-fields', 'Nearest Move did not route to its declared stop', 2)
            def stopped(state):
                return (same_point(state.get('position'), stop) and state.get('moveTarget') is None and
                        state.get('pathPoints') == [] and state.get('tasks') == [] and state.get('speed') == 0 and
                        state.get('angularVelocity') == 0 and state.get('movementState') == 'idle')
            arrival_heading = None
            tail_steps = 0
            for observed in records:
                if observed['sequence'] < resolved['sequence']:
                    continue
                if (end_sequence is not None and observed['sequence'] > end_sequence or
                        observed.get('kind') in ('intent-end', 'closed') or
                        observed.get('kind') == 'action' and observed.get('unitId') == identity):
                    break
                if observed.get('kind') != 'observation' or observed.get('phase') != 'step':
                    continue
                sample = observed['sample']
                if sample.get('worldId') != resolved['sample']['worldId'] or observed.get('generation') != resolved.get('generation'):
                    raise PlatformError('move-plan-identity', 'Nearest Move changed its world or generation', 2)
                own = [event.get('kind') for event in sample.get('events', []) if event.get('unitId') == identity]
                if 'movement-nearest-reached' in own:
                    if arrival_heading is not None or own.count('movement-nearest-reached') != 1 or own.count('movement-arrived') != 1:
                        raise PlatformError('move-plan-outcome', 'Nearest Move has inconsistent arrival events', 2)
                    arrived = value_at(sample, 'units.'+identity)
                    expected = dict(originalTarget=row['target'], stoppedAt=stop, distance=nearest['distance'],
                                    stepIndex=sample['stepIndex'], group=False)
                    arrival_heading = arrived.get('heading')
                    if (arrived.get('moveArrival') != expected or not stopped(arrived) or
                            type(arrival_heading) not in (int, float) or not math.isfinite(arrival_heading)):
                        raise PlatformError('move-plan-outcome', 'Nearest Move did not stop with its declared arrival receipt', 2)
                elif arrival_heading is not None:
                    tail = value_at(sample, 'units.'+identity)
                    if not stopped(tail) or tail.get('heading') != arrival_heading or 'movement-arrived' in own:
                        raise PlatformError('move-plan-outcome', 'Nearest Move did not remain stopped after arrival', 2)
                    tail_steps += 1
            if tail_steps == 0:
                raise PlatformError('move-plan-outcome', 'Nearest Move needs an arrival and a stopped tail within the fixed intent', 2)
        elif not same_point(unit.get('moveTarget'),row.get('target')):
            raise PlatformError('history-action-fields','Move target did not exactly match the accepted formal destination',2)
    if kind=='attack':
        targets=[u for u in left.get('units',[]) if u.get('unitId')==row.get('targetUnitId')]
        # Flight/water bodies are drawn above their core ground position. The
        # runtime hit test binds the click to the exported target ID; an explicit
        # independent ground point keeps that separate coordinate check exact.
        fixed_position=intent.get('targetGroundPosition',intent.get('position'))
        if (len(targets)!=1 or targets[0].get('alive') is not True or targets[0].get('ownerPlayerId')==actor or
                fixed_position is not None and not same_point(targets[0].get('position'),fixed_position)):
            raise PlatformError('history-action-fields','Attack target differs from the fixed visible target/point',2)
    if kind in ('repair','reclaim'):
        targets=[u for u in left.get('units',[]) if u.get('unitId')==row.get('targetUnitId')]
        # Qualified normal bodies: tank and basic mech both have displayRadius 11.
        # Bind the click to those finite body shapes independently of the runtime hit test.
        point=intent.get('position');target=targets[0] if len(targets)==1 else {}
        body=target.get('position',{});footprint=input_footprint(geometry)
        radius={'c_tank':11, 'mechGun':11, 'builder':12}.get(target.get('typeId'))
        hit=(point is None or radius is not None and
             isinstance(point,dict) and set(point)=={'x','y'} and isinstance(body,dict) and set(body)=={'x','y'} and
             all(type(p[k]) in (int,float) and math.isfinite(p[k]) for p in (point,body) for k in ('x','y')) and
             math.hypot(max(0,abs(body['x']-point['x'])-footprint['x']),
                        max(0,abs(body['y']-point['y'])-footprint['y']))<=radius)
        if (len(targets)!=1 or targets[0].get('alive') is not True or targets[0].get('carriedBy') is not None or
                row.get('targetUnitId')==identity or kind=='reclaim' and targets[0].get('ownerPlayerId')!=actor or
                not hit):
            raise PlatformError('history-action-fields','Maintenance target differs from the fixed visible unit and point',2)
    if kind=='produce' and 'typeId' in intent:
        queues=[]
        for sample in (left,right):
            matches=[q for q in sample.get('factoryQueues',[]) if q.get('factoryId')==identity]
            if len(matches)!=1 or not isinstance(matches[0].get('items'),list):
                raise PlatformError('history-action-fields','Production lacks the uniquely bound factory queue',2)
            queues.append(matches[0]['items'])
        old,new=queues
        if (len(new)!=len(old)+1 or new[:-1]!=old or not isinstance(new[-1],dict) or
                new[-1].get('typeId')!=intent['typeId']):
            raise PlatformError('history-action-fields','Production did not append the fixed product to its FIFO',2)


