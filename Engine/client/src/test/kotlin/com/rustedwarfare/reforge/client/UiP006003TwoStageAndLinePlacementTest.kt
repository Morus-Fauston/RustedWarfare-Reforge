package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.rustedwarfare.reforge.core.content.BuildingFootprint
import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.ConstructionProfile
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.DurabilityProfile
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.ProductionProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * UI-P006-003 regression suite covering:
 * - Two-stage touch placement (viewport-center initial preview, drag with upward finger offset,
 *   bottom-right 56x56 `×/✓/+/连排/清除` action bar, near-point 1.33s / 24 ref repeat-tap confirm).
 * - Footprint-aware dense non-overlapping line placement across 1x1 & 3x3 buildings (horizontal,
 *   vertical, diagonal), partial red-tile skipping, and top-card count/valid/cost stats.
 * - Dual-preset disambiguation: CLASSIC dual-finger direct line placement vs MODERN dual-finger
 *   pinch zoom preserved + bottom-right `连排` single-finger line drag.
 * - FORCE_DESKTOP 100% hiding of touch placement bar and unchanged desktop single-click placement.
 */
class UiP006003TwoStageAndLinePlacementTest {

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

    private fun buildPlacementScenario(): Scenario {
        val pack = loadPhaseSevenPack()
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: fixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        val baseMechFac = pack.units.getValue("mechFactory")
        val rallyFactory = UnitDefinition(
            id = "rallyFactory",
            className = "AuthoredBuilding",
            radius = 30.0,
            displayRadius = 30.0,
            totalFrames = baseMechFac.totalFrames,
            imagePath = baseMechFac.imagePath,
            imageScale = baseMechFac.imageScale,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 320,
            combat = null,
            durability = DurabilityProfile(1800.0, baseMechFac.durability?.deadImagePath),
            building = BuildingProfile(
                footprint = BuildingFootprint(-1, -1, 1, 1),
                placementFootprint = BuildingFootprint(-1, -1, 1, 3),
                foundationMovementType = MovementType.LAND,
                backImagePath = baseMechFac.building?.backImagePath,
            ),
            production = ProductionProfile(
                unitTypeIds = listOf("c_tank"),
                exitProfile = FactoryExitProfile.CUSTOM_MECH,
                speedMultiplier = 1f,
                rallyEnabled = true,
            ),
            construction = ConstructionProfile(1000L, 0.002f),
        )
        val spawns = listOf(
            UnitSpawn("b1", "p1", "builder", Position(120.0, 260.0), 0.0),
            UnitSpawn("fac1", "p1", "rallyFactory", Position(120.0, 100.0), 0.0),
            UnitSpawn("blocker", "p1", "c_turret_t1", Position(200.0, 320.0), 0.0),
            UnitSpawn("e1", "p2", "c_tank", Position(540.0, 360.0), 180.0),
        )
        return base.copy(
            scenarioId = "ui-p006-003-placement",
            unitDefinitions = pack.units + ("rallyFactory" to rallyFactory),
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = spawns,
            economyContract = EconomyContract(mapOf("p1" to 50_000L, "p2" to 20_000L)),
            combatContract = CombatContract(
                999,
                -1,
                spawns.mapIndexed { idx, sp -> sp.unitId to (200L + idx) }.toMap(),
                6000L,
            ),
        )
    }

    private fun headlessFont(): BitmapFont =
        BitmapFont(BitmapFont.BitmapFontData(), com.badlogic.gdx.utils.Array.with(TextureRegion()), true)

    private fun headlessSkin(): Skin = Skin().apply {
        add("white", TextureRegion())
        val font = headlessFont()
        add("default", Label.LabelStyle(font, Color.WHITE))
        add("default", TextField.TextFieldStyle().apply {
            this.font = font
            fontColor = Color.WHITE
        })
    }

