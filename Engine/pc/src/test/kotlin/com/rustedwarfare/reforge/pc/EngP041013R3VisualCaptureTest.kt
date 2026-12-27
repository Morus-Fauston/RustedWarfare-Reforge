package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.MatchFeedCategory
import com.rustedwarfare.reforge.client.hud.SettlementReportTab
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.overlay.OrderRippleKind
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.replay.ReplaySpeed
import com.rustedwarfare.reforge.client.save.builtInSavePack
import com.rustedwarfare.reforge.client.session.MatchPlayerColors
import com.rustedwarfare.reforge.client.session.seekReplayTo
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("gl-visual")
class EngP041013R3VisualCaptureTest {
    private fun repoRoot(): Path = sequenceOf(Paths.get(""), Paths.get(".."), Paths.get("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first {
            Files.isRegularFile(
                it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
            )
        }

    private fun savePng(target: Path, width: Int, height: Int) {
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

    private fun writeTenSeatDualFrontMap(root: Path, targetFile: Path): Path {
        val srcFile = root.resolve("SimulationTest/public/inputs/p040-official-maps/dual_front_transfer.map")
        val entries = TreeMap<String, ByteArray>()
        java.util.zip.ZipFile(srcFile.toFile()).use { zf ->
            val enumEntries = zf.entries()
            while (enumEntries.hasMoreElements()) {
                val e = enumEntries.nextElement()
                if (!e.isDirectory) {
                    entries[e.name] = zf.getInputStream(e).readBytes()
                }
            }
        }
        val origManifest = String(checkNotNull(entries["map.json"]), StandardCharsets.UTF_8)
        entries["map.json"] = origManifest
            .replace("\"reforge:dual_front_transfer\"", "\"reforge:ten_seat_dual_front\"")
            .replace("双界前线 · Dual Front Transfer", "十席双界前线 · 10-Seat Dual Front")
            .toByteArray(StandardCharsets.UTF_8)
        val pkg = (ContentLoader.loadMapPackage(srcFile) as ContentResult.Success).value
        val decodedSurface = TilesBinCodec.decode(
            bytes = checkNotNull(entries["worlds/surface/tiles.bin"]),
            source = srcFile,
            expectedWidth = 48,
            expectedHeight = 32,
            tileSets = pkg.defaultSubWorld.map.tileSets,
        )
        val tweakedLayers = decodedSurface.visualLayers.mapIndexed { idx, layer ->
            if (idx == 0) {
                val copyGids = layer.rawGids.copyOf()
                copyGids[0] = if (copyGids[0] == 1) 2 else 1
                MapVisualLayer(layer.name, layer.kind, copyGids)
            } else layer
        }
        entries["worlds/surface/tiles.bin"] = TilesBinCodec.encode(
            decodedSurface.widthTiles,
            decodedSurface.heightTiles,
            tweakedLayers,
            decodedSurface.cellSemanticsCopy(),
        )
        val candidateCoords = listOf(
            120 to 100,
            820 to 540,
            120 to 210,
            820 to 430,
            120 to 320,
            820 to 320,
            120 to 430,
            820 to 210,
            120 to 540,
            820 to 100,
        )
        val spawnJson = candidateCoords.mapIndexed { idx, (sx, sy) ->
            """{"uid": ${101 + idx}, "name": "spawn_p${idx + 1}", "kind": "spawn", "shape": {"type": "point", "x": $sx, "y": $sy}, "props": {"unitType": "commandCenter", "team": "$idx"}}"""
        }.joinToString(",\n    ")
        entries["worlds/surface/objects.json"] = """
            {
              "formatVersion": 1,
              "objects": [
                $spawnJson,
                {"uid": 3, "name": "portal_alpha", "kind": "region", "shape": {"type": "rect", "x": 220, "y": 240, "width": 40, "height": 160}},
                {"uid": 4, "name": "portal_beta", "kind": "region", "shape": {"type": "rect", "x": 700, "y": 240, "width": 40, "height": 160}},
                {"uid": 5, "name": "sign_portal_west", "kind": "text", "shape": {"type": "point", "x": 240, "y": 220}, "props": {"text": "[cyan]西翼传送带 <-> 地下掩体", "visibility": "always"}},
                {"uid": 6, "name": "sign_portal_east", "kind": "text", "shape": {"type": "point", "x": 720, "y": 220}, "props": {"text": "[gold]东翼掩体出口", "visibility": "always"}},
                {"uid": 7, "name": "cam_overview", "kind": "camera", "shape": {"type": "point", "x": 480, "y": 320}},
                {"uid": 8, "name": "reinforce_bay", "kind": "region", "shape": {"type": "rect", "x": 140, "y": 420, "width": 60, "height": 80}}
              ]
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        Files.createDirectories(targetFile.parent)
        ZipOutputStream(Files.newOutputStream(targetFile)).use { zos ->
            val fixedTime = FileTime.fromMillis(1_700_000_000_000L)
            for ((name, data) in entries) {
                val entry = ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                    lastModifiedTime = fixedTime
                }
                zos.putNextEntry(entry)
                zos.write(data)
                zos.closeEntry()
            }
        }
        return targetFile
    }

    private fun buildSurrenderTimelineReplay(pack: ContentPackChoice): ReplayTape {
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.content.units))
            .copy(
                unitDefinitions = pack.content.units,
                matchRulesContract = MatchRulesContract(winMode = MatchWinMode.ELIMINATION, incomeMultiplier = 1.5f),
            )
        val scene = base.copy(
            scenarioId = "p041-013-surrender-chart-replay",
            economyContract = EconomyContract(base.players.withIndex().associate { (i, p) -> p.playerId to (3_200L + i * 550L) }),
        )
        val p1 = scene.players[0].playerId
        val p2 = scene.players[1].playerId
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, "map:surrender_timeline.map")
        return OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 2050L)
            var seq = 1L
            val w = host.context.world
            for (s in 0L..960L) {
                if (s == 340L) {
                    host.submit(SandboxCommandRequest(seq++, w, host.generation, "/credits $p1 +1500"))
                }
                if (s == 640L) {
                    host.context.submit(SurrenderAction("surr-$p2", p2, w))
                }
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot().withEmbeddedScenario(scene)
        }
    }

    private fun writeTenSeatArenaMap(targetFile: Path): Path {
        val w = 72
        val h = 48
        val ground = IntArray(w * h) { 1 }
        val sem = ShortArray(w * h) { 0 }
        for (r in 0 until h) {
            for (c in 0 until w) {
                if ((c + r) % 9 == 0) ground[r * w + c] = 2
            }
        }
        val spawnCoords = listOf(
            180 to 200,
            460 to 160,
            740 to 160,
            1020 to 160,
            1260 to 200,
            180 to 760,
            460 to 800,
            740 to 800,
            1020 to 800,
            1260 to 760,
        )
        for ((px, py) in spawnCoords) {
            val pc = ((px / 20) + 3).coerceIn(1, w - 2)
            val pr = (py / 20).coerceIn(1, h - 2)
            sem[pr * w + pc] = TilesBinCodec.SEM_RESOURCE_POOL.toShort()
        }
        val tiles = TilesBinCodec.encode(w, h, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground)), sem)
        val spawnEntries = spawnCoords.mapIndexed { idx, (x, y) ->
            """{"uid": ${idx + 1}, "name": "spawn_p${idx + 1}", "kind": "spawn", "shape": {"type": "point", "x": $x, "y": $y}, "props": {"unitType": "commandCenter", "team": "$idx"}}"""
        }.joinToString(",\n                ")
        val objectsJson = """
            {
              "formatVersion": 1,
              "objects": [
                $spawnEntries
              ]
            }
        """.trimIndent()
        val manifest = """
            {
              "formatVersion": 1,
              "id": "reforge:ten_seat_colorblind_arena",
              "title": "十席高对比竞技场 · 10-Seat Arena",
              "dependencies": ["reforge:core"],
              "defaultWorld": "main",
              "tilesets": [
                {"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 2, "name": "dirt", "image": "reforge:base/dirt.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1}
              ],
              "worlds": [
                {"id": "main", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin", "objectsFile": "worlds/main/objects.json"}
              ]
            }
        """.trimIndent()
        val minimalPng = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
        )
        val files = TreeMap<String, ByteArray>().apply {
            put("map.json", manifest.toByteArray(StandardCharsets.UTF_8))
            put("preview.png", minimalPng)
            put("worlds/main/tiles.bin", tiles)
            put("worlds/main/objects.json", objectsJson.toByteArray(StandardCharsets.UTF_8))
        }
        Files.createDirectories(targetFile.parent)
        ZipOutputStream(Files.newOutputStream(targetFile)).use { zos ->
            val fixedTime = FileTime.fromMillis(1_700_000_000_000L)
            for ((name, data) in files) {
                val entry = ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                    lastModifiedTime = fixedTime
                }
                zos.putNextEntry(entry)
                zos.write(data)
                zos.closeEntry()
            }
        }
        return targetFile
    }

    @Test
    fun capturesR3VisualGateSameCameraLandmarkSafeZoneMultiRectAvoidanceUnscrolledGridAndRegressionSet() {
        val root = repoRoot()
        val userCaptureDir = (
            System.getenv("RTS_P041_015_CAPTURE_DIR")?.takeIf { it.isNotBlank() }
                ?: System.getenv("RTS_P041_014_CAPTURE_DIR")?.takeIf { it.isNotBlank() }
                ?: System.getenv("RTS_P041_013_CAPTURE_DIR")?.takeIf { it.isNotBlank() }
            )?.let { Paths.get(it) }
        val captureDir = userCaptureDir ?: Files.createTempDirectory("p041-013-r3-visual-")
        val source = System.getenv("RTS_ORIGINAL_ASSETS")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val savedLang = UiStrings.currentLanguage
        val savedCb = MatchPlayerColors.colorblindModeEnabled

        val expectedFiles = listOf(
            "01a-replay-2seat-east-landmark-inside-safe-zone-and-sole-05x.png",
            "01b-replay-10seat-objective-clear-and-sole-05x-speed.png",
            "02-replay-chart-open-surrender-feed-above-chart.png",
            "03a-unscrolled-builder-grid-default-first-page-720p.png",
            "03a-scrolled-banner-avoids-landmark-and-builder-turret-row-720p.png",
            "03b-unscrolled-builder-grid-default-first-page-115x.png",
            "03b-scrolled-banner-avoids-landmark-and-builder-turret-row-115x.png",
            "04-settlement-0015-duration-parity-and-elimination-step-inset-cross.png",
            "06a-colorblind-10seat-player-perspective-multi-enemy-high-hp-bars.png",
            "06b-colorblind-10seat-postmatch-distinct-4d-curves.png",
            "07a-devmode-f3b-collision-boxes-positive-control.png",
            "07b-f10-cinema-keep-map-text-zero-boxes-bars-ripples.png",
            "07c-f10-cinema-pure-empty-frame.png",
            "07d-esc-restored-hud-and-f3b-boxes.png",
        )

        try {
            MatchPlayerColors.colorblindModeEnabled = false
            ResourceImagePackApplicationFixture().use { fixture ->
                val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        colorblindPalette = false,
                        uiScaleMultiplier = 1.0f,
                        inputControlMode = InputControlMode.FORCE_DESKTOP,
                        touchPresetChosen = true,
                        enabledResourcePacks = listOfNotNull(
                            source?.let { VisualAssetSource.ORIGINAL.resourcePackId },
                            UserSettings.BASE_RESOURCE_PACK_ID,
                        ),
                    )
                }
                val sounds = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float) = 0L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val screen = BootstrapScreen(
                    initialRoot = core,
                    touchControls = false,
                    visualSettings = settings,
                    soundFactory = sounds,
                    development = true,
                    initialContent = false,
                    openSetup = false,
                    userSettingsStore = store,
                    diagnosticsDirectory = fixture.root.resolve("diagnostics"),
                )
                val tenSeatDualFrontFile = writeTenSeatDualFrontMap(root, fixture.root.resolve("ten_seat_dual_front.map"))
                val tenSeatMapFile = writeTenSeatArenaMap(fixture.root.resolve("ten_seat_colorblind_arena.map"))

                val width = 1280
                val height = 720
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P041-013 R3 Visual Gate")
                    setWindowedMode(width, height)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(false)
                    disableAudio(true)
                }
                val failure = AtomicReference<Throwable?>(null)
                val app = object : ApplicationAdapter() {
                    var phase = 0
                    var frames = 0
                    lateinit var replaySurrenderPath: Path

                    override fun create() {
                        try {
                            screen.create()
                            UiStrings.currentLanguage = UiLanguage.ZH
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun resize(w: Int, h: Int) = screen.resize(w, h)

                    private fun shot(name: String) {
                        repeat(3) { screen.render() }
                        savePng(captureDir.resolve(name), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                    }

                    private fun selectCustomMapInLobby(mapPath: Path) {
                        screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                        val origDir = screen.packSettings.currentOriginalDirectory()
                        check(screen.skirmishMapState.selectPath(mapPath.toString(), origDir)) {
                            "Failed to select custom map $mapPath: ${screen.skirmishMapState.error}"
                        }
                        screen.launchCoordinator.lobbyExplicitMapChosen = true
                        val sel = checkNotNull(screen.skirmishMapState.selected)
                        val entry = OutGameMapCatalog.findByIdOrPath(sel.path.toString())
                            ?: OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                        screen.skirmishLobbyScreen.applySelectedMap(entry)
                    }

                    override fun render() {
                        try {
                            screen.render()
                            check(++frames < 4800) { "Timed out in phase=$phase err=${screen.launchCoordinator.loadError}" }
                            if (screen.launchCoordinator.loading || screen.visualState?.busy == true) {
                                Thread.sleep(8)
                                return
                            }
                            when (phase) {
                                0 -> {
                                    if (frames < 5 || !screen.presentationReady) return
                                    val pack = builtInSavePack()
                                    replaySurrenderPath = screen.replayControls.archive().storeDirect(buildSurrenderTimelineReplay(pack))
                                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                    val lobby = screen.skirmishLobbyScreen
                                    val dualEntry = OutGameMapCatalog.entries(MapPickerFilter.ALL).first {
                                        it.id.contains("dual_front_transfer", ignoreCase = true) ||
                                            it.slug.contains("dual_front_transfer", ignoreCase = true)
                                    }
                                    screen.launchCoordinator.lobbyExplicitMapChosen = true
                                    lobby.applySelectedMap(dualEntry)
                                    while (lobby.lobbyState.seats.size > 2) {
                                        lobby.lobbyState.removeOrKickSeat(lobby.lobbyState.seats.lastIndex)
                                    }
                                    val base2 = lobby.lobbyState.buildLaunchConfig()
                                    screen.launchCoordinator.launchFromSkirmishLobby(
                                        base2.copy(fogMode = SkirmishFogMode.NONE, randomSeed = 410101L),
                                    )
                                    frames = 0
                                    phase = 10
                                }
                                10 -> {
                                    val live2 = screen.activeMatchSession ?: return
                                    if (live2.isReplaySession) return
                                    repeat(270) { live2.tick() }
                                    screen.watchCurrentMatchReplay()
                                    frames = 0
                                    phase = 1
                                }
                                1 -> {
                                    // 01a: Exact same camera (480, 320, zoom=1.15) on 2-seat dual_front_transfer replay @ 0.5x!
                                    val rep = screen.activeMatchSession ?: return
                                    if (!rep.isReplaySession) return
                                    rep.seekReplayTo(255L)
                                    rep.replayController?.selectSpeed(ReplaySpeed.HALF)
                                    screen.inGameScreen.stepClock.setPaused(true)
                                    val proj = checkNotNull(screen.inGameScreen.graphics?.projection)
                                    proj.restoreCamera(MapCamera(Position(480.0, 320.0), 1.15))
                                    screen.inGameScreen.onHudDirty()
                                    repeat(30) { screen.render() }
                                    shot("01a-replay-2seat-east-landmark-inside-safe-zone-and-sole-05x.png")

                                    val eastBounds = assertNotNull(
                                        screen.inGameScreen.renderPipeline.worldTextOverlay.lastDrawnBoundsForTest["obj-text:sign_portal_east"]
                                            ?: screen.inGameScreen.renderPipeline.worldTextOverlay.lastDrawnBoundsForTest.entries
                                                .firstOrNull { it.key.contains("east", ignoreCase = true) }?.value,
                                        "East landmark must be drawn inside safe battlefield zone",
                                    )
                                    val sidebarLeftBf = screen.inGameScreen.hudOverlay.layout.sidebarLeft
                                    assertTrue(
                                        eastBounds.x + eastBounds.width <= sidebarLeftBf - 4f,
                                        "V03a guard: east landmark $eastBounds must stay strictly left of sidebarLeft=$sidebarLeftBf",
                                    )
                                    val westText01a = rep.observation.worldTexts.firstOrNull { it.id.contains("west", ignoreCase = true) }
                                    val westBounds01a = screen.inGameScreen.renderPipeline.worldTextOverlay.lastDrawnBoundsForTest.entries
                                        .firstOrNull { it.key.contains("west", ignoreCase = true) }?.value
                                    if (westText01a != null && westBounds01a != null) {
                                        val ax = proj.x(westText01a.position.x)
                                        val ay = proj.y(westText01a.position.y)
                                        val nx = ax.coerceIn(westBounds01a.x, westBounds01a.x + westBounds01a.width)
                                        val ny = ay.coerceIn(westBounds01a.y, westBounds01a.y + westBounds01a.height)
                                        val edgeDist = kotlin.math.hypot(ax - nx, ay - ny)
                                        assertTrue(
                                            edgeDist <= 64f,
                                            "A04 guard (01a): west landmark $westBounds01a drifted ${edgeDist}px from anchor ($ax,$ay)",
                                        )
                                    }

                                    screen.launchCoordinator.leaveMatch()
                                    selectCustomMapInLobby(tenSeatDualFrontFile)
                                    val lobby = screen.skirmishLobbyScreen
                                    while (lobby.lobbyState.seats.size < 10) {
                                        check(lobby.lobbyState.addAiSeat() != null)
                                    }
                                    val base10 = lobby.lobbyState.buildLaunchConfig()
                                    screen.launchCoordinator.launchFromSkirmishLobby(
                                        base10.copy(fogMode = SkirmishFogMode.NONE, randomSeed = 410102L),
                                    )
                                    frames = 0
                                    phase = 20
                                }
                                20 -> {
                                    val live10 = screen.activeMatchSession ?: return
                                    if (live10.isReplaySession) return
                                    repeat(270) { live10.tick() }
                                    screen.watchCurrentMatchReplay()
                                    frames = 0
                                    phase = 2
                                }
                                2 -> {
                                    val rep = screen.activeMatchSession ?: return
                                    if (!rep.isReplaySession) return
                                    rep.seekReplayTo(255L)
                                    rep.replayController?.selectSpeed(ReplaySpeed.HALF)
                                    screen.inGameScreen.stepClock.setPaused(true)
                                    val proj = checkNotNull(screen.inGameScreen.graphics?.projection)
                                    proj.restoreCamera(MapCamera(Position(290.0, 330.0), 1.72))
                                    screen.inGameScreen.onHudDirty()
                                    repeat(30) { screen.render() }
                                    shot("01b-replay-10seat-objective-clear-and-sole-05x-speed.png")
                                    val westText01b = rep.observation.worldTexts.firstOrNull { it.id.contains("west", ignoreCase = true) }
                                    val westBounds01b = screen.inGameScreen.renderPipeline.worldTextOverlay.lastDrawnBoundsForTest.entries
                                        .firstOrNull { it.key.contains("west", ignoreCase = true) }?.value
                                    if (westText01b != null && westBounds01b != null) {
                                        val ax = proj.x(westText01b.position.x)
                                        val ay = proj.y(westText01b.position.y)
                                        val nx = ax.coerceIn(westBounds01b.x, westBounds01b.x + westBounds01b.width)
                                        val ny = ay.coerceIn(westBounds01b.y, westBounds01b.y + westBounds01b.height)
                                        val edgeDist = kotlin.math.hypot(ax - nx, ay - ny)
                                        assertTrue(
                                            edgeDist <= 64f,
                                            "A04 guard (01b): west landmark $westBounds01b drifted ${edgeDist}px from anchor ($ax,$ay)",
                                        )
                                    }

                                    screen.launchCoordinator.leaveMatch()
                                    screen.launchCoordinator.replay(replaySurrenderPath)
                                    frames = 0
                                    phase = 3
                                }
                                3 -> {
                                    val rep = screen.activeMatchSession ?: return
                                    if (!rep.isReplaySession) return
                                    rep.seekReplayTo(940L)
                                    screen.inGameScreen.stepClock.setPaused(true)
                                    screen.inGameScreen.replayChartOpen = true
                                    screen.inGameScreen.hudReplayChartOverlay.selectMetric(MatchTimelineMetric.TOTAL_INCOME)
                                    screen.inGameScreen.hudReplayChartOverlay.setHoverSampleForTest(2)
                                    screen.pushMatchFeedEntry(
                                        bodyText = "AI 2 已投降退出对局，残余建筑正在自毁清理",
                                        category = MatchFeedCategory.SEAT_STATUS,
                                        isAlert = true,
                                    )
                                    screen.inGameScreen.onHudDirty()
                                    shot("02-replay-chart-open-surrender-feed-above-chart.png")

                                    screen.launchCoordinator.leaveMatch()
                                    screen.skirmishMapState.clear()
                                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                    val lobby = screen.skirmishLobbyScreen
                                    val dualEntry = OutGameMapCatalog.entries(MapPickerFilter.ALL).first {
                                        it.id.contains("dual_front_transfer", ignoreCase = true) ||
                                            it.slug.contains("dual_front_transfer", ignoreCase = true)
                                    }
                                    screen.launchCoordinator.lobbyExplicitMapChosen = true
                                    lobby.applySelectedMap(dualEntry)
                                    while (lobby.lobbyState.seats.size > 2) {
                                        lobby.lobbyState.removeOrKickSeat(lobby.lobbyState.seats.lastIndex)
                                    }
                                    val baseDual = lobby.lobbyState.buildLaunchConfig()
                                    screen.launchCoordinator.launchFromSkirmishLobby(
                                        baseDual.copy(
                                            fogMode = SkirmishFogMode.NONE,
                                            moreRules = baseDual.moreRules.copy(developerMode = true),
                                            randomSeed = 41010L,
                                        ),
                                    )
                                    frames = 0
                                    phase = 4
                                }
                                4 -> {
                                    // 03a & 03b: Exact same builder (185, 295) & camera (300, 360, zoom=1.75) as R2!
                                    // Capture BOTH default unscrolled first page AND scrolled turret bottom row at 720p (1.0x) and 1.15x!
                                    val live = screen.activeMatchSession ?: return
                                    if (live.isReplaySession) return
                                    screen.inGameScreen.stepClock.setPaused(false)
                                    live.submitSandboxCommand("/rule disableAi * true")
                                    live.submitSandboxCommand("/spawn builder 185 295 p1")
                                    repeat(12) { live.tick() }
                                    val builder = live.observation.units.first {
                                        it.alive && it.ownerPlayerId == live.localPlayerId && it.typeId == "builder"
                                    }
                                    live.selectBox(
                                        Position(builder.position.x - 18.0, builder.position.y - 18.0),
                                        Position(builder.position.x + 18.0, builder.position.y + 18.0),
                                    )
                                    val proj = checkNotNull(screen.inGameScreen.graphics?.projection)
                                    proj.restoreCamera(MapCamera(Position(300.0, 360.0), 1.75))
                                    screen.inGameScreen.onHudDirty()
                                    repeat(15) { screen.render() }

                                    // Programmatic verification of V03b & V03c at both 1.0x and 1.15x (unscrolled AND scrolled):
                                    // west landmark AND TOP_CENTER counter panel must have zero overlap with full selected builder + HP outer border!
                                    fun assertWestLandmarkAndCounterClear(scaleLabel: String) {
                                        val westBounds = assertNotNull(
                                            screen.inGameScreen.renderPipeline.worldTextOverlay.lastDrawnBoundsForTest.entries
                                                .firstOrNull { it.key.contains("west", ignoreCase = true) }?.value,
                                            "West landmark must be drawn ($scaleLabel)",
                                        )
                                        val bNow = live.observation.units.first { it.unitId == builder.unitId }
                                        val def = live.scenario.unitDefinitions.getValue(bNow.typeId)
                                        val bx = proj.x(bNow.position.x)
                                        val by = proj.y(bNow.position.y)
                                        val rad = (def.displayRadius * proj.scale).toFloat()
                                        val barW = (rad * 2f).coerceIn(18f, 68f)
                                        val halfW = maxOf(rad + 5.5f, barW * 0.5f) + 1.5f
                                        // Full health bar outer border sits at [bx - barW/2 - 1, bx + barW/2 + 1] x [by + rad + 2.5, by + rad + 9.5]
                                        val hpOuterBox = com.badlogic.gdx.math.Rectangle(
                                            bx - barW * 0.5f - 1.5f,
                                            by + rad + 2.5f,
                                            barW + 3f,
                                            7.5f,
                                        )
                                        val unitBox = com.badlogic.gdx.math.Rectangle(bx - halfW, by - rad - 5.5f, halfW * 2f, rad * 2f + 16f)
                                        assertFalse(
                                            westBounds.overlaps(unitBox),
                                            "V03b guard ($scaleLabel): west landmark $westBounds overlapped selected builder+HP $unitBox",
                                        )
                                        val counterStageRect = assertNotNull(
                                            screen.inGameScreen.hudOverlay.screenTextOverlay.lastPlacedRectsForTest.entries
                                                .firstOrNull { it.key.startsWith("scr:") }?.value,
                                            "TOP_CENTER counter panel must be drawn ($scaleLabel)",
                                        )
                                        val stagePerWorldX = screen.viewport.worldWidth / screen.battlefieldWidth
                                        val stagePerWorldY = screen.viewport.worldHeight / screen.battlefieldHeight
                                        val counterBfRect = com.badlogic.gdx.math.Rectangle(
                                            counterStageRect.x / stagePerWorldX,
                                            counterStageRect.y / stagePerWorldY,
                                            counterStageRect.width / stagePerWorldX,
                                            counterStageRect.height / stagePerWorldY,
                                        )
                                        assertFalse(
                                            counterBfRect.overlaps(hpOuterBox),
                                            "V03c guard ($scaleLabel): TOP_CENTER counter $counterBfRect overlapped builder full HP outer border $hpOuterBox",
                                        )
                                        assertFalse(
                                            counterBfRect.overlaps(unitBox),
                                            "V03c guard ($scaleLabel): TOP_CENTER counter $counterBfRect overlapped selected builder+HP box $unitBox",
                                        )
                                        assertFalse(
                                            westBounds.overlaps(counterBfRect),
                                            "V03c guard ($scaleLabel): west landmark $westBounds overlapped TOP_CENTER counter $counterBfRect",
                                        )
                                    }

                                    val pane720 = screen.inGameScreen.hudActionPanel.scrollActor as ScrollPane
                                    pane720.layout()
                                    pane720.scrollY = 0f
                                    pane720.updateVisualScroll()
                                    shot("03a-unscrolled-builder-grid-default-first-page-720p.png")
                                    assertWestLandmarkAndCounterClear("1.0x-unscrolled")

                                    val scrollTurretToBottomRow = {
                                        val pane = screen.inGameScreen.hudActionPanel.scrollActor as ScrollPane
                                        pane.layout()
                                        val turretActor = screen.inGameScreen.hudActionPanel.keyActorById("choose-construction:c_turret_t1")
                                        if (turretActor != null) {
                                            pane.scrollY = (pane.maxY - turretActor.y).coerceIn(0f, pane.maxY)
                                            pane.updateVisualScroll()
                                        }
                                    }
                                    scrollTurretToBottomRow()
                                    shot("03a-scrolled-banner-avoids-landmark-and-builder-turret-row-720p.png")
                                    assertWestLandmarkAndCounterClear("1.0x-scrolled")

                                    // Switch to genuine 1.15x UI scale: capture BOTH unscrolled default first page AND scrolled turret row!
                                    screen.setUserScaleMultiplier(1.15f)
                                    proj.restoreCamera(MapCamera(Position(300.0, 360.0), 1.75))
                                    screen.inGameScreen.onHudDirty()
                                    repeat(3) { screen.render() }
                                    val pane115 = screen.inGameScreen.hudActionPanel.scrollActor as ScrollPane
                                    pane115.layout()
                                    pane115.scrollY = 0f
                                    pane115.updateVisualScroll()
                                    shot("03b-unscrolled-builder-grid-default-first-page-115x.png")
                                    assertWestLandmarkAndCounterClear("1.15x-unscrolled")

                                    scrollTurretToBottomRow()
                                    shot("03b-scrolled-banner-avoids-landmark-and-builder-turret-row-115x.png")
                                    assertWestLandmarkAndCounterClear("1.15x-scrolled")

                                    screen.setUserScaleMultiplier(1.0f)
                                    frames = 0
                                    phase = 5
                                }
                                5 -> {
                                    // 07a..07d: F3+B positive control -> F10 keep map text -> F10 pure empty frame -> Esc restore
                                    val live = checkNotNull(screen.activeMatchSession)
                                    screen.inGameScreen.stepClock.setPaused(false)
                                    live.submitSandboxCommand("/rule disableAi * true")
                                    live.submitSandboxCommand("/spawn builder 185 255 p1")
                                    live.submitSandboxCommand("/spawn builder 295 255 p2")
                                    live.submitSandboxCommand("/spawn landFactory 325 305 p2")
                                    live.tick()
                                    for (u in live.observation.units.filter { it.alive && it.position.x in 160.0..360.0 }) {
                                        val chip = if (u.typeId == "landFactory") 140 else 22
                                        live.submitSandboxCommand("/damage ${u.unitId} $chip")
                                    }
                                    live.tick()
                                    val p1Builder = live.observation.units.first {
                                        it.alive && it.ownerPlayerId == "p1" && it.typeId == "builder"
                                    }
                                    live.selectBox(
                                        Position(p1Builder.position.x - 24.0, p1Builder.position.y - 24.0),
                                        Position(p1Builder.position.x + 24.0, p1Builder.position.y + 24.0),
                                    )
                                    live.emitOrderRipple(Position(250.0, 290.0), OrderRippleKind.MOVE)
                                    live.emitOrderRipple(Position(295.0, 278.0), OrderRippleKind.ATTACK_MOVE)
                                    val proj = checkNotNull(screen.inGameScreen.graphics?.projection)
                                    proj.restoreCamera(MapCamera(Position(285.0, 220.0), 1.85))

                                    val gen = screen.launchCoordinator.generation
                                    if (!screen.inGameScreen.debugLayerState.enabled) {
                                        screen.inGameScreen.toggleDebugLayer(gen)
                                    }
                                    if (!screen.inGameScreen.debugLayerState.showBoxes) {
                                        screen.inGameScreen.toggleDebugSubLayer("boxes", gen)
                                    }
                                    fun assertDebugPillsClearOfHudAndLandmarks(shotLabel: String) {
                                        val debugPills = screen.inGameScreen.hudDebugOverlay.pillBoundsStage
                                        assertTrue(debugPills.size >= 10, "$shotLabel: expected >= 10 F3 debug pills, got ${debugPills.size}")
                                        val bannerOv = screen.inGameScreen.hudOverlay.tacticalBannerOverlay
                                        val screenRects = screen.inGameScreen.hudOverlay.screenTextOverlay.lastPlacedRectsForTest
                                        assertTrue(screenRects.isNotEmpty(), "$shotLabel: expected active screenTexts/objectives")
                                        val stagePerWorldX = screen.viewport.worldWidth / screen.battlefieldWidth
                                        val stagePerWorldY = screen.viewport.worldHeight / screen.battlefieldHeight
                                        for ((pIdx, pill) in debugPills.withIndex()) {
                                            if (bannerOv.hasPlacedBannerForTest) {
                                                assertFalse(
                                                    bannerOv.lastPlacedRectForTest.overlaps(pill),
                                                    "V03d ($shotLabel): tactical banner ${bannerOv.lastPlacedRectForTest} overlapped F3 debug pill #$pIdx $pill",
                                                )
                                            }
                                            for ((sKey, sRect) in screenRects) {
                                                assertFalse(
                                                    sRect.overlaps(pill),
                                                    "V03d ($shotLabel): screenText '$sKey' $sRect overlapped F3 debug pill #$pIdx $pill",
                                                )
                                                if (bannerOv.hasPlacedBannerForTest) {
                                                    assertFalse(
                                                        sRect.overlaps(bannerOv.lastPlacedRectForTest),
                                                        "V03d ($shotLabel): screenText '$sKey' $sRect overlapped banner ${bannerOv.lastPlacedRectForTest}",
                                                    )
                                                }
                                            }
                                            val pillBf = com.badlogic.gdx.math.Rectangle(
                                                pill.x / stagePerWorldX,
                                                pill.y / stagePerWorldY,
                                                pill.width / stagePerWorldX,
                                                pill.height / stagePerWorldY,
                                            )
                                            for ((wKey, wRect) in screen.inGameScreen.renderPipeline.worldTextOverlay.lastDrawnBoundsForTest) {
                                                assertFalse(
                                                    wRect.overlaps(pillBf),
                                                    "V03d ($shotLabel): world landmark '$wKey' $wRect overlapped F3 debug pill #$pIdx $pillBf",
                                                )
                                            }
                                        }
                                    }

                                    screen.inGameScreen.onHudDirty()
                                    shot("07a-devmode-f3b-collision-boxes-positive-control.png")
                                    assertDebugPillsClearOfHudAndLandmarks("07a")

                                    live.emitOrderRipple(Position(255.0, 290.0), OrderRippleKind.MOVE)
                                    checkNotNull(Gdx.input.inputProcessor).keyDown(Input.Keys.F10)
                                    checkNotNull(Gdx.input.inputProcessor).keyUp(Input.Keys.F10)
                                    screen.inGameScreen.onHudDirty()
                                    shot("07b-f10-cinema-keep-map-text-zero-boxes-bars-ripples.png")

                                    live.emitOrderRipple(Position(295.0, 278.0), OrderRippleKind.ATTACK_MOVE)
                                    screen.inGameScreen.directorController.toggleCinemaHideMapText()
                                    screen.inGameScreen.onHudDirty()
                                    shot("07c-f10-cinema-pure-empty-frame.png")

                                    checkNotNull(Gdx.input.inputProcessor).keyDown(Input.Keys.ESCAPE)
                                    checkNotNull(Gdx.input.inputProcessor).keyUp(Input.Keys.ESCAPE)
                                    live.emitOrderRipple(Position(255.0, 290.0), OrderRippleKind.PATROL)
                                    screen.inGameScreen.onHudDirty()
                                    shot("07d-esc-restored-hud-and-f3b-boxes.png")
                                    assertDebugPillsClearOfHudAndLandmarks("07d")

                                    if (screen.inGameScreen.debugLayerState.enabled) {
                                        screen.inGameScreen.toggleDebugLayer(gen)
                                    }

                                    screen.launchCoordinator.leaveMatch()
                                    selectCustomMapInLobby(tenSeatMapFile)
                                    val lobby = screen.skirmishLobbyScreen
                                    while (lobby.lobbyState.seats.size > 3) {
                                        lobby.lobbyState.removeOrKickSeat(lobby.lobbyState.seats.lastIndex)
                                    }
                                    while (lobby.lobbyState.seats.size < 3) {
                                        lobby.lobbyState.addAiSeat()
                                    }
                                    val base3 = lobby.lobbyState.buildLaunchConfig()
                                    screen.launchCoordinator.launchFromSkirmishLobby(
                                        base3.copy(
                                            winMode = SkirmishWinMode.ELIMINATION,
                                            moreRules = base3.moreRules.copy(developerMode = true),
                                            randomSeed = 410104L,
                                        ),
                                    )
                                    frames = 0
                                    phase = 6
                                }
                                6 -> {
                                    val live = screen.activeMatchSession ?: return
                                    screen.inGameScreen.stepClock.setPaused(true)
                                    live.submitSandboxCommand("/spawn c_tank 220 230 p1")
                                    live.submitSandboxCommand("/spawn c_tank 245 230 p1")
                                    live.submitSandboxCommand("/spawn c_tank 480 200 p2")
                                    for (s in 1..920) {
                                        if (s == 250) {
                                            live.submitSandboxCommand("/credits p1 +1600")
                                            live.submitSandboxCommand("/credits p2 +900")
                                        }
                                        if (s == 470) {
                                            live.submitSandboxCommand("/destroy @e[owner=p3]")
                                        }
                                        if (s == 720) {
                                            live.submitSandboxCommand("/credits p1 +1800")
                                        }
                                        if (s == 920) {
                                            live.submitSandboxCommand("/destroy @e[owner=p2]")
                                        }
                                        live.tick()
                                        if (live.isMatchFinished) break
                                    }
                                    while (!live.isMatchFinished && live.observation.stepIndex < 925L) {
                                        live.tick()
                                    }
                                    assertTrue(live.isMatchFinished)
                                    screen.render()
                                    screen.inGameScreen.settlementOverlay.skipBannerToExpanded()
                                    screen.inGameScreen.settlementOverlay.selectReportTab(SettlementReportTab.TIMELINE)
                                    screen.inGameScreen.settlementOverlay.timelineChartPanel.selectMetric(MatchTimelineMetric.ARMY_VALUE)
                                    screen.inGameScreen.onHudDirty()
                                    shot("04-settlement-0015-duration-parity-and-elimination-step-inset-cross.png")

                                    // Launch 10-seat colorblind player-perspective match & post-match curves
                                    screen.launchCoordinator.leaveMatch()
                                    MatchPlayerColors.colorblindModeEnabled = true
                                    store.update { it.copy(colorblindPalette = true) }
                                    screen.settingsScreen.syncControlsFromStore()
                                    selectCustomMapInLobby(tenSeatMapFile)
                                    val lobby = screen.skirmishLobbyScreen
                                    while (lobby.lobbyState.seats.size < 10) {
                                        check(lobby.lobbyState.addAiSeat() != null)
                                    }
                                    val base10 = lobby.lobbyState.buildLaunchConfig()
                                    screen.launchCoordinator.launchFromSkirmishLobby(
                                        base10.copy(
                                            fogMode = SkirmishFogMode.BASIC_TERRAIN,
                                            winMode = SkirmishWinMode.ELIMINATION,
                                            moreRules = base10.moreRules.copy(developerMode = true),
                                            randomSeed = 410106L,
                                        ),
                                    )
                                    frames = 0
                                    phase = 7
                                }
                                7 -> {
                                    val live = screen.activeMatchSession ?: return
                                    assertFalse(live.isAllAiSpectator)
                                    assertEquals("p1", live.localPlayerId)
                                    screen.inGameScreen.stepClock.setPaused(false)
                                    live.submitSandboxCommand("/rule disableAi * true")
                                    val showcaseSeats = listOf("p1", "p2", "p3", "p4", "p5", "p6", "p7")
                                    showcaseSeats.forEachIndexed { idx, pid ->
                                        val col = idx % 4
                                        val row = idx / 4
                                        val ux = 285 + col * 52
                                        val uy = 248 + row * 56
                                        live.submitSandboxCommand("/spawn builder $ux $uy $pid")
                                        live.submitSandboxCommand("/spawn landFactory ${220 + idx * 155} ${if (idx < 5) 430 else 570} $pid")
                                    }
                                    for (seatIdx in 1..10) {
                                        val pid = "p$seatIdx"
                                        repeat(seatIdx) { k ->
                                            val sx = (140 + seatIdx * 115 + (k % 3) * 26).coerceIn(80, 1360)
                                            val sy = if (seatIdx <= 5) 120 + (k / 3) * 26 else 840 - (k / 3) * 26
                                            live.submitSandboxCommand("/spawn c_tank $sx $sy $pid")
                                        }
                                    }
                                    repeat(3) { live.tick() }
                                    for (u in live.observation.units.filter { it.alive && it.typeId == "builder" && it.position.y in 220.0..340.0 }) {
                                        live.submitSandboxCommand("/damage ${u.unitId} 22")
                                    }
                                    repeat(2) { live.tick() }
                                    val proj = checkNotNull(screen.inGameScreen.graphics?.projection)
                                    proj.restoreCamera(MapCamera(Position(360.0, 275.0), 2.05))
                                    screen.inGameScreen.onHudDirty()
                                    shot("06a-colorblind-10seat-player-perspective-multi-enemy-high-hp-bars.png")

                                    for (s in 1..920) {
                                        if (s == 10 || s == 310 || s == 610 || s == 890) {
                                            for (seatIdx in 1..10) {
                                                live.submitSandboxCommand("/credits p$seatIdx +${seatIdx * 650}")
                                            }
                                        }
                                        if (s == 918) {
                                            live.submitSandboxCommand("/outcome victory player:p1")
                                        }
                                        live.tick()
                                        if (live.isMatchFinished) break
                                    }
                                    assertTrue(live.isMatchFinished)
                                    screen.render()
                                    screen.inGameScreen.settlementOverlay.skipBannerToExpanded()
                                    screen.inGameScreen.settlementOverlay.selectReportTab(SettlementReportTab.TIMELINE)
                                    screen.inGameScreen.settlementOverlay.timelineChartPanel.selectMetric(MatchTimelineMetric.TOTAL_INCOME)
                                    screen.inGameScreen.settlementOverlay.timelineChartPanel.setHoverSampleForTest(3)
                                    screen.inGameScreen.onHudDirty()
                                    shot("06b-colorblind-10seat-postmatch-distinct-4d-curves.png")
                                    Gdx.app.exit()
                                }
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        runCatching { screen.dispose() }
                    }
                }
                Lwjgl3Application(app, cfg)
                failure.get()?.let { throw it }
            }

            for (name in expectedFiles) {
                val f = captureDir.resolve(name)
                assertTrue(Files.isRegularFile(f) && Files.size(f) > 8_192L, "Missing or empty R3 visual capture: $f")
            }
        } finally {
            if (userCaptureDir == null) {
                runCatching { captureDir.toFile().deleteRecursively() }
            }
            MatchPlayerColors.colorblindModeEnabled = savedCb
            UiStrings.currentLanguage = savedLang
        }
    }
}
