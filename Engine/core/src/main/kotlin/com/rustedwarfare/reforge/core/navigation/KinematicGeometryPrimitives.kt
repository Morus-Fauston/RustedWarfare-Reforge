package com.rustedwarfare.reforge.core.navigation

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Public stateless kinematic geometry primitives for external navigation policies and research tools.
 *
 * Exposes zero-allocation primitive-array helpers aligned to `:Engine:core`'s canonical three-tier
 * soft-contact separation coefficients, authorized static-wall half-plane extraction, and pairwise
 * rigid-core RVO2 ORCA half-plane construction without exposing mutable internal engine scratch state.
 */
object KinematicGeometryPrimitives {
    const val BREATHING_FRACTION: Double = SoftContactEnvelope.BREATHING_FRACTION
    const val NARROW_THROAT_FULL_RATIO: Double = SoftContactEnvelope.NARROW_THROAT_FULL_RATIO
    const val NARROW_THROAT_ZERO_RATIO: Double = SoftContactEnvelope.NARROW_THROAT_ZERO_RATIO
    const val WEAK_SOFT_STIFFNESS: Double = SoftContactEnvelope.WEAK_SOFT_STIFFNESS
    const val STRONG_SOFT_LINEAR: Double = SoftContactEnvelope.STRONG_SOFT_LINEAR
    const val STRONG_SOFT_QUAD: Double = SoftContactEnvelope.STRONG_SOFT_QUAD
    const val STRONG_SOFT_DAMPING: Double = SoftContactEnvelope.STRONG_SOFT_DAMPING
    const val STRONG_SOFT_EDGE_DAMP_FLOOR: Double = SoftContactEnvelope.STRONG_SOFT_EDGE_DAMP_FLOOR
    const val WALL_RAMP_MIN_RATIO: Double = SoftContactEnvelope.WALL_RAMP_MIN_RATIO
    const val WALL_RAMP_SPAN_RATIO: Double = SoftContactEnvelope.WALL_RAMP_SPAN_RATIO
    const val ANCHORED_OPPOSING_ALONG_SCALE: Double = SoftContactEnvelope.ANCHORED_OPPOSING_ALONG_SCALE

    private const val MAX_TILE_WALL_PLANES: Int = 8
    private const val REDUNDANT_NORMAL_DOT: Double = 0.985

