package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min

/**
 * Navigation-layer narrow-throat coordination & real-turn-rate terminal heading alignment
 * (`ENG-P032-005` / `ADR-016` / `ADR-026`).
 *
 * Strictly zero tactical/content dependencies (`NavigationModuleArchitectureGuardTest` compliant).
 */
internal object FormationChokepointCoordinator {

    fun isInOrExitingNarrowThroat(
        unit: MutableUnit,
        terrain: PlanningTerrain,
        hardR: Double,
    ): Boolean {
        if (unit.passageEntry?.entered == true) return true
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val col = floor(unit.position.x / terrain.tileWidth).toInt().coerceIn(0, w - 1)
        val row = floor(unit.position.y / terrain.tileHeight).toInt().coerceIn(0, h - 1)
        val horizPinch = (col > 0 && terrain.isBlocked(col - 1, row)) && (col + 1 < w && terrain.isBlocked(col + 1, row))
        val vertPinch = (row > 0 && terrain.isBlocked(col, row - 1)) && (row + 1 < h && terrain.isBlocked(col, row + 1))
        if (horizPinch || vertPinch) return true
        val gateMask = terrain.gateThroatMask()
        if (gateMask[row * w + col]) return true
        val apronTiles = if (hardR * 2.5 >= min(terrain.tileWidth, terrain.tileHeight).toDouble()) 3 else 2
        for (dy in -apronTiles..apronTiles) {
            val nr = row + dy
            if (nr !in 0 until h) continue
            for (dx in -apronTiles..apronTiles) {
                val nc = col + dx
                if (nc !in 0 until w) continue
                if (gateMask[nr * w + nc]) return true
            }
        }
        return false
    }

    /**
     * Smoothly aligns [unit]'s body heading toward [targetHeadingDeg] using its real
     * `maxTurnSpeed` and `canTurnInPlace` physics — never instantaneously snapping angles.
     * Returns `true` when within `0.5°` of [targetHeadingDeg].
     */
    fun stepTerminalHeadingAlignment(
        unit: MutableUnit,
        targetHeadingDeg: Double,
        dt: Double,
    ): Boolean {
        if (!targetHeadingDeg.isFinite() || dt <= 0.0) return true
        val mv = UnitLocomotion.movement(unit)
        if (mv.type == MovementType.NONE) return true
        val diff = ScreenPlane.difference(targetHeadingDeg, unit.heading)
        if (abs(diff) <= 0.5) {
            unit.angularVelocity = 0.0
            return true
        }
        val maxTurnDegPerSec = mv.maxTurnSpeed.coerceAtLeast(1.0) * 60.0
        val maxStepDeg = maxTurnDegPerSec * dt
        val stepDeg = diff.coerceIn(-maxStepDeg, maxStepDeg)
        unit.heading = ScreenPlane.normalize(unit.heading + stepDeg)
        unit.angularVelocity = stepDeg / dt
        return abs(ScreenPlane.difference(targetHeadingDeg, unit.heading)) <= 0.5
    }
}
