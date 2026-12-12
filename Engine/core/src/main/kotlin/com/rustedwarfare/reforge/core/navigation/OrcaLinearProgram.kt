package com.rustedwarfare.reforge.core.navigation

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Standard 2D velocity-space half-plane constraint in RVO2 (van den Berg et al., 2011) convention:
 * all feasible velocities `v` satisfy `(v - point) · normal >= 0`, where `normal = (-directionY, directionX)`
 * lies to the left of the unit line direction `(directionX, directionY)`.
 */
data class OrcaLine(
    val pointX: Double,
    val pointY: Double,
    val directionX: Double,
    val directionY: Double,
) {
    val normalX: Double get() = -directionY
    val normalY: Double get() = directionX

    /** True when this line is degenerate or contains non-finite coordinates and imposes no constraint. */
    val isDegenerate: Boolean
        get() = !pointX.isFinite() || !pointY.isFinite() ||
            !directionX.isFinite() || !directionY.isFinite() ||
            hypot(directionX, directionY) <= LocomotionModule.EPS

    companion object {
        /** Explicit degenerate unconstrained line returned when normal is zero or non-finite. */
        val UNCONSTRAINED: OrcaLine = OrcaLine(0.0, 0.0, 0.0, 0.0)

        /**
         * Constructs an [OrcaLine] passing through `(pointX, pointY)` with inward feasible unit
         * normal `(normalX, normalY)`. Returns [UNCONSTRAINED] for zero or non-finite inputs.
         */
        fun fromPointAndNormal(
            pointX: Double,
            pointY: Double,
            normalX: Double,
            normalY: Double,
        ): OrcaLine {
            if (!pointX.isFinite() || !pointY.isFinite() || !normalX.isFinite() || !normalY.isFinite()) {
                return UNCONSTRAINED
            }
            val len = hypot(normalX, normalY)
            if (len <= LocomotionModule.EPS) {
                return UNCONSTRAINED
            }
            val nx = normalX / len
            val ny = normalY / len
            // normal = (-dy, dx) => dx = ny, dy = -nx
            return OrcaLine(pointX, pointY, ny, -nx)
        }
    }
}

/** Result of solving a 2D/3D RVO2 half-plane linear program within speed disc `||v|| <= maxSpeed`. */
data class OrcaLpSolution(
    val vx: Double,
    val vy: Double,
    val used3dFallback: Boolean,
    val failedLineIndex: Int,
)

/**
 * Public scalar 2D/3D RVO2 half-plane linear program pure-math facade over `:Engine:core`
 * (`ADR-024 §2.4` / `ENG-P027-007`).
 *
 * Exposes standard textbook 2011 RVO2 `linearProgram2` and `linearProgram3` primitives for
 * `:Engine:research` Track A policies without exposing internal engine scratch state.
 */
object OrcaLinearProgram {
    private class NormalizedLines(
        val count: Int,
        val px: DoubleArray,
        val py: DoubleArray,
        val nx: DoubleArray,
        val ny: DoubleArray,
        val dx: DoubleArray,
        val dy: DoubleArray,
        val origIndex: IntArray,
        val fixedCount: Int,
        val beginIndex: Int,
    )

    private fun sanitizeSpeed(maxSpeed: Double): Double =
        if (maxSpeed.isFinite() && maxSpeed > 0.0) maxSpeed else 0.0

    private fun sanitizeScalar(v: Double): Double =
        if (v.isFinite()) v else 0.0

