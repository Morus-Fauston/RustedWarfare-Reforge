package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.MapObjectPropValue
import com.rustedwarfare.reforge.core.sim.MatchMessageChannel
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.primitives.AudienceSpec
import com.rustedwarfare.reforge.core.sim.primitives.MapObjectResolveResult
import com.rustedwarfare.reforge.core.sim.primitives.SelectorResolveResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.sim.primitives.WorldTargetSelector
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * Fixed-quota flat bytecode virtual machine for `.rwcmd` map scripts (`ADR-031 §6` / `ENG-P040-005`).
 *
 * Key invariants:
 * - Pre-allocated reusable stack, call-frame array, and local slot pool (`0 B/step` on idle ticks);
 * - Shared per-step instruction budget (default `16,384` bytecode instructions/step);
 * - Zero-world-clone atomic abort on quota overflow, integer/float division by zero, or non-finite
 *   arithmetic: immediately aborts at the exact faulting instruction boundary, clears call stack,
 *   permanently transitions the match script engine to `FAULTED_SUSPENDED`, emits a one-time
 *   `<scriptFile>:<line>` feed diagnostic, and leaves authoritative simulation running unimpaired;
 * - Generational `(slotIndex, generation, objectId)` entity handle verification degrades dead or
 *   reused-slot target commands deterministically into safe No-ops;
 * - Pre-segmented rich-text template interpolation substitutes runtime variables strictly as literal
 *   span text (zero second-pass tag parsing / zero injection).
 */
class RwcmdVirtualMachine {
    private class CallFrame {
        var returnPc: Int = -1
        var localBase: Int = 0
        var localCount: Int = 0
    }

    private val stack = arrayOfNulls<ScriptValue>(MAX_STACK_SIZE)
    private var sp: Int = 0

    private val frames = Array(MAX_CALL_DEPTH) { CallFrame() }
    private var fp: Int = 0

    private val locals = arrayOfNulls<ScriptValue>(MAX_TOTAL_LOCALS)
    private var localTop: Int = 0

    private val iterLists = arrayOfNulls<List<ScriptUnitHandle>>(MAX_TOTAL_LOCALS)
    private val iterCursors = IntArray(MAX_TOTAL_LOCALS)
    private val commandArgsScratch = ArrayList<ScriptValue>(16)

    var remainingStepQuota: Int = DEFAULT_STEP_INSTRUCTION_QUOTA
        private set
    private var activeStepQuotaLimit: Int = DEFAULT_STEP_INSTRUCTION_QUOTA

    fun beginStepBudget(quota: Int = DEFAULT_STEP_INSTRUCTION_QUOTA) {
        val eff = quota.coerceAtLeast(1)
        activeStepQuotaLimit = eff
        remainingStepQuota = eff
    }

    fun executeTrigger(
        context: SimulationContext,
        program: CompiledMapScript,
        triggerIndex: Int,
        boundParam: ScriptValue? = null,
        stepIndex: Long = context.currentStepState.stepIndex,
        other: ScriptValue = ScriptValue.NullVal,
        departedObjectId: Long? = null,
    ): ScriptExecutionOutcome {
        val runtime = context.currentStepState.ensureMutableDynamicRules().ensureScriptRuntimeState(program)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return ScriptExecutionOutcome.Suspended
        val trigger = program.triggers[triggerIndex]
        if (trigger.once || trigger.cooldownTicks != null || trigger.belowHpPercent != null) {
            val bus = context.currentStepState.dynamicRules.currentScriptBusStateOrNull()
            val birth = (boundParam as? ScriptValue.UnitVal)?.handle?.objectId ?: departedObjectId
            if (bus != null && !bus.editEdges().admit(triggerIndex, birth, stepIndex)) return ScriptExecutionOutcome.Completed(0)
        }
        resetExecutionScratch()
        if (!pushFrame(returnPc = -1, localCount = trigger.localCount)) {
            return fault(
                context, program, runtime, trigger.entryPc, stepIndex,
                code = "call-stack-overflow",
                message = "Trigger '${trigger.id}' local slot count (${trigger.localCount}) exceeds VM limit ($MAX_TOTAL_LOCALS)",
                executed = 0,
            )
        }
        if (trigger.paramName != null && trigger.localCount > 0) {
            locals[0] = boundParam ?: ScriptValue.NullVal
            if (trigger.otherName != null) locals[1] = other
        }
        return runLoop(context, program, runtime, initialPc = trigger.entryPc, stepIndex = stepIndex)
    }

    fun executeProc(
        context: SimulationContext,
        program: CompiledMapScript,
        procIndex: Int,
        args: List<ScriptValue> = emptyList(),
        stepIndex: Long = context.currentStepState.stepIndex,
    ): ScriptExecutionOutcome {
        val runtime = context.currentStepState.ensureMutableDynamicRules().ensureScriptRuntimeState(program)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return ScriptExecutionOutcome.Suspended
        val proc = program.procs[procIndex]
        resetExecutionScratch()
        if (!pushFrame(returnPc = -1, localCount = proc.localCount)) {
            return fault(
                context, program, runtime, proc.entryPc, stepIndex,
                code = "call-stack-overflow",
                message = "Proc '${proc.qualifiedName}' local slot count (${proc.localCount}) exceeds VM limit ($MAX_TOTAL_LOCALS)",
                executed = 0,
            )
        }
        for (i in args.indices) {
            if (i < proc.localCount) locals[i] = args[i]
        }
        return runLoop(context, program, runtime, initialPc = proc.entryPc, stepIndex = stepIndex)
    }

