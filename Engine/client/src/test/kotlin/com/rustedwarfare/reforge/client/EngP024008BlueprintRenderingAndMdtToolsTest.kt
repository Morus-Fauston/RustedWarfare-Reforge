package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BlueprintRecruitmentScope
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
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
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * ENG-P024-008 验收回归套件：
 * 覆盖空选 HUD 纯净留白、`B` 键动态全局建造面板与自动收起、蓝图常显、
 * `Q`/`C`/`R` 及 `Shift`/`Tab` 切纯 T1 预览、普通右键加急与退出不误删、
 * `Alt+右键` 拖框批删与选作战部队单击消歧保七期 SP 编队行进、
 * 揭雾失效双语通知以及 `Delete`/`Backspace` 三态语义。
 */
class EngP024008BlueprintRenderingAndMdtToolsTest {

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

    private fun buildBlueprintScenario(
        p1Credits: Long = 20_000L,
        withBuilders: Boolean = true,
        withFog: Boolean = false,
        extraSpawns: List<UnitSpawn> = emptyList(),
    ): Scenario {
        val pack = loadPhaseSevenPack()
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: fixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        val spawns = buildList {
            if (withBuilders) {
                add(UnitSpawn("b1", "p1", "builder", Position(130.0, 290.0), 0.0))
                add(UnitSpawn("b2", "p1", "builder", Position(180.0, 290.0), 0.0))
            }
            add(UnitSpawn("t1", "p1", "c_tank", Position(130.0, 350.0), 0.0))
            add(UnitSpawn("t2", "p1", "c_tank", Position(180.0, 350.0), 0.0))
            add(UnitSpawn("turretT2", "p1", "c_turret_t2_gun", Position(140.0, 140.0), 0.0))
            add(UnitSpawn("turretT1", "p1", "c_turret_t1", Position(200.0, 140.0), 0.0))
            add(UnitSpawn("e1", "p2", "c_tank", Position(540.0, 360.0), 180.0))
            addAll(extraSpawns)
        }
        return base.copy(
            scenarioId = "eng-p024-008-blueprint-mdt",
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = spawns,
            automaticVision = if (withFog) KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = false,
            ) else null,
            combatContract = CombatContract(
                20261203,
                -1,
                spawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (spawns.size + 30).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to p1Credits, "p2" to 2000L)),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(pack.units),
        )
    }

    @Test
    fun emptyHudStaysClean_bKeyTogglesDynamicGlobalBuildPanelAndAutoCollapses() {
        val scene = buildBlueprintScenario()
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val map = MapProjection(
                scene.map.widthTiles * scene.map.tileWidth.toDouble(),
                scene.map.heightTiles * scene.map.tileHeight.toDouble(),
            )
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
            )

            // 1. Empty selection: HUD sidebar MUST stay strictly empty (only minimap + credits + discrete B button)
            assertTrue(session.selectedIds.isEmpty())
            assertFalse(input.globalBuildPanelOpen)
            assertTrue(session.hasAliveBuilder)
            val emptyHud = HudSidebarProjection.project(session, menuOpen = false, simPaused = false, activeRate = OfflineRate.NORMAL, globalBuildPanelOpen = input.globalBuildPanelOpen)
            assertNull(emptyHud.selectionCard)
            assertNull(emptyHud.typeChips)
            assertNull(emptyHud.queueSection)
            assertFalse(emptyHud.showActionsSection)
            assertTrue(emptyHud.hasAliveBuilder)
            val emptyActions = HudActionProjection.projectActionList(session, globalBuildPanelOpen = input.globalBuildPanelOpen)
            assertTrue(emptyActions.isEmpty, "Empty selection MUST NOT expose build list by default")

            // 2. Press B -> opens dynamic global build panel with union of alive builders + Rebuild & Erase-Plan keys
            assertTrue(input.keyDown(Input.Keys.B))
            input.keyUp(Input.Keys.B)
            assertTrue(input.globalBuildPanelOpen)
            val openActions = HudActionProjection.projectActionList(session, globalBuildPanelOpen = input.globalBuildPanelOpen, language = UiLanguage.ZH)
            assertFalse(openActions.isEmpty)
            assertEquals("blueprint-rebuild", openActions.exclusiveKeys[0].id)
            assertEquals("blueprint-cancel-area", openActions.exclusiveKeys[1].id)
            assertTrue(openActions.exclusiveKeys.any { it.id == "global-blueprint:c_turret_t1" })
            assertTrue(openActions.exclusiveKeys.any { it.id == "global-blueprint:landFactory" })

            // 3. ESC auto-collapses global build panel
            assertTrue(input.keyDown(Input.Keys.ESCAPE))
            input.keyUp(Input.Keys.ESCAPE)
            assertFalse(input.globalBuildPanelOpen)

            // 4. Open again, plain right-click collapses without error
            assertTrue(input.keyDown(Input.Keys.B))
            input.keyUp(Input.Keys.B)
            assertTrue(input.globalBuildPanelOpen)
            val rx = map.x(300.0).toInt()
            val ry = map.y(220.0).toInt()
            assertTrue(input.touchDown(rx, ry, 0, Input.Buttons.RIGHT))
            assertFalse(input.globalBuildPanelOpen)

            // 5. Open again, left-clicking a battlefield unit auto-collapses global build panel
            assertTrue(input.keyDown(Input.Keys.B))
            input.keyUp(Input.Keys.B)
            assertTrue(input.globalBuildPanelOpen)
            val tx = map.x(130.0).toInt()
            val ty = map.y(350.0).toInt()
            assertTrue(input.touchDown(tx, ty, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(tx, ty, 0, Input.Buttons.LEFT))
            assertFalse(input.globalBuildPanelOpen)
            assertEquals(setOf("t1"), session.selectedIds)
        }

        // 6. Without alive builders, B button & panel are disabled
        SandboxSession(buildBlueprintScenario(withBuilders = false), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { sessionNoBuilder ->
            assertFalse(sessionNoBuilder.hasAliveBuilder)
            assertTrue(sessionNoBuilder.globalConstructionActions.isEmpty())
            val snap = HudSidebarProjection.project(sessionNoBuilder, menuOpen = false, simPaused = false, activeRate = OfflineRate.NORMAL)
            assertFalse(snap.hasAliveBuilder)
        }
    }

    @Test
    fun pipetteQ_shiftQ_tabTierToggleAndAlwaysVisibleBlueprintsWithoutBuilderSelection() {
        val scene = buildBlueprintScenario()
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val map = MapProjection(
                scene.map.widthTiles * scene.map.tileWidth.toDouble(),
                scene.map.heightTiles * scene.map.tileHeight.toDouble(),
            )
            val keys = mutableSetOf<Int>()
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { it in keys },
            )

            // Hover over upgraded T2 gun turret and press Q -> pipette retains upgraded T2 target
            val hoverX = map.x(140.0).toInt()
            val hoverY = map.y(140.0).toInt()
            input.mouseMoved(hoverX, hoverY)
            assertTrue(input.keyDown(Input.Keys.Q))
            input.keyUp(Input.Keys.Q)
            assertEquals("c_turret_t2_gun", input.globalBlueprintDesiredTypeId)
            assertEquals("c_turret_t2_gun", input.globalBlueprintEffectiveTypeId)
            assertFalse(input.blueprintForceBaseTier)

            // Target mode card shows upgraded tier hint, Tab switches live to base T1 form
            val cardUpgraded = HudActionProjection.projectTargetModeCard(
                session = session,
                constructionTypeId = null,
                constructionPreview = input.constructionPreview,
                reclaimMode = false, repairMode = false, patrolMode = false, patrolPointCount = 0,
                groundActionName = null, groundActionPreview = null, sandboxPick = null, touchControls = false,
                language = UiLanguage.ZH,
                globalBlueprintDesiredTypeId = input.globalBlueprintDesiredTypeId,
                blueprintForceBaseTier = input.blueprintForceBaseTier,
            )
            assertNotNull(cardUpgraded)
            assertTrue(cardUpgraded.description.contains("Tab"), "Expected Tab tier hint in card: $cardUpgraded")

            assertTrue(input.keyDown(Input.Keys.TAB))
            input.keyUp(Input.Keys.TAB)
            assertTrue(input.blueprintForceBaseTier)
            assertEquals("c_turret_t1", input.globalBlueprintEffectiveTypeId, "Tab must toggle T2 turret down to T1 base form")

            // Press Tab again -> returns to T2 upgraded target, place at open ground (340, 200)
            assertTrue(input.keyDown(Input.Keys.TAB))
            input.keyUp(Input.Keys.TAB)
            assertFalse(input.blueprintForceBaseTier)
            val px = map.x(340.0).toInt()
            val py = map.y(200.0).toInt()
            input.mouseMoved(px, py)
            assertTrue(input.touchDown(px, py, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(px, py, 0, Input.Buttons.LEFT))
            assertEquals(1, session.observation.constructionBlueprints.size)
            val placed = session.observation.constructionBlueprints.single()
            assertEquals("c_turret_t2_gun", placed.desiredTypeId)
            assertEquals("c_turret_t1", placed.rootTypeId)
            assertTrue(session.selectedIds.isEmpty(), "Blueprint stays visible in observation even with zero builders selected")

            // Shift + Q directly enters T1-only mode on the upgraded turret
            input.mouseMoved(hoverX, hoverY)
            keys += Input.Keys.SHIFT_LEFT
            assertTrue(input.keyDown(Input.Keys.Q))
            input.keyUp(Input.Keys.Q)
            keys.clear()
            assertTrue(input.blueprintForceBaseTier)
            assertEquals("c_turret_t1", input.globalBlueprintEffectiveTypeId)
        }
    }

    @Test
    fun areaCopyC_compositeStampPreviewSkipsBlockedCellsAndSupportsShiftRepeatAndTabT1() {
        val scene = buildBlueprintScenario()
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val map = MapProjection(
                scene.map.widthTiles * scene.map.tileWidth.toDouble(),
                scene.map.heightTiles * scene.map.tileHeight.toDouble(),
            )
            val keys = mutableSetOf<Int>()
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { it in keys },
            )

            // Press C and drag-box over turretT2 (140,140) and turretT1 (200,140)
            assertTrue(input.keyDown(Input.Keys.C))
            input.keyUp(Input.Keys.C)
            assertTrue(input.blueprintCopyMode)
            val sx1 = map.x(100.0).toInt()
            val sy1 = map.y(100.0).toInt()
            val sx2 = map.x(240.0).toInt()
            val sy2 = map.y(180.0).toInt()
            assertTrue(input.touchDown(sx1, sy1, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(sx2, sy2, 0))
            assertEquals(BlueprintDragBoxKind.COPY_AREA, input.blueprintDragBoxKind)
            assertTrue(input.touchUp(sx2, sy2, 0, Input.Buttons.LEFT))
            assertTrue(input.blueprintStampMode, "Copy drag release must transition into BlueprintStampPaste")

            // Place 1 blocking blueprint at (340, 220), then hover the 2-turret stamp at (360, 220)
            // so left turret (320, 220) overlaps/blocks against it while right turret (380, 220) is CLEAR on open ground!
            // First probe an offset on open ground y=220 where both slots are CLEAR, then block exactly one slot with a blueprint.
            val openX = map.x(380.0).toInt()
            val openY = map.y(220.0).toInt()
            input.mouseMoved(openX, openY)
            val cleanPreview = assertNotNull(input.blueprintStampPreview)
            assertEquals(2, cleanPreview.validCount, "Open ground (380, 220) must allow both stamp entries: $cleanPreview")
            val firstSlotPos = cleanPreview.items.first().position
            assertTrue(
                session.placeBlueprints(listOf(BlueprintPlacementRequest("c_turret_t1", firstSlotPos))) is ActionResult.Accepted,
            )
            // Re-evaluate stamp at the same cursor -> slot 0 is now BLOCKED by existing blueprint, slot 1 remains CLEAR!
            val overlapPreview = assertNotNull(input.blueprintStampPreview)
            assertEquals(2, overlapPreview.items.size)
            assertEquals(1, overlapPreview.blockedCount, "Overlapping entry must be marked BLOCKED: items=${overlapPreview.items}")
            assertEquals(1, overlapPreview.validCount, "Clear entry must be marked valid: items=${overlapPreview.items}")

            // Left-click with Shift held -> skips blocked cell, places the 1 valid blueprint, and stays in paste mode
            keys += Input.Keys.SHIFT_LEFT
            assertTrue(input.touchDown(openX, openY, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(openX, openY, 0, Input.Buttons.LEFT))
            assertEquals(2, session.observation.constructionBlueprints.size)
            assertTrue(input.blueprintStampMode, "Shift-paste must remain in stamp mode for continuous pasting")

            // Press Tab -> toggle stamp to pure T1, then paste at another open ground (380, 300) without Shift
            keys.clear()
            assertTrue(input.keyDown(Input.Keys.TAB))
            input.keyUp(Input.Keys.TAB)
            assertTrue(input.blueprintForceBaseTier)
            val openX2 = map.x(380.0).toInt()
            val openY2 = map.y(300.0).toInt()
            input.mouseMoved(openX2, openY2)
            val openPreview2 = assertNotNull(input.blueprintStampPreview)
            assertEquals(2, openPreview2.validCount, "Second open location must fit both T1 entries: $openPreview2")
            assertTrue(openPreview2.items.all { it.effectiveTypeId == "c_turret_t1" })
            assertTrue(input.touchDown(openX2, openY2, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(openX2, openY2, 0, Input.Buttons.LEFT))
            assertEquals(4, session.observation.constructionBlueprints.size)
            assertFalse(input.blueprintStampMode, "Plain paste without Shift must exit paste mode")
        }
    }

    @Test
    fun rightClickExpediteAndExitNoAccidentalDelete_altRightDisambiguationAndDeleteThreeStates() {
        val scene = buildBlueprintScenario()
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val map = MapProjection(
                scene.map.widthTiles * scene.map.tileWidth.toDouble(),
                scene.map.heightTiles * scene.map.tileHeight.toDouble(),
            )
            val keys = mutableSetOf<Int>()
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { it in keys },
            )

            // Place 2 blueprints on open ground
            assertTrue(
                session.placeBlueprints(
                    listOf(
                        BlueprintPlacementRequest("c_turret_t1", Position(340.0, 200.0), BlueprintRecruitmentScope.GLOBAL_PLAN),
                        BlueprintPlacementRequest("c_turret_t1", Position(420.0, 200.0), BlueprintRecruitmentScope.GLOBAL_PLAN),
                    ),
                ) is ActionResult.Accepted,
            )
            assertEquals(2, session.observation.constructionBlueprints.size)
            val bp1 = session.observation.constructionBlueprints[0]
            val bp2 = session.observation.constructionBlueprints[1]

            // 1. Plain right-click while in placement mode ONLY exits mode and NEVER deletes the hovered blueprint
            assertTrue(input.beginGlobalBlueprintPlacement("c_turret_t1"))
            val bp1x = map.x(bp1.position.x).toInt()
            val bp1y = map.y(bp1.position.y).toInt()
            assertTrue(input.touchDown(bp1x, bp1y, 0, Input.Buttons.RIGHT))
            assertFalse(input.hasActiveTargetState)
            assertEquals(2, session.observation.constructionBlueprints.size, "Plain right-click exit must NEVER delete blueprints")

            // 2. Plain right-click with selected builder on blueprint issues ExpediteBlueprintAction
            session.select(Position(130.0, 290.0))
            assertEquals(setOf("b1"), session.selectedIds)
            assertTrue(input.touchDown(bp1x, bp1y, 0, Input.Buttons.RIGHT))
            assertTrue(input.touchUp(bp1x, bp1y, 0, Input.Buttons.RIGHT))
            val b1After = session.unitById("b1")!!
            assertTrue(
                b1After.tasks.any { it.blueprintId == bp1.blueprintId },
                "Builder right-click on blueprint must expedite that blueprint: tasks=${b1After.tasks}",
            )

            // 3. Alt + Right-Click single click when COMBAT units (t1, t2) are selected preserves Phase VII SP formation escort (does NOT delete blueprint!)
            session.selectBox(Position(100.0, 320.0), Position(220.0, 380.0))
            assertEquals(setOf("t1", "t2"), session.selectedIds)
            keys += Input.Keys.ALT_LEFT
            assertTrue(input.touchDown(bp1x, bp1y, 0, Input.Buttons.RIGHT))
            assertTrue(input.touchUp(bp1x, bp1y, 0, Input.Buttons.RIGHT))
            keys.clear()
            assertEquals(2, session.observation.constructionBlueprints.size, "Alt+Right single-click with combat selection must NOT delete blueprint")
            assertTrue(session.unitById("t1")!!.tasks.any { it.kind == UnitTaskKind.MOVE }, "Combat units must still receive Alt+Right formation move")

            // 4. Alt + Right-Click single click when EMPTY selection (or builders-only) instantly cancels hovered blueprint
            session.select(Position(-1e9, -1e9), SelectionMode.REPLACE)
            assertTrue(session.selectedIds.isEmpty())
            keys += Input.Keys.ALT_LEFT
            assertTrue(input.touchDown(bp1x, bp1y, 0, Input.Buttons.RIGHT))
            assertTrue(input.touchUp(bp1x, bp1y, 0, Input.Buttons.RIGHT))
            keys.clear()
            assertEquals(1, session.observation.constructionBlueprints.size)
            assertEquals(bp2.blueprintId, session.observation.constructionBlueprints.single().blueprintId)

            // 5. Alt + Right-Drag box batch-cancels blueprints in ANY state (even with combat units selected) without touching completed buildings
            session.select(Position(130.0, 350.0))
            assertEquals(setOf("t1"), session.selectedIds)
            keys += Input.Keys.ALT_LEFT
            val boxX1 = map.x(100.0).toInt()
            val boxY1 = map.y(100.0).toInt()
            val boxX2 = map.x(480.0).toInt()
            val boxY2 = map.y(250.0).toInt()
            assertTrue(input.touchDown(boxX1, boxY1, 0, Input.Buttons.RIGHT))
            assertTrue(input.touchDragged(boxX2, boxY2, 0))
            assertEquals(BlueprintDragBoxKind.CANCEL_AREA, input.blueprintDragBoxKind)
            assertTrue(input.touchUp(boxX2, boxY2, 0, Input.Buttons.RIGHT))
            keys.clear()
            assertEquals(0, session.observation.constructionBlueprints.size, "Alt+Right-Drag must cancel blueprints in box")
            assertNotNull(session.unitById("turretT2")?.takeIf { it.alive }, "Alt+Right-Drag must NEVER destroy completed buildings")

            // 6. Delete / Backspace three-state semantics:
            // (a) Selected blueprint -> instant cancel
            assertTrue(session.placeBlueprints(listOf(BlueprintPlacementRequest("c_turret_t1", Position(340.0, 200.0)))) is ActionResult.Accepted)
            val bp3 = session.observation.constructionBlueprints.single()
            // Verify B-1: blueprint-backed builder tasks carry blueprintId on QueuedBuildGhostView so renderer skips legacy duplicate draw
            session.select(Position(130.0, 290.0))
            assertTrue(session.expediteBlueprint(bp3.blueprintId, listOf("b1")) is ActionResult.Accepted)
            val bpGhosts = session.queuedBuildGhostViews()
            assertTrue(bpGhosts.any { it.blueprintId == bp3.blueprintId }, "Blueprint task ghost must carry blueprintId to prevent double-drawing")

            val bp3x = map.x(bp3.position.x).toInt()
            val bp3y = map.y(bp3.position.y).toInt()
            assertTrue(input.touchDown(bp3x, bp3y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(bp3x, bp3y, 0, Input.Buttons.LEFT))
            assertEquals(bp3.blueprintId, session.selectedBlueprintId)
            assertTrue(input.keyDown(Input.Keys.FORWARD_DEL))
            input.keyUp(Input.Keys.FORWARD_DEL)
            assertEquals(0, session.observation.constructionBlueprints.size)
            assertNull(session.selectedBlueprintId)

            // (b) Selected own under-construction building -> cancel with credit refund (A-1)
            session.select(Position(130.0, 290.0))
            val sitePos = Position(130.0, 240.0)
            assertTrue(session.build("c_turret_t1", sitePos, append = false) is ActionResult.Accepted)
            var underConstructionSiteId: String? = null
            for (step in 0 until 80) {
                session.tick()
                val site = session.observation.units.firstOrNull {
                    it.alive && it.ownerPlayerId == "p1" && it.typeId == "c_turret_t1" && it.constructionProgress < 1f
                }
                if (site != null) {
                    underConstructionSiteId = site.unitId
                    break
                }
            }
            val siteUnit = assertNotNull(underConstructionSiteId?.let { session.unitById(it) }, "Builder must lay down an under-construction turret site")
            val creditsBeforeCancel = session.observation.balance ?: 0L
            session.select(siteUnit.position, SelectionMode.REPLACE)
            assertEquals(setOf(siteUnit.unitId), session.selectedIds)
            assertTrue(input.keyDown(Input.Keys.FORWARD_DEL))
            input.keyUp(Input.Keys.FORWARD_DEL)
            assertNull(session.unitById(siteUnit.unitId)?.takeIf { it.alive }, "Delete on under-construction building must cancel the site")
            assertTrue((session.observation.balance ?: 0L) > creditsBeforeCancel, "Canceling under-construction site via Delete must refund credits")

            // (c) Selected completed own building -> dispatches builder ReclaimUnitAction
            session.select(Position(200.0, 140.0))
            assertEquals(setOf("turretT1"), session.selectedIds)
            assertTrue(input.keyDown(Input.Keys.DEL))
            input.keyUp(Input.Keys.DEL)
            val reclaimingWorker = session.observation.units.firstOrNull { u ->
                u.ownerPlayerId == "p1" && u.tasks.any { it.kind == UnitTaskKind.RECLAIM && it.targetUnitId == "turretT1" }
            }
            assertNotNull(reclaimingWorker, "Delete on completed own building must dispatch a builder to reclaim it")
        }
    }

    @Test
    fun reviewRegressions_commandCenterHidesPipetteKey_nonReclaimingMaintainerSkipped_andShiftQCardShowsT1BeforeHover() {
        val pack = loadPhaseSevenPack()
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: fixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        // Build a synthetic non-reclaiming mobile repair unit close to target building + real builder farther away (B-3)
        val baseBuilder = pack.units.getValue("builder")
        val repairOnlyUnit = com.rustedwarfare.reforge.core.content.UnitDefinition(
            id = "repairDroneNoReclaim",
            className = "AuthoredConstructor",
            radius = baseBuilder.radius,
            displayRadius = baseBuilder.displayRadius,
            totalFrames = baseBuilder.totalFrames,
            imagePath = baseBuilder.imagePath,
            imageScale = baseBuilder.imageScale,
            movement = baseBuilder.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = baseBuilder.fogOfWarSightRange,
            combat = null,
            durability = baseBuilder.durability,
            builder = baseBuilder.builder,
            maintenance = com.rustedwarfare.reforge.core.content.MaintenanceProfile.AUTHORED,
            authoredMaintenance = com.rustedwarfare.reforge.core.content.AuthoredMaintenance(
                canRepairUnits = true,
                canRepairBuildings = true,
                canReclaim = false,
                autoRepair = false,
            ),
        )
        val customDefs = pack.units + ("repairDroneNoReclaim" to repairOnlyUnit)
        val spawns = listOf(
            UnitSpawn("cc", "p1", "commandCenter", Position(120.0, 140.0), 0.0),
            UnitSpawn("turretT1", "p1", "c_turret_t1", Position(260.0, 140.0), 0.0),
            UnitSpawn("turretT2", "p1", "c_turret_t2_gun", Position(340.0, 140.0), 0.0),
            UnitSpawn("noReclaimClose", "p1", "repairDroneNoReclaim", Position(260.0, 175.0), 0.0),
            UnitSpawn("realBuilderFar", "p1", "builder", Position(120.0, 320.0), 0.0),
            UnitSpawn("e1", "p2", "c_tank", Position(540.0, 360.0), 180.0),
        )
        val scene = base.copy(
            scenarioId = "eng-p024-008-regressions",
            unitDefinitions = customDefs,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = spawns,
            combatContract = CombatContract(
                20261205,
                -1,
                spawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (spawns.size + 30).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 2000L)),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(customDefs),
        )
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            // B-2: commandCenter is not buildable by any builder -> MUST NOT show dead "blueprint-pipette:commandCenter" button
            assertFalse(session.isBlueprintPlaceableType("commandCenter"))
            session.select(Position(120.0, 140.0))
            assertEquals(setOf("cc"), session.selectedIds)
            val ccActions = HudActionProjection.projectActionList(session, language = UiLanguage.ZH)
            assertTrue(
                ccActions.exclusiveKeys.none { it.id.startsWith("blueprint-pipette:") },
                "Non-placeable commandCenter must not expose dead pipette button: ${ccActions.exclusiveKeys.map { it.id }}",
            )

            // B-3: Delete on turretT1 must skip closer repairDroneNoReclaim (canReclaim=false) and dispatch realBuilderFar
            session.select(Position(260.0, 140.0))
            assertEquals(setOf("turretT1"), session.selectedIds)
            val delRes = session.deleteSelected()
            assertTrue(delRes is ActionResult.Accepted, "Delete must dispatch valid reclaiming builder: $delRes")
            assertTrue(
                session.unitById("realBuilderFar")!!.tasks.any { it.kind == UnitTaskKind.RECLAIM && it.targetUnitId == "turretT1" },
                "Real builder must receive ReclaimUnitAction",
            )
            assertTrue(
                session.unitById("noReclaimClose")!!.tasks.isEmpty(),
                "Non-reclaiming repair unit must NOT be selected for Delete reclaim",
            )

            // A-3: TargetModeCardProjector shows T1 title & price immediately when forceBaseTier=true even before cursor hover (preview=null)
            val cardBeforeHover = HudActionProjection.projectTargetModeCard(
                session = session,
                constructionTypeId = null,
                constructionPreview = null,
                reclaimMode = false, repairMode = false, patrolMode = false, patrolPointCount = 0,
                groundActionName = null, groundActionPreview = null, sandboxPick = null, touchControls = false,
                language = UiLanguage.ZH,
                globalBlueprintDesiredTypeId = "c_turret_t2_gun",
                blueprintForceBaseTier = true,
            )
            assertNotNull(cardBeforeHover)
            assertEquals(session.localizedUnitTitle("c_turret_t1", UiLanguage.ZH, panel = false), cardBeforeHover.title)
        }
    }

    @Test
    fun rebuildModeR_shiftRViewportAndFogInvalidationNotice() {
        // Part A: Destroyed T2 turret (isolated from friendly tanks) -> R mode & Shift+R viewport rebuild (pure T1)
        val pack = loadPhaseSevenPack()
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: fixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        val rebuildSpawns = listOf(
            UnitSpawn("b1", "p1", "builder", Position(80.0, 340.0), 0.0),
            UnitSpawn("turretT2", "p1", "c_turret_t2_gun", Position(360.0, 160.0), 0.0),
            UnitSpawn("killer1", "p2", "c_tank", Position(360.0, 210.0), 270.0, initialAttackTargetId = "turretT2"),
            UnitSpawn("killer2", "p2", "c_tank", Position(395.0, 210.0), 270.0, initialAttackTargetId = "turretT2"),
        )
        val scene = base.copy(
            scenarioId = "eng-p024-008-rebuild-r",
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = rebuildSpawns,
            combatContract = CombatContract(
                20261203,
                -1,
                rebuildSpawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (rebuildSpawns.size + 30).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 2000L)),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(pack.units),
        )
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG, deploymentEnabled = true)).use { session ->
            val curHp = session.unitById("turretT2")?.health?.toInt() ?: 800
            if (curHp > 15) {
                session.submitSandboxCommand("/health turretT2 -${curHp - 15}")
                session.tick()
            }
            // Remove builders/tanks away from turretT2 so enemy tanks cleanly destroy turretT2 (or damage via sandbox health)
            val map = MapProjection(
                scene.map.widthTiles * scene.map.tileWidth.toDouble(),
                scene.map.heightTiles * scene.map.tileHeight.toDouble(),
            )
            val keys = mutableSetOf<Int>()
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { it in keys },
            )

            // Advance until turretT2 is destroyed by hostile combat (records a real DestroyedBuildingRecord!)
            var destroyedRecorded = false
            for (step in 0 until 600) {
                session.tick()
                if (session.observation.destroyedBuildings.any { it.typeId == "c_turret_t2_gun" }) {
                    destroyedRecorded = true
                    break
                }
            }
            assertTrue(destroyedRecorded, "Hostile tanks must destroy turretT2 and populate destroyedBuildings")

            // Shift + R immediately rebuilds all eligible viewport ruins as pure T1 base form
            keys += Input.Keys.SHIFT_LEFT
            assertTrue(input.keyDown(Input.Keys.R))
            input.keyUp(Input.Keys.R)
            keys.clear()
            assertTrue(
                session.observation.constructionBlueprints.any { it.desiredTypeId == "c_turret_t1" },
                "Shift+R viewport rebuild must restore wrecked T2 turret as T1 base blueprint: ${session.observation.constructionBlueprints}",
            )
        }

        // Part B: Fog invalidation event triggers localized warning in HudEventStream + MatchMessageStreamState
        val fogSpawns = listOf(
            UnitSpawn("t1", "p1", "c_tank", Position(60.0, 60.0), 0.0),
            UnitSpawn("e1", "p2", "c_tank", Position(540.0, 360.0), 180.0),
        )
        val fogScene = base.copy(
            scenarioId = "eng-p024-008-fog-invalid",
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = fogSpawns,
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = false,
            ),
            combatContract = CombatContract(
                20261204,
                -1,
                fogSpawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (fogSpawns.size + 30).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 2000L)),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(pack.units),
        )
        SandboxSession(fogScene, options = SandboxOptions(mode = SandboxMode.MEMORY)).use { session ->
            val events = HudEventStream()
            val feed = MatchMessageStreamState()
            val audio = ClientUiAudioRouter(
                soundFactory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = 1L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                },
                effectiveVolumeProvider = { 1f },
            )
            val simDriver = InGameSimulationDriver(
                touchControls = false,
                development = false,
                evidence = ClientEvidence.NONE,
                hotspotProfiler = LiveHotspotProfiler(),
                userSettingsProvider = { UserSettings() },
                hudEvents = events,
                messageStreamState = feed,
                uiAudio = audio,
            )
            // Initial frame ingest
            simDriver.syncHudEventsFromSession(session, null, null, false) { null }
            // Place a seaFactory blueprint inside unexplored land fog at (480, 300) (distance > 480 > tank sight)
            val seaPlace = session.placeBlueprints(
                listOf(BlueprintPlacementRequest("seaFactory", Position(480.0, 300.0), BlueprintRecruitmentScope.GLOBAL_PLAN)),
            )
            assertTrue(seaPlace is ActionResult.Accepted, "Sea factory in unexplored fog must be accepted at planning time: $seaPlace")
            simDriver.syncHudEventsFromSession(session, null, null, false) { null }
            assertEquals(1, session.observation.constructionBlueprints.size)

            // Move tank t1 toward (480, 300) to reveal land fog -> triggers blueprint-invalidated-fog
            session.select(Position(60.0, 60.0))
            session.move(Position(480.0, 300.0))
            var notified = false
            for (step in 0 until 400) {
                session.tick()
                simDriver.syncHudEventsFromSession(session, null, null, false) { null }
                if (events.visibleNotices().any { it.kind == HudNoticeKind.WARNING } && feed.allEntries.any { it.isAlert }) {
                    notified = true
                    break
                }
            }
            assertTrue(notified, "Revealing invalid land terrain under seaFactory blueprint must push localized warning & feed alert")
            assertEquals(0, session.observation.constructionBlueprints.size)
            audio.close()
        }
    }
}
