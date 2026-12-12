package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.session.*

/**
 * ENG-P024-006 无 GL 深模块切缝与纯布局/纯投影回归测试：
 * 覆盖从 7 大客户端巨无霸抽离出的零 GL 依赖布局引擎与投影器。
 */
class EngP024006ClientDeepModuleSeamTest {

    @Test
    fun hudOverlayLayoutEngine_collapsesEmptySelectionAndWrapsTypeChips() {
        val emptySnapshot = HudSnapshot(
            creditsText = "$2,000",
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
        )
        val emptyLayout = HudOverlayLayoutEngine.computeLayout(
            stageW = 1280f,
            stageH = 720f,
            minimapWellH = 180f,
            snapshot = emptySnapshot,
            externalActionsH = 220f,
        )
        assertNull(emptyLayout.typeChipsRect)
        assertNull(emptyLayout.cardRect)
        assertNull(emptyLayout.queueRect)
        assertEquals(emptyLayout.creditsRect.y, emptyLayout.sidebarBottom, 0.01f)

        val chips = HudTypeChipsSection(
            chips = (1..6).map { i ->
                HudTypeChipModel(
                    typeId = "unit_$i",
                    count = i,
                    isPrimary = i == 1,
                    displayName = "Unit $i",
                )
            },
            overflowCount = 2,
        )
        val multiSnapshot = emptySnapshot.copy(
            typeChips = chips,
            showActionsSection = true,
        )
        val multiLayout = HudOverlayLayoutEngine.computeLayout(
            stageW = 1280f,
            stageH = 720f,
            minimapWellH = 180f,
            snapshot = multiSnapshot,
            externalActionsH = 140f,
        )
        val chipsRect = multiLayout.typeChipsRect
        assertNotNull(chipsRect)
        val chipRects = HudOverlayLayoutEngine.computeTypeChipRects(chipsRect!!, chips)
        assertEquals(7, chipRects.size) // 6 chips + 1 overflow badge
        assertTrue(chipRects.any { it.y < chipRects.first().y }, "7 badges must wrap onto at least 2 rows")
        assertEquals(multiLayout.actionsTopY - 140f, multiLayout.sidebarBottom, 0.01f)
    }

    @Test
    fun hudOverlayLayoutEngine_queueSlotsBadgesAndModalsAreDeterministic() {
        val queueRect = Rectangle(1040f, 320f, 240f, HudOverlayLayoutEngine.QUEUE_ROW_HEIGHT)
        val zhSlots = HudOverlayLayoutEngine.computeQueueSlotRects(queueRect, UiLanguage.ZH, slotCount = 5)
        val enSlots = HudOverlayLayoutEngine.computeQueueSlotRects(queueRect, UiLanguage.EN, slotCount = 5)
        assertEquals(5, zhSlots.size)
        assertEquals(5, enSlots.size)
        assertTrue(enSlots.first().x > zhSlots.first().x, "EN label column is wider than ZH")
        assertTrue(zhSlots.zipWithNext().all { (a, b) -> b.x > a.x + a.width })

        val badge = HudOverlayLayoutEngine.computeQueueBadgeRect(zhSlots.first(), textWidth = 10f, textHeight = 8f)
        assertTrue(badge.width in 9.5f..zhSlots.first().width)
        assertTrue(badge.height in 9.5f..11.5f)

        val menuWithSurrender = HudOverlayLayoutEngine.computeMenuPanelRect(680f, canSurrender = true)
        val menuWithoutSurrender = HudOverlayLayoutEngine.computeMenuPanelRect(680f, canSurrender = false)
        assertTrue(menuWithSurrender.height > menuWithoutSurrender.height)

        val pauseCard = HudOverlayLayoutEngine.computePauseCardRect(1280f, 720f)
        val resumeBtn = HudOverlayLayoutEngine.computePauseResumeButtonRect(1280f, 720f)
        assertTrue(pauseCard.contains(resumeBtn))
    }

