"""Shared client-intent judgments for session and real Windows input evidence."""
import argparse
from array import array as _uint_array
from collections import OrderedDict
import hashlib
import json
import math
import os
import re
from contextlib import ExitStack
from fnmatch import fnmatch
from pathlib import Path
import shutil
import subprocess
import struct
import sys
import time
import tempfile
import xml.etree.ElementTree as ET
import zlib
import spider_platform


class PlatformError(ValueError):
    def __init__(self, category, message, exit_code=3):
        super().__init__(message)
        self.category = category
        self.exit_code = exit_code


NAVAL_AMMO = 'buildAntiNuke'
SCOUT_LAUNCH = 'launchScoutBot'
NAUTILUS_ACTIONS = {'nautilusSubmarine': {'surface', NAVAL_AMMO},
                    'nautilusSubmarineSurface': {'dive', SCOUT_LAUNCH, NAVAL_AMMO},
                    'nautilusSubmarineLand': {SCOUT_LAUNCH, NAVAL_AMMO}}


def validate_unit_action_intent(intent, paired=False):
    name=intent.get('actionName');nuclear=name in ('buildNuke','launchNuke','buildAntiNuke');cancel=intent.get('cancelQueued',False)
    targeted=name in ('launchNuke','launchScoutBot','blink')
    keys={'intentId','kind','actionName','waitSteps'}
    if paired and isinstance(intent.get('coreActionId'), str) and intent['coreActionId']:
        keys.add('coreActionId')
    if (nuclear or targeted or name == 'addBlink' or name in spider_platform.CANCELLABLE) and 'cancelQueued' in intent:keys.add('cancelQueued')
    if targeted and cancel is False:keys.add('target')
    target=intent.get('target')
    if (set(intent)!=keys or type(cancel) is not bool or
            targeted and not cancel and (not isinstance(target,dict) or set(target)!={'x','y'} or
                any(type(v) not in (int,float) or not math.isfinite(v) for v in target.values())) or
            not isinstance(name,str) or not nuclear and not targeted and name not in (
                'afterBurn','cancelBurn','deploy','undeploy','surface','dive','addBlink',*spider_platform.ACTIONS) or
            type(intent.get('waitSteps')) is not int or not 0<=intent['waitSteps']<=600):
        raise PlatformError('input-contract','Expected a finite normal unit action and explicit bounded wait',1)


def validate_paired_schedule(plan):
    """Check the same finite core schedule that the normal scene menu consumes."""
    def require(condition, location):
        if not condition:
            raise PlatformError('input-contract', 'Paired core schedule differs: ' + location, 1)

    def point(value):
        return (isinstance(value, dict) and set(value) == {'x', 'y'} and
                all(type(v) in (int, float) and math.isfinite(v) for v in value.values()))

    fields = {
        'move': (('position', 'target'),), 'build': (('position', 'target'), ('typeId', 'buildingTypeId')),
        'attack': (('targetUnitId', 'targetUnitId'),), 'produce': (('typeId', 'productionTypeId'),),
        'upgrade': (('upgradeId', 'upgradeId'),), 'stop': (),
        'submarine-depth': (('surface', 'surface'),),
        'load': (('direction', 'direction'), ('targetUnitId', 'targetUnitId')),
        'unload': (('unloading', 'unloading'),),
        'unit-action': (('actionName', 'actionName'),),
    }
    actions = plan.get('actions')
    require(isinstance(actions, list), 'actions')
    by_id = {}
    for action in actions:
        require(isinstance(action, dict), 'action')
        identifier = action.get('actionId')
        require(isinstance(identifier, str) and identifier and identifier not in by_id, 'actionId')
        by_id[identifier] = action
    used, step = set(), 0
    for intent in plan['intents']:
        location = intent['intentId']
        kind = intent.get('kind')
        wait = intent.get('waitSteps', 0)
        require(type(wait) is int and 0 <= wait <= 600, location + '.waitSteps')
        if kind == 'select':
            require('coreActionId' not in intent, location + '.coreActionId')
        else:
            identifier = intent.get('coreActionId')
            require(kind in fields and isinstance(identifier, str) and identifier in by_id and identifier not in used,
                    location + '.coreActionId')
            action = by_id[identifier]
            used.add(identifier)
            require(action.get('kind') == kind and action.get('actor') == intent.get('actor', 'p1') and
                    type(action.get('atStep')) is int and action['atStep'] == step, location + '.schedule')
            for left, right in fields[kind]:
                first, second = intent.get(left), action.get(right)
                if left == 'position':
                    valid = point(first) and point(second)
                elif left in ('surface', 'unloading'):
                    valid = type(first) is bool and type(second) is bool
                else:
                    valid = isinstance(first, str) and bool(first) and isinstance(second, str)
                require(valid and first == second, location + '.' + left)
            if kind == 'load':
                require(intent['direction'] in ('INTO', 'UP'), location + '.direction')
            if kind == 'unit-action':
                validate_unit_action_intent(intent, paired=True)
                cancel = intent.get('cancelQueued', False)
                require(type(action.get('cancelQueued')) is bool and action['cancelQueued'] == cancel,
                        location + '.cancelQueued')
                first, second = intent.get('target'), action.get('target')
                require((first is None and second is None) or (point(first) and point(second) and first == second),
                        location + '.target')
        step += wait
    termination = plan.get('termination')
    steps = termination.get('steps') if isinstance(termination, dict) else None
    require(used == by_id.keys() and isinstance(steps, list) and len(steps) == step, 'coverage')


def value_at(sample, path):
    current = sample
    parts = path.split('.')
    if parts[0] == 'weapons':
        values = sample.get('weapons')
        if len(parts) < 4 or not isinstance(values, list):
            raise PlatformError('missing-field', 'Missing weapon observation: '+path)
        matches = [item for item in values if isinstance(item, dict) and
                   item.get('unitId') == parts[1] and item.get('weaponName') == parts[2]]
        if len(matches) != 1:
            raise PlatformError('missing-field', 'Missing or ambiguous named weapon: '+path)
        current = matches[0]
        parts = parts[3:]
    for depth, part in enumerate(parts):
        if isinstance(current, list):
            if parts[0] == 'projectiles' and depth == 1:
                if part.isascii() and part.isdecimal():
                    index = int(part)
                    if str(index) != part or index >= len(current):
                        raise PlatformError('missing-field', 'Missing projectile observation index: '+path)
                    current = current[index]
                    continue
                matches = [x for x in current if isinstance(x, dict) and x.get('token') == part]
                if len(matches) != 1:
                    raise PlatformError('missing-field', 'Missing or ambiguous projectile token: '+path)
                current = matches[0]
                continue
            matches = [x for x in current if isinstance(x, dict) and
                       (x.get('unitId') == part or x.get('factoryId') == part)]
            if len(matches) != 1:
                raise PlatformError('missing-field', 'Missing or ambiguous object: '+path)
            current = matches[0]
        elif isinstance(current, dict) and part in current:
            current = current[part]
        else:
            raise PlatformError('missing-field', 'Missing observed field: '+path)
    return current


def validate_intent_contract(intent,rule):
    assertions = rule.get('assertions')
    if (not isinstance(assertions, list) or not assertions or
            any(not isinstance(a, dict) or a.get('operator') not in ('equals', 'deltaEquals', 'equalsActionTarget') or
                not isinstance(a.get('path'), str) or not a['path'] or
                (a['operator'] != 'equalsActionTarget' and 'value' not in a) for a in assertions) or
            not intent.get('intentId') or intent.get('intentId') != rule.get('intentId') or
            not rule.get('actionType') or not rule.get('unitId') or type(rule.get('accepted')) is not bool):
        raise PlatformError('input-contract', 'Invalid or empty fixed intent contract', 1)


def input_footprint(geometry):
    if geometry is None:return dict(x=0,y=0)
    viewport=geometry['viewport']
    dimensions=[geometry['worldWidth'],geometry['worldHeight'],viewport['screenWidth'],viewport['screenHeight']]
    if (any(type(v) not in (int,float) or not math.isfinite(v) or v<=0 for v in dimensions) or
            (viewport['width'],viewport['height']) not in ((1200,800),(960,640)) or
            viewport['screenWidth']!=viewport['width'] or viewport['screenHeight']!=viewport['height']):
        raise PlatformError('input-geometry','Missing or unregistered fixed map/viewport geometry')
    if geometry.get('battlefieldFill', False):
        pixels_per_world=max(viewport['screenWidth']/geometry['worldWidth'],
                             viewport['screenHeight']/geometry['worldHeight'])
        return dict(x=1/pixels_per_world, y=1/pixels_per_world)
    scale=min(704/geometry['worldWidth'],512/geometry['worldHeight'])
    return dict(x=1/(scale*viewport['screenWidth']/960),y=1/(scale*viewport['screenHeight']/640))


def move_plan_observation(records, action, before, receipt, unreachable=False, end_sequence=None):
    unit_id = action['unitId']
    def controlled_unit(sample):
        units = [unit for unit in sample['units'] if unit.get('unitId') == unit_id]
        if len(units) != 1:
            raise PlatformError('move-plan-identity', 'Move lacks one controlled object in its observation', 2)
        return units[0]

    pending = controlled_unit(receipt['sample'])
    tasks = pending.get('tasks', [])
    events = action.get('result', {}).get('events', [])
    if pending.get('moveTarget') is not None or not tasks:
        return receipt, events

    previous = controlled_unit(before['sample'])
    if (not isinstance(tasks, list) or len(tasks) != 1 or not isinstance(tasks[0], dict) or
            tasks[0].get('kind') != 'move' or tasks[0].get('target') != action.get('target') or
            pending.get('pathPoints') != [] or not previous.get('position') or pending.get('position') != previous['position'] or
            events != []):
        raise PlatformError('move-plan-receipt', 'Move must record its exact pending task before any route or movement', 2)

    expected = ['movement-cancelled', 'path-unreachable'] if unreachable else ['movement-started']
    for row in records:
        if row['sequence'] <= receipt['sequence']:
            continue
        if (end_sequence is not None and row['sequence'] > end_sequence or
                row.get('kind') in ('intent-end', 'closed') or
                row.get('kind') == 'action' and row.get('unitId') == unit_id):
            break
        if row.get('kind') != 'observation' or row.get('phase') != 'step':
            continue
        sample = row['sample']
        if sample.get('worldId') != receipt['sample']['worldId'] or row.get('generation') != receipt.get('generation'):
            raise PlatformError('move-plan-identity', 'Move plan observation changed its world or generation', 2)
        own_events = [event for event in sample.get('events', []) if event.get('unitId') == unit_id]
        lifecycle = [event.get('kind') for event in own_events
                     if event.get('kind') in ('movement-started', 'movement-cancelled', 'path-unreachable')]
        unit = controlled_unit(sample)
        if unit.get('ownerPlayerId') != action.get('actorPlayerId') or unit.get('typeId') != pending.get('typeId'):
            raise PlatformError('move-plan-identity', 'Move plan changed its controlled object', 2)
        if lifecycle:
            if sorted(lifecycle) != expected:
                raise PlatformError('move-plan-outcome', 'Move plan lifecycle differs from the fixed intent', 2)
            return row, own_events
        if unit.get('moveTarget') is not None or unit.get('pathPoints') != [] or unit.get('tasks') != tasks:
            raise PlatformError('move-plan-outcome', 'Move changed its pending task without a plan outcome', 2)
    raise PlatformError('move-plan-outcome', 'Move lacks its plan outcome within the fixed intent', 2)