    private fun resetExecutionScratch() {
        for (i in 0 until sp) stack[i] = null
        sp = 0
        for (i in 0 until localTop) {
            locals[i] = null
            iterLists[i] = null
            iterCursors[i] = 0
        }
        localTop = 0
        fp = 0
        pendingSelectedList = null
    }

    private fun pushFrame(returnPc: Int, localCount: Int): Boolean {
        if (fp >= MAX_CALL_DEPTH || localTop + localCount > MAX_TOTAL_LOCALS) return false
        val frame = frames[fp++]
        frame.returnPc = returnPc
        frame.localBase = localTop
        frame.localCount = localCount
        for (i in localTop until localTop + localCount) {
            locals[i] = ScriptValue.NullVal
            iterLists[i] = null
            iterCursors[i] = 0
        }
        localTop += localCount
        return true
    }

    private fun popFrame(): Int {
        val frame = frames[--fp]
        for (i in frame.localBase until frame.localBase + frame.localCount) {
            locals[i] = null
            iterLists[i] = null
            iterCursors[i] = 0
        }
        localTop = frame.localBase
        return frame.returnPc
    }

    private fun push(v: ScriptValue): Boolean {
        if (sp >= MAX_STACK_SIZE) return false
        stack[sp++] = v
        return true
    }

    private fun pop(): ScriptValue {
        val v = stack[--sp] ?: ScriptValue.NullVal
        stack[sp] = null
        return v
    }

    private fun fault(
        context: SimulationContext,
        program: CompiledMapScript,
        runtime: ScriptRuntimeState,
        pc: Int,
        stepIndex: Long,
        code: String,
        message: String,
        executed: Int,
    ): ScriptExecutionOutcome.Faulted {
        val pos = program.sourcePosAt(pc)
        val record = ScriptFaultRecord(stepIndex, code, pos, message)
        runtime.markFaulted(record)
        resetExecutionScratch()
        // Emit one-time authoritative diagnostic alert into the match message feed
        val alertText = "Script fault ($code) at $pos: $message"
        val alertSpans = listOf(
            StyledTextSpan("Script fault ($code)", 0xE85A5A, bold = true),
            StyledTextSpan(" at $pos: $message"),
        )
        val state = context.currentStepState
        val msg = state.ensureMutableDynamicRules().allocateMessage(
            stepIndex = stepIndex,
            audience = AudienceSpec.All,
            text = alertText,
            channel = MatchMessageChannel.FEED,
            durationTicks = 0,
            preParsedSpans = alertSpans,
        )
        state.appendAuthoritativeMessage(msg)
        return ScriptExecutionOutcome.Faulted(record, executed)
    }