    private fun normalizeLines(lines: List<OrcaLine>, numFixed: Int, beginLine: Int): NormalizedLines {
        val rawN = lines.size
        val px = DoubleArray(rawN)
        val py = DoubleArray(rawN)
        val nx = DoubleArray(rawN)
        val ny = DoubleArray(rawN)
        val dx = DoubleArray(rawN)
        val dy = DoubleArray(rawN)
        val origIndex = IntArray(rawN)
        var valid = 0
        var fixedValid = 0
        var mappedBegin = -1
        for (i in 0 until rawN) {
            val line = lines[i]
            if (!line.pointX.isFinite() || !line.pointY.isFinite() ||
                !line.directionX.isFinite() || !line.directionY.isFinite()
            ) continue
            val len = hypot(line.directionX, line.directionY)
            if (len <= LocomotionModule.EPS) continue
            val udx = line.directionX / len
            val udy = line.directionY / len
            if (mappedBegin < 0 && i >= beginLine) mappedBegin = valid
            if (i < numFixed) fixedValid++
            px[valid] = line.pointX
            py[valid] = line.pointY
            dx[valid] = udx
            dy[valid] = udy
            nx[valid] = -udy
            ny[valid] = udx
            origIndex[valid] = i
            valid++
        }
        return NormalizedLines(
            count = valid,
            px = px,
            py = py,
            nx = nx,
            ny = ny,
            dx = dx,
            dy = dy,
            origIndex = origIndex,
            fixedCount = fixedValid,
            beginIndex = if (mappedBegin < 0) valid else mappedBegin,
        )
    }

    /**
     * Solves the 2D linear program over [lines] within the disc `||v|| <= maxSpeed`, optimizing
     * proximity to `(prefVx, prefVy)` (or direction alignment when [directionOpt] is true).
     *
     * Degenerate or non-finite lines are ignored and valid line directions are normalized to unit length.
     * When all valid lines are feasible, `failedLineIndex == lines.size` and `used3dFallback == false`.
     * When infeasible, `failedLineIndex < lines.size` indicates the original index of the first violating line.
     */
    fun solveLinearProgram2(
        lines: List<OrcaLine>,
        maxSpeed: Double,
        prefVx: Double,
        prefVy: Double,
        directionOpt: Boolean = false,
    ): OrcaLpSolution {
        val safeRadius = sanitizeSpeed(maxSpeed)
        val safePrefVx = sanitizeScalar(prefVx)
        val safePrefVy = sanitizeScalar(prefVy)
        val norm = normalizeLines(lines, numFixed = 0, beginLine = 0)
        val out = DoubleArray(2)
        val lineFail = LocomotionModule.linearProgram2Prim(
            px = norm.px,
            py = norm.py,
            nx = norm.nx,
            ny = norm.ny,
            dx = norm.dx,
            dy = norm.dy,
            count = norm.count,
            radius = safeRadius,
            optX = safePrefVx,
            optY = safePrefVy,
            directionOpt = directionOpt,
            tieX = safePrefVx,
            tieY = safePrefVy,
            outXY = out,
        )
        val mappedFail = if (lineFail >= norm.count) lines.size else norm.origIndex[lineFail]
        return OrcaLpSolution(
            vx = sanitizeScalar(out[0]),
            vy = sanitizeScalar(out[1]),
            used3dFallback = false,
            failedLineIndex = mappedFail,
        )
    }

