package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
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
 * ENG-P024-007 验收回归套件：
 * 覆盖战场群选修饰键、HUD `typeChips` 过滤/长按、多选 3 座工厂同步排单与统一集结点、
 * 编组双击/重按居中与追加/Steal、`.` 闲置建造者循环、`F2` 全选作战单位与 `D` 原地坚守。
 */
class EngP024007RtsSelectionMultiFactoryAndHotkeysTest {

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

    private fun buildRichRtsScenario(p1Credits: Long = 10_000L): Scenario {
        val pack = loadPhaseSevenPack()
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: fixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        val spawns = listOf(
            // 3 identical rally-capable factories
            UnitSpawn("f1", "p1", "rallyFactory", Position(120.0, 120.0), 0.0),
            UnitSpawn("f2", "p1", "rallyFactory", Position(220.0, 120.0), 0.0),
            UnitSpawn("f3", "p1", "rallyFactory", Position(320.0, 120.0), 0.0),
            // 3 tanks
            UnitSpawn("t1", "p1", "c_tank", Position(140.0, 260.0), 0.0),
            UnitSpawn("t2", "p1", "c_tank", Position(240.0, 260.0), 0.0),
            UnitSpawn("t3", "p1", "c_tank", Position(480.0, 260.0), 0.0),
            // 3 builders (mobile unarmed support)
            UnitSpawn("b1", "p1", "builder", Position(140.0, 340.0), 0.0),
            UnitSpawn("b2", "p1", "builder", Position(240.0, 340.0), 0.0),
            UnitSpawn("b3", "p1", "builder", Position(340.0, 340.0), 0.0),
            // Enemy unit far away so match stays live
            UnitSpawn("e1", "p2", "c_tank", Position(540.0, 360.0), 180.0),
        )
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
        val unitsWithRally = pack.units + ("rallyFactory" to rallyFactory)
        return base.copy(
            scenarioId = "eng-p024-007-rts",
            unitDefinitions = unitsWithRally,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = spawns,
            combatContract = CombatContract(
                12345,
                -1,
                spawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (spawns.size + 20).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to p1Credits, "p2" to 1000L)),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(unitsWithRally),
        )
    }

    @Test
    fun battlefieldSelectionModifiers_shiftToggleBoxAddCtrlAndDoubleClickSameType() {
        val scene = buildRichRtsScenario()
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val map = MapProjection(
                scene.map.widthTiles * scene.map.tileWidth.toDouble(),
                scene.map.heightTiles * scene.map.tileHeight.toDouble(),
            )
            val keys = mutableSetOf<Int>()
            var nowMs = 1_000L
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { it in keys },
                clockMillis = { nowMs },
            )

            fun clickWorld(pos: Position) {
                val sx = map.x(pos.x).toInt()
                val sy = map.y(pos.y).toInt()
                assertTrue(input.touchDown(sx, sy, 0, Input.Buttons.LEFT))
                assertTrue(input.touchUp(sx, sy, 0, Input.Buttons.LEFT))
            }

            fun boxWorld(a: Position, b: Position) {
                val x1 = map.x(a.x).toInt()
                val y1 = map.y(a.y).toInt()
                val x2 = map.x(b.x).toInt()
                val y2 = map.y(b.y).toInt()
                assertTrue(input.touchDown(x1, y1, 0, Input.Buttons.LEFT))
                assertTrue(input.touchDragged(x2, y2, 0))
                assertTrue(input.touchUp(x2, y2, 0, Input.Buttons.LEFT))
            }

            // 1. Plain click selects t1
            clickWorld(Position(140.0, 260.0))
            assertEquals(setOf("t1"), session.selectedIds)

            // 2. Shift + Left-Click adds unselected t2, then Shift + Left-Click removes already-selected t1
            keys += Input.Keys.SHIFT_LEFT
            nowMs += 500L
            clickWorld(Position(240.0, 260.0))
            assertEquals(setOf("t1", "t2"), session.selectedIds)
            nowMs += 500L
            clickWorld(Position(140.0, 260.0))
            assertEquals(setOf("t2"), session.selectedIds)

            // 3. Shift + Left-Drag box appends b1 & b2 without losing t2
            boxWorld(Position(110.0, 315.0), Position(270.0, 365.0))
            assertEquals(setOf("t2", "b1", "b2"), session.selectedIds)
            keys.clear()

            // 4. Ctrl + Left-Click selects all visible same-type tanks
            keys += Input.Keys.CONTROL_LEFT
            nowMs += 500L
            clickWorld(Position(140.0, 260.0))
            assertEquals(setOf("t1", "t2", "t3"), session.selectedIds)

            // 5. Shift + Ctrl + Left-Click on a builder appends all visible builders to the selected tanks
            keys += Input.Keys.SHIFT_LEFT
            nowMs += 500L
            clickWorld(Position(140.0, 340.0))
            assertEquals(setOf("t1", "t2", "t3", "b1", "b2", "b3"), session.selectedIds)
            keys.clear()

            // 6. Double Left-Click on b1 selects all visible builders
            nowMs += 600L
            clickWorld(Position(140.0, 340.0))
            assertEquals(setOf("b1"), session.selectedIds)
            nowMs += 150L
            clickWorld(Position(140.0, 340.0))
            assertEquals(setOf("b1", "b2", "b3"), session.selectedIds)
        }
    }

    private fun newHudStage(): com.badlogic.gdx.scenes.scene2d.Stage {
        val dummyViewport = object : com.badlogic.gdx.utils.viewport.Viewport() {
            init {
                camera = com.badlogic.gdx.graphics.OrthographicCamera()
                setWorldSize(960f, 640f)
                setScreenBounds(0, 0, 960, 640)
            }
            override fun apply(centerCamera: Boolean) = Unit
        }
        val dummyBatch = object : com.badlogic.gdx.graphics.g2d.Batch {
            private val mat = com.badlogic.gdx.math.Matrix4()
            private val col = com.badlogic.gdx.graphics.Color(1f, 1f, 1f, 1f)
            override fun begin() = Unit
            override fun end() = Unit
            override fun setColor(tint: com.badlogic.gdx.graphics.Color) { col.set(tint) }
            override fun setColor(r: Float, g: Float, b: Float, a: Float) { col.set(r, g, b, a) }
            override fun getColor(): com.badlogic.gdx.graphics.Color = col
            override fun setPackedColor(packedColor: Float) = Unit
            override fun getPackedColor(): Float = col.toFloatBits()
            override fun draw(texture: com.badlogic.gdx.graphics.Texture, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int, flipX: Boolean, flipY: Boolean) = Unit
            override fun draw(texture: com.badlogic.gdx.graphics.Texture, x: Float, y: Float, width: Float, height: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int, flipX: Boolean, flipY: Boolean) = Unit
            override fun draw(texture: com.badlogic.gdx.graphics.Texture, x: Float, y: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int) = Unit
            override fun draw(texture: com.badlogic.gdx.graphics.Texture, x: Float, y: Float, width: Float, height: Float, u: Float, v: Float, u2: Float, v2: Float) = Unit
            override fun draw(texture: com.badlogic.gdx.graphics.Texture, x: Float, y: Float) = Unit
            override fun draw(texture: com.badlogic.gdx.graphics.Texture, x: Float, y: Float, width: Float, height: Float) = Unit
            override fun draw(texture: com.badlogic.gdx.graphics.Texture, spriteVertices: FloatArray, offset: Int, count: Int) = Unit
            override fun draw(region: TextureRegion, x: Float, y: Float) = Unit
            override fun draw(region: TextureRegion, x: Float, y: Float, width: Float, height: Float) = Unit
            override fun draw(region: TextureRegion, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float) = Unit
            override fun draw(region: TextureRegion, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float, clockwise: Boolean) = Unit
            override fun draw(region: TextureRegion, width: Float, height: Float, transform: com.badlogic.gdx.math.Affine2) = Unit
            override fun flush() = Unit
            override fun disableBlending() = Unit
            override fun enableBlending() = Unit
            override fun setBlendFunction(srcFunc: Int, dstFunc: Int) = Unit
            override fun setBlendFunctionSeparate(srcFuncColor: Int, dstFuncColor: Int, srcFuncAlpha: Int, dstFuncAlpha: Int) = Unit
            override fun getBlendSrcFunc(): Int = 0
            override fun getBlendDstFunc(): Int = 0
            override fun getBlendSrcFuncAlpha(): Int = 0
            override fun getBlendDstFuncAlpha(): Int = 0
            override fun getProjectionMatrix(): com.badlogic.gdx.math.Matrix4 = mat
            override fun getTransformMatrix(): com.badlogic.gdx.math.Matrix4 = mat
            override fun setProjectionMatrix(projection: com.badlogic.gdx.math.Matrix4) = Unit
            override fun setTransformMatrix(transform: com.badlogic.gdx.math.Matrix4) = Unit
            override fun setShader(shader: com.badlogic.gdx.graphics.glutils.ShaderProgram?) = Unit
            override fun getShader(): com.badlogic.gdx.graphics.glutils.ShaderProgram? = null
            override fun isBlendingEnabled(): Boolean = true
            override fun isDrawing(): Boolean = false
            override fun dispose() = Unit
        }
        return com.badlogic.gdx.scenes.scene2d.Stage(dummyViewport, dummyBatch)
    }

    @Test
    fun speedButtonsDriveTheLiveClockForSkirmishSandboxAndSpectator() = withHeadlessGdx {
        val scene = buildRichRtsScenario()
        for (mode in listOf("skirmish", "sandbox", "spectator")) {
            val spectator = mode == "spectator"
            val sandbox = mode == "sandbox"
            val scenario = scene.copy(players = listOf(
                Player("p1", if (spectator) PlayerControl.AI else PlayerControl.LOCAL),
                Player("p2", PlayerControl.AI),
            ))
            val options = SandboxOptions(mode = SandboxMode.MEMORY, deploymentEnabled = sandbox, spectatorMode = spectator)
            SandboxSession(scenario, options = options).use { live ->
                assertEquals(spectator, live.isAllAiSpectator)
                assertEquals(sandbox, live.canDeploy)
                val screen = BootstrapScreen().inGameScreen
                screen.session = live
                val factory = InGameMatchActorFactory(screen)
                val skin = Skin()
                val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
                val overlay = InGameHudOverlay(
                    skin = skin, fontsProvider = { null }, fallbackFontProvider = { font }, unitIconProvider = { null },
                    callbacks = factory.createHudCallbacks({ false }, { false }, { 1L }),
                )
                val stage = newHudStage()
                try {
                    stage.addActor(overlay)
                    for (rate in listOf(2, 4, 8, 1)) {
                        val snap = HudSidebarProjection.project(live, menuOpen = false, simPaused = false, activeRate = screen.stepClock.rate)
                        overlay.update(960f, 640f, 600.0, 400.0, snap, HudEventStream(), 160f)
                        val button = overlay.drawnActions().single { it.actionId == "set-speed:$rate" }.actor
                        assertTrue(button.isVisible && button.width > 0)
                        for (kind in listOf(InputEvent.Type.touchDown, InputEvent.Type.touchUp)) {
                            button.fire(InputEvent().apply {
                                type = kind
                                this.stage = stage
                                pointer = 0
                                this.button = Input.Buttons.LEFT
                                stageX = button.x + 4f
                                stageY = button.y + 4f
                            })
                        }
                        assertEquals(rate, screen.stepClock.rate.multiplier, mode)
                    }
                } finally {
                    stage.dispose()
                    font.dispose()
                    skin.dispose()
                }
            }
        }
    }

    @Test
    fun hudTypeChips_supportPrimarySwitchCtrlAndDoubleClickRetainShiftRightAndTouchLongPressRemove() = withHeadlessGdx {
        val scene = buildRichRtsScenario()
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            val keys = mutableSetOf<Int>()
            var touchMode = false
            var nowMs = 2_000L

            val overlay = InGameHudOverlay(
                skin = Skin(),
                fontsProvider = { null },
                fallbackFontProvider = { BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true) },
                unitIconProvider = { null },
                callbacks = object : InGameHudCallbacks {
                    override fun onToggleMenu() = Unit
                    override fun onTogglePause() = Unit
                    override fun onSelectRate(rate: OfflineRate) = Unit
                    override fun onMenuResume() = Unit
                    override fun onMenuRestart() = Unit
                    override fun onMenuBackToStart() = Unit
                    override fun onMenuSettings() = Unit
                    override fun onSelectPrimaryType(typeId: String) { session.selectPrimaryByType(typeId) }
                    override fun onRetainSelectedType(typeId: String) { session.retainSelectedType(typeId) }
                    override fun onRemoveSelectedType(typeId: String) { session.removeSelectedType(typeId) }
                },
                touchControlsProvider = { touchMode },
                modifierKeyPressed = { it in keys },
                clockMillis = { nowMs },
            )

            fun syncOverlay(): HudSnapshot {
                val snap = HudSidebarProjection.project(session, menuOpen = false, simPaused = false, activeRate = OfflineRate.NORMAL)
                overlay.update(
                    stageWidth = 960f,
                    stageHeight = 640f,
                    worldWidth = 600.0,
                    worldHeight = 400.0,
                    hudSnapshot = snap,
                    eventStream = HudEventStream(),
                    externalActionsHeight = 160f,
                )
                return snap
            }

            val stage = newHudStage()
            stage.addActor(overlay)

            fun fireChipClick(idx: Int, button: Int = Input.Buttons.LEFT) {
                val actor = overlay.typeChipActorForTest(idx)
                val down = InputEvent().apply {
                    type = InputEvent.Type.touchDown
                    this.stage = stage
                    pointer = 0
                    this.button = button
                    stageX = actor.x + 4f
                    stageY = actor.y + 4f
                }
                val up = InputEvent().apply {
                    type = InputEvent.Type.touchUp
                    this.stage = stage
                    pointer = 0
                    this.button = button
                    stageX = actor.x + 4f
                    stageY = actor.y + 4f
                }
                actor.fire(down)
                actor.fire(up)
            }

            // Select mixed tanks + builders + factory
            session.selectBox(Position(100.0, 220.0), Position(360.0, 360.0))
            assertEquals(setOf("t1", "t2", "b1", "b2", "b3"), session.selectedIds)
            val snap1 = syncOverlay()
            val chips1 = assertNotNull(snap1.typeChips).chips
            val tankChipIdx = chips1.indexOfFirst { it.typeId == "c_tank" }
            val builderChipIdx = chips1.indexOfFirst { it.typeId == "builder" }
            assertTrue(tankChipIdx >= 0 && builderChipIdx >= 0)

            // 1. Plain left-click switches primary type without changing membership
            fireChipClick(builderChipIdx)
            assertEquals("builder", session.unitById(session.selectedId)?.typeId)
            assertEquals(setOf("t1", "t2", "b1", "b2", "b3"), session.selectedIds)

            // 2. Right-click removes that type from selection
            fireChipClick(tankChipIdx, button = Input.Buttons.RIGHT)
            assertEquals(setOf("b1", "b2", "b3"), session.selectedIds)

            // 3. Re-select mixed, Shift + Left-Click removes builder type
            session.selectBox(Position(100.0, 220.0), Position(360.0, 360.0))
            val snap2 = syncOverlay()
            val builderIdx2 = snap2.typeChips!!.chips.indexOfFirst { it.typeId == "builder" }
            keys += Input.Keys.SHIFT_LEFT
            fireChipClick(builderIdx2)
            keys.clear()
            assertEquals(setOf("t1", "t2"), session.selectedIds)

            // 4. Re-select mixed, Ctrl + Left-Click retains ONLY tanks
            session.selectBox(Position(100.0, 220.0), Position(360.0, 360.0))
            val snap3 = syncOverlay()
            val tankIdx3 = snap3.typeChips!!.chips.indexOfFirst { it.typeId == "c_tank" }
            keys += Input.Keys.CONTROL_LEFT
            fireChipClick(tankIdx3)
            keys.clear()
            assertEquals(setOf("t1", "t2"), session.selectedIds)

            // 5. Re-select mixed, Double Left-Click on builder chip retains ONLY builders
            session.selectBox(Position(100.0, 220.0), Position(360.0, 360.0))
            val snap4 = syncOverlay()
            val builderIdx4 = snap4.typeChips!!.chips.indexOfFirst { it.typeId == "builder" }
            nowMs = 5_000L
            fireChipClick(builderIdx4)
            assertEquals(setOf("t1", "t2", "b1", "b2", "b3"), session.selectedIds)
            nowMs = 5_180L
            fireChipClick(builderIdx4)
            assertEquals(setOf("b1", "b2", "b3"), session.selectedIds)

            // 6. Touch long-press removes chip type without triggering single-click switch on release
            touchMode = true
            session.selectBox(Position(100.0, 220.0), Position(360.0, 360.0))
            val snap5 = syncOverlay()
            val tankIdx5 = snap5.typeChips!!.chips.indexOfFirst { it.typeId == "c_tank" }
            val tankActor = overlay.typeChipActorForTest(tankIdx5)
            tankActor.fire(InputEvent().apply {
                type = InputEvent.Type.touchDown
                this.stage = stage
                pointer = 0
                button = Input.Buttons.LEFT
                stageX = tankActor.x + 4f
                stageY = tankActor.y + 4f
            })
            tankActor.act(0.50f)
            assertEquals(setOf("b1", "b2", "b3"), session.selectedIds)
            tankActor.fire(InputEvent().apply {
                type = InputEvent.Type.touchUp
                this.stage = stage
                pointer = 0
                button = Input.Buttons.LEFT
                stageX = tankActor.x + 4f
                stageY = tankActor.y + 4f
            })
            assertEquals(setOf("b1", "b2", "b3"), session.selectedIds)

            // 7. Touch drag outside chip cancels pending long-press removal (A-1)
            session.selectBox(Position(100.0, 220.0), Position(360.0, 360.0))
            val snap6 = syncOverlay()
            val tankIdx6 = snap6.typeChips!!.chips.indexOfFirst { it.typeId == "c_tank" }
            val tankActor6 = overlay.typeChipActorForTest(tankIdx6)
            tankActor6.fire(InputEvent().apply {
                type = InputEvent.Type.touchDown
                this.stage = stage
                pointer = 0
                button = Input.Buttons.LEFT
                stageX = tankActor6.x + 4f
                stageY = tankActor6.y + 4f
            })
            tankActor6.fire(InputEvent().apply {
                type = InputEvent.Type.touchDragged
                this.stage = stage
                pointer = 0
                stageX = tankActor6.x + tankActor6.width + 20f
                stageY = tankActor6.y + 4f
            })
            tankActor6.act(0.60f)
            assertEquals(setOf("t1", "t2", "b1", "b2", "b3"), session.selectedIds, "Dragging out of chip must cancel touch long-press")
            tankActor6.fire(InputEvent().apply {
                type = InputEvent.Type.touchUp
                this.stage = stage
                pointer = 0
                button = Input.Buttons.LEFT
                stageX = tankActor6.x + tankActor6.width + 20f
                stageY = tankActor6.y + 4f
            })
            assertEquals(setOf("t1", "t2", "b1", "b2", "b3"), session.selectedIds)

            // 8. Releasing Ctrl before mouse-up still retains clicked chip type (press-time modifier sampling, A-1)
            touchMode = false
            keys += Input.Keys.CONTROL_LEFT
            tankActor6.fire(InputEvent().apply {
                type = InputEvent.Type.touchDown
                this.stage = stage
                pointer = 0
                button = Input.Buttons.LEFT
                stageX = tankActor6.x + 4f
                stageY = tankActor6.y + 4f
            })
            keys.clear()
            tankActor6.fire(InputEvent().apply {
                type = InputEvent.Type.touchUp
                this.stage = stage
                pointer = 0
                button = Input.Buttons.LEFT
                stageX = tankActor6.x + 4f
                stageY = tankActor6.y + 4f
            })
            assertEquals(setOf("t1", "t2"), session.selectedIds, "Ctrl held at touchDown must still trigger retain on touchUp")
        }
    }

    @Test
    fun multiFactorySyncProduction_queuesAllCancelsAllHandlesPartialFundsAndUnifiedRally() {
        val pack = loadPhaseSevenPack()
        val unitTypeId = "c_tank"
        val unitPrice = pack.units.getValue(unitTypeId).build!!.price

        // Part A: Enough credits for all 3 factories + aggregated badge + symmetric cancel + unified rally
        SandboxSession(buildRichRtsScenario(p1Credits = unitPrice * 5), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            // Box select all 3 mech factories (no mobile units in this y-band)
            session.selectBox(Position(90.0, 90.0), Position(350.0, 150.0))
            assertEquals(setOf("f1", "f2", "f3"), session.selectedIds)

            val res1 = session.produce(unitTypeId)
            assertTrue(res1 is ActionResult.Accepted)
            assertFalse(session.lastProductionPartialShortFunds)
            for (fid in listOf("f1", "f2", "f3")) {
                val q = session.observation.factoryQueues.single { it.factoryId == fid }
                assertEquals(1, q.items.count { it.typeId == unitTypeId }, "Factory $fid must have 1 queued $unitTypeId")
            }

            // Action key badge shows aggregated count = 3 across all 3 selected factories
            val prodView = session.productionActions.single { it.typeId == unitTypeId }
            assertEquals(3, prodView.count)
            // Sidebar queue strip still displays ONLY primary factory's queue (1 item)
            val sidebarSnap = HudSidebarProjection.project(session, menuOpen = false, simPaused = false, activeRate = OfflineRate.NORMAL)
            val firstSlot = assertNotNull(sidebarSnap.queueSection).slots.first()
            assertEquals(unitTypeId, firstSlot.typeId)
            assertEquals(1, firstSlot.count)

            // Sidebar queue strip click cancels ONLY the primary factory (A-4), while right-click action key cancels all 3
            val singleCancelRes = session.cancelProduction(unitTypeId, singleFactoryOnly = true)
            assertTrue(singleCancelRes is ActionResult.Accepted)
            val primaryFactoryId = session.selectedId!!
            assertEquals(0, session.observation.factoryQueues.single { it.factoryId == primaryFactoryId }.items.size)
            for (fid in listOf("f1", "f2", "f3").filter { it != primaryFactoryId }) {
                assertEquals(1, session.observation.factoryQueues.single { it.factoryId == fid }.items.count { it.typeId == unitTypeId })
            }

            // Symmetric right-click cancel removes 1 item from each factory that has it queued (now 0 across all 3)
            val cancelRemainingRes = session.cancelProduction(unitTypeId)
            assertTrue(cancelRemainingRes is ActionResult.Accepted)
            for (fid in listOf("f1", "f2", "f3")) {
                assertEquals(0, session.observation.factoryQueues.single { it.factoryId == fid }.items.size)
            }

            // Re-queue across all 3 factories then verify symmetric right-click cancel empties all 3 in one call
            assertTrue(session.produce(unitTypeId) is ActionResult.Accepted)
            val cancelRes = session.cancelProduction(unitTypeId)
            assertTrue(cancelRes is ActionResult.Accepted)
            for (fid in listOf("f1", "f2", "f3")) {
                val q = session.observation.factoryQueues.single { it.factoryId == fid }
                assertEquals(0, q.items.size, "Factory $fid queue must be empty after symmetric cancel")
            }

            // Right-click ground sets rally point on ALL 3 selected factories simultaneously
            val rallyPos = Position(260.0, 200.0)
            val rallyRes = session.command(rallyPos)
            assertTrue(
                rallyRes is ActionResult.Accepted,
                "Expected Accepted rally command, got $rallyRes; rallyEnabled=${pack.units["mechFactory"]?.production?.rallyEnabled}; allRallyCapable=${pack.units.filter { it.value.production?.rallyEnabled == true }.keys}",
            )
            for (fid in listOf("f1", "f2", "f3")) {
                val q = session.observation.factoryQueues.single { it.factoryId == fid }
                assertNotNull(q.rally, "Factory $fid must receive unified rally")
                assertTrue(abs(q.rally!!.x - rallyPos.x) < 1e-3 && abs(q.rally!!.y - rallyPos.y) < 1e-3)
            }

            // Cancel setRally clears all 3 selected factories
            val clearRallyRes = session.unitAction("setRally", cancelQueued = true)
            assertTrue(clearRallyRes is ActionResult.Accepted)
            for (fid in listOf("f1", "f2", "f3")) {
                assertNull(session.observation.factoryQueues.single { it.factoryId == fid }.rally)
            }
        }

        // Part B: Partial funds (enough for exactly 2 of 3 factories) -> queues 2, emits strictly 1 warning even after InGameSimulationDriver(development=true) ingests obs.actionResults (B-1)
        SandboxSession(buildRichRtsScenario(p1Credits = unitPrice * 2), options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            session.selectBox(Position(90.0, 90.0), Position(350.0, 150.0))
            assertEquals(setOf("f1", "f2", "f3"), session.selectedIds)

            val events = HudEventStream()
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
                development = true,
                evidence = ClientEvidence.NONE,
                hotspotProfiler = LiveHotspotProfiler(),
                userSettingsProvider = { UserSettings() },
                hudEvents = events,
                messageStreamState = MatchMessageStreamState(),
                uiAudio = audio,
            )

            val actionSnap = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.ZH)
            val prodKey = actionSnap.exclusiveKeys.single { it.id == "produce:$unitTypeId" }
            HudCommandDispatcher.dispatchExclusiveAction(session, null, events, prodKey, cancel = false)
            simDriver.syncHudEventsFromSession(
                current = session,
                scriptedCamera = null,
                projection = null,
                debugEnabled = true,
                computeVisibleWorldRect = { null },
            )

            val totalQueued = listOf("f1", "f2", "f3").sumOf { fid ->
                session.observation.factoryQueues.single { it.factoryId == fid }.items.count { it.typeId == unitTypeId }
            }
            assertEquals(2, totalQueued, "Must queue on 2 factories when funds cover exactly 2")
            assertTrue(session.lastProductionPartialShortFunds)
            val rejectedShortFunds = session.observation.actionResults.filterIsInstance<ActionResult.Rejected>()
                .count { it.error.code == "insufficient-funds" }
            assertEquals(0, rejectedShortFunds, "Must not submit surplus ProduceAction into core once funds are exhausted")
            assertEquals(1, events.visibleNotices().count { it.kind == HudNoticeKind.WARNING }, "Must emit strictly 1 short-funds warning even in development mode")
            assertEquals(0, audio.playCountForTest(ClientUiSoundCue.UI_ERROR), "InGameSimulationDriver must not fire duplicate UI_ERROR audio")
            audio.close()
        }
    }

    @Test
    fun controlGroups_doublePressAndRepressCenterShiftAppendAndAltSteal() {
        val scene = buildRichRtsScenario()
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

            // Save t1 into group 1 via Ctrl+1
            session.select(Position(140.0, 260.0))
            assertEquals(setOf("t1"), session.selectedIds)
            keys += Input.Keys.CONTROL_LEFT
            assertTrue(input.keyDown(Input.Keys.NUM_1))
            input.keyUp(Input.Keys.NUM_1)
            keys.clear()
            assertEquals(1, session.groupCount(1))

            // Shift+Ctrl+1 appends t2 to group 1
            session.select(Position(240.0, 260.0))
            keys += Input.Keys.CONTROL_LEFT
            keys += Input.Keys.SHIFT_LEFT
            assertTrue(input.keyDown(Input.Keys.NUM_1))
            input.keyUp(Input.Keys.NUM_1)
            keys.clear()
            assertEquals(2, session.groupCount(1))

            // Alt+Ctrl+2 steals t2 from group 1 into group 2
            session.select(Position(240.0, 260.0))
            keys += Input.Keys.CONTROL_LEFT
            keys += Input.Keys.ALT_LEFT
            assertTrue(input.keyDown(Input.Keys.NUM_2))
            input.keyUp(Input.Keys.NUM_2)
            keys.clear()
            assertEquals(1, session.groupCount(1), "t2 must be stolen out of group 1")
            assertEquals(1, session.groupCount(2), "t2 must now belong to group 2")

            // Zoom in so camera can pan freely, move far away, press 2 once (selects t2), press 2 again (re-press centers camera)
            map.zoomAt(map.mapArea.left + map.mapArea.width * 0.5, map.mapArea.bottom + map.mapArea.height * 0.5, -6.0)
            map.centerOn(Position(500.0, 350.0))
            session.select(Position(140.0, 260.0))
            val beforeCenter = map.camera.center
            assertTrue(input.keyDown(Input.Keys.NUM_2))
            input.keyUp(Input.Keys.NUM_2)
            assertEquals(setOf("t2"), session.selectedIds)
            assertEquals(beforeCenter, map.camera.center, "First recall switches selection without snapping camera")

            assertTrue(input.keyDown(Input.Keys.NUM_2))
            input.keyUp(Input.Keys.NUM_2)
            assertTrue(
                abs(map.camera.center.x - 240.0) < 2.0 && abs(map.camera.center.y - 260.0) < 2.0,
                "Re-pressing active control group must center camera on group; got ${map.camera.center}",
            )
        }
    }

    @Test
    fun hotkeys_periodIdleBuildersCycleF2AllCombatUnitsAndDHoldPosition() {
        val scene = buildRichRtsScenario()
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

            // 1. All 3 builders start idle; put b3 on move order so only b1 & b2 remain idle
            assertEquals(3, session.idleBuilderCount)
            session.select(Position(340.0, 340.0))
            assertEquals(setOf("b3"), session.selectedIds)
            assertTrue(session.move(Position(500.0, 340.0)) is ActionResult.Accepted)
            assertEquals(2, session.idleBuilderCount)
            val hudSnapIdle = HudSidebarProjection.project(session, menuOpen = false, simPaused = false, activeRate = OfflineRate.NORMAL)
            assertEquals(2, hudSnapIdle.idleBuilderCount)

            // Period (.) cycles b1 -> b2 -> b1 and centers camera
            assertTrue(input.keyDown(Input.Keys.PERIOD))
            input.keyUp(Input.Keys.PERIOD)
            assertEquals(setOf("b1"), session.selectedIds)
            assertTrue(input.keyDown(Input.Keys.PERIOD))
            input.keyUp(Input.Keys.PERIOD)
            assertEquals(setOf("b2"), session.selectedIds)
            assertTrue(input.keyDown(Input.Keys.PERIOD))
            input.keyUp(Input.Keys.PERIOD)
            assertEquals(setOf("b1"), session.selectedIds)

            // 2. F2 selects all mobile combat units (t1, t2, t3) and excludes builders & factories
            assertTrue(input.keyDown(Input.Keys.F2))
            input.keyUp(Input.Keys.F2)
            assertEquals(setOf("t1", "t2", "t3"), session.selectedIds)

            // 3. D issues HoldPositionAction, marks units holdPosition=true & activates common command key
            assertTrue(input.keyDown(Input.Keys.D))
            input.keyUp(Input.Keys.D)
            assertTrue(session.isHoldPositionActive)
            for (tid in listOf("t1", "t2", "t3")) {
                assertTrue(session.unitById(tid)!!.holdPosition, "$tid must enter holdPosition after D")
            }
            val actionSnapHold = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.ZH)
            val holdCmd = actionSnapHold.commonCommands.single { it.id == "hold-position" }
            assertTrue(holdCmd.active)
            assertEquals("D", holdCmd.hotkey)

            // Issuing a move order clears holdPosition
            assertTrue(session.move(Position(300.0, 260.0)) is ActionResult.Accepted)
            assertFalse(session.isHoldPositionActive)
        }
    }
}
