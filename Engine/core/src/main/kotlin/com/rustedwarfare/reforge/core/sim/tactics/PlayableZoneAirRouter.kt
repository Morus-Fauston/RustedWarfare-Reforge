package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.PlayableZoneMask
import com.rustedwarfare.reforge.core.sim.Position
import java.util.PriorityQueue
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight corridor router for `MovementType.AIR` units operating inside irregular or
 * partially unlocked [PlayableZoneMask]s (`ADR-031 §2` / `ENG-P039-005`).
 *
 * Lives strictly in `core.sim.tactics` (zero modifications to frozen `core.navigation`).
 * Standard full-open rectangular maps short-circuit in O(1).
 */
internal object PlayableZoneAirRouter {
    private val DX = intArrayOf(1, -1, 0, 0, 1, 1, -1, -1)
    private val DY = intArrayOf(0, 0, 1, -1, 1, -1, 1, -1)
    private val STEP_COST = doubleArrayOf(1.0, 1.0, 1.0, 1.0, 1.4142135623730951, 1.4142135623730951, 1.4142135623730951, 1.4142135623730951)

    /**
     * Checks whether the swept disk of radius [radius] moving along segment `[a, b]` remains
     * strictly inside [mask].
     */
    fun isSegmentClear(
        a: Position,
        b: Position,
        radius: Double,
        map: MapDefinition,
        mask: PlayableZoneMask,
    ): Boolean {
        val tw = map.tileWidth
        val th = map.tileHeight
        val dist = hypot(b.x - a.x, b.y - a.y)
        val stepLen = max(4.0, min(tw, th) * 0.35)
        val samples = max(1, ceil(dist / stepLen).toInt())
        for (i in 0..samples) {
            val t = i.toDouble() / samples.toDouble()
            val px = a.x + (b.x - a.x) * t
            val py = a.y + (b.y - a.y) * t
            if (!mask.isCircleInsidePlayable(px, py, radius, tw, th)) {
                return false
            }
        }
        return true
    }

    /**
     * Routes an `AIR` unit from [start] to [target] strictly inside [mask], returning a
     * string-pulled waypoint list `[start, ..., resolvedEnd]`, or `null` when disconnected.
     */
    fun routeAirPath(
        start: Position,
        target: Position,
        radius: Double,
        map: MapDefinition,
    ): List<Position>? {
        val mask = map.playableZoneMask
        if (mask == null || mask.isFullOpen) {
            return listOf(start, target)
        }
        val tw = map.tileWidth
        val th = map.tileHeight
        val r = radius.coerceAtLeast(0.0)
        val clampedEnd = clampTargetInsideMask(target, start, r, tw, th, mask) ?: return null
        if (isSegmentClear(start, clampedEnd, r, map, mask)) {
            return listOf(clampedEnd)
        }

        val w = map.widthTiles
        val h = map.heightTiles
        val startCol = floor(start.x / tw.toDouble()).toInt().coerceIn(0, w - 1)
        val startRow = floor(start.y / th.toDouble()).toInt().coerceIn(0, h - 1)
        val goalCol = floor(clampedEnd.x / tw.toDouble()).toInt().coerceIn(0, w - 1)
        val goalRow = floor(clampedEnd.y / th.toDouble()).toInt().coerceAtMost(h - 1).coerceAtLeast(0)

        // Prefer corridor centerline clearance so inertial AIR units glide smoothly around concave corners
        // without scraping walls; gracefully fall back for narrow corridors.
        val wideR = r + min(tw, th) * 0.8
        val midR = r + 4.0
        var activeClearance = wideR
        val cellPath = findGridPath(mask, w, h, tw, th, startCol, startRow, goalCol, goalRow, wideR)
            ?: run {
                activeClearance = midR
                findGridPath(mask, w, h, tw, th, startCol, startRow, goalCol, goalRow, midR)
            }
            ?: run {
                activeClearance = r
                findGridPath(mask, w, h, tw, th, startCol, startRow, goalCol, goalRow, r)
            }
            ?: run {
                activeClearance = 0.0
                findGridPath(mask, w, h, tw, th, startCol, startRow, goalCol, goalRow, 0.0)
            }
            ?: return null

        val rawPoints = ArrayList<Position>(cellPath.size + 2)
        rawPoints.add(start)
        for (i in 1 until cellPath.size - 1) {
            val idx = cellPath[i]
            val c = idx % w
            val row = idx / w
            val cx = (c + 0.5) * tw
            val cy = (row + 0.5) * th
            val out = DoubleArray(2)
            mask.clampCircleToPlayable(cx, cy, r, tw, th, cx, cy, out)
            rawPoints.add(Position(out[0], out[1]))
        }
        rawPoints.add(clampedEnd)

        // Line-of-sight string-pulling with corridor clearance margin around N/L corners.
        val pullClearance = max(r, activeClearance)
        val pulled = ArrayList<Position>(rawPoints.size)
        pulled.add(rawPoints[0])
        var anchor = 0
        while (anchor < rawPoints.lastIndex) {
            var farthest = anchor + 1
            var probe = rawPoints.lastIndex
            while (probe > anchor + 1) {
                if (isSegmentClear(rawPoints[anchor], rawPoints[probe], pullClearance, map, mask)) {
                    farthest = probe
                    break
                }
                probe--
            }
            pulled.add(rawPoints[farthest])
            anchor = farthest
        }
        return if (pulled.size > 1) pulled.subList(1, pulled.size) else pulled
    }

