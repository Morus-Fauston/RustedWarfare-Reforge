package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.badlogic.gdx.utils.viewport.Viewport
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Headless unit tests for `UI-P006-005`:
 * 1. Dynamic 10-slot control group expansion (`4..9, 0`), horizontal touch swipe, 700ms double-tap center,
 *    and unified `!mapInput.hasActiveTargetState` guard across all 14 target states (incl. 5 blueprint modes).
 * 2. Minimap 3-state touch dispatch: target-mode tap (attack-move, formation-move, patrol, guard, setRally)
 *    and normal stationary long-press cross-map order (move with queue modifier / factory setRally).
 * 3. Secondary touch scroll & dev mode tools: message feed `36×36` history toggle + drag scroll,
 *    settlement 8-column table touch drag scroll, 10-seat spectator bar horizontal touch swipe,
 *    dev-mode touch console unlock + sandbox pick cancel-bar, and `HudDebugOverlay` `[H]` hotspots hit target.
 * 4. Zero-penetration `BACK` key unwind across `BANNER`, `EXPANDED`, `commandConsoleOpen`, `touchPreview`,
 *    target modes, global build panel, and idle pause menu.
 * 5. Full Spec §12.1 `UiTokens` touch hit target verification, desktop zero-regression layout verification,
 *    and bottom-left non-overlap geometry checks (joystick ON/OFF + groups + feed + classic slider/capsules).
 */
class UiP006005GroupsMinimapScrollBackAndTokensTest {

    private fun fixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: listOf(
                Paths.get("../../SimulationTest/public/inputs"),
                Paths.get("../SimulationTest/public/inputs"),
                Paths.get("SimulationTest/public/inputs"),
            ).map { it.toAbsolutePath().normalize() }.first { Files.isDirectory(it) }

    private fun loadPhaseSevenPack(): LoadedContentPack {
        val res = ContentLoader.loadContentPack(fixturesDir().resolve("phase-seven-sandbox/json/package"))
        check(res is ContentResult.Success<LoadedContentPack>) { "Failed to load phase-seven-sandbox pack: $res" }
        return res.value
    }

    private fun buildScenario(p1Credits: Long = 10_000L): Scenario {
        val pack = loadPhaseSevenPack()
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: fixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        val baseMechFac = pack.units.getValue("mechFactory")
        val rallyFactory = com.rustedwarfare.reforge.core.content.UnitDefinition(
            id = "rallyFactory",
            className = "AuthoredBuilding",
            radius = 30.0,
            displayRadius = 30.0,
            totalFrames = baseMechFac.totalFrames,
            imagePath = baseMechFac.imagePath,
            imageScale = baseMechFac.imageScale,
            movement = com.rustedwarfare.reforge.core.content.MovementProfile(
                com.rustedwarfare.reforge.core.content.MovementType.NONE,
                0.0, 0.0, 0.0, 0.0, 0.0, false, false,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 320,
            combat = null,
            durability = com.rustedwarfare.reforge.core.content.DurabilityProfile(1800.0, baseMechFac.durability?.deadImagePath),
            building = com.rustedwarfare.reforge.core.content.BuildingProfile(
                footprint = com.rustedwarfare.reforge.core.content.BuildingFootprint(-1, -1, 1, 1),
                placementFootprint = com.rustedwarfare.reforge.core.content.BuildingFootprint(-1, -1, 1, 3),
                foundationMovementType = com.rustedwarfare.reforge.core.content.MovementType.LAND,
                backImagePath = baseMechFac.building?.backImagePath,
            ),
            production = com.rustedwarfare.reforge.core.content.ProductionProfile(
                unitTypeIds = listOf("c_tank"),
                exitProfile = com.rustedwarfare.reforge.core.content.FactoryExitProfile.CUSTOM_MECH,
                speedMultiplier = 1f,
                rallyEnabled = true,
            ),
            construction = com.rustedwarfare.reforge.core.content.ConstructionProfile(1000L, 0.002f),
        )
        val spawns = listOf(
            UnitSpawn("t1", "p1", "c_tank", Position(140.0, 220.0), 0.0),
            UnitSpawn("t2", "p1", "c_tank", Position(180.0, 220.0), 0.0),
            UnitSpawn("b1", "p1", "builder", Position(120.0, 280.0), 0.0),
            UnitSpawn("fac", "p1", "rallyFactory", Position(100.0, 120.0), 0.0),
            UnitSpawn("e1", "p2", "c_tank", Position(540.0, 360.0), 180.0),
        )
        val unitsWithRally = pack.units + ("rallyFactory" to rallyFactory)
        return base.copy(
            scenarioId = "ui-p006-005-test",
            unitDefinitions = unitsWithRally,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = spawns,
            economyContract = EconomyContract(mapOf("p1" to p1Credits, "p2" to 10_000L)),
            combatContract = CombatContract(
                4005,
                -1,
                spawns.mapIndexed { idx, sp -> sp.unitId to (400L + idx) }.toMap(),
                7000L,
            ),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(unitsWithRally),
        )
    }

    private fun makeHeadlessSkin(): Skin = object : Skin() {
        override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
    }.apply {
        add("white", TextureRegion(), TextureRegion::class.java)
        add("white", BaseDrawable(), Drawable::class.java)
        val f = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
        add("default", TextField.TextFieldStyle(f, Color.WHITE, BaseDrawable(), BaseDrawable(), BaseDrawable()))
    }

    private fun makeHeadlessStage(width: Float = 960f, height: Float = 640f): Stage = withHeadlessGdx {
        val vp = object : Viewport() {
            override fun apply(centerCamera: Boolean) = Unit
            override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
                setScreenBounds(0, 0, screenWidth, screenHeight)
            }
        }.apply {
            camera = object : OrthographicCamera() {
                override fun update() = Unit
                override fun update(updateFrustum: Boolean) = Unit
            }
            setWorldSize(width, height)
            setScreenBounds(0, 0, width.toInt(), height.toInt())
        }
        Stage(vp, HeadlessNoOpBatch())
    }

