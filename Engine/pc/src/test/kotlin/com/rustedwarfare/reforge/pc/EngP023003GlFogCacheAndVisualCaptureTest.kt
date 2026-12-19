package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.benchmarks.UnitExhibitionGallery
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL verification & visual screenshot capture for `ENG-P023-003`:
 * 1. Verifies 100% static terrain `SpriteCache` hit rate (`terrainSpriteCacheBuildCount == 1`, zero `dispose()`)
 *    and dirty-block `TerrainFogMaskSync` + `MinimapTextureSync` (`< 3500` cell visits vs `122,500`) across a
 *    multi-step `350×350` fog-of-war skirmish rendered in a hidden LWJGL3 OpenGL context.
 * 2. When `ENG_P023_CAPTURE_DIR` / `-Deng.p023.capture.dir` is set, captures `1920×1080` real-GL PNGs of:
 *    - `01-fog-frontier-and-minimap.png` (unexplored black fog, explored dim fog, live vision, minimap sync)
 *    - `02-zoomed-out-350x350-fog.png` (zoomed-out `350×350` chunked static terrain + fog mask + boundary fence)
 *    - `03-viewport-edge-units-and-beams.png` (edge modular spider, aircraft shadows, active laser/nano beams)
 *    - `04-exhibition-gallery-115-units.png` (full 115-unit Exhibition Gallery batching & atlas parity)
 */
@Tag("gl-visual")
class EngP023003GlFogCacheAndVisualCaptureTest {

