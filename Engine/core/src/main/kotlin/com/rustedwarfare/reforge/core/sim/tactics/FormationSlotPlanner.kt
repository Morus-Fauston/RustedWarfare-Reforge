package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.FormationAssignmentStrategy
import com.rustedwarfare.reforge.core.sim.FormationShape
import com.rustedwarfare.reforge.core.sim.FormationSpec
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

data class FormationMemberInput(
    val unitId: String,
    val position: Position,
    val movementType: MovementType,
    val outerRadius: Double,
    val roleRank: Int,
)

data class FormationSlotAssignment(
    val unitId: String,
    val slotPosition: Position,
    val facingAngle: Double,
    val movementType: MovementType,
    val outerRadius: Double,
    val reachable: Boolean,
    val unplacedReason: String? = if (reachable) null else "blocked-no-valid-slot",
)

data class FormationPlanResult(
    val lineStart: Position,
    val lineEnd: Position,
    val midpoint: Position,
    val facingAngle: Double,
    val assignments: List<FormationSlotAssignment>,
)

/**
 * Deterministic orthogonal formation slot planner (`ADR-026`).
 *
 * - Zero unit-ID hardcoding; consumes [UnitTacticalCapabilities] profiles only.
 * - Uses [ScreenPlane] heading convention (`0° = North (0,-1)`, `90° = East (1,0)`).
 * - Independent of input selection ordering (canonicalizes ties by `unitId`).
 * - Spatial-hash occupancy prevents `O(N^2)` slot scans and enforces air same-layer spacing
 *   independently from ground layers.
 * - Supports full outer-envelope fog-safe preview via [fogSafePassable].
 */
object FormationSlotPlanner {
    private class SlotSpatialHash(private val cellSize: Double, expectedCount: Int) {
        private val invCellSize = 1.0 / cellSize
        private val bucketCount: Int = run {
            var p = 64
            val target = max(64, expectedCount * 4)
            while (p < target) p = p shl 1
            p
        }
        private val bucketMask = bucketCount - 1
        private val head = IntArray(bucketCount).apply { fill(-1) }
        private var xs = DoubleArray(max(32, expectedCount))
        private var ys = DoubleArray(max(32, expectedCount))
        private var rs = DoubleArray(max(32, expectedCount))
        private var next = IntArray(max(32, expectedCount))
        private var size = 0
        private var maxStoredRadius = 0.0

        private fun bucketOf(cx: Int, cy: Int): Int = ((cx * 73856093) xor (cy * 19349663)) and bucketMask

        fun add(pos: Position, radius: Double) {
            if (size == xs.size) {
                val n = xs.size * 2
                xs = xs.copyOf(n)
                ys = ys.copyOf(n)
                rs = rs.copyOf(n)
                next = next.copyOf(n)
            }
            val idx = size++
            val px = pos.x
            val py = pos.y
            val cx = floor(px * invCellSize).toInt()
            val cy = floor(py * invCellSize).toInt()
            xs[idx] = px
            ys[idx] = py
            rs[idx] = radius
            if (radius > maxStoredRadius) maxStoredRadius = radius
            val b = bucketOf(cx, cy)
            next[idx] = head[b]
            head[b] = idx
        }

        fun overlaps(px: Double, py: Double, radius: Double): Boolean {
            if (size == 0) return false
            val reach = radius + maxStoredRadius
            val inv = invCellSize
            val minCx = floor((px - reach) * inv).toInt()
            val maxCx = floor((px + reach) * inv).toInt()
            val minCy = floor((py - reach) * inv).toInt()
            val maxCy = floor((py + reach) * inv).toInt()
            val mask = bucketMask
            val headArr = head
            val xArr = xs
            val yArr = ys
            val rArr = rs
            val nextArr = next
            var qy = minCy
            while (qy <= maxCy) {
                val hy = qy * 19349663
                var qx = minCx
                while (qx <= maxCx) {
                    var idx = headArr[((qx * 73856093) xor hy) and mask]
                    while (idx >= 0) {
                        val minD = radius + rArr[idx]
                        val ddx = px - xArr[idx]
                        val ddy = py - yArr[idx]
                        if (ddx * ddx + ddy * ddy < minD * minD) return true
                        idx = nextArr[idx]
                    }
                    qx++
                }
                qy++
            }
            return false
        }
    }

