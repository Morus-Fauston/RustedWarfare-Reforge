package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.content.MapUnitNames
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import java.util.Collections

/** Follows resolved (including private and aliased) calls, never executes user code. */
internal class RwcmdHazardAnalyzer(
    private val program: CompiledMapScript,
    private val worlds: ScriptWorldCatalog,
    private val procs: Map<String, ProcDeclAst>,
    private val targets: RwcmdCompiler.IdentityHashMapWrapper<StmtAst.ProcCallStmt, String>,
) {
    private val reports = ArrayList<ScriptHazard>()
    private class Effect(val chain: List<ScriptSourcePos>, val receivers: Sequence<Int>)
    private val edges = Array(program.triggers.size) { arrayListOf<Effect>() }

    // Collapse equivalent subscriptions. Each edge still carries its actual originating handler.
    private val vertices = IntArray(program.triggers.size) { it }
    private val active = program.triggers.indices.filter {
        val t = program.triggers[it]
        !t.once && (t.cooldownTicks ?: 0) < 1
    }.groupBy {
        val t = program.triggers[it]
        listOf(t.kind, t.signalName, t.objectRef, t.unitFilter, t.ownerFilter, t.typeFilter, t.tagFilter)
    }.values.map { group ->
        val vertex = group.first()
        for (member in group) vertices[member] = vertex
        vertex
    }.groupBy { program.triggers[it].kind }
    private val signals = active[TriggerKind.ON_SIGNAL].orEmpty().associateBy { program.triggers[it].signalName }

    fun analyze(bodies: List<TriggerDeclAst>): List<ScriptHazard> {
        val costs = InstructionBudget(program)
        // Procedure resolution is context independent within one subscription vertex.
        // Keep the first call site and traverse that body once, even for repeated handlers.
        val walks = HashMap<Int, Walk>()
        for ((index, trigger) in program.triggers.withIndex()) {
            if (costs.overLimit(trigger.entryPc)) report(ScriptHazardKind.BUDGET, costs.trace(trigger))
            if (trigger.once || (trigger.cooldownTicks ?: 0) > 0) continue
            when (trigger.kind) {
                TriggerKind.EVERY -> if (checkNotNull(trigger.intervalTicks) > 5) continue
                TriggerKind.ON_SIGNAL, TriggerKind.ON_UNIT_BORN, TriggerKind.ON_UNIT_HEALED,
                TriggerKind.ON_UNIT_DAMAGED, TriggerKind.ON_ENTER, TriggerKind.ON_TRANSFER_ARRIVE -> Unit
                else -> continue
            }
            val vertex = vertices[index]
            val walk = if (trigger.kind == TriggerKind.EVERY) Walk(index, trigger)
            else walks.getOrPut(vertex) { Walk(vertex, trigger) }
            walk.visit(bodies[index].body, listOf(trigger.pos))
        }
        findCycles()
        return Collections.unmodifiableList(reports)
    }

    private fun report(kind: ScriptHazardKind, path: List<ScriptSourcePos>) {
        reports.add(ScriptHazard(kind, Collections.unmodifiableList(path)))
    }

    private inner class Walk(private val from: Int, private val trigger: TriggerSpec) {
        private val visited = HashSet<String>()
        private val emitted = HashSet<Int>()
        private val destinations = HashSet<List<Any?>>()
        private var polled = false
        private fun poll(path: List<ScriptSourcePos>) {
            if (trigger.kind != TriggerKind.EVERY || polled) return
            report(ScriptHazardKind.POLL, path)
            polled = true
        }

        private fun link(to: Int, path: List<ScriptSourcePos>) {
            if (emitted.add(to)) edges[from].add(Effect(path, sequenceOf(to)))
        }

        /** False if every alternative terminates here. A procedure return never exits its caller. */
        fun visit(body: List<StmtAst>, path: List<ScriptSourcePos>): Boolean {
            for (s in body) {
                when (s) {
                    is StmtAst.ReturnStmt -> return false
                    is StmtAst.ProcCallStmt -> {
                        s.args.forEach { expression(it, path) }
                        val key = checkNotNull(targets[s])
                        if (visited.add(key)) {
                            val callee = procs.getValue(key)
                            visit(callee.body, path + s.pos + callee.pos)
                        }
                    }
                    is StmtAst.IfStmt -> {
                        var fallsThrough = false
                        for (branch in s.branches) {
                            expression(branch.condition, path)
                            if (visit(branch.body, path)) fallsThrough = true
                        }
                        if (s.elseBody != null && !visit(s.elseBody, path) && !fallsThrough) return false
                    }
                    is StmtAst.ForEachStmt -> {
                        poll(path + s.pos)
                        visit(s.body, path + s.pos)
                    }
                    is StmtAst.LetStmt -> expression(s.initializer, path)
                    is StmtAst.SetStmt -> expression(s.value, path)
                    is StmtAst.EmitStmt -> if (trigger.kind == TriggerKind.ON_SIGNAL) {
                        val chain = path + s.pos
                        signals[s.signalName]?.let { link(it, chain) }
                    }
                    is StmtAst.CommandStmt -> command(s, path)
                }
            }
            return true
        }

        private fun expression(e: ExprAst, path: List<ScriptSourcePos>) {
            when (e) {
                is ExprAst.SelectorExpr -> poll(path + e.pos)
                is ExprAst.BuiltinCallExpr -> {
                    val args = e.positionalArgs
                    args.forEach { expression(it, path) }
                    if (e.builtinName == "spawn") {
                        fun literal(i: Int) = ((args[i] as? ExprAst.LiteralExpr)?.literal as? ScriptLiteral.StringLit)?.value
                        val owner = literal(2) ?: if (args.size >= 4) literal(3) else null
                        spawn(literal(0), owner, emptyList(), path + e.pos)
                    }
                }
                is ExprAst.MemberAccessExpr -> expression(e.receiver, path)
                is ExprAst.UnaryExpr -> expression(e.operand, path)
                is ExprAst.BinaryExpr -> {
                    expression(e.left, path)
                    expression(e.right, path)
                }
                else -> Unit
            }
        }

        private fun command(s: StmtAst.CommandStmt, path: List<ScriptSourcePos>) {
            val args = s.args.map {
                when (it) {
                    is CommandArgAst.RawLiteral -> {
                        it.text
                    }
                    is CommandArgAst.VarRef -> { expression(it.expr, path); null }
                    is CommandArgAst.InterpolatedString -> { it.exprs.forEach { e -> expression(e, path) }; null }
                }
            }
            val chain = path + s.pos
            fun scans(slot: Int) = args.getOrNull(slot)?.let { WorldPrimitiveParser.parseEntitySelector(it).first } != null
            if (trigger.kind == TriggerKind.EVERY) {
                val heavy = when (s.verb) {
                    "tile" -> args.firstOrNull().equals("set", ignoreCase = true)
                    "damage", "heal", "health", "remove", "destroy", "owner", "tp" -> scans(0)
                    "order" -> scans(0) || scans(2)
                    "tag", "stat", "trait", "uvar" -> scans(1)
                    "camera" -> args.firstOrNull().equals("follow", ignoreCase = true) && scans(1)
                    else -> false
                }
                if (heavy) poll(chain)
            }
            when (s.verb) {
                "spawn" -> {
                    val at = args.getOrNull(1)
                    val owner = when {
                        at?.startsWith('@') == true -> args.getOrNull(2)
                        at?.toDoubleOrNull() != null -> args.getOrNull(3)
                        at != null -> args.getOrNull(4)
                        else -> null
                    }
                    val tags = args.filterNotNull().filter { it.startsWith("tag=") }.flatMap { it.drop(4).split(',') }
                    val dynamicTags = s.args.any { it is CommandArgAst.InterpolatedString &&
                        it.literalPieces.firstOrNull().orEmpty().let { prefix -> prefix.startsWith("tag=") || prefix.isEmpty() }
                    }
                    spawn(args.firstOrNull(), owner, if (dynamicTags) null else tags, chain)
                }
                "tp" -> teleport(args, chain)
                "damage", "heal", "health" -> {
                    val selector = args.firstOrNull()?.let { WorldPrimitiveParser.parseEntitySelector(it).first }
                    val amount = args.getOrNull(1)?.toDoubleOrNull()
                    for (kind in listOf(TriggerKind.ON_UNIT_DAMAGED, TriggerKind.ON_UNIT_HEALED)) {
                        if (trigger.kind != kind) continue
                        val damage = kind == TriggerKind.ON_UNIT_DAMAGED
                        if (s.verb == "health") {
                            if (amount != null && (amount == 0.0 || (amount < 0) != damage)) continue
                        } else if ((s.verb == "damage") != damage || amount == 0.0) continue
                        match(kind, selector?.typeId, selector?.owner, null, chain)
                    }
                }
            }
        }

        private fun spawn(type: String?, owner: String?, tags: List<String>?, chain: List<ScriptSourcePos>) {
            poll(chain)
            if (trigger.kind == TriggerKind.ON_UNIT_BORN) match(trigger.kind, type, owner, tags, chain)
        }

        private fun match(kind: TriggerKind, type: String?, owner: String?, tags: List<String>?, chain: List<ScriptSourcePos>) {
            if (!destinations.add(listOf(kind, type, owner, tags))) return
            val receivers = active[kind].orEmpty().asSequence().filter { index ->
                val t = program.triggers[index]
                !differentType(t.typeFilter, type) && !differentOwner(t.ownerFilter, owner) &&
                    (tags == null || t.tagFilter == null || t.tagFilter in tags) &&
                    (kind != TriggerKind.ON_UNIT_BORN || t.unitFilter == null)
            }
            edges[from].add(Effect(chain, receivers))
        }

        private fun teleport(args: List<String?>, chain: List<ScriptSourcePos>) {
            if (trigger.kind != TriggerKind.ON_ENTER && trigger.kind != TriggerKind.ON_TRANSFER_ARRIVE) return
            if (args.lastOrNull()?.substringAfter("deadzone=", "")?.toDoubleOrNull() != 0.0) return
            val source = args.firstOrNull()?.let { WorldPrimitiveParser.parseEntitySelector(it).first }
            if (differentType(trigger.typeFilter, source?.typeId) || differentOwner(trigger.ownerFilter, source?.owner)) return
            val ref = args.getOrNull(1)?.let { WorldPrimitiveParser.parseObjectRef(it) }
            val world = ref?.worldId ?: (if (args.size == 5) args[1] else null) ?: worlds.defaultWorldId
            if (!destinations.add(args)) return
            val receivers = sequenceOf(TriggerKind.ON_ENTER, TriggerKind.ON_TRANSFER_ARRIVE)
                .flatMap { active[it].orEmpty().asSequence() }.filter { to ->
                    val t = program.triggers[to]
                    if (differentType(t.typeFilter, trigger.typeFilter ?: source?.typeId) ||
                        differentOwner(t.ownerFilter, trigger.ownerFilter ?: source?.owner)) return@filter false
                    val target = t.objectRef ?: return@filter true
                    if (world != target.worldId) return@filter false
                    if (ref != null) return@filter ref.objectName == target.objectName
                    if (t.kind != TriggerKind.ON_ENTER) return@filter false
                    val x = args.getOrNull(args.size - 3)?.toDoubleOrNull() ?: return@filter false
                    val y = args.getOrNull(args.size - 2)?.toDoubleOrNull() ?: return@filter false
                    val obj = worlds.objectsByWorldId[world]?.find { it.name == target.objectName } ?: return@filter false
                    obj.shape.containsPoint(x, y)
                }
            edges[from].add(Effect(chain, receivers))
        }

        // The map does not yet have the selected mod roster. Try resolution with the required ID present.
        private fun differentType(required: String?, raw: String?) =
            required != null && raw != null && MapUnitNames.resolve(raw, setOf(required)) == null

        private fun differentOwner(a: String?, b: String?) =
            a != null && b != null && NeutralSeats.normalizeOwnerId(a) != NeutralSeats.normalizeOwnerId(b)
    }

    /** Stream the outgoing edges. Retain a real witness for disjoint cycles, not every possible path. */
    private fun findCycles() {
        val seen = BooleanArray(edges.size)
        val covered = BooleanArray(edges.size)
        val stack = ArrayList<Int>()
        val depth = IntArray(edges.size) { -1 }
        val pending = ArrayList<Iterator<Int>>()
        val witness = arrayOfNulls<Effect>(edges.size)
        fun push(i: Int) {
            seen[i] = true
            depth[i] = stack.size
            stack.add(i)
            pending.add(edges[i].asSequence().flatMap {
                witness[i] = it
                it.receivers
            }.iterator())
        }
        for (root in edges.indices) {
            if (seen[root] || edges[root].isEmpty()) continue
            push(root)
            while (pending.isNotEmpty()) {
                val it = pending.last()
                if (!it.hasNext()) {
                    depth[stack.removeAt(stack.lastIndex)] = -1
                    pending.removeAt(pending.lastIndex)
                    continue
                }
                val to = it.next()
                if (!seen[to]) push(to)
                else if (depth[to] >= 0 && !covered[to] && !covered[stack.last()]) {
                    if ((depth[to]..stack.lastIndex).any { i -> covered[stack[i]] }) continue
                    val chain = ArrayList<ScriptSourcePos>()
                    for (i in depth[to]..stack.lastIndex) {
                        covered[stack[i]] = true
                        chain.addAll(checkNotNull(witness[stack[i]]).chain)
                    }
                    val t = program.triggers[to]
                    chain.add(chain.first())
                    report(if (t.kind == TriggerKind.ON_SIGNAL) ScriptHazardKind.SIGNAL else ScriptHazardKind.FEEDBACK, chain)
                }
            }
        }
    }
}

