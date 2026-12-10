package com.rustedwarfare.reforge.client

import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*
import com.rustedwarfare.reforge.client.session.*

class AmphibiousFlightInputTest {
    @Test fun available_intent_requires_its_own_press_and_release_and_disabled_or_stale_presses_do_nothing() {
        val base = AmphibiousSandboxScene.load().scenario
        val scene = base.copy(units = listOf(
            UnitSpawn("wet", "p1", "amphibiousJet", Position(500.0, 300.0), 90.0),
            UnitSpawn("dry", "p1", "amphibiousJet", Position(300.0, 300.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("wet" to 8L, "dry" to 9L), 10L))
        SandboxSession(scene).use { session ->
            val hud = HeadlessHudActionHarness({ session })
            fun intent(id: String = "wet") = session.observation.units.single { it.unitId == id }.amphibiousJet!!.flyingIntent
            session.select(Position(500.0, 300.0))
            hud.fireKey("amphibious-dive", InputEvent.Type.touchUp)
            assertEquals(true, intent())
            hud.fireKey("amphibious-dive", InputEvent.Type.touchDown)
            assertEquals(true, intent())
            hud.fireKey("amphibious-dive", InputEvent.Type.touchUp)
            assertEquals(false, intent(), "Owned Dive release changes only the requested intent")
            hud.fireKey("amphibious-fly", InputEvent.Type.touchDown)
            assertIs<ActionResult.Accepted>(session.amphibiousFlight(true))
            hud.fireKey("amphibious-fly", InputEvent.Type.touchUp)
            assertEquals(true, intent(), "Stale Fly release must not become a Dive")
            hud.fireKey("amphibious-dive", InputEvent.Type.touchDown)
            session.select(Position(300.0, 300.0))
            hud.fireKey("amphibious-dive", InputEvent.Type.touchUp)
            assertEquals(true, intent("dry"))
            hud.clickKey("amphibious-dive")
            assertEquals(true, intent("dry"), "Dive on land is disabled and must not change intent")
            session.select(Position(500.0, 300.0))
            hud.fireKey("amphibious-dive", InputEvent.Type.touchDown)
            hud.cancel()
            hud.fireKey("amphibious-dive", InputEvent.Type.touchUp)
            assertEquals(true, intent())
        }
    }
}