def compare_intent(records, intent, rule, after_sequence, geometry=None):
    validate_intent_contract(intent,rule)
    assertions=rule['assertions']
    actions = [r for r in records if r.get('sequence', -1) > after_sequence and
               r.get('kind') == 'action' and r.get('type') == rule['actionType']]
    if len(actions) != 1:
        raise PlatformError('action-identity', 'Expected exactly one matching formal action')
    action = actions[0]
    if action.get('unitId') != rule['unitId'] or action.get('actorPlayerId') != intent.get('actor', 'p1'):
        raise PlatformError('action-identity', 'Action owner or target differs from the fixed intent')
    if action.get('result', {}).get('accepted') is not rule['accepted']:
        raise PlatformError('action-result', 'Formal action result differs from the contract', 2)
    for key, expected in rule.get('actionFields', {}).items():
        if key not in action or action[key] != expected:
            raise PlatformError('action-fields', 'Formal action differs: '+key, 2)
    if rule.get('targetFromIntent') is True:
        limits = input_footprint(geometry)
        for axis in ('x', 'y'):
            actual, expected = action.get('target', {}).get(axis), intent.get('position', {}).get(axis)
            if any(type(v) not in (int, float) or not math.isfinite(v) for v in (actual, expected)):
                raise PlatformError('input-geometry', 'Finite fixed intent and formal target required')
            if abs(actual-expected) > limits[axis]:
                raise PlatformError('input-target', 'Formal target exceeds the approved input footprint: '+axis, 2)
    after = next((r for r in records if r.get('sequence', -1) > action['sequence'] and
                  r.get('kind') == 'observation' and r.get('phase') == 'after-action'), None)
    if after is None:
        raise PlatformError('missing-observation', 'Accepted action has no after-action observation')
    before = next((r for r in reversed(records) if r.get('sequence', -1) < action['sequence'] and
                   r.get('kind') == 'observation' and r.get('phase') == 'before-action'), None)
    if before is None:
        raise PlatformError('missing-observation', 'Formal action has no before-action observation')
    index = records.index(action)
    if (index == 0 or index + 1 >= len(records) or records[index - 1] is not before or
            records[index + 1] is not after or before['sequence'] <= after_sequence or
            before['sequence'] + 1 != action['sequence'] or after['sequence'] != action['sequence'] + 1):
        raise PlatformError('call-boundary', 'Before/action/after must belong to one uninterrupted client call')
    if before['sample'].get('worldId') != after['sample'].get('worldId') or not before['sample'].get('worldId'):
        raise PlatformError('world-identity', 'World changed across one client action')
    if any(before['sample'].get(key) != after['sample'].get(key) for key in ('stepIndex', 'simulationTime')):
        raise PlatformError('call-boundary', 'Simulation advanced inside the immediate client call')
    identity = rule.get('unitIdentity', {'ownerPlayerId': intent.get('actor', 'p1')})
    if not isinstance(identity, dict) or not identity or not identity.get('ownerPlayerId'):
        raise PlatformError('input-contract', 'The fixed controlled object needs an expected owner', 1)
    for sample in (before['sample'], after['sample']):
        unit = value_at(sample, 'units.'+rule['unitId'])
        if any(key not in unit or unit[key] != expected for key, expected in identity.items()):
            raise PlatformError('object-identity', 'Controlled object identity differs from the fixed contract', 2)
        if intent.get('kind') == 'attack':
            target_id = intent.get('targetUnitId')
            fixed_target = value_at(before['sample'], 'units.'+target_id)
            target_identity = rule.get('targetIdentity', {
                'ownerPlayerId': fixed_target.get('ownerPlayerId'), 'typeId': fixed_target.get('typeId')})
            if not isinstance(target_identity, dict) or not target_identity:
                raise PlatformError('input-contract', 'An attack needs an independent fixed target identity', 1)
            if action.get('targetUnitId') != target_id:
                raise PlatformError('object-identity', 'Attack target differs from the fixed intent', 2)
            target = value_at(sample, 'units.'+target_id)
            if (not target.get('typeId') or not target.get('ownerPlayerId') or target['ownerPlayerId'] == intent.get('actor', 'p1') or
                    any(key not in target or target[key] != expected for key, expected in target_identity.items()) or
                    type(target.get('health')) not in (int, float) or not math.isfinite(target['health']) or target['health'] <= 0):
                raise PlatformError('object-identity', 'Attack target is not the fixed living enemy', 2)
    move_path = 'units.' + rule['unitId'] + '.moveTarget'
    move_plan = after
    if intent.get('kind') == 'move' and rule['accepted'] and any(a['path'] == move_path for a in assertions):
        move_plan, _ = move_plan_observation(records, action, before, after, intent.get('pathUnreachable') is True)
    for assertion in assertions:
        observed = move_plan if assertion['path'] == move_path else after
        current = value_at(observed['sample'], assertion['path'])
        expected = assertion.get('value')
        if assertion['operator'] == 'equalsActionTarget':
            if not isinstance(action.get('target'), dict):
                raise PlatformError('missing-field', 'Formal action target is unavailable')
            expected = action['target']
        if assertion['operator'] == 'deltaEquals':
            previous = value_at(before['sample'], assertion['path'])
            if type(current) not in (int, float) or type(previous) not in (int, float):
                raise PlatformError('missing-field', 'Delta requires numeric observations')
            current -= previous
        if current != expected:
            raise PlatformError('assertion-failed', 'Postcondition differs: '+assertion['path'], 2)
    judgment = dict(exitCode=0, actionId=action['result']['actionId'], actionSequence=action['sequence'],
                    sampleSequence=after['sequence'])
    if move_plan is not after:
        judgment['movePlanSampleSequence'] = move_plan['sequence']
    if 'tail' in rule:
        tail = rule['tail']
        count = tail.get('samples')
        if type(count) is not int or count <= 0 or not tail.get('assertions'):
            raise PlatformError('input-contract', 'A stable tail needs a positive fixed count and assertions', 1)
        samples = [row for row in records if row.get('kind') == 'observation' and
                   row.get('phase') == 'step' and row['sequence'] > after['sequence']]
        if len(samples) < count:
            raise PlatformError('missing-tail', 'Missing the fixed number of post-command samples')
        samples = samples[-count:]
        for assertion in tail['assertions']:
            values = [value_at(row['sample'], assertion['path']) for row in samples]
            operator = assertion.get('operator')
            if operator == 'stable':
                passed = all(value == values[0] for value in values)
            elif operator == 'equals' and 'value' in assertion:
                passed = all(value == assertion['value'] for value in values)
            elif operator == 'lessThan' and 'value' in assertion:
                bound = assertion['value']
                if type(bound) not in (int, float) or not math.isfinite(bound):
                    raise PlatformError('input-contract', 'lessThan needs a finite numeric bound', 1)
                passed = all(type(value) in (int, float) and math.isfinite(value) and value < bound for value in values)
            else:
                raise PlatformError('input-contract', 'Unknown stable tail assertion', 1)
            if not passed:
                raise PlatformError('tail-assertion', 'Post-command tail differs: '+assertion['path'], 2)
        judgment['tailSampleSequences'] = [row['sequence'] for row in samples]
    if 'weaponBirths' in rule:
        expected = rule['weaponBirths']
        if (not isinstance(expected, list) or not expected or any(
                not isinstance(item, dict) or set(item) != {'unitId', 'weaponName', 'targetUnitId', 'minimumOccurrences'} or
                any(not isinstance(item[key], str) or not item[key] for key in ('unitId', 'weaponName', 'targetUnitId')) or
                type(item['minimumOccurrences']) is not int or item['minimumOccurrences'] <= 0 for item in expected)):
            raise PlatformError('input-contract', 'Expected fixed named weapon birth identities and positive counts', 1)
        identities = [(item['unitId'], item['weaponName'], item['targetUnitId']) for item in expected]
        if len(set(identities)) != len(identities):
            raise PlatformError('input-contract', 'Duplicate named weapon birth expectation', 1)
        births = []
        for row in records:
            if row.get('kind') != 'observation' or row.get('phase') != 'step' or row['sequence'] <= after['sequence']:
                continue
            events = row['sample'].get('projectileEvents')
            if not isinstance(events, list) or any(not isinstance(event, dict) for event in events):
                raise PlatformError('missing-field', 'Named firing needs actual projectile event observations')
            for event in events:
                if event.get('kind') != 'born':
                    continue
                if type(event.get('occurrences')) is not int or event['occurrences'] <= 0:
                    raise PlatformError('missing-field', 'Birth occurrence count must be a positive integer')
                births.append((row['sequence'], event))
        observed = []
        for item in expected:
            matching = [(sequence, event) for sequence, event in births if
                (event.get('sourceUnitId'), event.get('sourceWeaponName'), event.get('targetUnitId')) ==
                (item['unitId'], item['weaponName'], item['targetUnitId'])]
            count = sum(event['occurrences'] for _, event in matching)
            if count < item['minimumOccurrences']:
                raise PlatformError('weapon-births', 'Missing actual named weapon births: '+item['unitId']+'/'+item['weaponName'], 2)
            observed.append(dict(item, observedOccurrences=count, sampleSequences=[sequence for sequence, _ in matching]))
        judgment['weaponBirths'] = observed
    if 'created' in rule:
        expected = rule['created']
        creations = [(row, event) for row in records if row.get('kind') == 'observation' and
                     row.get('phase') == 'step' and row['sequence'] > action['sequence']
                     for event in row['sample'].get('events', []) if event.get('kind') == expected['event']]
        if len(creations) != 1:
            raise PlatformError('missing-creation', 'Expected one fresh creation event in the fixed intent interval')
        row, event = creations[0]
        identity = event.get('unitId')
        if (not identity or any(unit.get('unitId') == identity for unit in before['sample']['units']) or
                row['sample'].get('worldId') != before['sample']['worldId']):
            raise PlatformError('creation-identity', 'Created object is old, unknown, or from a different world')
        unit = value_at(row['sample'], 'units.'+identity)
        for key in ('typeId', 'position', 'constructionProgress'):
            if key in expected and (key not in unit or unit[key] != expected[key]):
                raise PlatformError('creation-postcondition', 'New object differs: '+key, 2)
        if unit.get('ownerPlayerId') != intent.get('actor', 'p1'):
            raise PlatformError('creation-postcondition', 'New object has a different owner', 2)
        judgment.update(createdUnitId=identity, creationSampleSequence=row['sequence'])
    return judgment


