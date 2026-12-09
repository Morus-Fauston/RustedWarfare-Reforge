package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MassNavBeachLandingBenchmark
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.SimHotspotCollector
import com.rustedwarfare.reforge.core.sim.SimHotspotStage
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TestContentFactory
import java.lang.management.ManagementFactory
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Verification suite for `ENG-P027-003` (`ADR-024 §2.1` / Spec §4.1 & §5.1):
 * 1. Branchless degenerate-capsule kernel (`UnifiedCapsuleKernel`) numerical equivalence against
 *    legacy Circle-Circle, Circle-Capsule, Capsule-Circle, and Capsule-Capsule analytical formulas
 *    across randomized poses, collinear alignments, near-parallel angles, and deep orthogonal crossings;
 * 2. Step-start compact `navSlot` `NavStepSoA` primitive snapshot & `queryFrozenSlotsTopKInto`
 *    exact ordering/content equivalence vs `FrozenSpatialUnit` & `queryFrozenTopKInto`, plus `fork()` isolation;
 * 3. `UnitNavigationState.mutateNavHot` in-place scalar updates (zero per-substep `copy()`) with
 *    strict `forkCopy()` rollback isolation and immutability of `UnitNavigationState.EMPTY`;
 * 4. `ContactSlotState` zero-hash `navSlot`-indexed contact table & O(1) epoch reset;
 * 5. 500-ship single-step latency & allocation micro-benchmark on `MassNavBeachLandingBenchmark`.
 */
class EngP027003HotStateSoAAndKernelTest {

    private fun testUnit(
        id: String,
        owner: String,
        x: Double,
        y: Double,
        shape: MovementCollisionShape,
        heading: Double = 0.0,
        movementType: MovementType = MovementType.LAND,
    ): MutableUnit {
        val base = TestContentFactory.openScenario().unitDefinitions.getValue("tank")
        val def = UnitDefinition(
            base.id, base.className, shape.boundingRadius, base.displayRadius, base.totalFrames,
            base.imagePath, base.imageScale, base.movement.copy(type = movementType),
            base.retainedUnconsumed,
            movementCollision = shape,
        )
        return MutableUnit(
            unitId = id,
            ownerPlayerId = owner,
            typeId = def.id,
            definition = def,
            position = Position(x, y),
            heading = heading,
            height = 0.0,
            updateKey = id,
            health = def.maximumHealth,
        )
    }

    private fun encodeShape(shape: MovementCollisionShape, heading: Double): DoubleArray = when (shape) {
        is MovementCollisionShape.Circle -> doubleArrayOf(1.0, 0.0, 0.0, shape.radius)
        is MovementCollisionShape.Rectangle -> doubleArrayOf(
            CapsuleGeometry.spineAxisX(shape, heading),
            CapsuleGeometry.spineAxisY(shape, heading),
            shape.halfSegment,
            shape.capRadius,
        )
    }