    fun memberInputsFromObservations(
        units: Collection<UnitObservation>,
        definitions: Map<String, UnitDefinition>,
    ): List<FormationMemberInput> {
        if (units.isEmpty()) return emptyList()
        val ordered = units.sortedBy { it.unitId }
        val profiles = ArrayList<Pair<UnitObservation, UnitTacticalProfile>>(ordered.size)
        var minDur = Double.POSITIVE_INFINITY
        var maxDur = Double.NEGATIVE_INFINITY
        var minRng = Double.POSITIVE_INFINITY
        var maxRng = Double.NEGATIVE_INFINITY
        var anyArmed = false

        for (u in ordered) {
            val def = definitions[u.typeId] ?: continue
            if (!def.movement.joinsGroup || def.movement.ignoreMoves) continue
            val prof = UnitTacticalCapabilities.extract(def)
            profiles.add(u to prof)
            if (prof.isArmed) {
                anyArmed = true
                if (prof.effectiveMaxRange < minRng) minRng = prof.effectiveMaxRange
                if (prof.effectiveMaxRange > maxRng) maxRng = prof.effectiveMaxRange
                if (prof.totalDurability < minDur) minDur = prof.totalDurability
                if (prof.totalDurability > maxDur) maxDur = prof.totalDurability
            }
        }
        val hasDurGradient = anyArmed && minDur.isFinite() && maxDur.isFinite() && (maxDur > minDur * 1.15 + 1e-3)
        val hasRngGradient = anyArmed && minRng.isFinite() && maxRng.isFinite() && (maxRng > minRng + 20.0)

        return profiles.map { (u, prof) ->
            val rank = if (!prof.isArmed) {
                3
            } else {
                val fragility = if (hasDurGradient) {
                    (1.0 - (prof.totalDurability - minDur) / max(1.0, maxDur - minDur)).coerceIn(0.0, 1.0)
                } else 0.0
                val rangedness = if (hasRngGradient) {
                    ((prof.effectiveMaxRange - minRng) / max(1.0, maxRng - minRng)).coerceIn(0.0, 1.0)
                } else 0.0
                val rearWeight = when {
                    hasDurGradient && hasRngGradient -> (0.60 * fragility + 0.40 * rangedness).coerceIn(0.0, 1.0)
                    hasDurGradient -> fragility
                    hasRngGradient -> rangedness
                    else -> 0.0
                }
                when {
                    rearWeight <= 0.25 -> 0
                    rearWeight <= 0.65 -> 1
                    else -> 2
                }
            }
            FormationMemberInput(
                unitId = u.unitId,
                position = u.position,
                movementType = prof.movementType,
                outerRadius = prof.outerRadius,
                roleRank = rank,
            )
        }
    }

    fun fogSafePassable(
        observation: PlayerObservation,
        mapWidth: Double,
        mapHeight: Double,
    ): (Position, MovementType, Double) -> Boolean {
        val tw = observation.tileWidth.coerceAtLeast(1)
        val th = observation.tileHeight.coerceAtLeast(1)
        val wTiles = observation.mapWidthTiles
        val hTiles = observation.mapHeightTiles
        return { pos, mt, radius ->
            val r = radius.coerceAtLeast(0.0)
            if (!pos.x.isFinite() || !pos.y.isFinite() || !MapBounds.contains(mapWidth, mapHeight, pos, r)) {
                false
            } else if (mt == MovementType.AIR || wTiles <= 0 || hTiles <= 0) {
                true
            } else {
                val minCol = floor((pos.x - r) / tw).toInt().coerceIn(0, wTiles - 1)
                val maxCol = floor((pos.x + r) / tw).toInt().coerceIn(0, wTiles - 1)
                val minRow = floor((pos.y - r) / th).toInt().coerceIn(0, hTiles - 1)
                val maxRow = floor((pos.y + r) / th).toInt().coerceIn(0, hTiles - 1)
                var passable = true
                var row = minRow
                while (row <= maxRow && passable) {
                    var col = minCol
                    while (col <= maxCol) {
                        if (observation.isCellKnown(col, row)) {
                            if (!observation.isKnownTerrainPassable(col, row, mt) ||
                                observation.hasKnownAuthorizedBuildingCell(col, row)
                            ) {
                                passable = false
                                break
                            }
                        }
                        col++
                    }
                    row++
                }
                passable
            }
        }
    }

