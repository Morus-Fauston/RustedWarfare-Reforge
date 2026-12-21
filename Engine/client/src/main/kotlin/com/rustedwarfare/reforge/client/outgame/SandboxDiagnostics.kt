package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*

internal class SandboxDiagnostics(
    skin: Skin, theme: UiThemeProvider, fonts: () -> UiFontSet?, fallback: () -> BitmapFont, sound: UiSoundSink,
    run: (Boolean) -> Unit, replay: (Boolean) -> Unit, pick: () -> Unit,
) {
    private val actions = linkedMapOf<String, OutGameButton>()

    init {
        fun add(id: String, label: String, perform: () -> Unit) {
            actions[id] = OutGameButton(skin, theme, fonts, fallback, { UiStrings.get(label) },
                variant = OutGameButton.Variant.SECONDARY, soundSink = sound, clickSound = ClientUiSoundCue.UI_MODAL_OPEN,
                onClick = {
                    val stage = actions[id]?.stage
                    UnifiedDropdown.closeAllOpenDropdowns(stage)
                    stage?.unfocusAll()
                    perform()
                })
        }
        add("replay-import-file", "import.button", pick)
        add("replay-latest", "replay.latest") { replay(false) }
        add("replay-export", "replay.export") { replay(true) }
        add("benchmark", "bench.run") { run(false) }
        add("benchmark-shore", "bench.shore") { run(true) }
    }

    fun attach(panel: Group) = actions.values.forEach(panel::addActor)
    fun enable(enabled: Boolean) = actions.values.forEach { it.enabled = enabled }
    fun visibility(visible: Boolean, original: Boolean) {
        actions.values.forEach { it.isVisible = visible }
        actions.getValue("benchmark-shore").isVisible = original
    }

    fun collect(out: MutableList<DrawnAction>) {
        actions.forEach { (id, button) ->
            if (button.isVisible) out += DrawnAction(id, button, button.labelProvider(), enabled = button.enabled)
        }
    }

    fun layout(x: Float, y: Float, half: Float, h: Float): Float {
        val right = x + half + 8f
        val replay = y + h + 8f
        val bench = replay + h + 8f
        val shore = actions.getValue("benchmark-shore")
        actions.getValue("replay-import-file").setBounds(right, y, half, h)
        actions.getValue("replay-latest").setBounds(x, replay, half, h)
        actions.getValue("replay-export").setBounds(right, replay, half, h)
        actions.getValue("benchmark").setBounds(x, bench, if (shore.isVisible) half else 2 * half + 8f, h)
        shore.setBounds(right, bench, half, h)
        return bench + h + 12f
    }
}