    /**
     * Evaluates pairwise three-tier soft-contact separation velocity contribution from a single
     * closed-form hull surface clearance [surfaceClearance] and outward unit normal `(awayX, awayY)`.
     *
     * Accumulates directly into `outAccum4` (`[strongSepX, strongSepY, weakSepX, weakSepY]`) with
     * zero heap allocation.
     *
     * @return `2` when strong-soft (`d < 0`) contributed, `1` when weak-soft (`0 <= d < dBreath`)
     * contributed, or `0` when outside the active envelope or attenuated to zero.
     */
    @Suppress("LongParameterList")
    fun evaluateSoftSeparationPairInto(
        surfaceClearance: Double,
        awayX: Double,
        awayY: Double,
        pairStrict: Boolean,
        selfCapR: Double,
        peerCapR: Double,
        selfCoreScale: Double,
        peerCoreScale: Double,
        ownVx: Double,
        ownVy: Double,
        peerVx: Double,
        peerVy: Double,
        maximumSpeed: Double,
        ownWeight: Double,
        localClearanceWorld: Double,
        selfHalfWidth: Double,
        leftWallClear: Double,
        rightWallClear: Double,
        desiredDirX: Double,
        desiredDirY: Double,
        rightVecX: Double,
        rightVecY: Double,
        sameFlow: Boolean,
        corridorOpenness: Double,
        pairOpenness: Double,
        terminalDockingWeight: Double,
        dockingFade: Double,
        peerAnchored: Boolean = false,
        clusterPerimeterPeer: Boolean = false,
        clusterOutwardSign: Double = 1.0,
        pairCanPass: Boolean = true,
        isAdmittedSingleLane: Boolean = false,
        latAbs: Double = 0.0,
        combinedCoreHard: Double = 0.0,
        outAccum4: DoubleArray,
    ): Int {
        require(outAccum4.size >= 4) { "outAccum4 must have length >= 4" }
        val dBreath = BREATHING_FRACTION * (selfCapR + peerCapR)
        if (!surfaceClearance.isFinite() || surfaceClearance >= dBreath || maximumSpeed <= 0.0) return 0

        if (surfaceClearance < 0.0 && !pairStrict) {
            if (isAdmittedSingleLane && combinedCoreHard > 0.0 && latAbs >= combinedCoreHard * 0.80) {
                return 0
            }
            val pen = -surfaceClearance
            val shellDepth = max(
                1.0,
                (1.0 - selfCoreScale) * selfCapR + (1.0 - peerCoreScale) * peerCapR,
            )
            val alpha = (pen / shellDepth).coerceIn(0.0, 1.25)
            val stiffFactor = STRONG_SOFT_LINEAR * alpha + STRONG_SOFT_QUAD * alpha * alpha
            val springMag = stiffFactor * (0.55 + 0.45 * ownWeight) * maximumSpeed
            val vRelN = (ownVx - peerVx) * awayX + (ownVy - peerVy) * awayY
            val dampRamp = STRONG_SOFT_EDGE_DAMP_FLOOR + (1.0 - STRONG_SOFT_EDGE_DAMP_FLOOR) * min(1.0, alpha * 4.0)
            val dampMag = if (vRelN < 0.0) min(maximumSpeed * 0.75, -STRONG_SOFT_DAMPING * vRelN) * dampRamp else 0.0
            val pairMag = min(maximumSpeed, springMag + dampMag)
            val alongS = awayX * desiredDirX + awayY * desiredDirY
            val effAlongS = if (peerAnchored && alongS < 0.0) alongS * ANCHORED_OPPOSING_ALONG_SCALE else alongS
            val rawLatS = awayX * rightVecX + awayY * rightVecY
            val effLatS = when {
                rawLatS < 0.0 -> rawLatS * SoftContactEnvelope.wallLateralScale(leftWallClear, selfHalfWidth)
                rawLatS > 0.0 -> rawLatS * SoftContactEnvelope.wallLateralScale(rightWallClear, selfHalfWidth)
                else -> 0.0
            }
            outAccum4[0] += (desiredDirX * effAlongS + rightVecX * effLatS) * pairMag
            outAccum4[1] += (desiredDirY * effAlongS + rightVecY * effLatS) * pairMag
            return 2
        }

        if (surfaceClearance < 0.0) return 0
        val selfWidth = max(1.0, selfHalfWidth * 2.0)
        val throatFade = if (corridorOpenness <= 0.05) 0.0 else (
            (localClearanceWorld - NARROW_THROAT_ZERO_RATIO * selfWidth) /
                max(1.0, (NARROW_THROAT_FULL_RATIO - NARROW_THROAT_ZERO_RATIO) * selfWidth)
            ).coerceIn(0.0, 1.0)
        val settleFade = if (terminalDockingWeight > 0.05) 0.0 else dockingFade
        val combinedFade = throatFade * settleFade
        if (combinedFade <= 1e-4) return 0

        val u = ((dBreath - surfaceClearance) / max(1.0, dBreath)).coerceIn(0.0, 1.0)
        val flowScale = if (sameFlow) 0.55 + 0.12 * pairOpenness else 1.0
        val sepGain = WEAK_SOFT_STIFFNESS * (0.45 + 0.55 * ownWeight) * flowScale * u * u * maximumSpeed * combinedFade

        val along = awayX * desiredDirX + awayY * desiredDirY
        val lateral = awayX * rightVecX + awayY * rightVecY
        val lateralGain = if (clusterPerimeterPeer) max(0.08 + 0.92 * corridorOpenness, pairOpenness) else pairOpenness
        val alongWeight = if (sameFlow) 0.25 else 0.50
        val effAlong = along * alongWeight
        val rawEffLateral = if (clusterPerimeterPeer && abs(lateral) < 0.25 && pairCanPass) {
            clusterOutwardSign * 0.75
        } else lateral
        val effLateral = when {
            rawEffLateral < 0.0 -> rawEffLateral * SoftContactEnvelope.wallLateralScale(leftWallClear, selfHalfWidth)
            rawEffLateral > 0.0 -> rawEffLateral * SoftContactEnvelope.wallLateralScale(rightWallClear, selfHalfWidth)
            else -> 0.0
        }
        outAccum4[2] += (desiredDirX * effAlong + rightVecX * (effLateral * lateralGain)) * sepGain
        outAccum4[3] += (desiredDirY * effAlong + rightVecY * (effLateral * lateralGain)) * sepGain
        return 1
    }