    fun plan(
        members: List<FormationMemberInput>,
        spec: FormationSpec,
        mapWidth: Double,
        mapHeight: Double,
        isPassable: (Position, MovementType, Double) -> Boolean,
    ): FormationPlanResult {
        if (members.isEmpty()) {
            val mid = Position((spec.lineStart.x + spec.lineEnd.x) * 0.5, (spec.lineStart.y + spec.lineEnd.y) * 0.5)
            return FormationPlanResult(spec.lineStart, spec.lineEnd, mid, 0.0, emptyList())
        }
        val memberCount = members.size
        val dx = spec.lineEnd.x - spec.lineStart.x
        val dy = spec.lineEnd.y - spec.lineStart.y
        val rawLen = hypot(dx, dy)
        val mid = Position((spec.lineStart.x + spec.lineEnd.x) * 0.5, (spec.lineStart.y + spec.lineEnd.y) * 0.5)

        // Always reduce centroid and domain buckets in canonical ascending unitId order so floating-point
        // summation never flips normal orientation or slot assignments across arbitrary input permutations.
        var alreadySorted = true
        for (i in 1 until memberCount) {
            if (members[i - 1].unitId > members[i].unitId) {
                alreadySorted = false
                break
            }
        }
        val sourceMembers = if (!alreadySorted) {
            members.toTypedArray().also { arr -> java.util.Arrays.sort(arr) { a, b -> a.unitId.compareTo(b.unitId) } }
        } else null
        var cx = 0.0
        var cy = 0.0
        var maxRadius = 8.0
        val byDomain = arrayOfNulls<ArrayList<FormationMemberInput>>(MovementType.entries.size)
        var groundCount = 0
        var airCount = 0
        for (i in 0 until memberCount) {
            val m = if (sourceMembers != null) sourceMembers[i] else members[i]
            cx += m.position.x
            cy += m.position.y
            if (m.outerRadius > maxRadius) maxRadius = m.outerRadius
            val ord = m.movementType.ordinal
            val bucket = byDomain[ord] ?: ArrayList<FormationMemberInput>(minOf(memberCount, 64)).also { byDomain[ord] = it }
            bucket.add(m)
            if (m.movementType == MovementType.AIR) airCount++ else groundCount++
        }
        cx /= memberCount
        cy /= memberCount

        val tx: Double
        val ty: Double
        if (rawLen < 1e-3) {
            val toMidX = mid.x - cx
            val toMidY = mid.y - cy
            val toMidLen = hypot(toMidX, toMidY)
            if (toMidLen >= 1e-3) {
                tx = -toMidY / toMidLen
                ty = toMidX / toMidLen
            } else {
                tx = 1.0
                ty = 0.0
            }
        } else {
            tx = dx / rawLen
            ty = dy / rawLen
        }

        var nx = -ty
        var ny = tx
        val approachX = mid.x - cx
        val approachY = mid.y - cy
        if (approachX * nx + approachY * ny < -1e-6) {
            nx = -nx
            ny = -ny
        }
        if (spec.flipFacing) {
            nx = -nx
            ny = -ny
        }
        // ScreenPlane heading: 0° = North (0,-1), 90° = East (1,0), 180° = South (0,1), 270° = West (-1,0).
        val facingAngle = ScreenPlane.normalize(Math.toDegrees(atan2(nx, -ny)))

        val baseSpacingStep = max(12.0, maxRadius * 2.0 * spec.spacing.multiplier)
        val effectiveWidth = max(rawLen, baseSpacingStep * max(1.0, sqrt(memberCount.toDouble())))

        val allAssignments = ArrayList<FormationSlotAssignment>(memberCount)
        val cellSize = max(24.0, maxRadius * 3.5)
        val occupiedGround = if (groundCount > 0) SlotSpatialHash(cellSize, groundCount) else null
        val occupiedAir = if (airCount > 0) SlotSpatialHash(cellSize, airCount) else null

        for (ord in byDomain.indices) {
            val domainMembers = byDomain[ord] ?: continue
            val mt = domainMembers[0].movementType
            val occupancy = checkNotNull(if (mt == MovementType.AIR) occupiedAir else occupiedGround)
            planDomain(
                domainMembers = domainMembers,
                mid = mid,
                tx = tx,
                ty = ty,
                nx = nx,
                ny = ny,
                effectiveWidth = effectiveWidth,
                shape = spec.shape,
                spacingMultiplier = spec.spacing.multiplier,
                strategy = spec.assignment,
                facingAngle = facingAngle,
                mapWidth = mapWidth,
                mapHeight = mapHeight,
                isPassable = isPassable,
                occupancy = occupancy,
                outAssignments = allAssignments,
            )
        }

        return FormationPlanResult(
            lineStart = spec.lineStart,
            lineEnd = spec.lineEnd,
            midpoint = mid,
            facingAngle = facingAngle,
            assignments = allAssignments,
        )
    }

