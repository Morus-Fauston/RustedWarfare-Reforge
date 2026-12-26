package com.rustedwarfare.reforge.client.save

import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.recordFailure
import com.rustedwarfare.reforge.client.input.KeyBindAction
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.SandboxLoad
import com.rustedwarfare.reforge.core.sim.checkpoint.*

internal enum class SlotAction { SAVE, LOAD, DELETE, CANCEL, CONFIRM, CLOSE }
internal data class SlotTarget(val action: SlotAction, val slot: String = "")

internal fun SaveSlotSummary.badge(): String = UiStrings.get(when (status) {
    null -> "save.empty"
    SaveCompatibilityStatus.COMPATIBLE -> if (backupFallbackAvailable) "save.backup" else "save.ok"
    SaveCompatibilityStatus.CORRUPTED -> "save.corrupt"
    SaveCompatibilityStatus.MAP_MISSING -> "save.map"
    SaveCompatibilityStatus.ENGINE_VERSION_MISMATCH -> "save.engine"
    SaveCompatibilityStatus.CONTENT_PACK_MISMATCH -> "save.pack"
})

internal fun slotLabel(id: String) = if (id == MatchSaveRepository.AUTO) UiStrings.get("save.auto")
    else UiStrings.format("save.slot", "N" to id.substringAfter('-'))

internal class SlotMenu(val writing: Boolean, val rows: List<SaveSlotSummary>) {
    var confirmation: SlotTarget? = null
        private set

    fun primary(row: SaveSlotSummary): SlotTarget? = when {
        writing && row.slotId != MatchSaveRepository.AUTO -> SlotTarget(SlotAction.SAVE, row.slotId)
        !writing && row.status == SaveCompatibilityStatus.COMPATIBLE -> SlotTarget(SlotAction.LOAD, row.slotId)
        else -> null
    }

    fun select(target: SlotTarget): SlotTarget? {
        val pending = confirmation
        if (pending != null) {
            return when (target.action) {
                SlotAction.CANCEL, SlotAction.CLOSE -> { confirmation = null; null }
                SlotAction.CONFIRM -> pending.also { confirmation = null }
                else -> null
            }
        }
        if (target.action == SlotAction.CLOSE) return target
        val row = rows.firstOrNull { it.slotId == target.slot } ?: return null
        if (target.action == SlotAction.DELETE) {
            if (!row.empty) confirmation = target
            return null
        }
        if (target != primary(row)) return null
        if (target.action == SlotAction.SAVE && !row.empty) {
            confirmation = target
            return null
        }
        return target
    }
}

internal fun SandboxLoad.playableConfig(): SkirmishLaunchConfig? = with(configuration) {
    skirmishLaunchConfig?.takeIf { testScenario == null &&
        (catalogScenarioId != null && it.catalogSceneId == catalogScenarioId ||
            skirmishMapPath != null && it.tmxPath == skirmishMapPath) }
}

internal class SaveControls(private val screen: BootstrapScreen) : InputAdapter() {
    private val game get() = screen.inGameScreen
    private val files by lazy { MatchSaveRepository(screen.effectiveSettingsStore.file.toAbsolutePath().parent.resolve("saves")) }
    private val fallback by lazy { builtInSavePack() }
    private val painter = SavePanel(screen)
    private var config: SkirmishLaunchConfig? = null
    private var activePack: ContentPackChoice? = null
    private var expires = 0L
    private var preserveOnExit = false
    private var issuedAfterSettlement = false
    private var notice: () -> String = { "" }
    private var down: Pair<Int, SlotTarget?>? = null
    private var recovery = false
    var menu: SlotMenu? = null
        private set
    private val preparing get() = screen.launchCoordinator.preparingReplacement
    val open get() = menu != null || preparing
    val allowed get() = config != null && game.session?.isOpen == true

    fun preload() = uiStringTableZh.keys.filter { it.startsWith("save.") }.flatMap { key ->
        UiLanguage.entries.map { UiStrings.get(key, it) }
    } + menu?.rows.orEmpty().mapNotNull { it.header?.mapTitle }

    private fun saves(): MatchSaves {
        val pack = activePack ?: screen.packState.choice() ?: fallback
        val entries = OutGameMapCatalog.entries(MapPickerFilter.ALL) +
            listOf(screen.skirmishLobbyState.selectedMap, screen.freeSandboxLobbyState.selectedMap)
        return MatchSaves(files, pack, entries, screen.packSettings.currentOriginalDirectory())
    }

    fun activated(request: SandboxLoad, pack: ContentPackChoice?) {
        config = request.playableConfig() ?: return
        activePack = pack
        game.session?.localState?.periodicSave = { auto(false) }
        request.resume?.let {
            val key = if (recovery) "save.recovered" else "save.loaded"
            val step = it.match.nextStep - 1
            message { UiStrings.format(key, "N" to step) }
        }
    }

    fun release(previous: com.rustedwarfare.reforge.client.session.SandboxSession? = game.session) {
        menu = null
        down = null
        activePack = null
        config = null
        previous?.localState?.periodicSave = null
        if (!preserveOnExit) expires = 0L
        preserveOnExit = false
    }

