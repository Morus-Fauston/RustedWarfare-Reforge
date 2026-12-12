package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.approach
import com.rustedwarfare.reforge.core.sim.immutable

import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt


internal fun LocomotionModule.isCandidateLpFeasiblePrim(
    cand: LocomotionModule.Vec2,
    wallLines: ArrayList<LocomotionModule.HalfPlane>,
    dynCount: Int,
    dynPx: DoubleArray,
    dynPy: DoubleArray,
    dynNx: DoubleArray,
    dynNy: DoubleArray,
    worstDyn: Double,
): Boolean {
    for (i in 0 until wallLines.size) {
        if (wallLines[i].signedMargin(cand) < -1e-4) return false
    }
    for (i in 0 until dynCount) {
        if ((cand.x - dynPx[i]) * dynNx[i] + (cand.y - dynPy[i]) * dynNy[i] < worstDyn - 1e-3) return false
    }
    return true
}

internal fun LocomotionModule.solveLinearProgramWallAndDynPrimInto(
    wallLines: ArrayList<LocomotionModule.HalfPlane>,
    dynCount: Int,
    skipPushable: Boolean,
    dynamicPushable: BooleanArray,
    maxSpeed: Double,
    prefVx: Double,
    prefVy: Double,
    scratch: LocomotionModule.Scratch,
): Boolean {
    val px = scratch.lpPx; val py = scratch.lpPy
    val nx = scratch.lpNx; val ny = scratch.lpNy
    val dx = scratch.lpDx; val dy = scratch.lpDy
    val numFixed = wallLines.size
    var n = 0
    for (i in 0 until numFixed) {
        if (n >= px.size) break
        val hp = wallLines[i]
        px[n] = hp.point.x; py[n] = hp.point.y
        nx[n] = hp.normal.x; ny[n] = hp.normal.y
        dx[n] = hp.direction.x; dy[n] = hp.direction.y
        n++
    }
    val dPx = scratch.dynPx; val dPy = scratch.dynPy
    val dNx = scratch.dynNx; val dNy = scratch.dynNy
    val dDx = scratch.dynDx; val dDy = scratch.dynDy
    for (i in 0 until dynCount) {
        if (skipPushable && i < dynamicPushable.size && dynamicPushable[i]) continue
        if (n >= px.size) break
        px[n] = dPx[i]; py[n] = dPy[i]
        nx[n] = dNx[i]; ny[n] = dNy[i]
        dx[n] = dDx[i]; dy[n] = dDy[i]
        n++
    }
    val res = scratch.lpOutXY
    val lineFail = linearProgram2Prim(
        px, py, nx, ny, dx, dy, n, maxSpeed,
        prefVx, prefVy, directionOpt = false,
        tieX = prefVx, tieY = prefVy, outXY = res,
    )
    if (lineFail < n) {
        linearProgram3Prim(
            px, py, nx, ny, dx, dy, n, numFixed, lineFail, maxSpeed,
            prefVx, prefVy,
            scratch.projPx, scratch.projPy, scratch.projNx, scratch.projNy, scratch.projDx, scratch.projDy,
            outXY = res,
        )
        return true
    }
    return false
}

