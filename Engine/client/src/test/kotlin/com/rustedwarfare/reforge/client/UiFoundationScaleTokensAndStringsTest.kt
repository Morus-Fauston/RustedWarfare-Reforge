package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.Color
import com.rustedwarfare.reforge.core.sim.Position
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class UiFoundationScaleTokensAndStringsTest {
    private fun assertColorRgba(expectedRgb: Int, expectedAlpha: Float, actual: Color, label: String) {
        assertEquals(((expectedRgb ushr 16) and 0xFF) / 255f, actual.r, 1e-3f, "$label.r")
        assertEquals(((expectedRgb ushr 8) and 0xFF) / 255f, actual.g, 1e-3f, "$label.g")
        assertEquals((expectedRgb and 0xFF) / 255f, actual.b, 1e-3f, "$label.b")
        assertEquals(expectedAlpha, actual.a, 1e-3f, "$label.a")
    }

    @Test
    fun continuousScaleMatchesNonlinearSpecResolutionsFloorsAndFallbacks() {
        // Small windows (short <= 640): linear with 0.5 defensive floor
        val mTiny = UiScale.metrics(400, 240, touch = false)
        assertEquals(0.5f, mTiny.scale, 1e-4f)

        val mSmall = UiScale.metrics(800, 480, touch = false)
        assertEquals(0.75f, mSmall.scale, 1e-4f)
        assertEquals(640f, mSmall.logicalHeight, 1e-3f)

        // Reference resolution (short == 640): exact 1.0x
        val m960 = UiScale.metrics(960, 640, touch = false)
        assertEquals(1.0f, m960.scale, 1e-4f)
        assertEquals(960f, m960.logicalWidth, 1e-3f)
        assertEquals(640f, m960.logicalHeight, 1e-3f)
        assertEquals(960f - UiTokens.SIDEBAR_WIDTH, m960.battlefieldLogicalWidth, 1e-3f)

        // 1080p: r = 1080/640 = 1.6875 -> nonlinear r^0.55 (~1.3338)
        val expected1080 = Math.pow(1080.0 / 640.0, 0.55).toFloat()
        val m1080 = UiScale.metrics(1920, 1080, touch = false)
        assertEquals(expected1080, m1080.scale, 1e-4f)
        assertEquals(1920f / expected1080, m1080.logicalWidth, 1e-2f)
        assertEquals(1080f / expected1080, m1080.logicalHeight, 1e-2f)
        assertTrue(m1080.scale < 1.6875f, "Nonlinear scale at 1080p must grow slower than linear")

        // 2560x1080 ultrawide: same short edge -> identical scale, all extra width goes to battlefield!
        val mUltra = UiScale.metrics(2560, 1080, touch = false)
        assertEquals(expected1080, mUltra.scale, 1e-4f)
        assertEquals(m1080.logicalHeight, mUltra.logicalHeight, 1e-3f)
        assertTrue(mUltra.battlefieldLogicalWidth > m1080.battlefieldLogicalWidth + 470f,
            "Ultrawide extra width must go entirely to battlefield, keeping sidebar fixed at 232")

        // 4K 27" (3840x2160): nonlinear r^0.55 (~1.952), sidebar ~11.8% of width instead of linear 20.4%
        val expected4k = Math.pow(2160.0 / 640.0, 0.55).toFloat()
        val m4k = UiScale.metrics(3840, 2160, touch = false)
        assertEquals(expected4k, m4k.scale, 1e-4f)
        val sidebarPct4k = (UiTokens.SIDEBAR_WIDTH * m4k.scale) / 3840f
        assertTrue(sidebarPct4k in 0.11f..0.125f, "4K 16:9 sidebar ratio should be ~11.8%, got $sidebarPct4k")
        assertTrue(m4k.logicalHeight <= 1280f, "Logical short edge must never exceed 1280")

        // Ultra-high resolution (8K, 7680x4320): 0.50*r proportion floor activates (logical short edge capped at 1280)
        val m8k = UiScale.metrics(7680, 4320, touch = false)
        assertEquals(0.50f * (4320f / 640f), m8k.scale, 1e-4f)
        assertEquals(1280f, m8k.logicalHeight, 1e-2f)
        val sidebarPct8k = (UiTokens.SIDEBAR_WIDTH * m8k.scale) / 7680f
        assertTrue(sidebarPct8k >= 0.101f, "8K 16:9 sidebar ratio must stay >= 10.2%, got $sidebarPct8k")

        // Portrait orientation uses short edge = min(width, height) = 1080
        val portrait = UiScale.metrics(1080, 1920, touch = false)
        assertEquals(expected1080, portrait.scale, 1e-4f)
        assertEquals(1080f / expected1080, portrait.logicalWidth, 1e-2f)

        // Touch with unknown/zero density falls back cleanly to shared nonlinear base scale
        val touchNoDensity = UiScale.metricsFromDensity(1920, 1080, touch = true, ppcY = 0f, ppiY = 0f)
        assertEquals(expected1080, touchNoDensity.scale, 1e-4f)
        assertEquals(0f, touchNoDensity.pxPerMm, 1e-4f)
    }

    @Test
    fun touchScalePrefersPpcYAndEnforcesCompactTouchMinimumActionKeyHeightFloor() {
        // High-DPI phone: ppcY = 173.23 px/cm (17.323 px/mm, equivalent to 440 ppi)
        val highDpi = UiScale.metricsFromDensity(1920, 1080, touch = true, ppcY = 173.23f, ppiY = 160f)
        val expectedTouch = (UiScale.TOUCH_MIN_KEY_MM * 17.323f) / 58f
        assertEquals(expectedTouch, highDpi.scale, 1e-3f)
        assertTrue(highDpi.scale > UiScale.computeBaseScale(1920, 1080))
        val physicalKeyMm = (UiScale.TOUCH_ACTION_KEY_HEIGHT_REF * highDpi.scale) / 17.323f
        assertTrue(physicalKeyMm >= UiScale.TOUCH_MIN_KEY_MM - 0.01f, "Touch action key reference height must be >= ${UiScale.TOUCH_MIN_KEY_MM}mm, got $physicalKeyMm")

        // Manual UI scale allows down to 0.65f (70% preset supported)
        val lowScale = UiScale.metricsFromDensity(1920, 1080, touch = true, ppcY = 173.23f, userScaleMultiplier = 0.65f)
        assertEquals(expectedTouch * 0.65f, lowScale.scale, 1e-3f)

        // 11-inch tablet (2560x1600 @ 275 ppi): 1.10 × max(base, 8.0mm floor) -> base wins
        val base2560 = UiScale.computeBaseScale(2560, 1600)
        val tablet11 = UiScale.metrics(2560, 1600, touch = true, ppi = 275f, formFactor = DeviceFormFactor.TABLET)
        assertEquals(DeviceFormFactor.TABLET, tablet11.formFactor)
        assertEquals(base2560 * 1.10f, tablet11.scale, 1e-4f)

        // High-PPI compact tablet (2560x1600 @ 400 ppi): sTabletFloor > base -> 1.10 × sTabletFloor
        val pxPerMm400 = 400f / 25.4f
        val expectedHighPpiTablet = 1.10f * ((UiScale.TABLET_MIN_KEY_MM * pxPerMm400) / UiScale.TOUCH_ACTION_KEY_HEIGHT_REF)
        val highPpiTablet = UiScale.metrics(2560, 1600, touch = true, ppi = 400f, formFactor = DeviceFormFactor.TABLET)
        assertTrue(expectedHighPpiTablet > base2560 * 1.10f)
        assertEquals(expectedHighPpiTablet, highPpiTablet.scale, 1e-4f)

        // External mouse/keyboard takeover (touch = false) collapses formFactor to DESKTOP & restores base scale
        val tabletWithMouse = UiScale.metrics(2560, 1600, touch = false, ppi = 275f, formFactor = DeviceFormFactor.TABLET)
        assertEquals(DeviceFormFactor.DESKTOP, tabletWithMouse.formFactor)
        assertEquals(base2560, tabletWithMouse.scale, 1e-4f)
    }

    @Test
    fun compactHudAndDetachedMinimapDefaultsAndGeometryFollowAdr023Section6() {
        val defaultSettings = UserSettings()
        assertEquals(HudLayoutDensity.STANDARD, defaultSettings.effectiveHudLayoutDensity(DeviceFormFactor.DESKTOP))
        assertEquals(HudLayoutDensity.STANDARD, defaultSettings.effectiveHudLayoutDensity(DeviceFormFactor.TABLET))
        assertEquals(HudLayoutDensity.STANDARD, defaultSettings.effectiveHudLayoutDensity(DeviceFormFactor.PHONE))
        assertEquals(HudLayoutDensity.STANDARD, defaultSettings.effectiveHudLayoutDensity(touchControls = true))
        assertEquals(
            HudLayoutDensity.COMPACT,
            defaultSettings.copy(hudLayoutDensity = HudLayoutDensity.COMPACT).effectiveHudLayoutDensity(DeviceFormFactor.PHONE),
        )
        // First-launch touch preset onboarding includes bilingual optional compact HUD hint
        assertTrue(UiStrings.getOrNull("touchOnboarding.compactHudHint", UiLanguage.ZH)?.contains("紧凑") == true)
        assertTrue(UiStrings.getOrNull("touchOnboarding.compactHudHint", UiLanguage.EN)?.contains("Compact") == true)
        // All three platforms default to SIDEBAR_TOP (`UI-P006-008`)
        assertEquals(MinimapDockPosition.SIDEBAR_TOP, defaultSettings.effectiveMinimapDockPosition(DeviceFormFactor.DESKTOP))
        assertEquals(MinimapDockPosition.SIDEBAR_TOP, defaultSettings.effectiveMinimapDockPosition(DeviceFormFactor.TABLET))
        assertEquals(MinimapDockPosition.SIDEBAR_TOP, defaultSettings.effectiveMinimapDockPosition(DeviceFormFactor.PHONE))
        assertEquals(MinimapDockPosition.SIDEBAR_TOP, defaultSettings.effectiveMinimapDockPosition(touchControls = true))

        val parsed = UserSettingsStore.parseJson(
            UserSettingsStore.serializeJson(
                defaultSettings.copy(
                    uiScaleMultiplier = 0.70f,
                    hudLayoutDensity = HudLayoutDensity.COMPACT,
                    minimapDockPosition = MinimapDockPosition.SIDEBAR_LEFT,
                ),
            ).toByteArray(Charsets.UTF_8),
        )
        assertEquals(0.70f, parsed.uiScaleMultiplier, 1e-4f)
        assertEquals(HudLayoutDensity.COMPACT, parsed.hudLayoutDensity)
        assertEquals(MinimapDockPosition.SIDEBAR_LEFT, parsed.minimapDockPosition)

        val snap = HudSnapshot(
            creditsText = "$4,000",
            incomePerSecond = 27.0,
            incomeText = "+27/s",
            typeChips = null,
            selectionCard = HudSelectionCardModel(
                unitId = "u1",
                typeId = "commandCenter",
                displayName = "指挥中心",
                countText = "×1",
                subtitleText = "+$18",
                subtitleIsWarning = false,
                subtitleIsIncome = true,
                isEnemyOrNeutral = false,
                ownerStripeRgb = null,
                statBars = listOf(
                    HudStatBar("hp", "4000", "/4000", 1f, HudStatStyle.NORMAL),
                ),
            ),
            cargoSection = null,
            stockpileSection = null,
            queueSection = HudQueueSection(
                labelKey = "queue",
                slots = List(5) { HudQueueSlot(null, null, 0) },
                progressPercent = 54,
                kind = HudQueueKind.PRODUCTION,
            ),
            showActionsSection = true,
            menuOpen = false,
            simPaused = false,
            activeRate = OfflineRate.NORMAL,
            language = UiLanguage.ZH,
            hasAliveBuilder = true,
        )
        val detachedLayout = HudOverlayLayoutEngine.computeLayout(
            stageW = 1000f,
            stageH = 560f,
            minimapWellH = 232f,
            snapshot = snap,
            externalActionsH = 200f,
            touchControls = true,
            compact = true,
            minimapDock = MinimapDockPosition.SIDEBAR_LEFT,
        )
        // Detached minimap sits immediately left of sidebar top edge; right sidebar body starts at stageH.
        assertEquals(detachedLayout.sidebarLeft - detachedLayout.minimapRect.width, detachedLayout.minimapRect.x, 1e-3f)
        assertEquals(560f, detachedLayout.minimapRect.y + detachedLayout.minimapRect.height, 1e-3f)
        assertEquals(560f, detachedLayout.sidebarBodyTop, 1e-3f)
        assertEquals(560f, detachedLayout.creditsRect.y + detachedLayout.creditsRect.height, 1e-3f)
        assertEquals(UiTokens.CREDITS_ROW_HEIGHT_COMPACT, detachedLayout.creditsRect.height, 1e-3f)
        assertEquals(UiTokens.QUEUE_ROW_HEIGHT_COMPACT, detachedLayout.queueRect!!.height, 1e-3f)
        assertTrue(detachedLayout.cardRect!!.height < 52f, "Compact 1-bar card should merge HP under name, got ${detachedLayout.cardRect.height}")
        assertTrue(detachedLayout.actionsMaxHeight > 400f, "Detached minimap + compact rail should free >400 ref for actions, got ${detachedLayout.actionsMaxHeight}")

        // Tooltip avoids detached minimap bottom edge when room exists below it.
        val tipBounds = HudActionGridLayout.computeHoverTooltipBounds(
            anchorLeft = detachedLayout.sidebarLeft + UiTokens.SIDEBAR_PAD_H,
            hoveredKeyTopY = 520f,
            stageHeight = 560f,
            descLineCount = 2,
            rowCount = 4,
            hasFootnote = false,
            touchControlRowHeight = 44f,
            detachedMinimapBottomY = detachedLayout.minimapRect.y,
        )
        assertTrue(
            tipBounds.y + tipBounds.height <= detachedLayout.minimapRect.y - 5.5f,
            "Preview card should dock below detached minimap when space permits: tipTop=${tipBounds.y + tipBounds.height}, mmY=${detachedLayout.minimapRect.y}",
        )
    }

    @Test
    fun displaySafeInsetsClearsCornersAndLeftCutoutWhileIgnoringRotatedRightCutout() {
        // 1. Safe-area avoidance defaults to OFF (`false`) and round-trips cleanly via UserSettingsStore
        assertFalse(UserSettings().displaySafeAreaAvoidance)
        val roundTripped = UserSettingsStore.parseJson(
            UserSettingsStore.serializeJson(UserSettings(displaySafeAreaAvoidance = true)).toByteArray(Charsets.UTF_8),
        )
        assertTrue(roundTripped.displaySafeAreaAvoidance)

        // Straight desktop / non-cutout screen produces exact zero insets
        assertEquals(DisplaySafeInsets.ZERO, DisplaySafeInsets.fromPhysicalPixels(RawDisplayInsetsPx.ZERO, scale = 1.5f))

        // 2. Curved flagship phone with left punch-hole (96px) + 88px corner radii @ scale 1.45:
        //    right inset deducts built-in SIDEBAR_PAD_H (10 ref) and caps at MAX_SAFE_RIGHT_REF (16 ref)
        //    so enabling avoidance never creates a wide grey dead band beside the right sidebar.
        val leftCutoutCurved = DisplaySafeInsets.fromPhysicalPixels(
            RawDisplayInsetsPx(
                cutoutLeftPx = 96,
                cutoutRightPx = 0,
                cornerTopLeftRadiusPx = 88,
                cornerTopRightRadiusPx = 88,
                cornerBottomLeftRadiusPx = 88,
                cornerBottomRightRadiusPx = 88,
            ),
            scale = 1.45f,
        )
        assertEquals(96f / 1.45f, leftCutoutCurved.left, 0.2f)
        assertEquals(DisplaySafeInsets.MAX_SAFE_RIGHT_REF, leftCutoutCurved.right, 1e-4f)
        // Option A: rounded corners apply purely horizontal clearance; top/bottom stay 0 unless a physical vertical cutout exists.
        assertEquals(0f, leftCutoutCurved.top, 1e-4f)
        assertEquals(0f, leftCutoutCurved.bottom, 1e-4f)

        // Mild corner radii fully absorbed by sidebar's own SIDEBAR_PAD_H produce 0 extra right inset
        val mildCorner = DisplaySafeInsets.fromPhysicalPixels(
            RawDisplayInsetsPx(cornerTopRightRadiusPx = 44, cornerBottomRightRadiusPx = 44),
            scale = 1.45f,
        )
        assertEquals(0f, mildCorner.right, 1e-4f)

        // Physical vertical cutouts are still honored and capped at MAX_SAFE_VERTICAL_REF
        val verticalCutout = DisplaySafeInsets.fromPhysicalPixels(
            RawDisplayInsetsPx(cutoutTopPx = 45, cutoutBottomPx = 120),
            scale = 1.5f,
        )
        assertEquals(30f, verticalCutout.top, 1e-4f)
        assertEquals(DisplaySafeInsets.MAX_SAFE_VERTICAL_REF, verticalCutout.bottom, 1e-4f)

        // 3. 180°-rotated right-side cutout is intentionally IGNORED on the right edge (`UI-P006-008`)
        val rotatedStraightRight = DisplaySafeInsets.fromPhysicalPixels(
            RawDisplayInsetsPx(cutoutRightPx = 110),
            scale = 1.5f,
        )
        assertEquals(0f, rotatedStraightRight.right, 1e-4f)
        val rotatedCurvedRight = DisplaySafeInsets.fromPhysicalPixels(
            RawDisplayInsetsPx(
                cutoutRightPx = 110,
                cornerTopRightRadiusPx = 88,
                cornerBottomRightRadiusPx = 88,
            ),
            scale = 1.45f,
        )
        assertEquals(leftCutoutCurved.right, rotatedCurvedRight.right, 1e-4f)

        // 4. HUD overlay layout insets right content by safeRight while rail background reaches physical stageW,
        //    and top minimap sits 100% flush to physical top edge when safeTop == 0 (landscape phone).
        val safe = DisplaySafeInsets(left = 48f, right = 28f, top = 0f, bottom = 0f)
        val layout = HudOverlayLayoutEngine.computeLayout(
            stageW = 1200f,
            stageH = 600f,
            minimapWellH = 160f,
            snapshot = null,
            externalActionsH = 0f,
            touchControls = true,
            compact = true,
            minimapDock = MinimapDockPosition.SIDEBAR_TOP,
            safeInsets = safe,
        )
        assertEquals(1200f - 28f - UiTokens.SIDEBAR_WIDTH, layout.sidebarLeft, 1e-3f)
        assertEquals(UiTokens.SIDEBAR_WIDTH + 28f, layout.sidebarTotalWidth, 1e-3f)
        assertEquals(28f, layout.safeRightInset, 1e-3f)
        assertTrue(layout.containsSidebarPoint(1199f, 500f), "Sidebar rail must extend flush to physical right edge")
        assertEquals(600f, layout.minimapRect.y + layout.minimapRect.height, 1e-3f)
        assertEquals(48f + UiTokens.SCREEN_MARGIN, layout.systemBarRect.x, 1e-3f)
        assertEquals(600f - UiTokens.SCREEN_MARGIN, layout.systemBarRect.y + layout.systemBarRect.height, 1e-3f)

        // 5. Target-mode card avoids detached SIDEBAR_LEFT minimap while honoring horizontal safe insets
        val detachedLeft = 1200f - 28f - UiTokens.SIDEBAR_WIDTH - UiTokens.DETACHED_MINIMAP_WIDTH
        val targetCard = HudActionGridLayout.computeTargetModeCardBounds(
            stageWidth = 1200f,
            stageHeight = 600f,
            systemBarRightX = 340f,
            systemBarBottomY = layout.systemBarRect.y,
            descLineCount = 1,
            safeInsets = safe,
            battlefieldRightX = detachedLeft,
        )
        assertTrue(targetCard.x + targetCard.width <= detachedLeft - UiTokens.SCREEN_MARGIN + 0.5f)
        assertTrue(targetCard.y + targetCard.height <= 600f - UiTokens.SCREEN_MARGIN + 0.5f)
    }

    @Test
    fun screenViewportBattlefieldCoordinateMappingAndResizePreserveUniformProjection() {
        for ((w, h) in listOf(960 to 640, 1920 to 1080, 2560 to 1080)) {
            val metrics = UiScale.metrics(w, h, touch = false)
            val projection = MapProjection(2000.0, 1400.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true)
            projection.resizeBattlefield(metrics.logicalWidth.toDouble(), metrics.logicalHeight.toDouble())
            assertEquals(metrics.logicalWidth.toDouble(), projection.mapArea.width, 1e-4)
            assertEquals(metrics.logicalHeight.toDouble(), projection.mapArea.height, 1e-4)

            // Center pixel -> center of battlefield logical coords -> round-trip world <-> screen
            val mid = requireNotNull(battlefieldPoint(
                screenX = w / 2, screenY = h / 2, windowHeight = h,
                viewportLeft = 0, viewportBottom = 0, viewportWidth = w, viewportHeight = h,
                battlefieldWidth = metrics.logicalWidth.toDouble(), battlefieldHeight = metrics.logicalHeight.toDouble(),
            ))
            assertEquals(metrics.logicalWidth / 2.0, mid.x, 1.0)
            assertEquals(metrics.logicalHeight / 2.0, mid.y, 1.0)
            val worldPos = requireNotNull(projection.clippedWorld(mid.x, mid.y))
            assertEquals(mid.x.toFloat(), projection.x(worldPos.x), 0.5f)
            assertEquals(mid.y.toFloat(), projection.y(worldPos.y), 0.5f)
        }
    }

    @Test
    fun fontRebuildDebouncerSuppressesTransientResizeUntilDragSettles() {
        val debouncer = FontRebuildDebouncer(delaySeconds = 0.16f)
        debouncer.markApplied(1.0f)

        debouncer.onScaleChanged(1.005f)
        assertFalse(debouncer.hasPendingRebuild)
        assertNull(debouncer.pollReadyScale(0.2f))

        debouncer.onScaleChanged(1.25f)
        assertTrue(debouncer.hasPendingRebuild)
        assertNull(debouncer.pollReadyScale(0.08f))
        debouncer.onScaleChanged(1.50f)
        assertNull(debouncer.pollReadyScale(0.10f))
        val settled = debouncer.pollReadyScale(0.08f)
        assertEquals(1.50f, settled)
        assertFalse(debouncer.hasPendingRebuild)
        assertEquals(1.50f, debouncer.currentAppliedScale)
    }

    @Test
    fun designTokensMatchAll15SpecColorsAndDimensions() {
        assertEquals(232f, UiTokens.SIDEBAR_WIDTH)
        assertEquals(8f, UiTokens.SCREEN_MARGIN)
        assertEquals(10f, UiTokens.SIDEBAR_PAD_H)
        assertEquals(8f, UiTokens.SIDEBAR_PAD_V)
        assertEquals(52f, UiTokens.actionKeyHeight(touch = false))
        assertEquals(52f, UiTokens.actionKeyHeight(touch = true))
        assertEquals(42f, UiTokens.actionKeyHeight(touch = true, compact = true))
        assertEquals(28f, UiTokens.commonKeyHeight(touch = false))
        assertEquals(28f, UiTokens.commonKeyHeight(touch = true))
        assertEquals(30f, UiTokens.commonKeyHeight(touch = true, compact = true))
        assertEquals(40f, UiTokens.slotKeyHeight(touch = false))
        assertEquals(40f, UiTokens.slotKeyHeight(touch = true))
        assertEquals(38f, UiTokens.creditsRowHeight(touch = true, compact = false))
        assertEquals(42f, UiTokens.queueRowHeight(touch = true, compact = false))
        assertEquals(24f, UiTokens.queueSlotSize(touch = true, compact = false))
        assertEquals(5f, UiTokens.KEY_GAP)
        assertEquals(4f, UiTokens.KEY_RADIUS)
        assertEquals(74f, UiTokens.STAT_VALUE_COL_WIDTH)
        assertEquals(248f, UiTokens.TOOLTIP_WIDTH)
        assertEquals(300f, UiTokens.PLACEMENT_CARD_WIDTH)
        assertEquals(11, UiTokens.FONT_CAPTION)
        assertEquals(19, UiTokens.FONT_CREDITS)

        // Verify all 15 color tokens (full RGB + Alpha) against HUD Spec §3.1
        assertColorRgba(0x212528, 0.86f, UiTokens.RAIL, "RAIL")
        assertColorRgba(0x24292C, 1.00f, UiTokens.SOLID, "SOLID")
        assertColorRgba(0x353B3F, 1.00f, UiTokens.CELL, "CELL")
        assertColorRgba(0x1A1E20, 1.00f, UiTokens.WELL, "WELL")
        assertColorRgba(0x596167, 1.00f, UiTokens.LINE, "LINE")
        assertColorRgba(0xFFFFFF, 0.11f, UiTokens.HAIR, "HAIR")
        assertColorRgba(0xDFE3E5, 1.00f, UiTokens.TEXT, "TEXT")
        assertColorRgba(0x9AA3A8, 1.00f, UiTokens.DIM, "DIM")
        assertColorRgba(0xC9D1D5, 1.00f, UiTokens.VALUE, "VALUE")
        assertColorRgba(0xDBD5C6, 1.00f, UiTokens.BONE, "BONE")
        assertColorRgba(0xF2EDE0, 1.00f, UiTokens.BONE_HI, "BONE_HI")
        assertColorRgba(0x1A1A18, 1.00f, UiTokens.INK, "INK")
        assertColorRgba(0xDC5A22, 1.00f, UiTokens.RUST, "RUST")
        assertColorRgba(0xE6AA2D, 1.00f, UiTokens.AMBER, "AMBER")
        assertColorRgba(0xE0564A, 1.00f, UiTokens.FOE, "FOE")
    }

    @Test
    fun bilingualUiStringsHaveFullParityMapCoreKebabCodesAndPreserveContentPackOriginals() {
        assertEquals(UiStrings.keysZh(), UiStrings.keysEn(), "ZH and EN translation tables must have identical keys")
        assertEquals(UiLanguage.ZH, UiLanguage.fromLocale(Locale.SIMPLIFIED_CHINESE))
        assertEquals(UiLanguage.ZH, UiLanguage.fromLocale(Locale.TRADITIONAL_CHINESE))
        assertEquals(UiLanguage.EN, UiLanguage.fromLocale(Locale.US))
        assertEquals(UiLanguage.ZH, UiStrings.currentLanguage)

        // Unmapped key returns localized generic fallback rather than leaking raw key
        assertEquals("未知内容", UiStrings.get("unmapped.future.key", UiLanguage.ZH))
        assertEquals("Unknown", UiStrings.get("unmapped.future.key", UiLanguage.EN))

        // Fixed UI chrome switches with language, while content-pack unit name stays verbatim!
        val contentUnitName = "重型双足机甲 Mark-IV"
        assertEquals("重型双足机甲 Mark-IV 的动作", UiStrings.format("owner", "NAME" to contentUnitName, language = UiLanguage.ZH))
        assertEquals("Actions of 重型双足机甲 Mark-IV", UiStrings.format("owner", "NAME" to contentUnitName, language = UiLanguage.EN))

        val englishPackUnit = "Modular Spider"
        assertEquals("Modular Spider 生产完成", UiStrings.format("done", "NAME" to englishPackUnit, language = UiLanguage.ZH))
        assertEquals("Modular Spider complete", UiStrings.format("done", "NAME" to englishPackUnit, language = UiLanguage.EN))

        // Core kebab-case SimulationError.code AND screaming-snake codes map cleanly
        assertEquals("资金不足", UiStrings.rejectionReason("insufficient-funds", UiLanguage.ZH))
        assertEquals("Not enough credits", UiStrings.rejectionReason("insufficient-funds", UiLanguage.EN))
        assertEquals("目标不可通行", UiStrings.rejectionReason("action-target-impassable", UiLanguage.ZH))
        assertEquals("Target unreachable", UiStrings.rejectionReason("BLOCKED", UiLanguage.EN))
        assertEquals("储备已满", UiStrings.rejectionReason("ammo-queue-limit", UiLanguage.ZH))
        assertEquals("充能中", UiStrings.rejectionReason("unit-action-locked", UiLanguage.ZH))
        assertEquals("暂未支持：守卫", UiStrings.rejectionReason("guard-unsupported", UiLanguage.ZH))
        assertEquals("未知原因", UiStrings.rejectionReason("CUSTOM_FUTURE_REASON", UiLanguage.ZH, showRawCode = false))
        assertEquals("CUSTOM_FUTURE_REASON", UiStrings.rejectionReason("CUSTOM_FUTURE_REASON", UiLanguage.ZH, showRawCode = true))

        // Preload characters include CJK UI strings and extra content names
        val preload = UiStrings.preloadCharacters(listOf("核弹发射井", "反核井"))
        assertTrue('资' in preload && '金' in preload && '▲' in preload && '核' in preload && '井' in preload)
    }

    @Test
    fun packagedOflFontsAndLicenseTextsExistAndAreNonEmpty() {
        for (resourcePath in listOf(
            "/" + UiFontSet.REGULAR_FONT_PATH,
            "/" + UiFontSet.BOLD_FONT_PATH,
            "/" + UiFontSet.MONO_FONT_PATH,
            "/licenses/OFL-1.1-NotoSansSC.txt",
            "/licenses/OFL-1.1-JetBrainsMono.txt",
        )) {
            val stream = UiFontSet::class.java.getResourceAsStream(resourcePath)
            assertNotNull(stream, "Missing packaged resource: $resourcePath")
            val bytes = stream.use { it.readBytes() }
            assertTrue(bytes.size > 1000, "Unexpectedly tiny packaged resource: $resourcePath (${bytes.size} bytes)")
        }

        val repo = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("AGENTS.md")) }
        val androidLic = repo.resolve("Engine/android/src/main/assets/licenses")
        assertTrue(Files.isRegularFile(androidLic.resolve("OFL-1.1-NotoSansSC.txt")))
        assertTrue(Files.isRegularFile(androidLic.resolve("OFL-1.1-JetBrainsMono.txt")))
        val notices = Files.readString(androidLic.resolve("THIRD-PARTY-NOTICES.txt"))
        assertTrue("Noto Sans SC" in notices && "JetBrains Mono" in notices && "gdx-freetype" in notices)
    }
}
