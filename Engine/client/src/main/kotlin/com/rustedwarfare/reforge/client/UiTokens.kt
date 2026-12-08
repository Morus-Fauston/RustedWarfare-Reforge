package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.Color

/**
 * Design tokens for the redesigned in-game HUD (HUD Spec §3 & ADR-014).
 *
 * Color properties delegate to [UiTheme.DEFAULT] (loaded from `ui/theme.json`), so there is a
 * single authoritative color source; HUD widgets consume the active [UiThemeProvider] at draw time
 * so resource packs can override styles cleanly without altering HUD organization.
 */
object UiTokens {
    // --- §3.1 Color Tokens (delegated to UiTheme.DEFAULT) ---
    /** Sidebar background (except opaque minimap), system bar, control group cells: #212528 @ 0.86 */
    val RAIL: Color get() = UiTheme.DEFAULT.colors.rail.cpy()
    /** Solid popup/tooltip/placement card/console background: #24292C */
    val SOLID: Color get() = UiTheme.DEFAULT.colors.solid.cpy()
    /** Common command keys, disabled keys, module slot keys: #353B3F */
    val CELL: Color get() = UiTheme.DEFAULT.colors.cell.cpy()
    /** Progress bar trough, icon well, queue slot well: #1A1E20 */
    val WELL: Color get() = UiTheme.DEFAULT.colors.well.cpy()
    /** Standard 1px structural border: #596167 */
    val LINE: Color get() = UiTheme.DEFAULT.colors.line.cpy()
    /** Hairline divider between sidebar sections: white @ 0.11 */
    val HAIR: Color get() = UiTheme.DEFAULT.colors.hair.cpy()
    /** Primary text: #DFE3E5 */
    val TEXT: Color get() = UiTheme.DEFAULT.colors.text.cpy()
    /** Secondary text & labels: #9AA3A8 */
    val DIM: Color get() = UiTheme.DEFAULT.colors.dim.cpy()
    /** Stat bar fill & active selection tint: #C9D1D5 */
    val VALUE: Color get() = UiTheme.DEFAULT.colors.value.cpy()
    /** Action keycap surface (bone white): #DBD5C6 */
    val BONE: Color get() = UiTheme.DEFAULT.colors.bone.cpy()
    /** Action keycap hover & active mode surface: #F2EDE0 */
    val BONE_HI: Color get() = UiTheme.DEFAULT.colors.boneHi.cpy()
    /** Text & icon ink on bone keycaps: #1A1A18 */
    val INK: Color get() = UiTheme.DEFAULT.colors.ink.cpy()
    /** Sole in-progress accent (production/build progress, queue badge, event pip, active mode border): #DC5A22 */
    val RUST: Color get() = UiTheme.DEFAULT.colors.rust.cpy()
    /** Insufficient funds / warning / unsupported notice accent (always paired with ▲): #E6AA2D */
    val AMBER: Color get() = UiTheme.DEFAULT.colors.amber.cpy()
    /** Enemy accent (minimap foe dots, enemy card stripe, selection ring): #E0564A */
    val FOE: Color get() = UiTheme.DEFAULT.colors.foe.cpy()
    /** Modal/pause scrim overlay: black @ 0.45 */
    val SCRIM: Color get() = UiTheme.DEFAULT.colors.scrim.cpy()
    /** F3 debug overlay line background: black @ 0.60 */
    val DEBUG_BG: Color get() = UiTheme.DEFAULT.colors.debugBg.cpy()
    /** F3 debug text: #E8ECEE */
    val DEBUG_TEXT: Color get() = UiTheme.DEFAULT.colors.debugText.cpy()

    // --- §3.2 Dimension Tokens (structural layout constants in reference units at short edge = 640) ---
    const val SIDEBAR_WIDTH: Float = 232f
    const val DETACHED_MINIMAP_WIDTH: Float = 160f
    const val SCREEN_MARGIN: Float = 8f
    const val SIDEBAR_PAD_H: Float = 10f
    const val SIDEBAR_PAD_V: Float = 8f
    const val SIDEBAR_PAD_V_COMPACT: Float = 6f
    const val ACTION_KEY_HEIGHT_PC: Float = 52f
    const val ACTION_KEY_HEIGHT_TOUCH: Float = 58f
    const val ACTION_KEY_HEIGHT_COMPACT: Float = 42f
    const val COMMON_KEY_HEIGHT_PC: Float = 28f
    const val COMMON_KEY_HEIGHT_TOUCH: Float = 34f
    const val COMMON_KEY_HEIGHT_COMPACT: Float = 30f
    const val SLOT_KEY_HEIGHT_PC: Float = 40f
    const val SLOT_KEY_HEIGHT_TOUCH: Float = 46f
    const val KEY_GAP: Float = 5f
    const val KEY_RADIUS: Float = 4f
    const val GROUP_CELL_W_PC: Float = 44f
    const val GROUP_CELL_H_PC: Float = 40f
    const val GROUP_CELL_W_TOUCH: Float = 50f
    const val GROUP_CELL_H_TOUCH: Float = 50f
    const val SYSTEM_BAR_HEIGHT_PC: Float = 28f
    const val SYSTEM_BAR_HEIGHT_TOUCH: Float = 36f
    const val CREDITS_ROW_HEIGHT_PC: Float = 38f
    const val CREDITS_ROW_HEIGHT_TOUCH: Float = 44f
    const val CREDITS_ROW_HEIGHT_COMPACT: Float = 30f
    const val GLOBAL_BUILD_BTN_PC: Float = 24f
    const val GLOBAL_BUILD_BTN_TOUCH: Float = 36f
    const val GLOBAL_BUILD_BTN_COMPACT: Float = 26f
    const val TOUCH_CLEAR_BTN_SIZE: Float = 36f
    const val TOUCH_CLEAR_BTN_SIZE_COMPACT: Float = 30f
    const val TYPE_CHIP_H_PC: Float = 26f
    const val TYPE_CHIP_H_TOUCH: Float = 36f
    const val TYPE_CHIP_H_COMPACT: Float = 28f
    const val QUEUE_SLOT_SIZE_PC: Float = 24f
    const val QUEUE_SLOT_SIZE_TOUCH: Float = 40f
    const val QUEUE_SLOT_SIZE_COMPACT: Float = 24f
    const val QUEUE_ROW_HEIGHT_PC: Float = 42f
    const val QUEUE_ROW_HEIGHT_TOUCH: Float = 64f
    const val QUEUE_ROW_HEIGHT_COMPACT: Float = 34f
    const val DEBUG_SUBLAYER_ROW_H_PC: Float = 17f
    const val DEBUG_SUBLAYER_ROW_H_TOUCH: Float = 28f
    const val FEED_HISTORY_BTN_TOUCH: Float = 36f
    const val SPECTATOR_HEADER_H_PC: Float = 24f
    const val SPECTATOR_HEADER_H_TOUCH: Float = 34f
    const val SPECTATOR_ROW_H_PC: Float = 22f
    const val SPECTATOR_ROW_H_TOUCH: Float = 32f
    const val TOOLTIP_WIDTH: Float = 248f
    const val PLACEMENT_CARD_WIDTH: Float = 300f
    const val MENU_PANEL_WIDTH: Float = 214f
    const val STAT_VALUE_COL_WIDTH: Float = 74f
    const val STAT_BAR_HEIGHT: Float = 8f
    const val COMPACT_STAT_BAR_HEIGHT: Float = 6f
    const val ICON_BOX_SIZE: Float = 40f
    const val ICON_BOX_SIZE_COMPACT: Float = 34f
    const val RESERVE_SQUARE_SIZE: Float = 14f

