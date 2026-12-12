package com.rustedwarfare.reforge.client

import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*
import com.rustedwarfare.reforge.client.session.*

class AfterburnInputTest {
    @Test fun an_owned_release_queues_once_and_stale_selection_disabled_and_inactive_presses_do_nothing() {
        val base = AaBeamSandboxScene.load().scenario
        val scene = base.copy(units = listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(300.0, 300.0), 90.0),
            UnitSpawn("other", "p1", "aaBeamGunship", Position(500.0, 300.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("aa" to 8L, "other" to 9L), 10L))
        SandboxSession(scene).use { session ->
            var active = true
            val hud = HeadlessHudActionHarness({ session }, activeProvider = { active })
            val actionId = "unit-action:afterBurn"
            fun queued() = session.actionMenu.unitActions.single().queued
            session.select(Position(300.0, 300.0))
            hud.fireKey(actionId, InputEvent.Type.touchUp)
            assertFalse(queued())
            hud.fireKey(actionId, InputEvent.Type.touchDown)
            session.select(Position(500.0, 300.0)); session.select(Position(300.0, 300.0))
            hud.fireKey(actionId, InputEvent.Type.touchUp)
            assertFalse(queued())
            hud.fireKey(actionId, InputEvent.Type.touchDown); active = false; hud.fireKey(actionId, InputEvent.Type.touchUp)
            assertFalse(queued())
            active = true
            hud.fireKey(actionId, InputEvent.Type.touchDown)
            assertTrue(hud.isPressed(actionId))
            assertFalse(queued())
            hud.fireKey(actionId, InputEvent.Type.touchUp)
            assertTrue(queued())
            val before = session.observation
            hud.fireKey(actionId, InputEvent.Type.touchUp)
            assertSame(before, session.observation)
            hud.clickKey(actionId)
            assertSame(before, session.observation, "Already queued action cannot queue a duplicate order")
            session.tick()
            assertEquals("aaBeamGunship_afterburn", session.observation.units.single { it.unitId == "aa" }.typeId)
            assertFalse(session.actionMenu.unitActions.first().available)
            val coolingObs = session.observation
            hud.clickKey(actionId)
            assertSame(coolingObs, session.observation, "Cooling down action only flashes HUD without submitting")
        }
    }
}
