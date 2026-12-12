package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapStartingUnit
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AuthorizedSoundBatch
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SoundListener
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

class EngP023004HudDirtyGateAndDiagnosticsTest {
    private val savedLang = UiStrings.currentLanguage

    @AfterTest
    fun restoreLang() {
        UiStrings.currentLanguage = savedLang
    }

    private fun findRepoRoot(): Path {
        var cur: Path? = Path.of("").toAbsolutePath().normalize()
        while (cur != null) {
            if (Files.isDirectory(cur.resolve("Engine")) && Files.isDirectory(cur.resolve("SimulationTest"))) return cur
            cur = cur.parent
        }
        error("Repository root not found")
    }

    private fun loadDefaultBaseDefinitions(): Map<String, UnitDefinition> {
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        return loaded.units
    }

    private fun loadDemoBaseMap(): MapDefinition {
        val demo = TilesetAtlasResolver.builtInSkirmishMaps().first()
        val loaded = ContentLoader.loadMap(demo.path, listOf(TilesetAtlasResolver.placeholderTilesetDir()))
        return assertIs<ContentResult.Success<MapDefinition>>(loaded, loaded.toString()).value
    }

    private fun createDummySkin(fallbackFont: BitmapFont): Skin = object : Skin() {
        override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
    }.apply {
        val dummyRegion = TextureRegion()
        add("white", dummyRegion, TextureRegion::class.java)
        add("white", BaseDrawable(), Drawable::class.java)
        add("default", Label.LabelStyle(fallbackFont, Color.WHITE))
        add("default", TextField.TextFieldStyle().apply {
            font = fallbackFont
            fontColor = Color.WHITE
        })
    }

