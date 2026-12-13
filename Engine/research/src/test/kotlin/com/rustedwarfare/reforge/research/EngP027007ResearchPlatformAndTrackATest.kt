package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.FlowCostModulator
import com.rustedwarfare.reforge.core.navigation.LocalAvoidanceOverride
import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.navigation.NavContactLayer
import com.rustedwarfare.reforge.core.navigation.OrcaLine
import com.rustedwarfare.reforge.core.navigation.OrcaLinearProgram
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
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
import org.hjson.JsonValue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP027007ResearchPlatformAndTrackATest {
    @Test
    fun opposingTrafficClearsFlaredGateWithoutStoppingAtIntermediateCorners() {
        val base = RwreBenchV1.buildScenario(RwreBenchV1.NAV_DUAL_GATE, seed = 11)
        val cliffs = buildSet {
            for (x in 19..28) for (y in 0 until 32) {
                val open = if (x in 23..24) y in 8..10 || y in 19..24 else y in 6..12 || y in 17..26
                if (!open) add(x to y)
            }
        }
        val lanes = listOf(170.0, 210.0, 410.0, 450.0)
        val spawns = base.units.mapIndexed { i, unit ->
            if (unit.ownerPlayerId != "p1") return@mapIndexed unit.copy(pacifistShowcase = true)
            val fromRight = i < 12
            val offset = 120.0 + 40.0 * (i % 3)
            unit.copy(
                position = Position(if (fromRight) 960.0 - offset else offset, lanes[i % 12 / 3]),
                heading = if (fromRight) 270.0 else 90.0,
                pacifistShowcase = true,
            )
        }
        val scene = base.copy(map = RwreBenchV1.buildProceduralMap(48, 32, cliffCells = cliffs), units = spawns)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val destinations = spawns.filter { it.ownerPlayerId == "p1" }.associate { unit ->
                unit.unitId to Position(if (unit.position.x < 480.0) 740.0 else 220.0, unit.position.y)
            }
            for ((id, target) in destinations) {
                assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("cross-$id", "p1", id, target, ctx.world)))
            }
            repeat(1200) { step ->
                ctx.advance(Step(step.toLong(), 1.0, "sim-tick"))
                val safety = ctx.sampleKinematicsSafetyMetrics()
                assertEquals(0, safety.terrainPenetrationCount, "Terrain contact at $step")
                assertEquals(0, safety.hardCoreViolationCount, "Core contact at $step")
            }
            val units = ctx.observe().units.associateBy { it.unitId }
            val unfinished = destinations.filter { (id, target) ->
                val unit = units.getValue(id)
                !unit.alive || unit.moveTarget != null || (unit.position.x < 480.0) != (target.x < 480.0)
            }
            assertTrue(unfinished.isEmpty(), "Did not clear the passage: ${unfinished.keys}")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun sharedDestinationsStillDrainAfterTheDualGateTurn() {
        val scene = RwreBenchV1.buildScenario(RwreBenchV1.NAV_DUAL_GATE, seed = 11)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val pending = mutableSetOf<String>()
            for (unit in scene.units.filter { it.ownerPlayerId == "p1" }) {
                val id = unit.unitId
                pending.add(id)
                val target = Position(720.0, unit.position.y)
                assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("march-$id", "p1", id, target, ctx.world)))
            }
            repeat(1200) { step ->
                val frame = ctx.advance(Step(step.toLong(), 1.0, "sim-tick"))
                for (event in frame.events) {
                    if (event.kind == "movement-arrived") pending.remove(event.unitId)
                }
            }
            assertTrue(pending.isEmpty(), "Missing arrival events for $pending")
        } finally {
            ctx.close()
        }
    }

    private fun coreDefinitions(): Map<String, UnitDefinition> =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    /**
     * Symmetric dual-gate obstacle map (`40x24` tiles = `800x480` world units):
     * vertical barrier at `col in 19..20` with two symmetric 4-tile gates:
     * - north gate: `row in 5..8` (`y = 100..180`)
     * - south gate: `row in 15..18` (`y = 300..380`)
     */
    private fun buildDualGateScenario(
        seed: Int,
        withFogEnemy: Boolean = false,
    ): Scenario {
        val defs = coreDefinitions()
        val w = 40
        val h = 24
        val blocked = BooleanArray(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            (c == 19 || c == 20) && r !in 5..8 && r !in 15..18
        }
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h),
            blocking = BlockingGrid(w, h, blocked),
        )
        val spawns = mutableListOf<UnitSpawn>()
        val types = listOf("c_tank", "heavyTank")
        for (i in 0 until 10) {
            val col = i % 2
            val row = i / 2
            val x = 140.0 + col * 42.0 + ((seed % 3) - 1) * 1.5
            val y = 140.0 + row * 50.0
            spawns += UnitSpawn("u$i", "p1", types[i % types.size], Position(x, y), 0.0)
        }
        val players = mutableListOf(Player("p1", PlayerControl.LOCAL, "team-alpha"))
        if (withFogEnemy) {
            players += Player("p2", PlayerControl.LOCAL, "team-beta")
            spawns += UnitSpawn("e_hidden", "p2", "c_tank", Position(740.0, 240.0), 180.0)
        }
        val usedDefs = spawns.map { it.typeId }.distinct().associateWith { defs.getValue(it) }
        return Scenario(
            scenarioId = "research-dual-gate-seed-$seed",
            map = map,
            unitDefinitions = usedDefs,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = if (withFogEnemy) {
                KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false)
            } else {
                null
            },
            combatContract = CombatContract(
                worldSeed = 2027007 + seed,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (spawns.size + 1).toLong(),
            ),
        )
    }

    @Test
    fun `research module has zero OpenGL or libGDX runtime dependencies and is never referenced by client pc or android`() {
        val classpath = System.getProperty("java.class.path").orEmpty().lowercase()
        val forbiddenClasspathTokens = listOf("gdx", "lwjgl", "opengl", "android.jar")
        for (token in forbiddenClasspathTokens) {
            assertFalse(
                classpath.contains(token),
                ":Engine:research test classpath must remain 100% headless without '$token'",
            )
        }

        val repoRoot = Path.of(System.getProperty("repo.root") ?: "..").toAbsolutePath().normalize()
        for (mod in listOf("client", "pc", "android")) {
            val buildFile = repoRoot.resolve("Engine/$mod/build.gradle.kts")
            assertTrue(Files.isRegularFile(buildFile), "Expected $buildFile to exist")
            val content = Files.readString(buildFile, StandardCharsets.UTF_8)
            assertFalse(
                content.contains(":research"),
                "Production module ':$mod' must NEVER depend on ':research'",
            )
        }
    }

    @Test
    fun `public OrcaLinearProgram solves 2D feasible and 3D fallback half-plane constraints cleanly`() {
        // Feasible 2D LP: restrict vx <= 1.0 (line through (1,0) with inward normal (-1,0))
        val wall = OrcaLine.fromPointAndNormal(pointX = 1.0, pointY = 0.0, normalX = -1.0, normalY = 0.0)
        val lp2 = OrcaLinearProgram.solveLinearProgram2(
            lines = listOf(wall),
            maxSpeed = 2.0,
            prefVx = 2.0,
            prefVy = 0.5,
        )
        assertEquals(1, lp2.failedLineIndex, "Single feasible half-plane must succeed in 2D LP")
        assertFalse(lp2.used3dFallback)
        assertTrue(lp2.vx <= 1.0 + 1e-6, "vx must respect half-plane vx <= 1.0 (got ${lp2.vx})")
        assertTrue(hypot(lp2.vx, lp2.vy) <= 2.0 + 1e-6)

        // Conflicting dynamic half-planes: vx >= 1.5 and vx <= -1.5 => empty 2D intersection => 3D LP fallback -> vx ~ 0
        val left = OrcaLine.fromPointAndNormal(pointX = 1.5, pointY = 0.0, normalX = 1.0, normalY = 0.0)
        val right = OrcaLine.fromPointAndNormal(pointX = -1.5, pointY = 0.0, normalX = -1.0, normalY = 0.0)
        val combined = OrcaLinearProgram.solve(
            lines = listOf(left, right),
            numFixed = 0,
            maxSpeed = 2.0,
            prefVx = 0.0,
            prefVy = 0.8,
        )
        assertTrue(combined.used3dFallback, "Conflicting dynamic half-planes must trigger 3D LP fallback")
        assertTrue(kotlin.math.abs(combined.vx) <= 1e-3, "Minimax 3D LP compromise between +1.5 and -1.5 must center near vx=0 (got ${combined.vx})")
    }

    @Test
    fun `default LocalAvoidancePolicy and FlowCostModulator are bit-identical to core and custom plugins override cleanly`() {
        val scenario = buildDualGateScenario(seed = 1, withFogEnemy = true)
        val unitIds = (0 until 10).map { "u$it" }
        val goal = Position(640.0, 240.0)

        fun runDirect(
            policy: LocalAvoidancePolicy?,
            modulator: FlowCostModulator?,
            cohortEscort: Boolean = false,
        ): Pair<String, List<Position>> {
            val init = SimulationContext.initialize(scenario, KinematicsExperimentConfig.DEFAULT)
            val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
            try {
                ctx.setLocalAvoidancePolicy(policy)
                ctx.setFlowCostModulator(modulator)
                val plan = checkNotNull(ctx.requestGroupMove("p1", unitIds, goal, cohortEscort = cohortEscort))
                for (id in unitIds) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submitGroupMove(MoveAction("m-$id", "p1", id, goal, ctx.world), plan),
                    )
                }
                for (s in 0L until 180L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                }
                val obs = ctx.observe()
                val sha = ResearchStateHash.observationSha256(obs)
                val positions = unitIds.map { id -> obs.units.first { it.unitId == id }.position }
                return sha to positions
            } finally {
                ctx.close()
            }
        }

        // 1. Null / DEFAULT policy & NONE modulator must be 100% bit-identical to bare :core
        val (bareSha, barePositions) = runDirect(policy = null, modulator = null)
        val (defaultSha, _) = runDirect(policy = LocalAvoidancePolicy.DEFAULT, modulator = FlowCostModulator.NONE)
        assertEquals(bareSha, defaultSha, "Default Track A plug-ins must be 100% bit-identical to bare :core")

        // 2. Custom LocalAvoidancePolicy verifying complete ReadOnlyNavSoAView scalar contract + OrcaLinearProgram call
        var observedCount = 0
        var sawTeamAlpha = false
        var sawSurfaceLayer = false
        var sawCapsuleCore = false
        var sawAltEscort = false
        var sawAllConnectedField = false
        var sawHiddenEnemyMaskedOut = false
        val maskBuf = BooleanArray(64)

        val customPolicy = LocalAvoidancePolicy { req ->
            observedCount++
            val soa = req.soa
            assertTrue(soa.count >= 10)
            val slot = req.navSlot
            assertEquals(req.unitId, soa.unitId(slot))
            assertEquals(req.ownerPlayerId, soa.ownerPlayerId(slot))
            if (req.teamId == "team-alpha" && soa.teamId(slot) == "team-alpha") sawTeamAlpha = true
            if (req.contactLayer == NavContactLayer.SURFACE && soa.contactLayer(slot) == NavContactLayer.SURFACE) sawSurfaceLayer = true
            if (soa.isCapsule(slot) && soa.capRadius(slot) > 0.0 && soa.coreCapRadius(slot) > 0.0) sawCapsuleCore = true
            if (req.altEscortActive && soa.isAltEscortActive(slot)) sawAltEscort = true
            if (req.allConnectedInRadius || !req.allConnectedInRadius) sawAllConnectedField = true
            assertTrue(soa.maxSpeed(slot) > 0.0)
            assertTrue(soa.posX(slot).isFinite() && soa.posY(slot).isFinite() && soa.headingDeg(slot).isFinite())
            assertTrue(soa.velX(slot).isFinite() && soa.velY(slot).isFinite())
            assertTrue(soa.desiredVelX(slot).isFinite() && soa.desiredVelY(slot).isFinite())

            val visibleCount = soa.fillVisibilityMask("p1", maskBuf)
            val enemySlot = soa.slotOf("e_hidden")
            if (enemySlot >= 0 && !maskBuf[enemySlot] && !soa.isVisibleTo("p1", enemySlot)) {
                sawHiddenEnemyMaskedOut = true
            }
            assertTrue(visibleCount >= 10, "All 10 friendly units must be visible to p1")

            // Call public :core OrcaLinearProgram directly to bias velocity slightly south (+y)
            val southBiasLine = OrcaLine.fromPointAndNormal(0.0, 0.25, 0.0, 1.0)
            val sol = OrcaLinearProgram.solveLinearProgram2(
                lines = listOf(southBiasLine),
                maxSpeed = req.maxSpeed,
                prefVx = req.desiredVelX,
                prefVy = req.desiredVelY + 0.35 * req.maxSpeed,
            )
            LocalAvoidanceOverride(sol.vx, sol.vy, sol.used3dFallback)
        }

        val (customPolicySha, _) = runDirect(policy = customPolicy, modulator = null, cohortEscort = true)
        assertTrue(observedCount > 50, "Custom LocalAvoidancePolicy must be invoked across active moving ticks")
        assertTrue(sawTeamAlpha, "ReadOnlyNavSoAView must expose teamId")
        assertTrue(sawSurfaceLayer, "ReadOnlyNavSoAView must expose contactLayer")
        assertTrue(sawCapsuleCore, "ReadOnlyNavSoAView must expose capsule & rigid-core geometry")
        assertTrue(sawAltEscort, "ReadOnlyNavSoAView must expose Alt cohort-escort flag")
        assertTrue(sawAllConnectedField, "LocalAvoidanceRequest must expose allConnectedInRadius")
        assertTrue(sawHiddenEnemyMaskedOut, "Visibility mask must hide fog-obscured enemy unit e_hidden from p1")
        assertNotEquals(bareSha, customPolicySha, "Custom LocalAvoidancePolicy must measurably change trajectories")

        // 3. Custom FlowCostModulator heavily penalizing the north gate (`row in 5..8`) must divert traffic southward
        val blockNorthGateModulator = FlowCostModulator { _, _, _, col, row, _, _ ->
            if (col in 17..23 && row in 3..10) 500f else 0f
        }
        val (modSha, modPositions) = runDirect(policy = null, modulator = blockNorthGateModulator)
        assertNotEquals(bareSha, modSha, "FlowCostModulator must measurably alter Eikonal flow routing")
        val bareAvgY = barePositions.map { it.y }.average()
        val modAvgY = modPositions.map { it.y }.average()
        assertTrue(
            modAvgY > bareAvgY + 12.0,
            "Penalizing north gate must shift fleet southward (bareAvgY=${"%.1f".format(bareAvgY)}, modAvgY=${"%.1f".format(modAvgY)})",
        )
    }

    @Test
    fun `4D kinematics metrics runner emits manifest csv jsonl and passes hard safety invariants`() {
        val outDir = Files.createTempDirectory("eng_p027_007_runner_")
        try {
            val gates = listOf(
                DiagnosticGateLine("north-gate", axisX = true, entryThreshold = 380.0, exitThreshold = 420.0, minOrtho = 90.0, maxOrtho = 190.0),
                DiagnosticGateLine("south-gate", axisX = true, entryThreshold = 380.0, exitThreshold = 420.0, minOrtho = 290.0, maxOrtho = 390.0),
            )
            val spec = KinematicsExperimentSpec(
                experimentId = "track-a-dual-gate-smoke",
                configLabel = "ORCA+Soft(1T)",
                seeds = listOf(1, 2),
                steps = 900,
                config = KinematicsExperimentConfig.DEFAULT,
                gates = gates,
                safetySampleInterval = 4,
                assertSafetyInvariants = true,
            )
            val batch = KinematicsExperimentRunner.runBatch(
                spec = spec,
                scenarioFactory = { seed -> buildDualGateScenario(seed, withFogEnemy = false) },
                orderIssuer = { ctx ->
                    val ids = (0 until 10).map { "u$it" }
                    val goal = Position(620.0, 240.0)
                    val plan = checkNotNull(ctx.requestGroupMove("p1", ids, goal))
                    for (id in ids) {
                        assertIs<ActionResult.Accepted>(
                            ctx.submitGroupMove(MoveAction("m-$id", "p1", id, goal, ctx.world), plan),
                        )
                    }
                },
                outputDir = outDir,
            )

            assertEquals(2, batch.runs.size)
            assertEquals(0L, batch.totalTerrainPenetrations, "Hard invariant I-1 must remain 0")
            assertEquals(0L, batch.totalHardCoreViolations, "Hard invariant I-2 must remain 0")
            for (r in batch.runs) {
                assertTrue(r.latency.meanUs > 0.0 && r.latency.p99Us >= r.latency.p50Us)
                assertTrue(r.latency.lp2dCount > 0L, "LP2D counter must record active avoidance solves")
                assertTrue(r.throughput.legacyGoalCleared >= 5, "At least half of fleet should clear a target (got ${r.throughput.legacyGoalCleared}/10)")
                assertTrue(r.throughput.arrivedByEvent > 0, "Ordinary movement must produce an explicit arrival event")
                assertTrue(r.throughput.arrivalEvents >= r.throughput.arrivedByEvent)
                assertNotNull(r.throughput.legacyT50Step, "Legacy threshold must be recorded once >=50% clear a target")
                assertNotNull(r.throughput.dualLaneFlowRatio, "Dual-lane flow ratio must be computed for 2 gates")
                assertTrue(r.safety.softCompressionMax in 0.0..1.0)
                assertTrue(r.smoothness.meanLinearJerk >= 0.0 && r.smoothness.meanLinearJerk.isFinite())
                assertTrue(r.smoothness.angularFlipRate in 0.0..1.0)
            }

            // Verify persisted artifacts
            val manifestPath = outDir.resolve("ExperimentManifest.json")
            val csvPath = outDir.resolve("summary.csv")
            val jsonlPath = outDir.resolve("metrics.jsonl")
            assertTrue(Files.isRegularFile(manifestPath))
            assertTrue(Files.isRegularFile(csvPath))
            assertTrue(Files.isRegularFile(jsonlPath))

            val manifestObj = JsonValue.readJSON(Files.readString(manifestPath, StandardCharsets.UTF_8)).asObject()
            assertEquals("track-a-dual-gate-smoke", manifestObj.getString("experimentId", ""))
            assertEquals(ResearchStateHash.RESEARCH_ENGINE_VERSION, manifestObj.getString("engineVersion", ""))
            assertEquals(64, manifestObj.getString("contentSha256", "").length)
            assertEquals(64, manifestObj.getString("scenarioSha256", "").length)
            assertEquals(2, manifestObj.get("seeds").asArray().size())
            val inputs = manifestObj["matchInputs"].asArray()
            assertEquals(2, inputs.size())
            for (input in inputs) {
                val row = input.asObject()
                assertEquals(0, row["inMatchWarmupSteps"].asInt())
                assertEquals(false, row["trace"].asBoolean())
                val boundary = row["latency"].asString()
                assertTrue("observation materialization" in boundary)
                assertTrue("enabled freeze sampling" in boundary)
                assertTrue("excludes orderIssuer, onStep, safety checks and trace writing" in boundary)
            }
            assertTrue(manifestObj.get("host").asObject().getInt("availableProcessors", 0) >= 1)

            val csvLines = Files.readAllLines(csvPath, StandardCharsets.UTF_8).filter { it.isNotBlank() }
            assertEquals(3, csvLines.size, "summary.csv must contain header + 2 seed rows")
            val jsonlLines = Files.readAllLines(jsonlPath, StandardCharsets.UTF_8).filter { it.isNotBlank() }
            assertEquals(2, jsonlLines.size, "metrics.jsonl must contain 2 seed records")
            for (line in jsonlLines) {
                val obj = JsonValue.readJSON(line).asObject()
                assertNotNull(obj.get("latency"))
                assertNotNull(obj.get("throughput"))
                assertNotNull(obj.get("safety"))
                assertNotNull(obj.get("smoothness"))
            }
        } finally {
            outDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `compact deterministic micro-replay encodes to few KB and replays with 100 percent bit-identical SHA-256`() {
        val seed = 42
        val unitIds = (0 until 10).map { "u$it" }
        val commands = listOf(
            MicroReplayCommand.GroupMove(
                stepIndex = 0L,
                actionId = "gm-1",
                actorPlayerId = "p1",
                unitIds = unitIds,
                targetX = 620.0,
                targetY = 240.0,
                cohortEscort = false,
            ),
            MicroReplayCommand.Move(
                stepIndex = 80L,
                actionId = "m-u0-flank",
                actorPlayerId = "p1",
                unitId = "u0",
                targetX = 650.0,
                targetY = 120.0,
            ),
            MicroReplayCommand.HoldPosition(
                stepIndex = 160L,
                actionId = "hold-u1",
                actorPlayerId = "p1",
                unitId = "u1",
            ),
        )
        val recorded = MicroReplayPlayer.record(
            scenario = buildDualGateScenario(seed),
            seed = seed,
            config = KinematicsExperimentConfig.DEFAULT,
            totalSteps = 240,
            commands = commands,
        )
        val encoded = MicroReplayCodec.encode(recorded)
        assertTrue(encoded.size in 128..8_192, "Compact GZIP micro-replay must fit in a few KB (actual=${encoded.size} bytes)")

        val decoded = MicroReplayCodec.decode(encoded)
        assertEquals(recorded, decoded, "MicroReplay round-trip codec must preserve every field")

        val verification = MicroReplayPlayer.replayAndVerify(decoded) { s -> buildDualGateScenario(s) }
        assertTrue(verification.exactMatch, "Micro-replay hash mismatch: expected=${verification.expectedSha256}, actual=${verification.actualSha256}")
        assertEquals(240, verification.stepsExecuted)
        assertEquals(3, verification.commandsApplied)
    }

    @Test
    fun `OrcaLinearProgram handles zero normals non-unit directions and non-finite inputs safely`() {
        val zeroLine = OrcaLine.fromPointAndNormal(1.0, 2.0, 0.0, 0.0)
        assertTrue(zeroLine.isDegenerate, "Zero normal must produce an explicit degenerate unconstrained line")
        val solZero = OrcaLinearProgram.solveLinearProgram2(
            lines = listOf(zeroLine),
            maxSpeed = 2.0,
            prefVx = 1.2,
            prefVy = -0.8,
        )
        assertEquals(1, solZero.failedLineIndex)
        assertEquals(1.2, solZero.vx, 1e-9, "Unconstrained line must not fabricate an artificial half-plane")
        assertEquals(-0.8, solZero.vy, 1e-9)

        // Non-unit direction (scale 5x) must be normalized so half-plane vx <= 1.0 holds within maxSpeed
        val unnormalized = OrcaLine(pointX = 1.0, pointY = 0.0, directionX = 0.0, directionY = 5.0)
        val solUnit = OrcaLinearProgram.solveLinearProgram2(
            lines = listOf(unnormalized),
            maxSpeed = 2.0,
            prefVx = 2.0,
            prefVy = 0.5,
        )
        assertEquals(1, solUnit.failedLineIndex)
        assertTrue(solUnit.vx <= 1.0 + 1e-6 && hypot(solUnit.vx, solUnit.vy) <= 2.0 + 1e-6)

        // NaN / Infinity inputs must never emit NaN velocity
        val solNan = OrcaLinearProgram.solve(
            lines = listOf(OrcaLine(Double.NaN, 0.0, 1.0, 0.0), zeroLine),
            numFixed = 0,
            maxSpeed = Double.NaN,
            prefVx = Double.POSITIVE_INFINITY,
            prefVy = Double.NaN,
        )
        assertTrue(solNan.vx.isFinite() && solNan.vy.isFinite())
        assertEquals(0.0, solNan.vx, 1e-9)
        assertEquals(0.0, solNan.vy, 1e-9)
    }

    @Test
    fun `gate crossing state machine prevents cross-gate drift contamination and metrics formatting is locale-independent`() {
        val defs = coreDefinitions()
        val w = 40
        val h = 24
        val blocked = BooleanArray(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            (c == 19 || c == 20) && r !in 5..8 && r !in 15..18
        }
        val map = MapDefinition(w, h, 20, 20, emptyList(), IntArray(w * h), BlockingGrid(w, h, blocked))
        val spawns = listOf(
            UnitSpawn("u_north_then_south", "p1", "c_tank", Position(320.0, 140.0), 0.0),
            UnitSpawn("u_born_downstream", "p1", "c_tank", Position(480.0, 340.0), 0.0),
        )
        val scene = Scenario(
            scenarioId = "gate-guard",
            map = map,
            unitDefinitions = mapOf("c_tank" to defs.getValue("c_tank")),
            players = listOf(Player("p1", PlayerControl.LOCAL, "team-a")),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(20270079, -1, mapOf("u_north_then_south" to 1L, "u_born_downstream" to 2L), 3L),
        )
        val gates = listOf(
            DiagnosticGateLine("north-gate", axisX = true, entryThreshold = 380.0, exitThreshold = 420.0, minOrtho = 90.0, maxOrtho = 190.0),
            DiagnosticGateLine("south-gate", axisX = true, entryThreshold = 380.0, exitThreshold = 420.0, minOrtho = 290.0, maxOrtho = 390.0),
        )
        val batch = KinematicsExperimentRunner.runBatch(
            spec = KinematicsExperimentSpec(
                experimentId = "exp,comma,\"quote\"",
                configLabel = "ORCA+Soft(1T)",
                seeds = listOf(7),
                steps = 460,
                gates = gates,
                safetySampleInterval = 10,
                assertSafetyInvariants = true,
            ),
            scenarioFactory = { scene },
            orderIssuer = { ctx ->
                // Send u_north_then_south straight through the north gate first...
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("m1", "p1", "u_north_then_south", Position(520.0, 140.0), ctx.world)),
                )
            },
            onStep = { ctx, step ->
                // ...then march south behind the wall into south-gate's downstream orthogonal band (x=520, y=340)
                if (step == 200L) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submit(MoveAction("m2", "p1", "u_north_then_south", Position(520.0, 340.0), ctx.world)),
                    )
                }
            },
        )
        val metrics = batch.runs.single()
        assertEquals(1, metrics.throughput.gateCrossings["north-gate"], "u_north_then_south legitimately crossed north-gate once")
        assertEquals(0, metrics.throughput.gateCrossings["south-gate"], "Neither downstream drift nor downstream spawn may count for south-gate")
        assertEquals(0.0, metrics.throughput.dualLaneFlowRatio)

        // Verify dot-decimal JSON & RFC 4180 CSV escaping even under comma-decimal JVM default Locale
        val prevLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val jsonLine = metrics.toJsonLine()
            val parsed = JsonValue.readJSON(jsonLine).asObject()
            assertTrue(parsed.get("latency").asObject().getDouble("meanUs", 0.0) > 0.0)
            val csvRow = metrics.toCsvRow()
            assertTrue(csvRow.startsWith("\"exp,comma,\"\"quote\"\"\",gate-guard,ORCA+Soft(1T),7,460,"), "CSV row must escape commas/quotes and keep dot decimals: $csvRow")
            assertFalse(csvRow.contains(",0," + "0000"), "CSV decimals must use US dots, not German commas")
        } finally {
            java.util.Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun `STRICT_HARD_HULL produces zero false strong-soft compression samples`() {
        val batch = KinematicsExperimentRunner.runBatch(
            spec = KinematicsExperimentSpec(
                experimentId = "strict-hull-zero-soft",
                configLabel = "Strict-Hard-Hull(1T)",
                seeds = listOf(1),
                steps = 180,
                config = KinematicsExperimentConfig.STRICT_HARD_HULL,
                safetySampleInterval = 2,
                assertSafetyInvariants = true,
            ),
            scenarioFactory = { s -> buildDualGateScenario(s, withFogEnemy = false) },
            orderIssuer = { ctx ->
                val ids = (0 until 10).map { "u$it" }
                val goal = Position(620.0, 240.0)
                val plan = checkNotNull(ctx.requestGroupMove("p1", ids, goal))
                for (id in ids) {
                    assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("m-$id", "p1", id, goal, ctx.world), plan))
                }
            },
        )
        val run = batch.runs.single()
        assertEquals(0L, run.safety.terrainPenetrationCount)
        assertEquals(0L, run.safety.hardCoreViolationCount)
        assertEquals(0L, run.safety.softCompressionSampleCount, "STRICT_HARD_HULL has zero soft shell thickness and must record 0 soft compression samples")
        assertEquals(0.0, run.safety.softCompressionMax, 1e-12)
        assertEquals(0.0, run.safety.softCompressionP99, 1e-12)
    }
}
