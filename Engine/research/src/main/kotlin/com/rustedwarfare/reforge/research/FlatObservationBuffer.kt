package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import java.util.Locale

/**
 * Contiguous primitive-array observation buffer designed for zero-copy JPype -> `numpy.ndarray`
 * mapping and structured JSONL parity inspection (`ADR-024 §2.4` / `ENG-P027-009`).
 *
 * Layout of [unitFeatures] (`length == unitCount * unitStride`, row-major, `unitStride == 12`):
 * - `0`: `x` (world px)
 * - `1`: `y` (world px)
 * - `2`: `headingDeg` (`[0, 360)`)
 * - `3`: `speed` (px/tick)
 * - `4`: `height`
 * - `5`: `health` (`-1f` if healthless)
 * - `6`: `maxHealth` (`-1f` if healthless)
 * - `7`: `ownerRelation` (`+1f` own, `0f` ally, `-1f` hostile)
 * - `8`: `alive` (`1f` or `0f`)
 * - `9`: `isBuilding` (`1f` or `0f`)
 * - `10`: `hasMoveTarget` (`1f` or `0f`)
 * - `11`: `typeOrdinal` (deterministic sorted type index in scenario definitions, `-1f` if unknown)
 *
 * Layout of [terrainKnowledge] (`length == mapWidthTiles * mapHeightTiles`):
 * - `0`: unexplored fog
 * - `1`: explored (not currently visible), passable
 * - `2`: explored (not currently visible), blocked
 * - `3`: currently visible, passable
 * - `4`: currently visible, blocked
 *
 * Layout of [scalarMetrics] (`length == SCALAR_COUNT == 8`):
 * `[stepIndex, simulationTime, playerCredits, ownAliveCount, visibleEnemyCount, ownTotalHp, visibleEnemyTotalHp, totalRejectedActions]`
 */
class FlatObservationBuffer(
    val stepIndex: Long,
    val simulationTime: Double,
    val playerCredits: Double,
    val unitCount: Int,
    val unitStride: Int,
    val unitFeatures: FloatArray,
    val unitIds: Array<String>,
    val unitTypeIds: Array<String>,
    val mapWidthTiles: Int,
    val mapHeightTiles: Int,
    val terrainKnowledge: IntArray,
    val scalarMetrics: DoubleArray,
) {
    init {
        require(unitStride == UNIT_STRIDE) { "unitStride must be $UNIT_STRIDE" }
        require(unitFeatures.size == unitCount * unitStride) { "unitFeatures length mismatch" }
        require(unitIds.size == unitCount && unitTypeIds.size == unitCount) { "unit ID array length mismatch" }
        require(terrainKnowledge.size == mapWidthTiles * mapHeightTiles) { "terrainKnowledge length mismatch" }
        require(scalarMetrics.size == SCALAR_COUNT) { "scalarMetrics length must be $SCALAR_COUNT" }
    }

    fun toJsonObject(): String = buildString {
        append('{')
        append("\"stepIndex\":").append(stepIndex).append(',')
        append("\"simulationTime\":").append(fmtD(simulationTime)).append(',')
        append("\"playerCredits\":").append(fmtD(playerCredits)).append(',')
        append("\"unitCount\":").append(unitCount).append(',')
        append("\"unitStride\":").append(unitStride).append(',')
        append("\"mapWidthTiles\":").append(mapWidthTiles).append(',')
        append("\"mapHeightTiles\":").append(mapHeightTiles).append(',')
        append("\"unitIds\":[")
        for (i in unitIds.indices) {
            if (i > 0) append(',')
            append('"').append(ResearchStateHash.escapeJson(unitIds[i])).append('"')
        }
        append("],\"unitTypeIds\":[")
        for (i in unitTypeIds.indices) {
            if (i > 0) append(',')
            append('"').append(ResearchStateHash.escapeJson(unitTypeIds[i])).append('"')
        }
        append("],\"unitFeatures\":[")
        for (i in unitFeatures.indices) {
            if (i > 0) append(',')
            append(fmtF(unitFeatures[i]))
        }
        append("],\"terrainKnowledge\":[")
        for (i in terrainKnowledge.indices) {
            if (i > 0) append(',')
            append(terrainKnowledge[i])
        }
        append("],\"scalarMetrics\":[")
        for (i in scalarMetrics.indices) {
            if (i > 0) append(',')
            append(fmtD(scalarMetrics[i]))
        }
        append("]}")
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FlatObservationBuffer) return false
        return stepIndex == other.stepIndex &&
            simulationTime.toRawBits() == other.simulationTime.toRawBits() &&
            playerCredits.toRawBits() == other.playerCredits.toRawBits() &&
            unitCount == other.unitCount &&
            unitStride == other.unitStride &&
            mapWidthTiles == other.mapWidthTiles &&
            mapHeightTiles == other.mapHeightTiles &&
            unitFeatures.contentEquals(other.unitFeatures) &&
            unitIds.contentEquals(other.unitIds) &&
            unitTypeIds.contentEquals(other.unitTypeIds) &&
            terrainKnowledge.contentEquals(other.terrainKnowledge) &&
            scalarMetrics.contentEquals(other.scalarMetrics)
    }

    override fun hashCode(): Int {
        var result = stepIndex.hashCode()
        result = 31 * result + simulationTime.toRawBits().hashCode()
        result = 31 * result + unitCount
        result = 31 * result + unitFeatures.contentHashCode()
        result = 31 * result + terrainKnowledge.contentHashCode()
        result = 31 * result + scalarMetrics.contentHashCode()
        return result
    }

    companion object {
        const val UNIT_STRIDE: Int = 12
        const val SCALAR_COUNT: Int = 8

        private fun fmtD(v: Double): String =
            String.format(Locale.US, "%.6f", if (v.isFinite()) v else 0.0)

        private fun fmtF(v: Float): String =
            String.format(Locale.US, "%.4f", if (v.isFinite()) v else 0f)
    }
}

