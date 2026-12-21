package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.core.sim.combat.NamedWeaponFrame
import kotlin.test.*

class UnitSlotsTest {
    private val units by lazy { (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units }
    private val input by lazy {
        ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(units)).copy(unitDefinitions = units)
    }

    @Test fun fallbackScanIsSharedOnlyWithinTheCurrentShooter() {
        OfflineSandboxHost(input).use { host ->
            val state = host.context.currentStepState
            val targets = listOf(state.units.getValue("coast-7"))
            val frame = NamedWeaponFrame(0, 0, 1.0, input.players, state.units, emptyList(), null, null, input.map)
            var scans = 0
            frame.pendingScan = { scans++; targets }
            assertSame(targets, frame.fallbackCandidates())
            assertSame(targets, frame.fallbackCandidates())
            assertEquals(1, scans)
            frame.clearReferences()
            assertTrue(frame.fallbackCandidates().isEmpty())
            frame.pendingScan = { scans++; targets }
            frame.clearReferences()
            assertTrue(frame.fallbackCandidates().isEmpty())
            assertEquals(1, scans)
            val bounds = OwnerBounds()
            bounds.begin(state.slots, input.players)
            for (actor in state.units.values) {
                if (actor.slotIndex < 0) continue
                val team = input.players[state.slots.playerIndex(actor.slotIndex)].teamId
                for (radius in listOf(0.0, 90.0, 450.0, 10000.0)) {
                    assertEquals(bounds.hostile(actor.ownerPlayerId, team, actor.position, radius, input.players),
                        bounds.hostile(actor, state.slots, radius))
                }
            }
        }
    }

    @Test fun targetingOrderAndGroupCompactionStayStableUnderCollisions() {
        OfflineSandboxHost(input).use { host ->
            val original = host.context.units.values.mapIndexed { i, u -> u.copy(updateKey = "key-" + i % 13) }
            val expected = original.sortedBy { it.updateKey }
            val actual = ArrayList(original)
            TargetOrder().sort(actual)
            expected.forEachIndexed { i, unit -> assertSame(unit, actual[i]) }
        }
        val table = OrderedIdTable<String>()
        val expected = linkedMapOf<String, String>()
        val marks = StepMarks()
        val keys = (0 until 128).map { n ->
            (0..6).joinToString("") { if (n and (1 shl it) == 0) "Aa" else "BB" }
        }
        assertEquals(1, keys.map { it.hashCode() }.distinct().size)
        for (id in keys) {
            expected[id] = id
            table[id] = id
        }
        for (i in keys.indices step 5) assertEquals(expected.remove(keys[i]), table.remove(keys[i]))
        marks.begin(table.size)
        for (i in 0 until table.size) if (i % 3 != 0) marks.add(i) else expected.remove(table.id(i))
        table.retain(marks)
        assertEquals(expected.keys.toList(), table.keys.toList())
        expected.forEach { (k, v) -> assertEquals(v, table[k]) }
    }

    @Test fun reusedCellCannotRetargetALockedWeapon() {
        OfflineSandboxHost(input).use { host ->
            val state = host.context.currentStepState
            val slots = state.slots
            val actor = state.units.getValue("coast-7")
            var target = state.units.getValue("coast-9")
            val index = target.slotIndex
            repeat(4096) {
                actor.tacticalCombatTargetId = target.unitId
                actor.primaryCombatTargetId = target.unitId
                assertSame(target, state.tacticalTarget(actor))
                assertSame(target, state.primaryTarget(actor))
                val generation = slots.slotGeneration(index)
                slots.release(target)
                state.units.remove(target.unitId)
                slots.release(target)
                target = target.copy(unitId = "replacement-$it")
                state.units[target.unitId] = target
                slots.bind(target, input.players)
                assertEquals(index, target.slotIndex)
                assertTrue(slots.slotGeneration(index) > generation)
                assertNull(slots.cached(index, generation, target.unitId))
                assertSame(target, slots.cached(index, slots.slotGeneration(index), target.unitId))
                assertNull(state.tacticalTarget(actor))
                assertNull(state.primaryTarget(actor))
            }
        }
    }

    @Test fun repeatedSandboxBirthsAndDestructionReturnExactlyOneLiveCell() {
        OfflineSandboxHost(BuildingTestContent.scenario(), deploymentEnabled = true, generation = 7L).use { h ->
            val ctx = h.context
            var step = 0L
            var sequence = 0L
            fun issue(command: String): SandboxCommandReceipt {
                val req = SandboxCommandRequest(++sequence, ctx.world, 7L, command)
                assertEquals(SandboxCommandStatus.QUEUED, h.submit(req).status)
                h.advance(Step(step++, 1.0, "sim-tick"))
                ctx.assertLiveSlots()
                return assertNotNull(h.receipt(sequence)).also { assertEquals(SandboxCommandStatus.APPLIED, it.status) }
            }
            var cell = -1
            repeat(32) {
                val id = assertNotNull(issue("/spawn-batch wave c_tank 190 130 p1").generated["wave"])
                val index = ctx.units.getValue(id).slotIndex
                if (cell >= 0) assertEquals(cell, index)
                cell = index
                val generation = ctx.currentStepState.slots.slotGeneration(index)
                issue("/destroy $id")
                assertNull(ctx.currentStepState.slots[index])
                assertTrue(ctx.currentStepState.slots.slotGeneration(index) > generation)
            }
        }
    }