    fun show(writing: Boolean) {
        if (screen.launchCoordinator.loading || !allowed && (writing || game.hasSession)) return
        guarded {
            val rows = saves().scan()
            UnifiedDropdown.closeAllOpenDropdowns(screen.stage)
            screen.stage.unfocusAll()
            screen.cancelInput()
            expires = 0
            down = null
            menu = SlotMenu(writing, rows)
        }
    }

    fun auto(leaving: Boolean) {
        val launch = config ?: return
        val live = game.session ?: return
        val camera = game.graphics?.projection?.camera ?: return
        guarded { saves().auto(live, camera, launch, leaving) }
    }

    private fun write(id: String) {
        val launch = config ?: return
        val live = game.session ?: return
        val camera = game.graphics?.projection?.camera ?: return
        saves().write(id, live, camera, launch)
        menu = null
        message { UiStrings.format("save.saved", "S" to slotLabel(id)) }
    }

    private fun load(result: SaveLoadResult<SavedGame>?) {
        val resume = result?.value
        if (resume == null) {
            message { result?.let { SaveSlotSummary("", it.header, it.status).badge() } ?: UiStrings.get("save.none") }
            return
        }
        menu = null
        recovery = result.recoveredFromBackup
        screen.launchCoordinator.resumeSave(resume)
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            preparationFailed(failure)
        }
    }

    fun preparationFailed(failure: Throwable) {
        com.badlogic.gdx.Gdx.app.error("save-error", "Unable to save or load match", failure)
        message { UiStrings.get("save.fail") }
        preserveOnExit = true
        screen.clientEvidence.recordFailure("save-error", failure)
    }

    private fun message(text: () -> String) {
        expires = System.nanoTime() + 4_000_000_000L
        preserveOnExit = false
        issuedAfterSettlement = game.session?.isMatchFinished == true
        notice = text
    }

    private fun activate(target: SlotTarget) {
        val panel = menu ?: return
        expires = 0L
        val command = panel.select(target) ?: return
        guarded {
            when (command.action) {
                SlotAction.CLOSE -> menu = null
                SlotAction.DELETE -> { files.delete(command.slot); menu = SlotMenu(panel.writing, saves().scan()) }
                SlotAction.SAVE -> write(command.slot)
                SlotAction.LOAD -> load(saves().read(command.slot))
                else -> Unit
            }
        }
    }

    fun draw() {
        if (preparing) {
            painter.draw(null, UiStrings.get("save.loading"))
            return
        }
        val label = if (expires != 0L && System.nanoTime() < expires) notice() else null
        if (!open && !issuedAfterSettlement && game.session?.isMatchFinished == true) return
        if (open || label != null) painter.draw(menu, label)
    }

    override fun keyDown(keycode: Int): Boolean {
        if (open) {
            if (keycode == Input.Keys.ESCAPE || keycode == Input.Keys.BACK) {
                if (preparing) screen.launchCoordinator.cancelReplacement() else activate(SlotTarget(SlotAction.CLOSE))
            }
            return true
        }
        if (game.session?.isReplaySession == true) return false
        val bindings = screen.effectiveSettingsStore.effective.keyBindings
        val ctrl = com.badlogic.gdx.Gdx.input != null &&
            (com.badlogic.gdx.Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT) || com.badlogic.gdx.Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT))
        val shift = com.badlogic.gdx.Gdx.input != null &&
            (com.badlogic.gdx.Gdx.input.isKeyPressed(Input.Keys.SHIFT_LEFT) || com.badlogic.gdx.Gdx.input.isKeyPressed(Input.Keys.SHIFT_RIGHT))
        val alt = com.badlogic.gdx.Gdx.input != null &&
            (com.badlogic.gdx.Gdx.input.isKeyPressed(Input.Keys.ALT_LEFT) || com.badlogic.gdx.Gdx.input.isKeyPressed(Input.Keys.ALT_RIGHT))
        val isQuickSave = bindings.matches(KeyBindAction.QUICK_SAVE, keycode, ctrl, shift, alt)
        val isQuickLoad = bindings.matches(KeyBindAction.QUICK_LOAD, keycode, ctrl, shift, alt)
        if (!isQuickSave && !isQuickLoad) return false
        if (!allowed || screen.effectiveTouchControls || screen.launchCoordinator.loading || screen.paused ||
            game.commandConsoleOpen || game.inMatchSettingsOpen || game.messageStreamState.historyOpen ||
            game.settlementOverlay.blocksBattlefieldInput || screen.stage.keyboardFocus is TextField) return false
        guarded { if (isQuickSave) write(MatchSaveRepository.QUICK) else load(saves().latest()) }
        return true
    }

    private fun hit(x: Int, y: Int): SlotTarget? {
        val p = screen.stage.screenToStageCoordinates(Vector2(x.toFloat(), y.toFloat()))
        return painter.hit(p)
    }

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!open) return false
        if (down == null && button == Input.Buttons.LEFT) down = pointer to hit(screenX, screenY)
        return true
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!open) return false
        val press = down
        if (press?.first == pointer) {
            down = null
            val target = press.second
            if (target != null && target == hit(screenX, screenY)) activate(target)
        }
        return true
    }

    override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (down?.first == pointer) down = null
        return open
    }
    override fun keyTyped(character: Char) = open
    override fun keyUp(keycode: Int) = open
    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int) = open
    override fun scrolled(amountX: Float, amountY: Float) = open
    override fun mouseMoved(screenX: Int, screenY: Int) = open
}
