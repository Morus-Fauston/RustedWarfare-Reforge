package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.AiMatchRulesSummary
import com.rustedwarfare.reforge.core.ai.AiRosterIndex
import com.rustedwarfare.reforge.core.ai.AiSeatSummary
import com.rustedwarfare.reforge.core.ai.IsolatedCommandSink
import com.rustedwarfare.reforge.core.ai.AiTacticalSquadCoordinator
import com.rustedwarfare.reforge.core.ai.BasicAiProfile
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import com.rustedwarfare.reforge.core.navigation.PathSearchRollback
import com.rustedwarfare.reforge.core.navigation.SlenderParallelBerthPlan
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Deterministic kinematics & AI tactical wide-front contract suite for `ENG-P029-003`:
 * 1. 40 circle-core `c_artillery` units in an open-field group-move exit parallel-berth ribbon
 *    assignment, march with zero mid-route premature-stop roadblocks and zero rear-end scatter,
 *    nucleate into a compact 2D circular disk around the destination click, and freeze at
 *    `maxPostSettleDrift == 0.0` for 600 consecutive steps once soft-hull relaxation converges;
 * 2. Multi-rank (`> 4`, e.g. 10) capsule-core capital warships (`battleShip`) use adaptive 2D
 *    berth width and two-stage longitudinal-then-lateral non-crossing slot assignment so vanguard
 *    ships never cross behind trailing ships or brake mid-march, locking at `0.0` steady-state drift;
 * 3. `AiTacticalSquadCoordinator` wide-front multi-anchor coastal dispatch (`>= 48` offensive units)
 *    guarantees connected-component (`minRings = 1`) and `clearanceRings >= 2` validity on all wing
 *    anchors, degrades cleanly to a single center anchor in narrow canyons, avoids cooldown re-issue
 *    thrashing, and reproduces 100% deterministic command sequences under fixed seeds.
 */
