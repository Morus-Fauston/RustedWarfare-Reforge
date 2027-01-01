package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.PathSearchRollback
import com.rustedwarfare.reforge.core.ai.TacticalBattle
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import com.rustedwarfare.reforge.core.sim.economy.UnitRegistration
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import java.lang.reflect.Modifier
import kotlin.test.*

class CandidatePoolTest {
    @Test fun allAiSpectatorNeverReceivesHostOrders() {
        val base = CombatTestContent.scenario()
        val stock = base.unitDefinitions.getValue("c_tank")
        val ship = UnitDefinition("ship", stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement.copy(type = MovementType.HOVER), emptySet(),
            durability = DurabilityProfile(210.0, null), mass = stock.mass, transport = TransportProfile.AUTHORED,
            transportSettings = TransportSettings(2, MovementType.LAND, TransportUnloadTerrain.EITHER, 2))
        val ai = base.copy(
            players = base.players.map { it.copy(control = PlayerControl.AI) },
            unitDefinitions = base.unitDefinitions + (ship.id to ship),
            units = listOf(base.units[0], base.units[1].copy(typeId = ship.id),
                UnitSpawn("p", "p2", stock.id, Position(526.0, 210.0), 0.0)),
            combatContract = CombatContract(12345, -1, mapOf("a" to 8L, "b" to 9L, "p" to 10L), 11L),
        )
        OfflineSandboxHost(ai).use { host ->
            val ctx = host.context
            val goal = Position(280.0, 210.0)
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("go", "p1", "a", goal, ctx.world)))
            repeat(2) { step ->
                if (step == 1) {
                    assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("load", "p2", "p", "b", LoadDirection.INTO, ctx.world)))
                }
                ctx.advance(tick(step))
                val raw = ctx.observe().units.first { it.unitId == "a" }
                assertNotNull(raw.moveTarget)
                val visible = ctx.observeSpectatorFullMap(ctx.world).units
                assertEquals(3 - step, visible.size)
                val shown = visible.first { it.unitId == "a" }
                assertNull(shown.moveTarget)
                assertNull(shown.cooldown)
                assertNull(shown.attackTargetId)
                assertTrue(shown.tasks.isEmpty() && shown.pathPoints.isEmpty())
                assertEquals(raw.position, shown.position)
            }
        }
    }

    @Test fun specialSystemsReusePrivateLanesAndIsolatePointDefenseOnAbort() {
        OfflineSandboxHost(scene()).use { host ->
            val ctx = host.context
            val clock = SimHotspotCollector()
            ctx.hotspotCollector = clock
            fun unit() = ctx.currentStepState.units.getValue("a")
            unit().pointDefense = MutablePointDefense(0.1f, true)
            val slots = arrayOfNulls<SpecialSystemsRuntime>(2)
            repeat(8) { step ->
                ctx.advanceInternal(tick(step)) {
                    unit().shield = step.toFloat()
                    unit().energy = 200f - step
                    assertNotNull(unit().ensureMutablePointDefense()).energy = step / 10f
                }.ensureMaterialized()
                val current = assertNotNull(unit().specialRuntime)
                if (step >= 4) assertSame(slots[step % 2], current)
                slots[step % 2] = current
            }
            assertNotSame(slots[0]?.pointDefense, slots[1]?.pointDefense)
            val before = assertNotNull(unit().specialRuntime).forkCopy()
            val costs = clock.snapshotNanos()
            assertFailsWith<IllegalStateException> {
                ctx.advanceInternal(tick(8), injectFailureAfterUpdate = true) {
                    unit().shield = 900f
                    unit().energy = 0f
                    assertNotNull(unit().ensureMutablePointDefense()).exhausted = false
                }
            }
            assertEquals(before, unit().specialRuntime)
            assertContentEquals(costs, clock.snapshotNanos())
            ctx.advance(tick(8)).ensureMaterialized()
            assertEquals(9, clock.stepsRecorded)
            assertEquals(clock.completedNanos, clock.snapshotNanos().sum())
            assertEquals(before, unit().specialRuntime)
        }
    }

    @Test fun idleTailIsRetiredWhileLiveCellsKeepTheirShells() {
        OfflineSandboxHost(scene()).use { host ->
            val source = host.context.currentStepState.units.getValue("a").copy()
            val pool = StepCopyPool()
            source.slotIndex = 0
            val first = pool.unit(source, 1)
            source.slotIndex = 127
            val last = pool.unit(source, 1)
            repeat(4) {
                pool.begin()
                source.slotIndex = 0
                assertSame(first, pool.unit(source, 2L + it))
            }
            source.slotIndex = 127
            assertNotSame(last, pool.unit(source, 6))
        }
    }

    @Test fun openingTerrainDiscoveryDoesNotPinAnOversizedScratchTable() {
        val pool = StepCopyPool()
        val opening = (0 until 8192).associate { (it to 3) to 4L }
        val large = pool.discovery(0, opening)
        assertEquals(opening, large)
        val small = linkedMapOf((3 to 2) to 9L, (2 to 4) to 3L)
        val steady = pool.discovery(0, small)
        assertTrue(large !== steady)
        assertEquals(small.entries.toList(), steady.entries.toList())
        val next = pool.discovery(0, linkedMapOf((2 to 4) to 5L, (3 to 2) to 13L))
        assertSame(steady, next)
        assertEquals(listOf((2 to 4) to 5L, (3 to 2) to 13L), next.toList())
        assertEquals(9L, small.getValue(3 to 2))
    }

    private fun scene() = BuildingTestContent.scenario().copy(
        matchRulesContract = MatchRulesContract(),
        automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
    )
    private fun tick(i: Int) = Step(i.toLong(), 1.0, "sim-tick")

    @Test fun consumedFramesAlternateTwoStateAndEntityGraphs() {
        OfflineSandboxHost(scene()).use { h ->
            val ctx = h.context
            ctx.observe().ensureMaterialized()
            val owners = arrayOfNulls<List<Any>>(2)
            repeat(30) { i ->
                ctx.advance(tick(i)).ensureMaterialized()
                val state = ctx.currentStepState
                check(state.canSafelyRecycle())
                val unit = state.units.getValue("a")
                val stats = assertNotNull(state.matchRuntime)
                val keys = listOf(state, unit, checkNotNull(unit.combat), stats, stats.participants.getValue("p1"),
                    state.cohortMissions, state.terrainSpace, state.spatialIndex)
                val lane = i % 2
                if (i >= 2) keys.forEachIndexed { n, key -> assertSame(owners[lane]!![n], key, "lane=$lane index=$n") }
                if (i >= 1) keys.forEachIndexed { n, key -> assertNotSame(owners[1 - lane]!![n], key) }
                owners[lane] = keys
            }
        }
    }

    @Test fun projectileAndDiscoveryBuffersReuseAndOverwriteAllFields() {
        OfflineSandboxHost(scene()).use { h ->
            val ctx = h.context
            val source = ctx.currentStepState
            val unit = source.units.getValue("a")
            val projectile = MutableProjectile(ctx.allocateObjectId(), "a", "b", unit.position, 44.0, 90.0,
                Position(1.0, 2.0), 1f, 1.0, 10.0, intercepted = true, beam = true, instant = true)
            ctx.combat.registerProjectile(projectile)
            source.pendingKnowledgeDiscoveries["p1"] = linkedMapOf((1 to 2) to 3L)
            val work = source.fork(PathSearchRollback())
            val firstShot = work.projectiles.single()
            val firstMap = work.pendingKnowledgeDiscoveries.getValue("p1")
            work.prepareForRecycle()
            val other = MutableProjectile(91L, "b", null, Position(99.0, 14.0), 77.0, 6.0,
                Position(1.0, 9.0), 2f, 2.0, 3.0, height = 3.0, age = 4f, sourceOwnerId = "p2")
            other.targetCell = 2
            other.targetGeneration = 111
            source.projectiles[0] = other
            source.pendingKnowledgeDiscoveries["p1"] = linkedMapOf((3 to 4) to 5L)
            val next = source.fork(PathSearchRollback(), work)
            val shot = next.projectiles.single()
            assertSame(firstShot, shot)
            assertNotSame(other, shot)
            assertEquals(snapshot(other), snapshot(shot))
            assertTrue(next.activeBeamsBySource.isEmpty())
            assertSame(firstMap, next.pendingKnowledgeDiscoveries["p1"])
            assertNotSame(firstMap, source.pendingKnowledgeDiscoveries["p1"])
            assertEquals(source.pendingKnowledgeDiscoveries, next.pendingKnowledgeDiscoveries)
        }
    }

    @Test fun staleObservationSurvivesMultipleRecyclesWithoutForcingPayload() {
        OfflineSandboxHost(scene()).use { h ->
            val ctx = h.context
            repeat(4) { ctx.advance(tick(it)).ensureMaterialized() }
            val frame = ctx.advance(tick(4))
            val retained = ctx.currentStepState
            val unit = retained.units.getValue("a")
            val old = unit.position
            assertFalse(retained.canSafelyRecycle())
            repeat(16) { i ->
                ctx.advanceInternal(tick(5 + i)) {
                    val moved = ctx.units.getValue("a")
                    moved.position = Position(130.0 + i, old.y)
                    ctx.spatialIndex.relocate(moved)
                }.ensureMaterialized()
                assertNotSame(retained, ctx.currentStepState)
                assertNotSame(unit, ctx.units.getValue("a"))
            }
            assertFalse(frame.isMaterialized)
            assertEquals(old, frame.units.first { it.unitId == "a" }.position)
            assertTrue(retained.canSafelyRecycle())
            assertNotEquals(old, ctx.units.getValue("a").position)
        }
    }

    @Test fun reuseAfterSlotTurnoverPreservesAliasesAndDetachesComponentsOnWrite() {
        OfflineSandboxHost(scene()).use { h ->
            val src = h.context.currentStepState.units.getValue("a")
            val pool = StepCopyPool()
            val primary = checkNotNull(src.combat)
            val secondary = primary.copy(cooldown = 11.0, warmup = 0.375, idleTimer = 8f, targetId = "b")
            src.namedWeaponSlots = arrayOf(primary, secondary)
            src.constructionPreparation = 3f
            src.heightPhase = 2.0
            val dst = pool.unit(src, 8L)
            val guns = checkNotNull(dst.namedWeaponSlots)
            assertSame(dst.combat, guns[0])
            assertNotSame(primary, guns[0])
            assertNotSame(secondary, guns[1])
            assertSame(src.builderRuntime, dst.builderRuntime)
            assertSame(src.flightRuntime, dst.flightRuntime)
            dst.heightPhase++
            dst.constructionPreparation++
            guns[1].cooldown = 0.0
            assertEquals(11.0, secondary.cooldown)
            assertEquals(2.0, src.heightPhase)
            assertEquals(3f, src.constructionPreparation)

            val replacement = src.copy(unitId = "replacement", objectId = 100L, ownerPlayerId = "p2",
                updateKey = "new-order", health = 5.0, heading = -3.0, speed = 0.23, stateFlags = 17,
                namedWeaponSlots = arrayOf(secondary, primary))
            replacement.slotIndex = src.slotIndex
            val rebound = pool.unit(replacement, 10L)
            assertSame(dst, rebound)
            assertSame(guns, rebound.namedWeaponSlots)
            assertSame(rebound.combat, guns[1])
            assertNotSame(guns[0], guns[1])
            assertEquals(snapshot(replacement.forkCopy(10L)), snapshot(rebound))
            assertEquals(snapshot(secondary), snapshot(guns[0]))
            assertEquals(snapshot(primary), snapshot(guns[1]))
            val wreck = replacement.copy(health = 0.0)
            val independent = wreck.forkCopy(1L)
            assertNotSame(wreck.combat, independent.combat)
            assertNotSame(wreck.namedWeaponSlots, independent.namedWeaponSlots)
            assertSame(independent.combat, independent.namedWeaponSlots!![1])
            assertNotSame(secondary, independent.namedWeaponSlots!![0])
            val unarmed = replacement.copy(combat = null, namedWeaponSlots = null)
            unarmed.slotIndex = src.slotIndex
            val stripped = pool.unit(unarmed, 12L)
            assertSame(dst, stripped)
            assertNull(stripped.combat)
            assertNull(stripped.namedWeaponSlots)
        }
    }

    @Test fun replacingMissionMembershipAndLapHistoryNeverAliasesTheSource() {
        val registry = CohortMissionRegistry()
        val rec = CohortMissionRecord(7, "p1", CohortMissionKind.PATROL, linkedSetOf("a", "b"))
        registry.missions[rec.key] = rec
        rec.activeLapArrivalsByLegId[1] = linkedSetOf("b")
        rec.patrolLegs.add(PatrolLegSpec(1).apply { addMemberSlot("a", Position(1.0, 2.0), 5.0) })
        val work = registry.fork()
        val retained = work.missions.getValue(rec.key)
        retained.activeMembers.remove("a")
        retained.activeLapArrivalsByLegId.getValue(1).add("c")
        retained.patrolLegs.single().addMemberSlot("x", Position(3.0, 7.0), 4.0)
        assertEquals(listOf("a", "b"), rec.activeMembers.toList())
        assertEquals(setOf("b"), rec.activeLapArrivalsByLegId.getValue(1))
        assertEquals(setOf("a"), rec.patrolLegs.single().slotByUnitId.keys)
        rec.activeMembers.remove("a")
        rec.activeMembers.add("a")
        rec.patrolLegs.clear()
        rec.activeLapArrivalsByLegId.clear()
        assertSame(retained, registry.fork(work).missions.getValue(rec.key))
        assertEquals(listOf("b", "a"), retained.activeMembers.toList())
        assertTrue(retained.patrolLegs.isEmpty())
        assertTrue(retained.activeLapArrivalsByLegId.isEmpty())
    }

    @Test fun immutableRowsPreserveKeysOnReplacementAndNeverWriteThrough() {
        val ids = listOf("Aa", "BB", "x")
        val original = FrozenRows.snapshot(null, ids, listOf(2, 5, 9), 16)
        val changed = FrozenRows.snapshot(original, ids, listOf(3, 5, 7), 16)
        val reordered = FrozenRows.snapshot(changed, ids.reversed(), listOf(4, 8, 6), 16)
        assertEquals(mapOf("Aa" to 2, "BB" to 5, "x" to 9), original)
        assertEquals(mapOf("Aa" to 3, "BB" to 5, "x" to 7), changed)
        assertEquals(mapOf("Aa" to 6, "BB" to 8, "x" to 4), reordered)
        val before = FrozenRows.replace(linkedMapOf("x" to 0, "BB" to 1, "Aa" to 3), "x", 5)
        val after = FrozenRows.replace(before, "BB", 2)
        assertEquals(listOf("x", "BB", "Aa"), after.keys.toList())
        assertEquals(listOf(5, 1, 3), before.values.toList())
        assertEquals(listOf(5, 2, 3), after.values.toList())
    }

    @Test fun matchingCardinalityDoesNotHideKeyTurnover() {
        val table = hashMapOf("a" to 1, "b" to 2)
        val incoming = mapOf("b" to 3, "c" to 4)
        table.syncLookup(incoming)
        assertEquals(incoming, table)
        OfflineSandboxHost(scene()).use { host ->
            val src = host.context.currentStepState
            val dst = src.fork(PathSearchRollback())
            dst.prepareForRecycle()
            val first = src.units.keys.first()
            src.units[first] = checkNotNull(src.units.remove(first))
            assertSame(dst, src.fork(PathSearchRollback(), dst))
            assertEquals(src.units.keys.toList(), dst.units.keys.toList())
            assertEquals(src.units.keys.toList(), dst.units.values.map { it.unitId })
            dst.prepareForRecycle()
            val last = src.units.remove(first)!!
            src.slots.release(last)
            src.spatialIndex.remove(first)
            assertEquals(src.units.keys, src.fork(PathSearchRollback(), dst).units.keys)
        }
    }

    @Test fun searchScrubbingAndCellReuseCannotReachThroughAnOwnedWreck() {
        val input = scene()
        OfflineSandboxHost(input).use { h ->
            val parent = h.context
            repeat(4) { parent.advance(tick(it)).ensureMaterialized() }
            val cell = parent.units.getValue("a").slotIndex
            parent.advanceInternal(tick(4)) {
                val victim = parent.units.getValue("a")
                victim.health = 0.0
                parent.combat.processDeath(victim, "p2")
            }.ensureMaterialized()
            val wreck = parent.units.getValue("a")
            assertFalse(wreck.alive)
            val gun = checkNotNull(wreck.combat)
            gun.offset = Position(1.0, 2.0)
            gun.randomCounter = 73
            val before = snapshot(gun)
            val child = parent.forkForForwardSearch("p1", 73)
            try {
                val copied = checkNotNull(child.units.getValue("a").combat)
                assertEquals(before, snapshot(gun))
                assertNotSame(gun, copied)
                assertEquals(0, copied.randomCounter)
                copied.randomCounter = 105
                assertEquals(73, gun.randomCounter)
                gun.randomCounter = 42
                val held = snapshot(copied)
                parent.advanceInternal(tick(5)) {
                    val replacement = UnitRegistration.sandbox(parent.currentStepState, input,
                        SandboxCommand.Spawn("c_tank", Position(190.0, 130.0), "p1"), "next")
                    assertEquals(cell, replacement.slotIndex)
                    checkNotNull(replacement.combat).randomCounter = 27
                }.ensureMaterialized()
                parent.advance(tick(6)).ensureMaterialized()
                assertSame(gun, parent.units.getValue("next").combat)
                assertEquals(held, snapshot(copied))
            } finally { child.close() }
        }
    }

    @Test fun simultaneousPatrolSplitsKeepTheSameIdsInRestoredAndFreshLanes() {
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 52 to 52), (1..6).map {
            UnitSpawn("patrol-$it", "p1", "c_tank", Position(310.0 + it * 50, 350.0), 0.0)
        })
        fun order(ctx: SimulationContext, ids: List<Int>, append: Boolean, target: Position) {
            assertTrue(ctx.submitCohortBatch(ids.map {
                PatrolAction("leg-$append-$it", "p1", "patrol-$it", target, append, ctx.world)
            }).all { it is ActionResult.Accepted })
        }
        val live = TacticalBattle.open(input)
        try {
            order(live, listOf(1, 2, 3), false, Position(730.0, 330.0))
            order(live, listOf(4, 5, 6), false, Position(730.0, 460.0))
            live.advance(tick(0)).ensureMaterialized()
            val buffer = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(buffer)).writeWorld(live)
            val resumed = CheckpointReader(DataInputStream(buffer.toByteArray().inputStream())).readWorld(
                input.map, input.unitDefinitions,
            ).context
            try {
                fun split(ctx: SimulationContext): List<Long> {
                    ctx.observe().ensureMaterialized()
                    ctx.advance(tick(1)).ensureMaterialized()
                    ctx.advance(tick(2)).ensureMaterialized()
                    order(ctx, listOf(4, 5, 1, 2), true, Position(510.0, 710.0))
                    return (1..6).map { checkNotNull(ctx.units.getValue("patrol-$it").headTask?.cohortMissionId) }
                }
                val expected = split(live)
                assertEquals(expected, split(resumed))
                assertEquals(listOf(3L, 3L, 1L, 4L, 4L, 2L), expected)
                val hashes = CheckpointContinuityTest()
                for (ctx in listOf(live, resumed)) ctx.enableStepDiagnostics(ctx.world)
                for (i in 3L..9L) assertEquals(hashes.sample(live, i), hashes.sample(resumed, i))
            } finally { resumed.close() }
        } finally { live.close() }
    }

    private fun snapshot(value: Any) = value.javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        .associate { field ->
            field.isAccessible = true
            val v: Any? = field.get(value)
            field.name to if (v is Array<*>) v.contentDeepToString() else v.toString()
        }

    private fun snapshot(state: StepState) = buildList {
        state.units.values.forEach { add(snapshot(it)) }
        state.projectiles.forEach { add(snapshot(it)) }
        state.matchRuntime!!.participants.values.forEach { add(snapshot(it)) }
    }

    @Test fun failedLiveStepDiscardsDirtySlotWithoutChangingTenDomains() {
        val input = scene()
        OfflineSandboxHost(input).use { host ->
            OfflineSandboxHost(input).use { twin ->
                val ctx = host.context
                val control = twin.context
                for (c in listOf(ctx, control)) {
                    c.enableStepDiagnostics(c.world)
                    repeat(5) { c.advance(tick(it)).ensureMaterialized() }
                }
                val previous = ctx.currentStepState
                val before = snapshot(previous)
                val oracle = CheckpointContinuityTest()
                val baseline = oracle.domains(control, control.observe())
                lateinit var dirty: StepState
                val failure = assertFailsWith<IllegalStateException> {
                    ctx.advanceInternal(tick(5), injectFailureAfterUpdate = true) {
                        dirty = ctx.currentStepState
                        val a = dirty.units.getValue("a")
                        a.position = Position(130.0, a.position.y)
                        dirty.spatialIndex.relocate(a)
                        a.health = checkNotNull(a.health) - 1.0
                        dirty.cohortMissions.bumpPlayerRevision("p1")
                        dirty.productionLedger = dirty.productionLedger!!.refund("p1", 40L)
                        dirty.matchRuntime!!.participants.getValue("p1").totalIncomeCredits += 40.0
                        UnitRegistration.sandbox(dirty, input, SandboxCommand.Spawn("c_tank", Position(190.0, 210.0), "p1"), "new")
                        ctx.combat.registerProjectile(MutableProjectile(ctx.allocateObjectId(), "a", "b", a.position, 0.0,
                            5.0, Position(0.0, 0.0), 0f, 1.0, 50000.0, instant = true))
                    }
                }
                if (failure.message != "Injected candidate step failure") throw failure
                assertTrue("new" in dirty.units)
                assertFalse(dirty.units.getValue("b").alive)
                assertTrue(dirty.pendingProjectileEvents.any { it.kind == "impact" })
                assertNotEquals(previous.cohortMissions.revisionForPlayer("p1"), dirty.cohortMissions.revisionForPlayer("p1"))
                assertNotEquals(previous.matchRuntime!!.participants.getValue("p1").totalIncomeCredits,
                    dirty.matchRuntime!!.participants.getValue("p1").totalIncomeCredits)
                assertSame(previous, ctx.currentStepState)
                assertEquals(before, snapshot(previous))
                assertEquals(11, baseline.size)
                assertEquals(baseline, oracle.domains(ctx, ctx.observe()))
                for (i in 5L..24L) {
                    assertEquals(oracle.sample(control, i), oracle.sample(ctx, i))
                    assertNotSame(dirty, ctx.currentStepState)
                }
            }
        }
    }
}
