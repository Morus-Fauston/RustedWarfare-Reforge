package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.HullTerrainGrid
import com.rustedwarfare.reforge.core.navigation.UnitContact
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * External behavior contract tests for ENG-P020-002 (SPEC §4.2 / ADR-018):
 * 1. Declarative `canTurnInPlace`, `linearThrottle`, and `reverseSpeedPercentage in (0.0, 1.0]`
 *    across JSON, Hjson, INI, and `phase-seven-sandbox` naval fixtures;
 * 2. Zero angular velocity when stationary (`speed == 0`) for `canTurnInPlace == false` ships and
 *    heavy land vehicles, followed by smooth minimum-turn-radius (`R_min`) moving arcs;
 * 3. Four-stage `linearThrottle`: monotonic linear ramp-up, continuous non-braking cornering across
 *    multi-segment intermediate waypoints, `sqrt(2 * a_dec * s_rem)` predictive braking converging
 *    smoothly to `0.0` at the final destination with zero overshoot, and zero-crossing gear switches;
 * 4. Slow direct reverse (`reverseSpeedPercentage = 0.55`) to rear targets within `<= 3x` hull length
 *    preserving front heading on stop and aligning `idleDirReversing`, while far rear targets turn forward;
 * 5. Bounded local reactive K-Turn (`<= 2` gear reversals) escaping narrow dead-end bays and land canyons
 *    when the forward `R_min` turn arc is blocked, without infinite ping-pong in sealed traps.
 */
class MovingTurnThrottleAndKTurnContractTest {

    @Test
    fun three_formats_and_phase_seven_sandbox_parse_can_turn_in_place_linear_throttle_and_slow_reverse() {
        val structuredFields = """
            "canTurnInPlace": false,
            "linearThrottle": true,
        """.trimIndent()
        for (format in listOf("json", "hjson")) {
            withBattleshipMovementFields(format, structuredFields) { file ->
                val text = Files.readString(file).replace("\"reverseSpeedPercentage\": 1", "\"reverseSpeedPercentage\": 0.55")
                Files.writeString(file, text)
                val def = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("battleship", file)).value
                assertFalse(def.movement.canTurnInPlace)
                assertEquals(true, def.movement.linearThrottle)
                assertTrue(def.movement.effectiveLinearThrottle)
                assertEquals(0.55, def.movement.reverseSpeedPercentage, 1e-9)
            }
        }