def compare_resource_images(records, expectation):
    fields = {'providerId', 'frameWidth', 'frameHeight', 'totalFrames', 'pixelWidth', 'pixelHeight', 'bound'}
    if not isinstance(expectation, dict) or set(expectation) != {'packOrder', 'resources'}:
        raise PlatformError('input-contract', 'Expected fixed resource pack order and image assertions', 1)
    order, images = expectation['packOrder'], expectation['resources']
    if (not isinstance(order, list) or not order or any(not isinstance(item, str) or not item for item in order) or
            len(set(order)) != len(order) or order[-1] != 'reforge:base' or not isinstance(images, dict) or not images):
        raise PlatformError('input-contract', 'Expected nonempty unique pack order ending in base and image assertions', 1)
    for address, image in images.items():
        if (not isinstance(address, str) or not address or not isinstance(image, dict) or set(image) != fields or
                image['providerId'] not in order or type(image['bound']) is not bool or
                any(type(image[key]) is not int or image[key] <= 0 for key in fields - {'providerId', 'bound'})):
            raise PlatformError('input-contract', 'Invalid fixed resource image assertion: '+str(address), 1)
    ready = [row for row in records if row.get('kind') == 'visual-assets-ready']
    if len(ready) != 1 or not isinstance(ready[0].get('resourceStack'), dict):
        raise PlatformError('resource-preparation', 'Expected exactly one prepared resource stack')
    stack = ready[0]['resourceStack']
    if stack.get('packOrder') != order or not isinstance(stack.get('resources'), dict):
        raise PlatformError('resource-order', 'Prepared priority differs from the fixed contract', 2)
    for address, expected in images.items():
        actual = stack['resources'].get(address)
        if not isinstance(actual, dict) or any(type(actual.get(key)) is not type(value) or actual.get(key) != value for key, value in expected.items()):
            raise PlatformError('resource-image', 'Prepared provider or layout differs: '+address, 2)
    return dict(packOrder=order, checkedResources=len(images), boundary='Prepared bindings; no GL or original-game equivalence claim')


def compare_resource_sounds(records, expected):
    legacy = isinstance(expected, dict) and set(expected) == {'eventId', 'resourceId', 'providerId', 'minimumRequests'}
    weighted = isinstance(expected, dict) and set(expected) == {'eventId', 'events', 'minimumRequests'}
    if (not (legacy or weighted) or not isinstance(expected.get('eventId'), str) or not expected['eventId'] or
            type(expected.get('minimumRequests')) is not int or not 1 <= expected['minimumRequests'] <= 600):
        raise PlatformError('input-contract', 'Expected fixed sound mappings and bounded minimum requests', 1)
    if legacy:
        if any(not isinstance(expected[key], str) or not expected[key] for key in ('resourceId', 'providerId')):
            raise PlatformError('input-contract', 'Invalid single sound mapping', 1)
        permitted = {expected['resourceId']}
    else:
        tables = expected['events']
        if not isinstance(tables, dict) or expected['eventId'] not in tables:
            raise PlatformError('input-contract', 'Missing weighted event contract', 1)
        for event_id, table in tables.items():
            if (not isinstance(event_id, str) or not event_id or not isinstance(table, dict) or
                    set(table) != {'providerId', 'totalWeight', 'candidates'} or
                    not isinstance(table['providerId'], str) or not table['providerId'] or
                    type(table['totalWeight']) is not int or not 0 < table['totalWeight'] <= 9223372036854775807 or
                    not isinstance(table['candidates'], list) or not table['candidates']):
                raise PlatformError('input-contract', 'Invalid weighted table contract', 1)
            for candidate in table['candidates']:
                if (not isinstance(candidate, dict) or set(candidate) != {'sound', 'weight', 'providerId'} or
                        any(not isinstance(candidate[key], str) or not candidate[key] for key in ('sound', 'providerId')) or
                        type(candidate['weight']) is not int or not 1 <= candidate['weight'] <= 2147483647):
                    raise PlatformError('input-contract', 'Invalid weighted candidate contract', 1)
            if sum(candidate['weight'] for candidate in table['candidates']) != table['totalWeight']:
                raise PlatformError('input-contract', 'Inconsistent weighted contract total', 1)
        permitted = {candidate['sound'] for candidate in tables[expected['eventId']]['candidates']}
    ready = [row for row in records if row.get('kind') == 'visual-assets-ready']
    backend = [row for row in records if row.get('kind') == 'sound-backend-ready']
    if (len(ready) != 1 or not isinstance(ready[0].get('soundStack'), dict) or len(backend) != 1 or
            backend[0].get('backend') != 'device-free'):
        raise PlatformError('sound-preparation', 'Expected one sound stack and explicit device-free backend')
    stack = ready[0]['soundStack']
    resources = stack.get('resources', {})
    if legacy:
        mapping = stack.get('events', {}).get(expected['eventId'])
        if (not isinstance(mapping, dict) or mapping.get('sound') != expected['resourceId'] or
                mapping.get('providerId') != expected['providerId']):
            raise PlatformError('sound-mapping', 'Sound mapping differs from the fixed contract', 2)
    else:
        for event_id, table in tables.items():
            mapping = stack.get('events', {}).get(event_id)
            if (not isinstance(mapping, dict) or any(mapping.get(key) != value for key, value in table.items()) or
                    type(mapping.get('totalWeight')) is not int or any(
                        type(candidate.get('weight')) is not int for candidate in mapping.get('candidates', []))):
                raise PlatformError('sound-mapping', 'Weighted event table differs: '+event_id, 2)
            if any(not isinstance(resources.get(candidate['sound']), dict) for candidate in table['candidates']):
                raise PlatformError('sound-mapping', 'Weighted table contains an unbound candidate', 2)
    if any(not isinstance(resources.get(address), dict) for address in permitted):
        raise PlatformError('sound-mapping', 'Sound resource is not bound', 2)
    requests = [row for row in records if row.get('kind') == 'sound-play-requested']
    if (len(requests) < expected['minimumRequests'] or
            any(row.get('kind') == 'sound-play-failed' for row in records)):
        raise PlatformError('sound-output', 'Missing authorized playback request or backend failure', 2)
    loads = []
    playback = backend + requests
    world_has_generation = False
    world_bad_generation = set()
    for row in records:
        kind = row.get('kind')
        if kind == 'load-ready':
            loads.append(row)
        elif kind in ('observation', 'action', 'closed'):
            if 'generation' in row:
                world_has_generation = True
                world_bad_generation.add(row.get('generation'))
            else:
                world_bad_generation.add(None)
    # Older producers labelled the prepared assets but not playback or world records.
    generation_rows = loads + ready
    check_world = world_has_generation or any('generation' in row for row in playback)
    if check_world:
        generation_rows += playback
    if check_world or any('generation' in row for row in generation_rows):
        generation = ready[0].get('generation')
        if (len(loads) != 1 or type(generation) is not int or generation < 1 or
                any(type(row.get('generation')) is not int or row['generation'] != generation for row in generation_rows) or
                (check_world and world_bad_generation - {generation})):
            raise PlatformError('sound-generation', 'Playback and preparation must match the loaded generation', 2)
    frames = set()
    allowed = {'sequence', 'kind', 'generation', 'eventId', 'resourceId', 'path', 'sha256', 'volume', 'pitch', 'pan',
               'step', 'serial', 'frame', 'voice'}
    for row in requests:
        resource = resources.get(row.get('resourceId'), {})
        if (set(row) - allowed or row.get('eventId') != expected['eventId'] or row.get('resourceId') not in permitted or
                any(row.get(key) != resource.get(key) or not isinstance(row.get(key), str) for key in ('path', 'sha256')) or
                any(type(row.get(key)) not in (float, int) for key in ('volume', 'pitch', 'pan')) or
                not 0 < row['volume'] <= struct.unpack('!f', struct.pack('!f', .3))[0] or
                not struct.unpack('!f', struct.pack('!f', .93))[0] <= row['pitch'] <= struct.unpack('!f', struct.pack('!f', 1.07))[0] or row['pan'] != 0 or
                any(type(row.get(key)) is not int or row[key] < 0 for key in ('step', 'serial', 'frame', 'voice'))):
            raise PlatformError('sound-request', 'Unbound, unauthorized or invalid sound request', 2)
        identity = (row['frame'], row['path'])
        if identity in frames:
            raise PlatformError('sound-deduplication', 'One sound object was requested twice in the same outer frame', 2)
        frames.add(identity)
    result = dict(requests=len(requests), eventId=expected['eventId'],
                  selectedResources=sorted({row['resourceId'] for row in requests}),
                  boundary='Device-free requests only; finite choices do not establish distribution or device output')
    if legacy: result['resourceId'] = expected['resourceId']
    return result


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


def validate_production_history(records, policy):
    """Match declared completion order against fresh simulation events."""
    declarations={'unit-produced':'productionOrder','upgrade-completed':'completedUpgradeTypes'}
    actual={kind:[] for kind in declarations}
    seen={kind:set() for kind in declarations}
    for name in declarations.values():
        if name in policy and (not isinstance(policy[name],list) or
                any(not isinstance(t,str) or not t for t in policy[name])):
            raise PlatformError('input-contract','Completion order requires fixed unit type lists',1)
    for row in records:
        if row.get('kind')!='observation' or row.get('phase')!='step':continue
        sample=row['sample']
        for event in sample.get('events',[]):
            kind=event.get('kind')
            if kind not in declarations or declarations[kind] not in policy:continue
            matches=[u for u in sample.get('units',[]) if u.get('unitId')==event.get('unitId')]
            if len(matches)!=1:
                raise PlatformError('history-production','Completion lacks a unique observed unit',2)
            unit=matches[0]
            if unit.get('ownerPlayerId')!=policy.get('ownerPlayerId','p1'):continue
            identity=unit['unitId']
            if identity in seen[kind]:
                raise PlatformError('history-production','Repeated completion event for one unit',2)
            seen[kind].add(identity);actual[kind].append(unit.get('typeId'))
    for kind,name in declarations.items():
        if name in policy and actual[kind]!=policy[name]:
            raise PlatformError('history-production','Missing or reordered completion: '+name,2)