    @Test
    fun hudActionGridLayout_adaptsCommonCommandsScrollAndPopups() {
        fun fakeCommands(n: Int): List<HudCommonCommandModel> =
            (0 until n).map { i ->
                HudCommonCommandModel(
                    id = "cmd-$i",
                    iconName = "stop",
                    label = "K$i",
                    hotkey = "S",
                    active = false,
                    enabled = true,
                )
            }

        val compact3 = HudActionGridLayout.computeCommonCommandGrid(
            commands = fakeCommands(3),
            availWidth = 220f,
            keyHeight = 32f,
            measureRequiredWidth = { 48f },
        )
        assertEquals(listOf(3), compact3.rowSizes)
        assertEquals(3, compact3.bounds.size)

        val wide3 = HudActionGridLayout.computeCommonCommandGrid(
            commands = fakeCommands(3),
            availWidth = 220f,
            keyHeight = 32f,
            measureRequiredWidth = { 90f },
        )
        assertEquals(listOf(2, 1), wide3.rowSizes)

        val gridNoScroll = HudActionGridLayout.computeExclusiveGrid(
            slotCount = 0,
            keyCount = 4,
            anchorWidth = 220f,
            availForScroll = 300f,
            touchControls = false,
        )
        assertFalse(gridNoScroll.needsScroll)
        assertEquals(220f, gridNoScroll.gridContentWidth, 0.01f)
        assertEquals(4, gridNoScroll.keyBounds.size)

        val gridScroll = HudActionGridLayout.computeExclusiveGrid(
            slotCount = 3,
            keyCount = 12,
            anchorWidth = 220f,
            availForScroll = 120f,
            touchControls = false,
        )
        assertTrue(gridScroll.needsScroll)
        assertTrue(gridScroll.gridContentWidth < 220f)
        assertEquals(120f, gridScroll.scrollHeight, 0.01f)
        assertEquals(3, gridScroll.slotBounds.size)
        assertEquals(12, gridScroll.keyBounds.size)

        val tooltipBounds = HudActionGridLayout.computeHoverTooltipBounds(
            anchorLeft = 1040f,
            hoveredKeyTopY = 400f,
            stageHeight = 720f,
            descLineCount = 2,
            rowCount = 4,
            hasFootnote = true,
        )
        assertTrue(tooltipBounds.x >= 8f)
        assertTrue(tooltipBounds.y >= UiTokens.SCREEN_MARGIN)
        assertTrue(tooltipBounds.y + tooltipBounds.height <= 720f - UiTokens.SCREEN_MARGIN + 0.01f)

        val narrowTargetCard = HudActionGridLayout.computeTargetModeCardBounds(
            stageWidth = 520f,
            stageHeight = 480f,
            systemBarRightX = 250f,
            systemBarBottomY = 444f,
            descLineCount = 1,
        )
        assertTrue(
            narrowTargetCard.y + narrowTargetCard.height <= 444f,
            "When horizontal space next to system bar is tight, target card drops below system bar",
        )
    }

    @Test
    fun hudActionTooltipBuilder_formatsCombatRowsAndShortFundsWarning() {
        val rows = mutableListOf<HudTooltipRow>()
        HudActionTooltipBuilder.appendCombatAndProtectionRows(
            out = rows,
            language = UiLanguage.ZH,
            shieldMax = 250f,
            shieldDirectional = true,
            energyMax = 1.5f,
            dps = 42.4,
            moveSpeed = 1.25,
            attackRange = 210.0,
        )
        HudActionTooltipBuilder.appendShortFundsRow(
            out = rows,
            shortFunds = true,
            lack = 350L,
            language = UiLanguage.ZH,
        )
        assertEquals(6, rows.size)
        assertEquals("250", rows[0].value)
        assertEquals("150", rows[1].value)
        assertEquals("42", rows[2].value)
        assertEquals("1.25", rows[3].value)
        assertEquals("210", rows[4].value)
        assertTrue(rows[5].isWarning)
        assertTrue(rows[5].value.contains("350"))

        assertEquals("0", HudActionTooltipBuilder.formatOffsetNum(null))
        assertEquals("12", HudActionTooltipBuilder.formatOffsetNum(12.001f))
        assertEquals("12.5", HudActionTooltipBuilder.formatOffsetNum(12.5f))
    }

    @Test
    fun hudActionModels_tooltipConstructionRemainsLazyUntilHovered() {
        HudActionTooltipModel.resetConstructedCountForTest()
        val key = HudActionKeyModel(
            id = "unit-action-test",
            cancelId = null,
            title = "Tank",
            unitIconTypeId = "tank",
            commandIconName = null,
            priceText = "$500",
            noteText = null,
            hotkeyLabel = null,
            queueBadgeCount = 0,
            progress = null,
            state = HudActionKeyState.READY,
            enabled = true,
            cancelEnabled = false,
            isTargetAction = false,
            attachmentContext = null,
        ).withLazyTooltip {
            HudActionTooltipModel(
                title = "Lazy Test",
                priceText = "$500",
                description = "Desc",
                rows = emptyList(),
                footnote = "",
            )
        }
        assertEquals(0L, HudActionTooltipModel.constructedCountForTest)
        val built = key.tooltip
        assertEquals("Lazy Test", built.title)
        assertEquals(1L, HudActionTooltipModel.constructedCountForTest)
        assertEquals(built, key.tooltip)
        assertEquals(1L, HudActionTooltipModel.constructedCountForTest)
    }

