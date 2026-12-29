package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.sim.text.RichTextParseResult
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import java.security.MessageDigest

/**
 * Deterministic flat stack-machine bytecode emitter (`ENG-P040-004`).
 *
 * Produces an immutable [CompiledMapScript] with 1:1 `<file>:<line>:<col>` source position
 * mapping (`lineTable`) and a SHA-256 `contentHash` over all emitted instructions and pools.
 */
internal object RwcmdBytecodeEmitter {
    fun emit(
        entryScript: String,
        moduleOrder: List<String>,
        parsedModules: Map<String, ParsedScriptModule>,
        stateDecls: List<StateVarDecl>,
        procLookup: Map<String, ProcDeclAst>,
        procIndexByQName: Map<String, Int>,
        visibleExportsByModule: Map<String, Set<String>>,
        exportedSignalsByModule: Map<String, Set<String>>,
        resolvedCallTargets: RwcmdCompiler.IdentityHashMapWrapper<StmtAst.ProcCallStmt, String>,
        worldCatalog: ScriptWorldCatalog,
        maxCallDepth: Int,
    ): CompiledMapScript {
        val stateSlotByName = stateDecls.associate { it.name to it.slot }
        val instructions = ArrayList<ScriptInstr>(256)
        val lineTable = ArrayList<ScriptSourcePos>(256)
        val intPool = ArrayList<Long>()
        val intIdx = LinkedHashMap<Long, Int>()
        val floatPool = ArrayList<Double>()
        val floatIdx = LinkedHashMap<Long, Int>()
        val stringPool = ArrayList<String>()
        val stringIdx = LinkedHashMap<String, Int>()
        val objectPool = ArrayList<MapObjectRef>()
        val objectIdx = LinkedHashMap<MapObjectRef, Int>()
        val selectorPool = ArrayList<String>()
        val selectorIdx = LinkedHashMap<String, Int>()
        val commandTemplates = ArrayList<CompiledCommandTemplate>()

        fun emitInstr(op: BytecodeOp, a: Int = 0, b: Int = 0, c: Int = 0, pos: ScriptSourcePos): Int {
            val pc = instructions.size
            instructions.add(ScriptInstr(op, a, b, c))
            lineTable.add(pos)
            return pc
        }

        fun patchJump(pc: Int, targetPc: Int) {
            val old = instructions[pc]
            instructions[pc] = old.copy(a = targetPc)
        }

        fun internInt(v: Long): Int = intIdx.getOrPut(v) { intPool.add(v); intPool.lastIndex }
        fun internFloat(v: Double): Int = floatIdx.getOrPut(v.toRawBits()) { floatPool.add(v); floatPool.lastIndex }
        fun internString(s: String): Int = stringIdx.getOrPut(s) { stringPool.add(s); stringPool.lastIndex }
        fun internObject(rawRef: String): Int {
            val parsed = checkNotNull(WorldPrimitiveParser.parseObjectRef(rawRef, requireAtPrefix = true))
            val resolved = MapObjectRef(parsed.worldId ?: worldCatalog.defaultWorldId, parsed.objectName)
            return objectIdx.getOrPut(resolved) { objectPool.add(resolved); objectPool.lastIndex }
        }
        fun internSelector(raw: String): Int = selectorIdx.getOrPut(raw) { selectorPool.add(raw); selectorPool.lastIndex }

        class LocalAllocator {
            private val slots = LinkedHashMap<String, Int>()
            var maxSlots: Int = 0
                private set

            /** Always allocates a fresh slot for declarations so inner shadowing never overwrites outer locals. */
            fun alloc(name: String): Int {
                val slot = maxSlots++
                slots[name] = slot
                return slot
            }

            fun allocAnonymous(): Int = maxSlots++

            fun resolve(name: String): Int = checkNotNull(slots[name]) { "Missing local slot for '$name'" }

            fun snapshot(): Map<String, Int> = LinkedHashMap(slots)
            fun restore(snap: Map<String, Int>) {
                slots.clear()
                slots.putAll(snap)
            }
        }

        fun emitExpr(expr: ExprAst, locals: LocalAllocator) {
            when (expr) {
                is ExprAst.LiteralExpr -> when (val lit = expr.literal) {
                    is ScriptLiteral.IntLit -> emitInstr(BytecodeOp.PUSH_INT, internInt(lit.value), pos = expr.pos)
                    is ScriptLiteral.FloatLit -> emitInstr(BytecodeOp.PUSH_FLOAT, internFloat(lit.value), pos = expr.pos)
                    is ScriptLiteral.BoolLit -> emitInstr(BytecodeOp.PUSH_BOOL, if (lit.value) 1 else 0, pos = expr.pos)
                    is ScriptLiteral.StringLit -> emitInstr(BytecodeOp.PUSH_STRING, internString(lit.value), pos = expr.pos)
                    ScriptLiteral.NullLit -> emitInstr(BytecodeOp.PUSH_NULL, pos = expr.pos)
                }
                is ExprAst.VarExpr -> emitInstr(BytecodeOp.LOAD_LOCAL, locals.resolve(expr.name), pos = expr.pos)
                is ExprAst.StateVarExpr -> emitInstr(BytecodeOp.LOAD_STATE, stateSlotByName.getValue(expr.name), pos = expr.pos)
                is ExprAst.ObjectRefExpr -> {
                    val index = internObject(expr.rawRef)
                    val ref = objectPool[index]
                    val unit = worldCatalog.objectsByWorldId[ref.worldId]?.any { it.name == ref.objectName && it.preplaced } == true
                    emitInstr(if (unit) BytecodeOp.PUSH_PREPLACED else BytecodeOp.PUSH_OBJECT, index, pos = expr.pos)
                }
                is ExprAst.SelectorExpr -> emitInstr(BytecodeOp.PUSH_STRING, internString(expr.rawSelector), pos = expr.pos)
                is ExprAst.ObjectPropExpr -> {
                    emitInstr(BytecodeOp.GET_OBJECT_PROP, internObject(expr.rawRef), internString(expr.propKey), pos = expr.pos)
                }
                is ExprAst.MemberAccessExpr -> {
                    val namespace = expr.receiver as? ExprAst.MemberAccessExpr
                    if (namespace?.member == "var") {
                        emitExpr(namespace.receiver, locals)
                        emitInstr(BytecodeOp.GET_UNIT_VAR, internString(expr.member), checkNotNull(expr.unitVarType).ordinal, pos = expr.pos)
                        return
                    }
                    emitExpr(expr.receiver, locals)
                    val propId = SCRIPT_UNIT_PROP_IDS[expr.member] ?: internString(expr.member)
                    emitInstr(BytecodeOp.GET_UNIT_PROP, propId, if (expr.unitProperty) 1 else 0, pos = expr.pos)
                }
                is ExprAst.UnaryExpr -> {
                    emitExpr(expr.operand, locals)
                    val op = if (expr.op == UnaryOp.NEG) BytecodeOp.NEG else BytecodeOp.NOT
                    emitInstr(op, pos = expr.pos)
                }
                is ExprAst.BinaryExpr -> {
                    // Short-circuit evaluation for `&&` and `||`
                    when (expr.op) {
                        BinaryOp.AND -> {
                            emitExpr(expr.left, locals)
                            val jumpFalse = emitInstr(BytecodeOp.JUMP_IF_FALSE, 0, pos = expr.pos)
                            emitExpr(expr.right, locals)
                            val jumpEnd = emitInstr(BytecodeOp.JUMP, 0, pos = expr.pos)
                            patchJump(jumpFalse, instructions.size)
                            emitInstr(BytecodeOp.PUSH_BOOL, 0, pos = expr.pos)
                            patchJump(jumpEnd, instructions.size)
                        }
                        BinaryOp.OR -> {
                            emitExpr(expr.left, locals)
                            val jumpTrue = emitInstr(BytecodeOp.JUMP_IF_TRUE, 0, pos = expr.pos)
                            emitExpr(expr.right, locals)
                            val jumpEnd = emitInstr(BytecodeOp.JUMP, 0, pos = expr.pos)
                            patchJump(jumpTrue, instructions.size)
                            emitInstr(BytecodeOp.PUSH_BOOL, 1, pos = expr.pos)
                            patchJump(jumpEnd, instructions.size)
                        }
                        else -> {
                            emitExpr(expr.left, locals)
                            emitExpr(expr.right, locals)
                            val op = when (expr.op) {
                                BinaryOp.ADD -> BytecodeOp.ADD
                                BinaryOp.SUB -> BytecodeOp.SUB
                                BinaryOp.MUL -> BytecodeOp.MUL
                                BinaryOp.DIV -> BytecodeOp.DIV
                                BinaryOp.MOD -> BytecodeOp.MOD
                                BinaryOp.EQ -> BytecodeOp.EQ
                                BinaryOp.NEQ -> BytecodeOp.NEQ
                                BinaryOp.LT -> BytecodeOp.LT
                                BinaryOp.LTE -> BytecodeOp.LTE
                                BinaryOp.GT -> BytecodeOp.GT
                                BinaryOp.GTE -> BytecodeOp.GTE
                                else -> BytecodeOp.NOP
                            }
                            emitInstr(op, pos = expr.pos)
                        }
                    }
                }
                is ExprAst.BuiltinCallExpr -> {
                    val builtin = checkNotNull(ScriptBuiltinKind.fromWireName(expr.builtinName))
                    for (arg in expr.positionalArgs) emitExpr(arg, locals)
                    var argCount = expr.positionalArgs.size
                    if (builtin == ScriptBuiltinKind.RAND_POINT) {
                        val passable = expr.namedArgs["passable"] ?: "land"
                        emitInstr(BytecodeOp.PUSH_STRING, internString(passable), pos = expr.pos)
                        argCount++
                    }
                    emitInstr(BytecodeOp.CALL_BUILTIN, builtin.ordinal, argCount, pos = expr.pos)
                }
            }
        }

        fun emitStmts(stmts: List<StmtAst>, locals: LocalAllocator) {
            val saved = locals.snapshot()
            for (stmt in stmts) {
                when (stmt) {
                    is StmtAst.LetStmt -> {
                        emitExpr(stmt.initializer, locals)
                        val slot = locals.alloc(stmt.name)
                        emitInstr(BytecodeOp.STORE_LOCAL, slot, pos = stmt.pos)
                    }
                    is StmtAst.SetStmt -> {
                        val slot = if (stmt.isState) stateSlotByName.getValue(stmt.targetName) else locals.resolve(stmt.targetName)
                        if (stmt.unitKey != null) {
                            val key = internString(stmt.unitKey)
                            if (stmt.op != AssignOp.SET) {
                                emitInstr(BytecodeOp.LOAD_LOCAL, slot, pos = stmt.pos)
                                emitInstr(BytecodeOp.GET_UNIT_VAR, key, -1, pos = stmt.pos)
                            }
                            emitExpr(stmt.value, locals)
                            if (stmt.op != AssignOp.SET) {
                                emitInstr(if (stmt.op == AssignOp.ADD_ASSIGN) BytecodeOp.ADD else BytecodeOp.SUB, pos = stmt.pos)
                            }
                            emitInstr(BytecodeOp.SET_UNIT_VAR, slot, key, pos = stmt.pos)
                            continue
                        }
                        if (stmt.op == AssignOp.SET) {
                            emitExpr(stmt.value, locals)
                        } else {
                            val loadOp = if (stmt.isState) BytecodeOp.LOAD_STATE else BytecodeOp.LOAD_LOCAL
                            emitInstr(loadOp, slot, pos = stmt.pos)
                            emitExpr(stmt.value, locals)
                            val arith = if (stmt.op == AssignOp.ADD_ASSIGN) BytecodeOp.ADD else BytecodeOp.SUB
                            emitInstr(arith, pos = stmt.pos)
                        }
                        val storeOp = if (stmt.isState) BytecodeOp.STORE_STATE else BytecodeOp.STORE_LOCAL
                        emitInstr(storeOp, slot, pos = stmt.pos)
                    }
                    is StmtAst.IfStmt -> {
                        val endJumps = ArrayList<Int>(stmt.branches.size)
                        for (branch in stmt.branches) {
                            emitExpr(branch.condition, locals)
                            val jumpNext = emitInstr(BytecodeOp.JUMP_IF_FALSE, 0, pos = branch.pos)
                            emitStmts(branch.body, locals)
                            endJumps.add(emitInstr(BytecodeOp.JUMP, 0, pos = branch.pos))
                            patchJump(jumpNext, instructions.size)
                        }
                        stmt.elseBody?.let { emitStmts(it, locals) }
                        val endPc = instructions.size
                        for (j in endJumps) patchJump(j, endPc)
                    }
                    is StmtAst.ForEachStmt -> {
                        val iterSlot = locals.allocAnonymous()
                        val innerSaved = locals.snapshot()
                        val itemSlot = locals.alloc(stmt.itemVar)
                        emitInstr(BytecodeOp.SELECT_UNITS, internSelector(stmt.selectorRaw), pos = stmt.pos)
                        emitInstr(BytecodeOp.ITER_INIT, iterSlot, pos = stmt.pos)
                        val loopHeadPc = instructions.size
                        val iterNextPc = emitInstr(BytecodeOp.ITER_NEXT, iterSlot, itemSlot, 0, pos = stmt.pos)
                        emitStmts(stmt.body, locals)
                        emitInstr(BytecodeOp.JUMP, loopHeadPc, pos = stmt.pos)
                        val exitPc = instructions.size
                        instructions[iterNextPc] = instructions[iterNextPc].copy(c = exitPc)
                        locals.restore(innerSaved)
                    }
                    is StmtAst.ProcCallStmt -> {
                        val qname = checkNotNull(resolvedCallTargets[stmt])
                        val procIdx = procIndexByQName.getValue(qname)
                        for (arg in stmt.args) emitExpr(arg, locals)
                        emitInstr(BytecodeOp.CALL_PROC, procIdx, stmt.args.size, pos = stmt.pos)
                    }
                    is StmtAst.EmitStmt -> {
                        emitInstr(BytecodeOp.EMIT_SIGNAL, internString(stmt.signalName), pos = stmt.pos)
                    }
                    is StmtAst.ReturnStmt -> {
                        emitInstr(BytecodeOp.RETURN, pos = stmt.pos)
                    }
                    is StmtAst.CommandStmt -> {
                        val isRichCmd = stmt.verb == "msg" || stmt.verb == "objective" || stmt.verb == "text" || stmt.verb == "button"
                        val parts = ArrayList<CommandArgPart>(stmt.args.size)
                        var exprSlot = 0
                        for (arg in stmt.args) {
                            when (arg) {
                                is CommandArgAst.RawLiteral -> {
                                    if (worldCatalog.isPlacedTarget(stmt, parts.size, arg)) {
                                        emitExpr(ExprAst.ObjectRefExpr(arg.text, arg.pos), locals)
                                        parts.add(CommandArgPart.ExprSlot(exprSlot++))
                                    } else parts.add(CommandArgPart.Literal(arg.text, arg.wasQuoted))
                                }
                                is CommandArgAst.VarRef -> {
                                    emitExpr(arg.expr, locals)
                                    parts.add(CommandArgPart.ExprSlot(exprSlot++))
                                }
                                is CommandArgAst.InterpolatedString -> {
                                    val slotIndices = ArrayList<Int>(arg.exprs.size)
                                    for (e in arg.exprs) {
                                        emitExpr(e, locals)
                                        slotIndices.add(exprSlot++)
                                    }
                                    // Pre-segment rich text template so runtime substitution is 100% injection-safe
                                    val preParsed = if (isRichCmd && arg.rawTemplate.isNotEmpty()) {
                                        val sentinel = "\u001E"
                                        val skeleton = arg.literalPieces.joinToString(sentinel)
                                        (RichTextParser.parse(skeleton, strict = true) as? RichTextParseResult.Ok)?.spans
                                    } else null
                                    parts.add(
                                        CommandArgPart.InterpolatedString(
                                            literalPieces = arg.literalPieces,
                                            exprSlotIndices = slotIndices,
                                            preParsedRichSpans = preParsed,
                                            richPlaceholderSlots = if (preParsed != null) slotIndices else emptyList(),
                                            wasQuoted = arg.rawTemplate.isNotEmpty(),
                                        ),
                                    )
                                }
                            }
                        }
                        val tmplIdx = commandTemplates.size
                        commandTemplates.add(CompiledCommandTemplate(stmt.verb, parts, exprSlot, isRichCmd))
                        emitInstr(BytecodeOp.EXEC_COMMAND, tmplIdx, exprSlot, pos = stmt.pos)
                    }
                }
            }
            locals.restore(saved)
        }

        // Emit all procs in deterministic moduleOrder
        val compiledProcs = ArrayList<CompiledProc>(procLookup.size)
        for (modPath in moduleOrder) {
            val mod = parsedModules.getValue(modPath)
            val exports = visibleExportsByModule.getValue(modPath)
            for (p in mod.procs) {
                val qname = "$modPath::${p.name}"
                val pIdx = procIndexByQName.getValue(qname)
                val entryPc = instructions.size
                val locals = LocalAllocator()
                for (param in p.params) locals.alloc(param.name)
                emitStmts(p.body, locals)
                emitInstr(BytecodeOp.RETURN, pos = p.pos)
                compiledProcs.add(
                    CompiledProc(
                        procIndex = pIdx,
                        qualifiedName = qname,
                        modulePath = modPath,
                        name = p.name,
                        exported = p.name in exports,
                        params = p.params,
                        entryPc = entryPc,
                        localCount = locals.maxSlots,
                        pos = p.pos,
                    ),
                )
            }
        }

        // Emit all triggers in deterministic moduleOrder
        val compiledTriggers = ArrayList<TriggerSpec>()
        var triggerCounter = 0
        for (modPath in moduleOrder) {
            val mod = parsedModules.getValue(modPath)
            for (t in mod.triggers) {
                val entryPc = instructions.size
                val locals = LocalAllocator()
                if (t.paramName != null) locals.alloc(t.paramName)
                if (t.otherName != null) locals.alloc(t.otherName)
                emitStmts(t.body, locals)
                emitInstr(BytecodeOp.HALT, pos = t.pos)

                val resolvedRef = t.objectRefRaw?.let { raw ->
                    val parsed = checkNotNull(WorldPrimitiveParser.parseObjectRef(raw, requireAtPrefix = true))
                    MapObjectRef(parsed.worldId ?: worldCatalog.defaultWorldId, parsed.objectName)
                }
                val tid = t.explicitId ?: "t${triggerCounter}_${t.kind.wireName}"
                triggerCounter++
                compiledTriggers.add(
                    TriggerSpec(
                        id = tid,
                        kind = t.kind,
                        modulePath = modPath,
                        worldId = resolvedRef?.worldId,
                        objectRef = resolvedRef,
                        delayTicks = t.delayTicks,
                        intervalTicks = t.intervalTicks,
                        warmupTicks = t.warmupTicks,
                        ownerFilter = t.ownerFilter,
                        typeFilter = t.typeFilter,
                        tagFilter = t.tagFilter,
                        belowHpPercent = t.belowHpPercent,
                        unitFilter = t.unitRef?.let { raw ->
                            val ref = checkNotNull(WorldPrimitiveParser.parseObjectRef(raw, requireAtPrefix = true))
                            val wid = ref.worldId ?: worldCatalog.defaultWorldId
                            worldCatalog.objectsByWorldId.getValue(wid).single { it.name == ref.objectName }.instanceId(wid)
                        },
                        once = t.once,
                        otherName = t.otherName,
                        aboveHpPercent = t.aboveHpPercent,
                        observer = t.observer,
                        toTech = t.toTech,
                        count = t.count,
                        cooldownTicks = t.cooldownTicks,
                        creditsPlayerId = t.creditsPlayerId,
                        creditsThreshold = t.creditsThreshold,
                        signalName = t.signalName,
                        paramName = t.paramName,
                        paramType = if (t.paramName != null) t.kind.defaultParamType else null,
                        entryPc = entryPc,
                        localCount = locals.maxSlots,
                        pos = t.pos,
                    ),
                )
            }
        }

        val intArr = intPool.toLongArray()
        val floatArr = floatPool.toDoubleArray()
        val hash = computeContentHash(
            entryScript, moduleOrder, stateDecls, compiledProcs, compiledTriggers,
            instructions, intArr, floatArr, stringPool, objectPool, selectorPool, commandTemplates,
            exportedSignalsByModule,
        )
        return CompiledMapScript(
            entryScript = entryScript,
            moduleOrder = moduleOrder,
            stateVars = stateDecls,
            procs = compiledProcs,
            triggers = compiledTriggers,
            instructions = instructions,
            lineTable = lineTable,
            intPool = intArr,
            floatPool = floatArr,
            stringPool = stringPool,
            objectPool = objectPool,
            selectorPool = selectorPool,
            commandTemplates = commandTemplates,
            exportedSignalsByModule = exportedSignalsByModule,
            maxCallDepth = maxCallDepth,
            contentHash = hash,
        )
    }

