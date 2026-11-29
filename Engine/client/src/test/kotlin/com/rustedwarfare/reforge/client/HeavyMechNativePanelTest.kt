package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*

class HeavyMechNativePanelTest {
    @Test fun the_real_native_panel_supports_paid_factory_upgrade_and_the_third_product_on_release_and_cancel() {
        val fixtures = Path.of(checkNotNull(System.getProperty("public.fixtures.dir")))
        val root = fixtures.resolve("heavy-mech-production/json")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root.resolve("production-package"))).value
        val scene = contentPackScenario(root, ContentPackChoice(pack, "builder"))
        SandboxSession(scene).use { session ->
            val hud = HeadlessHudActionHarness({ session })
            session.select(Position(190.0, 150.0))
            assertIs<ActionResult.Accepted>(session.build("mechFactory", Position(270.0, 150.0)))
            repeat(1201) { session.tick() }
            session.select(Position(270.0, 150.0))
            assertEquals(listOf("builder", "mechGun"), session.productionActions.map { it.typeId })
            hud.fireKey("upgrade:upgrade_t2", InputEvent.Type.touchDown)
            assertEquals(15000L, session.observation.balance)
            hud.fireKey("upgrade:upgrade_t2", InputEvent.Type.touchUp)
            assertEquals(11000L, session.observation.balance)
            hud.clickKey("upgrade:upgrade_t2", Input.Buttons.RIGHT)
            assertEquals(15000L, session.observation.balance)
            hud.clickKey("upgrade:upgrade_t2", Input.Buttons.LEFT)
            repeat(2600) { session.tick() }
            assertEquals(listOf("builder", "mechGun", "mechHeavyMissile"), session.productionActions.map { it.typeId })
            val hudKeys = HudActionProjection.projectActionList(session, null, false, false, false, null, false).exclusiveKeys
            assertTrue(hudKeys.map { it.id }.containsAll(listOf("produce:builder", "produce:mechGun", "produce:mechHeavyMissile")))
            hud.fireKey("produce:mechHeavyMissile", InputEvent.Type.touchDown)
            assertEquals(11000L, session.observation.balance)
            hud.fireKey("produce:mechHeavyMissile", InputEvent.Type.touchUp)
            assertEquals(2500L, session.observation.balance)
            assertEquals(listOf("mechHeavyMissile"), session.observation.factoryQueues.single().items.map { it.typeId })
            hud.fireKey("produce:mechHeavyMissile", InputEvent.Type.touchDown, button = Input.Buttons.RIGHT)
            assertEquals(2500L, session.observation.balance)
            hud.fireKey("produce:mechHeavyMissile", InputEvent.Type.touchUp, button = Input.Buttons.RIGHT)
            assertEquals(11000L, session.observation.balance)
            assertTrue(session.observation.factoryQueues.single().items.isEmpty())
        }
    }
}
