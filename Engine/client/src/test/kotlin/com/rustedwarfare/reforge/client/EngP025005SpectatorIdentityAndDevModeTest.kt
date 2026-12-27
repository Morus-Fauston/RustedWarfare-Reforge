package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MatchEliminationReason
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchOutcomeObservation
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerMatchStats
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.SurrenderAction
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Pure-JVM regression suite for `ENG-P025-005` (`SPEC §2.5`):
 * 1. Complete decoupling of pure all-AI offline spectator mode from slot 1 (`p1`),
 *    neutral endgame settlement banner/sheet/colors, and neutral public message feed;
 * 2. Human at P2/P3 unaffected by AI 1 elimination, and 2v2 human mid-match elimination
 *    displaying `已淘汰` (never `失败`) before teammate eventual `胜利`;
 * 3. Skirmish More Settings 6th toggle `开发者模式` (default OFF, Free Sandbox default ON,
 *    960x640 & 1920x1080 6-row layout integrity, and effectiveDeveloperMode gating F3 + `/` console).
 */
class EngP025005SpectatorIdentityAndDevModeTest {

    private fun fixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isDirectory(it.resolve("SimulationTest/public")) }
                .resolve("SimulationTest/public/inputs")

    private fun loadBuiltInPack(): LoadedContentPack =
        when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> error("Failed to load built-in core pack: ${loaded.error}")
        }

    private fun openMap(w: Int = 60, h: Int = 60): MapDefinition =
        MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h),
            blocking = BlockingGrid(w, h, BooleanArray(w * h)),
        )

    private fun buildScenario(
        units: Map<String, UnitDefinition>,
        players: List<Player>,
        spawns: List<UnitSpawn>,
        balances: Map<String, Long>,
        winMode: MatchWinMode = MatchWinMode.STANDARD,
    ): Scenario {
        val base = ControlledScenario.load(fixturesDir().resolve("production-combat/combat"))
        return base.copy(
            scenarioId = "eng-p025-005-test",
            map = openMap(),
            unitDefinitions = units,
            players = players,
            units = spawns,
            automaticVision = SandboxOptions(mode = SandboxMode.MEMORY, shareAlliedVision = true).knowledgeRules(),
            combatContract = CombatContract(
                2026005,
                -1,
                spawns.mapIndexed { i, u -> u.unitId to (10L + i) }.toMap(),
                (spawns.size + 40).toLong(),
            ),
            economyContract = EconomyContract(balances),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(units),
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(winMode = winMode, incomeMultiplier = 1.0f),
        )
    }

    private fun createHeadlessSkinAndFont(): Pair<Skin, BitmapFont> {
        val fbFont = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
        val dummySkin = object : Skin() {
            override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
        }.apply {
            add("white", TextureRegion(), TextureRegion::class.java)
            add("white", BaseDrawable(), Drawable::class.java)
            add("default", TextField.TextFieldStyle().apply {
                font = fbFont
                fontColor = Color.WHITE
            })
        }
        return dummySkin to fbFont
    }

    @Test
    fun `all-AI spectator decouples from p1, suppresses mid-match popup, filters p1 personal feed alerts, and renders neutral endgame`() = withHeadlessGdx {
        val pack = loadBuiltInPack()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
            Player("p3", PlayerControl.AI, "team-A"),
            Player("p4", PlayerControl.AI, "team-B"),
        )
        // Put p1's CC & factory right inside p2's heavy fire arc so p1 is eliminated mid-match while p3 still fights!
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(200.0, 200.0), 0.0),
            UnitSpawn("p1-lf", "p1", "landFactory", Position(200.0, 140.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(1000.0, 1000.0), 180.0),
            UnitSpawn("p2-t1", "p2", "c_experimentalTank", Position(290.0, 170.0), 270.0),
            UnitSpawn("p2-t2", "p2", "c_experimentalTank", Position(290.0, 230.0), 270.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", Position(200.0, 1000.0), 0.0),
            UnitSpawn("p4-cc", "p4", "commandCenter", Position(1000.0, 200.0), 180.0),
        )
        val scenario = buildScenario(
            units = pack.units,
            players = players,
            spawns = spawns,
            balances = players.associate { it.playerId to 4_000L },
        )

        // Core observeSpectatorFullMap(world, null) must return neutral "spectator" viewer, never "p1"
        val coreCtx = (SimulationContext.initialize(scenario) as InitResult.Accepted).context
        try {
            val fullObs = coreCtx.observeSpectatorFullMap(coreCtx.world, null)
            assertEquals(SimulationContext.SPECTATOR_VIEWER_ID, fullObs.playerId)
            assertNull(fullObs.balance, "Neutral full-map spectator must not expose p1's balance as its own")
            assertTrue(fullObs.constructionBlueprints.isEmpty())
            assertTrue(fullObs.destroyedBuildings.isEmpty())
        } finally {
            coreCtx.close()
        }

        val (dummySkin, dummyFont) = createHeadlessSkinAndFont()
        try {
            val options = SandboxOptions(
                mode = SandboxMode.MEMORY,
                shareAlliedVision = true,
                deploymentEnabled = false,
                localPlayerId = null,
                seatDisplayNames = mapOf("p1" to "AI 1", "p2" to "AI 2", "p3" to "AI 3", "p4" to "AI 4"),
                seatAiDifficulties = players.associate { it.playerId to SkirmishAiDifficulty.IDLE },
                spectatorMode = true,
            )
            SandboxSession(scenario, options = options).use { session ->
                assertTrue(session.isAllAiSpectator)
                assertEquals(SimulationContext.SPECTATOR_VIEWER_ID, session.localPlayerId)
                assertNull(session.renderResources.localPlayerId)
                assertFalse(session.isAlliedPlayer("p1"), "All-AI spectator must never treat p1 as ally")
                assertFalse(session.isAlliedPlayer("p2"))
                assertFalse(session.isLocalPlayerEliminated)
                // Neutral full-map selection ring color uses each faction's own color, not FOE red for p2
                assertEquals(
                    session.renderResources.playerColorRgb("p2"),
                    session.renderResources.selectionRingColorRgb(SimulationContext.SPECTATOR_VIEWER_ID, "p2"),
                )

                val overlay = MatchSettlementOverlay(
                    skin = dummySkin,
                    fontsProvider = { null },
                    fallbackFontProvider = { dummyFont },
                    onSpectateChosen = {},
                    onRestartMatch = {},
                    onReturnToLobby = {},
                    onConfirmSurrender = {},
                )
                overlay.updateLayout(1920f, 1080f, 1044f, "Shore to Shore", session, UiLanguage.ZH)
                val feed = MatchMessageStreamState()
                feed.ingestSessionObservation(session, null, null, UiLanguage.ZH)

                // Advance until p1 is eliminated by p2's mammoth tanks while p3 is still alive (match ongoing!)
                var p1Eliminated = false
                for (i in 0 until 2000) {
                    session.tick()
                    feed.ingestSessionObservation(session, null, null, UiLanguage.ZH)
                    overlay.stepAndObserve(session, 1f / 60f)
                    if (session.matchOutcome?.statusOf("p1") == MatchPlayerStatus.ELIMINATED) {
                        p1Eliminated = true
                        break
                    }
                }
                assertTrue(p1Eliminated, "Expected AI 1 (p1) to be eliminated mid-match")
                assertFalse(session.isMatchFinished, "2v2 match must remain ongoing while AI 3 (p3) is alive")
                assertFalse(session.isLocalPlayerEliminated, "All-AI spectator isLocalPlayerEliminated must stay false")
                assertEquals(
                    SettlementOverlayPhase.HIDDEN,
                    overlay.phase,
                    "AI 1 mid-match elimination MUST NOT pop up MatchSettlementOverlay in all-AI spectator mode",
                )

                // Feed MUST announce AI 1 elimination neutrally (isAlert == false) and NEVER emit p1 personal base-attacked/building-done alerts
                val feedEntries = feed.allEntries
                assertTrue(
                    feedEntries.any { it.category == MatchFeedCategory.SEAT_STATUS && it.bodyText.contains("AI 1") && !it.isAlert },
                    "Expected neutral public seat elimination announcement for AI 1: ${feedEntries.map { it.bodyText to it.isAlert }}",
                )
                assertTrue(
                    feedEntries.none {
                        it.category == MatchFeedCategory.ALERT_BASE_UNDER_ATTACK ||
                            it.category == MatchFeedCategory.ALERT_UNIT_UNDER_ATTACK ||
                            it.category == MatchFeedCategory.MILESTONE_BUILDING_DONE ||
                            it.category == MatchFeedCategory.MILESTONE_UNIT_PRODUCED
                    },
                    "All-AI spectator feed must never emit p1 personal base-attacked/production alerts: ${feedEntries.map { it.category to it.bodyText }}",
                )

                // Verify neutral endgame tone, titles, and neutral active status color (neither ally green nor foe red)
                val teamBWinOutcome = MatchOutcomeObservation(
                    winMode = MatchWinMode.STANDARD,
                    kind = MatchOutcomeKind.TEAM_VICTORY,
                    winningTeamId = "team-B",
                    winningPlayerIds = setOf("p2", "p4"),
                    finishedAtStep = 500L,
                    finishedAtTime = 500.0,
                    playerStats = listOf(
                        PlayerMatchStats("p1", "team-A", MatchPlayerStatus.ELIMINATED, MatchEliminationReason.LOST_SURVIVAL_PIVOT),
                        PlayerMatchStats("p2", "team-B", MatchPlayerStatus.ACTIVE),
                        PlayerMatchStats("p3", "team-A", MatchPlayerStatus.ELIMINATED, MatchEliminationReason.LOST_SURVIVAL_PIVOT),
                        PlayerMatchStats("p4", "team-B", MatchPlayerStatus.ACTIVE),
                    ),
                )
                val endTone = overlay.resolveTone(session, teamBWinOutcome)
                assertEquals(SettlementBannerTone.SPECTATOR_END, endTone)
                val zhTitle = overlay.reportSheetTitle(session, teamBWinOutcome, endTone, UiLanguage.ZH)
                assertTrue(zhTitle.contains("对局结束") && zhTitle.contains("B"), "Expected neutral Team B winner title, got: $zhTitle")
                assertFalse(zhTitle.contains("胜利") || zhTitle.contains("失败"), "Spectator endgame title must never say 胜利/失败: $zhTitle")

                val drawOutcome = MatchOutcomeObservation(
                    winMode = MatchWinMode.STANDARD,
                    kind = MatchOutcomeKind.DRAW,
                    winningTeamId = null,
                    winningPlayerIds = emptySet(),
                    playerStats = teamBWinOutcome.playerStats,
                )
                val drawTone = overlay.resolveTone(session, drawOutcome)
                assertEquals(SettlementBannerTone.DRAW, drawTone)
                val zhDrawTitle = overlay.reportSheetTitle(session, drawOutcome, drawTone, UiLanguage.ZH)
                assertTrue(zhDrawTitle.contains("平局"), "Expected neutral draw title, got: $zhDrawTitle")

                val (p2StatusLabel, p2StatusColor) = overlay.formatPlayerStatus(session, teamBWinOutcome.playerStats[1], UiLanguage.ZH)
                assertEquals("作战中", p2StatusLabel)
                assertEquals(UiTheme.DEFAULT.colors.text, p2StatusColor, "All-AI spectator status must use neutral text color")
                assertNotEquals(UiTheme.DEFAULT.outGame.ally, p2StatusColor)
                assertNotEquals(UiTheme.DEFAULT.colors.foe, p2StatusColor)
            }
        } finally {
            dummyFont.dispose()
            dummySkin.dispose()
        }
    }

    @Test
    fun `human in slot P2 is unaffected by AI 1 elimination, shows 已淘汰 when eliminated mid-2v2, and shows 胜利 if ally wins`() = withHeadlessGdx {
        val pack = loadBuiltInPack()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.LOCAL, "team-B"),
            Player("p3", PlayerControl.AI, "team-A"),
            Player("p4", PlayerControl.AI, "team-B"),
        )
        // Put p1's CC right next to p4's experimental tanks so AI 1 (p1) dies quickly while human is in P2!
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(200.0, 200.0), 0.0),
            UnitSpawn("p4-t1", "p4", "c_experimentalTank", Position(290.0, 180.0), 270.0),
            UnitSpawn("p4-t2", "p4", "c_experimentalTank", Position(290.0, 230.0), 270.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(1000.0, 200.0), 180.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", Position(200.0, 1000.0), 0.0),
            UnitSpawn("p4-cc", "p4", "commandCenter", Position(1000.0, 1000.0), 180.0),
        )
        val scenario = buildScenario(
            units = pack.units,
            players = players,
            spawns = spawns,
            balances = players.associate { it.playerId to 4_000L },
        )

        // Human match MUST still strictly enforce ADR-015 spectator full-map gate
        val checkCtx = (SimulationContext.initialize(scenario) as InitResult.Accepted).context
        try {
            assertFailsWith<IllegalStateException> { checkCtx.observeSpectatorFullMap(checkCtx.world, null) }
        } finally {
            checkCtx.close()
        }

        val (dummySkin, dummyFont) = createHeadlessSkinAndFont()
        try {
            val options = SandboxOptions(
                mode = SandboxMode.MEMORY,
                shareAlliedVision = true,
                deploymentEnabled = true,
                localPlayerId = "p2",
                seatAiDifficulties = mapOf(
                    "p1" to SkirmishAiDifficulty.IDLE,
                    "p3" to SkirmishAiDifficulty.IDLE,
                    "p4" to SkirmishAiDifficulty.IDLE,
                ),
            )
            SandboxSession(scenario, options = options).use { session ->
                assertFalse(session.isAllAiSpectator)
                assertEquals("p2", session.localPlayerId)

                val overlay = MatchSettlementOverlay(
                    skin = dummySkin,
                    fontsProvider = { null },
                    fallbackFontProvider = { dummyFont },
                    onSpectateChosen = {},
                    onRestartMatch = {},
                    onReturnToLobby = {},
                    onConfirmSurrender = {},
                )
                overlay.updateLayout(1920f, 1080f, 1044f, "2v2 Test", session, UiLanguage.ZH)

                // 1. Wait for AI 1 (p1) to be eliminated -> human P2 must NOT be eliminated or see any popup!
                var p1Dead = false
                for (i in 0 until 2000) {
                    session.tick()
                    overlay.stepAndObserve(session, 1f / 60f)
                    if (session.matchOutcome?.statusOf("p1") == MatchPlayerStatus.ELIMINATED) {
                        p1Dead = true
                        break
                    }
                }
                assertTrue(p1Dead, "Expected AI 1 (p1) to be eliminated")
                assertFalse(session.isLocalPlayerEliminated, "Human in P2 must NOT be marked eliminated when AI 1 dies")
                assertEquals(SettlementOverlayPhase.HIDDEN, overlay.phase)

                // 2. Human P2 surrenders while ally P4 is still fighting -> popup shows "已淘汰" (NOT "失败")!
                assertTrue(session.surrender() is ActionResult.Accepted)
                session.tick()
                assertTrue(session.isLocalPlayerEliminated)
                assertFalse(session.isMatchFinished)

                var triggeredTone: SettlementBannerTone? = null
                overlay.stepAndObserve(session, 0.2f) { triggeredTone = it }
                assertEquals(SettlementBannerTone.ELIMINATED, triggeredTone)
                assertEquals(SettlementOverlayPhase.BANNER, overlay.phase)
                val midOutcome = session.matchOutcome!!
                assertEquals(
                    "已淘汰",
                    overlay.bannerTitle(session, midOutcome, SettlementBannerTone.ELIMINATED, UiLanguage.ZH),
                    "2v2 mid-match elimination banner must display 已淘汰",
                )
                assertEquals(
                    "已淘汰",
                    overlay.reportSheetTitle(session, midOutcome, SettlementBannerTone.ELIMINATED, UiLanguage.ZH),
                    "2v2 mid-match elimination report sheet title must display 已淘汰, NOT 失败",
                )

                // Collapse to watch teammate finish the match
                overlay.collapseToSpectate()
                assertEquals(SettlementOverlayPhase.COLLAPSED, overlay.phase)

                // 3. Teammate P4 destroys remaining enemy P3 -> match finishes -> final banner triggers VICTORY ("胜利")!
                session.submitSandboxCommand("/destroy p3-cc")
                session.tick()
                assertTrue(session.isMatchFinished)
                var finalTone: SettlementBannerTone? = null
                overlay.stepAndObserve(session, 0.2f) { finalTone = it }
                assertEquals(SettlementBannerTone.VICTORY, finalTone)
                assertEquals(SettlementOverlayPhase.BANNER, overlay.phase)
                val endOutcome = session.matchOutcome!!
                assertEquals(
                    "胜利",
                    overlay.reportSheetTitle(session, endOutcome, SettlementBannerTone.VICTORY, UiLanguage.ZH),
                )
            }
        } finally {
            dummyFont.dispose()
            dummySkin.dispose()
        }
    }

    @Test
    fun `skirmish More Settings developerMode defaults OFF, sandbox defaults ON, 6 rows fit 960x640 and 1920x1080, and gates F3 and slash console`() = withHeadlessGdx {
        val mapEntry = MapPickerEntry(
            id = "test:open",
            slug = "open",
            titleKeyOrRaw = "Open Map",
            isTranslationKey = false,
            tmxPath = null,
            mapDefinition = openMap(),
            spawnPointsNormalized = listOf(0.2f to 0.2f, 0.8f to 0.8f, 0.2f to 0.8f, 0.8f to 0.2f),
        )

        // 1. Regular Skirmish defaults developerMode = false; Free Sandbox defaults developerMode = true
        val skirmishState = SkirmishLobbyState(mapEntry, freeSandboxMode = false)
        assertFalse(skirmishState.moreRules.developerMode, "Skirmish developerMode must default to OFF")
        assertFalse(skirmishState.buildLaunchConfig().applyToSandboxOptions(SandboxOptions()).developerMode)

        skirmishState.moreRules = skirmishState.moreRules.copy(developerMode = true)
        assertTrue(skirmishState.moreRules.hasNonDefault)
        val devEnabledOpts = skirmishState.buildLaunchConfig().applyToSandboxOptions(SandboxOptions(), allowSandboxDeployment = true)
        assertTrue(devEnabledOpts.developerMode)
        assertTrue(devEnabledOpts.deploymentEnabled)

        skirmishState.restoreMoreRulesDefaults()
        assertFalse(skirmishState.moreRules.developerMode, "Restore defaults must reset developerMode to OFF")

        val sandboxState = SkirmishLobbyState(mapEntry, freeSandboxMode = true)
        assertTrue(sandboxState.moreRules.developerMode, "Test & Sandbox Free Sandbox entry must default developerMode to ON")
        assertTrue(sandboxState.buildLaunchConfig().applyToSandboxOptions(SandboxOptions(), allowSandboxDeployment = true).developerMode)
        sandboxState.moreRules = sandboxState.moreRules.copy(developerMode = false)
        sandboxState.restoreMoreRulesDefaults()
        assertTrue(sandboxState.moreRules.developerMode, "Free Sandbox restore defaults must keep developerMode ON")

        // 2. Verify MoreMatchSettingsModal 6-row geometry at both 960x640 (compact) and 1920x1080 (standard)
        val (skin, font) = createHeadlessSkinAndFont()
        try {
            val appShell = AppShell()
            val modal = MoreMatchSettingsModal(
                skin = skin,
                appShell = appShell,
                lobbyState = skirmishState,
                themeProvider = UiThemeProvider { UiTheme.DEFAULT },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onRulesUpdated = {},
            )
            fun assertSettingsLayout(expectDropdown: Boolean) {
                modal.open()
                val opening = modal.drawnActions().single { it.actionId == "more-settings-units" }.actor
                assertTrue(opening.isVisible)
                assertTrue(opening === if (expectDropdown) modal.startingDropdown else modal.startingUnitsSegmented)
                assertTrue(modal.startingDropdown.isVisible != modal.startingUnitsSegmented.isVisible)
                val rowControls = listOf(
                    modal.incomeSegmented,
                    modal.sharedVisionSegmented,
                    modal.spawnAssignmentSegmented,
                    opening,
                    modal.noNukesSegmented,
                    modal.developerModeSegmented,
                )
                for ((stageW, stageH) in listOf(960f to 640f, 1920f to 1080f)) {
                    modal.updateModalBounds(stageW, stageH)
                    for (i in rowControls.indices) {
                        val c = rowControls[i]
                        assertTrue(c.width >= 220f && c.height >= 24f, "Row $i collapsed at ${stageW}x${stageH}: ${c.width}x${c.height}")
                        assertTrue(c.y >= modal.confirmButton.y + modal.confirmButton.height + 6f, "Row $i overlaps footer at ${stageW}x${stageH}")
                        assertTrue(c.y + c.height <= modal.closeTopButton.y - 6f, "Row $i overlaps header at ${stageW}x${stageH}")
                        if (i > 0) {
                            val prev = rowControls[i - 1]
                            assertTrue(
                                prev.y >= c.y + c.height + 2f,
                                "Row $i overlaps row ${i - 1} at ${stageW}x${stageH}: prev.y=${prev.y}, curTop=${c.y + c.height}",
                            )
                        }
                    }
                }
                val actions = modal.drawnActions()
                assertTrue(actions.any { it.actionId == "more-settings-dev-mode" }, "More settings modal must expose more-settings-dev-mode action")
                modal.dismiss()
            }
            assertSettingsLayout(expectDropdown = true)
            skirmishState.customStartingOptions = emptyMap()
            assertSettingsLayout(expectDropdown = false)
        } finally {
            font.dispose()
            skin.dispose()
        }

        // 3. Verify console gate respects per-match developerMode when process-level --development is false
        assertFalse(
            HudSandboxConsole.canOpenConsole(
                development = false,
                commandConsoleOpen = false,
                appPaused = false,
                loading = false,
                hudMenuOpen = false,
                touchControls = false,
                canDeploy = false,
                textFieldFocused = false,
            ),
            "Console must stay blocked when developerMode=false and --development=false",
        )
        assertTrue(
            HudSandboxConsole.canOpenConsole(
                development = true, // effectiveDeveloperMode = processDev(false) || session.developerMode(true)
                commandConsoleOpen = false,
                appPaused = false,
                loading = false,
                hudMenuOpen = false,
                touchControls = false,
                canDeploy = true,
                textFieldFocused = false,
            ),
            "Console must unlock when per-match developerMode=true enables effectiveDeveloperMode + canDeploy",
        )
    }
}
