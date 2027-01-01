package com.rustedwarfare.reforge.client.save

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.utils.Align
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ConstructivistChrome
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.input.KeyBindAction
import com.rustedwarfare.reforge.client.input.KeyBindings
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Draw over the HUD modal pass. Pointer tests use the very same stage rectangles as this frame. */
internal class SavePanel(private val screen: BootstrapScreen) {
    private val batch get() = screen.batch
    private val theme get() = screen.currentUiTheme
    private val colors get() = theme.colors
    private val fonts get() = screen.themeController.fontSet
    private val body get() = fonts?.body ?: screen.skin.getFont("default")
    private val small get() = fonts?.small ?: body
    private val key get() = fonts?.keyBold ?: body
    private val glyph = GlyphLayout()
    private val targets = linkedMapOf<SlotTarget, Rectangle>()
    private val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)

    fun hit(point: Vector2) = targets.entries.firstOrNull { it.value.contains(point) }?.key

    private fun fill(x: Float, y: Float, w: Float, h: Float, color: Color) {
        batch.color = color
        batch.draw(screen.skin.getRegion("white"), x, y, w, h)
    }

    private fun text(label: String, x: Float, y: Float, w: Float, font: BitmapFont, color: Color, center: Boolean = false) {
        if (w <= 0f) return
        val align = if (center) Align.center else Align.left
        glyph.setText(font, label.replace('\n', ' '), 0, label.length, color, w, align, false, "...")
        font.draw(batch, glyph, x, y + glyph.height * .5f)
    }

    private fun button(target: SlotTarget?, label: String, x: Float, y: Float, w: Float, h: Float,
                       primary: Boolean = false, danger: Boolean = false) {
        val bg = when {
            target == null -> colors.well
            danger -> theme.outGame.dangerBg
            primary -> colors.bone
            else -> colors.cellHover
        }
        val fg = when {
            target == null -> colors.disabledText
            danger -> theme.outGame.dangerFg
            primary -> colors.ink
            else -> colors.text
        }
        fill(x, y, w, h, bg)
        val edge = if (danger) theme.outGame.dangerBorder else colors.line
        fill(x, y, w, 1f, edge)
        fill(x, y + h - 1, w, 1f, edge)
        fill(x, y, 1f, h, edge)
        fill(x + w - 1, y, 1f, h, edge)
        text(label, x + 3, y + h / 2, w - 6, key, fg, true)
        if (target != null) targets[target] = Rectangle(x, y, w, h)
    }

    fun draw(menu: SlotMenu?, notice: String?) {
        val w = screen.stage.width
        val h = screen.stage.height
        targets.clear()
        batch.projectionMatrix = screen.stage.camera.combined
        val previous = batch.packedColor
        batch.begin()
        try {
            if (menu != null) {
                fill(0f, 0f, w, h, colors.scrim)
                val width = minOf(920f, w - 24f)
                val height = minOf(568f, h - 24f)
                val x = (w - width) / 2f
                val top = (h + height) / 2f
                drawMenu(menu, x, top, width, height)
                menu.confirmation?.let { confirm(it, w, h) }
            }
            if (notice != null && menu?.confirmation == null) {
                val size = minOf(474f, w - 28f)
                val x = (w - size) / 2
                val game = screen.inGameScreen
                val y = when {
                    menu != null -> (h + minOf(568f, h - 24f)) / 2 - 49f
                    game.hasSession && game.debugLayerState.enabled -> game.hudDebugOverlay.leftColumnBottomY - 52f
                    game.hasSession && game.settlementOverlay.isVisible -> h - 46f
                    else -> h - 87f
                }
                fill(x, y, size, 44f, colors.boneHi)
                text(notice, x + 5f, y + 22f, size - 10f, key, colors.ink, true)
            }
        } finally {
            batch.packedColor = previous
            batch.end()
        }
    }

    private fun drawMenu(menu: SlotMenu, x: Float, top: Float, w: Float, h: Float) {
        fill(x - 1f, top - h - 1f, w + 2, h + 2, colors.popupBorder)
        fill(x, top - h, w, h, colors.solid)
        ConstructivistChrome.ruler(batch, screen.skin.getRegion("white"), x, top, w, theme)
        val heading = if (menu.writing) "save.write" else "save.lobby"
        text(UiStrings.get(heading), x + 17f, top - 27f, w - 128f, fonts?.sectionTitle ?: body, colors.boneHi)
        button(SlotTarget(SlotAction.CLOSE), UiStrings.get("save.back"), x + w - 96f, top - 44f, 84f, 34f)
        val shortcuts = !screen.isAndroidPlatform && screen.inGameScreen.hasSession && h >= 510
        val line = (h - if (shortcuts) 88f else 62f) / 9
        for ((i, row) in menu.rows.withIndex()) {
            val y = top - 52f - (i + 1) * line
            drawRow(menu, row, x + 10f, y, w - 20f, line - 2)
        }
        if (shortcuts) {
            val hint = formatShortcutsHint(screen.effectiveSettingsStore.effective.keyBindings)
            text(hint, x + 18f, top - h + 19f, w - 40f, small, colors.dim)
        }
    }

    private fun drawRow(menu: SlotMenu, row: SaveSlotSummary, x: Float, y: Float, w: Float, h: Float) {
        val cy = y + h / 2f
        val primary = menu.primary(row)
        val id = row.slotId
        val right = x + w - 6f
        val del = right - 68f
        val action = del - 80f
        val badge = action - 154f
        val start = x + 103f
        val split = start + (badge - start) * .57f
        fill(x, y, w, h, if (row.empty) colors.well else colors.cell)
        fill(x, y, 3f, h, when {
            row.empty -> colors.line
            row.status != SaveCompatibilityStatus.COMPATIBLE -> colors.rust
            row.backupFallbackAvailable -> colors.amber
            else -> colors.bone
        })
        text(slotLabel(id), x + 14f, cy, 86f, key, if (row.empty) colors.dim else colors.boneHi)
        val header = row.header
        if (header != null) {
            val mode = if (header.matchMode == SaveMatchMode.SKIRMISH) "save.skirmish" else "save.free"
            val duration = header.simSeconds.toLong()
            val time = String.format(Locale.ROOT, "%d:%02d:%02d", duration / 3600, duration / 60 % 60, duration % 60)
            val step = UiStrings.format("save.step", "N" to header.stepIndex)
            text(header.mapTitle, start, cy + 9, split - start - 8, body, colors.text)
            text(UiStrings.get(mode) + "  ·  " + header.seatSummary, start, cy - 10, split - start - 8, small, colors.dim)
            text("$time  ·  $step", split, cy + 9, badge - split, small, colors.text)
            text(date.format(Date(header.savedEpochMillis)), split, cy - 10, badge - split, small, colors.dim)
        }
        val ok = row.status == SaveCompatibilityStatus.COMPATIBLE && !row.backupFallbackAvailable
        val label = row.badge()
        if (row.empty) text(label, start, cy, badge - start, body, colors.dim)
        else {
            fill(badge, cy - 13f, 146f, 26f, colors.well)
            text(label, badge + 2f, cy, 142f, small, if (ok) colors.value else colors.amber, true)
        }
        val primaryLabel = UiStrings.get(if (menu.writing) "save.save" else "save.load")
        if (!menu.writing || id != MatchSaveRepository.AUTO) {
            button(primary, primaryLabel, action, y + 4, 74f, h - 8, primary = true)
        }
        if (!row.empty) button(SlotTarget(SlotAction.DELETE, id), UiStrings.get("save.delete"),
            del, y + 4, 68f, h - 8, danger = true)
    }

    private fun confirm(request: SlotTarget, width: Float, height: Float) {
        targets.clear()
        fill(0f, 0f, width, height, colors.scrim)
        val x = width / 2
        val y = height / 2
        val delete = request.action == SlotAction.DELETE
        val key = if (delete) "save.erase" else "save.overwrite"
        fill(x - 208, y - 65, 416f, 130f, colors.solid)
        text(UiStrings.format(key, "S" to slotLabel(request.slot)), x - 200, y + 22f, 400f, body, colors.text, true)
        button(SlotTarget(SlotAction.CANCEL), UiStrings.get("save.cancel"), x - 124, y - 46, 118f, 36f)
        button(SlotTarget(SlotAction.CONFIRM), UiStrings.get("save.confirm"), x + 6, y - 46, 118f, 36f,
            primary = true, danger = delete)
    }

    companion object {
        internal fun formatShortcutsHint(
            keyBindings: KeyBindings,
            language: UiLanguage = UiStrings.currentLanguage,
        ): String = UiStrings.format(
            "save.shortcuts",
            "SAVE" to keyBindings.badgeOf(KeyBindAction.QUICK_SAVE, language),
            "LOAD" to keyBindings.badgeOf(KeyBindAction.QUICK_LOAD, language),
            language = language,
        )
    }
}
