package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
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
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertTrue

@Tag("gl-visual")
class ModCompatibilityVisualTest {
    private val names = listOf("01-compatibility.png", "02-starting-options.png", "03-opening.png")

    private fun mod(root: Path, name: String, broken: Boolean): Path {
        val dir = Files.createDirectory(root.resolve(name))
        Files.write(dir.resolve("mod-info.txt"), "[mod]\ntitle: $name".toByteArray())
        val extra = if (broken) "unknownDamage: 3" else "showEnergyBar: false"
        val unit = """
            [core]
            name: ${name.lowercase()}
            displayText: Aurora
            displayText_zh: 极光号
            radius: 24
            mass: 500
            maxHp: 3500
            isPickableStartingUnit: true
            [graphics]
            image: hull.jpg
            $extra
        """.trimIndent()
        Files.write(dir.resolve("fleet.ini"), unit.toByteArray())
        val image = java.awt.image.BufferedImage(72, 72, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val brush = image.createGraphics()
        try {
            brush.color = java.awt.Color(28, 49, 68)
            brush.fillRect(0, 0, 72, 72)
            brush.color = java.awt.Color(48, 216, 246)
            brush.fillPolygon(intArrayOf(6, 36, 66, 36), intArrayOf(58, 5, 58, 43), 4)
            brush.color = java.awt.Color(255, 181, 45)
            brush.fillRect(29, 50, 14, 14)
        } finally {
            brush.dispose()
        }
        check(javax.imageio.ImageIO.write(image, "jpg", dir.resolve("hull.jpg").toFile()))
        return dir
    }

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
    fun captureCompatibilityAndOpening() {
        val root = repoRoot()
        val captureDir = System.getenv("RTS_MOD_CAPTURE_DIR")?.let { Paths.get(it) }
            ?: root.resolve("Engine/pc/build/mod-visual")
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
                    setTitle("Mod compatibility")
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
                                if (screen.packState.busy || !screen.presentationReady || settleFrames < 4) {
                                    Thread.sleep(8)
                                    return
                                }
                                val lobby = screen.skirmishLobbyScreen
                                val modal = lobby.moreSettingsModal
                                when (step) {
                                    0 -> {
                                        screen.appShell.push(OutGameRoute.SETTINGS)
                                        screen.settingsScreen.selectCategory(SettingsCategory.CONTENT_PACKS)
                                        screen.packSettings.importContentPackPath(mod(fixture.root, "Aurora", false).toString())
                                    }
                                    1 -> {
                                        checkNotNull(screen.packState.composition) { screen.packState.lastReport?.issues.toString() }
                                        screen.packSettings.importContentPackPath(mod(fixture.root, "Cinder", true).toString())
                                    }
                                    2 -> {
                                        check(screen.packState.lastReport?.content == null)
                                        screen.settingsScreen.refreshPackLists()
                                        val id = screen.packState.enabledPackages.single().id
                                        check(screen.settingsScreen.contentPackManager.triggerPackActionForTest(id, "diagnostics"))
                                    }
                                    3 -> {
                                        savePng(captureDir.resolve(names[0]), width, height)
                                        screen.appShell.handleBackKey(requireMainMenuExitConfirm = false)
                                        screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                        screen.appShell.popToOrPush(OutGameRoute.SKIRMISH_LOBBY)
                                        val river = OutGameMapCatalog.entries(originalDirectory = null, userMapsDirectory = null)
                                            .first { it.id == "river_crossing" }
                                        screen.markLobbyExplicitMapChosenForTest(river)
                                        screen.skirmishLobbyState.updateWinMode(SkirmishWinMode.ELIMINATION)
                                        lobby.syncControlsFromState()
                                        modal.open()
                                    }
                                    4 -> modal.startingDropdown.togglePopup()
                                    5 -> {
                                        check(modal.startingDropdown.isPopupOpen)
                                        savePng(captureDir.resolve(names[1]), width, height)
                                        modal.startingDropdown.select("aurora")
                                        modal.dismiss()
                                        val config = lobby.lobbyState.buildLaunchConfig(31L)
                                        check(config.moreRules.startingUnitId == "aurora")
                                        screen.launchCoordinator.launchFromSkirmishLobby(config)
                                    }
                                    6 -> {
                                        val active = screen.inGameScreen.session
                                        if (active?.isOpen != true) {
                                            check(screen.launchCoordinator.loadError == null) { screen.launchCoordinator.loadError.toString() }
                                            Thread.sleep(8)
                                            return
                                        }
                                        val unit = active.observation.units.first { it.ownerPlayerId == active.localPlayerId && it.typeId == "aurora" }
                                        screen.inGameScreen.graphics?.projection?.centerBattlefieldOn(unit.position)
                                        println("visuals=${screen.currentVisualSelectionForTest} id=${unit.typeId}")
                                    }
                                    7 -> {
                                        check(screen.inGameScreen.session?.observation?.units?.any { it.alive && it.typeId == "aurora" } == true)
                                        savePng(captureDir.resolve(names[2]), width, height)
                                        Gdx.app.exit()
                                    }
                                }
                                step++
                                settleFrames = 0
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
                for (name in names) {
                    val file = captureDir.resolve(name)
                    assertTrue(Files.isRegularFile(file) && Files.size(file) > 10_000L, "Missing or empty capture: $file")
                }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
