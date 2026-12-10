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


internal fun LocomotionModule.solveLinearProgramImpl(
    lines: List<LocomotionModule.HalfPlane>,
    numFixed: Int,
    maxSpeed: Double,
    prefVelocity: LocomotionModule.Vec2,
): LocomotionModule.LpResult {
    val scratch = LocomotionModule.scratchPool.get()
    return solveLinearProgramScratch(lines, numFixed, maxSpeed, prefVelocity, scratch.projLines, scratch.lpOut)
}

internal fun LocomotionModule.solveLinearProgramScratch(
    lines: List<LocomotionModule.HalfPlane>,
    numFixed: Int,
    maxSpeed: Double,
    prefVelocity: LocomotionModule.Vec2,
    projLinesBuf: ArrayList<LocomotionModule.HalfPlane>,
    out: Array<LocomotionModule.Vec2>,
): LocomotionModule.LpResult {
    val n = lines.size
    val scratch = LocomotionModule.scratchPool.get()
    if (n <= scratch.lpPx.size) {
        val px = scratch.lpPx
        val py = scratch.lpPy
        val nx = scratch.lpNx
        val ny = scratch.lpNy
        val dx = scratch.lpDx
        val dy = scratch.lpDy
        for (i in 0 until n) {
            val hp = lines[i]
            px[i] = hp.point.x
            py[i] = hp.point.y
            nx[i] = hp.normal.x
            ny[i] = hp.normal.y
            dx[i] = hp.direction.x
            dy[i] = hp.direction.y
        }
        val res = scratch.lpOutXY
        val lineFail = linearProgram2Prim(
            px, py, nx, ny, dx, dy, n, maxSpeed,
            prefVelocity.x, prefVelocity.y, directionOpt = false,
            tieX = prefVelocity.x, tieY = prefVelocity.y, outXY = res,
        )
        if (lineFail < n) {
            linearProgram3Prim(
                px, py, nx, ny, dx, dy, n, numFixed, lineFail, maxSpeed,
                prefVelocity.x, prefVelocity.y,
                scratch.projPx, scratch.projPy, scratch.projNx, scratch.projNy, scratch.projDx, scratch.projDy,
                outXY = res,
            )
            return LocomotionModule.LpResult(LocomotionModule.Vec2(res[0], res[1]), used3dFallback = true)
        }
        return LocomotionModule.LpResult(LocomotionModule.Vec2(res[0], res[1]), used3dFallback = false)
    }
    val lineFail = linearProgram2(lines, maxSpeed, prefVelocity, directionOpt = false, tieBreakPref = prefVelocity, result = out)
    if (lineFail < lines.size) {
        linearProgram3(lines, numFixed, lineFail, maxSpeed, prefVelocity, projLinesBuf, out)
        return LocomotionModule.LpResult(out[0], used3dFallback = true)
    }
    return LocomotionModule.LpResult(out[0], used3dFallback = false)
}

internal fun LocomotionModule.linearProgram1Prim(
    px: DoubleArray, py: DoubleArray, dx: DoubleArray, dy: DoubleArray,
    lineNo: Int, radius: Double,
    optX: Double, optY: Double, directionOpt: Boolean,
    tieX: Double, tieY: Double, outXY: DoubleArray,
): Boolean {
    val lpx = px[lineNo]; val lpy = py[lineNo]
    val ldx = dx[lineNo]; val ldy = dy[lineNo]
    val dotProduct = lpx * ldx + lpy * ldy
    val discriminant = dotProduct * dotProduct + radius * radius - (lpx * lpx + lpy * lpy)
    if (discriminant < 0.0) return false

    val sqrtDisc = sqrt(discriminant)
    var tLeft = -dotProduct - sqrtDisc
    var tRight = -dotProduct + sqrtDisc

    for (i in 0 until lineNo) {
        val odx = dx[i]; val ody = dy[i]
        val denominator = ldx * ody - ldy * odx
        val diffX = lpx - px[i]; val diffY = lpy - py[i]
        val numerator = odx * diffY - ody * diffX
        if (abs(denominator) <= LocomotionModule.EPS) {
            if (numerator < 0.0) return false
            continue
        }
        val t = numerator / denominator
        if (denominator >= 0.0) {
            if (t < tRight) tRight = t
        } else {
            if (t > tLeft) tLeft = t
        }
        if (tLeft > tRight) return false
    }

    val tChosen = if (directionOpt) {
        val dirProj = optX * ldx + optY * ldy
        when {
            dirProj > LocomotionModule.EPS -> tRight
            dirProj < -LocomotionModule.EPS -> tLeft
            else -> clamp(ldx * (tieX - lpx) + ldy * (tieY - lpy), tLeft, tRight)
        }
    } else {
        val t = ldx * (optX - lpx) + ldy * (optY - lpy)
        when {
            t < tLeft -> tLeft
            t > tRight -> tRight
            else -> t
        }
    }
    outXY[0] = lpx + ldx * tChosen
    outXY[1] = lpy + ldy * tChosen
    return true
}

