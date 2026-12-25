package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef

/** Runtime health status of the per-match `.rwcmd` bytecode VM (`ADR-031 §6`). */
enum class ScriptVmStatus {
    ACTIVE,
    FAULTED_SUSPENDED,
}

/** Diagnostic record emitted once when the watchdog or a runtime contract error faults the VM. */
data class ScriptFaultRecord(
    val stepIndex: Long,
    val code: String,
    val pos: ScriptSourcePos,
    val message: String,
)

/** Strongly-typed runtime value stored on the VM operand stack, local slots, and persistent `state` array. */
sealed interface ScriptValue {
    data class IntVal(val value: Long) : ScriptValue
    data class FloatVal(val value: Double) : ScriptValue
    data class BoolVal(val value: Boolean) : ScriptValue
    data class StrVal(val value: String) : ScriptValue
    data class UnitVal(val handle: ScriptUnitHandle) : ScriptValue
    data class ObjVal(val ref: MapObjectRef) : ScriptValue
    data class PointVal(val point: ScriptPointValue) : ScriptValue
    data object NullVal : ScriptValue

    fun asDouble(): Double = when (this) {
        is IntVal -> value.toDouble()
        is FloatVal -> value
        else -> Double.NaN
    }

    fun formatForText(): String = when (this) {
        is IntVal -> value.toString()
        is FloatVal -> if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()
        is BoolVal -> value.toString()
        is StrVal -> value
        is UnitVal -> handle.unitId
        is ObjVal -> if (ref.worldId != null) "@${ref.worldId}:${ref.objectName}" else "@${ref.objectName}"
        is PointVal -> "${point.worldId} ${point.x} ${point.y}"
        NullVal -> ""
    }

    companion object {
        fun fromLiteral(lit: ScriptLiteral): ScriptValue = when (lit) {
            is ScriptLiteral.IntLit -> IntVal(lit.value)
            is ScriptLiteral.FloatLit -> FloatVal(lit.value)
            is ScriptLiteral.BoolLit -> BoolVal(lit.value)
            is ScriptLiteral.StringLit -> StrVal(lit.value)
            ScriptLiteral.NullLit -> NullVal
        }
    }
}

/** Outcome of a single VM trigger or procedure invocation. */
sealed interface ScriptExecutionOutcome {
    data class Completed(val instructionsExecuted: Int) : ScriptExecutionOutcome
    data class Faulted(val fault: ScriptFaultRecord, val instructionsExecuted: Int) : ScriptExecutionOutcome
    data object Suspended : ScriptExecutionOutcome
}

/**
 * Rollback-safe persistent `.rwcmd` VM state stored on `DynamicMatchRulesState` (`ENG-P040-005`).
 *
 * Holds top-level persistent `state` values, watchdog `status`, `lastFault`, stale-handle No-op
 * counter, and pending `emit` signal queue for the step bus (`006`).
 */
class ScriptRuntimeState private constructor(
    val stateValues: Array<ScriptValue>,
    var status: ScriptVmStatus,
    var lastFault: ScriptFaultRecord?,
    var staleHandleNoopCount: Long,
    var totalInstructionsExecuted: Long,
    val emittedSignals: ArrayDeque<String>,
) {
    fun stateAt(slot: Int): ScriptValue = stateValues[slot]

    fun setStateAt(slot: Int, value: ScriptValue) {
        stateValues[slot] = value
    }

    fun markFaulted(fault: ScriptFaultRecord) {
        status = ScriptVmStatus.FAULTED_SUSPENDED
        lastFault = fault
        emittedSignals.clear()
    }

    fun fork(): ScriptRuntimeState = ScriptRuntimeState(
        stateValues = stateValues.copyOf(),
        status = status,
        lastFault = lastFault,
        staleHandleNoopCount = staleHandleNoopCount,
        totalInstructionsExecuted = totalInstructionsExecuted,
        emittedSignals = ArrayDeque(emittedSignals),
    )

    companion object {
        fun fromProgram(program: CompiledMapScript): ScriptRuntimeState {
            val values = Array<ScriptValue>(program.stateVars.size) { i ->
                ScriptValue.fromLiteral(program.stateVars[i].initialValue)
            }
            return ScriptRuntimeState(
                stateValues = values,
                status = ScriptVmStatus.ACTIVE,
                lastFault = null,
                staleHandleNoopCount = 0L,
                totalInstructionsExecuted = 0L,
                emittedSignals = ArrayDeque(),
            )
        }

        fun restore(
            stateValues: Array<ScriptValue>,
            status: ScriptVmStatus,
            lastFault: ScriptFaultRecord?,
            staleHandleNoopCount: Long,
            totalInstructionsExecuted: Long = 0L,
        ): ScriptRuntimeState = ScriptRuntimeState(
            stateValues = stateValues.copyOf(),
            status = status,
            lastFault = lastFault,
            staleHandleNoopCount = staleHandleNoopCount,
            totalInstructionsExecuted = totalInstructionsExecuted,
            emittedSignals = ArrayDeque(),
        )
    }
}