SPIDER_LAUNCH_SOURCES = {
    'SPIDER_LIGHTNING': ('modularSpider_lightning', '1'),
    'INTERCEPTOR': ('modularSpider_antinuke', 'silo'),
}


def validate_launch_appearance(shot, units, verified_attachment_birth=None, pairs=ORIGINAL_AFTERBURN_PAIR):
    beam=shot.get('beam')
    visible_source=beam.get('visibleSourceUnitId') if isinstance(beam,dict) else None
    source=units.get(shot.get('sourceUnitId') or visible_source,{}) if isinstance(visible_source,(str,type(None))) else {}
    source_type=source.get('typeId')
    normal_form=next((normal for normal,boosted in pairs.items() if source_type in (normal,boosted)),None)
    weapon=shot.get('sourceWeaponName')
    style=shot.get('appearance','STANDARD')
    expected={'attackSubmarine':('SUBMARINE_MISSILE','SUBMARINE_TORPEDO'),
              'amphibiousJet':('AMPHIBIOUS_LIGHTNING',),'modularSpider_lightning':('SPIDER_LIGHTNING',),
              'nukeLauncherC':('NUCLEAR',),'modularSpider':('NUCLEAR',),
              'antiNukeLauncherC':('INTERCEPTOR',),'modularSpider_antinuke':('INTERCEPTOR',),
              'mechFlame':('MECH_FLAME',)}.get(source.get('typeId'),('STANDARD',))
    if normal_form is not None:
        expected = ('AA_BEAM',)
    if verified_attachment_birth is not None:
        verified_style, verified_source = verified_attachment_birth
        disclosed = shot.get('sourceUnitId'), weapon
        if disclosed not in (verified_source, (None, None)):
            raise PlatformError('history-projectile','Spider projectile changed its verified launch source or weapon',2)
        expected = (verified_style,)
        weapon = verified_source[1]
    elif source.get('typeId') == 'modularSpider_antinuke' and 'kind' in shot and weapon != 'silo':
        raise PlatformError('history-projectile','Spider interceptor requires its own launch mount',2)
    if source.get('typeId') in NAUTILUS_ACTIONS:
        expected={'botTurret':('SCOUT_PAYLOAD',),'antiNuke':('INTERCEPTOR',)}.get(shot.get('sourceWeaponName'),expected)
    bomber_appearances = {'1': 'BOMBER_BOMB', '2': 'BOMBER_DEPTH_CHARGE'}
    if source.get('typeId') == 'bomber':
        expected = (bomber_appearances.get(shot.get('sourceWeaponName')),) if 'kind' in shot else tuple(bomber_appearances.values())
    lightning_weapons = {'AMPHIBIOUS_LIGHTNING': ('left', 'right'), 'SPIDER_LIGHTNING': ('1',)}
    if (style not in ('STANDARD','SUBMARINE_MISSILE','SUBMARINE_TORPEDO','AA_BEAM','NUCLEAR',
                     *lightning_weapons,
                     'INTERCEPTOR','SCOUT_PAYLOAD','MECH_FLAME', *bomber_appearances.values()) or
            (source or verified_attachment_birth is not None) and style not in expected):
        raise PlatformError('history-projectile','Invalid native launch appearance or source',2)
    if style=='MECH_FLAME' and 'kind' in shot and (
            source and shot.get('sourceWeaponName') not in ('2','3') or shot.get('targetUnitId') is not None):
        raise PlatformError('history-projectile','Flame launch has no homing unit reference and uses a side nozzle',2)
    line=shot.get('lightning')
    if style in lightning_weapons:
        def finite(value):return type(value) in (int,float) and math.isfinite(value)
        if (not isinstance(line,dict) or set(line)!={'end','endHeight'} or
                not isinstance(line.get('end'),dict) or set(line['end'])!={'x','y'} or
                any(not finite(v) for v in line['end'].values()) or not finite(line['endHeight']) or
                ('kind' in shot or source) and weapon not in lightning_weapons[style] or
                any(shot.get(k) is not None for k in ('ground','missile','ballistic','areaExpansion'))):
            raise PlatformError('history-projectile','Missing or invalid native lightning geometry',2)
    elif line is not None:
        raise PlatformError('history-projectile','Lightning geometry on an unsupported launch appearance',2)
    if style=='AA_BEAM':
        if 'kind' not in shot and 'sourceUnitId' in shot:
            raise PlatformError('history-aa-beam','Active beam source must be part of its published resource',2)
        def finite(value):return type(value) in (int,float) and math.isfinite(value)
        expected_resource = None if normal_form in (None, 'aaBeamGunship') else normal_form
        if (not isinstance(beam,dict) or set(beam)-{'resourceUnitType','visibleSourceUnitId'}!={'end','endHeight','textureOffset'} or
                beam.get('resourceUnitType') != expected_resource or
                'resourceUnitType' in beam and expected_resource is None or
                'visibleSourceUnitId' in beam and ('kind' in shot or not isinstance(visible_source,str) or expected_resource is None) or
                not isinstance(beam.get('end'),dict) or set(beam['end'])!={'x','y'} or
                any(not finite(v) for v in beam['end'].values()) or not finite(beam.get('endHeight')) or
                not finite(beam.get('textureOffset')) or beam['textureOffset']<0 or
                'kind' in shot and source and shot.get('sourceWeaponName')!='1' or
                any(shot.get(k) is not None for k in ('ground','missile','ballistic','areaExpansion','lightning'))):
            raise PlatformError('history-aa-beam','Missing or invalid authorized beam geometry',2)
        if 'kind' in shot and shot['kind'] not in ('born','rearmed','impact','expired','target-ended'):
            raise PlatformError('history-aa-beam','Unknown beam lifecycle event',2)
    elif beam is not None:
        raise PlatformError('history-aa-beam','Beam geometry on an unsupported launch appearance',2)
    return style


def validate_unit_action_history(records, policy, starting_units=()):
    """Independent finite AA command/step protocol, using the fixed normal one-tick schedule."""
    def f32(value):return struct.unpack('<f',struct.pack('<f',value))[0]
    owner=policy.get('ownerPlayerId','p1')
    pairs=afterburn_pairs(policy)
    form_pairs={form:(normal,boosted) for normal,boosted in pairs.items() for form in (normal,boosted)}
    starts={unit['unitId']:unit['type'] for unit in starting_units if unit['type'] in form_pairs}
    previous={};pending={};ends={};automatic={};clock=0
    for row in records:
        if row.get('kind')=='action' and row.get('type')=='UnitAction':
            pending.setdefault(row['unitId'],[]).append(row['actionName'])
        if row.get('kind')!='observation':continue
        sample=row['sample'];step=row.get('phase')=='step'
        if step:clock=int(f32(f32(clock)+f32(16.666666)))
        expected_events=[]
        for unit in sample.get('units',[]):
            identity=unit['unitId']
            old=previous.get(identity)
            starting_type=starts.get(identity,unit.get('typeId'))
            if unit.get('ownerPlayerId')!=owner or not old and starting_type not in form_pairs:
                continue
            normal,boosted=form_pairs[old['typeId'] if old else starting_type]
            form=old['typeId'] if old else starts.get(identity,normal)
            timer=automatic.get(identity,0)
            queue=pending.setdefault(identity,[])
            if step and old and unit.get('alive') is True:
                name=queue.pop(0) if queue else None
                if name is not None:
                    form=boosted if name=='afterBurn' else normal
                    if name=='afterBurn':ends[identity]=clock+25000
                    expected_events.append((identity,'unit-action-completed'))
                if form==boosted:
                    timer=max(0,timer-1)
                    # Energy updates before ordinary actions; base afterBurn then sets 6.
                    energy=old['energy'];empty=(old['typeId']==boosted and
                        energy['recharging'] is False and f32(f32(energy['current'])+f32(-.02))<=0)
                    if timer==0 and empty:
                        form=normal;timer=60
                        expected_events.append((identity,'unit-action-automatic'))
            if unit['typeId']!=form:
                raise PlatformError('history-unit-action','Unit form changed outside its normal queue or empty-energy trigger',2)
            state=unit['unitActions'];action=state['actions']['afterBurn']
            if action['cooldownRemaining']!=max(0,ends.get(identity,clock)-clock) or state['automaticCooldown']!=timer:
                raise PlatformError('history-unit-action','Action cooldown differs from accepted commands and the independent clock',2)
            automatic[identity]=timer
            previous[identity]=unit
        if step:
            actual=sorted((e.get('unitId'),e.get('kind')) for e in sample.get('events',[])
                          if e.get('kind') in ('unit-action-completed','unit-action-automatic'))
            if sorted(expected_events)!=actual:
                raise PlatformError('history-unit-action','Missing, extra or wrong unit action completion event',2)
    if any(pending.values()):raise PlatformError('history-unit-action','Normal action queue is unfinished',2)


def validate_bunker_history(records, policy):
    """Replay accepted commands with the fixed binary32 167/101-step queue contract."""
    def f32(value):return struct.unpack('<f',struct.pack('<f',value))[0]
    previous={};pending={};owner=policy.get('ownerPlayerId','p1')
    def fail(message):raise PlatformError('history-bunker',message,2)
    for row in records:
        if row.get('kind')=='action' and row.get('type')=='UnitAction':
            identity=row['unitId'];name=row.get('actionName')
            old=previous.get(identity)
            if (old is None or name!=('deploy' if old['typeId']=='mechBunker' else 'undeploy') or
                    identity in pending or row.get('cancelQueued') is not False):fail('Invalid accepted bunker command')
            pending[identity]=(name,0.0)
        if row.get('kind')!='observation':continue
        sample=row['sample'];step=row.get('phase')=='step';expected=[]
        for unit in sample.get('units',[]):
            if unit.get('ownerPlayerId')!=owner or unit.get('typeId') not in ('mechBunker','mechBunkerDeployed'):continue
            identity=unit['unitId'];old=previous.get(identity);form=old['typeId'] if old else unit['typeId']
            if step and identity in pending:
                name,progress=pending[identity];progress=f32(progress+f32(.006 if name=='deploy' else .010))
                if progress>=1:
                    form='mechBunkerDeployed' if name=='deploy' else 'mechBunker'
                    del pending[identity];expected.append((identity,'unit-action-completed'))
                else:pending[identity]=(name,progress)
            if form!=unit['typeId']:fail('Premature, missing or unsupported bunker conversion')
            state=unit['unitActions'];name='deploy' if form=='mechBunker' else 'undeploy';action=state['actions'][name]
            queue=pending.get(identity)
            if queue is None:
                if action['queueIndex'] is not None or action['progress'] is not None:fail('Undeclared bunker queue')
            elif action['queueIndex']!=0 or f32(action['progress'])!=queue[1]:fail('Bunker queue differs from fixed schedule')
            previous[identity]=unit
        if step:
            actual=sorted((e.get('unitId'),e.get('kind')) for e in sample.get('events',[])
                          if e.get('kind') in ('unit-action-completed','unit-action-automatic'))
            if actual!=sorted(expected):fail('Missing, extra or wrong bunker action completion event')
    if pending:fail('Bunker action queue is unfinished')


