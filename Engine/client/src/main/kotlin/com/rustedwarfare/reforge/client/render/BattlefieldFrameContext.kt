package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.VisibleUnitWeapon
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Axis-aligned world-space viewport bounding box for conservative off-screen culling (`ENG-P023-003`).
 */
internal data class ViewportWorldBounds(
    val minX: Double,
    val maxX: Double,
    val minY: Double,
    val maxY: Double,
) {
    fun containsPoint(x: Double, y: Double, pad: Double = 0.0): Boolean =
        x >= minX - pad && x <= maxX + pad && y >= minY - pad && y <= maxY + pad

    fun intersectsSegment(x0: Double, y0: Double, x1: Double, y1: Double, pad: Double = 0.0): Boolean {
        val segMinX = min(x0, x1)
        val segMaxX = max(x0, x1)
        val segMinY = min(y0, y1)
        val segMaxY = max(y0, y1)
        return segMaxX >= minX - pad && segMinX <= maxX + pad &&
            segMaxY >= minY - pad && segMinY <= maxY + pad
    }

    companion object {
        /** Generous default world-space safety margin (`320` world px = 16 tiles) around every viewport edge. */
        const val DEFAULT_BASE_MARGIN_WORLD: Double = 320.0

        fun fromProjection(
            projection: MapProjection,
            baseMarginWorld: Double = DEFAULT_BASE_MARGIN_WORLD,
        ): ViewportWorldBounds {
            val scale = projection.scale
            if (!scale.isFinite() || scale <= 1e-6) {
                return ViewportWorldBounds(
                    -baseMarginWorld,
                    projection.worldWidth + baseMarginWorld,
                    -baseMarginWorld,
                    projection.worldHeight + baseMarginWorld,
                )
            }
            val area = projection.mapArea
            val rawMinX = (area.left - projection.left) / scale
            val rawMaxX = (area.left + area.width - projection.left) / scale
            val rawMinY = projection.worldHeight - (area.bottom + area.height - projection.bottom) / scale
            val rawMaxY = projection.worldHeight - (area.bottom - projection.bottom) / scale
            return ViewportWorldBounds(
                minX = min(rawMinX, rawMaxX) - baseMarginWorld,
                maxX = max(rawMinX, rawMaxX) + baseMarginWorld,
                minY = min(rawMinY, rawMaxY) - baseMarginWorld,
                maxY = max(rawMinY, rawMaxY) + baseMarginWorld,
            )
        }
    }
}

/**
 * Single-frame shared battlefield projection context (`ENG-P023-003`):
 * - Shares [SandboxFrame.unitsById] and [SandboxFrame.weaponsByUnitId] across `UnitSceneProjector`,
 *   `BattlefieldOverlayRenderer`, `SandboxRenderResources` defense/nano beams, `SandboxGraphics`, and
 *   `MatchMessageFeed`, eliminating 5 redundant `HashMap` rebuilds per rendered frame.
 * - Precomputes conservative [ViewportWorldBounds] so off-screen units and status bars on `350×350` maps are
 *   culled without clipping large experimental spiders/ships, shadows, aircraft altitude shifts, or edge beams.
 */
internal class BattlefieldFrameContext(
    val frame: SandboxFrame,
    val viewportBounds: ViewportWorldBounds,
) {
    val observation: PlayerObservation get() = frame.observation
    val unitsById: Map<String, UnitObservation> get() = frame.unitsById
    val weaponsByUnitId: Map<String, List<VisibleUnitWeapon>> get() = frame.weaponsByUnitId

    fun isUnitInViewport(unit: UnitObservation, definition: UnitAppearance): Boolean {
        // Attachment modules follow their parent chassis; include generous radius + altitude + leg/turret reach.
        val extraPad = max(0.0, definition.displayRadius * 4.0 + abs(unit.height) + 160.0)
        return viewportBounds.containsPoint(unit.position.x, unit.position.y, extraPad)
    }

    companion object {
        fun create(frame: SandboxFrame, projection: MapProjection): BattlefieldFrameContext =
            BattlefieldFrameContext(frame, ViewportWorldBounds.fromProjection(projection))
    }
}
