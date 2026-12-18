package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Pure geometry output for the redesigned in-game HUD chrome (UI-P001-004).
 *
 * Uses Stage coordinates (origin bottom-left, units = reference units at short edge 640).
 */
internal data class HudOverlayLayout(
    val sidebarLeft: Float,
    val sidebarWidth: Float,
    val sidebarTop: Float,
    val sidebarBottom: Float,
    val minimapRect: Rectangle,
    val creditsRect: Rectangle,
    val typeChipsRect: Rectangle?,
    val cardRect: Rectangle?,
    val cargoRect: Rectangle?,
    val stockpileRect: Rectangle?,
    val queueRect: Rectangle?,
    val actionsTopY: Float,
    val actionsMaxHeight: Float,
    val systemBarRect: Rectangle,
    val minimapDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP,
    val compact: Boolean = false,
    val safeRightInset: Float = 0f,
) {
    val sidebarTotalWidth: Float
        get() = sidebarWidth + safeRightInset

    val sidebarBodyTop: Float
        get() = if (minimapDock == MinimapDockPosition.SIDEBAR_LEFT) sidebarTop else minimapRect.y

    fun containsSidebarPoint(x: Float, y: Float): Boolean =
        x >= sidebarLeft && x <= sidebarLeft + sidebarTotalWidth && y >= sidebarBottom && y <= sidebarTop
}

/** Callbacks triggered by [InGameHudOverlay] interactive controls. */
internal interface InGameHudCallbacks {
    fun onToggleMenu()
    fun onTogglePause()
    fun onSelectRate(rate: OfflineRate)
    fun onMenuResume()
    fun onMenuRestart()
    fun onMenuBackToStart()
    fun onMenuSettings()
    fun hasSaveMenu() = false
    fun onSaveMenu(writing: Boolean) {}
    fun onMenuSurrender() {}
    fun onSelectPrimaryType(typeId: String) {}
    fun onRetainSelectedType(typeId: String) {}
    fun onRemoveSelectedType(typeId: String) {}
    fun onSelectIdleBuilder() {}
    fun onToggleGlobalBuildPanel() {}
    fun onClearSelection() {}
    fun onSelectAllCombatUnits() {}
    fun onFocusBase() {}
    fun onSelectSpectatorPerspective(playerId: String?) {}
    fun onToggleDebug() {}
    fun onToggleConsole() {}
    fun onCancelQueueSlot(kind: HudQueueKind, slot: HudQueueSlot, slotIndex: Int) {}
}
