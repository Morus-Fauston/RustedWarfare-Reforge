package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.assets.UiThemeProvider
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.hud.HudActionProjection
import com.rustedwarfare.reforge.client.hud.HudCommandDispatcher
import com.rustedwarfare.reforge.client.hud.HudSidebarProjection
import com.rustedwarfare.reforge.client.hud.TouchPlacementActionBar
import com.rustedwarfare.reforge.client.input.SandboxInput
import com.rustedwarfare.reforge.client.input.TouchPointerOwnership
import com.rustedwarfare.reforge.client.render.MapArea
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.session.OfflineRate
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.CohortMissionEventKind
import com.rustedwarfare.reforge.core.sim.FormationAssignmentStrategy
import com.rustedwarfare.reforge.core.sim.FormationShape
import com.rustedwarfare.reforge.core.sim.FormationSpacingTier
import com.rustedwarfare.reforge.core.sim.FormationSpec
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyReleaseReason
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP032008ClientHudAndTouchRemediationTest {

    private fun fixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: Path.of("..", "..", "SimulationTest", "public", "inputs").toAbsolutePath().normalize()

    private fun loadPack(): Map<String, UnitDefinition> {
        val packDir = fixturesDir().resolve("phase-five-sandbox/ini/package")
        return assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(packDir)).value.units
    }

    private fun headlessFont(): BitmapFont = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), false)

    private fun headlessSkin(): Skin = Skin().apply {
        add("white", TextureRegion())
        val font = headlessFont()
        add("default", Label.LabelStyle(font, Color.WHITE))
        add("default", TextField.TextFieldStyle().apply {
            this.font = font
            fontColor = Color.WHITE
        })
    }

    private fun buildInput(
        session: SandboxSession,
        worldW: Double,
        worldH: Double,
        touchControlsProvider: () -> Boolean,
        preset: TouchControlPreset = TouchControlPreset.MODERN,
        evidence: ClientEvidence = ClientEvidence.NONE,
        ownership: TouchPointerOwnership = TouchPointerOwnership(),
    ): SandboxInput {
        val projection = MapProjection(worldW, worldH, MapArea(0.0, 0.0, worldW, worldH))
        return SandboxInput(
            session = { session },
            projection = { projection },
            uiPoint = { sx, sy -> Position(sx.toDouble(), worldH - sy.toDouble()) },
            active = { true },
            editing = { false },
            pressed = { false },
            evidence = evidence,
            touchControlsProvider = touchControlsProvider,
            touchSettingsProvider = { UserSettings(touchControlPreset = preset) },
            touchOwnership = ownership,
        )
    }

    @Test
    fun pc_and_unarmed_mobile_cohorts_create_all_three_rally_tiers_and_switch_spacing_with_readable_hud_cards() {
        val defs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val map = ScenarioCatalog.buildCohortVanguardMap()
        val worldW = map.widthTiles.toDouble() * map.tileWidth
        val worldH = map.heightTiles.toDouble() * map.tileHeight
        val builderType = defs.entries.first { it.value.builder != null && it.value.building == null }.key
        val spawns = listOf(
            UnitSpawn("b1", "p1", builderType, Position(180.0, 220.0), 0.0),
            UnitSpawn("b2", "p1", builderType, Position(180.0, 280.0), 0.0),
        )
        val scene = ScenarioCatalog.baseScenario("cohort-unarmed-three-tiers", map, defs, spawns)
        val recordedActions = mutableListOf<Map<String, Any?>>()
        SandboxSession(scene, ClientEvidence { k, f -> if (k == "action") recordedActions += f }).use { session ->
            session.selectBox(Position(140.0, 180.0), Position(240.0, 320.0))
            assertEquals(setOf("b1", "b2"), session.selectedIds)
            assertTrue(session.canCohortCommand, "2 unarmed mobile builders must enable canCohortCommand")

            val desktopCmds = HudActionProjection.projectActionList(session, touchControls = false).commonCommands
            assertTrue(desktopCmds.any { it.id == "choose-formation-deploy" && it.hotkey == "F" })
            assertTrue(desktopCmds.any { it.id == "choose-rally-wait" && it.hotkey == "V" })
            assertTrue(desktopCmds.none { it.id == "choose-formation-move" })

            val input = buildInput(session, worldW, worldH, touchControlsProvider = { false })

            // Create all 3 rally tiers (60% / 85% / 100%) from PC V + 1/2/3/Tab keys.
            val expectedTiers = listOf(
                Triple(Input.Keys.NUM_1, RallyThresholdTier.FAST_60, "60%"),
                Triple(Input.Keys.NUM_2, RallyThresholdTier.STANDARD_85, "85%"),
                Triple(Input.Keys.NUM_3, RallyThresholdTier.FULL_100, "100%"),
            )
            for ((idx, triple) in expectedTiers.withIndex()) {
                val (key, tier, pctText) = triple
                assertTrue(input.keyDown(Input.Keys.V))
                input.keyUp(Input.Keys.V)
                assertTrue(input.rallyWaitMode)
                assertTrue(input.keyDown(key))
                input.keyUp(key)
                assertEquals(tier, input.rallyWaitState?.tier)

                val cardZh = HudActionProjection.projectTargetModeCard(
                    session = session,
                    constructionTypeId = null,
                    constructionPreview = null,
                    reclaimMode = false,
                    repairMode = false,
                    patrolMode = false,
                    patrolPointCount = 0,
                    groundActionName = null,
                    groundActionPreview = null,
                    sandboxPick = null,
                    touchControls = false,
                    language = UiLanguage.ZH,
                    rallyWaitState = input.rallyWaitState,
                )
                assertNotNull(cardZh)
                assertTrue(cardZh.rightValue!!.contains(pctText), "ZH rally card must show $pctText: $cardZh")
                assertFalse(cardZh.statusText.contains("右下角"), "Desktop card must not contain touch-only hint: ${cardZh.statusText}")

                val cardEn = HudActionProjection.projectTargetModeCard(
                    session = session,
                    constructionTypeId = null,
                    constructionPreview = null,
                    reclaimMode = false,
                    repairMode = false,
                    patrolMode = false,
                    patrolPointCount = 0,
                    groundActionName = null,
                    groundActionPreview = null,
                    sandboxPick = null,
                    touchControls = false,
                    language = UiLanguage.EN,
                    rallyWaitState = input.rallyWaitState,
                )
                assertNotNull(cardEn)
                assertTrue(cardEn.rightValue!!.contains(pctText), "EN rally card must show $pctText: $cardEn")

                recordedActions.clear()
                assertTrue(input.touchDown(460 + idx * 40, 260, 0, Input.Buttons.LEFT))
                assertTrue(input.touchUp(460 + idx * 40, 260, 0, Input.Buttons.LEFT))
                assertFalse(input.rallyWaitMode)
                val rallyEv = recordedActions.filter { it["type"] == "RallyWaitAction" }
                assertEquals(2, rallyEv.size, "Both builders must receive RallyWaitAction for $tier")
                assertTrue(rallyEv.all { it["rallyTier"] == tier.name && it["cohortBatchId"] != null && it["target"] != null })
            }

            // FormationDeploy card displays spacing tier + flip + preview counts, and dispatches heading & batchId.
            assertTrue(input.keyDown(Input.Keys.F))
            input.keyUp(Input.Keys.F)
            assertTrue(input.keyDown(Input.Keys.NUM_3))
            input.keyUp(Input.Keys.NUM_3)
            assertEquals(FormationSpacingTier.LOOSE, input.formationDeployState?.spacingTier)
            assertTrue(input.keyDown(Input.Keys.R))
            input.keyUp(Input.Keys.R)
            assertTrue(input.touchDown(540, 220, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(540, 340, 0))
            val formCard = HudActionProjection.projectTargetModeCard(
                session = session,
                constructionTypeId = null,
                constructionPreview = null,
                reclaimMode = false,
                repairMode = false,
                patrolMode = false,
                patrolPointCount = 0,
                groundActionName = null,
                groundActionPreview = null,
                sandboxPick = null,
                touchControls = false,
                language = UiLanguage.ZH,
                formationDeployState = input.formationDeployState,
            )
            assertNotNull(formCard)
            assertTrue(formCard.rightValue!!.contains("疏散") && formCard.rightValue.contains("180°"))
            assertTrue(formCard.statusText.contains("2/2"))
            assertFalse(formCard.description.contains("右下角"))
            recordedActions.clear()
            assertTrue(input.touchUp(540, 340, 0, Input.Buttons.LEFT))
            val moveEv = recordedActions.filter { it["type"] == "MoveAction" }
            assertEquals(2, moveEv.size)
            assertTrue(moveEv.all { it["cohortBatchId"] != null && it["formationTargetHeading"] != null })
        }
    }

    @Test
    fun full100_single_surviving_trapped_unit_retains_real_manual_release_button_and_readable_hud_status() {
        val defs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val baseMap = ScenarioCatalog.buildCohortVanguardMap()
        val w = baseMap.widthTiles
        val h = baseMap.heightTiles
        val blocked = BooleanArray(w * h) { idx -> baseMap.blocking.isBlocked(idx % w, idx / w) }
        // Seal a small pocket at top-left (tiles 1..4 x 1..4) for trapped unit.
        for (r in 0..5) {
            for (c in 0..5) {
                if (r == 5 || c == 5) blocked[r * w + c] = true
            }
        }
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = baseMap.tileWidth,
            tileHeight = baseMap.tileHeight,
            tileSets = baseMap.tileSets,
            groundGids = baseMap.groundGids,
            blocking = BlockingGrid(w, h, blocked),
        )
        val worldW = w.toDouble() * map.tileWidth
        val worldH = h.toDouble() * map.tileHeight
        val spawns = listOf(
            UnitSpawn("trapped-1", "p1", "heavy_vanguard", Position(48.0, 48.0), 0.0),
            UnitSpawn("free-2", "p1", "heavy_vanguard", Position(260.0, 260.0), 0.0),
        )
        val scene = ScenarioCatalog.baseScenario("full100-single-remnant", map, defs, spawns)
        val recordedActions = mutableListOf<Map<String, Any?>>()
        SandboxSession(scene, ClientEvidence { k, f -> if (k == "action") recordedActions += f }).use { session ->
            val input = buildInput(session, worldW, worldH, touchControlsProvider = { false })
            session.selectBox(Position(10.0, 10.0), Position(320.0, 320.0))
            assertEquals(setOf("trapped-1", "free-2"), session.selectedIds)

            // Issue FULL_100 rally + follow-up move.
            session.rallyWait(Position(360.0, 260.0), tier = RallyThresholdTier.FULL_100, append = false, cohortEscort = true)
            session.move(Position(520.0, 260.0), append = true)
            repeat(90) { session.tick() }

            // Select ONLY the 1 trapped unit (simulating single surviving remnant where canFormationMove == false!).
            session.select(Position(48.0, 48.0))
            assertEquals(setOf("trapped-1"), session.selectedIds)
            assertFalse(session.canFormationMove, "Single unit must have canFormationMove == false")
            val pendingId = session.pendingFullRallyMissionId
            assertNotNull(pendingId, "FULL_100 waiting mission with shortfall must expose pendingFullRallyMissionId even for 1 selected unit")

            // Real common command bar MUST still project `release-rally`!
            val actions = HudActionProjection.projectActionList(session, touchControls = false)
            assertTrue(
                actions.commonCommands.any { it.id == "release-rally" && it.enabled },
                "Single surviving trapped unit in FULL_100 must retain real release-rally button: ${actions.commonCommands.map { it.id }}",
            )

            // Sidebar HUD must show readable shortfall status in both ZH and EN.
            val zhSnap = HudSidebarProjection.project(session, menuOpen = false, simPaused = false, activeRate = OfflineRate.entries.first(), language = UiLanguage.ZH)
            val zhCard = assertNotNull(zhSnap.selectionCard)
            assertTrue(zhCard.subtitleText?.contains("100%") == true && zhCard.subtitleIsWarning)
            val enSnap = HudSidebarProjection.project(session, menuOpen = false, simPaused = false, activeRate = OfflineRate.entries.first(), language = UiLanguage.EN)
            val enCard = assertNotNull(enSnap.selectionCard)
            assertTrue(enCard.subtitleText?.contains("100%") == true && enCard.subtitleIsWarning)

            // Click real `release-rally` command and verify manual release evidence + terminal event!
            recordedActions.clear()
            HudCommandDispatcher.dispatchCommonCommand(session, input, null, "release-rally")
            assertTrue(recordedActions.any { it["type"] == "ReleaseRallyAction" && it["missionId"] == pendingId })

            var releasedEvent: com.rustedwarfare.reforge.core.sim.CohortMissionEvent? = null
            repeat(5) {
                session.tick()
                session.observation.cohortMissionEvents.firstOrNull()?.let { releasedEvent = it }
            }
            val finalEv = assertNotNull(releasedEvent)
            assertEquals(RallyReleaseReason.RELEASED_MANUALLY, finalEv.releaseReason)
            assertTrue(HudSidebarProjection.formatCohortMissionEvent(finalEv, UiLanguage.ZH)!!.contains("手动放行"))
            assertTrue(HudSidebarProjection.formatCohortMissionEvent(finalEv, UiLanguage.EN)!!.contains("manually released"))
        }
    }

    @Test
    fun touch_restores_one_shot_escort_coexists_with_classic_dual_box_and_wires_action_bar_controls() {
        val defs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val map = ScenarioCatalog.buildCohortVanguardMap()
        val worldW = map.widthTiles.toDouble() * map.tileWidth
        val worldH = map.heightTiles.toDouble() * map.tileHeight
        val spawns = listOf(
            UnitSpawn("t1", "p1", "heavy_vanguard", Position(180.0, 220.0), 0.0),
            UnitSpawn("t2", "p1", "heavy_vanguard", Position(180.0, 280.0), 0.0),
            UnitSpawn("t3", "p1", "heavy_vanguard", Position(620.0, 320.0), 0.0),
        )
        val scene = ScenarioCatalog.baseScenario("touch-classic-and-bar", map, defs, spawns)
        val recordedActions = mutableListOf<Map<String, Any?>>()
        SandboxSession(scene, ClientEvidence { k, f -> if (k == "action") recordedActions += f }).use { session ->
            var touchMode = true
            val ownership = TouchPointerOwnership()
            val input = buildInput(
                session = session,
                worldW = worldW,
                worldH = worldH,
                touchControlsProvider = { touchMode },
                preset = TouchControlPreset.CLASSIC,
                ownership = ownership,
            )

            // Select t1 & t2.
            session.selectBox(Position(140.0, 180.0), Position(240.0, 320.0))
            val touchCmds = HudActionProjection.projectActionList(session, touchControls = true).commonCommands
            assertTrue(touchCmds.any { it.id == "choose-formation-move" }, "Touch must restore one-shot choose-formation-move")
            assertTrue(touchCmds.any { it.id == "choose-formation-deploy" }, "Touch must expose choose-formation-deploy")
            assertTrue(touchCmds.any { it.id == "choose-rally-wait" }, "Touch must expose choose-rally-wait")

            // Trigger one-shot formation-move from the REAL projected command ID.
            val escortBtn = touchCmds.single { it.id == "choose-formation-move" }
            HudCommandDispatcher.dispatchCommonCommand(session, input, null, escortBtn.id)
            assertTrue(input.formationMoveMode)
            recordedActions.clear()
            assertTrue(input.touchDown(360, 260, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(360, 260, 0, Input.Buttons.LEFT))
            assertFalse(input.formationMoveMode, "One-shot formation move must auto-exit")
            assertTrue(recordedActions.any { it["type"] == "MoveAction" && it["cohortEscort"] == true })

            // CLASSIC preset: enter FormationDeploy via real button -> start single-finger drag -> 2nd finger enters dual box-select!
            val deployBtn = touchCmds.single { it.id == "choose-formation-deploy" }
            HudCommandDispatcher.dispatchCommonCommand(session, input, null, deployBtn.id)
            assertTrue(input.formationDeployMode)
            recordedActions.clear()
            assertTrue(input.touchDown(520, 200, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDown(720, 420, 1, Input.Buttons.LEFT))
            assertTrue(input.touchGestures.hasActiveSingleOrDual, "CLASSIC dual finger during FormationDeploy must enter dual gesture")
            assertTrue(input.touchDragged(740, 440, 1))
            // Interleaved finger lifts: lift pointer 0 then pointer 1 -> selects t3 via CLASSIC dual box-select with ZERO accidental order!
            assertTrue(input.touchUp(520, 200, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(740, 440, 1, Input.Buttons.LEFT))
            assertEquals(setOf("t3"), session.selectedIds, "CLASSIC dual-finger box-select must select unit inside diagonal box")
            assertTrue(
                recordedActions.none { it["type"] != "SelectAction" },
                "CLASSIC dual-finger box-select must NOT issue accidental formation order: $recordedActions",
            )

            // Re-select t1 & t2 and verify TouchPlacementActionBar containsPoint & drawnActions in FormationDeploy & RallyWait.
            session.selectBox(Position(140.0, 180.0), Position(240.0, 320.0))
            val bar = TouchPlacementActionBar(
                skin = headlessSkin(),
                fontsProvider = { null },
                fallbackFontProvider = { headlessFont() },
                themeProvider = UiThemeProvider { UiTheme.DEFAULT },
                touchOwnership = ownership,
                onCancel = { input.cancelTouchPlacement() },
                onConfirm = { input.confirmTouchPlacement(keepMode = false) },
                onContinue = { input.confirmTouchPlacement(keepMode = true) },
                onToggleLine = { input.toggleTouchLinePlacement() },
                onClearRally = { input.clearTouchRally() },
                onFlip180 = { input.formationInput.flip180() },
                onCycleSpacing = { input.formationInput.cycleSpacing() },
                onCycleRallyTier = { input.formationInput.cycleRallyTier() },
            )
            HudCommandDispatcher.dispatchCommonCommand(session, input, null, "choose-formation-deploy")
            bar.update(
                visible = true,
                touchControls = true,
                stageWidth = 1280f,
                stageHeight = 720f,
                sidebarLeftX = 1040f,
                supportsContinue = false,
                supportsLine = false,
                lineModeActive = false,
                canClearRally = false,
                confirmValid = true,
                language = UiLanguage.ZH,
                supportsConfirm = true,
                supportsFormationControls = true,
                formationSpacingLabel = "标准",
            )
            assertTrue(bar.containsPoint(bar.spacingRect.x + 10f, bar.spacingRect.y + 10f))
            assertTrue(bar.containsPoint(bar.flipRect.x + 10f, bar.flipRect.y + 10f))
            val formBarIds = bar.drawnActions().map { it.actionId }.toSet()
            assertTrue("touch-place-spacing" in formBarIds && "touch-place-flip" in formBarIds)

            // RallyWait touch bar exposes tier switcher and cycles 85% -> 100% -> 60%.
            HudCommandDispatcher.dispatchCommonCommand(session, input, null, "choose-rally-wait")
            assertEquals(RallyThresholdTier.STANDARD_85, input.rallyWaitState?.tier)
            bar.update(
                visible = true,
                touchControls = true,
                stageWidth = 1280f,
                stageHeight = 720f,
                sidebarLeftX = 1040f,
                supportsContinue = false,
                supportsLine = false,
                lineModeActive = false,
                canClearRally = false,
                confirmValid = false,
                language = UiLanguage.ZH,
                supportsConfirm = false,
                supportsRallyControls = true,
                rallyTierLabel = "85%",
            )
            assertTrue(bar.containsPoint(bar.rallyTierRect.x + 10f, bar.rallyTierRect.y + 10f))
            assertTrue(bar.drawnActions().any { it.actionId == "touch-place-rally-tier" })
            assertTrue(input.formationInput.cycleRallyTier())
            assertEquals(RallyThresholdTier.FULL_100, input.rallyWaitState?.tier)
            assertTrue(input.formationInput.cycleRallyTier())
            assertEquals(RallyThresholdTier.FAST_60, input.rallyWaitState?.tier)

            // Switching to external keyboard/mouse hides TouchPlacementActionBar and removes touch hints.
            touchMode = false
            bar.update(
                visible = true,
                touchControls = false,
                stageWidth = 1280f,
                stageHeight = 720f,
                sidebarLeftX = 1040f,
                supportsContinue = false,
                supportsLine = false,
                lineModeActive = false,
                canClearRally = false,
                confirmValid = false,
                language = UiLanguage.ZH,
                supportsConfirm = false,
                supportsRallyControls = true,
                rallyTierLabel = "60%",
            )
            assertFalse(bar.isVisible)
            assertTrue(bar.drawnActions().isEmpty())
            val desktopCard = HudActionProjection.projectTargetModeCard(
                session = session,
                constructionTypeId = null,
                constructionPreview = null,
                reclaimMode = false,
                repairMode = false,
                patrolMode = false,
                patrolPointCount = 0,
                groundActionName = null,
                groundActionPreview = null,
                sandboxPick = null,
                touchControls = false,
                language = UiLanguage.ZH,
                rallyWaitState = input.rallyWaitState,
            )
            assertNotNull(desktopCard)
            assertFalse(desktopCard.statusText.contains("右下角"))
            assertEquals(UnitTaskKind.MOVE, UnitTaskKind.MOVE)
        }
    }

    @Test
    fun mixed_heavy_tank_and_capsule_artillery_formation_all_deploy_and_align_east() {
        val corePackDir = sequenceOf(
            Path.of("core/src/main/resources/content/reforge-core"),
            Path.of("../core/src/main/resources/content/reforge-core"),
            Path.of("Engine/core/src/main/resources/content/reforge-core"),
        ).map { it.toAbsolutePath().normalize() }.first { java.nio.file.Files.isDirectory(it) }
        val defs = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(corePackDir)).value.units
        val heavyId = listOf("heavyTank", "c_tank").first { it in defs }
        val artId = listOf("c_artillery", "artillery").first { it in defs }
        val map = MapDefinition(
            widthTiles = 100,
            heightTiles = 70,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(100 * 70) { 1 },
            blocking = BlockingGrid(100, 70, BooleanArray(100 * 70)),
        )
        val spawns = buildList {
            for (i in 0 until 6) {
                add(UnitSpawn("ht-$i", "p1", heavyId, Position(520.0 + (i % 2) * 44.0, 560.0 + (i / 2) * 58.0), 0.0))
                add(UnitSpawn("art-$i", "p1", artId, Position(380.0 + (i % 2) * 48.0, 560.0 + (i / 2) * 58.0), 0.0))
            }
            add(UnitSpawn("p2-dummy", "p2", heavyId, Position(1840.0, 1260.0), 180.0))
        }
        val scene = ScenarioCatalog.baseScenario("mixed-artillery-formation", map, defs, spawns)
        SandboxSession(scene, ClientEvidence.NONE).use { session ->
            session.selectBox(Position(320.0, 500.0), Position(620.0, 740.0))
            assertEquals(12, session.selectedIds.size)
            val spec = FormationSpec(
                lineStart = Position(880.0, 510.0),
                lineEnd = Position(880.0, 730.0),
                shape = FormationShape.RECTANGLE,
                spacing = FormationSpacingTier.STANDARD,
                assignment = FormationAssignmentStrategy.ROLE_LAYERED,
            )
            val outcome = session.deployFormation(spec, orderKind = UnitTaskKind.MOVE, append = false, cohortEscort = true)
            assertNotNull(outcome)
            repeat(900) { session.tick() }
            val own = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
            val diag = own.joinToString("\n") { u ->
                "${u.unitId}(${u.typeId}) pos=(${"%.1f".format(u.position.x)},${"%.1f".format(u.position.y)}) hdg=${"%.1f".format(u.heading)} spd=${"%.3f".format(u.speed)} state=${u.movementState} tasks=${u.tasks.size} tgt=${u.tasks.firstOrNull()?.target}"
            }
            val stuckArts = own.filter { it.unitId.startsWith("art-") && it.position.x < 650.0 }
            assertTrue(stuckArts.isEmpty(), "Artillery units failed to advance into formation:\n$diag")
            val misaligned = own.filter { kotlin.math.abs((((it.heading - 90.0) % 360.0) + 540.0) % 360.0 - 180.0) > 10.0 }
            assertTrue(misaligned.isEmpty(), "Units failed to align 90° East:\n$diag")
        }
    }

    @Test
    fun mc2_all_unreachable_formation_preview_disables_touch_confirm_preserves_state_and_ignores_stale_batch() {
        val defs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val baseMap = ScenarioCatalog.buildCohortVanguardMap()
        val w = baseMap.widthTiles
        val h = baseMap.heightTiles
        val blocked = BooleanArray(w * h) { idx ->
            val col = idx % w
            // Block the entire eastern half (col >= w/2) so dragging there yields 100% unreachable gray slots!
            baseMap.blocking.isBlocked(col, idx / w) || col >= w / 2
        }
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = baseMap.tileWidth,
            tileHeight = baseMap.tileHeight,
            tileSets = baseMap.tileSets,
            groundGids = baseMap.groundGids,
            blocking = BlockingGrid(w, h, blocked),
        )
        val worldW = w.toDouble() * map.tileWidth
        val worldH = h.toDouble() * map.tileHeight
        val spawns = listOf(
            UnitSpawn("t1", "p1", "heavy_vanguard", Position(160.0, 220.0), 0.0),
            UnitSpawn("t2", "p1", "heavy_vanguard", Position(160.0, 280.0), 0.0),
        )
        val scene = ScenarioCatalog.baseScenario("mc2-all-gray", map, defs, spawns)
        SandboxSession(scene, ClientEvidence.NONE).use { session ->
            session.selectBox(Position(120.0, 180.0), Position(220.0, 320.0))
            // First execute ONE valid move so session.lastCommandBatch.accepted > 0 (stale success trap!).
            assertNotNull(session.move(Position(220.0, 250.0), append = false))
            assertTrue((session.lastCommandBatch?.accepted ?: 0) >= 2)

            // 1) PC mode: drag entirely inside blocked eastern zone -> must fail, keep preview, NOT exit mode, NOT consume stale accepted!
            val pcInput = buildInput(session, worldW, worldH, touchControlsProvider = { false })
            val pcSounds = mutableListOf<String>()
            val pcInputWithSound = SandboxInput(
                session = { session },
                projection = { MapProjection(worldW, worldH, MapArea(0.0, 0.0, worldW, worldH)) },
                uiPoint = { sx, sy -> Position(sx.toDouble(), worldH - sy.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControlsProvider = { false },
                onAudioCue = { pcSounds += it.name },
            )
            assertTrue(pcInputWithSound.keyDown(Input.Keys.F))
            pcInputWithSound.keyUp(Input.Keys.F)
            val blockedX = (worldW * 0.80).toInt()
            assertTrue(pcInputWithSound.touchDown(blockedX, 200, 0, Input.Buttons.LEFT))
            assertTrue(pcInputWithSound.touchDragged(blockedX, 340, 0))
            assertTrue(pcInputWithSound.formationDeployState?.preview?.assignments?.none { it.reachable } == true)
            pcSounds.clear()
            assertTrue(pcInputWithSound.touchUp(blockedX, 340, 0, Input.Buttons.LEFT))
            assertTrue(pcInputWithSound.formationDeployMode, "All-unreachable PC deploy must keep FormationDeploy mode open")
            assertNotNull(pcInputWithSound.formationDeployState?.preview, "All-unreachable PC deploy must keep preview visible")
            assertTrue("UI_ERROR" in pcSounds && "ORDER_MOVE" !in pcSounds, "All-unreachable PC deploy must play UI_ERROR only: $pcSounds")

            // 2) Touch mode: confirm button validity must be false, and attempting confirm must preserve preview & queueActive!
            val touchSounds = mutableListOf<String>()
            val touchInput = SandboxInput(
                session = { session },
                projection = { MapProjection(worldW, worldH, MapArea(0.0, 0.0, worldW, worldH)) },
                uiPoint = { sx, sy -> Position(sx.toDouble(), worldH - sy.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControlsProvider = { true },
                onAudioCue = { touchSounds += it.name },
            )
            assertTrue(touchInput.formationInput.beginFormationDeploy())
            assertTrue(touchInput.touchGestures.onQueueCapsuleDown(9))
            touchInput.touchGestures.onQueueCapsuleUp(9, inside = true, cancelled = false)
            assertTrue(touchInput.touchGestures.queueActive)
            assertTrue(touchInput.touchDown(blockedX, 200, 0, Input.Buttons.LEFT))
            assertTrue(touchInput.touchDragged(blockedX, 340, 0))
            assertTrue(touchInput.touchUp(blockedX, 340, 0, Input.Buttons.LEFT))
            assertFalse(touchInput.touchPlacementConfirmValid, "All-unreachable touch preview must disable confirm button")
            touchSounds.clear()
            assertFalse(touchInput.confirmTouchPlacement(keepMode = false), "All-unreachable touch confirm must return false")
            assertTrue(touchInput.formationDeployMode, "All-unreachable touch confirm must keep FormationDeploy mode")
            assertTrue(touchInput.touchGestures.queueActive, "All-unreachable touch confirm must NOT consume queueActive")
            assertTrue("UI_ERROR" in touchSounds && "ORDER_MOVE" !in touchSounds, "Touch confirm failure must play UI_ERROR only: $touchSounds")
            assertNotNull(pcInput)
        }
    }

    @Test
    fun mc3_building_selection_prioritizes_income_subtitle_over_recent_rally_release_status() {
        val defs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val map = ScenarioCatalog.buildCohortVanguardMap()
        val incomeBuildingType = defs.entries.firstOrNull { (_, d) ->
            d.building != null && (d.income?.credits ?: 0f) > 0.01f
        }?.key
        assertNotNull(incomeBuildingType, "Pack must include an income-generating building (e.g. extractor)")
        val spawns = listOf(
            UnitSpawn("t1", "p1", "heavy_vanguard", Position(180.0, 220.0), 0.0),
            UnitSpawn("t2", "p1", "heavy_vanguard", Position(180.0, 280.0), 0.0),
            UnitSpawn("ext-1", "p1", incomeBuildingType, Position(440.0, 240.0), 0.0),
        )
        val scene = ScenarioCatalog.baseScenario("mc3-building-income-priority", map, defs, spawns)
        SandboxSession(scene, ClientEvidence.NONE).use { session ->
            // Trigger a fresh rally release event (within the 180-tick display window).
            session.selectBox(Position(140.0, 180.0), Position(240.0, 320.0))
            session.rallyWait(Position(180.0, 250.0), tier = RallyThresholdTier.FAST_60, append = false)
            repeat(5) { session.tick() }

            // Now select the income-generating building immediately (< 180 ticks after release)!
            session.select(Position(440.0, 240.0))
            assertEquals(setOf("ext-1"), session.selectedIds)
            val snap = HudSidebarProjection.project(
                session = session,
                menuOpen = false,
                simPaused = false,
                activeRate = OfflineRate.entries.first(),
                language = UiLanguage.ZH,
            )
            val card = assertNotNull(snap.selectionCard)
            assertTrue(card.subtitleIsIncome, "Selected income building must show income subtitle, not rally release status: $card")
            assertTrue(card.subtitleText?.startsWith("+$") == true, "Expected +$ income subtitle, got ${card.subtitleText}")
        }
    }

    @Test
    fun b4_pc_v_key_and_android_touch_rally_wire_shared_group_to_landing_member_and_natural_recouple() {
        val baseDefs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val baseTank = baseDefs.getValue("heavy_vanguard")
        val fastDef = UnitDefinition(
            id = "escort_fast_scout",
            className = baseTank.className,
            radius = baseTank.radius,
            displayRadius = baseTank.displayRadius,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(moveSpeed = 2.6),
            retainedUnconsumed = emptySet(),
            durability = baseTank.durability,
            combat = baseTank.combat,
        )
        val slowDef = UnitDefinition(
            id = "escort_slow_heavy",
            className = baseTank.className,
            radius = baseTank.radius,
            displayRadius = baseTank.displayRadius,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(moveSpeed = 1.0),
            retainedUnconsumed = emptySet(),
            durability = baseTank.durability,
            combat = baseTank.combat,
        )
        val defs = baseDefs + mapOf("escort_fast_scout" to fastDef, "escort_slow_heavy" to slowDef)
        val refMap = ScenarioCatalog.buildCohortVanguardMap()
        val w = 64
        val h = 30
        val blocked = BooleanArray(w * h)
        // Wall at col=10, rows 0..24 forces slow-3 onto a real detour while fast-1/fast-2 advance east.
        for (r in 0..24) blocked[r * w + 10] = true
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = refMap.tileWidth,
            tileHeight = refMap.tileHeight,
            tileSets = refMap.tileSets,
            groundGids = IntArray(w * h) { refMap.groundGids[0] },
            blocking = BlockingGrid(w, h, blocked),
        )
        val worldW = w.toDouble() * map.tileWidth
        val worldH = h.toDouble() * map.tileHeight

        fun inspectCoreStepState(session: SandboxSession): Any {
            val ctxField = SandboxSession::class.java.getDeclaredField("context").apply { isAccessible = true }
            val ctx = ctxField.get(session)
            val stateGetter = ctx.javaClass.methods.first { it.name.startsWith("getCurrentStepState") }
            return stateGetter.invoke(ctx)
        }

        fun queuedTaskGroupsCount(session: SandboxSession): Int {
            val state = inspectCoreStepState(session)
            val map = state.javaClass.methods.first { it.name == "getQueuedTaskGroups" }.invoke(state) as Map<*, *>
            return map.size
        }

        fun unitField(session: SandboxSession, unitId: String, getterName: String): Any? {
            val state = inspectCoreStepState(session)
            val units = state.javaClass.methods.first { it.name == "getUnits" }.invoke(state) as Map<*, *>
            val unit = checkNotNull(units[unitId]) { "Missing core unit $unitId" }
            val method = unit.javaClass.methods.first { it.name == getterName }
            return method.invoke(unit)
        }

        fun unitLandingGroup(session: SandboxSession, unitId: String): Any? {
            val member = unitField(session, unitId, "getLandingMember") ?: return null
            return member.javaClass.methods.first { it.name == "getGroup" }.invoke(member)
        }

        // 1) Verify real PC V-key across ALL THREE TIERS (FAST_60 / STANDARD_85 / FULL_100) AND Android touch「集结」
        //    (including a mixed selection containing an immobile building alongside 2 mobile units)
        //    all propagate shared GroupMoveRequest into core queuedTaskGroups AND unit.landingMember!
        val buildingType = baseDefs.entries.first { (_, d) -> d.building != null }.key
        for (isTouch in listOf(false, true)) {
            val tiers = if (isTouch) listOf(RallyThresholdTier.STANDARD_85) else RallyThresholdTier.entries
            for (tier in tiers) {
                val includeBuilding = !isTouch && tier == RallyThresholdTier.STANDARD_85
                val spawns = buildList {
                    add(UnitSpawn("fast-1", "p1", "escort_fast_scout", Position(340.0, 220.0), 90.0))
                    add(UnitSpawn("slow-2", "p1", "escort_slow_heavy", Position(340.0, 260.0), 90.0))
                    if (includeBuilding) {
                        add(UnitSpawn("bld-mix", "p1", buildingType, Position(340.0, 120.0), 0.0))
                    }
                }
                val scene = ScenarioCatalog.baseScenario(
                    "b4-client-group-$isTouch-$tier",
                    map,
                    defs,
                    spawns,
                )
                SandboxSession(scene, ClientEvidence.NONE).use { session ->
                    session.selectBox(Position(300.0, 180.0), Position(380.0, 300.0))
                    if (includeBuilding) {
                        session.select(Position(340.0, 120.0), com.rustedwarfare.reforge.client.session.SelectionMode.TOGGLE)
                        assertTrue("bld-mix" in session.selectedIds && "fast-1" in session.selectedIds && "slow-2" in session.selectedIds)
                    }
                    val input = buildInput(session, worldW, worldH, touchControlsProvider = { isTouch })
                    if (isTouch) {
                        assertTrue(input.formationInput.beginRallyWait(tier))
                    } else {
                        assertTrue(input.keyDown(Input.Keys.V))
                        input.keyUp(Input.Keys.V)
                        val tierKey = when (tier) {
                            RallyThresholdTier.FAST_60 -> Input.Keys.NUM_1
                            RallyThresholdTier.STANDARD_85 -> Input.Keys.NUM_2
                            RallyThresholdTier.FULL_100 -> Input.Keys.NUM_3
                        }
                        assertTrue(input.keyDown(tierKey))
                        input.keyUp(tierKey)
                    }
                    assertTrue(input.rallyWaitMode)
                    // Click rally point at world (1140, 240) -> screenY = worldH - 240
                    val sx = 1140
                    val sy = (worldH - 240.0).toInt()
                    assertTrue(input.touchDown(sx, sy, 0, Input.Buttons.LEFT))
                    assertTrue(input.touchUp(sx, sy, 0, Input.Buttons.LEFT))
                    assertTrue(
                        queuedTaskGroupsCount(session) > 0,
                        "isTouch=$isTouch tier=$tier must preserve shared GroupMoveRequest in core queuedTaskGroups",
                    )
                    repeat(12) { session.tick() }
                    val f1Obs = session.observation.units.single { it.unitId == "fast-1" }
                    assertEquals(UnitTaskKind.RALLY_WAIT, f1Obs.tasks.firstOrNull()?.kind)
                    val g1 = assertNotNull(unitLandingGroup(session, "fast-1"), "isTouch=$isTouch tier=$tier fast-1 must bind non-null landingMember.group")
                    val g2 = assertNotNull(unitLandingGroup(session, "slow-2"), "isTouch=$isTouch tier=$tier slow-2 must bind non-null landingMember.group")
                    assertTrue(g1 === g2, "Both members must share the exact same GroupMoveRequest instance")
                }
            }
        }

        // 2) End-to-end real PC V-key FULL_100 fast/slow detour: verify real pacing throttle -> straggler decouple ->
        //    fast acceleration -> natural detour recouple (ZERO artificial teleport!) -> rally release!
        val detourScene = ScenarioCatalog.baseScenario(
            "b4-pc-v-natural-recouple",
            map,
            defs,
            listOf(
                UnitSpawn("fast-1", "p1", "escort_fast_scout", Position(340.0, 220.0), 90.0),
                UnitSpawn("fast-2", "p1", "escort_fast_scout", Position(340.0, 260.0), 90.0),
                UnitSpawn("slow-3", "p1", "escort_slow_heavy", Position(60.0, 80.0), 90.0),
            ),
        )
        SandboxSession(detourScene, ClientEvidence.NONE).use { session ->
            session.selectBox(Position(20.0, 20.0), Position(400.0, 320.0))
            val input = buildInput(session, worldW, worldH, touchControlsProvider = { false })
            assertTrue(input.keyDown(Input.Keys.V))
            input.keyUp(Input.Keys.V)
            assertTrue(input.keyDown(Input.Keys.NUM_3))
            input.keyUp(Input.Keys.NUM_3)
            val sx = 1140
            val sy = (worldH - 240.0).toInt()
            assertTrue(input.touchDown(sx, sy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(sx, sy, 0, Input.Buttons.LEFT))

            var sharedGroupVerified = false
            var slowedSamples = 0
            var slowedSum = 0.0
            var decoupledSeen = false
            var accelSamples = 0
            var accelSum = 0.0
            var recoupledSeen = false
            var releasedSeen = false
            for (s in 0 until 1800) {
                session.tick()
                val f1Speed = unitField(session, "fast-1", "getSpeed") as Double
                val f1HasTarget = unitField(session, "fast-1", "getMoveTarget") != null
                val s3Decoupled = unitField(session, "slow-3", "getCohortPacingDecoupled") as Boolean
                if (s == 10) {
                    val fg = unitLandingGroup(session, "fast-1")
                    val sg = unitLandingGroup(session, "slow-3")
                    sharedGroupVerified = fg != null && fg === sg
                }
                if (s in 25..75 && !s3Decoupled) {
                    slowedSum += f1Speed
                    slowedSamples++
                }
                if (s3Decoupled) {
                    decoupledSeen = true
                    if (f1HasTarget && accelSamples < 35) {
                        accelSum += f1Speed
                        accelSamples++
                    }
                } else if (decoupledSeen) {
                    recoupledSeen = true
                }
                if (session.observation.cohortMissionEvents.any { it.kind == CohortMissionEventKind.RALLY_RELEASED }) {
                    releasedSeen = true
                    break
                }
            }
            assertTrue(sharedGroupVerified, "At step 10 fast-1 and slow-3 must share the exact same non-null GroupMoveRequest")
            assertTrue(slowedSamples > 0 && decoupledSeen && accelSamples > 0, "Expected pacing throttle then decouple (slow=$slowedSamples, dec=$decoupledSeen, accel=$accelSamples)")
            assertTrue(
                (accelSum / accelSamples) > (slowedSum / slowedSamples) * 1.25,
                "Fast vanguard must accelerate after straggler decouple (before=${slowedSum / slowedSamples}, after=${accelSum / accelSamples})",
            )
            assertTrue(recoupledSeen, "Straggler slow-3 must naturally catch up and recouple without artificial teleport")
            assertTrue(releasedSeen, "FULL_100 rally issued via PC V-key must naturally release after recouple")
        }
    }
}
