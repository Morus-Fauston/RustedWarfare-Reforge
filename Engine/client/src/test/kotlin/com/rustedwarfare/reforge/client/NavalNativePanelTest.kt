package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*
import com.rustedwarfare.reforge.client.session.*

class NavalNativePanelTest {
    @Test fun builder_sea_factory_press_and_release_selects_legal_water_construction() {
        for (format in listOf("ini", "json", "hjson")) SandboxSession(NavalSandboxScene.load(format).scenario).use { session ->
            session.select(Position(390.0, 150.0))
            val action = session.actionMenu.construction.single()
            assertEquals("seaFactory", action.typeId)
            var chosen: String? = null
            val hud = HeadlessHudActionHarness({ session }, onExclusiveOverride = { key, _ ->
                if (key.id.startsWith("choose-construction:")) chosen = key.id.substringAfter(':')
            })
            val actionId = "choose-construction:${action.typeId}"
            hud.fireKey(actionId, InputEvent.Type.touchDown)
            assertNull(chosen)
            assertEquals(12000L, session.observation.balance)
            hud.fireKey(actionId, InputEvent.Type.touchUp)
            assertEquals("seaFactory", chosen)
            assertIs<ActionResult.Accepted>(session.build(assertNotNull(chosen), Position(450.0, 150.0)))
            session.tick()
            assertEquals(11000L, session.observation.balance)
            assertEquals(listOf("seaFactory"), session.observation.units.filter { it.typeId == "seaFactory" }.map { it.typeId })
        }
    }

    @Test fun naval_cards_have_their_real_names_and_actor_release_buys_or_cancels_the_correct_work() {
        val base = NavalSandboxScene.load().scenario
        SandboxSession(base).use { session ->
            session.select(Position(390.0, 150.0))
            assertEquals("Sea factory", session.constructionActions.single().title)
        }
        for (tier in listOf("seaFactory", "seaFactoryT2")) {
            val input = base.copy(units = listOf(UnitSpawn("factory", "p1", tier, Position(450.0, 150.0), 0.0)),
                combatContract = CombatContract(12345, -1, mapOf("factory" to 8L), 9L))
            SandboxSession(input).use { session ->
                val hud = HeadlessHudActionHarness({ session })
                session.select(Position(450.0, 150.0))
                if (tier == "seaFactory") {
                    assertEquals(listOf("attackSubmarine"), session.productionActions.map { it.typeId })
                    val upgrade = session.actionMenu.upgrades.single()
                    assertEquals("Sea factory T2", upgrade.title)
                    assertEquals(2000L, upgrade.profile.price)
                    assertEquals(UpgradePresentationKind.FACTORY, upgrade.kind)
                    hud.fireKey("upgrade:upgrade_t2", InputEvent.Type.touchDown); assertEquals(12000L, session.observation.balance)
                    hud.fireKey("upgrade:upgrade_t2", InputEvent.Type.touchUp); assertEquals(10000L, session.observation.balance)
                    hud.fireKey("upgrade:upgrade_t2", InputEvent.Type.touchDown, Input.Buttons.RIGHT); assertEquals(10000L, session.observation.balance)
                    hud.fireKey("upgrade:upgrade_t2", InputEvent.Type.touchUp, Input.Buttons.RIGHT); assertEquals(12000L, session.observation.balance)
                    assertTrue(session.observation.upgradeQueues.single().items.isEmpty())
                } else {
                    assertEquals(listOf("heavyBattleship", "attackSubmarine"), session.productionActions.map { it.typeId })
                    val product = session.productionActions.single { it.typeId == "heavyBattleship" }
                    assertEquals("heavyBattleship", product.typeId)
                    assertEquals("Heavy battleship", product.title)
                    assertEquals(6000L, product.price)
                    hud.fireKey("produce:heavyBattleship", InputEvent.Type.touchDown); assertEquals(12000L, session.observation.balance)
                    hud.fireKey("produce:heavyBattleship", InputEvent.Type.touchUp); assertEquals(6000L, session.observation.balance)
                    assertEquals(listOf("heavyBattleship"), session.observation.factoryQueues.single().items.map { it.typeId })
                    hud.fireKey("produce:heavyBattleship", InputEvent.Type.touchDown, Input.Buttons.RIGHT); assertEquals(6000L, session.observation.balance)
                    hud.fireKey("produce:heavyBattleship", InputEvent.Type.touchUp, Input.Buttons.RIGHT); assertEquals(12000L, session.observation.balance)
                    assertTrue(session.observation.factoryQueues.single().items.isEmpty())
                }
            }
        }
    }
}
