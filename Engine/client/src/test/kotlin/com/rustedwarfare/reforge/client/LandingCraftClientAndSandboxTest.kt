package com.rustedwarfare.reforge.client

import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

class LandingCraftClientAndSandboxTest {
    // Merged from LandingCraftCommandTest
    @Test fun a_passenger_command_on_a_friendly_carrier_boards_and_clears_the_existing_selection() {
        val base = LandingCraftSandboxScene.load().scenario
        val input = base.copy(units = listOf(
            UnitSpawn("worker", "p1", "builder", Position(380.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(395.0, 150.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("worker" to 8L, "craft" to 9L), 10L))
        val records = mutableListOf<Pair<String, Map<String, Any?>>>()
        SandboxSession(input, ClientEvidence { kind, fields -> records += kind to fields }).use { session ->
            session.select(Position(380.0, 150.0))
            assertEquals("worker", session.selectedId)
            assertIs<ActionResult.Accepted>(session.command(Position(395.0, 150.0)))
            assertNull(session.selectedId)
            assertTrue(session.observation.units.none { it.unitId == "worker" })
            session.select(Position(395.0, 150.0))
            assertTrue(assertNotNull(session.selectedUnitInfo).contains("Cargo 1 / 4"))
            assertTrue(records.any { it.first == "action" && it.second["type"] == "LoadAction" &&
                it.second["targetUnitId"] == "craft" && it.second["direction"] == "INTO" })
        }
    }

    @Test fun a_carrier_command_on_a_friendly_passenger_uses_load_up() {
        val base = LandingCraftSandboxScene.load().scenario
        val input = base.copy(units = listOf(
            UnitSpawn("worker", "p1", "builder", Position(360.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(390.0, 150.0), 270.0)),
            combatContract = CombatContract(12345, -1, mapOf("worker" to 8L, "craft" to 9L), 10L))
        SandboxSession(input).use { session ->
            session.select(Position(390.0, 150.0))
            assertIs<ActionResult.Accepted>(session.command(Position(360.0, 150.0)))
            repeat(200) { session.tick() }
            assertTrue(session.observation.units.none { it.unitId == "worker" })
            assertEquals(listOf("worker"), session.observation.units.single { it.unitId == "craft" }.transport!!.passengerIds)
        }
    }

    // Merged from LandingCraftEvidenceTest
    @Test fun the_player_evidence_keeps_manifest_capacity_timer_and_exit_reference_without_reintroducing_hidden_cargo() {
        val base = LandingCraftSandboxScene.load().scenario
        val input = base.copy(units = listOf(
            UnitSpawn("a", "p1", "builder", Position(360.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(375.0, 150.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("a" to 8L, "craft" to 9L), 10L))
        val records = mutableListOf<Pair<String, Map<String, Any?>>>()
        SandboxSession(input, ClientEvidence { kind, fields -> records += kind to fields }).use { session ->
            session.select(Position(360.0, 150.0))
            session.command(Position(375.0, 150.0))
            session.select(Position(375.0, 150.0))
            assertIs<ActionResult.Accepted>(session.unload(true))
            val sample = records.last { it.first == "observation" }.second["sample"] as Map<*, *>
            val units = sample["units"] as List<*>
            assertEquals(1, units.size)
            val carrier = units.single() as Map<*, *>
            val state = assertNotNull(carrier["transport"] as? Map<*, *>)
            assertEquals(listOf("a"), state["passengerIds"])
            assertEquals(1, state["occupiedSlots"])
            assertEquals(4, state["capacity"])
            assertEquals(true, state["unloading"])
            assertEquals(30f, state["unloadRemaining"])
            repeat(31) { session.tick() }
            val released = session.observation.units.single { it.unitId == "a" }.fields()
            val exit = assertNotNull(released["transportExit"] as? Map<*, *>)
            assertEquals("craft", exit["previousCarrierId"])
            assertTrue((exit["remaining"] as Float) > 0f)
        }
    }

    // Merged from LandingCraftProductionSandboxTest
    @Test fun three_formats_start_at_a_command_center_and_pay_for_a_worker_sea_factory_and_landing_craft() {
        for (format in listOf("ini", "json", "hjson")) {
            val loaded = LandingCraftSandboxScene.load(format)
            assertEquals("p009-transport-production", loaded.scenario.scenarioId)
            assertEquals(listOf("commandCenter"), loaded.scenario.units.filter { it.ownerPlayerId == "p1" }.map { it.typeId })
            SandboxSession(loaded.scenario).use { session ->
                fun until(limit: Int, stage: String, ready: () -> Boolean) {
                    repeat(limit) { if (!ready()) session.tick() }
                    assertTrue(ready(), "$format $stage: ${session.feedback}")
                }
                session.select(Position(130.0, 130.0))
                assertEquals(listOf("builder"), session.productionActions.map { it.typeId })
                assertIs<ActionResult.Accepted>(session.produce("builder"))
                until(600, "worker") { session.observation.units.any { it.typeId == "builder" } }
                val worker = session.observation.units.single { it.typeId == "builder" }
                session.select(worker.position)
                assertEquals(listOf("seaFactory"), session.constructionActions.map { it.typeId })
                val beforeBuild = session.observation.credits!!
                val buildTime = session.observation.simulationTime
                assertIs<ActionResult.Accepted>(session.build("seaFactory", Position(450.0, 250.0)))
                until(1600, "construction start") { session.observation.units.any { it.typeId == "seaFactory" } }
                val payments = (session.observation.simulationTime / 10.0).toLong() - (buildTime / 10.0).toLong()
                assertEquals(beforeBuild - 1000.0 + payments * 4.5, session.observation.credits)
                until(3000, "factory") { session.observation.units.any { it.typeId == "seaFactory" && it.constructionProgress == 1f } }
                val factory = session.observation.units.single { it.typeId == "seaFactory" }
                session.select(factory.position)
                assertTrue(session.productionActions.any { it.typeId == "hovercraft" })
                val beforeProduce = session.observation.credits!!
                assertIs<ActionResult.Accepted>(session.produce("hovercraft"))
                assertEquals(beforeProduce - 600.0, session.observation.credits)
                until(800, "craft") { session.observation.units.any { it.typeId == "hovercraft" } }
                val craft = session.observation.units.single { it.typeId == "hovercraft" }
                assertEquals(450.0, craft.maxHealth)
                assertEquals(0, craft.transport?.passengerCount)
            }
        }
    }

    // Merged from LandingCraftUnloadInputTest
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

    // Merged from LandingCraftUnloadMenuTest
    @Test fun a_loaded_carrier_can_start_cancel_and_restart_unloading_without_restoring_the_hidden_passenger_selection() {
        val base = LandingCraftSandboxScene.load().scenario
        val input = base.copy(units = listOf(
            UnitSpawn("worker", "p1", "builder", Position(360.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(375.0, 150.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("worker" to 8L, "craft" to 9L), 10L))
        SandboxSession(input).use { session ->
            session.select(Position(360.0, 150.0))
            assertIs<ActionResult.Accepted>(session.command(Position(375.0, 150.0)))
            session.select(Position(375.0, 150.0))
            assertIs<ActionResult.Accepted>(session.unload(true))
            repeat(10) { session.tick() }
            assertIs<ActionResult.Accepted>(session.unload(false))
            repeat(30) { session.tick() }
            assertTrue(session.observation.units.none { it.unitId == "worker" })
            assertIs<ActionResult.Accepted>(session.unload(true))
            repeat(31) { session.tick() }
            assertTrue(session.observation.units.any { it.unitId == "worker" })
            assertEquals("craft", session.selectedId)
            assertNull(session.unload(true))
        }
    }
}

internal object LandingCraftSandboxScene {
    fun load(format: String = "json"): LoadedSandbox {
        val root = Path.of(checkNotNull(System.getProperty("public.fixtures.dir"))).resolve("transport-production/$format")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root.resolve("production-package"))).value
        return SandboxLoader().use { loader ->
            loader.requestPack(root, ContentPackChoice(pack, "commandCenter"))
            val deadline = System.nanoTime() + 30_000_000_000L
            var loaded: LoadedSandbox? = null
            while (loaded == null && System.nanoTime() < deadline) {
                loaded = loader.pollPrepared()?.getOrThrow()
                if (loaded == null) Thread.sleep(5)
            }
            assertNotNull(loaded)
        }
    }
}
