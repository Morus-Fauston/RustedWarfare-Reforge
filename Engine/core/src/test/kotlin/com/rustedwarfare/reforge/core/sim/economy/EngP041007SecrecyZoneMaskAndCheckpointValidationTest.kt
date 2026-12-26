package com.rustedwarfare.reforge.core.sim.economy

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class EngP041007SecrecyZoneMaskAndCheckpointValidationTest {
    @TempDir lateinit var tempDir: Path

    private val corePack: LoadedContentPack by lazy {
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
    }

    private fun openMap(
        w: Int = 80,
        h: Int = 60,
        poolTiles: List<Pair<Int, Int>> = emptyList(),
        mapObjects: List<MapObjectDefinition> = emptyList(),
        initialZoneNames: List<String> = emptyList(),
        disableStrategicAi: Boolean = true,
    ): MapDefinition {
        val total = w * h
        val pools = BooleanArray(total)
        for ((col, row) in poolTiles) {
            if (col in 0 until w && row in 0 until h) pools[row * w + col] = true
        }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(w, h, BooleanArray(total)),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(total) { true }),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            resourcePoolsOverride = pools,
            mapProperties = if (disableStrategicAi) mapOf("disableAi" to "true") else emptyMap(),
            mapObjects = mapObjects,
            initialZoneNames = initialZoneNames,
        )
    }

    private fun assertPlayerObservationsFieldEqual(a: PlayerObservation, b: PlayerObservation, msg: String) {
        assertEquals(a.sampleId, b.sampleId, "$msg: sampleId")
        assertEquals(a.worldId, b.worldId, "$msg: worldId")
        assertEquals(a.scenarioId, b.scenarioId, "$msg: scenarioId")
        assertEquals(a.playerId, b.playerId, "$msg: playerId")
        assertEquals(a.stepIndex, b.stepIndex, "$msg: stepIndex")
        assertEquals(a.simulationTime, b.simulationTime, "$msg: simulationTime")
        assertEquals(a.vision == null, b.vision == null, "$msg: hasVision")
        assertEquals(a.vision?.epoch, b.vision?.epoch, "$msg: vision.epoch")
        assertEquals(a.knowledge == null, b.knowledge == null, "$msg: hasKnowledge")
        assertEquals(a.knowledge?.revision, b.knowledge?.revision, "$msg: knowledge.revision")
        assertEquals(a.knowledge?.terrainRevision, b.knowledge?.terrainRevision, "$msg: knowledge.terrainRevision")
        assertEquals(a.units, b.units, "$msg: units")
        assertEquals(a.events, b.events, "$msg: events")
        assertEquals(a.actionResults, b.actionResults, "$msg: actionResults")
        assertEquals(a.projectiles, b.projectiles, "$msg: projectiles")
        assertEquals(a.projectileEvents, b.projectileEvents, "$msg: projectileEvents")
        assertEquals(a.balance, b.balance, "$msg: balance")
        assertEquals(a.credits, b.credits, "$msg: credits")
        assertEquals(a.factoryQueues, b.factoryQueues, "$msg: factoryQueues")
        assertEquals(a.upgradeQueues, b.upgradeQueues, "$msg: upgradeQueues")
        assertEquals(a.weapons, b.weapons, "$msg: weapons")
        assertEquals(a.matchOutcome, b.matchOutcome, "$msg: matchOutcome")
        assertEquals(a.knownResourcePoolCells(), b.knownResourcePoolCells(), "$msg: knownResourcePoolCells")
        assertEquals(a.constructionBlueprints, b.constructionBlueprints, "$msg: constructionBlueprints")
        assertEquals(a.destroyedBuildings, b.destroyedBuildings, "$msg: destroyedBuildings")
        assertEquals(a.fogBuildingGhosts, b.fogBuildingGhosts, "$msg: fogBuildingGhosts")
        assertEquals(a.cohortMissions, b.cohortMissions, "$msg: cohortMissions")
        assertEquals(a.cohortMissionEvents, b.cohortMissionEvents, "$msg: cohortMissionEvents")
        assertEquals(a.subWorldId, b.subWorldId, "$msg: subWorldId")
        assertEquals(a.playableZone, b.playableZone, "$msg: playableZone")
        assertEquals(a.tileDeltaRevision, b.tileDeltaRevision, "$msg: tileDeltaRevision")
        assertEquals(a.tileDeltas, b.tileDeltas, "$msg: tileDeltas")
        assertEquals(a.authoritativeMessages, b.authoritativeMessages, "$msg: authoritativeMessages")
        assertEquals(a.objectives, b.objectives, "$msg: objectives")
        assertEquals(a.alliedPlayerIds, b.alliedPlayerIds, "$msg: alliedPlayerIds")
        assertEquals(a.forbiddenBuildTypes, b.forbiddenBuildTypes, "$msg: forbiddenBuildTypes")
        assertEquals(a.worldTexts, b.worldTexts, "$msg: worldTexts")
        assertEquals(a.screenTexts, b.screenTexts, "$msg: screenTexts")
        for (row in 0 until a.mapHeightTiles) {
            for (col in 0 until a.mapWidthTiles) {
                assertEquals(a.vision?.contains(col, row), b.vision?.contains(col, row), "$msg: vision($col,$row)")
                assertEquals(a.isCellKnown(col, row), b.isCellKnown(col, row), "$msg: isCellKnown($col,$row)")
                assertEquals(
                    a.hasKnownAuthorizedBuildingCell(col, row),
                    b.hasKnownAuthorizedBuildingCell(col, row),
                    "$msg: hasKnownAuthorizedBuildingCell($col,$row)",
                )
            }
        }
    }

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        withFog: Boolean,
        winMode: MatchWinMode = MatchWinMode.STANDARD,
        subWorlds: List<ScenarioSubWorld> = emptyList(),
    ): Scenario {
        val defs = corePack.units
        val objectIds = units.sortedBy { it.unitId }.mapIndexed { idx, u -> u.unitId to (idx + 10L) }.toMap()
        return Scenario(
            scenarioId = id,
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
            automaticVision = if (withFog) {
                KnowledgeRules(
                    retention = TerrainRetention.MEMORY,
                    pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                    shareAlliedVision = true,
                )
            } else null,
            combatContract = CombatContract(
                worldSeed = 41007,
                initialFrameCounter = -1,
                unitObjectIds = objectIds,
                nextObjectId = objectIds.size + 50L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 8_000L }),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(defs).associateWith {
                    defs.getValue(it).construction?.price ?: defs.getValue(it).build?.price ?: 500L
                },
            ),
            matchRulesContract = MatchRulesContract(winMode = winMode, incomeMultiplier = 1.0f),
            subWorlds = subWorlds,
        )
    }

    @Test
    fun midMatchFogPlayerObservationsAreIndistinguishableAcrossHiddenEnemyEconomyAndIncomeQueryEnforcesSeatAuth() {
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "blue"),
            Player("p2", PlayerControl.AI, "blue"),
            Player("p3", PlayerControl.AI, "red"),
            Player("p4", PlayerControl.AI, "red"),
        )
        val poolTiles = listOf(64 to 10, 64 to 14)
        val map = openMap(80, 60, poolTiles = poolTiles)
        val ccAnchor = corePack.units.getValue("commandCenter").building?.anchor
        val facAnchor = corePack.units.getValue("landFactory").building?.anchor
        val extAnchor = corePack.units.getValue("extractorT1").building?.anchor
        val baseSpawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", ConstructionPlacement.snap(Position(160.0, 200.0), ccAnchor), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", ConstructionPlacement.snap(Position(160.0, 420.0), ccAnchor), 0.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", ConstructionPlacement.snap(Position(1360.0, 200.0), ccAnchor), 180.0),
            UnitSpawn("p3-fac", "p3", "landFactory", ConstructionPlacement.snap(Position(1360.0, 320.0), facAnchor), 180.0),
            UnitSpawn("p3-b1", "p3", "builder", Position(1310.0, 200.0), 180.0),
            UnitSpawn("p4-cc", "p4", "commandCenter", ConstructionPlacement.snap(Position(1360.0, 900.0), ccAnchor), 180.0),
        )
        val sceneIdle = buildScenario("p041-007-secrecy", map, players, baseSpawns, withFog = true)
        val sceneActive = buildScenario("p041-007-secrecy", map, players, baseSpawns, withFog = true)

        val ctxIdle = (SimulationContext.initialize(sceneIdle) as InitResult.Accepted).context
        val ctxActive = (SimulationContext.initialize(sceneActive) as InitResult.Accepted).context
        try {
            // Verify PlayerMatchStats JVM constructor signature remains strictly 10 parameters for :Engine:research compatibility
            val expectedParamTypes = listOf(
                String::class.java,
                String::class.java,
                MatchPlayerStatus::class.java,
                MatchEliminationReason::class.java,
                Long::class.javaObjectType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
            )
            assertTrue(
                PlayerMatchStats::class.java.declaredConstructors.any { it.parameterTypes.toList() == expectedParamTypes },
                "PlayerMatchStats canonical 10-arg constructor must remain binary-compatible",
            )

            ctxIdle.advance(Step(0L, 1.0, "sim-tick"))
            ctxActive.advance(Step(0L, 1.0, "sim-tick"))

            // In Match B (ctxActive), enemy p3 produces tanks and builds an extractor on its known pool inside p1's black fog!
            assertIs<ActionResult.Accepted>(
                ctxActive.submit(ProduceAction("p3-prod-1", "p3", "p3-fac", "c_tank", "%032x".format(1), ctxActive.world)),
            )
            val extPos = ConstructionPlacement.snap(Position(64 * 20.0 + 10.0, 10 * 20.0 + 10.0), extAnchor)
            assertIs<ActionResult.Accepted>(
                ctxActive.submit(
                    BuildAction("p3-build-ext", "p3", "p3-b1", "extractorT1", extPos, "%032x".format(2), ctxActive.world),
                ),
            )

            for (s in 1L..1200L) {
                ctxIdle.advance(Step(s, 1.0, "sim-tick"))
                ctxActive.advance(Step(s, 1.0, "sim-tick"))
            }

            // Confirm host authoritative observation ACTUALLY differs (p3 produced unit, constructed extractor, earned more income)
            val hostActiveP3 = assertNotNull(ctxActive.observe().matchOutcome).playerStats.single { it.playerId == "p3" }
            val hostIdleP3 = assertNotNull(ctxIdle.observe().matchOutcome).playerStats.single { it.playerId == "p3" }
            assertTrue(hostActiveP3.unitsProduced > hostIdleP3.unitsProduced, "p3 must have produced hidden unit in Match B")
            assertTrue(hostActiveP3.buildingsConstructed > hostIdleP3.buildingsConstructed, "p3 must have built hidden extractor in Match B")
            assertTrue(hostActiveP3.totalIncomeCredits > hostIdleP3.totalIncomeCredits, "p3 must have higher hidden income in Match B")

            // 1) Normal ongoing fog observation for p1 MUST be 100% field-for-field equal across Match A and Match B!
            val p1Idle = ctxIdle.observePlayer(ctxIdle.world, "p1")
            val p1Active = ctxActive.observePlayer(ctxActive.world, "p1")
            assertPlayerObservationsFieldEqual(p1Idle, p1Active, "Ongoing fog PlayerObservation must be 100% indistinguishable")
            assertTrue(ctxActive.observeMatchTimelineSeries(ctxActive.world).samples.isEmpty())

            // 2) Direct AI seat observation (observeAiSeatDirectly for allied AI p2) must ALSO redact enemy hidden stats!
            val baseIdle = ctxIdle.currentStepState.publication.baseline()
            val (reclIdle, _) = ctxIdle.observations.buildUnitVisibilityMetadata()
            val aiIdle = ctxIdle.observations.observeAiSeatDirectly(ctxIdle.world, sceneIdle, "p2", baseIdle, reclIdle)
            val baseAct = ctxActive.currentStepState.publication.baseline()
            val (reclAct, _) = ctxActive.observations.buildUnitVisibilityMetadata()
            val aiActive = ctxActive.observations.observeAiSeatDirectly(ctxActive.world, sceneActive, "p2", baseAct, reclAct)
            assertPlayerObservationsFieldEqual(aiIdle, aiActive, "Direct AI fog observation for p2 must not leak p3 hidden stats")

            // 3) Cross-seat / non-LOCAL observePlayerIncomePerSecond MUST throw IllegalStateException in ongoing fog human match,
            //    while p1 querying its own income succeeds!
            assertTrue(ctxActive.observePlayerIncomePerSecond(ctxActive.world, "p1", viewerPlayerId = "p1") > 0.0)
            assertFailsWith<IllegalStateException> {
                ctxActive.observePlayerIncomePerSecond(ctxActive.world, "p3")
            }
            assertFailsWith<IllegalStateException> {
                ctxActive.observePlayerIncomePerSecond(ctxActive.world, "p3", viewerPlayerId = "p1")
            }
            assertFailsWith<IllegalStateException> {
                ctxActive.observePlayerIncomePerSecond(ctxActive.world, "p2", viewerPlayerId = "p1")
            }

            // 4) Public elimination announcement preserved while match remains ONGOING after local p1 surrenders (2v2 mid-match eliminated):
            assertIs<ActionResult.Accepted>(ctxIdle.submit(SurrenderAction("p4-surr", "p4", ctxIdle.world)))
            assertIs<ActionResult.Accepted>(ctxActive.submit(SurrenderAction("p4-surr", "p4", ctxActive.world)))
            assertIs<ActionResult.Accepted>(ctxIdle.submit(SurrenderAction("p1-surr", "p1", ctxIdle.world)))
            assertIs<ActionResult.Accepted>(ctxActive.submit(SurrenderAction("p1-surr", "p1", ctxActive.world)))
            ctxIdle.advance(Step(1201L, 1.0, "sim-tick"))
            ctxActive.advance(Step(1201L, 1.0, "sim-tick"))

            val p1ElimIdle = ctxIdle.observePlayer(ctxIdle.world, "p1")
            val p1ElimActive = ctxActive.observePlayer(ctxActive.world, "p1")
            assertEquals(MatchOutcomeKind.ONGOING, p1ElimActive.matchOutcome?.kind)
            assertEquals(MatchPlayerStatus.ELIMINATED, p1ElimActive.matchOutcome?.statusOf("p1"))
            assertEquals(MatchPlayerStatus.ELIMINATED, p1ElimActive.matchOutcome?.statusOf("p4"))
            assertEquals(MatchEliminationReason.SURRENDERED, p1ElimActive.matchOutcome?.playerStats?.single { it.playerId == "p4" }?.eliminationReason)
            assertPlayerObservationsFieldEqual(p1ElimIdle, p1ElimActive, "Mid-match eliminated local player in ongoing 2v2 must see zero enemy stat leak")

            // 5) Once match finishes (p3 surrenders -> blue wins), full unredacted stats and income query immediately unlock!
            assertIs<ActionResult.Accepted>(ctxActive.submit(SurrenderAction("p3-surr", "p3", ctxActive.world)))
            val p1Finished = ctxActive.observePlayer(ctxActive.world, "p1")
            val finOutcome = assertNotNull(p1Finished.matchOutcome)
            assertTrue(finOutcome.isFinished)
            val endP3 = finOutcome.playerStats.single { it.playerId == "p3" }
            assertEquals(hostActiveP3.unitsProduced, endP3.unitsProduced)
            assertEquals(hostActiveP3.buildingsConstructed, endP3.buildingsConstructed)
            assertEquals(hostActiveP3.totalIncomeCredits, endP3.totalIncomeCredits, 1e-6)
            assertTrue(ctxActive.observePlayerIncomePerSecond(ctxActive.world, "p2", viewerPlayerId = "p1") > 0.0)
        } finally {
            ctxIdle.close()
            ctxActive.close()
        }
    }

    @Test
    fun dynamicZoneUnlockAndLockUseRuntimePlayableZoneMaskAcrossLiveSaveRestoreAndReplay() {
        val zoneWest = MapObjectDefinition(
            uid = 1,
            name = "zone_west",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(x = 0.0, y = 0.0, width = 600.0, height = 600.0),
        )
        val zoneEast = MapObjectDefinition(
            uid = 2,
            name = "zone_east",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(x = 600.0, y = 0.0, width = 600.0, height = 600.0),
        )
        val map = openMap(
            w = 60,
            h = 30,
            mapObjects = listOf(zoneWest, zoneEast),
            initialZoneNames = listOf("zone_west"),
        )
        val players = listOf(
            Player("p1", PlayerControl.AI, "alpha"),
            Player("p2", PlayerControl.AI, "beta"),
        )
        val ccAnchor = corePack.units.getValue("commandCenter").building?.anchor
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", ConstructionPlacement.snap(Position(160.0, 300.0), ccAnchor), 0.0),
            UnitSpawn("p2-west-cc", "p2", "commandCenter", ConstructionPlacement.snap(Position(420.0, 300.0), ccAnchor), 180.0),
            // Dormant garrison in locked zone_east (x >= 600): 1 HQ + 2 tanks
            UnitSpawn("p2-east-cc", "p2", "commandCenter", ConstructionPlacement.snap(Position(860.0, 300.0), ccAnchor), 180.0),
            UnitSpawn("p2-east-t1", "p2", "c_tank", Position(760.0, 220.0), 180.0),
            UnitSpawn("p2-east-t2", "p2", "c_tank", Position(760.0, 380.0), 180.0),
        )
        val scene = buildScenario("p041-007-zone-mask", map, players, spawns, withFog = false)
        val costTable = UnitCumulativeCostTable.build(corePack.units)
        val ccCost = costTable.costOf("commandCenter")
        val tankCost = costTable.costOf("c_tank")

        val id = ReplayIdentity("v0.11.22", "a".repeat(64), scene.scenarioId)
        val saves = MatchSaveRepository(tempDir)
        val saveHeader = SaveSlotHeader(
            "slot-1", SaveMatchMode.SKIRMISH, scene.scenarioId, "Zone",
            350L, 350.0 / 60.0, "1", 1_800_000_000_000L, "v0.11.22", "a".repeat(64), listOf("base"),
        )
        val saveRules = SaveRequirements(saveHeader.engineVersion, saveHeader.contentDigestSha256) { it == saveHeader.mapId }

        lateinit var tape: com.rustedwarfare.reforge.core.sim.replay.ReplayTape
        val straightSeries = OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val ctx = host.context
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 77L)
            // Step 0: zone_east locked -> only p2-west-cc (1 unit, ccCost) is active!
            host.advance(Step(0L, 1.0, "sim-tick"), false)
            rec.committed()
            for (s in 1L..99L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            // Unlock zone_east at step 100 before step 300 sample!
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/zone unlock @zone_east")).status,
            )
            for (s in 100L..350L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            saves.save(saveHeader) { writeWorld(ctx, host = host) }
            for (s in 351L..399L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            // Re-lock zone_east at step 400 before step 600 sample!
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/zone lock @zone_east")).status,
            )
            for (s in 400L..600L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            tape = rec.snapshot()
            ctx.observeMatchTimelineSeries(ctx.world)
        }

        val p2At0 = straightSeries.samples[0].players.single { it.playerId == "p2" }
        val p2At300 = straightSeries.samples[1].players.single { it.playerId == "p2" }
        val p2At600 = straightSeries.samples[2].players.single { it.playerId == "p2" }
        assertEquals(1, p2At0.unitCount, "Locked zone_east garrison must be excluded at step 0")
        assertEquals(ccCost, p2At0.armyValueCredits)
        assertEquals(4, p2At300.unitCount, "Unlocked zone_east garrison (1 HQ + 2 tanks) must be counted at step 300")
        assertEquals(2L * ccCost + 2L * tankCost, p2At300.armyValueCredits)
        assertEquals(1, p2At600.unitCount, "Re-locked zone_east garrison must be excluded again at step 600")
        assertEquals(ccCost, p2At600.armyValueCredits)

        // Restore from step 350 checkpoint, execute same /zone lock at step 400, verify step 600 matches straight run!
        val restored = assertNotNull(saves.load("slot-1", saveRules) { readWorld(scene.map, scene.unitDefinitions) }.value)
        val restoredHost = assertNotNull(restored.host)
        val restoredSeries = try {
            for (s in 351L..399L) restoredHost.advance(Step(s, 1.0, "sim-tick"), false)
            assertEquals(
                SandboxCommandStatus.QUEUED,
                restoredHost.submit(SandboxCommandRequest(2L, restoredHost.context.world, restoredHost.generation, "/zone lock @zone_east")).status,
            )
            for (s in 400L..600L) restoredHost.advance(Step(s, 1.0, "sim-tick"), false)
            restoredHost.context.observeMatchTimelineSeries(restoredHost.context.world)
        } finally {
            restoredHost.close()
        }
        assertEquals(straightSeries, restoredSeries)

        // Replay with hot-anchor capture at step 300 and rewind must also match straightSeries!
        ReplayDriver(tape, scene.map, scene.unitDefinitions).use { driver ->
            var anchor300: com.rustedwarfare.reforge.core.sim.replay.ReplayHotAnchor? = null
            while (!driver.ended) {
                driver.advance(false)
                if (driver.currentStep == 300L) anchor300 = driver.captureHotAnchor()
            }
            assertEquals(straightSeries, driver.host.context.observeMatchTimelineSeries(driver.host.context.world))
            driver.reopenAt(600L, listOf(assertNotNull(anchor300))).use { rewound ->
                assertEquals(straightSeries, rewound.host.context.observeMatchTimelineSeries(rewound.host.context.world))
            }
        }
    }

    @Test
    fun rwresaveV3RejectsMissingTimelineFutureSampleStepsIllegalSeatsAndInconsistentFinishFlags() {
        val players = listOf(
            Player("p1", PlayerControl.AI, "alpha"),
            Player("p2", PlayerControl.AI, "beta"),
            Player(NeutralSeats.HOSTILE_ID, PlayerControl.AI, "neutral"),
        )
        val ccAnchor = corePack.units.getValue("commandCenter").building?.anchor
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", ConstructionPlacement.snap(Position(160.0, 200.0), ccAnchor), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", ConstructionPlacement.snap(Position(900.0, 200.0), ccAnchor), 180.0),
            UnitSpawn("neu-t", NeutralSeats.HOSTILE_ID, "c_tank", Position(500.0, 200.0), 0.0),
        )
        val scene = buildScenario("p041-007-bad-saves", openMap(60, 30), players, spawns, withFog = false)
        val saves = MatchSaveRepository(tempDir)
        val header = SaveSlotHeader(
            "slot-2", SaveMatchMode.SKIRMISH, scene.scenarioId, "SemanticCheck",
            350L, 350.0 / 60.0, "1", 1_800_000_000_000L, "v0.11.22", "b".repeat(64), listOf("base"),
        )
        val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == header.mapId }

        val ctx = (SimulationContext.initialize(scene) as InitResult.Accepted).context
        try {
            for (s in 0L..350L) ctx.advance(Step(s, 1.0, "sim-tick"))
            val origTracker = assertNotNull(ctx.currentStepState.matchTimeline)

            fun assertSaveRejected(label: String, mutated: PostMatchTimelineTracker?) {
                saves.delete("slot-2")
                ctx.currentStepState.matchTimeline = mutated
                try {
                    saves.save(header) { writeWorld(ctx) }
                } finally {
                    ctx.currentStepState.matchTimeline = origTracker
                }
                // Outer checksum MUST be valid (scan reports COMPATIBLE), while semantic decode MUST reject as CORRUPTED!
                val scanned = saves.scan(rules).single { it.slotId == "slot-2" }
                assertEquals(SaveCompatibilityStatus.COMPATIBLE, scanned.status, "Outer checksum should remain valid for $label")
                val loadRes = saves.load("slot-2", rules) { readWorld(scene.map, scene.unitDefinitions) }
                assertEquals(SaveCompatibilityStatus.CORRUPTED, loadRes.status, "Semantic violation '$label' must be hard-rejected")
                assertNull(loadRes.value)
            }

            // 1) Missing Domain 11 timeline (null)
            assertSaveRejected("missing-domain-11", null)

            // 2) Future sample step (step 1200 > authoritative stepIndex 350)
            val futureStepTracker = origTracker.fork(null).also { t ->
                t.sampleSteps[1] = 1200L
            }
            assertSaveRejected("future-sample-step", futureStepTracker)

            // 3) Illegal / unknown participant seat ("rogue_seat" instead of "p2")
            val badSeatTracker = PostMatchTimelineTracker.restore(
                scenario = scene,
                participantIds = arrayOf("p1", "rogue_seat"),
                cumulativeIncomeCredits = origTracker.cumulativeIncomeCredits.copyOf(),
                cumulativeKillValueCredits = origTracker.cumulativeKillValueCredits.copyOf(),
                eliminatedAtStep = origTracker.eliminatedAtStep.copyOf(),
                sampleCount = origTracker.sampleCount,
                sampleSteps = origTracker.sampleSteps.copyOf(),
                sampleTimes = origTracker.sampleTimes.copyOf(),
                incomeSeries = origTracker.incomeSeries.copyOf(),
                armyValueSeries = origTracker.armyValueSeries.copyOf(),
                killValueSeries = origTracker.killValueSeries.copyOf(),
                unitCountSeries = origTracker.unitCountSeries.copyOf(),
                finalSampleRecorded = false,
            )
            assertSaveRejected("illegal-participant-seat", badSeatTracker)

            // 4) Out-of-bounds eliminatedAtStep (999 > authoritative stepIndex 350)
            val oobElimTracker = origTracker.fork(null).also { t ->
                t.eliminatedAtStep[0] = 999L
            }
            assertSaveRejected("oob-eliminated-step", oobElimTracker)

            // 5) Ongoing match claiming finalSampleRecorded == true
            val fakeFinalTracker = origTracker.fork(null).also { t ->
                t.finalSampleRecorded = true
            }
            assertSaveRejected("ongoing-marked-final-recorded", fakeFinalTracker)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun exactEliminationBreakpointPersistsAcrossRwresaveV3AndFreezesPostEliminationTotals() {
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-a"),
            Player("p2", PlayerControl.AI, "team-a"),
            Player("p3", PlayerControl.AI, "team-b"),
        )
        val ccAnchor = corePack.units.getValue("commandCenter").building?.anchor
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", ConstructionPlacement.snap(Position(160.0, 200.0), ccAnchor), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", ConstructionPlacement.snap(Position(160.0, 420.0), ccAnchor), 0.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", ConstructionPlacement.snap(Position(1100.0, 200.0), ccAnchor), 180.0),
            UnitSpawn("neu-h", NeutralSeats.HOSTILE_ID, "c_tank", Position(600.0, 200.0), 0.0),
        )
        val scene = buildScenario("p041-007-elim-bp", openMap(64, 32), players, spawns, withFog = false)
        val tankCost = UnitCumulativeCostTable.build(corePack.units).costOf("c_tank")
        val saves = MatchSaveRepository(tempDir)
        val header = SaveSlotHeader(
            "slot-3", SaveMatchMode.SKIRMISH, scene.scenarioId, "ElimBp",
            450L, 450.0 / 60.0, "1", 1_800_000_000_000L, "v0.11.22", "c".repeat(64), listOf("base"),
        )
        val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == header.mapId }

        lateinit var bpAt320: PlayerEliminationBreakpoint
        OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val ctx = host.context
            for (s in 0L..309L) host.advance(Step(s, 1.0, "sim-tick"), false)
            // At step 310 (after step 300 sample, before step 320 elimination), p1 earns +750 credits and kills hostile tank!
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/credits p1 +750")).status,
            )
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/damage neu-h 99999 source=p1")).status,
            )
            for (s in 310L..320L) host.advance(Step(s, 1.0, "sim-tick"), false)
            // Eliminate p1 at non-300-multiple step 320 while match stays ongoing (p2 vs p3)
            assertIs<ActionResult.Accepted>(ctx.submit(SurrenderAction("surr-p1", "p1", ctx.world)))
            val midSeries = ctx.observeMatchTimelineSeries(ctx.world)
            bpAt320 = assertNotNull(midSeries.eliminationBreakpoints["p1"])
            assertEquals(320L, bpAt320.stepIndex)
            assertEquals(tankCost, bpAt320.killValueCredits)
            val incomeAt300 = midSeries.samples.last().players.single { it.playerId == "p1" }.totalIncomeCredits
            assertTrue(bpAt320.totalIncomeCredits >= incomeAt300 + 750L, "Elimination breakpoint must capture exact step-320 income")

            for (s in 321L..450L) host.advance(Step(s, 1.0, "sim-tick"), false)
            saves.save(header) { writeWorld(ctx, host = host) }
        }

        val restored = assertNotNull(saves.load("slot-3", rules) { readWorld(scene.map, scene.unitDefinitions) }.value)
        val rHost = assertNotNull(restored.host)
        val finalSeries = try {
            for (s in 451L..620L) rHost.advance(Step(s, 1.0, "sim-tick"), false)
            assertIs<ActionResult.Accepted>(rHost.context.submit(SurrenderAction("surr-p3", "p3", rHost.context.world)))
            rHost.context.observeMatchTimelineSeries(rHost.context.world)
        } finally {
            rHost.close()
        }
        assertEquals(bpAt320, finalSeries.eliminationBreakpoints["p1"])
        val p1At600 = finalSeries.samples.first { it.stepIndex == 600L }.players.single { it.playerId == "p1" }
        val p1At620 = finalSeries.samples.first { it.stepIndex == 620L }.players.single { it.playerId == "p1" }
        assertEquals(0, p1At600.unitCount)
        assertEquals(0L, p1At600.armyValueCredits)
        assertEquals(bpAt320.totalIncomeCredits, p1At600.totalIncomeCredits)
        assertEquals(bpAt320.killValueCredits, p1At600.killValueCredits)
        assertEquals(p1At600, p1At620)
    }

    @Test
    fun teamEliminatedSeatFollowedByScriptOutcomeVictoryOrDefeatSavesRestoresAndRewindsCleanly() {
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-a"),
            Player("p2", PlayerControl.AI, "team-a"),
            Player("p3", PlayerControl.AI, "team-b"),
            Player("p4", PlayerControl.AI, "team-b"),
        )
        val ccAnchor = corePack.units.getValue("commandCenter").building?.anchor
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", ConstructionPlacement.snap(Position(160.0, 200.0), ccAnchor), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", ConstructionPlacement.snap(Position(160.0, 420.0), ccAnchor), 0.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", ConstructionPlacement.snap(Position(1100.0, 200.0), ccAnchor), 180.0),
            UnitSpawn("p4-cc", "p4", "commandCenter", ConstructionPlacement.snap(Position(1100.0, 420.0), ccAnchor), 180.0),
        )
        val scene = buildScenario("p041-007-outcome-after-elim", openMap(64, 32), players, spawns, withFog = false)
        val saves = MatchSaveRepository(tempDir)
        val id = ReplayIdentity("v0.11.22", "d".repeat(64), scene.scenarioId)

        // Sub-case A: p1 eliminated at step 320, then /outcome victory p2 at step 500 -> p1 stays ELIMINATED@320 & in winningPlayerIds!
        val headerVic = SaveSlotHeader(
            "slot-4", SaveMatchMode.SKIRMISH, scene.scenarioId, "OutcomeVic",
            910L, 910.0 / 60.0, "1", 1_800_000_000_000L, "v0.11.22", "d".repeat(64), listOf("base"),
        )
        val rulesVic = SaveRequirements(headerVic.engineVersion, headerVic.contentDigestSha256) { it == headerVic.mapId }
        lateinit var vicTape: com.rustedwarfare.reforge.core.sim.replay.ReplayTape
        OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val ctx = host.context
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 88L)
            for (s in 0L..320L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            assertIs<ActionResult.Accepted>(ctx.submit(SurrenderAction("surr-p1", "p1", ctx.world)))
            for (s in 321L..499L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/outcome victory p2")).status,
            )
            host.advance(Step(500L, 1.0, "sim-tick"), false)
            rec.committed()
            // Duplicate /outcome after match already finished must be rejected without mutating eliminatedAtStep!
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/outcome defeat p2")).status,
            )
            for (s in 501L..910L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            val outcome = assertNotNull(ctx.observe().matchOutcome)
            assertEquals(MatchOutcomeKind.TEAM_VICTORY, outcome.kind)
            assertTrue("p1" in outcome.winningPlayerIds && "p2" in outcome.winningPlayerIds)
            val p1Stats = outcome.playerStats.single { it.playerId == "p1" }
            assertEquals(MatchPlayerStatus.ELIMINATED, p1Stats.status)
            assertEquals(320L, p1Stats.eliminatedAtStep)
            saves.save(headerVic) { writeWorld(ctx, host = host) }
            vicTape = rec.snapshot()
        }
        val restoredVic = assertNotNull(saves.load("slot-4", rulesVic) { readWorld(scene.map, scene.unitDefinitions) }.value)
        try {
            assertEquals(320L, restoredVic.context.observeMatchTimelineSeries(restoredVic.context.world).eliminatedAtSteps["p1"])
        } finally {
            restoredVic.context.close()
        }
        ReplayDriver(vicTape, scene.map, scene.unitDefinitions).use { driver ->
            var anchor900: com.rustedwarfare.reforge.core.sim.replay.ReplayHotAnchor? = null
            while (!driver.ended) {
                driver.advance(false)
                if (driver.currentStep == 900L) anchor900 = driver.captureHotAnchor()
            }
            driver.reopenAt(910L, listOf(assertNotNull(anchor900))).use { rewound ->
                assertEquals(320L, rewound.host.context.observeMatchTimelineSeries(rewound.host.context.world).eliminatedAtSteps["p1"])
            }
        }

        // Sub-case B: p1 eliminated at step 320, then /outcome defeat team:team-a at step 500 -> p1 keeps step 320, p2 gets step 500!
        val headerDef = headerVic.copy(slotId = "slot-5", stepIndex = 505L, simSeconds = 505.0 / 60.0)
        val rulesDef = SaveRequirements(headerDef.engineVersion, headerDef.contentDigestSha256) { it == headerDef.mapId }
        OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val ctx = host.context
            for (s in 0L..320L) host.advance(Step(s, 1.0, "sim-tick"), false)
            assertIs<ActionResult.Accepted>(ctx.submit(SurrenderAction("surr-p1", "p1", ctx.world)))
            for (s in 321L..499L) host.advance(Step(s, 1.0, "sim-tick"), false)
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/outcome defeat team:team-a")).status,
            )
            for (s in 500L..505L) host.advance(Step(s, 1.0, "sim-tick"), false)
            saves.save(headerDef) { writeWorld(ctx, host = host) }
        }
        val restoredDef = assertNotNull(saves.load("slot-5", rulesDef) { readWorld(scene.map, scene.unitDefinitions) }.value)
        try {
            val series = restoredDef.context.observeMatchTimelineSeries(restoredDef.context.world)
            assertEquals(320L, series.eliminatedAtSteps["p1"])
            assertEquals(500L, series.eliminatedAtSteps["p2"])
        } finally {
            restoredDef.context.close()
        }
    }

    @Test
    fun manualKnowledgeFogMultiWorldDormantAllyClearAndOngoingPureAiOrReplayGatesHold() {
        val ccAnchor = corePack.units.getValue("commandCenter").building?.anchor
        val mainMap = openMap(64, 32)
        val bunkerMap = openMap(40, 32)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "blue"),
            Player("p2", PlayerControl.AI, "green"),
            Player("p3", PlayerControl.AI, "red"),
        )
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", ConstructionPlacement.snap(Position(160.0, 200.0), ccAnchor), 0.0, worldId = "main"),
            UnitSpawn("p2-cc", "p2", "commandCenter", ConstructionPlacement.snap(Position(500.0, 200.0), ccAnchor), 0.0, worldId = "main"),
            UnitSpawn("p3-cc", "p3", "commandCenter", ConstructionPlacement.snap(Position(1100.0, 200.0), ccAnchor), 180.0, worldId = "main"),
            UnitSpawn("bunker-scout", "p1", "c_tank", Position(200.0, 200.0), 0.0, worldId = "bunker"),
        )
        val multiFogScene = buildScenario(
            id = "p041-007-multi-ally-fog",
            map = mainMap,
            players = players,
            units = spawns,
            withFog = true,
            subWorlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("bunker", bunkerMap, wakeOnEnter = true),
            ),
        )

        // 1) Multi-world fog match: empty bunker back to dormant, execute /ally clearing dormant vision snapshot -> secrecy STILL holds!
        val id = ReplayIdentity("v0.11.22", "e".repeat(64), multiFogScene.scenarioId)
        lateinit var humanFogTape: com.rustedwarfare.reforge.core.sim.replay.ReplayTape
        OfflineSandboxHost(multiFogScene, deploymentEnabled = true).use { host ->
            val ctx = host.context
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 55L)
            for (s in 0L..120L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/remove bunker-scout"))
            host.advance(Step(121L, 1.0, "sim-tick"), false)
            rec.committed()
            host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/ally p1 p2 true"))
            for (s in 122L..305L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            assertTrue(assertNotNull(ctx.observe().matchOutcome).playerStats.single { it.playerId == "p3" }.totalIncomeCredits > 0.0)
            val bunkerObs = ctx.observePlayer(ctx.world, "p1", "bunker")
            val redactedP3 = assertNotNull(bunkerObs.matchOutcome).playerStats.single { it.playerId == "p3" }
            assertEquals(0.0, redactedP3.totalIncomeCredits, 0.0, "Dormant sub-world after /ally must still redact enemy fog stats")
            ctx.subWorldCoordinator.withMountedSubWorld("bunker") {
                assertFailsWith<IllegalStateException> {
                    ctx.observePlayerIncomePerSecond(ctx.world, "p3", viewerPlayerId = "p1")
                }
            }
            humanFogTape = rec.snapshot()
        }

        // 2) Replay of human fog match -> full unredacted stats, timeline, and cross-seat income query unlocked mid-replay!
        ReplayDriver(
            tape = humanFogTape,
            subWorldMaps = mapOf("main" to mainMap, "bunker" to bunkerMap),
            defaultWorldId = "main",
            definitions = multiFogScene.unitDefinitions,
            wakeOnEnterByWorld = mapOf("main" to false, "bunker" to true),
        ).use { driver ->
            for (s in 0L..305L) driver.advance(false)
            val rCtx = driver.host.context
            val specObs = rCtx.observeSpectatorFullMap(rCtx.world, null)
            assertTrue(assertNotNull(specObs.matchOutcome).playerStats.single { it.playerId == "p3" }.totalIncomeCredits > 0.0)
            assertTrue(rCtx.observePlayerIncomePerSecond(rCtx.world, "p3", viewerPlayerId = "p1") > 0.0)
            assertEquals(listOf(0L, 300L), rCtx.observeMatchTimelineSeries(rCtx.world).samples.map { it.stepIndex })
        }

        // 3) Ongoing fog pure all-AI spectator match -> full unredacted stats and cross-seat income query unlocked live!
        val pureAiFogScene = multiFogScene.copy(players = players.map { it.copy(control = PlayerControl.AI) })
        val aiCtx = (SimulationContext.initialize(pureAiFogScene) as InitResult.Accepted).context
        try {
            for (s in 0L..305L) aiCtx.advance(Step(s, 1.0, "sim-tick"))
            val specObs = aiCtx.observeSpectatorFullMap(aiCtx.world, null)
            assertTrue(assertNotNull(specObs.matchOutcome).playerStats.single { it.playerId == "p3" }.totalIncomeCredits > 0.0)
            assertTrue(aiCtx.observePlayerIncomePerSecond(aiCtx.world, "p3", viewerPlayerId = "p1") > 0.0)
        } finally {
            aiCtx.close()
        }

        // 4) Manual enableKnowledge fog mode (automaticVision == null, automaticVisionSnapshots == null) -> secrecy STILL holds!
        val manualFogScene = buildScenario("p041-007-manual-knowledge", mainMap, players, spawns.take(3), withFog = false)
        val manCtx = (SimulationContext.initialize(manualFogScene) as InitResult.Accepted).context
        try {
            manCtx.enableKnowledge(
                manCtx.world,
                KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
            )
            for (s in 0L..120L) manCtx.advance(Step(s, 1.0, "sim-tick"))
            assertNull(manCtx.automaticVisionSnapshots)
            val manObs = manCtx.observePlayer(manCtx.world, "p1")
            assertEquals(0.0, assertNotNull(manObs.matchOutcome).playerStats.single { it.playerId == "p3" }.totalIncomeCredits, 0.0)
            assertFailsWith<IllegalStateException> {
                manCtx.observePlayerIncomePerSecond(manCtx.world, "p3", viewerPlayerId = "p1")
            }
        } finally {
            manCtx.close()
        }
    }
}
