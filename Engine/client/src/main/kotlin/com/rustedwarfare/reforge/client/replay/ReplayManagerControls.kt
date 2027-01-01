package com.rustedwarfare.reforge.client.replay

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.utils.Align
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ConstructivistChrome
import com.rustedwarfare.reforge.client.RowScrollRail
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.assets.uiStringTableZh
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.hud.HudFormatters
import com.rustedwarfare.reforge.client.outgame.MapPickerFilter
import com.rustedwarfare.reforge.client.outgame.OutGameMapCatalog
import com.rustedwarfare.reforge.client.outgame.UnifiedDropdown
import com.rustedwarfare.reforge.client.save.builtInSavePack
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class ReplayMenuAction {
    PLAY, LOCK, RENAME, EXPORT, EXPORT_CAM, DELETE, IMPORT, CLOSE,
    CONFIRM_DELETE, CANCEL_MODAL, CONFIRM_RENAME, SCROLL_UP, SCROLL_DOWN,
}

internal data class ReplayMenuTarget(val action: ReplayMenuAction, val index: Int = -1)

internal data class ReplayRenameDialogState(
    val entryIndex: Int,
    val originalPath: Path,
    var text: String,
    var errorKey: String? = null,
    var editing: Boolean = true,
    val field: Rectangle = Rectangle(),
)

internal class ReplayManagerMenu(
    val entries: List<ReplayListEntry>,
    val autoPoolCount: Int,
    val autoPoolLimit: Int,
    val preservedCount: Int,
    val lockMetadataCorrupted: Boolean = false,
) {
    var scrollIndex: Int = 0
    var confirmDeleteIndex: Int? = null
    var renameDialog: ReplayRenameDialogState? = null
    val hasModal: Boolean get() = confirmDeleteIndex != null || renameDialog != null

    fun maxScroll(visibleRows: Int): Int = (entries.size - visibleRows).coerceAtLeast(0)

    fun clampScroll(visibleRows: Int) {
        scrollIndex = scrollIndex.coerceIn(0, maxScroll(visibleRows))
    }
}

internal fun ReplayListEntry.compatibilityBadgeKey(): String = when (status) {
    ReplayCompatibilityStatus.COMPATIBLE -> "replay.badge.ok"
    ReplayCompatibilityStatus.ENGINE_VERSION_MISMATCH -> "replay.badge.engine"
    ReplayCompatibilityStatus.CONTENT_PACK_MISMATCH -> "replay.badge.pack"
    ReplayCompatibilityStatus.MAP_MISSING -> "replay.badge.map"
    ReplayCompatibilityStatus.CORRUPTED -> "replay.badge.corrupt"
}

/**
 * Out-of-game lobby Replay Manager modal controller:
 * - Lightweight header scan with compatibility badges (broken/incompatible files never block list);
 * - Play (disabled when incompatible), Import, Lock/Unlock, Rename (atomic `.cam.json` sync),
 *   Player single-file Export/Share, and two-step Confirm Delete (atomic `.cam.json` cleanup).
 */
internal class ReplayManagerControls(private val screen: BootstrapScreen) : InputAdapter() {
    private val painter = ReplayManagerPanel(screen)
    private val fallbackPack by lazy { builtInSavePack() }
    var menu: ReplayManagerMenu? = null
        private set
    val open: Boolean get() = menu != null

    internal fun installMenuForHeadlessTest(testMenu: ReplayManagerMenu) {
        menu = testMenu
    }

    private var down: Pair<Int, ReplayMenuTarget?>? = null
    private var scrolling = -1
    private val point = Vector2()
    private var notice: () -> String = { "" }
    private var noticeExpiresNanos: Long = 0L

    internal fun archive(): ReplayArchive {
        val diagDir = screen.diagnosticsDirectory
            ?: screen.effectiveSettingsStore.file.toAbsolutePath().parent.resolve("diagnostics")
        return ReplayArchive(diagDir, screen.environment)
    }

    fun preload(): List<String> = uiStringTableZh.keys.filter { it.startsWith("replay.") }.flatMap { key ->
        UiLanguage.entries.map { UiStrings.get(key, it) }
    } + menu?.entries.orEmpty().map { it.displayName }

