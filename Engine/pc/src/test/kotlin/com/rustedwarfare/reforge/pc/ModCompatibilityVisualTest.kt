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
    private val compatibilityNames = listOf("01-compatibility.png", "02-starting-options.png", "03-opening.png")

    private fun mod(root: Path, name: String, broken: Boolean, resources: Boolean = false): Path {
        val dir = Files.createDirectory(root.resolve(name))
        Files.write(dir.resolve("mod-info.txt"), "[mod]\ntitle: $name".toByteArray())
        val extra = if (broken) "[attack]\nunknownDamage: 3" else "showEnergyBar: false"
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
        val declarations = if (resources) """
            [global_resource_crystal]
            displayName: 晶体
            displayColor: #72DDFF
            initialValue: 12395.75
            priority: 4
            [global_resource_alloy]
            displayName: 合金
            displayColor: #FFC465
            initialValue: 37.8
            displayRoundedDown: true
            priority: 3
            [global_resource_charge]
            displayName: 电能
            displayColor: #92E979
            displayWhenZero: true
            [global_resource_vault]
            displayName: Vault
            initialValue: 972
            hidden: true
            [global_resource_spent]
            displayName: Spent
            displayWhenZero: false
        """.trimIndent() else ""
        Files.write(dir.resolve("fleet.ini"), (unit + "\n" + declarations).toByteArray())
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
    fun captureCompatibilityAndOpening() = capture(false)

    @Test
    fun scaledEconomyAndScoreboard() = capture(true)

    @Test
    fun relayMissionFromMountedArchive() = capture(resources = false, mission = true)

    @Test
    fun moduleMenuAndGrid() = capture(false, mission = true, modules = true)

    @Test
    fun extendedMissionProducesFromReverseBuild() = capture(false,mission = true,extended = true)

    private fun withModule(input: Path, output: Path): Path {
        val additions = """
            [attachment_console]
            onCreateSpawnUnitOf: console
            x: 48
            y: 0
            showAllActionsFrom: true
            setDrawLayerOnTop: true
            [decal_grid]
            image: grid.png
            imageScaleX: 2
            imageScaleY: 0.7
            frame_width: 20
            frame_height: 20
            frame: 3
            layer: onTop
        """.trimIndent()
        val console = """
            [core]
            name: console
            maxHp: 500
            mass: 600
            radius: 12
            [graphics]
            image: beacon.png
            scaleImagesTo: 24
            [action_overdrive]
            text: Boost
            addResources: ammo=1
        """.trimIndent()
        val grid = java.awt.image.BufferedImage(40,40,java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val ink = grid.createGraphics()
        ink.color = java.awt.Color.MAGENTA
        ink.fillRect(0,0,40,20)
        ink.fillRect(0,20,20,20)
        ink.color = java.awt.Color(8,30,52)
        ink.fillRoundRect(21,21,18,18,5,5)
        ink.color = java.awt.Color(68,239,235)
        repeat(3) { ink.fillRect(24 + it*5,25,3,10) }
        ink.dispose()
        java.util.zip.ZipOutputStream(Files.newOutputStream(output)).use { target ->
            fun entry(name: String, data: ByteArray) {
                target.putNextEntry(java.util.zip.ZipEntry(name))
                target.write(data)
                target.closeEntry()
            }
            java.util.zip.ZipFile(input.toFile()).use { source ->
                for (item in source.entries().asSequence()) {
                    val bytes = source.getInputStream(item).use { it.readBytes() }
                    val name = item.name.trimEnd('/')
                    entry(name, if (name == "dock.ini") bytes + ("\n" + additions).toByteArray() else bytes)
                }
            }
            entry("console.ini",console.toByteArray())
            val buffer = java.io.ByteArrayOutputStream()
            check(javax.imageio.ImageIO.write(grid,"png",buffer))
            entry("grid.png",buffer.toByteArray())
        }
        return output
    }

    private fun capture(resources: Boolean, mission: Boolean = false, modules: Boolean = false, extended: Boolean = false) {
        val names = if (extended) listOf("10-prism.png","11-wing.png","12-diagnostics.png","13-trail.png","14-pulse.png")
            else if (modules) listOf("08-grid.png","09-module.png") else if (mission) listOf("06-relay.png", "07-foundry.png")
            else if (resources) listOf("04-resources.png", "05-scaled.png") else compatibilityNames
        val root = repoRoot()
        val captureDir = System.getenv("RTS_MOD_CAPTURE_DIR")?.let { Paths.get(it) }
            ?: root.resolve("Engine/pc/build/mod-visual")
        val source = System.getenv("RTS_ORIGINAL_ASSETS")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val rejected = if (mission && !modules && !extended) System.getenv("RTS_REJECTED_MOD_DIR")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?.takeIf { Files.isDirectory(it) }?.let { dir ->
                Files.list(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".rwmod", true) }
                        .sorted().iterator().asSequence().toList()
                }
            }.orEmpty() else emptyList()
        val savedLang = UiStrings.currentLanguage
        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        uiScaleMultiplier = 1.0f,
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

                val width = if (mission) 1440 else if (resources) 960 else 1280
                val height = if (mission) 960 else 720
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
                        private var importIndex = 0
                        private var trailStep = -1L
                        private var firstScale = 0f
                        private var firstAlpha = 0f
                        private var secondFrame = false
                        private var deadline = 0L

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
                                if (mission) {
                                    val archive = if (extended) "prism.rwmod" else "relay.rwmod"
                                    val bundle = root.resolve("SimulationTest/public/inputs/mod-mission/$archive")
                                    when (step) {
                                        0 -> {
                                            screen.appShell.push(OutGameRoute.SETTINGS)
                                            screen.settingsScreen.selectCategory(SettingsCategory.CONTENT_PACKS)
                                        }
                                        1 -> {
                                            val file = if (modules) withModule(bundle,fixture.root.resolve("modules.rwmod"))
                                                else rejected.getOrNull(importIndex) ?: bundle
                                            screen.receiveExternalFile { desktopDocument(file) }
                                            deadline = System.nanoTime() + 180_000_000_000L
                                        }
                                        2 -> {
                                            val status = screen.imports.status
                                            if (status == "wait") {
                                                check(System.nanoTime() < deadline) { "Import timeout at index $importIndex" }
                                                Thread.sleep(8)
                                                settleFrames = 0
                                                return
                                            }
                                            if (importIndex < rejected.size) {
                                                check(status == "failed") { "Unexpected import status $status at index $importIndex" }
                                                check(store.effective.knownContentPackPaths.keys.none { it.startsWith("mod:") })
                                                check(screen.inGameScreen.session == null)
                                                importIndex++
                                                savePng(captureDir.resolve("rejected-$importIndex.png"), width, height)
                                                println("rejected index=$importIndex status=$status active=none")
                                                step = 1
                                                settleFrames = 0
                                                return
                                            }
                                            check(status == "CONTENT") { "Import status $status" }
                                            val id = store.effective.knownContentPackPaths.keys.single { it.startsWith("mod:") }
                                            screen.packSettings.setSettingsContentPackEnabled(id, true)
                                        }
                                        3 -> {
                                            if (screen.imports.status != null) {
                                                Thread.sleep(8)
                                                return
                                            }
                                            checkNotNull(screen.packState.composition) { screen.packState.lastReport?.issues.toString() }
                                            if (extended) savePng(captureDir.resolve(names[2]),width,height)
                                            screen.appShell.handleBackKey(requireMainMenuExitConfirm = false)
                                            screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                            screen.appShell.popToOrPush(OutGameRoute.SKIRMISH_LOBBY)
                                            val relay = OutGameMapCatalog.entries(originalDirectory = null, userMapsDirectory = null)
                                                .single { it.id.startsWith("modmap:") && it.id.endsWith("relay.tmx") }
                                            screen.markLobbyExplicitMapChosenForTest(relay)
                                            lobby.syncControlsFromState()
                                        }
                                        4 -> {
                                            val state = lobby.lobbyState
                                            while (state.seats.size > 2) check(state.removeOrKickSeat(state.seats.lastIndex))
                                            state.assignSeatAiDifficulty(1, SkirmishAiDifficulty.IDLE)
                                            state.applyFreeForAllTeams()
                                            screen.launchCoordinator.launchFromSkirmishLobby(state.buildLaunchConfig(31L))
                                        }
                                        else -> {
                                            val active = screen.inGameScreen.session
                                            if (active?.isOpen != true) {
                                                check(screen.launchCoordinator.loadError == null) { screen.launchCoordinator.loadError.toString() }
                                                Thread.sleep(8)
                                                return
                                            }
                                            val projection = checkNotNull(screen.inGameScreen.graphics).projection
                                            val center = com.rustedwarfare.reforge.core.sim.Position(480.0, 320.0)
                                            val dock = active.observation.units.first { it.typeId == "dock" && it.ownerPlayerId == active.localPlayerId }
                                            when (step) {
                                                5 -> {
                                                    check(active.observation.units.count { it.typeId == "lance" } >= 5)
                                                    projection.setCamera(center, 1.8)
                                                }
                                                6 -> {
                                                    if (extended && !secondFrame) {
                                                        val obs = active.observation
                                                        val mark = checkNotNull(obs.units.first { it.typeId == "lance" }
                                                            .visualOverrides?.decals?.get(0))
                                                        if (trailStep < 0 && obs.projectiles.isNotEmpty()) {
                                                            trailStep = obs.stepIndex
                                                            firstScale = mark.scaleX
                                                            firstAlpha = mark.alpha
                                                        }
                                                        if (trailStep >= 0 && obs.stepIndex >= trailStep + 3 &&
                                                            obs.projectiles.isNotEmpty() && firstScale != 0f) {
                                                            savePng(captureDir.resolve(names[3]), width, height)
                                                            println("flying=${obs.projectiles.size} step=${obs.stepIndex} mark=$mark")
                                                            firstScale = 0f
                                                            firstAlpha = mark.alpha
                                                            trailStep = obs.stepIndex
                                                        } else if (firstScale == 0f && trailStep >= 0 &&
                                                            obs.stepIndex >= trailStep + 16 && kotlin.math.abs(firstAlpha - mark.alpha) > 0.1f) {
                                                            savePng(captureDir.resolve(names[4]), width, height)
                                                            println("step=${obs.stepIndex} mark=$mark")
                                                            secondFrame = true
                                                        }
                                                        check(obs.stepIndex < 240) { "Missing projectile or decal cycle" }
                                                        Thread.sleep(4)
                                                        return
                                                    }
                                                    if (active.observation.stepIndex < 66) {
                                                        Thread.sleep(4)
                                                        return
                                                    }
                                                    check(active.observation.customResources.any { it.name == "ore" })
                                                    val hud = screen.inGameScreen.hudOverlay
                                                    val objective = hud.screenTextOverlay.lastPlacedRectsForTest.values.single()
                                                    check(objective.y + objective.height <= hud.layout.systemBarRect.y - 32f)
                                                    check(active.observation.worldTexts.single().spans.single().text == "RELAY  01")
                                                    savePng(captureDir.resolve(names[0]), width, height)
                                                    active.select(dock.position)
                                                    check(dock.unitId in active.selectedIds && "lance" in dock.buildGates)
                                                    if (extended) {
                                                        check("星翼" in dock.buildGates)
                                                        check(active.produce("星翼") is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted)
                                                    }
                                                    projection.setCamera(com.rustedwarfare.reforge.core.sim.Position(350.0, 320.0), 1.4)
                                                }
                                                7 -> {
                                                    if (extended && active.observation.units.none {
                                                            it.typeId == "星翼" && it.ownerPlayerId == active.localPlayerId
                                                        }) {
                                                        check(active.observation.stepIndex < 420) { "Production timed out" }
                                                        Thread.sleep(4)
                                                        return
                                                    }
                                                    check(dock.unitId in active.selectedIds)
                                                    savePng(captureDir.resolve(names[1]), width, height)
                                                    if (modules) {
                                                        val actions = active.actionMenu.unitActions
                                                        val boost = actions.single { it.name.startsWith("mount/") }
                                                        check(boost.available && boost.title == "Boost") { actions.toString() }
                                                        check(active.unitAction(boost.name) is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted)
                                                    }
                                                    println("visuals=${screen.currentVisualSelectionForTest} gates=${dock.buildGates}")
                                                    Gdx.app.exit()
                                                }
                                            }
                                        }
                                    }
                                    step++
                                    settleFrames = 0
                                    return
                                }
                                when (step) {
                                    0 -> {
                                        screen.appShell.push(OutGameRoute.SETTINGS)
                                        screen.settingsScreen.selectCategory(SettingsCategory.CONTENT_PACKS)
                                        screen.packSettings.importContentPackPath(mod(fixture.root, "Aurora", false, resources).toString())
                                    }
                                    1 -> {
                                        if (resources) {
                                            step = 3
                                            return
                                        }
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
                                        if (!resources) savePng(captureDir.resolve(names[0]), width, height)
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
                                        if (!resources) savePng(captureDir.resolve(names[1]), width, height)
                                        modal.startingDropdown.select("aurora")
                                        modal.dismiss()
                                        if (resources) {
                                            val state = screen.skirmishLobbyState
                                            while (state.seats.size > 2) check(state.removeOrKickSeat(state.seats.lastIndex))
                                            state.setSpectatorMode(true)
                                            state.assignSeatAiDifficulty(0, SkirmishAiDifficulty.NORMAL)
                                            state.assignSeatAiDifficulty(1, SkirmishAiDifficulty.IDLE)
                                            state.applyFreeForAllTeams()
                                        }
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
                                        if (resources) check(active.isAllAiSpectator && active.setSpectatorPerspective("p1"))
                                        val unit = active.observation.units.first { (resources || it.ownerPlayerId == active.localPlayerId) && it.typeId == "aurora" }
                                        screen.inGameScreen.graphics?.projection?.centerBattlefieldOn(unit.position)
                                        println("visuals=${screen.currentVisualSelectionForTest} id=${unit.typeId}")
                                    }
                                    7 -> {
                                        check(screen.inGameScreen.session?.observation?.units?.any { it.alive && it.typeId == "aurora" } == true)
                                        if (resources) {
                                            val obs = checkNotNull(screen.inGameScreen.session).observation
                                            check(obs.customResources.map { it.name } == listOf("crystal", "alloy", "charge"))
                                            savePng(captureDir.resolve(names[0]), width, height)
                                            screen.setUserScaleMultiplier(1.15f)
                                        } else {
                                            savePng(captureDir.resolve(names[2]), width, height)
                                            Gdx.app.exit()
                                        }
                                    }
                                    8 -> {
                                        savePng(captureDir.resolve(names[1]), width, height)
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