    /**
     * Extracts static map-border and blocked-tile obstacle half-planes around `(posX, posY)` on an
     * [AuthorizedNavigationTerrain] directly into caller-owned primitive arrays `[offset, offset + count)`.
     *
     * Writes finite unit normals `(nx, ny)` and unit line directions `(dx = ny, dy = -nx)` directly
     * compatible with [OrcaLinearProgram.solvePrimitiveInto]. Performs zero heap allocations.
     * Caller-owned `workCand*` scratch arrays should have length `>= 49` to retain every cell in the
     * maximum `7×7` scan window; smaller buffers keep the closest `workCand*.size` blocked tiles.
     *
     * @return Number of wall half-planes written starting at [offset].
     */
    @Suppress("LongParameterList")
    fun extractStaticWallHalfPlanesInto(
        terrain: AuthorizedNavigationTerrain,
        posX: Double,
        posY: Double,
        wallRadius: Double,
        boundaryRadius: Double,
        wallTimeHorizon: Double,
        delta: Double,
        maxSpeed: Double,
        outPx: DoubleArray,
        outPy: DoubleArray,
        outNx: DoubleArray,
        outNy: DoubleArray,
        outDx: DoubleArray,
        outDy: DoubleArray,
        offset: Int = 0,
        maxPlanes: Int = 12,
        workCandDist: DoubleArray,
        workCandPx: DoubleArray,
        workCandPy: DoubleArray,
        workCandNx: DoubleArray,
        workCandNy: DoubleArray,
    ): Int {
        require(offset >= 0) { "offset must be non-negative: $offset" }
        require(maxPlanes >= 0) { "maxPlanes must be non-negative: $maxPlanes" }
        val minOutSize = min(outPx.size, min(outPy.size, min(outNx.size, min(outNy.size, min(outDx.size, outDy.size)))))
        require(offset <= minOutSize) { "offset ($offset) exceeds output array capacity ($minOutSize)" }
        val limit = min(maxPlanes, minOutSize - offset)
        if (limit <= 0) return 0
        if (!posX.isFinite() || !posY.isFinite() || !wallRadius.isFinite() || !boundaryRadius.isFinite() ||
            !wallTimeHorizon.isFinite() || !delta.isFinite() || !maxSpeed.isFinite()
        ) {
            return 0
        }

        val tw = terrain.tileWidth.toDouble()
        val th = terrain.tileHeight.toDouble()
        val mapW = terrain.widthTiles * tw
        val mapH = terrain.heightTiles * th
        val invWallTau = 1.0 / max(max(delta, 1e-6), wallTimeHorizon)
        val safeSpeed = max(0.0, maxSpeed)
        val borderReach = boundaryRadius + safeSpeed * max(0.0, wallTimeHorizon) * 0.85 + 3.0
        val wallReach = wallRadius + safeSpeed * max(0.0, wallTimeHorizon) * 0.85 + 3.0

        var written = 0
        val leftGap = posX - boundaryRadius
        if (leftGap < borderReach && written < limit) {
            writeWallPlane(outPx, outPy, outNx, outNy, outDx, outDy, offset + written, -leftGap * invWallTau, 0.0, 1.0, 0.0)
            written++
        }
        val rightGap = (mapW - posX) - boundaryRadius
        if (rightGap < borderReach && written < limit) {
            writeWallPlane(outPx, outPy, outNx, outNy, outDx, outDy, offset + written, rightGap * invWallTau, 0.0, -1.0, 0.0)
            written++
        }
        val topGap = posY - boundaryRadius
        if (topGap < borderReach && written < limit) {
            writeWallPlane(outPx, outPy, outNx, outNy, outDx, outDy, offset + written, 0.0, -topGap * invWallTau, 0.0, 1.0)
            written++
        }
        val bottomGap = (mapH - posY) - boundaryRadius
        if (bottomGap < borderReach && written < limit) {
            writeWallPlane(outPx, outPy, outNx, outNy, outDx, outDy, offset + written, 0.0, bottomGap * invWallTau, 0.0, -1.0)
            written++
        }

        if (written >= limit) return written

        val centerCol = floor(posX / tw).toInt()
        val centerRow = floor(posY / th).toInt()
        val scanTiles = max(LocomotionModule.MAX_WALL_TILES_RADIUS, (wallReach / min(tw, th)).toInt().coerceAtMost(3))
        if (centerCol in 0 until terrain.widthTiles &&
            centerRow in 0 until terrain.heightTiles &&
            terrain.clearanceRings(centerCol, centerRow) > scanTiles
        ) {
            return written
        }

        val candCap = min(
            workCandDist.size,
            min(workCandPx.size, min(workCandPy.size, min(workCandNx.size, workCandNy.size))),
        )
        if (candCap <= 0) return written

        val candCount = collectSortedBlockedTileWalls(
            terrain, posX, posY, tw, th, centerCol, centerRow, scanTiles,
            wallRadius, wallReach, invWallTau, delta, safeSpeed,
            workCandDist, workCandPx, workCandPy, workCandNx, workCandNy, candCap,
        )

        var addedTiles = 0
        for (i in 0 until candCount) {
            if (written >= limit || addedTiles >= MAX_TILE_WALL_PLANES) break
            val cpx = workCandPx[i]
            val cpy = workCandPy[i]
            val cnx = workCandNx[i]
            val cny = workCandNy[i]
            val candMargin = cpx * cnx + cpy * cny
            if (!isRedundantWallPlane(outPx, outPy, outNx, outNy, offset, written, cnx, cny, candMargin)) {
                writeWallPlane(outPx, outPy, outNx, outNy, outDx, outDy, offset + written, cpx, cpy, cnx, cny)
                written++
                addedTiles++
            }
        }
        return written
    }