    private fun makeTouchInput(
        session: SandboxSession,
        proj: MapProjection,
        ownership: TouchPointerOwnership = TouchPointerOwnership(),
        settings: UserSettings = UserSettings(touchControlPreset = TouchControlPreset.MODERN),
    ): SandboxInput = SandboxInput(
        session = { session },
        projection = { proj },
        touchControlsProvider = { true },
        insideViewport = { x, y -> x in 0..960 && y in 0..640 },
        battlefieldAt = { _, _ -> true },
        uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
        active = { true },
        editing = { false },
        pressed = { false },
        touchOwnership = ownership,
        touchSettingsProvider = { settings },
    )

    private fun fireTouchDown(actor: Actor, stageX: Float, stageY: Float, pointer: Int = 0): Boolean {
        val ev = InputEvent().apply {
            type = InputEvent.Type.touchDown
            this.stageX = stageX
            this.stageY = stageY
            this.pointer = pointer
            this.button = Input.Buttons.LEFT
            this.target = actor
            this.listenerActor = actor
        }
        return actor.fire(ev)
    }

    private fun fireTouchDragged(actor: Actor, stageX: Float, stageY: Float, pointer: Int = 0) {
        val ev = InputEvent().apply {
            type = InputEvent.Type.touchDragged
            this.stageX = stageX
            this.stageY = stageY
            this.pointer = pointer
            this.target = actor
            this.listenerActor = actor
        }
        actor.fire(ev)
    }

    private fun fireTouchUp(actor: Actor, stageX: Float, stageY: Float, pointer: Int = 0) {
        val ev = InputEvent().apply {
            type = InputEvent.Type.touchUp
            this.stageX = stageX
            this.stageY = stageY
            this.pointer = pointer
            this.button = Input.Buttons.LEFT
            this.target = actor
            this.listenerActor = actor
        }
        actor.fire(ev)
    }

    @Test
    fun controlGroupsExpandDynamicallyToTenSlotsSwipeHorizontallyDoubleTapCenterAndBlockAllTargetStates() {
        // 1. Dynamic 10-slot expansion progression (`1,2,3` -> `4` -> ... -> `9` -> `0`)
        val counts = IntArray(10)
        fun ids() = HudControlGroupLogic.visibleSlots(touchControls = true) { counts[it] }.map { it.groupIndex to it.empty }

        assertEquals(listOf(1 to true, 2 to true, 3 to true), ids())
        counts[1] = 2; counts[2] = 1
        assertEquals(listOf(1 to false, 2 to false, 3 to true), ids())
        counts[3] = 3
        assertEquals(listOf(1 to false, 2 to false, 3 to false, 4 to true), ids())
        for (i in 4..9) counts[i] = 1
        assertEquals(
            listOf(1 to false, 2 to false, 3 to false, 4 to false, 5 to false, 6 to false, 7 to false, 8 to false, 9 to false, 0 to true),
            ids(),
        )
        counts[0] = 2
        assertEquals(10, ids().size)
        assertTrue(ids().all { !it.second })
        assertTrue(HudControlGroupLogic.visibleSlots(touchControls = false) { 0 }.isEmpty())

        // 2. Horizontal swipe when 10 slots overflow available width, with TouchPointerOwnership clean release
        val ownership = TouchPointerOwnership()
        val recalled = mutableListOf<Pair<Int, TouchGroupReleaseOutcome>>()
        withHeadlessGdx {
            val stage = makeHeadlessStage()
            val skin = makeHeadlessSkin()
            val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
            val bar = HudControlGroupBar(
                skin = skin,
                touchControlsProvider = { true },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onPcGroupClick = {},
                onTouchGroupAction = { idx, out -> recalled += idx to out },
                hasSelection = { true },
                allowTouchHold = { true },
                touchOwnership = ownership,
            )
            stage.addActor(bar)
            bar.update(
                visible = true,
                joystickVisible = true,
                countOf = { counts[it] },
                groupCountsRevision = 1L,
                maxRightX = 480f,
            )
            assertTrue(bar.maxScrollX > 150f, "10 touch slots in narrow viewport must overflow & enable scroll, got ${bar.maxScrollX}")
            assertEquals(0f, bar.scrollOffsetXForTest)

            val firstActor = bar.drawnActions().first().actor
            val startX = firstActor.x + firstActor.width * 0.5f
            val startY = firstActor.y + firstActor.height * 0.5f
            fireTouchDown(firstActor, startX, startY, pointer = 2)
            assertEquals(1, ownership.activePointerCount)
            fireTouchDragged(firstActor, startX - 20f, startY, pointer = 2)
            fireTouchDragged(firstActor, startX - 120f, startY, pointer = 2)
            fireTouchUp(firstActor, startX - 120f, startY, pointer = 2)
            assertEquals(0, ownership.activePointerCount, "Swipe release must release TouchPointerOwnership")
            assertTrue(bar.scrollOffsetXForTest > 80f, "Expected scrollOffsetX > 80 after left swipe, got ${bar.scrollOffsetXForTest}")
            assertTrue(recalled.isEmpty(), "Horizontal swipe must cancel tap/hold and never trigger group recall")
        }

        // 3. 700ms double-tap center semantics via SelectionState.recallGroup
        var nowMs = 1000L
        val sel = SelectionState(clockMillis = { nowMs })
        val eligible = setOf("u1", "u2", "u3")
        sel.select(listOf("u1", "u2"), SelectionMode.REPLACE)
        sel.saveGroup(4)
        sel.select(listOf("u3"), SelectionMode.REPLACE)
        assertNull(sel.recallGroup(4, eligible, additive = false))
        assertEquals(setOf("u1", "u2"), sel.selectedIds)
        nowMs += 300L
        assertEquals("u2", sel.recallGroup(4, eligible, additive = false))

        // 4. Unified `hasActiveTargetState` covers all 5 blueprint modes & sandbox pick mode
        SandboxSession(buildScenario(), options = SandboxOptions(mode = SandboxMode.NO_FOG, deploymentEnabled = true)).use { session ->
            val proj = MapProjection(
                session.debugMap.widthTiles * session.debugMap.tileWidth.toDouble(),
                session.debugMap.heightTiles * session.debugMap.tileHeight.toDouble(),
                MapArea(0.0, 0.0, 960.0, 640.0),
            )
            val input = makeTouchInput(session, proj)
            assertFalse(input.hasActiveTargetState)
            assertTrue(input.beginGlobalBlueprintPlacement("c_turret_t1"))
            assertTrue(input.hasActiveTargetState, "GlobalBlueprintPlacement must set hasActiveTargetState")
            assertTrue(input.beginBlueprintCopyArea())
            assertTrue(input.hasActiveTargetState, "BlueprintCopyArea must set hasActiveTargetState")
            assertTrue(input.beginBlueprintRebuild())
            assertTrue(input.hasActiveTargetState, "BlueprintRebuild must set hasActiveTargetState")
            assertTrue(input.beginBlueprintCancelArea())
            assertTrue(input.hasActiveTargetState, "BlueprintCancelArea must set hasActiveTargetState")
            assertTrue(input.beginSandboxPick(SandboxPick.Destroy))
            assertTrue(input.hasActiveTargetState, "SandboxPickMode must set hasActiveTargetState")
            assertTrue(input.isTouchAreaCancelBarMode, "SandboxPickMode must expose bottom-right cancel bar in touch mode")
            assertTrue(input.cancelTouchPlacement())
            assertFalse(input.hasActiveTargetState)
        }
    }

