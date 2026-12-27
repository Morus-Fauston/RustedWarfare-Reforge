package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.assets.UiThemeColors
import com.rustedwarfare.reforge.client.assets.UiTokens
import com.rustedwarfare.reforge.client.session.OfflineRate

/**
 * Top-left system bar layout, replay speed-capsule suppression, and top-left screen-text
 * clearance helpers extracted from [InGameHudOverlay].
 */
internal object InGameHudTopBarSupport {

    fun layoutSystemBarActors(
        sysLeft: Float,
        sysY: Float,
        sysBarH: Float,
        hudSnapshot: HudSnapshot,
        hideSpeedControls: Boolean,
        showDebugButton: Boolean,
        showConsoleButton: Boolean,
        bodyFont: BitmapFont,
        countMonoFont: BitmapFont,
        measureCellWidth: (String, BitmapFont) -> Float,
        btnMenu: HudHitActor,
        btnPause: HudHitActor,
        btnRate1: HudHitActor,
        btnRate2: HudHitActor,
        btnRate4: HudHitActor,
        btnRate8: HudHitActor,
        btnDebug: HudHitActor,
        btnConsole: HudHitActor,
    ): Float {
        val lang = hudSnapshot.language
        val wMenu = measureCellWidth(UiStrings.get("menu", lang), bodyFont)
        val pauseLabel = UiStrings.get(if (hudSnapshot.simPaused) "resume" else "pause", lang)
        val wPause = measureCellWidth(pauseLabel, bodyFont)

        var cx = sysLeft
        btnMenu.setActiveBounds(cx, sysY, wMenu, sysBarH); cx += wMenu
        btnPause.setActiveBounds(cx, sysY, wPause, sysBarH); cx += wPause
        if (hideSpeedControls) {
            btnRate1.disable()
            btnRate2.disable()
            btnRate4.disable()
            btnRate8.disable()
        } else {
            val wRate1 = measureCellWidth("1×", countMonoFont)
            val wRate2 = measureCellWidth("2×", countMonoFont)
            val wRate4 = measureCellWidth("4×", countMonoFont)
            val wRate8 = measureCellWidth("8×", countMonoFont)
            btnRate1.setActiveBounds(cx, sysY, wRate1, sysBarH); cx += wRate1
            btnRate2.setActiveBounds(cx, sysY, wRate2, sysBarH); cx += wRate2
            btnRate4.setActiveBounds(cx, sysY, wRate4, sysBarH); cx += wRate4
            btnRate8.setActiveBounds(cx, sysY, wRate8, sysBarH); cx += wRate8
        }
        if (showDebugButton) {
            val wDebug = measureCellWidth(UiStrings.get("debugBtn", lang), bodyFont)
            btnDebug.setActiveBounds(cx, sysY, wDebug, sysBarH); cx += wDebug
        } else {
            btnDebug.disable()
        }
        if (showConsoleButton) {
            val wConsole = measureCellWidth(UiStrings.get("consoleBtn", lang), bodyFont)
            btnConsole.setActiveBounds(cx, sysY, wConsole, sysBarH); cx += wConsole
        } else {
            btnConsole.disable()
        }
        return cx
    }

    fun measureSystemBarBounds(
        stageHeight: Float,
        touchMode: Boolean,
        hudSnapshot: HudSnapshot?,
        hideSpeedControls: Boolean,
        showTouchDebugButton: Boolean,
        showTouchConsoleButton: Boolean,
        maxRightX: Float,
        safeInsets: DisplaySafeInsets,
        bodyFont: BitmapFont,
        countMonoFont: BitmapFont,
        measureCellWidth: (String, BitmapFont) -> Float,
        measureIdleBadgeWidth: (Int, UiLanguage) -> Float,
        out: Rectangle,
    ): Rectangle {
        val sh = stageHeight.coerceAtLeast(1f)
        val sysBarH = UiTokens.systemBarHeight(touchMode)
        val sysLeft = safeInsets.left.coerceAtLeast(0f) + UiTokens.SCREEN_MARGIN
        val sysTop = sh - safeInsets.top.coerceAtLeast(0f) - UiTokens.SCREEN_MARGIN
        val sysY = sysTop - sysBarH
        if (hudSnapshot == null) {
            return out.set(sysLeft, sysY, 0f, sysBarH)
        }
        val lang = hudSnapshot.language
        var cx = sysLeft
        cx += measureCellWidth(UiStrings.get("menu", lang), bodyFont)
        cx += measureCellWidth(UiStrings.get(if (hudSnapshot.simPaused) "resume" else "pause", lang), bodyFont)
        if (!hideSpeedControls) {
            cx += measureCellWidth("1×", countMonoFont)
            cx += measureCellWidth("2×", countMonoFont)
            cx += measureCellWidth("4×", countMonoFont)
            cx += measureCellWidth("8×", countMonoFont)
        }
        if (showTouchDebugButton) {
            cx += measureCellWidth(UiStrings.get("debugBtn", lang), bodyFont)
        }
        if (showTouchConsoleButton) {
            cx += measureCellWidth(UiStrings.get("consoleBtn", lang), bodyFont)
        }
        if (hudSnapshot.showIdleBuilderBadge && hudSnapshot.idleBuilderCount > 0 && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            val badgeW = measureIdleBadgeWidth(hudSnapshot.idleBuilderCount, lang)
            val badgeX = cx + 8f
            if (badgeX + badgeW <= maxRightX) {
                cx = badgeX + badgeW
            }
        }
        if (touchMode && !hudSnapshot.isAllAiSpectator && !hudSnapshot.menuOpen && !hudSnapshot.simPaused) {
            val allW = measureCellWidth(UiStrings.get("touch.shortcut.allCombat", lang), bodyFont).coerceAtLeast(36f)
            if (cx + 6f + allW <= maxRightX) cx += 6f + allW
            val baseW = measureCellWidth(UiStrings.get("touch.shortcut.base", lang), bodyFont).coerceAtLeast(36f)
            if (cx + 6f + baseW <= maxRightX) cx += 6f + baseW
        }
        return out.set(sysLeft, sysY, cx - sysLeft, sysBarH)
    }