    @Test
    fun `steady state 60 frames recomputes HUD layout at most once builds zero tooltips and calls toFront at most once`() {
        val definitions = loadDefaultBaseDefinitions()
        val baseMap = loadDemoBaseMap()
        val map = MapDefinition(
            widthTiles = 30,
            heightTiles = 20,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = baseMap.tileSets,
            groundGids = IntArray(600) { 1 },
            blocking = BlockingGrid(30, 20, BooleanArray(600)),
            startingUnits = listOf(
                MapStartingUnit("commandCenter", "0", 6, 6, 120.0, 120.0),
                MapStartingUnit("builder", "0", 10, 6, 200.0, 120.0),
                MapStartingUnit("landFactory", "0", 14, 6, 280.0, 120.0),
                MapStartingUnit("commandCenter", "1", 25, 15, 500.0, 300.0),
            ),
        )
        val built = TmxSkirmishScenarioBuilder.buildFromMap(Path.of("p023_004_steady.tmx"), map, definitions)
        SandboxSession(built.scenario).use { session ->
            withHeadlessGdx {
                val harness = HeadlessHudActionHarness({ session })
                val fallbackFont = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
                val dummySkin = createDummySkin(fallbackFont)
                val profiler = LiveHotspotProfiler()
                val hostPort = object : ClientHostPort {
                    override val touchControls: Boolean = false
                    override val development: Boolean = false
                    override val evidence: ClientEvidence = ClientEvidence.NONE
                    override val soundFactory: PlaybackSoundFactory = PlaybackSoundFactory {
                        object : PlaybackSound {
                            override fun play(volume: Float, pitch: Float): Long = 1L
                            override fun stop() = Unit
                            override fun close() = Unit
                        }
                    }
                    override val hotspotProfiler: LiveHotspotProfiler = profiler
                    override val hotspotSummaryPath: Path? = null
                    override val activeGeneration: Long = 1L
                    override fun currentUiTheme(): UiTheme = UiTheme.DEFAULT
                    override fun currentFonts(): UiFontSet? = null
                    override fun fallbackFont(): BitmapFont = fallbackFont
                    override fun commandIcon(name: String): TextureRegion? = null
                    override fun effectiveAudioVolume(): Float = 1f
                    override fun isTouchCameraJoystickEnabled(activeSession: SandboxSession?): Boolean = false
                    override fun requestRestartMatch() = Unit
                    override fun requestLeaveMatch() = Unit
                    override fun openInMatchSettings() = Unit
                    override fun closeInMatchSettings() = Unit
                }
                val matchScreen = InGameMatchScreen(hostPort)
                val vp = ScreenViewport(
                    object : OrthographicCamera() {
                        override fun update() = Unit
                        override fun update(updateFrustum: Boolean) = Unit
                    },
                )
                matchScreen.createActors(
                    skin = dummySkin,
                    stage = harness.stage,
                    viewport = vp,
                    battlefieldWidthProvider = { 1280f },
                    battlefieldHeightProvider = { 720f },
                    isHostPaused = { false },
                    isHostLoading = { false },
                    activeGenerationProvider = { 1L },
                )
                val sessionField = InGameMatchScreen::class.java.getDeclaredField("session").apply { isAccessible = true }
                sessionField.set(matchScreen, session)

                // Select active factory with queued production so credits & queue progress advance every step
                val factoryPos = session.observation.units.first { it.ownerPlayerId == "p1" && it.typeId == "landFactory" }.position
                session.select(factoryPos)
                assertIs<ActionResult.Accepted>(session.produce("c_tank"))
                session.tick()

                // Measure 60 steady-state frames from cold layout state (including frame 0!)
                matchScreen.resetHudPerfCountersForTest()
                val sliceBefore = matchScreen.buildHudSyncSlice()
                repeat(60) {
                    session.tick()
                    matchScreen.syncHud(1280f, 720f)
                }
                val sliceAfter = matchScreen.buildHudSyncSlice()
                assertEquals(sliceBefore, sliceAfter, "HudSyncSlice must remain invariant across steady-state simulation steps")
                assertTrue(
                    matchScreen.hudOverlay.layoutRecomputeCountForTest <= 1L,
                    "Expected <= 1 hudOverlay.update() layout pass across 60 steady-state frames, got ${matchScreen.hudOverlay.layoutRecomputeCountForTest}",
                )
                assertTrue(
                    matchScreen.hudActionPanel.layoutRecomputeCountForTest <= 1L,
                    "Expected <= 1 hudActionPanel.update() layout pass across 60 steady-state frames, got ${matchScreen.hudActionPanel.layoutRecomputeCountForTest}",
                )
                assertEquals(
                    0L,
                    HudActionTooltipModel.constructedCountForTest,
                    "Zero hover must construct 0 HudActionTooltipModel instances across 60 frames",
                )
                assertTrue(
                    matchScreen.toFrontCallCountForTest <= 1L,
                    "Expected <= 1 toFront() call across 60 steady-state frames, got ${matchScreen.toFrontCallCountForTest}",
                )

                // Verify unselected 60 steady-state frames as well (select empty ground to clear selection)
                session.select(Position(20.0, 380.0))
                assertTrue(session.selectedIds.isEmpty(), "Expected empty selection on empty ground")
                matchScreen.syncHud(1280f, 720f)
                matchScreen.resetHudPerfCountersForTest()
                repeat(60) {
                    session.tick()
                    matchScreen.syncHud(1280f, 720f)
                }
                assertEquals(0L, matchScreen.hudOverlay.layoutRecomputeCountForTest)
                assertEquals(0L, HudActionTooltipModel.constructedCountForTest)
                assertEquals(0L, matchScreen.toFrontCallCountForTest)
            }
        }
    }