def validate_nautilus_history(records,policy):
    """Independent finite action queue and fixed-map water predicates for all intermediate samples."""
    def fail(message):raise PlatformError('history-nautilus-transition',message,2)
    def f32(value):return struct.unpack('f',struct.pack('f',value))[0]
    terrain=policy['nautilusTerrain']
    if (not isinstance(terrain,dict) or set(terrain)!={'width','height','tileWidth','tileHeight','waterCells'} or
            any(type(terrain[k]) is not int or terrain[k]<=0 for k in ('width','height','tileWidth','tileHeight')) or
            not isinstance(terrain['waterCells'],list) or len(set(terrain['waterCells']))!=len(terrain['waterCells']) or
            any(type(i) is not int or not 0<=i<terrain['width']*terrain['height'] for i in terrain['waterCells'])):
        raise PlatformError('input-contract','Invalid fixed Nautilus water cells',1)
    water=set(terrain['waterCells']);states={};owner=policy.get('ownerPlayerId','p1')
    forms={'nautilusSubmarine','nautilusSubmarineSurface','nautilusSubmarineLand'}
    for row in records:
        if row.get('kind')=='action' and row.get('type')=='UnitAction' and row.get('unitId') in states:
            state=states[row['unitId']];name=row.get('actionName')
            if (row.get('actorPlayerId')!=owner or row.get('result',{}).get('accepted') is not True or
                    name!={'nautilusSubmarine':'surface','nautilusSubmarineSurface':'dive'}.get(state['form']) or
                    row.get('cancelQueued') is not False or state['pending'] is not None):fail('Action does not bind the exposed empty queue')
            state.update(pending=name,progress=0)
        if row.get('kind')!='observation':continue
        sample=row['sample'];expected=[]
        for unit in sample.get('units',[]):
            if unit.get('ownerPlayerId')!=owner or unit.get('typeId') not in forms and unit.get('unitId') not in states:continue
            if unit.get('typeId') not in forms:fail('Known mother changed to an unsupported form')
            identity=unit['unitId'];first=identity not in states
            state=states.setdefault(identity,dict(form=unit['typeId'],timer=0,pending=None,progress=0))
            if not first and row.get('phase')=='step' and unit.get('alive') is True and unit.get('constructionProgress')==1:
                name=state['pending']
                if name:
                    state['progress']=f32(state['progress']+(2000 if name=='surface' else f32(f32(1/270)*2)))
                    if state['progress']>=1:
                        state.update(form='nautilusSubmarineSurface' if name=='surface' else 'nautilusSubmarine',pending=None,progress=0)
                        expected.append((identity,'unit-action-completed'))
                state['timer']=max(0,state['timer']-1)
                x=int(f32(unit['position']['x'])/terrain['tileWidth']);y=int(f32(unit['position']['y'])/terrain['tileHeight'])
                if not 0<=x<terrain['width'] or not 0<=y<terrain['height']:fail('Position outside fixed water grid')
                wet=y*terrain['width']+x in water
                if state['timer']==0 and (not wet or state['form']=='nautilusSubmarineLand'):
                    state.update(form='nautilusSubmarineSurface' if wet else 'nautilusSubmarineLand',timer=60,pending=None,progress=0)
                    expected.append((identity,'unit-action-automatic'))
            if unit['typeId']!=state['form']:fail('Form differs from accepted queue and fixed terrain')
            actions=unit.get('unitActions') or {}
            if actions.get('automaticCooldown')!=state['timer']:fail('Automatic clock differs')
            names=NAUTILUS_ACTIONS[state['form']]
            if set(actions.get('actions',{}))!=names:fail('Action set differs from form')
            for name,entry in actions['actions'].items():
                if (entry.get('cooldownRemaining')!=0 or entry.get('queueIndex')!=(0 if state['pending']==name else None) or
                        (type(entry.get('progress')) not in (int,float) or f32(entry['progress'])!=state['progress']
                         if state['pending']==name else entry.get('progress') is not None)):fail('Queue differs from accepted action and float clock')
        if row.get('phase')=='step':
            actual=[(e.get('unitId'),e.get('kind')) for e in sample.get('events',[]) if e.get('unitId') in states and
                    e.get('kind') in ('unit-action-completed','unit-action-automatic')]
            if sorted(actual)!=sorted(expected):fail('Missing, premature or extra conversion event')


def validate_naval_ammo_history(records, owner):
    """Replay the naval-only paid chain on its independent binary32 clock."""
    def fail(message):raise PlatformError('history-naval-ammo',message,2)
    def f32(value):return struct.unpack('!f',struct.pack('!f',value))[0]
    states={}
    for row in records:
        identity=row.get('unitId')
        if row.get('kind')=='action' and row.get('type')=='UnitAction' and identity in states:
            if row.get('actionName')!=NAVAL_AMMO:fail('Naval ammo contract requires an isolated paid action chain')
            state=states[identity];queue=state['queue']
            if row.get('cancelQueued') is True:
                if not queue:fail('Cancellation has no paid order')
                queue.pop()
            else:
                if len(queue)+state['stock']>=4:fail('Accepted over-limit paid order')
                queue.append(0.0)
        if row.get('kind')!='observation':continue
        sample=row['sample']
        for unit in sample.get('units',[]):
            if unit.get('typeId') not in NAUTILUS_ACTIONS or unit.get('ownerPlayerId')!=owner:continue
            identity=unit['unitId']
            state=states.setdefault(identity,dict(stock=0,queue=[]))
            if unit.get('alive') is False:
                state['queue'].clear()
            elif row.get('phase')=='step' and unit.get('constructionProgress')==1 and unit.get('carriedBy') is None:
                completed=False
                if state['queue']:
                    state['queue'][0]=f32(state['queue'][0]+f32(.0005))
                    if state['queue'][0]>=1:
                        state['queue'].pop(0)
                        state['stock']+=1
                        completed=True
                events=sample.get('events',[])
                if sum(e.get('kind')=='unit-action-completed' and e.get('unitId')==identity for e in events)!=int(completed):
                    fail('Missing, premature or extra naval production completion')
                state['stock']-=sum(e['occurrences'] for e in sample.get('projectileEvents',[]) if
                    e.get('kind')=='born' and e.get('appearance')=='INTERCEPTOR' and e.get('sourceUnitId')==identity)
            actual=unit['unitActions']
            if (state['stock']<0 or actual['stockpile']!=state['stock'] or
                    any(item['name']!=NAVAL_AMMO for item in actual['queue']) or
                    [f32(item['progress']) for item in actual['queue']]!=state['queue'] or
                    any(q.get('factoryId')==identity and q.get('items') for q in sample.get('factoryQueues',[]))):
                fail('Stockpile or queue differs from paid orders and the independent clock')
    if not states:fail('No owned Nautilus observed')


def validate_history_units(units, expected_units, observed_dead_units=None):
    for expected in expected_units:
        if not isinstance(expected,dict) or not isinstance(expected.get('fields'),dict) or not expected['fields']:
            raise PlatformError('input-contract', 'Expected unique unit selectors and scalar fields', 1)
        def _matches(u):
            return (u.get('unitId')==expected['unitId'] if 'unitId' in expected else
                u.get('ownerPlayerId')==expected.get('ownerPlayerId') and u.get('typeId')==expected.get('typeId'))
        selected=[u for u in units if _matches(u)]
        if not selected and expected['fields'].get('alive') is False and observed_dead_units:
            # Battlefield wrecks deterministically decay after 45s (`ENG-P025-001` / `BattlefieldWreckRules`);
            # if a unit declared `alive: false` was already observed dead and later pruned, verify its dead snapshot.
            selected=[u for u in observed_dead_units.values() if _matches(u)]
        if len(selected)!=1:
            raise PlatformError('history-final', 'Missing or ambiguous fixed unit', 2)
        for name,wanted in expected['fields'].items():
            actual=selected[0].get(name)
            if isinstance(wanted,(list,dict)):
                raise PlatformError('input-contract', 'History fields must be scalar predicates', 1)
            if name not in selected[0] or (type(actual) is bool)!=(type(wanted) is bool) or actual!=wanted:
                raise PlatformError('history-final', 'Unit field differs: '+name, 2)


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


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def save(path, document):
    with Path(path).open('x', encoding='utf8') as stream:
        json.dump(document, stream, indent=2, ensure_ascii=False, allow_nan=False)
        stream.write('\n')


def read(path):
    return read_document(Path(path).read_text(encoding='utf8'))


def read_document(data):
    document = json.loads(data)
    if isinstance(document, dict) and document.get('kind') == 'behavior-contract' and 'platform' in document:
        return document['platform']
    return document


def tree_paths(root):
    root = Path(root)
    paths = sorted(root.rglob('*'), key=lambda path: path.relative_to(root).as_posix())
    if any(path.is_symlink() for path in paths) or root.is_symlink():
        raise PlatformError('input-identity', 'Symbolic links are not fixed input files', 1)
    return {path.relative_to(root).as_posix(): path for path in paths if path.is_file()}


def tree(root):
    return [dict(path=name, sha256=sha(path)) for name, path in tree_paths(root).items()]


def _check_diagnostic_newline(path):
    path = Path(path)
    size = path.stat().st_size
    if size == 0:
        return False
    with path.open('rb') as stream:
        stream.seek(size - 1)
        if stream.read(1) != b'\n':
            raise PlatformError('incomplete-run', 'Diagnostic final line is truncated')
    return True


def iter_jsonl_records(path):
    path = Path(path)
    if not _check_diagnostic_newline(path):
        return
    with path.open('rb') as stream:
        for line in stream:
            yield json.loads(line)


