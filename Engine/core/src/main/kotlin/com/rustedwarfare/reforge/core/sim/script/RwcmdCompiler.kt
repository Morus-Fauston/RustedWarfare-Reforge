package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapObjectDefinition

/** World object metadata snapshot passed to [RwcmdCompiler] for static `@object` validation. */
data class ScriptWorldCatalog(
    val defaultWorldId: String,
    val objectsByWorldId: Map<String, List<MapObjectDefinition>>,
) {
    internal fun isPlacedTarget(cmd: StmtAst.CommandStmt, index: Int, arg: CommandArgAst.RawLiteral): Boolean {
        if (!arg.isObjectRef) return false
        val first = (cmd.args.firstOrNull() as? CommandArgAst.RawLiteral)?.text
        val target = when (cmd.verb) {
            "stat", "trait", "uvar", "tag" -> 1
            "damage", "heal", "health", "destroy", "remove", "owner", "tp", "order" -> 0
            "marker", "text" -> if (first == "unit") 3 else -1
            else -> -1
        }
        if (index != target) return false
        val ref = com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser.parseObjectRef(arg.text) ?: return false
        return objectsByWorldId[ref.worldId ?: defaultWorldId]?.any { it.name == ref.objectName && it.preplaced } == true
    }

    companion object {
        fun fromMapPackage(pkg: LoadedMapPackage): ScriptWorldCatalog = ScriptWorldCatalog(
            defaultWorldId = pkg.defaultWorldId,
            objectsByWorldId = pkg.worlds.associateTo(LinkedHashMap()) { it.id to it.objects },
        )
    }
}

/**
 * Pure-Kotlin `.rwcmd` multi-module compiler front-end (`ADR-031 §6` / `ENG-P040-004`).
 *
 * Enforces:
 * - Deterministic `use` dependency graph with path containment & cycle rejection;
 * - Progressive `<module>.rwh` bidirectional contract validation (strict when `.rwh` exists,
 *   lightweight `export proc` import when absent; `defs` headers are never required at load time);
 * - Whole-package non-recursive `proc` call-graph verification (rejecting direct & indirect cycles);
 * - Static `@[world:]object` existence, geometry kind & `.props.<key>` validation;
 * - Static type checking for `state`, `let`, `set`, `if`, `for`, builtins, and `proc` calls;
 * - Strict `RichTextParser` tag validation on `msg` / `objective` / `text world|screen set`.
 */
object RwcmdCompiler {
    fun compile(mapPackage: LoadedMapPackage): ScriptCompileResult {
        val entry = mapPackage.entryScript
            ?: return ScriptCompileResult.Err(
                listOf(ScriptCompileError("missing-entry-script", "Map package declares no entryScript", ScriptSourcePos("map.json", 1, 1))),
            )
        return compile(
            entryScript = entry,
            scripts = mapPackage.scripts,
            worldCatalog = ScriptWorldCatalog.fromMapPackage(mapPackage),
        )
    }