/** Deterministic encoder converting an authorized [PlayerObservation] into a [FlatObservationBuffer]. */
internal object FlatObservationEncoder {
    fun encode(
        playerId: String,
        alliedPlayerIds: Set<String>,
        observation: PlayerObservation,
        unitDefinitions: Map<String, UnitDefinition>,
        typeOrdinals: Map<String, Int>,
        mapWidthTiles: Int,
        mapHeightTiles: Int,
        totalRejectedActions: Int,
        fallbackBlocking: BlockingGrid? = null,
    ): FlatObservationBuffer {
        val sortedUnits = observation.units.sortedBy { it.unitId }
        val count = sortedUnits.size
        val features = FloatArray(count * FlatObservationBuffer.UNIT_STRIDE)
        val ids = Array(count) { "" }
        val types = Array(count) { "" }

        var ownAlive = 0
        var enemyAlive = 0
        var ownHp = 0.0
        var enemyHp = 0.0

        for (i in 0 until count) {
            val u = sortedUnits[i]
            ids[i] = u.unitId
            types[i] = u.typeId
            val def = unitDefinitions[u.typeId]
            val relation = when {
                u.ownerPlayerId == playerId -> 1f
                u.ownerPlayerId in alliedPlayerIds -> 0f
                else -> -1f
            }
            val hpVal = u.health
            val maxHpVal = def?.maximumHealth
            if (u.alive) {
                val contrib = hpVal ?: 100.0
                if (u.ownerPlayerId == playerId) {
                    ownAlive++
                    ownHp += contrib
                } else if (u.ownerPlayerId !in alliedPlayerIds) {
                    enemyAlive++
                    enemyHp += contrib
                }
            }
            val base = i * FlatObservationBuffer.UNIT_STRIDE
            features[base + 0] = u.position.x.toFloat()
            features[base + 1] = u.position.y.toFloat()
            features[base + 2] = u.heading.toFloat()
            features[base + 3] = u.speed.toFloat()
            features[base + 4] = u.height.toFloat()
            features[base + 5] = hpVal?.toFloat() ?: -1f
            features[base + 6] = maxHpVal?.toFloat() ?: -1f
            features[base + 7] = relation
            features[base + 8] = if (u.alive) 1f else 0f
            features[base + 9] = if (def?.building != null) 1f else 0f
            features[base + 10] = if (u.moveTarget != null) 1f else 0f
            features[base + 11] = (typeOrdinals[u.typeId] ?: -1).toFloat()
        }

        val cellCount = mapWidthTiles * mapHeightTiles
        val knowledgeGrid = IntArray(cellCount)
        val ks = observation.knowledge
        if (ks != null) {
            val cells = ks.cells
            val limit = minOf(cellCount, cells.size)
            for (i in 0 until limit) {
                val c = cells[i]
                knowledgeGrid[i] = when {
                    c.visible && c.lastKnownBlocked == true -> 4
                    c.visible -> 3
                    c.lastKnownBlocked == true -> 2
                    c.lastKnownBlocked == false -> 1
                    else -> 0
                }
            }
        } else if (fallbackBlocking != null) {
            for (r in 0 until mapHeightTiles) {
                val rowBase = r * mapWidthTiles
                for (c in 0 until mapWidthTiles) {
                    knowledgeGrid[rowBase + c] = if (fallbackBlocking.isBlocked(c, r)) 4 else 3
                }
            }
        } else {
            knowledgeGrid.fill(3)
        }

        val credits = observation.credits ?: observation.balance?.toDouble() ?: 0.0
        val scalars = doubleArrayOf(
            observation.stepIndex.toDouble(),
            observation.simulationTime,
            credits,
            ownAlive.toDouble(),
            enemyAlive.toDouble(),
            ownHp,
            enemyHp,
            totalRejectedActions.toDouble(),
        )
        return FlatObservationBuffer(
            stepIndex = observation.stepIndex,
            simulationTime = observation.simulationTime,
            playerCredits = credits,
            unitCount = count,
            unitStride = FlatObservationBuffer.UNIT_STRIDE,
            unitFeatures = features,
            unitIds = ids,
            unitTypeIds = types,
            mapWidthTiles = mapWidthTiles,
            mapHeightTiles = mapHeightTiles,
            terrainKnowledge = knowledgeGrid,
            scalarMetrics = scalars,
        )
    }
}
