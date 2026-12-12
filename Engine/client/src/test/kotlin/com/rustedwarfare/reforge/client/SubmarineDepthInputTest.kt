package com.rustedwarfare.reforge.client

import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*
import com.rustedwarfare.reforge.client.session.*

class SubmarineDepthInputTest {
    @Test fun native_depth_button_requires_an_owned_release_and_cancels_when_selection_or_available_intent_changes() {
        val base = NavalSandboxScene.load("json", "attackSubmarine").scenario
        val scene = base.copy(units = listOf(
            UnitSpawn("s1", "p1", "attackSubmarine", Position(450.0, 250.0), 90.0),
            UnitSpawn("s2", "p1", "attackSubmarine", Position(550.0, 250.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("s1" to 8L, "s2" to 9L), 10L))
        SandboxSession(scene).use { session ->
            val hud = HeadlessHudActionHarness({ session })
            repeat(200) { session.tick() }
            session.select(Position(450.0, 250.0))
            fun intent(id: String = "s1") = session.observation.units.single { it.unitId == id }.submarine!!.surfaceIntent
            assertEquals(false, intent())
            hud.fireKey("submarine-surface", InputEvent.Type.touchDown)
            assertEquals(false, intent())
            hud.fireKey("submarine-surface", InputEvent.Type.touchUp)
            assertEquals(true, intent())
            repeat(200) { session.tick() }
            hud.fireKey("submarine-dive", InputEvent.Type.touchUp)
            assertEquals(true, intent(), "Unowned release does not toggle intent")
            hud.fireKey("submarine-dive", InputEvent.Type.touchDown)
            session.select(Position(550.0, 250.0))
            hud.fireKey("submarine-dive", InputEvent.Type.touchUp)
            assertEquals(false, intent("s2"))
            session.select(Position(450.0, 250.0))
            hud.fireKey("submarine-dive", InputEvent.Type.touchDown)
            assertIs<ActionResult.Accepted>(session.submarineDepth(false))
            hud.fireKey("submarine-dive", InputEvent.Type.touchUp)
            assertEquals(false, intent(), "A stale Dive release cannot become a new Surface")
            repeat(200) { session.tick() }
            hud.fireKey("submarine-surface", InputEvent.Type.touchDown)
            hud.cancel()
            hud.fireKey("submarine-surface", InputEvent.Type.touchUp)
            assertEquals(false, intent())
        }
    }
}