    @Suppress("LongParameterList")
    private fun writeWallPlane(
        outPx: DoubleArray,
        outPy: DoubleArray,
        outNx: DoubleArray,
        outNy: DoubleArray,
        outDx: DoubleArray,
        outDy: DoubleArray,
        idx: Int,
        px: Double,
        py: Double,
        nx: Double,
        ny: Double,
    ) {
        outPx[idx] = px
        outPy[idx] = py
        outNx[idx] = nx
        outNy[idx] = ny
        outDx[idx] = ny
        outDy[idx] = -nx
    }

    @Suppress("LongParameterList")
    private fun collectSortedBlockedTileWalls(
        terrain: AuthorizedNavigationTerrain,
        posX: Double,
        posY: Double,
        tw: Double,
        th: Double,
        centerCol: Int,
        centerRow: Int,
        scanTiles: Int,
        wallRadius: Double,
        wallReach: Double,
        invWallTau: Double,
        delta: Double,
        safeSpeed: Double,
        workCandDist: DoubleArray,
        workCandPx: DoubleArray,
        workCandPy: DoubleArray,
        workCandNx: DoubleArray,
        workCandNy: DoubleArray,
        candCap: Int,
    ): Int {
        val c0 = max(0, centerCol - scanTiles)
        val c1 = min(terrain.widthTiles - 1, centerCol + scanTiles)
        val r0 = max(0, centerRow - scanTiles)
        val r1 = min(terrain.heightTiles - 1, centerRow + scanTiles)
        var candCount = 0
        for (r in r0..r1) {
            val minY = r * th
            val maxY = minY + th
            for (c in c0..c1) {
                if (!terrain.isBlocked(c, r)) continue
                val minX = c * tw
                val maxX = minX + tw
                val closestX = posX.coerceIn(minX, maxX)
                val closestY = posY.coerceIn(minY, maxY)
                val dx = posX - closestX
                val dy = posY - closestY
                val dist = sqrt(dx * dx + dy * dy)
                if (dist > wallReach) continue

                val nx: Double
                val ny: Double
                if (dist > LocomotionModule.EPS) {
                    nx = dx / dist
                    ny = dy / dist
                } else {
                    val dL = posX - minX
                    val dR = maxX - posX
                    val dT = posY - minY
                    val dB = maxY - posY
                    val m = min(min(dL, dR), min(dT, dB))
                    when (m) {
                        dL -> { nx = -1.0; ny = 0.0 }
                        dR -> { nx = 1.0; ny = 0.0 }
                        dT -> { nx = 0.0; ny = -1.0 }
                        else -> { nx = 0.0; ny = 1.0 }
                    }
                }
                val gap = dist - wallRadius
                val minNormalVel = if (gap >= 0.0) {
                    -gap * invWallTau
                } else {
                    (-gap / max(delta, 2.0)).coerceAtMost(safeSpeed * 0.5)
                }
                val cpx = nx * minNormalVel
                val cpy = ny * minNormalVel
                if (candCount < candCap || dist < workCandDist[candCap - 1]) {
                    var ins = if (candCount < candCap) candCount++ else candCap - 1
                    while (ins > 0 && dist < workCandDist[ins - 1]) {
                        workCandDist[ins] = workCandDist[ins - 1]
                        workCandPx[ins] = workCandPx[ins - 1]
                        workCandPy[ins] = workCandPy[ins - 1]
                        workCandNx[ins] = workCandNx[ins - 1]
                        workCandNy[ins] = workCandNy[ins - 1]
                        ins--
                    }
                    workCandDist[ins] = dist
                    workCandPx[ins] = cpx
                    workCandPy[ins] = cpy
                    workCandNx[ins] = nx
                    workCandNy[ins] = ny
                }
            }
        }
        return candCount
    }