/** Zero-allocation primitive ORCA half-plane writer mathematically identical to [buildDynamicOrcaPlane]. */
internal fun LocomotionModule.buildDynamicOrcaPlaneIntoPrim(
    relX: Double,
    relY: Double,
    distSq: Double,
    dist: Double,
    ownVx: Double,
    ownVy: Double,
    peerVx: Double,
    peerVy: Double,
    peerSpeed: Double,
    combinedRadius: Double,
    timeHorizon: Double,
    delta: Double,
    responsibility: Double,
    desDirX: Double,
    desDirY: Double,
    peerMoving: Boolean,
    tieBreakSign: Double,
    outIdx: Int,
    scratch: LocomotionModule.Scratch,
): Boolean {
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
                unitWx = wx / wLen; unitWy = wy / wLen
            } else {
                unitWx = -desDirY; unitWy = desDirX
            }
            normX = unitWx; normY = unitWy
            val scaleU = combinedRadius * invTau - wLen
            ux = unitWx * scaleU; uy = unitWy * scaleU
        } else {
            val leg = sqrt(max(0.0, distSq - combinedRadiusSq))
            val cross = relX * wy - relY * wx
            val opposing = peerMoving && peerSpeed > LocomotionModule.EPS &&
                (peerVx * desDirX + peerVy * desDirY) / peerSpeed < -0.20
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
                normX = -legDirY; normY = legDirX
            } else {
                normX = legDirY; normY = -legDirX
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
            unitWx = wx / wLen; unitWy = wy / wLen
        } else if (dist > LocomotionModule.EPS) {
            unitWx = -relX / dist; unitWy = -relY / dist
        } else {
            unitWx = -desDirY; unitWy = desDirX
        }
        normX = unitWx; normY = unitWy
        val scaleU = combinedRadius * invStep - wLen
        ux = unitWx * scaleU; uy = unitWy * scaleU
    }

    val nLen = sqrt(normX * normX + normY * normY)
    if (nLen <= LocomotionModule.EPS) return false
    val unx = normX / nLen
    val uny = normY / nLen

    scratch.dynPx[outIdx] = ownVx + ux * responsibility
    scratch.dynPy[outIdx] = ownVy + uy * responsibility
    scratch.dynNx[outIdx] = unx
    scratch.dynNy[outIdx] = uny
    scratch.dynDx[outIdx] = uny
    scratch.dynDy[outIdx] = -unx
    return true
}

internal fun LocomotionModule.isCandidateLpFeasible(
    cand: LocomotionModule.Vec2,
    wallLines: ArrayList<LocomotionModule.HalfPlane>,
    dynamicLines: ArrayList<LocomotionModule.HalfPlane>,
    worstDyn: Double,
): Boolean {
    for (i in 0 until wallLines.size) {
        if (wallLines[i].signedMargin(cand) < -1e-4) return false
    }
    for (i in 0 until dynamicLines.size) {
        if (dynamicLines[i].signedMargin(cand) < worstDyn - 1e-3) return false
    }
    return true
}