    @Test
    fun `hovering action button lazily constructs bilingual structured tooltip and MatchViewSnapshot supports hostless projection`() {
        val definitions = loadDefaultBaseDefinitions()
        val baseMap = loadDemoBaseMap()
        val map = MapDefinition(
            widthTiles = 30,
            heightTiles = 20,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = baseMap.tileSets,
            groundGids = IntArray(600) { 1 },
            blocking = BlockingGrid(30, 20, BooleanArray(600)),
            startingUnits = listOf(
                MapStartingUnit("commandCenter", "0", 6, 6, 120.0, 120.0),
                MapStartingUnit("builder", "0", 10, 6, 200.0, 120.0),
                MapStartingUnit("landFactory", "0", 14, 6, 280.0, 120.0),
                MapStartingUnit("experimentalLandFactory", "0", 18, 12, 360.0, 240.0),
                MapStartingUnit("modularSpider", "0", 12, 12, 240.0, 240.0),
                MapStartingUnit("commandCenter", "1", 25, 15, 500.0, 300.0),
            ),
        )
        val built = TmxSkirmishScenarioBuilder.buildFromMap(Path.of("p023_004_tooltip.tmx"), map, definitions)
        SandboxSession(built.scenario).use { session ->
            session.tick()
            val builderPos = session.observation.units.first { it.ownerPlayerId == "p1" && it.typeId == "builder" }.position
            session.select(builderPos)

            // Wrap via pure read-only MatchViewSnapshot double to prove hostless decoupling
            val hostlessView: MatchViewSnapshot = object : MatchViewSnapshot by session {}

            for (lang in listOf(UiLanguage.ZH, UiLanguage.EN)) {
                UiStrings.currentLanguage = lang
                HudActionTooltipModel.resetConstructedCountForTest()
                val actionSnap = HudActionProjection.projectActionList(session = hostlessView, language = lang)
                assertTrue(actionSnap.exclusiveKeys.isNotEmpty())
                assertEquals(
                    0L,
                    HudActionTooltipModel.constructedCountForTest,
                    "Projecting action list in $lang without hovering must construct 0 tooltips",
                )

                // 1. Hover c_turret_t1 construction -> HP + DPS + Range + Cost + Time
                val turretKey = actionSnap.exclusiveKeys.first { it.id == "choose-construction:c_turret_t1" }
                val turretTip = assertNotNull(actionSnap.resolveTooltip(turretKey.id))
                assertEquals(
                    1L,
                    HudActionTooltipModel.constructedCountForTest,
                    "Hovering 1 key in $lang must construct exactly 1 HudActionTooltipModel",
                )
                // Repeat hover resolve must reuse memoized tooltip (still 1)
                assertEquals(turretTip, actionSnap.resolveTooltip(turretKey.id))
                assertEquals(1L, HudActionTooltipModel.constructedCountForTest)

                val turretBuildPrice = session.actionMenu.construction.first { it.typeId == "c_turret_t1" }.price
                assertEquals(HudFormatters.formatPrice(turretBuildPrice), turretTip.priceText)
                val turretLabels = turretTip.rows.map { it.label }.toSet()
                assertTrue(UiStrings.get("cost", lang) in turretLabels, "Missing cost row in $lang: $turretLabels")
                assertTrue(UiStrings.get("hp", lang) in turretLabels, "Missing HP row in $lang: $turretLabels")
                assertTrue(UiStrings.get("dps", lang) in turretLabels, "Missing DPS row in $lang: $turretLabels")
                assertTrue(UiStrings.get("range", lang) in turretLabels, "Missing range row in $lang: $turretLabels")

                // 2. Hover laserDefence construction -> Shield or Energy rows
                val laserKey = actionSnap.exclusiveKeys.firstOrNull { it.id == "choose-construction:laserDefence" }
                if (laserKey != null) {
                    val laserTip = assertNotNull(actionSnap.resolveTooltip(laserKey.id))
                    val laserLabels = laserTip.rows.map { it.label }.toSet()
                    assertTrue(
                        UiStrings.get("energy", lang) in laserLabels || UiStrings.get("shield", lang) in laserLabels,
                        "Expected energy/shield row on laserDefence in $lang: $laserLabels",
                    )
                }
            }

            // 3. Select modularSpider slot 1 (or experimentalHoverTank / shield unit) to verify shield & directionalShield rows
            val expFactoryPos = session.observation.units.first { it.ownerPlayerId == "p1" && it.typeId == "experimentalLandFactory" }.position
            session.select(expFactoryPos)
            for (lang in listOf(UiLanguage.ZH, UiLanguage.EN)) {
                UiStrings.currentLanguage = lang
                HudActionTooltipModel.resetConstructedCountForTest()
                val expSnap = HudActionProjection.projectActionList(session = hostlessView, language = lang)
                assertEquals(0L, HudActionTooltipModel.constructedCountForTest)
                val shieldedProd = expSnap.exclusiveKeys.firstOrNull { key ->
                    val prodId = key.id.removePrefix("produce:")
                    session.actionMenu.production.any { it.typeId == prodId && it.shieldMax != null }
                }
                if (shieldedProd != null) {
                    val tip = assertNotNull(expSnap.resolveTooltip(shieldedProd.id))
                    val labels = tip.rows.map { it.label }.toSet()
                    assertTrue(
                        UiStrings.get("shield", lang) in labels || UiStrings.get("directionalShield", lang) in labels,
                        "Expected shield/directionalShield row in $lang: $labels",
                    )
                }
            }
        }
    }

