package com.rustedwarfare.reforge.core.navigation

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Three-tier progressive unit-vs-unit soft contact envelope (`ADR-024 §2.2` / `ENG-P027-004`).
 *
 * Operates strictly on step-start read-only [NavStepSoA] scalars and a SINGLE closed-form
 * `100%` physical-hull surface clearance `d` per neighbor pair:
 * - **Tier 1 (`0 .. hardCoreScale`, inner rigid core)**: enforced with zero overlap by `UnitContact`
 *   and aligned directly to the dynamic `ORCA` rigid radius (`combinedCoreHard`).
 * - **Tier 2 (`hardCoreScale .. 100%`, strong-soft separation shell, `d < 0`)**: outputs high-stiffness
 *   progressive rebound velocity plus relative normal closing-velocity damping, clamped strictly to
 *   `<= maximumSpeed`, never locking unit heading angle `theta`. Collapses to zero when either unit
 *   declares `strictExteriorWall = true` (asymmetric `100%` rigid exterior-wall degradation).
 * - **Tier 3 (`100% .. 125%`, weak-soft breathing zone, `0 <= d < dBreath`)**: outputs low-stiffness
 *   smooth guidance with narrow-throat (`< 1.6x` vehicle width) and terminal settling dead-zone decay
 *   so tight chokes stay unobstructed and settled groups achieve observable stillness with zero jitter.
 */
internal object SoftContactEnvelope {
    const val BREATHING_FRACTION: Double = 0.25
    const val NARROW_THROAT_FULL_RATIO: Double = 1.6
    const val NARROW_THROAT_ZERO_RATIO: Double = 1.25
    const val WEAK_SOFT_STIFFNESS: Double = 0.22
    const val STRONG_SOFT_LINEAR: Double = 0.90
    const val STRONG_SOFT_QUAD: Double = 2.40
    const val STRONG_SOFT_STIFFNESS: Double = STRONG_SOFT_LINEAR
    const val STRONG_SOFT_DAMPING: Double = 0.60
    const val STRONG_SOFT_EDGE_DAMP_FLOOR: Double = 0.35
    const val WALL_RAMP_MIN_RATIO: Double = 1.05
    const val WALL_RAMP_SPAN_RATIO: Double = 0.85
    /** Uniform continuous scalar damping opposing-normal pushback against already-stationary peers. */
    const val ANCHORED_OPPOSING_ALONG_SCALE: Double = 0.40

    internal fun wallLateralScale(wallClear: Double, selfHalfWidth: Double): Double {
        val span = max(1e-6, selfHalfWidth * WALL_RAMP_SPAN_RATIO)
        return ((wallClear - selfHalfWidth * WALL_RAMP_MIN_RATIO) / span).coerceIn(0.0, 1.0)
    }

    /**
     * Evaluates both strong-soft (`d < 0`) and weak-soft (`0 <= d < dBreath`) contributions from a
     * single closed-form surface clearance [surfaceClearance] and outward contact normal
     * `([awayX], [awayY])`, accumulating directly into [scratch] (`strongSepX/Y` and `sepX/Y`).
     */
    @Suppress("LongParameterList")
    fun accumulatePairIntoScratch(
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
        clusterPerimeterPeer: Boolean,
        terminalDockingWeight: Double,
        dockingFade: Double,
        clusterOutwardSign: Double,
        pairCanPass: Boolean,
        peerAnchored: Boolean = false,
        isAdmittedSingleLane: Boolean = false,
        latAbs: Double = 0.0,
        combinedCoreHard: Double = 0.0,
        scratch: LocomotionModule.Scratch,
    ) {
        val dBreath = BREATHING_FRACTION * (selfCapR + peerCapR)
        if (surfaceClearance >= dBreath) return

        // Tier 1: Strong-soft separation shell (`d < 0`, compressed inside 100% hull)
        if (surfaceClearance < 0.0 && !pairStrict) {
            if (isAdmittedSingleLane && combinedCoreHard > 0.0 && latAbs >= combinedCoreHard * 0.80) {
                return
            }
            val pen = -surfaceClearance
            val shellDepth = max(
                1.0,
                (1.0 - selfCoreScale) * selfCapR + (1.0 - peerCoreScale) * peerCapR,
            )
            val alpha = (pen / shellDepth).coerceIn(0.0, 1.25)
            // Tier 2 strong-soft (inside 100% yellow hull) NEVER attenuates during terminal docking
            // per Spec §4.2: only Tier 3 (100%..125% weak-soft breathing zone) decays on narrow throats & settling.
            val stiffFactor = STRONG_SOFT_LINEAR * alpha + STRONG_SOFT_QUAD * alpha * alpha
            val springMag = stiffFactor * (0.55 + 0.45 * ownWeight) * maximumSpeed
            val vRelN = (ownVx - peerVx) * awayX + (ownVy - peerVy) * awayY
            // Smooth edge-grazing damping activates immediately on entering d < 0 to absorb grazing ping-pong.
            val dampRamp = STRONG_SOFT_EDGE_DAMP_FLOOR + (1.0 - STRONG_SOFT_EDGE_DAMP_FLOOR) * min(1.0, alpha * 4.0)
            val dampMag = if (vRelN < 0.0) min(maximumSpeed * 0.75, -STRONG_SOFT_DAMPING * vRelN) * dampRamp else 0.0
            val pairMag = min(maximumSpeed, springMag + dampMag)
            val alongS = awayX * desiredDirX + awayY * desiredDirY
            val effAlongS = if (peerAnchored && alongS < 0.0) alongS * ANCHORED_OPPOSING_ALONG_SCALE else alongS
            val rawLatS = awayX * rightVecX + awayY * rightVecY
            val effLatS = when {
                rawLatS < 0.0 -> rawLatS * wallLateralScale(leftWallClear, selfHalfWidth)
                rawLatS > 0.0 -> rawLatS * wallLateralScale(rightWallClear, selfHalfWidth)
                else -> 0.0
            }
            scratch.strongSepX += (desiredDirX * effAlongS + rightVecX * effLatS) * pairMag
            scratch.strongSepY += (desiredDirY * effAlongS + rightVecY * effLatS) * pairMag
            return
        }

        // Tier 2: Weak-soft breathing zone (`0 <= d < dBreath`)
        if (surfaceClearance < 0.0) return
        val selfWidth = max(1.0, selfHalfWidth * 2.0)
        val throatFade = if (corridorOpenness <= 0.05) 0.0 else (
            (localClearanceWorld - NARROW_THROAT_ZERO_RATIO * selfWidth) /
                max(1.0, (NARROW_THROAT_FULL_RATIO - NARROW_THROAT_ZERO_RATIO) * selfWidth)
            ).coerceIn(0.0, 1.0)
        val settleFade = if (terminalDockingWeight > 0.05) 0.0 else dockingFade
        val combinedFade = throatFade * settleFade
        if (combinedFade <= 1e-4) return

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
            rawEffLateral < 0.0 -> rawEffLateral * wallLateralScale(leftWallClear, selfHalfWidth)
            rawEffLateral > 0.0 -> rawEffLateral * wallLateralScale(rightWallClear, selfHalfWidth)
            else -> 0.0
        }
        scratch.sepX += (desiredDirX * effAlong + rightVecX * (effLateral * lateralGain)) * sepGain
        scratch.sepY += (desiredDirY * effAlong + rightVecY * (effLateral * lateralGain)) * sepGain
    }
}
