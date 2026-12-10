package com.rustedwarfare.reforge.core.sim.units
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.MechKind
import kotlin.math.cos
import kotlin.math.sin
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/** Internal angles retain the reference frame and unwrapped increments; DTOs convert to core headings. */
internal data class MechFootState(val position: Position, val heading: Double, val height: Double = 0.1,
                                  val moving: Boolean = false, val warmUp: Double = 0.0,
                                  val phase: MechLegPhase = MechLegPhase.LOWERING)

/** Immutable values are safe to share with the candidate copy until replaced on a successful step. */
internal data class MechState(val bodyAngle: Double, val motionAngle: Double, val angularVelocity: Double = 0.0,
                              val reversing: Boolean = false, val hadMotionAim: Boolean = false,
                              val hold: Double = 0.0, val sweepTime: Double = 0.0,
                              val sweepOffset: Double = 0.0, val sweepReached: Boolean = false,
                              val sweepCycle: Long = 0, val feet: List<MechFootState>,
                              val gaitPosition: Position? = null, val gaitHeading: Double = 0.0)

internal object MechMotion {
    fun sourceHeading(heading: Double): Double = (heading - 90.0).let { if (it > 180.0) it - 360.0 else it }

    fun turn(
        unit: MutableUnit,
        target: Position,
        delta: Double,
        faultHook: ((MutableUnit) -> Unit)? = null,
        forcedReverse: Boolean? = null,
        rearClear: (() -> Boolean)? = null,
    ): Double {
        val previous = checkNotNull(unit.mechState)
        val turn = BodyMotion.turn(
            unit, target, delta, previous.reversing,
            faultHook = faultHook, forcedReverse = forcedReverse, rearClear = rearClear,
        )
        val reverse = turn.reversing
        val hold = if (unit.combat == null && reverse != previous.reversing && previous.hold >= 0.0)
            maxOf(25.0, previous.hold) else previous.hold
        // Integrate the applied turn: canonical public headings cannot retain both signs of 180.
        var motionAngle = previous.motionAngle + turn.applied
        if (motionAngle > 180.0) motionAngle -= 360.0
        if (motionAngle < -180.0) motionAngle += 360.0
        unit.mechState = previous.copy(reversing = reverse, hold = hold, motionAngle = motionAngle)
        return turn.difference
    }

    /** Preserve both signs of the exact half-turn, as in the reference angular helper. */
    fun angleDifference(desired: Double, current: Double): Double {
        var difference = desired % 360.0 - current % 360.0
        if (difference > 180.0) difference -= 360.0
        if (difference < -180.0) difference += 360.0
        return difference
    }

    fun initial(definition: UnitDefinition, position: Position, heading: Double): MechState? = definition.mech?.let { mech ->
        MechState(sourceHeading(heading) + mech.body.idleDirection, sourceHeading(heading), feet = immutable(mech.legs.map {
            MechFootState(offset(position, heading, it.x, it.y), sourceHeading(heading) + it.endDirectionOffset)
        }), gaitPosition = position, gaitHeading = heading).also { requireFinitePose(definition, position, heading, it) }
    }

    fun requireFinitePose(unit: MutableUnit) {
        unit.mechState?.let { requireFinitePose(unit.definition, unit.position, unit.heading, it) }
    }

    /** Zero-allocation scalar finiteness check for candidate validation without redundant leg trig. */
    fun requireFiniteStateScalars(unit: MutableUnit) {
        val state = unit.mechState ?: return
        if (!state.bodyAngle.isFinite() || !state.motionAngle.isFinite() || !state.angularVelocity.isFinite() ||
            !state.hold.isFinite() || !state.sweepTime.isFinite() || !state.sweepOffset.isFinite()
        ) {
            throw ArithmeticException("Non-finite derived mech pose")
        }
        val feet = state.feet
        for (i in 0 until feet.size) {
            val foot = feet[i]
            if (!foot.position.x.isFinite() || !foot.position.y.isFinite() ||
                !foot.height.isFinite() || !foot.heading.isFinite() || !foot.warmUp.isFinite()
            ) {
                throw ArithmeticException("Non-finite derived mech pose")
            }
        }
    }

    private fun requireFinitePose(definition: UnitDefinition, position: Position, heading: Double, state: MechState) {
        if (!state.bodyAngle.isFinite() || !state.motionAngle.isFinite() || !state.angularVelocity.isFinite() ||
            !state.hold.isFinite() || !state.sweepTime.isFinite() || !state.sweepOffset.isFinite() ||
            !position.x.isFinite() || !position.y.isFinite() || !heading.isFinite()
        ) {
            throw ArithmeticException("Non-finite derived mech pose")
        }
        val radians = Math.toRadians(heading)
        val c = cos(radians)
        val s = sin(radians)
        val legs = checkNotNull(definition.mech).legs
        val feet = state.feet
        for (index in 0 until legs.size) {
            val leg = legs[index]
            val anchorX = position.x + c * leg.attachX + s * leg.attachY
            val anchorY = position.y + s * leg.attachX - c * leg.attachY
            val foot = feet[index]
            if (!anchorX.isFinite() || !anchorY.isFinite() ||
                !foot.position.x.isFinite() || !foot.position.y.isFinite() ||
                !foot.height.isFinite() || !foot.heading.isFinite() || !foot.warmUp.isFinite()
            ) {
                throw ArithmeticException("Non-finite derived mech pose")
            }
        }
    }

    fun pose(unit: MutableUnit): MechPose? = unit.mechState?.let { state ->
        val bodyAligned = unit.definition.mech?.lockBodyRotationWithMainTurret != true
        MechPose(if (bodyAligned) unit.heading else unit.combat?.turretHeading ?: ScreenPlane.normalize(state.bodyAngle + 90.0),
            if (bodyAligned) unit.angularVelocity else unit.combat?.angularVelocity ?: state.angularVelocity, state.reversing,
            checkNotNull(unit.definition.mech).legs.mapIndexed { index, definition ->
                val foot = state.feet[index]
                MechLegPose(index, offset(unit.position, unit.heading, definition.attachX, definition.attachY),
                    foot.position, foot.height, ScreenPlane.normalize(foot.heading + 90.0), foot.phase)
            })
    }

    /** Configuration x is sideways and y forwards; heading zero points up in the core. */
    fun offset(origin: Position, heading: Double, x: Double, y: Double): Position {
        val radians = Math.toRadians(heading)
        return Position(origin.x + cos(radians) * x + sin(radians) * y,
            origin.y + sin(radians) * x - cos(radians) * y)
    }
}