    @Test
    fun `ClientEvidence NONE plays 1000 sounds with zero diagnostic map evaluations and JsonlDiagnosticSink encodes canonically`() {
        var diagnosticClosuresEvaluated = 0
        repeat(1000) { idx ->
            ClientEvidence.NONE.record("sound-play-requested") {
                diagnosticClosuresEvaluated++
                mapOf("index" to idx)
            }
        }
        assertEquals(0, diagnosticClosuresEvaluated, "ClientEvidence.NONE must never evaluate diagnostic payload closures")

        // Drive real SoundPlayback across >= 1,000 played sounds with ClientEvidence.NONE
        val root = Path.of(checkNotNull(System.getProperty("public.fixtures.dir"))).resolve("production-combat/combat")
        val combatScene = ControlledScenario.load(root).let { source ->
            source.copy(
                units = source.units.map {
                    if (it.unitId == "b") it.copy(position = Position(220.0, 210.0)) else it
                },
            )
        }
        val tankType = combatScene.units.first { it.ownerPlayerId == "p1" }.typeId
        val eventId = ResourceId.parse("reforge:events/tank-fire")
        val tmpDir = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()
        val soundEntries = (1..16).associate { idx ->
            ResourceId.parse("owned:sounds/fire$idx") to PreparedResourceSound(
                tmpDir.resolve("p023-004-sound-$idx.wav"),
                1,
                22050,
                10,
                64,
                idx.toString().padStart(2, '0').repeat(32),
            )
        }
        val soundResources = ResolvedResourceSounds(
            listOf("owned:test"),
            LinkedHashMap(soundEntries),
            mapOf(eventId to ResourceSoundEvent(soundEntries.keys.map { ResourceSoundCandidate(it, 1) })),
            emptyMap(),
            emptyMap(),
        )
        val listener = SoundListener(Position(180.0, 210.0), 300f)
        var playedCount = 0
        SandboxSession(combatScene, options = SandboxOptions(deploymentEnabled = true)).use { session ->
            SoundPlayback(
                initial = session.consumeSounds(listener),
                resources = soundResources,
                factory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long {
                            playedCount++
                            return playedCount.toLong()
                        }
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                },
                evidence = ClientEvidence.NONE,
            ).use { player ->
                // Disable volley throttling here so this test specifically exercises 1,000+ raw plays under ClientEvidence.NONE
                player.minReplayCooldownFrames = 0L
                player.maxConcurrentPerEvent = 0
                var wave = 0
                fun spawnWave() {
                    wave++
                    val deployments = ArrayList<com.rustedwarfare.reforge.core.sim.SandboxCommand.Deployment>(24)
                    for (stagger in 1..12) {
                        val y = 90.0 + stagger * 16.0
                        deployments += com.rustedwarfare.reforge.core.sim.SandboxCommand.Deployment(
                            "p1-w$wave-$stagger",
                            com.rustedwarfare.reforge.core.sim.SandboxCommand.Spawn(tankType, Position(145.0, y), "p1", 0.0),
                        )
                        deployments += com.rustedwarfare.reforge.core.sim.SandboxCommand.Deployment(
                            "p2-w$wave-$stagger",
                            com.rustedwarfare.reforge.core.sim.SandboxCommand.Spawn(tankType, Position(215.0, y), "p2", 180.0),
                        )
                    }
                    session.submitSandboxBatch(com.rustedwarfare.reforge.core.sim.SandboxCommand.SpawnBatch(deployments))
                }
                spawnWave()
                var safetyTicks = 0
                while (playedCount < 1050 && safetyTicks < 10_000) {
                    safetyTicks++
                    if (safetyTicks % 120 == 0 && wave < 24) {
                        spawnWave()
                    }
                    player.beginFrame()
                    session.tick()
                    val batch = session.consumeSounds(listener)
                    if (batch.sounds.isNotEmpty()) {
                        player.consume(batch)
                    }
                }
            }
        }
        assertTrue(playedCount >= 1000, "Expected >= 1,000 sounds played under ClientEvidence.NONE, got $playedCount")

