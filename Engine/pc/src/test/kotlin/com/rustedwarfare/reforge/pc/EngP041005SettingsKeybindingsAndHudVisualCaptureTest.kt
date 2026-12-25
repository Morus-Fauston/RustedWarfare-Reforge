package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.core.sim.Position
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertTrue

@Tag("gl-visual")
class EngP041005SettingsKeybindingsAndHudVisualCaptureTest {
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

    @Test
    fun capturesEightTabSettingsAudioBgmKeybindingsConflictAndReboundHudBadges() {
        val root = repoRoot()
        val captureDir = System.getenv("RTS_P041_005_CAPTURE_DIR")?.let { Paths.get(it) }
            ?: Files.createTempDirectory("p041-005-visual-")
        val source = System.getenv("RTS_ORIGINAL_ASSETS")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val savedLang = UiStrings.currentLanguage
        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        bgmVolume = 0.70f,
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
                    development = false,
                    initialContent = false,
                    openSetup = false,
                    userSettingsStore = store,
                    diagnosticsDirectory = fixture.root.resolve("diagnostics"),
                )

                val width = 1280
                val height = 720
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P041-005 Visual Capture")
                    setWindowedMode(width, height)
                    setResizable(false)
                    useVsync(false)
                    setInitialVisible(false)
                }
                val failureRef = AtomicReference<Throwable?>(null)
                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        private var step = 0
                        private var settleFrames = 0

                        override fun create() {
                            try {
                                screen.create()
                            } catch (t: Throwable) {
                                failureRef.set(t)
                                Gdx.app.exit()
                            }
                        }

                        override fun render() {
                            try {
                                screen.render()
                                settleFrames++
                                if (settleFrames > 1800) {
                                    failureRef.set(AssertionError("Visual capture timed out at step=$step err=${screen.launchCoordinator.loadError}"))
                                    Gdx.app.exit()
                                    return
                                }
                                if (screen.launchCoordinator.loading || screen.visualState?.busy == true) {
                                    Thread.sleep(8)
                                    return
                                }
                                when (step) {
                                    0 -> {
                                        if (settleFrames >= 4 && screen.presentationReady && screen.visualState?.busy != true) {
                                            // Open Settings -> Audio (verify 8 tabs + bgmVolume slider)
                                            screen.appShell.push(OutGameRoute.SETTINGS)
                                            screen.settingsScreen.selectCategory(SettingsCategory.AUDIO)
                                            screen.settingsScreen.syncControlsFromStore()
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 1
                                            settleFrames = 0
                                        }
                                    }
                                    1 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("01-settings-audio-bgm-slider.png"), width, height)
                                            // Switch to tab 8 KEYBINDINGS & enter capture waiting state on ATTACK_MOVE
                                            screen.settingsScreen.selectCategory(SettingsCategory.KEYBINDINGS)
                                            screen.settingsScreen.keyBindingsPanel.beginCapture(KeyBindAction.ATTACK_MOVE)
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 2
                                            settleFrames = 0
                                        }
                                    }
                                    2 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("02-settings-keybindings-capture.png"), width, height)
                                            // Press 'S' (currently bound to STOP in IN_MATCH) -> triggers conflict highlight + swap modal
                                            screen.settingsScreen.handleKeyDown(Input.Keys.S)
                                            screen.outGameShell.invalidate()
                                            screen.updateHud()
                                            step = 3
                                            settleFrames = 0
                                        }
                                    }
                                    3 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("03-settings-keybindings-conflict-modal.png"), width, height)
                                            // Confirm swap (ATTACK_MOVE -> S, STOP -> A), then rebind ATTACK_MOVE -> Z & STOP -> X for unmistakable HUD badges
                                            screen.settingsScreen.keyBindingsPanel.confirmConflictSwap()
                                            store.update { cur ->
                                                val b1 = (cur.keyBindings.rebind(KeyBindAction.ATTACK_MOVE, KeyChord(Input.Keys.Z), swapOnConflict = true) as KeyRebindResult.Applied).bindings
                                                val b2 = (b1.rebind(KeyBindAction.STOP, KeyChord(Input.Keys.X), swapOnConflict = true) as KeyRebindResult.Applied).bindings
                                                cur.copy(keyBindings = b2)
                                            }
                                            // Launch match via real Skirmish Lobby config to capture updated HUD keycap badges
                                            screen.appShell.handleBackKey(requireMainMenuExitConfirm = false)
                                            screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                            val lobby = screen.skirmishLobbyScreen
                                            screen.launchCoordinator.launchFromSkirmishLobby(
                                                lobby.lobbyState.buildLaunchConfig().copy(randomSeed = 31L),
                                            )
                                            step = 4
                                            settleFrames = 0
                                        }
                                    }
                                    4 -> {
                                        val active = screen.inGameScreen.session
                                        if (active != null && active.isOpen && !screen.launchCoordinator.loading && settleFrames >= 5) {
                                            // Produce a mobile builder from the starting Command Center so the right-hand
                                            // HUD displays both the common tactical bar (Stop=X, Attack-Move=Z, Patrol=P...)
                                            // AND construction cards with updated rebound hotkey badges!
                                            val cc = active.observation.units.firstOrNull { it.alive && it.ownerPlayerId == active.localPlayerId }
                                            if (cc != null) {
                                                active.selectBox(
                                                    Position(cc.position.x - 24.0, cc.position.y - 24.0),
                                                    Position(cc.position.x + 24.0, cc.position.y + 24.0),
                                                )
                                                val prodId = active.actionMenu.production.firstOrNull { it.typeId.contains("builder", ignoreCase = true) }?.typeId
                                                    ?: active.actionMenu.production.firstOrNull()?.typeId
                                                if (prodId != null) {
                                                    active.produce(prodId)
                                                    repeat(700) { active.tick() }
                                                }
                                            }
                                            val mobileUnit = active.observation.units.lastOrNull {
                                                it.alive && it.ownerPlayerId == active.localPlayerId && !active.isBuilding(it.typeId)
                                            }
                                            val focusUnit = mobileUnit ?: cc
                                            if (focusUnit != null) {
                                                active.selectBox(
                                                    Position(focusUnit.position.x - 20.0, focusUnit.position.y - 20.0),
                                                    Position(focusUnit.position.x + 20.0, focusUnit.position.y + 20.0),
                                                )
                                                screen.inGameScreen.graphics?.projection?.centerBattlefieldOn(focusUnit.position)
                                            }
                                            screen.inGameScreen.onHudDirty()
                                            screen.updateHud()
                                            step = 5
                                            settleFrames = 0
                                        }
                                    }
                                    5 -> {
                                        if (settleFrames >= 3) {
                                            savePng(captureDir.resolve("04-inmatch-hud-rebound-badges.png"), width, height)
                                            Gdx.app.exit()
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                failureRef.set(t)
                                Gdx.app.exit()
                            }
                        }

                        override fun dispose() {
                            runCatching { screen.dispose() }
                        }
                    },
                    cfg,
                )
                failureRef.get()?.let { throw it }
                for (name in listOf(
                    "01-settings-audio-bgm-slider.png",
                    "02-settings-keybindings-capture.png",
                    "03-settings-keybindings-conflict-modal.png",
                    "04-inmatch-hud-rebound-badges.png",
                )) {
                    val file = captureDir.resolve(name)
                    assertTrue(Files.isRegularFile(file) && Files.size(file) > 10_000L, "Missing or empty capture: $file")
                }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