    fun actionKeyHeight(touch: Boolean, compact: Boolean = false): Float = when {
        compact -> ACTION_KEY_HEIGHT_COMPACT
        touch -> ACTION_KEY_HEIGHT_TOUCH
        else -> ACTION_KEY_HEIGHT_PC
    }
    fun commonKeyHeight(touch: Boolean, compact: Boolean = false): Float = when {
        compact -> COMMON_KEY_HEIGHT_COMPACT
        touch -> COMMON_KEY_HEIGHT_TOUCH
        else -> COMMON_KEY_HEIGHT_PC
    }
    fun slotKeyHeight(touch: Boolean): Float = if (touch) SLOT_KEY_HEIGHT_TOUCH else SLOT_KEY_HEIGHT_PC
    fun systemBarHeight(touch: Boolean): Float = if (touch) SYSTEM_BAR_HEIGHT_TOUCH else SYSTEM_BAR_HEIGHT_PC
    fun creditsRowHeight(touch: Boolean, compact: Boolean = false): Float = when {
        compact -> CREDITS_ROW_HEIGHT_COMPACT
        touch -> CREDITS_ROW_HEIGHT_TOUCH
        else -> CREDITS_ROW_HEIGHT_PC
    }
    fun globalBuildButtonSize(touch: Boolean, compact: Boolean = false): Float = when {
        compact -> GLOBAL_BUILD_BTN_COMPACT
        touch -> GLOBAL_BUILD_BTN_TOUCH
        else -> GLOBAL_BUILD_BTN_PC
    }
    fun typeChipHeight(touch: Boolean, compact: Boolean = false): Float = when {
        compact -> TYPE_CHIP_H_COMPACT
        touch -> TYPE_CHIP_H_TOUCH
        else -> TYPE_CHIP_H_PC
    }
    fun queueSlotSize(touch: Boolean, compact: Boolean = false): Float = when {
        compact -> QUEUE_SLOT_SIZE_COMPACT
        touch -> QUEUE_SLOT_SIZE_TOUCH
        else -> QUEUE_SLOT_SIZE_PC
    }
    fun queueRowHeight(touch: Boolean, compact: Boolean = false): Float = when {
        compact -> QUEUE_ROW_HEIGHT_COMPACT
        touch -> QUEUE_ROW_HEIGHT_TOUCH
        else -> QUEUE_ROW_HEIGHT_PC
    }
    fun debugSublayerRowHeight(touch: Boolean): Float = if (touch) DEBUG_SUBLAYER_ROW_H_TOUCH else DEBUG_SUBLAYER_ROW_H_PC

    // --- §3.3 Typography Reference Sizes (reference units) ---
    /** Credits value (mono) */
    const val FONT_CREDITS: Int = 19
    /** Selection card unit name (bold) */
    const val FONT_TITLE: Int = 16
    /** Tooltip title (bold) */
    const val FONT_TOOLTIP_TITLE: Int = 15
    /** Body text */
    const val FONT_BODY: Int = 14
    /** Common command keys / queue pct / cargo count */
    const val FONT_COMMAND: Int = 13
    /** Action key name (bold), price (mono), stat current value (mono), labels, badges, debug */
    const val FONT_SMALL: Int = 12
    /** Stat "/max", reserve & cargo capacity (sole size < 12 per spec §3.3) */
    const val FONT_CAPTION: Int = 11

    fun hex(rgb: Int, alpha: Float = 1f): Color = Color(
        ((rgb ushr 16) and 0xFF) / 255f,
        ((rgb ushr 8) and 0xFF) / 255f,
        (rgb and 0xFF) / 255f,
        alpha,
    )
}