    private fun computeContentHash(
        entryScript: String,
        moduleOrder: List<String>,
        stateDecls: List<StateVarDecl>,
        procs: List<CompiledProc>,
        triggers: List<TriggerSpec>,
        instructions: List<ScriptInstr>,
        intPool: LongArray,
        floatPool: DoubleArray,
        stringPool: List<String>,
        objectPool: List<MapObjectRef>,
        selectorPool: List<String>,
        commandTemplates: List<CompiledCommandTemplate>,
        exportedSignalsByModule: Map<String, Set<String>>,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun put(s: String) {
            md.update(s.toByteArray(Charsets.UTF_8))
            md.update(0)
        }
        put("rwcmd-bc-v1")
        put(entryScript)
        for (m in moduleOrder) put(m)
        for (st in stateDecls) put("${st.slot}:${st.name}:${st.type.wireName}:${st.initialValue}")
        for (p in procs) {
            val paramSig = p.params.joinToString(",") { "${it.name}:${it.type.wireName}" }
            put("${p.procIndex}:${p.qualifiedName}:${p.exported}:($paramSig):${p.entryPc}:${p.localCount}")
        }
        for (t in triggers) {
            put(
                "${t.id}:${t.kind.wireName}:${t.modulePath}:${t.entryPc}:${t.localCount}:" +
                    "${t.worldId}:${t.objectRef}:${t.delayTicks}:${t.intervalTicks}:${t.warmupTicks}:" +
                    "${t.ownerFilter}:${t.typeFilter}:${t.tagFilter}:${t.belowHpPercent?.toRawBits()}:" +
                    "${t.creditsPlayerId}:${t.creditsThreshold}:${t.signalName}:${t.paramName}:${t.paramType?.wireName}:" +
                    "${t.unitFilter}:${t.otherName}:${t.aboveHpPercent?.toRawBits()}:${t.observer}:" +
                    "${t.toTech}:${t.count}:${t.once}:${t.cooldownTicks}",
            )
        }
        for ((mod, sigs) in exportedSignalsByModule.entries.sortedBy { it.key }) {
            put("SIG:$mod:${sigs.sorted().joinToString(",")}")
        }
        for (ins in instructions) put("${ins.op.ordinal},${ins.a},${ins.b},${ins.c}")
        for (v in intPool) put("I$v")
        for (v in floatPool) put("F${v.toRawBits()}")
        for (s in stringPool) put("S$s")
        for (o in objectPool) put("O${o.worldId}:${o.objectName}")
        for (sel in selectorPool) put("E$sel")
        for (ct in commandTemplates) put("C${ct.verb}:${ct.exprCount}:${ct.parts}")
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