internal fun LocomotionModule.buildDynamicOrcaPlane(
    relPos: LocomotionModule.Vec2,
    ownVel: LocomotionModule.Vec2,
    peerVel: LocomotionModule.Vec2,
    combinedRadius: Double,
    timeHorizon: Double,
    delta: Double,
    responsibility: Double,
    desiredDir: LocomotionModule.Vec2,
    peerMoving: Boolean,
    tieBreakSign: Double,
): LocomotionModule.HalfPlane? {
    val distSq = relPos.lengthSq()
    val combinedRadiusSq = combinedRadius * combinedRadius
    val relVel = ownVel - peerVel
    val invTau = 1.0 / max(delta, timeHorizon)

    val u: LocomotionModule.Vec2
    val normal: LocomotionModule.Vec2

    if (distSq > combinedRadiusSq) {
        val w = relVel - relPos * invTau
        val wLenSq = w.lengthSq()
        val dotProduct1 = w.dot(relPos)

        if (dotProduct1 < 0.0 && dotProduct1 * dotProduct1 > combinedRadiusSq * wLenSq) {
            val wLen = sqrt(wLenSq)
            val unitW = if (wLen > LocomotionModule.EPS) LocomotionModule.Vec2(w.x / wLen, w.y / wLen) else LocomotionModule.Vec2(-desiredDir.y, desiredDir.x)
            normal = unitW
            u = unitW * (combinedRadius * invTau - wLen)
        } else {
            val leg = sqrt(max(0.0, distSq - combinedRadiusSq))
            val cross = relPos.det(w)

            val peerSpeed = peerVel.length()
            val opposing = peerMoving && peerSpeed > LocomotionModule.EPS &&
                (peerVel.x * desiredDir.x + peerVel.y * desiredDir.y) / peerSpeed < -0.20
            val biasThreshold = when {
                opposing -> 0.42 * sqrt(distSq) * max(0.25, w.length())
                peerMoving -> 0.18 * sqrt(distSq) * max(0.2, w.length())
                else -> 0.04 * sqrt(distSq) * max(0.1, w.length())
            }
            val chooseRightLeg = when {
                cross > biasThreshold -> true
                cross < -biasThreshold -> false
                else -> if (opposing) true else tieBreakSign >= 0.0
            }

            val legDir: LocomotionModule.Vec2
            val legNormal: LocomotionModule.Vec2
            if (chooseRightLeg) {
                legDir = LocomotionModule.Vec2(
                    (relPos.x * leg - relPos.y * combinedRadius) / distSq,
                    (relPos.x * combinedRadius + relPos.y * leg) / distSq,
                ).normalized()
                legNormal = LocomotionModule.Vec2(-legDir.y, legDir.x)
            } else {
                legDir = LocomotionModule.Vec2(
                    (relPos.x * leg + relPos.y * combinedRadius) / distSq,
                    (-relPos.x * combinedRadius + relPos.y * leg) / distSq,
                ).normalized()
                legNormal = LocomotionModule.Vec2(legDir.y, -legDir.x)
            }
            val proj = relVel.dot(legDir)
            u = legDir * proj - relVel
            normal = legNormal
        }
    } else {
        val invStep = 1.0 / max(delta, 2.0)
        val w = relVel - relPos * invStep
        val wLen = w.length()
        val unitW = if (wLen > LocomotionModule.EPS) {
            LocomotionModule.Vec2(w.x / wLen, w.y / wLen)
        } else {
            val dist = sqrt(distSq)
            if (dist > LocomotionModule.EPS) LocomotionModule.Vec2(-relPos.x / dist, -relPos.y / dist)
            else LocomotionModule.Vec2(-desiredDir.y, desiredDir.x)
        }
        normal = unitW
        u = unitW * (combinedRadius * invStep - wLen)
    }

    val normUnit = normal.normalized()
    if (normUnit.lengthSq() <= LocomotionModule.EPS) return null
    val point = ownVel + u * responsibility
    return LocomotionModule.HalfPlane(point = point, normal = normUnit)
}

internal fun LocomotionModule.buildStaticWallHalfPlanes(
    terrain: PlanningTerrain,
    pos: Position,
    hardRadius: Double,
    wallTimeHorizon: Double,
    delta: Double,
    maxSpeed: Double,
): List<LocomotionModule.HalfPlane> {
    val out = ArrayList<LocomotionModule.HalfPlane>(12)
    val scratch = LocomotionModule.scratchPool.get()
    buildStaticWallHalfPlanesInto(
        terrain, pos, hardRadius, hardRadius, wallTimeHorizon, delta, maxSpeed, scratch.wallCands, out,
    )
    return out
}