/**
 * Solve the emitter's structured control flow backwards. A loop body has two distinct exits:
 * a back edge (repeatable) and a return (at most once). Calls are memoized, never unrolled.
 */
private class InstructionBudget(private val program: CompiledMapScript) {
    private val code = program.instructions
    private val costs = IntArray(code.size)
    private val exits = IntArray(code.size) { -1 }
    private val tripCounts = IntArray(code.size)
    private val returnInLoop = BooleanArray(code.size)
    private val ends = (program.procs.map { it.entryPc } + program.triggers.map { it.entryPc } + code.size)
        .zipWithNext().toMap()

    fun overLimit(entry: Int) = total(entry) >= LIMIT

    private fun total(entry: Int): Int {
        if (exits[entry] >= 0) return exits[entry]
        for (pc in ends.getValue(entry) - 1 downTo entry) {
            val i = code[pc]
            when (i.op) {
                BytecodeOp.RETURN, BytecodeOp.HALT -> exits[pc] = 1
                BytecodeOp.JUMP -> if (i.a < pc) costs[pc] = 1 else extend(pc, i.a)
                BytecodeOp.JUMP_IF_FALSE, BytecodeOp.JUMP_IF_TRUE -> {
                    extend(pc, pc + 1)
                    extend(pc, i.a)
                }
                BytecodeOp.CALL_PROC -> extend(pc, pc + 1, 1 + total(program.procs[i.a].entryPc))
                BytecodeOp.ITER_NEXT -> {
                    val raw = program.selectorPool[code[pc - 2].a]
                    // Unbounded queries have no statically declared trip count.
                    val n = WorldPrimitiveParser.parseEntitySelector(raw).first?.limit?.coerceAtMost(LIMIT) ?: 1
                    tripCounts[pc] = n
                    val repeat = if (costs[pc + 1] > 0) 1 + costs[pc + 1] else 0
                    extend(pc, i.c, 1 + repeat * n)
                    if (exits[pc + 1] >= 0) {
                        val early = (1 + repeat * (n - 1) + exits[pc + 1]).coerceAtMost(LIMIT)
                        if (early > exits[pc]) {
                            returnInLoop[pc] = true
                            exits[pc] = early
                        }
                    }
                }
                else -> extend(pc, pc + 1)
            }
        }
        return exits[entry]
    }