    private fun fireTouch(actor: Actor, type: InputEvent.Type, localX: Float, localY: Float, pointer: Int = 0): Boolean {
        val ev = InputEvent().apply {
            this.type = type
            this.stageX = actor.x + localX
            this.stageY = actor.y + localY
            this.pointer = pointer
            this.button = Input.Buttons.LEFT
            this.target = actor
            this.listenerActor = actor
            this.touchFocus = false
            this.bubbles = false
        }
        actor.fire(ev)
        return ev.isHandled
    }

    private fun worldToScreen(proj: MapProjection, pos: Position): Pair<Int, Int> {
        val uiX = proj.x(pos.x).toDouble()
        val uiY = proj.y(pos.y).toDouble()
        return uiX.toInt() to (640.0 - uiY).toInt()
    }

    @Test
    fun `two-stage placement previews without blind submit, supports X cancel, check confirm, plus continuous, setRally clear, and 1_33s repeat-tap`() {
        val scenario = buildPlacementScenario()
        SandboxSession(scenario).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            var nowMs = 10_000L
            val warnings = mutableListOf<String>()
            val ownership = TouchPointerOwnership(clockMillis = { nowMs })
            val input = SandboxInput(
                session = { session },
                projection = { proj },
                uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControls = true,
                clockMillis = { nowMs },
                touchOwnership = ownership,
                onPlacementWarning = { warnings += it },
            )

            // 1. Select builder & enter Construction mode -> preview staged immediately at viewport center, ZERO tasks submitted!
            session.select(Position(120.0, 260.0))
            assertTrue(input.beginConstruction("c_turret_t1"))
            assertTrue(input.isTouchPlacementMode)
            assertTrue(input.touchPlacementSupportsContinue)
            assertTrue(input.touchPlacementSupportsLine)
            assertNotNull(input.constructionPreview, "Entering touch placement must immediately stage preview ghost")
            assertTrue(session.observation.units.single { it.unitId == "b1" }.tasks.isEmpty(), "Must NOT blind-place on enter")

            // 2. Single-finger drag moves preview (with upward finger offset) and lifting does NOT blind-place
            val (dragStartX, dragStartY) = worldToScreen(proj, Position(340.0, 260.0))
            val (dragEndX, dragEndY) = worldToScreen(proj, Position(360.0, 260.0))
            assertTrue(input.touchDown(dragStartX, dragStartY, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(dragEndX, dragEndY, 0))
            assertTrue(input.touchUp(dragEndX, dragEndY, 0, Input.Buttons.LEFT))
            assertEquals("c_turret_t1", input.constructionTypeId)
            assertTrue(session.observation.units.single { it.unitId == "b1" }.tasks.isEmpty(), "Lifting after drag must leave ghost staged")

            // 3. Clicking bottom-right `[+]` (Continue) submits build AND keeps Construction mode open!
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
            )
            bar.update(
                visible = input.isTouchPlacementMode,
                touchControls = true,
                stageWidth = 960f,
                stageHeight = 640f,
                sidebarLeftX = 728f,
                supportsContinue = input.touchPlacementSupportsContinue,
                supportsLine = input.touchPlacementSupportsLine,
                lineModeActive = input.touchPlacementLineModeActive,
                canClearRally = input.touchPlacementCanClearRally,
                confirmValid = input.touchPlacementConfirmValid,
                language = UiLanguage.ZH,
            )
            // Verify exact geometry: 56x56 buttons, 8 ref gap, flush left of sidebar (728 - 8 = 720), 8 ref from bottom
            assertEquals(56f, bar.confirmRect.width, 0.01f)
            assertEquals(56f, bar.confirmRect.height, 0.01f)
            assertEquals(8f, bar.confirmRect.y, 0.01f)
            assertEquals(720f, bar.continueRect.x + bar.continueRect.width, 0.01f)
            assertEquals(8f, bar.continueRect.x - (bar.confirmRect.x + bar.confirmRect.width), 0.01f)
            assertTrue(bar.lineActorForTest().isVisible)
            assertFalse(bar.clearRallyActorForTest().isVisible)

            fireTouch(bar.continueActorForTest(), InputEvent.Type.touchDown, 28f, 28f)
            fireTouch(bar.continueActorForTest(), InputEvent.Type.touchUp, 28f, 28f)
            assertEquals(1, session.observation.units.single { it.unitId == "b1" }.tasks.count { it.kind == UnitTaskKind.BUILD })
            assertEquals("c_turret_t1", input.constructionTypeId, "Clicking '+' must keep Construction mode open")

            // 4. Near-point repeat-tap within 1.33s / 24 ref at a new clear spot commits (keeping mode because continuousSticky)
            val secondPos = Position(420.0, 260.0)
            val (s2x, s2y) = worldToScreen(proj, secondPos)
            nowMs = 11_000L
            assertTrue(input.touchDown(s2x, s2y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(s2x, s2y, 0, Input.Buttons.LEFT))
            assertEquals(1, session.observation.units.single { it.unitId == "b1" }.tasks.count { it.kind == UnitTaskKind.BUILD })
            nowMs = 11_800L // 800ms <= 1330ms, within 24 ref
            assertTrue(input.touchDown(s2x + 5, s2y - 5, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(s2x + 5, s2y - 5, 0, Input.Buttons.LEFT))
            assertEquals(2, session.observation.units.single { it.unitId == "b1" }.tasks.count { it.kind == UnitTaskKind.BUILD }, "Repeat-tap within 1.33s / 24 ref must confirm")
            assertEquals("c_turret_t1", input.constructionTypeId, "Repeat-tap while continuousSticky stays in mode")

            // 5. Clicking `[✓]` confirms a third valid spot and EXITS Construction mode
            val thirdPos = Position(480.0, 260.0)
            val (s3x, s3y) = worldToScreen(proj, thirdPos)
            nowMs = 15_000L // > 1.33s
            assertTrue(input.touchDown(s3x, s3y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(s3x, s3y, 0, Input.Buttons.LEFT))
            fireTouch(bar.confirmActorForTest(), InputEvent.Type.touchDown, 28f, 28f)
            fireTouch(bar.confirmActorForTest(), InputEvent.Type.touchUp, 28f, 28f)
            assertNull(input.constructionTypeId, "Clicking '✓' must exit Construction mode")
            assertEquals(3, session.observation.units.single { it.unitId == "b1" }.tasks.count { it.kind == UnitTaskKind.BUILD })

            // 6. Blocked preview warning on `[✓]` stays in mode, and `[×]` cancels cleanly
            assertTrue(input.beginConstruction("c_turret_t1"))
            input.touchPlacement.setStagedWorldForTest(Position(200.0, 320.0)) // occupied by blocker turret
            assertFalse(input.touchPlacementConfirmValid)
            assertFalse(input.confirmTouchPlacement(keepMode = false))
            assertTrue(warnings.isNotEmpty(), "Confirming a blocked position must push amber warning")
            assertEquals("c_turret_t1", input.constructionTypeId, "Blocked confirm must keep mode open")
            fireTouch(bar.cancelActorForTest(), InputEvent.Type.touchDown, 28f, 28f)
            fireTouch(bar.cancelActorForTest(), InputEvent.Type.touchUp, 28f, 28f)
            assertNull(input.constructionTypeId, "Clicking '×' must exit placement mode")

            // 7. GroundAction `setRally`: hides `[+]` and `[连排]`, sets rally via `[✓]`, and shows `[清除]` when rally exists
            session.select(Position(120.0, 100.0))
            assertTrue(input.beginGroundAction("setRally"))
            assertFalse(input.touchPlacementSupportsContinue, "Ground skills / setRally must hide '+'")
            assertFalse(input.touchPlacementSupportsLine, "Ground skills / setRally must hide '连排'")
            assertFalse(input.touchPlacementCanClearRally, "No existing rally yet -> Clear button hidden")
            input.touchPlacement.setStagedWorldForTest(Position(260.0, 220.0))
            assertTrue(input.confirmTouchPlacement(keepMode = false))
            assertNotNull(session.selectedFactoryQueue?.rally)
            assertNull(input.groundActionName)

            // Re-enter setRally -> existing rally present -> `[清除]` visible and clears rally!
            assertTrue(input.beginGroundAction("setRally"))
            assertTrue(input.touchPlacementCanClearRally)
            bar.update(
                visible = true,
                touchControls = true,
                stageWidth = 960f,
                stageHeight = 640f,
                sidebarLeftX = 728f,
                supportsContinue = input.touchPlacementSupportsContinue,
                supportsLine = input.touchPlacementSupportsLine,
                lineModeActive = false,
                canClearRally = input.touchPlacementCanClearRally,
                confirmValid = input.touchPlacementConfirmValid,
                language = UiLanguage.ZH,
            )
            assertFalse(bar.continueActorForTest().isVisible)
            assertFalse(bar.lineActorForTest().isVisible)
            assertTrue(bar.clearRallyActorForTest().isVisible)
            fireTouch(bar.clearRallyActorForTest(), InputEvent.Type.touchDown, 28f, 28f)
            fireTouch(bar.clearRallyActorForTest(), InputEvent.Type.touchUp, 28f, 28f)
            assertNull(session.selectedFactoryQueue?.rally, "Clicking Clear Rally must clear existing rally")
            assertNull(input.groundActionName)
        }
    }

    @Test
    fun `line placement sampler enforces zero cell overlap for 1x1 and 3x3 footprints, skips red tiles, and computes top card stats`() {
        val scenario = buildPlacementScenario()
        SandboxSession(scenario).use { session ->
            // 1. Horizontal, vertical, and diagonal line placement for 1x1 turret (`c_turret_t1`)
            for ((label, start, end) in listOf(
                Triple("horizontal", Position(340.0, 260.0), Position(500.0, 260.0)),
                Triple("vertical", Position(480.0, 220.0), Position(480.0, 380.0)),
                Triple("diagonal", Position(340.0, 220.0), Position(480.0, 360.0)),
            )) {
                val line = checkNotNull(
                    TouchPlacementController.sampleLinePlacement(
                        session = session,
                        effectiveTypeId = "c_turret_t1",
                        isBlueprint = true,
                        start = start,
                        end = end,
                    ),
                ) { "Line preview ($label) must not be null" }
                assertTrue(line.totalCount >= 3, "Line ($label) should produce multiple buildings, got ${line.totalCount}")
                val allCells = HashSet<Pair<Int, Int>>()
                for (item in line.items) {
                    for (cell in item.cells) {
                        assertTrue(allCells.add(cell), "Line ($label) must have zero overlapping footprint cells ($cell)")
                    }
                }
            }

            // 2. Horizontal line passing right through blocker turret at (200, 320) has both valid AND blocked items!
            val lineWithBlocker = checkNotNull(
                TouchPlacementController.sampleLinePlacement(
                    session = session,
                    effectiveTypeId = "c_turret_t1",
                    isBlueprint = true,
                    start = Position(140.0, 320.0),
                    end = Position(260.0, 320.0),
                ),
            )
            assertTrue(lineWithBlocker.totalCount > lineWithBlocker.validCount, "Line over blocker must mark blocked tile(s)")
            assertTrue(lineWithBlocker.validCount >= 2, "Line over blocker must preserve surrounding valid tiles")
            assertEquals(lineWithBlocker.unitPrice * lineWithBlocker.validCount, lineWithBlocker.totalEstimatedCost)

            // 3. Large 3x3 footprint (`landFactory`) horizontal line: zero overlap & wider spacing
            val bigLine = checkNotNull(
                TouchPlacementController.sampleLinePlacement(
                    session = session,
                    effectiveTypeId = "landFactory",
                    isBlueprint = true,
                    start = Position(340.0, 280.0),
                    end = Position(540.0, 280.0),
                ),
            )
            assertTrue(bigLine.totalCount >= 2)
            val bigCells = HashSet<Pair<Int, Int>>()
            for (item in bigLine.items) {
                for (cell in item.cells) {
                    assertTrue(bigCells.add(cell), "3x3 factory line must have zero cell overlap ($cell)")
                }
            }

            // 4. TargetModeCardProjector displays `已排 N 座（合法 M）· 预计 $总价`
            val card = checkNotNull(
                HudActionProjection.projectTargetModeCard(
                    session = session,
                    constructionTypeId = null,
                    constructionPreview = lineWithBlocker.items.first(),
                    reclaimMode = false,
                    repairMode = false,
                    patrolMode = false,
                    patrolPointCount = 0,
                    groundActionName = null,
                    groundActionPreview = null,
                    sandboxPick = null,
                    touchControls = true,
                    language = UiLanguage.ZH,
                    globalBlueprintDesiredTypeId = "c_turret_t1",
                    linePlacementPreview = lineWithBlocker,
                    lineModeActive = true,
                ),
            )
            assertTrue(card.statusText.contains("已排 ${lineWithBlocker.totalCount} 座"), "Card status must show total count: ${card.statusText}")
            assertTrue(card.statusText.contains("合法 ${lineWithBlocker.validCount}"), "Card status must show valid count: ${card.statusText}")
            assertTrue(card.statusText.contains("预计"), "Card status must show estimated cost: ${card.statusText}")
            assertFalse(card.cancelHint.contains("左键") || card.cancelHint.contains("Esc"), "Touch card must not contain mouse/keyboard wording")
        }
    }

    @Test
    fun `CLASSIC dual-finger direct line vs MODERN dual-finger pinch plus line toggle, and FORCE_DESKTOP 100 percent hiding`() {
        val scenario = buildPlacementScenario()
        SandboxSession(scenario).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            proj.restoreCamera(proj.camera.copy(zoom = 1.4))
            var touchMode = true
            var settings = UserSettings(touchControlPreset = TouchControlPreset.CLASSIC)
            val ownership = TouchPointerOwnership()
            val input = SandboxInput(
                session = { session },
                projection = { proj },
                uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControlsProvider = { touchMode },
                touchOwnership = ownership,
                touchSettingsProvider = { settings },
            )

            // 1. CLASSIC preset: dual-finger during GlobalBlueprintPlacement draws & locks line directly!
            assertTrue(input.beginGlobalBlueprintPlacement("c_turret_t1"))
            val (p1x, p1y) = worldToScreen(proj, Position(140.0, 320.0))
            val (p2x, p2y) = worldToScreen(proj, Position(260.0, 320.0))
            val zoomBeforeClassic = proj.camera.zoom
            assertTrue(input.touchDown(p1x, p1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDown(p2x, p2y, 1, Input.Buttons.LEFT))
            assertNotNull(input.touchLinePlacementPreview, "CLASSIC dual touch in placement mode must activate line placement")
            assertEquals(zoomBeforeClassic, proj.camera.zoom, 1e-6, "CLASSIC dual line must not alter zoom")
            assertTrue(input.touchUp(p2x, p2y, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(p1x, p1y, 0, Input.Buttons.LEFT))
            val lockedClassic = checkNotNull(input.touchLinePlacementPreview) { "Line preview must stay locked after lifting fingers" }
            assertTrue(lockedClassic.validCount >= 2)
            assertTrue(input.confirmTouchPlacement(keepMode = false))
            assertNull(input.globalBlueprintDesiredTypeId)
            assertEquals(lockedClassic.validCount, session.observation.constructionBlueprints.size, "Only valid tiles in row must be placed (red tiles skipped)")

            // 2. MODERN preset: dual-finger keeps pinch zoom, while `连排` toggle draws row with single finger!
            settings = UserSettings(touchControlPreset = TouchControlPreset.MODERN)
            assertTrue(input.beginGlobalBlueprintPlacement("c_turret_t1"))
            val zoomBeforeModern = proj.camera.zoom
            assertTrue(input.touchDown(340, 320, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDown(460, 320, 1, Input.Buttons.LEFT))
            assertNull(input.touchLinePlacementPreview, "MODERN dual touch must NOT hijack into line placement")
            assertTrue(input.touchDragged(280, 320, 0))
            assertTrue(input.touchDragged(520, 320, 1))
            assertTrue(proj.camera.zoom > zoomBeforeModern * 1.2, "MODERN dual touch during placement must keep pinch zoom")
            assertTrue(input.touchUp(520, 320, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(280, 320, 0, Input.Buttons.LEFT))

            // Toggle `连排` ON -> single-finger drag draws row & locks -> `+` commits and keeps mode!
            assertTrue(input.toggleTouchLinePlacement())
            assertTrue(input.touchPlacementLineModeActive)
            val (m1x, m1y) = worldToScreen(proj, Position(340.0, 260.0))
            val (m2x, m2y) = worldToScreen(proj, Position(480.0, 260.0))
            val beforeBps = session.observation.constructionBlueprints.size
            assertTrue(input.touchDown(m1x, m1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(m2x, m2y, 0))
            assertTrue(input.touchUp(m2x, m2y, 0, Input.Buttons.LEFT))
            val modernLine = checkNotNull(input.touchLinePlacementPreview)
            assertTrue(modernLine.validCount >= 2)
            assertTrue(input.confirmTouchPlacement(keepMode = true))
            assertEquals("c_turret_t1", input.globalBlueprintDesiredTypeId, "Continuous '+' commit must stay in blueprint mode")
            assertEquals(beforeBps + modernLine.validCount, session.observation.constructionBlueprints.size)

            // 3. Switch to FORCE_DESKTOP -> bar 100% hidden & desktop left-click places directly!
            val bar = TouchPlacementActionBar(
                skin = headlessSkin(),
                fontsProvider = { null },
                fallbackFontProvider = { headlessFont() },
                themeProvider = UiThemeProvider { UiTheme.DEFAULT },
                touchOwnership = ownership,
                onCancel = {},
                onConfirm = {},
                onContinue = {},
                onToggleLine = {},
                onClearRally = {},
            )
            touchMode = false
            bar.update(
                visible = input.isTouchPlacementMode,
                touchControls = touchMode,
                stageWidth = 960f,
                stageHeight = 640f,
                sidebarLeftX = 728f,
                supportsContinue = true,
                supportsLine = true,
                lineModeActive = false,
                canClearRally = false,
                confirmValid = true,
                language = UiLanguage.ZH,
            )
            assertFalse(bar.isVisible, "TouchPlacementActionBar must be 100% hidden in FORCE_DESKTOP")
            assertTrue(bar.drawnActions().isEmpty())
            assertEquals(Touchable.disabled, bar.confirmActorForTest().touchable)

            // Desktop single left-click places blueprint immediately and exits!
            proj.restoreCamera(proj.camera.copy(zoom = 1.0))
            val bpsBeforeDesktop = session.observation.constructionBlueprints.size
            val (dx, dy) = worldToScreen(proj, Position(440.0, 340.0))
            assertTrue(input.touchDown(dx, dy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(dx, dy, 0, Input.Buttons.LEFT))
            assertEquals(bpsBeforeDesktop + 1, session.observation.constructionBlueprints.size, "Desktop click must place immediately")
            assertNull(input.globalBlueprintDesiredTypeId, "Desktop non-Shift placement must exit immediately")
        }
    }

    @Test
    fun `MODERN dual-finger pinch after locked line preserves full row and clears repeat-tap confirm window`() {
        val scenario = buildPlacementScenario()
        SandboxSession(scenario).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            proj.restoreCamera(proj.camera.copy(zoom = 1.2))
            var nowMs = 20_000L
            val ownership = TouchPointerOwnership(clockMillis = { nowMs })
            val input = SandboxInput(
                session = { session },
                projection = { proj },
                uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControls = true,
                clockMillis = { nowMs },
                touchOwnership = ownership,
                touchSettingsProvider = { UserSettings(touchControlPreset = TouchControlPreset.MODERN) },
            )

            // 1. MODERN line placement locked -> subsequent dual-finger pinch-zoom must NOT clobber the locked row!
            assertTrue(input.beginGlobalBlueprintPlacement("c_turret_t1"))
            assertTrue(input.toggleTouchLinePlacement())
            val (m1x, m1y) = worldToScreen(proj, Position(340.0, 260.0))
            val (m2x, m2y) = worldToScreen(proj, Position(480.0, 260.0))
            assertTrue(input.touchDown(m1x, m1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(m2x, m2y, 0))
            assertTrue(input.touchUp(m2x, m2y, 0, Input.Buttons.LEFT))
            val beforePinchLine = checkNotNull(input.touchLinePlacementPreview)
            assertTrue(beforePinchLine.totalCount >= 3, "Locked row must contain >=3 items")
            val beforePositions = beforePinchLine.items.map { it.position }

            val zoomBefore = proj.camera.zoom
            nowMs = 20_500L
            assertTrue(input.touchDown(340, 320, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDown(460, 320, 1, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(280, 320, 0))
            assertTrue(input.touchDragged(520, 320, 1))
            assertTrue(input.touchUp(520, 320, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(280, 320, 0, Input.Buttons.LEFT))
            assertTrue(proj.camera.zoom > zoomBefore * 1.15, "Pinch zoom must succeed while line is locked")

            val afterPinchLine = checkNotNull(input.touchLinePlacementPreview) { "Locked row must remain intact after pinch zoom" }
            assertEquals(beforePinchLine.totalCount, afterPinchLine.totalCount)
            assertEquals(beforePinchLine.validCount, afterPinchLine.validCount)
            assertEquals(beforePositions, afterPinchLine.items.map { it.position })
            assertTrue(input.confirmTouchPlacement(keepMode = false))
            assertEquals(beforePinchLine.validCount, session.observation.constructionBlueprints.size)

            // 2. Single-building tap -> dual-finger pan/zoom within 1.33s -> tap same screen point must NOT blind-confirm old position!
            proj.restoreCamera(proj.camera.copy(zoom = 1.2))
            session.select(Position(120.0, 260.0))
            assertTrue(input.beginConstruction("c_turret_t1"))
            val (tx, ty) = worldToScreen(proj, Position(380.0, 260.0))
            nowMs = 30_000L
            assertTrue(input.touchDown(tx, ty, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(tx, ty, 0, Input.Buttons.LEFT))
            assertEquals(0, session.observation.units.single { it.unitId == "b1" }.tasks.size)

            // Dual-finger pan/zoom 400ms later shifts the camera
            nowMs = 30_400L
            assertTrue(input.touchDown(340, 300, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDown(460, 300, 1, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(300, 260, 0))
            assertTrue(input.touchDragged(500, 260, 1))
            assertTrue(input.touchUp(500, 260, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(300, 260, 0, Input.Buttons.LEFT))

            // Wait past 180ms dual-lift suppression (300ms later, still within 1.33s of 30_000L!) and tap old screen coords
            nowMs = 30_700L
            assertTrue(input.touchDown(tx, ty, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(tx, ty, 0, Input.Buttons.LEFT))
            assertEquals(
                0,
                session.observation.units.single { it.unitId == "b1" }.tasks.size,
                "Tapping old screen coords within 1.33s after dual camera pan/zoom must NOT trigger repeat-tap confirm",
            )
            assertEquals("c_turret_t1", input.constructionTypeId)
        }
    }
}
