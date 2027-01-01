package com.rustedwarfare.reforge.client

import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputProcessor

/** Draw notices too, but only a modal owns input. A partial input adapter cannot leak
 * unhandled events to a lower layer, including releases after a change of owner. */
internal class TopModalOverlayStack(private val screen: BootstrapScreen) : InputAdapter() {
    private class Layer(val handler: InputProcessor, val visible: () -> Boolean, val paint: () -> Unit)

    private val layers = with(screen) {
        arrayOf(
            Layer(saveControls, { saveControls.open }, saveControls::draw),
            Layer(replayControls, { replayControls.open }, replayControls::draw),
            Layer(encyclopedia, { encyclopedia.active }, encyclopedia::draw),
            Layer(benchmark.overlay, { benchmark.overlay.open || benchmark.active != null }, benchmark.overlay::draw),
            Layer(imports.modal, { imports.modal.active }, imports::draw),
            Layer(safeRecovery, { safeRecovery.active }, safeRecovery::draw),
        )
    }
    private val presses = arrayOfNulls<InputProcessor>(32)
    private var last: InputProcessor? = null

    private fun top(): InputProcessor? {
        for (index in layers.lastIndex downTo 0) {
            val layer = layers[index]
            if (layer.visible()) return layer.handler
        }
        return null
    }

    fun sync() {
        val active = top()
        if (last === active) return
        last = active
        for (pointer in presses.indices) {
            val owner = presses[pointer] ?: continue
            if (owner !== active) {
                presses[pointer] = null
                owner.touchCancelled(0, 0, pointer, 0)
            }
        }
        if (active !== screen.encyclopedia) screen.encyclopedia.focus(false)
        if (active !== screen.replayControls) screen.replayControls.menu?.renameDialog?.editing = false
        if (active != null) {
            screen.cancelInput()
            screen.inGameScreen.renderPipeline.campaignButtons.cancelPointer()
        }
        screen.textFocus.sync()
    }

    fun draw() {
        sync()
        for (layer in layers) layer.paint()
    }

    private inline fun route(event: InputProcessor.() -> Unit): Boolean {
        val target = top() ?: return false
        target.event()
        sync()
        return true
    }

    override fun keyDown(keycode: Int) = route { keyDown(keycode) } || screen.saveControls.keyDown(keycode)
    override fun keyUp(keycode: Int) = route { keyUp(keycode) }
    override fun keyTyped(character: Char) = route { keyTyped(character) }
    override fun scrolled(amountX: Float, amountY: Float) = route { scrolled(amountX, amountY) }
    private fun point(x: Int, y: Int, pressed: Boolean): Boolean {
        screen.inGameScreen.renderPipeline.campaignButtons.pointer(screen, x, y, pressed)
        return false
    }
    override fun mouseMoved(screenX: Int, screenY: Int) =
        route { mouseMoved(screenX, screenY) } || point(screenX, screenY, false)
    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int) = route {
        if (presses.getOrNull(pointer) === this) touchDragged(screenX, screenY, pointer)
    } || (pointer == 0 && point(screenX, screenY, false))

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int) = route {
        if (pointer in presses.indices) presses[pointer] = this
        touchDown(screenX, screenY, pointer, button)
    } || (pointer == 0 && point(screenX, screenY, button == 0))

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int) = route {
        if (presses.getOrNull(pointer) === this) {
            presses[pointer] = null
            touchUp(screenX, screenY, pointer, button)
        }
    } || (pointer == 0 && point(screenX, screenY, false))

    override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int) = route {
        if (pointer in presses.indices) presses[pointer] = null
        touchCancelled(screenX, screenY, pointer, button)
    } || (pointer == 0 && point(screenX, screenY, false))
}