    private fun runLoop(
        context: SimulationContext,
        program: CompiledMapScript,
        runtime: ScriptRuntimeState,
        initialPc: Int,
        stepIndex: Long,
    ): ScriptExecutionOutcome {
        val code = program.instructions
        val rules = context.currentStepState.ensureMutableDynamicRules()
        val rng = rules.ensureMapLogicRng(context.rootScenario?.combatContract?.worldSeed ?: 0)
        var pc = initialPc
        var executed = 0

        while (pc in code.indices) {
            if (remainingStepQuota <= 0) {
                return fault(
                    context, program, runtime, pc, stepIndex,
                    code = "instruction-quota-exceeded",
                    message = "Exceeded step bytecode instruction quota ($activeStepQuotaLimit)",
                    executed = executed,
                )
            }
            remainingStepQuota--
            executed++
            runtime.totalInstructionsExecuted++

            val instr = code[pc]
            val currentLocalBase = frames[fp - 1].localBase
            when (instr.op) {
                BytecodeOp.NOP -> pc++
                BytecodeOp.PUSH_INT -> {
                    if (!push(ScriptValue.IntVal(program.intConst(instr.a)))) {
                        return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    }
                    pc++
                }
                BytecodeOp.PUSH_FLOAT -> {
                    if (!push(ScriptValue.FloatVal(program.floatConst(instr.a)))) {
                        return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    }
                    pc++
                }
                BytecodeOp.PUSH_BOOL -> {
                    if (!push(ScriptValue.BoolVal(instr.a != 0))) {
                        return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    }
                    pc++
                }
                BytecodeOp.PUSH_STRING -> {
                    if (!push(ScriptValue.StrVal(program.stringPool[instr.a]))) {
                        return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    }
                    pc++
                }
                BytecodeOp.PUSH_PREPLACED -> {
                    val value = ScriptUnits.placed(context, program.objectPool[instr.a])
                    if (!push(value)) return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    pc++
                }
                BytecodeOp.GET_UNIT_VAR -> {
                    val value = ScriptUnits.read(context, pop(), program.stringPool[instr.a], instr.b)
                        ?: return fault(context, program, runtime, pc, stepIndex, "type-error", "Unexpected unit variable type", executed)
                    push(value)
                    pc++
                }
                BytecodeOp.SET_UNIT_VAR -> {
                    val value = pop()
                    if (!ScriptUnits.scalar(value)) {
                        return fault(context, program, runtime, pc, stepIndex, "type-error", "Invalid unit variable", executed)
                    }
                    if (!ScriptUnits.write(context, locals[currentLocalBase + instr.a], program.stringPool[instr.b], value)) {
                        runtime.staleHandleNoopCount++
                    }
                    pc++
                }
                BytecodeOp.PUSH_OBJECT -> {
                    if (!push(ScriptValue.ObjVal(program.objectPool[instr.a]))) {
                        return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    }
                    pc++
                }
                BytecodeOp.PUSH_NULL -> {
                    if (!push(ScriptValue.NullVal)) {
                        return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    }
                    pc++
                }
                BytecodeOp.POP -> { pop(); pc++ }
                BytecodeOp.LOAD_LOCAL -> {
                    val v = locals[currentLocalBase + instr.a] ?: ScriptValue.NullVal
                    if (!push(v)) return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    pc++
                }
                BytecodeOp.STORE_LOCAL -> {
                    locals[currentLocalBase + instr.a] = pop()
                    pc++
                }
                BytecodeOp.LOAD_STATE -> {
                    if (!push(runtime.stateAt(instr.a))) {
                        return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    }
                    pc++
                }
                BytecodeOp.STORE_STATE -> {
                    runtime.setStateAt(instr.a, pop())
                    pc++
                }
                BytecodeOp.ADD, BytecodeOp.SUB, BytecodeOp.MUL, BytecodeOp.DIV, BytecodeOp.MOD -> {
                    val rhs = pop()
                    val lhs = pop()
                    val (res, errCode) = evalArithmetic(instr.op, lhs, rhs)
                    if (errCode != null || res == null) {
                        return fault(
                            context, program, runtime, pc, stepIndex,
                            code = errCode ?: "arithmetic-error",
                            message = "Arithmetic contract violation ($errCode)",
                            executed = executed,
                        )
                    }
                    push(res)
                    pc++
                }
                BytecodeOp.NEG -> {
                    val v = pop()
                    val negated = when (v) {
                        is ScriptValue.IntVal -> ScriptValue.IntVal(-v.value)
                        is ScriptValue.FloatVal -> ScriptValue.FloatVal(-v.value)
                        else -> null
                    }
                    if (negated == null) {
                        return fault(context, program, runtime, pc, stepIndex, "type-error", "Cannot negate non-numeric value", executed)
                    }
                    push(negated)
                    pc++
                }
                BytecodeOp.EQ, BytecodeOp.NEQ, BytecodeOp.LT, BytecodeOp.LTE, BytecodeOp.GT, BytecodeOp.GTE -> {
                    val rhs = pop()
                    val lhs = pop()
                    push(ScriptValue.BoolVal(evalComparison(instr.op, lhs, rhs)))
                    pc++
                }
                BytecodeOp.AND -> {
                    val rhs = (pop() as? ScriptValue.BoolVal)?.value == true
                    val lhs = (pop() as? ScriptValue.BoolVal)?.value == true
                    push(ScriptValue.BoolVal(lhs && rhs))
                    pc++
                }
                BytecodeOp.OR -> {
                    val rhs = (pop() as? ScriptValue.BoolVal)?.value == true
                    val lhs = (pop() as? ScriptValue.BoolVal)?.value == true
                    push(ScriptValue.BoolVal(lhs || rhs))
                    pc++
                }
                BytecodeOp.NOT -> {
                    val v = (pop() as? ScriptValue.BoolVal)?.value == true
                    push(ScriptValue.BoolVal(!v))
                    pc++
                }
                BytecodeOp.JUMP -> pc = instr.a
                BytecodeOp.JUMP_IF_FALSE -> {
                    val cond = (pop() as? ScriptValue.BoolVal)?.value == true
                    pc = if (!cond) instr.a else pc + 1
                }
                BytecodeOp.JUMP_IF_TRUE -> {
                    val cond = (pop() as? ScriptValue.BoolVal)?.value == true
                    pc = if (cond) instr.a else pc + 1
                }
                BytecodeOp.CALL_PROC -> {
                    val proc = program.procs[instr.a]
                    val argCount = instr.b
                    val baseBefore = localTop
                    if (!pushFrame(returnPc = pc + 1, localCount = proc.localCount)) {
                        return fault(context, program, runtime, pc, stepIndex, "call-stack-overflow", "Script call stack depth exceeded", executed)
                    }
                    for (k in argCount - 1 downTo 0) {
                        val argVal = pop()
                        if (k < proc.localCount) locals[baseBefore + k] = argVal
                    }
                    pc = proc.entryPc
                }
                BytecodeOp.RETURN -> {
                    val retPc = popFrame()
                    if (retPc < 0 || fp <= 0) {
                        return ScriptExecutionOutcome.Completed(executed)
                    }
                    pc = retPc
                }
                BytecodeOp.CALL_BUILTIN -> {
                    val builtin = ScriptBuiltinKind.entries[instr.a]
                    val argCount = instr.b
                    val (res, errCode) = evalBuiltin(context, rng, builtin, argCount, stepIndex)
                    if (errCode != null || res == null) {
                        return fault(context, program, runtime, pc, stepIndex, errCode ?: "builtin-error", "Built-in '${builtin.wireName}' failed ($errCode)", executed)
                    }
                    if (!push(res)) return fault(context, program, runtime, pc, stepIndex, "stack-overflow", "Operand stack overflow", executed)
                    pc++
                }
                BytecodeOp.GET_UNIT_PROP -> {
                    val recv = pop()
                    val value = if (recv === ScriptValue.NullVal && instr.b == 0) ScriptValue.NullVal
                        else evalMemberProp(context, recv, instr.a, program)
                    push(value)
                    pc++
                }
                BytecodeOp.GET_OBJECT_PROP -> {
                    val objRef = program.objectPool[instr.a]
                    val key = program.stringPool[instr.b]
                    push(evalObjectProp(context, objRef, key))
                    pc++
                }
                BytecodeOp.SELECT_UNITS -> {
                    val selRaw = program.selectorPool[instr.a]
                    val handles = selectUnitHandles(context, rng, selRaw)
                    // Store list in dedicated transient slot? Push via ITER_INIT immediately following
                    pendingSelectedList = handles
                    pc++
                }
                BytecodeOp.ITER_INIT -> {
                    val absSlot = currentLocalBase + instr.a
                    iterLists[absSlot] = pendingSelectedList ?: emptyList()
                    iterCursors[absSlot] = 0
                    pendingSelectedList = null
                    pc++
                }
                BytecodeOp.ITER_NEXT -> {
                    val iterSlot = currentLocalBase + instr.a
                    val itemSlot = currentLocalBase + instr.b
                    val list = iterLists[iterSlot]
                    val cur = iterCursors[iterSlot]
                    if (list == null || cur >= list.size) {
                        iterLists[iterSlot] = null
                        pc = instr.c
                    } else {
                        locals[itemSlot] = ScriptValue.UnitVal(list[cur])
                        iterCursors[iterSlot] = cur + 1
                        pc++
                    }
                }
                BytecodeOp.FORMAT_STRING -> pc++
                BytecodeOp.EXEC_COMMAND -> {
                    val tmpl = program.commandTemplates[instr.a]
                    execCommandTemplate(context, runtime, rng, tmpl, instr.b, stepIndex)
                    pc++
                }
                BytecodeOp.EMIT_SIGNAL -> {
                    runtime.emittedSignals.addLast(program.stringPool[instr.a])
                    pc++
                }
                BytecodeOp.HALT -> {
                    resetExecutionScratch()
                    return ScriptExecutionOutcome.Completed(executed)
                }
            }
        }
        resetExecutionScratch()
        return ScriptExecutionOutcome.Completed(executed)
    }

