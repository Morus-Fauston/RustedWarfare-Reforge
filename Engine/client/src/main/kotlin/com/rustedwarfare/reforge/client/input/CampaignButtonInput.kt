package com.rustedwarfare.reforge.client.input

import com.badlogic.gdx.Input
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.Position

/** Hit-test exactly the latest rendered geometry. A press never owns a drag. */
internal class CampaignButtonInput {
    private class Hit {
        var id = ""
        val bounds = Rectangle()
        var collapsed = false
    }

    var onAccepted: (() -> Unit)? = null
    private val hits = ArrayList<Hit>()
    private var owner: SandboxSession? = null
    private var world: String? = null
    private var used = 0
    // Only immutable identity and the press-time compact state outlive a frame.
    private var pressedId: String? = null
    private var pressedCompact = false
    private var expandedId: String? = null

    fun beginFrame(session: SandboxSession?) {
        used = 0
        if (session !== owner || world != session?.activeWorldId) {
            cancel()
            expandedId = null
        }
        owner = session
        world = session?.activeWorldId
    }

    fun place(id: String, bounds: Rectangle, collapsed: Boolean) {
        if (owner == null) return
        if (hits.size == used) hits.add(Hit())
        val hit = hits[used++]
        hit.id = id
        hit.bounds.set(bounds)
        hit.collapsed = collapsed
    }

    fun expanded(id: String): Boolean = expandedId == id

    fun cancel() { pressedId = null }

    fun down(session: SandboxSession, ui: Position): Boolean {
        if (session !== owner || world != session.activeWorldId) return false
        for (i in 0 until used) {
            val hit = hits[i]
            if (!hit.bounds.contains(ui.x.toFloat(), ui.y.toFloat())) continue
            pressedId = hit.id
            pressedCompact = hit.collapsed
            return true
        }
        cancel()
        expandedId = null
        return false
    }

    fun release(session: SandboxSession, ui: Position): Boolean {
        val id = pressedId ?: return false
        cancel()
        if (session !== owner || world != session.activeWorldId) return true
        for (i in 0 until used) {
            val hit = hits[i]
            if (hit.id == id && hit.bounds.contains(ui.x.toFloat(), ui.y.toFloat())) {
                if (pressedCompact) expandedId = id else activate(session, id)
                break
            }
        }
        return true
    }

    fun key(session: SandboxSession, code: Int): Boolean {
        if (owner !== session || world != session.activeWorldId || session.isAllAiSpectator) return false
        val button = session.observation.buttons.firstOrNull { button ->
            button.hotkey != null && Input.Keys.toString(code)?.equals(button.hotkey, ignoreCase = true) == true
        } ?: return false
        activate(session, button.id)
        return true
    }

    private fun activate(session: SandboxSession, id: String) {
        if (session.isAllAiSpectator || session.isPostMatchFullMapReplay || !session.isOpen) return
        val button = session.observation.buttons.firstOrNull { it.id == id } ?: return
        if (!button.enabled || button.cooldownUntilStep > session.nextStep) return
        if (session.clickCampaignButton(id) is ActionResult.Accepted) onAccepted?.invoke()
    }
}
