package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.BuildProfile
import com.rustedwarfare.reforge.core.content.BuildingFootprint
import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.DurabilityProfile
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.HoverProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.ProductionProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import com.rustedwarfare.reforge.core.navigation.HullTerrainGrid
import com.rustedwarfare.reforge.core.navigation.UnitContact
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Behavioral contract suite for ENG-P020-001 (SPEC §4.1 / ADR-018):
 * Covers slender capsule collision geometry, zero-friction tangential slip, 6-unit nose-to-tail
 * snake buckling & middle-unit self-extraction, T-bone & tight parallel 90°/180° turns,
 * mass-ratio rotational sweep push, fluid/hover-only shore lever reaction escape vs LAND zero
 * lateral slip (Guardrail 1), and parallel lanes + parallel berthing across WATER, HOVER, and LAND.
 */
class CapsuleKinematicsAndBerthingContractTest {

    private fun openArenaMap(
        widthTiles: Int = 48,
        heightTiles: Int = 36,
        medium: MovementType,
        wallPredicate: (Int, Int) -> Boolean = { _, _ -> false },
    ): MapDefinition {
        var result: MapDefinition? = null
        WaterTestScene.withMap { template ->
            val waterGid = template.groundGids[template.widthTiles - 1]
            val landGid = template.groundGids.first()
            val total = widthTiles * heightTiles
            val gids = IntArray(total) { idx ->
                val col = idx % widthTiles
                val row = idx / widthTiles
                if (medium == MovementType.WATER) {
                    if (wallPredicate(col, row)) landGid else waterGid
                } else {
                    landGid
                }
            }
            val blocked = BooleanArray(total) { idx ->
                val col = idx % widthTiles
                val row = idx / widthTiles
                medium != MovementType.WATER && wallPredicate(col, row)
            }
            val extraBlocked = if (medium == MovementType.HOVER) {
                buildSet {
                    for (r in 0 until heightTiles) for (c in 0 until widthTiles) {
                        if (wallPredicate(c, r)) add(c to r)
                    }
                }
            } else emptySet()
            result = MapDefinition(
                widthTiles, heightTiles, 20, 20, template.tileSets,
                gids, BlockingGrid(widthTiles, heightTiles, blocked), extraBlocked,
            )
        }
        return checkNotNull(result)
    }