class JsonlRecordSequence:
    """Replayable file-backed JSONL sequence with O(1) row memory and compact offset index."""

    def __init__(self, path=None, cache_size=16, *, stream=None, offsets=None):
        self.path = Path(path) if path is not None else None
        self._stream = stream
        self._cache_size = cache_size
        self._cache = OrderedDict()
        if offsets is not None:
            self._offsets = offsets
            return
        self._offsets = _uint_array('Q')
        if not _check_diagnostic_newline(self.path):
            return
        with self.path.open('rb') as handle:
            offset = 0
            for line in handle:
                self._offsets.append(offset)
                offset += len(line)

    @classmethod
    def from_open_stream_with_sha256(cls, stream, cache_size=16):
        hasher = hashlib.sha256()
        offsets = _uint_array('Q')
        offset = 0
        last_byte = None
        while True:
            line = stream.readline()
            if not line:
                break
            hasher.update(line)
            offsets.append(offset)
            offset += len(line)
            last_byte = line[-1:]
        return cls(stream=stream, offsets=offsets, cache_size=cache_size), hasher.hexdigest(), last_byte == b'\n'

    def __len__(self):
        return len(self._offsets)

    def __bool__(self):
        return bool(self._offsets)

    def __iter__(self):
        if not self._offsets:
            return
        if self._stream is not None:
            for idx in range(len(self._offsets)):
                self._stream.seek(self._offsets[idx])
                yield json.loads(self._stream.readline())
            return
        with self.path.open('rb') as handle:
            for line in handle:
                yield json.loads(line)

    def __reversed__(self):
        if not self._offsets:
            return
        if self._stream is not None:
            for idx in range(len(self._offsets) - 1, -1, -1):
                self._stream.seek(self._offsets[idx])
                yield json.loads(self._stream.readline())
            return
        with self.path.open('rb') as handle:
            for idx in range(len(self._offsets) - 1, -1, -1):
                handle.seek(self._offsets[idx])
                yield json.loads(handle.readline())

    def _read_at(self, idx):
        cached = self._cache.get(idx)
        if cached is not None:
            self._cache.move_to_end(idx)
            return cached
        if self._stream is not None:
            self._stream.seek(self._offsets[idx])
            row = json.loads(self._stream.readline())
        else:
            with self.path.open('rb') as handle:
                handle.seek(self._offsets[idx])
                row = json.loads(handle.readline())
        self._cache[idx] = row
        if len(self._cache) > self._cache_size:
            self._cache.popitem(last=False)
        return row

    def __getitem__(self, item):
        n = len(self._offsets)
        if isinstance(item, slice):
            indices = range(*item.indices(n))
            if not indices:
                return []
            if self._stream is not None:
                rows = []
                for idx in indices:
                    self._stream.seek(self._offsets[idx])
                    rows.append(json.loads(self._stream.readline()))
                return rows
            with self.path.open('rb') as handle:
                rows = []
                for idx in indices:
                    handle.seek(self._offsets[idx])
                    rows.append(json.loads(handle.readline()))
                return rows
        idx = item + n if item < 0 else item
        if not 0 <= idx < n:
            raise IndexError('Diagnostic record index out of range')
        return self._read_at(idx)


def _streams_equal(left_stream, right_stream):
    left_stream.seek(0)
    right_stream.seek(0)
    while True:
        ca, cb = left_stream.read(65536), right_stream.read(65536)
        if ca != cb:
            return False
        if not ca:
            return True


def session_anchors(records):
    markers = [r for r in records if r.get('kind') in ('intent-start', 'intent-end')]
    if len(markers) % 2:
        raise PlatformError('incomplete-run', 'Interrupted client intention')
    anchors = []
    for start, end in zip(markers[::2], markers[1::2]):
        if (start['kind'] != 'intent-start' or end['kind'] != 'intent-end' or
                start.get('intentId') != end.get('intentId')):
            raise PlatformError('intent-boundary', 'Invalid start/end pairing')
        anchors.append(dict(intentId=start['intentId'], afterSequence=start['sequence'], endSequence=end['sequence']-1))
    return anchors


def windows_geometry(output, records, maps=None):
    graphics=[r for r in records if r.get('kind')=='load-graphics-ready']
    ready=[r for r in records if r.get('kind')=='load-ready']
    if not graphics:
        # Preserve pre-instrumentation short archives without inventing a new map choice.
        maps = maps if maps is not None else {
            path.name: path.read_bytes() for path in (Path(output)/'inputSnapshot/maps').glob('*.tmx')
        }
        legacy = next((data for name, data in maps.items() if Path(name) == Path('p001-controlled.tmx')), None)
        if legacy is None:
            raise PlatformError('input-geometry','Legacy archive has no fixed controlled map')
        root = ET.fromstring(legacy)
        return dict(worldWidth=int(root.get('width'))*int(root.get('tilewidth')),
                    worldHeight=int(root.get('height'))*int(root.get('tileheight')))
    if len(graphics)!=1 or len(ready)!=1 or graphics[0].get('generation')!=ready[0].get('generation'):
        raise PlatformError('input-geometry','One successful graphics/map generation required')
    g,r=graphics[0],ready[0]
    width,height=g.get('worldWidth'),g.get('worldHeight')
    if any(type(v) not in (int,float) or not math.isfinite(v) or v<=0 for v in (width,height)):
        raise PlatformError('input-geometry','Finite positive loaded map dimensions required')
    maps = maps if maps is not None else {
        path.name: path.read_bytes() for path in (Path(output)/'inputSnapshot/maps').glob('*.tmx')
    }
    for name in sorted(maps):
        root = ET.fromstring(maps[name])
        if (int(root.get('width'))==r.get('mapWidth') and int(root.get('height'))==r.get('mapHeight') and
                int(root.get('width'))*int(root.get('tilewidth'))==width and
                int(root.get('height'))*int(root.get('tileheight'))==height):
            fill=g.get('battlefieldFill',False)
            if type(fill) is not bool:
                raise PlatformError('input-geometry','Invalid battlefield projection mode')
            return dict(worldWidth=width,worldHeight=height,**({'battlefieldFill': True} if fill else {}))
    raise PlatformError('input-geometry','Loaded graphics geometry has no matching frozen input map')


def compare_archive(output, expected_scenario=None, expected_contract=None, started_after=None):
    from evidence_compact import archive_lock
    with archive_lock(output):
        return compare_archive_locked(output, expected_scenario, expected_contract, started_after)


def verify_frozen_transport(plan, contract, files, digests, *, read_only_root=None, input_digests=None):
    settings=plan.get('transportTypes',{})
    if not settings:
        return
    prefix=plan['inputs'].rstrip('/')+'/'
    variants={ref['id']:ref for ref in plan['content']['unitVariants']}
    owners={unit['unitId']:unit['type'] for unit in plan['units']}
    loaded_defs={}

    def definition(identity):
        if identity in loaded_defs:
            return loaded_defs[identity]
        ref=variants[identity]
        if not ref['path'].startswith(prefix):
            raise PlatformError('input-contract','Transport definition is outside the fixed input root',1)
        rel=ref['path'].removeprefix(prefix)
        if read_only_root is not None:
            if (input_digests or {}).get(rel)!=ref['sha256']:
                raise PlatformError('archive-identity','Frozen transport definition differs from the paired input')
            target=(read_only_root/rel).resolve()
            if not target.is_relative_to(read_only_root) or not target.is_file():
                raise PlatformError('archive-identity','Frozen transport definition differs from the paired input')
            raw=target.read_bytes()
            if hashlib.sha256(raw).hexdigest()!=ref['sha256']:
                raise PlatformError('archive-identity','Frozen transport definition changed during comparison')
        else:
            name='inputSnapshot/'+rel
            if name not in files or digests[name]!=ref['sha256']:
                raise PlatformError('archive-identity','Frozen transport definition differs from the paired input')
            raw=files[name].read_bytes()
            if hashlib.sha256(raw).hexdigest()!=digests[name]:
                raise PlatformError('archive-identity','Frozen transport definition changed during comparison')
        document=read_document(raw)
        if document.get('copyFrom') or document.get('core',{}).get('name')!=identity:
            raise PlatformError('input-contract','Authored transport archive requires a direct, fixed unit definition',1)
        loaded_defs[identity]=document
        return document

    for identity, expected in settings.items():
        document=definition(identity)
        abilities=[item for item in document.get('abilities',[]) if item.get('type')=='transport']
        if len(abilities)!=1 or {key:abilities[0].get(key) for key in ('capacity','unloadTicks')}!=expected:
            raise PlatformError('input-contract','Archived transport capacity or timing differs from the frozen definition',1)
    passengers=contract.get('history',{}).get('transportPassengerSlots',{})
    for identity, expected in passengers.items():
        if identity not in owners or definition(owners[identity]).get('core',{}).get('transportSlotsNeeded',1)!=expected:
            raise PlatformError('input-contract','Archived passenger slot cost differs from the frozen definition',1)