    /**
     * Primitive-array overload of [solveLinearProgram2]. Returns `failedLineIndex` (`lineCount` on success).
     * Runs zero-allocation directly when all rows are finite unit directions; safely filters/normalizes
     * degenerate or non-unit rows otherwise.
     */
    @Suppress("LongParameterList")
    fun solveLinearProgram2(
        px: DoubleArray,
        py: DoubleArray,
        nx: DoubleArray,
        ny: DoubleArray,
        dx: DoubleArray,
        dy: DoubleArray,
        lineCount: Int,
        maxSpeed: Double,
        prefVx: Double,
        prefVy: Double,
        directionOpt: Boolean = false,
        outXY: DoubleArray,
    ): Int {
        require(outXY.size >= 2) { "outXY must have length >= 2" }
        val count = max(0, min(lineCount, min(px.size, min(py.size, min(nx.size, min(ny.size, min(dx.size, dy.size)))))))
        val safeRadius = sanitizeSpeed(maxSpeed)
        val safePrefVx = sanitizeScalar(prefVx)
        val safePrefVy = sanitizeScalar(prefVy)

        var allCleanUnit = true
        for (i in 0 until count) {
            val dxi = dx[i]
            val dyi = dy[i]
            val nxi = nx[i]
            val nyi = ny[i]
            if (!px[i].isFinite() || !py[i].isFinite() || !dxi.isFinite() || !dyi.isFinite() ||
                !nxi.isFinite() || !nyi.isFinite()
            ) {
                allCleanUnit = false
                break
            }
            val dLenSq = dxi * dxi + dyi * dyi
            if (abs(dLenSq - 1.0) > 1e-6 || abs(nxi + dyi) > 1e-6 || abs(nyi - dxi) > 1e-6) {
                allCleanUnit = false
                break
            }
        }
        if (allCleanUnit) {
            return LocomotionModule.linearProgram2Prim(
                px = px, py = py, nx = nx, ny = ny, dx = dx, dy = dy,
                count = count, radius = safeRadius,
                optX = safePrefVx, optY = safePrefVy,
                directionOpt = directionOpt,
                tieX = safePrefVx, tieY = safePrefVy,
                outXY = outXY,
            )
        }

        val cPx = DoubleArray(count)
        val cPy = DoubleArray(count)
        val cNx = DoubleArray(count)
        val cNy = DoubleArray(count)
        val cDx = DoubleArray(count)
        val cDy = DoubleArray(count)
        val origIdx = IntArray(count)
        var valid = 0
        for (i in 0 until count) {
            if (!px[i].isFinite() || !py[i].isFinite() || !dx[i].isFinite() || !dy[i].isFinite()) continue
            val len = hypot(dx[i], dy[i])
            if (len <= LocomotionModule.EPS) continue
            val udx = dx[i] / len
            val udy = dy[i] / len
            cPx[valid] = px[i]
            cPy[valid] = py[i]
            cDx[valid] = udx
            cDy[valid] = udy
            cNx[valid] = -udy
            cNy[valid] = udx
            origIdx[valid] = i
            valid++
        }
        val fail = LocomotionModule.linearProgram2Prim(
            px = cPx, py = cPy, nx = cNx, ny = cNy, dx = cDx, dy = cDy,
            count = valid, radius = safeRadius,
            optX = safePrefVx, optY = safePrefVy,
            directionOpt = directionOpt,
            tieX = safePrefVx, tieY = safePrefVy,
            outXY = outXY,
        )
        return if (fail >= valid) count else origIdx[fail]
    }

    /**
     * Solves the 3D fallback linear program minimizing maximum penetration into dynamic lines
     * `lines[numFixed ..< lines.size]` while keeping static fixed lines `lines[0 ..< numFixed]` hard.
     */
    fun solveLinearProgram3(
        lines: List<OrcaLine>,
        numFixed: Int,
        beginLine: Int,
        maxSpeed: Double,
        prefVx: Double,
        prefVy: Double,
        initialVx: Double = 0.0,
        initialVy: Double = 0.0,
    ): OrcaLpSolution {
        val safeRadius = sanitizeSpeed(maxSpeed)
        val safePrefVx = sanitizeScalar(prefVx)
        val safePrefVy = sanitizeScalar(prefVy)
        val clampedFixed = numFixed.coerceIn(0, lines.size)
        val clampedBegin = beginLine.coerceIn(0, lines.size)
        val norm = normalizeLines(lines, clampedFixed, clampedBegin)
        val out = doubleArrayOf(sanitizeScalar(initialVx), sanitizeScalar(initialVy))
        if (norm.count > 0 && norm.beginIndex < norm.count) {
            val cap = max(16, norm.count + 4)
            LocomotionModule.linearProgram3Prim(
                px = norm.px,
                py = norm.py,
                nx = norm.nx,
                ny = norm.ny,
                dx = norm.dx,
                dy = norm.dy,
                count = norm.count,
                numFixed = norm.fixedCount,
                beginLine = norm.beginIndex,
                radius = safeRadius,
                prefX = safePrefVx,
                prefY = safePrefVy,
                projPx = DoubleArray(cap),
                projPy = DoubleArray(cap),
                projNx = DoubleArray(cap),
                projNy = DoubleArray(cap),
                projDx = DoubleArray(cap),
                projDy = DoubleArray(cap),
                outXY = out,
            )
        }
        return OrcaLpSolution(
            vx = sanitizeScalar(out[0]),
            vy = sanitizeScalar(out[1]),
            used3dFallback = true,
            failedLineIndex = clampedBegin,
        )
    }

