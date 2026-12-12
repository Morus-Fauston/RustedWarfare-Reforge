package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Automated contract, wiring, mute/anti-spam redline, settlement rising-edge, and external pack fallback
 * verification for `UI-P005-001`.
 */
class UiP005001AudioContractAndWiringTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var skin: Skin
    private lateinit var font: BitmapFont
    private val themeProvider = UiThemeProvider { UiTheme.DEFAULT }

    @BeforeEach
    fun setUp() {
        UiStrings.currentLanguage = UiLanguage.ZH
        font = BitmapFont(BitmapFont.BitmapFontData(), com.badlogic.gdx.utils.Array.with(TextureRegion()), true)
        skin = object : Skin() {
            override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
        }.apply {
            add("white", TextureRegion(), TextureRegion::class.java)
            add("white", BaseDrawable(), Drawable::class.java)
        }
    }

    @AfterEach
    fun tearDown() {
        UiStrings.currentLanguage = UiLanguage.DEFAULT
    }

    private data class RecordedPlay(
        val eventId: String,
        val fileName: String,
        val volume: Float,
        val source: String,
    )

    private class AudioHarness(
        initialVolume: Float = 1.0f,
    ) : AutoCloseable {
        var nowMs: Long = 10_000L
        var effectiveVolume: Float = initialVolume
        val played = ArrayList<RecordedPlay>()
        val closedHandles = ArrayList<Path>()

        private val lastFileByHandle = HashMap<Long, String>()
        private var nextVoice = 1L

        val router = ClientUiAudioRouter(
            soundFactory = PlaybackSoundFactory { prep ->
                assertTrue(Files.isRegularFile(prep.path), "Expected audio WAV file on disk: ${prep.path}")
                val fileName = prep.path.fileName.toString()
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long {
                        val voice = nextVoice++
                        lastFileByHandle[voice] = fileName
                        return voice
                    }

                    override fun stop() = Unit

                    override fun close() {
                        closedHandles.add(prep.path)
                    }
                }
            },
            effectiveVolumeProvider = { effectiveVolume },
            evidence = ClientEvidence { kind, data ->
                if (kind == "client-ui-sound") {
                    val voice = (data["voice"] as Number).toLong()
                    played += RecordedPlay(
                        eventId = data["eventId"].toString(),
                        fileName = lastFileByHandle[voice].orEmpty(),
                        volume = (data["volume"] as Number).toFloat(),
                        source = data["source"].toString(),
                    )
                }
            },
            clockMillis = { nowMs },
        )

        val sink: UiSoundSink = router.asSoundSink()

        fun advance(ms: Long = 2_000L) {
            nowMs += ms
        }

        fun clearRecorded() {
            played.clear()
        }

        fun eventIds(): List<String> = played.map { it.eventId }

        override fun close() {
            router.close()
        }
    }

    private fun fireTouch(actor: Actor, type: InputEvent.Type, x: Float = 4f, y: Float = 4f, pointer: Int = 0) {
        val stagePos = actor.localToStageCoordinates(com.badlogic.gdx.math.Vector2(x, y))
        val ev = InputEvent().apply {
            this.type = type
            this.stage = actor.stage
            this.stageX = stagePos.x
            this.stageY = stagePos.y
            this.pointer = pointer
            this.button = Input.Buttons.LEFT
            this.target = actor
            this.listenerActor = actor
        }
        actor.fire(ev)
    }

    private fun fireHover(actor: Actor, enter: Boolean) {
        val ev = InputEvent().apply {
            this.type = if (enter) InputEvent.Type.enter else InputEvent.Type.exit
            this.pointer = -1
            this.target = actor
            this.listenerActor = actor
        }
        actor.fire(ev)
    }

    private fun fireClick(actor: Actor, x: Float = 4f, y: Float = 4f) {
        fireTouch(actor, InputEvent.Type.touchDown, x, y)
        fireTouch(actor, InputEvent.Type.touchUp, x, y)
    }

    private fun createHeadlessStage(width: Int = 960, height: Int = 640): Stage {
        val viewport = object : com.badlogic.gdx.utils.viewport.Viewport() {
            override fun apply(centerCamera: Boolean) = Unit
            override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
                setScreenBounds(0, 0, screenWidth, screenHeight)
            }
        }.apply {
            camera = object : OrthographicCamera() {
                override fun update() = Unit
                override fun update(updateFrustum: Boolean) = Unit
            }
            setWorldSize(width.toFloat(), height.toFloat())
            setScreenBounds(0, 0, width, height)
        }
        val colorVal = Color(1f, 1f, 1f, 1f)
        val matrixVal = com.badlogic.gdx.math.Matrix4()
        val batch = java.lang.reflect.Proxy.newProxyInstance(
            com.badlogic.gdx.graphics.g2d.Batch::class.java.classLoader,
            arrayOf(com.badlogic.gdx.graphics.g2d.Batch::class.java),
        ) { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Float.TYPE -> 0f
                Color::class.java -> colorVal
                com.badlogic.gdx.math.Matrix4::class.java -> matrixVal
                else -> null
            }
        } as com.badlogic.gdx.graphics.g2d.Batch
        return Stage(viewport, batch)
    }

    private fun publicFixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)?.toAbsolutePath()?.normalize()
            ?: listOf(
                Paths.get("../../SimulationTest/public/inputs"),
                Paths.get("../SimulationTest/public/inputs"),
                Paths.get("SimulationTest/public/inputs"),
            ).map { it.toAbsolutePath().normalize() }.first { Files.isDirectory(it) }

    private fun loadPhaseSevenPack(): LoadedContentPack {
        val packDir = publicFixturesDir().resolve("phase-seven-sandbox/json/package")
        val res = ContentLoader.loadContentPack(packDir)
        check(res is ContentResult.Success<LoadedContentPack>) { "Failed to load phase-seven pack: $res" }
        return res.value
    }

    private fun buildScenario(
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        players: List<Player>,
        winMode: MatchWinMode = MatchWinMode.STANDARD,
    ): Scenario {
        val base = ControlledScenario.load(publicFixturesDir().resolve("production-combat/combat"))
        val objIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap()
        return base.copy(
            players = players,
            unitDefinitions = defs,
            units = spawns,
            combatContract = CombatContract(20261207, -1, objIds, (spawns.size + 1).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to 10_000L }),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(defs),
            matchRulesContract = MatchRulesContract(winMode = winMode, incomeMultiplier = 1.0f),
        )
    }

    @Test
    fun allFifteenCuesPlayWithExactCooldownGroupsAndPartialExternalPackFallsBackFor31To36() {
        AudioHarness(initialVolume = 0.75f).use { harness ->
            val r = harness.router
            r.bindResolvedSounds(null)
            assertEquals(15, ClientUiSoundCue.entries.size)

            // Verify cooldown throttle for each new group: tab=35ms, modal=80ms, launch=500ms, settlement=1500ms
            val checks = listOf(
                Triple(ClientUiSoundCue.UI_TAB_SWITCH, 30L, 35L),
                Triple(ClientUiSoundCue.UI_MODAL_OPEN, 70L, 80L),
                Triple(ClientUiSoundCue.UI_MODAL_CLOSE, 70L, 80L),
                Triple(ClientUiSoundCue.UI_MATCH_START, 400L, 500L),
                Triple(ClientUiSoundCue.UI_MATCH_VICTORY, 1_400L, 1_500L),
                Triple(ClientUiSoundCue.UI_MATCH_DEFEAT, 1_400L, 1_500L),
            )
            for ((cue, withinMs, allowMs) in checks) {
                harness.advance(3_000L)
                assertTrue(r.play(cue), "Initial play for ${cue.eventId} must succeed")
                harness.advance(withinMs)
                assertFalse(r.play(cue), "Play within ${withinMs}ms for ${cue.eventId} must be throttled")
                harness.advance(allowMs - withinMs)
                assertTrue(r.play(cue), "Play after ${allowMs}ms for ${cue.eventId} must succeed")
            }

            // Build a partial external ResolvedResourceSounds covering ONLY #22..#30 (simulating Steam original pack)
            val extWav = tempDir.resolve("ext-override.wav")
            val bundledBytes = requireNotNull(
                ClientUiAudioRouter::class.java.classLoader.getResourceAsStream("sounds/ui-click.wav"),
            ).use { it.readBytes() }
            Files.write(extWav, bundledBytes)
            val extSoundId = ResourceId.parse("ext:sounds/override")
            val extPrepared = PreparedResourceSound(
                path = extWav,
                channels = 1,
                sampleRate = 44100,
                frames = (bundledBytes.size - 44) / 2,
                bytes = bundledBytes.size,
                sha256 = "0".repeat(64),
            )
            val legacyCues = listOf(
                ClientUiSoundCue.ORDER_MOVE,
                ClientUiSoundCue.ORDER_ATTACK,
                ClientUiSoundCue.ORDER_ATTACK_ALT,
                ClientUiSoundCue.UI_CLICK,
                ClientUiSoundCue.UI_QUEUE_ADD,
                ClientUiSoundCue.UI_QUEUE_REMOVE,
                ClientUiSoundCue.UI_ERROR,
                ClientUiSoundCue.ALERT_WARNING,
                ClientUiSoundCue.UI_MESSAGE,
            )
            val extendedCues = listOf(
                ClientUiSoundCue.UI_TAB_SWITCH,
                ClientUiSoundCue.UI_MODAL_OPEN,
                ClientUiSoundCue.UI_MODAL_CLOSE,
                ClientUiSoundCue.UI_MATCH_START,
                ClientUiSoundCue.UI_MATCH_VICTORY,
                ClientUiSoundCue.UI_MATCH_DEFEAT,
            )
            val events = legacyCues.associate { cue ->
                cue.resourceId to ResourceSoundEvent(listOf(ResourceSoundCandidate(extSoundId, 1)))
            }
            val eventProviders = legacyCues.associate { it.resourceId to "external:original-pack" }
            val candidateProviders = legacyCues.associate { it.resourceId to listOf("external:original-pack") }
            val partialExternal = ResolvedResourceSounds(
                order = listOf("external:original-pack"),
                sounds = mapOf(extSoundId to extPrepared),
                events = events,
                soundProviders = mapOf(extSoundId to "external:original-pack"),
                eventProviders = eventProviders,
                candidateProviders = candidateProviders,
            )

            harness.clearRecorded()
            r.bindResolvedSounds(partialExternal)

            for (cue in legacyCues) {
                harness.advance(3_000L)
                assertTrue(r.play(cue), "Legacy cue ${cue.eventId} must play from external pack")
                val rec = harness.played.last()
                assertEquals("external:original-pack", rec.source)
                assertEquals("ext-override.wav", rec.fileName)
            }
            for (cue in extendedCues) {
                harness.advance(3_000L)
                assertTrue(r.play(cue), "Extended cue ${cue.eventId} must auto-fallback to bundled WAV")
                val rec = harness.played.last()
                assertEquals("bundled-fallback", rec.source)
                assertEquals(cue.defaultResourceRelPath.substringAfterLast('/'), rec.fileName)
            }

            // Releasing match sounds drops external pack handles without stopping/closing active bundled UI cues (e.g. UI_MATCH_START)
            harness.advance(3_000L)
            assertTrue(r.play(ClientUiSoundCue.UI_MATCH_START))
            val matchStartClosedBefore = harness.closedHandles.count { it.fileName.toString() == "ui-match-start.wav" }
            val closedBefore = harness.closedHandles.size
            r.releaseMatchSounds()
            assertTrue(harness.closedHandles.size > closedBefore, "releaseMatchSounds must close external match handles")
            assertEquals(
                matchStartClosedBefore,
                harness.closedHandles.count { it.fileName.toString() == "ui-match-start.wav" },
                "releaseMatchSounds must NOT stop/close active bundled ui-match-start.wav handle",
            )
            // Re-binding a new match's resolved sounds must also preserve bundled ui-match-start.wav playback
            r.bindResolvedSounds(partialExternal)
            assertEquals(
                matchStartClosedBefore,
                harness.closedHandles.count { it.fileName.toString() == "ui-match-start.wav" },
                "bindResolvedSounds must NOT cut off active bundled ui-match-start.wav handle",
            )
            // Full releaseLoadedSounds (Android pause) releases all handles and keeps router reusable
            r.releaseLoadedSounds()
            assertTrue(
                harness.closedHandles.count { it.fileName.toString() == "ui-match-start.wav" } > matchStartClosedBefore,
                "releaseLoadedSounds must release bundled handles on Android pause",
            )
            harness.clearRecorded()
            harness.advance(3_000L)
            assertTrue(r.play(ClientUiSoundCue.UI_CLICK))
            assertEquals("bundled-fallback", harness.played.last().source)
            assertEquals("ui-click.wav", harness.played.last().fileName)
        }
    }

    @Test
    fun standardControlsAndModalsEmitAccurateCuesWithZeroHoverAndZeroProgrammaticNoise() = withHeadlessGdx {
        AudioHarness(initialVolume = 1.0f).use { harness ->
            val stage = createHeadlessStage()
            val sink = harness.sink

            // 1. OutGameButton: hover emits 0 sound; click emits UI_CLICK; disabled click emits UI_ERROR
            var clicked = 0
            val btn = OutGameButton(
                skin = skin,
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                labelProvider = { "确定" },
                soundSink = sink,
                disabledClickSound = ClientUiSoundCue.UI_ERROR,
                onClick = { clicked++ },
            ).apply { setBounds(10f, 10f, 120f, 36f) }
            stage.addActor(btn)

            fireHover(btn, enter = true)
            fireHover(btn, enter = false)
            assertTrue(harness.played.isEmpty(), "Hover enter/exit must emit 0 sounds")

            fireClick(btn, 20f, 18f)
            assertEquals(1, clicked)
            assertEquals(listOf(ClientUiSoundCue.UI_CLICK.eventId), harness.eventIds())

            harness.advance(500L)
            btn.enabled = false
            fireTouch(btn, InputEvent.Type.touchDown, 20f, 18f)
            assertEquals(1, clicked)
            assertEquals(
                listOf(ClientUiSoundCue.UI_CLICK.eventId, ClientUiSoundCue.UI_ERROR.eventId),
                harness.eventIds(),
            )

            // 2. SubPageTopBar: back button click emits UI_MODAL_CLOSE, hover emits 0
            harness.clearRecorded()
            harness.advance(500L)
            var backCalled = 0
            val topBar = SubPageTopBar(
                skin = skin,
                titleKey = "settings.title",
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                soundSink = sink,
                onBack = { backCalled++ },
            )
            topBar.updateBounds(960f, 640f)
            stage.addActor(topBar)
            fireHover(topBar.backButtonActor, enter = true)
            assertTrue(harness.played.isEmpty(), "TopBar back button hover must be silent")
            fireClick(topBar.backButtonActor, 10f, 10f)
            assertEquals(1, backCalled)
            assertEquals(listOf(ClientUiSoundCue.UI_MODAL_CLOSE.eventId), harness.eventIds())

            // 3. SegmentedControl: programmatic setters emit 0; user selection emits UI_TAB_SWITCH
            harness.clearRecorded()
            harness.advance(500L)
            val seg = SegmentedControl(
                skin = skin,
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                options = listOf("A", "B", "C"),
                initialSelected = "A",
                labelOf = { it },
                soundSink = sink,
                onSelected = {},
            ).apply { setBounds(0f, 0f, 240f, 32f) }
            seg.setSelectedSilently("B")
            seg.setOptionsAndSelection(listOf("A", "B", "C"), "A")
            assertTrue(harness.played.isEmpty(), "Programmatic SegmentedControl sync must be silent")
            seg.select("B")
            assertEquals(listOf(ClientUiSoundCue.UI_TAB_SWITCH.eventId), harness.eventIds())

            // 4. UnifiedDropdown: openPopup + select emit UI_TAB_SWITCH; programmatic setSelectedSilently emits 0
            harness.clearRecorded()
            harness.advance(500L)
            val dropdown = UnifiedDropdown(
                skin = skin,
                themeProvider = themeProvider,
                iconsProvider = { null },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                options = listOf("1", "2", "3"),
                initialSelected = "1",
                labelOf = { it },
                soundSink = sink,
                onSelected = {},
            ).apply { setBounds(100f, 200f, 160f, 32f) }
            stage.addActor(dropdown)
            dropdown.setSelectedSilently("2")
            dropdown.setOptionsAndSelection(listOf("1", "2", "3"), "1")
            assertTrue(harness.played.isEmpty(), "Programmatic UnifiedDropdown sync must be silent")
            dropdown.togglePopup()
            assertTrue(dropdown.isPopupOpen)
            harness.advance(100L)
            dropdown.select("3")
            assertEquals(
                listOf(ClientUiSoundCue.UI_TAB_SWITCH.eventId, ClientUiSoundCue.UI_TAB_SWITCH.eventId),
                harness.eventIds(),
            )

            // 5. OutGameTextInput: typing / text mutation emits 0 sound (Redline 1)
            harness.clearRecorded()
            harness.advance(500L)
            val input = OutGameTextInput(
                skin = skin,
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                placeholderKey = "common.close",
            )
            input.text = "C:/maps/test.tmx"
            val keyEv = InputEvent().apply {
                type = InputEvent.Type.keyTyped
                character = 'a'
                target = input
                listenerActor = input
            }
            input.fire(keyEv)
            assertTrue(harness.played.isEmpty(), "Text input typing/editing must remain 100% silent")

            // 6. Modals (MoreMatchSettingsModal & UiScaleConfirmModal): open -> UI_MODAL_OPEN, close/confirm -> UI_MODAL_CLOSE
            harness.clearRecorded()
            val appShell = AppShell()
            val lobbyState = SkirmishLobbyState(initialMap = OutGameMapCatalog.defaultEntry())
            val moreModal = MoreMatchSettingsModal(
                skin = skin,
                appShell = appShell,
                lobbyState = lobbyState,
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onRulesUpdated = {},
                soundSink = sink,
            )
            harness.advance(500L)
            moreModal.open()
            harness.advance(200L)
            moreModal.confirmButton.triggerClick()
            assertEquals(
                listOf(ClientUiSoundCue.UI_MODAL_OPEN.eventId, ClientUiSoundCue.UI_MODAL_CLOSE.eventId),
                harness.eventIds(),
            )

            harness.clearRecorded()
            val scaleModal = UiScaleConfirmModal(
                skin = skin,
                appShell = appShell,
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onConfirmKeep = {},
                onRevertScale = {},
                soundSink = sink,
            )
            harness.advance(500L)
            scaleModal.open(1.0f, 1.25f)
            harness.advance(200L)
            scaleModal.keepButton.triggerClick()
            assertEquals(
                listOf(ClientUiSoundCue.UI_MODAL_OPEN.eventId, ClientUiSoundCue.UI_MODAL_CLOSE.eventId),
                harness.eventIds(),
            )

            // 6b. SettingsScreen uiScaleSegmented -> switching UI scale emits ONLY UI_MODAL_OPEN (no 0ms UI_TAB_SWITCH overlap)
            harness.clearRecorded()
            val settingsStore = UserSettingsStore(tempDir.resolve("settings-scale-audio.json"))
            val settingsScreen = SettingsScreen(
                skin = skin,
                appShell = appShell,
                settingsStore = settingsStore,
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onNavigateBack = {},
                soundSink = sink,
                clockMillis = { harness.nowMs },
            )
            try {
                harness.advance(500L)
                settingsScreen.uiScaleSegmented.select(1.25f)
                assertTrue(settingsScreen.uiScaleModal.isOpen)
                assertEquals(
                    listOf(ClientUiSoundCue.UI_MODAL_OPEN.eventId),
                    harness.eventIds(),
                    "Switching UI scale must emit only UI_MODAL_OPEN without overlapping UI_TAB_SWITCH",
                )
                harness.advance(200L)
                settingsScreen.uiScaleModal.revertButton.triggerClick()
                assertEquals(
                    listOf(ClientUiSoundCue.UI_MODAL_OPEN.eventId, ClientUiSoundCue.UI_MODAL_CLOSE.eventId),
                    harness.eventIds(),
                )
            } finally {
                settingsScreen.close()
            }

            // 7. SkirmishLobbyScreen start button: valid -> UI_MATCH_START, invalid -> UI_ERROR
            harness.clearRecorded()
            var canStart = true
            val lobbyScreen = SkirmishLobbyScreen(
                skin = skin,
                appShell = appShell,
                lobbyState = lobbyState,
                themeProvider = themeProvider,
                iconsProvider = { null },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                canStartProvider = { canStart },
                onNavigateBack = {},
                onOpenMapPicker = { _, _ -> },
                onLoadCustomTmxPath = { null },
                onStartMatch = {},
                soundSink = sink,
            )
            harness.advance(1_000L)
            lobbyScreen.startMatchButton.triggerClick()
            canStart = false
            harness.advance(1_000L)
            lobbyScreen.startMatchButton.triggerClick()
            assertEquals(
                listOf(ClientUiSoundCue.UI_MATCH_START.eventId, ClientUiSoundCue.UI_ERROR.eventId),
                harness.eventIds(),
            )
            lobbyScreen.close()

            // 8. DualColumnPackManagerView: enable -> UI_QUEUE_ADD, disable -> UI_QUEUE_REMOVE, blank import -> UI_ERROR
            harness.clearRecorded()
            val packView = DualColumnPackManagerView(
                skin = skin,
                kind = PackManagerKind.RESOURCE_PACKS,
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onMovePriority = { _, _ -> },
                onSetPackEnabled = { _, _ -> },
                soundSink = sink,
            )
            packView.setEntries(
                listOf(
                    DualColumnPackEntry(
                        id = "pack:enabled",
                        title = "Enabled",
                        subtitle = "v1",
                        enabled = true,
                        badgeStyle = PackIconBadgeStyle.CUSTOM_RESOURCE,
                    ),
                    DualColumnPackEntry(
                        id = "reforge:base",
                        title = "Base",
                        subtitle = "base",
                        enabled = true,
                        lockedBottom = true,
                        canEnable = false,
                        badgeStyle = PackIconBadgeStyle.BASE_RESOURCE,
                    ),
                    DualColumnPackEntry(
                        id = "pack:avail",
                        title = "Avail",
                        subtitle = "v1",
                        enabled = false,
                        badgeStyle = PackIconBadgeStyle.CUSTOM_RESOURCE,
                    ),
                ),
            )
            harness.advance(500L)
            assertTrue(packView.triggerPackActionForTest("pack:avail", "enable"))
            harness.advance(500L)
            assertTrue(packView.triggerPackActionForTest("pack:enabled", "disable"))
            harness.advance(500L)
            packView.showPathImportBar = true
            packView.pathInput.text = ""
            packView.importButton.triggerClick()
            assertEquals(
                listOf(
                    ClientUiSoundCue.UI_QUEUE_ADD.eventId,
                    ClientUiSoundCue.UI_QUEUE_REMOVE.eventId,
                    ClientUiSoundCue.UI_ERROR.eventId,
                ),
                harness.eventIds(),
            )
            packView.close()
        }
    }

    @Test
    fun volumeSliderEmitsZeroSoundsDuringContinuousDragOnceOnReleaseWith180msThrottleAndRespectsMute() = withHeadlessGdx {
        AudioHarness(initialVolume = 0.5f).use { harness ->
            val stage = createHeadlessStage()
            val slider = OutGameSlider(
                skin = skin,
                themeProvider = themeProvider,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                minValue = 0f,
                maxValue = 1f,
                stepSize = 0.05f,
                initialValue = 0.5f,
                valueFormatter = { "${(it * 100).toInt()}%" },
                soundSink = harness.sink,
                clockMillis = { harness.nowMs },
                onValueChanged = { v -> harness.effectiveVolume = v },
            ).apply { setBounds(0f, 0f, 200f, 28f) }
            stage.addActor(slider)

            // Programmatic setValueSilently -> 0 sounds
            slider.setValueSilently(0.6f)
            assertTrue(harness.played.isEmpty())

            // Continuous drag (touchDown + 20 touchDragged frames) -> 0 sounds while dragging
            fireTouch(slider, InputEvent.Type.touchDown, x = 80f, y = 14f)
            for (i in 1..20) {
                harness.advance(10L)
                fireTouch(slider, InputEvent.Type.touchDragged, x = 80f + i * 5f, y = 14f)
            }
            assertTrue(harness.played.isEmpty(), "Continuous slider drag must emit 0 sounds")

            // Release -> 1 UI_CLICK at updated volume (x=180/200 -> 0.90)
            fireTouch(slider, InputEvent.Type.touchUp, x = 180f, y = 14f)
            assertEquals(1, harness.played.size, "Slider release must emit exactly 1 preview sound")
            assertEquals(ClientUiSoundCue.UI_CLICK.eventId, harness.played.single().eventId)
            assertTrue(harness.effectiveVolume > 0.7f)
            assertEquals(
                ClientUiSoundCue.UI_CLICK.defaultVolume * harness.effectiveVolume,
                harness.played.single().volume,
                0.01f,
            )

            // Discrete jump within < 180ms -> throttled (0 extra sounds)
            harness.advance(100L)
            slider.setValueAndNotify(0.75f)
            assertEquals(1, harness.played.size, "Discrete slider clicks < 180ms must be throttled")

            // Discrete jump after >= 180ms -> plays 1 preview at new volume
            harness.advance(100L)
            slider.setValueAndNotify(0.4f)
            assertEquals(2, harness.played.size, "Discrete slider click >= 180ms must play 1 preview")

            // Drag to 0% -> 0 sounds on release because effectiveVolume == 0
            harness.advance(500L)
            fireTouch(slider, InputEvent.Type.touchDown, x = 0f, y = 14f)
            fireTouch(slider, InputEvent.Type.touchUp, x = 0f, y = 14f)
            assertEquals(0f, harness.effectiveVolume, 1e-4f)
            assertEquals(2, harness.played.size, "Dragging volume to 0% must emit 0 preview sounds")
        }
    }

    @Test
    fun settlementOverlayEmitsSingleRisingEdgeCueForHumanVictoryHumanDefeatAndAllAiSpectator() {
        val pack = loadPhaseSevenPack()

        // 1. Human Victory -> single UI_MATCH_VICTORY, never re-triggers on subsequent frames/collapse/reopen
        AudioHarness(initialVolume = 1.0f).use { harness ->
            val spawns = listOf(
                UnitSpawn("cc-1", "p1", "commandCenter", Position(120.0, 120.0), 0.0),
                UnitSpawn("cc-2", "p2", "commandCenter", Position(420.0, 120.0), 0.0),
            )
            val players = listOf(
                Player("p1", PlayerControl.LOCAL, "1"),
                Player("p2", PlayerControl.AI, "2"),
            )
            SandboxSession(
                buildScenario(pack.units, spawns, players, MatchWinMode.STANDARD),
                options = SandboxOptions(mode = SandboxMode.MEMORY, deploymentEnabled = true),
            ).use { session ->
                val overlay = MatchSettlementOverlay(
                    skin = skin,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    onSpectateChosen = {},
                    onRestartMatch = {},
                    onReturnToLobby = {},
                    onConfirmSurrender = {},
                    soundSink = harness.sink,
                )
                session.submitSandboxCommand("/destroy cc-2")
                session.tick()
                assertTrue(session.isMatchFinished)
                overlay.stepAndObserve(session, 0.016f)
                assertEquals(listOf(ClientUiSoundCue.UI_MATCH_VICTORY.eventId), harness.eventIds())

                // Subsequent frames, auto-expand, collapse, and reopen must NOT re-emit settlement audio
                repeat(10) {
                    harness.advance(2_000L)
                    overlay.stepAndObserve(session, 0.3f)
                }
                assertEquals(SettlementOverlayPhase.EXPANDED, overlay.phase)
                overlay.collapseToSpectate()
                harness.advance(2_000L)
                overlay.stepAndObserve(session, 0.016f)
                overlay.reopenExpanded()
                harness.advance(2_000L)
                overlay.stepAndObserve(session, 0.016f)
                assertEquals(1, harness.played.count { it.eventId == ClientUiSoundCue.UI_MATCH_VICTORY.eventId })
            }
        }

        // 2. Human Defeat -> single UI_MATCH_DEFEAT
        AudioHarness(initialVolume = 1.0f).use { harness ->
            val spawns = listOf(
                UnitSpawn("cc-1", "p1", "commandCenter", Position(120.0, 120.0), 0.0),
                UnitSpawn("cc-2", "p2", "commandCenter", Position(420.0, 120.0), 0.0),
            )
            val players = listOf(
                Player("p1", PlayerControl.LOCAL, "1"),
                Player("p2", PlayerControl.AI, "2"),
            )
            SandboxSession(buildScenario(pack.units, spawns, players, MatchWinMode.STANDARD)).use { session ->
                val overlay = MatchSettlementOverlay(
                    skin = skin,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    onSpectateChosen = {},
                    onRestartMatch = {},
                    onReturnToLobby = {},
                    onConfirmSurrender = {},
                    soundSink = harness.sink,
                )
                assertTrue(session.surrender() is ActionResult.Accepted)
                session.tick()
                assertTrue(session.isMatchFinished)
                overlay.stepAndObserve(session, 0.016f)
                assertEquals(listOf(ClientUiSoundCue.UI_MATCH_DEFEAT.eventId), harness.eventIds())
            }
        }

        // 3. All-AI Spectator match end -> neutral UI_MODAL_OPEN (never victory or defeat)
        AudioHarness(initialVolume = 1.0f).use { harness ->
            val spawns = listOf(
                UnitSpawn("cc-1", "p1", "commandCenter", Position(120.0, 120.0), 0.0),
                UnitSpawn("cc-2", "p2", "commandCenter", Position(420.0, 120.0), 0.0),
            )
            val players = listOf(
                Player("p1", PlayerControl.AI, "1"),
                Player("p2", PlayerControl.AI, "2"),
            )
            SandboxSession(
                buildScenario(pack.units, spawns, players, MatchWinMode.STANDARD),
                options = SandboxOptions(mode = SandboxMode.MEMORY, deploymentEnabled = true),
            ).use { session ->
                val overlay = MatchSettlementOverlay(
                    skin = skin,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    onSpectateChosen = {},
                    onRestartMatch = {},
                    onReturnToLobby = {},
                    onConfirmSurrender = {},
                    soundSink = harness.sink,
                )
                session.submitSandboxCommand("/destroy cc-2")
                session.tick()
                assertTrue(session.isMatchFinished)
                overlay.stepAndObserve(session, 0.016f)
                assertEquals(listOf(ClientUiSoundCue.UI_MODAL_OPEN.eventId), harness.eventIds())
                assertNotEquals(ClientUiSoundCue.UI_MATCH_VICTORY.eventId, harness.played.single().eventId)
                assertNotEquals(ClientUiSoundCue.UI_MATCH_DEFEAT.eventId, harness.played.single().eventId)
            }
        }
    }

    @Test
    fun inGameSandboxInputSpectatorPerspectiveAndGlobalBuildPanelUseNewCuesAndHiddenBridgeIsSilent() {
        val pack = loadPhaseSevenPack()
        val spawns = listOf(
            UnitSpawn("cc-1", "p1", "commandCenter", Position(120.0, 120.0), 0.0),
            UnitSpawn("cc-2", "p2", "commandCenter", Position(420.0, 120.0), 0.0),
        )
        val players = listOf(
            Player("p1", PlayerControl.AI, "1"),
            Player("p2", PlayerControl.AI, "2"),
        )
        AudioHarness(initialVolume = 1.0f).use { harness ->
            SandboxSession(buildScenario(pack.units, spawns, players, MatchWinMode.SANDBOX)).use { session ->
                val map = MapProjection(600.0, 400.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true)
                val input = SandboxInput(
                    session = { session },
                    projection = { map },
                    uiPoint = { sx, sy -> Position(sx.toDouble(), sy.toDouble()) },
                    active = { true },
                    editing = { false },
                    pressed = { false },
                    onAudioCue = { harness.router.play(it) },
                    clockMillis = { harness.nowMs },
                )

                // Spectator perspective switch (`1`, then `~`) -> UI_TAB_SWITCH
                harness.advance(500L)
                assertTrue(input.keyDown(Input.Keys.NUM_1))
                harness.advance(500L)
                assertTrue(input.keyDown(Input.Keys.GRAVE))
                assertEquals(
                    listOf(
                        ClientUiSoundCue.UI_TAB_SWITCH.eventId,
                        ClientUiSoundCue.UI_TAB_SWITCH.eventId,
                    ),
                    harness.eventIds(),
                )
            }

            // Local human session: Global build panel open -> UI_MODAL_OPEN, close -> UI_MODAL_CLOSE
            harness.clearRecorded()
            val humanSpawns = listOf(
                UnitSpawn("cc-1", "p1", "commandCenter", Position(120.0, 120.0), 0.0),
                UnitSpawn("b-1", "p1", "builder", Position(180.0, 160.0), 0.0),
                UnitSpawn("cc-2", "p2", "commandCenter", Position(420.0, 120.0), 0.0),
            )
            val humanPlayers = listOf(
                Player("p1", PlayerControl.LOCAL, "1"),
                Player("p2", PlayerControl.AI, "2"),
            )
            SandboxSession(buildScenario(pack.units, humanSpawns, humanPlayers, MatchWinMode.SANDBOX)).use { humanSession ->
                val map = MapProjection(600.0, 400.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true)
                val input = SandboxInput(
                    session = { humanSession },
                    projection = { map },
                    uiPoint = { sx, sy -> Position(sx.toDouble(), sy.toDouble()) },
                    active = { true },
                    editing = { false },
                    pressed = { false },
                    onAudioCue = { harness.router.play(it) },
                    clockMillis = { harness.nowMs },
                )
                harness.advance(500L)
                input.toggleGlobalBuildPanel()
                harness.advance(500L)
                input.toggleGlobalBuildPanel()
                assertEquals(
                    listOf(
                        ClientUiSoundCue.UI_MODAL_OPEN.eventId,
                        ClientUiSoundCue.UI_MODAL_CLOSE.eventId,
                    ),
                    harness.eventIds(),
                )
            }
        }

        // Hidden automation bridge on BootstrapScreen remains silent when manipulated programmatically (Redline 3)
        val boot = BootstrapScreen(initialContent = false, openSetup = true)
        try {
            assertEquals(0, boot.uiAudio.totalPlayedCountForTest)
            boot.skirmishLobbyState.updateWinMode(SkirmishWinMode.ELIMINATION)
            boot.appShell.push(OutGameRoute.SETTINGS)
            boot.appShell.replace(OutGameRoute.SKIRMISH_LOBBY)
            assertEquals(0, boot.uiAudio.totalPlayedCountForTest, "Programmatic state/route sync must emit 0 UI sounds")
        } finally {
            boot.dispose()
        }
    }
}