def compare_archive_locked(output, expected_scenario=None, expected_contract=None, started_after=None, *, verified_input_files=None):
    output = Path(output)
    if (expected_scenario is None) != (expected_contract is None):
        raise PlatformError('input-contract', 'Expected scenario and contract must be supplied together', 1)
    archive = read(output / 'archive.json')
    if archive.get('complete') is not True:
        raise PlatformError('incomplete-run', 'Adapter did not finish normally')
    backend = archive.get('backend')
    files = archive.get('files')
    if (backend not in ('session', 'windows-input') or not isinstance(files, list) or not files or
            any(not isinstance(item, dict) or not isinstance(item.get('path'), str) or
                not isinstance(item.get('sha256'), str) for item in files)):
        raise PlatformError('archive-identity', 'A registered backend and nonempty file identities are required')
    names = [item['path'] for item in files]
    required = {'manifest.json', 'scenario.json', 'contract.json', 'intents.json',
                'session/client-diagnostic.jsonl', 'stdout.log', 'stderr.log'}
    actual = tree_paths(output)
    actual.pop('archive.json', None)
    actual.pop('result.json', None)
    if len(names) != len(set(names)) or set(names) != actual.keys() or not required <= actual.keys():
        raise PlatformError('archive-identity', 'Archive file closure is incomplete or duplicated')
    consume = {'manifest.json', 'scenario.json', 'contract.json', 'intents.json'}
    if started_after is not None:
        if not math.isfinite(started_after):
            raise PlatformError('input-contract', 'Expected finite current scenario start time', 1)
        consume.add('execution.json')
    maps = {}
    if backend == 'windows-input':
        consume.add('input.jsonl')
        maps = {name: Path(name).name for name in actual
                if Path(name).parent == Path('inputSnapshot/maps') and fnmatch(Path(name).name, '*.tmx')}
        consume.update(maps)
    with ExitStack() as stack:
        captured, digests = {}, {}
        diag_records, diag_newline_ok = None, False
        diag_stream, runtime_stream = None, None
        resolved_output = output.resolve()
        for item in files:
            name = item['path']
            path = actual[name].resolve()
            if not path.is_relative_to(resolved_output) or path.relative_to(resolved_output).as_posix() != name:
                raise PlatformError('archive-identity', 'Archived evidence differs: '+name)
            if name == 'session/client-diagnostic.jsonl':
                diag_stream = stack.enter_context(path.open('rb'))
                diag_records, digest, diag_newline_ok = JsonlRecordSequence.from_open_stream_with_sha256(diag_stream)
            elif backend == 'windows-input' and name == 'runtime/reforge/client-diagnostic.jsonl':
                runtime_stream = stack.enter_context(path.open('rb'))
                digest = hashlib.file_digest(runtime_stream, 'sha256').hexdigest()
            elif name in consume:
                captured[name] = path.read_bytes()
                digest = hashlib.sha256(captured[name]).hexdigest()
            else:
                with path.open('rb') as stream:
                    digest = hashlib.file_digest(stream, 'sha256').hexdigest()
            if digest != item['sha256']:
                raise PlatformError('archive-identity', 'Archived evidence differs: '+name)
            digests[name] = digest
        has_snapshot = any(name.startswith('inputSnapshot/') for name in digests)
        manifest = read_document(captured['manifest.json'])
        ro_root_str = manifest.get('readOnlyInputRoot')
        if ro_root_str is not None:
            if backend != 'session' or not isinstance(ro_root_str, str) or not ro_root_str or has_snapshot:
                raise PlatformError('archive-identity', 'Invalid read-only input archive manifest')
            ro_root = Path(ro_root_str).resolve()
            if ro_root.is_symlink() or not ro_root.is_dir():
                raise PlatformError('archive-identity', 'Read-only input root is missing or invalid')
            inputs = verified_input_files if verified_input_files is not None else tree(ro_root)
            ro_digests = {item['path']: item['sha256'] for item in inputs}
        else:
            ro_root, ro_digests = None, None
            inputs = [dict(path=name.removeprefix('inputSnapshot/'), sha256=digests[name])
                      for name in sorted(digests) if name.startswith('inputSnapshot/')]
        if (manifest.get('backend') != backend or not manifest.get('packageFiles') or
                manifest.get('scenarioSha256') != digests['scenario.json'] or
                manifest.get('contractSha256') != digests['contract.json'] or
                not manifest.get('inputFiles') or
                sorted(manifest['inputFiles'], key=lambda item: item['path']) != inputs):
            raise PlatformError('archive-identity', 'Manifest, fixed inputs, scenario or contract identity differs')
        if expected_scenario is not None and (sha(expected_scenario) != digests['scenario.json']
                or sha(expected_contract) != digests['contract.json']):
            raise PlatformError('archive-identity', 'Archive differs from the current scenario or contract')
        if started_after is not None:
            execution = read_document(captured.get('execution.json', b'{}'))
            start = execution.get('startedUnix')
            if (backend != 'session' or execution.get('status') != 'passed' or execution.get('exitCode') != 0 or
                    type(start) not in (int, float) or not math.isfinite(start) or start < started_after):
                raise PlatformError('archive-identity', 'Archive execution predates the current scenario command')
        plan = read_document(captured['scenario.json'])
        if backend == 'windows-input':
            pictures = {intent['intentId']+'.png' for intent in plan['intents']}
            pictures |= {intent['intentId']+'-preview.png' for intent in plan['intents'] if intent['kind'] == 'build'}
            if not {'input.jsonl', 'runtime/reforge/client-diagnostic.jsonl', *pictures} <= set(names):
                raise PlatformError('archive-identity', 'Windows input, screenshots or runtime diagnostic is missing')
            if (digests['runtime/reforge/client-diagnostic.jsonl'] != digests['session/client-diagnostic.jsonl'] or
                    not _streams_equal(runtime_stream, diag_stream)):
                raise PlatformError('archive-identity', 'Runtime and compared diagnostic differ')
            input_rows = [json.loads(line) for line in captured['input.jsonl'].decode('utf8').splitlines()]
            if [r.get('intentId') for r in input_rows if r.get('kind') == 'intent-dispatch'] != [i['intentId'] for i in plan['intents']]:
                raise PlatformError('archive-identity', 'Actual input delivery records differ from the fixed intents')
            captures = {Path(r['path']).name for r in input_rows if r.get('kind') == 'captured-owned-no-activation'}
            if not pictures <= captures or not any(r.get('kind') == 'owned-input-down' for r in input_rows):
                raise PlatformError('archive-identity', 'Actual input or capture receipts are missing')
            restored = [r for r in input_rows if r.get('kind') == 'foreground-restoration']
            if len(restored) != 1 or restored[0].get('restored') is False:
                raise PlatformError('closing-tail', 'Missing or failed foreground restoration')
        if not diag_newline_ok:
            raise PlatformError('incomplete-run', 'Diagnostic final line is truncated')
        records = diag_records
        geometry = None
        if backend == 'windows-input':
            geometry = windows_geometry(output, records, {name: captured[path] for path, name in maps.items()})
        contract = read_document(captured['contract.json'])
        verify_frozen_transport(plan, contract, actual, digests, read_only_root=ro_root, input_digests=ro_digests)
        anchors = read_document(captured['intents.json'])
        return compare_run(records, plan, contract, anchors, geometry)


def run_session(scenario, contract, distribution, output, java='java', timeout=60, *,
                read_only_inputs=False, session_runner=None,
                precomputed_package_files=None, precomputed_comparator_sha256=None):
    from evidence_compact import archive_lock
    with archive_lock(output):
        return run_session_locked(
            scenario, contract, distribution, output, java, timeout,
            read_only_inputs=read_only_inputs, session_runner=session_runner,
            precomputed_package_files=precomputed_package_files,
            precomputed_comparator_sha256=precomputed_comparator_sha256,
        )


def run_session_locked(scenario, contract, distribution, output, java, timeout, *,
                       read_only_inputs=False, session_runner=None,
                       precomputed_package_files=None, precomputed_comparator_sha256=None):
    scenario, contract, distribution, output = map(lambda p: Path(p).resolve(), (scenario, contract, distribution, output))
    plan = read(scenario)
    inputs = (scenario.parent / plan['inputs']).resolve()
    expected_inputs = tree(inputs)
    jars = sorted((distribution / 'lib').glob('*.jar'))
    if not jars or not expected_inputs or type(timeout) is not int or not 1 <= timeout <= 600:
        raise PlatformError('input-identity', 'Installed adapter, bounded deadline, and input files are required', 1)
    output.mkdir()
    started = time.time()
    result = dict(exitCode=3, status='incomplete', backend='session', startedUnix=started,
                  execution=dict(status='not-run', exitCode=None),
                  consumption=dict(status='not-run'), sealing=dict(status='pending'))
    try:
        shutil.copyfile(scenario, output/'scenario.json')
        shutil.copyfile(contract, output/'contract.json')
        if read_only_inputs:
            if tree(inputs) != expected_inputs:
                raise PlatformError('input-identity', 'Inputs changed while freezing the run')
            runner_input_root = inputs
            manifest_extra = dict(readOnlyInputRoot=str(inputs))
        else:
            shutil.copytree(inputs, output/'inputSnapshot')
            if tree(output/'inputSnapshot') != expected_inputs or tree(inputs) != expected_inputs:
                raise PlatformError('input-identity', 'Inputs changed while freezing the run')
            runner_input_root = output/'inputSnapshot'
            manifest_extra = {}
        # A single wildcard avoids the expanded JAR list and native-encoding
        # argument files. Windows receives the path through CreateProcessW;
        # Java needs the extended prefix for installs beyond MAX_PATH. Keep
        # the working directory short because CreateProcess rejects deep CWDs.
        classpath=str(distribution/'lib'/'*')
        if os.name=='nt':classpath='\\\\?\\'+classpath
        command_cwd=Path(tempfile.gettempdir()).resolve()
        command = [java, '-Xmx512m', '-cp', classpath,
                   'com.rustedwarfare.reforge.testing.PlatformSessionRunnerKt',
                   str(runner_input_root), str(output/'scenario.json'), str(output/'session'), str(timeout)]
        pkg_files = (precomputed_package_files if precomputed_package_files is not None
                     else [dict(path=p.name, sha256=sha(p)) for p in jars])
        comp_sha = (precomputed_comparator_sha256 if precomputed_comparator_sha256 is not None
                    else sha(__file__))
        save(output/'manifest.json', dict(backend='session', command=command, commandCwd=str(command_cwd), timeoutSeconds=timeout,
            scenarioSha256=sha(output/'scenario.json'), contractSha256=sha(output/'contract.json'),
            inputFiles=expected_inputs, packageFiles=pkg_files,
            comparatorSha256=comp_sha, **manifest_extra))
        result['execution'] = dict(status='running', exitCode=None, startedUnix=time.time())
        stdout_path = output/'stdout.log'
        stderr_path = output/'stderr.log'
        if session_runner is not None:
            try:
                exec_rc = session_runner(
                    runner_input_root, output/'scenario.json', output/'session', timeout,
                    stdout_path, stderr_path,
                )
            finally:
                for log_file in (stdout_path, stderr_path):
                    if not log_file.exists():
                        log_file.write_bytes(b'')
        else:
            with stdout_path.open('xb') as stdout, stderr_path.open('xb') as stderr:
                process = subprocess.run(command, cwd=command_cwd, stdout=stdout, stderr=stderr, timeout=timeout, shell=False)
            exec_rc = process.returncode
        result['execution'].update(status='passed' if exec_rc == 0 else 'failed',
                                   exitCode=exec_rc, endedUnix=time.time())
        save(output/'execution.json', result['execution'])
        if exec_rc != 0:
            raise PlatformError('adapter-process', 'Session adapter failed: '+str(exec_rc))
        post_inputs = None
        if read_only_inputs:
            post_inputs = tree(inputs)
            if post_inputs != expected_inputs:
                raise PlatformError('input-identity', 'Read-only inputs changed during session execution')
        save(output/'intents.json', session_anchors(iter_jsonl_records(output/'session/client-diagnostic.jsonl')))
        save(output/'archive.json', dict(complete=True, backend='session', files=tree(output)))
        result['sealing'] = dict(status='sealed-complete')
        result['consumption'] = dict(status='running')
        result.update(compare_archive_locked(output, verified_input_files=post_inputs))
        result['consumption'] = dict(status='passed', exitCode=result['exitCode'])
    except PlatformError as error:
        if result['consumption']['status'] == 'running':
            result['consumption'] = dict(status='failed', exitCode=error.exit_code, category=error.category)
        result.update(exitCode=error.exit_code, status='failed' if error.exit_code == 2 else 'incomplete',
                      category=error.category, message=str(error))
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        result.update(category='adapter-exception', message=str(error))
        if result['execution']['status'] == 'running':
            result['execution'].update(status='timed-out' if isinstance(error, subprocess.TimeoutExpired)
                                       else 'failed', endedUnix=time.time())
        if result['consumption']['status'] == 'running':
            result['consumption'] = dict(status='incomplete', error=str(error))
    if result['execution']['status'] == 'running':
        result['execution'].update(status='failed', endedUnix=time.time())
    # Failure is evidence too. A partial archive cannot claim collection or
    # consumption success, but keeps its independent process/sealing receipts.
    try:
        if not (output/'execution.json').exists():
            save(output/'execution.json', result['execution'])
        if not (output/'archive.json').exists():
            save(output/'archive.json', dict(complete=False, backend='session', files=tree(output)))
            result['sealing'] = dict(status='preserved-incomplete')
    except OSError as error:
        result['sealing'] = dict(status='failed', error=str(error))
    result['endedUnix'] = time.time()
    save(output/'result.json', result)
    return result


