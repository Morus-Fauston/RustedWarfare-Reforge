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
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BlueprintRecruitmentScope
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
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL verification & `1920×1080` visual capture for `ENG-P024-008`:
 * 1. Empty-HUD purity (only minimap + credits + discreet `B` global-build button) + always-visible
 *    pending blueprints (with amber upgraded-target `^^` chevron on T2 turret).
 * 2. `B` explicit global build panel expanded (dynamic alive-builder union + Rebuild/Erase-Plan keys).
 * 3. `C` composite blueprint stamp live green/red preview + target mode card with Tab T1 toggle hint.
 * 4. `R` quick-rebuild mode highlighting destroyed building ruins.
 * 5. `Alt+Right` cancel drag box & selected blueprint card + steady-state HUD zero-rebuild gate.
 */
@Tag("gl-visual")
class EngP024008GlBlueprintCaptureTest {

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
    fun realGlBlueprintAlwaysVisibleGlobalBuildPanelStampRebuildAndCancelCapture() {
        val captureDir = (System.getProperty("eng.p024.008.capture.dir") ?: System.getenv("ENG_P024_008_CAPTURE_DIR"))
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

            val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
            val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
            val visualIdentitySummary = if (hasSteam) {
                val prep = backend.prepare(backend.initialSelection)
                "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
            } else {
                "PLACEHOLDER(built-in)"
            }

            val chosenTmx = if (hasSteam) steamTmx else TilesetAtlasResolver.builtInSkirmishMaps().first().path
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
                setTitle("ENG-P024-008 GL Blueprint & MDT Visual Verification")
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
                    private var turretPos = Position(400.0, 400.0)
                    private var bp1Pos = Position(400.0, 400.0)

                    private fun captureIfEnabled(fileName: String, note: String) {
                        if (captureDir != null) {
                            val fbW = Gdx.graphics.backBufferWidth
                            val fbH = Gdx.graphics.backBufferHeight
                            val target = captureDir.resolve(fileName)
                            saveCurrentFramebufferPng(target, fbW, fbH)
                            manifestLines += "$fileName | ${fbW}x${fbH} | $note"
                        }
                    }

                    private fun worldToScreen(wx: Double, wy: Double): Pair<Int, Int> {
                        @Suppress("UNCHECKED_CAST")
                        val w2s = bootstrap.automationStatus()["worldToScreen"] as Map<String, Double>
                        val sx = kotlin.math.round(w2s.getValue("offsetX") + wx * w2s.getValue("scaleX")).toInt()
                        val sy = kotlin.math.round(w2s.getValue("offsetY") + wy * w2s.getValue("scaleY")).toInt()
                        return sx to sy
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
                                        // Give moderate credits and park builders in HoldPosition so blueprints remain visible on screen for capture
                                        session.submitSandboxCommand("/credits $p1 +15000")
                                        session.tick()
                                        val offsets = listOf(
                                            -80.0 to -60.0, 80.0 to -60.0, -80.0 to 60.0, 80.0 to 60.0,
                                            -140.0 to 0.0, 140.0 to 0.0, 0.0 to -100.0, 0.0 to 100.0,
                                        )
                                        var idx = 0
                                        fun spawnNear(id: String, typeId: String): Position? {
                                            while (idx < offsets.size) {
                                                val (dx, dy) = offsets[idx++]
                                                val pos = Position(anchor.x + dx, anchor.y + dy)
                                                val r = session.submitSandboxBatch(
                                                    SandboxCommand.SpawnBatch(
                                                        listOf(SandboxCommand.Deployment(id, SandboxCommand.Spawn(typeId, pos, p1, 0.0))),
                                                    ),
                                                )
                                                session.tick()
                                                val applied = bootstrap.deploymentReceipt(r.sequence) ?: r
                                                if (applied.status == SandboxCommandStatus.APPLIED || session.unitById(id) != null) {
                                                    return session.unitById(id)?.position ?: pos
                                                }
                                            }
                                            return null
                                        }
                                        turretPos = spawnNear("bt2", "c_turret_t2_gun") ?: Position(anchor.x - 80.0, anchor.y - 60.0)
                                        spawnNear("bt1", "c_turret_t1")
                                        spawnNear("bf1", "landFactory")
                                        // Put all builders into holdPosition so they don't immediately finish the blueprints before screenshot 1-5
                                        for (u in session.observation.units) {
                                            if (u.alive && u.ownerPlayerId == p1 && u.typeId == "builder") {
                                                session.select(u.position, SelectionMode.REPLACE)
                                                session.holdPosition()
                                            }
                                        }
                                        // Place 3 blueprints (including an upgraded T2 gun turret with ^^ amber badge) using spiral probe so T2 ALWAYS places cleanly
                                        val bpSearchOffsets = listOf(
                                            -120.0 to -120.0, -40.0 to -120.0, 40.0 to -120.0, -140.0 to -40.0,
                                            -140.0 to 40.0, 150.0 to -90.0, 120.0 to 90.0, 0.0 to 130.0,
                                            -100.0 to 130.0, 100.0 to 130.0, 160.0 to 0.0, 160.0 to -50.0,
                                        )
                                        val placedCoords = ArrayList<Position>()
                                        var bpCursor = 0
                                        for (tId in listOf("c_turret_t2_gun", "c_turret_t1", "landFactory")) {
                                            while (bpCursor < bpSearchOffsets.size) {
                                                val (dx, dy) = bpSearchOffsets[bpCursor++]
                                                val candidate = Position(anchor.x + dx, anchor.y + dy)
                                                val prev = session.previewBlueprint(tId, candidate)
                                                if (prev != null && prev.state == PlacementState.CLEAR) {
                                                    val res = session.placeBlueprints(
                                                        listOf(BlueprintPlacementRequest(tId, prev.position, BlueprintRecruitmentScope.GLOBAL_PLAN)),
                                                    )
                                                    if (res is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted) {
                                                        placedCoords.add(prev.position)
                                                        break
                                                    }
                                                }
                                            }
                                        }
                                        assertTrue(
                                            session.observation.constructionBlueprints.any { it.desiredTypeId == "c_turret_t2_gun" },
                                            "Must place an upgraded c_turret_t2_gun blueprint so ^^ badge is visible: ${session.observation.constructionBlueprints}",
                                        )
                                        assertTrue(session.observation.constructionBlueprints.size >= 3, "Expected >=3 pending blueprints for GL visual capture")
                                        bp1Pos = placedCoords.first()
                                        // Clear selection to enforce empty-HUD purity
                                        session.select(Position(-1e9, -1e9), SelectionMode.REPLACE)
                                        bootstrap.setCameraForAutomation(anchor.x + 25.0, anchor.y, zoom = 1.25)
                                        waitFrames = 0
                                        phase = 2
                                    } else if (System.nanoTime() - loadStartedNanos > 30_000_000_000L) {
                                        error("Timed out waiting for skirmish session to load")
                                    }
                                }
                                2 -> {
                                    waitFrames++
                                    if (waitFrames >= 4) {
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        assertTrue(session.selectedIds.isEmpty())
                                        @Suppress("UNCHECKED_CAST")
                                        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                        assertTrue("toggle-global-build" in uiButtons, "Missing discreet B button in uiButtons: ${uiButtons.keys}")
                                        captureIfEnabled(
                                            "01-empty-hud-clean-with-b-icon-and-blueprints.png",
                                            "空选纯净留白 + 资金行右侧极克制 B 建造图标键 + 战场常显己方待建蓝图（含 T2 双上箭头升级目标角标）($visualIdentitySummary)",
                                        )
                                        // Open explicit global build panel via B button click
                                        clickUiButton(bootstrap, "toggle-global-build")
                                        waitFrames = 0
                                        phase = 3
                                    }
                                }
                                3 -> {
                                    waitFrames++
                                    if (waitFrames >= 3) {
                                        captureIfEnabled(
                                            "02-global-build-panel-b-expanded.png",
                                            "按 B 展开显式全局建造面板（动态建造者能力并集 + 顶部重建/撤蓝图键）($visualIdentitySummary)",
                                        )
                                        // Close B panel, enter C area-copy, drag box over left half (turrets + factory) so composite stamp has ~3 items
                                        clickUiButton(bootstrap, "toggle-global-build")
                                        Gdx.input.inputProcessor.keyDown(Input.Keys.C)
                                        Gdx.input.inputProcessor.keyUp(Input.Keys.C)
                                        val (x1, y1) = worldToScreen(anchor.x - 160.0, anchor.y - 140.0)
                                        val (x2, y2) = worldToScreen(anchor.x + 20.0, anchor.y + 100.0)
                                        Gdx.input.inputProcessor.touchDown(x1, y1, 0, Input.Buttons.LEFT)
                                        Gdx.input.inputProcessor.touchDragged(x2, y2, 0)
                                        Gdx.input.inputProcessor.touchUp(x2, y2, 0, Input.Buttons.LEFT)
                                        // Hover stamp so some items fall on clear ground (GREEN) and at least one overlaps existing building (RED)
                                        val (hx, hy) = worldToScreen(anchor.x - 10.0, anchor.y - 120.0)
                                        Gdx.input.inputProcessor.mouseMoved(hx, hy)
                                        waitFrames = 0
                                        phase = 4
                                    }
                                }
                                4 -> {
                                    waitFrames++
                                    if (waitFrames >= 3) {
                                        captureIfEnabled(
                                            "03-area-copy-stamp-green-red-preview.png",
                                            "C 区域复制复合模板跟随光标逐座绿合法/红冲突预览 + 顶部提示卡（含 Tab 切换纯 T1 提示）($visualIdentitySummary)",
                                        )
                                        // Exit stamp mode via plain right-click (must NOT delete blueprints)
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        val bpCountBefore = session.observation.constructionBlueprints.size
                                        val (rx, ry) = worldToScreen(bp1Pos.x, bp1Pos.y)
                                        Gdx.input.inputProcessor.touchDown(rx, ry, 0, Input.Buttons.RIGHT)
                                        Gdx.input.inputProcessor.touchUp(rx, ry, 0, Input.Buttons.RIGHT)
                                        assertEquals(bpCountBefore, session.observation.constructionBlueprints.size, "Plain right-click exit must not delete blueprints")

                                        // Resolve actual hostile player ID from matchOutcome.playerStats (fog-independent!), weaken unarmed landFactory to 15 HP, and spawn durable hostile mechGuns right next to it
                                        val enemyPlayer = session.observation.matchOutcome?.playerStats
                                            ?.firstOrNull { it.playerId != session.localPlayerId && !session.isAlliedPlayer(it.playerId) }
                                            ?.playerId
                                            ?: "p2"
                                        val bf1 = checkNotNull(
                                            session.observation.units.firstOrNull {
                                                it.alive && it.ownerPlayerId == session.localPlayerId && it.typeId == "landFactory"
                                            },
                                        ) { "Expected an own landFactory" }
                                        val bf1Hp = bf1.health?.toInt() ?: 1200
                                        if (bf1Hp > 15) {
                                            session.submitSandboxCommand("/health ${bf1.unitId} -${bf1Hp - 15}")
                                            session.tick()
                                        }
                                        val enemyOffsets = listOf(-45.0 to 35.0, 0.0 to 55.0, 45.0 to 35.0, -50.0 to -20.0)
                                        var spawnedEnemies = 0
                                        enemyOffsets.forEachIndexed { k, (dx, dy) ->
                                            val pos = Position(bf1.position.x + dx, bf1.position.y + dy)
                                            val r = session.submitSandboxBatch(
                                                SandboxCommand.SpawnBatch(
                                                    listOf(SandboxCommand.Deployment("rk$k", SandboxCommand.Spawn("mechGun", pos, enemyPlayer, 0.0))),
                                                ),
                                            )
                                            session.tick()
                                            val applied = bootstrap.deploymentReceipt(r.sequence) ?: r
                                            if (applied.status == SandboxCommandStatus.APPLIED) spawnedEnemies++
                                        }
                                        for (step in 0 until 240) {
                                            session.tick()
                                            if (session.observation.destroyedBuildings.isNotEmpty()) break
                                        }
                                        assertTrue(
                                            session.observation.destroyedBuildings.isNotEmpty(),
                                            "Expected at least 1 destroyed own building ruin for R-mode visual capture (enemyPlayer=$enemyPlayer, spawnedEnemies=$spawnedEnemies, bf1=${session.unitById(bf1.unitId)})",
                                        )
                                        // Enter R rebuild mode
                                        Gdx.input.inputProcessor.keyDown(Input.Keys.R)
                                        Gdx.input.inputProcessor.keyUp(Input.Keys.R)
                                        waitFrames = 0
                                        phase = 5
                                    }
                                }
                                5 -> {
                                    waitFrames++
                                    if (waitFrames >= 3) {
                                        captureIfEnabled(
                                            "04-rebuild-r-mode-ruins-highlight.png",
                                            "R 快速重建模式：已毁建筑残迹琥珀金高亮 + 顶部重建模式提示卡 ($visualIdentitySummary)",
                                        )
                                        // Exit R mode, left-click a blueprint to show selected blueprint card, then start Alt+Right drag box
                                        val (bx, by) = worldToScreen(bp1Pos.x, bp1Pos.y)
                                        Gdx.input.inputProcessor.touchDown(bx, by, 0, Input.Buttons.RIGHT)
                                        Gdx.input.inputProcessor.touchUp(bx, by, 0, Input.Buttons.RIGHT)
                                        Gdx.input.inputProcessor.touchDown(bx, by, 0, Input.Buttons.LEFT)
                                        Gdx.input.inputProcessor.touchUp(bx, by, 0, Input.Buttons.LEFT)
                                        // Steady-state HUD dirty gate check with selected blueprint card
                                        bootstrap.resetHudPerfCounters()
                                        waitFrames = 0
                                        phase = 6
                                    }
                                }
                                6 -> {
                                    waitFrames++
                                    if (waitFrames >= 25) {
                                        val counters = bootstrap.hudPerfCounters()
                                        assertEquals(0L, counters["hudLayoutRecomputes"], "Steady-state HUD layout recomputes must be 0: $counters")
                                        assertEquals(0L, counters["tooltipConstructions"], "Steady-state tooltip constructions must be 0: $counters")
                                        assertEquals(0L, counters["toFrontCalls"], "Steady-state toFront calls must be 0: $counters")

                                        // Hold Alt + Right-Drag to showcase red blueprint cancellation drag box simultaneously with selected blueprint card
                                        Gdx.input.inputProcessor.keyDown(Input.Keys.ALT_LEFT)
                                        val (dx1, dy1) = worldToScreen(anchor.x + 60.0, anchor.y - 130.0)
                                        val (dx2, dy2) = worldToScreen(anchor.x + 200.0, anchor.y + 120.0)
                                        Gdx.input.inputProcessor.touchDown(dx1, dy1, 0, Input.Buttons.RIGHT)
                                        Gdx.input.inputProcessor.touchDragged(dx2, dy2, 0)
                                        waitFrames = 0
                                        phase = 7
                                    }
                                }
                                7 -> {
                                    waitFrames++
                                    if (waitFrames >= 2) {
                                        captureIfEnabled(
                                            "05-alt-right-drag-cancel-box-and-selected-bp.png",
                                            "左键选中蓝图精简卡（取消蓝图/复制按钮）+ Alt+右键拖拽批量撤销蓝图红色框选 ($visualIdentitySummary)",
                                        )
                                        val (dx2, dy2) = worldToScreen(anchor.x + 200.0, anchor.y + 120.0)
                                        Gdx.input.inputProcessor.touchUp(dx2, dy2, 0, Input.Buttons.RIGHT)
                                        Gdx.input.inputProcessor.keyUp(Input.Keys.ALT_LEFT)

                                        if (captureDir != null) {
                                            Files.createDirectories(captureDir)
                                            val manifestPath = captureDir.resolve("capture-manifest.txt")
                                            Files.writeString(
                                                manifestPath,
                                                (listOf("visualAssets=$visualIdentitySummary") + manifestLines).joinToString("\n"),
                                                StandardCharsets.UTF_8,
                                            )
                                            println("[ENG-P024-008 GL CAPTURE] dir=$captureDir visualAssets=$visualIdentitySummary files=${manifestLines.size + 1}")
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