    private fun extend(pc: Int, next: Int, delta: Int = 1) {
        if (costs[next] > 0) costs[pc] = maxOf(costs[pc], (costs[next] + delta).coerceAtMost(LIMIT))
        if (exits[next] >= 0) exits[pc] = maxOf(exits[pc], (exits[next] + delta).coerceAtMost(LIMIT))
    }

    /** Locate instruction LIMIT on a maximizing path. Skip complete iterations and calls arithmetically. */
    fun trace(t: TriggerSpec): List<ScriptSourcePos> {
        val path = mutableListOf(t.pos)
        var pc = t.entryPc
        var remaining = LIMIT
        var suffix = exits
        while (remaining > 1) {
            val ins = code[pc]
            val pos = program.sourcePosAt(pc)
            when (ins.op) {
                BytecodeOp.JUMP -> pc = ins.a
                BytecodeOp.JUMP_IF_FALSE, BytecodeOp.JUMP_IF_TRUE ->
                    pc = if (suffix[ins.a] > suffix[pc + 1]) ins.a else pc + 1
                BytecodeOp.CALL_PROC -> {
                    val called = program.procs[ins.a]
                    val cost = total(called.entryPc)
                    if (cost >= remaining - 1) {
                        path.add(pos)
                        path.add(called.pos)
                        pc = called.entryPc
                        suffix = exits
                    } else {
                        remaining -= cost
                        pc++
                    }
                }
                BytecodeOp.ITER_NEXT -> {
                    path.add(pos)
                    val early = suffix === exits && returnInLoop[pc]
                    val repeats = tripCounts[pc] - if (early) 1 else 0
                    val body = costs[pc + 1]
                    val stride = if (body == 0) 0 else body + 1
                    if (stride * repeats >= remaining) {
                        remaining = (remaining - 1) % stride + 1
                        if (remaining == 1) break
                        pc++
                        suffix = costs
                    } else {
                        remaining -= stride * repeats
                        if (remaining == 1) break
                        pc = if (early) pc + 1 else ins.c
                    }
                }
                BytecodeOp.RETURN, BytecodeOp.HALT -> break
                else -> pc++
            }
            remaining--
        }
        path.add(program.sourcePosAt(pc))
        return path
    }

    private companion object {
        const val LIMIT = 12_288
    }
}