    @Test
    fun minimapThreeStateTouchDispatchesTargetOrdersAndLongPressCrossMapOrders() {
        SandboxSession(buildScenario(), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val proj = MapProjection(
                session.debugMap.widthTiles * session.debugMap.tileWidth.toDouble(),
                session.debugMap.heightTiles * session.debugMap.tileHeight.toDouble(),
                MapArea(0.0, 0.0, 960.0, 640.0),
            )
            val input = makeTouchInput(session, proj)

            // Select two tanks via additive select
            session.select(Position(140.0, 220.0))
            session.select(Position(180.0, 220.0), SelectionMode.ADD)
            assertEquals(setOf("t1", "t2"), session.selectedIds)

            // Target state 1: AttackMove tap on minimap
            assertTrue(input.beginAttackMove())
            assertTrue(input.hasMinimapTargetAction)
            assertTrue(input.dispatchMinimapTargetTap(Position(440.0, 320.0)))
            assertFalse(input.attackMoveMode, "Non-queued AttackMove via minimap exits mode")
            assertEquals(2, session.lastCommandBatch?.accepted, "Both selected tanks must accept minimap attack-move")
            repeat(2) { session.tick() }
            assertNotNull(session.unitById("t1")?.moveTarget)

            // Target state 2: FormationMove tap on minimap
            assertTrue(input.beginFormationMove())
            assertTrue(input.hasMinimapTargetAction)
            assertTrue(input.dispatchMinimapTargetTap(Position(460.0, 300.0)))
            assertFalse(input.formationMoveMode)

            // Target state 3: Patrol tap on minimap keeps mode open and increments patrol points
            assertTrue(input.beginPatrol())
            assertTrue(input.hasMinimapTargetAction)
            assertTrue(input.dispatchMinimapTargetTap(Position(480.0, 260.0)))
            assertTrue(input.patrolMode)
            assertEquals(1, input.patrolPointCount)
            input.cancel()

            // Target state 4: Guard tap on minimap
            assertTrue(input.beginGuard())
            assertTrue(input.hasMinimapTargetAction)
            assertTrue(input.dispatchMinimapTargetTap(Position(420.0, 260.0)))
            assertFalse(input.guardMode)

            // Normal state long-press on minimap dispatches cross-map move (and honors queue modifier)
            assertFalse(input.hasMinimapTargetAction)
            assertTrue(input.canDispatchMinimapLongPressOrder())
            input.touchGestures.onQueueCapsuleDown(3)
            input.touchGestures.onQueueCapsuleUp(3, inside = true, cancelled = false)
            assertTrue(input.touchGestures.queueActive)
            assertTrue(input.dispatchMinimapLongPressOrder(Position(500.0, 340.0)))

            // Pure rally-capable factory: normal long-press sets rally point; setRally target tap also works
            session.select(Position(100.0, 120.0))
            assertEquals(setOf("fac"), session.selectedIds)
            assertTrue(input.canDispatchMinimapLongPressOrder())
            assertTrue(input.dispatchMinimapLongPressOrder(Position(360.0, 260.0)))
            assertTrue(input.beginGroundAction("setRally"))
            assertTrue(input.hasMinimapTargetAction)
            assertTrue(input.dispatchMinimapTargetTap(Position(400.0, 280.0)))
            assertNull(input.groundActionName, "setRally via minimap target tap exits ground action mode")
        }
    }

