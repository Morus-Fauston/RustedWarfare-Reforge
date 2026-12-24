package com.rustedwarfare.reforge.client.overlay
import com.rustedwarfare.reforge.core.sim.Position
import java.util.Collections
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

internal data class MinimapUnit(val id: String, val owner: String, val position: Position)
internal data class MinimapFrame(val terrain: List<TerrainFrameCell>, val units: List<MinimapUnit>)

/** Consumes exactly the same authorized frame as the main map. */
internal class Minimap(val worldWidth: Double, val worldHeight: Double,
              initialArea: MapArea = MapArea(752.0, 456.0, 176.0, 112.0)) {
    var area: MapArea = initialArea
        private set
    var viewMinX: Double = 0.0
        private set
    var viewMinY: Double = 0.0
        private set
    var viewWidth: Double = worldWidth
        private set
    var viewHeight: Double = worldHeight
        private set

    fun updateArea(newArea: MapArea) {
        area = newArea
    }

    fun updateActiveWorldWindow(minX: Double, minY: Double, width: Double, height: Double) {
        viewMinX = minX.coerceIn(0.0, worldWidth)
        viewMinY = minY.coerceIn(0.0, worldHeight)
        viewWidth = width.coerceIn(1.0, (worldWidth - viewMinX).coerceAtLeast(1.0))
        viewHeight = height.coerceIn(1.0, (worldHeight - viewMinY).coerceAtLeast(1.0))
    }

    companion object {
        /**
         * Computes a screen-aspect-compensated minimap MapArea anchored at the top-right corner of [bounds],
         * preserving the true map width:height ratio in physical screen pixels even under non-uniform stage scaling.
         */
        fun fitArea(
            bounds: MapArea,
            worldWidth: Double,
            worldHeight: Double,
            stagePixelsPerUnitX: Double = 1.0,
            stagePixelsPerUnitY: Double = 1.0,
        ): MapArea {
            if (worldWidth <= 0.0 || worldHeight <= 0.0 || stagePixelsPerUnitX <= 0.0 || stagePixelsPerUnitY <= 0.0) {
                return bounds
            }
            val maxPxW = bounds.width * stagePixelsPerUnitX
            val maxPxH = bounds.height * stagePixelsPerUnitY
            val scale = minOf(maxPxW / worldWidth, maxPxH / worldHeight)
            val stageW = (worldWidth * scale / stagePixelsPerUnitX).coerceIn(1.0, bounds.width)
            val stageH = (worldHeight * scale / stagePixelsPerUnitY).coerceIn(1.0, bounds.height)
            // Anchor top-right inside bounds so minimap hugs the top-right corner cleanly
            val left = bounds.left + (bounds.width - stageW)
            val bottom = bounds.bottom + (bounds.height - stageH)
            return MapArea(left, bottom, stageW, stageH)
        }

        /**
         * Fits the map inside an opaque [bounds] well, centered horizontally & vertically
         * (HUD Spec §6: black letterbox inside the right-rail minimap well).
         */
        fun fitCentered(
            bounds: MapArea,
            worldWidth: Double,
            worldHeight: Double,
            stagePixelsPerUnitX: Double = 1.0,
            stagePixelsPerUnitY: Double = 1.0,
        ): MapArea {
            if (worldWidth <= 0.0 || worldHeight <= 0.0 || stagePixelsPerUnitX <= 0.0 || stagePixelsPerUnitY <= 0.0) {
                return bounds
            }
            val maxPxW = bounds.width * stagePixelsPerUnitX
            val maxPxH = bounds.height * stagePixelsPerUnitY
            val scale = minOf(maxPxW / worldWidth, maxPxH / worldHeight)
            val stageW = (worldWidth * scale / stagePixelsPerUnitX).coerceIn(1.0, bounds.width)
            val stageH = (worldHeight * scale / stagePixelsPerUnitY).coerceIn(1.0, bounds.height)
            val left = bounds.left + (bounds.width - stageW) * 0.5
            val bottom = bounds.bottom + (bounds.height - stageH) * 0.5
            return MapArea(left, bottom, stageW, stageH)
        }
    }
    fun frame(frame: SandboxFrame): MinimapFrame = MinimapFrame(
        frame.terrain,
        Collections.unmodifiableList(frame.observation.units.filter { it.alive && it.attachment == null }.map {
            MinimapUnit(it.unitId, it.ownerPlayerId, it.position)
        }))
    fun locate(x: Double, y: Double, dragging: Boolean = false): Position? {
        if (!x.isFinite() || !y.isFinite()) return null
        if (!dragging && (x < area.left || x >= area.left + area.width ||
                y <= area.bottom || y > area.bottom + area.height)) return null
        return Position(
            (viewMinX + (x - area.left) / area.width * viewWidth).coerceIn(viewMinX, viewMinX + viewWidth),
            (viewMinY + (area.bottom + area.height - y) / area.height * viewHeight).coerceIn(viewMinY, viewMinY + viewHeight),
        )
    }
    fun x(worldX: Double): Float = (area.left + (worldX - viewMinX) / viewWidth * area.width).toFloat()
    fun y(worldY: Double): Float = (area.bottom + area.height - (worldY - viewMinY) / viewHeight * area.height).toFloat()
}