internal fun LocomotionModule.linearProgram2Prim(
    px: DoubleArray, py: DoubleArray, nx: DoubleArray, ny: DoubleArray, dx: DoubleArray, dy: DoubleArray,
    count: Int, radius: Double,
    optX: Double, optY: Double, directionOpt: Boolean,
    tieX: Double, tieY: Double, outXY: DoubleArray,
): Int {
    if (directionOpt) {
        outXY[0] = optX * radius
        outXY[1] = optY * radius
    } else {
        val optSq = optX * optX + optY * optY
        if (optSq > radius * radius) {
            val len = sqrt(optSq)
            val s = if (len > LocomotionModule.EPS) radius / len else 0.0
            outXY[0] = optX * s
            outXY[1] = optY * s
        } else {
            outXY[0] = optX
            outXY[1] = optY
        }
    }
    for (i in 0 until count) {
        val margin = (outXY[0] - px[i]) * nx[i] + (outXY[1] - py[i]) * ny[i]
        if (margin < -LocomotionModule.EPS) {
            val saveX = outXY[0]
            val saveY = outXY[1]
            if (!linearProgram1Prim(px, py, dx, dy, i, radius, optX, optY, directionOpt, tieX, tieY, outXY)) {
                outXY[0] = saveX
                outXY[1] = saveY
                return i
            }
        }
    }
    return count
}

internal fun LocomotionModule.linearProgram3Prim(
    px: DoubleArray, py: DoubleArray, nx: DoubleArray, ny: DoubleArray, dx: DoubleArray, dy: DoubleArray,
    count: Int, numFixed: Int, beginLine: Int, radius: Double,
    prefX: Double, prefY: Double,
    projPx: DoubleArray, projPy: DoubleArray, projNx: DoubleArray, projNy: DoubleArray, projDx: DoubleArray, projDy: DoubleArray,
    outXY: DoubleArray,
) {
    var distance = 0.0
    val start = max(numFixed, beginLine)
    for (i in start until count) {
        val marginI = (outXY[0] - px[i]) * nx[i] + (outXY[1] - py[i]) * ny[i]
        if (marginI < -distance) {
            var pCount = 0
            for (k in 0 until numFixed) {
                projPx[pCount] = px[k]; projPy[pCount] = py[k]
                projNx[pCount] = nx[k]; projNy[pCount] = ny[k]
                projDx[pCount] = dx[k]; projDy[pCount] = dy[k]
                pCount++
            }
            val idxI = dx[i]; val idyI = dy[i]
            val ipxI = px[i]; val ipyI = py[i]
            for (j in numFixed until i) {
                val jdx = dx[j]; val jdy = dy[j]
                val determinant = idxI * jdy - idyI * jdx
                val ptX: Double
                val ptY: Double
                if (abs(determinant) <= LocomotionModule.EPS) {
                    if (idxI * jdx + idyI * jdy > 0.0) {
                        continue
                    } else {
                        ptX = (ipxI + px[j]) * 0.5
                        ptY = (ipyI + py[j]) * 0.5
                    }
                } else {
                    val factor = (jdx * (ipyI - py[j]) - jdy * (ipxI - px[j])) / determinant
                    ptX = ipxI + idxI * factor
                    ptY = ipyI + idyI * factor
                }
                val rx = jdx - idxI
                val ry = jdy - idyI
                val rLen = sqrt(rx * rx + ry * ry)
                if (rLen > LocomotionModule.EPS && pCount < projPx.size) {
                    val ndx = rx / rLen
                    val ndy = ry / rLen
                    projPx[pCount] = ptX; projPy[pCount] = ptY
                    projDx[pCount] = ndx; projDy[pCount] = ndy
                    projNx[pCount] = -ndy; projNy[pCount] = ndx
                    pCount++
                }
            }
            val saveX = outXY[0]
            val saveY = outXY[1]
            if (linearProgram2Prim(
                    projPx, projPy, projNx, projNy, projDx, projDy, pCount, radius,
                    nx[i], ny[i], directionOpt = true, tieX = prefX, tieY = prefY, outXY = outXY,
                ) < pCount
            ) {
                outXY[0] = saveX
                outXY[1] = saveY
            }
            distance = -((outXY[0] - ipxI) * nx[i] + (outXY[1] - ipyI) * ny[i])
        }
    }
}