    @Test
    fun inGameMatchScreen_shortcutHostDelegatesShellModalEscapeWithoutSelfRecursion() {
        var modalActive = true
        var dropdownClosed = true
        var closeModalCalls = 0
        var closeSettingsCalls = 0
        var hudDirtyCalls = 0

        val noOpSound = object : PlaybackSound {
            override fun play(volume: Float, pitch: Float): Long = 1L
            override fun stop() = Unit
            override fun close() = Unit
        }
        val port = object : ClientHostPort {
            override val touchControls: Boolean = false
            override val development: Boolean = false
            override val evidence: ClientEvidence = ClientEvidence.NONE
            override val soundFactory: PlaybackSoundFactory = PlaybackSoundFactory { noOpSound }
            override val hotspotProfiler: LiveHotspotProfiler = LiveHotspotProfiler()
            override val hotspotSummaryPath: Path? = null
            override fun currentUiTheme(): UiTheme = UiTheme.DEFAULT
            override fun currentFonts(): UiFontSet? = null
            override fun fallbackFont(): BitmapFont = error("unused in headless unit test")
            override fun commandIcon(name: String): TextureRegion? = null
            override fun effectiveAudioVolume(): Float = 1f
            override fun isTouchCameraJoystickEnabled(activeSession: SandboxSession?): Boolean = false
            override fun requestRestartMatch() = Unit
            override fun requestLeaveMatch() = Unit
            override fun openInMatchSettings() = Unit
            override fun closeInMatchSettings() { closeSettingsCalls++ }
            override fun closeOutGameDropdowns(): Boolean {
                val res = dropdownClosed
                dropdownClosed = false
                return res
            }
            override fun hasActiveShellModal(): Boolean = modalActive
            override fun closeShellModal() {
                closeModalCalls++
                modalActive = false
            }
            override fun notifyHudStateMutated() { hudDirtyCalls++ }
        }

        val screen = InGameMatchScreen(port)
        val shortcutHost = screen.shortcutRouter.host

        // Directly verify the real InGameMatchScreen$shortcutRouter$1 anonymous host binding
        // never self-recurses (regression for ENG-P024-006 review B-1).
        assertTrue(shortcutHost.hasActiveShellModal())
        shortcutHost.closeShellModal()
        assertEquals(1, closeModalCalls)
        assertFalse(shortcutHost.hasActiveShellModal())
        shortcutHost.closeInMatchSettings()
        assertEquals(1, closeSettingsCalls)

        // Drive the real InGameShortcutRouter ESC unwind sequence with inMatchSettingsOpen=true.
        modalActive = true
        dropdownClosed = true
        closeModalCalls = 0
        closeSettingsCalls = 0
        hudDirtyCalls = 0
        screen.inMatchSettingsOpen = true

        val root = Path.of(checkNotNull(System.getProperty("p001.inputs.dir")))
        val map = (ContentLoader.loadMap(root.resolve("maps/p001-controlled.tmx")) as ContentResult.Success).value
        val unit = (ContentLoader.loadUnitVariant(root.resolve("units/weaponless_tank.ini")) as ContentResult.Success).value
        val scenario = Scenario(
            scenarioId = "p024-006-seam",
            map = map,
            unitDefinitions = mapOf("tank" to unit),
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = listOf(UnitSpawn("u1", "p1", "tank", Position(110.0, 110.0), 90.0)),
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
        )
        val dummySession = SandboxSession(scenario, ClientEvidence.NONE, SandboxOptions())
        try {
            val sessionField = InGameMatchScreen::class.java.getDeclaredField("session")
            sessionField.isAccessible = true
            sessionField.set(screen, dummySession)

            val processor = screen.shortcutRouter.createPreStageInputProcessor(
                viewport = ScreenViewport(),
                battlefieldWidthProvider = { 1280f },
                battlefieldHeightProvider = { 720f },
                isHostPaused = { false },
                isHostLoading = { false },
                activeGenerationProvider = { 1L },
                onOutGameEscapeOrBack = { false },
                onOutGameKeyDown = { false },
            )

            // 1st ESC: closes open out-game dropdown first
            assertTrue(processor.keyDown(Input.Keys.ESCAPE))
            assertEquals(0, closeModalCalls)
            assertEquals(0, closeSettingsCalls)

            // 2nd ESC: queries hasActiveShellModal() == true and closes shell modal
            assertTrue(processor.keyDown(Input.Keys.ESCAPE))
            assertEquals(1, closeModalCalls)
            assertEquals(0, closeSettingsCalls)
            assertFalse(modalActive)

            // 3rd ESC: queries hasActiveShellModal() == false and closes in-match settings
            assertTrue(processor.keyDown(Input.Keys.ESCAPE))
            assertEquals(1, closeModalCalls)
            assertEquals(1, closeSettingsCalls)
            assertEquals(3, hudDirtyCalls)
        } finally {
            dummySession.close()
        }
    }
}