    fun show() {
        if (screen.launchCoordinator.loading || screen.inGameScreen.hasSession) return
        UnifiedDropdown.closeAllOpenDropdowns(screen.stage)
        screen.stage.unfocusAll()
        screen.cancelInput()
        down = null
        menu = scanMenu()
        screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
    }

    fun close() {
        if (menu == null) return
        menu = null
        scrolling = -1
        screen.textFocus.sync()
        down = null
        screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
    }

    fun refreshIfOpen() {
        val cur = menu ?: return
        val prevScroll = cur.scrollIndex
        menu = scanMenu().also {
            it.scrollIndex = prevScroll
            it.clampScroll(ReplayManagerPanel.VISIBLE_ROWS)
        }
    }

    private fun scanMenu(): ReplayManagerMenu {
        val pack = (if (screen.packState.canStart) screen.packState.choice() else null) ?: fallbackPack
        val maps = listOf(screen.skirmishLobbyState.selectedMap, screen.freeSandboxLobbyState.selectedMap) +
            OutGameMapCatalog.entries(MapPickerFilter.ALL)
        val arch = archive()
        val entries = arch.scanEntries(
            expectedEngineVersion = ReforgeVersion.DISPLAY_VERSION,
            expectedContentHash = pack.content.fingerprint,
            mapAvailable = { header -> isReplayMapAvailableLocally(header, maps, pack.content.units) },
        )
        val autoCount = entries.count { it.isAutoPool }
        val keptCount = entries.count { it.isUserPreserved }
        val locksCorrupt = arch.isLockMetadataCorrupted
        if (locksCorrupt) {
            showNotice { UiStrings.get("replay.locksCorrupt") }
        }
        return ReplayManagerMenu(entries, autoCount, ReplayArchive.DEFAULT_AUTO_RETENTION, keptCount, locksCorrupt)
    }

    private fun showNotice(text: () -> String) {
        notice = text
        noticeExpiresNanos = System.nanoTime() + 4_000_000_000L
    }

    internal fun activate(target: ReplayMenuTarget) {
        val cur = menu ?: return
        when (target.action) {
            ReplayMenuAction.CLOSE -> close()
            ReplayMenuAction.IMPORT -> {
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.hostPort.chooseExternalFile()
            }
            ReplayMenuAction.CANCEL_MODAL -> {
                cur.confirmDeleteIndex = null
                if (cur.renameDialog != null) {
                    cur.renameDialog = null
                    screen.textFocus.sync()
                }
                screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
            }
            ReplayMenuAction.PLAY -> {
                val entry = cur.entries.getOrNull(target.index) ?: return
                if (entry.status != ReplayCompatibilityStatus.COMPATIBLE) {
                    screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                    return
                }
                screen.uiAudio.play(ClientUiSoundCue.UI_MATCH_START)
                menu = null
                down = null
                try {
                    screen.launchCoordinator.replay(entry.file)
                } catch (failure: Exception) {
                    screen.launchCoordinator.loadError = UiStrings.get("replay.unavailable")
                    Gdx.app?.error("replay", "Unable to start replay", failure)
                    screen.outGameShell.invalidate()
                }
            }
            ReplayMenuAction.LOCK -> {
                val entry = cur.entries.getOrNull(target.index) ?: return
                val toggled = runCatching { archive().setLocked(entry.file, !entry.isLocked) }
                if (toggled.isSuccess) {
                    screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                } else {
                    screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                    showNotice { UiStrings.get("replay.locksCorrupt") }
                }
                refreshIfOpen()
            }
            ReplayMenuAction.RENAME -> {
                val entry = cur.entries.getOrNull(target.index) ?: return
                val initialStem = ReplayArchive.stripReplaySuffix(entry.file.fileName.toString())
                cur.renameDialog = ReplayRenameDialogState(target.index, entry.file, initialStem)
                screen.textFocus.sync()
                screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
            }
            ReplayMenuAction.CONFIRM_RENAME -> {
                val dlg = cur.renameDialog ?: return
                val result = runCatching { archive().rename(dlg.originalPath, dlg.text) }
                if (result.isSuccess) {
                    cur.renameDialog = null
                    screen.textFocus.sync()
                    screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    refreshIfOpen()
                } else {
                    dlg.errorKey = "replay.renameFailed"
                    screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                }
            }
            ReplayMenuAction.EXPORT -> {
                val entry = cur.entries.getOrNull(target.index) ?: return
                val shared = runCatching {
                    val exported = archive().exportSingleReplay(entry.file)
                    screen.hostPort.shareReplay(exported)
                }
                if (shared.isSuccess) {
                    screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    showNotice {
                        UiStrings.get(if (screen.isAndroidPlatform) "replay.sharedSingle" else "replay.exportedSingle")
                    }
                } else {
                    screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                    showNotice { UiStrings.get("replay.failed") }
                }
            }
            ReplayMenuAction.EXPORT_CAM -> {
                val entry = cur.entries.getOrNull(target.index) ?: return
                val shared = runCatching {
                    val exported = archive().exportCamSidecar(entry.file)
                        ?: throw IllegalStateException("Missing companion .cam.json")
                    screen.hostPort.shareCamSidecar(exported)
                }
                if (shared.isSuccess) {
                    screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    showNotice {
                        UiStrings.get(if (screen.isAndroidPlatform) "replay.sharedSingle" else "director.exportedCam")
                    }
                } else {
                    screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                    showNotice { UiStrings.get("replay.failed") }
                }
            }
            ReplayMenuAction.DELETE -> {
                if (target.index in cur.entries.indices) {
                    cur.confirmDeleteIndex = target.index
                    screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
                }
            }
            ReplayMenuAction.CONFIRM_DELETE -> {
                val idx = cur.confirmDeleteIndex ?: return
                val entry = cur.entries.getOrNull(idx)
                cur.confirmDeleteIndex = null
                val deleted = if (entry != null) runCatching { archive().delete(entry.file) } else Result.success(false)
                if (deleted.isSuccess) {
                    screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                } else {
                    screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                    val errKey = if (archive().isLockMetadataCorrupted) "replay.locksCorrupt" else "replay.failed"
                    showNotice { UiStrings.get(errKey) }
                }
                refreshIfOpen()
            }
            ReplayMenuAction.SCROLL_UP -> {
                cur.scrollIndex = (cur.scrollIndex - 1).coerceAtLeast(0)
            }
            ReplayMenuAction.SCROLL_DOWN -> {
                cur.scrollIndex = (cur.scrollIndex + 1).coerceAtMost(cur.maxScroll(ReplayManagerPanel.VISIBLE_ROWS))
            }
        }
    }

