"""Intent, contract, and resource-pack judgment helpers for platform_scenario."""
import math
import struct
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


