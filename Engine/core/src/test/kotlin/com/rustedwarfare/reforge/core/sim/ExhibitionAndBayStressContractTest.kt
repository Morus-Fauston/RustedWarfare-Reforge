package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExhibitionAndBayStressContractTest {
    private fun loadPhaseSevenPack(): Map<String, UnitDefinition> {
        val candidates = listOf(
            Path.of("..", "..", "SimulationTest", "public", "inputs", "phase-seven-sandbox", "json", "package"),
            Path.of("SimulationTest", "public", "inputs", "phase-seven-sandbox", "json", "package"),
        )
        val packDir = candidates.map { it.toAbsolutePath().normalize() }.first { Files.isRegularFile(it.resolve("pack.json")) }
        val loaded = ContentLoader.loadContentPack(packDir)
        check(loaded is ContentResult.Success) { "Failed to load phase-seven-sandbox: $loaded" }
        return loaded.value.units
    }

    @Test
    fun unit_exhibition_gallery_covers_100_percent_pack_units_and_steps_1200_ticks_cleanly() {
        val rawPack = loadPhaseSevenPack()
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
        val built = UnitExhibitionGallery.build(derived)

        // Zero hardcoding: 100% of authentic pack unit typeIds must be directly exhibited in scenario.units
        assertEquals(
            rawPack.keys,
            built.exhibitedTypeIds,
            "UnitExhibitionGallery must cover 100% of pack unit identities without missing or synthetic leakage",
        )
        assertEquals(6, built.zones.size, "Expected all 6 capability zones populated for phase-seven-sandbox")
        assertTrue(built.columnBUnitIds.size >= 18, "Expected >= 18 patrolling units in Column B, got ${built.columnBUnitIds.size}")
        assertTrue(built.columnCAttackerIds.size >= 16, "Expected >= 16 live-fire attackers in Column C, got ${built.columnCAttackerIds.size}")
        assertTrue(
            built.scenario.units.none { it.unitId.startsWith("gal-vis-") },
            "Non-combat building rows must remain clean without synthetic gal-vis-* dummy units",
        )
        val navalZoneIds = built.zones.first { it.zone == UnitExhibitionGallery.Zone.NAVAL_AND_SUBMERSIBLE }.unitTypeIds
        val nautilusOrder = navalZoneIds.filter { it.startsWith("nautilusSubmarine") }
        assertEquals(
            listOf("nautilusSubmarineLand", "nautilusSubmarineSurface", "nautilusSubmarine"),
            nautilusOrder,
            "All 3 Nautilus forms must sit contiguously (Land -> Surface -> Submerged) in Zone 5",
        )

        // Verify GroundRules GID passability under client player-knowledge fog mode (water GIDs 3 & 4 passable for WATER, blocked for LAND)
        assertTrue(!GroundRules.blocked(built.map.tileSets, 4, MovementType.WATER), "Deepwater GID 4 must be passable for WATER in fog mode")
        assertTrue(GroundRules.blocked(built.map.tileSets, 4, MovementType.LAND), "Deepwater GID 4 must block LAND in fog mode")

        // Verify SandboxLoader's usedTypes filtering invariant AND client KnowledgeRules fog-of-war mode
        val usedTypes = built.scenario.units.mapTo(linkedSetOf()) { it.typeId }
        val clientFiltered = built.scenario.copy(
            unitDefinitions = built.scenario.unitDefinitions.filterKeys { it in usedTypes },
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        )
        val initRes = SimulationContext.initialize(clientFiltered)
        assertTrue(initRes is InitResult.Accepted, "Gallery failed client-equivalent initialization: $initRes")
        val ctx = initRes.context

        try {
            val initialObs = ctx.observe()
            val vision = checkNotNull(ctx.observePlayer(ctx.world, "p1").vision)
            var visibleCellCount = 0
            for (r in 0 until built.map.heightTiles) {
                for (c in 0 until built.map.widthTiles) {
                    if (vision.contains(c, r)) visibleCellCount += 1
                }
            }
            assertEquals(
                built.map.widthTiles * built.map.heightTiles,
                visibleCellCount,
                "Entire UnitExhibitionGallery map (including walls, dividers, and pedestals) must be 100% illuminated with zero fog shroud",
            )
            val initialPosByColB = initialObs.units
                .filter { it.unitId in built.columnBUnitIds }
                .associate { it.unitId to it.position }

            // Verify dual surfaced + submerged poses in Column A for submarine & amphibiousJet
            val subPoses = initialObs.units.filter { it.unitId.startsWith("gal-a-") && it.typeId == "attackSubmarine" }
            assertEquals(2, subPoses.size, "Expected surfaced + submerged Column A poses for attackSubmarine")
            assertTrue(subPoses.any { it.height >= -0.5 } && subPoses.any { it.height <= -7.5 })

            val jetPoses = initialObs.units.filter { it.unitId.startsWith("gal-a-") && it.typeId == "amphibiousJet" }
            assertEquals(2, jetPoses.size, "Expected airborne + submerged Column A poses for amphibiousJet")
            assertTrue(jetPoses.any { it.height >= 15.0 } && jetPoses.any { it.height <= -7.5 })

            var maxPatrolDispById = built.columnBUnitIds.associateWith { 0.0 }.toMutableMap()
            var totalFiredEvents = 0
            var totalDamagedTargetEvents = 0
            val targetIdSet = built.columnCTargetIds.toHashSet()

            for (step in 0L until 1200L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                for (ev in obs.events) {
                    if (ev.kind == "projectile-fired") totalFiredEvents += 1
                    if (ev.kind == "unit-damaged" && ev.unitId in targetIdSet) totalDamagedTargetEvents += 1
                }
                if (step % 30L == 0L || step == 1199L) {
                    for (u in obs.units) {
                        val p0 = initialPosByColB[u.unitId] ?: continue
                        val d = hypot(u.position.x - p0.x, u.position.y - p0.y)
                        if (d > (maxPatrolDispById[u.unitId] ?: 0.0)) {
                            maxPatrolDispById[u.unitId] = d
                        }
                    }
                }
            }

            val finalObs = ctx.observe()
            val finalById = finalObs.units.associateBy { it.unitId }

            // Every immortal target dummy must still be alive after 1,200 ticks of continuous live fire!
            val deadTargets = built.columnCTargetIds.filter { tid -> finalById[tid]?.alive != true }
            assertTrue(deadTargets.isEmpty(), "Immortal target dummies died during 1200-tick live fire: $deadTargets")

            // Every showcase specimen (including scoutBots & afterburn gunships) must still be alive & preserve its typeId
            val deadColA = built.columnAUnitIds.filter { aid -> finalById[aid]?.alive != true }
            assertTrue(deadColA.isEmpty(), "Column A static specimens died unexpectedly: $deadColA")
            assertTrue(
                finalObs.units.any { it.typeId == "aaBeamGunship_afterburn" && it.alive },
                "aaBeamGunship_afterburn must remain preserved in boosted form in gallery",
            )

            // Column B patrollers must actively traverse their patrol lane
            val nonMovingPatrollers = maxPatrolDispById.filterValues { it < 40.0 }.keys
            assertTrue(
                nonMovingPatrollers.isEmpty(),
                "Expected all Column B patrollers to move >= 40px along patrol lane, stuck=$nonMovingPatrollers",
            )

            // Column C must continuously produce live weapon fire and target hits
            assertTrue(totalFiredEvents >= 80, "Expected >= 80 projectile-fired events across 1200 ticks, got $totalFiredEvents")
            assertTrue(totalDamagedTargetEvents >= 40, "Expected >= 40 target hit events across 1200 ticks, got $totalDamagedTargetEvents")

            // Verify DiagnosticSceneProjector.stallDisplacementThreshold never exceeds physical 2s travel of giant slow units (nautilusSubmarineLand / modularSpider)
            for ((typeId, uDef) in clientFiltered.unitDefinitions) {
                if (uDef.building == null && uDef.movement.moveSpeed > 0.0) {
                    val max2sTravel = uDef.movement.moveSpeed * DiagnosticSceneProjector.DEFAULT_STALL_WINDOW_STEPS
                    if (max2sTravel >= 16.0) {
                        val dummyObs = initialObs.units.first { it.alive }
                        val thresh = DiagnosticSceneProjector.stallDisplacementThreshold(dummyObs, uDef)
                        assertTrue(
                            thresh <= max2sTravel * 0.5,
                            "Stall threshold ($thresh) for $typeId exceeded 50% of its full-speed 2s travel ($max2sTravel)",
                        )
                    }
                }
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun slender_bay_canyon_stress_passes_all_6_stations_with_zero_stalls_and_zero_hard_penetration() {
        val rawPack = loadPhaseSevenPack()
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
        val entry = checkNotNull(ScenarioCatalog.byId(SlenderBayCanyonStress.SCENE_ID))
        val scenario = entry.buildScenario(derived)

        // Verify SandboxLoader's usedTypes filtering invariant AND client KnowledgeRules fog-of-war mode
        val usedTypes = scenario.units.mapTo(linkedSetOf()) { it.typeId }
        val clientFiltered = scenario.copy(
            unitDefinitions = scenario.unitDefinitions.filterKeys { it in usedTypes },
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        )
        val initRes = SimulationContext.initialize(clientFiltered)
        assertTrue(initRes is InitResult.Accepted, "SlenderBayCanyonStress failed client-equivalent init: $initRes")
        val ctx = initRes.context

        try {
            val frames = ArrayList<Observation>(entry.defaultSteps + 1)
            entry.issueOrders(ctx)
            frames += ctx.observe()
            var kTurnReversedTicks = 0
            for (step in 0L until entry.defaultSteps.toLong()) {
                entry.onStep(ctx, step)
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                frames += obs
                val kRig = obs.units.firstOrNull { it.unitId == "s6-rig-kturn" }
                if (kRig != null && kRig.speed < -0.05) kTurnReversedTicks += 1
            }
            val seq = DiagnosticSceneProjector.projectSequence(frames, clientFiltered.unitDefinitions, gates = entry.gates)
            val errors = entry.assertOutcome(seq)
            assertTrue(errors.isEmpty(), "SlenderBayCanyonStress contract failed:\n${errors.joinToString("\n")}")
            assertTrue(kTurnReversedTicks > 0, "Expected dead-end pocket rig s6-rig-kturn to execute bounded reverse K-Turn")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun high_speed_cruise_entry_into_k_turn_does_not_burn_reversals_during_forward_zero_crossing() {
        val rawPack = loadPhaseSevenPack()
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
        val base = SlenderBayCanyonStress.buildScenario(derived)
        // Accelerate east to full forward cruise speed right up to Reef 1 (x=860, y=20..200), then redirect south-east
        // at close range (< R_min + halfHull) so the ship enters K-Turn at high forward speed and must decelerate
        // linearly through 0 without burning gearReversalsUsed before actual astern motion begins.
        val singleScenario = base.copy(
            units = listOf(
                UnitSpawn("cruise-kturn-ship", "p1", "heavyBattleship", Position(680.0, 110.0), 90.0, pacifistShowcase = true),
            ),
            unitDefinitions = base.unitDefinitions.filterKeys { it == "heavyBattleship" },
            combatContract = CombatContract(worldSeed = 12345, initialFrameCounter = -1, unitObjectIds = mapOf("cruise-kturn-ship" to 8L), nextObjectId = 9L),
        )
        val init = SimulationContext.initialize(singleScenario) as InitResult.Accepted
        val ctx = init.context
        try {
            check(ctx.submit(MoveAction("sprint-east", "p1", "cruise-kturn-ship", Position(850.0, 110.0), ctx.world)) is ActionResult.Accepted)
            var peakForwardSpeed = 0.0
            var sawReverse = false
            var redirected = false
            for (step in 0L until 1000L) {
                val obsBefore = ctx.observe().units.single()
                if (!redirected && obsBefore.position.x >= 798.0) {
                    redirected = true
                    check(ctx.submit(MoveAction("go-around", "p1", "cruise-kturn-ship", Position(980.0, 280.0), ctx.world)) is ActionResult.Accepted)
                }
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                val u = obs.units.single()
                if (u.speed > peakForwardSpeed) peakForwardSpeed = u.speed
                if (redirected && u.speed < -0.05) sawReverse = true
            }
            val end = ctx.observe().units.single()
            assertTrue(redirected && peakForwardSpeed > 0.70, "Expected ship to reach high cruise speed before K-Turn, got $peakForwardSpeed")
            assertTrue(sawReverse, "Expected ship to transition cleanly through 0 into astern K-Turn")
            assertTrue(hypot(end.position.x - 980.0, end.position.y - 280.0) <= 32.0, "Expected ship to clear reef and arrive, got ${end.position}")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun k_turn_reversal_refunds_are_strictly_bounded_under_angled_terrain_and_static_astern_blockers() {
        val rawPack = loadPhaseSevenPack()
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(rawPack)
        val base = SlenderBayCanyonStress.buildScenario(derived)

        // Case A: Static friendly unit parked tight astern of s6-rig-kturn inside dead-end pocket.
        // Dynamic refunds are capped at MAX_K_TURN_DYNAMIC_REFUNDS (2), so total reverse entries <= 4 (never infinite ping-pong).
        val staticAsternScenario = base.copy(
            units = listOf(
                UnitSpawn("trapped-rig", "p1", "slow_heavy", Position(126.0, 1110.0), 270.0, pacifistShowcase = true),
                UnitSpawn("static-astern", "p1", "slow_heavy", Position(170.0, 1110.0), 270.0, pacifistShowcase = true, exhibitionHoldPosition = true),
            ),
            unitDefinitions = base.unitDefinitions.filterKeys { it == "slow_heavy" },
            combatContract = CombatContract(worldSeed = 12345, initialFrameCounter = -1, unitObjectIds = mapOf("trapped-rig" to 8L, "static-astern" to 9L), nextObjectId = 10L),
        )
        val initA = SimulationContext.initialize(staticAsternScenario) as InitResult.Accepted
        val ctxA = initA.context
        try {
            check(ctxA.submit(MoveAction("escape-east", "p1", "trapped-rig", Position(520.0, 1110.0), ctxA.world)) is ActionResult.Accepted)
            var reverseEntriesA = 0
            var wasRevA = false
            var lateReverseTicksA = 0
            for (step in 0L until 900L) {
                val obs = ctxA.advance(Step(step, 1.0, "sim-tick"))
                val u = obs.units.first { it.unitId == "trapped-rig" }
                val isRev = u.speed < -1e-4 || u.mechPose?.reversing == true
                if (isRev && !wasRevA) reverseEntriesA += 1
                wasRevA = isRev
                if (step >= 500L && isRev) lateReverseTicksA += 1
            }
            assertTrue(reverseEntriesA <= 4, "Expected bounded K-Turn reverse entries <= 4 against static astern unit, got $reverseEntriesA")
            assertEquals(0, lateReverseTicksA, "Expected zero late ping-pong reversing after refund quota exhausted")
        } finally {
            ctxA.close()
        }

        // Case B: Sealed tight terrain pocket blocking both bow and stern — terrain contact must NEVER refund gearReversalsUsed (<= 2 entries).
        val w = 24
        val h = 20
        val landBlocked = BooleanArray(w * h) { true }
        for (r in 8..10) for (c in 8..11) landBlocked[r * w + c] = false // 80px x 60px sealed box for 42x18 rig
        val pocketGrid = com.rustedwarfare.reforge.core.content.BlockingGrid(w, h, landBlocked)
        val pocketMap = com.rustedwarfare.reforge.core.content.MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = base.map.tileSets,
            groundGids = IntArray(w * h) { if (landBlocked[it]) 5 else 1 },
            blocking = pocketGrid,
            visualLayers = listOf(com.rustedwarfare.reforge.core.content.MapVisualLayer("Ground", com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND, IntArray(w * h) { 1 })),
            waterBlockingOverride = com.rustedwarfare.reforge.core.content.BlockingGrid(w, h, BooleanArray(w * h) { true }),
            hoverBlockingOverride = pocketGrid,
            overCliffBlockingOverride = pocketGrid,
            overCliffWaterBlockingOverride = pocketGrid,
            waterCellsOverride = BooleanArray(w * h),
            nativeLiquidCellsOverride = BooleanArray(w * h),
        )
        val terrainPocketScenario = staticAsternScenario.copy(
            map = pocketMap,
            units = listOf(
                UnitSpawn("pocket-rig", "p1", "slow_heavy", Position(196.0, 190.0), 235.0, pacifistShowcase = true),
            ),
            combatContract = CombatContract(worldSeed = 12345, initialFrameCounter = -1, unitObjectIds = mapOf("pocket-rig" to 8L), nextObjectId = 9L),
        )
        val initB = SimulationContext.initialize(terrainPocketScenario) as InitResult.Accepted
        val ctxB = initB.context
        try {
            check(ctxB.submit(MoveAction("turn-in-box", "p1", "pocket-rig", Position(228.0, 208.0), ctxB.world)) is ActionResult.Accepted)
            var reverseEntriesB = 0
            var wasRevB = false
            for (step in 0L until 600L) {
                val obs = ctxB.advance(Step(step, 1.0, "sim-tick"))
                val u = obs.units.single()
                val isRev = u.speed < -1e-4 || u.mechPose?.reversing == true
                if (isRev && !wasRevB) reverseEntriesB += 1
                wasRevB = isRev
            }
            assertTrue(reverseEntriesB <= 2, "Expected <= 2 terrain-blocked K-Turn reverse entries (0 terrain refunds), got $reverseEntriesB")
        } finally {
            ctxB.close()
        }
    }
}