    /**
     * Clamps a bomber break-away destination inside [map.playableZoneMask] so attacking bombers
     * never veer into locked or void tiles during post-drop turnaround.
     */
    fun clampBomberBreakaway(
        unitPos: Position,
        desiredBreakaway: Position,
        radius: Double,
        map: MapDefinition,
    ): Position {
        val mask = map.playableZoneMask ?: return desiredBreakaway
        if (mask.isFullOpen) return desiredBreakaway
        val tw = map.tileWidth
        val th = map.tileHeight
        if (mask.isCircleInsidePlayable(desiredBreakaway.x, desiredBreakaway.y, radius, tw, th)) {
            return desiredBreakaway
        }
        // Step back along the breakaway ray toward unitPos until inside the playable zone.
        var best: Position? = null
        for (step in 10 downTo 1) {
            val t = step / 10.0
            val px = unitPos.x + (desiredBreakaway.x - unitPos.x) * t
            val py = unitPos.y + (desiredBreakaway.y - unitPos.y) * t
            if (mask.isCircleInsidePlayable(px, py, radius, tw, th)) {
                best = Position(px, py)
                break
            }
        }
        if (best != null) return best
        // Try rotating away by +/- 45/90/135 degrees inside the playable corridor.
        val baseAngle = kotlin.math.atan2(desiredBreakaway.y - unitPos.y, desiredBreakaway.x - unitPos.x)
        val offsets = doubleArrayOf(0.785398, -0.785398, 1.570796, -1.570796, 2.356194, -2.356194, Math.PI)
        val dists = doubleArrayOf(240.0, 140.0, 80.0, 40.0)
        for (d in dists) {
            for (angOff in offsets) {
                val a = baseAngle + angOff
                val px = unitPos.x + kotlin.math.cos(a) * d
                val py = unitPos.y + kotlin.math.sin(a) * d
                if (mask.isCircleInsidePlayable(px, py, radius, tw, th)) {
                    return Position(px, py)
                }
            }
        }
        return unitPos
    }