    private var pendingSelectedList: List<ScriptUnitHandle>? = null

    private fun evalArithmetic(op: BytecodeOp, lhs: ScriptValue, rhs: ScriptValue): Pair<ScriptValue?, String?> {
        if (op == BytecodeOp.ADD && lhs is ScriptValue.StrVal && rhs is ScriptValue.StrVal) {
            return ScriptValue.StrVal(lhs.value + rhs.value) to null
        }
        if (lhs is ScriptValue.IntVal && rhs is ScriptValue.IntVal) {
            val a = lhs.value
            val b = rhs.value
            return when (op) {
                BytecodeOp.ADD -> ScriptValue.IntVal(a + b) to null
                BytecodeOp.SUB -> ScriptValue.IntVal(a - b) to null
                BytecodeOp.MUL -> ScriptValue.IntVal(a * b) to null
                BytecodeOp.DIV -> if (b == 0L) null to "division-by-zero" else ScriptValue.IntVal(a / b) to null
                BytecodeOp.MOD -> if (b == 0L) null to "division-by-zero" else ScriptValue.IntVal(a % b) to null
                else -> null to "invalid-op"
            }
        }
        val a = lhs.asDouble()
        val b = rhs.asDouble()
        if (!a.isFinite() || !b.isFinite()) return null to "non-finite-arithmetic"
        val res = when (op) {
            BytecodeOp.ADD -> a + b
            BytecodeOp.SUB -> a - b
            BytecodeOp.MUL -> a * b
            BytecodeOp.DIV -> if (b == 0.0) return null to "division-by-zero" else a / b
            BytecodeOp.MOD -> if (b == 0.0) return null to "division-by-zero" else a % b
            else -> return null to "invalid-op"
        }
        return if (!res.isFinite()) null to "non-finite-arithmetic" else ScriptValue.FloatVal(res) to null
    }