    fun drawSystemBar(
        drawPrimitives: HudDrawPrimitives,
        modalRenderer: HudInMatchModalRenderer,
        batch: Batch,
        white: TextureRegion,
        barRect: Rectangle,
        snap: HudSnapshot,
        actors: HudInMatchModalRenderer.SystemBarActors,
        hideSpeedControls: Boolean,
        showDebugButton: Boolean,
        debugActive: Boolean,
        showConsoleButton: Boolean,
        consoleActive: Boolean,
        bodyFont: BitmapFont,
        colors: UiThemeColors,
        alpha: Float,
    ) {
        if (!hideSpeedControls) {
            modalRenderer.drawSystemBar(
                batch = batch,
                white = white,
                barRect = barRect,
                snap = snap,
                actors = actors,
                showDebugButton = showDebugButton,
                debugActive = debugActive,
                alpha = alpha,
                showConsoleButton = showConsoleButton,
                consoleActive = consoleActive,
            )
            return
        }
        drawPrimitives.fillRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.rail, alpha)
        val lang = snap.language
        val consoleActor = actors.console
        val hasConsole = showConsoleButton && consoleActor != null && consoleActor.isVisible && consoleActor.width > 0f
        val hasDebug = showDebugButton && actors.debug.isVisible && actors.debug.width > 0f
        drawCell(drawPrimitives, batch, white, actors.menu, UiStrings.get("menu", lang), bodyFont, snap.menuOpen, drawRightSep = true, colors = colors, alpha = alpha)
        drawCell(
            drawPrimitives = drawPrimitives,
            batch = batch,
            white = white,
            actor = actors.pause,
            text = UiStrings.get(if (snap.simPaused) "resume" else "pause", lang),
            font = bodyFont,
            active = snap.simPaused,
            drawRightSep = hasDebug || hasConsole,
            colors = colors,
            alpha = alpha,
        )
        if (hasDebug) {
            drawCell(drawPrimitives, batch, white, actors.debug, UiStrings.get("debugBtn", lang), bodyFont, debugActive, drawRightSep = hasConsole, colors = colors, alpha = alpha)
        }
        if (hasConsole) {
            drawCell(drawPrimitives, batch, white, checkNotNull(consoleActor), UiStrings.get("consoleBtn", lang), bodyFont, consoleActive, drawRightSep = false, colors = colors, alpha = alpha)
        }
        drawPrimitives.strokeRect(batch, white, barRect.x, barRect.y, barRect.width, barRect.height, colors.line, alpha)
    }

    private fun drawCell(
        drawPrimitives: HudDrawPrimitives,
        batch: Batch,
        white: TextureRegion,
        actor: com.badlogic.gdx.scenes.scene2d.Actor,
        text: String,
        font: BitmapFont,
        active: Boolean,
        drawRightSep: Boolean,
        colors: UiThemeColors,
        alpha: Float,
    ) {
        if (!actor.isVisible || actor.width <= 0f) return
        if (active) {
            drawPrimitives.fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, colors.value, alpha)
        }
        val textColor = if (active) colors.well else colors.text
        drawPrimitives.drawTextCenter(batch, font, text, actor.x + actor.width * 0.5f, actor.y + actor.height * 0.5f, textColor, alpha)
        if (drawRightSep) {
            drawPrimitives.fillRect(batch, white, actor.x + actor.width - 1f, actor.y, 1f, actor.height, colors.line, alpha)
        }
    }

    fun appendTopBarSpeedActions(
        list: MutableList<DrawnAction>,
        hideSpeedControls: Boolean,
        btnRate1: HudHitActor,
        btnRate2: HudHitActor,
        btnRate4: HudHitActor,
        btnRate8: HudHitActor,
    ) {
        if (hideSpeedControls) return
        if (btnRate1.isVisible && btnRate1.width > 0f) list += DrawnAction("set-speed:1", btnRate1, "1×", enabled = true)
        if (btnRate2.isVisible && btnRate2.width > 0f) list += DrawnAction("set-speed:2", btnRate2, "2×", enabled = true)
        if (btnRate4.isVisible && btnRate4.width > 0f) list += DrawnAction("set-speed:4", btnRate4, "4×", enabled = true)
        if (btnRate8.isVisible && btnRate8.width > 0f) list += DrawnAction("set-speed:8", btnRate8, "8×", enabled = true)
    }

    fun computeTopLeftScreenTextClearanceY(
        systemBarBottomY: Float,
        spectatorScoreboardBottomY: Float?,
        subWorldBarBottomY: Float?,
        debugOverlayBottomY: Float?,
        settlementCollapsedBottomY: Float? = null,
    ): Float {
        var lowest = systemBarBottomY
        if (spectatorScoreboardBottomY != null) lowest = minOf(lowest, spectatorScoreboardBottomY)
        if (subWorldBarBottomY != null) lowest = minOf(lowest, subWorldBarBottomY)
        if (debugOverlayBottomY != null) lowest = minOf(lowest, debugOverlayBottomY)
        if (settlementCollapsedBottomY != null) lowest = minOf(lowest, settlementCollapsedBottomY)
        return lowest - 8f
    }
}
