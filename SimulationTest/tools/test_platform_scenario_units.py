"""Independent tool examples; actual Session/PC runs are verified separately."""
import unittest
import copy
from platform_scenario import compare_history, PlatformError, validate_blink_completions, validate_history_action, validate_launch_appearance


class UnitTrajectoryTest(unittest.TestCase):
    def test_blink_history_uses_the_accepted_click_and_proves_position_and_cooldown(self):
        origin = dict(x=180.0, y=160.0)
        target = dict(x=419.99993896484375, y=180.00003051757812)
        spawn = dict(unitId='ship', type='experimentalGunship', owner='p1')
        command = dict(actionId='jump', unitId='ship', kind='unit-action', actor='p1',
                       atStep=0, actionName='blink', cancelQueued=False, target=dict(x=420, y=180))
        plan = dict(actions=[command], units=[spawn], termination=dict(steps=[{}, {}]))
        declaration = dict(unitId='ship', actionId='jump', completionStepIndex=1, cooldownTicks=1500)
        policy = dict(blinkTypes=[spawn['type']], blinkCompletions=[declaration])
        accepted = {'jump': (8, origin, target)}

        def record(time, position, cooldown, *events):
            unit = dict(unitId='ship', typeId=spawn['type'], alive=True, position=position,
                        unitActions=dict(actions=dict(blink=dict(cooldownRemaining=cooldown))))
            return dict(kind='observation', phase='step', sample=dict(simulationTime=time, units=[unit],
                          events=[dict(kind=kind, unitId='ship') for kind in events]))

        before = record(9, origin, 0)
        complete = record(10, target, 25000, 'unit-action-completed', 'teleported')
        after = record(11, target, 24984)
        validate_blink_completions([before, complete, after], plan, policy, accepted)
        with self.assertRaisesRegex(PlatformError, 'before charge completion'):
            validate_blink_completions([record(9, target, 0), complete, after], plan, policy, accepted)
        with self.assertRaisesRegex(PlatformError, 'destination or cooldown'):
            validate_blink_completions([before, record(10, target, 1, 'unit-action-completed', 'teleported'), after],
                                       plan, policy, accepted)
        with self.assertRaisesRegex(PlatformError, 'fixed simulation clock'):
            validate_blink_completions([before, complete, record(11, target, 1)], plan, policy, accepted)
        with self.assertRaisesRegex(PlatformError, 'needs a fixed completion'):
            validate_blink_completions([before], plan, dict(blinkTypes=[spawn['type']]), accepted)

    def test_authored_blink_matches_the_float_position_stored_by_core(self):
        target = dict(x=419.9999491373698, y=180.00002543131507)
        stored = dict(x=419.99993896484375, y=180.00003051757812)
        intent = dict(intentId='blink', kind='unit-action', actionName='blink', target=target, waitSteps=0)
        unit = dict(unitId='ship', typeId='experimentalGunship', ownerPlayerId='p1', alive=True)
        old = dict(unit, unitActions=dict(actions=dict(blink=dict(available=True))))
        queue = [dict(name='blink', progress=0, target=stored)]
        new = dict(unit, unitActions=dict(queue=queue))
        sample = dict(worldId='control', stepIndex=21, simulationTime=22)
        records = [
            dict(sequence=0, kind='observation', phase='before-action', sample=dict(sample, units=[old])),
            dict(sequence=1, kind='action', actionName='blink', actorPlayerId='p1', unitId='ship',
                 target=target, cancelQueued=False),
            dict(sequence=2, kind='observation', phase='after-action', sample=dict(sample, units=[new])),
        ]
        validate_history_action(records, records[1], intent)
        queue[0]['target'] = dict(stored, x=419.9999694824219)
        with self.assertRaisesRegex(PlatformError, 'exact queue receipt'):
            validate_history_action(records, records[1], intent)

    def test_spider_ordinary_slot_order_follows_and_preserves_the_parent_blink(self):
        from spider_platform import validate_call

        layout = dict(selectedSlot=1, slots=[dict(number=1, typeId="modularSpider_emptySlot")])
        charge = dict(name="blinkQueued", progress=.5, target=dict(x=620, y=200))
        name = "buildGun"

        def observe(parent_queue, index):
            action = dict(available=index is None, queueIndex=index, progress=0 if index is not None else None)
            queue = parent_queue if index is None else [*parent_queue, dict(name=name, progress=0, target=None)]
            return dict(attachmentOverview=layout, unitActions=dict(queue=queue, actions={name: action}))

        def compare(old, new, cancel):
            intent = dict(actionName=name, cancelQueued=cancel)
            validate_call(old, new, dict(intent, target=None), intent, {})

        for parent_queue in ([], [charge]):
            index = len(parent_queue)
            available = observe(parent_queue, None)
            queued = observe(parent_queue, index)
            wrong_index = observe(parent_queue, 1 - index)
            with self.subTest(charging=bool(parent_queue)):
                compare(available, queued, False)
                compare(queued, available, True)
                with self.assertRaises(PlatformError):
                    compare(available, wrong_index, False)
                with self.assertRaises(PlatformError):
                    compare(wrong_index, available, True)
                missing = copy.deepcopy(queued)
                missing["unitActions"]["queue"].pop()
                with self.assertRaises(PlatformError):
                    compare(available, missing, False)
        replaced = observe([dict(charge, target=dict(x=300, y=250))], 1)
        with self.assertRaises(PlatformError):
            compare(observe([charge], None), replaced, False)

    def test_spider_blink_inserts_before_reclaim_and_keeps_its_cancellable_index(self):
        from spider_platform import validate_call

        layout = dict(selectedSlot=1, slots=[dict(number=1, typeId="modularSpider_blink")])
        target = dict(x=130, y=190)
        reclaim = dict(name="reclaim", progress=.2, target=None)
        blink = dict(name="blink", progress=0, target=target)

        def state(queue, reclaim_index):
            actions = dict(blink=dict(available=blink not in queue),
                           reclaim=dict(queueIndex=reclaim_index, progress=.2 if reclaim in queue else None))
            return dict(attachmentOverview=layout, unitActions=dict(actions=actions, queue=queue))

        before = state([reclaim], 0)
        after = state([blink, reclaim], 1)
        intent = dict(actionName="blink", target=target, cancelQueued=False)
        validate_call(before, after, intent, intent, dict(x=0, y=0))
        with self.assertRaises(PlatformError):
            validate_call(before, state([reclaim, blink], 0), intent, intent, dict(x=0, y=0))
        intent = dict(actionName="reclaim", cancelQueued=True)
        validate_call(after, state([blink], None), dict(intent, target=None), intent, {})

    def test_spider_rejects_a_frozen_queue_progress_against_its_advancing_action_card(self):
        from spider_platform import SLOTS, validate_state

        actions = {name: dict(available=True, queueIndex=None, progress=None, cooldownRemaining=0) for name in SLOTS}
        actions['blinkQueued'] = dict(available=False, queueIndex=0, progress=.25, cooldownRemaining=0)
        actions['upgradeT2'] = dict(available=False, queueIndex=1, progress=.125, cooldownRemaining=0)
        queue = [dict(name='blinkQueued', progress=.25, target=dict(x=175, y=185)),
                 dict(name='upgradeT2', progress=.125, target=None)]
        unit = dict(ownerPlayerId='p1', alive=True,
                    attachmentOverview=dict(selectedSlot=1, slots=[dict(number=1, typeId='modularSpider_smallgunturret')]),
                    unitActions=dict(actions=actions, queue=queue, automaticCooldown=0))
        validate_state(unit, 'p1')
        queue[1]['progress'] = 0
        with self.assertRaises(PlatformError):
            validate_state(unit, 'p1')

    def test_spider_fabricator_income_follows_completion_conversion_and_same_slot_phase(self):
        import spider_platform

        def slot(identity, form, ready):
            return dict(unitId=identity, typeId="modularSpider_" + form, progress=1 if ready else .75)

        phases = {}
        first = slot("first", "fabricator", True)
        unfinished = slot("second", "fabricator", False)
        for _ in range(39):
            self.assertEqual(0, spider_platform.utility_income([first, unfinished], phases))
        upgraded = slot("first", "fabricatorT2", True)
        second = slot("second", "fabricator", True)
        self.assertEqual(10, spider_platform.utility_income([upgraded, second], phases))
        self.assertEqual(0, spider_platform.utility_income([upgraded, second], phases))
        empty = slot("first", "emptySlot", True)
        for _ in range(37):
            self.assertEqual(0, spider_platform.utility_income([empty, second], phases))
        self.assertEqual(5, spider_platform.utility_income([empty, second], phases))
        self.assertEqual(1, phases["first"])
        self.assertEqual(0, spider_platform.utility_income([first, second], phases))
        self.assertEqual(2, phases["first"])

    def test_spider_lightning_requires_its_own_source_mount_and_geometry(self):
        source = {"slot": dict(typeId="modularSpider_lightning")}
        geometry = dict(end=dict(x=5, y=10), endHeight=0)
        shot = dict(kind="born", appearance="SPIDER_LIGHTNING", lightning=geometry,
                    sourceUnitId="slot", sourceWeaponName="1")
        self.assertEqual("SPIDER_LIGHTNING", validate_launch_appearance(shot, source))
        for change in (dict(sourceWeaponName="left"), dict(lightning=None), dict(appearance="STANDARD")):
            with self.subTest(change=change), self.assertRaises(PlatformError):
                validate_launch_appearance(dict(shot, **change), source)
        with self.assertRaises(PlatformError):
            validate_launch_appearance(shot, {"slot": dict(typeId="modularSpider_artillery")})

    def test_spider_lightning_expiration_uses_the_verified_birth_after_slot_conversion_or_redaction(self):
        lightning = dict(unitId="slot", typeId="modularSpider_lightning", ownerPlayerId="p1",
                         alive=True, constructionProgress=1)
        geometry = dict(end=dict(x=5, y=10), endHeight=0)
        birth = dict(kind="born", token="bolt", appearance="SPIDER_LIGHTNING", lightning=geometry,
                     sourceUnitId="slot", sourceWeaponName="1")
        plan = dict(scenarioId="expiry", intents=[dict(intentId="watch", kind="select", waitSteps=2)])
        policy = dict(initialBalance=0, noActionIntents=["watch"], projectileBirthsRequired=True)

        def observe(sequence, phase, index, units, projectiles, events=()):
            return dict(sequence=sequence, kind="observation", phase=phase, sample=dict(
                stepIndex=index, simulationTime=index + 1, balance=0, units=units,
                projectileEvents=projectiles, events=events))

        def verify(units, expiration, *, born_units=None, born_events=()):
            rows = [
                observe(0, "initial", -1, [lightning], []),
                dict(kind="intent-start", intentId="watch"),
                observe(2, "step", 0, [lightning] if born_units is None else born_units, [birth], born_events),
                observe(3, "step", 1, units, [expiration]),
                dict(kind="intent-end", intentId="watch"),
            ]
            return compare_history(rows, plan, policy)["status"]

        empty = dict(lightning, typeId="modularSpider_emptySlot")
        expiration = dict(birth, kind="expired")
        self.assertEqual("passed", verify([empty], expiration))
        self.assertEqual("passed", verify([], dict(expiration, sourceUnitId=None, sourceWeaponName=None)))
        self.assertEqual("passed", verify([empty], expiration, born_units=[empty],
            born_events=[dict(kind="attachment-slot-destroyed", unitId="slot")]))
        with self.assertRaises(PlatformError):
            verify([empty], expiration, born_units=[empty])
        for change in (dict(sourceWeaponName="left"), dict(sourceUnitId="other"), dict(kind="born"),
                       dict(lightning=None), dict(appearance="STANDARD", lightning=None)):
            with self.subTest(change=change), self.assertRaises(PlatformError):
                verify([empty], dict(expiration, **change))

    def test_spider_interceptor_impact_keeps_verified_launch_identity_after_slot_conversion(self):
        module = dict(unitId="slot", typeId="modularSpider_antinuke", ownerPlayerId="p1",
                      alive=True, constructionProgress=1)
        empty = dict(module, typeId="modularSpider_emptySlot")
        birth = dict(kind="born", token="round", appearance="INTERCEPTOR",
                     sourceUnitId="slot", sourceWeaponName="silo")
        impact = dict(birth, kind="impact")
        plan = dict(scenarioId="interceptor", intents=[dict(intentId="watch", kind="select", waitSteps=2)])
        policy = dict(initialBalance=0, noActionIntents=["watch"], projectileBirthsRequired=True)

        def observe(sequence, phase, index, units, projectiles, events=()):
            return dict(sequence=sequence, kind="observation", phase=phase, sample=dict(
                stepIndex=index, simulationTime=index + 1, balance=0, units=units,
                projectileEvents=projectiles, events=events))

        def verify(terminal, *, before=module, at_birth=module, after=empty, born=birth, events=()):
            rows = [observe(0, "initial", -1, [before], []),
                    dict(kind="intent-start", intentId="watch"),
                    observe(2, "step", 0, [at_birth], [born], events),
                    observe(3, "step", 1, [after] if after else [], [terminal]),
                    dict(kind="intent-end", intentId="watch")]
            return compare_history(rows, plan, policy)["status"]

        self.assertEqual("passed", verify(impact))
        self.assertEqual("passed", verify(dict(impact, sourceUnitId=None, sourceWeaponName=None), after=None))
        self.assertEqual("passed", verify(impact, at_birth=empty,
            events=[dict(kind="attachment-slot-destroyed", unitId="slot")]))
        self.assertEqual("passed", verify(impact, at_birth=empty,
            events=[dict(kind="attachment-slot-emptied", unitId="slot")]))
        for fault in (dict(sourceUnitId="other"), dict(sourceWeaponName="antiNuke"), dict(kind="born"),
                      dict(appearance="STANDARD")):
            with self.subTest(fault=fault), self.assertRaises(PlatformError):
                verify(dict(impact, **fault))
        with self.assertRaises(PlatformError):
            verify(impact, at_birth=empty)
        with self.assertRaises(PlatformError):
            verify(impact, before=dict(module, constructionProgress=.9), at_birth=empty,
                events=[dict(kind="attachment-slot-emptied", unitId="slot")])
        with self.assertRaises(PlatformError):
            verify(impact, born=dict(birth, sourceWeaponName="antiNuke"))


if __name__ == '__main__':
    unittest.main()
