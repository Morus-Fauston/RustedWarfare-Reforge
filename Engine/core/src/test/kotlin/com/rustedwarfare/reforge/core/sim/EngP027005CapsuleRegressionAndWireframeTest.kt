package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentErrorCode
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.HardCoreShapeMode
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.WEAK_SOFT_BREATHING_SCALE
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import com.rustedwarfare.reforge.core.navigation.PathSearchReason
import com.rustedwarfare.reforge.core.navigation.PathSearchSample
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Core contract gate for `ENG-P027-005`:
 * 1. Exact 8 restored regular capsule units (rotation-invariant inscribed circle rigid core + 100% capsule
 *    strong-soft shell + `canTurnInPlace = true` + `linearThrottle = false`);
 * 2. Exact 15 large slender ships/subs/experimentals (65%..75% shrunk capsule rigid core + 100% capsule shell,
 *    preserving existing non-in-place / linear-throttle navigation feel);
 * 3. 100% shared flow-field admission for all 8 restored regular capsule units on group moves (zero per-unit
 *    `HullRoute` A* fallback, zero rigid-core overlap, zero hard-terrain penetration);
 * 4. `I-3` single turning authority at weapon range boundary for large non-in-place warships (zero heading snaking);
 * 5. `DiagnosticSceneProjector` 3-tier wireframe projection (`hardCoreShape`, `100%` hull, `125%` breathing ring).
 */
class EngP027005CapsuleRegressionAndWireframeTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(16.0, 4.0)

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun openMap(w: Int, h: Int, water: Boolean, blockedCells: Set<Pair<Int, Int>> = emptySet()): MapDefinition {
        val blocked = BooleanArray(w * h) { idx -> (idx % w to idx / w) in blockedCells }
        val openGrid = BlockingGrid(w, h, blocked)
        val closedGrid = BlockingGrid(w, h, BooleanArray(w * h) { true })
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h) { 1 },
            blocking = if (water) closedGrid else openGrid,
            waterBlockingOverride = if (water) openGrid else closedGrid,
            hoverBlockingOverride = openGrid,
            overCliffBlockingOverride = openGrid,
            overCliffWaterBlockingOverride = openGrid,
        )
    }

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
    ): Scenario = Scenario(
        scenarioId = id,
        map = map,
        players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.LOCAL, "t2"),
        ),
        unitDefinitions = defs,
        units = spawns,
        coordinateModel = coordModel,
        timeModel = timeModel,
        movementContract = moveContract,
        combatContract = CombatContract(
            12345,
            -1,
            spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
            (spawns.size + 100).toLong(),
        ),
        economyContract = EconomyContract(initialBalances = mapOf("p1" to 50_000L, "p2" to 50_000L)),
    )

    @Test
    fun eightRegularUnitsAndFifteenLargeUnitsMatchThreeTierCapsuleContracts() {
        val defs = loadCoreDefinitions()

        val expectedRegular = mapOf(
            "heavyTank" to Triple(36.0, 26.0, 0.75),
            "c_artillery" to Triple(44.0, 30.0, 0.72),
            "heavyArtillery" to Triple(44.0, 32.0, 0.72),
            "c_mammothTank" to Triple(50.0, 36.0, 0.72),
            "gunBoat" to Triple(24.0, 13.0, 0.75),
            "builderShip" to Triple(28.0, 16.0, 0.75),
            "missileShip" to Triple(32.0, 16.0, 0.75),
            "attackSubmarine" to Triple(40.0, 12.0, 0.75),
        )
        for ((id, spec) in expectedRegular) {
            val def = assertNotNull(defs[id], "Missing $id")
            val cap = assertIs<MovementCollisionShape.Capsule>(def.movementCollision, "$id must be capsule")
            assertEquals(spec.first, cap.length, 1e-6, "$id length")
            assertEquals(spec.second, cap.width, 1e-6, "$id width")
            assertEquals(spec.third, def.effectiveHardCoreScale, 1e-6, "$id hardCoreScale")
            val core = assertIs<MovementCollisionShape.Circle>(def.hardCoreCollision, "$id must use inscribed circle core")
            assertEquals(cap.capRadius * spec.third, core.radius, 1e-6, "$id rigid core radius")
            assertTrue(def.movement.canTurnInPlace, "$id canTurnInPlace")
            assertFalse(def.movement.effectiveLinearThrottle, "$id linearThrottle")
        }

        val largeNonInPlace = setOf(
            "battleShip",
            "heavyBattleship",
            "heavyAAShip",
            "heavyMissileShip",
            "experiementalCarrier",
            "c_experimentalTank",
            "experimentalHoverTank",
        )
        val largeOther = setOf(
            "heavySub",
            "nautilusSubmarine",
            "nautilusSubmarineLand",
            "nautilusSubmarineSurface",
            "experimentalGunship",
            "experimentalGunshipLanded",
            "experimentalSpider",
            "modularSpider",
        )
        for (id in largeNonInPlace + largeOther) {
            val def = assertNotNull(defs[id], "Missing large unit $id")
            val cap = assertIs<MovementCollisionShape.Capsule>(def.movementCollision, "$id must be capsule")
            val core = assertIs<MovementCollisionShape.Capsule>(def.hardCoreCollision, "$id must use shrunk capsule rigid core")
            assertTrue(def.effectiveHardCoreScale in 0.65..0.75, "$id hardCoreScale in [0.65, 0.75]")
            assertEquals(cap.length * def.effectiveHardCoreScale, core.length, 1e-6)
            assertEquals(cap.width * def.effectiveHardCoreScale, core.width, 1e-6)
            if (id in largeNonInPlace) {
                assertFalse(def.movement.canTurnInPlace, "$id must preserve canTurnInPlace = false")
                assertTrue(def.movement.effectiveLinearThrottle, "$id must preserve linearThrottle = true")
            }
        }
    }

    @Test
    fun allEightRestoredRegularCapsuleUnitsEnterSharedFlowFieldWithZeroPerUnitHullRouteFallback() {
        val defs = loadCoreDefinitions()

        // 1. 4 regular land capsules (12 units, including shoulder-adjacent spawns near obstacle pillar)
        val landBlocked = buildSet {
            for (r in 14..18) for (c in 18..20) add(c to r)
        }
        val landMap = openMap(w = 50, h = 40, water = false, blockedCells = landBlocked)
        val landTypes = listOf("heavyTank", "c_artillery", "heavyArtillery", "c_mammothTank")
        val landSpawns = buildList {
            var idx = 0
            for (row in 0 until 3) {
                for (col in 0 until 4) {
                    val type = landTypes[col]
                    // First row sits 1 tile away from map border shoulder (clearanceBand check)
                    val x = 50.0 + col * 58.0
                    val y = 40.0 + row * 58.0
                    add(UnitSpawn("land-$idx", "p1", type, Position(x, y), 90.0))
                    idx++
                }
            }
        }
        verifySharedFlowAdmission("eng-p027-005-land-flow", landMap, defs, landSpawns, Position(680.0, 280.0), 1300)

        // 2. 4 regular naval/sub capsules (12 units, including 1-ring near-shore spawns)
        val waterBlocked = buildSet {
            // Shore island on top-left so first row starts near 1-ring coast
            for (c in 0..49) add(c to 0)
            for (r in 16..22) for (c in 20..23) add(c to r)
        }
        val waterMap = openMap(w = 50, h = 40, water = true, blockedCells = waterBlocked)
        val waterTypes = listOf("gunBoat", "builderShip", "missileShip", "attackSubmarine")
        val waterSpawns = buildList {
            var idx = 0
            for (row in 0 until 3) {
                for (col in 0 until 4) {
                    val type = waterTypes[col]
                    val x = 70.0 + col * 52.0
                    val y = 46.0 + row * 52.0
                    add(UnitSpawn("sea-$idx", "p1", type, Position(x, y), 90.0))
                    idx++
                }
            }
        }
        verifySharedFlowAdmission("eng-p027-005-sea-flow", waterMap, defs, waterSpawns, Position(680.0, 300.0), 1200)
    }

    private fun verifySharedFlowAdmission(
        scenarioId: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        goal: Position,
        maxSteps: Int,
    ) {
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario(scenarioId, map, defs, spawns)),
        ).context
        try {
            val diag = mutableListOf<PathSearchSample>()
            ctx.pathDiagnostics = diag
            val world = ctx.world
            val ids = spawns.map { it.unitId }
            val grp = assertNotNull(ctx.requestGroupMove("p1", ids, goal), "$scenarioId must create GroupMoveRequest")
            for ((i, s) in spawns.withIndex()) {
                assertIs<ActionResult.Accepted>(
                    ctx.submitGroupMove(MoveAction("m-$i", "p1", s.unitId, goal, world, atStep = 0L), grp),
                )
            }
            // Step 0 admits the group move directly into ChunkedFlowFieldAdapter
            ctx.advance(Step(0L, 1.0, "sim-tick"))

            // Assert ZERO per-unit A* expansion from initial group move dispatch
            val perUnitExpansions = diag.filter { it.reason == PathSearchReason.USER_MOVE && it.expanded > 0L }
            assertTrue(
                perUnitExpansions.isEmpty(),
                "$scenarioId must admit all regular capsule units via shared flow field without per-unit HullRoute A*, found: $perUnitExpansions",
            )
            assertTrue(
                ctx.currentStepState.flowFields.activeFieldCount() >= 1,
                "$scenarioId must activate shared ChunkedFlowField for regular capsule group",
            )

            // Run until arrival while checking I-2 (zero rigid-core overlap)
            var arrivedCount = 0
            for (step in 1L..maxSteps.toLong()) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                val units = obs.units.filter { it.alive }
                for (i in 0 until units.size) {
                    val a = units[i]
                    val ca = defs.getValue(a.typeId).hardCoreCollision
                    for (j in i + 1 until units.size) {
                        val b = units[j]
                        if ((a.height < -1.5) != (b.height < -1.5)) continue
                        val cb = defs.getValue(b.typeId).hardCoreCollision
                        val pen = (-CapsuleGeometry.clearance(ca, a.position, a.heading, cb, b.position, b.heading))
                            .coerceAtLeast(0.0)
                        assertTrue(
                            pen <= 0.5,
                            "$scenarioId rigid-core overlap ${String.format("%.2f", pen)}px between ${a.unitId} and ${b.unitId} at step=$step",
                        )
                    }
                }
                arrivedCount = units.count { hypot(it.position.x - goal.x, it.position.y - goal.y) <= 180.0 }
                if (arrivedCount == spawns.size && units.all { it.moveTarget == null }) break
            }
            val lastUnits = ctx.observe().units.filter { it.alive }
            val stragglers = lastUnits.filter { hypot(it.position.x - goal.x, it.position.y - goal.y) > 180.0 }
                .joinToString("; ") { "${it.unitId}(${it.typeId})@(${it.position.x.toInt()},${it.position.y.toInt()}) d=${hypot(it.position.x - goal.x, it.position.y - goal.y).toInt()} target=${it.moveTarget}" }
            assertEquals(spawns.size, arrivedCount, "$scenarioId all ${spawns.size} regular capsule units must reach goal vicinity; stragglers=[$stragglers]")
            val finalPerUnit = diag.filter { it.reason == PathSearchReason.USER_MOVE && it.expanded > 0L }
            assertTrue(
                finalPerUnit.isEmpty(),
                "$scenarioId must not degrade to per-unit HullRoute A* during march, got: $finalPerUnit",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun largeWarshipStopsPropulsionAndHoldsSingleTurnAuthorityAtRangeBoundaryWithoutSnaking() {
        val defs = loadCoreDefinitions()
        val map = openMap(w = 60, h = 40, water = true)
        val spawns = listOf(
            UnitSpawn("bs1", "p1", "battleShip", Position(180.0, 400.0), 45.0),
            UnitSpawn("targetFac", "p2", "seaFactory", Position(620.0, 400.0), 0.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-p027-005-i3-range-boundary", map, defs, spawns)),
        ).context
        try {
            assertIs<ActionResult.Accepted>(
                ctx.submit(AttackAction("atk-1", "p1", "bs1", "targetFac", ctx.world, atStep = 0L)),
            )
            var enteredRangeStep: Long? = null
            var prevHeading: Double? = null
            var prevDeltaSign = 0
            var headingSignFlipsInRange = 0
            var maxSpeedAfterSettle = 0.0
            val engageDist = 240.0 + defs.getValue("seaFactory").radius + defs.getValue("battleShip").radius + 10.0
            for (step in 0L until 480L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                val ship = obs.units.single { it.unitId == "bs1" }
                val dist = hypot(620.0 - ship.position.x, 400.0 - ship.position.y)
                if (dist <= engageDist && ship.moveTarget == null) {
                    if (enteredRangeStep == null) enteredRangeStep = step
                    val sinceEnter = step - enteredRangeStep
                    if (sinceEnter > 45L) {
                        maxSpeedAfterSettle = maxOf(maxSpeedAfterSettle, ship.speed)
                        val prev = prevHeading
                        if (prev != null) {
                            val d = (ship.heading - prev + 540.0) % 360.0 - 180.0
                            if (abs(d) > 0.15) {
                                val sign = if (d > 0.0) 1 else -1
                                if (prevDeltaSign != 0 && sign != prevDeltaSign) {
                                    headingSignFlipsInRange++
                                }
                                prevDeltaSign = sign
                            }
                        }
                    }
                    prevHeading = ship.heading
                }
            }
            assertNotNull(enteredRangeStep, "battleShip must approach into weapon range")
            assertTrue(maxSpeedAfterSettle <= 0.15, "I-2: battleShip must stop propulsion inside weapon range, maxSpeed=$maxSpeedAfterSettle")
            assertTrue(headingSignFlipsInRange <= 1, "I-3: battleShip must not snake/oscillate heading at range boundary, flips=$headingSignFlipsInRange")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun diagnosticProjectorOutputsThreeTierHardCoreHullAndBreathingGeometry() {
        val defs = loadCoreDefinitions()
        val baseHt = defs.getValue("heavyTank")
        val strictTank = UnitDefinition(
            id = "strictTank",
            className = baseHt.className,
            radius = baseHt.radius,
            displayRadius = baseHt.displayRadius,
            totalFrames = baseHt.totalFrames,
            imagePath = baseHt.imagePath,
            imageScale = baseHt.imageScale,
            movement = baseHt.movement.copy(strictExteriorWall = true),
            retainedUnconsumed = baseHt.retainedUnconsumed,
            fogOfWarSightRange = baseHt.fogOfWarSightRange,
            movementCollision = baseHt.movementCollision,
            mass = baseHt.mass,
        )
        val map = openMap(w = 40, h = 40, water = false)
        val spawns = listOf(
            UnitSpawn("u-tank", "p1", "c_tank", Position(120.0, 120.0), 0.0),
            UnitSpawn("u-ht", "p1", "heavyTank", Position(220.0, 120.0), 90.0),
            UnitSpawn("u-exp", "p1", "c_experimentalTank", Position(360.0, 120.0), 90.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-p027-005-projector-tiers", map, defs, spawns)),
        ).context
        try {
            val obs = ctx.observe()
            val scene = DiagnosticSceneProjector.projectFrame(obs, defs)
            val byId = scene.units.associateBy { it.unitId }

            val tank = byId.getValue("u-tank")
            assertIs<MovementCollisionShape.Circle>(tank.shape)
            assertIs<MovementCollisionShape.Circle>(tank.hardCoreShape)
            assertEquals(tank.boundingRadius * defs.getValue("c_tank").effectiveHardCoreScale, assertNotNull(tank.hardCoreRadius), 1e-6)
            assertEquals(tank.boundingRadius * WEAK_SOFT_BREATHING_SCALE, assertNotNull(tank.bufferRadius), 1e-6)

            val ht = byId.getValue("u-ht")
            val htCap = assertIs<MovementCollisionShape.Capsule>(ht.shape)
            val htCore = assertIs<MovementCollisionShape.Circle>(ht.hardCoreShape)
            assertEquals(htCap.capRadius * 0.75, htCore.radius, 1e-6)
            assertTrue(ht.hullCorners.isNotEmpty())
            assertTrue(ht.hardCoreCorners.isEmpty(), "Inscribed circle rigid core uses circle rendering (empty polygon corners)")
            assertTrue(ht.bufferCorners.isNotEmpty())
            val htExtra = htCap.capRadius * (WEAK_SOFT_BREATHING_SCALE - 1.0)
            assertEquals(htCap.boundingRadius + htExtra, assertNotNull(ht.bufferRadius), 1e-6)

            val exp = byId.getValue("u-exp")
            val expCap = assertIs<MovementCollisionShape.Capsule>(exp.shape)
            val expCore = assertIs<MovementCollisionShape.Capsule>(exp.hardCoreShape)
            assertEquals(expCap.length * 0.70, expCore.length, 1e-6)
            assertEquals(expCap.width * 0.70, expCore.width, 1e-6)
            assertTrue(exp.hardCoreCorners.isNotEmpty(), "Shrunk capsule rigid core must emit capsule outline vertices")

            val strictObs = obs.units.single { it.unitId == "u-ht" }.copy(unitId = "u-strict", typeId = "strictTank")
            val strictScene = DiagnosticSceneProjector.projectUnits(
                sampleId = obs.sampleId,
                stepIndex = obs.stepIndex,
                simulationTime = obs.simulationTime,
                units = listOf(strictObs),
                definitions = defs + ("strictTank" to strictTank),
            )
            val strict = strictScene.units.single()
            assertEquals(strict.shape, strict.hardCoreShape, "strictExteriorWall=true must degrade rigid core to 100% hull")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun hardCoreShapeFieldParsesCircleCapsuleAndRejectsMalformedValue() {
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val validPng = Files.readAllBytes(pack.units.getValue("c_tank").imagePath)
        val tmpDir = createTempDirectory("reforge-p027-005-hcshape-")
        try {
            fun writePack(subName: String, hardCoreShapeJson: String): ContentResult<LoadedContentPack> {
                val root = tmpDir.resolve(subName)
                val unitsDir = root.resolve("units")
                Files.createDirectories(unitsDir)
                Files.write(root.resolve("tank.png"), validPng)
                Files.writeString(
                    root.resolve("pack.json"),
                    """{"format":"rw-reforge.content-pack.v2","id":"test:$subName","name":"Test","units":[{"type":"unit","file":"units/testUnit.json"}]}""",
                )
                Files.writeString(
                    unitsDir.resolve("testUnit.json"),
                    """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": {"name":"testUnit","class":"CustomUnitMetadata","price":500,"buildSpeed":0.001,"maxHp":200,"mass":5000,"radius":15,"displayRadius":15,"fogOfWarSightRange":12},
                      "graphics": {"total_frames":1,"image":"../tank.png"},
                      "movement": {
                        "movementType":"LAND","moveSpeed":0.8,"moveAccelerationSpeed":0.05,"moveDecelerationSpeed":0.1,
                        "maxTurnSpeed":2.0,"turnAcceleration":0.2,"canTurnInPlace":true,
                        "collisionShape":"capsule","collisionLength":40,"collisionWidth":20,
                        "hardCoreScale":0.70,"hardCoreShape":$hardCoreShapeJson
                      }
                    }
                    """.trimIndent(),
                )
                return ContentLoader.loadContentPack(root)
            }

            val capPack = assertIs<ContentResult.Success<LoadedContentPack>>(writePack("cap", "\"capsule\"")).value
            val capUnit = capPack.units.getValue("testUnit")
            assertEquals(HardCoreShapeMode.CAPSULE, capUnit.movement.hardCoreShape)
            val capCore = assertIs<MovementCollisionShape.Capsule>(capUnit.hardCoreCollision)
            assertEquals(28.0, capCore.length, 1e-6)
            assertEquals(14.0, capCore.width, 1e-6)

            val circPack = assertIs<ContentResult.Success<LoadedContentPack>>(writePack("circ", "\"circle\"")).value
            val circUnit = circPack.units.getValue("testUnit")
            assertEquals(HardCoreShapeMode.CIRCLE, circUnit.movement.hardCoreShape)
            val circCore = assertIs<MovementCollisionShape.Circle>(circUnit.hardCoreCollision)
            assertEquals(7.0, circCore.radius, 1e-6)

            val bad = assertIs<ContentResult.Failure>(writePack("bad", "\"triangle\""))
            assertEquals(ContentErrorCode.MALFORMED_SYNTAX, bad.error.code, "Malformed hardCoreShape must fail with MALFORMED_SYNTAX, got ${bad.error}")
            assertEquals("hardCoreShape", bad.error.field, "Malformed hardCoreShape must cite hardCoreShape field, got ${bad.error}")
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun factoryRallyDispatchesRestoredRegularCapsuleUnitsOntoSharedFlowFieldWithoutPerUnitFallback() {
        val defs = loadCoreDefinitions()
        val map = openMap(w = 50, h = 40, water = false)
        val spawns = listOf(
            UnitSpawn("fac1", "p1", "landFactoryT2", Position(150.0, 150.0), 0.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-p027-005-rally-flow", map, defs, spawns)),
        ).context
        try {
            val diag = mutableListOf<PathSearchSample>()
            ctx.pathDiagnostics = diag
            val world = ctx.world
            val rally = Position(540.0, 260.0)
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("set-rally", "p1", "fac1", "setRally", world, target = rally)),
            )
            val fac = ctx.currentStepState.units.getValue("fac1")
            val landRegularTypes = listOf("heavyTank", "c_artillery", "heavyArtillery", "c_mammothTank")
            val bornIds = mutableListOf<String>()
            for ((idx, typeId) in landRegularTypes.withIndex()) {
                val born = UnitRegistration.produced(
                    state = ctx.currentStepState,
                    input = ctx.currentScenario!!,
                    factory = fac,
                    completed = ProductionCompletion("fac1", "p1", typeId, "a".repeat(30) + "%02d".format(idx)),
                    map = map,
                    world = world,
                )
                bornIds += born.unitId
            }
            for (step in 0L until 900L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            assertTrue(
                ctx.currentStepState.flowFields.activeFieldCount() >= 1,
                "Factory rally for restored regular capsules must activate shared ChunkedFlowField",
            )
            val perUnitRallyAStar = diag.filter { it.reason == PathSearchReason.USER_MOVE && it.expanded > 0L }
            assertTrue(
                perUnitRallyAStar.isEmpty(),
                "Factory rally for restored regular capsules must not fall back to per-unit HullRoute A*, got: $perUnitRallyAStar",
            )
            val finalUnits = ctx.observe().units.filter { it.unitId in bornIds && it.alive }
            assertEquals(bornIds.size, finalUnits.size)
            for (u in finalUnits) {
                assertTrue(
                    hypot(u.position.x - rally.x, u.position.y - rally.y) <= 180.0,
                    "Rally unit ${u.unitId}(${u.typeId}) must reach rally vicinity, pos=${u.position}",
                )
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun openFieldSettledCapsuleTeammatesRecoverFullStrongSoftHullSpacing() {
        val defs = loadCoreDefinitions()
        val map = openMap(w = 40, h = 40, water = true)
        val spawns = listOf(
            UnitSpawn("sub-a", "p1", "attackSubmarine", Position(160.0, 200.0), 90.0),
            UnitSpawn("sub-b", "p1", "attackSubmarine", Position(160.0, 260.0), 90.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-p027-005-capsule-settle-spacing", map, defs, spawns)),
        ).context
        try {
            val goal = Position(420.0, 230.0)
            val grp = assertNotNull(ctx.requestGroupMove("p1", listOf("sub-a", "sub-b"), goal))
            assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("m-a", "p1", "sub-a", goal, ctx.world), grp))
            assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("m-b", "p1", "sub-b", goal, ctx.world), grp))
            for (step in 0L until 900L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            val finalUnits = ctx.observe().units.filter { it.alive }.sortedBy { it.unitId }
            assertEquals(2, finalUnits.size)
            assertTrue(finalUnits.all { it.moveTarget == null && it.speed == 0.0 }, "Both submarines must settle cleanly: $finalUnits")
            val shape = defs.getValue("attackSubmarine").movementCollision
            val hullClearance = CapsuleGeometry.clearance(
                shape, finalUnits[0].position, finalUnits[0].heading,
                shape, finalUnits[1].position, finalUnits[1].heading,
            )
            assertTrue(
                hullClearance >= -0.75,
                "Open-field settled regular capsule teammates must recover ~100% full capsule spacing, got clearance=${String.format("%.2f", hullClearance)}px ($finalUnits)",
            )
        } finally {
            ctx.close()
        }
    }
}
