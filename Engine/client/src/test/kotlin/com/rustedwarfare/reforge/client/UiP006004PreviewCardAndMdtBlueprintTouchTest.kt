package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * UI-P006-004 regression suite covering:
 * - Touch action preview card `- xx +` symmetric multi-factory production & cancel, short-funds early stop,
 *   zero-queue disabled `-`, two-tier long-press auto-repeat (>0.35s @ 140ms, >1.20s @ 80ms) with strict
 *   release/cancel stop safety, re-tap original key `+1`, and same-type multi-select upgrade & cancel-upgrade.
 * - MDT 4 blueprint tools full touch flow: global build panel 3 top tools (`复制区域`/`快速重建`/`撤蓝图`),
 *   single-finger area-copy drag -> two-stage composite stamp paste, single-finger tap/drag rebuild +
 *   top-card `重建视口全部`, single-finger tap/drag blueprint erase (completed buildings safe), and
 *   clickable top-card `目标：高阶 ↔ 目标：纯T1` tier toggle chip.
 * - Complete removal of mouse/keyboard wording across all 14 target modes in touch ZH & EN, plus
 *   100% hiding of touch preview controls & top interactive chips in `FORCE_DESKTOP`.
 */
class UiP006004PreviewCardAndMdtBlueprintTouchTest {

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

    private fun buildRichTouchScenario(p1Credits: Long = 20_000L): Scenario {
        val pack = loadPhaseSevenPack()
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: fixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        val spawns = listOf(
            // 2 identical land factories on verified flat land (cols 4..10, rows 4..7)
            UnitSpawn("fac1", "p1", "landFactory", Position(100.0, 100.0), 0.0),
            UnitSpawn("fac2", "p1", "landFactory", Position(180.0, 100.0), 0.0),
            // 2 identical upgradeable turrets on verified flat land
            UnitSpawn("tur1", "p1", "c_turret_t1", Position(100.0, 200.0), 0.0),
            UnitSpawn("tur2", "p1", "c_turret_t1", Position(160.0, 200.0), 0.0),
            // 1 T2 turret for tier-toggle copy/pipette verification
            UnitSpawn("turT2", "p1", "c_turret_t2_gun", Position(220.0, 200.0), 0.0),
            // 1 builder on verified flat land
            UnitSpawn("b1", "p1", "builder", Position(120.0, 280.0), 0.0),
            // Enemy unit far away so match stays live
            UnitSpawn("e1", "p2", "c_tank", Position(540.0, 360.0), 180.0),
        )
        return base.copy(
            scenarioId = "ui-p006-004-preview-mdt",
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = spawns,
            economyContract = EconomyContract(mapOf("p1" to p1Credits, "p2" to 20_000L)),
            combatContract = CombatContract(
                4004,
                -1,
                spawns.mapIndexed { idx, sp -> sp.unitId to (300L + idx) }.toMap(),
                7000L,
            ),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(pack.units),
        )
    }

    private fun makeHeadlessSkin(): Skin = object : Skin() {
        override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
    }.apply {
        add("white", TextureRegion(), TextureRegion::class.java)
        add("white", BaseDrawable(), Drawable::class.java)
    }

