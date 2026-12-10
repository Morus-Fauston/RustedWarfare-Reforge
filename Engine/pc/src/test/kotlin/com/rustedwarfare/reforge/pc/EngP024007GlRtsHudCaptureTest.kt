package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL verification & `1920×1080` visual capture for `ENG-P024-007`:
 * 1. Verifies multi-type selection `typeChips`, multi-factory synchronized production count badge,
 *    top-left lightweight idle-builder pill, 5-key adaptive common command bar with active `Hold (D)`,
 *    and steady-state HUD dirty gate (`hudLayoutRecomputes == 0`, `tooltipConstructions == 0`,
 *    `toFrontCalls == 0`) inside a real LWJGL3 OpenGL context (preferring local verified original
 *    visual pack when present, with automatic built-in fallback).
 * 2. When `-Deng.p024.007.capture.dir` / `ENG_P024_007_CAPTURE_DIR` is set, captures 4 PNGs:
 *    - `01-empty-hud-idle-builders-badge.png`
 *    - `02-multi-select-typechips-hold-d.png`
 *    - `03-multi-factory-sync-queue-badge.png`
 *    - `04-typechip-filtered-tanks-hold.png`
 */
@Tag("gl-visual")
class EngP024007GlRtsHudCaptureTest {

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

    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        @Suppress("UNCHECKED_CAST")
        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
        val coords = assertNotNull(uiButtons[actionId], "Missing '$actionId' in uiButtons: ${uiButtons.keys}")
        val sx = coords.getValue("x")
        val sy = coords.getValue("y")
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    @Test
    fun realGlRtsSelectionMultiFactoryIdleBadgeAndHoldVisualVerification() {
        val captureDir = (System.getProperty("eng.p024.007.capture.dir") ?: System.getenv("ENG_P024_007_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720

        ResourceImagePackApplicationFixture().use { fixture ->
            val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
            val steamTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Two Sides Remake (10p).tmx")
            val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(steamTmx)

            val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                .map { it.toAbsolutePath().normalize() }
                .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
            val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

            val launchArgs = if (hasSteam) {
                arrayOf("--original-assets", steamRoot.toString())
            } else {
                emptyArray()
            }
            val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
            val visualIdentitySummary = if (hasSteam) {
                val prep = backend.prepare(backend.initialSelection)
                "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
            } else {
                "PLACEHOLDER(built-in)"
            }

            val fallbackTmx = TilesetAtlasResolver.builtInSkirmishMaps().first().path
            val chosenTmx = if (hasSteam) steamTmx else fallbackTmx
            val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings.json"))
            settingsStore.update {
                it.copy(
                    language = UiLanguage.ZH,
                    enabledResourcePacks = if (hasSteam) {
                        listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                    } else {
                        listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                    },
                )
            }

            val noopSoundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }

            val bootstrap = BootstrapScreen(
                initialRoot = reforgeCoreRoot,
                evidence = ClientEvidence.NONE,
                touchControls = false,
                visualSettings = backend,
                soundFactory = noopSoundFactory,
                development = true,
                initialContent = true,
                openSetup = true,
                initialSkirmishMap = chosenTmx,
                userSettingsStore = settingsStore,
            )

            val failure = AtomicReference<Throwable?>(null)
            val savedLang = UiStrings.currentLanguage
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("ENG-P024-007 GL RTS HUD Visual Verification")
                setWindowedMode(winW, winH)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
            }

            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private var phase = 0
                    private var waitFrames = 0
                    private var loadStartedNanos = 0L
                    private var anchor = Position(400.0, 400.0)
                    private val manifestLines = ArrayList<String>()

                    private fun captureIfEnabled(fileName: String, note: String) {
                        if (captureDir != null) {
                            val fbW = Gdx.graphics.backBufferWidth
                            val fbH = Gdx.graphics.backBufferHeight
                            val target = captureDir.resolve(fileName)
                            saveCurrentFramebufferPng(target, fbW, fbH)
                            manifestLines += "$fileName | ${fbW}x${fbH} | $note"
                        }
                    }

                    override fun create() {
                        bootstrap.create()
                        bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                        bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            when (phase) {
                                0 -> {
                                    // Wait for visual asset prep & skirmish lobby readiness
                                    val status = bootstrap.automationStatus()
                                    if (status["visualBusy"] == true) return
                                    if (status["canStart"] == true) {
                                        clickUiButton(bootstrap, "start-match")
                                        loadStartedNanos = System.nanoTime()
                                        phase = 1
                                    }
                                }
                                1 -> {
                                    val session = bootstrap.activeMatchSession
                                    if (session != null && session.isOpen) {
                                        val p1 = session.localPlayerId
                                        val p1Units = session.observation.units.filter { it.ownerPlayerId == p1 && it.alive }
                                        anchor = p1Units.firstOrNull()?.position ?: Position(400.0, 400.0)
                                        session.submitSandboxCommand("/credits $p1 +25000")
                                        session.tick()
                                        // Spawn each unit individually around anchor using a spiral of nearby offsets so terrain obstacles never reject the whole batch
                                        val offsets = listOf(
                                            -90.0 to -60.0, 0.0 to -75.0, 90.0 to -60.0,
                                            -90.0 to 65.0, -35.0 to 70.0, 35.0 to 70.0, 90.0 to 65.0,
                                            -140.0 to 0.0, 140.0 to 0.0, 0.0 to 110.0, -110.0 to 110.0, 110.0 to 110.0,
                                            -150.0 to -90.0, 150.0 to -90.0, -60.0 to -120.0, 60.0 to -120.0,
                                        )
                                        var offsetCursor = 0
                                        fun spawnNear(id: String, typeId: String) {
                                            while (offsetCursor < offsets.size) {
                                                val (dx, dy) = offsets[offsetCursor++]
                                                val pos = Position(anchor.x + dx, anchor.y + dy)
                                                val r = session.submitSandboxBatch(
                                                    SandboxCommand.SpawnBatch(
                                                        listOf(SandboxCommand.Deployment(id, SandboxCommand.Spawn(typeId, pos, p1, 0.0))),
                                                    ),
                                                )
                                                session.tick()
                                                val applied = bootstrap.deploymentReceipt(r.sequence) ?: r
                                                if (applied.status == SandboxCommandStatus.APPLIED || session.unitById(id) != null) return
                                            }
                                        }
                                        spawnNear("lf1", "landFactory")
                                        spawnNear("lf2", "landFactory")
                                        spawnNear("lf3", "landFactory")
                                        spawnNear("t1", "c_tank")
                                        spawnNear("t2", "c_tank")
                                        spawnNear("b1", "builder")
                                        spawnNear("b2", "builder")
                                        bootstrap.setCameraForAutomation(anchor.x, anchor.y, zoom = 1.25)
                                        waitFrames = 0
                                        phase = 2
                                    } else if (System.nanoTime() - loadStartedNanos > 30_000_000_000L) {
                                        error("Timed out waiting for skirmish session to load: ${bootstrap.automationStatus()}")
                                    }
                                }
                                2 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    session.tick()
                                    waitFrames++
                                    if (waitFrames >= 4) {
                                        // Ensure empty selection to verify empty-HUD discipline + idle builders pill
                                        session.select(Position(-1e9, -1e9), SelectionMode.REPLACE)
                                        assertTrue(session.selectedIds.isEmpty())
                                        assertTrue(session.idleBuilderCount >= 2, "Expected >=2 idle builders, got ${session.idleBuilderCount}")
                                        waitFrames = 0
                                        phase = 3
                                    }
                                }
                                3 -> {
                                    waitFrames++
                                    if (waitFrames >= 2) {
                                        @Suppress("UNCHECKED_CAST")
                                        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                        assertTrue("idle-builder-badge" in uiButtons, "Missing idle-builder-badge in uiButtons: ${uiButtons.keys}")
                                        captureIfEnabled(
                                            "01-empty-hud-idle-builders-badge.png",
                                            "Empty selection HUD留白 + 左上系统栏旁轻量化闲置建造者角标 ($visualIdentitySummary)",
                                        )
                                        // Box-select tanks + builders + factories for mixed selection typeChips + 5-key common command bar
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        session.selectBox(
                                            Position(anchor.x - 160, anchor.y - 130),
                                            Position(anchor.x + 190, anchor.y + 130),
                                        )
                                        // Box select prefers mobile units; also add a factory via shift-toggle to showcase 3 distinct chips
                                        val factoryUnit = session.observation.units.first {
                                            it.ownerPlayerId == session.localPlayerId && it.alive && it.typeId == "landFactory"
                                        }
                                        session.select(factoryUnit.position, SelectionMode.TOGGLE)
                                        session.holdPosition()
                                        assertTrue(session.isHoldPositionActive, "HoldPosition must be active after holdPosition()")
                                        waitFrames = 0
                                        phase = 4
                                    }
                                }
                                4 -> {
                                    waitFrames++
                                    if (waitFrames >= 2) {
                                        captureIfEnabled(
                                            "02-multi-select-typechips-hold-d.png",
                                            "多类型选区 typeChips + 含坚守(D)激活高亮的 5 键自适应共用命令行 + 闲置建造者角标 ($visualIdentitySummary)",
                                        )
                                        // Now select all 3 land factories and synchronously queue 1 tank across all 3
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        val factories = session.observation.units.filter {
                                            it.ownerPlayerId == session.localPlayerId && it.alive && it.typeId == "landFactory"
                                        }
                                        assertTrue(factories.size >= 3, "Expected >=3 land factories, got ${factories.size}")
                                        session.select(factories[0].position, SelectionMode.REPLACE)
                                        session.select(factories[1].position, SelectionMode.TOGGLE)
                                        session.select(factories[2].position, SelectionMode.TOGGLE)
                                        assertEquals(3, session.selectedIds.size)
                                        session.produce("c_tank")
                                        val aggCount = session.productionActions.single { it.typeId == "c_tank" }.count
                                        assertEquals(3, aggCount, "Aggregated production badge count across 3 factories must be 3")
                                        waitFrames = 0
                                        phase = 5
                                    }
                                }
                                5 -> {
                                    waitFrames++
                                    if (waitFrames >= 2) {
                                        captureIfEnabled(
                                            "03-multi-factory-sync-queue-badge.png",
                                            "3 座同类工厂同步排单：动作键角标显示合计排队数 3，队列行维持显示主选厂进度 ($visualIdentitySummary)",
                                        )
                                        // Steady-state dirty gate check on multi-factory + idle badge HUD
                                        bootstrap.resetHudPerfCounters()
                                        waitFrames = 0
                                        phase = 6
                                    }
                                }
                                6 -> {
                                    waitFrames++
                                    if (waitFrames >= 30) {
                                        val counters = bootstrap.hudPerfCounters()
                                        assertEquals(0L, counters["hudLayoutRecomputes"], "Steady-state HUD layout recomputes must be 0: $counters")
                                        assertEquals(0L, counters["tooltipConstructions"], "Steady-state tooltip constructions must be 0: $counters")
                                        assertEquals(0L, counters["toFrontCalls"], "Steady-state toFront calls must be 0: $counters")

                                        // Re-select mixed units, then filter via retainSelectedType("c_tank")
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        session.selectBox(
                                            Position(anchor.x - 160, anchor.y - 130),
                                            Position(anchor.x + 190, anchor.y + 130),
                                        )
                                        assertTrue(session.retainSelectedType("c_tank"))
                                        assertTrue(session.selectedIds.isNotEmpty() && session.selectedIds.all { session.unitById(it)?.typeId == "c_tank" })
                                        waitFrames = 0
                                        phase = 7
                                    }
                                }
                                7 -> {
                                    waitFrames++
                                    if (waitFrames >= 2) {
                                        captureIfEnabled(
                                            "04-typechip-filtered-tanks-hold.png",
                                            "经 typeChips 过滤仅保留坦克后的选区态 + 5 键自适应共用命令行坚守(D)高亮 ($visualIdentitySummary)",
                                        )
                                        if (captureDir != null) {
                                            Files.createDirectories(captureDir)
                                            val manifestPath = captureDir.resolve("capture-manifest.txt")
                                            Files.writeString(
                                                manifestPath,
                                                (listOf("visualAssets=$visualIdentitySummary") + manifestLines).joinToString("\n"),
                                                StandardCharsets.UTF_8,
                                            )
                                            println("[ENG-P024-007 GL CAPTURE] dir=$captureDir visualAssets=$visualIdentitySummary files=${manifestLines.size + 1}")
                                            manifestLines.forEach { println("  - $it") }
                                            println("  - $manifestPath")
                                        }
                                        Gdx.app.exit()
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        bootstrap.dispose()
                        UiStrings.currentLanguage = savedLang
                    }
                },
                config,
            )

            failure.get()?.let { throw it }
        }
    }
}
