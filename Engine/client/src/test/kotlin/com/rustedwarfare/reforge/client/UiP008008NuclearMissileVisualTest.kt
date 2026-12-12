package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProjectileAppearance
import com.rustedwarfare.reforge.core.sim.VisibleProjectile
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.overlay.*

/**
 * Client headless contract tests for `UI-P008-008`:
 * - Nuclear & interceptor missile classification;
 * - Smooth vertical-climb-to-cruise heading interpolation (unit-length across all angles including 180 deg south);
 * - High-altitude viewport culling pad including `projectile.height`.
 */
class UiP008008NuclearMissileVisualTest {

    @Test
    fun `in-flight nuclear and interceptor projectiles are routed to filled solid missile renderer`() {
        val nukeInFlight = VisibleProjectile(
            token = "n1",
            position = Position(200.0, 200.0),
            heading = 90.0,
            height = 110.0,
            multiplicity = 1,
            areaRadius = null,
            appearance = ProjectileAppearance.NUCLEAR,
            lightning = null,
            beam = null,
        )
        val nukeBlast = nukeInFlight.copy(token = "n2", height = 0.0, areaRadius = 180f)
        val interceptor = nukeInFlight.copy(token = "i1", appearance = ProjectileAppearance.INTERCEPTOR)
        val standardShot = nukeInFlight.copy(token = "s1", appearance = ProjectileAppearance.STANDARD)

        assertTrue(BattlefieldEffectsOverlayRenderer.isInFlightNuclearOrInterceptorMissile(nukeInFlight))
        assertTrue(BattlefieldEffectsOverlayRenderer.isInFlightNuclearOrInterceptorMissile(interceptor))
        assertFalse(BattlefieldEffectsOverlayRenderer.isInFlightNuclearOrInterceptorMissile(nukeBlast))
        assertFalse(BattlefieldEffectsOverlayRenderer.isInFlightNuclearOrInterceptorMissile(standardShot))
    }

    @Test
    fun `missileForwardVector points straight up during launch climb and aligns with heading at cruise`() {
        // Launch climb (height <= 58): always straight up (0, +1) regardless of target heading
        for (deg in listOf(0.0, 90.0, 180.0, 270.0, 135.0)) {
            val (fx, fy) = BattlefieldEffectsOverlayRenderer.missileForwardVector(deg, height = 20.0)
            assertTrue(abs(fx) < 1e-4f, "Climb fx should be 0 for heading=$deg, got $fx")
            assertTrue(abs(fy - 1f) < 1e-4f, "Climb fy should be +1 for heading=$deg, got $fy")
        }

        // Cruise altitude (height = 110): exact screen-space (+x right, +y up) direction
        val (upX, upY) = BattlefieldEffectsOverlayRenderer.missileForwardVector(0.0, 110.0)
        assertTrue(abs(upX) < 1e-4f && abs(upY - 1f) < 1e-4f)

        val (rightX, rightY) = BattlefieldEffectsOverlayRenderer.missileForwardVector(90.0, 110.0)
        assertTrue(abs(rightX - 1f) < 1e-4f && abs(rightY) < 1e-4f)

        val (downX, downY) = BattlefieldEffectsOverlayRenderer.missileForwardVector(180.0, 110.0)
        assertTrue(abs(downX) < 1e-4f && abs(downY + 1f) < 1e-4f)

        val (leftX, leftY) = BattlefieldEffectsOverlayRenderer.missileForwardVector(270.0, 110.0)
        assertTrue(abs(leftX + 1f) < 1e-4f && abs(leftY) < 1e-4f)

        // Mid-pitch transition at exact 180 deg south must stay smoothly normalized (zero singularity)
        val (midX, midY) = BattlefieldEffectsOverlayRenderer.missileForwardVector(180.0, 71.0)
        val midLen = hypot(midX.toDouble(), midY.toDouble())
        assertTrue(abs(midLen - 1.0) < 1e-4, "Mid-pitch vector must remain unit-length, got len=$midLen")
    }

    @Test
    fun `projectileCullingPad includes altitude height so high-flying nukes are never culled early`() {
        assertEquals(128.0, BattlefieldEffectsOverlayRenderer.projectileCullingPad(null, 0.0))
        assertEquals(238.0, BattlefieldEffectsOverlayRenderer.projectileCullingPad(null, 110.0))
        assertEquals(488.0, BattlefieldEffectsOverlayRenderer.projectileCullingPad(250f, 110.0))
        assertEquals(128.0, BattlefieldEffectsOverlayRenderer.projectileCullingPad(null, -10.0))
    }
}
