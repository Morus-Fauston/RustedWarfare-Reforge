"""Production, launch, bunker, nautilus, and unit-set history validators for platform_scenario."""
import math
import struct
from platform_scenario_contracts import (
    NAUTILUS_ACTIONS,
    NAVAL_AMMO,
    PlatformError,
    SCOUT_LAUNCH,
)
from platform_scenario_history_checks import (
    ORIGINAL_AFTERBURN_PAIR,
    afterburn_pairs,
    validate_bunker_state,
    validate_nautilus_state,
)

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