    fun compile(
        entryScript: String,
        scripts: Map<String, String>,
        worldCatalog: ScriptWorldCatalog,
    ): ScriptCompileResult {
        val errors = ArrayList<ScriptCompileError>()
        val normalizedEntry = normalizeScriptPath(entryScript)
        if (normalizedEntry == null || !normalizedEntry.endsWith(".rwcmd")) {
            return ScriptCompileResult.Err(
                listOf(ScriptCompileError("invalid-script-path", "Invalid entry script path '$entryScript'", ScriptSourcePos("map.json", 1, 1))),
            )
        }
        if (normalizedEntry !in scripts) {
            return ScriptCompileResult.Err(
                listOf(ScriptCompileError("unknown-script-module", "Entry script '$normalizedEntry' not found in package", ScriptSourcePos("map.json", 1, 1))),
            )
        }

        // Phase 1: Parse entry & transitively imported `use` modules in deterministic DFS order
        val parsedModules = LinkedHashMap<String, ParsedScriptModule>()
        val moduleOrder = ArrayList<String>()
        val visitState = HashMap<String, Int>()
        val moduleAliases = HashMap<String, Map<String, String>>()
        val moduleImports = HashMap<String, List<String>>()

        fun loadModule(path: String, importPos: ScriptSourcePos) {
            when (visitState[path]) {
                1 -> {
                    errors.add(ScriptCompileError("use-cycle", "Circular 'use' dependency involving '$path'", importPos))
                    return
                }
                2 -> return
            }
            val src = scripts[path]
            if (src == null) {
                errors.add(ScriptCompileError("unknown-script-module", "Referenced script module '$path' does not exist", importPos))
                return
            }
            visitState[path] = 1
            val (ast, parseErrors) = RwcmdParser.parse(path, src)
            errors.addAll(parseErrors)
            parsedModules[path] = ast

            val aliases = LinkedHashMap<String, String>()
            val imports = ArrayList<String>()
            for (u in ast.uses) {
                val target = normalizeScriptPath(u.targetPath)
                if (target == null || !target.endsWith(".rwcmd")) {
                    errors.add(ScriptCompileError("invalid-use-path", "Invalid 'use' path '${u.targetPath}'; must stay under scripts/*.rwcmd", u.pos))
                    continue
                }
                val aliasName = u.alias ?: defaultAliasForPath(target)
                if (aliasName in aliases && aliases[aliasName] != target) {
                    errors.add(ScriptCompileError("duplicate-use-alias", "Duplicate import alias '$aliasName'", u.pos))
                } else {
                    aliases[aliasName] = target
                }
                if (target !in imports) imports.add(target)
                loadModule(target, u.pos)
            }
            moduleAliases[path] = aliases
            moduleImports[path] = imports
            visitState[path] = 2
            moduleOrder.add(path)
        }

        loadModule(normalizedEntry, ScriptSourcePos("map.json", 1, 1))
        if (errors.isNotEmpty()) return ScriptCompileResult.Err(errors)

        // Phase 2: Collect top-level `state` variables & `proc` tables, and enforce progressive `<module>.rwh` contracts
        val stateDecls = ArrayList<StateVarDecl>()
        val stateByName = LinkedHashMap<String, StateVarDecl>()
        val procsByModule = LinkedHashMap<String, LinkedHashMap<String, ProcDeclAst>>()
        val visibleExportsByModule = LinkedHashMap<String, Set<String>>()
        val exportedSignalsByModule = LinkedHashMap<String, Set<String>>()

        for (modPath in moduleOrder) {
            val mod = parsedModules.getValue(modPath)
            for (st in mod.states) {
                if (st.name in stateByName) {
                    errors.add(ScriptCompileError("duplicate-state", "Duplicate state variable '${st.name}'", st.pos))
                    continue
                }
                if (!isAssignable(st.type, st.initialValue.type)) {
                    errors.add(
                        ScriptCompileError(
                            "type-mismatch",
                            "State '${st.name}' declared as ${st.type.wireName} cannot be initialized with ${st.initialValue.type.wireName}",
                            st.pos,
                        ),
                    )
                    continue
                }
                val coercedInit = if (st.type == ScriptType.FLOAT && st.initialValue is ScriptLiteral.IntLit) {
                    ScriptLiteral.FloatLit(st.initialValue.value.toDouble())
                } else st.initialValue
                val decl = StateVarDecl(stateDecls.size, st.name, st.type, coercedInit, st.pos)
                stateDecls.add(decl)
                stateByName[st.name] = decl
            }

            val modProcs = LinkedHashMap<String, ProcDeclAst>()
            for (p in mod.procs) {
                if (p.name in modProcs) {
                    errors.add(ScriptCompileError("duplicate-proc", "Duplicate proc '${p.name}' in '$modPath'", p.pos))
                } else {
                    modProcs[p.name] = p
                }
            }
            procsByModule[modPath] = modProcs

            // Progressive `<module>.rwh` check: strict bidirectional proc & signal verification when sibling `.rwh` exists
            val rwhPath = modPath.removeSuffix(".rwcmd") + ".rwh"
            val rwhSource = scripts[rwhPath]
            if (rwhSource != null) {
                val (header, rwhErrors) = RwhModuleHeaderParser.parse(rwhPath, rwhSource)
                errors.addAll(rwhErrors)
                val headerExports = LinkedHashSet<String>()
                for (decl in header.procs) {
                    headerExports.add(decl.name)
                    val impl = modProcs[decl.name]
                    if (impl == null) {
                        errors.add(
                            ScriptCompileError(
                                "rwh-missing-impl",
                                "Module '$modPath' does not implement proc '${decl.name}' declared in '$rwhPath'",
                                decl.pos,
                            ),
                        )
                    } else if (impl.params.map { it.type } != decl.params.map { it.type }) {
                        errors.add(
                            ScriptCompileError(
                                "rwh-signature-mismatch",
                                "Proc '${decl.name}' in '$modPath' has signature (${impl.params.joinToString { it.type.wireName }}) " +
                                    "which does not match '$rwhPath' (${decl.params.joinToString { it.type.wireName }})",
                                impl.pos,
                            ),
                        )
                    }
                }
                val emittedSignals = collectEmittedSignals(mod)
                for (sigDecl in header.signals) {
                    if (sigDecl.name !in emittedSignals) {
                        errors.add(
                            ScriptCompileError(
                                "rwh-missing-signal-impl",
                                "Module '$modPath' never emits signal '${sigDecl.name}' declared in '$rwhPath'",
                                sigDecl.pos,
                            ),
                        )
                    }
                }
                visibleExportsByModule[modPath] = headerExports
                exportedSignalsByModule[modPath] = header.signals.mapTo(LinkedHashSet()) { it.name }
            } else {
                visibleExportsByModule[modPath] = modProcs.values.filter { it.exported }.mapTo(LinkedHashSet()) { it.name }
                exportedSignalsByModule[modPath] = emptySet()
            }
        }

        if (errors.isNotEmpty()) return ScriptCompileResult.Err(errors)

        // Phase 3: Resolve all proc calls, build whole-package Call Graph, and reject all direct/indirect recursion
        val procLookup = LinkedHashMap<String, ProcDeclAst>()
        val procIndexByQName = LinkedHashMap<String, Int>()
        for (modPath in moduleOrder) {
            for ((name, decl) in procsByModule.getValue(modPath)) {
                val qname = "$modPath::$name"
                procIndexByQName[qname] = procLookup.size
                procLookup[qname] = decl
            }
        }

        fun resolveProcCall(callerMod: String, call: StmtAst.ProcCallStmt): String? {
            if (call.moduleAlias != null) {
                val targetMod = moduleAliases[callerMod]?.get(call.moduleAlias)
                if (targetMod == null) {
                    errors.add(ScriptCompileError("unknown-module-alias", "Unknown module alias '${call.moduleAlias}'", call.pos))
                    return null
                }
                val targetProc = procsByModule[targetMod]?.get(call.procName)
                if (targetProc == null) {
                    errors.add(ScriptCompileError("unknown-proc", "Proc '${call.procName}' not found in '$targetMod'", call.pos))
                    return null
                }
                if (call.procName !in visibleExportsByModule.getValue(targetMod)) {
                    errors.add(ScriptCompileError("proc-not-exported", "Proc '${call.procName}' in '$targetMod' is not exported", call.pos))
                    return null
                }
                return "$targetMod::${call.procName}"
            }
            if (call.procName in procsByModule.getValue(callerMod)) {
                return "$callerMod::${call.procName}"
            }
            val matches = ArrayList<String>()
            for (impMod in moduleImports[callerMod].orEmpty()) {
                if (call.procName in visibleExportsByModule.getValue(impMod)) {
                    matches.add("$impMod::${call.procName}")
                }
            }
            return when (matches.size) {
                1 -> matches[0]
                0 -> {
                    val privateHit = moduleImports[callerMod].orEmpty().any { call.procName in procsByModule.getValue(it) }
                    if (privateHit) {
                        errors.add(ScriptCompileError("proc-not-exported", "Proc '${call.procName}' is private to imported module", call.pos))
                    } else {
                        errors.add(ScriptCompileError("unknown-proc", "Unknown procedure '${call.procName}'", call.pos))
                    }
                    null
                }
                else -> {
                    errors.add(
                        ScriptCompileError(
                            "ambiguous-proc",
                            "Ambiguous procedure '${call.procName}' exported by multiple imported modules; qualify with alias",
                            call.pos,
                        ),
                    )
                    null
                }
            }
        }

        val resolvedCallTargets = IdentityHashMapWrapper<StmtAst.ProcCallStmt, String>()
        val callGraphEdges = LinkedHashMap<String, MutableList<Pair<String, ScriptSourcePos>>>()
        for (qname in procLookup.keys) callGraphEdges[qname] = ArrayList()

        fun scanCallsInStmts(callerMod: String, ownerProcQName: String?, stmts: List<StmtAst>) {
            for (s in stmts) {
                when (s) {
                    is StmtAst.ProcCallStmt -> {
                        val target = resolveProcCall(callerMod, s)
                        if (target != null) {
                            resolvedCallTargets[s] = target
                            if (ownerProcQName != null) {
                                callGraphEdges.getValue(ownerProcQName).add(target to s.pos)
                            }
                        }
                    }
                    is StmtAst.IfStmt -> {
                        for (b in s.branches) scanCallsInStmts(callerMod, ownerProcQName, b.body)
                        s.elseBody?.let { scanCallsInStmts(callerMod, ownerProcQName, it) }
                    }
                    is StmtAst.ForEachStmt -> scanCallsInStmts(callerMod, ownerProcQName, s.body)
                    else -> Unit
                }
            }
        }

        for (modPath in moduleOrder) {
            val mod = parsedModules.getValue(modPath)
            for (p in mod.procs) scanCallsInStmts(modPath, "$modPath::${p.name}", p.body)
            for (t in mod.triggers) scanCallsInStmts(modPath, null, t.body)
        }

        val color = HashMap<String, Int>()
        val depthMemo = HashMap<String, Int>()
        fun dfsProc(qname: String): Int {
            depthMemo[qname]?.let { return it }
            color[qname] = 1
            var maxChildDepth = 0
            for ((callee, callPos) in callGraphEdges[qname].orEmpty()) {
                when (color[callee] ?: 0) {
                    1 -> {
                        errors.add(
                            ScriptCompileError(
                                "proc-recursion-forbidden",
                                "Recursive proc call cycle detected: '$qname' -> '$callee'",
                                callPos,
                            ),
                        )
                    }
                    0 -> {
                        val d = dfsProc(callee)
                        if (d > maxChildDepth) maxChildDepth = d
                    }
                    2 -> {
                        val d = depthMemo[callee] ?: 1
                        if (d > maxChildDepth) maxChildDepth = d
                    }
                }
            }
            color[qname] = 2
            val myDepth = 1 + maxChildDepth
            depthMemo[qname] = myDepth
            return myDepth
        }
        var maxCallDepth = 0
        for (qname in procLookup.keys) {
            if ((color[qname] ?: 0) == 0) {
                val d = dfsProc(qname)
                if (d > maxCallDepth) maxCallDepth = d
            }
        }

        if (errors.isNotEmpty()) return ScriptCompileResult.Err(errors)

        // Phase 4: Static type-checking, `@object` existence/geometry validation, and strict rich-text checks
        val checker = RwcmdSemanticChecker(
            worldCatalog = worldCatalog,
            stateByName = stateByName,
            procLookup = procLookup,
            resolvedCallTargets = resolvedCallTargets,
            errors = errors,
        )
        fun checkModules() {
            for (modPath in moduleOrder) {
                val mod = parsedModules.getValue(modPath)
                for (p in mod.procs) checker.checkProc(p)
                for (t in mod.triggers) checker.checkTrigger(t)
            }
        }
        checkModules()
        if (checker.finishInference()) {
            // Phase 4 started with no errors. Recheck every statement with the completed type index.
            errors.clear()
            checkModules()
        }
        if (errors.isNotEmpty()) return ScriptCompileResult.Err(errors)

        // Phase 5: Emit immutable flat bytecode program
        val program = RwcmdBytecodeEmitter.emit(
            entryScript = normalizedEntry,
            moduleOrder = moduleOrder,
            parsedModules = parsedModules,
            stateDecls = stateDecls,
            procLookup = procLookup,
            procIndexByQName = procIndexByQName,
            visibleExportsByModule = visibleExportsByModule,
            exportedSignalsByModule = exportedSignalsByModule,
            resolvedCallTargets = resolvedCallTargets,
            worldCatalog = worldCatalog,
            maxCallDepth = maxCallDepth,
        )
        val bodies = moduleOrder.flatMap { parsedModules.getValue(it).triggers }
        program.hazards = RwcmdHazardAnalyzer(program, worldCatalog, procLookup, resolvedCallTargets).analyze(bodies)
        return ScriptCompileResult.Ok(program)
    }

