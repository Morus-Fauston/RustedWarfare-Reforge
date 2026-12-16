package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.AcceleratedSteering
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min

/**
 * Navigation-layer narrow-throat folding coordination and real-physics stationary terminal
 * heading alignment (`ADR-016` / `ADR-026`).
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
     * Decides whether a formation member should fold into the shared chokepoint flow field toward
     * [groupClick] (approaching/traversing/evacuating a narrow bridge or obstacle throat) vs
     * peeling off directly to its individual [slotTarget] in open ground.
     */
    fun shouldUseSharedThroatFlow(
        unit: MutableUnit,
        terrain: PlanningTerrain,
        slotTarget: Position,
        groupClick: Position,
        hardR: Double,
    ): Boolean {
        val distToSlot = hypot(slotTarget.x - unit.position.x, slotTarget.y - unit.position.y)
        val hasDirectLosToSlot = PlanningSegmentClearance.allows(terrain, unit.position, slotTarget, hardR)
        if (hasDirectLosToSlot && distToSlot <= maxOf(56.0, hardR * 3.5)) return false
        if (isInOrExitingNarrowThroat(unit, terrain, hardR)) return true
        if (hasDirectLosToSlot) return false
        val distToClick = hypot(groupClick.x - unit.position.x, groupClick.y - unit.position.y)
        return distToClick > maxOf(64.0, hardR * 4.0)
    }

    /**
     * Produces a stationary terminal heading-alignment [SteeringIntent] routed through the real
     * [UnitMovementOrchestrator] turn/collision/turret pipeline:
     * - Strictly obeys `maxTurnSpeed` & `turnAcceleration` via [AcceleratedSteering.turn];
     * - Enforces `canTurnInPlace = false` zero-speed = `0°` rotation;
     * - Leaves rectangular capsule terrain/contact sweep and attachment clamping to
     *   [UnitMovementOrchestrator.resolveHeadingAndTurn] & [UnitMovementOrchestrator.integrateAndResolveContact].
     */
    fun steerStationaryTerminalHeading(
        host: UnitMovementHost,
        unit: MutableUnit,
        desiredHeadingDeg: Double,
        delta: Double,
        normalCompleted: Boolean,
    ): SteeringIntent {
        val movement = UnitLocomotion.movement(unit)
        if (!desiredHeadingDeg.isFinite() || delta <= 0.0 || !movement.canTurnInPlace) {
            unit.angularVelocity = 0.0
            return SteeringIntent(null, 0.0, 0.0, null, null, false, 0.0, normalCompleted)
        }
        val diff = ScreenPlane.difference(desiredHeadingDeg, unit.heading)
        if (abs(diff) <= 0.5) {
            unit.angularVelocity = 0.0
            return SteeringIntent(null, 0.0, 0.0, null, null, false, 0.0, normalCompleted)
        }
        val offset = ScreenPlane.displacement(desiredHeadingDeg, 100.0)
        val virtualAim = Position(unit.position.x + offset.x, unit.position.y + offset.y)
        val diffSample = AcceleratedSteering.turn(unit, virtualAim, delta, host.steeringFaultHook)
        return SteeringIntent(
            target = null,
            speedTarget = 0.0,
            requestedFraction = 0.0,
            maneuverLeg = null,
            aimForSample = virtualAim,
            finalForSample = true,
            differenceForSample = diffSample,
            normalCompleted = normalCompleted,
        )
    }
}
