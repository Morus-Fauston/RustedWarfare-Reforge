package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiTokens
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.hud.HudSubWorldSwitchBar
import com.rustedwarfare.reforge.client.hud.HudSubWorldTabModel
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.cycleActiveWorld
import com.rustedwarfare.reforge.client.session.groupHasOffWorldMembers
import com.rustedwarfare.reforge.client.session.saveCameraForActiveWorld
import com.rustedwarfare.reforge.client.session.savedCameraForWorld
import com.rustedwarfare.reforge.client.session.subWorldHasOwnAliveUnits
import com.rustedwarfare.reforge.client.session.subWorldLabel
import com.rustedwarfare.reforge.client.session.switchActiveWorld
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

/**
 * Automated verification for `ENG-P039-004`:
 * 1. Single-world (`worlds.size == 1`) zero-disturbance HUD contract (`HudSubWorldSwitchBar` hidden, zero bounds, zero hit rect).
 * 2. Multi-world (`worlds.size >= 2`) compact switch bar layout under standard and notch `DisplaySafeInsets`, click & `PageUp/PageDown`
 *    switching, per-world camera memory, and strict `activeWorldId` routing for move/build/blueprint/sandbox commands.
 * 3. Cross-world `/tp` anti-hijack (zero `activeWorldId` or camera jump), live-selection auto-eviction, preserved `1..0` control
 *    group bindings across worlds, and single/double-tap cross-world group chase.
 * 4. Zero offscreen `FrameBuffer` (FBO) static guard on battlefield rendering sources.
 */
class MultiWorldHudAndControlGroupChaseTest {
    @Test fun animatedPoseAndRotatedTurretReserveTheWholeStackAboveTheSprite() {
        val stack = com.rustedwarfare.reforge.client.overlay.UnitOverheadStackLayout()
        stack.track("animated")
        stack.recordSprite("animated", 120f, 30f, 100f, 0f)
        assertEquals(173.5f, stack.barBase("animated", 130f))
        stack.recordSprite("animated", 136f, 100f, 20f, 90f)
        val base = stack.barBase("animated", 130f)
        assertEquals(189.5f, base)
        val bars = stack.bars("animated", 50f, 130f, 20f, shield = true)
        assertTrue(bars.y > 186f && bars.y + bars.height > base + 8f)
        val text = Rectangle(10f, stack.next(bars), 80f, 30f)
        val arrow = Rectangle(35f, stack.next(text) + 6f, 30f, 24f)
        val button = Rectangle(0f, stack.next(arrow), 100f, 44f)
        for ((lower, upper) in listOf(bars, text, arrow, button).zipWithNext()) {
            assertTrue(lower.y + lower.height < upper.y && !lower.overlaps(upper))
        }
    }

    @Test fun sameIdReplacementWithEqualHashRefreshesTheDisplayedSpans() {
        val cache = com.rustedwarfare.reforge.client.hud.RichTextRenderer.SlotLayoutCache()
        val font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
        fun text(value: String) = cache.getOrMeasure("tip", "",
            listOf(com.rustedwarfare.reforge.core.sim.text.StyledTextSpan(value)), font, null).lines.single().spans.single().text
        assertEquals("Aa", text("Aa"))
        assertEquals("BB", text("BB"))
    }


    private fun corePack(): LoadedContentPack =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value

    private fun openMap(
        w: Int,
        h: Int,
        objects: List<MapObjectDefinition> = emptyList(),
    ): MapDefinition = MapDefinition(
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
        mapObjects = objects,
    )

