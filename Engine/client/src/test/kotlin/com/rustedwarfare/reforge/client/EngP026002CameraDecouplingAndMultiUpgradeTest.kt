package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.utils.viewport.Viewport
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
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
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * ENG-P026-002 验收回归套件：
 * 1. 方向键/边缘平移叠加平滑缩放零回弹；
 * 2. 中键拖拽与左键框选拖拽期间放行滚轮缩放零跳屏；
 * 3. 小地图拖拽定位叠加主战场平滑缩放正交解耦；
 * 4. 暂停态开放相机中键拖拽/滚轮/平移且严格阻断一切玩法指令；
 * 5. 同种 `typeId` 多选同步升级、余额不足部分成功单次提示、批量取消、主选升级中补升其余同种及异种混选隔离。
 */
class EngP026002CameraDecouplingAndMultiUpgradeTest {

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

    private fun openLandMap(w: Int = 80, h: Int = 60): MapDefinition = MapDefinition(
        widthTiles = w,
        heightTiles = h,
        tileWidth = 20,
        tileHeight = 20,
        tileSets = emptyList(),
        groundGids = IntArray(w * h) { 1 },
        blocking = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
    )

    private fun buildUpgradeScenario(p1Credits: Long): Scenario {
        val pack = loadPhaseSevenPack()
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: fixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        val spawns = listOf(
            // 3 identical T1 fabricators (economic upgrade, placed on tile-aligned clear land)
            UnitSpawn("ex1", "p1", "fabricatorT1", Position(130.0, 130.0), 0.0),
            UnitSpawn("ex2", "p1", "fabricatorT1", Position(250.0, 130.0), 0.0),
            UnitSpawn("ex3", "p1", "fabricatorT1", Position(370.0, 130.0), 0.0),
            // 2 identical T1 turrets (multi-branch defense upgrade)
            UnitSpawn("tur1", "p1", "c_turret_t1", Position(130.0, 270.0), 0.0),
            UnitSpawn("tur2", "p1", "c_turret_t1", Position(250.0, 270.0), 0.0),
            // 1 different building type with its own upgrade (mixed-type isolation guard)
            UnitSpawn("fac1", "p1", "landFactory", Position(410.0, 270.0), 0.0),
            // 2 mobile tanks for selection & pause command tests
            UnitSpawn("t1", "p1", "c_tank", Position(180.0, 410.0), 0.0),
            UnitSpawn("t2", "p1", "c_tank", Position(260.0, 410.0), 0.0),
            // Enemy unit far away
            UnitSpawn("e1", "p2", "c_tank", Position(1100.0, 900.0), 180.0),
        )
        return base.copy(
            scenarioId = "eng-p026-002-camera-and-multi-upgrade",
            map = openLandMap(),
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = spawns,
            combatContract = CombatContract(
                2026002,
                -1,
                spawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (spawns.size + 20).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to p1Credits, "p2" to 1000L)),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(pack.units),
        )
    }

    @Test
    fun keyboardAndEdgePanOverlaySmoothZoomWithoutRubberBand() {
        val map = MapProjection(
            worldWidth = 2400.0,
            worldHeight = 2400.0,
            mapArea = MapArea(0.0, 0.0, 960.0, 640.0),
            fillViewport = true,
            overscrollFence = true,
        ).also { it.updateViewportMetrics(960.0, 640.0, 180.0, 1.0) }
        // Baseline: pure cursor-anchored smooth zoom without pan
        map.restoreCamera(MapCamera(Position(1200.0, 1200.0), zoom = 1.6))
        map.requestSmoothZoomAt(uiX = 360.0, uiY = 300.0, scroll = -3.0)
        var baseSteps = 0
        while (map.hasPendingSmoothZoom && baseSteps < 100) {
            map.stepSmoothZoom(1.0 / 60.0)
            baseSteps++
        }
        val zoomOnlyCenter = map.camera.center
        val zoomOnlyZoom = map.camera.zoom

        // Orthogonal overlay: same smooth zoom interleaved with 20 frames of continuous keyboard/edge pan
        map.restoreCamera(MapCamera(Position(1200.0, 1200.0), zoom = 1.6))
        map.requestSmoothZoomAt(uiX = 360.0, uiY = 300.0, scroll = -3.0)
        assertTrue(map.hasPendingSmoothZoom)

        var accumulatedPanWorldX = 0.0
        var accumulatedPanWorldY = 0.0
        for (frame in 0 until 20) {
            val beforePan = map.camera.center
            // Pan camera right & down (negative uiDx moves camera right, positive uiDy moves camera down in world Y)
            map.panBy(uiDx = -14.0, uiDy = 8.0)
            val afterPan = map.camera.center
            accumulatedPanWorldX += (afterPan.x - beforePan.x)
            accumulatedPanWorldY += (afterPan.y - beforePan.y)
            assertTrue(map.hasPendingSmoothZoom || frame > 8, "panBy must not prematurely cancel smooth zoom")
            map.stepSmoothZoom(1.0 / 60.0)
        }
        assertTrue(accumulatedPanWorldX > 80.0 && accumulatedPanWorldY > 40.0)

        // Release pan key and let remaining smooth zoom finish: final center must equal zoomOnlyCenter + accumulatedPan
        var settleSteps = 0
        while (map.hasPendingSmoothZoom && settleSteps < 100) {
            map.stepSmoothZoom(1.0 / 60.0)
            settleSteps++
        }
        assertFalse(map.hasPendingSmoothZoom, "Smooth zoom must finish cleanly after panning stops")
        assertTrue(abs(map.camera.zoom - zoomOnlyZoom) < 1e-4, "Zoom must reach identical target despite concurrent pan")
        assertTrue(
            abs(map.camera.center.x - (zoomOnlyCenter.x + accumulatedPanWorldX)) < 1e-2 &&
                abs(map.camera.center.y - (zoomOnlyCenter.y + accumulatedPanWorldY)) < 1e-2,
            "Orthogonal pan+zoom must preserve exact accumulated pan delta with zero rubber-band " +
                "(expected=(${zoomOnlyCenter.x + accumulatedPanWorldX}, ${zoomOnlyCenter.y + accumulatedPanWorldY}), actual=${map.camera.center})",
        )

        // Explicit restoreCamera still cancels any pending smooth zoom
        map.requestSmoothZoomAt(uiX = 360.0, uiY = 300.0, scroll = -2.0)
        assertTrue(map.hasPendingSmoothZoom)
        map.restoreCamera(MapCamera(Position(1000.0, 1000.0), zoom = 1.5))
        assertFalse(map.hasPendingSmoothZoom, "restoreCamera must explicitly cancel pending smooth zoom")

        // B-2 regression: overscrollFence edge pan with off-center cursor must NOT clip smoothAnchorWorld or rubber-band inward
        map.restoreCamera(MapCamera(Position(2150.0, 2150.0), zoom = 1.8))
        map.requestSmoothZoomAt(uiX = 720.0, uiY = 520.0, scroll = -3.0)
        assertTrue(map.hasPendingSmoothZoom)
        for (i in 0 until 24) {
            map.panBy(uiDx = -24.0, uiDy = 18.0)
            map.stepSmoothZoom(1.0 / 60.0)
        }
        val edgeCenterBeforeSettle = map.camera.center
        assertTrue(edgeCenterBeforeSettle.x > 2350.0, "Edge pan must reach overscroll fence zone near east border")
        var edgeSettle = 0
        while (map.hasPendingSmoothZoom && edgeSettle < 100) {
            map.stepSmoothZoom(1.0 / 60.0)
            edgeSettle++
        }
        assertFalse(map.hasPendingSmoothZoom)
        val expectedEastFenceX = map.worldWidth + (map.sidebarRightInset * 0.5) / map.scale
        assertTrue(
            abs(map.camera.center.x - expectedEastFenceX) < 1e-2,
            "Overscroll-fence edge pan + off-center smooth zoom must stay flush on east fence without inward rubber-band " +
                "(expectedEastFence=$expectedEastFenceX, atPanEnd=${edgeCenterBeforeSettle.x}, final=${map.camera.center.x})",
        )

        // Minimap corner click during active off-center smooth zoom must also hold the corner without snapback
        map.restoreCamera(MapCamera(Position(1200.0, 1200.0), zoom = 1.6))
        map.requestSmoothZoomAt(uiX = 720.0, uiY = 500.0, scroll = -2.5)
        map.centerOn(Position(2400.0, 2400.0))
        val cornerAfterClick = map.camera.center
        var cornerSteps = 0
        while (map.hasPendingSmoothZoom && cornerSteps < 100) {
            map.stepSmoothZoom(1.0 / 60.0)
            cornerSteps++
        }
        assertTrue(
            map.camera.center.x >= cornerAfterClick.x - 1e-2,
            "Minimap east-edge centerOn during smooth zoom must not snap inward " +
                "(clicked=${cornerAfterClick.x}, final=${map.camera.center.x})",
        )
    }

    @Test
    fun middleDragAndLeftBoxDragAllowConcurrentScrollWithoutJump() {
        val scene = buildUpgradeScenario(p1Credits = 5000L)
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val map = MapProjection(
                worldWidth = scene.map.widthTiles * scene.map.tileWidth.toDouble(),
                worldHeight = scene.map.heightTiles * scene.map.tileHeight.toDouble(),
                mapArea = MapArea(0.0, 0.0, 960.0, 640.0),
                fillViewport = true,
                overscrollFence = true,
            )
            map.restoreCamera(MapCamera(Position(300.0, 300.0), zoom = 1.4))
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), 640.0 - y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                smoothZoomEnabled = false,
            )

            // 1. Middle-button drag + concurrent wheel zoom
            assertTrue(input.touchDown(420, 320, 0, Input.Buttons.MIDDLE))
            assertTrue(input.touchDragged(380, 300, 0))
            val centerAfterDrag1 = map.camera.center
            val zoomBeforeMidScroll = map.camera.zoom
            assertTrue(input.scrolled(0f, -1f), "Scroll must be accepted while middle-mouse dragging")
            assertTrue(map.camera.zoom > zoomBeforeMidScroll, "Zoom must increase during middle-mouse drag")
            assertTrue(input.touchDragged(350, 290, 0), "Middle-mouse drag must stay active after scroll")
            val centerAfterDrag2 = map.camera.center
            assertTrue(
                abs(centerAfterDrag2.x - centerAfterDrag1.x) < 120.0 && abs(centerAfterDrag2.y - centerAfterDrag1.y) < 120.0,
                "Middle-drag after zoom must not jump camera erratically",
            )
            assertTrue(input.touchUp(350, 290, 0, Input.Buttons.MIDDLE))

            // 2. Left-button box-select drag + concurrent wheel zoom
            map.restoreCamera(MapCamera(Position(220.0, 410.0), zoom = 1.2))
            val startUiX = map.x(140.0).toInt()
            val startScreenY = (640.0 - map.y(370.0)).toInt()
            val endUiX = map.x(300.0).toInt()
            val endScreenY = (640.0 - map.y(450.0)).toInt()

            assertTrue(input.touchDown(startUiX, startScreenY, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(endUiX, endScreenY, 0))
            val boxBeforeZoom = assertNotNull(input.box, "Left drag must establish selection box")
            val zoomBeforeLeftScroll = map.camera.zoom
            assertTrue(input.scrolled(0f, -1f), "Scroll must be accepted during left box-select drag")
            assertTrue(map.camera.zoom > zoomBeforeLeftScroll, "Zoom must increase during left box-select drag")
            val boxAfterZoom = assertNotNull(input.box, "Selection box must remain alive after concurrent scroll")
            assertEquals(boxBeforeZoom.first, boxAfterZoom.first, "World-space box anchor must remain fixed on scroll")
            val expectedEndAfterZoom = assertNotNull(map.clippedWorld(endUiX.toDouble(), 640.0 - endScreenY.toDouble()))
            assertTrue(
                abs(boxAfterZoom.second.x - expectedEndAfterZoom.x) < 1e-3 &&
                    abs(boxAfterZoom.second.y - expectedEndAfterZoom.y) < 1e-3,
                "Box end corner must stay synced with pointer after zoom",
            )
            assertTrue(input.touchUp(endUiX, endScreenY, 0, Input.Buttons.LEFT))
            assertTrue("t1" in session.selectedIds || "t2" in session.selectedIds, "Box release after zoom must complete selection cleanly")
        }

        // A-4: Verify smoothZoomEnabled = true with live Gdx.graphics under middle-drag + multi-frame convergence
        withHeadlessGdx {
            SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
                val map = MapProjection(
                    worldWidth = 2400.0,
                    worldHeight = 2400.0,
                    mapArea = MapArea(0.0, 0.0, 960.0, 640.0),
                    fillViewport = true,
                    overscrollFence = true,
                ).also { it.updateViewportMetrics(960.0, 640.0, 180.0, 1.0) }
                map.restoreCamera(MapCamera(Position(1200.0, 1200.0), zoom = 1.5))
                val smoothInput = SandboxInput(
                    session = { session },
                    projection = { map },
                    uiPoint = { x, y -> Position(x.toDouble(), 640.0 - y.toDouble()) },
                    active = { true },
                    editing = { false },
                    pressed = { false },
                    smoothZoomEnabled = true,
                )
                assertTrue(smoothInput.touchDown(420, 320, 0, Input.Buttons.MIDDLE))
                assertTrue(smoothInput.touchDragged(390, 310, 0))
                assertTrue(smoothInput.scrolled(0f, -2f), "Smooth zoom must be queued during middle-mouse drag")
                assertTrue(map.hasPendingSmoothZoom, "Smooth zoom must stay pending across middle-drag")
                var frames = 0
                for (i in 0 until 8) {
                    assertTrue(smoothInput.touchDragged(390 - i * 8, 310, 0))
                    map.stepSmoothZoom(1.0 / 60.0)
                    frames++
                }
                assertTrue(smoothInput.touchUp(334, 310, 0, Input.Buttons.MIDDLE))
                while (map.hasPendingSmoothZoom && frames < 100) {
                    map.stepSmoothZoom(1.0 / 60.0)
                    frames++
                }
                assertFalse(map.hasPendingSmoothZoom, "Smooth zoom must finish cleanly after middle-drag release")
                assertTrue(map.camera.zoom > 1.5 * 1.25, "Smooth zoom magnification must apply cleanly")
            }
        }
    }

    @Test
    fun minimapDragCenterOnAndScrollMainBattlefieldCenterAreOrthogonal() {
        val scene = buildUpgradeScenario(p1Credits = 5000L)
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val map = MapProjection(
                worldWidth = 2400.0,
                worldHeight = 2400.0,
                mapArea = MapArea(0.0, 0.0, 960.0, 640.0),
                fillViewport = true,
                overscrollFence = true,
            ).also { it.updateViewportMetrics(960.0, 640.0, 180.0, 1.0) }
            map.restoreCamera(MapCamera(Position(800.0, 800.0), zoom = 1.5))
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), 640.0 - y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                smoothZoomEnabled = false,
            )

            // Simulate minimap-anchored smooth zoom + continuous minimap drag centerOn updates
            val zoomBefore = map.camera.zoom
            assertTrue(input.scrollMainBattlefieldCenter(-2f), "Minimap scroll routing must drive main battlefield zoom")
            assertTrue(map.camera.zoom > zoomBefore)

            // Verify centerOn preserves active smooth zoom (e.g. smooth zoom requested while dragging minimap)
            val zoomBeforeSmooth = map.camera.zoom
            map.requestSmoothZoomAt(map.mainBattlefieldCenterUi.x, map.mainBattlefieldCenterUi.y, -2.5, keepCenter = true)
            assertTrue(map.hasPendingSmoothZoom)
            for (i in 1..10) {
                map.centerOn(Position(800.0 + i * 45.0, 800.0 + i * 30.0))
                assertTrue(map.hasPendingSmoothZoom, "Minimap centerOn must not cancel active smooth zoom")
                map.stepSmoothZoom(1.0 / 60.0)
            }
            val finalTargetCenter = Position(1250.0, 1100.0)
            var guard = 0
            while (map.hasPendingSmoothZoom && guard < 80) {
                map.stepSmoothZoom(1.0 / 60.0)
                guard++
            }
            assertFalse(map.hasPendingSmoothZoom)
            assertTrue(map.camera.zoom > zoomBeforeSmooth * 1.3)
            assertTrue(
                abs(map.camera.center.x - finalTargetCenter.x) < 1e-3 &&
                    abs(map.camera.center.y - finalTargetCenter.y) < 1e-3,
                "Keep-center smooth zoom must stay locked onto minimap target $finalTargetCenter without snapback",
            )
        }
    }

    @Test
    fun pausedStateAllowsCameraPanAndZoomWhileBlockingAllGameplayOrders() {
        val scene = buildUpgradeScenario(p1Credits = 5000L)
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val map = MapProjection(
                worldWidth = scene.map.widthTiles * scene.map.tileWidth.toDouble(),
                worldHeight = scene.map.heightTiles * scene.map.tileHeight.toDouble(),
                mapArea = MapArea(0.0, 0.0, 960.0, 640.0),
                fillViewport = true,
                overscrollFence = true,
            )
            map.restoreCamera(MapCamera(Position(300.0, 400.0), zoom = 1.5))
            // Pre-select t1 before pausing so we can verify pause blocks right-click move & hotkeys
            session.select(Position(180.0, 410.0))
            assertEquals(setOf("t1"), session.selectedIds)

            var paused = true
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), 640.0 - y.toDouble()) },
                active = { !paused },
                cameraActive = { true },
                editing = { false },
                pressed = { false },
                smoothZoomEnabled = false,
            )

            // 1. Paused: wheel zoom, middle-drag pan, and minimap scroll routing all work
            val zoomBefore = map.camera.zoom
            assertTrue(input.scrolled(0f, -1f), "Wheel zoom must work while paused")
            assertTrue(map.camera.zoom > zoomBefore)

            val centerBeforePan = map.camera.center
            assertTrue(input.touchDown(400, 320, 0, Input.Buttons.MIDDLE), "Middle-drag must start while paused")
            assertTrue(input.touchDragged(340, 280, 0), "Middle-drag must pan while paused")
            assertTrue(input.touchUp(340, 280, 0, Input.Buttons.MIDDLE), "Middle-drag must release cleanly while paused")
            assertTrue(map.camera.center != centerBeforePan, "Camera center must move on middle-drag while paused")

            val zoomBeforeMinimap = map.camera.zoom
            assertTrue(input.scrollMainBattlefieldCenter(-1f), "Minimap scroll must work while paused")
            assertTrue(map.camera.zoom > zoomBeforeMinimap)

            // 2. Paused: left-click select, right-click order, and gameplay hotkeys are strictly blocked
            val t2X = map.x(260.0).toInt()
            val t2Y = (640.0 - map.y(410.0)).toInt()
            assertFalse(input.touchDown(t2X, t2Y, 0, Input.Buttons.LEFT), "Left click must be blocked while paused")
            assertFalse(input.touchDown(t2X, t2Y, 0, Input.Buttons.RIGHT), "Right click order must be blocked while paused")
            assertFalse(input.keyDown(Input.Keys.A), "Attack-move hotkey must be blocked while paused")
            assertFalse(input.keyDown(Input.Keys.S), "Stop hotkey must be blocked while paused")
            assertFalse(input.keyDown(Input.Keys.U), "Upgrade hotkey must be blocked while paused")
            assertEquals(setOf("t1"), session.selectedIds, "Selection must remain untouched while paused")
            val t1Before = session.observation.units.first { it.unitId == "t1" }
            assertTrue(t1Before.tasks.isEmpty(), "No gameplay orders may be submitted while paused")

            // 3. Unpaused: gameplay orders resume normally
            paused = false
            assertTrue(input.touchDown(t2X, t2Y, 0, Input.Buttons.RIGHT))
            assertTrue(input.touchUp(t2X, t2Y, 0, Input.Buttons.RIGHT))
        }
    }

    @Test
    fun pausedHudOverlayAndCoordinatorAllowMiddlePanScrollCursorAnchorAndMinimapWhileBlockingLeftRightAndMenuModal() = withHeadlessGdx {
        val scene = buildUpgradeScenario(p1Credits = 5000L)
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val dummyViewport = object : Viewport() {
                init {
                    camera = OrthographicCamera()
                    setWorldSize(960f, 640f)
                    setScreenBounds(0, 0, 960, 640)
                }
                override fun apply(centerCamera: Boolean) = Unit
                override fun unproject(screenCoords: com.badlogic.gdx.math.Vector2): com.badlogic.gdx.math.Vector2 =
                    screenCoords.set(screenCoords.x, com.badlogic.gdx.Gdx.graphics.height.toFloat() - screenCoords.y)
            }
            val dummyBatch = object : com.badlogic.gdx.graphics.g2d.Batch {
                private val identity = com.badlogic.gdx.math.Matrix4()
                private val color = com.badlogic.gdx.graphics.Color(1f, 1f, 1f, 1f)
                override fun begin() = Unit
                override fun end() = Unit
                override fun setColor(tint: com.badlogic.gdx.graphics.Color?) = Unit
                override fun setColor(r: Float, g: Float, b: Float, a: Float) = Unit
                override fun getColor(): com.badlogic.gdx.graphics.Color = color
                override fun setPackedColor(packedColor: Float) = Unit
                override fun getPackedColor(): Float = color.toFloatBits()
                override fun draw(texture: com.badlogic.gdx.graphics.Texture?, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int, flipX: Boolean, flipY: Boolean) = Unit
                override fun draw(texture: com.badlogic.gdx.graphics.Texture?, x: Float, y: Float, width: Float, height: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int, flipX: Boolean, flipY: Boolean) = Unit
                override fun draw(texture: com.badlogic.gdx.graphics.Texture?, x: Float, y: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int) = Unit
                override fun draw(texture: com.badlogic.gdx.graphics.Texture?, x: Float, y: Float, width: Float, height: Float, u: Float, v: Float, u2: Float, v2: Float) = Unit
                override fun draw(texture: com.badlogic.gdx.graphics.Texture?, x: Float, y: Float) = Unit
                override fun draw(texture: com.badlogic.gdx.graphics.Texture?, x: Float, y: Float, width: Float, height: Float) = Unit
                override fun draw(texture: com.badlogic.gdx.graphics.Texture?, spriteVertices: FloatArray?, offset: Int, count: Int) = Unit
                override fun draw(region: TextureRegion?, x: Float, y: Float) = Unit
                override fun draw(region: TextureRegion?, x: Float, y: Float, width: Float, height: Float) = Unit
                override fun draw(region: TextureRegion?, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float) = Unit
                override fun draw(region: TextureRegion?, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float, clockwise: Boolean) = Unit
                override fun draw(region: TextureRegion?, width: Float, height: Float, transform: com.badlogic.gdx.math.Affine2?) = Unit
                override fun flush() = Unit
                override fun disableBlending() = Unit
                override fun enableBlending() = Unit
                override fun setBlendFunction(srcFunc: Int, dstFunc: Int) = Unit
                override fun setBlendFunctionSeparate(srcFuncColor: Int, dstFuncColor: Int, srcFuncAlpha: Int, dstFuncAlpha: Int) = Unit
                override fun getBlendSrcFunc(): Int = 0
                override fun getBlendDstFunc(): Int = 0
                override fun getBlendSrcFuncAlpha(): Int = 0
                override fun getBlendDstFuncAlpha(): Int = 0
                override fun getProjectionMatrix(): com.badlogic.gdx.math.Matrix4 = identity
                override fun getTransformMatrix(): com.badlogic.gdx.math.Matrix4 = identity
                override fun setProjectionMatrix(projection: com.badlogic.gdx.math.Matrix4?) = Unit
                override fun setTransformMatrix(transform: com.badlogic.gdx.math.Matrix4?) = Unit
                override fun setShader(shader: com.badlogic.gdx.graphics.glutils.ShaderProgram?) = Unit
                override fun getShader(): com.badlogic.gdx.graphics.glutils.ShaderProgram? = null
                override fun isBlendingEnabled(): Boolean = false
                override fun isDrawing(): Boolean = false
                override fun dispose() = Unit
            }
            val stage = Stage(dummyViewport, dummyBatch)
            val skin = Skin()
            val fallbackFont = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
            val overlay = InGameHudOverlay(
                skin = skin,
                fontsProvider = { null },
                fallbackFontProvider = { fallbackFont },
                unitIconProvider = { null },
                callbacks = object : InGameHudCallbacks {
                    override fun onToggleMenu() = Unit
                    override fun onTogglePause() = Unit
                    override fun onSelectRate(rate: OfflineRate) = Unit
                    override fun onMenuResume() = Unit
                    override fun onMenuRestart() = Unit
                    override fun onMenuBackToStart() = Unit
                    override fun onMenuSettings() = Unit
                },
                touchControlsProvider = { false },
            )
            val minimapActor = Actor().apply { setBounds(760f, 470f, 180f, 150f) }
            val cameraJoystickArea = Actor()
            val hudDebugOverlay = Actor()
            val hudGroupBar = Actor()
            val messageFeedOverlay = Actor()
            val settlementOverlay = Actor().apply { isVisible = false }
            val actionCommonActor = Actor()
            val actionScrollActor = Actor()
            val actionFloatingActor = Actor()
            val hudConsole = Actor().apply { isVisible = false }
            stage.addActor(overlay)
            stage.addActor(cameraJoystickArea)
            stage.addActor(minimapActor)
            stage.addActor(hudDebugOverlay)
            stage.addActor(hudGroupBar)
            stage.addActor(messageFeedOverlay)
            stage.addActor(settlementOverlay)
            stage.addActor(actionCommonActor)
            stage.addActor(actionScrollActor)
            stage.addActor(actionFloatingActor)
            stage.addActor(hudConsole)

            val coordinator = InGameHudCoordinator(
                touchControls = false,
                development = false,
                uiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
                fontsProvider = { null },
                hotspotProfiler = LiveHotspotProfiler(),
                hudEvents = HudEventStream(),
            )

            // 1. Paused only (simPaused = true, menuOpen = false):
            val pausedSnap = HudSidebarProjection.project(session, menuOpen = false, simPaused = true, activeRate = OfflineRate.NORMAL)
            overlay.update(960f, 640f, 1600.0, 1200.0, pausedSnap, HudEventStream(), 160f)
            coordinator.syncZOrderActors(
                stage = stage,
                hasSession = true,
                sessionId = System.identityHashCode(session),
                generation = 1L,
                settlementBlocks = false,
                hudMenuOpen = false,
                simPaused = true,
                inMatchSettingsOpen = false,
                debugOpen = false,
                showConsole = false,
                hudOverlay = overlay,
                cameraJoystickArea = cameraJoystickArea,
                minimapActor = minimapActor,
                hudDebugOverlay = hudDebugOverlay,
                hudGroupBar = hudGroupBar,
                messageFeedOverlay = messageFeedOverlay,
                settlementOverlay = settlementOverlay,
                actionCommonActor = actionCommonActor,
                actionScrollActor = actionScrollActor,
                actionFloatingActor = actionFloatingActor,
                hudConsole = hudConsole,
                settingsActor = null,
            )
            // Minimap stays above hudOverlay so minimap left-drag & scroll remain reachable while paused
            assertTrue(minimapActor.zIndex > overlay.zIndex, "minimapActor must stay above hudOverlay when only simPaused")
            // Main battlefield open area (120, 260) is outside pause card & sidebar -> containsHudPoint=false, hits pause-only scrim
            assertFalse(overlay.containsHudPoint(120f, 260f), "Battlefield outside pause card must allow cursor-anchored zoom while paused")
            val pauseCard = HudOverlayLayoutEngine.computePauseCardRect(960f, 640f)
            assertTrue(overlay.containsHudPoint(pauseCard.x + pauseCard.width / 2f, pauseCard.y + pauseCard.height / 2f), "Pause card itself remains HUD")
            val scrimHit = stage.hit(120f, 260f, true)
            assertTrue(overlay.isPauseOnlyScrimActor(scrimHit), "Pause scrim actor must be recognized as pause-only scrim")
            val screenY = com.badlogic.gdx.Gdx.graphics.height - 260
            // Scrim lets MIDDLE touchDown & scrolled pass through to mapInput, while blocking LEFT & RIGHT
            assertFalse(stage.touchDown(120, screenY, 0, Input.Buttons.MIDDLE), "Pause scrim must pass through middle-drag")
            stage.scrollFocus = scrimHit
            assertFalse(stage.scrolled(0f, -1f), "Pause scrim must pass through scroll wheel")
            assertTrue(stage.touchDown(120, screenY, 0, Input.Buttons.LEFT), "Pause scrim must block left click")
            stage.touchUp(120, screenY, 0, Input.Buttons.LEFT)
            assertTrue(stage.touchDown(120, screenY, 0, Input.Buttons.RIGHT), "Pause scrim must block right click")
            stage.touchUp(120, screenY, 0, Input.Buttons.RIGHT)

            // 2. Menu open (menuOpen = true): modal scrim blocks everything and covers minimap
            val menuSnap = HudSidebarProjection.project(session, menuOpen = true, simPaused = true, activeRate = OfflineRate.NORMAL)
            overlay.update(960f, 640f, 1600.0, 1200.0, menuSnap, HudEventStream(), 160f)
            coordinator.syncZOrderActors(
                stage = stage,
                hasSession = true,
                sessionId = System.identityHashCode(session),
                generation = 1L,
                settlementBlocks = false,
                hudMenuOpen = true,
                simPaused = true,
                inMatchSettingsOpen = false,
                debugOpen = false,
                showConsole = false,
                hudOverlay = overlay,
                cameraJoystickArea = cameraJoystickArea,
                minimapActor = minimapActor,
                hudDebugOverlay = hudDebugOverlay,
                hudGroupBar = hudGroupBar,
                messageFeedOverlay = messageFeedOverlay,
                settlementOverlay = settlementOverlay,
                actionCommonActor = actionCommonActor,
                actionScrollActor = actionScrollActor,
                actionFloatingActor = actionFloatingActor,
                hudConsole = hudConsole,
                settingsActor = null,
            )
            assertTrue(overlay.zIndex > minimapActor.zIndex, "Menu modal must cover minimapActor")
            assertTrue(overlay.containsHudPoint(120f, 260f), "Menu modal must mark whole screen as HUD")
            assertFalse(overlay.isPauseOnlyScrimActor(stage.hit(120f, 260f, true)))
            assertTrue(stage.touchDown(120, screenY, 0, Input.Buttons.MIDDLE), "Menu modal scrim must block middle click")
            stage.touchUp(120, screenY, 0, Input.Buttons.MIDDLE)
            stage.scrollFocus = stage.hit(120f, 260f, true)
            assertTrue(stage.scrolled(0f, -1f), "Menu modal scrim must block scroll wheel")
        }
    }

    @Test
    fun sameTypeMultiSelectSyncUpgradePartialFundsBatchCancelAndMixedTypeIsolation() {
        // 1. Sufficient funds: 3 same-type fabricators upgrade synchronously and batch-cancel cleanly
        SandboxSession(buildUpgradeScenario(p1Credits = 20_000L), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            session.selectBox(Position(90.0, 90.0), Position(410.0, 170.0))
            assertEquals(setOf("ex1", "ex2", "ex3"), session.selectedIds)
            val extUpgrade = assertNotNull(session.actionMenu.upgrades.singleOrNull())
            val actionKey = extUpgrade.actionKey
            val unitPrice = extUpgrade.price

            val res = session.upgrade(actionKey)
            assertTrue(res is ActionResult.Accepted, "Batch upgrade of 3 fabricators must succeed: $res")
            assertFalse(session.lastUpgradePartialShortFunds)
            val queuedUnits = session.observation.upgradeQueues
                .filter { q -> q.items.any { it.actionKey == actionKey } }
                .map { it.unitId }
                .toSet()
            assertEquals(setOf("ex1", "ex2", "ex3"), queuedUnits, "All 3 selected fabricators must enter upgrade queue")
            val afterMenu = session.actionMenu.upgrades.single()
            assertFalse(afterMenu.canTriggerAny, "No idle same-type fabricator left")
            assertTrue(afterMenu.canCancelAny)
            assertEquals(3, afterMenu.queuedCount)

            val hudKeys = HudActionProjection.projectActionList(session, touchControls = false, language = UiLanguage.ZH).exclusiveKeys
            val upgKey = hudKeys.first { it.id == "upgrade:$actionKey" }
            assertFalse(upgKey.enabled, "Upgrade button disables once all selected same-type units are upgrading")
            assertTrue(upgKey.cancelEnabled, "Cancel remains enabled while any same-type unit is upgrading")
            assertEquals(3, upgKey.queueBadgeCount)

            // Single-unit cancel (sidebar primary queue slot) cancels only primary while keeping peers
            assertTrue(session.selectPrimary("ex1"))
            val singleCancel = session.cancelUpgrade(actionKey, singleUnitOnly = true)
            assertTrue(singleCancel is ActionResult.Accepted)
            val afterSingleCancel = session.observation.upgradeQueues
                .filter { q -> q.items.any { it.actionKey == actionKey } }
                .map { it.unitId }
                .toSet()
            assertEquals(setOf("ex2", "ex3"), afterSingleCancel, "singleUnitOnly cancel must only cancel primary ex1")

            // Batch cancel returns all remaining queues to empty with full refund
            val cancelRes = session.cancelUpgrade(actionKey)
            assertTrue(cancelRes is ActionResult.Accepted)
            val remainingQueued = session.observation.upgradeQueues
                .filter { q -> q.items.any { it.actionKey == actionKey } }
            assertTrue(remainingQueued.isEmpty(), "Batch cancel must cancel all remaining selected same-type fabricators")
            assertEquals(20_000L, session.observation.balance, "Full 0-tick cancellation must restore exact starting balance")
        }

        // 2. Partial funds: enough for exactly 2 of 3 fabricators -> primary-first partial success + single noFunds warning
        val probePrice = SandboxSession(buildUpgradeScenario(p1Credits = 20_000L), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { s ->
            s.select(Position(130.0, 130.0))
            s.actionMenu.upgrades.single().price
        }
        val twoUnitBudget = probePrice * 2 + (probePrice / 4).coerceAtLeast(1L)
        SandboxSession(buildUpgradeScenario(p1Credits = twoUnitBudget), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            session.selectBox(Position(90.0, 90.0), Position(410.0, 170.0))
            assertTrue(session.selectPrimary("ex2"), "Set ex2 as primary to verify primary-first ordering")
            val actionKey = session.actionMenu.upgrades.single().actionKey

            val events = HudEventStream()
            val hudKey = HudActionProjection.projectActionList(session, touchControls = false, language = UiLanguage.ZH)
                .exclusiveKeys.first { it.id == "upgrade:$actionKey" }
            assertTrue(hudKey.enabled)

            HudCommandDispatcher.dispatchExclusiveAction(
                session = session,
                mapInput = null,
                hudEvents = events,
                key = hudKey,
                cancel = false,
            )
            assertTrue(session.lastUpgradePartialShortFunds, "Partial short-funds flag must be raised")
            val queuedIds = session.observation.upgradeQueues
                .filter { q -> q.items.any { it.actionKey == actionKey } }
                .map { it.unitId }
                .toSet()
            assertEquals(setOf("ex2", "ex1"), queuedIds, "Primary ex2 + ascending unitId ex1 must upgrade first")
            val warnings = events.visibleNotices().filter { it.kind == HudNoticeKind.WARNING }
            assertEquals(1, warnings.size, "Partial funds must emit exactly ONE insufficient-funds warning")
            assertEquals(UiStrings.get("noFunds"), warnings.single().text)

            // Primary ex2 is already upgrading, but ex3 is still idle -> canTriggerAny stays true!
            val partialMenu = session.actionMenu.upgrades.single()
            assertTrue(partialMenu.canTriggerAny, "Upgrade must remain triggerable while any same-type member (ex3) is still idle")
            assertTrue(partialMenu.canCancelAny)
            assertEquals(2, partialMenu.queuedCount)
        }

        // 3. Multi-branch turrets: primary tur1 already upgrading Gun T2, selecting tur1 + tur2 keeps buttons enabled to upgrade idle tur2
        SandboxSession(buildUpgradeScenario(p1Credits = 10_000L), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            session.select(Position(130.0, 270.0))
            assertEquals(setOf("tur1"), session.selectedIds)
            val branches = session.actionMenu.upgrades
            assertTrue(branches.size >= 2, "c_turret_t1 must expose multi-branch upgrades")
            val branchA = branches[0].actionKey
            val branchB = branches[1].actionKey

            assertTrue(session.upgrade(branchA) is ActionResult.Accepted)
            // Single selection with primary upgrading locks branch B
            val singleKeys = HudActionProjection.projectActionList(session, touchControls = false, language = UiLanguage.ZH).exclusiveKeys
            assertFalse(singleKeys.first { it.id == "upgrade:$branchA" }.enabled)
            assertFalse(singleKeys.first { it.id == "upgrade:$branchB" }.enabled)

            // Multi-select tur1 (primary, upgrading) + tur2 (idle) -> both upgrade branches stay enabled for idle tur2!
            session.selectBox(Position(90.0, 230.0), Position(290.0, 310.0))
            assertTrue(session.selectPrimary("tur1"))
            assertEquals(setOf("tur1", "tur2"), session.selectedIds)
            val multiKeys = HudActionProjection.projectActionList(session, touchControls = false, language = UiLanguage.ZH).exclusiveKeys
            assertTrue(multiKeys.first { it.id == "upgrade:$branchA" }.enabled, "Branch A must stay enabled for idle tur2")
            assertTrue(multiKeys.first { it.id == "upgrade:$branchB" }.enabled, "Branch B must stay enabled for idle tur2")
            assertTrue(multiKeys.first { it.id == "upgrade:$branchA" }.cancelEnabled, "Branch A cancel reflects tur1 in queue")

            assertTrue(session.upgrade(branchB) is ActionResult.Accepted)
            val tur1Queue = session.observation.upgradeQueues.first { it.unitId == "tur1" }.items.map { it.actionKey }
            val tur2Queue = session.observation.upgradeQueues.first { it.unitId == "tur2" }.items.map { it.actionKey }
            assertEquals(listOf(branchA), tur1Queue, "tur1 must keep its existing branch A upgrade")
            assertEquals(listOf(branchB), tur2Queue, "Idle tur2 must receive the newly requested branch B upgrade")
        }

        // 4. Mixed-type selection isolation: ex1 (primary) + tur1 + fac1 -> only same-type fabricator upgrades
        SandboxSession(buildUpgradeScenario(p1Credits = 20_000L), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            session.selectBox(Position(90.0, 90.0), Position(450.0, 310.0))
            assertTrue(session.selectPrimary("ex1"))
            assertTrue(setOf("ex1", "ex2", "ex3", "tur1", "tur2", "fac1").all { it in session.selectedIds })
            val extActionKey = session.actionMenu.upgrades.single().actionKey

            assertTrue(session.upgrade(extActionKey) is ActionResult.Accepted)
            val upgradedIds = session.observation.upgradeQueues
                .filter { it.items.isNotEmpty() }
                .map { it.unitId }
                .toSet()
            assertEquals(
                setOf("ex1", "ex2", "ex3"),
                upgradedIds,
                "Mixed selection must upgrade ONLY same-type extractors and never cross-upgrade turrets or factories",
            )
        }
    }
}
