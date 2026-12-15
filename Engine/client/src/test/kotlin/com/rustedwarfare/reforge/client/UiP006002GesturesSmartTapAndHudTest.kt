package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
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
import kotlin.math.abs
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * UI-P006-002 regression suite covering:
 * - Dual-preset battlefield gestures (MODERN pinch+pan / single pan / inverted box / 0.25s long-press box /
 *   on-demand auto-rebounding box capsule; CLASSIC dual-finger diagonal box / left vertical zoom slider).
 * - Contextual auto-resetting `队列` capsule (left-hand hold + right-hand waypoint & toggle; tap-lock + auto-reset).
 * - Context-aware smart single-tap disambiguation (attack enemy / 0.40s inspect enemy, board transport /
 *   0.40s inspect transport, builder expedite blueprint / resume / repair, non-builder & 0.40s blueprint select,
 *   double-tap visible same-type, pure factory rally, empty-ground clear).
 * - Minimal-modifier HUD (`编队` one-shot `cohortEscort = true` command for >=2 combat units, selection-card `×`
 *   deselect button, top-bar `全军`/`基地` buttons, and 100% hiding when `FORCE_DESKTOP`).
 */
class UiP006002GesturesSmartTapAndHudTest {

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

    private fun buildRichTouchScenario(extraSpawns: List<UnitSpawn> = emptyList()): Scenario {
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
        val spawns = buildList {
            add(UnitSpawn("b1", "p1", "builder", Position(130.0, 290.0), 0.0))
            add(UnitSpawn("t1", "p1", "c_tank", Position(130.0, 360.0), 0.0))
            add(UnitSpawn("t2", "p1", "c_tank", Position(190.0, 360.0), 0.0))
            add(UnitSpawn("fac1", "p1", "rallyFactory", Position(150.0, 150.0), 0.0))
            add(UnitSpawn("tur1", "p1", "c_turret_t1", Position(240.0, 150.0), 0.0))
            add(UnitSpawn("e1", "p2", "c_tank", Position(520.0, 360.0), 180.0))
            addAll(extraSpawns)
        }
        return base.copy(
            scenarioId = "ui-p006-002-rich-touch",
            unitDefinitions = pack.units + ("rallyFactory" to rallyFactory),
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = spawns,
            economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 20_000L)),
            combatContract = CombatContract(
                777,
                -1,
                spawns.mapIndexed { idx, sp -> sp.unitId to (100L + idx) }.toMap(),
                5000L,
            ),
        )
    }

    private fun headlessFont(): BitmapFont {
        val data = BitmapFont.BitmapFontData()
        return BitmapFont(data, com.badlogic.gdx.utils.Array.with(TextureRegion()), true)
    }

    private fun headlessSkin(): Skin = Skin().apply {
        add("white", TextureRegion())
        val font = headlessFont()
        add("default", Label.LabelStyle(font, Color.WHITE))
        add("default", TextField.TextFieldStyle().apply {
            this.font = font
            fontColor = Color.WHITE
        })
    }

    private fun fireTouch(
        actor: Actor,
        type: InputEvent.Type,
        localX: Float,
        localY: Float,
        pointer: Int,
        button: Int = Input.Buttons.LEFT,
    ): Boolean {
        val ev = InputEvent().apply {
            this.type = type
            this.stageX = actor.x + localX
            this.stageY = actor.y + localY
            this.pointer = pointer
            this.button = button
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
    fun `MODERN preset supports midpoint-anchored pinch zoom plus dual pan, single pan, inverted box, 0_25s long-press box, and auto-rebounding box capsule`() {
        val scenario = buildRichTouchScenario()
        val recordedActions = mutableListOf<Map<String, Any?>>()
        val evidence = ClientEvidence { kind, values ->
            if (kind == "action") recordedActions += values
        }
        SandboxSession(scenario, evidence = evidence).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            proj.restoreCamera(proj.camera.copy(zoom = 1.5))
            var settings = UserSettings(touchControlPreset = TouchControlPreset.MODERN)
            var nowMs = 10_000L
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
                touchSettingsProvider = { settings },
            )

            // 1. Dual-finger pinch zoom-in preserving midpoint world anchor + simultaneous pan
            val zoomBefore = proj.camera.zoom
            val midBeforeWorld = checkNotNull(proj.toWorld(400.0, 320.0))
            assertTrue(input.touchDown(350, 320, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDown(450, 320, 1, Input.Buttons.LEFT))
            // Spread fingers symmetrically around (400, 320) -> 2x distance -> zoom increases, midpoint stays anchored
            assertTrue(input.touchDragged(300, 320, 0))
            assertTrue(input.touchDragged(500, 320, 1))
            assertTrue(proj.camera.zoom > zoomBefore * 1.4, "Pinch spread must zoom in smoothly")
            val midAfterPinchWorld = checkNotNull(proj.toWorld(400.0, 320.0))
            assertTrue(abs(midAfterPinchWorld.x - midBeforeWorld.x) < 12.0, "Midpoint anchor X must remain stable during pinch")
            assertTrue(abs(midAfterPinchWorld.y - midBeforeWorld.y) < 12.0, "Midpoint anchor Y must remain stable during pinch")
            // Shift both fingers right together -> simultaneous dual-finger pan
            val centerBeforeDualPan = proj.camera.center
            assertTrue(input.touchDragged(360, 320, 0))
            assertTrue(input.touchDragged(560, 320, 1))
            assertNotEquals(centerBeforeDualPan.x, proj.camera.center.x, "Dual-finger translation must pan camera")
            assertTrue(input.touchUp(560, 320, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(360, 320, 0, Input.Buttons.LEFT))
            assertTrue(ownership.isSingleTapSuppressed(), "Dual release must engage 180ms single-tap suppression")

            // Advance past suppression window
            nowMs += 300L

            // 2. Single-finger drag in default PAN mode moves camera without creating a selection box
            val centerBeforeSinglePan = proj.camera.center
            assertTrue(input.touchDown(400, 300, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(480, 300, 0))
            assertNull(input.box, "PAN mode single drag must not enter box select")
            assertNotEquals(centerBeforeSinglePan.x, proj.camera.center.x, "Single-finger drag in PAN mode must pan camera")
            assertTrue(input.touchUp(480, 300, 0, Input.Buttons.LEFT))

            // 3. Long-press 0.25s on empty ground enters box select with ring feedback and selects units
            proj.restoreCamera(proj.camera.copy(zoom = 1.0))
            val (t1x, t1y) = worldToScreen(proj, Position(130.0, 360.0))
            val (t2x, t2y) = worldToScreen(proj, Position(190.0, 360.0))
            val startX = (t1x - 45).coerceAtLeast(10)
            val startY = (t1y - 45).coerceAtLeast(10)
            assertTrue(input.touchDown(startX, startY, 0, Input.Buttons.LEFT))
            input.tickTouchGestures(0.12f)
            val ring = input.touchLongPressRing
            assertNotNull(ring, "Charging ring must appear during empty-ground long press")
            assertTrue(ring!!.isBoxCharge)
            input.tickTouchGestures(0.16f) // total 0.28s >= 0.25s
            assertNotNull(input.box, "0.25s empty-ground long-press must enter box-select mode")
            assertTrue(input.touchDragged(t2x + 40, t2y + 40, 0))
            assertTrue(input.touchUp(t2x + 40, t2y + 40, 0, Input.Buttons.LEFT))
            assertEquals(setOf("t1", "t2"), session.selectedIds, "Long-press box select must capture t1 and t2")

            // 4. Auto-rebounding on-demand `框选` capsule (tap once -> 1 box -> auto-rebounds to OFF; hold -> release)
            session.clearSelection()
            assertTrue(input.touchGestures.shouldShowBoxSelectCapsule(hasActiveTargetState = false))
            assertTrue(input.touchGestures.onBoxCapsuleDown(0))
            input.touchGestures.onBoxCapsuleUp(0, inside = true, cancelled = false)
            assertEquals(TouchBoxSelectModeState.ARMED_ONCE, input.touchGestures.boxSelectModeState)
            assertTrue(input.touchDown(startX, startY, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(t2x + 40, t2y + 40, 0))
            assertNotNull(input.box)
            assertTrue(input.touchUp(t2x + 40, t2y + 40, 0, Input.Buttons.LEFT))
            assertEquals(setOf("t1", "t2"), session.selectedIds)
            assertEquals(TouchBoxSelectModeState.OFF, input.touchGestures.boxSelectModeState, "One-shot box capsule must auto-rebound to OFF")

            // Left-hand hold `框选` (pointer 0) + right-hand box drag (pointer 1)
            session.clearSelection()
            assertTrue(input.touchGestures.onBoxCapsuleDown(0))
            assertEquals(TouchBoxSelectModeState.HELD, input.touchGestures.boxSelectModeState)
            assertTrue(input.touchDown(startX, startY, 1, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(t2x + 40, t2y + 40, 1))
            assertTrue(input.touchUp(t2x + 40, t2y + 40, 1, Input.Buttons.LEFT))
            assertEquals(setOf("t1", "t2"), session.selectedIds)
            input.touchGestures.onBoxCapsuleUp(0, inside = true, cancelled = false)
            assertEquals(TouchBoxSelectModeState.OFF, input.touchGestures.boxSelectModeState)

            // 5. Inverted setting `TouchSingleDragMode.BOX_SELECT` directly boxes on single drag & hides `框选` capsule
            session.clearSelection()
            settings = settings.copy(touchSingleFingerDragMode = TouchSingleDragMode.BOX_SELECT)
            assertFalse(input.touchGestures.shouldShowBoxSelectCapsule(hasActiveTargetState = false))
            assertTrue(input.touchDown(startX, startY, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(t2x + 40, t2y + 40, 0))
            assertNotNull(input.box)
            assertTrue(input.touchUp(t2x + 40, t2y + 40, 0, Input.Buttons.LEFT))
            assertEquals(setOf("t1", "t2"), session.selectedIds)
        }
    }

    @Test
    fun `CLASSIC preset supports dual-finger diagonal box select and left vertical zoom slider with zero overlap`() {
        val scenario = buildRichTouchScenario()
        val recordedActions = mutableListOf<Map<String, Any?>>()
        val evidence = ClientEvidence { kind, values ->
            if (kind == "action") recordedActions += values
        }
        SandboxSession(scenario, evidence = evidence).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            val settings = UserSettings(touchControlPreset = TouchControlPreset.CLASSIC)
            assertTrue(settings.touchZoomSliderEnabled)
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
                touchSettingsProvider = { settings },
            )

            // 1. CLASSIC dual-finger diagonal box select captures units between fingers A & B
            assertFalse(input.touchGestures.shouldShowBoxSelectCapsule(hasActiveTargetState = false))
            val (t1x, t1y) = worldToScreen(proj, Position(130.0, 360.0))
            val (t2x, t2y) = worldToScreen(proj, Position(190.0, 360.0))
            assertTrue(input.touchDown((t1x - 40).coerceAtLeast(10), (t1y - 40).coerceAtLeast(10), 0, Input.Buttons.LEFT))
            assertTrue(input.touchDown(t2x + 40, t2y + 40, 1, Input.Buttons.LEFT))
            assertNotNull(input.box, "CLASSIC dual touch must expose diagonal selection box")
            assertTrue(input.touchUp(t2x + 40, t2y + 40, 1, Input.Buttons.LEFT))
            assertEquals(setOf("t1", "t2"), session.selectedIds, "CLASSIC dual-finger box must select t1 and t2")
            assertTrue(input.touchUp((t1x - 40).coerceAtLeast(10), (t1y - 40).coerceAtLeast(10), 0, Input.Buttons.LEFT))

            // 2. Classic left vertical zoom slider zooms continuously and never overlaps queue capsule
            val skin = headlessSkin()
            val font = headlessFont()
            val leftControls = TouchHudLeftControls(
                skin = skin,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                themeProvider = UiThemeProvider { UiTheme.DEFAULT },
                touchOwnership = ownership,
                gesturesProvider = { input.touchGestures },
                projectionProvider = { proj },
                cameraTakeover = {},
                onStateMutated = {},
                smoothZoomEnabled = false,
            )
            leftControls.update(
                visible = true,
                touchControls = true,
                stageWidth = 960f,
                stageHeight = 640f,
                sysBarBottomY = 604f,
                debugBottomY = null,
                joystickActive = true,
                groupBarVisible = true,
                hasControllableSelection = true,
                hasActiveTargetState = false,
                settings = settings,
                language = UiLanguage.ZH,
            )
            assertTrue(leftControls.isVisible)
            assertEquals(44f, leftControls.sliderRect.width, 0.01f, "Slider invisible hit band must be 44 ref wide")
            assertTrue(leftControls.sliderRect.y >= 202f - 0.1f, "Slider must sit strictly above joystick area")
            assertFalse(leftControls.sliderRect.overlaps(leftControls.queueRect), "Zoom slider and Queue capsule must never overlap")
            assertFalse(leftControls.boxActorForTest().isVisible, "Box capsule must stay hidden in CLASSIC preset")

            val sliderActor = leftControls.sliderActorForTest()
            assertTrue(fireTouch(sliderActor, InputEvent.Type.touchDown, 22f, sliderActor.height - 20f, pointer = 0))
            val highZoom = proj.camera.zoom
            assertTrue(fireTouch(sliderActor, InputEvent.Type.touchDragged, 22f, 20f, pointer = 0))
            val lowZoom = proj.camera.zoom
            assertTrue(highZoom > lowZoom * 1.3, "Dragging zoom slider down must zoom out continuously (high=$highZoom, low=$lowZoom)")
            fireTouch(sliderActor, InputEvent.Type.touchUp, 22f, 20f, pointer = 0)
            assertNull(ownership.ownerOf(0))
        }
    }

    @Test
    fun `Queue capsule supports left-hand hold plus right-hand waypoint and toggle, tap-lock, and auto-resets on selection change`() {
        val scenario = buildRichTouchScenario()
        val recordedActions = mutableListOf<Map<String, Any?>>()
        val evidence = ClientEvidence { kind, values ->
            if (kind == "action") recordedActions += values
        }
        SandboxSession(scenario, evidence = evidence).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            val settings = UserSettings(touchControlPreset = TouchControlPreset.MODERN)
            var nowMs = 30_000L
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
                touchSettingsProvider = { settings },
            )

            // Select t1 via single tap
            val (t1x, t1y) = worldToScreen(proj, Position(130.0, 360.0))
            assertTrue(input.touchDown(t1x, t1y, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(t1x, t1y, 1, Input.Buttons.LEFT))
            assertEquals(setOf("t1"), session.selectedIds)

            // Issue initial move order
            val (m1x, m1y) = worldToScreen(proj, Position(260.0, 360.0))
            assertTrue(input.touchDown(m1x, m1y, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(m1x, m1y, 1, Input.Buttons.LEFT))

            // Hold Queue capsule with pointer 0 while right hand (pointer 1) appends second waypoint!
            assertTrue(input.touchGestures.onQueueCapsuleDown(0))
            assertTrue(input.shift(), "Active touch queue capsule must drive SandboxInput.shift()")
            val (m2x, m2y) = worldToScreen(proj, Position(340.0, 360.0))
            assertTrue(input.touchDown(m2x, m2y, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(m2x, m2y, 1, Input.Buttons.LEFT))
            val tasksAfterAppend = session.observation.units.single { it.unitId == "t1" }.tasks
            assertTrue(tasksAfterAppend.size >= 2, "Holding Queue + tapping ground must append second move waypoint (tasks=${tasksAfterAppend.size})")

            // Still holding Queue (pointer 0), tap t2 with pointer 1 -> TOGGLE adds t2 to selection!
            val (t2x, t2y) = worldToScreen(proj, Position(190.0, 360.0))
            assertTrue(input.touchDown(t2x, t2y, 1, Input.Buttons.LEFT))
            assertTrue(input.touchUp(t2x, t2y, 1, Input.Buttons.LEFT))
            assertEquals(setOf("t1", "t2"), session.selectedIds, "Holding Queue + tapping own unit must TOGGLE add it")

            // Releasing pointer 0 turns Queue OFF cleanly because it was used while held
            input.touchGestures.onQueueCapsuleUp(0, inside = true, cancelled = false)
            assertEquals(TouchQueueModifierState.OFF, input.touchGestures.queueModifierState)

            // Clean tap on Queue locks it (LOCKED); switching selection via non-queue tap auto-resets to OFF
            assertTrue(input.touchGestures.onQueueCapsuleDown(0))
            input.touchGestures.onQueueCapsuleUp(0, inside = true, cancelled = false)
            assertEquals(TouchQueueModifierState.LOCKED, input.touchGestures.queueModifierState)

            // Tap builder b1 after clearing or externally switching selection -> auto-resets LOCKED -> OFF
            session.select(Position(130.0, 290.0))
            input.tickTouchGestures(0.016f)
            assertEquals(TouchQueueModifierState.OFF, input.touchGestures.queueModifierState, "Switching selection must auto-reset locked Queue modifier")

            // Lock again, then clear selection -> auto-resets LOCKED -> OFF
            assertTrue(input.touchGestures.onQueueCapsuleDown(0))
            input.touchGestures.onQueueCapsuleUp(0, inside = true, cancelled = false)
            assertEquals(TouchQueueModifierState.LOCKED, input.touchGestures.queueModifierState)
            session.clearSelection()
            input.tickTouchGestures(0.016f)
            assertEquals(TouchQueueModifierState.OFF, input.touchGestures.queueModifierState, "Empty selection must auto-reset locked Queue modifier")
        }
    }

    @Test
    fun `smart single-tap disambiguates attack vs inspect, blueprint expedite vs select, double-tap same-type, and factory rally`() {
        val scenario = buildRichTouchScenario()
        val recordedActions = mutableListOf<Map<String, Any?>>()
        val evidence = ClientEvidence { kind, values ->
            if (kind == "action") recordedActions += values
        }
        SandboxSession(scenario, evidence = evidence).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            val settings = UserSettings(touchControlPreset = TouchControlPreset.MODERN)
            var nowMs = 40_000L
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
                touchSettingsProvider = { settings },
            )

            // 1. Select armed tank t1 -> tap enemy e1 -> ATTACK without losing selection!
            val (t1x, t1y) = worldToScreen(proj, Position(130.0, 360.0))
            val (e1x, e1y) = worldToScreen(proj, Position(520.0, 360.0))
            assertTrue(input.touchDown(t1x, t1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(t1x, t1y, 0, Input.Buttons.LEFT))
            assertEquals("t1", session.selectedId)

            assertTrue(input.touchDown(e1x, e1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(e1x, e1y, 0, Input.Buttons.LEFT))
            assertEquals("t1", session.selectedId, "Tapping enemy with armed unit must keep selection")
            assertEquals(
                UnitTaskKind.ATTACK,
                session.observation.units.single { it.unitId == "t1" }.tasks.firstOrNull()?.kind,
                "Tapping enemy with armed unit must issue ATTACK",
            )

            // 2. Long-press 0.40s on enemy e1 -> switches selection to inspect e1!
            assertTrue(input.touchDown(e1x, e1y, 0, Input.Buttons.LEFT))
            input.tickTouchGestures(0.42f)
            assertTrue(input.touchUp(e1x, e1y, 0, Input.Buttons.LEFT))
            assertEquals("e1", session.selectedId, "0.40s long-press on enemy must switch selection to inspect enemy")

            // Tapping empty ground while enemy is selected clears selection
            val (gx, gy) = worldToScreen(proj, Position(360.0, 260.0))
            assertTrue(input.touchDown(gx, gy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(gx, gy, 0, Input.Buttons.LEFT))
            assertNull(session.selectedId, "Empty ground tap while inspecting enemy must clear selection")

            // 3. Double-tap (within 380ms / 24 ref) on own tank t1 -> selects all visible c_tank (t1 & t2)!
            nowMs = 42_000L
            assertTrue(input.touchDown(t1x, t1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(t1x, t1y, 0, Input.Buttons.LEFT))
            assertEquals(setOf("t1"), session.selectedIds)
            nowMs = 42_200L
            assertTrue(input.touchDown(t1x + 4, t1y - 4, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(t1x + 4, t1y - 4, 0, Input.Buttons.LEFT))
            assertEquals(setOf("t1", "t2"), session.selectedIds, "Double-tap on own unit must select all visible same-type units")

            // 4. Place a pending blueprint: builder tap -> expedite; empty tap or 0.40s long-press -> select blueprint!
            val bpPos = Position(320.0, 200.0)
            val placed = session.placeBlueprints(
                listOf(BlueprintPlacementRequest("c_turret_t1", bpPos, BlueprintRecruitmentScope.GLOBAL_PLAN)),
            )
            assertTrue(placed is ActionResult.Accepted)
            val bp = checkNotNull(session.observation.constructionBlueprints.firstOrNull())
            val (bpx, bpy) = worldToScreen(proj, bp.position)

            // Empty selection tap on blueprint -> selects blueprint!
            session.clearSelection()
            assertTrue(input.touchDown(bpx, bpy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(bpx, bpy, 0, Input.Buttons.LEFT))
            assertEquals(bp.blueprintId, session.selectedBlueprintId, "Tapping blueprint when empty must select blueprint")

            // Select builder b1 -> tap blueprint -> expedites blueprint (builder stays selected)!
            val (b1x, b1y) = worldToScreen(proj, Position(130.0, 290.0))
            assertTrue(input.touchDown(b1x, b1y, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(b1x, b1y, 0, Input.Buttons.LEFT))
            assertEquals("b1", session.selectedId)
            assertTrue(input.touchDown(bpx, bpy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(bpx, bpy, 0, Input.Buttons.LEFT))
            assertEquals("b1", session.selectedId, "Builder tapping blueprint must expedite rather than switch selection")
            assertNull(session.selectedBlueprintId)
            val b1Tasks = session.observation.units.single { it.unitId == "b1" }.tasks
            assertTrue(b1Tasks.any { it.kind == UnitTaskKind.BUILD && it.blueprintId == bp.blueprintId }, "Builder must receive expedited blueprint BUILD task")

            // Builder selected + 0.40s long-press on blueprint -> inspects/selects blueprint!
            assertTrue(input.touchDown(bpx, bpy, 0, Input.Buttons.LEFT))
            input.tickTouchGestures(0.42f)
            assertTrue(input.touchUp(bpx, bpy, 0, Input.Buttons.LEFT))
            assertEquals(bp.blueprintId, session.selectedBlueprintId, "0.40s long-press on blueprint must select blueprint even when builder was selected")

            // 5. Pure factory selection tapping empty ground sets rally point
            val (fx, fy) = worldToScreen(proj, Position(150.0, 150.0))
            assertTrue(input.touchDown(fx, fy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(fx, fy, 0, Input.Buttons.LEFT))
            assertEquals("fac1", session.selectedId)
            val rallyPos = Position(260.0, 260.0)
            val (rx, ry) = worldToScreen(proj, rallyPos)
            assertTrue(input.touchDown(rx, ry, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(rx, ry, 0, Input.Buttons.LEFT))
            assertEquals("fac1", session.selectedId)
            assertNotNull(session.selectedFactoryQueue?.rally, "Pure factory empty-ground tap must set rally point")

            // 6. Static non-factory building (turret) tapping empty ground clears selection
            val (turx, tury) = worldToScreen(proj, Position(240.0, 150.0))
            assertTrue(input.touchDown(turx, tury, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(turx, tury, 0, Input.Buttons.LEFT))
            assertEquals("tur1", session.selectedId)
            assertTrue(input.touchDown(gx, gy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(gx, gy, 0, Input.Buttons.LEFT))
            assertNull(session.selectedId, "Static non-factory building empty-ground tap must clear selection")
        }
    }

    @Test
    fun `smart tap boards own transport on tap and inspects transport on 0_40s long press`() {
        val base = ControlledScenario.load(fixturesDir().resolve("platform-basics/maintenance"))
        val loaded = ContentLoader.loadContentPack(fixturesDir().resolve("authored-roles/package"))
        check(loaded is ContentResult.Success<LoadedContentPack>)
        val pack = loaded.value
        val carrierPos = Position(210.0, 230.0)
        val scoutPos = Position(160.0, 230.0)
        val scene = base.copy(
            unitDefinitions = pack.units,
            units = listOf(
                UnitSpawn("support", "p1", "support_hover", carrierPos, 90.0),
                UnitSpawn("cargo1", "p1", "scout_hull", scoutPos, 90.0),
                UnitSpawn("foe_watch", "p2", "scout_hull", Position(420.0, 230.0), 270.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("support" to 8L, "cargo1" to 9L, "foe_watch" to 10L), 11L),
            maintenanceContract = null,
            economyContract = EconomyContract(base.players.associate { it.playerId to 4000L }),
        )
        SandboxSession(scene).use { session ->
            val worldW = (scene.map.widthTiles * scene.map.tileWidth).toDouble()
            val worldH = (scene.map.heightTiles * scene.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            val input = SandboxInput(
                session = { session },
                projection = { proj },
                uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControls = true,
            )

            // Select scout -> tap own transport -> issues LOAD_INTO!
            val (sx, sy) = worldToScreen(proj, scoutPos)
            val (cx, cy) = worldToScreen(proj, carrierPos)
            assertTrue(input.touchDown(sx, sy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(sx, sy, 0, Input.Buttons.LEFT))
            assertEquals("cargo1", session.selectedId)

            assertTrue(input.touchDown(cx, cy, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(cx, cy, 0, Input.Buttons.LEFT))
            assertEquals("cargo1", session.selectedId)
            assertEquals(
                UnitTaskKind.LOAD_INTO,
                session.observation.units.single { it.unitId == "cargo1" }.tasks.firstOrNull()?.kind,
                "Tapping own transport with carryable unit must issue LOAD_INTO",
            )

            // Long-press 0.40s on transport -> switches selection to transport!
            assertTrue(input.touchDown(cx, cy, 0, Input.Buttons.LEFT))
            input.tickTouchGestures(0.42f)
            assertTrue(input.touchUp(cx, cy, 0, Input.Buttons.LEFT))
            assertEquals("support", session.selectedId, "0.40s long-press on own transport must select transport")
        }
    }

    @Test
    fun `FormationMove common command, selection card clear X, top-bar shortcuts, and FORCE_DESKTOP 100 percent hiding`() {
        val scenario = buildRichTouchScenario()
        val recordedActions = mutableListOf<Map<String, Any?>>()
        val evidence = ClientEvidence { kind, values ->
            if (kind == "action") recordedActions += values
        }
        SandboxSession(scenario, evidence = evidence).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            var touchMode = true
            val input = SandboxInput(
                session = { session },
                projection = { proj },
                uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControlsProvider = { touchMode },
            )

            // Select 2 combat tanks (t1 & t2)
            session.selectBox(Position(100.0, 330.0), Position(220.0, 390.0))
            assertEquals(setOf("t1", "t2"), session.selectedIds)
            assertTrue(session.canFormationMove)

            // Touch common bar exposes `choose-formation-deploy` (without hotkey) and desktop exposes it with `F`.
            val touchActions = HudActionProjection.projectActionList(session, touchControls = true, formationMoveMode = false)
            assertTrue(touchActions.commonCommands.any { it.id == "choose-formation-deploy" && it.hotkey.isEmpty() })
            val desktopActions = HudActionProjection.projectActionList(session, touchControls = false, formationMoveMode = false)
            assertTrue(desktopActions.commonCommands.any { it.id == "choose-formation-deploy" && it.hotkey == "F" })

            // Dispatch `choose-formation-move` -> enters FormationMove -> tap ground -> MoveAction(cohortEscort=true) + auto-exits!
            HudCommandDispatcher.dispatchCommonCommand(session, input, null, "choose-formation-move")
            assertTrue(input.formationMoveMode)
            val card = HudActionProjection.projectTargetModeCard(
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
                touchControls = true,
                formationMoveMode = true,
            )
            assertNotNull(card)
            val (tx, ty) = worldToScreen(proj, Position(360.0, 360.0))
            assertTrue(input.touchDown(tx, ty, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(tx, ty, 0, Input.Buttons.LEFT))
            assertFalse(input.formationMoveMode, "One-shot FormationMove must auto-exit after dispatch")
            val t1Task = session.observation.units.single { it.unitId == "t1" }.tasks.firstOrNull()
            assertEquals(UnitTaskKind.MOVE, t1Task?.kind)
            assertTrue(
                recordedActions.any { it["type"] == "MoveAction" && it["unitId"] == "t1" && it["cohortEscort"] == true },
                "FormationMove must dispatch MoveAction with cohortEscort = true (recorded=$recordedActions)",
            )

            // HUD Overlay: `×` clear button (>= 36x36), top-bar `全军` & `基地` visible in touch mode, 100% hidden in FORCE_DESKTOP!
            val skin = headlessSkin()
            val font = headlessFont()
            var cleared = 0
            var allCombatClicked = 0
            var focusBaseClicked = 0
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
                    override fun onClearSelection() {
                        cleared++
                        session.clearSelection()
                    }
                    override fun onSelectAllCombatUnits() {
                        allCombatClicked++
                        session.selectAllCombatUnits()
                    }
                    override fun onFocusBase() {
                        focusBaseClicked++
                        session.findHomeFocusPosition()?.let(proj::centerBattlefieldOn)
                    }
                },
                touchControlsProvider = { touchMode },
            )
            val leftControls = TouchHudLeftControls(
                skin = skin,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                themeProvider = UiThemeProvider { UiTheme.DEFAULT },
                touchOwnership = input.touchOwnership,
                gesturesProvider = { input.touchGestures },
                projectionProvider = { proj },
                cameraTakeover = {},
                onStateMutated = {},
            )
            val hudEvents = HudEventStream()
            val snap = HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL, UiLanguage.ZH)
            overlay.update(960f, 640f, worldW, worldH, snap, hudEvents, 0f)
            leftControls.update(
                visible = true,
                touchControls = touchMode,
                stageWidth = 960f,
                stageHeight = 640f,
                sysBarBottomY = overlay.layout.systemBarRect.y,
                debugBottomY = null,
                joystickActive = false,
                groupBarVisible = true,
                hasControllableSelection = true,
                hasActiveTargetState = false,
                settings = UserSettings(touchControlPreset = TouchControlPreset.MODERN),
                language = UiLanguage.ZH,
            )

            val clearBtn = overlay.touchClearSelectionActorForTest()
            val allBtn = overlay.touchAllCombatActorForTest()
            val baseBtn = overlay.touchFocusBaseActorForTest()
            assertTrue(clearBtn.isVisible && clearBtn.touchable == Touchable.enabled)
            assertTrue(clearBtn.width >= 36f && clearBtn.height >= 36f, "Clear X hit target must be >= 36x36 ref")
            assertTrue(allBtn.isVisible && allBtn.width >= 36f)
            assertTrue(baseBtn.isVisible && baseBtn.width >= 36f)
            assertTrue(leftControls.isVisible)

            // Tap selection card `×` -> clears selection!
            fireTouch(clearBtn, InputEvent.Type.touchDown, 18f, 18f, pointer = 0)
            fireTouch(clearBtn, InputEvent.Type.touchUp, 18f, 18f, pointer = 0)
            assertEquals(1, cleared)
            assertTrue(session.selectedIds.isEmpty())

            // Tap top-bar `全军` -> selects both combat tanks!
            fireTouch(allBtn, InputEvent.Type.touchDown, 18f, 14f, pointer = 0)
            fireTouch(allBtn, InputEvent.Type.touchUp, 18f, 14f, pointer = 0)
            assertEquals(1, allCombatClicked)
            assertEquals(setOf("t1", "t2"), session.selectedIds)

            // Tap top-bar `基地` -> centers camera on home base!
            proj.restoreCamera(proj.camera.copy(zoom = 2.0))
            proj.centerBattlefieldOn(Position(500.0, 500.0))
            val beforeFocus = proj.camera.center
            fireTouch(baseBtn, InputEvent.Type.touchDown, 18f, 14f, pointer = 0)
            fireTouch(baseBtn, InputEvent.Type.touchUp, 18f, 14f, pointer = 0)
            assertEquals(1, focusBaseClicked)
            assertNotEquals(beforeFocus, proj.camera.center)

            // Switch to FORCE_DESKTOP (`touchMode = false`) -> 100% of touch-only HUD controls disappear!
            touchMode = false
            val snapAfter = HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL, UiLanguage.ZH)
            overlay.update(960f, 640f, worldW, worldH, snapAfter, hudEvents, 0f)
            leftControls.update(
                visible = true,
                touchControls = touchMode,
                stageWidth = 960f,
                stageHeight = 640f,
                sysBarBottomY = overlay.layout.systemBarRect.y,
                debugBottomY = null,
                joystickActive = false,
                groupBarVisible = true,
                hasControllableSelection = true,
                hasActiveTargetState = false,
                settings = UserSettings(touchControlPreset = TouchControlPreset.CLASSIC),
                language = UiLanguage.ZH,
            )
            assertFalse(clearBtn.isVisible, "Selection card X must be hidden in desktop mode")
            assertFalse(allBtn.isVisible, "Top-bar All Combat must be hidden in desktop mode")
            assertFalse(baseBtn.isVisible, "Top-bar Base must be hidden in desktop mode")
            assertFalse(leftControls.isVisible, "Left touch controls (slider/capsules) must be 100% hidden in desktop mode")
            assertTrue(leftControls.drawnActions().isEmpty())
            val overlayActionIds = overlay.drawnActions().map { it.actionId }.toSet()
            assertFalse("touch-clear-selection" in overlayActionIds)
            assertFalse("touch-all-combat" in overlayActionIds)
            assertFalse("touch-focus-base" in overlayActionIds)
        }
    }

    @Test
    fun `B-1 trailing finger drag after dual pinch first-finger lift causes zero camera jump and third finger plus touchCancelled are safe`() {
        val scenario = buildRichTouchScenario()
        SandboxSession(scenario).use { session ->
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val proj = MapProjection(worldW, worldH, MapArea(0.0, 0.0, 960.0, 640.0))
            proj.restoreCamera(proj.camera.copy(zoom = 1.6))
            val settings = UserSettings(touchControlPreset = TouchControlPreset.MODERN)
            var nowMs = 50_000L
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
                touchSettingsProvider = { settings },
            )

            assertTrue(input.touchDown(320, 320, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDown(480, 320, 1, Input.Buttons.LEFT))
            // 3rd finger must be ignored without corrupting active dual gesture
            assertFalse(input.touchDown(600, 200, 2, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(280, 320, 0))
            assertTrue(input.touchDragged(520, 320, 1))
            assertFalse(input.touchUp(600, 200, 2, Input.Buttons.LEFT))
            assertTrue(ownership.isDualBattlefieldActive)

            // Lift first finger (pointer 1) -> camera must freeze against trailing movement of pointer 0!
            assertTrue(input.touchUp(520, 320, 1, Input.Buttons.LEFT))
            val frozenCenter = proj.camera.center
            val frozenZoom = proj.camera.zoom
            assertTrue(input.touchDragged(400, 260, 0))
            assertTrue(input.touchDragged(450, 220, 0))
            assertEquals(frozenCenter, proj.camera.center, "Trailing finger drag after first dual lift must not jump camera center")
            assertEquals(frozenZoom, proj.camera.zoom, 1e-6, "Trailing finger drag after first dual lift must not change zoom")
            assertTrue(input.touchUp(450, 220, 0, Input.Buttons.LEFT))

            // Hold Queue capsule + active touch, then system touchCancelled -> clears everything cleanly
            nowMs += 300L
            assertTrue(input.touchGestures.onQueueCapsuleDown(0))
            assertTrue(input.touchDown(300, 300, 1, Input.Buttons.LEFT))
            input.touchCancelled(300, 300, 1, Input.Buttons.LEFT)
            assertEquals(0, ownership.activePointerCount)
            assertEquals(TouchQueueModifierState.OFF, input.touchGestures.queueModifierState)
            assertNull(input.box)
        }
    }

    @Test
    fun `B-2 mixed builder plus combat selection repairs or resumes with builder while moving non-builders to target`() {
        val scenario = buildRichTouchScenario()
        val recordedActions = mutableListOf<Map<String, Any?>>()
        val evidence = ClientEvidence { kind, values ->
            if (kind == "action") recordedActions += values
        }
        SandboxSession(scenario, evidence = evidence).use { session ->
            // 1. Mixed {b1, t1} tapping pending blueprint -> b1 expedites, t1 moves
            val bpPos = Position(320.0, 200.0)
            assertTrue(
                session.placeBlueprints(
                    listOf(BlueprintPlacementRequest("c_turret_t1", bpPos, BlueprintRecruitmentScope.GLOBAL_PLAN)),
                ) is ActionResult.Accepted,
            )
            val bp = checkNotNull(session.observation.constructionBlueprints.firstOrNull())
            session.selectBox(Position(100.0, 260.0), Position(160.0, 390.0))
            assertEquals(setOf("b1", "t1"), session.selectedIds)
            val bpOutcome = session.smartTouchTap(bp.position)
            assertEquals(SmartTouchTapOutcome.ORDER_ISSUED, bpOutcome)
            assertTrue(session.observation.units.single { it.unitId == "b1" }.tasks.any { it.kind == UnitTaskKind.BUILD && it.blueprintId == bp.blueprintId })
            assertEquals(UnitTaskKind.MOVE, session.observation.units.single { it.unitId == "t1" }.tasks.firstOrNull()?.kind)

            // 2. Create a real under-construction building via b1 build + tick until site spawns, then stop b1
            session.select(Position(130.0, 290.0))
            assertTrue(session.build("c_turret_t1", Position(180.0, 260.0)) is ActionResult.Accepted)
            repeat(60) {
                if (session.observation.units.any { it.typeId == "c_turret_t1" && it.constructionProgress < 1f }) return@repeat
                session.tick()
            }
            val site = session.observation.units.firstOrNull { it.typeId == "c_turret_t1" && it.constructionProgress < 1f }
            assertNotNull(site, "Builder must spawn under-construction turret site")
            session.select(session.observation.units.single { it.unitId == "b1" }.position)
            session.stop()
            session.select(session.observation.units.single { it.unitId == "t1" }.position)
            session.stop()

            // Select mixed {b1, t1} and smart-tap the under-construction site
            recordedActions.clear()
            val b1Now = session.observation.units.single { it.unitId == "b1" }
            val t1Now = session.observation.units.single { it.unitId == "t1" }
            session.select(b1Now.position, SelectionMode.REPLACE)
            session.select(t1Now.position, SelectionMode.ADD)
            assertEquals(setOf("b1", "t1"), session.selectedIds)

            val siteOutcome = session.smartTouchTap(site!!.position)
            assertEquals(SmartTouchTapOutcome.ORDER_ISSUED, siteOutcome)
            assertTrue(
                recordedActions.any {
                    it["unitId"] == "b1" && (it["type"] == "ResumeConstructionAction" || it["type"] == "RepairUnitAction")
                },
                "Builder b1 must receive ResumeConstructionAction or RepairUnitAction (recorded=$recordedActions)",
            )
            assertFalse(
                recordedActions.any { it["unitId"] == "t1" && it["type"] == "ResumeConstructionAction" },
                "Combat tank t1 must never receive ResumeConstructionAction",
            )
            assertTrue(
                recordedActions.any { it["unitId"] == "t1" && it["type"] == "MoveAction" },
                "Non-builder combat unit t1 in mixed selection must move to the site (recorded=$recordedActions)",
            )
        }
    }

    @Test
    fun `B-3 and A-4 transport LOAD_UP, self-included mixed transport guard, unarmed enemy inspect, queue toggle remove, minimap FormationMove, and capsule hide cleanup`() {
        // Part 1: Transport LOAD_UP and mixed {transport, cargo} self-tap guard
        val base = ControlledScenario.load(fixturesDir().resolve("platform-basics/maintenance"))
        val loaded = ContentLoader.loadContentPack(fixturesDir().resolve("authored-roles/package"))
        check(loaded is ContentResult.Success<LoadedContentPack>)
        val pack = loaded.value
        val carrierPos = Position(210.0, 230.0)
        val scoutPos = Position(160.0, 230.0)
        val scene = base.copy(
            unitDefinitions = pack.units,
            units = listOf(
                UnitSpawn("support", "p1", "support_hover", carrierPos, 90.0),
                UnitSpawn("cargo1", "p1", "scout_hull", scoutPos, 90.0),
                UnitSpawn("foe_watch", "p2", "scout_hull", Position(420.0, 230.0), 270.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("support" to 8L, "cargo1" to 9L, "foe_watch" to 10L), 11L),
            maintenanceContract = null,
            economyContract = EconomyContract(base.players.associate { it.playerId to 4000L }),
        )
        SandboxSession(scene).use { session ->
            // Selected transport tapping own mobile unit -> LOAD_UP
            session.select(carrierPos)
            assertEquals("support", session.selectedId)
            val upOutcome = session.smartTouchTap(scoutPos)
            assertEquals(SmartTouchTapOutcome.ORDER_ISSUED, upOutcome)
            assertEquals(
                UnitTaskKind.LOAD_UP,
                session.observation.units.single { it.unitId == "support" }.tasks.firstOrNull()?.kind,
                "Selected transport tapping own mobile unit must issue LOAD_UP",
            )

            // Mixed {support, cargo1} tapping support itself -> must select support (NOT board itself per Spec §5)
            session.select(carrierPos, SelectionMode.REPLACE)
            session.select(scoutPos, SelectionMode.ADD)
            assertEquals(setOf("support", "cargo1"), session.selectedIds)
            val selfTapOutcome = session.smartTouchTap(carrierPos)
            assertEquals(SmartTouchTapOutcome.SELECTED_UNIT, selfTapOutcome)
            assertEquals(setOf("support"), session.selectedIds, "Tapping transport already in selection must switch selection to it instead of self-boarding")
        }

        // Part 2: Unarmed builder tapping enemy inspects, Queue TOGGLE removes, Minimap FormationMove, and dynamic hide releases held capsule
        val rich = buildRichTouchScenario()
        val recordedActions = mutableListOf<Map<String, Any?>>()
        val evidence = ClientEvidence { kind, values ->
            if (kind == "action") recordedActions += values
        }
        SandboxSession(rich, evidence = evidence).use { session ->
            val worldW = (rich.map.widthTiles * rich.map.tileWidth).toDouble()
            val worldH = (rich.map.heightTiles * rich.map.tileHeight).toDouble()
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

            // Pure unarmed builder tapping enemy e1 -> switches selection to inspect enemy!
            session.select(Position(130.0, 290.0))
            assertEquals("b1", session.selectedId)
            val inspectOutcome = session.smartTouchTap(Position(520.0, 360.0))
            assertEquals(SmartTouchTapOutcome.SELECTED_UNIT, inspectOutcome)
            assertEquals("e1", session.selectedId, "Unarmed builder tapping enemy must switch selection to inspect enemy")

            // Queue TOGGLE removes already-selected member
            session.selectBox(Position(100.0, 330.0), Position(220.0, 390.0))
            assertEquals(setOf("t1", "t2"), session.selectedIds)
            val toggleOut = session.smartTouchTap(Position(190.0, 360.0), append = true)
            assertEquals(SmartTouchTapOutcome.SELECTED_UNIT, toggleOut)
            assertEquals(setOf("t1"), session.selectedIds, "Queue TOGGLE on already-selected unit must remove it from selection")

            // Minimap dispatch during FormationMove sends cohortEscort = true and auto-exits
            session.selectBox(Position(100.0, 330.0), Position(220.0, 390.0))
            assertTrue(input.beginFormationMove())
            recordedActions.clear()
            assertTrue(input.dispatchMinimapRightClick(Position(400.0, 260.0)))
            assertFalse(input.formationMoveMode, "Minimap FormationMove dispatch must auto-exit one-shot mode")
            assertTrue(recordedActions.any { it["type"] == "MoveAction" && it["cohortEscort"] == true })

            // Dynamic hide of TouchHudLeftControls releases held Queue capsule pointer cleanly
            val leftControls = TouchHudLeftControls(
                skin = headlessSkin(),
                fontsProvider = { null },
                fallbackFontProvider = { headlessFont() },
                themeProvider = UiThemeProvider { UiTheme.DEFAULT },
                touchOwnership = ownership,
                gesturesProvider = { input.touchGestures },
                projectionProvider = { proj },
                cameraTakeover = {},
                onStateMutated = {},
            )
            assertTrue(input.touchGestures.onQueueCapsuleDown(0))
            assertEquals(TouchPointerOwner.MODIFIER_CAPSULE, ownership.ownerOf(0))
            leftControls.update(
                visible = false,
                touchControls = true,
                stageWidth = 960f,
                stageHeight = 640f,
                sysBarBottomY = 604f,
                debugBottomY = null,
                joystickActive = false,
                groupBarVisible = true,
                hasControllableSelection = false,
                hasActiveTargetState = false,
                settings = UserSettings(touchControlPreset = TouchControlPreset.MODERN),
                language = UiLanguage.ZH,
            )
            assertNull(ownership.ownerOf(0), "Hiding TouchHudLeftControls must release held capsule pointer")
            assertEquals(TouchQueueModifierState.OFF, input.touchGestures.queueModifierState)
        }
    }
}