    /** Combined 2D LP with automatic 3D fallback when [lines] has an empty feasible intersection. */
    fun solve(
        lines: List<OrcaLine>,
        numFixed: Int,
        maxSpeed: Double,
        prefVx: Double,
        prefVy: Double,
    ): OrcaLpSolution {
        val lp2 = solveLinearProgram2(lines, maxSpeed, prefVx, prefVy, directionOpt = false)
        if (lp2.failedLineIndex >= lines.size) return lp2
        return solveLinearProgram3(
            lines = lines,
            numFixed = numFixed,
            beginLine = lp2.failedLineIndex,
            maxSpeed = maxSpeed,
            prefVx = prefVx,
            prefVy = prefVy,
            initialVx = lp2.vx,
            initialVy = lp2.vy,
        )
    }

    /**
     * Solves 2D RVO2 linear program with automatic 3D minimum-penetration fallback over pre-allocated
     * primitive half-plane arrays. Performs zero heap allocations on both feasible and infeasible paths
     * when input rows are finite unit directions (`nx = -dy`, `ny = dx`, `dx^2 + dy^2 == 1`).
     *
     * @param numFixed Prefix count `[0, numFixed)` of immutable static obstacle half-planes (never relaxed in 3D fallback).
     * @param workProjPx..workProjDy Caller-owned scratch buffers of length `>= lineCount` used only when 2D LP fails.
     * @param outVelocity Caller-owned `DoubleArray(>= 2)` receiving `(vx, vy)` at indices `0` and `1`.
     * @return `true` if 3D fallback (`linearProgram3`) was invoked; `false` if 2D LP (`linearProgram2`) succeeded.
     */
    @Suppress("LongParameterList")
    fun solvePrimitiveInto(
        px: DoubleArray,
        py: DoubleArray,
        nx: DoubleArray,
        ny: DoubleArray,
        dx: DoubleArray,
        dy: DoubleArray,
        lineCount: Int,
        numFixed: Int,
        maxSpeed: Double,
        prefVx: Double,
        prefVy: Double,
        workProjPx: DoubleArray,
        workProjPy: DoubleArray,
        workProjNx: DoubleArray,
        workProjNy: DoubleArray,
        workProjDx: DoubleArray,
        workProjDy: DoubleArray,
        outVelocity: DoubleArray,
    ): Boolean {
        require(lineCount >= 0) { "lineCount must be non-negative: $lineCount" }
        require(
            px.size >= lineCount && py.size >= lineCount &&
                nx.size >= lineCount && ny.size >= lineCount &&
                dx.size >= lineCount && dy.size >= lineCount,
        ) { "Half-plane input arrays must have length >= lineCount ($lineCount)" }
        require(
            workProjPx.size >= lineCount && workProjPy.size >= lineCount &&
                workProjNx.size >= lineCount && workProjNy.size >= lineCount &&
                workProjDx.size >= lineCount && workProjDy.size >= lineCount,
        ) { "Scratch projection arrays must have length >= lineCount ($lineCount)" }
        require(outVelocity.size >= 2) { "outVelocity must have length >= 2" }

        val safeRadius = sanitizeSpeed(maxSpeed)
        val safePrefVx = sanitizeScalar(prefVx)
        val safePrefVy = sanitizeScalar(prefVy)
        val clampedFixed = numFixed.coerceIn(0, lineCount)

        if (isCleanUnitHalfPlanes(px, py, nx, ny, dx, dy, lineCount)) {
            val lineFail = LocomotionModule.linearProgram2Prim(
                px = px, py = py, nx = nx, ny = ny, dx = dx, dy = dy,
                count = lineCount, radius = safeRadius,
                optX = safePrefVx, optY = safePrefVy,
                directionOpt = false,
                tieX = safePrefVx, tieY = safePrefVy,
                outXY = outVelocity,
            )
            if (lineFail >= lineCount) {
                outVelocity[0] = sanitizeScalar(outVelocity[0])
                outVelocity[1] = sanitizeScalar(outVelocity[1])
                return false
            }
            LocomotionModule.linearProgram3Prim(
                px = px, py = py, nx = nx, ny = ny, dx = dx, dy = dy,
                count = lineCount, numFixed = clampedFixed, beginLine = lineFail,
                radius = safeRadius, prefX = safePrefVx, prefY = safePrefVy,
                projPx = workProjPx, projPy = workProjPy,
                projNx = workProjNx, projNy = workProjNy,
                projDx = workProjDx, projDy = workProjDy,
                outXY = outVelocity,
            )
            outVelocity[0] = sanitizeScalar(outVelocity[0])
            outVelocity[1] = sanitizeScalar(outVelocity[1])
            return true
        }

        return solvePrimitiveNormalizedFallback(
            px, py, dx, dy, lineCount, clampedFixed, safeRadius, safePrefVx, safePrefVy,
            workProjPx, workProjPy, workProjNx, workProjNy, workProjDx, workProjDy, outVelocity,
        )
    }