        // Verify shared JsonlDiagnosticSink canonical encoding & file output
        val tempDir = Files.createTempDirectory("p023-004-jsonl-")
        try {
            val outPath = tempDir.resolve("diag.jsonl")
            val buffered = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8)
            val lineOut = JsonlDiagnosticSink.lineOutput(buffered) { seq, rec ->
                linkedMapOf<String, Any?>("sequence" to seq, "kind" to rec.kind) + rec.values
            }
            JsonlDiagnosticSink(
                writer = SynchronousDiagnosticWriter(lineOut),
                defaultCaptureFlush = { kind, _ -> kind == "pause" },
            ).use { sink ->
                sink.record("values") {
                    linkedMapOf(
                        "text" to "中文\n\"\\",
                        "nested" to listOf(null, true, 42, 1.5, Double.NaN, Float.POSITIVE_INFINITY),
                        "mode" to SandboxMode.MEMORY,
                    )
                }
                sink.record("pause") { emptyMap() }
            }
            val lines = Files.readAllLines(outPath, StandardCharsets.UTF_8)
            assertEquals(2, lines.size)
            assertEquals(
                """{"sequence":0,"kind":"values","text":"中文\n\"\\","nested":[null,true,42,1.5,null,null],"mode":"MEMORY"}""",
                lines[0],
            )
            assertEquals("""{"sequence":1,"kind":"pause"}""", lines[1])
        } finally {
            Files.walk(tempDir).use { s -> s.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun `HudDrawPrimitives ellipsize and wrapText handle UTF-16 surrogate pairs across maxWidth boundaries without splitting or looping`() {
        fun assertNoUnpairedSurrogate(s: String, context: String) {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (Character.isHighSurrogate(c)) {
                    assertTrue(
                        i + 1 < s.length && Character.isLowSurrogate(s[i + 1]),
                        "Unpaired high surrogate at index $i in '$s' ($context)",
                    )
                    i += 2
                } else {
                    assertTrue(!Character.isLowSurrogate(c), "Unpaired low surrogate at index $i in '$s' ($context)")
                    i += 1
                }
            }
        }

        withHeadlessGdx {
            val data = BitmapFont.BitmapFontData()
            val font = BitmapFont(data, TextureRegion(), true)
            val defaultGlyph = BitmapFont.Glyph().apply {
                id = '?'.code
                width = 10
                height = 12
                xadvance = 10
            }
            data.missingGlyph = defaultGlyph
            for (ch in 32..126) {
                data.setGlyph(
                    ch,
                    BitmapFont.Glyph().apply {
                        id = ch
                        width = 10
                        height = 12
                        xadvance = 10
                    },
                )
            }
            data.setGlyph(
                '…'.code,
                BitmapFont.Glyph().apply {
                    id = '…'.code
                    width = 10
                    height = 12
                    xadvance = 10
                },
            )
            val primitives = HudDrawPrimitives()

            val samples = listOf(
                "A\uD83D\uDE80B",
                "\uD83D\uDE80BC",
                "甲\uD840\uDC00乙丙\uD83D\uDE80丁",
                "\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80",
                "\uD83D\uDE80",
            )
            for (sample in samples) {
                var w = -4f
                while (w <= 90f) {
                    val ellipsized = primitives.ellipsize(font, sample, w)
                    assertNoUnpairedSurrogate(ellipsized, "ellipsize('$sample', w=$w)")
                    val wrapped = primitives.wrapText(font, sample, w, maxLines = 3)
                    assertTrue(wrapped.isNotEmpty(), "wrapText must return non-empty lines for '$sample' at w=$w")
                    for ((lineIdx, line) in wrapped.withIndex()) {
                        assertNoUnpairedSurrogate(line, "wrapText('$sample', w=$w)[$lineIdx]")
                    }
                    w += 2.5f
                }
            }
            // Specifically verify leading surrogate pair under maxWidth <= 0f keeps complete code point
            assertEquals("\uD83D\uDE80…", primitives.ellipsize(font, "\uD83D\uDE80BC", 0f))
            // Single surrogate-pair code point is never truncated to ellipsis
            assertEquals("\uD83D\uDE80", primitives.ellipsize(font, "\uD83D\uDE80", 0f))
        }
    }
}
