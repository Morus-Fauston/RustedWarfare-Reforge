package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.rustedwarfare.reforge.core.sim.Position
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * UI-P006-001 verification suite:
 * 1. Multi-touch pointer ownership allocator (`TouchPointerOwnership`), concurrency while holding joystick,
 *    3rd-finger guard, `touchCancelled` / lifecycle cleanup, and `180ms` dual-release single-tap suppression.
 * 2. Abolished `pointer != 0` locks across `SandboxInput`, `HudActionPanel`, `HudControlGroupBar`,
 *    `InGameHudOverlay`, and minimap/joystick concurrency.
 * 3. `TouchControlPreset` / `TouchSingleDragMode` / `touchPresetChosen` / `touchZoomSliderEnabled`
 *    settings persistence, legacy JSON backward compatibility, `SettingsScreen` controls, and
 *    Main Menu first-launch onboarding modal gating (touch-only, never desktop or external KB/mouse).
 * 4. `BootstrapScreen` live `effectiveTouchControls` hot-swap with zero stale constructor-time references.
 */
class UiP006001TouchOwnershipAndPresetTest {

    private fun withTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("ui-p006-001-")
        try {
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun headlessFont(): BitmapFont =
        BitmapFont(
            BitmapFont.BitmapFontData(),
            com.badlogic.gdx.utils.Array.with(TextureRegion()),
            true,
        )

    private fun headlessSkin(): Skin {
        val f = headlessFont()
        return object : Skin() {
            override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
        }.apply {
            add("white", TextureRegion(), TextureRegion::class.java)
            add("white", BaseDrawable(), Drawable::class.java)
            add("default", com.badlogic.gdx.scenes.scene2d.ui.TextField.TextFieldStyle(f, Color.WHITE, null, null, null))
            add("default", com.badlogic.gdx.scenes.scene2d.ui.Label.LabelStyle(f, Color.WHITE))
        }
    }

    @Test
    fun `TouchPointerOwnership supports concurrent joystick plus battlefield, bounds battlefield to 2 fingers, suppresses 180ms tap after dual release, and clears on cancel`() {
        var nowMs = 1000L
        val ownership = TouchPointerOwnership(clockMillis = { nowMs })

        // Left thumb holds joystick on pointer 0; right hand operates battlefield with pointer 1 and 2
        assertTrue(ownership.claim(0, TouchPointerOwner.JOYSTICK))
        assertEquals(BattlefieldClaimResult.REJECTED_OWNED_BY_OTHER, ownership.claimBattlefield(0, 50, 50))
        assertEquals(BattlefieldClaimResult.SINGLE, ownership.claimBattlefield(1, 300, 300))
        assertEquals(TouchPointerOwner.BATTLEFIELD_SINGLE, ownership.ownerOf(1))
        assertEquals(1, ownership.activeBattlefieldCount)

        // Second battlefield finger upgrades to dual-touch without disrupting joystick on pointer 0
        assertEquals(BattlefieldClaimResult.DUAL_ENTERED, ownership.claimBattlefield(2, 420, 320))
        assertTrue(ownership.isDualBattlefieldActive)
        assertEquals(TouchPointerOwner.JOYSTICK, ownership.ownerOf(0))
        assertEquals(TouchPointerOwner.BATTLEFIELD_DUAL, ownership.ownerOf(1))
        assertEquals(TouchPointerOwner.BATTLEFIELD_DUAL, ownership.ownerOf(2))

        // 3rd battlefield finger is ignored without breaking dual ownership
        assertEquals(BattlefieldClaimResult.IGNORED_EXTRA_FINGER, ownership.claimBattlefield(3, 500, 350))
        assertNull(ownership.ownerOf(3))
        assertEquals(2, ownership.activeBattlefieldCount)

        // Releasing one dual finger activates the 180ms tap suppression window
        nowMs = 1200L
        val firstRelease = ownership.releaseBattlefield(2)
        assertTrue(firstRelease.released)
        assertTrue(firstRelease.wasDualActive)
        assertEquals(1, firstRelease.remainingCount)
        assertTrue(ownership.isSingleTapSuppressed(1200L))
        assertTrue(ownership.isSingleTapSuppressed(1379L))
        assertFalse(ownership.isSingleTapSuppressed(1380L))

        // Releasing remaining finger keeps suppression active until window expires
        nowMs = 1220L
        val secondRelease = ownership.releaseBattlefield(1)
        assertTrue(secondRelease.released)
        assertTrue(secondRelease.wasDualActive)
        assertEquals(0, secondRelease.remainingCount)
        assertFalse(ownership.isDualBattlefieldActive)
        assertTrue(ownership.isSingleTapSuppressed(1399L))
        assertFalse(ownership.isSingleTapSuppressed(1400L))

        // Joystick on pointer 0 remained intact throughout
        assertEquals(TouchPointerOwner.JOYSTICK, ownership.ownerOf(0))

        // System cancel clears all active ownership and timers immediately
        ownership.clearAll()
        assertEquals(0, ownership.activePointerCount)
        assertEquals(0, ownership.activeBattlefieldCount)
        assertFalse(ownership.isDualBattlefieldActive)
        assertFalse(ownership.isSingleTapSuppressed(1250L))
    }

    private fun fixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: listOf(
                Path.of("../../SimulationTest/public/inputs"),
                Path.of("../SimulationTest/public/inputs"),
                Path.of("SimulationTest/public/inputs"),
            ).map { it.toAbsolutePath().normalize() }.first { Files.isDirectory(it) }

    @Test
    fun `SandboxInput accepts pointer 1 while pointer 0 owns joystick, suppresses post-dual tap for 180ms, and clears on touchCancelled`() {
        val scenario = ControlledScenario.load(fixturesDir().resolve("production-combat/combat"))
        val session = SandboxSession(scenario)
        val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
        val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
        val projection = MapProjection(
            worldWidth = worldW,
            worldHeight = worldH,
            mapArea = MapArea(0.0, 0.0, 960.0, 640.0),
        )
        var nowMs = 5000L
        val ownership = TouchPointerOwnership(clockMillis = { nowMs })
        val input = SandboxInput(
            session = { session },
            projection = { projection },
            uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
            active = { true },
            editing = { false },
            pressed = { false },
            touchControls = true,
            clockMillis = { nowMs },
            touchOwnership = ownership,
        )

        // Left hand owns joystick on pointer 0
        assertTrue(ownership.claim(0, TouchPointerOwner.JOYSTICK))
        val unit = session.observation.units.first { it.ownerPlayerId == session.localPlayerId }
        val uiX = projection.left + unit.position.x * projection.scale
        val uiY = projection.bottom + (projection.worldHeight - unit.position.y) * projection.scale
        val sx = uiX.toInt()
        val sy = (640.0 - uiY).toInt()

        // Right hand taps unit with pointer 1 -> must NOT be rejected by legacy pointer != 0 lock!
        assertTrue(input.touchDown(sx, sy, 1, Input.Buttons.LEFT))
        assertTrue(input.touchUp(sx, sy, 1, Input.Buttons.LEFT))
        assertTrue(unit.unitId in session.selectedIds, "Pointer 1 battlefield tap must select unit while pointer 0 holds joystick")
        assertEquals(TouchPointerOwner.JOYSTICK, ownership.ownerOf(0))

        // Dual battlefield touch followed by release triggers 180ms tap suppression
        assertTrue(input.touchDown(300, 300, 1, Input.Buttons.LEFT))
        assertTrue(input.touchDown(420, 320, 2, Input.Buttons.LEFT))
        assertTrue(ownership.isDualBattlefieldActive)
        nowMs = 5100L
        assertTrue(input.touchUp(420, 320, 2, Input.Buttons.LEFT))
        assertTrue(input.touchUp(300, 300, 1, Input.Buttons.LEFT))

        // Within 180ms window, single tap on empty ground must be suppressed (selection/command not altered)
        val beforeStepRev = session.selectionRevision
        nowMs = 5150L
        assertTrue(input.touchDown(100, 100, 1, Input.Buttons.LEFT))
        assertTrue(input.touchUp(100, 100, 1, Input.Buttons.LEFT))
        assertEquals(beforeStepRev, session.selectionRevision)

        // After 180ms window expires, normal single tap resumes
        nowMs = 5400L
        assertTrue(input.touchDown(sx, sy, 1, Input.Buttons.LEFT))
        assertTrue(input.touchUp(sx, sy, 1, Input.Buttons.LEFT))

        // System touchCancelled clears all active ownership safely
        assertTrue(input.touchDown(300, 300, 1, Input.Buttons.LEFT))
        input.touchCancelled(300, 300, 1, Input.Buttons.LEFT)
        assertEquals(0, ownership.activePointerCount)
        assertEquals(0, ownership.activeBattlefieldCount)

        session.close()
    }

    @Test
    fun `HudControlGroupBar accepts pointer 1 clicks when another finger holds pointer 0`() {
        val skin = headlessSkin()
        val font = headlessFont()
        val triggered = mutableListOf<Pair<Int, TouchGroupReleaseOutcome>>()
        val bar = HudControlGroupBar(
            skin = skin,
            touchControlsProvider = { true },
            fontsProvider = { null },
            fallbackFontProvider = { font },
            onPcGroupClick = {},
            onTouchGroupAction = { idx, out -> triggered += idx to out },
            hasSelection = { true },
            allowTouchHold = { true },
        )
        bar.update(visible = true, joystickVisible = true, countOf = { 0 })
        val slot1 = bar.drawnActions().first { it.actionId == "group:1" }.actor
        val down = InputEvent().apply {
            type = InputEvent.Type.touchDown
            target = slot1
            listenerActor = slot1
            pointer = 1
            button = Input.Buttons.LEFT
            stageX = slot1.x + 10f
            stageY = slot1.y + 10f
            touchFocus = false
            bubbles = false
        }
        val up = InputEvent().apply {
            type = InputEvent.Type.touchUp
            target = slot1
            listenerActor = slot1
            pointer = 1
            button = Input.Buttons.LEFT
            stageX = slot1.x + 10f
            stageY = slot1.y + 10f
            touchFocus = false
            bubbles = false
        }
        slot1.fire(down)
        assertTrue(down.isHandled, "Group slot must accept pointer 1")
        bar.act(0.10f)
        slot1.fire(up)
        assertEquals(listOf(1 to TouchGroupReleaseOutcome.SAVE_EMPTY), triggered)
    }

    @Test
    fun `HudActionPanel exclusive key accepts pointer 1 touch preview and execution while pointer 0 is busy`() {
        val scenario = ControlledScenario.load(fixturesDir().resolve("production-combat/production"))
        val session = SandboxSession(scenario)
        try {
            val ownUnits = session.observation.units.filter { it.ownerPlayerId == session.localPlayerId && it.alive }
            var firstActionId: String? = null
            var triggeredKey: String? = null
            val harness = HeadlessHudActionHarness(
                sessionProvider = { session },
                touchControls = true,
                onExclusiveOverride = { key, _ -> triggeredKey = key.id },
            )
            for (u in ownUnits) {
                session.select(u.position, SelectionMode.REPLACE)
                harness.sync()
                val found = harness.panel.drawnActions().firstOrNull {
                    it.enabled && it.button == "left" && harness.panel.exclusiveKeyActorForTest(it.actionId) != null
                }
                if (found != null) {
                    firstActionId = found.actionId
                    break
                }
            }
            val actionId = checkNotNull(firstActionId) { "Expected at least one enabled produce/build action in combat fixture" }
            // First tap with pointer 1 enters preview
            assertTrue(harness.fireKey(actionId, InputEvent.Type.touchDown, pointer = 1))
            harness.fireKey(actionId, InputEvent.Type.touchUp, pointer = 1)
            assertTrue(harness.panel.hasTouchPreview, "Pointer 1 first tap should open touch preview")
            assertNull(triggeredKey)
            // Second tap with pointer 1 executes action
            assertTrue(harness.fireKey(actionId, InputEvent.Type.touchDown, pointer = 1))
            harness.fireKey(actionId, InputEvent.Type.touchUp, pointer = 1)
            assertEquals(actionId, triggeredKey)
        } finally {
            session.close()
        }
    }

    @Test
    fun `InGameHudOverlay TypeChipActor and HitActor accept pointer 1 clicks when another finger holds pointer 0`() {
        val skin = headlessSkin()
        val font = headlessFont()
        var globalBuildClicked = 0
        var chipClicked = 0
        val overlay = InGameHudOverlay(
            skin = skin,
            fontsProvider = { null },
            fallbackFontProvider = { font },
            unitIconProvider = { null },
            touchControlsProvider = { true },
            callbacks = object : InGameHudCallbacks {
                override fun onToggleMenu() {}
                override fun onTogglePause() {}
                override fun onSelectRate(rate: OfflineRate) {}
                override fun onMenuResume() {}
                override fun onMenuRestart() {}
                override fun onMenuBackToStart() {}
                override fun onMenuSettings() {}
                override fun onSelectPrimaryType(typeId: String) { chipClicked++ }
                override fun onToggleGlobalBuildPanel() { globalBuildClicked++ }
            },
        )
        val snap = HudSnapshot(
            creditsText = "$1,000",
            incomePerSecond = 10.0,
            incomeText = "+10/s",
            typeChips = HudTypeChipsSection(
                chips = listOf(HudTypeChipModel(typeId = "c_tank", count = 2, isPrimary = true, displayName = "Tank")),
            ),
            selectionCard = HudSelectionCardModel(
                unitId = "u1",
                typeId = "c_tank",
                displayName = "Tank",
                countText = "×2",
                subtitleText = null,
                subtitleIsWarning = false,
                subtitleIsIncome = false,
                isEnemyOrNeutral = false,
                ownerStripeRgb = null,
                statBars = emptyList(),
            ),
            queueSection = null,
            showActionsSection = true,
            menuOpen = false,
            simPaused = false,
            activeRate = OfflineRate.NORMAL,
            language = UiLanguage.ZH,
            hasAliveBuilder = true,
        )
        overlay.update(
            stageWidth = 960f,
            stageHeight = 640f,
            worldWidth = 1200.0,
            worldHeight = 800.0,
            hudSnapshot = snap,
            eventStream = HudEventStream(),
            externalActionsHeight = 120f,
        )
        val chip = overlay.typeChipActorForTest(0)
        val downChip = InputEvent().apply {
            type = InputEvent.Type.touchDown
            target = chip
            listenerActor = chip
            pointer = 1
            button = Input.Buttons.LEFT
            stageX = chip.x + 8f
            stageY = chip.y + 8f
            touchFocus = false
            bubbles = false
        }
        val upChip = InputEvent().apply {
            type = InputEvent.Type.touchUp
            target = chip
            listenerActor = chip
            pointer = 1
            button = Input.Buttons.LEFT
            stageX = chip.x + 8f
            stageY = chip.y + 8f
            touchFocus = false
            bubbles = false
        }
        chip.fire(downChip)
        assertTrue(downChip.isHandled, "TypeChipActor must accept pointer 1")
        chip.fire(upChip)
        assertEquals(1, chipClicked)

        val globalBuildBtn = overlay.drawnActions().first { it.actionId == "toggle-global-build" }.actor
        val downBtn = InputEvent().apply {
            type = InputEvent.Type.touchDown
            target = globalBuildBtn
            listenerActor = globalBuildBtn
            pointer = 2
            button = Input.Buttons.LEFT
            stageX = globalBuildBtn.x + 6f
            stageY = globalBuildBtn.y + 6f
            touchFocus = false
            bubbles = false
        }
        val upBtn = InputEvent().apply {
            type = InputEvent.Type.touchUp
            target = globalBuildBtn
            listenerActor = globalBuildBtn
            pointer = 2
            button = Input.Buttons.LEFT
            stageX = globalBuildBtn.x + 6f
            stageY = globalBuildBtn.y + 6f
            touchFocus = false
            bubbles = false
        }
        globalBuildBtn.fire(downBtn)
        assertTrue(downBtn.isHandled, "HitActor must accept pointer 2")
        globalBuildBtn.fire(upBtn)
        assertEquals(1, globalBuildClicked)
    }

    @Test
    fun `UserSettingsStore persists TouchControlPreset, drag mode, zoom slider, and preserves explicit legacy touchCameraJoystick`() = withTempDir { tempDir ->
        val file = tempDir.resolve("settings.json")
        val freshStore = UserSettingsStore(file)
        val def = freshStore.effective
        assertEquals(TouchControlPreset.MODERN, def.touchControlPreset)
        assertFalse(def.touchPresetChosen)
        assertEquals(TouchSingleDragMode.PAN, def.touchSingleFingerDragMode)
        assertFalse(def.touchZoomSliderEnabled, "Modern preset disables zoom slider by default")
        assertFalse(def.touchCameraJoystick, "New install disables camera joystick by default per ADR-023")

        // Choosing CLASSIC preset links zoom slider ON and marks preset chosen
        freshStore.update { it.withTouchPreset(TouchControlPreset.CLASSIC, markChosen = true) }
        val reloadedClassic = UserSettingsStore(file).effective
        assertEquals(TouchControlPreset.CLASSIC, reloadedClassic.touchControlPreset)
        assertTrue(reloadedClassic.touchPresetChosen)
        assertTrue(reloadedClassic.touchZoomSliderEnabled)
        assertEquals(TouchSingleDragMode.PAN, reloadedClassic.touchSingleFingerDragMode)

        // Individual overrides persist independently
        freshStore.update {
            it.copy(
                touchSingleFingerDragMode = TouchSingleDragMode.BOX_SELECT,
                touchZoomSliderEnabled = false,
                touchCameraJoystick = true,
            )
        }
        val reloadedCustom = UserSettingsStore(file).effective
        assertEquals(TouchControlPreset.CLASSIC, reloadedCustom.touchControlPreset)
        assertEquals(TouchSingleDragMode.BOX_SELECT, reloadedCustom.touchSingleFingerDragMode)
        assertFalse(reloadedCustom.touchZoomSliderEnabled)
        assertTrue(reloadedCustom.touchCameraJoystick)

        // Legacy settings.json without new fields loads cleanly and honors explicit touchCameraJoystick=true
        val legacyFile = tempDir.resolve("legacy-settings.json")
        Files.writeString(
            legacyFile,
            """
            {
              "schemaVersion": 1,
              "language": "zh",
              "touchCameraJoystick": true
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val legacy = UserSettingsStore(legacyFile).effective
        assertTrue(legacy.touchCameraJoystick, "Explicit legacy touchCameraJoystick=true must be respected")
        assertEquals(TouchControlPreset.MODERN, legacy.touchControlPreset)
        assertFalse(legacy.touchPresetChosen)
        assertEquals(TouchSingleDragMode.PAN, legacy.touchSingleFingerDragMode)
        assertFalse(legacy.touchZoomSliderEnabled)
    }

    @Test
    fun `MainMenuScreen first-launch touch onboarding only shows when touch is active and preset unchosen, persists choice, and hides immediately on desktop hot-swap`() = withTempDir { tempDir ->
        val skin = headlessSkin()
        val font = headlessFont()
        val store = UserSettingsStore(tempDir.resolve("onboarding-settings.json"))
        val shell = AppShell(initialRoute = OutGameRoute.MAIN_MENU)
        var effectiveTouch = false

        val menu = MainMenuScreen(
            skin = skin,
            appShell = shell,
            themeProvider = UiThemeProvider { UiTheme.DEFAULT },
            assetResolverProvider = { UiThemeAssetResolver() },
            fontsProvider = { null },
            fallbackFontProvider = { font },
            scaleProvider = { 1f },
            touchControlsProvider = { effectiveTouch },
            touchPresetChosenProvider = { store.effective.touchPresetChosen },
            onChooseTouchPreset = { preset ->
                store.update { it.withTouchPreset(preset, markChosen = true) }
            },
            onSelectSkirmish = {},
            onSelectSandbox = {},
            onSelectSettings = {},
            onSelectQuit = {},
        )
        menu.isVisible = true
        menu.updateLayout(1280f, 720f)

        // Desktop / external keyboard+mouse startup -> NEVER shown
        assertFalse(menu.touchPresetOnboardingVisible)
        assertTrue(menu.drawnActions().any { it.actionId == "skirmish-setup" })

        // Unplug external KB/mouse (enter touch mode for first time) -> onboarding appears
        effectiveTouch = true
        menu.syncModalInteractiveState()
        assertTrue(menu.touchPresetOnboardingVisible)
        val actions = menu.drawnActions()
        assertEquals(listOf("touch-onboarding-modern", "touch-onboarding-classic"), actions.map { it.actionId })

        // Re-attaching external KB/mouse immediately hides onboarding without forcing a choice
        effectiveTouch = false
        menu.syncModalInteractiveState()
        assertFalse(menu.touchPresetOnboardingVisible)
        assertFalse(store.effective.touchPresetChosen)

        // Re-entering touch mode brings it back; choosing Classic persists and never shows again
        effectiveTouch = true
        menu.syncModalInteractiveState()
        assertTrue(menu.touchPresetOnboardingVisible)
        menu.chooseTouchPreset(TouchControlPreset.CLASSIC)
        assertFalse(menu.touchPresetOnboardingVisible)
        assertTrue(store.effective.touchPresetChosen)
        assertEquals(TouchControlPreset.CLASSIC, store.effective.touchControlPreset)
        assertTrue(store.effective.touchZoomSliderEnabled)

        // Reloading store confirms modal stays dismissed permanently
        val reloaded = UserSettingsStore(tempDir.resolve("onboarding-settings.json")).effective
        assertTrue(reloaded.touchPresetChosen)
        assertEquals(TouchControlPreset.CLASSIC, reloaded.touchControlPreset)
        menu.close()
    }

    @Test
    fun `BootstrapScreen updates launch deploymentEnabled and effectiveTouchControls dynamically across external KB-mouse hot-swap`() = withTempDir { tempDir ->
        val store = UserSettingsStore(tempDir.resolve("hotswap-settings.json"))
        val screen = BootstrapScreen(
            touchControls = true,
            development = true,
            openSetup = false,
            userSettingsStore = store,
            isAndroidPlatform = true,
        )
        try {
            // Initially Android pure touch -> effectiveTouchControls=true; dev mode allows touch console (`UI-P006-005`)
            assertTrue(screen.effectiveTouchControls)
            assertTrue(screen.currentLaunchOptionsForTest.deploymentEnabled)

            // Attach external mouse/keyboard -> dynamically switches to desktop mode!
            screen.setExternalPointerOrKeyboardConnected(true)
            assertFalse(screen.effectiveTouchControls)
            assertTrue(screen.currentLaunchOptionsForTest.deploymentEnabled)

            // Detach external mouse/keyboard -> returns to touch mode dynamically
            screen.setExternalPointerOrKeyboardConnected(false)
            assertTrue(screen.effectiveTouchControls)
            assertTrue(screen.currentLaunchOptionsForTest.deploymentEnabled)
        } finally {
            screen.dispose()
        }
    }

    @Test
    fun `SettingsScreen CONTROLS tab exposes preset, drag mode, zoom slider and links preset selection`() = withTempDir { tempDir ->
        val skin = headlessSkin()
        val font = headlessFont()
        val store = UserSettingsStore(tempDir.resolve("ctrl-settings.json"))
        val shell = AppShell(initialRoute = OutGameRoute.SETTINGS)
        val screen = SettingsScreen(
            skin = skin,
            appShell = shell,
            settingsStore = store,
            themeProvider = UiThemeProvider { UiTheme.DEFAULT },
            fontsProvider = { null },
            fallbackFontProvider = { font },
            onNavigateBack = {},
        )
        screen.isVisible = true
        screen.selectCategory(SettingsCategory.CONTROLS)
        screen.updateLayout(960f, 640f)

        val ids = screen.drawnActions().map { it.actionId }
        assertTrue("settings-touch-preset" in ids)
        assertTrue("settings-touch-drag-mode" in ids)
        assertTrue("settings-touch-zoom-slider" in ids)
        assertTrue("settings-touch-joystick" in ids)

        // Switching preset to CLASSIC automatically enables zoom slider and marks preset chosen
        screen.touchPresetSegmented.select(TouchControlPreset.CLASSIC)
        assertEquals(TouchControlPreset.CLASSIC, store.effective.touchControlPreset)
        assertTrue(store.effective.touchPresetChosen)
        assertTrue(store.effective.touchZoomSliderEnabled)
        assertTrue(screen.touchZoomSliderSegmented.selected)

        // User can individually override drag mode and zoom slider
        screen.touchSingleDragModeSegmented.select(TouchSingleDragMode.BOX_SELECT)
        screen.touchZoomSliderSegmented.select(false)
        assertEquals(TouchSingleDragMode.BOX_SELECT, store.effective.touchSingleFingerDragMode)
        assertFalse(store.effective.touchZoomSliderEnabled)
        screen.close()
    }

    @Test
    fun `SandboxInput ignores 3rd battlefield finger down and up without disrupting active dual-touch or triggering early suppression`() {
        val scenario = ControlledScenario.load(fixturesDir().resolve("production-combat/combat"))
        val session = SandboxSession(scenario)
        try {
            val worldW = (scenario.map.widthTiles * scenario.map.tileWidth).toDouble()
            val worldH = (scenario.map.heightTiles * scenario.map.tileHeight).toDouble()
            val projection = MapProjection(
                worldWidth = worldW,
                worldHeight = worldH,
                mapArea = MapArea(0.0, 0.0, 960.0, 640.0),
            )
            var nowMs = 8000L
            val ownership = TouchPointerOwnership(clockMillis = { nowMs })
            val input = SandboxInput(
                session = { session },
                projection = { projection },
                uiPoint = { x, y -> Position(x.toDouble(), (640 - y).toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                touchControls = true,
                clockMillis = { nowMs },
                touchOwnership = ownership,
            )

            // Two fingers enter active dual-touch
            assertTrue(input.touchDown(200, 200, 1, Input.Buttons.LEFT))
            assertTrue(input.touchDown(360, 240, 2, Input.Buttons.LEFT))
            assertTrue(ownership.isDualBattlefieldActive)
            assertEquals(2, ownership.activeBattlefieldCount)

            // 3rd finger presses and lifts -> MUST return false on both down & up, keep dual intact, and NOT start 180ms suppression
            nowMs = 8050L
            assertFalse(input.touchDown(500, 300, 3, Input.Buttons.LEFT))
            assertFalse(input.touchUp(500, 300, 3, Input.Buttons.LEFT))
            assertTrue(ownership.isDualBattlefieldActive)
            assertEquals(2, ownership.activeBattlefieldCount)
            assertEquals(TouchPointerOwner.BATTLEFIELD_DUAL, ownership.ownerOf(1))
            assertEquals(TouchPointerOwner.BATTLEFIELD_DUAL, ownership.ownerOf(2))
            assertFalse(ownership.isSingleTapSuppressed(8050L))
        } finally {
            session.close()
        }
    }

    @Test
    fun `InGameMatchScreen supports concurrent joystick on pointer 0 with minimap on pointer 1, guards joystick re-entry, and clears all pointers on pause, resize-cancel, and hot-swap`() {
        val scenario = ControlledScenario.load(fixturesDir().resolve("production-combat/combat"))
        val session = SandboxSession(scenario)
        val noOpSound = object : PlaybackSound {
            override fun play(volume: Float, pitch: Float): Long = 1L
            override fun stop() = Unit
            override fun close() = Unit
        }
        var liveTouch = true
        val skin = headlessSkin()
        val font = headlessFont()
        val port = object : ClientHostPort {
            override val touchControls: Boolean get() = liveTouch
            override val isAndroidPlatform: Boolean = true
            override val development: Boolean = false
            override val evidence: ClientEvidence = ClientEvidence.NONE
            override val soundFactory: PlaybackSoundFactory = PlaybackSoundFactory { noOpSound }
            override val hotspotProfiler: LiveHotspotProfiler = LiveHotspotProfiler()
            override val hotspotSummaryPath: Path? = null
            override fun currentUiTheme(): UiTheme = UiTheme.DEFAULT
            override fun currentFonts(): UiFontSet? = null
            override fun fallbackFont(): BitmapFont = font
            override fun commandIcon(name: String): TextureRegion? = null
            override fun effectiveAudioVolume(): Float = 1f
            override fun isTouchCameraJoystickEnabled(activeSession: SandboxSession?): Boolean = liveTouch
            override fun requestRestartMatch() = Unit
            override fun requestLeaveMatch() = Unit
            override fun openInMatchSettings() = Unit
            override fun closeInMatchSettings() = Unit
            override fun closeOutGameDropdowns(): Boolean = false
            override fun hasActiveShellModal(): Boolean = false
            override fun closeShellModal() = Unit
            override fun notifyHudStateMutated() = Unit
        }
        val screen = InGameMatchScreen(port)
        val harness = HeadlessHudActionHarness(sessionProvider = { session }, touchControls = true)
        withHeadlessGdx {
            screen.createActors(
                skin = skin,
                stage = harness.stage,
                viewport = com.badlogic.gdx.utils.viewport.ScreenViewport(),
                battlefieldWidthProvider = { 960f },
                battlefieldHeightProvider = { 640f },
                isHostPaused = { false },
                isHostLoading = { false },
                activeGenerationProvider = { 1L },
            )
        }
        screen.attachSessionForHeadlessTest(session)
        try {
            fun fireActorEvent(actor: com.badlogic.gdx.scenes.scene2d.Actor, type: InputEvent.Type, pointer: Int, x: Float, y: Float): Boolean {
                val ev = InputEvent().apply {
                    this.type = type
                    this.target = actor
                    this.listenerActor = actor
                    this.pointer = pointer
                    this.button = Input.Buttons.LEFT
                    this.stageX = actor.x + x
                    this.stageY = actor.y + y
                    this.touchFocus = false
                    this.bubbles = false
                }
                actor.fire(ev)
                return ev.isHandled
            }

            // 1. Pointer 0 presses joystick -> claims JOYSTICK ownership
            assertTrue(fireActorEvent(screen.cameraJoystickArea, InputEvent.Type.touchDown, 0, 80f, 80f))
            assertEquals(0, screen.cameraJoystickPointerForTest)
            assertEquals(TouchPointerOwner.JOYSTICK, screen.touchOwnership.ownerOf(0))

            // 2. Re-entrant touchDown on pointer 0 (or secondary finger on joystick) MUST NOT strip active pointer 0 ownership (B-2 regression)
            assertFalse(fireActorEvent(screen.cameraJoystickArea, InputEvent.Type.touchDown, 0, 85f, 85f))
            assertFalse(fireActorEvent(screen.cameraJoystickArea, InputEvent.Type.touchDown, 2, 70f, 70f))
            assertEquals(0, screen.cameraJoystickPointerForTest)
            assertEquals(TouchPointerOwner.JOYSTICK, screen.touchOwnership.ownerOf(0))
            assertNull(screen.touchOwnership.ownerOf(2))

            // 3. Concurrently, pointer 1 operates minimapActor -> accepted and tracked under HUD_CONTROL while joystick stays active
            assertTrue(fireActorEvent(screen.minimapActor, InputEvent.Type.touchDown, 1, 20f, 20f))
            assertEquals(1, screen.minimapCapturedPointerForTest)
            assertEquals(TouchPointerOwner.HUD_CONTROL, screen.touchOwnership.ownerOf(1))
            assertEquals(TouchPointerOwner.JOYSTICK, screen.touchOwnership.ownerOf(0))
            fireActorEvent(screen.minimapActor, InputEvent.Type.touchUp, 1, 20f, 20f)
            assertEquals(-1, screen.minimapCapturedPointerForTest)
            assertNull(screen.touchOwnership.ownerOf(1))
            assertEquals(TouchPointerOwner.JOYSTICK, screen.touchOwnership.ownerOf(0))

            // 4. onPause() clears joystick, minimap, and all active pointers cleanly
            assertTrue(fireActorEvent(screen.minimapActor, InputEvent.Type.touchDown, 1, 25f, 25f))
            screen.onPause(1L)
            assertEquals(0, screen.touchOwnership.activePointerCount)
            assertNull(screen.cameraJoystickPointerForTest)
            assertEquals(-1, screen.minimapCapturedPointerForTest)

            // 5. cancelInput() (invoked by BootstrapScreen.resize()) clears all active pointers cleanly
            assertTrue(fireActorEvent(screen.cameraJoystickArea, InputEvent.Type.touchDown, 0, 80f, 80f))
            assertTrue(fireActorEvent(screen.minimapActor, InputEvent.Type.touchDown, 1, 25f, 25f))
            screen.cancelInput(1L)
            assertEquals(0, screen.touchOwnership.activePointerCount)
            assertNull(screen.cameraJoystickPointerForTest)
            assertEquals(-1, screen.minimapCapturedPointerForTest)

            // 6. Hot-swap to desktop (`clearTouchPreviewIfReady()`) clears all active pointers cleanly without committing
            assertTrue(fireActorEvent(screen.cameraJoystickArea, InputEvent.Type.touchDown, 0, 80f, 80f))
            assertTrue(fireActorEvent(screen.minimapActor, InputEvent.Type.touchDown, 1, 25f, 25f))
            liveTouch = false
            screen.clearTouchPreviewIfReady()
            assertEquals(0, screen.touchOwnership.activePointerCount)
            assertNull(screen.cameraJoystickPointerForTest)
            assertEquals(-1, screen.minimapCapturedPointerForTest)
        } finally {
            screen.attachSessionForHeadlessTest(null)
            session.close()
        }
    }
}