    private fun evalComparison(op: BytecodeOp, lhs: ScriptValue, rhs: ScriptValue): Boolean {
        if (op == BytecodeOp.EQ || op == BytecodeOp.NEQ) {
            val eq = when {
                lhs is ScriptValue.UnitVal && rhs is ScriptValue.UnitVal ->
                    lhs.handle.unitId == rhs.handle.unitId && lhs.handle.objectId == rhs.handle.objectId
                lhs is ScriptValue.IntVal && rhs is ScriptValue.IntVal -> lhs.value == rhs.value
                (lhs is ScriptValue.IntVal || lhs is ScriptValue.FloatVal) &&
                    (rhs is ScriptValue.IntVal || rhs is ScriptValue.FloatVal) -> lhs.asDouble() == rhs.asDouble()
                else -> lhs == rhs
            }
            return if (op == BytecodeOp.EQ) eq else !eq
        }
        if (lhs is ScriptValue.IntVal && rhs is ScriptValue.IntVal) {
            return when (op) {
                BytecodeOp.LT -> lhs.value < rhs.value
                BytecodeOp.LTE -> lhs.value <= rhs.value
                BytecodeOp.GT -> lhs.value > rhs.value
                BytecodeOp.GTE -> lhs.value >= rhs.value
                else -> false
            }
        }
        val a = lhs.asDouble()
        val b = rhs.asDouble()
        return when (op) {
            BytecodeOp.LT -> a < b
            BytecodeOp.LTE -> a <= b
            BytecodeOp.GT -> a > b
            BytecodeOp.GTE -> a >= b
            else -> false
        }
    }

    private fun evalBuiltin(
        context: SimulationContext,
        rng: MapLogicRng,
        builtin: ScriptBuiltinKind,
        argCount: Int,
        stepIndex: Long,
    ): Pair<ScriptValue?, String?> {
        commandArgsScratch.clear()
        for (i in 0 until argCount) commandArgsScratch.add(pop())
        commandArgsScratch.reverse()

        return when (builtin) {
            ScriptBuiltinKind.SPAWN -> ScriptUnits.spawn(context, commandArgsScratch, stepIndex)
            ScriptBuiltinKind.IS_ALIVE -> {
                val h = (commandArgsScratch[0] as? ScriptValue.UnitVal)?.handle
                ScriptValue.BoolVal(h != null && ScriptUnitHandleResolver.isAlive(context, h)) to null
            }
            ScriptBuiltinKind.COUNT -> {
                val selRaw = (commandArgsScratch[0] as? ScriptValue.StrVal)?.value ?: ""
                if ("team_tag=" in selRaw) {
                    val selector = WorldPrimitiveParser.parseEntitySelector(selRaw).first ?: return null to "invalid-selector"
                    val tags = context.currentStepState.modBus?.teamTags?.get(selector.owner).orEmpty()
                    return ScriptValue.IntVal(if (selector.teamTag in tags) 1L else 0L) to null
                }
                val list = selectUnitHandles(context, rng, selRaw)
                ScriptValue.IntVal(list.size.toLong()) to null
            }
            ScriptBuiltinKind.CREDITS_OF -> {
                val pid = (commandArgsScratch[0] as? ScriptValue.StrVal)?.value ?: ""
                val bal = context.productionLedger?.balances?.get(pid) ?: 0L
                ScriptValue.IntVal(bal) to null
            }
            ScriptBuiltinKind.RAND_INT -> {
                val min = (commandArgsScratch[0] as? ScriptValue.IntVal)?.value ?: return null to "type-error"
                val max = (commandArgsScratch[1] as? ScriptValue.IntVal)?.value ?: return null to "type-error"
                ScriptValue.IntVal(rng.nextIntInclusive(min, max)) to null
            }
            ScriptBuiltinKind.RAND_FLOAT -> {
                val min = commandArgsScratch[0].asDouble()
                val max = commandArgsScratch[1].asDouble()
                val v = rng.nextDoubleRange(min, max)
                if (!v.isFinite()) null to "non-finite-arithmetic" else ScriptValue.FloatVal(v) to null
            }
            ScriptBuiltinKind.RAND_CHANCE -> {
                ScriptValue.BoolVal(rng.chance(commandArgsScratch[0].asDouble())) to null
            }
            ScriptBuiltinKind.RAND_PICK -> {
                if (commandArgsScratch.isEmpty()) ScriptValue.NullVal to null
                else commandArgsScratch[rng.nextInt(commandArgsScratch.size)] to null
            }
            ScriptBuiltinKind.RAND_POINT -> {
                val objRef = (commandArgsScratch[0] as? ScriptValue.ObjVal)?.ref
                val passable = (commandArgsScratch.getOrNull(1) as? ScriptValue.StrVal)?.value ?: "land"
                val root = context.rootScenario
                if (objRef == null || root == null) return ScriptValue.NullVal to null
                val resolved = WorldTargetSelector.resolveMapObject(root, objRef, root.defaultWorldId)
                if (resolved !is MapObjectResolveResult.Found) return ScriptValue.NullVal to null
                val sampled = rng.samplePassablePoint(context, resolved.resolved.worldId, resolved.resolved.definition, passable)
                (if (sampled != null) ScriptValue.PointVal(sampled) else ScriptValue.NullVal) to null
            }
            ScriptBuiltinKind.MIN -> evalMinMax(commandArgsScratch[0], commandArgsScratch[1], takeMin = true)
            ScriptBuiltinKind.MAX -> evalMinMax(commandArgsScratch[0], commandArgsScratch[1], takeMin = false)
            ScriptBuiltinKind.ABS -> when (val x = commandArgsScratch[0]) {
                is ScriptValue.IntVal -> ScriptValue.IntVal(abs(x.value)) to null
                else -> {
                    val d = x.asDouble()
                    if (!d.isFinite()) null to "non-finite-arithmetic" else ScriptValue.FloatVal(abs(d)) to null
                }
            }
            ScriptBuiltinKind.FLOOR -> {
                val d = commandArgsScratch[0].asDouble()
                if (!d.isFinite()) null to "non-finite-arithmetic" else ScriptValue.IntVal(floor(d).toLong()) to null
            }
            ScriptBuiltinKind.CEIL -> {
                val d = commandArgsScratch[0].asDouble()
                if (!d.isFinite()) null to "non-finite-arithmetic" else ScriptValue.IntVal(ceil(d).toLong()) to null
            }
            ScriptBuiltinKind.ROUND -> {
                val d = commandArgsScratch[0].asDouble()
                if (!d.isFinite()) null to "non-finite-arithmetic" else ScriptValue.IntVal(d.roundToLong()) to null
            }
        }
    }