    private data class CandidateSlot(
        val position: Position,
        val row: Int,
        val col: Int,
        val lateral: Double,
        val reachable: Boolean,
    )

    private fun planDomain(
        domainMembers: List<FormationMemberInput>,
        mid: Position,
        tx: Double,
        ty: Double,
        nx: Double,
        ny: Double,
        effectiveWidth: Double,
        shape: FormationShape,
        spacingMultiplier: Double,
        strategy: FormationAssignmentStrategy,
        facingAngle: Double,
        mapWidth: Double,
        mapHeight: Double,
        isPassable: (Position, MovementType, Double) -> Boolean,
        occupancy: SlotSpatialHash,
        outAssignments: ArrayList<FormationSlotAssignment>,
    ) {
        val count = domainMembers.size
        val mt = domainMembers[0].movementType
        var domainMaxR = 6.0
        for (i in 0 until count) {
            if (domainMembers[i].outerRadius > domainMaxR) domainMaxR = domainMembers[i].outerRadius
        }
        val nominalStep = max(12.0, domainMaxR * 2.0 * spacingMultiplier)
        val colsPerRow = when (shape) {
            FormationShape.LINE -> count
            FormationShape.COLUMN -> minOf(count, max(1, (effectiveWidth / nominalStep).toInt().coerceAtMost(2)))
            FormationShape.RECTANGLE -> max(1, floor(effectiveWidth / nominalStep).toInt() + 1).coerceAtMost(count)
        }

        if (strategy == FormationAssignmentStrategy.NEAREST_MIN_CROSS && count < 64) {
            val sortedSmall = domainMembers.toTypedArray()
            java.util.Arrays.sort(sortedSmall) { a, b -> a.unitId.compareTo(b.unitId) }
            val slots = generateUniformSlots(
                count = count,
                mt = mt,
                slotRadius = domainMaxR,
                colsPerRow = colsPerRow,
                step = nominalStep,
                mid = mid,
                tx = tx,
                ty = ty,
                nx = nx,
                ny = ny,
                mapWidth = mapWidth,
                mapHeight = mapHeight,
                isPassable = isPassable,
                occupancy = occupancy,
            )
            val usedSlots = BooleanArray(count)
            for (i in 0 until count) {
                val m = sortedSmall[i]
                var bestIdx = -1
                var bestDist2 = Double.POSITIVE_INFINITY
                for (si in 0 until count) {
                    if (usedSlots[si]) continue
                    val s = slots[si]
                    val ddx = m.position.x - s.position.x
                    val ddy = m.position.y - s.position.y
                    val d2 = ddx * ddx + ddy * ddy + if (s.reachable) 0.0 else 1e12
                    if (d2 < bestDist2) {
                        bestDist2 = d2
                        bestIdx = si
                    }
                }
                usedSlots[bestIdx] = true
                val chosen = slots[bestIdx]
                outAssignments.add(
                    FormationSlotAssignment(
                        unitId = m.unitId,
                        slotPosition = chosen.position,
                        facingAngle = facingAngle,
                        movementType = m.movementType,
                        outerRadius = m.outerRadius,
                        reachable = chosen.reachable,
                    ),
                )
            }
            return
        }

        // Zero-boxing O(N log N) row-by-row geometric assignment:
        // domainMembers is already canonicalized in ascending unitId order, so index order is the exact unitId tie-break.
        // Precompute depth/lateral projections once and sort primitive IntArray indices with merge+insertion sort.
        val roleLayered = strategy == FormationAssignmentStrategy.ROLE_LAYERED
        val midX = mid.x
        val midY = mid.y
        val order = IntArray(count)
        val scratch = IntArray(count)
        val depthKeys = DoubleArray(count)
        val latKeys = DoubleArray(count)
        val ranks = if (roleLayered) IntArray(count) else null
        for (i in 0 until count) {
            order[i] = i
            val m = domainMembers[i]
            val rx = m.position.x - midX
            val ry = m.position.y - midY
            depthKeys[i] = rx * nx + ry * ny
            latKeys[i] = rx * tx + ry * ty
            if (ranks != null) ranks[i] = m.roleRank
        }
        sortIndicesByDepth(order, scratch, 0, count, ranks, depthKeys)

        val laterals = DoubleArray(colsPerRow)
        var cursor = 0
        var depthOffset = 0.0
        var prevRowMaxR = 0.0
        while (cursor < count) {
            val rowSize = minOf(colsPerRow, count - cursor)
            if (rowSize > 1) {
                sortIndicesByLateral(order, scratch, cursor, cursor + rowSize, latKeys)
            }
            var rowMaxR = 6.0
            for (i in 0 until rowSize) {
                val r = domainMembers[order[cursor + i]].outerRadius
                if (r > rowMaxR) rowMaxR = r
            }
            if (cursor > 0) {
                depthOffset += max(12.0, (prevRowMaxR + rowMaxR) * spacingMultiplier)
            }
            laterals[0] = 0.0
            var totalRowWidth = 0.0
            for (i in 1 until rowSize) {
                val gap = max(
                    12.0,
                    (domainMembers[order[cursor + i - 1]].outerRadius + domainMembers[order[cursor + i]].outerRadius) * spacingMultiplier,
                )
                totalRowWidth += gap
                laterals[i] = totalRowWidth
            }
            val halfW = totalRowWidth * 0.5
            for (i in 0 until rowSize) {
                val m = domainMembers[order[cursor + i]]
                val lat = laterals[i] - halfW
                val rad = m.outerRadius.coerceAtLeast(6.0)
                val step = max(12.0, rad * 2.0 * spacingMultiplier)
                val ideal = Position(
                    (midX + tx * lat - nx * depthOffset).coerceIn(rad + 2.0, max(rad + 2.0, mapWidth - rad - 2.0)),
                    (midY + ty * lat - ny * depthOffset).coerceIn(rad + 2.0, max(rad + 2.0, mapHeight - rad - 2.0)),
                )
                val resolved = resolvePassableSlot(
                    ideal = ideal,
                    mt = mt,
                    radius = rad,
                    tx = tx,
                    ty = ty,
                    nx = nx,
                    ny = ny,
                    step = step,
                    isPassable = isPassable,
                    occupancy = occupancy,
                )
                if (resolved != null) {
                    occupancy.add(resolved, rad)
                    outAssignments.add(
                        FormationSlotAssignment(
                            unitId = m.unitId,
                            slotPosition = resolved,
                            facingAngle = facingAngle,
                            movementType = m.movementType,
                            outerRadius = m.outerRadius,
                            reachable = true,
                        ),
                    )
                } else {
                    outAssignments.add(
                        FormationSlotAssignment(
                            unitId = m.unitId,
                            slotPosition = ideal,
                            facingAngle = facingAngle,
                            movementType = m.movementType,
                            outerRadius = m.outerRadius,
                            reachable = false,
                        ),
                    )
                }
            }
            prevRowMaxR = rowMaxR
            cursor += rowSize
        }
    }