    private fun multiWorldScenario(clockSeed: Int = 1): Scenario {
        val pack = corePack()
        val mapA = openMap(
            40,
            30,
            listOf(
                MapObjectDefinition(
                    uid = 1,
                    name = "gate_a",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(420.0, 200.0, 40.0, 80.0),
                ),
            ),
        )
        val mapB = openMap(
            64,
            36,
            listOf(
                MapObjectDefinition(
                    uid = 2,
                    name = "gate_b",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(200.0, 240.0, 40.0, 80.0),
                ),
            ),
        )
        val spawns = listOf(
            UnitSpawn("p1_tank_a1", "p1", "c_tank", Position(180.0, 180.0), 0.0, worldId = "alpha"),
            UnitSpawn("p1_tank_a2", "p1", "c_tank", Position(240.0, 180.0), 0.0, worldId = "alpha"),
            UnitSpawn("p1_builder_a", "p1", "builder", Position(180.0, 260.0), 0.0, worldId = "alpha"),
            UnitSpawn("p1_builder_b", "p1", "builder", Position(520.0, 320.0), 0.0, worldId = "beta"),
            UnitSpawn("p2_tank_b", "p2", "c_tank", Position(900.0, 420.0), 180.0, worldId = "beta"),
        )
        val objIds = spawns.sortedBy { it.unitId }.mapIndexed { idx, sp -> sp.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = "p039-004-multiworld-$clockSeed",
            map = mapA,
            unitDefinitions = pack.units,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, teamId = "t1"),
                Player("p2", PlayerControl.NONE, teamId = "t2"),
            ),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            combatContract = CombatContract(worldSeed = 42, initialFrameCounter = 0, unitObjectIds = objIds, nextObjectId = objIds.size.toLong() + 1L),
            economyContract = EconomyContract(mapOf("p1" to 10_000L, "p2" to 10_000L)),
            subWorlds = listOf(
                ScenarioSubWorld("alpha", mapA, wakeOnEnter = false, displayName = "Alpha Front"),
                ScenarioSubWorld("beta", mapB, wakeOnEnter = true, displayName = "Beta Flank"),
            ),
            defaultWorldId = "alpha",
        )
    }

    private fun headlessSkin(): Skin {
        val skin = Skin()
        skin.add("white", TextureRegion(), TextureRegion::class.java)
        return skin
    }

    @Test
    fun single_world_hud_switch_bar_is_completely_hidden_with_zero_hit_area() {
        val selected = mutableListOf<String>()
        val bar = HudSubWorldSwitchBar(
            skin = headlessSkin(),
            touchControlsProvider = { false },
            fontsProvider = { null },
            fallbackFontProvider = { BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true) },
            onSelectWorld = { selected += it },
        )
        val sysRect = Rectangle(8f, 684f, 220f, 28f)
        bar.update(
            visible = true,
            worlds = listOf(HudSubWorldTabModel("main", "Main", active = true, hasOwnAliveUnits = true)),
            sysBarRect = sysRect,
            maxRightX = 960f,
            safeInsets = DisplaySafeInsets.ZERO,
        )
        assertFalse(bar.isVisible, "Single-world HUD must keep HudSubWorldSwitchBar invisible")
        assertEquals(0, bar.tabCountForTest, "Single-world HUD must create zero sub-world tab actors")
        assertEquals(Rectangle(0f, 0f, 0f, 0f), bar.barBoundsForTest())
        assertTrue(bar.drawnActions().isEmpty())
        assertFalse(bar.containsPoint(240f, 696f))
        assertNull(bar.hit(240f, 696f, true))
        assertTrue(selected.isEmpty())
    }

    @Test
    fun multi_world_switch_bar_respects_safe_insets_and_never_overlaps_sysbar_or_sidebar() {
        val bar = HudSubWorldSwitchBar(
            skin = headlessSkin(),
            touchControlsProvider = { false },
            fontsProvider = { null },
            fallbackFontProvider = { BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true) },
            onSelectWorld = {},
        )
        val tabs = listOf(
            HudSubWorldTabModel("alpha", "Alpha Front", active = true, hasOwnAliveUnits = true),
            HudSubWorldTabModel("beta", "Beta Flank", active = false, hasOwnAliveUnits = true),
        )
        // Standard desktop viewport: fits cleanly on Row 1 right of sysBarRect
        val sysDesktop = Rectangle(8f, 684f, 220f, 28f)
        bar.update(
            visible = true,
            worlds = tabs,
            sysBarRect = sysDesktop,
            maxRightX = 1040f,
            safeInsets = DisplaySafeInsets.ZERO,
        )
        assertTrue(bar.isVisible)
        assertEquals(2, bar.tabCountForTest)
        val bDesktop = bar.barBoundsForTest()
        assertFalse(bar.isOnSecondRow)
        assertTrue(bDesktop.x >= sysDesktop.x + sysDesktop.width + 7.5f, "Must sit strictly right of sysBarRect: $bDesktop")
        assertTrue(bDesktop.x + bDesktop.width <= 1040.5f, "Must stay strictly left of sidebar: $bDesktop")
        assertEquals(listOf("subworld:alpha", "subworld:beta"), bar.drawnActions().map { it.actionId })

        // Narrow/notched viewport with large safe insets: wraps cleanly to Row 2 inside safe margins
        val notchInsets = DisplaySafeInsets(left = 96f, right = 48f, top = 24f, bottom = 36f)
        val sysNotch = Rectangle(104f, 580f, 240f, 28f)
        bar.update(
            visible = true,
            worlds = tabs,
            sysBarRect = sysNotch,
            maxRightX = 430f,
            safeInsets = notchInsets,
        )
        assertTrue(bar.isVisible)
        assertTrue(bar.isOnSecondRow, "Tight notched viewport should wrap cleanly to Row 2 below sysBarRect")
        val bNotch = bar.barBoundsForTest()
        assertTrue(bNotch.x >= notchInsets.left + UiTokens.SCREEN_MARGIN - 0.5f, "Must respect left safe inset: $bNotch")
        assertTrue(bNotch.x + bNotch.width <= 430.5f, "Must stay strictly left of sidebar under notch: $bNotch")
        assertTrue(bNotch.y + bNotch.height <= sysNotch.y, "Row 2 must sit cleanly below sysBarRect without overlap: $bNotch vs $sysNotch")
    }

    @Test
    fun capsulePressIsDeferredUntilReleaseAndBoxSelectionWinsForBothPointerModes() {
        for (touch in listOf(false, true)) {
            SandboxSession(scenario = multiWorldScenario(), options = SandboxOptions(deploymentEnabled = true)).use { session ->
                val map = MapProjection(800.0, 600.0)
                val input = com.rustedwarfare.reforge.client.input.SandboxInput(
                    { session }, { map }, { x, y -> Position(x.toDouble(), y.toDouble()) },
                    { true }, { false }, { false }, touchControls = touch,
                )
                session.submitSandboxCommand("/button world set call p1_tank_a1 \"Call\" hotkey=K")
                session.tick()
                val x = map.x(130.0).toInt()
                val y = map.y(120.0).toInt()
                val endX = map.x(290.0).toInt()
                val endY = map.y(210.0).toInt()
                val pointer = if (touch) 2 else 0
                fun draw(collapsed: Boolean = false) {
                    input.campaign.beginFrame(session)
                    input.campaign.place("call", Rectangle(x - 45f, y - 22f, 90f, 44f), collapsed)
                }
                fun clicked() = session.observation.buttons.single().lastClickStep
                draw()
                assertTrue(input.touchDown(x, y, pointer, Input.Buttons.LEFT))
                input.touchDragged(endX, endY, pointer)
                input.touchUp(endX, endY, pointer, Input.Buttons.LEFT)
                assertTrue("p1_tank_a1" in session.selectedIds)
                session.tick()
                assertNull(clicked())
                draw()
                input.touchDown(x, y, pointer, Input.Buttons.LEFT)
                input.touchDragged(endX, endY, pointer)
                input.touchUp(x, y, pointer, Input.Buttons.LEFT)
                session.tick()
                assertNull(clicked())
                fun tap() {
                    input.touchDown(x, y, pointer, Input.Buttons.LEFT)
                    input.touchUp(x, y, pointer, Input.Buttons.LEFT)
                    session.tick()
                }
                // The pooled slot now belongs to a different button. Neither identity nor
                // compact state on the earlier pointer-down can follow the slot.
                draw(true)
                input.touchDown(x, y, pointer, Input.Buttons.LEFT)
                input.campaign.beginFrame(session)
                input.campaign.place("replacement", Rectangle(x - 45f, y - 22f, 90f, 44f), true)
                input.touchUp(x, y, pointer, Input.Buttons.LEFT)
                assertFalse(input.campaign.expanded("replacement"))
                assertFalse(input.campaign.expanded("call"))
                draw(true)
                tap()
                assertNull(clicked())
                assertTrue(input.campaign.expanded("call"))
                draw()
                tap()
                val click = assertNotNull(clicked())
                if (!touch) {
                    draw()
                    assertTrue(input.keyDown(Input.Keys.K))
                    session.tick()
                    assertTrue(assertNotNull(clicked()) > click)
                }
                input.campaign.beginFrame(null)
                val last = clicked()
                tap()
                assertEquals(last, clicked())
            }
        }
    }

    @Test
    fun anchoredButtonOverOverscrollVoidKeepsSelectionAndHonorsDragThreshold() {
        for (touch in listOf(false, true)) {
            SandboxSession(scenario = multiWorldScenario(), options = SandboxOptions(deploymentEnabled = true)).use { session ->
                val map = MapProjection(800.0, 600.0, fillViewport = true, overscrollFence = true)
                map.centerOn(Position(400.0, 0.0))
                val input = com.rustedwarfare.reforge.client.input.SandboxInput(
                    { session }, { map }, { x, y -> Position(x.toDouble(), y.toDouble()) },
                    { true }, { false }, { false }, touchControls = touch,
                )
                session.submitSandboxCommand("/button screen set call top_center \"Call\"")
                session.tick()
                val pointer = if (touch) 2 else 0
                val x = 324
                val y = 461
                assertNull(map.toWorld(x.toDouble(), y.toDouble()))
                assertNotNull(map.groundPoint(x.toDouble(), y.toDouble()))
                input.campaign.beginFrame(session)
                input.campaign.place("call", Rectangle(x - 45f, y - 22f, 90f, 44f), false)
                assertTrue(input.touchDown(x, y, pointer, Input.Buttons.LEFT))
                input.touchDragged(x + 16, y, pointer)
                input.touchUp(x, y, pointer, Input.Buttons.LEFT)
                session.tick()
                assertNull(session.observation.buttons.single().lastClickStep)
                session.selectDeployedUnit("p1_tank_a1")
                assertTrue("p1_tank_a1" in session.selectedIds)
                assertTrue(input.touchDown(x, y, pointer, Input.Buttons.LEFT))
                input.touchUp(x, y, pointer, Input.Buttons.LEFT)
                session.tick()
                assertNotNull(session.observation.buttons.single().lastClickStep)
                assertTrue("p1_tank_a1" in session.selectedIds)
            }
        }
    }

    @Test
    fun sameTickLabelAndSecondaryRevocationKeepFallbackByOldFocus() {
        val base = multiWorldScenario()
        val scene = base.copy(subWorlds = base.subWorlds + listOf(ScenarioSubWorld("c", base.map), ScenarioSubWorld("d", base.map)))
        for (initial in listOf("alpha", "d")) {
            SandboxSession(scenario = scene, options = SandboxOptions(deploymentEnabled = true)).use { session ->
                if (initial == "d") assertTrue(session.switchActiveWorld("d"))
                session.submitSandboxCommand("/world select revoke alpha fallback=c")
                session.submitSandboxCommand("/world select revoke d fallback=beta")
                session.submitSandboxCommand("/world select allow beta label=\"East\"")
                session.tick()
                assertEquals(if (initial == "d") "beta" else "c", session.activeWorldId)
                assertEquals("East", session.subWorldLabel("beta"))
            }
        }
    }

    @Test
    fun hiddenSleepingWorldKeepsGroupWithoutExposingItsPosition() {
        SandboxSession(scenario = multiWorldScenario(), options = SandboxOptions(deploymentEnabled = true)).use { session ->
            fun apply(command: String) {
                val receipt = session.submitSandboxCommand("/world $command")
                session.tick()
                assertEquals(SandboxCommandStatus.APPLIED, assertNotNull(session.sandboxReceipt(receipt.sequence)).status)
            }
            assertTrue(session.switchActiveWorld("beta"))
            session.select(Position(520.0, 320.0))
            val members = setOf("p1_builder_b")
            assertEquals(members, session.selectedIds)
            session.selectionController.saveGroup(1)
            apply("sleep beta hide_tab=true fallback=alpha")
            repeat(8) { session.tick() }
            assertEquals("alpha", session.activeWorldId)
            assertFalse(session.switchActiveWorld("beta"))
            assertNull(session.multiWorldState.resolveRemoteGroupChase(members.toList(), "alpha"))
            assertEquals(1, session.groupCount(1))
            apply("wake beta")
            assertEquals(1, session.groupCount(1))
            session.selectionController.recallGroup(1)
            assertEquals(members, session.selectedIds)
            apply("destroy beta fallback=alpha")
            assertEquals(0, session.groupCount(1))
        }
    }

    @Test
    fun playerTabsAndGroupFocusFollowAuthoritativeStageAccess() {
        val scene = multiWorldScenario()
        val hidden = scene.copy(subWorlds = scene.subWorlds.map { it.copy(initiallySelectable = it.worldId == "alpha") })
        SandboxSession(scenario = hidden, options = SandboxOptions(deploymentEnabled = true)).use { session ->
            fun apply(command: String) {
                val queued = session.submitSandboxCommand("/$command")
                assertEquals(SandboxCommandStatus.QUEUED, queued.status, queued.code)
                session.tick()
                val settled = assertNotNull(session.sandboxReceipt(queued.sequence))
                assertEquals(SandboxCommandStatus.APPLIED, settled.status, settled.code)
            }
            assertEquals(listOf("alpha"), session.subWorldIds)
            assertFalse(session.isMultiWorld)
            assertFalse(session.cycleActiveWorld(1))
            assertFalse(session.switchActiveWorld("beta"))
            apply("world select allow beta audience=player:p1 label=\"East Gate\"")
            assertEquals(listOf("alpha", "beta"), session.observation.stages.choices.map { it.worldId })
            assertEquals("East Gate", session.subWorldLabel("beta"))
            assertTrue(session.cycleActiveWorld(-1))
            assertEquals("beta", session.activeWorldId)
            apply("world select revoke beta fallback=alpha")
            assertEquals("alpha", session.activeWorldId)
            assertFalse(session.isMultiWorld)
            assertNull(session.multiWorldState.resolveRemoteGroupChase(listOf("p1_builder_b"), "alpha"))
            apply("camera locate beta 520 320 audience=player:p1")
            val projection = MapProjection(1280.0, 720.0)
            session.updateCamera(com.rustedwarfare.reforge.client.session.OfflineCameraController(projection))
            assertEquals("beta", session.activeWorldId)
            apply("world destroy beta fallback=alpha")
            assertEquals("alpha", session.activeWorldId)
            assertTrue("beta" in session.observation.stages.destroyed)
            assertFalse(session.cycleActiveWorld(-1))
        }
    }

    @Test
    fun multi_world_switching_updates_observation_dimensions_camera_memory_and_routes_commands_to_active_world() {
        val scenario = multiWorldScenario(clockSeed = 2)
        val projection = MapProjection(
            scenario.map.widthTiles.toDouble() * scenario.map.tileWidth,
            scenario.map.heightTiles.toDouble() * scenario.map.tileHeight,
        )
        SandboxSession(
            scenario = scenario,
            options = SandboxOptions(deploymentEnabled = true),
        ).use { session ->
            assertTrue(session.isMultiWorld)
            assertEquals("alpha", session.activeWorldId)
            assertEquals("Alpha Front", session.subWorldLabel("alpha"))
            assertEquals("Beta Flank", session.subWorldLabel("beta"))
            assertEquals(40, session.activeMapDefinition.widthTiles)
            assertEquals("alpha", session.observation.subWorldId)
            assertTrue(session.observation.units.any { it.unitId == "p1_tank_a1" })
            assertTrue(session.observation.units.none { it.unitId == "p1_builder_b" })

            // Pan camera in Alpha and save it
            val alphaCam = MapCamera(Position(360.0, 240.0), 1.5)
            projection.restoreCamera(alphaCam)
            val actualAlphaCam = projection.camera
            session.saveCameraForActiveWorld(actualAlphaCam)

            // Switch to Beta (simulating tab click / PageDown)
            assertTrue(session.cycleActiveWorld(+1))
            assertEquals("beta", session.activeWorldId)
            assertEquals(64, session.activeMapDefinition.widthTiles)
            assertEquals(36, session.activeMapDefinition.heightTiles)
            assertEquals("beta", session.observation.subWorldId)
            assertTrue(session.observation.units.any { it.unitId == "p1_builder_b" })
            assertTrue(session.observation.units.none { it.unitId == "p1_tank_a1" })

            // Reconfigure projection to Beta bounds & save a distinct Beta camera
            val betaW = session.activeMapDefinition.widthTiles.toDouble() * session.activeMapDefinition.tileWidth
            val betaH = session.activeMapDefinition.heightTiles.toDouble() * session.activeMapDefinition.tileHeight
            val betaCam = MapCamera(Position(720.0, 410.0), 1.5)
            projection.reconfigureWorldBounds(betaW, betaH, betaCam)
            assertEquals(1280.0, projection.worldWidth)
            assertEquals(720.0, projection.worldHeight)
            val actualBetaCam = projection.camera
            session.saveCameraForActiveWorld(actualBetaCam)

            // Issue build order & sandbox /spawn (without explicit world:) while focused on Beta -> MUST route to Beta!
            session.select(Position(520.0, 320.0))
            assertEquals(setOf("p1_builder_b"), session.selectedIds)
            val buildRes = session.build("c_turret_t1", Position(580.0, 320.0))
            assertIs<ActionResult.Accepted>(buildRes)

            val spawnReceipt = session.submitSandboxCommand("/spawn c_tank 460 320 p1")
            assertEquals(SandboxCommandStatus.QUEUED, spawnReceipt.status)
            repeat(4) { session.tick() }
            val settled = assertNotNull(session.sandboxReceipt(spawnReceipt.sequence))
            assertEquals(SandboxCommandStatus.APPLIED, settled.status)
            val spawnedId = assertNotNull(settled.unitId)
            assertTrue(session.observation.units.any { it.unitId == spawnedId }, "Spawned unit must appear in active sub-world Beta")

            // Cycle back via PageUp (-1) -> restores Alpha & Alpha's saved camera, and spawned unit is NOT in Alpha!
            assertTrue(session.cycleActiveWorld(-1))
            assertEquals("alpha", session.activeWorldId)
            assertEquals(40, session.activeMapDefinition.widthTiles)
            assertTrue(session.observation.units.none { it.unitId == spawnedId })
            val restoredAlphaCam = assertNotNull(session.savedCameraForWorld("alpha"))
            assertEquals(actualAlphaCam.center, restoredAlphaCam.center)
            assertEquals(actualAlphaCam.zoom, restoredAlphaCam.zoom)
            val restoredBetaCam = assertNotNull(session.savedCameraForWorld("beta"))
            assertEquals(actualBetaCam.center, restoredBetaCam.center)
            assertEquals(actualBetaCam.zoom, restoredBetaCam.zoom)
        }
    }

    @Test
    fun cross_world_tp_does_not_hijack_camera_evicts_live_selection_preserves_control_group_and_double_tap_chases() {
        var nowMs = 1_000L
        val scenario = multiWorldScenario(clockSeed = 3)
        val cameraLog = mutableListOf<Pair<String, Position?>>()
        var cameraCenter = Position(180.0, 180.0)

        SandboxSession(
            scenario = scenario,
            options = SandboxOptions(deploymentEnabled = true),
            clockMillis = { nowMs },
        ).use { session ->
            session.onActiveWorldChanged = { _, targetWorldId, focusPos ->
                cameraLog += targetWorldId to focusPos
                if (focusPos != null) cameraCenter = focusPos
            }

            // 1. Select p1_tank_a1 in Alpha, save to Control Group 1
            session.select(Position(180.0, 180.0))
            assertEquals(setOf("p1_tank_a1"), session.selectedIds)
            session.selectionController.saveGroup(1)
            assertEquals(1, session.groupCount(1))
            assertFalse(session.groupHasOffWorldMembers(1))

            // 2. Also bind mixed group 2 = {p1_tank_a1, p1_tank_a2}
            session.selectBox(Position(150.0, 150.0), Position(270.0, 210.0))
            assertEquals(setOf("p1_tank_a1", "p1_tank_a2"), session.selectedIds)
            session.selectionController.saveGroup(2)
            assertEquals(2, session.groupCount(2))

            // 3. Re-select only p1_tank_a1, then /tp p1_tank_a1 -> Beta (400, 360)
            session.select(Position(180.0, 180.0))
            assertEquals(setOf("p1_tank_a1"), session.selectedIds)
            val tpReceipt = session.submitSandboxCommand("/tp p1_tank_a1 beta 400 360")
            assertEquals(SandboxCommandStatus.QUEUED, tpReceipt.status)
            repeat(3) { session.tick() }
            assertEquals(SandboxCommandStatus.APPLIED, session.sandboxReceipt(tpReceipt.sequence)?.status)

            // 4. Anti-hijack & eviction invariants:
            //    - activeWorldId MUST remain "alpha"
            //    - cameraCenter MUST remain untouched (zero hijack)
            //    - p1_tank_a1 MUST be auto-evicted from live selection
            //    - Control Group 1 & 2 MUST retain full live counts and mark off-world presence!
            assertEquals("alpha", session.activeWorldId, "/tp must NEVER hijack local activeWorldId")
            assertEquals(Position(180.0, 180.0), cameraCenter, "/tp must NEVER hijack local camera")
            assertTrue(cameraLog.isEmpty(), "Zero automatic world switches allowed on /tp")
            assertTrue(session.selectedIds.isEmpty(), "Transferred-out unit must be auto-evicted from live selection")
            assertEquals(1, session.groupCount(1), "Group 1 must preserve binding across sub-worlds")
            assertTrue(session.groupHasOffWorldMembers(1), "Group 1 must indicate off-world member presence")
            assertEquals(2, session.groupCount(2), "Mixed Group 2 must preserve both local and off-world counts")
            assertTrue(session.groupHasOffWorldMembers(2))
            assertTrue(session.subWorldHasOwnAliveUnits("beta"))

            // 5. Mixed Group 2 single-tap selects ONLY local member (p1_tank_a2) without switching world!
            nowMs = 2_000L
            val singleMixFocus = session.selectionController.recallGroup(2, additive = false)
            assertEquals("alpha", session.activeWorldId, "Single-tap on mixed group must stay in active world")
            assertEquals(setOf("p1_tank_a2"), session.selectedIds)
            assertNull(singleMixFocus)

            // 6. Double-tap on mixed Group 2 (equal split 1 in Alpha vs 1 in Beta -> chases Beta!)
            nowMs = 2_250L
            val doubleMixFocus = session.selectionController.recallGroup(2, additive = false)
            assertEquals("beta", session.activeWorldId, "Double-tap on mixed group must chase into Beta")
            assertEquals(setOf("p1_tank_a1"), session.selectedIds)
            assertNotNull(doubleMixFocus)
            assertEquals(400.0, doubleMixFocus.x, 40.0)
            assertEquals(360.0, doubleMixFocus.y, 40.0)

            // 7. Return to Alpha, then recall Group 1 (100% off-world in Beta): auto-switches to Beta & focuses p1_tank_a1!
            assertTrue(session.switchActiveWorld("alpha"))
            assertEquals("alpha", session.activeWorldId)
            nowMs = 5_000L
            val chasedFocus = session.selectionController.recallGroup(1, additive = false)
            assertEquals("beta", session.activeWorldId, "Recalling all-remote Group 1 must switch activeWorldId to Beta")
            assertEquals(setOf("p1_tank_a1"), session.selectedIds)
            assertNotNull(chasedFocus)
            assertEquals(400.0, chasedFocus.x, 40.0)
            assertEquals(360.0, chasedFocus.y, 40.0)
        }
    }

    @Test
    fun same_size_multi_world_with_fog_never_reuses_previous_world_knowledge_snapshot() {
        val pack = corePack()
        val mapA = openMap(40, 30)
        val mapB = openMap(40, 30)
        val spawns = listOf(
            UnitSpawn("p1_a", "p1", "c_tank", Position(120.0, 120.0), 0.0, worldId = "alpha"),
            UnitSpawn("p1_b", "p1", "c_tank", Position(640.0, 460.0), 0.0, worldId = "beta"),
        )
        val objIds = spawns.sortedBy { it.unitId }.mapIndexed { idx, sp -> sp.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "p039-004-same-size-fog",
            map = mapA,
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL, teamId = "t1")),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            automaticVision = com.rustedwarfare.reforge.core.knowledge.KnowledgeRules(
                retention = com.rustedwarfare.reforge.core.knowledge.TerrainRetention.MEMORY,
                pathSource = com.rustedwarfare.reforge.core.knowledge.PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = false,
            ),
            combatContract = CombatContract(worldSeed = 42, initialFrameCounter = 0, unitObjectIds = objIds, nextObjectId = objIds.size.toLong() + 1L),
            economyContract = EconomyContract(mapOf("p1" to 4000L)),
            subWorlds = listOf(
                ScenarioSubWorld("alpha", mapA, wakeOnEnter = false, displayName = "Surface"),
                ScenarioSubWorld("beta", mapB, wakeOnEnter = false, displayName = "Underground"),
            ),
            defaultWorldId = "alpha",
        )
        SandboxSession(scenario = scenario, options = SandboxOptions(mode = com.rustedwarfare.reforge.client.session.SandboxMode.MEMORY)).use { session ->
            val cellA = (120 / 20) + (120 / 20) * 40
            val cellB = (640 / 20) + (460 / 20) * 40
            assertTrue(session.frame.isCellVisibleAt(cellA), "Alpha must see cellA around p1_a")
            assertFalse(session.frame.isCellVisibleAt(cellB), "Alpha must NOT see cellB far from p1_a")

            assertTrue(session.switchActiveWorld("beta"))
            assertEquals("beta", session.observation.subWorldId)
            assertTrue(session.frame.isCellVisibleAt(cellB), "Beta (same 40x30 size!) must switch KnowledgeSnapshot and see cellB")
            assertFalse(session.frame.isCellVisibleAt(cellA), "Beta must NOT reuse Alpha's KnowledgeSnapshot for cellA")

            assertTrue(session.switchActiveWorld("alpha"))
            assertTrue(session.frame.isCellVisibleAt(cellA))
            assertFalse(session.frame.isCellVisibleAt(cellB))
        }
    }

    @Test
    fun cross_world_projectile_events_never_bleed_across_sub_worlds_or_leak_through_fog() {
        val pack = corePack()
        val mapA = openMap(40, 30)
        val mapB = openMap(40, 30)
        val spawns = listOf(
            // p1 has vision at (180, 180) in Alpha ONLY; NO p1 units in Beta!
            UnitSpawn("p1_watch_a", "p1", "c_tank", Position(180.0, 180.0), 0.0, worldId = "alpha"),
            // In Beta, p2 and p3 tanks fight right at (180, 180) — same coordinates under p1's Beta fog!
            UnitSpawn("p2_b", "p2", "c_tank", Position(160.0, 180.0), 0.0, worldId = "beta"),
            UnitSpawn("p3_b", "p3", "c_tank", Position(200.0, 180.0), 180.0, worldId = "beta"),
        )
        val objIds = spawns.sortedBy { it.unitId }.mapIndexed { idx, sp -> sp.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "p039-004-proj-event-isolation",
            map = mapA,
            unitDefinitions = pack.units,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, teamId = "t1"),
                Player("p2", PlayerControl.NONE, teamId = "t2"),
                Player("p3", PlayerControl.NONE, teamId = "t3"),
            ),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            automaticVision = com.rustedwarfare.reforge.core.knowledge.KnowledgeRules(
                retention = com.rustedwarfare.reforge.core.knowledge.TerrainRetention.MEMORY,
                pathSource = com.rustedwarfare.reforge.core.knowledge.PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = false,
            ),
            combatContract = CombatContract(worldSeed = 42, initialFrameCounter = 0, unitObjectIds = objIds, nextObjectId = objIds.size.toLong() + 1L),
            economyContract = EconomyContract(mapOf("p1" to 4000L, "p2" to 4000L, "p3" to 4000L)),
            subWorlds = listOf(
                ScenarioSubWorld("alpha", mapA, wakeOnEnter = false),
                ScenarioSubWorld("beta", mapB, wakeOnEnter = false),
            ),
            defaultWorldId = "alpha",
        )
        val init = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario))
        val ctx = init.context
        try {
            var betaSawProjectileEvents = false
            for (step in 0L until 60L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val obsBetaP2 = ctx.observePlayer(ctx.world, "p2", "beta")
                if (obsBetaP2.projectileEvents.isNotEmpty() || obsBetaP2.projectiles.isNotEmpty()) {
                    betaSawProjectileEvents = true
                }
                val obsAlphaP1 = ctx.observePlayer(ctx.world, "p1", "alpha")
                assertTrue(
                    obsAlphaP1.projectileEvents.isEmpty(),
                    "Alpha must NEVER receive Beta projectile events at matching coordinates (step=$step): ${obsAlphaP1.projectileEvents}",
                )
                assertTrue(
                    obsAlphaP1.projectiles.isEmpty(),
                    "Alpha must NEVER receive Beta active projectiles (step=$step): ${obsAlphaP1.projectiles}",
                )
            }
            assertTrue(betaSawProjectileEvents, "Beta combat must actually fire projectiles to prove isolation")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun battlefield_renderer_sources_maintain_zero_offscreen_framebuffer_fbo() {
        val repo = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .first { Files.isDirectory(it.resolve("Engine/client/src/main/kotlin")) }
        val renderRoots = listOf(
            repo.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/render"),
            repo.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/overlay"),
            repo.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/hud"),
        )
        for (dir in renderRoots) {
            Files.walk(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.forEach { file ->
                    val text = Files.readString(file)
                    assertFalse(
                        text.contains("FrameBuffer") || text.contains("GLFrameBuffer"),
                        "Zero offscreen FrameBuffer (FBO) allowed in battlefield/HUD pipeline: $file",
                    )
                }
            }
        }
    }
}
