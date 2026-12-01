package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.*
import kotlin.test.*

class NautilusAdmissionTest {
    @Test fun nautilus_product_admission_checks_orthogonal_invariants_without_price_rate_fingerprint_locks() = WaterTestScene.withMap { map ->
        val base = NautilusScene.scenario(map)
        val h = base.unitDefinitions.getValue("hoverTank")
        // Custom positive price/rate on a valid amphibious/hover product is admitted (ENG-P021-002).
        val customPriced = UnitDefinition(h.id, h.className, h.radius, h.displayRadius, h.totalFrames, h.imagePath,
            h.imageScale, h.movement, h.retainedUnconsumed, h.fogOfWarSightRange, h.combat,
            build = BuildProfile(1L, 1f), shadowImagePath = h.shadowImagePath)
        val accepted = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(base.copy(unitDefinitions = base.unitDefinitions + (h.id to customPriced))),
        )
        accepted.context.close()

        // Invalid build math or incompatible land-only movement media must still be rejected.
        val invalidBuilds = listOf(
            BuildProfile(-1L, 1f),
            BuildProfile(100L, 0f),
            BuildProfile(100L, Float.NaN),
        )
        for (badBuild in invalidBuilds) {
            val bad = UnitDefinition(h.id, h.className, h.radius, h.displayRadius, h.totalFrames, h.imagePath,
                h.imageScale, h.movement, h.retainedUnconsumed, h.fogOfWarSightRange, h.combat,
                build = badBuild, shadowImagePath = h.shadowImagePath)
            val result = SimulationContext.initialize(base.copy(unitDefinitions = base.unitDefinitions + (h.id to bad)))
            assertEquals("unsupported-production", assertIs<InitResult.Rejected>(result).error.code)
        }
        val landOnly = UnitDefinition(h.id, h.className, h.radius, h.displayRadius, h.totalFrames, h.imagePath,
            h.imageScale, h.movement.copy(type = MovementType.LAND, hover = null), h.retainedUnconsumed,
            h.fogOfWarSightRange, h.combat, build = h.build, shadowImagePath = h.shadowImagePath)
        val rejectedMedia = SimulationContext.initialize(base.copy(unitDefinitions = base.unitDefinitions + (h.id to landOnly)))
        assertEquals("unsupported-production", assertIs<InitResult.Rejected>(rejectedMedia).error.code)
    }
}
