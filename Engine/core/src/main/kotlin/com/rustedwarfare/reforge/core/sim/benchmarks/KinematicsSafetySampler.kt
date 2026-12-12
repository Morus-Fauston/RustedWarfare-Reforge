package com.rustedwarfare.reforge.core.sim.benchmarks
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.HullTerrainGrid
import com.rustedwarfare.reforge.core.navigation.KinematicsSafetySnapshot
import com.rustedwarfare.reforge.core.navigation.SpatialLayer
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Authoritative read-only kinematics safety and soft-compression sampler for Track A 4D metrics
 * (`ADR-024 §2.4` / `ENG-P027-007`).
 *
 * Evaluates all live mobile units against:
 * 1. Invariant I-1 (`100%` physical hull vs authoritative terrain & building grid — `terrainPenetrationCount`).
 * 2. Invariant I-2 (same-layer pairwise rigid-core overlap — `hardCoreViolationCount`).
 * 3. Strong-soft shell transient elastic compression ratio `(0.0..1.0]` for pairs whose `100%` soft
 *    shells overlap (`dSoft < 0.0`), normalized by `(softBoundarySpan - coreBoundarySpan)`.
 */
internal object KinematicsSafetySampler {
    private const val CORE_OVERLAP_TOLERANCE: Double = 1e-2

    fun sample(ctx: SimulationContext): KinematicsSafetySnapshot {
        val sc = checkNotNull(ctx.currentScenario) { "Simulation is closed" }
        val baseMap = sc.map
        val dynamicMap = ctx.buildingTerrain?.collisionMap ?: baseMap
        val forceStrict = ctx.kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
        val dynamicTerrainCache = HashMap<MovementType, HullTerrainGrid>(4)
        val staticTerrainCache = HashMap<MovementType, HullTerrainGrid>(4)
        fun dynamicGridFor(type: MovementType): HullTerrainGrid =
            dynamicTerrainCache.getOrPut(type) { HullTerrainGrid.authoritative(dynamicMap, type) }
        fun staticGridFor(type: MovementType): HullTerrainGrid =
            staticTerrainCache.getOrPut(type) { HullTerrainGrid.authoritative(baseMap, type) }

        val units = ctx.orderedUnits()
        var activeMobile = 0
        var terrainPenetrations = 0
        var hardCoreViolations = 0
        var softSamples = 0
        var softSum = 0.0
        var softMax = 0.0
        val softValues = ArrayList<Double>(64)

        val mobileByLayer = Array<ArrayList<MutableUnit>>(SpatialLayer.entries.size) { ArrayList() }
        for (u in units) {
            if (!u.alive || u.carriedBy != null || u.attachment != null || u.definition.building != null) continue
            val mv = UnitLocomotion.movement(u)
            if (mv.type == MovementType.NONE) continue
            activeMobile++
            if (mv.type != MovementType.AIR) {
                // ADR-006: factoryExitPhasing / birthRemaining only exempt producer building footprint,
                // never static base terrain (`sc.map`) or map boundaries.
                val phasing = u.factoryExitPhasing || u.birthRemaining > 0f
                val checkedMap = if (phasing) baseMap else dynamicMap
                val checkedGrid = if (phasing) staticGridFor(mv.type) else dynamicGridFor(mv.type)
                val terrainShape = UnitLocomotion.terrainHull(u, checkedMap)
                if (terrainShape != null && (
                        !MapBounds.containsHull(checkedMap, u.position, u.heading, terrainShape) ||
                            !UnitContact.poseFits(terrainShape, u.position, u.heading, checkedGrid)
                        )
                ) {
                    terrainPenetrations++
                }
            }
            if (!u.factoryExitPhasing) {
                val cLayer = UnitContact.layer(u)
                if (cLayer != null) {
                    mobileByLayer[SpatialLayer.fromContact(cLayer).ordinal].add(u)
                }
            }
        }

        // Spatial-index bounded pair inspection avoids O(N^2) on 500-unit fleets while guaranteeing
        // every touching or overlapping pair in the same contact layer is visited exactly once.
        val spatialIndex = ctx.spatialIndex
        for (layerIdx in mobileByLayer.indices) {
            val layerUnits = mobileByLayer[layerIdx]
            if (layerUnits.size < 2) continue
            val sLayer = SpatialLayer.entries[layerIdx]
            for (i in 0 until layerUnits.size) {
                val a = layerUnits[i]
                val aSoft = a.definition.movementCollision
                val queryR = aSoft.boundingRadius + 48.0
                spatialIndex.forEachInBoundsUnordered(
                    sLayer,
                    a.position.x - queryR, a.position.x + queryR,
                    a.position.y - queryR, a.position.y + queryR,
                ) { b ->
                    if (b === a || !b.alive || b.factoryExitPhasing || b.carriedBy != null || b.attachment != null) {
                        return@forEachInBoundsUnordered false
                    }
                    if (b.definition.building != null) return@forEachInBoundsUnordered false
                    if (a.unitId >= b.unitId) return@forEachInBoundsUnordered false
                    if (!UnitContact.shareLayer(a, b)) return@forEachInBoundsUnordered false

                    val aCore = a.definition.pairHardCoreShape(b.definition, forceStrict)
                    val bCore = b.definition.pairHardCoreShape(a.definition, forceStrict)
                    val dCore = UnitContact.poseClearance(aCore, a.position, a.heading, bCore, b.position, b.heading)
                    if (dCore < -CORE_OVERLAP_TOLERANCE) {
                        hardCoreViolations++
                    }

                    val bSoft = b.definition.movementCollision
                    val dSoft = UnitContact.poseClearance(aSoft, a.position, a.heading, bSoft, b.position, b.heading)
                    val shellThickness = dCore - dSoft
                    if (dSoft < -1e-6 && shellThickness > 1e-6) {
                        val ratio = ((-dSoft) / shellThickness).coerceIn(0.0, 1.0)
                        softSamples++
                        softSum += ratio
                        if (ratio > softMax) softMax = ratio
                        softValues.add(ratio)
                    }
                    false
                }
            }
        }

        val valuesArray = DoubleArray(softValues.size) { softValues[it] }
        return KinematicsSafetySnapshot(
            stepIndex = ctx.stepIndex,
            activeMobileUnits = activeMobile,
            terrainPenetrationCount = terrainPenetrations,
            hardCoreViolationCount = hardCoreViolations,
            softCompressionSamples = softSamples,
            softCompressionSum = softSum,
            softCompressionMax = softMax,
            softCompressionValues = valuesArray,
            totalLp2dCount = ctx.totalLp2dCount,
            totalLp3dFallbackCount = ctx.totalLp3dFallbackCount,
        )
    }
}