    private fun makeHeadlessStage(): Stage = withHeadlessGdx {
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
            setWorldSize(960f, 640f)
            setScreenBounds(0, 0, 960, 640)
        }
        Stage(vp, HeadlessNoOpBatch())
    }

    private fun fireTouch(
        actor: Actor,
        type: InputEvent.Type,
        localX: Float = actor.width * 0.5f,
        localY: Float = actor.height * 0.5f,
        pointer: Int = 0,
        cancelFocus: Boolean = false,
    ): Boolean {
        val stagePt = actor.localToStageCoordinates(com.badlogic.gdx.math.Vector2(localX, localY))
        val ev = InputEvent().apply {
            this.type = type
            this.stageX = stagePt.x
            this.stageY = stagePt.y
            this.pointer = pointer
            this.button = Input.Buttons.LEFT
            this.target = actor
            this.listenerActor = actor
            this.touchFocus = cancelFocus
            this.bubbles = false
        }
        actor.fire(ev)
        return ev.isHandled
    }

    private fun totalFactoryQueued(session: SandboxSession, typeId: String): Int =
        session.observation.factoryQueues
            .filter { it.factoryId in session.selectedIds }
            .sumOf { q -> q.items.count { it.typeId == typeId } }

    private fun worldToScreen(proj: MapProjection, pos: Position): Pair<Int, Int> {
        val uiX = proj.x(pos.x).toDouble()
        val uiY = proj.y(pos.y).toDouble()
        return uiX.toInt() to (640.0 - uiY).toInt()
    }

    @Test
    fun `touch preview card stepper multi-factory add cancel short-funds two-tier hold repeat and upgrade cancel`() {
        val scenario = buildRichTouchScenario(p1Credits = 20_000L)
        SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val stage = makeHeadlessStage()
            val skin = makeHeadlessSkin()
            val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
            val ownership = TouchPointerOwnership()
            val events = HudEventStream()
            var touchMode = true
            lateinit var panel: HudActionPanel

            fun syncPanel() {
                withHeadlessGdx {
                    val snap = HudActionProjection.projectActionList(
                        session = session,
                        touchControls = touchMode,
                        language = UiLanguage.ZH,
                    )
                    panel.update(
                        stageWidth = 960f,
                        stageHeight = 640f,
                        sidebarLeft = 720f,
                        actionsTopY = 480f,
                        sidebarWidth = 240f,
                        actionsMaxHeight = 460f,
                        actionSnapshot = snap,
                        targetModeCard = null,
                        primaryUnitId = session.selectedId,
                        language = UiLanguage.ZH,
                        selectionToken = listOf(session.selectionRevision, session.selectedIds, session.selectedId),
                    )
                }
            }

            panel = withHeadlessGdx {
                HudActionPanel(
                    skin = skin,
                    stage = stage,
                    touchControlsProvider = { touchMode },
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    unitIconProvider = { null },
                    commandIconProvider = { null },
                    onCommonCommand = { cmd -> HudCommandDispatcher.dispatchCommonCommand(session, null, events, cmd) },
                    onExclusiveAction = { key, cancel ->
                        HudCommandDispatcher.dispatchExclusiveAction(session, null, events, key, cancel)
                        syncPanel()
                    },
                    onDisabledFlash = { key ->
                        if (key.state == HudActionKeyState.SHORT_FUNDS) events.pushWarning(UiStrings.get("noFunds"))
                    },
                    activeGuard = { session.isOpen },
                    onSyncBeforeRelease = { syncPanel() },
                    touchOwnership = ownership,
                )
            }

            // 1. Multi-select 2 identical land factories (`fac1`, `fac2`)
            session.selectBox(Position(60.0, 60.0), Position(220.0, 140.0), SelectionMode.REPLACE)
            assertEquals(setOf("fac1", "fac2"), session.selectedIds)
            syncPanel()

            // First tap on `produce:c_tank` opens `- xx +` preview card WITHOUT queuing yet
            val tankKeyActor = assertNotNull(panel.exclusiveKeyActorForTest("produce:c_tank"))
            fireTouch(tankKeyActor, InputEvent.Type.touchDown)
            fireTouch(tankKeyActor, InputEvent.Type.touchUp)
            assertTrue(panel.hasTouchPreview, "First tap on production key must open touch preview card")
            assertEquals(0, totalFactoryQueued(session, "c_tank"), "First tap must only preview, not queue")

            // Verify `-` and `+` hit targets meet Spec §12.1 (`height >= 44`, `width >= 52`)
            val minusBtn = panel.previewMinusActorForTest()
            val plusBtn = panel.previewPlusActorForTest()
            assertTrue(minusBtn.isVisible && plusBtn.isVisible)
            assertTrue(minusBtn.height >= 44f && minusBtn.width >= 52f, "Minus button must be >=52x44, got ${minusBtn.width}x${minusBtn.height}")
            assertTrue(plusBtn.height >= 44f && plusBtn.width >= 52f, "Plus button must be >=52x44, got ${plusBtn.width}x${plusBtn.height}")

            // When queue count == 0, `-` is disabled in drawnActions and tapping it is a safe no-op
            assertFalse(panel.drawnActions().single { it.actionId == "touch-preview-minus" }.enabled)
            fireTouch(minusBtn, InputEvent.Type.touchDown)
            fireTouch(minusBtn, InputEvent.Type.touchUp)
            assertEquals(0, totalFactoryQueued(session, "c_tank"))

            // 2. Tap `+` -> queues 1 tank on EACH of the 2 factories (total = 2)
            fireTouch(plusBtn, InputEvent.Type.touchDown)
            fireTouch(plusBtn, InputEvent.Type.touchUp)
            assertEquals(2, totalFactoryQueued(session, "c_tank"), "Tap '+' must queue 1 on each selected factory")
            assertTrue(panel.drawnActions().single { it.actionId == "touch-preview-minus" }.enabled)

            // 3. Re-tap original right-side action key -> still equivalent to `+1` across all factories (total = 4)
            fireTouch(tankKeyActor, InputEvent.Type.touchDown)
            fireTouch(tankKeyActor, InputEvent.Type.touchUp)
            assertEquals(4, totalFactoryQueued(session, "c_tank"), "Re-tapping previewed action key must queue +1")

            // 4. Tap `-` -> cancels 1 tank from EACH selected factory (total = 2)
            fireTouch(minusBtn, InputEvent.Type.touchDown)
            fireTouch(minusBtn, InputEvent.Type.touchUp)
            assertEquals(2, totalFactoryQueued(session, "c_tank"), "Tap '-' must cancel 1 from each selected factory")

            // 5. Long-press `+` two-tier acceleration (>0.35s @ 140ms, >1.20s @ 80ms) + release stops immediately!
            fireTouch(plusBtn, InputEvent.Type.touchDown, pointer = 1)
            assertEquals(4, totalFactoryQueued(session, "c_tank"), "Initial touchDown fires once immediately (+2)")
            assertTrue(panel.isPreviewRepeatActiveForTest())
            // 0.30s < 0.35s -> no auto-repeat yet
            panel.tickEffects(0.30f)
            assertEquals(4, totalFactoryQueued(session, "c_tank"), "Before 0.35s hold threshold must not auto-repeat")
            // Advance 0.33s (total 0.63s -> 0.28s past 0.35s -> exactly 2 slow repeats at 140ms -> +4 -> total 8)
            panel.tickEffects(0.33f)
            assertEquals(8, totalFactoryQueued(session, "c_tank"), "0.35s..1.2s tier must repeat at 140ms interval")
            // Advance 0.85s (total 1.48s -> enters fast 80ms tier after 1.2s -> multiple additional repeats!)
            val beforeFast = totalFactoryQueued(session, "c_tank")
            panel.tickEffects(0.85f)
            val afterFast = totalFactoryQueued(session, "c_tank")
            assertTrue(afterFast >= beforeFast + 12, "After 1.2s hold must accelerate to 80ms interval (before=$beforeFast, after=$afterFast)")

            // Release finger -> auto-repeat MUST stop immediately (subsequent tickEffects must add 0!)
            fireTouch(plusBtn, InputEvent.Type.touchUp, pointer = 1)
            assertFalse(panel.isPreviewRepeatActiveForTest(), "Releasing '+' must stop auto-repeat immediately")
            assertEquals(0, ownership.activePointerCount)
            val afterRelease = totalFactoryQueued(session, "c_tank")
            panel.tickEffects(2.0f)
            assertEquals(afterRelease, totalFactoryQueued(session, "c_tank"), "No phantom auto-repeat after touchUp")

            // Long-press `-` with touchCancelled / cancelActivePresses stops safely
            fireTouch(minusBtn, InputEvent.Type.touchDown, pointer = 2)
            panel.tickEffects(0.50f)
            val beforeCancel = totalFactoryQueued(session, "c_tank")
            assertTrue(beforeCancel < afterRelease, "Holding '-' must auto-repeat cancel")
            panel.cancelActivePresses(clearPreview = false)
            assertFalse(panel.isPreviewRepeatActiveForTest(), "cancelActivePresses must stop '-' auto-repeat")
            panel.tickEffects(2.0f)
            assertEquals(beforeCancel, totalFactoryQueued(session, "c_tank"))

            // 6. Multi-select 2 identical upgradeable turrets (`tur1`, `tur2`): Execute Upgrade & Cancel Upgrade
            session.selectBox(Position(80.0, 180.0), Position(180.0, 220.0), SelectionMode.REPLACE)
            assertEquals(setOf("tur1", "tur2"), session.selectedIds)
            syncPanel()
            val upgKeyModel = HudActionProjection.projectActionList(session, touchControls = true, language = UiLanguage.ZH)
                .exclusiveKeys.first { it.id.startsWith("upgrade:") }
            val upgKeyActor = assertNotNull(panel.exclusiveKeyActorForTest(upgKeyModel.id))
            fireTouch(upgKeyActor, InputEvent.Type.touchDown)
            fireTouch(upgKeyActor, InputEvent.Type.touchUp)
            assertTrue(panel.hasTouchPreview)
            assertTrue(panel.previewUpgradeExecActorForTest().isVisible, "Unstarted upgrade must show Execute Upgrade button")
            assertFalse(panel.previewUpgradeCancelActorForTest().isVisible, "Unstarted upgrade must hide Cancel Upgrade button")

            // Tap Execute Upgrade -> upgrades BOTH selected turrets simultaneously
            fireTouch(panel.previewUpgradeExecActorForTest(), InputEvent.Type.touchDown)
            fireTouch(panel.previewUpgradeExecActorForTest(), InputEvent.Type.touchUp)
            val upgradingCount = session.observation.upgradeQueues.count { it.unitId in setOf("tur1", "tur2") && it.items.isNotEmpty() }
            assertEquals(2, upgradingCount, "Execute Upgrade must start upgrade on all selected same-type turrets")

            // Preview card switches to Cancel Upgrade -> tapping it cancels BOTH turrets simultaneously!
            assertTrue(panel.previewUpgradeCancelActorForTest().isVisible, "In-progress upgrade must show Cancel Upgrade button")
            fireTouch(panel.previewUpgradeCancelActorForTest(), InputEvent.Type.touchDown)
            fireTouch(panel.previewUpgradeCancelActorForTest(), InputEvent.Type.touchUp)
            val remainingUpgrading = session.observation.upgradeQueues.count { it.unitId in setOf("tur1", "tur2") && it.items.isNotEmpty() }
            assertEquals(0, remainingUpgrading, "Cancel Upgrade must cancel all selected same-type upgrading turrets")
        }

        // 7. Short-funds early-stop check on multi-factory `+` (enough for 1 tank, not 2)
        val tightScenario = buildRichTouchScenario(p1Credits = 450L)
        SandboxSession(tightScenario, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            session.selectBox(Position(60.0, 60.0), Position(220.0, 140.0), SelectionMode.REPLACE)
            val events = HudEventStream()
            val tankKey = HudActionProjection.projectActionList(session, touchControls = true, language = UiLanguage.ZH)
                .exclusiveKeys.first { it.id == "produce:c_tank" }
            HudCommandDispatcher.dispatchExclusiveAction(session, null, events, tankKey, cancel = false)
            assertEquals(1, totalFactoryQueued(session, "c_tank"), "Tight funds must queue 1 factory and stop early")
            assertTrue(session.lastProductionPartialShortFunds)
            assertEquals(1, events.visibleNotices().size, "Tight funds must push exactly one short-funds warning")
        }
    }

    @Test
    fun `MDT blueprint 3 tools single-finger copy-paste rebuild viewport and cancel-area with interactive top card`() {
        val scenario = buildRichTouchScenario(p1Credits = 20_000L)
        SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            val ownership = TouchPointerOwnership()
            val input = SandboxInput(
                session = { session },
                projection = { proj },
                uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControls = true,
                touchOwnership = ownership,
            )

            // 1. Open global build panel in touch mode -> top 3 pinned MDT tools (`复制区域`/`快速重建`/`撤蓝图`)
            assertTrue(input.toggleGlobalBuildPanel())
            val openSnap = HudActionProjection.projectActionList(
                session = session,
                touchControls = true,
                language = UiLanguage.ZH,
                globalBuildPanelOpen = input.globalBuildPanelOpen,
                blueprintCopyMode = input.blueprintCopyMode,
                blueprintRebuildMode = input.blueprintRebuildMode,
                blueprintCancelAreaMode = input.blueprintCancelAreaMode,
            )
            assertTrue(openSnap.showCommonBar)
            assertEquals(
                listOf("blueprint-copy-area", "blueprint-rebuild", "blueprint-cancel-area"),
                openSnap.commonCommands.map { it.id },
                "Touch global build panel must expose 3 top MDT tool buttons",
            )

            // 2. Click `复制区域` -> bottom-right shows ONLY `×`, single-finger drag copies turrets -> seamless stamp paste!
            HudCommandDispatcher.dispatchCommonCommand(session, input, null, "blueprint-copy-area")
            assertTrue(input.blueprintCopyMode)
            assertTrue(input.showTouchPlacementBar)
            assertFalse(input.touchPlacementSupportsConfirm, "Copy area mode must show cancel-only bottom-right bar")

            // Single-finger drag over `tur2` (160, 200) and `turT2` (220, 200)
            val (c1x, c1y) = worldToScreen(proj, Position(140.0, 180.0))
            val (c2x, c2y) = worldToScreen(proj, Position(240.0, 220.0))
            assertTrue(input.touchDown(c1x, c1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(c2x, c2y, 0))
            assertTrue(input.touchUp(c2x, c2y, 0, Input.Buttons.LEFT))
            assertTrue(input.blueprintStampMode, "Lifting copy-area drag must enter two-stage composite BlueprintStampPaste")
            assertTrue(input.isTouchPlacementMode && input.touchPlacementSupportsConfirm && input.touchPlacementSupportsContinue)

            // Wire real HudActionPanel to click top-card `目标：高阶 ↔ 目标：纯T1` chip!
            val stage = makeHeadlessStage()
            val skin = makeHeadlessSkin()
            val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
            val panel = withHeadlessGdx {
                HudActionPanel(
                    skin = skin,
                    stage = stage,
                    touchControls = true,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    unitIconProvider = { null },
                    commandIconProvider = { null },
                    onCommonCommand = {},
                    onExclusiveAction = { _, _ -> },
                    onDisabledFlash = {},
                    touchOwnership = ownership,
                    onToggleBlueprintTier = { input.toggleBlueprintForceBaseTier() },
                    onRebuildViewportRuins = { input.rebuildVisibleViewportRuins(forceBaseTier = input.blueprintForceBaseTier) },
                )
            }

            fun syncTopCard(): HudTargetModeCardModel {
                val card = checkNotNull(
                    HudActionProjection.projectTargetModeCard(
                        session = session,
                        constructionTypeId = input.constructionTypeId,
                        constructionPreview = input.constructionPreview,
                        reclaimMode = false,
                        repairMode = false,
                        patrolMode = false,
                        patrolPointCount = 0,
                        groundActionName = null,
                        groundActionPreview = null,
                        sandboxPick = null,
                        touchControls = true,
                        language = UiLanguage.ZH,
                        globalBlueprintDesiredTypeId = input.globalBlueprintDesiredTypeId,
                        blueprintForceBaseTier = input.blueprintForceBaseTier,
                        blueprintCopyMode = input.blueprintCopyMode,
                        blueprintStampPreview = input.blueprintStampPreview,
                        blueprintRebuildMode = input.blueprintRebuildMode,
                        blueprintCancelAreaMode = input.blueprintCancelAreaMode,
                    ),
                )
                withHeadlessGdx {
                    panel.update(960f, 640f, 720f, 480f, 240f, 460f, null, card, null, UiLanguage.ZH)
                }
                return card
            }

            val pasteCardBefore = syncTopCard()
            assertEquals("目标：高阶", pasteCardBefore.blueprintTierActionLabel)
            assertTrue(panel.targetTierToggleActorForTest().isVisible)
            fireTouch(panel.targetTierToggleActorForTest(), InputEvent.Type.touchDown)
            fireTouch(panel.targetTierToggleActorForTest(), InputEvent.Type.touchUp)
            assertTrue(input.blueprintForceBaseTier, "Clicking top card tier chip must toggle forceBaseTier to T1-only")
            val pasteCardAfter = syncTopCard()
            assertEquals("目标：纯T1", pasteCardAfter.blueprintTierActionLabel)

            // Position composite stamp on verified open land (400, 280) and confirm with `✓` -> all placed as T1!
            input.touchPlacement.setStagedWorldForTest(Position(400.0, 280.0))
            assertTrue(input.confirmTouchPlacement(keepMode = false))
            assertEquals(2, session.observation.constructionBlueprints.size)
            assertTrue(
                session.observation.constructionBlueprints.all { it.desiredTypeId == "c_turret_t1" },
                "With T1-only toggled ON, pasted T2 turret must downgrade to base T1: ${session.observation.constructionBlueprints.map { it.desiredTypeId }}",
            )

            // 3. Cancel-Area (`撤蓝图`): single-finger drag deletes blueprints while completed buildings stay 100% safe!
            val liveBuildingsBefore = session.observation.units.count { it.alive && session.isBuilding(it.typeId) }
            assertTrue(input.beginBlueprintCancelArea())
            assertTrue(input.showTouchPlacementBar && !input.touchPlacementSupportsConfirm)
            val (e1x, e1y) = worldToScreen(proj, Position(330.0, 220.0))
            val (e2x, e2y) = worldToScreen(proj, Position(470.0, 340.0))
            assertTrue(input.touchDown(e1x, e1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(e2x, e2y, 0))
            assertTrue(input.touchUp(e2x, e2y, 0, Input.Buttons.LEFT))
            assertEquals(0, session.observation.constructionBlueprints.size, "Cancel-area drag must remove pending blueprints")
            assertEquals(
                liveBuildingsBefore,
                session.observation.units.count { it.alive && session.isBuilding(it.typeId) },
                "Cancel-area must NEVER touch completed buildings",
            )
            assertTrue(input.cancelTouchPlacement(), "Bottom-right '×' must exit cancel-area mode")
            assertFalse(input.blueprintCancelAreaMode)

            // 4. Quick Rebuild (`快速重建`): spawn hostile tank near isolated `turT2` to record real ruin -> top-card `重建视口全部`!
            val rebuildScenario = buildRichTouchScenario(p1Credits = 20_000L).let { base ->
                val rSpawns = listOf(
                    UnitSpawn("b1", "p1", "builder", Position(100.0, 100.0), 0.0),
                    UnitSpawn("turT2", "p1", "c_turret_t2_gun", Position(420.0, 280.0), 0.0),
                    UnitSpawn("e1", "p2", "c_tank", Position(480.0, 280.0), 180.0),
                    UnitSpawn("e2", "p2", "c_tank", Position(480.0, 320.0), 180.0),
                )
                base.copy(
                    scenarioId = "ui-p006-004-rebuild-ruin",
                    units = rSpawns,
                    combatContract = CombatContract(
                        4005,
                        -1,
                        rSpawns.mapIndexed { idx, sp -> sp.unitId to (400L + idx) }.toMap(),
                        7100L,
                    ),
                )
            }
            SandboxSession(rebuildScenario, options = SandboxOptions(mode = SandboxMode.NO_FOG, deploymentEnabled = true)).use { rSession ->
                val curHp = rSession.unitById("turT2")?.health?.toInt() ?: 800
                if (curHp > 15) {
                    rSession.submitSandboxCommand("/health turT2 -${curHp - 15}")
                    rSession.tick()
                }
                var destroyedRecorded = false
                for (tick in 0 until 600) {
                    rSession.tick()
                    if (rSession.observation.destroyedBuildings.any { it.typeId == "c_turret_t2_gun" }) {
                        destroyedRecorded = true
                        break
                    }
                }
                assertTrue(destroyedRecorded, "Hostile combat must destroy turT2 and record a ruin")
                val rProj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
                val rInput = SandboxInput(
                    session = { rSession },
                    projection = { rProj },
                    uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
                    active = { true },
                    editing = { false },
                    pressed = { false },
                    touchControls = true,
                    touchOwnership = TouchPointerOwnership(),
                )
                val rPanel = withHeadlessGdx {
                    HudActionPanel(
                        skin = skin,
                        stage = makeHeadlessStage(),
                        touchControls = true,
                        fontsProvider = { null },
                        fallbackFontProvider = { font },
                        unitIconProvider = { null },
                        commandIconProvider = { null },
                        onCommonCommand = {},
                        onExclusiveAction = { _, _ -> },
                        onDisabledFlash = {},
                        onToggleBlueprintTier = { rInput.toggleBlueprintForceBaseTier() },
                        onRebuildViewportRuins = { rInput.rebuildVisibleViewportRuins(forceBaseTier = rInput.blueprintForceBaseTier) },
                    )
                }
                assertTrue(rInput.beginBlueprintRebuild(forceBaseTier = false))
                val rCard = checkNotNull(
                    HudActionProjection.projectTargetModeCard(
                        session = rSession,
                        constructionTypeId = null,
                        constructionPreview = null,
                        reclaimMode = false,
                        repairMode = false,
                        patrolMode = false,
                        patrolPointCount = 0,
                        groundActionName = null,
                        groundActionPreview = null,
                        sandboxPick = null,
                        touchControls = true,
                        language = UiLanguage.ZH,
                        blueprintForceBaseTier = rInput.blueprintForceBaseTier,
                        blueprintRebuildMode = rInput.blueprintRebuildMode,
                    ),
                )
                withHeadlessGdx {
                    rPanel.update(960f, 640f, 720f, 480f, 240f, 460f, null, rCard, null, UiLanguage.ZH)
                }
                assertTrue(rCard.showRebuildViewportAction && rCard.rebuildViewportEnabled)
                assertTrue(rPanel.targetRebuildViewportActorForTest().isVisible)
                // Toggle tier to pure T1 via top card chip, then click `重建视口全部` -> rebuilds as pure T1!
                fireTouch(rPanel.targetTierToggleActorForTest(), InputEvent.Type.touchDown)
                fireTouch(rPanel.targetTierToggleActorForTest(), InputEvent.Type.touchUp)
                assertTrue(rInput.blueprintForceBaseTier)
                fireTouch(rPanel.targetRebuildViewportActorForTest(), InputEvent.Type.touchDown)
                fireTouch(rPanel.targetRebuildViewportActorForTest(), InputEvent.Type.touchUp)
                assertEquals(1, rSession.observation.constructionBlueprints.size, "Rebuild Viewport must convert visible ruin to blueprint")
                assertEquals("c_turret_t1", rSession.observation.constructionBlueprints.single().desiredTypeId)
                assertTrue(rInput.cancelTouchPlacement())
                assertFalse(rInput.blueprintRebuildMode)
            }
        }
    }

    @Test
    fun `all 14 target modes have zero mouse-keyboard wording in touch ZH+EN and FORCE_DESKTOP hides all touch controls`() {
        val scenario = buildRichTouchScenario(p1Credits = 20_000L)
        SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val forbiddenZh = listOf("左键", "右键", "Esc", "Tab", "Shift", "Alt", "Ctrl")
            val forbiddenEn = listOf("Left-click", "Left:", "Right/Esc", "Right-click", "Click", "Esc", "Tab", "Shift", "Alt", "Ctrl")

            val stampPreview = BlueprintStampPreview(
                anchor = Position(360.0, 260.0),
                forceBaseTier = false,
                items = listOf(
                    BlueprintStampPreviewItem(
                        desiredTypeId = "c_turret_t1",
                        effectiveTypeId = "c_turret_t1",
                        position = Position(360.0, 260.0),
                        state = PlacementState.CLEAR,
                        cells = emptyList(),
                    ),
                ),
                validCount = 1,
                blockedCount = 0,
            )

            val cases: List<Pair<String, (UiLanguage, Boolean) -> HudTargetModeCardModel?>> = listOf(
                "globalBlueprint" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, null, tc, lang, globalBlueprintDesiredTypeId = "c_turret_t2_gun")
                },
                "stampPaste" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, null, tc, lang, blueprintStampPreview = stampPreview)
                },
                "copyArea" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, null, tc, lang, blueprintCopyMode = true)
                },
                "rebuild" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, null, tc, lang, blueprintRebuildMode = true)
                },
                "cancelArea" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, null, tc, lang, blueprintCancelAreaMode = true)
                },
                "construction" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, "c_turret_t1", null, false, false, false, 0, null, null, null, tc, lang)
                },
                "reclaim" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, true, false, false, 0, null, null, null, tc, lang)
                },
                "repair" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, true, false, 0, null, null, null, tc, lang)
                },
                "attackMove" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, null, tc, lang, attackMoveMode = true)
                },
                "guard" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, null, tc, lang, guardMode = true)
                },
                "formationMove" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, null, tc, lang, formationMoveMode = true)
                },
                "patrol" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, true, 1, null, null, null, tc, lang)
                },
                "unloadTarget" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, "transport-unload-target", null, null, tc, lang)
                },
                "groundActionSetRally" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, "setRally", null, null, tc, lang)
                },
                "sandboxDestroy" to { lang, tc ->
                    HudActionProjection.projectTargetModeCard(session, null, null, false, false, false, 0, null, null, SandboxPick.Destroy, tc, lang)
                },
            )

            for ((name, builder) in cases) {
                for (lang in listOf(UiLanguage.ZH, UiLanguage.EN)) {
                    val touchCard = assertNotNull(builder(lang, true), "Missing touch card for $name ($lang)")
                    val combined = listOfNotNull(
                        touchCard.title,
                        touchCard.description,
                        touchCard.statusText,
                        touchCard.cancelHint,
                        touchCard.blueprintTierActionLabel,
                        touchCard.rebuildViewportLabel,
                    ).joinToString(" | ")
                    val forbidden = if (lang == UiLanguage.ZH) forbiddenZh else forbiddenEn
                    for (bad in forbidden) {
                        assertFalse(
                            combined.contains(bad),
                            "Touch mode '$name' ($lang) leaked mouse/keyboard token '$bad' in: $combined",
                        )
                    }
                    // Desktop mode must NEVER attach touch interactive chips!
                    val desktopCard = assertNotNull(builder(lang, false), "Missing desktop card for $name ($lang)")
                    assertFalse(desktopCard.hasInteractiveTouchRow, "Desktop mode '$name' ($lang) must not show touch interactive row")
                    assertNull(desktopCard.blueprintTierActionLabel)
                    assertFalse(desktopCard.showRebuildViewportAction)
                }
            }

            // Desktop global build panel preserves legacy exclusiveKeys[0..1] untouched
            val desktopGlobal = HudActionProjection.projectActionList(
                session = session,
                touchControls = false,
                language = UiLanguage.ZH,
                globalBuildPanelOpen = true,
            )
            assertFalse(desktopGlobal.showCommonBar)
            assertEquals("blueprint-rebuild", desktopGlobal.exclusiveKeys[0].id)
            assertEquals("blueprint-cancel-area", desktopGlobal.exclusiveKeys[1].id)

            // Verify HudActionPanel hides all touch interactive controls when switching to FORCE_DESKTOP
            val stage = makeHeadlessStage()
            val skin = makeHeadlessSkin()
            val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
            val panel = withHeadlessGdx {
                HudActionPanel(
                    skin = skin,
                    stage = stage,
                    touchControls = false,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    unitIconProvider = { null },
                    commandIconProvider = { null },
                    onCommonCommand = {},
                    onExclusiveAction = { _, _ -> },
                    onDisabledFlash = {},
                )
            }
            val rebuildDesktopCard = assertNotNull(cases.first { it.first == "rebuild" }.second(UiLanguage.ZH, false))
            withHeadlessGdx {
                panel.update(960f, 640f, 720f, 480f, 240f, 460f, desktopGlobal, rebuildDesktopCard, null, UiLanguage.ZH)
            }
            assertFalse(panel.targetTierToggleActorForTest().isVisible)
            assertEquals(Touchable.disabled, panel.targetTierToggleActorForTest().touchable)
            assertFalse(panel.targetRebuildViewportActorForTest().isVisible)
            assertFalse(panel.previewMinusActorForTest().isVisible)
            assertFalse(panel.previewPlusActorForTest().isVisible)
            assertTrue(panel.drawnActions().none { it.actionId.startsWith("touch-") })
        }
    }

    @Test
    fun `R01 regressions tap control cancelPress prevents deadlock, queueable ammo shows stepper at zero, disabled touch preview hides mouse copy`() {
        val scenario = buildRichTouchScenario(p1Credits = 20_000L)
        SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val stage = makeHeadlessStage()
            val skin = makeHeadlessSkin()
            val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
            val ownership = TouchPointerOwnership()
            var tierToggles = 0
            var execUpgrades = 0
            var stepperAdds = 0
            var stepperCancels = 0
            lateinit var panel: HudActionPanel

            panel = withHeadlessGdx {
                HudActionPanel(
                    skin = skin,
                    stage = stage,
                    touchControls = true,
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    unitIconProvider = { null },
                    commandIconProvider = { null },
                    onCommonCommand = {},
                    onExclusiveAction = { key, cancel ->
                        when {
                            key.id.startsWith("upgrade:") && !cancel -> execUpgrades++
                            key.id == "unit-action:buildNuke" && !cancel -> stepperAdds++
                            key.id == "unit-action:buildNuke" && cancel -> stepperCancels++
                        }
                    },
                    onDisabledFlash = {},
                    touchOwnership = ownership,
                    onToggleBlueprintTier = { tierToggles++ },
                )
            }

            // 1. B-1: Holding targetTierToggleActor -> cancelActivePresses() without touchUp must release pointer & NOT deadlock!
            val copyCard = checkNotNull(
                HudActionProjection.projectTargetModeCard(
                    session, null, null, false, false, false, 0, null, null, null,
                    touchControls = true, language = UiLanguage.ZH, blueprintCopyMode = true,
                ),
            )
            withHeadlessGdx {
                panel.update(960f, 640f, 720f, 480f, 240f, 460f, null, copyCard, null, UiLanguage.ZH)
            }
            val tierBtn = panel.targetTierToggleActorForTest()
            assertTrue(tierBtn.isVisible)
            fireTouch(tierBtn, InputEvent.Type.touchDown, pointer = 3)
            assertEquals(1, ownership.activePointerCount)
            panel.cancelActivePresses(clearPreview = false)
            assertEquals(0, ownership.activePointerCount, "cancelActivePresses must release TapControlActor pointer ownership")
            assertEquals(0, tierToggles, "Cancelled press must not fire click")
            // Subsequent tap MUST work (no permanent deadlock!)
            fireTouch(tierBtn, InputEvent.Type.touchDown, pointer = 4)
            fireTouch(tierBtn, InputEvent.Type.touchUp, pointer = 4)
            assertEquals(1, tierToggles, "TapControlActor must remain clickable after cancelActivePresses")
            assertEquals(0, ownership.activePointerCount)

            // 2. B-1 on previewUpgradeExecActor + B-2 on queueable ammo (`unit-action:buildNuke` at queue=0) + B-3 disabled footnote
            val nukeKeyZero = HudActionKeyModel(
                id = "unit-action:buildNuke",
                cancelId = "cancel-unit-action:buildNuke",
                title = "制造核弹",
                unitIconTypeId = null,
                commandIconName = "rw-build",
                priceText = "\$5000",
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = false,
                isTargetAction = false,
                attachmentContext = null,
                supportsTouchStepper = true,
            ).withLazyTooltip {
                HudActionTooltipModel("制造核弹", "\$5000", "制造战略核弹", emptyList(), UiStrings.get("leftQueue", UiLanguage.ZH))
            }
            val toggleKeyCancellable = HudActionKeyModel(
                id = "unit-action:dive",
                cancelId = "cancel-unit-action:dive",
                title = "下潜",
                unitIconTypeId = null,
                commandIconName = "rw-dive",
                priceText = null,
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = true,
                isTargetAction = false,
                attachmentContext = null,
                supportsTouchStepper = false,
            ).withLazyTooltip {
                HudActionTooltipModel("下潜", null, "潜入水下", emptyList(), UiStrings.get("leftUse", UiLanguage.ZH))
            }
            val disabledAction = HudActionKeyModel(
                id = "unit-action:launchNuke",
                cancelId = null,
                title = "发射核弹",
                unitIconTypeId = null,
                commandIconName = "rw-attack-move",
                priceText = null,
                noteText = "可用 0",
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = HudActionKeyState.DISABLED,
                enabled = false,
                cancelEnabled = false,
                isTargetAction = false,
                attachmentContext = null,
                supportsTouchStepper = false,
            ).withLazyTooltip {
                HudActionTooltipModel("发射核弹", null, "无库存", emptyList(), UiStrings.get("leftTarget", UiLanguage.ZH))
            }
            val upgKey = HudActionKeyModel(
                id = "upgrade:t2",
                cancelId = "cancel-upgrade:t2",
                title = "升级 T2",
                unitIconTypeId = null,
                commandIconName = "rw-upgrade",
                priceText = "\$1000",
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = false,
                isTargetAction = false,
                attachmentContext = null,
            )
            val snap = HudActionListSnapshot(
                showCommonBar = false,
                commonCommands = emptyList(),
                ownerSubtitle = null,
                attachmentSlots = emptyList(),
                exclusiveKeys = listOf(nukeKeyZero, toggleKeyCancellable, disabledAction, upgKey),
            )
            withHeadlessGdx {
                panel.update(960f, 640f, 720f, 480f, 240f, 460f, snap, null, "silo1", UiLanguage.ZH)
            }

            // B-2: `unit-action:buildNuke` at queue=0 MUST display `- 0 +` stepper!
            val nukeActor = assertNotNull(panel.exclusiveKeyActorForTest("unit-action:buildNuke"))
            fireTouch(nukeActor, InputEvent.Type.touchDown)
            fireTouch(nukeActor, InputEvent.Type.touchUp)
            assertTrue(panel.previewMinusActorForTest().isVisible && panel.previewPlusActorForTest().isVisible, "Queueable ammo must show stepper even at queue=0")
            assertFalse(panel.drawnActions().single { it.actionId == "touch-preview-minus" }.enabled, "Minus must be disabled at queue=0")
            fireTouch(panel.previewPlusActorForTest(), InputEvent.Type.touchDown)
            fireTouch(panel.previewPlusActorForTest(), InputEvent.Type.touchUp)
            assertEquals(1, stepperAdds)

            // B-2: Non-stacking toggle (`dive` with cancelEnabled=true) must NOT show `- xx +` stepper!
            val diveActor = assertNotNull(panel.exclusiveKeyActorForTest("unit-action:dive"))
            fireTouch(diveActor, InputEvent.Type.touchDown)
            fireTouch(diveActor, InputEvent.Type.touchUp)
            assertFalse(panel.previewMinusActorForTest().isVisible, "Toggle action must NOT show quantity stepper")
            assertFalse(panel.previewPlusActorForTest().isVisible, "Toggle action must NOT show quantity stepper")

            // B-3: Disabled action touch preview must NOT leak desktop `左键`/`右键`/`Esc` footnote!
            val disabledActor = assertNotNull(panel.exclusiveKeyActorForTest("unit-action:launchNuke"))
            fireTouch(disabledActor, InputEvent.Type.touchDown)
            fireTouch(disabledActor, InputEvent.Type.touchUp)
            val foot = panel.activeTouchPreviewFootnoteForTest().orEmpty()
            assertFalse(foot.contains("左键") || foot.contains("右键") || foot.contains("Esc") || foot.contains("Left"), "Disabled touch preview leaked desktop footnote: $foot")

            // B-1 on previewUpgradeExecActor: press -> cancelActivePresses -> subsequent click works!
            val upgActor = assertNotNull(panel.exclusiveKeyActorForTest("upgrade:t2"))
            fireTouch(upgActor, InputEvent.Type.touchDown)
            fireTouch(upgActor, InputEvent.Type.touchUp)
            val execBtn = panel.previewUpgradeExecActorForTest()
            assertTrue(execBtn.isVisible)
            fireTouch(execBtn, InputEvent.Type.touchDown, pointer = 5)
            panel.cancelActivePresses(clearPreview = false)
            assertEquals(0, ownership.activePointerCount)
            fireTouch(execBtn, InputEvent.Type.touchDown, pointer = 6)
            fireTouch(execBtn, InputEvent.Type.touchUp, pointer = 6)
            assertEquals(1, execUpgrades, "previewUpgradeExecActor must not deadlock after cancelActivePresses")

            // A-2: launchNuke touch card has no cursor wording in ZH or EN
            for (lang in listOf(UiLanguage.ZH, UiLanguage.EN)) {
                val nukeCard = checkNotNull(
                    HudActionProjection.projectTargetModeCard(
                        session, null, null, false, false, false, 0, "launchNuke", null, null,
                        touchControls = true, language = lang,
                    ),
                )
                assertFalse(nukeCard.description.contains("光标") || nukeCard.description.contains("cursor", ignoreCase = true), "Touch launchNuke card leaked cursor copy ($lang): ${nukeCard.description}")
            }
        }
    }
}