    @Test fun sustainedBeamsRecycleAtTheObservedHighWaterMark() {
        OfflineSandboxHost(input).use { host ->
            val ctx = host.context
            val state = ctx.currentStepState
            val shots = state.units.values.take(96).mapIndexed { i, unit ->
                MutableProjectile(1000L + i, unit.unitId, null, unit.position, 0.0, 100.0,
                    Position(0.0, 0.0), 0f, 0.0, 0.0, beam = true).also(ctx.combat::registerProjectile)
            }
            assertEquals(96, state.activeBeamsBySource.size)
            val first = shots.first()
            val table = state.activeBeamsBySource.getValue(first.sourceUnitId)
            assertTrue(ctx.combat.retireProjectile(first))
            ctx.combat.registerProjectile(first.copy(objectId = 9000))
            assertSame(table, state.activeBeamsBySource.getValue(first.sourceUnitId))
            val work = state.fork(com.rustedwarfare.reforge.core.navigation.PathSearchRollback())
            val known = java.util.IdentityHashMap<Any, Boolean>()
            work.activeBeamsBySource.values.forEach { known[it] = true }
            assertEquals(96, known.size)
            var recycled = work
            repeat(10) {
                recycled.prepareForRecycle()
                recycled = state.fork(com.rustedwarfare.reforge.core.navigation.PathSearchRollback(), recycleFrom = recycled)
                assertEquals(96, recycled.activeBeamsBySource.size)
                for ((id, inner) in recycled.activeBeamsBySource) {
                    assertTrue(known.containsKey(inner))
                    assertSame(inner, recycled.slots.beamsOf(recycled.units.getValue(id)))
                    assertNotSame(state.activeBeamsBySource[id], inner)
                }
            }
        }
    }

    @Test fun unchangedQueuesAndStableDirectoryAvoidRepeatedLookups() {
        OfflineSandboxHost(input).use { host ->
            val ctx = host.context
            val state = ctx.currentStepState
            val group = assertNotNull(ctx.requestGroupMove("p1", listOf("coast-7", "coast-9"), Position(860.0, 220.0)))
            val unit = state.units.getValue("coast-7")
            unit.taskQueue = unit.taskQueue.append(UnitTask(UnitTaskKind.MOVE, "first", group.click))
            val groups = state.queuedTaskGroups
            val cache = state.slots.taskGroups
            groups["first"] = group
            cache.prune(groups, state.slots)
            val before = cache.rebuiltRows
            assertTrue(before > 0)
            repeat(256) { cache.prune(groups, state.slots) }
            assertEquals(before, cache.rebuiltRows)
            assertSame(group, groups["first"])
            groups["second"] = group
            unit.taskQueue = unit.taskQueue.replaceHead(UnitTask(UnitTaskKind.MOVE, "second", group.click))
            cache.prune(groups, state.slots)
            cache.prune(groups, state.slots)
            assertEquals(listOf("second"), groups.keys.toList())
            unit.taskQueue = unit.taskQueue.pop()
            cache.prune(groups, state.slots)
            assertTrue(groups.isEmpty())
        }
    }

    @Test fun ephemeralAddressesSurviveRollbackButNeverCrossTheWire() {
        OfflineSandboxHost(input).use { host ->
            val ctx = host.context
            val recorder = ReplayRecorder(host, ReplayIdentity("test", "0".repeat(64), "map"), 1)
            host.advance(Step(0, 1.0, "sim-tick"))
            recorder.committed()
            val before = ctx.currentStepState
            val unit = before.units.getValue("coast-7")
            assertFails { ctx.advanceWithInjectedFailureForTest(Step(1, 1.0, "sim-tick")) }
            assertSame(before, ctx.currentStepState)
            assertSame(unit, before.slots[unit.slotIndex])
            val tape = recorder.snapshot()
            val bytes = tape.encode().decodeToString()
            val save = tape.anchors.single().save
            val payload = SaveEnvelope.verify(save.inputStream(), save.size.toLong(), "slot-1", true).second!!
            val raw = java.util.zip.GZIPInputStream(payload.inputStream()).use { it.readBytes().decodeToString() }
            for (key in listOf("slotIndex", "slotGeneration", "playerIndex")) {
                for (type in listOf(Observation::class.java, PlayerObservation::class.java, ReplayTape::class.java,
                    com.rustedwarfare.reforge.core.ai.AiCommandSink::class.java)) {
                    assertFalse(type.declaredFields.any { it.name == key } || type.methods.any { it.name.equals("get$key", true) })
                }
                assertFalse(key in bytes || key in raw)
            }
            ReplayDriver(tape, input.map, units, 0).use { driver ->
                val restored = driver.host.context.currentStepState
                assertNotSame(before.slots, restored.slots)
                restored.units.values.filter { it.alive }.forEachIndexed { i, u ->
                    assertEquals(i, u.slotIndex)
                    assertSame(u, restored.slots[i])
                }
            }
        }
    }
}

internal fun SimulationContext.assertLiveSlots() {
    val cells = currentStepState.slots
    val seen = mutableSetOf<Int>()
    for (u in units.values) {
        if (!u.alive || u.reclaimed) {
            assertEquals(-1, u.slotIndex, u.unitId)
            continue
        }
        assertTrue(seen.add(u.slotIndex))
        assertSame(u, cells[u.slotIndex])
        assertEquals(u.ownerPlayerId, currentScenario!!.players[cells.playerIndex(u.slotIndex)].playerId)
    }
    for (i in 0 until cells.limit) assertEquals(i in seen, cells[i] != null)
}