    private fun evalMinMax(a: ScriptValue, b: ScriptValue, takeMin: Boolean): Pair<ScriptValue?, String?> =
        if (a is ScriptValue.IntVal && b is ScriptValue.IntVal) {
            ScriptValue.IntVal(if (takeMin) minOf(a.value, b.value) else maxOf(a.value, b.value)) to null
        } else {
            val da = a.asDouble()
            val db = b.asDouble()
            if (!da.isFinite() || !db.isFinite()) {
                null to "non-finite-arithmetic"
            } else {
                ScriptValue.FloatVal(if (takeMin) minOf(da, db) else maxOf(da, db)) to null
            }
        }

    private fun evalMemberProp(
        context: SimulationContext,
        recv: ScriptValue,
        propId: Int,
        program: CompiledMapScript,
    ): ScriptValue {
        if (recv is ScriptValue.PointVal) {
            val p = recv.point
            return when (propId) {
                7 -> ScriptValue.FloatVal(p.x)
                8 -> ScriptValue.FloatVal(p.y)
                3 -> ScriptValue.StrVal(p.worldId)
                else -> ScriptValue.NullVal
            }
        }
        val handle = (recv as? ScriptValue.UnitVal)?.handle
        val resolved = handle?.let { ScriptUnitHandleResolver.resolveAlive(context, it) }
        if (propId == 9) return ScriptValue.BoolVal(resolved != null) // alive
        if (resolved == null) {
            return when (propId) {
                0, 1, 2, 3 -> ScriptValue.StrVal("")
                13, 14, 15 -> ScriptValue.IntVal(0L)
                16 -> ScriptValue.BoolVal(false)
                else -> ScriptValue.FloatVal(0.0)
            }
        }
        val (wid, unit) = resolved
        val maxHp = unit.effectiveStats?.maxHp ?: unit.definition.combat?.maxHp ?: unit.definition.durability?.maxHp ?: 0.0
        val hp = unit.health ?: maxHp
        return when (propId) {
            0 -> ScriptValue.StrVal(unit.unitId)
            1 -> ScriptValue.StrVal(unit.ownerPlayerId)
            2 -> ScriptValue.StrVal(unit.typeId)
            3 -> ScriptValue.StrVal(wid)
            4 -> ScriptValue.FloatVal(hp)
            5 -> ScriptValue.FloatVal(maxHp)
            6 -> ScriptValue.FloatVal(if (maxHp > 0.0) (hp / maxHp).coerceIn(0.0, 1.0) else 0.0)
            7 -> ScriptValue.FloatVal(unit.position.x)
            8 -> ScriptValue.FloatVal(unit.position.y)
            10 -> ScriptValue.FloatVal(if (maxHp > 0.0) (hp / maxHp).coerceIn(0.0, 1.0) * 100.0 else 0.0)
            11 -> ScriptValue.FloatVal(unit.shield.toDouble())
            12 -> ScriptValue.FloatVal(unit.energy.toDouble())
            13 -> ScriptValue.IntVal(ScriptBusState.subWorldState(context.currentStepState, wid)?.stockpile(unit)?.toLong() ?: 0L)
            14 -> ScriptValue.IntVal((unit.transportState?.passengerIds?.size ?: 0).toLong())
            15 -> ScriptValue.IntVal(unit.definition.techLevel.toLong())
            16 -> ScriptValue.BoolVal(com.rustedwarfare.reforge.core.sim.economy.BuildingWork.isReady(unit))
            else -> ScriptValue.NullVal
        }
    }

    private fun evalObjectProp(
        context: SimulationContext,
        ref: com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef,
        key: String,
    ): ScriptValue {
        val root = context.rootScenario ?: return ScriptValue.NullVal
        val res = WorldTargetSelector.resolveMapObject(root, ref, root.defaultWorldId)
        if (res !is MapObjectResolveResult.Found) return ScriptValue.NullVal
        return when (val v = res.resolved.definition.props[key]) {
            is MapObjectPropValue.StringValue -> ScriptValue.StrVal(v.value)
            is MapObjectPropValue.NumberValue -> ScriptValue.FloatVal(v.value)
            is MapObjectPropValue.BooleanValue -> ScriptValue.BoolVal(v.value)
            else -> ScriptValue.NullVal
        }
    }

