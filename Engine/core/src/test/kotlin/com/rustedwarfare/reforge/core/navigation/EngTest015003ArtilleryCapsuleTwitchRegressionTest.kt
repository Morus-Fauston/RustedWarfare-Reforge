package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Targeted L1 regression suite for `ENG-TEST015-003`:
 * Eliminates the 3 coupled forward<->reverse twitching loops when slender `canTurnInPlace=false`
 * capsules (e.g. `heavyArtillery`, 44x32) scrape a close static/heavy neighbor on their rear-side quarter.
 */
class EngTest015003ArtilleryCapsuleTwitchRegressionTest {

    private fun withCapsuleSpec(
        base: UnitDefinition,
        length: Double,
        width: Double,
    ): UnitDefinition = UnitDefinition(
        id = base.id,
        className = base.className,
        radius = base.radius,
        displayRadius = base.displayRadius,
        totalFrames = base.totalFrames,
        imagePath = base.imagePath,
        imageScale = base.imageScale,
        movement = base.movement.copy(
            canTurnInPlace = false,
            linearThrottle = true,
            reverseSpeedPercentage = 0.55,
        ),
        retainedUnconsumed = emptySet(),
        fogOfWarSightRange = base.fogOfWarSightRange,
        combat = base.combat,
        durability = base.durability,
        energy = base.energy,
        movementCollision = com.rustedwarfare.reforge.core.content.MovementCollisionShape.Capsule(length, width),
        mass = base.mass,
    )

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> {
        val base = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units
        // Preserve full capsule K-Turn / rear-side scrape regression coverage after ENG-P026-001 reverted
        // production heavyArtillery/c_mammothTank to circles, by synthesizing identical slender capsule specs here.
        return base + mapOf(
            "heavyArtillery" to withCapsuleSpec(base.getValue("heavyArtillery"), 44.0, 32.0),
            "c_mammothTank" to withCapsuleSpec(base.getValue("c_mammothTank"), 50.0, 36.0),
        )
    }