def prepare_session_workspace(scenario, contract, distribution, output, java='java', timeout=60, *,
                              read_only_inputs=True, precomputed_package_files=None,
                              precomputed_comparator_sha256=None):
    from evidence_compact import archive_lock
    with archive_lock(output):
        scenario, contract, distribution, output = map(lambda p: Path(p).resolve(), (scenario, contract, distribution, output))
        plan = read(scenario)
        inputs = (scenario.parent / plan['inputs']).resolve()
        expected_inputs = tree(inputs)
        jars = sorted((distribution / 'lib').glob('*.jar'))
        if not jars or not expected_inputs or type(timeout) is not int or not 1 <= timeout <= 600:
            raise PlatformError('input-identity', 'Installed adapter, bounded deadline, and input files are required', 1)
        output.mkdir()
        started = time.time()
        shutil.copyfile(scenario, output/'scenario.json')
        shutil.copyfile(contract, output/'contract.json')
        if read_only_inputs:
            if tree(inputs) != expected_inputs:
                raise PlatformError('input-identity', 'Inputs changed while freezing the run')
            runner_input_root = inputs
            manifest_extra = dict(readOnlyInputRoot=str(inputs))
        else:
            shutil.copytree(inputs, output/'inputSnapshot')
            if tree(output/'inputSnapshot') != expected_inputs or tree(inputs) != expected_inputs:
                raise PlatformError('input-identity', 'Inputs changed while freezing the run')
            runner_input_root = output/'inputSnapshot'
            manifest_extra = {}
        classpath = str(distribution/'lib'/'*')
        if os.name == 'nt':
            classpath = '\\\\?\\' + classpath
        command_cwd = Path(tempfile.gettempdir()).resolve()
        command = [java, '-Xmx512m', '-cp', classpath,
                   'com.rustedwarfare.reforge.testing.PlatformSessionRunnerKt',
                   str(runner_input_root), str(output/'scenario.json'), str(output/'session'), str(timeout)]
        pkg_files = (precomputed_package_files if precomputed_package_files is not None
                     else [dict(path=p.name, sha256=sha(p)) for p in jars])
        comp_sha = (precomputed_comparator_sha256 if precomputed_comparator_sha256 is not None
                    else sha(__file__))
        save(output/'manifest.json', dict(
            backend='session', command=command, commandCwd=str(command_cwd), timeoutSeconds=timeout,
            scenarioSha256=sha(output/'scenario.json'), contractSha256=sha(output/'contract.json'),
            inputFiles=expected_inputs, packageFiles=pkg_files,
            comparatorSha256=comp_sha, **manifest_extra,
        ))
        return dict(
            output=str(output),
            inputs=str(inputs),
            runnerInputRoot=str(runner_input_root),
            scenarioJson=str(output/'scenario.json'),
            sessionDir=str(output/'session'),
            expectedInputs=expected_inputs,
            readOnlyInputs=read_only_inputs,
            startedUnix=started,
            timeoutSeconds=timeout,
        )


def finalize_session_workspace(ctx, exec_started_unix, exec_ended_unix, exec_rc, *, timed_out=False):
    from evidence_compact import archive_lock
    output = Path(ctx['output']).resolve()
    inputs = Path(ctx['inputs']).resolve()
    expected_inputs = ctx['expectedInputs']
    read_only_inputs = bool(ctx['readOnlyInputs'])
    with archive_lock(output):
        result = dict(
            exitCode=3, status='incomplete', backend='session', startedUnix=ctx['startedUnix'],
            execution=dict(
                status='timed-out' if timed_out else ('passed' if exec_rc == 0 else 'failed'),
                exitCode=None if timed_out else exec_rc,
                startedUnix=exec_started_unix,
                endedUnix=exec_ended_unix,
            ),
            consumption=dict(status='not-run'), sealing=dict(status='pending'),
        )
        try:
            for log_file in (output/'stdout.log', output/'stderr.log'):
                if not log_file.exists():
                    log_file.write_bytes(b'')
            save(output/'execution.json', result['execution'])
            if timed_out or exec_rc != 0:
                raise PlatformError('adapter-process', 'Session adapter failed: '+str(exec_rc))
            post_inputs = None
            if read_only_inputs:
                post_inputs = tree(inputs)
                if post_inputs != expected_inputs:
                    raise PlatformError('input-identity', 'Read-only inputs changed during session execution')
            save(output/'intents.json', session_anchors(iter_jsonl_records(output/'session/client-diagnostic.jsonl')))
            save(output/'archive.json', dict(complete=True, backend='session', files=tree(output)))
            result['sealing'] = dict(status='sealed-complete')
            result['consumption'] = dict(status='running')
            result.update(compare_archive_locked(output, verified_input_files=post_inputs))
            result['consumption'] = dict(status='passed', exitCode=result['exitCode'])
        except PlatformError as error:
            if result['consumption']['status'] == 'running':
                result['consumption'] = dict(status='failed', exitCode=error.exit_code, category=error.category)
            result.update(exitCode=error.exit_code, status='failed' if error.exit_code == 2 else 'incomplete',
                          category=error.category, message=str(error))
        except (OSError, ValueError, KeyError, TypeError) as error:
            result.update(category='adapter-exception', message=str(error))
            if result['consumption']['status'] == 'running':
                result['consumption'] = dict(status='incomplete', error=str(error))
        try:
            if not (output/'execution.json').exists():
                save(output/'execution.json', result['execution'])
            if not (output/'archive.json').exists():
                save(output/'archive.json', dict(complete=False, backend='session', files=tree(output)))
                result['sealing'] = dict(status='preserved-incomplete')
        except OSError as error:
            result['sealing'] = dict(status='failed', error=str(error))
        result['endedUnix'] = time.time()
        save(output/'result.json', result)
        return result


def _serve_session_eval_worker():
    for raw_line in sys.stdin:
        stripped = raw_line.strip()
        if not stripped:
            continue
        req = json.loads(stripped)
        req_id = req.get('id', '')
        try:
            res = finalize_session_workspace(
                req['ctx'],
                req['execStartedUnix'],
                req['execEndedUnix'],
                req['execRc'],
                timed_out=bool(req.get('timedOut', False)),
            )
            payload = dict(id=req_id, ok=True, result=res)
        except Exception as error:
            payload = dict(id=req_id, ok=False, error=f'{type(error).__name__}: {error}')
        sys.stdout.write(json.dumps(payload, ensure_ascii=True, allow_nan=False) + '\n')
        sys.stdout.flush()
    return 0


def main(argv=None):
    effective_argv = sys.argv[1:] if argv is None else list(argv)
    if effective_argv == ['--session-eval-worker']:
        return _serve_session_eval_worker()
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    session = commands.add_parser('session')
    for option in ('scenario', 'contract', 'distribution', 'output'):
        session.add_argument('--'+option, required=True, type=Path)
    session.add_argument('--compact-evidence-root', type=Path)
    session.add_argument('--java', default='java')
    session.add_argument('--timeout', type=int, default=60)
    session.add_argument('--read-only-inputs', action='store_true')
    windows = commands.add_parser('windows')
    for option in ('scenario', 'contract', 'distribution', 'output'):
        windows.add_argument('--'+option, required=True, type=Path)
    windows.add_argument('--compact-evidence-root', type=Path)
    windows.add_argument('--java', default='java')
    windows.add_argument('--size', choices=['1200x800', '960x640'], required=True)
    windows.add_argument('--rate-profile', choices=['normal','segmented'], default='normal')
    compare = commands.add_parser('compare')
    compare.add_argument('--run', required=True, type=Path)
    compare.add_argument('--scenario', type=Path)
    compare.add_argument('--contract', type=Path)
    compare.add_argument('--started-after', type=float)
    args = parser.parse_args(argv)
    try:
        compact_root = getattr(args, 'compact_evidence_root', None)
        if compact_root is not None:
            from evidence_compact import compact_batch, designated_batch, ordinary_path, ticket_root
            ticket = ticket_root(compact_root)
            batch = ordinary_path(args.output.absolute()).resolve()
            if designated_batch(ticket, batch.name) != batch:
                raise ValueError('Compaction output must be a batch directly inside the designated ticket')
        if args.command == 'session':
            result = run_session(args.scenario, args.contract, args.distribution, args.output, args.java, args.timeout,
                                 read_only_inputs=args.read_only_inputs)
        elif args.command == 'windows':
            from platform_windows import run_windows
            result = run_windows(args.scenario, args.contract, args.distribution, args.output,
                                 tuple(map(int, args.size.split('x'))), args.java, args.rate_profile)
        else:
            result = compare_archive(args.run, args.scenario, args.contract, args.started_after)
        if compact_root is not None and (batch / 'archive.json').is_file():
            try:
                if read(batch / 'archive.json').get('complete') is True:
                    result['compaction'] = compact_batch(ticket, batch)
            except (OSError, EOFError, ValueError, KeyError, TypeError, zlib.error) as error:
                result['compaction'] = dict(status='failed', message=str(error))
    except PlatformError as error:
        result = dict(exitCode=error.exit_code, category=error.category, message=str(error))
    except (OSError, ValueError, KeyError, TypeError) as error:
        result = dict(exitCode=3, category='evidence-exception', message=str(error))
    print(json.dumps(result, ensure_ascii=True, allow_nan=False))
    return result['exitCode']


if __name__ == '__main__':
    sys.exit(main())
