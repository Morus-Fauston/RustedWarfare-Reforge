package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.*
import kotlin.test.*

class BunkerValidationTest {
    @Test fun a_data_driven_bunker_weapon_is_admitted_while_unqualified_height_or_actions_are_rejected() = WaterTestScene.withMap { map ->
        val scene = BunkerScene.scenario(map)
        val source = scene.unitDefinitions.getValue("mechBunker")
        val weapon = source.combat!!
        val projectile = weapon.projectile.copy(ground = weapon.projectile.ground!!.copy(areaDamage = 111f))
        val changed = weapon.copy(projectile = projectile, namedWeapons = WeaponCatalog(weapon.namedWeapons!!.ordered.map {
            it.copy(projectile = projectile)
        }))
        val dataDriven = UnitDefinition(source.id, source.className, source.radius, source.displayRadius, source.totalFrames,
            source.imagePath, source.imageScale, source.movement, source.retainedUnconsumed, source.fogOfWarSightRange,
            combat = changed, building = source.building, build = source.build, mech = source.mech,
            shadowImagePath = source.shadowImagePath, shield = source.shield, shieldImagePath = source.shieldImagePath,
            customActions = source.customActions, groundHeight = source.groundHeight)
        val admitted = SimulationContext.initialize(scene.copy(unitDefinitions = scene.unitDefinitions + (source.id to dataDriven)))
        assertIs<InitResult.Accepted>(admitted).context.close()

        val badHeight = UnitDefinition(source.id, source.className, source.radius, source.displayRadius, source.totalFrames,
            source.imagePath, source.imageScale, source.movement, source.retainedUnconsumed, source.fogOfWarSightRange,
            combat = source.combat, building = source.building, build = source.build, mech = source.mech,
            shadowImagePath = source.shadowImagePath, shield = source.shield, shieldImagePath = source.shieldImagePath,
            customActions = source.customActions, groundHeight = GroundHeightProfile(Float.NaN))
        val rejected = SimulationContext.initialize(scene.copy(unitDefinitions = scene.unitDefinitions + (source.id to badHeight)))
        if (rejected is InitResult.Accepted) rejected.context.close()
        assertEquals("unsupported-unit-actions", assertIs<InitResult.Rejected>(rejected).error.code)
    }
}