    private fun slenderUnit(
        id: String,
        medium: MovementType,
        length: Double = 64.0,
        width: Double = 18.0,
        mass: Double = 36_000.0,
        moveSpeed: Double = 1.15,
        turnSpeed: Double = 2.8,
    ): UnitDefinition {
        val base = WaterTestScene.unit(if (medium == MovementType.WATER) MovementType.WATER else MovementType.LAND)
        val hover = if (medium == MovementType.HOVER) HoverProfile() else null
        return UnitDefinition(
            id = id,
            className = base.className,
            radius = width * 0.5,
            displayRadius = length * 0.5,
            totalFrames = base.totalFrames,
            imagePath = base.imagePath,
            imageScale = base.imageScale,
            movement = MovementProfile(
                type = medium,
                moveSpeed = moveSpeed,
                moveAccelerationSpeed = 0.06,
                moveDecelerationSpeed = 0.12,
                maxTurnSpeed = turnSpeed,
                turnAcceleration = 0.35,
                slidingMode = false,
                ignoringBody = false,
                hover = hover,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 24,
            durability = DurabilityProfile(2000.0, null),
            build = BuildProfile(1000L, 0.01f),
            movementCollision = MovementCollisionShape.Capsule(length, width),
            mass = mass,
        )
    }

    private fun lightCircleUnit(id: String, medium: MovementType, radius: Double = 7.0, mass: Double = 1_500.0): UnitDefinition {
        val base = WaterTestScene.unit(if (medium == MovementType.WATER) MovementType.WATER else MovementType.LAND)
        val hover = if (medium == MovementType.HOVER) HoverProfile() else null
        return UnitDefinition(
            id = id,
            className = base.className,
            radius = radius,
            displayRadius = radius,
            totalFrames = base.totalFrames,
            imagePath = base.imagePath,
            imageScale = base.imageScale,
            movement = MovementProfile(
                type = medium,
                moveSpeed = 1.4,
                moveAccelerationSpeed = 0.08,
                moveDecelerationSpeed = 0.15,
                maxTurnSpeed = 4.0,
                turnAcceleration = 0.5,
                slidingMode = false,
                ignoringBody = false,
                hover = hover,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 24,
            durability = DurabilityProfile(400.0, null),
            movementCollision = MovementCollisionShape.Circle(radius),
            mass = mass,
        )
    }

    private fun assertZeroHardOverlaps(frame: Observation, defs: Map<String, UnitDefinition>, map: MapDefinition, medium: MovementType) {
        val grid = HullTerrainGrid.authoritative(map, medium)
        val mobile = frame.units.filter { it.alive && defs.getValue(it.typeId).building == null }
        for (i in mobile.indices) {
            val a = mobile[i]
            val sa = defs.getValue(a.typeId).movementCollision
            assertTrue(
                UnitContact.poseFits(sa, a.position, a.heading, grid),
                "Step ${frame.stepIndex}: ${a.unitId} (${a.position}, h=${a.heading}) penetrated terrain",
            )
            for (j in i + 1 until mobile.size) {
                val b = mobile[j]
                val defA = defs.getValue(a.typeId)
                val defB = defs.getValue(b.typeId)
                val ca = defA.pairHardCoreShape(defB)
                val cb = defB.pairHardCoreShape(defA)
                val clr = UnitContact.poseClearance(ca, a.position, a.heading, cb, b.position, b.heading)
                assertTrue(
                    clr >= -1e-3,
                    "Step ${frame.stepIndex}: hard-core overlap between ${a.unitId} and ${b.unitId} (clearance=$clr)",
                )
            }
        }
    }

    @Test
    fun equal_length_and_width_capsule_degenerates_identically_to_circle() {
        val capsule = MovementCollisionShape.Capsule(20.0, 20.0)
        val circle = MovementCollisionShape.Circle(10.0)
        assertEquals(0.0, capsule.halfSegment, 1e-12)
        assertEquals(10.0, capsule.capRadius, 1e-12)
        assertEquals(circle.boundingRadius, capsule.boundingRadius, 1e-12)
        for (heading in listOf(0.0, 37.5, 90.0, 143.0, 270.0)) {
            val c1 = CapsuleGeometry.clearance(capsule, Position(100.0, 100.0), heading, circle, Position(123.5, 108.0), 0.0)
            val c2 = CapsuleGeometry.clearance(circle, Position(100.0, 100.0), 0.0, circle, Position(123.5, 108.0), 0.0)
            assertEquals(c2, c1, 1e-12)
        }
    }

    @Test
    fun six_unit_nose_to_tail_snake_buckles_on_side_impact_and_middle_member_drives_out_across_all_media() {
        for (medium in listOf(MovementType.WATER, MovementType.HOVER, MovementType.LAND)) {
            val map = openArenaMap(medium = medium)
            val ship = slenderUnit("slender", medium, length = 56.0, width = 16.0, mass = 24_000.0)
            val rammer = slenderUnit("rammer", medium, length = 56.0, width = 16.0, mass = 36_000.0, moveSpeed = 1.4)
            val defs = mapOf(ship.id to ship, rammer.id to rammer)

            // Part A: Middle member #2 in a tight 0-clearance 6-unit nose-to-tail line drives out on its own
            val lineSpawns = (0 until 6).map { idx ->
                UnitSpawn("line-$idx", "p1", ship.id, Position(180.0 + idx * 56.0, 320.0), 90.0)
            }
            val base = WaterTestScene.scenario(map, medium, Position(180.0, 320.0)).copy(
                unitDefinitions = defs,
                units = lineSpawns,
            )
            val ctxExtract = assertIs<InitResult.Accepted>(SimulationContext.initialize(base)).context
            try {
                val exitGoal = Position(320.0, 160.0)
                assertIs<ActionResult.Accepted>(
                    ctxExtract.submit(MoveAction("extract-mid", "p1", "line-2", exitGoal, ctxExtract.world))
                )
                var arrived = false
                for (step in 0L until 900L) {
                    val f = ctxExtract.advance(Step(step, 1.0, "sim-tick"))
                    assertZeroHardOverlaps(f, defs, map, medium)
                    if (Event("movement-arrived", "line-2") in f.events) {
                        arrived = true
                        break
                    }
                }
                assertTrue(arrived, "[$medium] Middle capsule in 6-unit nose-to-tail snake must turn out and arrive without OBB lock")
            } finally {
                ctxExtract.close()
            }

            // Part B: Lateral impact + collinear compression buckles the 6-unit line without rigid-rod lock
            val ramScene = base.copy(
                units = lineSpawns + UnitSpawn("ram", "p1", rammer.id, Position(348.0, 420.0), 0.0),
            )
            val ctxRam = assertIs<InitResult.Accepted>(SimulationContext.initialize(ramScene)).context
            try {
                assertIs<ActionResult.Accepted>(
                    ctxRam.submit(MoveAction("ram-through", "p1", "ram", Position(348.0, 200.0), ctxRam.world))
                )
                for (step in 0L until 700L) {
                    val f = ctxRam.advance(Step(step, 1.0, "sim-tick"))
                    assertZeroHardOverlaps(f, defs, map, medium)
                }
                val endUnits = ctxRam.observe().units.associateBy { it.unitId }
                val maxBuckleY = (0 until 6).maxOf { abs(endUnits.getValue("line-$it").position.y - 320.0) }
                assertTrue(
                    maxBuckleY > 6.0 || endUnits.getValue("ram").position.y < 245.0,
                    "[$medium] 6-unit snake must buckle or part under lateral impact (maxBuckleY=$maxBuckleY, ram=${endUnits.getValue("ram").position})",
                )
            } finally {
                ctxRam.close()
            }
        }
    }

    @Test
    fun tight_parallel_90_and_180_turns_and_t_bone_slip_complete_with_zero_corner_lock_across_all_media() {
        for (medium in listOf(MovementType.WATER, MovementType.HOVER, MovementType.LAND)) {
            val map = openArenaMap(medium = medium)
            val hull = slenderUnit("slender", medium, length = 64.0, width = 18.0, mass = 30_000.0, turnSpeed = 3.2)
            val defs = mapOf(hull.id to hull)

            // 1. Tight side-by-side (0.0 initial lateral gap: dy = 18.0 == width!) synchronous 90° and 180° turns
            for ((label, goalA, goalB) in listOf(
                Triple("parallel-90", Position(300.0, 140.0), Position(336.0, 140.0)),
                Triple("parallel-180", Position(140.0, 310.0), Position(140.0, 346.0)),
            )) {
                val scene = WaterTestScene.scenario(map, medium, Position(320.0, 320.0)).copy(
                    unitDefinitions = defs,
                    units = listOf(
                        UnitSpawn("p0", "p1", hull.id, Position(320.0, 320.0), 90.0),
                        UnitSpawn("p1", "p1", hull.id, Position(320.0, 338.0), 90.0), // exact 18.0px touch!
                    ),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m0", "p1", "p0", goalA, ctx.world)))
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m1", "p1", "p1", goalB, ctx.world)))
                    val arrivedSet = HashSet<String>()
                    for (step in 0L until 1100L) {
                        val f = ctx.advance(Step(step, 1.0, "sim-tick"))
                        assertZeroHardOverlaps(f, defs, map, medium)
                        for (ev in f.events) {
                            if (ev.kind == "movement-arrived" && ev.unitId != null) arrivedSet += ev.unitId
                        }
                        if (arrivedSet.size == 2 && f.units.all { it.moveTarget == null }) {
                            break
                        }
                    }
                    assertEquals(setOf("p0", "p1"), arrivedSet, "[$medium/$label] Tight side-by-side capsules must smoothly complete synchronous turn without lock")
                } finally {
                    ctx.close()
                }
            }

            // 2. T-bone mid-waist contact (`丁字顶腰`): vertical mover meets horizontal capsule mid-hull and slips around
            val tScene = WaterTestScene.scenario(map, medium, Position(400.0, 300.0)).copy(
                unitDefinitions = defs,
                players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
                units = listOf(
                    UnitSpawn("bar", "p2", hull.id, Position(400.0, 300.0), 90.0),
                    UnitSpawn("tbone", "p1", hull.id, Position(412.0, 341.0), 0.0), // bow cap touches bar's flank!
                ),
            )
            val ctxT = assertIs<InitResult.Accepted>(SimulationContext.initialize(tScene)).context
            try {
                assertIs<ActionResult.Accepted>(ctxT.submit(MoveAction("pass-t", "p1", "tbone", Position(480.0, 180.0), ctxT.world)))
                var passed = false
                for (step in 0L until 1100L) {
                    val f = ctxT.advance(Step(step, 1.0, "sim-tick"))
                    assertZeroHardOverlaps(f, defs, map, medium)
                    val tb = f.units.single { it.unitId == "tbone" }
                    if (Event("movement-arrived", "tbone") in f.events && tb.position.y < 200.0) {
                        passed = true
                        break
                    }
                }
                assertTrue(passed, "[$medium/T-bone] Capsule in T-bone contact must turn & tangentially slip past without corner bite")
            } finally {
                ctxT.close()
            }
        }
    }

    @Test
    fun heavy_capsule_sweeps_light_units_at_bow_and_stern_while_shore_lever_escape_obeys_medium_friction_guardrail() {
        // Part 1: Rotational sweep push of light movable units (both friend and foe) across WATER, HOVER, LAND
        for (medium in listOf(MovementType.WATER, MovementType.HOVER, MovementType.LAND)) {
            for (blockerOwner in listOf("p1", "p2")) {
                val map = openArenaMap(medium = medium)
                val heavy = slenderUnit("flagship", medium, length = 84.0, width = 20.0, mass = 42_000.0, moveSpeed = 1.0, turnSpeed = 3.0)
                    .withStrictExteriorWall()
                val light = lightCircleUnit("boat", medium, radius = 6.0, mass = 1_500.0)
                val defs = mapOf(heavy.id to heavy, light.id to light)
                // Flagship at (400, 320) facing East (90°): bow tip at x=442, stern tip at x=358.
                // Place light boat right beside the bow starboard cheek at (434, 336.2) so CW turn sweeps it outward!
                val boatStart = Position(434.0, 336.2)
                val scene = WaterTestScene.scenario(map, medium, Position(400.0, 320.0)).copy(
                    unitDefinitions = defs,
                    players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
                    units = listOf(
                        UnitSpawn("flagship", "p1", heavy.id, Position(400.0, 320.0), 90.0),
                        UnitSpawn("light-bow", blockerOwner, light.id, boatStart, 0.0),
                    ),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("turn-south", "p1", "flagship", Position(400.0, 520.0), ctx.world)))
                    var boatSwept = false
                    for (step in 0L until 180L) {
                        val f = ctx.advance(Step(step, 1.0, "sim-tick"))
                        assertZeroHardOverlaps(f, defs, map, medium)
                        val bPos = f.units.single { it.unitId == "light-bow" }.position
                        if (hypot(bPos.x - boatStart.x, bPos.y - boatStart.y) > 2.5) {
                            boatSwept = true
                        }
                    }
                    val fEnd = ctx.observe().units.single { it.unitId == "flagship" }
                    assertTrue(boatSwept, "[$medium/owner=$blockerOwner] Heavy capsule turn must sweep light unit outward")
                    assertTrue(
                        abs(ScreenPlane.difference(fEnd.heading, 180.0)) < 25.0 && fEnd.position.y > 350.0,
                        "[$medium/owner=$blockerOwner] Heavy capsule must turn past light unit and advance south: ${fEnd.position}/${fEnd.heading}",
                    )
                } finally {
                    ctx.close()
                }
            }
        }

        // Part 2 (Guardrail 1): Shore/wall lever reaction escape is ENABLED for WATER & HOVER, FORBIDDEN for LAND!
        // Build a horizontal wall along row 0..4 (`y in [0, 100]`, open space `y > 100`).
        // Place a `84 x 20` capsule (`halfSeg = 32, capR = 10`) at `(400, 110.02)` (`0.02px` from wall `y = 100`!),
        // facing East (`90°`), and command a turn toward `(520, 280)` (`~146°`, stern swings North into wall `y = 100`!).
        for (medium in listOf(MovementType.WATER, MovementType.HOVER, MovementType.LAND)) {
            val map = openArenaMap(medium = medium) { _, row -> row in 0..4 }
            val heavy = slenderUnit("lever-unit", medium, length = 84.0, width = 20.0, mass = 40_000.0, moveSpeed = 1.0, turnSpeed = 3.5)
            val defs = mapOf(heavy.id to heavy)
            val startPos = Position(400.0, 110.02)
            val scene = WaterTestScene.scenario(map, medium, startPos).copy(
                unitDefinitions = defs,
                units = listOf(UnitSpawn("u", "p1", heavy.id, startPos, 90.0)),
            )
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("turn-away", "p1", "u", Position(520.0, 280.0), ctx.world)))
                var maxEarlyY = startPos.y
                for (step in 0L until 12L) {
                    val f = ctx.advance(Step(step, 1.0, "sim-tick"))
                    assertZeroHardOverlaps(f, defs, map, medium)
                    val u = f.units.single()
                    if (u.position.y > maxEarlyY) maxEarlyY = u.position.y
                }
                if (medium == MovementType.LAND) {
                    // Verify on a zero-translation pure turn probe (`moveSpeed = 0.0001`) that LAND center y stays 110.02!
                    val pureTurnLand = slenderUnit("pure-turn-land", MovementType.LAND, length = 84.0, width = 20.0, mass = 40_000.0, moveSpeed = 0.0001, turnSpeed = 4.0)
                    val landScene = scene.copy(unitDefinitions = mapOf(pureTurnLand.id to pureTurnLand),
                        units = listOf(UnitSpawn("u", "p1", pureTurnLand.id, startPos, 90.0)))
                    val landCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(landScene)).context
                    try {
                        assertIs<ActionResult.Accepted>(landCtx.submit(MoveAction("turn-land", "p1", "u", Position(520.0, 280.0), landCtx.world)))
                        for (s in 0L until 12L) {
                            val lf = landCtx.advance(Step(s, 1.0, "sim-tick"))
                            assertZeroHardOverlaps(lf, landScene.unitDefinitions, map, MovementType.LAND)
                        }
                        val lu = landCtx.observe().units.single()
                        assertEquals(startPos.y, lu.position.y, 1e-3, "LAND capsule against wall must keep strictly zero lateral center slip")
                    } finally {
                        landCtx.close()
                    }
                } else {
                    // WATER and HOVER lever-escape away from the wall (`maxEarlyY > 110.25`) and complete the turn to target!
                    assertTrue(maxEarlyY > startPos.y + 0.25, "[$medium] Fluid/hover capsule must lever-shift center away from shore (maxEarlyY=$maxEarlyY)")
                    var arrived = false
                    for (step in 12L until 900L) {
                        val f = ctx.advance(Step(step, 1.0, "sim-tick"))
                        assertZeroHardOverlaps(f, defs, map, medium)
                        if (Event("movement-arrived", "u") in f.events) { arrived = true; break }
                    }
                    assertTrue(arrived, "[$medium] Fluid/hover capsule must escape shore and arrive cleanly")
                }
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun slender_group_maintains_parallel_lanes_en_route_and_settles_in_aligned_parallel_berths_across_all_media() {
        for (medium in listOf(MovementType.WATER, MovementType.HOVER, MovementType.LAND)) {
            val map = openArenaMap(medium = medium)
            val hull = slenderUnit("cruiser", medium, length = 60.0, width = 18.0, mass = 30_000.0, moveSpeed = 1.2)
            val defs = mapOf(hull.id to hull)
            val spawns = listOf(
                UnitSpawn("c0", "p1", hull.id, Position(160.0, 300.0), 90.0),
                UnitSpawn("c1", "p1", hull.id, Position(160.0, 344.0), 90.0),
            )
            val scene = WaterTestScene.scenario(map, medium, Position(160.0, 300.0)).copy(
                unitDefinitions = defs,
                units = spawns,
            )
            val click = Position(720.0, 322.0)
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val ids = listOf("c0", "c1")
                val group = assertNotNull(ctx.requestGroupMove("p1", ids, click))
                for (id in ids) {
                    assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("gm-$id", "p1", id, click, ctx.world), group))
                }
                var minMidTransitLateralGap = Double.POSITIVE_INFINITY
                var settledObs: Observation? = null
                for (step in 0L until 1400L) {
                    val f = ctx.advance(Step(step, 1.0, "sim-tick"))
                    assertZeroHardOverlaps(f, defs, map, medium)
                    val u0 = f.units.single { it.unitId == "c0" }
                    val u1 = f.units.single { it.unitId == "c1" }
                    if (u0.position.x in 300.0..600.0 && u1.position.x in 300.0..600.0) {
                        val latGap = abs(u1.position.y - u0.position.y)
                        if (latGap < minMidTransitLateralGap) minMidTransitLateralGap = latGap
                    }
                    if (u0.moveTarget == null && u0.moveArrival != null && u1.moveTarget == null && u1.moveArrival != null) {
                        settledObs = f
                        break
                    }
                }
                val end = assertNotNull(settledObs, "[$medium] Both slender units must arrive and settle")
                assertTrue(
                    minMidTransitLateralGap >= 20.0,
                    "[$medium] Slender pair must maintain parallel lane separation en route (minMidTransitLateralGap=$minMidTransitLateralGap)",
                )
                val c0 = end.units.single { it.unitId == "c0" }
                val c1 = end.units.single { it.unitId == "c1" }
                val lateralBerthGap = abs(c1.position.y - c0.position.y)
                val longitudinalSkew = abs(c1.position.x - c0.position.x)
                val headingDiff = abs(ScreenPlane.difference(c0.heading, c1.heading))
                assertTrue(lateralBerthGap >= 22.0, "[$medium] Parallel berths must keep safe transverse spacing (gap=$lateralBerthGap)")
                assertTrue(longitudinalSkew <= 18.0, "[$medium] Parallel berths must align abreast rather than nose-to-tail (skew=$longitudinalSkew)")
                assertTrue(headingDiff <= 15.0, "[$medium] Parallel berths must share travel heading (h0=${c0.heading}, h1=${c1.heading})")
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun continuous_no_rally_factory_production_disperses_slender_capsules_into_parallel_berths() {
        val map = openArenaMap(medium = MovementType.LAND)
        val carrier = slenderUnit("heavyTruck", MovementType.LAND, length = 48.0, width = 16.0, mass = 28_000.0)
        val factory = UnitDefinition(
            id = "heavyFactory",
            className = "AuthoredBuilding",
            radius = 30.0,
            displayRadius = 30.0,
            totalFrames = 1,
            imagePath = carrier.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(2000.0, null),
            construction = com.rustedwarfare.reforge.core.content.ConstructionProfile(700L, 0.001f),
            building = BuildingProfile(
                footprint = BuildingFootprint(-1, -1, 1, 1),
                placementFootprint = BuildingFootprint(-1, -1, 1, 3),
                foundationMovementType = MovementType.LAND,
            ),
            production = ProductionProfile(listOf(carrier.id), FactoryExitProfile.NATIVE_LAND, speedMultiplier = 1f, rallyEnabled = false),
        )
        val defs = mapOf(carrier.id to carrier, factory.id to factory)
        val scene = WaterTestScene.scenario(map, MovementType.LAND, Position(400.0, 220.0)).copy(
            unitDefinitions = defs,
            units = listOf(UnitSpawn("fac", "p1", factory.id, Position(400.0, 220.0), 180.0)),
            combatContract = CombatContract(12345, -1, mapOf("fac" to 8L), 9L),
            economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 0L)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            for (i in 1..3) {
                val nonce = i.toString().repeat(32)
                assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("prod-$i", "p1", "fac", carrier.id, nonce, ctx.world)))
            }
            for (step in 0L until 950L) {
                val f = ctx.advance(Step(step, 1.0, "sim-tick"))
                assertZeroHardOverlaps(f, defs, map, MovementType.LAND)
            }
            val trucks = ctx.observe().units.filter { it.typeId == carrier.id }
            assertEquals(3, trucks.size, "All 3 slender trucks must be produced")
            assertTrue(trucks.all { it.moveTarget == null }, "All 3 produced slender trucks must settle cleanly: $trucks")
            val xSpan = trucks.maxOf { it.position.x } - trucks.minOf { it.position.x }
            assertTrue(xSpan >= 36.0, "Continuous no-rally slender production must spread across parallel lateral berths (xSpan=$xSpan)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun path_clearance_cache_isolates_fluid_lever_origin_and_blocks_thin_breakwater_tunneling() {
        // 1. Cache isolation: transit ship A expands past shore cell P=(410, 110) (`P != originStart`),
        //    then shore-hugging ship B at exact P=(410, 110) (`0px` clearance to y=100 bank) plans a lever escape turn!
        val shoreMap = openArenaMap(medium = MovementType.WATER) { _, row -> row in 0..4 }
        val ship = slenderUnit("lever-cache-ship", MovementType.WATER, length = 84.0, width = 20.0, mass = 40_000.0, moveSpeed = 1.1, turnSpeed = 3.5)
        val defs = mapOf(ship.id to ship)
        val shoreStart = Position(410.0, 110.0)
        val scene = WaterTestScene.scenario(shoreMap, MovementType.WATER, shoreStart).copy(
            unitDefinitions = defs,
            units = listOf(
                UnitSpawn("transit", "p1", ship.id, Position(330.0, 130.0), 90.0),
                UnitSpawn("berthed", "p1", ship.id, shoreStart, 90.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val cache = com.rustedwarfare.reforge.core.navigation.PathClearanceCache()
            val pTerrain = com.rustedwarfare.reforge.core.navigation.PlanningTerrain.fromNoFog(shoreMap, MovementType.WATER)
            val policy = com.rustedwarfare.reforge.core.navigation.ClearanceAStarPolicy.DEFAULT
            val transitHull = com.rustedwarfare.reforge.core.navigation.RectangularDeparture(
                shape = ship.movementCollision as MovementCollisionShape.Rectangle,
                heading = 90.0,
                reverse = false,
                maneuver = true,
                allowsFluidLever = true,
                originStart = Position(330.0, 130.0),
            )
            // Warm `cache.local` at P=(410, 110) as an intermediate non-origin cell (`leverAtFrom == false`)
            val s1 = policy.beginExact(pTerrain, Position(330.0, 110.0), Position(550.0, 290.0), 10.0, transitHull)
            while (!s1.finished) s1.advance(com.rustedwarfare.reforge.core.navigation.PathWorkBudget(Int.MAX_VALUE), cache)

            // Now search from exact P=(410, 110) as origin (`leverAtFrom == true`) reusing the SAME `cache`!
            val originHull = transitHull.copy(originStart = shoreStart)
            val s2 = policy.beginExact(pTerrain, shoreStart, Position(530.0, 290.0), 10.0, originHull)
            while (!s2.finished) s2.advance(com.rustedwarfare.reforge.core.navigation.PathWorkBudget(Int.MAX_VALUE), cache)
            assertNotNull(s2.path, "Shore-berthed fluid capsule at P=(410, 110) must not be starved by cached non-origin neighbors")

            // 2. Thin 1-tile breakwater (`row == 6`, `y in [120, 140]`) right beside `shoreStart` (`y = 110`):
            //    `maxShift = 44px` (`leverStart.y = 154`) would jump across `row == 6` without continuous sweep!
            val breakwaterMap = openArenaMap(medium = MovementType.WATER) { col, row ->
                row in 0..4 || (row == 6 && col in 16..26)
            }
            val bwTerrain = com.rustedwarfare.reforge.core.navigation.PlanningTerrain.fromNoFog(breakwaterMap, MovementType.WATER)
            val bwGrid = HullTerrainGrid.authorized(bwTerrain)
            val illegalArrival = originHull.arrival(bwGrid, shoreStart, Position(530.0, 290.0), 90.0)
            assertEquals(null, illegalArrival, "Fluid lever probe must never tunnel across a 1-tile thin breakwater reef")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun rotational_sweep_and_shore_lever_never_tunnel_across_intermediate_immovable_obstacles() {
        // 1. High-turn-rate capsule (`maxTurnSpeed = 85°/tick`): heavy unpushable anchor sits in the middle of the turn arc (`~125°`),
        //    while a light pushable boat sits near `175°`. The capsule must stop BEFORE the heavy anchor without sweeping across it!
        val map = openArenaMap(medium = MovementType.WATER)
        val fastShip = slenderUnit("fast-turner", MovementType.WATER, length = 92.0, width = 20.0, mass = 36_000.0, moveSpeed = 0.2, turnSpeed = 85.0)
        val heavyAnchor = lightCircleUnit("heavy-buoy", MovementType.WATER, radius = 6.0, mass = 900_000.0)
        val lightBoat = lightCircleUnit("light-boat", MovementType.WATER, radius = 6.0, mass = 1_200.0)
        val defs = mapOf(fastShip.id to fastShip, heavyAnchor.id to heavyAnchor, lightBoat.id to lightBoat)
        // Ship at (400, 320) facing 90° (`halfSeg = 36, capR = 10`).
        // At 125°, bow spine point is `(400 + 36*sin(125°), 320 - 36*cos(125°)) = (429.5, 340.6)`.
        // At 175°, bow spine point is `(403.1, 355.9)` (`distance` to `(429.5, 340.6)` is `30.4 > 16.0`, so NO static overlap at 175°!).
        val scene = WaterTestScene.scenario(map, MovementType.WATER, Position(400.0, 320.0)).copy(
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
            units = listOf(
                UnitSpawn("ship", "p1", fastShip.id, Position(400.0, 320.0), 90.0),
                UnitSpawn("buoy", "p2", heavyAnchor.id, Position(429.5, 340.6), 0.0),
                UnitSpawn("boat", "p2", lightBoat.id, Position(403.1, 355.9), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("turn-past", "p1", "ship", Position(400.0, 520.0), ctx.world)))
            val f = ctx.advance(Step(0, 1.0, "sim-tick"))
            assertZeroHardOverlaps(f, defs, map, MovementType.WATER)
            val shipObs = f.units.single { it.unitId == "ship" }
            assertTrue(
                shipObs.heading < 125.0,
                "Capsule turn must stop before intermediate unpushable buoy at ~125° instead of tunneling to 175° (actual=${shipObs.heading})",
            )
        } finally {
            ctx.close()
        }

        // 2. Shore lever escape blocked on open side by an unpushable buoy at `y = 126.2`: must not tunnel into/across buoy!
        val shoreMap = openArenaMap(medium = MovementType.WATER) { _, row -> row in 0..4 }
        val pinnedScene = WaterTestScene.scenario(shoreMap, MovementType.WATER, Position(400.0, 110.02)).copy(
            unitDefinitions = defs,
            units = listOf(
                UnitSpawn("ship", "p1", fastShip.id, Position(400.0, 110.02), 90.0),
                UnitSpawn("buoy", "p1", heavyAnchor.id, Position(400.0, 126.2), 0.0),
            ),
        )
        val pinnedCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(pinnedScene)).context
        try {
            assertIs<ActionResult.Accepted>(pinnedCtx.submit(MoveAction("turn-pinned", "p1", "ship", Position(520.0, 280.0), pinnedCtx.world)))
            for (step in 0L until 15L) {
                val pf = pinnedCtx.advance(Step(step, 1.0, "sim-tick"))
                assertZeroHardOverlaps(pf, defs, shoreMap, MovementType.WATER)
            }
        } finally {
            pinnedCtx.close()
        }
    }

    @Test
    fun amphibious_over_cliff_water_capsule_forbids_lever_slip_on_dry_land_and_enables_lever_escape_on_water() {
        val w = 48
        val h = 36
        val total = w * h
        val wallMask = BooleanArray(total) { (it / w) in 0..4 }
        val startPos = Position(400.0, 110.02)

        // 1. Dry-land OVER_CLIFF_WATER (`waterCells = false`): high ground friction strictly forbids lateral center slip!
        val dryMap = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(w, h, wallMask),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, wallMask),
            waterCellsOverride = BooleanArray(total) { false },
            nativeLiquidCellsOverride = BooleanArray(total) { false },
        )
        val dryAmphib = slenderUnit(
            id = "amphib-dry",
            medium = MovementType.OVER_CLIFF_WATER,
            length = 84.0,
            width = 20.0,
            mass = 40_000.0,
            moveSpeed = 0.0001,
            turnSpeed = 4.0,
        )
        val dryScene = WaterTestScene.scenario(dryMap, MovementType.OVER_CLIFF_WATER, startPos).copy(
            unitDefinitions = mapOf(dryAmphib.id to dryAmphib),
            units = listOf(UnitSpawn("u", "p1", dryAmphib.id, startPos, 90.0)),
        )
        val dryCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(dryScene)).context
        try {
            assertIs<ActionResult.Accepted>(dryCtx.submit(MoveAction("turn-dry", "p1", "u", Position(520.0, 280.0), dryCtx.world)))
            for (s in 0L until 12L) {
                val f = dryCtx.advance(Step(s, 1.0, "sim-tick"))
                assertZeroHardOverlaps(f, dryScene.unitDefinitions, dryMap, MovementType.OVER_CLIFF_WATER)
            }
            val du = dryCtx.observe().units.single()
            assertEquals(startPos.y, du.position.y, 1e-3, "Dry-land OVER_CLIFF_WATER capsule must keep strictly zero lateral center slip")
        } finally {
            dryCtx.close()
        }

        // 2. Liquid-water OVER_CLIFF_WATER (`waterCells = true` outside reef wall): fluid lever escape shifts center away from reef!
        val wetCells = BooleanArray(total) { !wallMask[it] }
        val wetMap = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { if (wallMask[it]) 1 else 2 },
            blocking = BlockingGrid(w, h, BooleanArray(total) { true }),
            waterBlockingOverride = BlockingGrid(w, h, wallMask),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, wallMask),
            waterCellsOverride = wetCells,
            nativeLiquidCellsOverride = wetCells,
        )
        val wetAmphib = slenderUnit(
            id = "amphib-wet",
            medium = MovementType.OVER_CLIFF_WATER,
            length = 84.0,
            width = 20.0,
            mass = 40_000.0,
            moveSpeed = 1.0,
            turnSpeed = 3.5,
        )
        val wetScene = WaterTestScene.scenario(wetMap, MovementType.OVER_CLIFF_WATER, startPos).copy(
            unitDefinitions = mapOf(wetAmphib.id to wetAmphib),
            units = listOf(UnitSpawn("u", "p1", wetAmphib.id, startPos, 90.0)),
        )
        val wetCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(wetScene)).context
        try {
            assertIs<ActionResult.Accepted>(wetCtx.submit(MoveAction("turn-wet", "p1", "u", Position(520.0, 280.0), wetCtx.world)))
            var maxEarlyY = startPos.y
            for (s in 0L until 12L) {
                val f = wetCtx.advance(Step(s, 1.0, "sim-tick"))
                assertZeroHardOverlaps(f, wetScene.unitDefinitions, wetMap, MovementType.OVER_CLIFF_WATER)
                val u = f.units.single()
                if (u.position.y > maxEarlyY) maxEarlyY = u.position.y
            }
            assertTrue(maxEarlyY > startPos.y + 0.25, "Water-borne OVER_CLIFF_WATER capsule must lever-shift center away from reef (maxEarlyY=$maxEarlyY)")
            var arrived = false
            for (s in 12L until 900L) {
                val f = wetCtx.advance(Step(s, 1.0, "sim-tick"))
                assertZeroHardOverlaps(f, wetScene.unitDefinitions, wetMap, MovementType.OVER_CLIFF_WATER)
                if (Event("movement-arrived", "u") in f.events) { arrived = true; break }
            }
            assertTrue(arrived, "Water-borne OVER_CLIFF_WATER capsule must escape reef and arrive cleanly")
        } finally {
            wetCtx.close()
        }

        // 3. Dynamic shoreline crossing (`cols 0..19` dry land -> `cols 20..47` water): `overLiquid` refreshes live!
        val halfWaterCells = BooleanArray(total) { idx -> !wallMask[idx] && (idx % w) >= 20 }
        val shoreCrossMap = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { if (halfWaterCells[it]) 2 else 1 },
            blocking = BlockingGrid(w, h, BooleanArray(total) { wallMask[it] || halfWaterCells[it] }),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(total) { !halfWaterCells[it] }),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, wallMask),
            waterCellsOverride = halfWaterCells,
            nativeLiquidCellsOverride = halfWaterCells,
        )
        val crossScene = WaterTestScene.scenario(shoreCrossMap, MovementType.OVER_CLIFF_WATER, Position(300.0, 110.05)).copy(
            unitDefinitions = mapOf(wetAmphib.id to wetAmphib),
            units = listOf(UnitSpawn("u", "p1", wetAmphib.id, Position(300.0, 110.05), 90.0)),
        )
        val crossCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(crossScene)).context
        try {
            // Slide straight East along the wall from dry land (x=300, col 15) into water (x=460, col 23), then lever-turn away!
            assertIs<ActionResult.Accepted>(crossCtx.submit(MoveAction("enter-water", "p1", "u", Position(460.0, 110.05), crossCtx.world)))
            for (s in 0L until 420L) {
                val f = crossCtx.advance(Step(s, 1.0, "sim-tick"))
                assertZeroHardOverlaps(f, crossScene.unitDefinitions, shoreCrossMap, MovementType.OVER_CLIFF_WATER)
                if (Event("movement-arrived", "u") in f.events) break
            }
            val atReef = crossCtx.observe().units.single().position
            assertTrue(atReef.x >= 440.0, "OVER_CLIFF_WATER unit must cross from dry land into water (pos=$atReef)")
            assertIs<ActionResult.Accepted>(crossCtx.submit(MoveAction("turn-after-cross", "p1", "u", Position(580.0, 280.0), crossCtx.world)))
            var arrivedAfterCross = false
            for (s in 420L until 1300L) {
                val f = crossCtx.advance(Step(s, 1.0, "sim-tick"))
                assertZeroHardOverlaps(f, crossScene.unitDefinitions, shoreCrossMap, MovementType.OVER_CLIFF_WATER)
                if (Event("movement-arrived", "u") in f.events) { arrivedAfterCross = true; break }
            }
            assertTrue(arrivedAfterCross, "After crossing from dry land into water, OVER_CLIFF_WATER unit must refresh overLiquid=true and complete turn")
        } finally {
            crossCtx.close()
        }
    }
}