    private fun isCleanUnitHalfPlanes(
        px: DoubleArray,
        py: DoubleArray,
        nx: DoubleArray,
        ny: DoubleArray,
        dx: DoubleArray,
        dy: DoubleArray,
        count: Int,
    ): Boolean {
        for (i in 0 until count) {
            val dxi = dx[i]
            val dyi = dy[i]
            val nxi = nx[i]
            val nyi = ny[i]
            if (!px[i].isFinite() || !py[i].isFinite() || !dxi.isFinite() || !dyi.isFinite() ||
                !nxi.isFinite() || !nyi.isFinite()
            ) {
                return false
            }
            val dLenSq = dxi * dxi + dyi * dyi
            if (abs(dLenSq - 1.0) > 1e-6 || abs(nxi + dyi) > 1e-6 || abs(nyi - dxi) > 1e-6) {
                return false
            }
        }
        return true
    }

    @Suppress("LongParameterList")
    private fun solvePrimitiveNormalizedFallback(
        px: DoubleArray,
        py: DoubleArray,
        dx: DoubleArray,
        dy: DoubleArray,
        count: Int,
        clampedFixed: Int,
        safeRadius: Double,
        safePrefVx: Double,
        safePrefVy: Double,
        workProjPx: DoubleArray,
        workProjPy: DoubleArray,
        workProjNx: DoubleArray,
        workProjNy: DoubleArray,
        workProjDx: DoubleArray,
        workProjDy: DoubleArray,
        outVelocity: DoubleArray,
    ): Boolean {
        val cPx = DoubleArray(count)
        val cPy = DoubleArray(count)
        val cNx = DoubleArray(count)
        val cNy = DoubleArray(count)
        val cDx = DoubleArray(count)
        val cDy = DoubleArray(count)
        var valid = 0
        var fixedValid = 0
        for (i in 0 until count) {
            if (!px[i].isFinite() || !py[i].isFinite() || !dx[i].isFinite() || !dy[i].isFinite()) continue
            val len = hypot(dx[i], dy[i])
            if (len <= LocomotionModule.EPS) continue
            val udx = dx[i] / len
            val udy = dy[i] / len
            if (i < clampedFixed) fixedValid++
            cPx[valid] = px[i]
            cPy[valid] = py[i]
            cDx[valid] = udx
            cDy[valid] = udy
            cNx[valid] = -udy
            cNy[valid] = udx
            valid++
        }
        val lineFail = LocomotionModule.linearProgram2Prim(
            px = cPx, py = cPy, nx = cNx, ny = cNy, dx = cDx, dy = cDy,
            count = valid, radius = safeRadius,
            optX = safePrefVx, optY = safePrefVy,
            directionOpt = false,
            tieX = safePrefVx, tieY = safePrefVy,
            outXY = outVelocity,
        )
        if (lineFail >= valid) {
            outVelocity[0] = sanitizeScalar(outVelocity[0])
            outVelocity[1] = sanitizeScalar(outVelocity[1])
            return false
        }
        LocomotionModule.linearProgram3Prim(
            px = cPx, py = cPy, nx = cNx, ny = cNy, dx = cDx, dy = cDy,
            count = valid, numFixed = fixedValid, beginLine = lineFail,
            radius = safeRadius, prefX = safePrefVx, prefY = safePrefVy,
            projPx = workProjPx, projPy = workProjPy,
            projNx = workProjNx, projNy = workProjNy,
            projDx = workProjDx, projDy = workProjDy,
            outXY = outVelocity,
        )
        outVelocity[0] = sanitizeScalar(outVelocity[0])
        outVelocity[1] = sanitizeScalar(outVelocity[1])
        return true
    }
}
