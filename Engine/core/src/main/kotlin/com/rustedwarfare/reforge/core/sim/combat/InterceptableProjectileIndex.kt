package com.rustedwarfare.reforge.core.sim.combat
import kotlin.math.floor
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Step-scoped spatial bucket index for point-defense-eligible projectiles.
 * Rebuilt lazily at most once per step/mutation so point-defense checks avoid
 * full-list scans while preserving exact earliest-born tie-breaking determinism.
 */
internal class InterceptableProjectileIndex {
    private data class BucketEntry(val orderIndex: Int, val projectile: MutableProjectile)

    private val buckets = HashMap<Long, MutableList<BucketEntry>>()
    private val orderedEntries = ArrayList<BucketEntry>()
    private var indexedCount: Int = -1
    private var hasInterceptable: Boolean = false
    private var minBucketCx: Int = 0
    private var maxBucketCx: Int = -1
    private var minBucketCy: Int = 0
    private var maxBucketCy: Int = -1

    fun needsRebuild(projectiles: List<MutableProjectile>, dirty: Boolean): Boolean =
        dirty || indexedCount != projectiles.size

    fun rebuild(projectiles: List<MutableProjectile>) {
        buckets.clear()
        orderedEntries.clear()
        indexedCount = projectiles.size
        hasInterceptable = false
        var minCx = Int.MAX_VALUE
        var maxCx = Int.MIN_VALUE
        var minCy = Int.MAX_VALUE
        var maxCy = Int.MIN_VALUE
        for (i in projectiles.indices) {
            val shot = projectiles[i]
            if (!shot.alive || shot.instant || shot.nonDeflectable || shot.intercepted) continue
            hasInterceptable = true
            val cx = cellCoord(shot.position.x)
            val cy = cellCoord(shot.position.y)
            if (cx < minCx) minCx = cx
            if (cx > maxCx) maxCx = cx
            if (cy < minCy) minCy = cy
            if (cy > maxCy) maxCy = cy
            val entry = BucketEntry(i, shot)
            orderedEntries.add(entry)
            buckets.getOrPut(cellKey(cx, cy)) { ArrayList(4) }.add(entry)
        }
        if (hasInterceptable) {
            minBucketCx = minCx
            maxBucketCx = maxCx
            minBucketCy = minCy
            maxBucketCy = maxCy
        } else {
            minBucketCx = 0
            maxBucketCx = -1
            minBucketCy = 0
            maxBucketCy = -1
        }
    }

    fun findTarget(
        defender: MutableUnit,
        muzzle: Position,
        range: Double,
        units: Map<String, MutableUnit>,
        teams: Map<String, String?>,
    ): MutableProjectile? {
        if (!hasInterceptable || orderedEntries.isEmpty()) return null
        val rangeSquared = range * range
        val rawMinCx = cellCoordDouble(muzzle.x - range)
        val rawMaxCx = cellCoordDouble(muzzle.x + range)
        val rawMinCy = cellCoordDouble(muzzle.y - range)
        val rawMaxCy = cellCoordDouble(muzzle.y + range)
        if (rawMaxCx < minBucketCx.toDouble() || rawMinCx > maxBucketCx.toDouble() ||
            rawMaxCy < minBucketCy.toDouble() || rawMinCy > maxBucketCy.toDouble()
        ) {
            return null
        }
        val clampedMinCx = clampCoord(rawMinCx, minBucketCx, maxBucketCx)
        val clampedMaxCx = clampCoord(rawMaxCx, minBucketCx, maxBucketCx)
        val clampedMinCy = clampCoord(rawMinCy, minBucketCy, maxBucketCy)
        val clampedMaxCy = clampCoord(rawMaxCy, minBucketCy, maxBucketCy)
        if (clampedMinCx > clampedMaxCx || clampedMinCy > clampedMaxCy) return null

        val defenderTeam = teams[defender.ownerPlayerId]
        val spanX = clampedMaxCx.toLong() - clampedMinCx.toLong() + 1L
        val spanY = clampedMaxCy.toLong() - clampedMinCy.toLong() + 1L
        val cellThreshold = orderedEntries.size.toLong().coerceAtMost(buckets.size.toLong())
        // Avoid iterating huge bucket grids when range or coordinates span many cells: fall back to deterministic order scan.
        if (spanY > 0L && spanX > Long.MAX_VALUE / spanY || spanX * spanY > cellThreshold) {
            for (i in orderedEntries.indices) {
                val shot = orderedEntries[i].projectile
                if (matchesTarget(defender, defenderTeam, muzzle, rangeSquared, units, teams, shot)) {
                    return shot
                }
            }
            return null
        }

        var bestOrder = Int.MAX_VALUE
        var bestShot: MutableProjectile? = null
        for (cx in clampedMinCx..clampedMaxCx) {
            for (cy in clampedMinCy..clampedMaxCy) {
                val bucket = buckets[cellKey(cx, cy)] ?: continue
                for (j in bucket.indices) {
                    val entry = bucket[j]
                    if (entry.orderIndex >= bestOrder) break
                    val shot = entry.projectile
                    if (matchesTarget(defender, defenderTeam, muzzle, rangeSquared, units, teams, shot)) {
                        bestOrder = entry.orderIndex
                        bestShot = shot
                        break
                    }
                }
            }
        }
        return bestShot
    }

    private fun matchesTarget(
        defender: MutableUnit,
        defenderTeam: String?,
        muzzle: Position,
        rangeSquared: Double,
        units: Map<String, MutableUnit>,
        teams: Map<String, String?>,
        shot: MutableProjectile,
    ): Boolean {
        if (!shot.alive || shot.instant || shot.nonDeflectable || shot.intercepted) return false
        if (!(shot.age > 7f || shot.age > 2f && shot.speed > 8.0)) return false
        if (shot.height < -1.0) return false
        if (ScreenPlane.distanceSquared(muzzle, shot.position) >= rangeSquared) return false
        val targetOwner = units[shot.targetUnitId]?.ownerPlayerId
        val targetAllied = targetOwner != null &&
            (targetOwner == defender.ownerPlayerId || (defenderTeam != null && defenderTeam == teams[targetOwner]))
        val sourceOwner = shot.sourceOwnerId ?: units[shot.sourceUnitId]?.ownerPlayerId
        val sourceHostile = sourceOwner != null &&
            sourceOwner != defender.ownerPlayerId && (defenderTeam == null || defenderTeam != teams[sourceOwner])
        return targetAllied || sourceHostile
    }

    private companion object {
        const val CELL_SIZE = 128.0

        fun cellCoordDouble(worldCoord: Double): Double = floor(worldCoord / CELL_SIZE)

        fun cellCoord(worldCoord: Double): Int = cellCoordDouble(worldCoord).toInt()

        fun clampCoord(raw: Double, min: Int, max: Int): Int = when {
            raw.isNaN() -> min
            raw <= min.toDouble() -> min
            raw >= max.toDouble() -> max
            else -> raw.toInt()
        }

        fun cellKey(cx: Int, cy: Int): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xffff_ffffL)
    }
}