        // INI child / standalone INI movement fields
        withBattleshipMovementFields("json", """
            "collisionShape": "capsule",
            "collisionLength": 102,
            "collisionWidth": 20,
        """.trimIndent()) { parent ->
            val parentText = Files.readString(parent).replace("\"core\": {", "\"core\": { \"dont_load\": true,")
            Files.writeString(parent, parentText)
            val iniChild = parent.resolveSibling("heavyShip.ini")
            Files.writeString(
                iniChild,
                """
                [core]
                copyFrom: heavyBattleship.json
                [movement]
                canTurnInPlace: false
                linearThrottle: true
                reverseSpeedPercentage: 0.6
                """.trimIndent(),
            )
            val inherited = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("battleship", iniChild)).value
            assertFalse(inherited.movement.canTurnInPlace)
            assertEquals(true, inherited.movement.linearThrottle)
            assertEquals(0.6, inherited.movement.reverseSpeedPercentage, 1e-9)
        }

        // Verify phase-seven-sandbox naval representatives
        val sandboxDir = sequenceOf(
            Path.of("../../SimulationTest/public/inputs/phase-seven-sandbox/json/package"),
            Path.of("SimulationTest/public/inputs/phase-seven-sandbox/json/package"),
        ).first { Files.isDirectory(it) }
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(sandboxDir)).value
        val heavyBattleship = pack.units.getValue("heavyBattleship")
        assertFalse(heavyBattleship.movement.canTurnInPlace)
        assertTrue(heavyBattleship.movement.effectiveLinearThrottle)
        assertEquals(0.55, heavyBattleship.movement.reverseSpeedPercentage, 1e-9)

        val gunboat = pack.units.getValue("gunboat")
        assertTrue(gunboat.movement.canTurnInPlace, "Small gunboats keep agile in-place turning")
        assertTrue(gunboat.movement.effectiveLinearThrottle, "Naval vessels enable linear throttle")
        assertEquals(0.55, gunboat.movement.reverseSpeedPercentage, 1e-9)
    }

    @Test
    fun can_turn_in_place_false_maintains_zero_angular_velocity_at_zero_speed_and_curves_along_minimum_radius_arc() =
        WaterTestScene.withMap { shore ->
            for (medium in listOf(MovementType.WATER, MovementType.LAND)) {
                val map = uniformMap(shore, 36, 36, liquid = medium == MovementType.WATER)
                val unitDef = slenderCarrierDef("carrier-${medium.name.lowercase()}", medium, canTurnInPlace = false, reverse = 0.55)
                val start = Position(240.0, 360.0)
                val sideTarget = Position(480.0, 360.0) // 90 deg starboard from initial heading 0.0
                val base = WaterTestScene.scenario(map, medium, start)
                val scenario = base.copy(
                    unitDefinitions = mapOf(unitDef.id to unitDef),
                    units = listOf(UnitSpawn("u1", "p1", unitDef.id, start, heading = 0.0)),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("arc-east", "p1", "u1", sideTarget, ctx.world)))
                    // Step 0 starts from rest (speedBefore == 0.0): heading MUST remain strictly 0.0 (zero gyro spin!)
                    val step0 = ctx.advance(Step(0L, 1.0, "sim-tick")).units.single()
                    assertEquals(0.0, step0.heading, 1e-12, "$medium unit must not spin in place while starting from speed 0")
                    assertTrue(step0.speed > 0.0, "$medium unit must ramp forward throttle smoothly on step 0")
                    assertTrue(step0.position.y < start.y, "$medium unit must advance along bow heading 0 on step 0")

                    var prevPos = step0.position
                    var prevHeading = step0.heading
                    val rMin = unitDef.movement.moveSpeed / Math.toRadians(unitDef.movement.maxTurnSpeed)
                    var minObservedRadius = Double.POSITIVE_INFINITY
                    var arrived = false
                    for (tick in 1L..700L) {
                        val obs = ctx.advance(Step(tick, 1.0, "sim-tick"))
                        val u = obs.units.single()
                        val ds = hypot(u.position.x - prevPos.x, u.position.y - prevPos.y)
                        val dThetaRad = Math.toRadians(abs(ScreenPlane.difference(u.heading, prevHeading)))
                        if (ds <= 1e-9) {
                            assertEquals(0.0, dThetaRad, 1e-9, "$medium unit must never rotate on a zero-displacement step")
                        } else if (dThetaRad > 1e-4) {
                            minObservedRadius = minOf(minObservedRadius, ds / dThetaRad)
                        }
                        prevPos = u.position
                        prevHeading = u.heading
                        if (Event("movement-arrived", "u1") in obs.events) {
                            arrived = true
                            break
                        }
                    }
                    assertTrue(arrived, "$medium non-in-place unit must complete moving-arc turn to side target")
                    assertTrue(
                        minObservedRadius >= rMin * 0.92,
                        "$medium turning arc radius ($minObservedRadius) must respect R_min ($rMin)",
                    )
                    val end = ctx.observe().units.single()
                    assertEquals(0.0, end.speed, 1e-9)
                    assertTrue(hypot(end.position.x - sideTarget.x, end.position.y - sideTarget.y) <= 3.0)
                } finally {
                    ctx.close()
                }
            }
        }

    @Test
    fun linear_throttle_ramps_monotonically_cruises_across_intermediate_waypoints_and_brakes_without_overshoot() =
        WaterTestScene.withMap { shore ->
            // L-shaped channel around a central peninsula forcing an intermediate waypoint
            val water = shore.groundGids[shore.widthTiles - 1]
            val land = shore.groundGids.first()
            val w = 36
            val h = 28
            val gids = IntArray(w * h) { idx ->
                val c = idx % w
                val r = idx / w
                val blockedPeninsula = c in 14..35 && r in 12..27
                if (blockedPeninsula) land else water
            }
            val map = MapDefinition(w, h, 20, 20, shore.tileSets, gids, BlockingGrid(w, h, BooleanArray(w * h)))
            val shipDef = slenderCarrierDef("cruiser", MovementType.WATER, canTurnInPlace = false, reverse = 0.55)
            val start = Position(140.0, 440.0)
            val target = Position(580.0, 120.0)
            val base = WaterTestScene.scenario(map, MovementType.WATER, start)
            val scenario = base.copy(
                unitDefinitions = mapOf(shipDef.id to shipDef),
                units = listOf(UnitSpawn("c1", "p1", shipDef.id, start, heading = 0.0)),
            )
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
            try {
                assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("l-bend", "p1", "c1", target, ctx.world)))
                val speeds = mutableListOf<Double>()
                val distsToGoal = mutableListOf<Double>()
                var waypointCountAtStart = 0
                var minMidBendSpeed = Double.POSITIVE_INFINITY
                var arrivedStep = -1L

                for (tick in 0L..1200L) {
                    val obs = ctx.advance(Step(tick, 1.0, "sim-tick"))
                    val u = obs.units.single()
                    if (tick == 0L) {
                        waypointCountAtStart = u.pathPoints.size
                        assertTrue(waypointCountAtStart >= 2, "Peninsula detour must produce multi-segment route: ${u.pathPoints}")
                    }
                    speeds += u.speed
                    val dist = hypot(u.position.x - target.x, u.position.y - target.y)
                    distsToGoal += dist
                    if (u.pathPoints.size >= 2 && tick > 25L) {
                        minMidBendSpeed = minOf(minMidBendSpeed, u.speed)
                    }
                    if (Event("movement-arrived", "c1") in obs.events) {
                        arrivedStep = tick
                        break
                    }
                }
                assertTrue(arrivedStep > 0L, "Cruiser must reach final target around peninsula")

                // 1. Stage 1: Monotonic linear ramp-up over initial acceleration ticks
                for (i in 1..15) {
                    assertTrue(speeds[i] > speeds[i - 1], "Ramp-up speed must increase monotonically at tick $i: $speeds")
                }

                // 2. Stage 2: Intermediate bend never drops to 0.0 stop
                assertTrue(
                    minMidBendSpeed >= shipDef.movement.moveSpeed * 0.35,
                    "Multi-segment intermediate bend must keep smooth non-zero throttle (minMidBendSpeed=$minMidBendSpeed)",
                )

                // 3. Stage 3: Final braking approach decays monotonically along sqrt(2 * a_dec * s_rem) to 0 without overshoot
                val decelRate = shipDef.movement.moveDecelerationSpeed * shipDef.movement.moveSpeed
                val tailStart = (speeds.size - 18).coerceAtLeast(20)
                for (i in tailStart until speeds.lastIndex) {
                    assertTrue(
                        speeds[i] <= speeds[i - 1] + 1e-9,
                        "Braking tail must decay monotonically without rebound at index $i: ${speeds.subList(tailStart, speeds.size)}",
                    )
                    assertTrue(
                        distsToGoal[i] <= distsToGoal[i - 1] + 1e-9,
                        "Distance to final target must converge without overshoot oscillation at index $i",
                    )
                    val envelope = sqrt(2.0 * decelRate * distsToGoal[i - 1]) + decelRate
                    assertTrue(
                        speeds[i] <= envelope + 1e-6,
                        "Speed ${speeds[i]} must obey sqrt(2 * a_dec * s_rem) envelope ($envelope)",
                    )
                }
                assertEquals(0.0, speeds.last(), 1e-9, "Speed must converge cleanly to 0 on arrival")
                assertTrue(
                    speeds[speeds.lastIndex - 1] <= decelRate * 2.2,
                    "Pre-arrival tick speed (${speeds[speeds.lastIndex - 1]}) must be near zero (no full-speed air-wall stop)",
                )
                assertTrue(distsToGoal.last() <= 2.0, "Final docked position must sit within tight berth tolerance (${distsToGoal.last()})")

                // 4. Stage 4: Gear-switch zero-crossing when reversing immediately from forward cruise
                val gearStart = Position(140.0, 360.0)
                val gearScenario = scenario.copy(
                    units = listOf(UnitSpawn("c1", "p1", shipDef.id, gearStart, heading = 0.0)),
                )
                val ctxGear = assertIs<InitResult.Accepted>(SimulationContext.initialize(gearScenario)).context
                try {
                    assertIs<ActionResult.Accepted>(ctxGear.submit(MoveAction("fwd", "p1", "c1", Position(140.0, 140.0), ctxGear.world)))
                    repeat(25) { ctxGear.advance(Step(it.toLong(), 1.0, "sim-tick")) }
                    val cruising = ctxGear.observe().units.single()
                    assertTrue(cruising.speed > 0.5)
                    val rearPoint = Position(cruising.position.x, cruising.position.y + 100.0) // ~452, stern 494 <= 560 map height
                    assertIs<ActionResult.Accepted>(ctxGear.submit(MoveAction("rev", "p1", "c1", rearPoint, ctxGear.world)))
                    var sawZeroCrossing = false
                    var prevSpd = cruising.speed
                    for (t in 25L..75L) {
                        val u = ctxGear.advance(Step(t, 1.0, "sim-tick")).units.single()
                        if (prevSpd > 0.0 && u.speed <= 0.0) {
                            assertEquals(0.0, u.speed, 1e-9, "Forward-to-reverse switch must cross cleanly through 0.0")
                            sawZeroCrossing = true
                        }
                        prevSpd = u.speed
                    }
                    assertTrue(sawZeroCrossing, "Gear switch must decelerate through 0 before reversing")
                    assertTrue(prevSpd < -0.1, "Unit must accelerate into reverse after crossing 0")
                } finally {
                    ctxGear.close()
                }
            } finally {
                ctx.close()
            }
        }

    @Test
    fun slow_reverse_percentage_backs_into_near_rear_target_preserving_front_heading_and_reverse_turret_idle() =
        WaterTestScene.withMap { shore ->
            for (medium in listOf(MovementType.WATER, MovementType.LAND)) {
                val map = uniformMap(shore, 40, 30, liquid = medium == MovementType.WATER)
                val def = slenderCarrierDef(
                    id = "reverser-${medium.name.lowercase()}",
                    type = medium,
                    canTurnInPlace = false,
                    reverse = 0.55,
                    withReverseTurret = true,
                )
                val hullLen = 84.0 // 2x hull length = 168px (<= 3x = 252px)
                val start = Position(400.0, 300.0)
                val nearRearTarget = Position(400.0 - 2.0 * hullLen, 300.0) // Directly behind initial heading 90.0
                val base = WaterTestScene.scenario(map, medium, start)
                val scenario = base.copy(
                    unitDefinitions = mapOf(def.id to def),
                    units = listOf(UnitSpawn("r1", "p1", def.id, start, heading = 90.0)),
                    combatContract = CombatContract(42, 0, mapOf("r1" to 1L), 2L),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("back-2x", "p1", "r1", nearRearTarget, ctx.world)))
                    var minSpeed = 0.0
                    var maxSpeed = 0.0
                    var sawReverseTurretAim = false
                    var arrived = false
                    for (tick in 0L..600L) {
                        val obs = ctx.advance(Step(tick, 1.0, "sim-tick"))
                        val u = obs.units.single()
                        minSpeed = minOf(minSpeed, u.speed)
                        maxSpeed = maxOf(maxSpeed, u.speed)
                        val wTurret = ctx.observe().combat?.weapons?.firstOrNull()?.turretHeading ?: u.turretHeading
                        if (abs(ScreenPlane.difference(wTurret, 270.0)) < 15.0) {
                            sawReverseTurretAim = true
                        }
                        if (Event("movement-arrived", "r1") in obs.events) {
                            arrived = true
                            break
                        }
                    }
                    assertTrue(arrived, "$medium unit must finish backing into 2x-hull-length rear target")
                    assertEquals(0.0, maxSpeed, 1e-9, "$medium unit must back directly without surging forward")
                    val maxAllowedRev = def.movement.moveSpeed * 0.55
                    assertTrue(
                        minSpeed < -maxAllowedRev * 0.85 && abs(minSpeed) <= maxAllowedRev + 1e-9,
                        "$medium reverse peak ($minSpeed) must honor reverseSpeedPercentage=0.55 (-$maxAllowedRev)",
                    )
                    assertTrue(sawReverseTurretAim, "$medium turret must align toward idleDirReversing while backing")
                    val finalUnit = ctx.observe().units.single()
                    assertEquals(90.0, finalUnit.heading, 2.0, "$medium unit must preserve original front heading (90°) after stopping")
                    assertTrue(hypot(finalUnit.position.x - nearRearTarget.x, finalUnit.position.y - nearRearTarget.y) <= 2.5)
                } finally {
                    ctx.close()
                }

                // Far rear target (> 3x hull length = 340px) uses forward arc turn instead of backing all the way
                val farRearTarget = Position(400.0 - 340.0, 300.0)
                val ctxFar = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
                try {
                    assertIs<ActionResult.Accepted>(ctxFar.submit(MoveAction("far-rear", "p1", "r1", farRearTarget, ctxFar.world)))
                    var peakForward = 0.0
                    for (tick in 0L..700L) {
                        val obs = ctxFar.advance(Step(tick, 1.0, "sim-tick"))
                        val u = obs.units.single()
                        peakForward = maxOf(peakForward, u.speed)
                        if (Event("movement-arrived", "r1") in obs.events) break
                    }
                    assertTrue(peakForward > def.movement.moveSpeed * 0.8, "$medium far rear move must turn around and cruise forward")
                    val endFar = ctxFar.observe().units.single()
                    assertTrue(abs(ScreenPlane.difference(endFar.heading, 270.0)) < 25.0, "$medium far move must face destination")
                } finally {
                    ctxFar.close()
                }
            }
        }

    @Test
    fun narrow_dead_end_bay_and_canyon_trigger_bounded_reactive_k_turn_to_escape_and_never_ping_pong_forever() =
        WaterTestScene.withMap { shore ->
            for (medium in listOf(MovementType.WATER, MovementType.LAND)) {
                val passableGid = if (medium == MovementType.WATER) shore.groundGids[shore.widthTiles - 1] else shore.groundGids.first()
                val blockedGid = if (medium == MovementType.WATER) shore.groundGids.first() else shore.groundGids[shore.widthTiles - 1]
                // Dead-end bay/canyon:
                // West open basin cols 1..14, rows 2..22;
                // Narrow east dead-end pocket cols 15..25, rows 9..14 (6 tiles = 120px wide > 84px hull length,
                // but much narrower than 2 * R_min = 2 * (0.8 / rad(0.55)) ~= 166px, with bow pinned near east wall x=520!)
                val w = 28
                val h = 25
                val gids = IntArray(w * h) { idx ->
                    val c = idx % w
                    val r = idx / w
                    val open = (c in 1..14 && r in 2..22) || (c in 15..25 && r in 9..14)
                    if (open) passableGid else blockedGid
                }
                val landBlocked = BooleanArray(w * h) { idx -> medium == MovementType.LAND && gids[idx] == blockedGid }
                val map = MapDefinition(w, h, 20, 20, shore.tileSets, gids, BlockingGrid(w, h, landBlocked))
                val grid = HullTerrainGrid.authoritative(map, medium)
                val carrier = slenderCarrierDef(
                    id = "kturn-${medium.name.lowercase()}",
                    type = medium,
                    canTurnInPlace = false,
                    reverse = 0.55,
                    maxTurnSpeed = 0.80,
                )
                // Bow at 468 + 42 = 510 (10px from east dead-end wall x=520), facing East (90°), near north bank y=205
                val start = Position(468.0, 206.0)
                val exitTarget = Position(140.0, 240.0)
                val base = WaterTestScene.scenario(map, medium, start)
                val scenario = base.copy(
                    unitDefinitions = mapOf(carrier.id to carrier),
                    units = listOf(UnitSpawn("k1", "p1", carrier.id, start, heading = 90.0)),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("escape-bay", "p1", "k1", exitTarget, ctx.world)))
                    var sawReversePhase = false
                    var sawForwardExitAfterReverse = false
                    var gearTransitionsToReverse = 0
                    var wasNegative = false
                    var arrived = false

                    for (tick in 0L..1400L) {
                        val obs = ctx.advance(Step(tick, 1.0, "sim-tick"))
                        val u = obs.units.single()
                        assertTrue(
                            UnitContact.poseFits(carrier.movementCollision, u.position, u.heading, grid),
                            "$medium hull violated bank clearance during K-Turn at tick $tick: ${u.position} / ${u.heading}",
                        )
                        val isNeg = u.speed < -1e-4
                        if (isNeg && !wasNegative) {
                            gearTransitionsToReverse++
                            sawReversePhase = true
                        }
                        if (sawReversePhase && u.speed > 0.35 && u.position.x < 340.0) {
                            sawForwardExitAfterReverse = true
                        }
                        wasNegative = isNeg
                        if (Event("movement-arrived", "k1") in obs.events) {
                            arrived = true
                            break
                        }
                    }
                    assertTrue(sawReversePhase, "$medium pinned bow must trigger reactive short-reverse K-Turn")
                    assertTrue(
                        gearTransitionsToReverse in 1..2,
                        "$medium K-Turn must use bounded 1..2 gear reversals (got $gearTransitionsToReverse)",
                    )
                    assertTrue(
                        sawForwardExitAfterReverse,
                        "$medium unit must shift back into forward gear to sail out of strait: final=${ctx.observe().units.single()}, rev=$gearTransitionsToReverse, arrived=$arrived",
                    )
                    assertTrue(arrived, "$medium unit must arrive at external strait target after K-Turn escape")
                } finally {
                    ctx.close()
                }

                // Sealed tight box trap guard: ensure gear reversals never exceed 2 (zero infinite forward/reverse ping-pong)
                val trapGids = IntArray(w * h) { idx ->
                    val c = idx % w
                    val r = idx / w
                    val open = (c in 12..18 && r in 10..12) || (c in 2..6 && r in 2..6)
                    if (open) passableGid else blockedGid
                }
                val trapMap = MapDefinition(w, h, 20, 20, shore.tileSets, trapGids, BlockingGrid(w, h, BooleanArray(w * h)))
                val blockerDef = UnitDefinition(
                    id = "wall-unit",
                    className = carrier.className,
                    radius = 18.0,
                    displayRadius = 18.0,
                    totalFrames = 1,
                    imagePath = carrier.imagePath,
                    imageScale = 1.0,
                    movement = carrier.movement.copy(moveSpeed = 0.0, canTurnInPlace = true, linearThrottle = false),
                    retainedUnconsumed = emptySet(),
                    movementCollision = MovementCollisionShape.Capsule(56.0, 24.0),
                    mass = 900_000.0,
                )
                val trapScenario = base.copy(
                    map = trapMap,
                    unitDefinitions = mapOf(carrier.id to carrier, blockerDef.id to blockerDef),
                    units = listOf(
                        UnitSpawn("k1", "p1", carrier.id, Position(310.0, 230.0), heading = 90.0),
                        UnitSpawn("b1", "p2", blockerDef.id, Position(255.0, 230.0), heading = 0.0),
                    ),
                )
                val ctxTrap = assertIs<InitResult.Accepted>(SimulationContext.initialize(trapScenario)).context
                try {
                    val trapWorld = WaterTestScene.scenario(
                        uniformMap(shore, w, h, liquid = medium == MovementType.WATER), medium, Position(310.0, 230.0),
                    )
                    // Use open map blocked on 3 sides by terrain + rear sealed by heavy unit so Move starts and hits local trap
                    val pocketGids = IntArray(w * h) { idx ->
                        val c = idx % w
                        val r = idx / w
                        val open = (c in 2..18 && r in 10..12)
                        if (open) passableGid else blockedGid
                    }
                    val pocketBlocked = BooleanArray(w * h) { idx -> medium == MovementType.LAND && pocketGids[idx] == blockedGid }
                    val pocketMap = MapDefinition(w, h, 20, 20, shore.tileSets, pocketGids, BlockingGrid(w, h, pocketBlocked))
                    val pocketScene = trapWorld.copy(
                        map = pocketMap,
                        unitDefinitions = mapOf(carrier.id to carrier, blockerDef.id to blockerDef),
                        units = listOf(
                            UnitSpawn("k1", "p1", carrier.id, Position(312.0, 230.0), heading = 90.0),
                            UnitSpawn("b1", "p2", blockerDef.id, Position(220.0, 230.0), heading = 0.0),
                        ),
                    )
                    val ctxPocket = assertIs<InitResult.Accepted>(SimulationContext.initialize(pocketScene)).context
                    try {
                        assertIs<ActionResult.Accepted>(ctxPocket.submit(MoveAction("blocked-out", "p1", "k1", Position(80.0, 230.0), ctxPocket.world)))
                        var trapReversals = 0
                        var prevNeg = false
                        for (tick in 0L..900L) {
                            val u = ctxPocket.advance(Step(tick, 1.0, "sim-tick")).units.first { it.unitId == "k1" }
                            val neg = u.speed < -1e-4
                            if (neg && !prevNeg) trapReversals++
                            prevNeg = neg
                        }
                        assertTrue(trapReversals <= 2, "$medium sealed pocket must cap reactive reversals at <= 2 (got $trapReversals)")
                    } finally {
                        ctxPocket.close()
                    }
                } finally {
                    ctxTrap.close()
                }
            }
        }

    @Test
    fun long_braking_envelope_obstructed_rear_detour_long_sealed_pocket_and_pinned_turret_rmin_guards() =
        WaterTestScene.withMap { shore ->
            val water = shore.groundGids[shore.widthTiles - 1]
            val land = shore.groundGids.first()

            // 1. Long braking distance (d_brake = 1.6^2 / (2 * 0.015 * 1.6) = 53.33px > 30px) across a short final segment
            val bendW = 42
            val bendH = 26
            val bendGids = IntArray(bendW * bendH) { idx ->
                val c = idx % bendW
                val r = idx / bendW
                if (c in 16..41 && r in 9..25) land else water
            }
            val bendMap = MapDefinition(bendW, bendH, 20, 20, shore.tileSets, bendGids, BlockingGrid(bendW, bendH, BooleanArray(bendW * bendH)))
            val fastCruiser = slenderCarrierDef(
                id = "fast-cruiser",
                type = MovementType.WATER,
                canTurnInPlace = false,
                reverse = 0.55,
                maxTurnSpeed = 1.6,
                moveSpeed = 1.6,
                moveAccelerationSpeed = 0.04,
                moveDecelerationSpeed = 0.015,
            )
            // Target sits past the peninsula with enough straight run after R_min=57.3px turn to isolate d_brake=53.3px (> 30px)
            val fastStart = Position(180.0, 440.0)
            val fastTarget = Position(540.0, 120.0)
            val ctxFast = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(
                    WaterTestScene.scenario(bendMap, MovementType.WATER, fastStart).copy(
                        unitDefinitions = mapOf(fastCruiser.id to fastCruiser),
                        units = listOf(UnitSpawn("fc1", "p1", fastCruiser.id, fastStart, heading = 0.0)),
                    ),
                ),
            ).context
            try {
                assertIs<ActionResult.Accepted>(ctxFast.submit(MoveAction("long-brake", "p1", "fc1", fastTarget, ctxFast.world)))
                var minDistSeen = Double.POSITIVE_INFINITY
                var maxOvershootRebound = 0.0
                var sawBrakingOutside35px = false
                var arrivedFast = false
                for (tick in 0L..900L) {
                    val obs = ctxFast.advance(Step(tick, 1.0, "sim-tick"))
                    val u = obs.units.single()
                    val dist = hypot(u.position.x - fastTarget.x, u.position.y - fastTarget.y)
                    if (dist in 35.0..50.0 && u.speed < fastCruiser.movement.moveSpeed * 0.96) {
                        sawBrakingOutside35px = true
                    }
                    if (dist < minDistSeen) {
                        minDistSeen = dist
                    } else if (minDistSeen < 12.0) {
                        maxOvershootRebound = maxOf(maxOvershootRebound, dist - minDistSeen)
                    }
                    if (Event("movement-arrived", "fc1") in obs.events) {
                        arrivedFast = true
                        break
                    }
                }
                assertTrue(arrivedFast, "High-speed low-deceleration vessel (d_brake=53.3px) must arrive cleanly")
                assertTrue(sawBrakingOutside35px, "Braking envelope must engage beyond legacy 30px gate when d_brake=53.3px")
                assertEquals(0.0, maxOvershootRebound, 0.25, "High-speed vessel must not overshoot final destination and rebound")
            } finally {
                ctxFast.close()
            }

            // 2. Obstructed near-rear target (reef 36px behind stern, goal 150px behind): must detour forward without ping-pong
            val reefW = 34
            val reefH = 26
            val reefGids = IntArray(reefW * reefH) { idx ->
                val c = idx % reefW
                val r = idx / reefW
                val reef = c in 15..16 && r in 11..13
                if (reef) land else water
            }
            val reefMap = MapDefinition(reefW, reefH, 20, 20, shore.tileSets, reefGids, BlockingGrid(reefW, reefH, BooleanArray(reefW * reefH)))
            val revShip = slenderCarrierDef("reef-reverser", MovementType.WATER, canTurnInPlace = false, reverse = 0.55)
            val reefStart = Position(400.0, 250.0) // facing East (90°); stern at x=358, reef at x=300..340 (18..58px behind stern!)
            val behindReefTarget = Position(232.0, 250.0) // 168px = 2x hull length behind, blocked by reef!
            val ctxReef = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(
                    WaterTestScene.scenario(reefMap, MovementType.WATER, reefStart).copy(
                        unitDefinitions = mapOf(revShip.id to revShip),
                        units = listOf(UnitSpawn("rr1", "p1", revShip.id, reefStart, heading = 90.0)),
                    ),
                ),
            ).context
            try {
                assertIs<ActionResult.Accepted>(ctxReef.submit(MoveAction("behind-reef", "p1", "rr1", behindReefTarget, ctxReef.world)))
                var revEntries = 0
                var prevNeg = false
                var arrivedReef = false
                for (tick in 0L..900L) {
                    val obs = ctxReef.advance(Step(tick, 1.0, "sim-tick"))
                    val u = obs.units.single()
                    val neg = u.speed < -1e-4
                    if (neg && !prevNeg) revEntries++
                    prevNeg = neg
                    if (Event("movement-arrived", "rr1") in obs.events) {
                        arrivedReef = true
                        break
                    }
                }
                assertTrue(arrivedReef, "Ship must take forward detour around rear reef to reach near-rear target")
                assertEquals(0, revEntries, "Obstructed rear corridor must not enter forward/reverse ping-pong against reef")
            } finally {
                ctxReef.close()
            }

            // 3. Long (>= 3.0x hull length = 280px) sealed narrow cul-de-sac: backing 2.2x hull length must NOT reset K-Turn cap
            val culW = 30
            val culH = 20
            val culBlocked = BooleanArray(culW * culH)
            val culGids = IntArray(culW * culH) { idx ->
                val c = idx % culW
                val r = idx / culW
                val open = c in 2..26 && r in 8..10
                culBlocked[idx] = !open
                if (open) land else water
            }
            val culMap = MapDefinition(culW, culH, 20, 20, shore.tileSets, culGids, BlockingGrid(culW, culH, culBlocked))
            val landCarrier = slenderCarrierDef("land-rig", MovementType.LAND, canTurnInPlace = false, reverse = 0.55, maxTurnSpeed = 0.55, withReverseTurret = true)
            val wallUnit = UnitDefinition(
                id = "heavy-plug",
                className = landCarrier.className,
                radius = 18.0,
                displayRadius = 18.0,
                totalFrames = 1,
                imagePath = landCarrier.imagePath,
                imageScale = 1.0,
                movement = landCarrier.movement.copy(moveSpeed = 0.0, canTurnInPlace = true, linearThrottle = false),
                retainedUnconsumed = emptySet(),
                movementCollision = MovementCollisionShape.Capsule(58.0, 28.0),
                mass = 950_000.0,
            )
            val ctxLongCul = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(
                    WaterTestScene.scenario(uniformMap(shore, culW, culH, liquid = false), MovementType.LAND, Position(480.0, 190.0)).copy(
                        map = culMap,
                        unitDefinitions = mapOf(landCarrier.id to landCarrier, wallUnit.id to wallUnit),
                        units = listOf(
                            // 260px (~3.1x hull length) pocket between x=220 plug and x=540 east wall!
                            UnitSpawn("rig", "p1", landCarrier.id, Position(488.0, 190.0), heading = 90.0),
                            UnitSpawn("plug", "p2", wallUnit.id, Position(200.0, 190.0), heading = 0.0),
                        ),
                        combatContract = CombatContract(99, 0, mapOf("rig" to 1L, "plug" to 2L), 3L),
                    ),
                ),
            ).context
            try {
                assertIs<ActionResult.Accepted>(ctxLongCul.submit(MoveAction("long-trap", "p1", "rig", Position(70.0, 190.0), ctxLongCul.world)))
                var culReversals = 0
                var prevNeg = false
                for (tick in 0L..1100L) {
                    val u = ctxLongCul.advance(Step(tick, 1.0, "sim-tick")).units.first { it.unitId == "rig" }
                    val neg = u.speed < -1e-4
                    if (neg && !prevNeg) culReversals++
                    prevNeg = neg
                }
                assertTrue(culReversals <= 2, "3.1x-hull-length sealed narrow canyon must cap K-Turn reversals at <= 2 (got $culReversals)")
            } finally {
                ctxLongCul.close()
            }

            // 4. Pinned LAND rotateWithBody rig (bow wedged, no reverse) + high-speed deceleration/gear-switch R_min lower bound
            val noRevLandRig = slenderCarrierDef(
                id = "land-rig-norev",
                type = MovementType.LAND,
                canTurnInPlace = false,
                reverse = 0.0,
                maxTurnSpeed = 1.2,
                withReverseTurret = true,
                moveSpeed = 1.2,
            )
            val openLand = uniformMap(shore, 32, 32, liquid = false)
            val wallBlocked = BooleanArray(32 * 32)
            val wallLandGids = IntArray(32 * 32) { idx ->
                val c = idx % 32
                val r = idx / 32
                // Open land except an L-corner cliff at x >= 400 (c >= 20) so forward path to (385, 480) is reachable
                // for A*, while starting bow at (354, 300) facing East (90°) wedges into x=400 cliff before it can turn South!
                val open = c in 2..19 && r in 3..28
                wallBlocked[idx] = !open
                if (open) land else water
            }
            val wallLandMap = MapDefinition(32, 32, 20, 20, shore.tileSets, wallLandGids, BlockingGrid(32, 32, wallBlocked))
            val pinnedPos = Position(354.0, 300.0)
            val ctxPinned = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(
                    WaterTestScene.scenario(wallLandMap, MovementType.LAND, pinnedPos).copy(
                        unitDefinitions = mapOf(noRevLandRig.id to noRevLandRig),
                        units = listOf(UnitSpawn("pinned", "p1", noRevLandRig.id, pinnedPos, heading = 90.0)),
                        combatContract = CombatContract(77, 0, mapOf("pinned" to 1L), 2L),
                    ),
                ),
            ).context
            try {
                assertIs<ActionResult.Accepted>(ctxPinned.submit(MoveAction("turn-at-wall", "p1", "pinned", Position(360.0, 480.0), ctxPinned.world)))
                var pinnedHeadingAfterTouch: Double? = null
                for (tick in 0L..120L) {
                    ctxPinned.advance(Step(tick, 1.0, "sim-tick"))
                    val u = ctxPinned.observe().units.single()
                    val turret = u.turretHeading
                    if (u.speed == 0.0 && tick > 15L) {
                        if (pinnedHeadingAfterTouch == null) pinnedHeadingAfterTouch = u.heading
                        assertEquals(pinnedHeadingAfterTouch, u.heading, 1e-7, "Pinned LAND rig must not spin in place on binary-search residual")
                        assertEquals(u.heading, turret, 1e-6, "Pinned LAND rotateWithBody turret must stay 100% locked to chassis with zero drift")
                    }
                }
                assertNotNull(pinnedHeadingAfterTouch, "LAND rig must come to a stop against cliff")
            } finally {
                ctxPinned.close()
            }

            // High-speed cruising rig abruptly ordered to near-rear side point (deceleration + gear-switch while turning):
            // verify EVERY moving step obeys ds / dTheta_rad >= R_min!
            val switchRig = slenderCarrierDef("switch-rig", MovementType.LAND, canTurnInPlace = false, reverse = 0.6, maxTurnSpeed = 1.2)
            val rMinStrict = switchRig.movement.moveSpeed / Math.toRadians(switchRig.movement.maxTurnSpeed)
            val ctxRmin = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(
                    WaterTestScene.scenario(openLand, MovementType.LAND, Position(320.0, 420.0)).copy(
                        unitDefinitions = mapOf(switchRig.id to switchRig),
                        units = listOf(UnitSpawn("sr", "p1", switchRig.id, Position(320.0, 420.0), heading = 0.0)),
                    ),
                ),
            ).context
            try {
                assertIs<ActionResult.Accepted>(ctxRmin.submit(MoveAction("sprint", "p1", "sr", Position(320.0, 120.0), ctxRmin.world)))
                repeat(35) { ctxRmin.advance(Step(it.toLong(), 1.0, "sim-tick")) }
                val mid = ctxRmin.observe().units.single()
                var prevP = mid.position
                var prevH = mid.heading
                // Order an oblique rear target (within 2x hull length at 140° behind) while moving fast forward!
                assertIs<ActionResult.Accepted>(
                    ctxRmin.submit(MoveAction("oblique-rear", "p1", "sr", Position(mid.position.x + 85.0, mid.position.y + 110.0), ctxRmin.world)),
                )
                for (tick in 35L..260L) {
                    val u = ctxRmin.advance(Step(tick, 1.0, "sim-tick")).units.single()
                    val ds = hypot(u.position.x - prevP.x, u.position.y - prevP.y)
                    val dThetaRad = Math.toRadians(abs(ScreenPlane.difference(u.heading, prevH)))
                    if (ds <= 1e-6) {
                        assertEquals(0.0, dThetaRad, 1e-8, "Zero/residual displacement tick $tick must have zero heading change")
                    } else if (dThetaRad > 1e-7) {
                        assertTrue(
                            ds / dThetaRad >= rMinStrict * 0.999,
                            "Tick $tick instantaneous turn radius ${ds / dThetaRad} violated R_min=$rMinStrict (ds=$ds, dThetaRad=$dThetaRad)",
                        )
                    }
                    prevP = u.position
                    prevH = u.heading
                }
            } finally {
                ctxRmin.close()
            }
        }

    private fun uniformMap(shore: MapDefinition, w: Int, h: Int, liquid: Boolean): MapDefinition {
        val gid = if (liquid) shore.groundGids[shore.widthTiles - 1] else shore.groundGids.first()
        return MapDefinition(w, h, 20, 20, shore.tileSets, IntArray(w * h) { gid }, BlockingGrid(w, h, BooleanArray(w * h)))
    }

    private fun slenderCarrierDef(
        id: String,
        type: MovementType,
        canTurnInPlace: Boolean,
        reverse: Double,
        maxTurnSpeed: Double = 0.9,
        withReverseTurret: Boolean = false,
        moveSpeed: Double = 0.8,
        moveAccelerationSpeed: Double = 0.03,
        moveDecelerationSpeed: Double = 0.05,
    ): UnitDefinition {
        val base = WaterTestScene.unit(type)
        val combat = if (withReverseTurret) {
            val proj = ProjectileProfile(20.0, 60.0, 5.0)
            val weapon = NamedWeaponDefinition(
                name = "main",
                projectileName = "p1",
                projectile = proj,
                mount = TurretMount(0.0, 12.0),
                shootDelay = 60.0,
                turretSize = 10.0,
                turnSpeed = 4.0,
                turnAcceleration = 0.0,
                imagePath = null,
                imageScale = 1.0,
                recoil = WeaponRecoil(0.0, 4.0, 7.0),
                fireSound = null,
                idleDirection = 0.0,
                idleDirectionReversing = 180.0,
            )
            CombatProfile(
                maxHp = 2000.0,
                attackRange = 200.0,
                shootDelay = 60.0,
                turretSize = 10.0,
                turretTurnSpeed = 4.0,
                turretTurnAcceleration = 0.0,
                projectile = proj,
                turretImagePath = null,
                deadImagePath = null,
                turretImageScale = 1.0,
                namedWeapons = WeaponCatalog(listOf(weapon)),
                rotateWithBody = true,
            )
        } else null
        return UnitDefinition(
            id = id,
            className = base.className,
            radius = 28.0,
            displayRadius = 28.0,
            totalFrames = 1,
            imagePath = base.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(
                type = type,
                moveSpeed = moveSpeed,
                moveAccelerationSpeed = moveAccelerationSpeed,
                moveDecelerationSpeed = moveDecelerationSpeed,
                maxTurnSpeed = maxTurnSpeed,
                turnAcceleration = 0.06,
                slidingMode = false,
                ignoringBody = false,
                reverseSpeedPercentage = reverse,
                canTurnInPlace = canTurnInPlace,
                linearThrottle = true,
            ),
            retainedUnconsumed = emptySet(),
            combat = combat,
            durability = DurabilityProfile(2000.0, null),
            movementCollision = MovementCollisionShape.Capsule(84.0, 20.0),
            mass = 30_000.0,
        )
    }
}