class EngP029003CircleCoreCapsuleClusterAndWideFrontTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(7.0, 4.0)

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun openArenaMap(
        widthTiles: Int = 140,
        heightTiles: Int = 140,
        medium: MovementType = MovementType.LAND,
        wallPredicate: (Int, Int) -> Boolean = { _, _ -> false },
    ): MapDefinition {
        val total = widthTiles * heightTiles
        val landBlocked = BooleanArray(total) { idx ->
            val col = idx % widthTiles
            val row = idx / widthTiles
            if (medium == MovementType.WATER) !wallPredicate(col, row) else wallPredicate(col, row)
        }
        val waterBlocked = BooleanArray(total) { idx ->
            val col = idx % widthTiles
            val row = idx / widthTiles
            if (medium == MovementType.WATER) wallPredicate(col, row) else true
        }
        val hoverBlocked = BooleanArray(total) { idx ->
            val col = idx % widthTiles
            val row = idx / widthTiles
            wallPredicate(col, row)
        }
        val clear = BlockingGrid(widthTiles, heightTiles, BooleanArray(total))
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(widthTiles, heightTiles, landBlocked),
            waterBlockingOverride = BlockingGrid(widthTiles, heightTiles, waterBlocked),
            hoverBlockingOverride = BlockingGrid(widthTiles, heightTiles, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(widthTiles, heightTiles, hoverBlocked),
            overCliffWaterBlockingOverride = clear,
        )
    }

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        p1Control: PlayerControl = PlayerControl.LOCAL,
        p2Control: PlayerControl = PlayerControl.NONE,
    ): Scenario = Scenario(
        scenarioId = id,
        map = map,
        players = listOf(
            Player("p1", p1Control, "t1"),
            Player("p2", p2Control, "t2"),
        ),
        unitDefinitions = defs,
        units = spawns,
        coordinateModel = coordModel,
        timeModel = timeModel,
        movementContract = moveContract,
        combatContract = CombatContract(
            2029003,
            -1,
            spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
            (spawns.size + 100).toLong(),
        ),
        economyContract = EconomyContract(initialBalances = mapOf("p1" to 500_000L, "p2" to 500_000L)),
    )

    private fun stepSilent(ctx: SimulationContext, stepIndex: Long) {
        ctx.advanceInternal(Step(stepIndex, 1.0, "sim-tick"), materializeObservation = false) {}
    }

    private fun dispatchGroupMove(
        ctx: SimulationContext,
        prefix: String,
        unitIds: List<String>,
        goal: Position,
    ) {
        val plan = checkNotNull(ctx.requestGroupMove("p1", unitIds, goal))
        for ((idx, uid) in unitIds.withIndex()) {
            assertIs<ActionResult.Accepted>(
                ctx.submitGroupMove(MoveAction("$prefix-$idx", "p1", uid, goal, ctx.world), plan),
            )
        }
    }

    private fun assertZeroHardCorePenetration(units: Collection<MutableUnit>, stepIdx: Long) {
        val list = units.filter { it.alive }
        for (i in list.indices) {
            val a = list[i]
            for (j in i + 1 until list.size) {
                val b = list[j]
                val shapeA = a.definition.pairHardCoreShape(b.definition, false)
                val shapeB = b.definition.pairHardCoreShape(a.definition, false)
                val dist = CapsuleGeometry.clearance(
                    shapeA, a.position, a.heading,
                    shapeB, b.position, b.heading,
                )
                assertTrue(
                    dist >= -0.75,
                    "Hard-core penetration at step=$stepIdx between ${a.unitId} and ${b.unitId}: signedGap=$dist",
                )
            }
        }
    }

    @Test
    fun fortyCircleCoreArtilleryGroupMoveAvoidsMidRouteRoadblocksNucleatesCompactDiskAndFreezesZeroDrift() {
        val defs = loadCoreDefinitions()
        val map = openArenaMap(widthTiles = 140, heightTiles = 140, medium = MovementType.LAND)

        val nonSlenderCircleCoreTypes = listOf(
            "c_artillery", "heavyTank", "heavyArtillery", "c_mammothTank",
            "gunBoat", "builderShip", "missileShip",
        )
        val regularCircleCoreTypes = nonSlenderCircleCoreTypes + "attackSubmarine"
        for (tid in regularCircleCoreTypes) {
            val d = assertNotNull(defs[tid], "Missing built-in unit $tid")
            assertIs<MovementCollisionShape.Circle>(
                d.hardCoreCollision,
                "Expected regular mass unit $tid to retain Circle hardCoreCollision",
            )
            val mc = assertIs<MovementCollisionShape.Rectangle>(d.movementCollision)
            if (tid in nonSlenderCircleCoreTypes) {
                assertTrue(
                    mc.length < mc.width * 2.4,
                    "Expected regular circle-core unit $tid (${mc.length}x${mc.width}) aspect < 2.4 so it exits parallel berths",
                )
            } else {
                // attackSubmarine (40x12, aspect 3.333 >= 2.4) matches genuinely slender hull geometry
                assertTrue(
                    mc.length >= mc.width * 2.4,
                    "Expected genuinely slender circle-core hull $tid (${mc.length}x${mc.width}) to satisfy aspect >= 2.4",
                )
            }
        }
        val capsuleCoreShips = listOf("battleShip", "heavyBattleship", "experiementalCarrier")
        for (tid in capsuleCoreShips) {
            val d = assertNotNull(defs[tid], "Missing built-in ship $tid")
            val hc = assertIs<MovementCollisionShape.Rectangle>(d.hardCoreCollision)
            assertTrue(hc.halfSegment > 1.0, "Expected flagship $tid to retain capsule hardCoreCollision")
        }

        val spawns = ArrayList<UnitSpawn>(40)
        val unitIds = ArrayList<String>(40)
        var idx = 0
        for (row in 0 until 5) {
            for (col in 0 until 8) {
                val uid = "art-%02d".format(idx++)
                unitIds.add(uid)
                spawns.add(
                    UnitSpawn(
                        unitId = uid,
                        ownerPlayerId = "p1",
                        typeId = "c_artillery",
                        position = Position(420.0 + col * 52.0, 420.0 + row * 48.0),
                        heading = 45.0,
                    ),
                )
            }
        }

        val init = SimulationContext.initialize(buildScenario("p029-003-40-artillery-cluster", map, defs, spawns))
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        try {
            fun liveUnits(): List<MutableUnit> = unitIds.map { ctx.currentStepState.units.getValue(it) }
            val initialUnits = liveUnits()
            for (u in initialUnits) {
                assertFalse(
                    SlenderParallelBerthPlan.isEligibleSlenderMember(u),
                    "Regular circle-core c_artillery must exit SlenderParallelBerthPlan ribbon admission",
                )
            }
            assertNull(
                SlenderParallelBerthPlan.build(Position(1280.0, 1280.0), initialUnits),
                "40 circle-core c_artillery must not build a SlenderParallelBerthPlan",
            )

            // March 920px diagonally across open field from (420..784, 420..612) to (1280, 1280)
            val click = Position(1280.0, 1280.0)
            val startCentroidX = initialUnits.sumOf { it.position.x } / initialUnits.size
            val startCentroidY = initialUnits.sumOf { it.position.y } / initialUnits.size
            val marchDx = click.x - startCentroidX
            val marchDy = click.y - startCentroidY
            val marchLen = hypot(marchDx, marchDy)
            val fwdX = marchDx / marchLen
            val fwdY = marchDy / marchLen
            val rightX = -fwdY
            val rightY = fwdX

            dispatchGroupMove(ctx, "gm40", unitIds, click)

            var simStep = 0L
            var allArrivedStep = -1L
            while (simStep < 2800L) {
                stepSilent(ctx, simStep++)
                val cur = liveUnits()
                // Zero mid-route premature stop roadblocks: no unit may complete/park > 260px short of destination!
                if (simStep >= 5L) {
                    for (u in cur) {
                        val settledEarly = u.landingMember?.parked == true || (u.moveTarget == null && u.tasks.isEmpty())
                        if (settledEarly) {
                            val distToClick = hypot(u.position.x - click.x, u.position.y - click.y)
                            assertTrue(
                                distToClick <= 260.0,
                                "Premature mid-route stop roadblock at step=$simStep: ${u.unitId} parked at dist=$distToClick from click!",
                            )
                        }
                    }
                }
                if (simStep % 40L == 0L) {
                    assertZeroHardCorePenetration(cur, simStep)
                }
                if (simStep >= 5L && cur.all { it.moveTarget == null && it.tasks.isEmpty() }) {
                    allArrivedStep = simStep
                    break
                }
            }
            val postMarchUnits = liveUnits()
            val unarrivedSummary = postMarchUnits.filter { it.moveTarget != null || it.tasks.isNotEmpty() }
                .joinToString { u ->
                    val d = "%.1f".format(hypot(u.position.x - click.x, u.position.y - click.y))
                    val spd = "%.2f".format(u.speed)
                    val lpt = u.landingMember?.lowProgressTicks
                    "${u.unitId}(d=$d,spd=$spd,lpt=$lpt)"
                }
            assertTrue(
                allArrivedStep > 0L,
                "Expected all 40 c_artillery (moveSpeed=${postMarchUnits.first().definition.movement.moveSpeed}) to complete group move within 2800 steps; unarrived=$unarrivedSummary",
            )

            // Allow yellow soft-hull relaxation to finish outward elastic settling
            var quietStreak = 0
            var prevSnapshot = liveUnits().associate { it.unitId to it.position }
            var relaxationTicks = 0
            for (r in 1..240) {
                stepSilent(ctx, simStep++)
                relaxationTicks = r
                val cur = liveUnits()
                var maxStepDelta = 0.0
                for (u in cur) {
                    val p0 = prevSnapshot.getValue(u.unitId)
                    maxStepDelta = max(maxStepDelta, hypot(u.position.x - p0.x, u.position.y - p0.y))
                }
                prevSnapshot = cur.associate { it.unitId to it.position }
                if (maxStepDelta == 0.0) {
                    quietStreak++
                    if (quietStreak >= 8) break
                } else {
                    quietStreak = 0
                }
            }
            assertTrue(
                quietStreak >= 8,
                "Expected yellow soft-hull relaxation to converge cleanly within 240 post-arrival steps (relaxationTicks=$relaxationTicks)",
            )
            val settledUnits = liveUnits()
            assertZeroHardCorePenetration(settledUnits, simStep)

            // Verify compact 2D circular disk geometry around click (not a 4x10 600px ribbon or scattered tail!)
            val settledCx = settledUnits.sumOf { it.position.x } / settledUnits.size
            val settledCy = settledUnits.sumOf { it.position.y } / settledUnits.size
            val centroidOffset = hypot(settledCx - click.x, settledCy - click.y)
            val maxRadialFromClick = settledUnits.maxOf { hypot(it.position.x - click.x, it.position.y - click.y) }
            val alongCoords = settledUnits.map { (it.position.x - settledCx) * fwdX + (it.position.y - settledCy) * fwdY }
            val rightCoords = settledUnits.map { (it.position.x - settledCx) * rightX + (it.position.y - settledCy) * rightY }
            val spanAlong = alongCoords.max() - alongCoords.min()
            val spanRight = rightCoords.max() - rightCoords.min()
            val aspectRatio = max(spanAlong, spanRight) / max(1.0, min(spanAlong, spanRight))

            assertTrue(
                centroidOffset <= 105.0,
                "Expected 40 settled c_artillery centroid near click (<= 105px), got offset=$centroidOffset",
            )
            assertTrue(
                maxRadialFromClick <= 245.0,
                "Expected compact 2D nucleated disk radius <= 245px around click (vs >550px 10-rank tail), got maxR=$maxRadialFromClick",
            )
            assertTrue(
                aspectRatio <= 1.70,
                "Expected balanced 2D cluster aspect ratio <= 1.70 (spanAlong=$spanAlong, spanRight=$spanRight), got $aspectRatio",
            )

            // Verify 600 consecutive post-settle steps maintain exact 0.0 steady-state drift!
            val frozenPositions = settledUnits.associate { it.unitId to it.position }
            var maxPostSettleDrift = 0.0
            repeat(600) {
                stepSilent(ctx, simStep++)
                for (u in liveUnits()) {
                    val p0 = frozenPositions.getValue(u.unitId)
                    maxPostSettleDrift = max(maxPostSettleDrift, hypot(u.position.x - p0.x, u.position.y - p0.y))
                }
            }
            assertEquals(
                0.0,
                maxPostSettleDrift,
                "Expected exact 0.0 post-settle drift across 600 consecutive steps after soft-hull relaxation",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun multiRankCapsuleCoreCapitalFleetUsesAdaptiveTwoStageNonCrossingParallelBerthsAndLocksZeroDrift() {
        val defs = loadCoreDefinitions()
        val map = openArenaMap(widthTiles = 160, heightTiles = 140, medium = MovementType.WATER)

        // 14 capsule-core battleShips arranged in 2 staggered 7-ship echelons marching east (+X):
        // Deliberately shift vanguard ships toward positive Y (starboard) so a naive 1D lateral sort
        // would push vanguard ships into Rank 1 (rear row) and rear ships into Rank 0 (front row)!
        val vanguardIds = (0 until 7).map { "bs-van-$it" }
        val rearIds = (0 until 7).map { "bs-rear-$it" }
        val allIds = vanguardIds + rearIds
        val spawns = ArrayList<UnitSpawn>(14)
        for (i in 0 until 7) {
            spawns.add(
                UnitSpawn(
                    unitId = vanguardIds[i],
                    ownerPlayerId = "p1",
                    typeId = "battleShip",
                    position = Position(680.0, 1040.0 + i * 74.0),
                    heading = 0.0,
                ),
            )
            spawns.add(
                UnitSpawn(
                    unitId = rearIds[i],
                    ownerPlayerId = "p1",
                    typeId = "battleShip",
                    position = Position(460.0, 880.0 + i * 74.0),
                    heading = 0.0,
                ),
            )
        }

        val init = SimulationContext.initialize(buildScenario("p029-003-14-battleship-2d-berth", map, defs, spawns))
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        try {
            val goal = Position(2100.0, 1250.0)
            fun fleet(): List<MutableUnit> = allIds.map { ctx.currentStepState.units.getValue(it) }
            val initialFleet = fleet()
            val plan = assertNotNull(
                SlenderParallelBerthPlan.build(goal, initialFleet),
                "Capsule-core battleShips must build SlenderParallelBerthPlan",
            )

            val vanguardSlots = vanguardIds.map { assertNotNull(plan.slotFor(it)) }
            val rearSlots = rearIds.map { assertNotNull(plan.slotFor(it)) }
            val maxCols = SlenderParallelBerthPlan.computeAdaptiveMaxPerRow(
                initialFleet.size,
                vanguardSlots.first().lateralStep,
                vanguardSlots.first().rankStep,
            )
            assertEquals(7, maxCols, "Expected adaptive 2D berth width == 7 for 14 battleships")

            // Every vanguard ship (larger initial X toward east goal) MUST occupy front rank (rankOffset == 0.0),
            // and no rear ship may receive a more-forward rankOffset than any vanguard ship!
            val minVanguardRankOffset = vanguardSlots.minOf { it.rankOffset }
            val maxRearRankOffset = rearSlots.maxOf { it.rankOffset }
            assertEquals(0.0, minVanguardRankOffset, 1e-6, "All 7 vanguard battleships must receive front rank (rankOffset=0.0)")
            assertTrue(
                maxRearRankOffset < minVanguardRankOffset - 1.0,
                "Rear echelon battleships must receive strictly rear rankOffset ($maxRearRankOffset < $minVanguardRankOffset)",
            )
            // Within each echelon (sorted north-to-south by Y), lateral offsets must increase monotonically without crossing!
            for (i in 0 until vanguardSlots.size - 1) {
                assertTrue(
                    vanguardSlots[i].lateralOffset < vanguardSlots[i + 1].lateralOffset,
                    "Front-rank lateral offsets must be strictly monotonic left-to-right",
                )
                assertTrue(
                    rearSlots[i].lateralOffset < rearSlots[i + 1].lateralOffset,
                    "Rear-rank lateral offsets must be strictly monotonic left-to-right",
                )
            }

            // Verify fork(rollback) + lockTerminalApproachIfNeeded (>38 deg approach deflection) re-ranks
            // using adaptive 2D width & two-stage non-crossing order and restores cleanly on rollback.restore()!
            val preLockSnapshot = allIds.associateWith { assertNotNull(plan.slotFor(it)) }
            val rollback = PathSearchRollback()
            val forked = plan.fork(rollback)
            val deflectedSouthGoal = Position(680.0, 2380.0)
            forked.lockTerminalApproachIfNeeded(
                leadUnit = initialFleet.first(),
                goal = deflectedSouthGoal,
                topology = null,
                unitsById = ctx.currentStepState.units,
            )
            // Under due-south approach (+Y), ships with larger initial Y are vanguard and must occupy front rank (rankOffset == 0.0)
            val deflectedSlots = allIds.associateWith { assertNotNull(forked.slotFor(it)) }
            assertTrue(
                deflectedSlots.values.any { it.headingDeg != preLockSnapshot.values.first().headingDeg },
                "lockTerminalApproachIfNeeded must update berth heading when terminal approach deflects > 38 degrees",
            )
            val southmostFront = deflectedSlots.getValue(vanguardIds.last())
            val northmostRear = deflectedSlots.getValue(rearIds.first())
            assertEquals(0.0, southmostFront.rankOffset, 1e-6, "South-most vanguard ship must take front rank on south deflection")
            assertTrue(northmostRear.rankOffset < -1.0, "North-most trailing ship must take rear rank on south deflection")
            rollback.restore()
            for (uid in allIds) {
                assertEquals(
                    preLockSnapshot.getValue(uid),
                    plan.slotFor(uid),
                    "PathSearchRollback.restore() must restore every BerthSlot identically",
                )
            }
            // After restore(), lockedDomains must also be unlocked so a subsequent lockTerminalApproachIfNeeded can re-lock
            val rollback2 = PathSearchRollback()
            plan.fork(rollback2).lockTerminalApproachIfNeeded(
                leadUnit = initialFleet.first(),
                goal = deflectedSouthGoal,
                topology = null,
                unitsById = ctx.currentStepState.units,
            )
            assertTrue(plan.slotFor(vanguardIds.last())!!.headingDeg != preLockSnapshot.getValue(vanguardIds.last()).headingDeg)
            rollback2.restore()
            assertEquals(preLockSnapshot.getValue(vanguardIds.last()), plan.slotFor(vanguardIds.last()))

            dispatchGroupMove(ctx, "bs14", allIds, goal)
            var simStep = 0L
            var finishedStep = -1L
            while (simStep < 3600L) {
                stepSilent(ctx, simStep++)
                if (simStep >= 5L && fleet().all { it.moveTarget == null && it.tasks.isEmpty() }) {
                    finishedStep = simStep
                    break
                }
            }
            val unarrivedShips = fleet().filter { it.moveTarget != null || it.tasks.isNotEmpty() }
                .joinToString { u -> "${u.unitId}(d=${"%.1f".format(hypot(u.position.x - goal.x, u.position.y - goal.y))},spd=${"%.2f".format(u.speed)})" }
            assertTrue(finishedStep > 0L, "Expected 14 battleShips to finish parallel berthing within 3600 steps; unarrived=$unarrivedShips")

            // Converge any residual soft-hull relaxation and verify 0.0 steady-state drift
            var quiet = 0
            var prev = fleet().associate { it.unitId to it.position }
            for (r in 1..240) {
                stepSilent(ctx, simStep++)
                val cur = fleet()
                val dMax = cur.maxOf { u -> hypot(u.position.x - prev.getValue(u.unitId).x, u.position.y - prev.getValue(u.unitId).y) }
                prev = cur.associate { it.unitId to it.position }
                if (dMax == 0.0) {
                    if (++quiet >= 8) break
                } else {
                    quiet = 0
                }
            }
            val berthedFleet = fleet()
            assertZeroHardCorePenetration(berthedFleet, simStep)
            val locked = berthedFleet.associate { it.unitId to it.position }
            var drift = 0.0
            repeat(300) {
                stepSilent(ctx, simStep++)
                for (u in fleet()) {
                    val p0 = locked.getValue(u.unitId)
                    drift = max(drift, hypot(u.position.x - p0.x, u.position.y - p0.y))
                }
            }
            assertEquals(0.0, drift, "Expected 0.0 post-berth drift across 300 steps for 14 capsule-core battleShips")
        } finally {
            ctx.close()
        }
    }

    private data class RecordedGroupOrder(
        val unitIds: List<String>,
        val target: Position,
    )

    private fun runAiWideFrontProbe(
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        unitCount: Int,
        seed: Long,
        targetBuildingPos: Position,
        targetTypeId: String = "landFactory",
        runSecondCooldownCheckStep: Boolean = false,
    ): Pair<List<RecordedGroupOrder>, Int> {
        val spawns = ArrayList<UnitSpawn>(unitCount + 2)
        spawns.add(UnitSpawn("ai-hq", "p1", "commandCenter", Position(760.0, 320.0), 0.0))
        spawns.add(UnitSpawn("enemy-target", "p2", targetTypeId, targetBuildingPos, 0.0))
        for (i in 0 until unitCount) {
            val col = i % 12
            val row = i / 12
            spawns.add(
                UnitSpawn(
                    unitId = "ai-tank-%03d".format(i),
                    ownerPlayerId = "p1",
                    typeId = "c_tank",
                    position = Position(680.0 + col * 34.0, 460.0 + row * 34.0),
                    heading = 90.0,
                ),
            )
        }
        val init = SimulationContext.initialize(
            buildScenario(
                id = "p029-003-ai-wide-front",
                map = map,
                defs = defs,
                spawns = spawns,
                p1Control = PlayerControl.AI,
                p2Control = PlayerControl.LOCAL,
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        try {
            var stepIdx = 0L
            stepSilent(ctx, stepIdx++)

            val matchContext = AiMatchContext(
                playerId = "p1",
                teamId = "t1",
                seats = listOf(
                    AiSeatSummary("p1", "t1", PlayerControl.AI),
                    AiSeatSummary("p2", "t2", PlayerControl.LOCAL),
                ),
                initialSpawnPointsByPlayer = mapOf(
                    "p1" to listOf(Position(760.0, 320.0)),
                    "p2" to listOf(targetBuildingPos),
                ),
                unitDefinitions = defs,
                unitIntrospections = defs.mapValues { it.value.aiIntrospection() },
                random = Random(seed),
                rules = AiMatchRulesSummary(
                    winMode = MatchWinMode.SANDBOX,
                    noNukes = false,
                    incomeMultiplier = 1.0f,
                    startingCredits = 500_000L,
                    mapWidthTiles = map.widthTiles,
                    mapHeightTiles = map.heightTiles,
                    tileWidth = map.tileWidth,
                    tileHeight = map.tileHeight,
                ),
                navigationTerrainLookup = { mt -> ctx.authorizedNavigationTerrain(ctx.world, "p1", mt) },
            )
            val roster = AiRosterIndex.build(matchContext)
            val coordinator = AiTacticalSquadCoordinator()
            coordinator.onMatchStart(matchContext, roster)

            val recordedFirstStep = ArrayList<RecordedGroupOrder>()
            var secondStepGroupOrderCount = 0

            fun buildSink(into: MutableList<RecordedGroupOrder>?): AiCommandSink = object : IsolatedCommandSink() {
                private var seq = 0
                override val world: WorldHandle get() = ctx.world
                override val playerId: String get() = "p1"
                override fun nextActionId(prefix: String): String = "$prefix-${++seq}"
                override fun submit(action: Action): ActionResult = ctx.submit(action)
                override fun submitGroupMove(
                    unitIds: Collection<String>,
                    target: Position,
                    cohortEscort: Boolean,
                    append: Boolean,
                ): List<ActionResult> {
                    val ids = unitIds.toList()
                    val plan = ctx.requestGroupMove("p1", ids, target, cohortEscort = cohortEscort)
                    return ids.map { uid ->
                        val act = MoveAction(nextActionId("gm"), "p1", uid, target, ctx.world, append = append, cohortEscort = cohortEscort)
                        if (plan != null) ctx.submitGroupMove(act, plan) else ctx.submit(act)
                    }
                }

                override fun submitGroupAttackMove(
                    unitIds: Collection<String>,
                    target: Position,
                    cohortEscort: Boolean,
                    append: Boolean,
                ): List<ActionResult> {
                    val ids = unitIds.toList()
                    if (into != null) {
                        into.add(RecordedGroupOrder(ids, target))
                    } else {
                        secondStepGroupOrderCount++
                    }
                    val plan = ctx.requestGroupMove("p1", ids, target, cohortEscort = cohortEscort)
                    return ids.map { uid ->
                        val act = AttackMoveAction(nextActionId("gam"), "p1", uid, target, ctx.world, append = append, cohortEscort = cohortEscort)
                        if (plan != null) ctx.submitGroupAttackMove(act, plan) else ctx.submit(act)
                    }
                }
            }

            val obs1 = ctx.observePlayer(ctx.world, "p1")
            coordinator.onTacticalStep(matchContext, roster, BasicAiProfile.HARD, obs1, buildSink(recordedFirstStep))

            if (runSecondCooldownCheckStep) {
                repeat(15) {
                    stepSilent(ctx, stepIdx++)
                }
                val obs2 = ctx.observePlayer(ctx.world, "p1")
                coordinator.onTacticalStep(matchContext, roster, BasicAiProfile.HARD, obs2, buildSink(null))
            }
            return recordedFirstStep to secondStepGroupOrderCount
        } finally {
            ctx.close()
        }
    }

    @Test
    fun aiWideFrontMultiAnchorCoastalDispatchEnforcesConnectivityClearanceCanyonFallbackAndDeterminism() {
        val defs = loadCoreDefinitions()

        // Topology A: Wide coastal front at y=1680 where west side x < 500 (col < 25) is separated by a
        // full north-south water channel (cols 22..24) creating an isolated west island (cols 0..21)!
        // Meanwhile main beachhead (cols 25..119) is connected and open.
        val coastalWithIsolatedIslandMap = openArenaMap(widthTiles = 120, heightTiles = 110, medium = MovementType.LAND) { col, _ ->
            col in 22..24
        }
        val coastalTarget = Position(660.0, 1680.0)
        val (orders60Run1, cooldownReissues) = runAiWideFrontProbe(
            map = coastalWithIsolatedIslandMap,
            defs = defs,
            unitCount = 60,
            seed = 2029003L,
            targetBuildingPos = coastalTarget,
            runSecondCooldownCheckStep = true,
        )
        val (orders60Run2, _) = runAiWideFrontProbe(
            map = coastalWithIsolatedIslandMap,
            defs = defs,
            unitCount = 60,
            seed = 2029003L,
            targetBuildingPos = coastalTarget,
            runSecondCooldownCheckStep = false,
        )

        // 100% deterministic command reproduction under identical seed
        assertEquals(orders60Run1, orders60Run2, "Wide-front multi-anchor dispatch must be 100% deterministic")
        assertTrue(
            orders60Run1.size in 2..4,
            "Expected 60-unit coastal offensive to split across 2..4 parallel anchors, got ${orders60Run1.size}",
        )
        assertEquals(60, orders60Run1.sumOf { it.unitIds.size }, "All 60 units must be dispatched without loss")
        assertEquals(60, orders60Run1.flatMap { it.unitIds }.toSet().size, "Zero duplicate unit dispatches allowed")
        assertEquals(
            0,
            cooldownReissues,
            "Subsequent tactical step within cooldown must not thrash/re-issue orders for wing-anchor units",
        )

        val navCheckCtx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("nav-check", coastalWithIsolatedIslandMap, defs, emptyList())),
        ).context
        try {
            val navA = navCheckCtx.authorizedNavigationTerrain(navCheckCtx.world, "p1", MovementType.LAND)
            val refCol = floor(coastalTarget.x / 20.0).toInt()
            val refRow = floor(coastalTarget.y / 20.0).toInt()
            for (order in orders60Run1) {
                val aCol = floor(order.target.x / 20.0).toInt()
                val aRow = floor(order.target.y / 20.0).toInt()
                assertTrue(aCol >= 25, "Wing anchor ($aCol, $aRow) must never cross onto disconnected west island (cols 0..21)")
                assertTrue(
                    navA.isConnected(refCol, refRow, aCol, aRow, 1),
                    "Anchor ($aCol, $aRow) must share minRings=1 connected component with ($refCol, $refRow)",
                )
                assertTrue(
                    navA.clearanceRings(aCol, aRow) >= 2,
                    "Anchor ($aCol, $aRow) must satisfy clearanceRings >= 2, got ${navA.clearanceRings(aCol, aRow)}",
                )
            }
        } finally {
            navCheckCtx.close()
        }

        // Verify >= 112 units on wide open plain splits up to 4 anchors
        val wideOpenMap = openArenaMap(widthTiles = 120, heightTiles = 110, medium = MovementType.LAND)
        val (orders120, _) = runAiWideFrontProbe(
            map = wideOpenMap,
            defs = defs,
            unitCount = 120,
            seed = 2029003L,
            targetBuildingPos = Position(1200.0, 1700.0),
        )
        assertEquals(4, orders120.size, "Expected 120-unit open-front offensive to fan out across 4 parallel anchors")
        assertEquals(120, orders120.sumOf { it.unitIds.size })

        // Topology B: Narrow 2-tile canyon throat around target (x = 890 -> cols 44..45 passable, all other cols blocked for rows >= 60)
        val narrowCanyonMap = openArenaMap(widthTiles = 120, heightTiles = 110, medium = MovementType.LAND) { col, row ->
            row >= 60 && col !in 44..45
        }
        val (canyonOrders, _) = runAiWideFrontProbe(
            map = narrowCanyonMap,
            defs = defs,
            unitCount = 60,
            seed = 2029003L,
            targetBuildingPos = Position(890.0, 1680.0),
            targetTypeId = "c_tank",
        )
        assertEquals(
            1,
            canyonOrders.size,
            "Narrow canyon with no clearanceRings>=2 wing anchors must gracefully degrade to 1 center anchor",
        )
        assertEquals(60, canyonOrders.single().unitIds.size)

        // Topology C (Blocking-1 regression):
        // 1) Past 90-step cooldown stability when an allied forward unit illuminates an empty wing anchor
        //    while the true objectiveTarget building is still alive and the main 60-unit cohort is en route;
        // 2) Post-wing-arrival / near-range centripetal convergence onto resolvedTarget (zero outer-wing loop).
        verifyEnRouteStabilityPastCooldownAndPostWingCentripetalConvergence(wideOpenMap, defs)
    }

    private fun verifyEnRouteStabilityPastCooldownAndPostWingCentripetalConvergence(
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
    ) {
        val objectivePos = Position(1200.0, 1750.0)
        val spawns = ArrayList<UnitSpawn>(64)
        spawns.add(UnitSpawn("ai-hq", "p1", "commandCenter", Position(760.0, 260.0), 0.0))
        spawns.add(UnitSpawn("enemy-fac", "p2", "landFactory", objectivePos, 0.0))
        val mainArmyIds = ArrayList<String>(60)
        for (i in 0 until 60) {
            val uid = "ai-tank-%03d".format(i)
            mainArmyIds.add(uid)
            val col = i % 12
            val row = i / 12
            spawns.add(
                UnitSpawn(
                    unitId = uid,
                    ownerPlayerId = "p1",
                    typeId = "c_tank",
                    position = Position(960.0 + col * 34.0, 380.0 + row * 34.0),
                    heading = 90.0,
                ),
            )
        }
        // Place two allied spotter combat units near the left & right wing beaches (~1580..1620 Y, x=980 & x=1420,
        // out of c_tank weapon range of enemy-fac at (1200, 1750)!) so both empty wing anchors are illuminated
        // from step 0 while enemy-fac at objectivePos remains alive!
        spawns.add(UnitSpawn("ally-spot-left", "p1", "c_tank", Position(960.0, 1540.0), 90.0))
        spawns.add(UnitSpawn("ally-spot-right", "p1", "c_tank", Position(1440.0, 1540.0), 90.0))

        val init = SimulationContext.initialize(
            buildScenario(
                id = "p029-003-ai-wing-lifecycle",
                map = map,
                defs = defs,
                spawns = spawns,
                p1Control = PlayerControl.AI,
                p2Control = PlayerControl.LOCAL,
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        try {
            var stepIdx = 0L
            stepSilent(ctx, stepIdx++)
            val matchContext = AiMatchContext(
                playerId = "p1",
                teamId = "t1",
                seats = listOf(
                    AiSeatSummary("p1", "t1", PlayerControl.AI),
                    AiSeatSummary("p2", "t2", PlayerControl.LOCAL),
                ),
                initialSpawnPointsByPlayer = mapOf(
                    "p1" to listOf(Position(760.0, 260.0)),
                    "p2" to listOf(objectivePos),
                ),
                unitDefinitions = defs,
                unitIntrospections = defs.mapValues { it.value.aiIntrospection() },
                random = Random(2029003L),
                rules = AiMatchRulesSummary(
                    winMode = MatchWinMode.SANDBOX,
                    noNukes = false,
                    incomeMultiplier = 1.0f,
                    startingCredits = 500_000L,
                    mapWidthTiles = map.widthTiles,
                    mapHeightTiles = map.heightTiles,
                    tileWidth = map.tileWidth,
                    tileHeight = map.tileHeight,
                ),
                navigationTerrainLookup = { mt -> ctx.authorizedNavigationTerrain(ctx.world, "p1", mt) },
            )
            val roster = AiRosterIndex.build(matchContext)
            val coordinator = AiTacticalSquadCoordinator()
            coordinator.onMatchStart(matchContext, roster)

            fun runStepAndRecord(): List<RecordedGroupOrder> {
                val out = ArrayList<RecordedGroupOrder>()
                val sink = object : IsolatedCommandSink() {
                    private var seq = 0
                    override val world: WorldHandle get() = ctx.world
                    override val playerId: String get() = "p1"
                    override fun nextActionId(prefix: String): String = "$prefix-$stepIdx-${++seq}"
                    override fun submit(action: Action): ActionResult = ctx.submit(action)
                    override fun submitGroupMove(
                        unitIds: Collection<String>,
                        target: Position,
                        cohortEscort: Boolean,
                        append: Boolean,
                    ): List<ActionResult> {
                        val ids = unitIds.toList()
                        val plan = ctx.requestGroupMove("p1", ids, target, cohortEscort = cohortEscort)
                        return ids.map { uid ->
                            val act = MoveAction(nextActionId("gm"), "p1", uid, target, ctx.world, append = append, cohortEscort = cohortEscort)
                            if (plan != null) ctx.submitGroupMove(act, plan) else ctx.submit(act)
                        }
                    }

                    override fun submitGroupAttackMove(
                        unitIds: Collection<String>,
                        target: Position,
                        cohortEscort: Boolean,
                        append: Boolean,
                    ): List<ActionResult> {
                        val ids = unitIds.toList()
                        out.add(RecordedGroupOrder(ids, target))
                        val plan = ctx.requestGroupMove("p1", ids, target, cohortEscort = cohortEscort)
                        return ids.map { uid ->
                            val act = AttackMoveAction(nextActionId("gam"), "p1", uid, target, ctx.world, append = append, cohortEscort = cohortEscort)
                            if (plan != null) ctx.submitGroupAttackMove(act, plan) else ctx.submit(act)
                        }
                    }
                }
                val obs = ctx.observePlayer(ctx.world, "p1")
                coordinator.onTacticalStep(matchContext, roster, BasicAiProfile.HARD, obs, sink)
                return out
            }

            // Phase 1 (far dispatch): fans out into 3 anchors (left wing, center, right wing)
            val wave1 = runStepAndRecord()
            assertEquals(3, wave1.size, "Expected initial far offensive wave to split across 3 wide-front anchors")

            // Advance 110 ticks (> 90-step DEFENSE_REISSUE_COOLDOWN_STEPS!):
            // Main 60-tank army is still > 1,000px away en route while empty wing beaches are illuminated by spotters,
            // and enemy-fac at objectivePos is still alive -> zero en-route main-army units may be re-dispatched!
            repeat(110) { stepSilent(ctx, stepIdx++) }
            val postCooldownOrders = runStepAndRecord()
            val reissuedMainArmyUnits = postCooldownOrders.flatMap { it.unitIds }.count { it in mainArmyIds }
            assertEquals(
                0,
                reissuedMainArmyUnits,
                "En-route main army units must NOT thrash/re-issue past 90-step cooldown when wing beach is illuminated while objective still holds enemy building",
            )

            // Phase 2 (wing arrival & centripetal convergence):
            // Relocate all 62 mobile combat units onto their assigned outer wing beaches (+/-210px around objectivePos)
            // and clear tasks to simulate outer-wing arrival where centroid sits right near objectivePos (dist < 360px).
            for ((idx, uid) in (mainArmyIds + listOf("ally-spot-left", "ally-spot-right")).withIndex()) {
                val u = ctx.currentStepState.units.getValue(uid)
                val side = if (idx % 2 == 0) -1.0 else 1.0
                val row = (idx / 2) % 6
                val col = (idx / 12)
                u.position = Position(objectivePos.x + side * (225.0 + col * 24.0), objectivePos.y - 60.0 + row * 24.0)
                assertIs<ActionResult.Accepted>(ctx.submit(StopAction("stop-wing-$idx", "p1", uid, ctx.world)))
            }
            stepSilent(ctx, stepIdx++)
            val convergenceOrders = runStepAndRecord()
            assertEquals(
                1,
                convergenceOrders.size,
                "Once outer wings arrive near objective (or within MIN_ADVANCE_DISTANCE_PX), dispatch must converge to 1 single center anchor instead of looping on outer wings",
            )
            val convergedTarget = convergenceOrders.single().target
            assertTrue(
                hypot(convergedTarget.x - objectivePos.x, convergedTarget.y - objectivePos.y) <= 75.0,
                "Converged single order must target resolvedTarget adjacent to center objectivePos=$objectivePos, got $convergedTarget",
            )
        } finally {
            ctx.close()
        }
    }
}
