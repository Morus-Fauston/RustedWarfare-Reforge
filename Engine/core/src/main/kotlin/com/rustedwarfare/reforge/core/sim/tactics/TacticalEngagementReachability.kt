package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Connected-component reachability and attack-range pre-checks extracted from [TacticalTaskDriver].
 */
internal class TacticalEngagementReachability(private val context: SimulationContext) {
    private fun corridorHalfWidthOf(unit: MutableUnit): Double = when (val shape = unit.definition.movementCollision) {
        is MovementCollisionShape.Rectangle -> minOf(shape.length, shape.width) * 0.5
        is MovementCollisionShape.Circle -> shape.radius
    }

    /**
     * O(1) bounding-box range pre-check: returns true when [destination] lies strictly beyond
     * [attackRange] from the entire bounding box of [unit]'s connected navigable component.
     */
    internal fun isOutsideComponentAttackRange(
        unit: MutableUnit,
        map: MapDefinition,
        destination: Position,
        attackRange: Double,
    ): Boolean {
        if (attackRange <= 0.0) return false
        val terrain = context.planningTerrainFor(unit, map)
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val uCol = MapBounds.cell(unit.position.x, terrain.tileWidth, w)
        val uRow = MapBounds.cell(unit.position.y, terrain.tileHeight, h)
        val corridorHalfW = corridorHalfWidthOf(unit)
        val useTwoByTwo = terrain.usesTwoByTwoForHalfWidth(corridorHalfW)
        val effRings = terrain.safeStrictRingsForHalfWidth(corridorHalfW)
        fun compAt(c: Int, r: Int): Int =
            if (useTwoByTwo) terrain.twoByTwoComponentId(c, r) else terrain.componentId(c, r, effRings)

        var startCol = uCol
        var startRow = uRow
        var startComp = compAt(uCol, uRow)
        if (startComp == 0) {
            outer@ for (dy in -2..2) {
                val nr = uRow + dy
                if (nr !in 0 until h) continue
                for (dx in -2..2) {
                    val nc = uCol + dx
                    if (nc !in 0 until w) continue
                    val c = compAt(nc, nr)
                    if (c != 0) {
                        startComp = c
                        startCol = nc
                        startRow = nr
                        break@outer
                    }
                }
            }
        }
        if (startComp == 0) return false
        val padTiles = if (effRings >= 2 || useTwoByTwo) 1 else 0
        val minDistSq = if (useTwoByTwo) {
            terrain.twoByTwoBoundsMinDistSq(startCol, startRow, destination, padTiles = padTiles)
        } else {
            terrain.componentBoundsMinDistSq(startCol, startRow, effRings, destination, padTiles = padTiles)
        }
        return minDistSq != null && minDistSq >= attackRange * attackRange
    }

    /**
     * Returns true only when [destination] (and its immediate building-footprint perimeter) has no
     * passable cell in the same connected terrain component as [unit].
     */
    internal fun isDestinationDisconnected(
        unit: MutableUnit,
        map: MapDefinition,
        destination: Position,
        attackRange: Double = 0.0,
    ): Boolean {
        if (attackRange > 0.0 && isOutsideComponentAttackRange(unit, map, destination, attackRange)) {
            return true
        }
        val terrain = context.planningTerrainFor(unit, map)
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        val uCol = MapBounds.cell(unit.position.x, terrain.tileWidth, w)
        val uRow = MapBounds.cell(unit.position.y, terrain.tileHeight, h)
        val corridorHalfW = corridorHalfWidthOf(unit)
        val useTwoByTwo = terrain.usesTwoByTwoForHalfWidth(corridorHalfW)
        val effRings = terrain.safeStrictRingsForHalfWidth(corridorHalfW)
        fun compAt(c: Int, r: Int): Int =
            if (useTwoByTwo) terrain.twoByTwoComponentId(c, r) else terrain.componentId(c, r, effRings)

        var startCol = uCol
        var startRow = uRow
        var startComp = compAt(uCol, uRow)
        if (startComp == 0) {
            outer@ for (dy in -2..2) {
                val nr = uRow + dy
                if (nr !in 0 until h) continue
                for (dx in -2..2) {
                    val nc = uCol + dx
                    if (nc !in 0 until w) continue
                    val c = compAt(nc, nr)
                    if (c != 0) {
                        startComp = c
                        startCol = nc
                        startRow = nr
                        break@outer
                    }
                }
            }
        }
        if (startComp == 0) return false
        val dCol = MapBounds.cell(destination.x, terrain.tileWidth, w)
        val dRow = MapBounds.cell(destination.y, terrain.tileHeight, h)
        val destBlocked = terrain.isBlocked(dCol, dRow)
        if (!destBlocked) {
            val startBaseComp = terrain.componentId(startCol, startRow, 1)
            val destBaseComp = terrain.componentId(dCol, dRow, 1)
            if (startBaseComp > 0 && destBaseComp > 0 && startBaseComp != destBaseComp) {
                return true
            }
            val destComp = compAt(dCol, dRow)
            if (destComp == startComp) return false
            if (destComp > 0) return true
            val minR = maxOf(0, dRow - 1)
            val maxR = minOf(h - 1, dRow + 1)
            val minC = maxOf(0, dCol - 1)
            val maxC = minOf(w - 1, dCol + 1)
            for (nr in minR..maxR) {
                for (nc in minC..maxC) {
                    if (compAt(nc, nr) == startComp &&
                        (destBaseComp == 0 || terrain.componentId(nc, nr, 1) == destBaseComp)
                    ) {
                        return false
                    }
                }
            }
            return true
        }
        val perimeterRadius = 4
        val minRow = maxOf(0, dRow - perimeterRadius)
        val maxRow = minOf(h - 1, dRow + perimeterRadius)
        val minCol = maxOf(0, dCol - perimeterRadius)
        val maxCol = minOf(w - 1, dCol + perimeterRadius)
        for (nr in minRow..maxRow) {
            for (nc in minCol..maxCol) {
                if (compAt(nc, nr) == startComp) return false
            }
        }
        return true
    }
}