    private fun compareDepthIndex(a: Int, b: Int, ranks: IntArray?, depthKeys: DoubleArray): Int {
        if (ranks != null) {
            val rc = Integer.compare(ranks[a], ranks[b])
            if (rc != 0) return rc
        }
        val dc = java.lang.Double.compare(depthKeys[b], depthKeys[a])
        return if (dc != 0) dc else Integer.compare(a, b)
    }

    private fun sortIndicesByDepth(
        indices: IntArray,
        scratch: IntArray,
        from: Int,
        to: Int,
        ranks: IntArray?,
        depthKeys: DoubleArray,
    ) {
        val len = to - from
        if (len <= 16) {
            for (i in from + 1 until to) {
                val key = indices[i]
                var j = i - 1
                while (j >= from && compareDepthIndex(indices[j], key, ranks, depthKeys) > 0) {
                    indices[j + 1] = indices[j]
                    j--
                }
                indices[j + 1] = key
            }
            return
        }
        val midIdx = (from + to) ushr 1
        sortIndicesByDepth(indices, scratch, from, midIdx, ranks, depthKeys)
        sortIndicesByDepth(indices, scratch, midIdx, to, ranks, depthKeys)
        if (compareDepthIndex(indices[midIdx - 1], indices[midIdx], ranks, depthKeys) <= 0) return
        var l = from
        var r = midIdx
        var k = from
        while (l < midIdx && r < to) {
            if (compareDepthIndex(indices[l], indices[r], ranks, depthKeys) <= 0) {
                scratch[k++] = indices[l++]
            } else {
                scratch[k++] = indices[r++]
            }
        }
        while (l < midIdx) scratch[k++] = indices[l++]
        while (r < to) scratch[k++] = indices[r++]
        System.arraycopy(scratch, from, indices, from, len)
    }

