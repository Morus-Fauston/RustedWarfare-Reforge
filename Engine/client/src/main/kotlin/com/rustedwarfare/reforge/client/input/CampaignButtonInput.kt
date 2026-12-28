package com.rustedwarfare.reforge.client.input

import com.badlogic.gdx.Input
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.Position

/** Hit-test exactly the latest rendered geometry. A press never owns a drag. */
internal class CampaignButtonInput {
    private data class Hit(val id: String, val bounds: Rectangle, val collapsed: Boolean)

    private val hits = ArrayList<Hit>()
    private var owner: SandboxSession? = null
    private var world: String? = null
    private var press: Hit? = null
    private var expandedId: String? = null

    fun beginFrame(session: SandboxSession?) {
        hits.clear()
        if (session !== owner || world != session?.activeWorldId) {
            cancel()
            expandedId = null
        }
        owner = session
        world = session?.activeWorldId
    }

    fun place(id: String, bounds: Rectangle, collapsed: Boolean) {
        if (owner != null) hits.add(Hit(id, Rectangle(bounds), collapsed))
    }

    fun expanded(id: String): Boolean = expandedId == id

    fun cancel() { press = null }

    fun down(session: SandboxSession, ui: Position): Boolean {
        if (session !== owner || world != session.activeWorldId) return false
        press = hits.firstOrNull { it.bounds.contains(ui.x.toFloat(), ui.y.toFloat()) }
        if (press == null) expandedId = null
        return press != null
    }

    fun release(session: SandboxSession, ui: Position): Boolean {
        val hit = press ?: return false
        cancel()
        if (session !== owner || world != session.activeWorldId) return true
        if (hits.none { it.id == hit.id && it.bounds.contains(ui.x.toFloat(), ui.y.toFloat()) }) return true
        if (hit.collapsed) expandedId = hit.id else activate(session, hit.id)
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
        session.clickCampaignButton(id)
    }
}