internal fun LocomotionModule.linearProgram1(
    lines: List<LocomotionModule.HalfPlane>,
    lineNo: Int,
    radius: Double,
    optVelocity: LocomotionModule.Vec2,
    directionOpt: Boolean,
    tieBreakPref: LocomotionModule.Vec2,
    result: Array<LocomotionModule.Vec2>,
): Boolean {
    val line = lines[lineNo]
    val dotProduct = line.point.dot(line.direction)
    val discriminant = dotProduct * dotProduct + radius * radius - line.point.lengthSq()
    if (discriminant < 0.0) return false

    val sqrtDisc = sqrt(discriminant)
    var tLeft = -dotProduct - sqrtDisc
    var tRight = -dotProduct + sqrtDisc

    for (i in 0 until lineNo) {
        val other = lines[i]
        val denominator = line.direction.det(other.direction)
        val numerator = other.direction.det(line.point - other.point)
        if (abs(denominator) <= LocomotionModule.EPS) {
            if (numerator < 0.0) return false
            continue
        }
        val t = numerator / denominator
        if (denominator >= 0.0) {
            tRight = min(tRight, t)
        } else {
            tLeft = max(tLeft, t)
        }
        if (tLeft > tRight) return false
    }

    if (directionOpt) {
        val dirProj = optVelocity.dot(line.direction)
        result[0] = when {
            dirProj > LocomotionModule.EPS -> line.point + line.direction * tRight
            dirProj < -LocomotionModule.EPS -> line.point + line.direction * tLeft
            else -> {
                val tPref = clamp(line.direction.dot(tieBreakPref - line.point), tLeft, tRight)
                line.point + line.direction * tPref
            }
        }
    } else {
        val t = line.direction.dot(optVelocity - line.point)
        result[0] = when {
            t < tLeft -> line.point + line.direction * tLeft
            t > tRight -> line.point + line.direction * tRight
            else -> line.point + line.direction * t
        }
    }
    return true
}

internal fun LocomotionModule.linearProgram2(
    lines: List<LocomotionModule.HalfPlane>,
    radius: Double,
    optVelocity: LocomotionModule.Vec2,
    directionOpt: Boolean,
    tieBreakPref: LocomotionModule.Vec2,
    result: Array<LocomotionModule.Vec2>,
): Int {
    result[0] = if (directionOpt) {
        optVelocity * radius
    } else if (optVelocity.lengthSq() > radius * radius) {
        optVelocity.normalized() * radius
    } else {
        optVelocity
    }

    for (i in 0 until lines.size) {
        if (lines[i].signedMargin(result[0]) < -LocomotionModule.EPS) {
            val tempResult = result[0]
            if (!linearProgram1(lines, i, radius, optVelocity, directionOpt, tieBreakPref, result)) {
                result[0] = tempResult
                return i
            }
        }
    }
    return lines.size
}

internal fun LocomotionModule.linearProgram3(
    lines: List<LocomotionModule.HalfPlane>,
    numFixed: Int,
    beginLine: Int,
    radius: Double,
    prefVelocity: LocomotionModule.Vec2,
    projLines: ArrayList<LocomotionModule.HalfPlane>,
    result: Array<LocomotionModule.Vec2>,
) {
    var distance = 0.0
    val start = max(numFixed, beginLine)
    for (i in start until lines.size) {
        if (lines[i].signedMargin(result[0]) < -distance) {
            projLines.clear()
            for (k in 0 until numFixed) {
                projLines.add(lines[k])
            }
            for (j in numFixed until i) {
                val determinant = lines[i].direction.det(lines[j].direction)
                val pt: LocomotionModule.Vec2
                if (abs(determinant) <= LocomotionModule.EPS) {
                    if (lines[i].direction.dot(lines[j].direction) > 0.0) {
                        continue
                    } else {
                        pt = (lines[i].point + lines[j].point) * 0.5
                    }
                } else {
                    val factor = lines[j].direction.det(lines[i].point - lines[j].point) / determinant
                    pt = lines[i].point + lines[i].direction * factor
                }
                val dir = (lines[j].direction - lines[i].direction).normalized()
                if (dir.lengthSq() > LocomotionModule.EPS) {
                    val norm = LocomotionModule.Vec2(-dir.y, dir.x)
                    projLines.add(LocomotionModule.HalfPlane(point = pt, normal = norm, direction = dir))
                }
            }
            val tempResult = result[0]
            if (linearProgram2(projLines, radius, lines[i].normal, directionOpt = true, tieBreakPref = prefVelocity, result = result) < projLines.size) {
                result[0] = tempResult
            }
            distance = -lines[i].signedMargin(result[0])
        }
    }
}

