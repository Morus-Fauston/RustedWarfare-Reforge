package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.BuildingOverlapEscape
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import com.rustedwarfare.reforge.core.navigation.HullTerrainGrid
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Core regression gate for `ENG-P026-001`:
 * 1. Exact 15 retained capsule units and 8 reverted circular units (`canTurnInPlace = true`, `linearThrottle = false`);
 * 2. `CapsuleGeometry.closestSpinePairInto` crossing-spine `vInt` formula parity with `clearancePrim`;
 * 3. One-way factory-exit phasing (`ADR-006` / `ADR-022`):
 *    - Rapid production past both friendly and enemy doorway blockers clears factory with zero deadlock;
 *    - Permanently clears upon leaving producer footprint and never re-triggers when later traversing any factory;
 *    - Strictly preserves hard terrain (cliff walls) and map border boundaries;
 *    - Remains fully targetable and destructible (not invulnerable) while phasing inside the factory;
 *    - Exposes `factoryExitPhasing` to `DiagnosticSceneProjector` (`F3+B`) while keeping enemy internals hidden from player view.
 */
class EngP026001CapsuleTighteningAndFactoryPhasingTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(16.0, 4.0)

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun openLandMap(
        w: Int = 50,
        h: Int = 50,
        blockedCells: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val landBlocked = BooleanArray(w * h) { idx -> (idx % w to idx / w) in blockedCells }
        val landGrid = BlockingGrid(w, h, landBlocked)
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h) { 1 },
            blocking = landGrid,
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { true }),
            hoverBlockingOverride = landGrid,
            overCliffBlockingOverride = landGrid,
            overCliffWaterBlockingOverride = landGrid,
        )
    }

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        credits: Long = 50_000L,
        automaticVision: KnowledgeRules? = null,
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
        economyContract = EconomyContract(initialBalances = mapOf("p1" to credits, "p2" to credits)),
        automaticVision = automaticVision,
    )

    @Test
    fun corePackHasExact23CapsuleUnitsComprising15LargeAnd8RegularInPlaceCapsules() {
        val defs = loadCoreDefinitions()

        val largeCapsules = setOf(
            "heavySub",
            "heavyMissileShip",
            "heavyAAShip",
            "experiementalCarrier",
            "battleShip",
            "heavyBattleship",
            "nautilusSubmarine",
            "nautilusSubmarineLand",
            "nautilusSubmarineSurface",
            "c_experimentalTank",
            "experimentalHoverTank",
            "experimentalGunship",
            "experimentalGunshipLanded",
            "experimentalSpider",
            "modularSpider",
        )
        val regularRestoredCapsules = setOf(
            "heavyTank",
            "c_artillery",
            "heavyArtillery",
            "c_mammothTank",
            "gunBoat",
            "builderShip",
            "missileShip",
            "attackSubmarine",
        )

        val actualCapsules = defs.values
            .filter { it.movementCollision is MovementCollisionShape.Rectangle }
            .mapTo(linkedSetOf()) { it.id }

        assertEquals(
            largeCapsules + regularRestoredCapsules,
            actualCapsules,
            "Built-in core pack capsule whitelist must match ENG-P027-005 exact 15 large + 8 regular units",
        )
        assertEquals(23, actualCapsules.size)

        for (id in regularRestoredCapsules) {
            val def = assertNotNull(defs[id], "Missing restored regular capsule unit $id")
            val cap = assertIs<MovementCollisionShape.Capsule>(
                def.movementCollision,
                "$id must use 100% capsule strong-soft shell",
            )
            val core = assertIs<MovementCollisionShape.Circle>(
                def.hardCoreCollision,
                "$id must use rotation-invariant inscribed circle rigid core",
            )
            assertTrue(def.effectiveHardCoreScale in 0.65..0.75, "$id hardCoreScale must be in [0.65, 0.75]")
            assertEquals(cap.capRadius * def.effectiveHardCoreScale, core.radius, 1e-6)
            assertTrue(def.movement.canTurnInPlace, "$id must keep canTurnInPlace = true")
            assertFalse(def.movement.effectiveLinearThrottle, "$id must keep linearThrottle = false")
        }

        for (id in largeCapsules) {
            val def = assertNotNull(defs[id], "Missing large capsule unit $id")
            val cap = assertIs<MovementCollisionShape.Capsule>(
                def.movementCollision,
                "$id must use 100% capsule strong-soft shell",
            )
            val core = assertIs<MovementCollisionShape.Capsule>(
                def.hardCoreCollision,
                "$id must use shrunk capsule rigid core",
            )
            assertTrue(def.effectiveHardCoreScale in 0.65..0.75, "$id hardCoreScale must be in [0.65, 0.75]")
            assertEquals(cap.length * def.effectiveHardCoreScale, core.length, 1e-6)
            assertEquals(cap.width * def.effectiveHardCoreScale, core.width, 1e-6)
        }
    }

    @Test
    fun closestSpinePairIntoCrossingFormulaMatchesClearancePrimAcrossOrthogonalAndObliqueAngles() {
        val out4 = DoubleArray(4)

        // 1. Explicit oblique crossing case where the old buggy `(rx * ax1 - ry * ax1) / denom` produced wrong vInt.
        val c1x = 100.0; val c1y = 200.0
        val a1 = Math.toRadians(28.0)
        val ax1 = cos(a1); val ay1 = sin(a1)
        val hs1 = 40.0; val r1 = 10.0

        val c2x = 122.0; val c2y = 195.0
        val a2 = Math.toRadians(113.0)
        val ax2 = cos(a2); val ay2 = sin(a2)
        val hs2 = 35.0; val r2 = 8.0

        val clrPair = CapsuleGeometry.closestSpinePairInto(
            c1x, c1y, ax1, ay1, hs1, r1,
            c2x, c2y, ax2, ay2, hs2, r2,
            out4,
        )
        val clrPrim = CapsuleGeometry.clearancePrim(
            c1x - c2x, c1y - c2y, ax1, ay1, hs1, r1,
            ax2, ay2, hs2, r2,
        )
        assertEquals(clrPrim, clrPair, 1e-12, "Crossing oblique spines must match clearancePrim exactly")
        assertEquals(out4[0], out4[2], 1e-9, "Crossing spines must report shared intersection X")
        assertEquals(out4[1], out4[3], 1e-9, "Crossing spines must report shared intersection Y")

        // Verify the reported intersection point actually lies on BOTH spine segments.
        val uCheck = (out4[0] - c1x) * ax1 + (out4[1] - c1y) * ay1
        val vCheck = (out4[2] - c2x) * ax2 + (out4[3] - c2y) * ay2
        assertTrue(abs(uCheck) <= hs1 + 1e-9, "Intersection u=$uCheck must lie on spine 1 [-$hs1, $hs1]")
        assertTrue(abs(vCheck) <= hs2 + 1e-9, "Intersection v=$vCheck must lie on spine 2 [-$hs2, $hs2]")
        assertEquals(0.0, hypot(c1x + ax1 * uCheck - out4[0], c1y + ay1 * uCheck - out4[1]), 1e-9)
        assertEquals(0.0, hypot(c2x + ax2 * vCheck - out4[2], c2y + ay2 * vCheck - out4[3]), 1e-9)

        // 2. Deterministic grid across orthogonal, oblique, intersecting, and near-miss skewed pairs.
        val anglesDeg = doubleArrayOf(0.0, 23.0, 45.0, 67.0, 90.0, 127.0, 155.0)
        val offsets = doubleArrayOf(-50.0, -18.0, 0.0, 14.0, 42.0)
        for (deg1 in anglesDeg) {
            val rad1 = Math.toRadians(deg1)
            val ux1 = cos(rad1); val uy1 = sin(rad1)
            for (deg2 in anglesDeg) {
                val rad2 = Math.toRadians(deg2)
                val ux2 = cos(rad2); val uy2 = sin(rad2)
                for (ox in offsets) {
                    for (oy in offsets) {
                        val expected = CapsuleGeometry.clearancePrim(
                            -ox, -oy, ux1, uy1, 30.0, 9.0,
                            ux2, uy2, 24.0, 7.0,
                        )
                        val actual = CapsuleGeometry.closestSpinePairInto(
                            0.0, 0.0, ux1, uy1, 30.0, 9.0,
                            ox, oy, ux2, uy2, 24.0, 7.0,
                            out4,
                        )
                        assertEquals(
                            expected,
                            actual,
                            1e-9,
                            "closestSpinePairInto vs clearancePrim mismatch at deg1=$deg1 deg2=$deg2 off=($ox,$oy) out4=${out4.contentToString()}",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun rapidProductionWithFriendlyAndEnemyDoorwayBlockersClearsFactoryIrreversiblyWithF3BTag() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(50, 50)
        val facPos = Position(310.0, 210.0)
        // Park both an immovable enemy heavyTank (p2, unarmed-free via hold or normal) and friendly blockers at the doorway.
        val spawns = listOf(
            UnitSpawn("fac1", "p1", "landFactoryT2", facPos, 0.0),
            UnitSpawn("ally_block", "p1", "heavyTank", Position(295.0, 255.0), 180.0),
            UnitSpawn("enemy_block", "p2", "builder", Position(325.0, 255.0), 180.0),
        )
        val visionRules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true)
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-p026-001-phasing-doorway", map, defs, spawns, automaticVision = visionRules)),
        ).context
        try {
            val world = ctx.world
            ctx.currentStepState.units.getValue("ally_block").holdPosition = true
            ctx.currentStepState.units.getValue("enemy_block").holdPosition = true
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("set-rally", "p1", "fac1", "setRally", world, target = Position(310.0, 420.0))),
            )

            // Spawn 4 tanks rapidly inside the factory while doorway is pinched by holdPosition ally + enemy.
            val producedIds = mutableListOf<String>()
            val fac = ctx.currentStepState.units.getValue("fac1")
            for (i in 0 until 4) {
                val born = UnitRegistration.produced(
                    state = ctx.currentStepState,
                    input = ctx.currentScenario!!,
                    factory = fac,
                    completed = ProductionCompletion("fac1", "p1", "heavyTank", "9".repeat(30) + "%02d".format(i)),
                    map = map,
                    world = ctx.world,
                )
                assertTrue(born.factoryExitPhasing, "Newborn inside stationary factory must start in factoryExitPhasing")
                producedIds += born.unitId
            }

            // Verify F3+B diagnostic projection & player fog projection expose phasing accurately at birth.
            val birthObs = ctx.observe()
            val birthDiag = DiagnosticSceneProjector.projectFrame(birthObs, defs)
            for (id in producedIds) {
                assertTrue(
                    assertNotNull(birthDiag.units.find { it.unitId == id }).factoryExitPhasing,
                    "F3+B diagnostic primitive must expose factoryExitPhasing=true inside factory",
                )
            }
            val p1Obs = ctx.observePlayer(world, "p1")
            val p2Obs = ctx.observePlayer(world, "p2")
            assertTrue(
                p1Obs.units.first { it.unitId == producedIds.first() }.factoryExitPhasing,
                "Owner player observation must retain factoryExitPhasing for own F3+B debug rendering",
            )
            val p2ViewOfP1Unit = p2Obs.units.find { it.unitId == producedIds.first() }
            if (p2ViewOfP1Unit != null) {
                assertFalse(p2ViewOfP1Unit.factoryExitPhasing, "Enemy player observation must not expose internal phasing flag")
            }

            for (step in 0L until 320L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }

            for (id in producedIds) {
                val u = ctx.currentStepState.units.getValue(id)
                assertFalse(
                    BuildingOverlapEscape.overlapsProducerFootprint(map, ctx.buildingTerrain, u, fac),
                    "Phasing newborn $id must completely clear factory footprint despite ally+enemy doorway pinch (pos=${u.position})",
                )
                assertFalse(
                    u.factoryExitPhasing,
                    "Cleared unit $id must permanently exit factoryExitPhasing",
                )
            }

            // Irreversibility check: order an exited unit directly back toward the parent factory and verify it NEVER re-enters phasing.
            val probeId = producedIds.first()
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("reenter-check", "p1", probeId, Position(310.0, 220.0), world, atStep = 320L)),
            )
            for (step in 320L until 440L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val probe = ctx.currentStepState.units.getValue(probeId)
                assertFalse(
                    probe.factoryExitPhasing,
                    "Exited unit must NEVER re-enter factoryExitPhasing even when ordered back toward parent factory (step=$step)",
                )
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun phasingPreservesHardTerrainCollisionMapBordersAndFullCombatDamageability() {
        val defs = loadCoreDefinitions()
        // Seal the entire south exit of fac1 (cols 14..16, rows 9..11 -> y=180..240) with a solid hard-cliff row at row 12 (y=240..260).
        val cliffRow = (10..20).map { col -> col to 12 }.toSet()
        val map = openLandMap(30, 30, blockedCells = cliffRow)
        val facPos = Position(310.0, 210.0)
        // Place an enemy heavyTank on the west side within weapon range of fac1 interior to verify full damageability.
        val spawns = listOf(
            UnitSpawn("fac1", "p1", "landFactoryT2", facPos, 0.0),
            UnitSpawn("enemy_shooter", "p2", "heavyTank", Position(220.0, 210.0), 90.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-p026-001-hard-terrain-and-damage", map, defs, spawns)),
        ).context
        try {
            val fac = ctx.currentStepState.units.getValue("fac1")
            val born = UnitRegistration.produced(
                state = ctx.currentStepState,
                input = ctx.currentScenario!!,
                factory = fac,
                completed = ProductionCompletion("fac1", "p1", "c_tank", "8".repeat(32)),
                map = map,
                world = ctx.world,
            )
            assertTrue(born.factoryExitPhasing, "Newborn c_tank inside factory must enter phasing")
            val initialHp = assertNotNull(born.health)

            // Order enemy shooter to fire at the phasing unit inside the factory.
            assertIs<ActionResult.Accepted>(
                ctx.submit(AttackAction("shoot-phasing", "p2", "enemy_shooter", born.unitId, ctx.world, atStep = 0L)),
            )

            var tookDamageWhilePhasing = false
            var killed = false
            for (step in 0L until 300L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val u = ctx.currentStepState.units.getValue(born.unitId)
                // Strictly verify unit NEVER penetrates the hard cliff row at y=240..260 or exits map bounds.
                val col = MapBounds.cell(u.position.x, map.tileWidth, map.widthTiles)
                val row = MapBounds.cell(u.position.y, map.tileHeight, map.heightTiles)
                assertFalse(
                    map.blocking.isBlocked(col, row),
                    "Phasing unit must NEVER enter hard-blocked cliff cell ($col,$row) at step $step (pos=${u.position})",
                )
                assertTrue(
                    MapBounds.containsHull(map, u.position, u.heading, u.definition.movementCollision),
                    "Phasing unit must strictly remain within map bounds at step $step (pos=${u.position})",
                )
                val hp = u.health ?: 0.0
                if (u.factoryExitPhasing && hp < initialHp) {
                    tookDamageWhilePhasing = true
                }
                if (!u.alive) {
                    assertFalse(u.factoryExitPhasing, "Dead unit must clear factoryExitPhasing")
                    killed = true
                    break
                }
            }
            assertTrue(tookDamageWhilePhasing || killed, "Phasing unit inside factory must remain fully targetable and damageable (not invulnerable)")
            assertTrue(killed, "Enemy heavyTank firing at phasing c_tank inside factory must be able to destroy it")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun noRallyFactoryPhasingExitsCleanlyPastEnemyAndFriendlyHoldBlockers() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(30, 30)
        val facPos = Position(310.0, 210.0)
        // Default factory has NO rally point (UnitRegistration uses no-rally fan staging cluster with landingMember != null).
        // Seal the south doorway with both friendly & enemy holdPosition units directly at the south wall boundary.
        val spawns = listOf(
            UnitSpawn("fac1", "p1", "landFactoryT2", facPos, 0.0),
            UnitSpawn("ally_hold_l", "p1", "heavyTank", Position(294.0, 254.0), 180.0),
            UnitSpawn("enemy_hold_c", "p2", "builder", Position(310.0, 254.0), 180.0),
            UnitSpawn("ally_hold_r", "p1", "heavyTank", Position(326.0, 254.0), 180.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-p026-001-no-rally-phasing-doorway", map, defs, spawns)),
        ).context
        try {
            ctx.currentStepState.units.getValue("ally_hold_l").holdPosition = true
            ctx.currentStepState.units.getValue("enemy_hold_c").holdPosition = true
            ctx.currentStepState.units.getValue("ally_hold_r").holdPosition = true
            val fac = ctx.currentStepState.units.getValue("fac1")
            val producedIds = mutableListOf<String>()
            for (i in 0 until 4) {
                val born = UnitRegistration.produced(
                    state = ctx.currentStepState,
                    input = ctx.currentScenario!!,
                    factory = fac,
                    completed = ProductionCompletion("fac1", "p1", "c_tank", "7".repeat(30) + "%02d".format(i)),
                    map = map,
                    world = ctx.world,
                )
                assertTrue(born.factoryExitPhasing, "No-rally newborn must enter factoryExitPhasing")
                assertNotNull(born.landingMember, "No-rally newborn should carry no-rally fan staging landingMember")
                producedIds += born.unitId
            }
            for (step in 0L until 360L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            for (id in producedIds) {
                val u = ctx.currentStepState.units.getValue(id)
                assertFalse(
                    BuildingOverlapEscape.overlapsProducerFootprint(map, ctx.buildingTerrain, u, fac),
                    "No-rally phasing newborn $id must clear blocked doorway without ORCA oscillation/deadlock (pos=${u.position})",
                )
                assertFalse(
                    u.factoryExitPhasing,
                    "Cleared no-rally unit $id must permanently clear factoryExitPhasing",
                )
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun producerDestructionClearsPhasingImmediatelyAndForkCopyPreservesStateFlags() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(24, 24)
        val facPos = Position(250.0, 210.0)
        val spawns = listOf(UnitSpawn("fac1", "p1", "landFactory", facPos, 0.0))
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-p026-001-producer-destroyed-and-fork", map, defs, spawns)),
        ).context
        try {
            val fac = ctx.currentStepState.units.getValue("fac1")
            val born = UnitRegistration.produced(
                state = ctx.currentStepState,
                input = ctx.currentScenario!!,
                factory = fac,
                completed = ProductionCompletion("fac1", "p1", "c_tank", "6".repeat(32)),
                map = map,
                world = ctx.world,
            )
            assertTrue(born.factoryExitPhasing)
            // Verify forkCopy preserves stateFlags (factoryExitPhasing bit) independently.
            val forked = born.forkCopy()
            assertTrue(forked.factoryExitPhasing, "forkCopy must preserve factoryExitPhasing stateFlags")
            forked.factoryExitPhasing = false
            assertTrue(born.factoryExitPhasing, "Mutating forked copy must not mutate live unit stateFlags")

            // Destroy the parent factory while newborn is still inside its footprint -> next tick immediately clears phasing permanently.
            fac.health = 0.0
            assertFalse(fac.alive, "Setting health=0.0 must mark factory dead")
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val after = ctx.currentStepState.units.getValue(born.unitId)
            assertFalse(after.factoryExitPhasing, "Destroying parent factory must immediately clear factoryExitPhasing")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun leverEscapePushRespectsThirdUnitBehindLargeBlockerWithoutOverlap() {
        // Direct regression test for Code Review B-1:
        // A large battleship (102x20, boundingRadius=51) wedged against a map border tries fluid lever escape,
        // nudging a large pushable blocker (boundingRadius=34) that has a third immovable/heavy unit directly
        // behind it beyond the mover's `hull.boundingRadius + maxLeverStep + 48` box.
        // The pushed blocker MUST NEVER overlap the third unit.
        val map = MapDefinition(
            widthTiles = 40,
            heightTiles = 30,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(40 * 30) { 1 },
            blocking = BlockingGrid(40, 30, BooleanArray(40 * 30) { false }),
        )
        val waterProfile = MovementProfile(
            type = MovementType.WATER,
            moveSpeed = 1.0,
            moveAccelerationSpeed = 0.05,
            moveDecelerationSpeed = 0.1,
            maxTurnSpeed = 2.0,
            turnAcceleration = 0.2,
            slidingMode = false,
            ignoringBody = false,
        )
        val baseImage = loadCoreDefinitions().getValue("battleShip").imagePath
        val shipShape = MovementCollisionShape.Rectangle(102.0, 20.0)
        val medShape = MovementCollisionShape.Rectangle(68.0, 20.0) // boundingRadius = 34 > 24.5
        val shipDef = UnitDefinition("ship", "test", 40.0, 40.0, 1, baseImage, 1.0, waterProfile, emptySet(), movementCollision = shipShape, mass = 40_000.0)
        val medDef = UnitDefinition("med", "test", 30.0, 30.0, 1, baseImage, 1.0, waterProfile, emptySet(), movementCollision = medShape, mass = 2_000.0)
        val heavyDef = UnitDefinition("heavy", "test", 30.0, 30.0, 1, baseImage, 1.0, waterProfile, emptySet(), movementCollision = medShape, mass = 80_000.0)

        // Place ship near south map border (height=600) facing ~74 deg so bow/stern lever pushes north (-y).
        val ship = MutableUnit("ship", "p1", shipDef.id, shipDef, Position(400.0, 580.0), 75.0)
        // Place pushable medium hull north of ship, oriented N-S (0 deg, extentY = 34) just touching ship's north flank.
        val med = MutableUnit("med", "p1", medDef.id, medDef, Position(400.0, 535.5), 0.0)
        // Place heavy third hull directly north of med (at y = 535.5 - 68.05 = 467.45), distance from ship = 112.55 > 51 + 48 = 99!
        val third = MutableUnit("third", "p2", heavyDef.id, heavyDef, Position(400.0, 467.45), 0.0)
        assertFalse(UnitContact.posesOverlap(medShape, med.position, med.heading, medShape, third.position, third.heading))

        val units = listOf(ship, med, third)
        val unitsById = units.associateBy { it.unitId }
        val spatial = WorldSpatialIndex().apply { syncAll(units) }
        val hullTerrain = HullTerrainGrid.authoritative(map, MovementType.WATER)
        val translations = UnitContact.Translations(1.0, spatial) { false }
        val res = UnitContact.resolveRotationalSweepAndLeverEscape(
            unit = ship,
            hull = shipShape,
            fromHeading = 75.0,
            requestedHeading = 73.0,
            terrainHeading = 75.0,
            boundedHeading = 75.0,
            legalHeading = 75.0,
            allowsFluidLeverEscape = true,
            maxLeverStep = 1.5,
            delta = 1.0,
            map = map,
            ground = map,
            hullTerrain = hullTerrain,
            spatialIndex = spatial,
            unitsById = unitsById,
            translations = translations,
            canPush = { _, blocker -> blocker.unitId == "med" },
            limitAttachmentTurn = { _, cand -> cand },
            limitAttachmentPos = { it },
        )
        val medAfter = res.displaced.find { it.unit.unitId == "med" }?.position ?: med.position
        assertFalse(
            UnitContact.posesOverlap(medShape, medAfter, med.heading, medShape, third.position, third.heading),
            "Lever-escape push of medium blocker must NEVER overlap a third unit outside mover's initial query radius (medAfter=$medAfter, third=${third.position})",
        )
    }
}