    private fun collectEmittedSignals(mod: ParsedScriptModule): Set<String> {
        val out = HashSet<String>()
        fun walk(stmts: List<StmtAst>) {
            for (s in stmts) {
                when (s) {
                    is StmtAst.EmitStmt -> out.add(s.signalName)
                    is StmtAst.IfStmt -> {
                        for (b in s.branches) walk(b.body)
                        s.elseBody?.let(::walk)
                    }
                    is StmtAst.ForEachStmt -> walk(s.body)
                    else -> Unit
                }
            }
        }
        for (p in mod.procs) walk(p.body)
        for (t in mod.triggers) walk(t.body)
        return out
    }

    internal fun normalizeScriptPath(raw: String): String? {
        val norm = raw.trim().replace('\\', '/')
        if (norm.isEmpty() || norm.startsWith('/') || norm.contains(':')) return null
        val parts = norm.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (parts.first() != "scripts") return null
        return norm
    }

    private fun defaultAliasForPath(path: String): String =
        path.substringAfterLast('/').removeSuffix(".rwcmd")

    internal fun isAssignable(target: ScriptType, value: ScriptType): Boolean =
        target == value || (target == ScriptType.FLOAT && value == ScriptType.INT)

    internal class IdentityHashMapWrapper<K : Any, V> {
        private val map = java.util.IdentityHashMap<K, V>()
        operator fun get(key: K): V? = map[key]
        operator fun set(key: K, value: V) { map[key] = value }
    }
}