    fun draw() {
        val activeNotice = if (noticeExpiresNanos != 0L && System.nanoTime() < noticeExpiresNanos) notice() else null
        if (menu != null || activeNotice != null) {
            painter.draw(menu, activeNotice)
        }
    }

    internal fun targetRectForTest(target: ReplayMenuTarget): Rectangle? = painter.targetRect(target)

    private fun hit(screenX: Int, screenY: Int): ReplayMenuTarget? {
        val p = screen.stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
        return painter.hit(p)
    }

    override fun keyDown(keycode: Int): Boolean {
        val cur = menu ?: return false
        val dlg = cur.renameDialog
        if (dlg != null) {
            when (keycode) {
                Input.Keys.ESCAPE, Input.Keys.BACK -> activate(ReplayMenuTarget(ReplayMenuAction.CANCEL_MODAL))
                Input.Keys.ENTER, Input.Keys.NUMPAD_ENTER -> activate(ReplayMenuTarget(ReplayMenuAction.CONFIRM_RENAME))
                Input.Keys.V -> if (dlg.editing && (Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT) ||
                    Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT))) {
                    Gdx.app.clipboard.contents.orEmpty().filterNot { it.isISOControl() }.take(80).forEach { keyTyped(it) }
                }
            }
            return true
        }
        if (keycode == Input.Keys.ESCAPE || keycode == Input.Keys.BACK) {
            if (cur.confirmDeleteIndex != null) activate(ReplayMenuTarget(ReplayMenuAction.CANCEL_MODAL))
            else close()
        }
        return true
    }

    override fun keyTyped(character: Char): Boolean {
        val cur = menu ?: return false
        val dlg = cur.renameDialog ?: return true
        if (!dlg.editing) return true
        if (character == '\b') {
            dlg.text = dlg.text.dropLast(1)
            dlg.errorKey = null
        } else if (!character.isISOControl() && character !in "/\\:*?\"<>|" && dlg.text.length < 80) {
            dlg.text += character
            dlg.errorKey = null
        }
        return true
    }

    override fun keyUp(keycode: Int): Boolean = open

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!open) return false
        if (down == null && button == Input.Buttons.LEFT && scrolling < 0) {
            val cur = menu ?: return false
            screen.stage.screenToStageCoordinates(point.set(screenX.toFloat(), screenY.toFloat()))
            if (!cur.hasModal && painter.scroll.begin(point.x, point.y)) {
                scrolling = pointer
                cur.scrollIndex = painter.scroll.index(point.y)
                return true
            }
            menu?.renameDialog?.let {
                it.editing = it.field.contains(screen.stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat())))
                screen.textFocus.sync()
            }
            down = pointer to hit(screenX, screenY)
        }
        return true
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!open) return false
        if (scrolling == pointer) {
            scrolling = -1
            return true
        }
        val press = down
        if (press?.first == pointer) {
            down = null
            val target = press.second
            if (target != null && target == hit(screenX, screenY)) activate(target)
        }
        return true
    }

    override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (scrolling == pointer) scrolling = -1
        if (down?.first == pointer) down = null
        return open
    }

    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int): Boolean {
        val cur = menu ?: return false
        if (pointer == scrolling && !cur.hasModal) {
            screen.stage.screenToStageCoordinates(point.set(screenX.toFloat(), screenY.toFloat()))
            cur.scrollIndex = painter.scroll.index(point.y)
        }
        return true
    }

    override fun scrolled(amountX: Float, amountY: Float): Boolean {
        val cur = menu ?: return false
        if (!cur.hasModal) {
            val delta = if (amountY > 0f) 1 else if (amountY < 0f) -1 else 0
            cur.scrollIndex = (cur.scrollIndex + delta).coerceIn(0, cur.maxScroll(ReplayManagerPanel.VISIBLE_ROWS))
        }
        return true
    }

    override fun mouseMoved(screenX: Int, screenY: Int): Boolean = open
}