internal fun LocomotionModule.buildStaticWallHalfPlanesInto(
    terrain: PlanningTerrain,
    pos: Position,
    wallRadius: Double,
    boundaryRadius: Double,
    wallTimeHorizon: Double,
    delta: Double,
    maxSpeed: Double,
    candsBuf: Array<LocomotionModule.WallCand>,
    outLines: ArrayList<LocomotionModule.HalfPlane>,
) {
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val mapW = terrain.widthTiles * tw
    val mapH = terrain.heightTiles * th
    val invWallTau = 1.0 / max(delta, wallTimeHorizon)
    val borderReach = boundaryRadius + maxSpeed * wallTimeHorizon * 0.85 + 3.0
    val wallReach = wallRadius + maxSpeed * wallTimeHorizon * 0.85 + 3.0

    val leftGap = pos.x - boundaryRadius
    if (leftGap < borderReach) outLines.add(LocomotionModule.HalfPlane(LocomotionModule.Vec2(-leftGap * invWallTau, 0.0), LocomotionModule.Vec2(1.0, 0.0)))
    val rightGap = (mapW - pos.x) - boundaryRadius
    if (rightGap < borderReach) outLines.add(LocomotionModule.HalfPlane(LocomotionModule.Vec2(rightGap * invWallTau, 0.0), LocomotionModule.Vec2(-1.0, 0.0)))
    val topGap = pos.y - boundaryRadius
    if (topGap < borderReach) outLines.add(LocomotionModule.HalfPlane(LocomotionModule.Vec2(0.0, -topGap * invWallTau), LocomotionModule.Vec2(0.0, 1.0)))
    val bottomGap = (mapH - pos.y) - boundaryRadius
    if (bottomGap < borderReach) outLines.add(LocomotionModule.HalfPlane(LocomotionModule.Vec2(0.0, bottomGap * invWallTau), LocomotionModule.Vec2(0.0, -1.0)))

    val centerCol = floor(pos.x / tw).toInt()
    val centerRow = floor(pos.y / th).toInt()
    val scanTiles = max(LocomotionModule.MAX_WALL_TILES_RADIUS, (wallReach / min(tw, th)).toInt().coerceAtMost(3))
    if (centerCol in 0 until terrain.widthTiles &&
        centerRow in 0 until terrain.heightTiles &&
        terrain.clearanceRings(centerCol, centerRow) > scanTiles
    ) {
        return
    }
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
            val closestX = pos.x.coerceIn(minX, maxX)
            val closestY = pos.y.coerceIn(minY, maxY)
            val dx = pos.x - closestX
            val dy = pos.y - closestY
            val dist = sqrt(dx * dx + dy * dy)
            if (dist > wallReach) continue

            val normal = if (dist > LocomotionModule.EPS) {
                LocomotionModule.Vec2(dx / dist, dy / dist)
            } else {
                val dL = pos.x - minX
                val dR = maxX - pos.x
                val dT = pos.y - minY
                val dB = maxY - pos.y
                val m = min(min(dL, dR), min(dT, dB))
                when (m) {
                    dL -> LocomotionModule.Vec2(-1.0, 0.0)
                    dR -> LocomotionModule.Vec2(1.0, 0.0)
                    dT -> LocomotionModule.Vec2(0.0, -1.0)
                    else -> LocomotionModule.Vec2(0.0, 1.0)
                }
            }
            val gap = dist - wallRadius
            val minNormalVel = if (gap >= 0.0) -gap * invWallTau
            else (-gap / max(delta, 2.0)).coerceAtMost(maxSpeed * 0.5)
            val plane = LocomotionModule.HalfPlane(point = normal * minNormalVel, normal = normal)
            if (candCount < candsBuf.size) {
                // Insertion sort by ascending `dist` (candCount <= 49, typically <= 8 -> 0 allocation!)
                var ins = candCount++
                val slot = candsBuf[ins]
                while (ins > 0 && dist < candsBuf[ins - 1].dist) {
                    candsBuf[ins] = candsBuf[ins - 1]
                    ins--
                }
                slot.dist = dist
                slot.plane = plane
                candsBuf[ins] = slot
            }
        }
    }

    val maxTileWalls = 8
    var added = 0
    for (i in 0 until candCount) {
        val cand = candsBuf[i].plane
        var redundant = false
        for (j in 0 until outLines.size) {
            val existing = outLines[j]
            if (existing.normal.dot(cand.normal) > 0.985) {
                if (existing.point.dot(existing.normal) >= cand.point.dot(cand.normal) - 1e-4) {
                    redundant = true
                    break
                }
            }
        }
        if (!redundant) {
            outLines.add(cand)
            added++
            if (added >= maxTileWalls) break
        }
    }
}