    private fun buildSyntheticFallbackLoaded(
        defs: Map<String, UnitDefinition>,
        visuals: PreparedVisualAssets,
    ): Pair<LoadedSandbox, Path> {
        val w = 350
        val h = 350
        val total = w * h
        val groundGids = IntArray(total) { idx -> 1 + ((idx / 7 + idx % 13) % 3) }
        val detailGids = IntArray(total) { idx -> if (idx % 11 == 0) 2 else 0 }
        val pools = BooleanArray(total) { idx -> idx % 97 == 41 }
        val emptyGrid = BlockingGrid(w, h, BooleanArray(total))
        val layers = listOf(
            MapVisualLayer("Ground", MapVisualLayerKind.GROUND, groundGids),
            MapVisualLayer("GroundDetails", MapVisualLayerKind.GROUND_DETAILS, detailGids),
        )
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = groundGids,
            blocking = emptyGrid,
            hoverBlockingOverride = emptyGrid,
            overCliffBlockingOverride = emptyGrid,
            overCliffWaterBlockingOverride = emptyGrid,
            visualLayers = layers,
            resourcePoolsOverride = pools,
            triggerInfo = MapTriggerInfo(mapType = "skirmish"),
        )
        val reqIds = MaintenanceContract.requiredBuildingTypeIds(defs)
        val maintenance = MaintenanceContract(
            reqIds.associateWith { id ->
                val d = defs.getValue(id)
                d.siteConstruction?.price ?: d.construction?.price ?: d.build?.price ?: 1000L
            },
        )
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(1100.0, 1100.0), 0.0),
            UnitSpawn("p1-b1", "p1", "builder", Position(1180.0, 1100.0), 90.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(5800.0, 5800.0), 0.0),
        )
        val scenario = Scenario(
            scenarioId = "eng-p023-003-gl-fallback",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(20260703, -1, mapOf("p1-cc" to 1L, "p1-b1" to 2L, "p2-cc" to 3L), 200L),
            economyContract = EconomyContract(mapOf("p1" to 90_000L, "p2" to 90_000L)),
            maintenanceContract = maintenance,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        val res = SandboxRenderResources.from(scenario).withVisuals(visuals)
        return LoadedSandbox(scenario = scenario, visuals = visuals, renderResources = res) to Path.of(".")
    }

    private fun saveCurrentFramebufferPng(target: Path, width: Int, height: Int) {
        Files.createDirectories(target.parent)
        val pixmap = Pixmap.createFromFrameBuffer(0, 0, width, height)
        val png = PixmapIO.PNG(width * height * 2)
        try {
            png.setFlipY(true)
            png.setCompression(Deflater.BEST_SPEED)
            png.write(FileHandle(target.toFile()), pixmap)
        } finally {
            png.dispose()
            pixmap.dispose()
        }
    }

    @Test
    fun realGl350x350FogKeepsStaticTerrainSpriteCacheAliveWithDirtyBlockSyncAndCapturesVisuals() {
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val defs = pack.units
        val contentChoice = ContentPackChoice(pack, defs.keys.first())
        val spiderId = if ("modularSpider" in defs) "modularSpider" else defs.values.first { it.attachmentLayout != null && it.movement.type != MovementType.WATER }.id
        val beamTankId = when {
            "experimentalHoverTank" in defs -> "experimentalHoverTank"
            "laserTank" in defs -> "laserTank"
            else -> "c_tank"
        }
        val turretId = if ("c_turret_t1" in defs) "c_turret_t1" else defs.values.first { it.building != null && it.combat != null }.id

        val captureDirProp = (System.getProperty("eng.p023.capture.dir") ?: System.getenv("ENG_P023_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDirProp != null) 1920 else 1280
        val winH = if (captureDirProp != null) 1080 else 720
        val stageW = 960.0
        val stageH = 640.0

        ResourceImagePackApplicationFixture().use { fixture ->
            val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
            val steamTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Many Islands Large (10p).tmx")
            val (visuals, visualIdentity) = if (Files.isRegularFile(steamRoot.resolve("game-lib.jar"))) {
                val options = WindowsLaunchOptions.parse(
                    arrayOf("--mode", "sandbox", "--original-assets", steamRoot.toString()),
                    fixture.root,
                )
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, fixture.root, options)
                val prep = backend.prepare(backend.initialSelection)
                prep to "ORIGINAL(${prep.profileId})"
            } else {
                val ph = PcPlaceholderVisualAssets().prepare(
                    VisualAssetSelection(VisualAssetSource.PLACEHOLDER, fixture.root.resolve("missing")),
                )
                ph to "PLACEHOLDER(${ph.profileId})"
            }

            val (loadedSkirmish, mapRoot) = if (Files.isRegularFile(steamTmx)) {
                SandboxLoader().use { loader ->
                    loader.requestSkirmishMap(
                        mapPath = steamTmx,
                        root = fixture.root,
                        contentPack = contentChoice,
                        originalDirectory = steamRoot,
                        displayName = "Many Islands Large (10p)",
                        prepareVisuals = { visuals },
                    )
                    val deadline = System.nanoTime() + 30_000_000_000L
                    var res: Result<LoadedSandbox>? = null
                    while (System.nanoTime() < deadline) {
                        res = loader.pollPrepared()
                        if (res != null) break
                        Thread.sleep(10)
                    }
                    checkNotNull(res) { "Timed out loading Many Islands Large (10p)" }.getOrThrow() to steamTmx.parent
                }
            } else {
                buildSyntheticFallbackLoaded(defs, visuals)
            }

            val gallery = UnitExhibitionGallery.build(defs)
            val galleryFrame = DualTrackGalleryCaptureHarness.captureHeadlessFrames(
                scenario = gallery.scenario,
                captureTicks = listOf("static" to 1),
            ).single().frame

            val failure = AtomicReference<Throwable?>(null)
            val summaryRef = AtomicReference<String?>(null)
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("ENG-P023-003 GL Fog & Cache Verification")
                setWindowedMode(winW, winH)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
            }

            Lwjgl3Application(
                object : ApplicationAdapter() {
                    override fun create() {
                        try {
                            val batch = SpriteBatch()
                            val shapes = ShapeRenderer()
                            try {
                                val fbW = Gdx.graphics.backBufferWidth
                                val fbH = Gdx.graphics.backBufferHeight
                                val camera = OrthographicCamera().apply {
                                    setToOrtho(false, stageW.toFloat(), stageH.toFloat())
                                    update()
                                }

                                val sessionOpts = SandboxOptions(
                                    mode = SandboxMode.MEMORY,
                                    deploymentEnabled = true,
                                    localPlayerId = loadedSkirmish.resolvedLocalPlayerId,
                                    playerColorOverrides = loadedSkirmish.playerColorOverrides,
                                    seatDisplayNames = loadedSkirmish.seatDisplayNames,
                                )
                                SandboxSession(loadedSkirmish.scenario, options = sessionOpts).use { session ->
                                    SandboxGraphics.load(loadedSkirmish, mapRoot, fullBattlefield = true).use { graphics ->
                                        graphics.projection.updateViewportMetrics(
                                            stageW,
                                            stageH,
                                            rightInset = 232.0,
                                            pixelsPerUiUnit = fbW.toDouble() / stageW,
                                        )
                                        graphics.updateMinimapAspect(fbW, fbH, stageW.toFloat(), stageH.toFloat())

                                        val ownUnits = session.frame.observation.units.filter { it.ownerPlayerId == session.localPlayerId }
                                        val basePos = ownUnits.first().position
                                        val bx = basePos.x
                                        val by = basePos.y
                                        val map = loadedSkirmish.scenario.map
                                        val p1Id = session.localPlayerId
                                        val p2Id = loadedSkirmish.scenario.players.first { it.playerId != p1Id }.playerId

                                        val dirX = if (bx < map.widthTiles * 10.0) 1.0 else -1.0
                                        val dirY = if (by < map.heightTiles * 10.0) 1.0 else -1.0

                                        // Give p1 extra credits and deploy scout aircraft + aaBeamGunship + experimentalHoverTank via typed SpawnBatch!
                                        session.submitSandboxCommand("/credits $p1Id +95000")
                                        val gunshipId = if ("aaBeamGunship" in defs) "aaBeamGunship" else "c_helicopter"
                                        val batchReceipt = session.submitSandboxBatch(
                                            SandboxCommand.SpawnBatch(
                                                listOf(
                                                    SandboxCommand.Deployment("scout1", SandboxCommand.Spawn("c_interceptor", Position(bx + dirX * 40.0, by + dirY * 40.0), p1Id, 45.0)),
                                                    SandboxCommand.Deployment("heli1", SandboxCommand.Spawn("c_helicopter", Position(bx - dirX * 40.0, by - dirY * 50.0), p1Id, 0.0)),
                                                    SandboxCommand.Deployment("beamShip1", SandboxCommand.Spawn(gunshipId, Position(bx - dirX * 80.0, by + dirY * 30.0), p1Id, if (dirX < 0) 0.0 else 180.0)),
                                                    SandboxCommand.Deployment("hover1", SandboxCommand.Spawn(beamTankId, Position(bx - dirX * 90.0, by - dirY * 40.0), p1Id, if (dirX < 0) 0.0 else 180.0)),
                                                ),
                                            ),
                                        )
                                        assertTrue(batchReceipt.status == SandboxCommandStatus.APPLIED || batchReceipt.status == SandboxCommandStatus.QUEUED, "SpawnBatch failed: ${batchReceipt.code}")
                                        session.tick(publishRenderFrame = true)
                                        val spawnedScout = assertNotNull(
                                            session.frame.observation.units.firstOrNull { it.ownerPlayerId == p1Id && it.typeId == "c_interceptor" },
                                            "Expected scout interceptor to spawn cleanly",
                                        )
                                        session.select(spawnedScout.position)
                                        val destX = (bx + dirX * 1800.0).coerceIn(200.0, map.widthTiles * 20.0 - 200.0)
                                        val destY = (by + dirY * 1400.0).coerceIn(200.0, map.heightTiles * 20.0 - 200.0)
                                        session.move(Position(destX, destY))
                                        session.frame.observation.units.firstOrNull { it.ownerPlayerId == p1Id && it.typeId == "builder" }?.let { builder ->
                                            session.select(builder.position)
                                            for (offset in listOf(80.0 to 80.0, -80.0 to 80.0, 80.0 to -80.0, -80.0 to -80.0)) {
                                                val buildTarget = Position(bx + offset.first, by + offset.second)
                                                if (session.previewConstruction(turretId, buildTarget)?.state == PlacementState.CLEAR) {
                                                    session.build(turretId, buildTarget)
                                                    break
                                                }
                                            }
                                        }

                                        fun renderFullBattlefieldFrame() {
                                            Gdx.gl.glViewport(0, 0, fbW, fbH)
                                            Gdx.gl.glClearColor(0.05f, 0.06f, 0.07f, 1f)
                                            Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                                            batch.projectionMatrix = camera.combined
                                            shapes.projectionMatrix = camera.combined
                                            BattlefieldOverlayRenderer.drawOutOfBoundsVoidAndMapFogBase(shapes, graphics.projection)
                                            batch.begin()
                                            graphics.drawTerrain(batch, session.frame)
                                            graphics.drawEntities(batch, session.frame, null, session.selectedIds)
                                            batch.end()
                                            shapes.begin(ShapeRenderer.ShapeType.Line)
                                            graphics.drawOverlay(
                                                shapes, session.frame, session.selectedIds,
                                                drawLegacyRallyAndPatrol = false,
                                            )
                                            BattlefieldOverlayRenderer.drawTacticalWireframes(
                                                shapes, session, graphics.projection, null, UiTheme.DEFAULT,
                                            )
                                            shapes.end()
                                            graphics.drawFlameEffects(shapes, session.frame)
                                            graphics.drawMinimap(shapes, session.frame, batch)
                                        }

                                        graphics.projection.restoreCamera(
                                            MapCamera(Position(bx, by), (graphics.projection.maxZoom * 0.42).coerceAtLeast(1.0)),
                                        )
                                        renderFullBattlefieldFrame()
                                        assertTrue(graphics.isStaticTerrainCacheActive, "Static terrain SpriteCache must be active under fog")
                                        assertEquals(1, graphics.terrainSpriteCacheBuildCount, "Static terrain SpriteCache must build once at start")

                                        var sawIncrementalGlSync = false
                                        for (step in 1..380) {
                                            if (step == 200) {
                                                // Recall scout interceptor back to home base so outbound corridor turns into explored DIM fog!
                                                session.frame.observation.units.firstOrNull { it.ownerPlayerId == p1Id && it.typeId == "c_interceptor" }?.let { curScout ->
                                                    session.select(curScout.position)
                                                    session.move(Position(bx, by))
                                                }
                                            }
                                            val prevRev = session.frame.knowledgeRevision
                                            val doRender = (step <= 60 || step % 15 == 0 || step == 380)
                                            session.tick(publishRenderFrame = doRender)
                                            if (doRender) {
                                                renderFullBattlefieldFrame()
                                                assertTrue(graphics.isStaticTerrainCacheActive, "Static terrain SpriteCache must NEVER be disposed under fog (step=$step)")
                                                assertEquals(1, graphics.terrainSpriteCacheBuildCount, "Static terrain SpriteCache must NEVER rebuild under fog (step=$step)")
                                                if (session.frame.knowledgeRevision > prevRev && graphics.fogMaskLastScanCellVisits > 0) {
                                                    sawIncrementalGlSync = true
                                                    assertTrue(
                                                        graphics.fogMaskLastScanCellVisits < 3500,
                                                        "Expected incremental fog mask GL sync < 3500 visits, got ${graphics.fogMaskLastScanCellVisits}",
                                                    )
                                                    assertTrue(
                                                        graphics.minimapLastScanCellVisits < 3500,
                                                        "Expected incremental minimap GL sync < 3500 visits, got ${graphics.minimapLastScanCellVisits}",
                                                    )
                                                }
                                            }
                                        }
                                        assertTrue(sawIncrementalGlSync, "Expected incremental GL fog & minimap sync during scout flight")

                                        if (captureDirProp != null) {
                                            // Spawn enemy helicopters right in front of aaBeamGunship & experimentalHoverTank so continuous laser beams fire!
                                            val beamUnit = session.frame.observation.units.firstOrNull {
                                                it.ownerPlayerId == p1Id && (it.typeId == gunshipId || it.typeId == beamTankId)
                                            }
                                            if (beamUnit != null) {
                                                session.submitSandboxBatch(
                                                    SandboxCommand.SpawnBatch(
                                                        listOf(
                                                            SandboxCommand.Deployment(
                                                                "foeAir1",
                                                                SandboxCommand.Spawn("c_helicopter", Position(beamUnit.position.x - dirX * 110.0, beamUnit.position.y - 10.0), p2Id, 0.0),
                                                            ),
                                                            SandboxCommand.Deployment(
                                                                "foeAir2",
                                                                SandboxCommand.Spawn("c_helicopter", Position(beamUnit.position.x - dirX * 125.0, beamUnit.position.y + 30.0), p2Id, 0.0),
                                                            ),
                                                        ),
                                                    ),
                                                )
                                                repeat(16) { session.tick(publishRenderFrame = (it == 15)) }
                                                session.select(beamUnit.position)
                                            }
                                            // Shot 1: Fog frontier showing all 3 states simultaneously (live full-bright vision + explored dim corridor + pitch-black fog + synced minimap)!
                                            graphics.projection.restoreCamera(
                                                MapCamera(Position(bx + dirX * 260.0, by + dirY * 200.0), (graphics.projection.maxZoom * 0.34).coerceAtLeast(1.0)),
                                            )
                                            renderFullBattlefieldFrame()
                                            saveCurrentFramebufferPng(captureDirProp.resolve("01-fog-frontier-and-minimap.png"), fbW, fbH)

                                            // Shot 2: Zoomed-out 350x350 overview showing static chunked terrain + explored dim corridor + boundary fence + minimap box!
                                            graphics.projection.restoreCamera(
                                                MapCamera(Position(bx + dirX * 650.0, by + dirY * 520.0), (graphics.projection.minZoom * 2.1).coerceAtLeast(graphics.projection.minZoom)),
                                            )
                                            renderFullBattlefieldFrame()
                                            saveCurrentFramebufferPng(captureDirProp.resolve("02-zoomed-out-350x350-fog.png"), fbW, fbH)

                                            // Shot 3: Pan camera so experimentalHoverTank, aaBeamGunship + active continuous laser beam + helicopter shadows sit right across the viewport edge!
                                            val edgeAnchor = beamUnit?.position ?: Position(bx, by)
                                            val edgeZoom = (graphics.projection.maxZoom * 0.50).coerceAtLeast(1.0)
                                            graphics.projection.restoreCamera(MapCamera(edgeAnchor, edgeZoom))
                                            val visHalfW = ((stageW - 232.0) * 0.5) / graphics.projection.scale
                                            graphics.projection.restoreCamera(
                                                MapCamera(
                                                    Position((edgeAnchor.x + visHalfW * 0.86).coerceIn(0.0, map.widthTiles * 20.0), edgeAnchor.y),
                                                    edgeZoom,
                                                ),
                                            )
                                            renderFullBattlefieldFrame()
                                            saveCurrentFramebufferPng(captureDirProp.resolve("03-viewport-edge-units-and-beams.png"), fbW, fbH)
                                        }
                                    }
                                }

                                // Also render Exhibition Gallery in the same GL context to verify 0 regressions & capture Shot 4!
                                val galleryRes = SandboxRenderResources.from(gallery.scenario).withVisuals(visuals)
                                SandboxGraphics.load(galleryRes, Path.of("."), fullBattlefield = true).use { gGallery ->
                                    gGallery.projection.updateViewportMetrics(stageW, stageH, rightInset = 0.0, pixelsPerUiUnit = fbW.toDouble() / stageW)
                                    val firstZone = gallery.zones.first()
                                    gGallery.projection.restoreCamera(
                                        MapCamera(Position(firstZone.centerX, firstZone.centerY), (gGallery.projection.maxZoom * 0.45).coerceAtLeast(1.0)),
                                    )
                                    Gdx.gl.glViewport(0, 0, fbW, fbH)
                                    Gdx.gl.glClearColor(0.06f, 0.07f, 0.08f, 1f)
                                    Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                                    batch.projectionMatrix = camera.combined
                                    shapes.projectionMatrix = camera.combined
                                    BattlefieldOverlayRenderer.drawOutOfBoundsVoidAndMapFogBase(shapes, gGallery.projection)
                                    batch.begin()
                                    gGallery.drawTerrain(batch, galleryFrame)
                                    val c0 = batch.renderCalls
                                    gGallery.drawEntities(batch, galleryFrame)
                                    batch.end()
                                    val entityCalls = batch.renderCalls - c0
                                    assertTrue(entityCalls <= 16, "Expected gallery entity draw calls <= 16, got $entityCalls")
                                    if (captureDirProp != null) {
                                        saveCurrentFramebufferPng(captureDirProp.resolve("04-exhibition-gallery-115-units.png"), fbW, fbH)
                                    }
                                    summaryRef.set("visualIdentity=$visualIdentity map=${loadedSkirmish.scenario.map.widthTiles}x${loadedSkirmish.scenario.map.heightTiles} galleryEntityCalls=$entityCalls")
                                }
                            } finally {
                                shapes.dispose()
                                batch.dispose()
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                        } finally {
                            Gdx.app.exit()
                        }
                    }
                },
                config,
            )

            failure.get()?.let { throw it }
            val summary = assertNotNull(summaryRef.get())
            println("ENG-P023-003_GL_SUMMARY $summary")
            if (captureDirProp != null) {
                Files.writeString(captureDirProp.resolve("capture-manifest.txt"), "$summary\n")
            }
        }
    }
}
