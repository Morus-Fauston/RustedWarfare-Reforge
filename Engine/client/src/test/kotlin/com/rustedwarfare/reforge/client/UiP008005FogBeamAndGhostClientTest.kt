package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.MovementState
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTask
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class UiP008005FogBeamAndGhostClientTest {

    @Test
    fun `fog effect mode defaults to dynamic mist persists round trip and provides bilingual labels`() {
        val tempDir = Files.createTempDirectory("rwre-ui-p008-005-settings-")
        try {
            val file = tempDir.resolve("settings.json")
            val store = UserSettingsStore(file)
            assertEquals(FogEffectMode.DYNAMIC_MIST, store.effective.fogEffectMode)

            assertEquals("迷雾效果", UiStrings.get("settings.fogEffect", UiLanguage.ZH))
            assertEquals("动态薄雾", FogEffectMode.DYNAMIC_MIST.localizedLabel(UiLanguage.ZH))
            assertEquals("平滑羽化", FogEffectMode.SMOOTH.localizedLabel(UiLanguage.ZH))
            assertEquals("Fog Effect", UiStrings.get("settings.fogEffect", UiLanguage.EN))
            assertEquals("Dynamic Mist", FogEffectMode.DYNAMIC_MIST.localizedLabel(UiLanguage.EN))
            assertEquals("Smooth", FogEffectMode.SMOOTH.localizedLabel(UiLanguage.EN))

            store.update { it.copy(fogEffectMode = FogEffectMode.SMOOTH) }
            val reloaded = UserSettingsStore(file)
            assertEquals(FogEffectMode.SMOOTH, reloaded.effective.fogEffectMode)

            reloaded.update { it.copy(fogEffectMode = FogEffectMode.DYNAMIC_MIST) }
            val reloadedAgain = UserSettingsStore(file)
            assertEquals(FogEffectMode.DYNAMIC_MIST, reloadedAgain.effective.fogEffectMode)

            // Legacy JSON without fogEffectMode defaults to DYNAMIC_MIST
            val legacyJson = UserSettingsStore.serializeJson(UserSettings()).replace(Regex("""\s*"fogEffectMode"\s*:\s*"[^"]*",?"""), "")
            val parsedLegacy = UserSettingsStore.parseJson(legacyJson.toByteArray(Charsets.UTF_8))
            assertEquals(FogEffectMode.DYNAMIC_MIST, parsedLegacy.fogEffectMode)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `fog effect controller freezes drift when paused and falls back silently on shader failure`() {
        val controller = FogEffectController()
        assertEquals(0f, controller.mistTimeSec)
        val t1 = controller.advance(0.10f, paused = false, requestedMode = FogEffectMode.DYNAMIC_MIST)
        assertTrue(t1 > 0.09f)
        val tPaused = controller.advance(0.20f, paused = true, requestedMode = FogEffectMode.DYNAMIC_MIST)
        assertEquals(t1, tPaused, "Mist drift time must freeze strictly while paused")
        val tSmooth = controller.advance(0.20f, paused = false, requestedMode = FogEffectMode.SMOOTH)
        assertEquals(t1, tSmooth, "Smooth mode must not advance mist drift time")

        // Silent fallback when compiler returns null
        val holderNull = FogEffectShaderHolder(mistCompiler = { null })
        assertNull(holderNull.resolveDynamicMistShader(FogEffectMode.DYNAMIC_MIST))
        assertTrue(holderNull.controller.shaderFallbackActive)
        assertEquals(FogEffectMode.SMOOTH, holderNull.effectiveMode(FogEffectMode.DYNAMIC_MIST))

        // Silent fallback when compiler throws an exception
        var attempts = 0
        val holderThrow = FogEffectShaderHolder(mistCompiler = {
            attempts++
            throw IllegalStateException("Simulated GLSL compile failure")
        })
        assertNull(holderThrow.resolveDynamicMistShader(FogEffectMode.DYNAMIC_MIST))
        assertNull(holderThrow.resolveDynamicMistShader(FogEffectMode.DYNAMIC_MIST))
        assertEquals(1, attempts, "Failed shader compile must not retry every frame")
        assertTrue(holderThrow.controller.shaderFallbackActive)
        assertEquals(FogEffectMode.SMOOTH, holderThrow.effectiveMode(FogEffectMode.DYNAMIC_MIST))
    }

    @Test
    fun `fog and ghost shaders obey GLES 2_0 GLSL 100 syntax and visible-cell zero occlusion`() {
        for ((name, src) in listOf(
            "DYNAMIC_MIST" to FogEffectShader.DYNAMIC_MIST_FRAGMENT_SHADER,
            "FOG_GHOST" to FogEffectShader.FOG_GHOST_FRAGMENT_SHADER,
        )) {
            assertTrue(src.contains("#ifdef GL_ES"), "$name must guard precision with #ifdef GL_ES")
            assertTrue(src.contains("precision mediump float;"), "$name must declare mediump float precision for GLES 2.0")
            assertTrue(src.contains("texture2D("), "$name must use GLSL 100 texture2D")
            assertTrue(src.contains("gl_FragColor"), "$name must write gl_FragColor")
            assertFalse(src.contains("#version"), "$name must not hardcode desktop #version")
            assertFalse(src.contains("texelFetch"), "$name must not use GLSL 3.0 texelFetch")
        }
        assertTrue(
            FogEffectShader.DYNAMIC_MIST_FRAGMENT_SHADER.contains("fogWeight <= 0.004"),
            "Dynamic mist shader must strictly zero out overlay on visible cells",
        )
    }

    @Test
    fun `engineering fx classifies build repair and reclaim with distinct palettes and caps spark pool`() {
        fun sampleUnit(
            id: String,
            progress: Float = 1f,
            tasks: List<UnitTask> = emptyList(),
        ): UnitObservation = UnitObservation(
            unitId = id,
            ownerPlayerId = "p1",
            typeId = "builder",
            position = Position(100.0, 100.0),
            heading = 0.0,
            speed = 0.0,
            angularVelocity = 0.0,
            moveTarget = null,
            pathPoints = emptyList(),
            movementState = MovementState.IDLE,
            health = 100.0,
            maxHealth = 100.0,
            alive = true,
            tasks = tasks,
            constructionProgress = progress,
        )

        val workerConstruct = sampleUnit("w1", tasks = listOf(UnitTask(UnitTaskKind.CONSTRUCT, "a1", targetUnitId = "t1")))
        val workerReclaim = sampleUnit("w2", tasks = listOf(UnitTask(UnitTaskKind.RECLAIM, "a2", targetUnitId = "t2")))
        val unfinishedTarget = sampleUnit("t1", progress = 0.45f)
        val completedTarget = sampleUnit("t2", progress = 1.0f)

        assertEquals(EngineeringWorkKind.BUILD, EngineeringFxRenderer.classifyWorkKind(workerConstruct, unfinishedTarget))
        assertEquals(EngineeringWorkKind.REPAIR, EngineeringFxRenderer.classifyWorkKind(workerConstruct, completedTarget))
        assertEquals(EngineeringWorkKind.RECLAIM, EngineeringFxRenderer.classifyWorkKind(workerReclaim, completedTarget))
        assertEquals(EngineeringWorkKind.RECLAIM, EngineeringFxRenderer.classifyWorkKind(workerReclaim, unfinishedTarget))

        val buildPal = EngineeringFxRenderer.paletteFor(EngineeringWorkKind.BUILD)
        val repairPal = EngineeringFxRenderer.paletteFor(EngineeringWorkKind.REPAIR)
        val reclaimPal = EngineeringFxRenderer.paletteFor(EngineeringWorkKind.RECLAIM)
        assertTrue(buildPal.outerG > buildPal.outerR && buildPal.outerG > buildPal.outerB, "Build palette must be green-dominant")
        assertTrue(repairPal.outerB > repairPal.outerR, "Repair palette must be sky-blue-dominant")
        assertTrue(reclaimPal.outerR > reclaimPal.outerG && reclaimPal.outerG > reclaimPal.outerB, "Reclaim palette must be forge rust-orange")
        assertNotEquals(buildPal, repairPal)
        assertNotEquals(repairPal, reclaimPal)

        // Spark pool hard-cap throttle + pause freeze
        val pool = EngineeringSparkPool(capacity = EngineeringSparkPool.MAX_SPARKS)
        var accepted = 0
        for (i in 0 until 500) {
            if (pool.tryEmit(100.0 + i, 100.0, EngineeringWorkKind.BUILD)) accepted++
        }
        assertEquals(EngineeringSparkPool.MAX_SPARKS, accepted)
        assertEquals(EngineeringSparkPool.MAX_SPARKS, pool.activeCount)
        pool.step(0.5f, paused = true)
        assertEquals(EngineeringSparkPool.MAX_SPARKS, pool.activeCount, "Paused step must freeze active sparks")
        for (i in 0 until 10) pool.step(0.08f, paused = false)
        assertEquals(0, pool.activeCount, "Expired sparks must recycle cleanly back to 0")
        assertTrue(pool.tryEmit(10.0, 20.0, EngineeringWorkKind.BUILD))
        pool.clear()
        assertEquals(0, pool.activeCount)
    }

    @Test
    fun `fog building ghosts remain strictly unselectable and emit zero health bar or shadow exposure`() {
        val base = NautilusSandboxScene.scenario()
        val origMap = base.map
        val openMap = MapDefinition(
            origMap.widthTiles,
            origMap.heightTiles,
            origMap.tileWidth,
            origMap.tileHeight,
            origMap.tileSets,
            origMap.groundGids,
            BlockingGrid(origMap.widthTiles, origMap.heightTiles, BooleanArray(origMap.widthTiles * origMap.heightTiles) { false }),
        )
        val p1Pos = Position(120.0, 560.0)
        val enemyPos = Position(460.0, 120.0) // Well outside p1 sight range
        val scene = base.copy(
            map = openMap,
            units = listOf(
                UnitSpawn("p1-hq", "p1", "commandCenter", p1Pos, 90.0),
                UnitSpawn("enemy-cc", "p2", "commandCenter", enemyPos, 90.0),
            ),
            combatContract = CombatContract(20260085, -1, mapOf("p1-hq" to 1L, "enemy-cc" to 2L), 10L),
        )

        val scoutTypeId = scene.unitDefinitions.values
            .filter { it.building == null && it.attachmentModule == null && it.fogOfWarSightRange >= 5 }
            .sortedBy { it.id }
            .first()
            .id

        SandboxSession(
            scene,
            options = SandboxOptions(mode = SandboxMode.MEMORY, deploymentEnabled = true),
        ).use { session ->
            // Spawn temporary scout next to enemy-cc so p1 sees it, then destroy scout to leave cold-grey ghost in explored fog
            val spawnReceipt = session.submitSandboxCommand("/spawn $scoutTypeId ${(enemyPos.x - 40.0).toInt()} ${enemyPos.y.toInt()} p1")
            session.tick()
            val scoutUnit = session.observation.units.firstOrNull { it.ownerPlayerId == "p1" && it.unitId != "p1-hq" }
            assertNotNull(scoutUnit, "Expected spawned scout unit, receipt=$spawnReceipt")
            assertTrue(
                session.observation.units.any { it.unitId == "enemy-cc" },
                "Enemy building must be live-visible while scout observes it",
            )

            session.submitSandboxCommand("/destroy ${scoutUnit.unitId}")
            session.tick()

            val obs = session.observation
            val ghost = obs.fogBuildingGhosts.singleOrNull { it.buildingUnitId == "enemy-cc" }
            assertNotNull(ghost, "Expected fog building ghost after scout loss, got ${obs.fogBuildingGhosts}")
            assertTrue(obs.units.none { it.unitId == "enemy-cc" }, "Ghost building must not appear in live units")

            // UnitSceneProjector strictly projects live units only -> ghost never gets shadows, health bars, or selection rings
            val projection = MapProjection(
                openMap.widthTiles * openMap.tileWidth.toDouble(),
                openMap.heightTiles * openMap.tileHeight.toDouble(),
                MapArea(0.0, 0.0, 960.0, 640.0),
                fillViewport = true,
            )
            val ctx = BattlefieldFrameContext.create(session.frame, projection)
            val sceneProjection = UnitSceneProjector.projectScene(
                ctx,
                session.renderResources,
                projection,
                selectedIds = emptySet(),
                cullOffscreen = false,
            )
            val projectedUnitIds = sceneProjection.unitsByLayer.flatMap { layer -> layer.map { it.unit.unitId } }.toSet()
            assertFalse("enemy-cc" in projectedUnitIds, "Fog building ghost must never enter live unit/shadow/health-bar scene projection")

            // Real click-selection & box-selection over ghost coordinates must strictly keep selection empty
            session.select(ghost.position, SelectionMode.REPLACE)
            assertTrue(session.selectedIds.isEmpty(), "Clicking fog building ghost must not select it: ${session.selectedIds}")
            session.selectBox(
                Position(ghost.position.x - 40.0, ghost.position.y - 40.0),
                Position(ghost.position.x + 40.0, ghost.position.y + 40.0),
            )
            assertTrue(session.selectedIds.isEmpty(), "Box-selecting over fog building ghost must not select it: ${session.selectedIds}")
        }
    }
}