internal class ReplayManagerPanel(private val screen: BootstrapScreen) {
    private val batch get() = screen.batch
    private val theme get() = screen.currentUiTheme
    private val colors get() = theme.colors
    private val fonts get() = screen.themeController.fontSet
    private val body get() = fonts?.body ?: screen.skin.getFont("default")
    private val small get() = fonts?.small ?: body
    private val key get() = fonts?.keyBold ?: body
    private val glyph = GlyphLayout()
    val scroll = RowScrollRail()
    private val targets = linkedMapOf<ReplayMenuTarget, Rectangle>()
    private val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)

    fun hit(point: Vector2): ReplayMenuTarget? = targets.entries.firstOrNull { it.value.contains(point) }?.key
    fun targetRect(target: ReplayMenuTarget): Rectangle? = targets[target]?.let { Rectangle(it) }

    private fun fill(x: Float, y: Float, w: Float, h: Float, color: Color) {
        batch.color = color
        batch.draw(screen.skin.getRegion("white"), x, y, w, h)
    }

    private fun stroke(x: Float, y: Float, w: Float, h: Float, color: Color) {
        fill(x, y, w, 1f, color)
        fill(x, y + h - 1f, w, 1f, color)
        fill(x, y, 1f, h, color)
        fill(x + w - 1f, y, 1f, h, color)
    }

    private fun text(label: String, x: Float, y: Float, w: Float, font: BitmapFont, color: Color, center: Boolean = false) {
        if (w <= 0f) return
        val align = if (center) Align.center else Align.left
        val clean = label.replace('\n', ' ')
        glyph.setText(font, clean, 0, clean.length, color, w, align, false, "...")
        font.draw(batch, glyph, x, y + glyph.height * 0.5f)
    }

    private fun button(
        target: ReplayMenuTarget?,
        label: String,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        primary: Boolean = false,
        danger: Boolean = false,
        active: Boolean = false,
    ) {
        val bg = when {
            target == null -> colors.well
            danger -> theme.outGame.dangerBg
            primary -> colors.bone
            active -> theme.outGame.segActiveBg
            else -> colors.cellHover
        }
        val fg = when {
            target == null -> colors.disabledText
            danger -> theme.outGame.dangerFg
            primary -> colors.ink
            active -> theme.outGame.segActiveFg
            else -> colors.text
        }
        fill(x, y, w, h, bg)
        stroke(x, y, w, h, if (active) colors.rust else colors.line)
        text(label, x + 3f, y + h * 0.5f, w - 6f, small, fg, center = true)
        if (target != null) targets[target] = Rectangle(x, y, w, h)
    }

    fun draw(menu: ReplayManagerMenu?, notice: String?) {
        val w = screen.stage.width
        val h = screen.stage.height
        targets.clear()
        batch.projectionMatrix = screen.stage.camera.combined
        val previous = batch.packedColor
        batch.begin()
        try {
            if (menu != null) {
                fill(0f, 0f, w, h, colors.scrim)
                val width = minOf(928f, w - 24f)
                val height = minOf(568f, h - 24f)
                val x = (w - width) * 0.5f
                val top = (h + height) * 0.5f
                drawMenu(menu, x, top, width, height)
                menu.confirmDeleteIndex?.let { idx ->
                    menu.entries.getOrNull(idx)?.let { drawDeleteConfirm(it, w, h) }
                }
                menu.renameDialog?.let { dlg ->
                    drawRenameDialog(dlg, w, h)
                }
            }
            if (notice != null && menu?.hasModal != true) {
                val size = minOf(460f, w - 28f)
                val x = (w - size) * 0.5f
                val y = if (menu != null) (h + minOf(568f, h - 24f)) * 0.5f - 49f else h - 87f
                fill(x, y, size, 40f, colors.boneHi)
                text(notice, x + 8f, y + 20f, size - 16f, key, colors.ink, center = true)
            }
        } finally {
            batch.packedColor = previous
            batch.end()
        }
    }

    private fun drawMenu(menu: ReplayManagerMenu, x: Float, top: Float, w: Float, h: Float) {
        menu.clampScroll(VISIBLE_ROWS)
        scroll.clear()
        fill(x - 1f, top - h - 1f, w + 2f, h + 2f, colors.popupBorder)
        fill(x, top - h, w, h, colors.solid)
        ConstructivistChrome.ruler(batch, screen.skin.getRegion("white"), x, top, w, theme)

        // Header bar: Title + pool meta + Import button + Back button
        text(UiStrings.get("replay.managerTitle"), x + 18f, top - 27f, 154f, fonts?.sectionTitle ?: body, colors.boneHi)
        val baseMeta = UiStrings.format(
            "replay.managerMeta",
            "AUTO" to menu.autoPoolCount,
            "LIMIT" to menu.autoPoolLimit,
            "KEPT" to menu.preservedCount,
        )
        val meta = if (menu.lockMetadataCorrupted) {
            "$baseMeta · ${UiStrings.get("replay.locksCorrupt")}"
        } else {
            baseMeta
        }
        text(meta, x + 182f, top - 27f, w - 408f, small, if (menu.lockMetadataCorrupted) colors.rust else colors.dim)
        button(ReplayMenuTarget(ReplayMenuAction.IMPORT), UiStrings.get("replay.import"), x + w - 206f, top - 43f, 102f, 32f)
        button(ReplayMenuTarget(ReplayMenuAction.CLOSE), UiStrings.get("save.back"), x + w - 96f, top - 43f, 84f, 32f)
        fill(x + 10f, top - 52f, w - 20f, 1f, colors.line)

        if (menu.entries.isEmpty()) {
            text(UiStrings.get("replay.empty"), x + 20f, top - h * 0.5f, w - 40f, body, colors.dim, center = true)
            return
        }

        val maxScroll = menu.maxScroll(VISIBLE_ROWS)
        val hasScroll = maxScroll > 0
        val contentW = w - 20f - if (hasScroll) 24f else 0f
        val listTop = top - 58f
        val rowAreaH = h - 70f
        val rowH = rowAreaH / VISIBLE_ROWS.toFloat()
        val endIdx = minOf(menu.entries.size, menu.scrollIndex + VISIBLE_ROWS)
        for (i in menu.scrollIndex until endIdx) {
            val slot = i - menu.scrollIndex
            val ry = listTop - (slot + 1) * rowH
            drawRow(i, menu.entries[i], x + 10f, ry, contentW, rowH - 4f)
        }

        if (hasScroll) {
            val sx = x + w - 30f
            button(
                if (menu.scrollIndex > 0) ReplayMenuTarget(ReplayMenuAction.SCROLL_UP) else null,
                "▲", sx, listTop - 26f, 22f, 24f,
            )
            button(
                if (menu.scrollIndex < maxScroll) ReplayMenuTarget(ReplayMenuAction.SCROLL_DOWN) else null,
                "▼", sx, top - h + 12f, 22f, 24f,
            )
            val trackTop = listTop - 30f
            val trackBottom = top - h + 40f
            val trackH = (trackTop - trackBottom).coerceAtLeast(24f)
            scroll.draw(batch, screen.skin.getRegion("white"), theme, sx + 11f, trackTop, trackH,
                menu.entries.size, VISIBLE_ROWS, menu.scrollIndex)
        }
    }

    private fun drawRow(index: Int, entry: ReplayListEntry, x: Float, y: Float, w: Float, h: Float) {
        val cy = y + h * 0.5f
        val compatible = entry.status == ReplayCompatibilityStatus.COMPATIBLE
        fill(x, y, w, h, colors.cell)
        fill(x, y, 3f, h, when {
            !compatible -> colors.rust
            entry.isUserPreserved -> colors.amber
            else -> colors.bone
        })

        // Right-aligned action buttons
        val btnH = (h - 12f).coerceIn(26f, 34f)
        val btnY = cy - btnH * 0.5f
        val gap = 4f
        var rx = x + w - 6f

        val delW = 48f
        rx -= delW
        button(ReplayMenuTarget(ReplayMenuAction.DELETE, index), UiStrings.get("replay.delete"), rx, btnY, delW, btnH, danger = true)

        val shareW = 48f
        rx -= (shareW + gap)
        val shareKey = if (screen.isAndroidPlatform) "replay.shareAndroid" else "replay.share"
        button(ReplayMenuTarget(ReplayMenuAction.EXPORT, index), UiStrings.get(shareKey), rx, btnY, shareW, btnH)

        if (entry.hasCamSidecar) {
            val camW = 54f
            rx -= (camW + gap)
            button(ReplayMenuTarget(ReplayMenuAction.EXPORT_CAM, index), UiStrings.get("replay.exportCam"), rx, btnY, camW, btnH)
        }

        val renW = 54f
        rx -= (renW + gap)
        button(ReplayMenuTarget(ReplayMenuAction.RENAME, index), UiStrings.get("replay.rename"), rx, btnY, renW, btnH)

        val lockW = 48f
        rx -= (lockW + gap)
        val lockLabel = UiStrings.get(if (entry.isLocked) "replay.unlock" else "replay.lock")
        button(ReplayMenuTarget(ReplayMenuAction.LOCK, index), lockLabel, rx, btnY, lockW, btnH, active = entry.isLocked)

        val playW = 52f
        rx -= (playW + gap)
        button(
            if (compatible) ReplayMenuTarget(ReplayMenuAction.PLAY, index) else null,
            UiStrings.get("replay.play"), rx, btnY, playW, btnH, primary = true,
        )

        // Compatibility badge pill
        val badgeW = 92f
        val badgeX = rx - badgeW - 8f
        fill(badgeX, cy - 12f, badgeW, 24f, colors.well)
        text(
            UiStrings.get(entry.compatibilityBadgeKey()),
            badgeX + 3f, cy, badgeW - 6f, small,
            if (compatible) colors.value else colors.amber, center = true,
        )

        // Left metadata: title + tags + mode/seats/duration/timestamp
        val infoLeft = x + 12f
        val infoW = (badgeX - infoLeft - 8f).coerceAtLeast(80f)
        val splitX = infoLeft + infoW * 0.56f
        val tags = buildList {
            if (entry.isLocked) add(UiStrings.get("replay.tag.locked"))
            if (entry.isImported) add(UiStrings.get("replay.tag.imported"))
            if (entry.hasCamSidecar) add(UiStrings.get("replay.tag.cam"))
            if (entry.isUserPreserved && !entry.isLocked && !entry.isImported && !entry.hasCamSidecar) {
                add(UiStrings.get("replay.tag.kept"))
            }
        }
        val tagSuffix = if (tags.isEmpty()) "" else "  [${tags.joinToString("·")}]"
        text(entry.displayName + tagSuffix, infoLeft, cy + 10f, splitX - infoLeft - 6f, body, colors.text)

        val subLeft = if (entry.launch != null) {
            val mode = UiStrings.get(if (entry.launch.isFreeSandbox) "save.free" else "save.skirmish")
            val mapTitle = entry.mapDisplayName?.takeIf { it.isNotBlank() && it != entry.displayName }
            if (mapTitle != null) {
                "$mapTitle · $mode · ${entry.launch.seatSummary}"
            } else {
                "$mode · ${entry.launch.seatSummary}"
            }
        } else if (entry.header != null) {
            entry.mapDisplayName ?: entry.header.identity.mapId
        } else {
            UiStrings.get("replay.badge.corrupt")
        }
        text(subLeft, infoLeft, cy - 10f, splitX - infoLeft - 6f, small, colors.dim)

        val rightW = (badgeX - splitX - 8f).coerceAtLeast(48f)
        if (entry.header != null) {
            val durStr = HudFormatters.formatClockMmSs(entry.header.simulationSeconds.toLong())
            val stepStr = UiStrings.format("save.step", "N" to entry.header.lastStep)
            text("$durStr · $stepStr", splitX, cy + 10f, rightW, small, colors.text)
        }
        text(date.format(Date(entry.recordedEpochMillis)), splitX, cy - 10f, rightW, small, colors.dim)
    }

    private fun drawDeleteConfirm(entry: ReplayListEntry, width: Float, height: Float) {
        targets.clear()
        fill(0f, 0f, width, height, colors.scrim)
        val cx = width * 0.5f
        val cy = height * 0.5f
        fill(cx - 220f, cy - 68f, 440f, 136f, colors.solid)
        stroke(cx - 220f, cy - 68f, 440f, 136f, theme.outGame.dangerBorder)
        val prompt = UiStrings.format("replay.deleteConfirm", "NAME" to entry.displayName)
        text(prompt, cx - 204f, cy + 22f, 408f, body, colors.text, center = true)
        button(ReplayMenuTarget(ReplayMenuAction.CANCEL_MODAL), UiStrings.get("save.cancel"), cx - 126f, cy - 48f, 118f, 36f)
        button(
            ReplayMenuTarget(ReplayMenuAction.CONFIRM_DELETE),
            UiStrings.get("save.confirm"), cx + 8f, cy - 48f, 118f, 36f,
            primary = true, danger = true,
        )
    }

    private fun drawRenameDialog(dlg: ReplayRenameDialogState, width: Float, height: Float) {
        targets.clear()
        fill(0f, 0f, width, height, colors.scrim)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val cw = 460f
        val ch = 176f
        val lx = cx - cw * 0.5f
        val by = cy - ch * 0.5f
        fill(lx, by, cw, ch, colors.solid)
        stroke(lx, by, cw, ch, colors.popupBorder)
        ConstructivistChrome.ruler(batch, screen.skin.getRegion("white"), lx, by + ch, cw, theme)
        text(UiStrings.get("replay.renameTitle"), lx + 18f, by + ch - 26f, cw - 36f, key, colors.boneHi)
        text(UiStrings.get("replay.renameHint"), lx + 18f, by + ch - 48f, cw - 36f, small, colors.dim)

        val fieldX = lx + 18f
        val fieldY = by + 68f
        val fieldW = cw - 36f
        val fieldH = 34f
        fill(fieldX, fieldY, fieldW, fieldH, colors.well)
        stroke(fieldX, fieldY, fieldW, fieldH, colors.bone)
        dlg.field.set(fieldX, fieldY, fieldW, fieldH)
        val value = if (dlg.editing) screen.textFocus.editLine(
            dlg.text, fieldX + 8f, fieldY + fieldH * 0.5f, fieldW - 16f, body,
        ) else dlg.text
        text(value, fieldX + 8f, fieldY + fieldH * 0.5f, fieldW - 16f, body, colors.text)

        dlg.errorKey?.let { errKey ->
            text(UiStrings.get(errKey), lx + 18f, by + 52f, cw - 36f, small, colors.rust)
        }
        button(ReplayMenuTarget(ReplayMenuAction.CANCEL_MODAL), UiStrings.get("save.cancel"), cx - 126f, by + 12f, 118f, 34f)
        button(ReplayMenuTarget(ReplayMenuAction.CONFIRM_RENAME), UiStrings.get("save.confirm"), cx + 8f, by + 12f, 118f, 34f, primary = true)
    }

    companion object {
        const val VISIBLE_ROWS: Int = 7
    }
}