    private fun compareLateralIndex(a: Int, b: Int, latKeys: DoubleArray): Int {
        val lc = java.lang.Double.compare(latKeys[a], latKeys[b])
        return if (lc != 0) lc else Integer.compare(a, b)
    }

    private fun sortIndicesByLateral(
        indices: IntArray,
        scratch: IntArray,
        from: Int,
        to: Int,
        latKeys: DoubleArray,
    ) {
        val len = to - from
        if (len <= 16) {
            for (i in from + 1 until to) {
                val key = indices[i]
                var j = i - 1
                while (j >= from && compareLateralIndex(indices[j], key, latKeys) > 0) {
                    indices[j + 1] = indices[j]
                    j--
                }
                indices[j + 1] = key
            }
            return
        }
        val midIdx = (from + to) ushr 1
        sortIndicesByLateral(indices, scratch, from, midIdx, latKeys)
        sortIndicesByLateral(indices, scratch, midIdx, to, latKeys)
        if (compareLateralIndex(indices[midIdx - 1], indices[midIdx], latKeys) <= 0) return
        var l = from
        var r = midIdx
        var k = from
        while (l < midIdx && r < to) {
            if (compareLateralIndex(indices[l], indices[r], latKeys) <= 0) {
                scratch[k++] = indices[l++]
            } else {
                scratch[k++] = indices[r++]
            }
        }
        while (l < midIdx) scratch[k++] = indices[l++]
        while (r < to) scratch[k++] = indices[r++]
        System.arraycopy(scratch, from, indices, from, len)
    }