internal fun LocomotionModule.canPushMassPrim(selfMass: Double, peerMass: Double): Boolean =
    selfMass > 0.0 && peerMass > 0.0 && peerMass / selfMass <= 8.0

internal fun LocomotionModule.canPushMassFrozen(selfMass: Double?, peerMass: Double?): Boolean {
    if (selfMass == null || !selfMass.isFinite() || selfMass <= 0.0) return false
    if (peerMass == null || !peerMass.isFinite() || peerMass <= 0.0) return false
    return peerMass / selfMass <= 8.0
}

internal fun LocomotionModule.isProbeClearOfAnchoredPeersSoa(
    probeX: Double,
    probeY: Double,
    currentPeerSlot: Int,
    selfHalfWidth: Double,
    soa: NavStepSoA,
    neighborSlots: IntArray,
    neighborCount: Int,
    ignoredContactUnitId: String?,
): Boolean {
    val ids = soa.unitIds
    val posX = soa.posX
    val posY = soa.posY
    val hardR = soa.hardRadius
    for (i in 0 until neighborCount) {
        val otherSlot = neighborSlots[i]
        if (otherSlot == currentPeerSlot) continue
        if (ignoredContactUnitId != null && ids[otherSlot] == ignoredContactUnitId) continue
        if (!soa.isAnchored(otherSlot)) continue
        val dx = probeX - posX[otherSlot]
        val dy = probeY - posY[otherSlot]
        val minSep = selfHalfWidth + hardR[otherSlot] * 0.95
        if (dx * dx + dy * dy < minSep * minSep) return false
    }
    return true
}

internal fun LocomotionModule.computeResponsibilitySoa(
    selfMassPrim: Double,
    selfRadius: Double,
    selfMove: MovementProfile,
    soa: NavStepSoA,
    peerSlot: Int,
    peerAnchored: Boolean,
): Double {
    if (peerAnchored) return 1.0
    val peerHard = soa.hardRadius[peerSlot]
    val selfMass = if (selfMassPrim > 0.0) selfMassPrim else (selfRadius * selfRadius * 50.0)
    val rawPeerMass = soa.mass[peerSlot]
    val peerMass = if (rawPeerMass > 0.0) rawPeerMass else (peerHard * peerHard * 50.0)
    val selfArea = max(1.0, selfRadius * selfRadius)
    val peerArea = max(1.0, peerHard * peerHard)
    val selfAgility = max(0.2, selfMove.moveSpeed * max(0.5, selfMove.maxTurnSpeed))
    val peerAgility = max(0.2, soa.moveSpeed[peerSlot] * max(0.5, soa.maxTurnSpeed[peerSlot]))
    val selfWeight = sqrt(max(1.0, selfMass) * selfArea) / sqrt(selfAgility)
    val peerWeight = sqrt(max(1.0, peerMass) * peerArea) / sqrt(peerAgility)
    if (selfWeight + peerWeight <= LocomotionModule.EPS) return 0.5
    val ratio = peerWeight / (selfWeight + peerWeight)
    return clamp(0.10 + 0.80 * ratio, 0.10, 0.90)
}

internal fun LocomotionModule.frozenVelocitySoa(
    soa: NavStepSoA,
    slot: Int,
    unit: MutableUnit?,
    movement: MovementProfile? = null,
): LocomotionModule.Vec2 {
    if (slot >= 0) {
        return if (soa.isSlidingMode(slot)) {
            LocomotionModule.Vec2(soa.flightVelX[slot], soa.flightVelY[slot])
        } else {
            LocomotionModule.Vec2.fromHeading(soa.heading[slot], soa.speed[slot])
        }
    }
    return frozenVelocity(null, unit, movement)
}

internal fun LocomotionModule.isProbeClearOfAnchoredPeers(
    probe: Position,
    currentPeerId: String,
    selfHalfWidth: Double,
    neighborsBuf: Array<FrozenSpatialUnit?>,
    neighborCount: Int,
    ignoredContactUnitId: String?,
): Boolean {
    for (i in 0 until neighborCount) {
        val other = neighborsBuf[i] ?: continue
        if (other.unitId == currentPeerId) continue
        if (ignoredContactUnitId != null && other.unitId == ignoredContactUnitId) continue
        if (!other.anchored) continue
        val dx = probe.x - other.position.x
        val dy = probe.y - other.position.y
        val minSep = selfHalfWidth + other.hardRadius * 0.95
        if (dx * dx + dy * dy < minSep * minSep) return false
    }
    return true
}

