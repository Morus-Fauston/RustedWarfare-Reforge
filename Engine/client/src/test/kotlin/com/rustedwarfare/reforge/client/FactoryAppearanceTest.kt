package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class FactoryAppearanceTest {
    private fun input(): Scenario {
        val repo = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { java.nio.file.Files.isRegularFile(it.resolve("AGENTS.md")) }
        val root = (System.getProperty("public.fixtures.dir")?.let { Path.of(it).resolve("production-combat/production") } ?: repo.resolve("SimulationTest/public/inputs/production-combat/production"))
        val base = ControlledScenario.load((System.getProperty("public.fixtures.dir")?.let { Path.of(it).resolve("production-combat/combat") } ?: repo.resolve(
            "SimulationTest/public/inputs/production-combat/combat")))
        val factory = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("factory", root.resolve("units/landFactory.properties"))).value
        return base.copy(unitDefinitions = base.unitDefinitions + (factory.id to factory))
    }

    @Test
    fun actual_native_factory_durability_corpse_reaches_formal_render_resources_without_a_fake_weapon() {
        val input = input()
        val factory = input.unitDefinitions.getValue("landFactory")
        assertNull(factory.combat)
        val appearance = SandboxRenderResources.from(input).units.getValue(factory.id)
        assertEquals(factory.imagePath, appearance.imagePath)
        assertEquals(factory.durability!!.deadImagePath, appearance.deadImagePath)
        assertEquals(factory.building!!.backImagePath, appearance.backImagePath)
        assertNull(appearance.turretImagePath)
        val tank = input.unitDefinitions.getValue("c_tank")
        val tankAppearance = SandboxRenderResources.from(input).units.getValue(tank.id)
        assertEquals(tank.combat!!.deadImagePath, tankAppearance.deadImagePath)
        assertEquals(tank.combat!!.turretImagePath, tankAppearance.turretImagePath)
        assertNull(tankAppearance.backImagePath)
    }
}
