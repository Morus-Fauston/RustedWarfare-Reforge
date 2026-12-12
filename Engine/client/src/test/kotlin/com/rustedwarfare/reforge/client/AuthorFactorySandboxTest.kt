package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.*

class AuthorFactorySandboxTest {
    private val fixtures: Path get() = System.getProperty("public.fixtures.dir")?.let(Path::of)
        ?: Path.of("../../SimulationTest/public/inputs")

    private fun load(format: String): LoadedSandbox {
        val root = fixtures.resolve("author-production/$format")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root.resolve("package"))).value
        return SandboxLoader().use { loader ->
            loader.requestPack(root, ContentPackChoice(pack, "spfactory"))
            val deadline = System.nanoTime() + 30_000_000_000L
            while (System.nanoTime() < deadline) {
                loader.pollPrepared()?.let { return@use it.getOrThrow() }
                Thread.sleep(5)
            }
            error("Author factory normal content choice did not load")
        }
    }

    @Test fun normal_content_choice_produces_two_products_and_right_release_cancels_the_requested_product() {
        for (format in listOf("ini", "json", "hjson")) SandboxSession(load(format).scenario).use { session ->
            val hud = HeadlessHudActionHarness({ session })
            session.select(Position(110.0, 210.0))
            assertEquals("a", session.selectedId)
            assertEquals(listOf("builder", "c_tank"), session.productionActions.map { it.typeId })
            press(hud, "produce:builder", true); assertEquals(3000L, session.observation.balance)
            press(hud, "produce:builder", false); assertEquals(2500L, session.observation.balance)
            press(hud, "produce:c_tank", true); press(hud, "produce:c_tank", false)
            assertEquals(2150L, session.observation.balance)
            assertEquals(listOf("builder", "c_tank"), session.selectedFactoryQueue!!.items.map { it.typeId })
            press(hud, "produce:c_tank", true, Input.Buttons.RIGHT); assertEquals(2150L, session.observation.balance)
            press(hud, "produce:c_tank", false, Input.Buttons.RIGHT); assertEquals(2500L, session.observation.balance)
            assertEquals(listOf("builder"), session.selectedFactoryQueue!!.items.map { it.typeId })
            press(hud, "produce:c_tank", true); press(hud, "produce:c_tank", false)
            repeat(1100) { session.tick() }
            assertEquals(listOf("builder", "c_tank"), session.observation.units
                .filter { it.unitId.startsWith("produced:") }.map { it.typeId }.sorted())
            assertEquals(2150L, session.observation.balance)
            assertTrue(session.selectedFactoryQueue!!.items.isEmpty())
        }
    }

    @Test fun a_stale_factory_card_cannot_buy_after_selection_changes_to_an_enemy() {
        SandboxSession(load("json").scenario).use { session ->
            val hud = HeadlessHudActionHarness({ session })
            session.select(Position(110.0, 210.0))
            press(hud, "produce:c_tank", true)
            session.select(Position(350.0, 210.0))
            assertTrue(session.productionActions.isEmpty())
            press(hud, "produce:c_tank", false)
            assertEquals(3000L, session.observation.balance)
            assertTrue(session.observation.factoryQueues.all { it.items.isEmpty() })
        }
    }

    @Test fun a_content_only_seventh_long_named_product_buys_cancels_and_finishes_without_an_action_table_entry() {
        val type = "sp_tank_7_with_long_name"
        SandboxSession(load("extended").scenario).use { session ->
            val hud = HeadlessHudActionHarness({ session })
            val actionId = "produce:$type"
            session.select(Position(110.0, 210.0))
            assertEquals(7, session.productionActions.size)
            assertEquals(type, session.productionActions.last().typeId)
            assertEquals(type, session.productionActions.last().title)
            press(hud, actionId, true); press(hud, actionId, false)
            assertEquals(2650L, session.observation.balance)
            assertEquals(1, session.productionActions.last().count)
            press(hud, actionId, true, Input.Buttons.RIGHT); press(hud, actionId, false, Input.Buttons.RIGHT)
            assertEquals(3000L, session.observation.balance)
            assertEquals(0, session.productionActions.last().count)
            press(hud, actionId, true); press(hud, actionId, false)
            repeat(600) { session.tick() }
            assertEquals(type, session.observation.units.single { it.unitId.startsWith("produced:") }.typeId)
            assertEquals(2650L, session.observation.balance)
            assertTrue(session.selectedFactoryQueue!!.items.isEmpty())
        }
    }

    private fun press(hud: HeadlessHudActionHarness, actionId: String, down: Boolean, button: Int = Input.Buttons.LEFT) =
        hud.fireKey(actionId, if (down) InputEvent.Type.touchDown else InputEvent.Type.touchUp, button = button)
}
