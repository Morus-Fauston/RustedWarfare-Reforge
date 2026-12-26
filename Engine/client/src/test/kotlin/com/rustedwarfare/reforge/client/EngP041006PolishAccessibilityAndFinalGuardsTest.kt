package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.utils.Array as GdxArray
import com.rustedwarfare.reforge.client.assets.PreparedResourceSound
import com.rustedwarfare.reforge.client.assets.ResolvedResourceSounds
import com.rustedwarfare.reforge.client.assets.ResourceId
import com.rustedwarfare.reforge.client.assets.ResourceSoundEvent
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.audio.ClientUiAudioRouter
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.audio.PlaybackSound
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.audio.SoundPlayback
import com.rustedwarfare.reforge.client.outgame.AppShell
import com.rustedwarfare.reforge.client.outgame.DualColumnPackManagerView
import com.rustedwarfare.reforge.client.outgame.MapPickerEntry
import com.rustedwarfare.reforge.client.outgame.MapPickerScreen
import com.rustedwarfare.reforge.client.outgame.OutGameMapCatalog
import com.rustedwarfare.reforge.client.outgame.PackManagerKind
import com.rustedwarfare.reforge.client.outgame.SettingsCategory
import com.rustedwarfare.reforge.client.outgame.SettingsScreen
import com.rustedwarfare.reforge.client.outgame.SkirmishLobbyState
import com.rustedwarfare.reforge.client.outgame.TestAndSandboxScreen
import com.rustedwarfare.reforge.client.outgame.TestSandboxMode
import com.rustedwarfare.reforge.client.outgame.TestScenarioMenu
import com.rustedwarfare.reforge.client.overlay.BattlefieldEffectsOverlayRenderer
import com.rustedwarfare.reforge.client.overlay.MinimapRenderer
import com.rustedwarfare.reforge.client.overlay.OrderRippleKind
import com.rustedwarfare.reforge.client.render.SandboxRenderResources
import com.rustedwarfare.reforge.client.session.ControlledScenario
import com.rustedwarfare.reforge.client.session.MatchPlayerColors
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SoundListener
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class EngP041006PolishAccessibilityAndFinalGuardsTest {

    private fun repoRoot(): Path = sequenceOf(Paths.get(""), Paths.get(".."), Paths.get("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first { Files.isRegularFile(it.resolve("Engine/client/build.gradle.kts")) }

    private fun sandboxScenario(): Scenario {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val defs = pack.units
        val map = MapDefinition(
            widthTiles = 40,
            heightTiles = 40,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(1600) { 1 },
            blocking = BlockingGrid(40, 40, BooleanArray(1600)),
            waterBlockingOverride = BlockingGrid(40, 40, BooleanArray(1600)),
            hoverBlockingOverride = BlockingGrid(40, 40, BooleanArray(1600)),
            overCliffBlockingOverride = BlockingGrid(40, 40, BooleanArray(1600)),
            overCliffWaterBlockingOverride = BlockingGrid(40, 40, BooleanArray(1600)),
        )
        return Scenario(
            scenarioId = "p041-006-polish-test",
            map = map,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.AI, "t2"),
                Player("p3", PlayerControl.AI, "t3"),
                Player("p4", PlayerControl.AI, "t4"),
            ),
            units = listOf(
                UnitSpawn("u1", "p1", "builder", Position(160.0, 160.0), 0.0),
                UnitSpawn("cc1", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
                UnitSpawn("cc2", "p2", "commandCenter", Position(620.0, 620.0), 0.0),
            ),
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 41006,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("u1" to 10L, "cc1" to 11L, "cc2" to 12L),
                nextObjectId = 20L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 4000L, "p2" to 4000L, "p3" to 4000L, "p4" to 4000L)),
        )
    }

    @Test
    fun orderRipplesHaveDistinctColorsEmitPatrolAndAvoidShapeRenderer() {
        val colors = OrderRippleKind.entries.map { BattlefieldEffectsOverlayRenderer.rippleColorRgb(it) }
        assertEquals(5, OrderRippleKind.entries.size)
        assertEquals(colors.size, colors.toSet().size, "All 5 OrderRippleKind colors must be visually distinct")

        val effectsSrc = String(
            Files.readAllBytes(
                repoRoot().resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/overlay/BattlefieldEffectsOverlayRenderer.kt"),
            ),
            Charsets.UTF_8,
        )
        val tacticalSrc = String(
            Files.readAllBytes(
                repoRoot().resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/overlay/BattlefieldTacticalOverlayRenderer.kt"),
            ),
            Charsets.UTF_8,
        )
        assertTrue(effectsSrc.contains("fun drawOrderRipplesBatched("))
        assertFalse(tacticalSrc.contains("drawOrderRipples("), "Legacy ShapeRenderer drawOrderRipples must be retired")

        SandboxSession(sandboxScenario()).use { session ->
            session.selectBox(Position(140.0, 140.0), Position(180.0, 180.0))
            assertTrue(session.move(Position(240.0, 160.0)) is ActionResult.Accepted)
            assertTrue(session.attackMove(Position(280.0, 200.0)) is ActionResult.Accepted)
            assertTrue(session.patrol(Position(220.0, 260.0), append = false) is ActionResult.Accepted)
            assertTrue(session.rallyWait(Position(180.0, 180.0)) is ActionResult.Accepted)

            val kinds = session.activeOrderRipples().map { it.kind }.toSet()
            assertTrue(OrderRippleKind.MOVE in kinds)
            assertTrue(OrderRippleKind.ATTACK_MOVE in kinds)
            assertTrue(OrderRippleKind.PATROL in kinds)
            assertTrue(OrderRippleKind.RALLY in kinds)
        }
    }

    @Test
    fun weaponPitchJitterStaysWithinFivePercentAndExemptsWarningsAndUiAudio() {
        // 1. Exact ID exemption contract: ONLY canonical alert-warning and nuke-launch stay fixed at 1.0f (zero contains over-exemption)
        assertTrue(SoundPlayback.isPitchJitterExempt(ResourceId.parse("reforge:events/alert-warning")))
        assertTrue(SoundPlayback.isPitchJitterExempt(ResourceId.parse("reforge:events/nuke-launch")))
        assertFalse(SoundPlayback.isPitchJitterExempt(ResourceId.parse("reforge:events/nuclear_launch")))
        assertFalse(SoundPlayback.isPitchJitterExempt(ResourceId.parse("reforge:events/custom-nuke-launch-gun")))
        assertFalse(SoundPlayback.isPitchJitterExempt(ResourceId.parse("reforge:events/not-alert-warning-hit")))
        assertFalse(SoundPlayback.isPitchJitterExempt(ResourceId.parse("reforge:events/tank-fire")))
        assertFalse(SoundPlayback.isPitchJitterExempt(ResourceId.parse("reforge:events/unit-destroyed")))

        // 2. Real combat session with injectable pitch jitter supplier + default ThreadLocalRandom jitter
        val event = ResourceId.parse("reforge:events/tank-fire")
        val soundId = ResourceId.parse("owned:sounds/fire")
        val soundFile = PreparedResourceSound(
            Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize().resolve("p041-006-fire.wav"),
            1,
            22050,
            10,
            64,
            "a".repeat(64),
        )
        val resolved = ResolvedResourceSounds(
            listOf("owned:test"),
            linkedMapOf(soundId to soundFile),
            mapOf(event to ResourceSoundEvent(soundId)),
            emptyMap(),
            emptyMap(),
        )
        val combatRoot = Paths.get(checkNotNull(System.getProperty("public.fixtures.dir"))).resolve("production-combat/combat")
        val combatScene = ControlledScenario.load(combatRoot).let { source ->
            source.copy(units = source.units.map { if (it.unitId == "b") it.copy(position = Position(220.0, 210.0)) else it })
        }
        val listener = SoundListener(Position(165.0, 210.0), 300f)
        val playedPitches = ArrayList<Float>()
        val factory = PlaybackSoundFactory {
            object : PlaybackSound {
                override fun play(volume: Float, pitch: Float): Long {
                    playedPitches += pitch
                    return playedPitches.size.toLong()
                }
                override fun stop() = Unit
                override fun close() = Unit
            }
        }
        val scriptedJitters = ArrayDeque(listOf(0.95f, 1.05f))
        val requestBasePitches = ArrayList<Float>()
        SandboxSession(combatScene).use { session ->
            SoundPlayback(session.consumeSounds(listener), resolved, factory).use { playback ->
                playback.minReplayCooldownFrames = 0L
                playback.drawPitchMultiplier = {
                    if (scriptedJitters.isNotEmpty()) scriptedJitters.removeFirst() else 1.0f
                }
                var ticks = 0
                while (playedPitches.size < 2 && ticks < 1000) {
                    playback.beginFrame()
                    session.tick()
                    val batch = session.consumeSounds(listener)
                    val matching = batch.sounds.firstOrNull { it.eventId == event.value }
                    val before = playedPitches.size
                    playback.consume(batch)
                    if (playedPitches.size > before && matching != null) {
                        requestBasePitches += matching.pitch
                    }
                    ticks++
                }
                playback.drawPitchMultiplier = { 1.05f }
                assertEquals(1.0f, playback.resolveEffectivePitch(ResourceId.parse("reforge:events/alert-warning"), 0.83f), 0f)
                assertEquals(1.0f, playback.resolveEffectivePitch(ResourceId.parse("reforge:events/nuke-launch"), 0.76f), 0f)
                assertEquals(1.05f, playback.resolveEffectivePitch(ResourceId.parse("reforge:events/tank-fire"), 1.0f), 1e-4f)
            }
        }
        assertTrue(playedPitches.size >= 2, "Expected at least 2 weapon sound plays in combat session")
        assertEquals((requestBasePitches[0] * 0.95f).coerceIn(0.5f, 2.0f), playedPitches[0], 1e-4f)
        assertEquals((requestBasePitches[1] * 1.05f).coerceIn(0.5f, 2.0f), playedPitches[1], 1e-4f)

        // 2b. Real NuclearSandboxScene launch batch (core emits 0.8f +- 0.07f != 1.0f): SoundPlayback MUST play exact 1.0f!
        val nukeEvent = ResourceId.parse("reforge:events/nuke-launch")
        val nukeSoundId = ResourceId.parse("owned:sounds/nuke-launch")
        val nukePrepared = PreparedResourceSound(
            Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize().resolve("p041-009-nuke.wav"),
            1, 22050, 10, 64, "b".repeat(64),
        )
        val nukeResolved = ResolvedResourceSounds(
            listOf("owned:test"),
            linkedMapOf(nukeSoundId to nukePrepared),
            mapOf(nukeEvent to ResourceSoundEvent(nukeSoundId)),
            emptyMap(),
            emptyMap(),
        )
        val nukeScene = NuclearSandboxScene.scenario()
        val nukeCore = kotlin.test.assertIs<com.rustedwarfare.reforge.core.sim.InitResult.Accepted>(
            com.rustedwarfare.reforge.core.sim.SimulationContext.initialize(nukeScene),
        ).context
        val nukePlayedPitches = ArrayList<Float>()
        val nukeRawAuthorizedPitches = ArrayList<Float>()
        try {
            val nukeListener = SoundListener(Position(200.0, 180.0), 400f)
            SoundPlayback(
                nukeCore.consumeSounds(nukeCore.world, "p1", nukeListener),
                nukeResolved,
                PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long {
                            nukePlayedPitches += pitch
                            return nukePlayedPitches.size.toLong()
                        }
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                },
            ).use { nukePlayer ->
                nukePlayer.minReplayCooldownFrames = 0L
                nukePlayer.drawPitchMultiplier = { 1.05f }
                var step = 0L
                kotlin.test.assertIs<ActionResult.Accepted>(
                    nukeCore.submit(com.rustedwarfare.reforge.core.sim.UnitAction("build", "p1", "silo", "buildNuke", nukeCore.world)),
                )
                repeat(3334) { nukeCore.advance(com.rustedwarfare.reforge.core.sim.Step(step++, 1.0, "sim-tick")) }
                kotlin.test.assertIs<ActionResult.Accepted>(
                    nukeCore.submit(
                        com.rustedwarfare.reforge.core.sim.UnitAction(
                            "launch", "p1", "silo", "launchNuke", nukeCore.world, target = Position(520.0, 180.0),
                        ),
                    ),
                )
                for (tick in 0 until 500) {
                    nukePlayer.beginFrame()
                    nukeCore.advance(com.rustedwarfare.reforge.core.sim.Step(step++, 1.0, "sim-tick"))
                    val batch = nukeCore.consumeSounds(nukeCore.world, "p1", nukeListener)
                    batch.sounds.filter { it.eventId == nukeEvent.value }.forEach { nukeRawAuthorizedPitches += it.pitch }
                    nukePlayer.consume(batch)
                    if (nukeRawAuthorizedPitches.any { it < 0.90f }) break
                }
            }
        } finally {
            nukeCore.close()
        }
        assertTrue(nukeRawAuthorizedPitches.any { it < 0.90f }, "Expected real nuke-launch ~0.80 +- 0.07 authorized batch, got $nukeRawAuthorizedPitches")
        assertTrue(nukePlayedPitches.isNotEmpty(), "Expected SoundPlayback to play nuke-launch")
        assertTrue(nukePlayedPitches.all { it == 1.0f }, "Strategic nuke-launch final playback pitch must be exact 1.0f, got $nukePlayedPitches")

        // 3. Default presentation-side pitch jitter stays strictly within [0.95f, 1.05f] with non-constant variance
        val samples = List(80) { SoundPlayback.defaultWeaponPitchJitter() }
        assertTrue(samples.all { it in 0.95f..1.05f }, "All weapon pitches must stay in [0.95, 1.05]")
        assertTrue(samples.toSet().size > 5, "Weapon pitch jitter should vary across repeated shots")

        // 4. UI audio router remains strictly at 1.0f
        val uiPitches = ArrayList<Float>()
        ClientUiAudioRouter(
            soundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long {
                        uiPitches += pitch
                        return 1L
                    }
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            },
            effectiveVolumeProvider = { 1f },
        ).use { router ->
            router.play(ClientUiSoundCue.UI_CLICK)
            router.play(ClientUiSoundCue.UI_ERROR)
        }
        assertTrue(uiPitches.all { it == 1.0f }, "UI audio must never be pitch-jittered")
    }

    @Test
    fun lobbySupportsSelectingAnyAiSeatAndDirectSpawnPinSwap() {
        val state = SkirmishLobbyState()
        state.addAiSeat()
        state.addAiSeat()
        assertEquals(4, state.seats.size)
        assertTrue(state.availableSpawnCount >= 4)
        assertEquals(0, state.effectiveSelectedSeatIndex())
        assertEquals(listOf(1, 2, 3, 4), state.seats.map { it.spawnPoint })

        // Remove 4th seat so spawn 4 is empty, leaving 3 seats on spawns 1, 2, 3
        assertTrue(state.removeOrKickSeat(3))
        assertEquals(3, state.seats.size)

        // Select AI seat 2 (index 1, currently spawn 2) and click spawn pin 1 -> swaps with local host!
        assertTrue(state.selectSeatIndex(1))
        assertEquals(1, state.effectiveSelectedSeatIndex())
        assertTrue(state.clickSpawnPointOnPreview(1))
        assertEquals(2, state.seats[0].spawnPoint, "Local host should swap to AI's previous spawn 2")
        assertEquals(1, state.seats[1].spawnPoint, "Selected AI seat should move to clicked spawn 1")
        assertEquals(3, state.seats[2].spawnPoint, "Uninvolved AI seat 3 must remain unchanged")

        // Click empty spawn pin 4 -> moves selected AI seat 2 cleanly without disturbing others
        if (state.availableSpawnCount >= 4) {
            assertTrue(state.clickSpawnPointOnPreview(4))
            assertEquals(2, state.seats[0].spawnPoint)
            assertEquals(4, state.seats[1].spawnPoint)
            assertEquals(3, state.seats[2].spawnPoint)
        }

        // Removing the selected AI seat resets selection back to valid local host
        assertTrue(state.removeOrKickSeat(1))
        assertEquals(0, state.effectiveSelectedSeatIndex())
    }

    @Test
    fun barePathInputsAreFoldedByDefaultAcrossMapPickerSandboxAndPacks() {
        val skin = Skin()
        val font = BitmapFont(BitmapFont.BitmapFontData(), GdxArray.with(TextureRegion()), true)
        val theme = UiTheme.DEFAULT
        try {
            // 1. MapPickerScreen: folded by default + .map / .tmx copy in ZH and EN
            val picker = MapPickerScreen(
                skin = skin,
                themeProvider = { theme },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onNavigateOpen = {},
                onNavigateClose = {},
                onLoadCustomTmxPath = { null },
            )
            assertFalse(picker.customTmxPathInput.isVisible)
            assertFalse(picker.customTmxLoadButton.isVisible)
            assertTrue(UiStrings.get("mapPicker.customTmxToggle", UiLanguage.ZH).contains(".map / .tmx"))
            assertTrue(UiStrings.get("mapPicker.customTmxToggle", UiLanguage.EN).contains(".map / .tmx"))
            picker.setCustomTmxExpanded(true)
            picker.updateLayout(1280f, 720f)
            assertTrue(picker.customTmxPathInput.isVisible)
            picker.close()

            // 2. TestAndSandboxScreen: folded by default in both FREE_SANDBOX and TEST_SCENES
            val sandbox = TestAndSandboxScreen(
                skin = skin,
                freeSandboxState = SkirmishLobbyState(freeSandboxMode = true),
                testScenes = TestScenarioMenu(),
                development = true,
                themeProvider = { theme },
                iconsProvider = { null },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onNavigateBack = {},
                onOpenMapPicker = { _, _ -> },
                onLoadCustomTmxPath = { null },
                onEnterFreeSandbox = {},
                onLoadTestScene = {},
            )
            sandbox.isVisible = true
            sandbox.updateLayout(1280f, 720f)
            assertFalse(sandbox.advancedPathImportExpanded)
            assertFalse(sandbox.freeTmxPathInput.isVisible)
            assertFalse(sandbox.sceneJsonPathInput.isVisible)
            assertFalse(sandbox.loadPathButton.isVisible)
            assertTrue(sandbox.drawnActions().none { it.actionId == "sandbox-tmx-input" || it.actionId == "sandbox-json-input" })
            assertTrue(sandbox.drawnActions().any { it.actionId == "sandbox-advanced-path-toggle" })

            sandbox.advancedPathImportExpanded = true
            assertTrue(sandbox.freeTmxPathInput.isVisible)
            assertTrue(sandbox.loadPathButton.isVisible)
            assertTrue(sandbox.drawnActions().any { it.actionId == "sandbox-tmx-input" })

            sandbox.selectMode(TestSandboxMode.TEST_SCENES)
            assertTrue(sandbox.sceneJsonPathInput.isVisible)
            sandbox.advancedPathImportExpanded = false
            assertFalse(sandbox.sceneJsonPathInput.isVisible)
            assertTrue(sandbox.drawnActions().none { it.actionId == "sandbox-json-input" })
            sandbox.close()

            // 3. DualColumnPackManagerView: folded by default behind explicit toggle button
            val packs = DualColumnPackManagerView(
                skin = skin,
                kind = PackManagerKind.RESOURCE_PACKS,
                themeProvider = { theme },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                showExtractOriginalButton = true,
                onMovePriority = { _, _ -> },
                onSetPackEnabled = { _, _ -> },
            )
            packs.isVisible = true
            packs.setBounds(0f, 0f, 800f, 480f)
            assertFalse(packs.showPathImportBar)
            assertFalse(packs.pathInput.isVisible)
            assertTrue(packs.advancedPathToggleButton.isVisible)
            assertTrue(packs.drawnActions().any { it.actionId == "resource-advanced-path-toggle" })
            assertTrue(packs.drawnActions().none { it.actionId == "resource-directory" })

            packs.showPathImportBar = true
            assertTrue(packs.pathInput.isVisible)
            assertTrue(packs.importButton.isVisible)
            assertTrue(packs.extractButton!!.isVisible)
            assertTrue(packs.drawnActions().any { it.actionId == "resource-directory" })
            packs.close()

            // 4. Content packs: reload & paging controls sit strictly above advancedPathToggleButton (zero overlap)
            val contentPacks = DualColumnPackManagerView(
                skin = skin,
                kind = PackManagerKind.CONTENT_PACKS,
                themeProvider = { theme },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onMovePriority = { _, _ -> },
                onSetPackEnabled = { _, _ -> },
            )
            contentPacks.isVisible = true
            contentPacks.setBounds(0f, 0f, 800f, 520f)
            assertTrue(
                contentPacks.reloadButton.y >= contentPacks.advancedPathToggleButton.y + contentPacks.advancedPathToggleButton.height,
                "Content pack reload button must sit strictly above the collapsed path toggle bar",
            )
            contentPacks.showPathImportBar = true
            assertTrue(
                contentPacks.reloadButton.y >= contentPacks.advancedPathToggleButton.y + contentPacks.advancedPathToggleButton.height,
                "Content pack reload button must remain strictly above the expanded path toggle bar",
            )
            contentPacks.close()
        } finally {
            skin.dispose()
        }
    }

    @Test
    fun colorblindPalettePersistsAndPropagatesLiveAcrossAllVisualConsumers() {
        val tempDir = Files.createTempDirectory("p041-006-cb-")
        val prevCb = MatchPlayerColors.colorblindModeEnabled
        val skin = Skin()
        val font = BitmapFont(BitmapFont.BitmapFontData(), GdxArray.with(TextureRegion()), true)
        try {
            MatchPlayerColors.colorblindModeEnabled = false
            assertEquals(10, MatchPlayerColors.COLORBLIND_PALETTE_RGB.size)
            assertEquals(10, MatchPlayerColors.COLORBLIND_PALETTE_RGB.toSet().size)
            assertNotEquals(MatchPlayerColors.PALETTE_RGB[0], MatchPlayerColors.COLORBLIND_PALETTE_RGB[0])

            val settingsFile = tempDir.resolve("settings.json")
            val store = UserSettingsStore(settingsFile)
            assertFalse(store.effective.colorblindPalette)

            val settingsScreen = SettingsScreen(
                skin = skin,
                appShell = AppShell(),
                settingsStore = store,
                themeProvider = { UiTheme.DEFAULT },
                iconsProvider = { null },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onNavigateBack = {},
                onLanguageChanged = {},
                onThemeChanged = {},
                onPreviewUiScale = {},
                onCommitUiScale = {},
                onRevertUiScale = {},
            )
            settingsScreen.selectCategory(SettingsCategory.VIDEO)
            settingsScreen.updateLayout(1280f, 720f)
            assertTrue(settingsScreen.drawnActions().any { it.actionId == "settings-colorblind-palette" })

            // Enable colorblind palette via store & verify persistence
            val updated = store.update { it.copy(colorblindPalette = true) }
            assertTrue(updated.colorblindPalette)
            assertTrue(UserSettingsStore(settingsFile).effective.colorblindPalette)

            SandboxSession(sandboxScenario()).use { session ->
                val resources = session.renderResources.withPlayerColorOverrides(
                    mapOf("p1" to MatchPlayerColors.PALETTE_RGB[0], "p2" to MatchPlayerColors.PALETTE_RGB[1]),
                )
                val normalP1 = resources.playerColorRgb("p1")
                val normalTheme0 = UiTheme.DEFAULT.palettes.playerColor(0).cpy()
                val normalMinimapEnemy = MinimapRenderer.resolveUnitDotRgb("p2", "p1", false, MinimapColorMode.FRIEND_FOE, normalP1)

                MatchPlayerColors.colorblindModeEnabled = true
                val cbP1 = resources.playerColorRgb("p1")
                val cbP2 = resources.playerColorRgb("p2")
                val cbTheme0 = UiTheme.DEFAULT.palettes.playerColor(0)
                val cbMinimapEnemy = MinimapRenderer.resolveUnitDotRgb("p2", "p1", false, MinimapColorMode.FRIEND_FOE, cbP2)

                assertEquals(MatchPlayerColors.COLORBLIND_PALETTE_RGB[0], cbP1)
                assertEquals(MatchPlayerColors.COLORBLIND_PALETTE_RGB[1], cbP2)
                assertNotEquals(normalP1, cbP1)
                assertNotEquals(normalTheme0, cbTheme0)
                assertEquals(MinimapRenderer.COLORBLIND_FRIEND_FOE_ENEMY_RGB, cbMinimapEnemy)
                assertNotEquals(normalMinimapEnemy, cbMinimapEnemy)
            }

            // 10-seat normal player perspective (`viewerPlayerId = "p1"`): before & after toggling colorblindPalette,
            // including high-HP enemy health bar differentiation across distinct enemy factions!
            val tenPlayers = (1..10).map { i ->
                com.rustedwarfare.reforge.core.sim.Player(
                    playerId = "p$i",
                    control = if (i == 1) com.rustedwarfare.reforge.core.sim.PlayerControl.LOCAL else com.rustedwarfare.reforge.core.sim.PlayerControl.AI,
                    teamId = "$i",
                )
            }
            val tenSeatScene = sandboxScenario().copy(
                players = tenPlayers,
                economyContract = com.rustedwarfare.reforge.core.sim.EconomyContract(tenPlayers.associate { it.playerId to 4_000L }),
            )
            val tenSeatResources = SandboxRenderResources.from(tenSeatScene).withPlayerColorOverrides(
                (1..10).associate { i -> "p$i" to MatchPlayerColors.PALETTE_RGB[i - 1] },
            )
            // Standard mode (colorblind OFF): all 10 seats map to PALETTE_RGB, and in normal p1 perspective all enemies p2..p10 share FOE_SELECTION_RGB on high-HP bars
            MatchPlayerColors.colorblindModeEnabled = false
            for (slot in 0 until 10) {
                val pid = "p${slot + 1}"
                assertEquals(MatchPlayerColors.PALETTE_RGB[slot], tenSeatResources.playerColorRgb(pid))
                if (slot == 0) {
                    assertEquals(MatchPlayerColors.PALETTE_RGB[0], tenSeatResources.healthBarHighColorRgb("p1", pid))
                } else {
                    assertEquals(MatchPlayerColors.FOE_SELECTION_RGB, tenSeatResources.healthBarHighColorRgb("p1", pid))
                }
            }
            // Colorblind mode ON: all 10 seats map to 10 distinct COLORBLIND_PALETTE_RGB colors, AND in normal p1 player perspective
            // high-HP enemy health bars (p2..p10) each display their distinct colorblind faction color while selection rings keep FOE_SELECTION_RGB!
            MatchPlayerColors.colorblindModeEnabled = true
            val enemyHighBarColors = LinkedHashSet<Int>()
            for (slot in 0 until 10) {
                val pid = "p${slot + 1}"
                assertEquals(MatchPlayerColors.COLORBLIND_PALETTE_RGB[slot], tenSeatResources.playerColorRgb(pid))
                assertEquals(
                    MatchPlayerColors.COLORBLIND_PALETTE_RGB[slot],
                    tenSeatResources.healthBarHighColorRgb("p1", pid),
                    "High-HP health bar for $pid under normal p1 viewer must use seat colorblind color",
                )
                if (slot > 0) {
                    enemyHighBarColors += tenSeatResources.healthBarHighColorRgb("p1", pid)
                    assertEquals(
                        MatchPlayerColors.FOE_SELECTION_RGB,
                        tenSeatResources.selectionRingColorRgb("p1", pid),
                        "Enemy selection ring must retain FOE red semantics",
                    )
                }
            }
            assertEquals(9, enemyHighBarColors.size, "All 9 enemy factions p2..p10 must have distinct high-HP health bar colors")
            assertNotEquals(
                tenSeatResources.healthBarHighColorRgb("p1", "p2"),
                tenSeatResources.healthBarHighColorRgb("p1", "p3"),
                "Two distinct enemy factions must never share fixed red high-HP bars in colorblind mode",
            )
            assertEquals(MatchPlayerColors.NEUTRAL_RGB, tenSeatResources.healthBarHighColorRgb("p1", "neutral"))

            settingsScreen.close()
        } finally {
            MatchPlayerColors.colorblindModeEnabled = prevCb
            skin.dispose()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun phaseThirteenFinalVersionStubAndForbiddenWordHygieneGuardsPass() {
        val root = repoRoot()
        val displayVer = ReforgeVersion.DISPLAY_VERSION
        assertTrue(Regex("""^v\d+\.\d+\.\d+$""").matches(displayVer), "Invalid DISPLAY_VERSION format: $displayVer")
        val bareVer = displayVer.removePrefix("v")
        val researchSource = String(
            Files.readAllBytes(root.resolve("Engine/research/src/main/kotlin/com/rustedwarfare/reforge/research/ResearchStateHash.kt")),
            Charsets.UTF_8,
        )
        val researchVer = Regex("""RESEARCH_ENGINE_VERSION\s*:\s*String\s*=\s*"([^"]+)"""")
            .find(researchSource)?.groupValues?.get(1)
        assertEquals(displayVer, researchVer)
        val readmeText = String(Files.readAllBytes(root.resolve("README.md")), Charsets.UTF_8)
        assertTrue(readmeText.contains("`$displayVer`"), "README.md must match single-source ReforgeVersion.DISPLAY_VERSION ($displayVer)")
        val citationText = String(Files.readAllBytes(root.resolve("CITATION.cff")), Charsets.UTF_8)
        assertTrue(citationText.contains("""version: "$bareVer""""), "CITATION.cff must match single-source ReforgeVersion.DISPLAY_VERSION ($bareVer)")

        val forbidden = "\u5bbe\u8bed"
        val offenders = ArrayList<String>()
        val stubOffenders = ArrayList<String>()
        val internalIdOffenders = ArrayList<String>()
        val moduleDirs = Files.list(root.resolve("Engine")).use { dirs ->
            dirs.filter { Files.isDirectory(it.resolve("src/main")) }.toList()
        }
        for (modDir in moduleDirs) {
            Files.walk(modDir.resolve("src/main")).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.forEach { file ->
                    val rel = root.relativize(file).toString().replace('\\', '/')
                    val text = String(Files.readAllBytes(file), Charsets.UTF_8)
                    if (text.contains(forbidden)) {
                        offenders += rel
                    }
                    if (text.contains("FRONTIER-STUB") && text.contains("ENG-P041")) {
                        stubOffenders += rel
                    }
                    if (text.contains("ENG-P041")) {
                        internalIdOffenders += rel
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "Forbidden wording found in production Kotlin sources: $offenders")
        assertTrue(stubOffenders.isEmpty(), "Residual ENG-P041 FRONTIER-STUB markers found: $stubOffenders")
        assertTrue(internalIdOffenders.isEmpty(), "Residual ENG-P041 internal tracking IDs found in production sources: $internalIdOffenders")
    }
}