internal fun LocomotionModule.computeResponsibilityImpl(
    self: MutableUnit,
    selfRadius: Double,
    peer: FrozenSpatialUnit,
    peerUnit: MutableUnit?,
    peerAnchored: Boolean,
): Double = computeResponsibility(
    selfMassOpt = self.definition.mass,
    selfRadius = selfRadius,
    selfMove = UnitLocomotion.movement(self),
    peer = peer,
    peerAnchored = peerAnchored,
)

internal fun LocomotionModule.computeResponsibilityImpl(
    selfMassOpt: Double?,
    selfRadius: Double,
    selfMove: MovementProfile,
    peer: FrozenSpatialUnit,
    peerAnchored: Boolean,
): Double {
    if (peerAnchored) return 1.0
    val selfMass = selfMassOpt ?: (selfRadius * selfRadius * 50.0)
    val peerMass = peer.mass ?: (peer.hardRadius * peer.hardRadius * 50.0)
    val selfArea = max(1.0, selfRadius * selfRadius)
    val peerArea = max(1.0, peer.hardRadius * peer.hardRadius)
    val selfAgility = max(0.2, selfMove.moveSpeed * max(0.5, selfMove.maxTurnSpeed))
    val peerAgility = max(0.2, peer.moveSpeed * max(0.5, peer.maxTurnSpeed))
    val selfWeight = sqrt(max(1.0, selfMass) * selfArea) / sqrt(selfAgility)
    val peerWeight = sqrt(max(1.0, peerMass) * peerArea) / sqrt(peerAgility)
    if (selfWeight + peerWeight <= LocomotionModule.EPS) return 0.5
    val ratio = peerWeight / (selfWeight + peerWeight)
    return clamp(0.10 + 0.80 * ratio, 0.10, 0.90)
}

internal fun LocomotionModule.frozenVelocity(snap: FrozenSpatialUnit): LocomotionModule.Vec2 {
    return if (snap.slidingMode) LocomotionModule.Vec2(snap.flightVelocity.x, snap.flightVelocity.y)
    else LocomotionModule.Vec2.fromHeading(snap.heading, snap.speed)
}

internal fun LocomotionModule.frozenVelocity(snap: FrozenSpatialUnit?, unit: MutableUnit?, movement: MovementProfile? = null): LocomotionModule.Vec2 {
    if (snap != null) return frozenVelocity(snap)
    val useSliding = movement?.slidingMode == true ||
        (unit != null && UnitLocomotion.movement(unit).slidingMode)
    if (unit != null) {
        if (useSliding) return LocomotionModule.Vec2(unit.flightVelocity.x, unit.flightVelocity.y)
        return LocomotionModule.Vec2.fromHeading(unit.heading, unit.speed)
    }
    return LocomotionModule.Vec2.ZERO
}

internal fun LocomotionModule.headingFromVector(v: LocomotionModule.Vec2): Double {
    val deg = Math.toDegrees(atan2(v.x, -v.y))
    return ((deg % 360.0) + 360.0) % 360.0
}

internal fun LocomotionModule.passthrough(
    unit: MutableUnit,
    desiredTarget: Position,
    baseSpeedTarget: Double,
    maximumSpeed: Double,
): LocomotionModule.SolveResult {
    val desiredHeading = ScreenPlane.desired(unit.position, desiredTarget)
    val err = ScreenPlane.difference(desiredHeading, unit.heading)
    val frac = if (maximumSpeed > LocomotionModule.EPS) baseSpeedTarget / maximumSpeed else 0.0
    return LocomotionModule.SolveResult(
        applied = false,
        solvedVelocity = LocomotionModule.Vec2.fromHeading(desiredHeading, baseSpeedTarget),
        targetHeadingDeg = desiredHeading,
        speedTarget = baseSpeedTarget,
        requestedFraction = frac,
        neighborCount = 0,
        wallConstraintCount = 0,
        used3dFallback = false,
        headingErrorDeg = err,
        nextAvoidHeadingDeg = null,
    )
}


internal fun LocomotionModule.stableTieHash(key: String): Long {
    var h = 1125899906842597L
    for (i in 0 until key.length) {
        h = 31L * h + key[i].code.toLong()
    }
    return h xor (h ushr 32)
}

internal fun LocomotionModule.clamp(v: Double, lo: Double, hi: Double): Double = when {
    v < lo -> lo
    v > hi -> hi
    else -> v
}