    private fun isRedundantWallPlane(
        outPx: DoubleArray,
        outPy: DoubleArray,
        outNx: DoubleArray,
        outNy: DoubleArray,
        offset: Int,
        written: Int,
        cnx: Double,
        cny: Double,
        candMargin: Double,
    ): Boolean {
        for (j in 0 until written) {
            val idx = offset + j
            val enx = outNx[idx]
            val eny = outNy[idx]
            if (enx * cnx + eny * cny > REDUNDANT_NORMAL_DOT) {
                val existingMargin = outPx[idx] * enx + outPy[idx] * eny
                if (existingMargin >= candMargin - 1e-4) return true
            }
        }
        return false
    }

    /**
     * Constructs a single pairwise rigid-core RVO2 ORCA velocity half-plane directly into caller-owned
     * primitive arrays at index [outIndex].
     *
     * Writes finite unit normal `(nx, ny)` and unit direction `(dx = ny, dy = -nx)` ready for
     * [OrcaLinearProgram.solvePrimitiveInto]. Performs zero heap allocations.
     *
     * @return `true` if a valid finite half-plane was written to [outIndex]; `false` if degenerate.
     */
    @Suppress("LongParameterList")
    fun buildPairwiseOrcaHalfPlaneInto(
        relX: Double,
        relY: Double,
        ownVx: Double,
        ownVy: Double,
        peerVx: Double,
        peerVy: Double,
        combinedRadius: Double,
        timeHorizon: Double,
        delta: Double,
        responsibility: Double,
        desiredDirX: Double,
        desiredDirY: Double,
        peerMoving: Boolean,
        tieBreakSign: Double,
        outPx: DoubleArray,
        outPy: DoubleArray,
        outNx: DoubleArray,
        outNy: DoubleArray,
        outDx: DoubleArray,
        outDy: DoubleArray,
        outIndex: Int,
    ): Boolean {
        require(outIndex >= 0) { "outIndex must be non-negative: $outIndex" }
        require(
            outIndex < outPx.size && outIndex < outPy.size &&
                outIndex < outNx.size && outIndex < outNy.size &&
                outIndex < outDx.size && outIndex < outDy.size,
        ) { "Output half-plane arrays must have length > outIndex ($outIndex)" }
        if (!relX.isFinite() || !relY.isFinite() || !ownVx.isFinite() || !ownVy.isFinite() ||
            !peerVx.isFinite() || !peerVy.isFinite() || !combinedRadius.isFinite() ||
            !timeHorizon.isFinite() || !delta.isFinite() || !responsibility.isFinite() ||
            !desiredDirX.isFinite() || !desiredDirY.isFinite() || !tieBreakSign.isFinite() ||
            combinedRadius < 0.0 || delta <= 0.0
        ) {
            return false
        }

        val distSq = relX * relX + relY * relY
        val dist = sqrt(distSq)
        val peerSpeed = sqrt(peerVx * peerVx + peerVy * peerVy)
        val combinedRadiusSq = combinedRadius * combinedRadius
        val relVx = ownVx - peerVx
        val relVy = ownVy - peerVy
        val invTau = 1.0 / max(delta, timeHorizon)

        val ux: Double
        val uy: Double
        val normX: Double
        val normY: Double

        if (distSq > combinedRadiusSq) {
            val wx = relVx - relX * invTau
            val wy = relVy - relY * invTau
            val wLenSq = wx * wx + wy * wy
            val dotProduct1 = wx * relX + wy * relY

            if (dotProduct1 < 0.0 && dotProduct1 * dotProduct1 > combinedRadiusSq * wLenSq) {
                val wLen = sqrt(wLenSq)
                val unitWx: Double
                val unitWy: Double
                if (wLen > LocomotionModule.EPS) {
                    unitWx = wx / wLen
                    unitWy = wy / wLen
                } else {
                    unitWx = -desiredDirY
                    unitWy = desiredDirX
                }
                normX = unitWx
                normY = unitWy
                val scaleU = combinedRadius * invTau - wLen
                ux = unitWx * scaleU
                uy = unitWy * scaleU
            } else {
                val leg = sqrt(max(0.0, distSq - combinedRadiusSq))
                val cross = relX * wy - relY * wx
                val opposing = peerMoving && peerSpeed > LocomotionModule.EPS &&
                    (peerVx * desiredDirX + peerVy * desiredDirY) / peerSpeed < -0.20
                val wLen = sqrt(wLenSq)
                val biasThreshold = when {
                    opposing -> 0.42 * dist * max(0.25, wLen)
                    peerMoving -> 0.18 * dist * max(0.2, wLen)
                    else -> 0.04 * dist * max(0.1, wLen)
                }
                val chooseRightLeg = when {
                    cross > biasThreshold -> true
                    cross < -biasThreshold -> false
                    else -> if (opposing) true else tieBreakSign >= 0.0
                }
                val rawLx: Double
                val rawLy: Double
                if (chooseRightLeg) {
                    rawLx = (relX * leg - relY * combinedRadius) / distSq
                    rawLy = (relX * combinedRadius + relY * leg) / distSq
                } else {
                    rawLx = (relX * leg + relY * combinedRadius) / distSq
                    rawLy = (-relX * combinedRadius + relY * leg) / distSq
                }
                val lLen = sqrt(rawLx * rawLx + rawLy * rawLy)
                val legDirX = if (lLen > LocomotionModule.EPS) rawLx / lLen else 0.0
                val legDirY = if (lLen > LocomotionModule.EPS) rawLy / lLen else 0.0
                if (chooseRightLeg) {
                    normX = -legDirY
                    normY = legDirX
                } else {
                    normX = legDirY
                    normY = -legDirX
                }
                val proj = relVx * legDirX + relVy * legDirY
                ux = legDirX * proj - relVx
                uy = legDirY * proj - relVy
            }
        } else {
            val invStep = 1.0 / max(delta, 2.0)
            val wx = relVx - relX * invStep
            val wy = relVy - relY * invStep
            val wLen = sqrt(wx * wx + wy * wy)
            val unitWx: Double
            val unitWy: Double
            if (wLen > LocomotionModule.EPS) {
                unitWx = wx / wLen
                unitWy = wy / wLen
            } else if (dist > LocomotionModule.EPS) {
                unitWx = -relX / dist
                unitWy = -relY / dist
            } else {
                unitWx = -desiredDirY
                unitWy = desiredDirX
            }
            normX = unitWx
            normY = unitWy
            val scaleU = combinedRadius * invStep - wLen
            ux = unitWx * scaleU
            uy = unitWy * scaleU
        }

        val nLen = sqrt(normX * normX + normY * normY)
        if (nLen <= LocomotionModule.EPS) return false
        val unx = normX / nLen
        val uny = normY / nLen

        outPx[outIndex] = ownVx + ux * responsibility
        outPy[outIndex] = ownVy + uy * responsibility
        outNx[outIndex] = unx
        outNy[outIndex] = uny
        outDx[outIndex] = uny
        outDy[outIndex] = -unx
        return true
    }
}
