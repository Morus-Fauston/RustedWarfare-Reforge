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
)

data class FormationPlanResult(
    val lineStart: Position,
    val lineEnd: Position,
    val midpoint: Position,
    val facingAngle: Double,
    val assignments: List<FormationSlotAssignment>,
)

/**
 * Deterministic orthogonal formation slot planner (`ENG-P032-004` / `ADR-026`).
 *
 * - Zero unit-ID hardcoding; consumes [UnitTacticalCapabilities] profiles only.
 * - Independent of input selection ordering (canonicalizes by `unitId`).
 * - Supports `O(N log N)` row/lateral assignment for large formations (`>= 64` units) and
 *   greedy min-distance matching for small/medium nearest-mode squads.
 * - Supports fog-safe preview via [fogSafePassable] without reading hidden enemy buildings.
 */
object FormationSlotPlanner {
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
            if (!pos.x.isFinite() || !pos.y.isFinite() || !MapBounds.contains(mapWidth, mapHeight, pos, radius)) {
                false
            } else if (mt == MovementType.AIR || wTiles <= 0 || hTiles <= 0) {
                true
            } else {
                val col = floor(pos.x / tw).toInt().coerceIn(0, wTiles - 1)
                val row = floor(pos.y / th).toInt().coerceIn(0, hTiles - 1)
                if (!observation.isCellKnown(col, row)) {
                    true
                } else {
                    observation.isKnownTerrainPassable(col, row, mt) &&
                        !observation.hasKnownAuthorizedBuildingCell(col, row)
                }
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
        val sortedMembers = members.sortedBy { it.unitId }
        var cx = 0.0
        var cy = 0.0
        var maxRadius = 8.0
        for (m in sortedMembers) {
            cx += m.position.x
            cy += m.position.y
            if (m.outerRadius > maxRadius) maxRadius = m.outerRadius
        }
        cx /= sortedMembers.size
        cy /= sortedMembers.size

        val dx = spec.lineEnd.x - spec.lineStart.x
        val dy = spec.lineEnd.y - spec.lineStart.y
        val rawLen = hypot(dx, dy)
        val mid = Position((spec.lineStart.x + spec.lineEnd.x) * 0.5, (spec.lineStart.y + spec.lineEnd.y) * 0.5)

        val tx: Double
        val ty: Double
        if (rawLen < 1e-3) {
            val toMidX = mid.x - cx
            val toMidY = mid.y - cy
            val toMidLen = hypot(toMidX, toMidY)
            if (toMidLen >= 1e-3) {
                // Perpendicular to approach vector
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

        // Right-hand normal (-ty, tx) vs (ty, -tx): pick the one aligned with approach vector (centroid -> mid)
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
        val facingAngle = Math.toDegrees(atan2(ny, nx))

        val spacingStep = max(12.0, maxRadius * 2.0 * spec.spacing.multiplier)
        val effectiveWidth = max(rawLen, spacingStep * max(1.0, sqrt(sortedMembers.size.toDouble())))

        val byDomain = LinkedHashMap<MovementType, MutableList<FormationMemberInput>>()
        for (m in sortedMembers) {
            byDomain.getOrPut(m.movementType) { mutableListOf() }.add(m)
        }

        val allAssignments = ArrayList<FormationSlotAssignment>(sortedMembers.size)
        val occupiedGround = ArrayList<Pair<Position, Double>>(sortedMembers.size)

        for ((mt, domainMembers) in byDomain) {
            val slots = generateDomainSlots(
                domainMembers = domainMembers,
                mid = mid,
                tx = tx,
                ty = ty,
                nx = nx,
                ny = ny,
                effectiveWidth = effectiveWidth,
                shape = spec.shape,
                spacingStep = spacingStep,
                mapWidth = mapWidth,
                mapHeight = mapHeight,
                isPassable = isPassable,
                occupiedGround = if (mt == MovementType.AIR) null else occupiedGround,
            )
            val domainAssignments = assignMembersToSlots(
                members = domainMembers,
                slots = slots,
                mid = mid,
                tx = tx,
                ty = ty,
                facingAngle = facingAngle,
                strategy = spec.assignment,
            )
            allAssignments.addAll(domainAssignments)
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

    private fun generateDomainSlots(
        domainMembers: List<FormationMemberInput>,
        mid: Position,
        tx: Double,
        ty: Double,
        nx: Double,
        ny: Double,
        effectiveWidth: Double,
        shape: FormationShape,
        spacingStep: Double,
        mapWidth: Double,
        mapHeight: Double,
        isPassable: (Position, MovementType, Double) -> Boolean,
        occupiedGround: MutableList<Pair<Position, Double>>?,
    ): List<CandidateSlot> {
        val count = domainMembers.size
        val mt = domainMembers[0].movementType
        val maxR = domainMembers.maxOf { it.outerRadius }
        val colsPerRow = when (shape) {
            FormationShape.LINE -> count
            FormationShape.COLUMN -> minOf(count, max(1, (effectiveWidth / spacingStep).toInt().coerceAtMost(2)))
            FormationShape.RECTANGLE -> max(1, floor(effectiveWidth / spacingStep).toInt() + 1).coerceAtMost(count)
        }
        val numRows = ceil(count.toDouble() / colsPerRow).toInt()
        val slots = ArrayList<CandidateSlot>(count)

        for (r in 0 until numRows) {
            val remaining = count - slots.size
            val inThisRow = minOf(colsPerRow, remaining)
            val rowWidth = (inThisRow - 1) * spacingStep
            for (c in 0 until inThisRow) {
                val lat = -rowWidth * 0.5 + c * spacingStep
                val depth = -r * spacingStep
                val ideal = Position(
                    (mid.x + tx * lat + nx * depth).coerceIn(maxR + 2.0, max(maxR + 2.0, mapWidth - maxR - 2.0)),
                    (mid.y + ty * lat + ny * depth).coerceIn(maxR + 2.0, max(maxR + 2.0, mapHeight - maxR - 2.0)),
                )
                val resolved = resolvePassableSlot(
                    ideal = ideal,
                    mt = mt,
                    radius = maxR,
                    tx = tx,
                    ty = ty,
                    nx = nx,
                    ny = ny,
                    step = spacingStep,
                    isPassable = isPassable,
                    occupiedGround = occupiedGround,
                )
                if (resolved != null) {
                    occupiedGround?.add(resolved to maxR)
                    slots.add(CandidateSlot(resolved, r, c, lat, reachable = true))
                } else {
                    slots.add(CandidateSlot(ideal, r, c, lat, reachable = false))
                }
            }
        }
        return slots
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
        occupiedGround: List<Pair<Position, Double>>?,
    ): Position? {
        fun isFree(p: Position): Boolean {
            if (!isPassable(p, mt, radius)) return false
            if (occupiedGround != null) {
                for (i in 0 until occupiedGround.size) {
                    val (op, orad) = occupiedGround[i]
                    val minD = (radius + orad) * 0.98
                    val dx = p.x - op.x
                    val dy = p.y - op.y
                    if (dx * dx + dy * dy < minD * minD) return false
                }
            }
            return true
        }
        if (isFree(ideal)) return ideal
        for (ring in 1..5) {
            val d = ring * step
            val candidates = arrayOf(
                Position(ideal.x - nx * d, ideal.y - ny * d),
                Position(ideal.x + tx * d, ideal.y + ty * d),
                Position(ideal.x - tx * d, ideal.y - ty * d),
                Position(ideal.x - nx * d + tx * d, ideal.y - ny * d + ty * d),
                Position(ideal.x - nx * d - tx * d, ideal.y - ny * d - ty * d),
                Position(ideal.x + nx * d, ideal.y + ny * d),
            )
            for (cand in candidates) {
                if (isFree(cand)) return cand
            }
        }
        return null
    }

    private fun assignMembersToSlots(
        members: List<FormationMemberInput>,
        slots: List<CandidateSlot>,
        mid: Position,
        tx: Double,
        ty: Double,
        facingAngle: Double,
        strategy: FormationAssignmentStrategy,
    ): List<FormationSlotAssignment> {
        val count = members.size
        if (strategy == FormationAssignmentStrategy.NEAREST_MIN_CROSS && count <= 64) {
            val usedSlots = BooleanArray(count)
            val result = ArrayList<FormationSlotAssignment>(count)
            // Deterministic greedy nearest matching sorted by unitId
            for (m in members) {
                var bestIdx = -1
                var bestDist2 = Double.POSITIVE_INFINITY
                for (si in 0 until count) {
                    if (usedSlots[si]) continue
                    val s = slots[si]
                    val dx = m.position.x - s.position.x
                    val dy = m.position.y - s.position.y
                    val d2 = dx * dx + dy * dy + if (s.reachable) 0.0 else 1e9
                    if (d2 < bestDist2) {
                        bestDist2 = d2
                        bestIdx = si
                    }
                }
                usedSlots[bestIdx] = true
                val chosen = slots[bestIdx]
                result.add(FormationSlotAssignment(m.unitId, chosen.position, facingAngle, m.movementType, m.outerRadius, chosen.reachable))
            }
            return result
        }

        // O(N log N) row-by-row lateral matching (ROLE_LAYERED or large >= 64 squads)
        val orderedMembers = if (strategy == FormationAssignmentStrategy.ROLE_LAYERED) {
            members.sortedWith(compareBy<FormationMemberInput> { it.roleRank }.thenBy { it.unitId })
        } else {
            members.sortedWith(
                compareBy<FormationMemberInput> {
                    (it.position.x - mid.x) * tx + (it.position.y - mid.y) * ty
                }.thenBy { it.unitId },
            )
        }

        val orderedSlots = slots.sortedWith(compareBy<CandidateSlot> { it.row }.thenBy { it.lateral })
        val result = ArrayList<FormationSlotAssignment>(count)
        var cursor = 0
        var rowStart = 0
        while (rowStart < orderedSlots.size) {
            val rowId = orderedSlots[rowStart].row
            var rowEnd = rowStart
            while (rowEnd < orderedSlots.size && orderedSlots[rowEnd].row == rowId) rowEnd++
            val rowSize = rowEnd - rowStart
            val rowMembers = orderedMembers.subList(cursor, cursor + rowSize)
                .sortedWith(
                    compareBy<FormationMemberInput> {
                        (it.position.x - mid.x) * tx + (it.position.y - mid.y) * ty
                    }.thenBy { it.unitId },
                )
            for (i in 0 until rowSize) {
                val m = rowMembers[i]
                val s = orderedSlots[rowStart + i]
                result.add(FormationSlotAssignment(m.unitId, s.position, facingAngle, m.movementType, m.outerRadius, s.reachable))
            }
            cursor += rowSize
            rowStart = rowEnd
        }
        return result
    }
}