    private fun selectUnitHandles(
        context: SimulationContext,
        rng: MapLogicRng,
        rawSelector: String,
    ): List<ScriptUnitHandle> {
        val root = context.rootScenario ?: return emptyList()
        val (sel, err) = WorldPrimitiveParser.parseEntitySelector(rawSelector)
        if (sel == null || err != null) return emptyList()
        val matched = WorldTargetSelector.select(
            state = context.currentStepState,
            rootScenario = root,
            selector = sel,
            defaultWorldId = root.defaultWorldId,
            randomSource = rng,
        )
        if (matched !is SelectorResolveResult.Matched) return emptyList()
        val out = ArrayList<ScriptUnitHandle>(matched.entities.size)
        for (e in matched.entities) {
            out.add(ScriptUnitHandleResolver.capture(context, e.worldId, e.unit))
        }
        return out
    }

    private fun execCommandTemplate(
        context: SimulationContext,
        runtime: ScriptRuntimeState,
        rng: MapLogicRng,
        tmpl: CompiledCommandTemplate,
        exprCount: Int,
        stepIndex: Long,
    ) {
        commandArgsScratch.clear()
        for (i in 0 until exprCount) commandArgsScratch.add(pop())
        commandArgsScratch.reverse()

        // Generational null-safety: if any ExprSlot references a dead/reused-slot unit handle,
        // deterministically degrade the whole command to a safe No-op and increment skip counter!
        val sb = StringBuilder(64)
        sb.append(tmpl.verb)
        val richBodyStartIdx = if (tmpl.isRichTextCommand) richTextBodyStartIndex(tmpl) else Int.MAX_VALUE
        var bodySpansAcc: ArrayList<StyledTextSpan>? = null
        var sawInterpolatedBodySpan = false

        for ((argIdx, part) in tmpl.parts.withIndex()) {
            sb.append(' ')
            val isBodySlot = argIdx >= richBodyStartIdx && (tmpl.verb != "button" || argIdx == 4)
            when (part) {
                is CommandArgPart.Literal -> {
                    val isOpt = isBodySlot && !part.wasQuoted && isRichCommandOptionToken(tmpl.verb, part.text)
                    if (part.wasQuoted) appendQuoted(sb, part.text) else sb.append(part.text)
                    if (isBodySlot && !isOpt) {
                        val acc = bodySpansAcc ?: ArrayList<StyledTextSpan>(4).also { bodySpansAcc = it }
                        if (acc.isNotEmpty()) acc.add(StyledTextSpan(" "))
                        acc.addAll(com.rustedwarfare.reforge.core.sim.text.RichTextParser.parseLenient(part.text))
                    }
                }
                is CommandArgPart.ExprSlot -> {
                    val v = commandArgsScratch[part.slotIndex]
                    if (v is ScriptValue.UnitVal) {
                        val alive = ScriptUnitHandleResolver.resolveAlive(context, v.handle)
                        if (alive == null) {
                            runtime.staleHandleNoopCount++
                            return
                        }
                        sb.append(alive.second.unitId)
                    } else if (v is ScriptValue.NullVal) {
                        runtime.staleHandleNoopCount++
                        return
                    } else {
                        val txt = v.formatForText()
                        if (v is ScriptValue.StrVal && txt.any { it.isWhitespace() || it == '"' || it == '\r' || it == '\n' }) {
                            appendQuoted(sb, txt)
                        } else {
                            sb.append(txt.replace("\r", ""))
                        }
                        if (isBodySlot) {
                            val acc = bodySpansAcc ?: ArrayList<StyledTextSpan>(4).also { bodySpansAcc = it }
                            if (acc.isNotEmpty()) acc.add(StyledTextSpan(" "))
                            acc.add(StyledTextSpan(txt))
                            sawInterpolatedBodySpan = true
                        }
                    }
                }
                is CommandArgPart.InterpolatedString -> {
                    val values = Array(part.exprSlotIndices.size) { idx ->
                        val value = commandArgsScratch[part.exprSlotIndices[idx]]
                        if (tmpl.verb == "sfx" && value is ScriptValue.UnitVal &&
                            ScriptUnitHandleResolver.resolveAlive(context, value.handle) == null) {
                            runtime.staleHandleNoopCount++
                            return
                        }
                        value.formatForText().replace("\r", "")
                    }
                    val rendered = buildString {
                        for (i in part.literalPieces.indices) {
                            append(part.literalPieces[i])
                            if (i < values.size) append(values[i])
                        }
                    }
                    val isOpt = isBodySlot && !part.wasQuoted && isRichCommandOptionToken(tmpl.verb, rendered)
                    if (part.wasQuoted || rendered.any { it.isWhitespace() || it == '"' || it == '\n' }) {
                        appendQuoted(sb, rendered)
                    } else {
                        sb.append(rendered)
                    }
                    if (isBodySlot && !isOpt) {
                        val acc = bodySpansAcc ?: ArrayList<StyledTextSpan>(4).also { bodySpansAcc = it }
                        if (acc.isNotEmpty()) acc.add(StyledTextSpan(" "))
                        if (part.preParsedRichSpans != null) {
                            acc.addAll(substitutePreParsedSpans(part.preParsedRichSpans, values))
                            sawInterpolatedBodySpan = true
                        } else {
                            acc.add(StyledTextSpan(rendered))
                            sawInterpolatedBodySpan = true
                        }
                    }
                }
            }
        }

        val parsed = WorldPrimitiveParser.parse(sb.toString(), requireLeadingSlash = false)
        if (parsed !is WorldPrimitiveParseResult.Parsed) return
        val preParsedRichSpansResult = if (sawInterpolatedBodySpan) bodySpansAcc else null
        val command = parsed.command
        val finalCmd = if (command is WorldPrimitiveCommand.Spawn) {
            val ids = checkNotNull(context.rootScenario).unitDefinitions.keys
            val type = com.rustedwarfare.reforge.core.content.MapUnitNames.resolve(command.typeId, ids)
            if (type != null && type != command.typeId) command.copy(typeId = type) else command
        } else attachPreParsedSpans(command, preParsedRichSpansResult)
        // Script-shell direct dispatch: 100% exempt from `.rwrereplay` external action frames!
        context.worldPrimitives.execute(
            command = finalCmd,
            stepIndex = stepIndex,
            defaultSubWorldId = context.rootScenario?.defaultWorldId,
            randomSource = rng,
        )
    }