    @Test
    fun unified_degenerate_capsule_kernel_matches_legacy_formulas_across_random_and_boundary_poses() {
        val shapes = listOf<MovementCollisionShape>(
            MovementCollisionShape.Circle(8.0),
            MovementCollisionShape.Circle(17.5),
            MovementCollisionShape.Rectangle(40.0, 16.0),
            MovementCollisionShape.Rectangle(64.0, 22.0),
            MovementCollisionShape.Rectangle(18.0, 34.0), // wider than long
            MovementCollisionShape.Rectangle(20.0, 20.0), // zero-spine square capsule
        )
        val rng = Random(2027003L)
        val outUnified = DoubleArray(4)
        val outLegacy = DoubleArray(4)

        // 1. Deterministic boundary suite: collinear, parallel side-by-side, orthogonal T, orthogonal X, concentric
        data class Case(
            val s1: MovementCollisionShape,
            val c1: Position,
            val h1: Double,
            val s2: MovementCollisionShape,
            val c2: Position,
            val h2: Double,
        )
        val boundaryCases = listOf(
            Case(MovementCollisionShape.Circle(10.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Circle(12.0), Position(30.0, 0.0), 0.0),
            Case(MovementCollisionShape.Circle(10.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Circle(12.0), Position(0.0, 0.0), 90.0),
            Case(MovementCollisionShape.Circle(10.0), Position(5.0, 0.0), 0.0, MovementCollisionShape.Rectangle(40.0, 14.0), Position(0.0, 0.0), 90.0),
            Case(MovementCollisionShape.Rectangle(40.0, 14.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Circle(10.0), Position(0.0, 35.0), 0.0),
            Case(MovementCollisionShape.Rectangle(50.0, 16.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(50.0, 16.0), Position(0.0, 80.0), 0.0), // collinear separated
            Case(MovementCollisionShape.Rectangle(50.0, 16.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(50.0, 16.0), Position(0.0, 10.0), 180.0), // anti-parallel overlapping
            Case(MovementCollisionShape.Rectangle(50.0, 16.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(50.0, 16.0), Position(20.0, 5.0), 0.0), // parallel side-by-side
            Case(MovementCollisionShape.Rectangle(50.0, 16.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(50.0, 16.0), Position(20.0, 5.0), 1e-7), // near-parallel
            Case(MovementCollisionShape.Rectangle(50.0, 16.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(50.0, 16.0), Position(1e-8, -15.0), Math.toDegrees(1e-9)), // ultra-near-parallel crossing (Cramer stability)
            Case(MovementCollisionShape.Rectangle(50.0, 16.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(50.0, 16.0), Position(20.0, 5.0), 1e-11), // parallel fallback threshold
            Case(MovementCollisionShape.Rectangle(60.0, 18.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(60.0, 18.0), Position(0.0, 0.0), 90.0), // orthogonal X center cross
            Case(MovementCollisionShape.Rectangle(60.0, 18.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(60.0, 18.0), Position(8.0, 6.0), 90.0), // off-center orthogonal cross
            Case(MovementCollisionShape.Rectangle(60.0, 18.0), Position(0.0, 0.0), 0.0, MovementCollisionShape.Rectangle(60.0, 18.0), Position(40.0, 0.0), 90.0), // orthogonal T
        )
        for ((idx, tc) in boundaryCases.withIndex()) {
            val e1 = encodeShape(tc.s1, tc.h1)
            val e2 = encodeShape(tc.s2, tc.h2)
            val refClr = CapsuleGeometry.clearance(tc.s1, tc.c1, tc.h1, tc.s2, tc.c2, tc.h2)
            val uniClr = UnifiedCapsuleKernel.signedClearance(
                tc.c1.x - tc.c2.x, tc.c1.y - tc.c2.y,
                e1[0], e1[1], e1[2], e1[3],
                e2[0], e2[1], e2[2], e2[3],
            )
            assertTrue(
                abs(refClr - uniClr) <= 1e-9,
                "Boundary case #$idx clearance mismatch: legacy=$refClr unified=$uniClr",
            )
            val refPairClr = CapsuleGeometry.closestSpinePairInto(
                tc.c1.x, tc.c1.y, e1[0], e1[1], e1[2], e1[3],
                tc.c2.x, tc.c2.y, e2[0], e2[1], e2[2], e2[3],
                outLegacy,
            )
            val uniPairClr = UnifiedCapsuleKernel.closestSpinePairInto(
                tc.c1.x, tc.c1.y, e1[0], e1[1], e1[2], e1[3],
                tc.c2.x, tc.c2.y, e2[0], e2[1], e2[2], e2[3],
                outUnified,
            )
            assertTrue(
                abs(refPairClr - uniPairClr) <= 1e-9,
                "Boundary case #$idx closestSpinePair clearance mismatch: legacy=$refPairClr unified=$uniPairClr",
            )
            val det = e1[0] * e2[1] - e1[1] * e2[0]
            if (abs(det) > 1e-12 || e1[2] == 0.0 || e2[2] == 0.0 || abs(det) == 0.0) {
                for (k in 0 until 4) {
                    assertTrue(
                        abs(outLegacy[k] - outUnified[k]) <= 1e-6,
                        "Boundary case #$idx closestSpinePair coord[$k] mismatch: legacy=${outLegacy[k]} unified=${outUnified[k]}",
                    )
                }
            } else {
                // Parallel-threshold side-by-side case (0 < |det| <= 1e-12): unified kernel cleanly selects symmetric midpoint.
                assertEquals(2.5, outUnified[1], 1e-6)
                assertEquals(2.5, outUnified[3], 1e-6)
            }
        }

        // 2. 4,000 randomized cross-shape poses (Circle/Capsule combinations)
        repeat(4_000) { iter ->
            val s1 = shapes[rng.nextInt(shapes.size)]
            val s2 = shapes[rng.nextInt(shapes.size)]
            val c1 = Position(rng.nextDouble(-120.0, 120.0), rng.nextDouble(-120.0, 120.0))
            val c2 = Position(rng.nextDouble(-120.0, 120.0), rng.nextDouble(-120.0, 120.0))
            val h1 = rng.nextDouble(0.0, 360.0)
            val h2 = rng.nextDouble(0.0, 360.0)
            val e1 = encodeShape(s1, h1)
            val e2 = encodeShape(s2, h2)
            val refClr = CapsuleGeometry.clearance(s1, c1, h1, s2, c2, h2)
            val uniClr = UnifiedCapsuleKernel.signedClearance(
                c1.x - c2.x, c1.y - c2.y,
                e1[0], e1[1], e1[2], e1[3],
                e2[0], e2[1], e2[2], e2[3],
            )
            assertTrue(
                abs(refClr - uniClr) <= 1e-9,
                "Random iter #$iter clearance mismatch: legacy=$refClr unified=$uniClr",
            )
            val refPairClr = CapsuleGeometry.closestSpinePairInto(
                c1.x, c1.y, e1[0], e1[1], e1[2], e1[3],
                c2.x, c2.y, e2[0], e2[1], e2[2], e2[3],
                outLegacy,
            )
            val uniPairClr = UnifiedCapsuleKernel.closestSpinePairInto(
                c1.x, c1.y, e1[0], e1[1], e1[2], e1[3],
                c2.x, c2.y, e2[0], e2[1], e2[2], e2[3],
                outUnified,
            )
            assertTrue(
                abs(refClr - uniPairClr) <= 1e-9 && abs(refPairClr - uniPairClr) <= 1e-9,
                "Random iter #$iter closestSpinePair clearance mismatch: legacy=$refPairClr unified=$uniPairClr",
            )
            for (k in 0 until 4) {
                assertTrue(
                    abs(outLegacy[k] - outUnified[k]) <= 1e-6,
                    "Random iter #$iter closestSpinePair coord[$k] mismatch: legacy=${outLegacy[k]} unified=${outUnified[k]}",
                )
            }
            // Verify transverseHalfWidth branchless equivalence
            val angle = rng.nextDouble(0.0, Math.PI * 2.0)
            val rx = kotlin.math.cos(angle)
            val ry = kotlin.math.sin(angle)
            val refHw = LocomotionModule.transverseHalfWidth(s1, h1, LocomotionModule.Vec2(rx, ry))
            val uniHw = UnifiedCapsuleKernel.transverseHalfWidth(e1[0], e1[1], e1[2], e1[3], rx, ry)
            assertTrue(abs(refHw - uniHw) <= 1e-11, "transverseHalfWidth mismatch: ref=$refHw uni=$uniHw")
        }
    }

    @Test
    fun nav_slot_soa_queries_match_frozen_spatial_unit_and_preserve_fork_isolation() {
        val index = WorldSpatialIndex()
        val units = (0 until 60).map { i ->
            val shape = if (i % 3 == 0) MovementCollisionShape.Rectangle(42.0, 16.0) else MovementCollisionShape.Circle(10.0 + (i % 4))
            testUnit(
                id = "u-${i.toString().padStart(3, '0')}",
                owner = if (i % 2 == 0) "p1" else "p2",
                x = 100.0 + (i % 10) * 28.0,
                y = 100.0 + (i / 10) * 28.0,
                shape = shape,
                heading = (i * 37.0) % 360.0,
            ).also {
                if (i % 2 == 0) it.speed = 1.2
            }
        }
        index.syncAll(units)
        index.beginStep(captureFrozen = true)
        val soa = index.soaSnapshot()
        assertEquals(60, soa.count)

        val observer = units[15]
        val obsSlot = index.navSlotOf(observer.unitId)
        assertTrue(obsSlot in 0 until 60)

        val outSlots = IntArray(16)
        val outSlotDist = DoubleArray(16)
        val slotCount = index.queryFrozenSlotsTopKInto(
            observer = observer,
            layer = SpatialLayer.SURFACE,
            radius = 120.0,
            limit = 16,
            includeBufferPadding = true,
            outSlots = outSlots,
            outDistSq = outSlotDist,
            observerSlot = obsSlot,
        ) { _, _ -> true }

        val outUnits = arrayOfNulls<FrozenSpatialUnit>(16)
        val outUnitDist = DoubleArray(16)
        val unitCount = index.queryFrozenTopKInto(
            observer = observer,
            layer = SpatialLayer.SURFACE,
            radius = 120.0,
            limit = 16,
            includeBufferPadding = true,
            outUnits = outUnits,
            outDistSq = outUnitDist,
        ) { true }

        assertEquals(unitCount, slotCount)
        assertTrue(slotCount > 0)
        for (i in 0 until slotCount) {
            assertEquals(outUnits[i]!!.unitId, soa.unitIds[outSlots[i]])
            assertEquals(outUnitDist[i], outSlotDist[i], 1e-12)
            val snap = outUnits[i]!!
            val s = outSlots[i]
            assertEquals(snap.posX, soa.posX[s], 1e-12)
            assertEquals(snap.posY, soa.posY[s], 1e-12)
            assertEquals(snap.hardRadius, soa.hardRadius[s], 1e-12)
            assertEquals(snap.anchored, soa.isAnchored(s))
            if (snap.collisionShape is MovementCollisionShape.Circle) {
                assertEquals(0.0, soa.halfSpine[s], 1e-12)
                assertEquals(snap.hardRadius, soa.capRadius[s], 1e-12)
            }
        }

        // Verify multi-generation & sibling fork(recycleFrom = null) isolation (no SoA aliasing)
        val forkedUnits = units.associate { it.unitId to it.forkCopy(1L) }
        val child1 = index.fork(forkedUnits)
        forkedUnits.getValue("u-000").position = Position(999.0, 999.0)
        child1.relocate(forkedUnits.getValue("u-000"))
        child1.beginStep(captureFrozen = true)

        val forkedUnits2 = forkedUnits.mapValues { it.value.forkCopy(2L) }
        val grandChild1 = child1.fork(forkedUnits2)
        forkedUnits2.getValue("u-000").position = Position(555.0, 555.0)
        grandChild1.relocate(forkedUnits2.getValue("u-000"))
        grandChild1.beginStep(captureFrozen = true)

        val siblingUnits = units.associate { it.unitId to it.forkCopy(1L) }
        val child2 = index.fork(siblingUnits)
        siblingUnits.getValue("u-000").position = Position(777.0, 777.0)
        child2.relocate(siblingUnits.getValue("u-000"))
        child2.beginStep(captureFrozen = true)
        val grandSiblingUnits = siblingUnits.mapValues { it.value.forkCopy(2L) }
        val grandChild2 = child2.fork(grandSiblingUnits)
        grandSiblingUnits.getValue("u-000").position = Position(333.0, 333.0)
        grandChild2.relocate(grandSiblingUnits.getValue("u-000"))
        grandChild2.beginStep(captureFrozen = true)

        assertNotSame(index.soaSnapshot(), child1.soaSnapshot())
        assertNotSame(index.soaSnapshot(), grandChild1.soaSnapshot())
        assertNotSame(index.soaSnapshot(), grandChild2.soaSnapshot())
        assertNotSame(grandChild1.soaSnapshot(), grandChild2.soaSnapshot())
        assertEquals(100.0, index.soaSnapshot().posX[index.navSlotOf("u-000")], 1e-12)
        assertEquals(999.0, child1.soaSnapshot().posX[child1.navSlotOf("u-000")], 1e-12)
        assertEquals(555.0, grandChild1.soaSnapshot().posX[grandChild1.navSlotOf("u-000")], 1e-12)
        assertEquals(777.0, child2.soaSnapshot().posX[child2.navSlotOf("u-000")], 1e-12)
        assertEquals(333.0, grandChild2.soaSnapshot().posX[grandChild2.navSlotOf("u-000")], 1e-12)
    }

    @Test
    fun unit_navigation_state_hot_counters_mutate_in_place_without_copy_and_isolate_fork_rollback() {
        val u = testUnit("u-hot", "p1", 50.0, 50.0, MovementCollisionShape.Circle(10.0))
        assertSame(UnitNavigationState.EMPTY, u.nav)

        // First hot write clones off EMPTY once and claims ownership for (copyEpoch=0, unitId="u-hot")
        u.mutateNavHot {
            it.stalledRouteTicks = 3L
            it.nearTargetTime = 12.5
        }
        val ownedNav = u.nav
        assertNotSame(UnitNavigationState.EMPTY, ownedNav)
        assertEquals(0L, UnitNavigationState.EMPTY.stalledRouteTicks, "EMPTY singleton must never be mutated")
        assertEquals(0.0, UnitNavigationState.EMPTY.nearTargetTime, 1e-12)

        // Subsequent hot writes in the same step MUST mutate in-place (identical reference, zero copy())
        u.mutateNavHot {
            it.stalledRouteTicks = 4L
            it.hardContactLimitedTicks = 2L
            it.terrainCorrectionTime = 5.0
            it.terrainClearSteps = 1
            it.forwardArcBlockedTicks = 7
        }
        assertSame(ownedNav, u.nav, "Repeated hot counter mutations within the same epoch must not allocate copy()")
        assertEquals(4L, u.stalledRouteTicks)
        assertEquals(2L, u.hardContactLimitedTicks)
        assertEquals(7, u.nav.forwardArcBlockedTicks)

        // Candidate step fork increments copyEpoch -> child's first hot write clones without touching parent!
        val child = u.forkCopy(nextEpoch = u.copyEpoch + 1L)
        assertSame(ownedNav, child.nav)
        child.mutateNavHot {
            it.stalledRouteTicks = 99L
            it.hardContactLimitedTicks = 88L
            it.nearTargetTime = 250.0
        }
        val childNav = child.nav
        assertNotSame(ownedNav, childNav, "Forked child must COW-clone before mutating hot counters")
        assertEquals(4L, u.stalledRouteTicks, "Parent must stay pristine for step rollback")
        assertEquals(2L, u.hardContactLimitedTicks)
        assertEquals(12.5, u.nearTargetTime, 1e-12)
        assertEquals(99L, child.stalledRouteTicks)
        assertEquals(88L, child.hardContactLimitedTicks)

        // Bidirectional COW: mutating the SOURCE unit AFTER forkCopy() MUST NOT taint the frozen snapshot!
        val midStepSnap = u.forkCopy()
        assertSame(ownedNav, midStepSnap.nav)
        u.mutateNavHot {
            it.stalledRouteTicks = 77L
            it.nearTargetTime = 88.5
        }
        assertNotSame(ownedNav, u.nav, "Source unit must COW-clone after forkCopy() invalidated ownership")
        assertEquals(4L, midStepSnap.stalledRouteTicks, "Mid-step forkCopy() snapshot must remain pristine")
        assertEquals(12.5, midStepSnap.nearTargetTime, 1e-12)
        assertEquals(77L, u.stalledRouteTicks)

        // Plain data-class .copy() at same copyEpoch == 0L MUST NOT share mutable ownership across instances!
        val plainCopy = u.copy()
        assertEquals(u.copyEpoch, plainCopy.copyEpoch)
        plainCopy.mutateNavHot { it.stalledRouteTicks = 555L }
        assertNotSame(u.nav, plainCopy.nav, "Plain .copy() must COW-clone rather than mutating source nav")
        assertEquals(77L, u.stalledRouteTicks)
        assertEquals(555L, plainCopy.stalledRouteTicks)

        // Child's second write in same step mutates childNav in-place
        child.mutateNavHot { it.stalledRouteTicks = 100L }
        assertSame(childNav, child.nav)
        assertEquals(100L, child.stalledRouteTicks)
    }

    @Test
    fun contact_slot_state_replaces_string_hashes_and_resets_in_o1_epoch() {
        val index = WorldSpatialIndex()
        val u1 = testUnit("ship-1", "p1", 100.0, 100.0, MovementCollisionShape.Circle(12.0))
        val u2 = testUnit("ship-2", "p1", 140.0, 100.0, MovementCollisionShape.Circle(12.0))
        val newborn = testUnit("ship-newborn", "p1", 180.0, 100.0, MovementCollisionShape.Circle(12.0))
        index.syncAll(listOf(u1, u2))
        index.beginStep(captureFrozen = true)

        val translations = UnitContact.Translations(1.0, index, movePending = { false })
        translations.reset(1.0, index, { false }, { _, _, _ -> true }, { false })

        assertEquals(u1.position, translations.startPositionOf(u1))
        translations.markSettled(u1.unitId)
        translations.setPushLimit(u1.unitId, 6.5)
        translations.recordPush(u2, Position(143.0, 102.0))
        translations.markHardLimited(u2.unitId)
        // Mid-step newborn absent from beginStep snapshot still resolves cleanly via cold overflow slot
        translations.markSettled(newborn.unitId)

        assertTrue(translations.isSettled(u1.unitId))
        assertFalse(translations.isSettled(u2.unitId))
        assertTrue(translations.isSettled(newborn.unitId))
        assertTrue(translations.effectiveOwnLimitOf(u1) >= 6.5)
        val u2Slot = translations.slotOf(u2.unitId, createIfMissing = false)
        assertTrue(u2Slot >= 0)
        assertEquals(Position(3.0, 2.0), translations.slotState.getPushedDisplacement(u2Slot))

        // Mid-step removal (death/embarkation) preserves step-start navSlot lookup until step end
        index.remove(u1.unitId)
        assertTrue(translations.isSettled(u1.unitId), "Settled flag must survive mid-step spatialIndex.remove")
        assertTrue(translations.effectiveOwnLimitOf(u1) >= 6.5)
        index.remove(u2.unitId)
        val u2SlotAfterRemove = translations.slotOf(u2.unitId, createIfMissing = false)
        assertEquals(u2Slot, u2SlotAfterRemove)
        assertEquals(Position(3.0, 2.0), translations.slotState.getPushedDisplacement(u2SlotAfterRemove))

        // Mid-step second beginStep() (e.g. >64 refreshFrozenUnits fallback) or invalidateFrozen()
        // detaches active bound slots into coldExtraSlots without losing state or splitting slots.
        index.insert(u1)
        index.insert(u2)
        index.beginStep(captureFrozen = true)
        assertTrue(translations.isSettled(u1.unitId), "Settled flag must survive mid-step frozenEpoch bump")
        assertEquals(u2Slot, translations.slotOf(u2.unitId, createIfMissing = true), "No slot split after epoch bump")
        u2.position = Position(143.0, 102.0)
        translations.recordPush(u2, Position(144.0, 102.0))
        assertEquals(Position(4.0, 2.0), translations.slotState.getPushedDisplacement(u2Slot))

        index.invalidateFrozen()
        assertTrue(translations.isSettled(u1.unitId), "Settled flag must survive invalidateFrozen()")
        assertEquals(Position(4.0, 2.0), translations.slotState.getPushedDisplacement(translations.slotOf(u2.unitId, false)))

        // O(1) stamp reset wipes all flags without retaining stale settled/limit state
        index.beginStep(captureFrozen = true)
        translations.reset(1.0, index, { false }, { _, _, _ -> true }, { false })
        assertFalse(translations.isSettled(u1.unitId))
        assertFalse(translations.isSettled(newborn.unitId))
        assertTrue(translations.effectiveOwnLimitOf(u1).isNaN())
    }

    @Test
    fun five_hundred_ship_single_step_soa_micro_benchmark_runs_cleanly_and_reports_metrics() {
        val defs = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units
        val entry = ScenarioCatalog.massBenchmarkEntries().first { it.id == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A }
        val scenario = entry.buildScenario(defs)
        assertEquals(500, scenario.units.size)
        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted)
        val ctx = init.context
        val collector = SimHotspotCollector()
        ctx.hotspotCollector = collector
        val warmupSteps = 40
        val measureSteps = 160
        val totalSteps = warmupSteps + measureSteps
        val stepNanos = LongArray(measureSteps)
        val stageTotals = LongArray(SimHotspotStage.entries.size)
        val sunBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        val allocSupported = sunBean?.isThreadAllocatedMemorySupported == true
        var allocStart = 0L
        var allocEnd = 0L
        try {
            entry.issueOrders(ctx)
            for (s in 0 until totalSteps) {
                entry.onStep(ctx, s.toLong())
                if (s == warmupSteps && sunBean != null && allocSupported) {
                    allocStart = sunBean.currentThreadAllocatedBytes
                }
                collector.reset()
                val t0 = System.nanoTime()
                ctx.advanceInternal(Step(s.toLong(), 1.0, "sim-tick"), materializeObservation = false) {}
                val dt = System.nanoTime() - t0
                if (s >= warmupSteps) {
                    stepNanos[s - warmupSteps] = dt
                    collector.drainTo(stageTotals)
                }
            }
            if (sunBean != null && allocSupported) {
                allocEnd = sunBean.currentThreadAllocatedBytes
            }
        } finally {
            ctx.close()
        }
        val sortedMs = stepNanos.map { it / 1_000_000.0 }.sorted()
        val meanMs = sortedMs.average()
        val p50Ms = sortedMs[(sortedMs.size - 1) / 2]
        val p95Ms = sortedMs[((sortedMs.size - 1) * 0.95).toInt()]
        val avoidMs = stageTotals[SimHotspotStage.NAV_AVOID.ordinal] / 1_000_000.0 / measureSteps
        val contactMs = stageTotals[SimHotspotStage.SIM_CONTACT.ordinal] / 1_000_000.0 / measureSteps
        val bytesPerStep = if (allocSupported) (allocEnd - allocStart) / measureSteps else -1L
        assertTrue(meanMs > 0.0 && meanMs.isFinite())
        println(
            "[ENG-P027-003 500-ship Bench-A micro-bench] steps=$measureSteps meanStepMs=${"%.3f".format(meanMs)} " +
                "p50Ms=${"%.3f".format(p50Ms)} p95Ms=${"%.3f".format(p95Ms)} " +
                "navAvoidMeanMs=${"%.3f".format(avoidMs)} navContactMeanMs=${"%.3f".format(contactMs)} " +
                "allocBytesPerStep=$bytesPerStep",
        )
    }
}
