package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class AaBeamClientAndSandboxTest {
    // Merged from AaBeamPresentationTest
    @Test fun visible_beams_use_height_projected_endpoints_all_three_images_and_evidence() {
        val loaded = AaBeamSandboxScene.load()
        val scene = loaded.scenario.copy(units = listOf(
            UnitSpawn("a", "p1", "aaBeamGunship", Position(350.0, 300.0), 90.0),
            UnitSpawn("b", "p2", "aaBeamGunship", Position(580.0, 300.0), 270.0)))
        val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            var tick = 0L
            while (context.observe().projectiles.isEmpty() && tick < 200L) context.advance(Step(tick++, 1.0, "sim-tick"))
            val view = context.observePlayer(context.world, "p1")
            val drawings = BeamPresentation.project(view, loaded.renderResources)
            assertEquals(view.projectiles.size, drawings.size)
            assertTrue(drawings.isNotEmpty())
            for ((shot, drawing) in view.projectiles.zip(drawings)) {
                val end = shot.beam!!
                assertEquals(Position(shot.position.x, shot.position.y - shot.height), drawing.start)
                assertEquals(Position(end.end.x, end.end.y - end.endHeight), drawing.end)
                assertNotNull(drawing.images.beamImagePath)
                assertNotNull(drawing.images.beamStartImagePath)
                assertNotNull(drawing.images.beamEndImagePath)
            }
            val recorded = view.fields()["projectiles"] as List<*>
            assertNotNull((recorded.first() as Map<*, *>)["beam"])
            val beam = (recorded.first() as Map<*, *>)["beam"] as Map<*, *>
            assertEquals(2f, beam["textureOffset"], "The first displayed tick scrolls by the qualified rate 2")
            val aa = view.units.single { it.unitId == "a" }
            val fall = aa.flightPose!!.fields()["fall"]
            assertEquals(mapOf("speed" to 0f, "landed" to false, "landedInWater" to false, "settled" to false), fall)
            val weapon = view.weapons.single { it.unitId == "a" }
            val turret = loaded.renderResources.units.getValue("aaBeamGunship").turretDrawings(aa, listOf(weapon)).single()
            assertEquals(weapon.pivot.y - kotlin.math.cos(Math.toRadians(weapon.turretHeading)) * 5.0 - aa.height,
                turret.pivot.y, .000001)
        } finally { context.close() }
    }

    // Merged from AaBeamSandboxTest
    @Test fun three_formats_choose_the_normal_aa_production_scene_and_bind_all_three_beam_images() {
        for (format in listOf("ini", "json", "hjson")) {
            val loaded = AaBeamSandboxScene.load(format)
            assertEquals("p009-aa-beam-production", loaded.scenario.scenarioId)
            assertEquals(listOf("commandCenter"), loaded.scenario.units.filter { it.ownerPlayerId == "p1" }.map { it.typeId })
            assertTrue(loaded.scenario.units.any { it.ownerPlayerId == "p2" && it.typeId == "aaBeamGunship" })
            val images = loaded.renderResources.units.getValue("aaBeamGunship").imageBindings()
            assertTrue(images.images.keys.map { it.suffix }.containsAll(listOf("beam", "beam_start", "beam_end")))
            val accelerated = loaded.renderResources.units.getValue("aaBeamGunship_afterburn").imageBindings()
            assertTrue(accelerated.images.keys.any { it.suffix == "afterburn_trail" }, "Accelerated form must bind its actual trail image")
            // Capability-driven HUD action list (UI-P001-005); scenario whitelist removed
            SandboxSession(loaded.scenario).use { session ->
                fun until(limit: Int, ready: () -> Boolean) {
                    repeat(limit) { if (!ready()) session.tick() }
                    assertTrue(ready(), "$format did not finish: ${session.feedback}")
                }
                session.select(Position(130.0, 130.0))
                assertIs<ActionResult.Accepted>(session.produce("builder"))
                until(600) { session.observation.units.any { it.typeId == "builder" } }
                session.select(session.observation.units.single { it.typeId == "builder" }.position)
                assertIs<ActionResult.Accepted>(session.build("airFactory", Position(270.0, 150.0)))
                until(4000) { session.observation.units.any { it.typeId == "airFactory" && it.constructionProgress == 1f } }
                session.select(Position(270.0, 150.0))
                assertTrue(session.productionActions.none { it.typeId == "aaBeamGunship" })
                assertIs<ActionResult.Accepted>(session.upgrade("upgrade_t2"))
                until(3000) { session.observation.units.any { it.typeId == "airFactoryT2" } }
                assertTrue(session.productionActions.any { it.typeId == "aaBeamGunship" && it.price == 6000L })
                assertIs<ActionResult.Accepted>(session.produce("aaBeamGunship"))
                until(2400) { session.observation.units.any { it.typeId == "aaBeamGunship" && it.ownerPlayerId == "p1" } }
                val born = session.observation.units.single { it.typeId == "aaBeamGunship" && it.ownerPlayerId == "p1" }
                assertEquals(EnergyObservation(6f, 6f, false), born.energy)
                session.select(born.displayedBodyPosition())
                assertEquals("AA beam gunship", session.actionMenu.selectedTitle)
                assertTrue(session.actionMenu.selectedUnitInfo!!.contains("Energy 6.000 / 6.000"))
                assertEquals(mapOf("current" to 6f, "maximum" to 6f, "recharging" to false), born.fields()["energy"])
                assertEquals(listOf("afterBurn"), session.actionMenu.unitActions.map { it.name })
                assertTrue(session.actionMenu.unitActions.single().available)
                assertIs<ActionResult.Accepted>(session.unitAction("afterBurn"))
                assertTrue(session.actionMenu.unitActions.single().queued)
                session.tick()
                assertEquals("aaBeamGunship_afterburn", session.observation.units.single { it.unitId == born.unitId }.typeId)
                assertTrue(session.actionMenu.selectedUnitInfo!!.contains("Afterburn"))
                assertEquals(listOf("afterBurn", "cancelBurn"), session.actionMenu.unitActions.map { it.name })
                assertFalse(session.actionMenu.unitActions.first().available)
                assertTrue(session.actionMenu.unitActions.first().tooltip.contains("25.0s"))
                assertIs<ActionResult.Accepted>(session.unitAction("cancelBurn"))
                session.tick()
                assertEquals("aaBeamGunship", session.observation.units.single { it.unitId == born.unitId }.typeId)
                assertEquals("unit-action-cooldown", assertIs<ActionResult.Rejected>(session.unitAction("afterBurn")).error.code)
            }
        }
    }
}

internal object AaBeamSandboxScene {
    fun load(format: String = "json"): LoadedSandbox {
        val root = Path.of(checkNotNull(System.getProperty("public.fixtures.dir"))).resolve("aa-beam-production/$format")
        val content = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root.resolve("production-package"))).value
        return SandboxLoader().use { loader ->
            loader.requestPack(root, ContentPackChoice(content, "commandCenter"))
            val deadline = System.nanoTime() + 30_000_000_000L
            var result: LoadedSandbox? = null
            while (result == null && System.nanoTime() < deadline) {
                result = loader.pollPrepared()?.getOrThrow()
                if (result == null) Thread.sleep(5)
            }
            assertNotNull(result)
        }
    }
}