    private fun clampTargetInsideMask(
        target: Position,
        fallback: Position,
        radius: Double,
        tw: Int,
        th: Int,
        mask: PlayableZoneMask,
    ): Position? {
        if (mask.isCircleInsidePlayable(target.x, target.y, radius, tw, th)) {
            return target
        }
        if (!mask.isPlayableWorldPoint(target.x, target.y, tw, th)) {
            return null
        }
        val out = DoubleArray(2)
        mask.clampCircleToPlayable(target.x, target.y, radius, tw, th, fallback.x, fallback.y, out)
        val candidate = Position(out[0], out[1])
        return if (mask.isPlayableWorldPoint(candidate.x, candidate.y, tw, th)) candidate else target
    }

    private fun findGridPath(
        mask: PlayableZoneMask,
        w: Int,
        h: Int,
        tw: Int,
        th: Int,
        startCol: Int,
        startRow: Int,
        goalCol: Int,
        goalRow: Int,
        clearanceRadius: Double,
    ): IntArray? {
        val total = w * h
        val startIdx = startRow * w + startCol
        val goalIdx = goalRow * w + goalCol
        if (!mask.isPlayableIndex(startIdx) || !mask.isPlayableIndex(goalIdx)) return null
        if (startIdx == goalIdx) return intArrayOf(startIdx)

        val cellSafe = if (clearanceRadius > 1e-3) {
            BooleanArray(total) { idx ->
                if (!mask.isPlayableIndex(idx)) false
                else if (idx == startIdx || idx == goalIdx) true
                else {
                    val c = idx % w
                    val r = idx / w
                    mask.isCircleInsidePlayable((c + 0.5) * tw, (r + 0.5) * th, clearanceRadius, tw, th)
                }
            }
        } else null

        val gScore = DoubleArray(total) { Double.POSITIVE_INFINITY }
        val cameFrom = IntArray(total) { -1 }
        val closed = BooleanArray(total)
        gScore[startIdx] = 0.0

        data class Node(val idx: Int, val f: Double)
        val open = PriorityQueue<Node>(64, compareBy<Node> { it.f }.thenBy { it.idx })
        open.add(Node(startIdx, octileHeuristic(startCol, startRow, goalCol, goalRow)))

        while (open.isNotEmpty()) {
            val cur = open.poll()
            val u = cur.idx
            if (closed[u]) continue
            if (u == goalIdx) {
                var count = 0
                var p = goalIdx
                while (p != -1) {
                    count++
                    p = cameFrom[p]
                }
                val path = IntArray(count)
                p = goalIdx
                for (i in count - 1 downTo 0) {
                    path[i] = p
                    p = cameFrom[p]
                }
                return path
            }
            closed[u] = true
            val uc = u % w
            val ur = u / w
            val ug = gScore[u]
            for (d in 0 until 8) {
                val nc = uc + DX[d]
                val nr = ur + DY[d]
                if (nc !in 0 until w || nr !in 0 until h) continue
                val nIdx = nr * w + nc
                if (closed[nIdx] || !mask.isPlayableIndex(nIdx)) continue
                if (cellSafe != null && !cellSafe[nIdx]) continue
                // Prevent diagonal corner cutting across non-playable tiles.
                if (d >= 4) {
                    val adj1 = ur * w + nc
                    val adj2 = nr * w + uc
                    if (!mask.isPlayableIndex(adj1) || !mask.isPlayableIndex(adj2)) continue
                    if (cellSafe != null && (!cellSafe[adj1] || !cellSafe[adj2])) continue
                }
                val ng = ug + STEP_COST[d]
                if (ng < gScore[nIdx]) {
                    gScore[nIdx] = ng
                    cameFrom[nIdx] = u
                    open.add(Node(nIdx, ng + octileHeuristic(nc, nr, goalCol, goalRow)))
                }
            }
        }
        return null
    }

    private fun octileHeuristic(c1: Int, r1: Int, c2: Int, r2: Int): Double {
        val dx = kotlin.math.abs(c1 - c2).toDouble()
        val dy = kotlin.math.abs(r1 - r2).toDouble()
        return max(dx, dy) + 0.4142135623730951 * min(dx, dy)
    }
}
