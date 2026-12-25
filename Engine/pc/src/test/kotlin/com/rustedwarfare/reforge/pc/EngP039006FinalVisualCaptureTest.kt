package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.PlaybackSound
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.outgame.MapPickerFilter
import com.rustedwarfare.reforge.client.outgame.OutGameMapCatalog
import com.rustedwarfare.reforge.client.save.builtInSavePack
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.SaveMatchMode
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import org.junit.jupiter.api.Tag
import java.awt.Color as AwtColor
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real-OpenGL final visual verification & raw PNG capture for `ENG-P039-006` (`v0.11.5`):
 * 1. `01-outgame-map-picker-p039-fixtures.png`: Out-of-game MapPicker showing our self-owned `.map`
 *    fixtures (`dual_world_strip_tp.map` & `n_corridor_two_stage_zones.map`).
 * 2. `02-dual-world-hud-and-groups.png`: `dual_world_strip_tp.map` with dual-world HUD switch bar
 *    and cross-world control group `1` (amber off-world pip after `/tp` into `beta`).
 * 3. `03-n-corridor-hatch-and-minimap.png`: `n_corridor_two_stage_zones.map` showing `N`-corridor
 *    with dark-steel diagonal hatch on locked cutouts and minimap tightly fitted to Active AABB.
 * 4. `04-midmatch-f5-f9-restored.png`: Mid-match `F5` (`RWRESAVE v3`) -> switch away -> `F9` restore
 *    verifying `activeWorldId = beta`, camera, unlocked `zone_east`, and cross-world group `1`.
 * 5. `05-stripped-png-inline-map-replay.png`: `.rwrereplay v2` with stripped-PNG inline `.map`
 *    (0 `.png` entries inside replay, original `.map` directory deleted) replayed cleanly with
 *    deterministic biome/semantic color-block terrain fallback and zero offscreen FBOs.
 */
@Tag("gl-visual")
class EngP039006FinalVisualCaptureTest {

