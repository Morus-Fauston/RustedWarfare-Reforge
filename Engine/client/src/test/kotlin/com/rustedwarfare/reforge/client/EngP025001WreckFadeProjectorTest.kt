package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory
import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*

class EngP025001WreckFadeProjectorTest {

    @Test
    fun unit_scene_projector_fades_battlefield_wreck_linearly_over_final_5_seconds() {
        val defs = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units
        val w = 30
        val h = 30
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h) { 1 },
            blocking = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        )
        val scenario = Scenario(
            scenarioId = "eng-p025-001-fade-client",
            map = map,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, teamId = "t1"),
                Player("p2", PlayerControl.LOCAL, teamId = "t2"),
            ),
            units = listOf(
                UnitSpawn("dead-tank", "p1", "c_tank", Position(260.0, 260.0), 90.0),
                UnitSpawn("killer-exp", "p2", "c_experimentalTank", Position(340.0, 260.0), 270.0),
                UnitSpawn("alive-cc", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(500.0, 500.0), 0.0),
            ),
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 2026025,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("dead-tank" to 1L, "killer-exp" to 2L, "alive-cc" to 3L, "p2-cc" to 4L),
                nextObjectId = 20L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 4000L, "p2" to 4000L)),
        )
        val resources = SandboxRenderResources.from(scenario)
        val projection = MapProjection(600.0, 600.0, MapArea(0.0, 0.0, 600.0, 600.0))

        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            var currentStep = 0L
            var diedAt: Long? = null
            while (currentStep < 400L && diedAt == null) {
                val obs = ctx.advance(Step(currentStep, 1.0, "sim-tick"))
                val dead = obs.units.firstOrNull { it.unitId == "dead-tank" && !it.alive }
                if (dead != null) diedAt = dead.diedAtStep
                currentStep++
            }
            val deathStep = assertNotNull(diedAt, "killer-exp must destroy dead-tank within 400 ticks")

            fun alphaAtCurrentStep(): Float {
                val obs = ctx.observePlayer(ctx.world, "p1")
                val scene = UnitSceneProjector.projectScene(obs, resources, projection)
                val projected = assertNotNull(scene.allUnits.firstOrNull { it.unit.unitId == "dead-tank" })
                assertEquals(UnitSceneProjector.LAYER_WRECK, projected.drawLayer)
                return projected.unitAlpha
            }

            // Advance to deathStep + 2400 (start of final 5s fade): alpha == 1.0
            while (currentStep <= deathStep + 2400L) {
                ctx.advance(Step(currentStep++, 1.0, "sim-tick"))
            }
            assertEquals(1f, alphaAtCurrentStep(), 1e-4f)

            // Advance to deathStep + 2550 (midpoint of final 5s fade): alpha == 0.5
            while (currentStep <= deathStep + 2550L) {
                ctx.advance(Step(currentStep++, 1.0, "sim-tick"))
            }
            assertEquals(0.5f, alphaAtCurrentStep(), 1e-4f)

            // Advance to deathStep + 2670 (30 steps remaining): alpha == 0.1
            while (currentStep <= deathStep + 2670L) {
                ctx.advance(Step(currentStep++, 1.0, "sim-tick"))
            }
            val nearEndAlpha = alphaAtCurrentStep()
            assertEquals(0.1f, nearEndAlpha, 1e-4f)
            assertTrue(nearEndAlpha < 0.5f)

            // Advance to deathStep + 2700 (exact 45s expiration): wreck pruned from observation & scene
            while (currentStep <= deathStep + 2700L) {
                ctx.advance(Step(currentStep++, 1.0, "sim-tick"))
            }
            val finalScene = UnitSceneProjector.projectScene(ctx.observePlayer(ctx.world, "p1"), resources, projection)
            assertNull(finalScene.allUnits.firstOrNull { it.unit.unitId == "dead-tank" })
        } finally {
            ctx.close()
        }
    }

    @Test
    fun shore_to_shore_4_ai_long_match_benchmark_when_enabled() {
        val enabled = System.getProperty("eng.p025.shore.benchmark") ?: System.getenv("ENG_P025_SHORE_BENCHMARK")
        if (enabled != "true") return
        val tmxRaw = System.getProperty("eng.p025.shore.tmx") ?: System.getenv("ENG_P025_SHORE_TMX")
        val tmxPath = Path.of(requireNotNull(tmxRaw) { "Missing ENG_P025_SHORE_TMX" })
        if (!Files.isRegularFile(tmxPath)) return
        val steps = (System.getProperty("eng.p025.shore.steps") ?: System.getenv("ENG_P025_SHORE_STEPS"))?.toLongOrNull() ?: 15_000L
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val assetsRoot = tmxPath.parent?.parent?.parent
        val fallbackRoots = listOfNotNull(assetsRoot, assetsRoot?.resolve("tilesets"), assetsRoot?.resolve("maps/tilesets"))
        val map = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(tmxPath, fallbackRoots)).value
        val entry = MapPickerEntry(
            id = "shore_to_shore_bench",
            slug = "shore_to_shore_bench",
            titleKeyOrRaw = "Shore to Shore (6p)",
            isTranslationKey = false,
            tmxPath = tmxPath,
            mapDefinition = map,
            spawnPointsNormalized = listOf(0.1f to 0.1f, 0.9f to 0.1f, 0.1f to 0.9f, 0.9f to 0.9f, 0.5f to 0.1f, 0.5f to 0.9f),
            explicitMaxPlayers = 6,
        )
        val lobby = SkirmishLobbyState(initialMap = entry, freeSandboxMode = false)
        lobby.setSpectatorMode(true)
        lobby.addAiSeat()
        lobby.addAiSeat()
        for (i in 0 until 4) {
            lobby.assignSeatTeam(i, i)
            lobby.assignSeatAiDifficulty(i, SkirmishAiDifficulty.HARD)
        }
        val config = lobby.buildLaunchConfig().copy(
            fogMode = SkirmishFogMode.MEMORY,
            randomSeed = 2026025L,
        )
        val built = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = tmxPath,
            map = map,
            definitions = pack.units,
            displayNameOverride = "Shore to Shore Bench",
            launchConfig = config,
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(built.scenario)).context
        try {
            for ((pid, diff) in built.seatAiDifficulties) {
                val coreDiff = when (diff) {
                    SkirmishAiDifficulty.EASY -> BasicAiDifficulty.EASY
                    SkirmishAiDifficulty.NORMAL -> BasicAiDifficulty.NORMAL
                    SkirmishAiDifficulty.HARD -> BasicAiDifficulty.HARD
                    SkirmishAiDifficulty.IDLE -> continue
                }
                ctx.registerAiController(ctx.world, pid, BasicAiControllerFactory.create(coreDiff))
            }
            val lateStart = (steps * 2) / 3
            val lateStepNanos = LongArray((steps - lateStart).toInt())
            val lateObsNanos = ArrayList<Long>(((steps - lateStart) / 8 + 4).toInt())
            var lateIdx = 0
            var peakTotalUnits = 0
            var peakDeadWrecks = 0
            var peakAliveUnits = 0
            val rt = Runtime.getRuntime()
            System.gc()
            val heapBeforeKb = (rt.totalMemory() - rt.freeMemory()) / 1024L
            val t0 = System.nanoTime()
            var actualSteps = 0L
            for (s in 0L until steps) {
                val st0 = System.nanoTime()
                val stepObs = ctx.advance(Step(s, 1.0, "sim-tick"))
                val st1 = System.nanoTime()
                actualSteps = s + 1L
                if (s >= lateStart && lateIdx < lateStepNanos.size) {
                    lateStepNanos[lateIdx++] = st1 - st0
                }
                if (s % 8L == 0L) {
                    val ot0 = System.nanoTime()
                    val obs = ctx.observePlayer(ctx.world, built.scenario.players.first().playerId)
                    val ot1 = System.nanoTime()
                    if (s >= lateStart) lateObsNanos += (ot1 - ot0)
                    val total = stepObs.units.size
                    val dead = stepObs.units.count { !it.alive }
                    val alive = total - dead
                    if (total > peakTotalUnits) peakTotalUnits = total
                    if (dead > peakDeadWrecks) peakDeadWrecks = dead
                    if (alive > peakAliveUnits) peakAliveUnits = alive
                    if (obs.matchOutcome?.isFinished == true) {
                        println("[SHORE_BENCH_END] step=$s outcome=${obs.matchOutcome}")
                        break
                    }
                }
            }
            val wallMs = (System.nanoTime() - t0) / 1_000_000.0
            System.gc()
            val heapAfterKb = (rt.totalMemory() - rt.freeMemory()) / 1024L
            val actualLateSteps = lateStepNanos.copyOf(lateIdx).apply { sort() }
            val actualLateObs = lateObsNanos.toLongArray().apply { sort() }
            fun pct(arr: LongArray, p: Double): Double =
                if (arr.isEmpty()) 0.0 else arr[((arr.size - 1) * p).toInt()] / 1_000_000.0
            fun mean(arr: LongArray): Double =
                if (arr.isEmpty()) 0.0 else arr.average() / 1_000_000.0
            println(
                "[SHORE_BENCH] steps=$actualSteps/$steps wallMs=${"%.1f".format(wallMs)} " +
                    "lateStepMeanMs=${"%.3f".format(mean(actualLateSteps))} " +
                    "lateStepP95Ms=${"%.3f".format(pct(actualLateSteps, 0.95))} " +
                    "lateStepP99Ms=${"%.3f".format(pct(actualLateSteps, 0.99))} " +
                    "lateObsMeanMs=${"%.3f".format(mean(actualLateObs))} " +
                    "lateObsP95Ms=${"%.3f".format(pct(actualLateObs, 0.95))} " +
                    "peakTotalUnits=$peakTotalUnits peakAlive=$peakAliveUnits peakDeadWrecks=$peakDeadWrecks " +
                    "heapBeforeKb=$heapBeforeKb heapAfterKb=$heapAfterKb",
            )
            assertTrue(peakDeadWrecks <= BattlefieldWreckRules.MAX_WRECKS, "Peak wrecks $peakDeadWrecks exceeded cap")
        } finally {
            ctx.close()
        }
    }
}
