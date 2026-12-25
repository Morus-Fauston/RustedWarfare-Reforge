package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.assets.UiFontSet
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.assets.UiThemeProvider
import com.rustedwarfare.reforge.client.audio.UiSoundSink
import com.rustedwarfare.reforge.client.hud.DrawnAction

/**
 * Collapsible advanced local path import drawer (`ENG-P041-006`) shared by both modes of
 * [TestAndSandboxScreen] so bare `.map`/`.tmx`/`.json` path inputs stay hidden by default
 * until explicitly expanded by the user.
 */
internal class TestAndSandboxPathImportBar(
    skin: Skin,
    themeProvider: UiThemeProvider,
    fontsProvider: () -> UiFontSet?,
    fallbackFontProvider: () -> BitmapFont,
    soundSink: UiSoundSink,
    private val onToggleChanged: () -> Unit,
    onLoadPath: () -> Unit,
) {
    var expanded: Boolean = false
        private set

    val toggleButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = {
            val base = UiStrings.get("advanced.pathImportToggle")
            if (expanded) "$base ▲" else "$base ▼"
        },
        variant = OutGameButton.Variant.SECONDARY,
        soundSink = soundSink,
        onClick = { setExpanded(!expanded) },
    )

    val freeTmxPathInput = OutGameTextInput(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        placeholderKey = "lobby.tmxPathPlaceholder",
        onEnterPressed = onLoadPath,
    )

    val sceneJsonPathInput = OutGameTextInput(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        placeholderKey = "sandbox.jsonPathPlaceholder",
        onEnterPressed = onLoadPath,
    )

    val loadPathButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("common.load") },
        variant = OutGameButton.Variant.SECONDARY,
        soundSink = soundSink,
        clickSound = null,
        onClick = onLoadPath,
    )

    fun attachTo(parent: Group) {
        parent.addActor(toggleButton)
        parent.addActor(freeTmxPathInput)
        parent.addActor(sceneJsonPathInput)
        parent.addActor(loadPathButton)
    }

    fun setExpanded(next: Boolean) {
        if (expanded == next) return
        expanded = next
        onToggleChanged()
    }

    fun syncState(isFree: Boolean, development: Boolean, editable: Boolean) {
        val showInputs = expanded && (isFree || development)
        toggleButton.isVisible = isFree || development
        toggleButton.enabled = editable
        freeTmxPathInput.isVisible = showInputs && isFree
        sceneJsonPathInput.isVisible = showInputs && !isFree && development
        loadPathButton.isVisible = showInputs
        freeTmxPathInput.enabled = editable && showInputs && isFree
        sceneJsonPathInput.enabled = editable && showInputs && !isFree && development
        loadPathButton.enabled = editable && showInputs
    }

    /** Lays out the toggle strip and optional input row starting at [bottomY]; returns the top Y above this bar. */
    fun layout(x: Float, bottomY: Float, width: Float): Float {
        val toggleH = 26f
        val inputRowH = 30f
        val gap = 6f
        return if (expanded) {
            val loadBtnW = 64f
            freeTmxPathInput.setBounds(x, bottomY, width - loadBtnW - 8f, inputRowH)
            sceneJsonPathInput.setBounds(x, bottomY, width - loadBtnW - 8f, inputRowH)
            loadPathButton.setBounds(x + width - loadBtnW, bottomY, loadBtnW, inputRowH)
            val toggleY = bottomY + inputRowH + gap
            toggleButton.setBounds(x, toggleY, width, toggleH)
            toggleY + toggleH
        } else {
            toggleButton.setBounds(x, bottomY, width, toggleH)
            bottomY + toggleH
        }
    }

    fun collectDrawnActions(isFree: Boolean, out: MutableList<DrawnAction>) {
        if (toggleButton.isVisible) {
            out += DrawnAction("sandbox-advanced-path-toggle", toggleButton, toggleButton.labelProvider(), enabled = toggleButton.enabled)
        }
        if (!expanded) return
        if (isFree) {
            out += DrawnAction("sandbox-tmx-input", freeTmxPathInput, freeTmxPathInput.text, enabled = freeTmxPathInput.enabled)
            out += DrawnAction("sandbox-tmx-load", loadPathButton, UiStrings.get("common.load"), enabled = loadPathButton.enabled)
        } else {
            out += DrawnAction("sandbox-json-input", sceneJsonPathInput, sceneJsonPathInput.text, enabled = sceneJsonPathInput.enabled)
            out += DrawnAction("sandbox-json-load", loadPathButton, UiStrings.get("common.load"), enabled = loadPathButton.enabled)
        }
    }
}