    private fun richTextBodyStartIndex(tmpl: CompiledCommandTemplate): Int {
        val p0 = (tmpl.parts.getOrNull(0) as? CommandArgPart.Literal)?.text?.lowercase() ?: return Int.MAX_VALUE
        val p1 = (tmpl.parts.getOrNull(1) as? CommandArgPart.Literal)?.text?.lowercase()
        return when (tmpl.verb) {
            "button" -> if (p1 == "set") 4 else Int.MAX_VALUE
            "msg" -> 1
            "objective" -> if (p0 == "set") 3 else Int.MAX_VALUE
            "text" -> when {
                (p0 == "screen" || p0 == "unit") && p1 == "set" -> 4
                p0 == "world" && p1 == "set" -> {
                    val loc = tmpl.parts.getOrNull(3)
                    val locText = (loc as? CommandArgPart.Literal)?.text
                    when {
                        locText != null && locText.startsWith('@') -> 4
                        loc is CommandArgPart.ExprSlot && (tmpl.parts.getOrNull(4) !is CommandArgPart.ExprSlot) -> 4
                        locText != null && locText.toDoubleOrNull() != null -> 5
                        else -> 6
                    }
                }
                else -> Int.MAX_VALUE
            }
            else -> Int.MAX_VALUE
        }
    }

    private fun isRichCommandOptionToken(verb: String, raw: String): Boolean {
        val eq = raw.indexOf('=')
        if (eq <= 0) return false
        val k = raw.substring(0, eq).lowercase()
        return when (verb) {
            "msg" -> k == "channel" || k == "duration"
            "text" -> k in setOf("audience", "color", "priority", "visibility", "scale", "offsety", "offset_y", "ttl")
            else -> false
        }
    }

    /**
     * Substitutes runtime variable values strictly as literal text inside pre-segmented
     * [StyledTextSpan]s (zero re-parsing -> 100% immune to `[red]` / `[b` markup injection).
     */
    private fun substitutePreParsedSpans(
        templateSpans: List<StyledTextSpan>,
        values: Array<String>,
    ): List<StyledTextSpan> {
        var valIdx = 0
        val out = ArrayList<StyledTextSpan>(templateSpans.size)
        for (span in templateSpans) {
            if (RICH_SENTINEL !in span.text) {
                out.add(span)
                continue
            }
            val sb = StringBuilder(span.text.length + 16)
            for (ch in span.text) {
                if (ch == RICH_SENTINEL) {
                    if (valIdx < values.size) sb.append(values[valIdx++])
                } else {
                    sb.append(ch)
                }
            }
            out.add(span.copy(text = sb.toString()))
        }
        return out
    }

    private fun attachPreParsedSpans(
        command: WorldPrimitiveCommand,
        spans: List<StyledTextSpan>?,
    ): WorldPrimitiveCommand {
        if (spans == null) return command
        return when (command) {
            is WorldPrimitiveCommand.Display -> command.copy(preParsedSpans = spans)
            is WorldPrimitiveCommand.Button -> command.copy(preParsedSpans = spans)
            is WorldPrimitiveCommand.Message -> command.copy(preParsedSpans = spans)
            is WorldPrimitiveCommand.Objective -> command.copy(preParsedSpans = spans)
            is WorldPrimitiveCommand.WorldTextSet -> command.copy(preParsedSpans = spans)
            is WorldPrimitiveCommand.ScreenTextSet -> command.copy(preParsedSpans = spans)
            else -> command
        }
    }

    private fun appendQuoted(sb: StringBuilder, text: String) {
        sb.append('"')
        for (ch in text) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\t' -> sb.append("\\t")
                '\r' -> Unit
                else -> sb.append(ch)
            }
        }
        sb.append('"')
    }

    companion object {
        const val DEFAULT_STEP_INSTRUCTION_QUOTA: Int = 16_384
        private const val MAX_STACK_SIZE: Int = 256
        private const val MAX_CALL_DEPTH: Int = 64
        private const val MAX_TOTAL_LOCALS: Int = 1024
        private const val RICH_SENTINEL: Char = '\u001E'
    }
}