    @Test
    fun secondaryTouchScrollSpectatorSwipeDevToolsAndBackZeroPenetration() {
        val ownership = TouchPointerOwnership()
        SandboxSession(buildScenario(), options = SandboxOptions(mode = SandboxMode.NO_FOG, deploymentEnabled = true)).use { session ->
            withHeadlessGdx {
                val stage = makeHeadlessStage()
                val skin = makeHeadlessSkin()
                val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)

                // 1. Message feed `36×36` history toggle & touch drag scroll
                val feedState = MatchMessageStreamState()
                for (i in 1..20) {
                    feedState.pushEntry(
                        stepIndex = i.toLong(),
                        bodyText = "消息条目 #$i",
                        category = MatchFeedCategory.MILESTONE_UNIT_PRODUCED,
                        worldJump = Position(100.0 + i * 10.0, 120.0),
                    )
                }
                var jumped: Position? = null
                var touchFlag = true
                val feed = MatchMessageFeedOverlay(
                    skin = skin,
                    state = feedState,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    tileSizeProvider = { 20 to 20 },
                    onJumpToWorld = { jumped = it },
                    touchControlsProvider = { touchFlag },
                    touchOwnership = ownership,
                )
                stage.addActor(feed)
                feed.updateLayout(960f, 640f, bottomClearanceY = 90f, sidebarLeftX = 728f, visible = true)
                val toggleBtn = feed.historyToggleActorForTest()
                assertTrue(toggleBtn.isVisible)
                assertTrue(toggleBtn.width >= 34f && toggleBtn.height >= 34f, "History toggle must be >= 34×34 ref")
                assertEquals("message-feed-history-toggle", feed.drawnActions().single().actionId)

                val bx = toggleBtn.x + toggleBtn.width * 0.5f
                val by = toggleBtn.y + toggleBtn.height * 0.5f
                fireTouchDown(toggleBtn, bx, by, pointer = 1)
                fireTouchUp(toggleBtn, bx, by, pointer = 1)
                assertTrue(feedState.historyOpen)
                assertEquals(0, ownership.activePointerCount)

                feed.updateLayout(960f, 640f, bottomClearanceY = 90f, sidebarLeftX = 728f, visible = true)
                val panelX = 120f
                val panelY = 180f
                val overlayActor = feed.hit(panelX, panelY, true)
                assertNotNull(overlayActor)
                fireTouchDown(overlayActor, panelX, panelY, pointer = 2)
                fireTouchDragged(overlayActor, panelX, panelY - 66f, pointer = 2)
                fireTouchUp(overlayActor, panelX, panelY - 66f, pointer = 2)
                assertTrue(feedState.historyScrollOffset >= 2, "Expected touch drag scroll offset >= 2, got ${feedState.historyScrollOffset}")
                assertNull(jumped, "Dragging history must not trigger coordinate link jump")
                assertEquals(0, ownership.activePointerCount)

                // B-2 regression (MatchMessageFeedOverlay): interrupted drag without touchUp must release ownership & not deadlock
                val offsetBeforeCancel = feedState.historyScrollOffset
                fireTouchDown(overlayActor, panelX, panelY, pointer = 3)
                assertEquals(1, ownership.activePointerCount)
                // Hide feed mid-drag (e.g., opening console/pause) without firing touchUp
                feed.updateLayout(960f, 640f, bottomClearanceY = 90f, sidebarLeftX = 728f, visible = false)
                assertEquals(0, ownership.activePointerCount, "Hiding feed mid-drag must release TouchPointerOwnership")
                // Re-show feed and verify a fresh drag works cleanly (not deadlocked on stale dragPointer)
                feed.updateLayout(960f, 640f, bottomClearanceY = 90f, sidebarLeftX = 728f, visible = true)
                fireTouchDown(overlayActor, panelX, panelY, pointer = 4)
                assertEquals(1, ownership.activePointerCount)
                feed.cancelActivePresses()
                assertEquals(0, ownership.activePointerCount, "cancelActivePresses mid-drag must release TouchPointerOwnership")
                fireTouchDown(overlayActor, panelX, panelY, pointer = 5)
                fireTouchDragged(overlayActor, panelX, panelY - 44f, pointer = 5)
                fireTouchUp(overlayActor, panelX, panelY - 44f, pointer = 5)
                assertTrue(
                    feedState.historyScrollOffset > offsetBeforeCancel,
                    "Drag after cancel/hide recovery must scroll history cleanly (${feedState.historyScrollOffset} vs $offsetBeforeCancel)",
                )
                assertEquals(0, ownership.activePointerCount)

                // Desktop hides touch history toggle 100%
                touchFlag = false
                feedState.closeHistory()
                feed.updateLayout(960f, 640f, bottomClearanceY = 56f, sidebarLeftX = 728f, visible = true)
                assertFalse(toggleBtn.isVisible)
                assertTrue(feed.drawnActions().isEmpty())

                // 2. Settlement BANNER -> skipBannerToExpanded & B-2 drag-cancel recovery on 8-seat table
                val eightPlayers = (1..8).map { i ->
                    Player("p$i", if (i == 1) PlayerControl.LOCAL else PlayerControl.NONE, teamId = "team$i")
                }
                val eightSpawns = (1..8).map { i ->
                    val col = (i - 1) % 4
                    val row = (i - 1) / 4
                    UnitSpawn("hq$i", "p$i", "c_tank", Position(110.0 + col * 32.0, 210.0 + row * 32.0), 0.0)
                }
                val eightScenario = buildScenario().copy(
                    players = eightPlayers,
                    units = eightSpawns,
                    economyContract = EconomyContract(eightPlayers.associate { it.playerId to 5000L }),
                    combatContract = CombatContract(
                        4009,
                        -1,
                        eightSpawns.mapIndexed { idx, sp -> sp.unitId to (400L + idx) }.toMap(),
                        7000L,
                    ),
                    matchRulesContract = com.rustedwarfare.reforge.core.sim.MatchRulesContract(
                        winMode = com.rustedwarfare.reforge.core.sim.MatchWinMode.ELIMINATION,
                        incomeMultiplier = 1.0f,
                    ),
                )
                SandboxSession(eightScenario, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { eightSession ->
                    eightSession.surrender()
                    repeat(3) { eightSession.tick() }
                    assertNotNull(eightSession.matchOutcome, "Surrender in 8-player match should produce matchOutcome")
                    val settlement = MatchSettlementOverlay(
                        skin = skin,
                        fontsProvider = { null },
                        fallbackFontProvider = { font },
                        onSpectateChosen = {},
                        onRestartMatch = {},
                        onReturnToLobby = {},
                        onConfirmSurrender = {},
                    )
                    stage.addActor(settlement)
                    settlement.updateLayout(960f, 640f, 596f, "TestMap", eightSession)
                    settlement.forcePhaseForAutomation(SettlementOverlayPhase.BANNER, 0.5f)
                    assertEquals(SettlementOverlayPhase.BANNER, settlement.phase)
                    assertTrue(settlement.skipBannerToExpanded())
                    assertEquals(SettlementOverlayPhase.EXPANDED, settlement.phase)

                    // B-2 regression (MatchSettlementOverlay): start touch drag without touchUp, collapse & reopen, verify drag recovers
                    val blocker = settlement.modalBlockerActorForTest()
                    fireTouchDown(blocker, 480f, 240f, pointer = 2)
                    assertTrue(settlement.collapseToSpectate())
                    settlement.reopenExpanded()
                    assertEquals(SettlementOverlayPhase.EXPANDED, settlement.phase)
                    assertEquals(0, settlement.rowScrollIndexForTest)
                    fireTouchDown(blocker, 480f, 220f, pointer = 3)
                    fireTouchDragged(blocker, 480f, 300f, pointer = 3)
                    fireTouchUp(blocker, 480f, 300f, pointer = 3)
                    assertTrue(
                        settlement.rowScrollIndexForTest >= 2,
                        "Settlement drag scroll after collapse/reopen must not deadlock, got ${settlement.rowScrollIndexForTest}",
                    )
                }
                val settlement = MatchSettlementOverlay(
                    skin = skin,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    onSpectateChosen = {},
                    onRestartMatch = {},
                    onReturnToLobby = {},
                    onConfirmSurrender = {},
                )
                stage.addActor(settlement)
                settlement.updateLayout(960f, 640f, 596f, "TestMap", session)
                settlement.forcePhaseForAutomation(SettlementOverlayPhase.BANNER, 0.5f)
                assertEquals(SettlementOverlayPhase.BANNER, settlement.phase)
                assertTrue(settlement.skipBannerToExpanded())
                assertEquals(SettlementOverlayPhase.EXPANDED, settlement.phase)

                // 3. 10-seat spectator bar touch horizontal swipe & dev console toggle button
                val seats = (1..10).map { i ->
                    HudSpectatorSeatRow(
                        slotNumber = i,
                        playerId = "p$i",
                        displayName = "AI $i",
                        teamLabel = if (i <= 5) "A" else "B",
                        colorRgb = 0x33AAFF,
                        creditsText = "$500",
                        incomeText = "+10/s",
                        forcesText = "5",
                        eliminated = false,
                        activePerspective = i == 1,
                    )
                }
                val specSnap = HudSnapshot(
                    creditsText = "$500",
                    incomePerSecond = 10.0,
                    incomeText = "+10/s",
                    typeChips = null,
                    selectionCard = null,
                    cargoSection = null,
                    stockpileSection = null,
                    queueSection = null,
                    showActionsSection = false,
                    menuOpen = false,
                    simPaused = false,
                    activeRate = OfflineRate.NORMAL,
                    language = UiLanguage.ZH,
                    isAllAiSpectator = true,
                    spectatorViewPlayerId = "p1",
                    spectatorSeats = seats,
                )
                var specSelected: String? = "init"
                var consoleToggled = false
                val overlay = InGameHudOverlay(
                    skin = skin,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    unitIconProvider = { null },
                    callbacks = object : InGameHudCallbacks {
                        override fun onToggleMenu() {}
                        override fun onTogglePause() {}
                        override fun onSelectRate(rate: OfflineRate) {}
                        override fun onMenuResume() {}
                        override fun onMenuRestart() {}
                        override fun onMenuBackToStart() {}
                        override fun onMenuSettings() {}
                        override fun onSelectSpectatorPerspective(playerId: String?) { specSelected = playerId }
                        override fun onToggleConsole() { consoleToggled = true }
                    },
                    touchControlsProvider = { true },
                )
                stage.addActor(overlay)
                overlay.update(
                    stageWidth = 800f,
                    stageHeight = 640f,
                    worldWidth = 1000.0,
                    worldHeight = 1000.0,
                    hudSnapshot = specSnap,
                    eventStream = HudEventStream(),
                    externalActionsHeight = 0f,
                    showTouchDebugButton = true,
                    showTouchConsoleButton = true,
                )
                assertTrue(overlay.spectatorBarMaxScrollXForTest > 0f, "10 seats at narrow 800w must enable horizontal touch scroll")
                val consoleAction = overlay.drawnActions().firstOrNull { it.actionId == "sandbox-console-toggle" }
                assertNotNull(consoleAction, "Dev touch mode must expose sandbox-console-toggle on top system bar")
                assertEquals(UiTokens.SYSTEM_BAR_HEIGHT_TOUCH, consoleAction.actor.height)
                val cx = consoleAction.actor.x + consoleAction.actor.width * 0.5f
                val cy = consoleAction.actor.y + consoleAction.actor.height * 0.5f
                fireTouchDown(consoleAction.actor, cx, cy, pointer = 0)
                fireTouchUp(consoleAction.actor, cx, cy, pointer = 0)
                assertTrue(consoleToggled)

                val seat1Actor = overlay.drawnActions().first { it.actionId == "spectator-view-seat:p1" }.actor
                val sx = seat1Actor.x + seat1Actor.width * 0.5f
                val sy = seat1Actor.y + seat1Actor.height * 0.5f
                fireTouchDown(seat1Actor, sx, sy, pointer = 1)
                fireTouchDragged(seat1Actor, sx - 25f, sy, pointer = 1)
                fireTouchDragged(seat1Actor, sx - 180f, sy, pointer = 1)
                fireTouchUp(seat1Actor, sx - 180f, sy, pointer = 1)
                assertTrue(overlay.spectatorBarScrollXForTest > 100f)
                assertEquals("init", specSelected, "Swiping spectator bar must not trigger seat click")

                // B-1 regression: partially clipped spectator seat crossing left/right bar edge must never steal hits outside bar clip rect
                overlay.setSpectatorBarScrollXForTest(20f)
                val barRect = overlay.spectatorPerspectiveBarRectForTest
                val spectatorActors = overlay.drawnActions()
                    .filter { it.actionId == "spectator-view-all" || it.actionId.startsWith("spectator-view-seat:") }
                    .map { it.actor }
                    .toSet()
                val leftOutsideHit = overlay.hit(barRect.x - 4f, barRect.y + barRect.height * 0.5f, true)
                assertFalse(
                    leftOutsideHit in spectatorActors,
                    "Clipped spectator button protruding left of barRect must never steal hits outside clip rect",
                )
                val rightOutsideHit = overlay.hit(barRect.x + barRect.width + 4f, barRect.y + barRect.height * 0.5f, true)
                assertFalse(
                    rightOutsideHit in spectatorActors,
                    "Clipped spectator button protruding right of barRect must never steal hits into sidebar",
                )
                consoleToggled = false
                val consoleHit = overlay.hit(cx, cy, true)
                assertEquals(consoleAction.actor, consoleHit, "Clicking btnConsole must hit btnConsole even when spectator bar is scrolled")
                fireTouchDown(consoleHit!!, cx, cy, pointer = 0)
                fireTouchUp(consoleHit, cx, cy, pointer = 0)
                assertTrue(consoleToggled)
                assertEquals("init", specSelected)

                // 4. HudDebugOverlay `[H]` hotspots touch toggle with 28 ref hit height
                var hotspotsToggled = false
                val debugOverlay = HudDebugOverlay(
                    skin = skin,
                    touchControlsProvider = { true },
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    onToggleBoxes = {},
                    onToggleRoutes = {},
                    onToggleDetails = {},
                    onToggleGrid = {},
                    onToggleHotspots = { hotspotsToggled = true },
                )
                stage.addActor(debugOverlay)
                val dbgSnap = HudDebugProjection.project(
                    session = session,
                    projection = null,
                    state = HudDebugLayerState(enabled = true),
                    metrics = HudDebugFrameMetrics(60, 16f, 16f, 1, 1.0, 0, "map", null),
                    stageWidth = 960f,
                    touchControls = true,
                )
                assertTrue(dbgSnap.leftLines[7].contains("[H] hotspots off"))
                debugOverlay.update(960f, 640f, 596f, dbgSnap)
                val hotspotAction = debugOverlay.drawnActions().firstOrNull { it.actionId == "debug-sublayer-hotspots" }
                assertNotNull(hotspotAction)
                assertEquals(UiTokens.DEBUG_SUBLAYER_ROW_H_TOUCH, hotspotAction.actor.height)
                val hx = hotspotAction.actor.x + hotspotAction.actor.width * 0.5f
                val hy = hotspotAction.actor.y + hotspotAction.actor.height * 0.5f
                fireTouchDown(hotspotAction.actor, hx, hy, pointer = 2)
                fireTouchUp(hotspotAction.actor, hx, hy, pointer = 2)
                assertTrue(hotspotsToggled)

                // 5. Zero-penetration BACK key unwind across BANNER, commandConsoleOpen, target mode, idle
                val proj = MapProjection(
                session.debugMap.widthTiles * session.debugMap.tileWidth.toDouble(),
                session.debugMap.heightTiles * session.debugMap.tileHeight.toDouble(),
                MapArea(0.0, 0.0, 960.0, 640.0),
            )
                val mapInput = makeTouchInput(session, proj, ownership)
                var consoleOpen = true
                var menuOpen = false
                var outGameBackCalled = false
                val actionPanel = HudActionPanel(
                    skin = skin,
                    stage = stage,
                    touchControlsProvider = { true },
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    unitIconProvider = { null },
                    commandIconProvider = { null },
                    onCommonCommand = {},
                    onExclusiveAction = { _: HudActionKeyModel, _: Boolean -> },
                    onDisabledFlash = {},
                    onSelectSlot = {},
                )
                val noopSoundFactory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = 1L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val host = object : InGameShortcutHost {
                    override val touchControls: Boolean = true
                    override val isAndroidPlatform: Boolean = true
                    override val development: Boolean = true
                    override val actorsInitialized: Boolean = true
                    override val stage: Stage = stage
                    override val session: SandboxSession = session
                    override val graphics: SandboxGraphics? = null
                    override val stepClock: OfflineStepClock = OfflineStepClock()
                    override val hudMenuOpen: Boolean get() = menuOpen
                    override val inMatchSettingsOpen: Boolean = false
                    override val commandConsoleOpen: Boolean get() = consoleOpen
                    override val debugLayerState: HudDebugLayerState = HudDebugLayerState()
                    override val messageStreamState: MatchMessageStreamState = feedState
                    override val uiAudio: ClientUiAudioRouter = ClientUiAudioRouter(
                        soundFactory = noopSoundFactory,
                        effectiveVolumeProvider = { 0f },
                    )
                    override val hudActionPanel: HudActionPanel = actionPanel
                    override val messageFeedOverlay: MatchMessageFeedOverlay = feed
                    override val settlementOverlay: MatchSettlementOverlay = settlement
                    override val minimapActor: Actor = Actor()
                    override val mapInput: SandboxInput = mapInput
                    override val commandField: TextField = TextField("", skin)
                    override fun cameraJoystickActive(paused: Boolean): Boolean = false
                    override fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int?) {}
                    override fun toggleDebugLayer(generation: Long) {}
                    override fun toggleDebugSubLayer(layer: String, generation: Long) {}
                    override fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean) { consoleOpen = true }
                    override fun closeCommandConsole(generation: Long) { consoleOpen = false }
                    override fun submitCommandConsoleLine() {}
                    override fun togglePauseInternal(generation: Long) {}
                    override fun setHudMenuOpen(open: Boolean) { menuOpen = open }
                    override fun resumeFromPause(generation: Long) {}
                    override fun cancelInput(generation: Long) {}
                    override fun closeOutGameDropdowns(): Boolean = false
                    override fun hasActiveShellModal(): Boolean = false
                    override fun closeShellModal() {}
                    override fun closeInMatchSettings() {}
                    override fun notifyHudDirty() {}
                }
                val router = InGameShortcutRouter(host)
                val proc = router.createPreStageInputProcessor(
                    viewport = ScreenViewport(),
                    battlefieldWidthProvider = { 960f },
                    battlefieldHeightProvider = { 640f },
                    isHostPaused = { false },
                    isHostLoading = { false },
                    activeGenerationProvider = { 1L },
                    onOutGameEscapeOrBack = { outGameBackCalled = true; true },
                    onOutGameKeyDown = { false },
                )

                assertTrue(proc.keyDown(Input.Keys.BACK))
                assertFalse(consoleOpen)
                assertFalse(menuOpen)
                assertFalse(outGameBackCalled)

                settlement.forcePhaseForAutomation(SettlementOverlayPhase.BANNER, 0.4f)
                assertTrue(proc.keyDown(Input.Keys.BACK))
                assertEquals(SettlementOverlayPhase.EXPANDED, settlement.phase)
                assertFalse(outGameBackCalled)

                assertTrue(proc.keyDown(Input.Keys.BACK))
                assertEquals(SettlementOverlayPhase.COLLAPSED, settlement.phase)

                settlement.reset()
                assertTrue(mapInput.beginBlueprintRebuild())
                assertTrue(proc.keyDown(Input.Keys.BACK))
                assertFalse(mapInput.hasActiveTargetState)
                assertFalse(menuOpen)

                assertTrue(proc.keyDown(Input.Keys.BACK))
                assertTrue(menuOpen)
                assertFalse(outGameBackCalled)

                assertTrue(proc.keyDown(Input.Keys.BACK))
                assertFalse(menuOpen)
                assertFalse(outGameBackCalled)
            }
        }
    }

    @Test
    fun specSection12TouchHitTargetsDesktopPreservationAndBottomLeftZeroOverlap() {
        val sampleChips = HudTypeChipsSection(
            chips = listOf(
                HudTypeChipModel("tank", 4, isPrimary = true, displayName = "坦克"),
                HudTypeChipModel("builder", 2, isPrimary = false, displayName = "工兵"),
            ),
            overflowCount = 0,
        )
        val sampleCard = HudSelectionCardModel(
            unitId = "fac1",
            typeId = "landFactory",
            displayName = "陆军工厂",
            countText = "×1",
            subtitleText = null,
            subtitleIsWarning = false,
            subtitleIsIncome = false,
            isEnemyOrNeutral = false,
            ownerStripeRgb = null,
            statBars = listOf(HudStatBar("hp", "1200", "/1200", 1f, HudStatStyle.NORMAL)),
        )
        val sampleQueue = HudQueueSection(
            kind = HudQueueKind.PRODUCTION,
            labelKey = "queue",
            slots = List(5) { idx -> HudQueueSlot(typeId = "tank", count = idx + 1, progress = if (idx == 0) 0.5f else null) },
            progressPercent = 50,
        )
        val snap = HudSnapshot(
            creditsText = "$2,400",
            incomePerSecond = 24.0,
            incomeText = "+24/s",
            typeChips = sampleChips,
            selectionCard = sampleCard,
            cargoSection = null,
            stockpileSection = null,
            queueSection = sampleQueue,
            showActionsSection = true,
            menuOpen = false,
            simPaused = false,
            activeRate = OfflineRate.NORMAL,
            language = UiLanguage.ZH,
            hasAliveBuilder = true,
        )

        // 1. Touch STANDARD mode unifies to exact PC right-rail dimensions (`UI-P006-008`), keeping touch system bar height & clear button
        val touchLayout = HudOverlayLayoutEngine.computeLayout(1280f, 720f, 160f, snap, 180f, touchControls = true)
        assertEquals(36f, touchLayout.systemBarRect.height)
        assertEquals(38f, touchLayout.creditsRect.height)
        assertEquals(24f, UiTokens.globalBuildButtonSize(true))
        assertEquals(36f, UiTokens.TOUCH_CLEAR_BTN_SIZE)
        val touchChipRects = HudOverlayLayoutEngine.computeTypeChipRects(touchLayout.typeChipsRect!!, sampleChips, touchControls = true)
        assertTrue(touchChipRects.all { it.height == 26f })
        val touchQueueRects = HudOverlayLayoutEngine.computeQueueSlotRects(touchLayout.queueRect!!, UiLanguage.ZH, 5, touchControls = true)
        assertEquals(5, touchQueueRects.size)
        for (r in touchQueueRects) {
            assertEquals(24f, r.width, "Unified STANDARD single-row queue slot must be 24 ref wide")
            assertEquals(24f, r.height, "Unified STANDARD single-row queue slot must be 24 ref tall")
            assertTrue(r.x >= touchLayout.sidebarLeft && r.x + r.width <= touchLayout.sidebarLeft + touchLayout.sidebarWidth, "Queue slot must stay inside sidebar")
        }

        // 2. Desktop mode preserves exact original dimensions
        val pcLayout = HudOverlayLayoutEngine.computeLayout(960f, 640f, 148f, snap, 180f, touchControls = false)
        assertEquals(28f, pcLayout.systemBarRect.height)
        assertEquals(38f, pcLayout.creditsRect.height)
        assertEquals(24f, UiTokens.globalBuildButtonSize(false))
        val pcChipRects = HudOverlayLayoutEngine.computeTypeChipRects(pcLayout.typeChipsRect!!, sampleChips, touchControls = false)
        assertTrue(pcChipRects.all { it.height == 26f })
        val pcQueueRects = HudOverlayLayoutEngine.computeQueueSlotRects(pcLayout.queueRect!!, UiLanguage.ZH, 5, touchControls = false)
        assertTrue(pcQueueRects.all { it.width == 24f && it.height == 24f })

        // 3. Bottom-left anti-overlap geometry check (joystick ON and OFF + groups + hint pill + classic slider + capsules + message feed)
        withHeadlessGdx {
            val skin = makeHeadlessSkin()
            val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
            val ownership = TouchPointerOwnership()
            val classicSettings = UserSettings(
                touchControlPreset = TouchControlPreset.CLASSIC,
                touchZoomSliderEnabled = true,
                touchSingleFingerDragMode = TouchSingleDragMode.PAN,
            )
            val gestures = TouchBattlefieldGestureController(ownership, settingsProvider = { classicSettings })
            val leftControls = TouchHudLeftControls(
                skin = skin,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                themeProvider = { UiTheme.DEFAULT },
                touchOwnership = ownership,
                gesturesProvider = { gestures },
                projectionProvider = { null },
                cameraTakeover = {},
                onStateMutated = {},
            )
            leftControls.update(
                visible = true,
                touchControls = true,
                stageWidth = 1280f,
                stageHeight = 720f,
                sysBarBottomY = 676f,
                debugBottomY = null,
                joystickActive = false,
                groupBarVisible = true,
                hasControllableSelection = true,
                hasActiveTargetState = false,
                settings = classicSettings,
                language = UiLanguage.ZH,
            )
            // §13.5: resting hold-hint pill above group bar was moved to bottom-center; group bar occupies pure 50 ref height (`8..58`).
            val groupBarOnly = Rectangle(UiTokens.SCREEN_MARGIN, UiTokens.SCREEN_MARGIN, 320f, 50f)
            val leftRectsOff = leftControls.drawnActions().map { Rectangle(it.actor.x, it.actor.y, it.actor.width, it.actor.height) }
            assertTrue(leftRectsOff.isNotEmpty())
            for (r in leftRectsOff) {
                assertFalse(r.overlaps(groupBarOnly), "Left control $r must not overlap group bar $groupBarOnly")
            }
            val feedClearLeft = (leftControls.occupiedRightX ?: 4f) + 8f
            val feedRectOff = Rectangle(feedClearLeft, 66f, 360f, 132f)
            assertFalse(feedRectOff.overlaps(groupBarOnly), "Message feed must sit cleanly above group bar")
            for (r in leftRectsOff) {
                assertFalse(r.overlaps(feedRectOff), "Message feed $feedRectOff must not overlap left control $r")
            }

            leftControls.update(
                visible = true,
                touchControls = true,
                stageWidth = 1280f,
                stageHeight = 720f,
                sysBarBottomY = 676f,
                debugBottomY = null,
                joystickActive = true,
                groupBarVisible = true,
                hasControllableSelection = true,
                hasActiveTargetState = false,
                settings = classicSettings,
                language = UiLanguage.ZH,
            )
            val joystickRect = Rectangle(34f, 78f, 112f, 112f)
            val groupWithJoy = Rectangle(HudControlGroupBar.TOUCH_LEFT_WITH_JOYSTICK, UiTokens.SCREEN_MARGIN, 320f, 50f + 4f + 20f)
            assertFalse(joystickRect.overlaps(groupWithJoy))
            val leftRectsOn = leftControls.drawnActions().map { Rectangle(it.actor.x, it.actor.y, it.actor.width, it.actor.height) }
            val feedRectOn = Rectangle((leftControls.occupiedRightX ?: 4f) + 8f, 196f, 360f, 132f)
            for (r in leftRectsOn) {
                assertFalse(r.overlaps(joystickRect), "Left control $r must not overlap joystick $joystickRect")
                assertFalse(r.overlaps(groupWithJoy), "Left control $r must not overlap groups $groupWithJoy")
                assertFalse(r.overlaps(feedRectOn), "Left control $r must not overlap message feed $feedRectOn")
            }
            assertFalse(feedRectOn.overlaps(joystickRect), "Message feed must sit cleanly above joystick")
        }
    }
}
