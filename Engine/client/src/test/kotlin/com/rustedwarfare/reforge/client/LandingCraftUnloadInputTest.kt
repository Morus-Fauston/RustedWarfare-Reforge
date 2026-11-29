package com.rustedwarfare.reforge.client

import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*

class LandingCraftUnloadInputTest {
    @Test fun an_unload_press_cannot_turn_into_cancel_or_target_another_carrier_on_release() {
        val base = LandingCraftSandboxScene.load().scenario
        val input = base.copy(units = listOf(
            UnitSpawn("a", "p1", "builder", Position(360.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(375.0, 150.0), 90.0),
            UnitSpawn("other", "p1", "hovercraft", Position(270.0, 250.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("a" to 8L, "craft" to 9L, "other" to 10L), 11L))
        SandboxSession(input).use { session ->
            val hud = HeadlessHudActionHarness({ session })
            session.select(Position(360.0, 150.0))
            assertIs<ActionResult.Accepted>(session.command(Position(375.0, 150.0)))
            session.select(Position(375.0, 150.0))
            fun unloading() = session.observation.units.single { it.unitId == "craft" }.transport!!.unloading
            hud.fireKey("transport-unload", InputEvent.Type.touchUp)
            assertFalse(unloading())
            hud.fireKey("transport-unload", InputEvent.Type.touchDown)
            assertFalse(unloading())
            hud.fireKey("transport-unload", InputEvent.Type.touchUp)
            assertTrue(unloading())
            hud.fireKey("transport-cancel-unload", InputEvent.Type.touchDown)
            session.select(Position(270.0, 250.0))
            hud.fireKey("transport-cancel-unload", InputEvent.Type.touchUp)
            assertTrue(unloading())
            session.select(Position(375.0, 150.0))
            hud.fireKey("transport-cancel-unload", InputEvent.Type.touchDown)
            assertIs<ActionResult.Accepted>(session.unload(false))
            hud.fireKey("transport-cancel-unload", InputEvent.Type.touchUp)
            assertFalse(unloading())
            hud.fireKey("transport-unload", InputEvent.Type.touchDown)
            hud.cancel()
            hud.fireKey("transport-unload", InputEvent.Type.touchUp)
            assertFalse(unloading())
        }
    }
}