    private fun generateUniformSlots(
        count: Int,
        mt: MovementType,
        slotRadius: Double,
        colsPerRow: Int,
        step: Double,
        mid: Position,
        tx: Double,
        ty: Double,
        nx: Double,
        ny: Double,
        mapWidth: Double,
        mapHeight: Double,
        isPassable: (Position, MovementType, Double) -> Boolean,
        occupancy: SlotSpatialHash,
    ): List<CandidateSlot> {
        val numRows = ceil(count.toDouble() / colsPerRow).toInt()
        val slots = ArrayList<CandidateSlot>(count)
        for (r in 0 until numRows) {
            val remaining = count - slots.size
            val inThisRow = minOf(colsPerRow, remaining)
            val rowWidth = (inThisRow - 1) * step
            for (c in 0 until inThisRow) {
                val lat = -rowWidth * 0.5 + c * step
                val depth = -r * step
                val ideal = Position(
                    (mid.x + tx * lat + nx * depth).coerceIn(slotRadius + 2.0, max(slotRadius + 2.0, mapWidth - slotRadius - 2.0)),
                    (mid.y + ty * lat + ny * depth).coerceIn(slotRadius + 2.0, max(slotRadius + 2.0, mapHeight - slotRadius - 2.0)),
                )
                val resolved = resolvePassableSlot(
                    ideal = ideal,
                    mt = mt,
                    radius = slotRadius,
                    tx = tx,
                    ty = ty,
                    nx = nx,
                    ny = ny,
                    step = step,
                    isPassable = isPassable,
                    occupancy = occupancy,
                )
                if (resolved != null) {
                    occupancy.add(resolved, slotRadius)
                    slots.add(CandidateSlot(resolved, r, c, lat, reachable = true))
                } else {
                    slots.add(CandidateSlot(ideal, r, c, lat, reachable = false))
                }
            }
        }
        return slots
    }

    private fun tryCandidateSlot(
        px: Double,
        py: Double,
        mt: MovementType,
        radius: Double,
        isPassable: (Position, MovementType, Double) -> Boolean,
        occupancy: SlotSpatialHash,
    ): Position? {
        if (occupancy.overlaps(px, py, radius)) return null
        val candidate = Position(px, py)
        return if (isPassable(candidate, mt, radius)) candidate else null
    }

    private fun resolvePassableSlot(
        ideal: Position,
        mt: MovementType,
        radius: Double,
        tx: Double,
        ty: Double,
        nx: Double,
        ny: Double,
        step: Double,
        isPassable: (Position, MovementType, Double) -> Boolean,
        occupancy: SlotSpatialHash,
    ): Position? {
        if (!occupancy.overlaps(ideal.x, ideal.y, radius) && isPassable(ideal, mt, radius)) return ideal
        val ix = ideal.x
        val iy = ideal.y
        for (ring in 1..6) {
            val d = ring * step
            val ndx = nx * d
            val ndy = ny * d
            val tdx = tx * d
            val tdy = ty * d
            tryCandidateSlot(ix - ndx, iy - ndy, mt, radius, isPassable, occupancy)?.let { return it }
            tryCandidateSlot(ix + tdx, iy + tdy, mt, radius, isPassable, occupancy)?.let { return it }
            tryCandidateSlot(ix - tdx, iy - tdy, mt, radius, isPassable, occupancy)?.let { return it }
            tryCandidateSlot(ix - ndx + tdx, iy - ndy + tdy, mt, radius, isPassable, occupancy)?.let { return it }
            tryCandidateSlot(ix - ndx - tdx, iy - ndy - tdy, mt, radius, isPassable, occupancy)?.let { return it }
            tryCandidateSlot(ix + ndx, iy + ndy, mt, radius, isPassable, occupancy)?.let { return it }
        }
        return null
    }
}