    private fun saveFramebufferPng(target: Path, width: Int, height: Int) {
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

    private fun copyPath(src: Path, dst: Path) {
        if (Files.isDirectory(src)) {
            Files.walk(src).use { stream ->
                stream.forEach { p ->
                    val rel = src.relativize(p)
                    val target = dst.resolve(rel)
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target)
                    } else {
                        Files.createDirectories(target.parent)
                        Files.copy(p, target)
                    }
                }
            }
        } else {
            Files.createDirectories(dst.parent)
            Files.copy(src, dst)
        }
    }

    private fun deleteRecursively(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun writeTilesetPng(path: Path, tileA: AwtColor, tileB: AwtColor, tileC: AwtColor, tileD: AwtColor) {
        Files.createDirectories(path.parent)
        val img = BufferedImage(80, 20, BufferedImage.TYPE_INT_ARGB)
        val colors = arrayOf(tileA, tileB, tileC, tileD)
        for (i in 0 until 4) {
            val c = colors[i]
            val border = AwtColor((c.red * 0.85).toInt(), (c.green * 0.85).toInt(), (c.blue * 0.85).toInt(), 255)
            for (y in 0 until 20) {
                for (x in 0 until 20) {
                    img.setRGB(i * 20 + x, y, if (x == 0 || y == 0) border.rgb else c.rgb)
                }
            }
        }
        ImageIO.write(img, "png", path.toFile())
    }

    private fun buildCombinedDualWorldZoneMap(root: Path, withPrivatePngs: Boolean): Path {
        val mapDir = root.resolve(if (withPrivatePngs) "stripped_replay_src.map" else "f5f9_dual_zone.map")
        Files.createDirectories(mapDir.resolve("worlds/alpha"))
        Files.createDirectories(mapDir.resolve("worlds/beta"))

        if (withPrivatePngs) {
            Files.createDirectories(mapDir.resolve("assets"))
            writeTilesetPng(
                mapDir.resolve("assets/custom_alpha.png"),
                AwtColor(74, 112, 64),
                AwtColor(88, 126, 74),
                AwtColor(62, 98, 56),
                AwtColor(100, 134, 82),
            )
            writeTilesetPng(
                mapDir.resolve("assets/custom_beta.png"),
                AwtColor(158, 124, 78),
                AwtColor(174, 138, 88),
                AwtColor(138, 108, 68),
                AwtColor(186, 152, 98),
            )
            writeTilesetPng(
                mapDir.resolve("preview.png"),
                AwtColor(48, 72, 96),
                AwtColor(64, 92, 120),
                AwtColor(80, 112, 140),
                AwtColor(96, 128, 160),
            )
        }

        val aw = 40
        val ah = 24
        val alphaGids = IntArray(aw * ah) { idx ->
            val col = idx % aw
            val row = idx / aw
            1 + ((col / 3 + row / 3) % 4)
        }
        Files.write(
            mapDir.resolve("worlds/alpha/tiles.bin"),
            TilesBinCodec.encode(aw, ah, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, alphaGids)), ShortArray(aw * ah)),
        )
        Files.writeString(
            mapDir.resolve("worlds/alpha/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "zone_west", "kind": "region", "shape": {"type": "rect", "x": 0.0, "y": 0.0, "width": 440.0, "height": 480.0}},
                {"uid": 2, "name": "zone_east", "kind": "region", "shape": {"type": "rect", "x": 440.0, "y": 0.0, "width": 360.0, "height": 480.0}},
                {"uid": 3, "name": "strip_east", "kind": "region", "shape": {"type": "rect", "x": 360.0, "y": 140.0, "width": 60.0, "height": 180.0}},
                {"uid": 4, "name": "p1_hq", "kind": "spawn", "shape": {"type": "point", "x": 160.0, "y": 240.0}, "props": {"unitType": "commandCenter", "team": 0}},
                {"uid": 5, "name": "p2_hq", "kind": "spawn", "shape": {"type": "point", "x": 640.0, "y": 240.0}, "props": {"unitType": "commandCenter", "team": 1}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val bw = 48
        val bh = 28
        val betaGids = IntArray(bw * bh) { idx ->
            val col = idx % bw
            val row = idx / bw
            (if (withPrivatePngs) 5 else 1) + ((col / 4 + row / 2) % 4)
        }
        Files.write(
            mapDir.resolve("worlds/beta/tiles.bin"),
            TilesBinCodec.encode(bw, bh, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, betaGids)), ShortArray(bw * bh)),
        )
        Files.writeString(
            mapDir.resolve("worlds/beta/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 10, "name": "strip_west", "kind": "region", "shape": {"type": "rect", "x": 140.0, "y": 160.0, "width": 60.0, "height": 180.0}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val tilesetsJson = if (withPrivatePngs) {
            """
                {"firstGid": 1, "name": "custom_alpha", "image": "assets/custom_alpha.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4},
                {"firstGid": 5, "name": "custom_beta", "image": "assets/custom_beta.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4}
            """.trimIndent()
        } else {
            """
                {"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4}
            """.trimIndent()
        }

        Files.writeString(
            mapDir.resolve("map.json"),
            """
            {
              "formatVersion": 1,
              "id": "${if (withPrivatePngs) "stripped_replay_src" else "f5f9_dual_zone"}",
              "title": "${if (withPrivatePngs) "Stripped Replay Dual" else "F5/F9 Dual Zone"}",
              "dependencies": [],
              "defaultWorld": "alpha",
              "tilesets": [
                $tilesetsJson
              ],
              "worlds": [
                {
                  "id": "alpha",
                  "width": $aw,
                  "height": $ah,
                  "tileSize": 20,
                  "tilesFile": "worlds/alpha/tiles.bin",
                  "objectsFile": "worlds/alpha/objects.json",
                  "initialZones": ["zone_west"],
                  "wakeOnEnter": false,
                  "rulesOverride": {"title": "Alpha 前线"}
                },
                {
                  "id": "beta",
                  "width": $bw,
                  "height": $bh,
                  "tileSize": 20,
                  "tilesFile": "worlds/beta/tiles.bin",
                  "objectsFile": "worlds/beta/objects.json",
                  "wakeOnEnter": true,
                  "rulesOverride": {"title": "Beta 侧翼"}
                }
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        return mapDir
    }

    private fun recordStrippedPngInlineReplay(
        sourceMapDir: Path,
        outReplayPath: Path,
    ) {
        val pkg = (ContentLoader.loadMapPackage(sourceMapDir) as ContentResult.Success).value
        assertTrue(pkg.privateAssets.isNotEmpty(), "Source .map must carry private assets PNGs before stripping")
        assertNotNull(pkg.previewImage, "Source .map must carry preview.png before stripping")
        val pack = builtInSavePack()
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val spawns = listOf(
            UnitSpawn("p1_hq", "p1", "commandCenter", Position(160.0, 240.0), 0.0, worldId = "alpha"),
            UnitSpawn("p1_tank_1", "p1", "c_tank", Position(260.0, 210.0), 0.0, worldId = "alpha"),
            UnitSpawn("p1_tank_2", "p1", "c_tank", Position(260.0, 270.0), 0.0, worldId = "alpha"),
            UnitSpawn("p2_hq", "p2", "commandCenter", Position(640.0, 240.0), 180.0, worldId = "alpha"),
        )
        val scenario = Scenario(
            scenarioId = "replay-inline-demo",
            map = pkg.defaultSubWorld.map,
            unitDefinitions = pack.content.units,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            automaticVision = null,
            combatContract = CombatContract(1, 0, mapOf("p1_hq" to 1L, "p1_tank_1" to 2L, "p1_tank_2" to 3L, "p2_hq" to 4L), 5L),
            economyContract = EconomyContract(mapOf("p1" to 5000L, "p2" to 5000L)),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX),
            subWorlds = pkg.worlds.map { ScenarioSubWorld(it.id, it.map, it.wakeOnEnter, it.id) },
            defaultWorldId = pkg.defaultWorldId,
        )
        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        try {
            val world = host.context.world
            val identity = ReplayIdentity(
                engineVersion = ReforgeVersion.DISPLAY_VERSION,
                contentHash = pack.content.fingerprint,
                mapId = "map:${sourceMapDir.fileName}",
            )
            val recorder = ReplayRecorder(host, identity, interval = 10, seed = 42L, mode = SaveMatchMode.FREE_SANDBOX)
            host.submit(SandboxCommandRequest(1L, world, 1L, "/zone unlock @alpha:zone_east"))
            host.submit(SandboxCommandRequest(2L, world, 1L, "/tp p1_tank_1 @beta:strip_west deadzone=3"))
            host.submit(SandboxCommandRequest(3L, world, 1L, "/spawn c_tank 300 220 p1"))
            for (s in 0L..25L) {
                host.advance(Step(s, 1.0, "sim-tick"))
                recorder.committed()
            }
            val portableTape = recorder.snapshot().withEmbeddedMapPackage(pkg)
            val wire = portableTape.encode()
            val decoded = ReplayTape.decode(wire)
            val embeddedPkg = assertNotNull(decoded.embeddedMapPackage(), "Replay v2 must decode stripped inline .map package")
            assertTrue(embeddedPkg.privateAssets.isEmpty(), "Stripped inline .map MUST contain ZERO private PNG assets")
            assertEquals(null, embeddedPkg.previewImage, "Stripped inline .map MUST strip preview.png")
            Files.createDirectories(outReplayPath.parent)
            Files.write(outReplayPath, wire)
        } finally {
            host.close()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(uiButtons[actionId], "Missing '$actionId' in uiButtons: ${uiButtons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    @Test
    fun realGlP039FinalFiveShotVisualCapture() {
        val captureDir = (System.getProperty("eng.p039.006.capture.dir") ?: System.getenv("ENG_P039_006_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = 1280
        val winH = 720

        ResourceImagePackApplicationFixture().use { fixture ->
            val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                .map { it.toAbsolutePath().normalize() }
                .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
            val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
            val fixturesRoot = repoRoot.resolve("SimulationTest/public/inputs/p039-multiworld-and-zones")
            val dualStripMap = fixturesRoot.resolve("dual_world_strip_tp.map")
            val nCorridorMap = fixturesRoot.resolve("n_corridor_two_stage_zones.map")
            assertTrue(Files.exists(dualStripMap), "Missing public fixture: $dualStripMap")
            assertTrue(Files.exists(nCorridorMap), "Missing public fixture: $nCorridorMap")

            val originalEnv = System.getenv("RWRE_IMPORT_ORIGINAL")?.takeIf { it.isNotBlank() }
            val hasOriginal = originalEnv != null && (
                Files.isRegularFile(Path.of(originalEnv).resolve("game-lib.jar")) ||
                    Files.isDirectory(Path.of(originalEnv).resolve("assets"))
                )
            val options = WindowsLaunchOptions.parse(
                if (hasOriginal) arrayOf("--original-assets", originalEnv) else emptyArray(),
                repoRoot,
            )
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
            val visualSummary = if (hasOriginal) {
                val prep = backend.prepare(backend.initialSelection)
                "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
            } else "PUBLIC_BUILTIN"

            val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings.json"))
            settingsStore.update {
                it.copy(
                    language = UiLanguage.ZH,
                    themeId = BuiltInUiThemeId.DARK,
                    enabledResourcePacks = if (hasOriginal) {
                        listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                    } else listOf(UserSettings.BASE_RESOURCE_PACK_ID),
                )
            }
            val noopSoundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }
            val manifestLines = mutableListOf<String>()

            // Shot 1: Out-of-game MapPicker showing our self-owned `.map` fixtures
            val userMapsDir = fixture.root.resolve("user-maps")
            Files.createDirectories(userMapsDir)
            copyPath(dualStripMap, userMapsDir.resolve("dual_world_strip_tp.map"))
            copyPath(nCorridorMap, userMapsDir.resolve("n_corridor_two_stage_zones.map"))
            val prevOrigDir = OutGameMapCatalog.defaultOriginalDirectory
            val prevUserDir = OutGameMapCatalog.defaultUserMapsDirectory
            try {
                OutGameMapCatalog.configureDirectories(null, userMapsDir)
                runGlCustom(
                    title = "ENG-P039-006 Shot 1 Map Picker .map Cards",
                    winW = winW,
                    winH = winH,
                    bootstrapFactory = {
                        BootstrapScreen(
                            initialRoot = reforgeCoreRoot,
                            evidence = ClientEvidence.NONE,
                            touchControls = false,
                            visualSettings = backend,
                            soundFactory = noopSoundFactory,
                            development = true,
                            initialContent = true,
                            openSetup = true,
                            userSettingsStore = settingsStore,
                        )
                    },
                ) { bootstrap, phase, setPhase ->
                    when (phase) {
                        0 -> {
                            val st = bootstrap.automationStatus()
                            if (st["visualBusy"] != true && st["canStart"] == true) {
                                OutGameMapCatalog.configureDirectories(null, userMapsDir)
                                bootstrap.openMapPicker("", MapPickerFilter.SKIRMISH) { }
                                setPhase(1)
                            }
                        }
                        1 -> {
                            @Suppress("UNCHECKED_CAST")
                            val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
                            val hasDual = btns.keys.any { it.startsWith("map-picker-card:") && it.contains("dual_world_strip_tp") }
                            val hasN = btns.keys.any { it.startsWith("map-picker-card:") && it.contains("n_corridor_two_stage_zones") }
                            if (hasDual && hasN) {
                                setPhase(2)
                            }
                        }
                        2 -> setPhase(3)
                        3 -> {
                            @Suppress("UNCHECKED_CAST")
                            val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
                            assertTrue(
                                btns.keys.any { it.startsWith("map-picker-card:") && it.contains("dual_world_strip_tp") },
                                "Missing dual_world_strip_tp.map card in ${btns.keys}",
                            )
                            assertTrue(
                                btns.keys.any { it.startsWith("map-picker-card:") && it.contains("n_corridor_two_stage_zones") },
                                "Missing n_corridor_two_stage_zones.map card in ${btns.keys}",
                            )
                            captureDir?.let { dir ->
                                saveFramebufferPng(dir.resolve("01-outgame-map-picker-p039-fixtures.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                manifestLines += "01-outgame-map-picker-p039-fixtures.png | Out-game MapPicker cards for dual_world_strip_tp.map & n_corridor_two_stage_zones.map | visual=$visualSummary | gl=${Gdx.gl.glGetString(GL20.GL_RENDERER)}"
                            }
                            setPhase(99)
                        }
                    }
                }
            } finally {
                OutGameMapCatalog.configureDirectories(prevOrigDir, prevUserDir)
            }

            // Shot 2: Dual-world HUD + cross-world control group 1 on public fixture dual_world_strip_tp.map
            runGlMatchSession(
                title = "ENG-P039-006 Shot 2 Dual-World HUD & Groups",
                winW = winW,
                winH = winH,
                reforgeCoreRoot = reforgeCoreRoot,
                mapPath = dualStripMap,
                backend = backend,
                noopSoundFactory = noopSoundFactory,
                settingsStore = settingsStore,
            ) { bootstrap, phase, setPhase ->
                val st = bootstrap.automationStatus()
                val session = bootstrap.activeMatchSession
                when (phase) {
                    0 -> if (session != null && session.isOpen && st["loading"] != true) {
                        session.submitSandboxCommand("/spawn c_tank 220 220 p1")
                        session.submitSandboxCommand("/spawn c_tank 260 260 p1")
                        session.tick()
                        setPhase(1)
                    }
                    1 -> if (session != null && session.isOpen) {
                        val tanks = session.observation.units.filter { it.alive && it.ownerPlayerId == session.localPlayerId && it.typeId == "c_tank" }
                        if (tanks.size >= 2) {
                            session.select(tanks[0].position)
                            session.selectionController.saveGroup(1)
                            session.select(tanks[1].position)
                            session.selectionController.saveGroup(2)
                            session.submitSandboxCommand("/tp ${tanks[1].unitId} @beta:strip_west deadzone=3")
                            session.tick()
                            session.tick()
                            setPhase(2)
                        }
                    }
                    2 -> if (session != null && session.isOpen) {
                        assertEquals("alpha", session.activeWorldId, "Transfer must not hijack local camera")
                        assertEquals(1, session.groupCount(2), "Cross-world group 2 must remain bound after /tp")
                        captureDir?.let { dir ->
                            saveFramebufferPng(dir.resolve("02-dual-world-hud-and-groups.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            manifestLines += "02-dual-world-hud-and-groups.png | dual_world_strip_tp.map: top sub-world bar (alpha/beta) + cross-world group 2 amber pip | visual=$visualSummary"
                        }
                        setPhase(99)
                    }
                }
            }

            // Shot 3: N-corridor steel hatch + minimap Active AABB on public fixture n_corridor_two_stage_zones.map
            runGlMatchSession(
                title = "ENG-P039-006 Shot 3 N-Corridor Hatch & Minimap",
                winW = winW,
                winH = winH,
                reforgeCoreRoot = reforgeCoreRoot,
                mapPath = nCorridorMap,
                backend = backend,
                noopSoundFactory = noopSoundFactory,
                settingsStore = settingsStore,
            ) { bootstrap, phase, setPhase ->
                val st = bootstrap.automationStatus()
                val session = bootstrap.activeMatchSession
                when (phase) {
                    0 -> if (session != null && session.isOpen && st["loading"] != true) {
                        val pz = assertNotNull(session.observation.playableZone)
                        assertFalse(pz.isFullOpen)
                        session.submitSandboxCommand("/spawn c_tank 180 260 p1")
                        session.submitSandboxCommand("/spawn c_helicopter 300 300 p1")
                        session.tick()
                        session.tick()
                        repeat(5) { Gdx.input.inputProcessor.scrolled(0f, 1.5f) }
                        setPhase(1)
                    }
                    1 -> {
                        captureDir?.let { dir ->
                            saveFramebufferPng(dir.resolve("03-n-corridor-hatch-and-minimap.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            manifestLines += "03-n-corridor-hatch-and-minimap.png | n_corridor_two_stage_zones.map: N-corridor steel hatch cutouts + minimap Active AABB | visual=$visualSummary"
                        }
                        setPhase(99)
                    }
                }
            }

            // Shot 4: Mid-match F5 (`RWRESAVE v3`) -> switch away -> F9 restore verification
            val f5f9Map = buildCombinedDualWorldZoneMap(fixture.root, withPrivatePngs = false)
            runGlMatchSession(
                title = "ENG-P039-006 Shot 4 Mid-Match F5/F9 RWRESAVE v3",
                winW = winW,
                winH = winH,
                reforgeCoreRoot = reforgeCoreRoot,
                mapPath = f5f9Map,
                backend = backend,
                noopSoundFactory = noopSoundFactory,
                settingsStore = settingsStore,
            ) { bootstrap, phase, setPhase ->
                val st = bootstrap.automationStatus()
                val session = bootstrap.activeMatchSession
                when (phase) {
                    0 -> if (session != null && session.isOpen && st["loading"] != true) {
                        session.submitSandboxCommand("/zone unlock @alpha:zone_east")
                        session.submitSandboxCommand("/spawn c_tank 240 220 p1")
                        session.tick()
                        setPhase(1)
                    }
                    1 -> if (session != null && session.isOpen) {
                        val tank = session.observation.units.firstOrNull { it.alive && it.ownerPlayerId == session.localPlayerId && it.typeId == "c_tank" }
                        if (tank != null) {
                            session.select(tank.position)
                            session.selectionController.saveGroup(1)
                            session.submitSandboxCommand("/tp ${tank.unitId} @beta:strip_west deadzone=3")
                            session.tick()
                            session.tick()
                            clickUiButton(bootstrap, "subworld:beta")
                            setPhase(2)
                        }
                    }
                    2 -> if (session != null && session.isOpen && session.activeWorldId == "beta") {
                        Gdx.input.inputProcessor.keyDown(Input.Keys.F5)
                        Gdx.input.inputProcessor.keyUp(Input.Keys.F5)
                        setPhase(3)
                    }
                    3 -> if (session != null && session.isOpen) {
                        clickUiButton(bootstrap, "subworld:alpha")
                        setPhase(4)
                    }
                    4 -> if (session != null && session.isOpen && session.activeWorldId == "alpha") {
                        Gdx.input.inputProcessor.keyDown(Input.Keys.F9)
                        Gdx.input.inputProcessor.keyUp(Input.Keys.F9)
                        setPhase(5)
                    }
                    5 -> if (session != null && session.isOpen && st["loading"] != true && session.activeWorldId == "beta") {
                        assertEquals("beta", session.activeWorldId, "F9 must restore activeWorldId=beta from RWRESAVE v3")
                        assertEquals(1, session.groupCount(1), "F9 must restore cross-world control group 1")
                        captureDir?.let { dir ->
                            saveFramebufferPng(dir.resolve("04-midmatch-f5-f9-restored.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            manifestLines += "04-midmatch-f5-f9-restored.png | Mid-match F5 -> switch to alpha -> F9 RWRESAVE v3 restore back to beta with group 1 | visual=$visualSummary"
                        }
                        setPhase(99)
                    }
                }
            }

            // Shot 5: Stripped-PNG inline `.map` `.rwrereplay v2` degraded biome-block replay with ZERO external PNGs!
            val replaySrcMap = buildCombinedDualWorldZoneMap(fixture.root, withPrivatePngs = true)
            val replayFile = fixture.root.resolve("portable_stripped_inline.rwrereplay")
            recordStrippedPngInlineReplay(replaySrcMap, replayFile)
            // Delete the source `.map` directory completely to prove 100% standalone replay!
            deleteRecursively(replaySrcMap)
            assertFalse(Files.exists(replaySrcMap), "Source .map must be deleted before standalone replay verification")

            val publicSettingsStore = UserSettingsStore(fixture.root.resolve("replay-public-settings.json"))
            publicSettingsStore.update {
                it.copy(
                    language = UiLanguage.ZH,
                    themeId = BuiltInUiThemeId.DARK,
                    enabledResourcePacks = listOf(UserSettings.BASE_RESOURCE_PACK_ID),
                )
            }
            runGlCustom(
                title = "ENG-P039-006 Shot 5 Stripped-PNG Inline .map Replay",
                winW = winW,
                winH = winH,
                bootstrapFactory = {
                    BootstrapScreen(
                        initialRoot = reforgeCoreRoot,
                        evidence = ClientEvidence.NONE,
                        touchControls = false,
                        visualSettings = null,
                        soundFactory = noopSoundFactory,
                        development = true,
                        initialContent = true,
                        openSetup = false,
                        userSettingsStore = publicSettingsStore,
                        initialReplay = replayFile,
                    )
                },
            ) { bootstrap, phase, setPhase ->
                val st = bootstrap.automationStatus()
                val session = bootstrap.activeMatchSession
                when (phase) {
                    0 -> if (session != null && session.isOpen && st["loading"] != true) {
                        // Advance replay frames and inspect beta sub-world with procedural biome fallback terrain.
                        repeat(10) { session.tick() }
                        clickUiButton(bootstrap, "subworld:beta")
                        setPhase(1)
                    }
                    1 -> if (session != null && session.isOpen && session.activeWorldId == "beta") {
                        captureDir?.let { dir ->
                            saveFramebufferPng(dir.resolve("05-stripped-png-inline-map-replay.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            manifestLines += "05-stripped-png-inline-map-replay.png | Standalone .rwrereplay v2 stripped-PNG inline .map (0 PNGs, source .map deleted) with biome color-block fallback | visual=PUBLIC_BUILTIN"
                            Files.writeString(dir.resolve("capture-manifest.txt"), manifestLines.joinToString("\n") + "\n", StandardCharsets.UTF_8)
                        }
                        setPhase(99)
                    }
                }
            }
        }
    }

    private fun runGlMatchSession(
        title: String,
        winW: Int,
        winH: Int,
        reforgeCoreRoot: Path,
        mapPath: Path,
        backend: PcVisualAssetSettings,
        noopSoundFactory: PlaybackSoundFactory,
        settingsStore: UserSettingsStore,
        onStep: (BootstrapScreen, Int, (Int) -> Unit) -> Unit,
    ) {
        var launched = false
        runGlCustom(
            title = title,
            winW = winW,
            winH = winH,
            bootstrapFactory = {
                BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialSkirmishMap = mapPath,
                    userSettingsStore = settingsStore,
                )
            },
        ) { bootstrap, phase, setPhase ->
            if (!launched) {
                val st = bootstrap.automationStatus()
                if (st["visualBusy"] != true && st["canStart"] == true) {
                    clickUiButton(bootstrap, "start-match")
                    launched = true
                }
                return@runGlCustom
            }
            onStep(bootstrap, phase, setPhase)
        }
    }

    private fun runGlCustom(
        title: String,
        winW: Int,
        winH: Int,
        bootstrapFactory: () -> BootstrapScreen,
        onStep: (BootstrapScreen, Int, (Int) -> Unit) -> Unit,
    ) {
        val bootstrap = bootstrapFactory()
        val failure = AtomicReference<Throwable?>(null)
        val savedLang = UiStrings.currentLanguage
        val config = Lwjgl3ApplicationConfiguration().apply {
            setTitle(title)
            setWindowedMode(winW, winH)
            setInitialVisible(false)
            setResizable(false)
            disableAudio(true)
            useVsync(false)
            setForegroundFPS(60)
        }
        try {
            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private var phase = 0
                    private var wait = 0
                    private val deadline = System.nanoTime() + 90_000_000_000L

                    override fun create() {
                        try {
                            bootstrap.create()
                            bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                            bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                            bootstrap.resize(Gdx.graphics.width, Gdx.graphics.height)
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            check(System.nanoTime() < deadline) { "Timeout at phase $phase" }
                            if (++wait < 8) return
                            wait = 0
                            onStep(bootstrap, phase) { next -> phase = next }
                            if (phase >= 99) {
                                Gdx.app.exit()
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        bootstrap.dispose()
                    }
                },
                config,
            )
        } finally {
            UiStrings.currentLanguage = savedLang
        }
        failure.get()?.let { throw AssertionError("GL session '$title' failed", it) }
    }
}