    private fun buildLandMap(
        widthTiles: Int,
        heightTiles: Int,
        blockedCells: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val total = widthTiles * heightTiles
        val blocked = BooleanArray(total) { idx -> (idx % widthTiles to idx / widthTiles) in blockedCells }
        val gids = IntArray(total) { idx -> if (blocked[idx]) 2 else 1 }
        val ts = TileSetDefinition(
            firstGid = 1,
            name = "eng-test015-003-land",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("eng-test015-003-land.png"),
            blockedTileIds = setOf(1),
            tileCount = 4,
            columns = 4,
        )
        val blockedGrid = BlockingGrid(widthTiles, heightTiles, blocked)
        val allBlockedWater = BlockingGrid(widthTiles, heightTiles, BooleanArray(total) { true })
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(ts),
            groundGids = gids,
            blocking = blockedGrid,
            waterBlockingOverride = allBlockedWater,
            hoverBlockingOverride = blockedGrid,
            overCliffBlockingOverride = blockedGrid,
            overCliffWaterBlockingOverride = blockedGrid,
        )
    }

    private fun initScenario(
        id: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        steeringFaultHook: ((com.rustedwarfare.reforge.core.sim.runtime.MutableUnit) -> Unit)? = null,
    ): SimulationContext {
        val usedTypes = spawns.mapTo(linkedSetOf()) { it.typeId }
        val scenario = Scenario(
            scenarioId = id,
            map = map,
            unitDefinitions = defs.filterKeys { it in usedTypes },
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1")),
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                12345,
                -1,
                spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                (spawns.size + 10).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to 5_000L)),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        )
        val raw = SimulationContext(steeringFaultHook = steeringFaultHook).initialize(scenario)
        assertTrue(raw is InitResult.Accepted, "Init failed for $id: $raw")
        return raw.context
    }

    private data class MotionMetrics(
        val velocitySignFlips: Int,
        val rapidSignFlipsUnder20Ticks: Int,
        val reversingTransitions: Int,
        val zeroRestartOscillations: Int,
        val minClearanceToBlockers: Double,
        val finalPos: Position,
        val finalSpeed: Double,
        val finalHeading: Double,
        val maxConsecutiveRollbacks: Int,
        val traceHash: Long,
    )

    private fun runAndMeasure(
        ctx: SimulationContext,
        artilleryId: String,
        blockerIds: List<String>,
        target: Position,
        steps: Int = 360,
    ): MotionMetrics {
        ctx.submit(
            MoveAction(
                actionId = "move-artillery",
                actorPlayerId = "p1",
                unitId = artilleryId,
                target = target,
                world = ctx.world,
                atStep = 0L,
            ),
        )
        var prevNonZeroSign = 0
        var lastSignFlipStep = -1000L
        var signFlips = 0
        var rapidFlips = 0
        var prevReversing = false
        var revTransitions = 0
        var prevSpeed = 0.0
        var zeroToPosEdges = 0
        var lastZeroStep = -1000L
        var minClearance = Double.POSITIVE_INFINITY
        var maxRollbacks = 0
        var hash = 1125899906842597L

        for (step in 0 until steps) {
            ctx.advance(Step(step.toLong(), 1.0, "sim-tick"))
            val unit = ctx.currentStepState.units.getValue(artilleryId)
            val spd = unit.speed
            val sgn = when {
                spd > 0.015 -> 1
                spd < -0.015 -> -1
                else -> 0
            }
            if (sgn != 0) {
                if (prevNonZeroSign != 0 && sgn != prevNonZeroSign) {
                    signFlips += 1
                    if (step - lastSignFlipStep < 20) rapidFlips += 1
                    lastSignFlipStep = step.toLong()
                }
                prevNonZeroSign = sgn
            }
            if (step > 0 && unit.reversing != prevReversing) {
                revTransitions += 1
            }
            prevReversing = unit.reversing

            // Detect high-frequency curvature-rollback zeroing oscillation:
            // sudden snap to 0.0 followed within 4 ticks by restarting > 0.01 and snapping back to 0.0.
            if (abs(prevSpeed) > 0.015 && abs(spd) <= 1e-6 && unit.moveTarget != null) {
                if (step - lastZeroStep in 1..6) {
                    zeroToPosEdges += 1
                }
                lastZeroStep = step.toLong()
            }
            prevSpeed = spd
            maxRollbacks = maxOf(maxRollbacks, unit.nav.consecutiveContactRollbacks)

            for (bid in blockerIds) {
                val blocker = ctx.currentStepState.units.getValue(bid)
                val clr = CapsuleGeometry.clearance(
                    unit.definition.pairHardCoreShape(blocker.definition),
                    unit.position,
                    unit.heading,
                    blocker.definition.pairHardCoreShape(unit.definition),
                    blocker.position,
                    blocker.heading,
                )
                minClearance = minOf(minClearance, clr)
            }

            hash = hash * 31L + unit.position.x.toBits()
            hash = hash * 31L + unit.position.y.toBits()
            hash = hash * 31L + unit.heading.toBits()
            hash = hash * 31L + unit.speed.toBits()
        }

        val finalUnit = ctx.currentStepState.units.getValue(artilleryId)
        return MotionMetrics(
            velocitySignFlips = signFlips,
            rapidSignFlipsUnder20Ticks = rapidFlips,
            reversingTransitions = revTransitions,
            zeroRestartOscillations = zeroToPosEdges,
            minClearanceToBlockers = minClearance,
            finalPos = finalUnit.position,
            finalSpeed = finalUnit.speed,
            finalHeading = finalUnit.heading,
            maxConsecutiveRollbacks = maxRollbacks,
            traceHash = hash,
        )
    }

    @Test
    fun heavyArtilleryRearSideScrapeHasZeroHighFrequencyTwitchAcrossObliqueAndLateralOrders() {
        val defs = loadCoreDefinitions()
        val map = buildLandMap(40, 40)

        // Test 4 grazing configurations matching real gameplay:
        // heavyArtillery (44x32 capsule, capRadius=16, halfSeg=6, heading=0° North)
        // with stationary c_mammothTank (r=22, mass=14000) or c_experimentalTank (r=37, mass=80000)
        // touching its rear-left / rear-right quarter.
        data class Case(val name: String, val blockerType: String, val blockerPos: Position, val target: Position)
        val cases = listOf(
            Case("rear-left-mammoth-oblique-west", "c_mammothTank", Position(266.0, 314.0), Position(195.0, 345.0)),
            Case("rear-right-mammoth-short-rear", "c_mammothTank", Position(334.0, 314.0), Position(325.0, 390.0)),
            Case("rear-left-exptank-lateral", "c_experimentalTank", Position(252.0, 322.0), Position(200.0, 290.0)),
            Case("rear-center-exptank-reverse-request", "c_experimentalTank", Position(300.0, 360.0), Position(300.0, 420.0)),
        )

        for (c in cases) {
            val ctx = initScenario(
                id = "eng-test015-003-${c.name}",
                map = map,
                defs = defs,
                spawns = listOf(
                    UnitSpawn("art", "p1", "heavyArtillery", Position(300.0, 300.0), 0.0),
                    UnitSpawn("blk", "p1", c.blockerType, c.blockerPos, 0.0),
                ),
            )
            val m = runAndMeasure(ctx, "art", listOf("blk"), c.target, steps = 360)
            assertTrue(
                m.velocitySignFlips <= 2,
                "[${c.name}] Expected <= 2 signed velocity flips over 360 ticks, got ${m.velocitySignFlips}",
            )
            assertEquals(
                0,
                m.rapidSignFlipsUnder20Ticks,
                "[${c.name}] Zero rapid (<20 ticks) forward<->reverse ping-pong allowed, got ${m.rapidSignFlipsUnder20Ticks}",
            )
            assertTrue(
                m.reversingTransitions <= 2,
                "[${c.name}] Expected <= 2 reversing gear transitions, got ${m.reversingTransitions}",
            )
            assertTrue(
                m.zeroRestartOscillations <= 2,
                "[${c.name}] Expected <= 2 rapid curvature-rollback zeroing oscillations, got ${m.zeroRestartOscillations}",
            )
            assertTrue(
                m.minClearanceToBlockers >= -0.25,
                "[${c.name}] Must not illegally penetrate grazing blocker (minClearance=${m.minClearanceToBlockers})",
            )
        }
    }

    @Test
    fun heavyArtilleryPinnedBetweenFrontWallAndRearStaticTankDoesNotInfiniteRefundKTurn() {
        val defs = loadCoreDefinitions()
        // Build a solid cliff wall directly in front (north) of heavyArtillery at row 13 (y=260..280)
        // plus side walls forming a tight slot, with a stationary c_experimentalTank directly astern.
        val blocked = HashSet<Pair<Int, Int>>()
        for (col in 12..18) blocked += col to 13
        for (row in 13..18) {
            blocked += 13 to row
            blocked += 17 to row
        }
        val map = buildLandMap(32, 32, blocked)
        // Slot interior is x in [280..340], y >= 280. Artillery at (310, 304) facing North (0°),
        // experimentalTank (r=37, mass=80000) directly behind at (310, 366).
        val ctx = initScenario(
            id = "eng-test015-003-pinned-box",
            map = map,
            defs = defs,
            spawns = listOf(
                UnitSpawn("art", "p1", "heavyArtillery", Position(310.0, 304.0), 0.0),
                UnitSpawn("blk", "p1", "c_experimentalTank", Position(310.0, 366.0), 0.0),
            ),
        )

        // Direct unit-occupancy check must recognize the rear static heavy tank and block direct reverse.
        val art = ctx.currentStepState.units.getValue("art")
        val rearOcc = LinearThrottleAndKTurn.RearUnitOccupancy(
            mover = art,
            spatialIndex = ctx.currentStepState.spatialIndex,
            isKnown = { true },
            canDisplace = { false },
        )
        val terrain = PlanningTerrain.fromNoFog(map, UnitLocomotion.movement(art).type)
        assertFalse(
            LinearThrottleAndKTurn.isRearClearForDirectReverse(
                art, map, terrain, UnitLocomotion.movement(art), Position(310.0, 420.0), rearOcc,
            ),
            "Rear corridor blocked by stationary heavy tank must reject direct reverse",
        )

        // Case A: Immovable static rear blocker (`holdPosition = true`) with only 3px rear clearance ->
        // Loop 2 spatial rear-occupancy probe MUST block direct reverse & K-Turn entry completely (0 flips).
        ctx.currentStepState.units.getValue("blk").holdPosition = true
        val mPinned = runAndMeasure(ctx, "art", listOf("blk"), Position(310.0, 440.0), steps = 360)
        assertEquals(0, mPinned.velocitySignFlips, "Strictly pinned artillery must never enter F<->R oscillation (flips=${mPinned.velocitySignFlips})")
        assertEquals(0, mPinned.rapidSignFlipsUnder20Ticks, "Strictly pinned artillery must have 0 rapid sign flips")
        assertEquals(0, mPinned.reversingTransitions, "Strictly pinned artillery must never enter reverse against static rear blocker")
        assertTrue(mPinned.zeroRestartOscillations <= 2, "Strictly pinned artillery must not twitch on startup floor (osc=${mPinned.zeroRestartOscillations})")
        assertTrue(abs(mPinned.finalSpeed) <= 0.05, "Boxed-in artillery with no exit must settle smoothly to rest (finalSpeed=${mPinned.finalSpeed})")
        assertTrue(mPinned.minClearanceToBlockers >= -0.25, "Must maintain legal clearance against rear tank (${mPinned.minClearanceToBlockers})")

        // Case B: Displaceable heavy tank behind (no holdPosition) -> bounded K-Turn strictly capped at MAX_K_TURN_REVERSALS
        // with zero infinite refund loop over 600 steps (at most 2 reversals => <= 4 sign flips, 0 rapid flips).
        val ctx2 = initScenario(
            id = "eng-test015-003-pinned-box-displaceable",
            map = map,
            defs = defs,
            spawns = listOf(
                UnitSpawn("art", "p1", "heavyArtillery", Position(310.0, 304.0), 0.0),
                UnitSpawn("blk", "p1", "c_experimentalTank", Position(310.0, 366.0), 0.0),
            ),
        )
        val mDisp = runAndMeasure(ctx2, "art", listOf("blk"), Position(310.0, 440.0), steps = 600)
        assertTrue(mDisp.velocitySignFlips <= 4, "Bounded K-Turn must never infinite-refund over 600 ticks (flips=${mDisp.velocitySignFlips})")
        assertEquals(0, mDisp.rapidSignFlipsUnder20Ticks, "Displaceable rear blocker must have 0 rapid sign flips")
        assertTrue(mDisp.zeroRestartOscillations <= 2, "Displaceable rear blocker must not twitch on startup floor (osc=${mDisp.zeroRestartOscillations})")
        assertTrue(abs(mDisp.finalSpeed) <= 0.05, "Must settle cleanly once K-Turn budget is exhausted (finalSpeed=${mDisp.finalSpeed})")
        assertTrue(mDisp.minClearanceToBlockers >= -0.25, "Must maintain legal clearance against rear tank (${mDisp.minClearanceToBlockers})")
    }

    @Test
    fun openFieldStartupAndDeadEndTerrainKTurnRemainUnregressed() {
        val defs = loadCoreDefinitions()

        // 1. Open field: crisp startup acceleration with zero rollback damping.
        val openMap = buildLandMap(40, 40)
        val openCtx = initScenario(
            id = "eng-test015-003-open",
            map = openMap,
            defs = defs,
            spawns = listOf(UnitSpawn("art", "p1", "heavyArtillery", Position(200.0, 300.0), 90.0)),
        )
        openCtx.submit(MoveAction("m-open", "p1", "art", Position(420.0, 300.0), openCtx.world, 0L))
        for (s in 0 until 450) openCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
        val openUnit = openCtx.currentStepState.units.getValue("art")
        assertTrue(hypot(openUnit.position.x - 420.0, openUnit.position.y - 300.0) <= 10.0, "Open-field artillery must arrive cleanly")
        assertEquals(0, openUnit.nav.consecutiveContactRollbacks, "Open-field motion must incur zero rollback damping")

        // 2. Dead-end bay with open rear: normal bounded K-Turn must still reverse out and turn around.
        val bayBlocked = HashSet<Pair<Int, Int>>()
        for (col in 12..18) bayBlocked += col to 12
        for (row in 12..16) {
            bayBlocked += 12 to row
            bayBlocked += 18 to row
        }
        val bayMap = buildLandMap(32, 32, bayBlocked)
        val bayCtx = initScenario(
            id = "eng-test015-003-dead-end-bay",
            map = bayMap,
            defs = defs,
            spawns = listOf(UnitSpawn("art", "p1", "heavyArtillery", Position(310.0, 290.0), 0.0)),
        )
        bayCtx.submit(MoveAction("m-bay", "p1", "art", Position(310.0, 480.0), bayCtx.world, 0L))
        for (s in 0 until 600) bayCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
        val bayUnit = bayCtx.currentStepState.units.getValue("art")
        assertTrue(
            bayUnit.position.y >= 420.0,
            "Dead-end bay with clear rear must still escape smoothly via direct reverse / K-Turn (y=${bayUnit.position.y})",
        )
    }

    @Test
    fun candidateStepAtomicRollbackAndReplayDeterminismHoldForNewNavigationFields() {
        val defs = loadCoreDefinitions()
        val map = buildLandMap(40, 40)

        fun createCtx(id: String) = initScenario(
            id = id,
            map = map,
            defs = defs,
            spawns = listOf(
                UnitSpawn("art", "p1", "heavyArtillery", Position(300.0, 300.0), 0.0),
                UnitSpawn("blk", "p1", "c_mammothTank", Position(266.0, 314.0), 0.0),
            ),
        )

        // 1. Replay determinism: two identical runs yield bit-for-bit identical trace hash.
        val m1 = runAndMeasure(createCtx("det-1"), "art", listOf("blk"), Position(195.0, 345.0), steps = 240)
        val m2 = runAndMeasure(createCtx("det-2"), "art", listOf("blk"), Position(195.0, 345.0), steps = 240)
        assertEquals(m1.traceHash, m2.traceHash, "Repeated scraping simulation must be bit-for-bit deterministic")

        // 2. UnitNavigationState immutability & atomic rollback on CandidateStep fault:
        var shouldThrow = false
        val rbCtx = initScenario(
            id = "rollback",
            map = map,
            defs = defs,
            spawns = listOf(
                UnitSpawn("art", "p1", "heavyArtillery", Position(300.0, 300.0), 0.0),
                UnitSpawn("blk", "p1", "c_mammothTank", Position(266.0, 314.0), 0.0),
            ),
            steeringFaultHook = { if (shouldThrow) throw IllegalStateException("synthetic-fault-for-atomic-rollback") },
        )
        rbCtx.submit(MoveAction("m-rb", "p1", "art", Position(300.0, 390.0), rbCtx.world, 0L))
        for (s in 0 until 15) rbCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
        val beforeUnit = rbCtx.currentStepState.units.getValue("art")
        val savedCooldown = beforeUnit.nav.directReverseGearCooldownUntilStep
        val savedRollbacks = beforeUnit.nav.consecutiveContactRollbacks
        val savedBackoff = beforeUnit.nav.startFloorBackoffUntilStep
        val savedPos = beforeUnit.position

        // Inject fault during steering so CandidateStep aborts and rolls back atomically.
        shouldThrow = true
        var threw = false
        try {
            rbCtx.advance(Step(15L, 1.0, "sim-tick"))
        } catch (_: IllegalStateException) {
            threw = true
        } finally {
            shouldThrow = false
        }
        assertTrue(threw, "Injected steering fault must propagate out of CandidateStep")
        val afterUnit = rbCtx.currentStepState.units.getValue("art")
        assertEquals(savedPos, afterUnit.position, "Position must roll back atomically")
        assertEquals(savedCooldown, afterUnit.nav.directReverseGearCooldownUntilStep, "directReverseGearCooldownUntilStep must roll back atomically")
        assertEquals(savedRollbacks, afterUnit.nav.consecutiveContactRollbacks, "consecutiveContactRollbacks must roll back atomically")
        assertEquals(savedBackoff, afterUnit.nav.startFloorBackoffUntilStep, "startFloorBackoffUntilStep must roll back atomically")
    }
}
