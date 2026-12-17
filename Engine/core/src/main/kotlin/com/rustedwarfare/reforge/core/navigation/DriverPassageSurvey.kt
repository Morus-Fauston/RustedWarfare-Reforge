package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position

import java.util.WeakHashMap
import kotlin.math.floor

/** The supplemental driver-width rule handles straight single-file throats. Each tile read
 * costs one unit. A warm answer and an unfinished query belong to one authorized terrain. */
internal class DriverPassageSurvey private constructor(
    internal val maps: MutableMap<PlanningTerrain, MutableMap<Query, Progress>>,
    private val undo: PathSearchRollback?,
) {
    constructor() : this(WeakHashMap(), null)
    var shortOfBudget = false
        private set
    private fun unavailable(): NarrowPassage? { shortOfBudget = true; return null }
    internal data class Query(val x: Int, val y: Int, val width: Double)
    internal class Progress(val scan: Scan, var paid: Int = 0)
    fun fork(rollback: PathSearchRollback) = DriverPassageSurvey(maps, rollback)

    fun at(terrain: PlanningTerrain, point: Position, width: Double, budget: PathWorkBudget): NarrowPassage? {
        val x = floor(point.x / terrain.tileWidth).toInt()
        val y = floor(point.y / terrain.tileHeight).toInt()
        return at(terrain, x, y, width, budget)
    }

    fun at(terrain: PlanningTerrain, x: Int, y: Int, width: Double, budget: PathWorkBudget): NarrowPassage? {
        if (x !in 0 until terrain.widthTiles || y !in 0 until terrain.heightTiles) return null
        val key = Query(x, y, width)
        val map = maps[terrain] ?: run {
            if (budget.exhausted) return unavailable()
            hashMapOf<Query, Progress>().also { maps[terrain] = it; undo?.record { maps.remove(terrain) } }
        }
        val cursor = map[key] ?: run {
            if (budget.exhausted) return unavailable()
            Progress(Scan(key)).also { map[key] = it; undo?.record { map.remove(key) } }
        }
        val scan = cursor.scan
        val old = cursor.paid
        while ((!scan.finished || cursor.paid < scan.produced) && budget.take(1)) {
            if (cursor.paid == scan.produced) scan.next(terrain)
            cursor.paid++
        }
        // Publish each cell under the same terrain and width, with one unit of
        // work per index entry. The cursor and all index changes roll back together.
        if (scan.finished) while (cursor.paid >= scan.produced && cursor.paid - scan.produced < scan.throat.size && budget.take(1)) {
            val cell = scan.throat[cursor.paid - scan.produced]
            val alias = Query(cell.column, cell.row, width)
            val previous = map.put(alias, cursor)
            if (previous !== cursor) undo?.record { if (previous == null) map.remove(alias) else map[alias] = previous }
            cursor.paid++
        }
        if (old != cursor.paid) undo?.record { cursor.paid = old }
        return if (scan.finished && cursor.paid == scan.produced + scan.throat.size) scan.result else unavailable()
    }

    /** Pure work can survive a discarded step. The journaled cursor pays again before the
     * answer can affect gameplay, including on a different retry of the same failed step.
     * Zero-coroutine primitive state machine matching the exact 1-work-per-tile-read budget schedule. */
    internal class Scan(val query: Query) {
        var throat: List<PassageCell> = emptyList()
        var produced = 0
        var finished = false
        var result: NarrowPassage? = null

        internal var phase: Int = 0 // 0=init-axis, 1=lo, 2=hi, 3=mouth-scan, 4=mouth-flank-lo, 5=mouth-flank-hi, 6=build-cells, 7=done
        internal var axisIndex: Int = 0 // 0=horizontal, 1=vertical
        internal var along: Int = 0
        internal var cross: Int = 0
        internal var pitch: Double = 0.0
        internal var lo: Int = 0
        internal var hi: Int = 0
        internal var clearance: Double = 0.0
        internal var mouthDir: Int = -1
        internal var station: Int = 0
        internal var scanB: Int = 0
        internal var firstStation: Int = 0
        internal var endStation: Int = 0
        internal var buildA: Int = 0
        internal var buildB: Int = 0
        internal var cells: LinkedHashSet<PassageCell>? = null
        internal var index: ArrayList<PassageCell>? = null
        internal var cellHash: Int = 0

        private fun isOpen(terrain: PlanningTerrain, horizontal: Boolean, a: Int, b: Int): Boolean {
            val x = if (horizontal) a else b
            val y = if (horizontal) b else a
            return x in 0 until terrain.widthTiles && y in 0 until terrain.heightTiles && !terrain.isBlocked(x, y)
        }

        private fun nextAxisOrFinish() {
            if (axisIndex == 0) {
                axisIndex = 1
                phase = 0
            } else {
                phase = 7
            }
        }

        fun next(terrain: PlanningTerrain) {
            produced++
            while (true) {
                val horizontal = axisIndex == 0
                when (phase) {
                    0 -> {
                        along = if (horizontal) query.x else query.y
                        cross = if (horizontal) query.y else query.x
                        pitch = if (horizontal) terrain.tileHeight.toDouble() else terrain.tileWidth.toDouble()
                        lo = cross
                        hi = cross
                        if (!isOpen(terrain, horizontal, along, cross)) {
                            phase = 7
                        } else {
                            phase = 1
                        }
                        return
                    }
                    1 -> {
                        if ((hi - lo + 1.0) * pitch < query.width) {
                            val ok = isOpen(terrain, horizontal, along, lo - 1)
                            if (ok) lo-- else phase = 2
                            return
                        }
                        phase = 2
                    }
                    2 -> {
                        if ((hi - lo + 1.0) * pitch < query.width) {
                            val ok = isOpen(terrain, horizontal, along, hi + 1)
                            if (ok) {
                                hi++
                                return
                            }
                            clearance = (hi - lo + 1.0) * pitch
                            if (clearance >= query.width) {
                                nextAxisOrFinish()
                            } else {
                                mouthDir = -1
                                station = along - 1
                                scanB = lo
                                phase = 3
                            }
                            return
                        }
                        clearance = (hi - lo + 1.0) * pitch
                        if (clearance >= query.width) {
                            nextAxisOrFinish()
                        } else {
                            mouthDir = -1
                            station = along - 1
                            scanB = lo
                            phase = 3
                        }
                    }
                    3 -> {
                        val ok = isOpen(terrain, horizontal, station, scanB)
                        if (!ok) {
                            nextAxisOrFinish()
                        } else if (scanB < hi) {
                            scanB++
                        } else {
                            phase = 4
                        }
                        return
                    }
                    4 -> {
                        val ok = isOpen(terrain, horizontal, station, lo - 1)
                        if (ok) {
                            onMouthFound(terrain, horizontal)
                        } else {
                            phase = 5
                        }
                        return
                    }
                    5 -> {
                        val ok = isOpen(terrain, horizontal, station, hi + 1)
                        if (ok) {
                            onMouthFound(terrain, horizontal)
                        } else {
                            station += mouthDir
                            scanB = lo
                            phase = 3
                        }
                        return
                    }
                    6 -> {
                        if (buildA < endStation) {
                            val cell = if (horizontal) PassageCell(buildA, buildB) else PassageCell(buildB, buildA)
                            checkNotNull(cells).add(cell)
                            checkNotNull(index).add(cell)
                            cellHash += cell.hashCode()
                            if (buildB < hi) {
                                buildB++
                            } else {
                                buildA++
                                buildB = lo
                            }
                            return
                        }
                        val size = if (horizontal) terrain.tileWidth else terrain.tileHeight
                        val o1 = PassageOpening(horizontal, -1, firstStation.toDouble() * size, lo.toDouble() * pitch, (hi + 1.0) * pitch)
                        val o2 = PassageOpening(horizontal, 1, endStation.toDouble() * size, lo.toDouble() * pitch, (hi + 1.0) * pitch)
                        throat = checkNotNull(index)
                        result = NarrowPassage(checkNotNull(cells), listOf(o1, o2), clearance, terrain.tileWidth, terrain.tileHeight, cellHash)
                        cells = null
                        index = null
                        phase = 7
                    }
                    else -> {
                        finished = true
                        return
                    }
                }
            }
        }

        private fun onMouthFound(terrain: PlanningTerrain, horizontal: Boolean) {
            if (mouthDir == -1) {
                firstStation = station + 1
                mouthDir = 1
                station = along + 1
                scanB = lo
                phase = 3
            } else {
                endStation = station
                cells = LinkedHashSet()
                index = ArrayList()
                cellHash = 0
                buildA = firstStation
                buildB = lo
                if (buildA >= endStation) {
                    val size = if (horizontal) terrain.tileWidth else terrain.tileHeight
                    val o1 = PassageOpening(horizontal, -1, firstStation.toDouble() * size, lo.toDouble() * pitch, (hi + 1.0) * pitch)
                    val o2 = PassageOpening(horizontal, 1, endStation.toDouble() * size, lo.toDouble() * pitch, (hi + 1.0) * pitch)
                    throat = checkNotNull(index)
                    result = NarrowPassage(checkNotNull(cells), listOf(o1, o2), clearance, terrain.tileWidth, terrain.tileHeight, cellHash)
                    cells = null
                    index = null
                    phase = 7
                } else {
                    phase = 6
                }
            }
        }
    }
}
