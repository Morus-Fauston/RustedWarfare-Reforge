package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectPropValue
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.sim.text.RichTextParseResult
import com.rustedwarfare.reforge.core.sim.text.RichTextParser

/**
 * Static type checker, `@object` existence/geometry validator, and strict rich-text checker
 * extracted from [RwcmdCompiler] (`ENG-P040-004`).
 */
internal class RwcmdSemanticChecker(
    private val worldCatalog: ScriptWorldCatalog,
    private val stateByName: Map<String, StateVarDecl>,
    private val procLookup: Map<String, ProcDeclAst>,
    private val resolvedCallTargets: RwcmdCompiler.IdentityHashMapWrapper<StmtAst.ProcCallStmt, String>,
    private val errors: MutableList<ScriptCompileError>,
) {
    // Collect key types across aliases and triggers independent of source order. A local assignment
    // or a typed use site disambiguates keys used with different scalar types on separate instances.
    private val unitKeys = mutableMapOf<String, MutableSet<ScriptType>>()
    private var collecting = true

    fun finishInference(): Boolean {
        collecting = false
        return unitKeys.isNotEmpty()
    }

    fun checkProc(proc: ProcDeclAst) {
        val locals = LinkedHashMap<String, ScriptType>()
        for (p in proc.params) locals[p.name] = p.type
        checkBlock(proc.body, locals)
    }

    fun checkTrigger(trig: TriggerDeclAst) {
        if (trig.objectRefRaw != null) {
            val reqRegion = trig.kind in REGION_TRIGGER_KINDS
            validateObjectRef(trig.objectRefRaw, trig.pos, requireRegion = reqRegion, requireZonePolygon = false)
        }
        val locals = LinkedHashMap<String, ScriptType>()
        if (trig.paramName != null) {
            val pType = trig.kind.defaultParamType
            if (pType == null) {
                errors.add(
                    ScriptCompileError(
                        "unexpected-trigger-param",
                        "Trigger 'on ${trig.kind.wireName}' does not provide a bound parameter",
                        trig.pos,
                    ),
                )
            } else {
                locals[trig.paramName] = pType
            }
        }
        if (trig.otherName != null) {
            if (!trig.kind.supportsOther || trig.otherName == trig.paramName) {
                errors.add(ScriptCompileError("invalid-second-binding", "Expected a distinct supported second subject", trig.pos))
            }
            locals[trig.otherName] = ScriptType.UNIT
        }
        if (trig.unitRef != null && validateObjectRef(trig.unitRef, trig.pos, false, false)?.preplaced != true) {
            errors.add(ScriptCompileError("expected-unit", "Trigger unit must refer to a preplaced unit", trig.pos))
        }
        if (trig.kind.defaultParamType != ScriptType.UNIT && trig.kind != TriggerKind.ON_AREA_CLEAR &&
            (trig.unitRef != null || trig.tagFilter != null || trig.typeFilter != null ||
                trig.ownerFilter != null && trig.kind != TriggerKind.ON_PLAYER_ELIMINATED)
        ) {
            errors.add(ScriptCompileError("unexpected-unit-filter", "No unit to filter", trig.pos))
        }
        checkBlock(trig.body, locals)
    }

    private fun checkBlock(stmts: List<StmtAst>, outerLocals: Map<String, ScriptType>) {
        val locals = LinkedHashMap(outerLocals)
        for (stmt in stmts) {
            when (stmt) {
                is StmtAst.LetStmt -> checkLet(stmt, locals)
                is StmtAst.SetStmt -> checkSet(stmt, locals)
                is StmtAst.IfStmt -> checkIf(stmt, locals)
                is StmtAst.ForEachStmt -> {
                    validateSelector(stmt.selectorRaw, stmt.pos)
                    val loopLocals = LinkedHashMap(locals)
                    loopLocals[stmt.itemVar] = ScriptType.UNIT
                    checkBlock(stmt.body, loopLocals)
                }
                is StmtAst.ProcCallStmt -> checkProcCall(stmt, locals)
                is StmtAst.EmitStmt -> Unit
                is StmtAst.ReturnStmt -> Unit
                is StmtAst.CommandStmt -> checkCommand(stmt, locals)
            }
        }
    }

    private fun checkLet(stmt: StmtAst.LetStmt, locals: MutableMap<String, ScriptType>) {
        val initType = checkExpr(stmt.initializer, locals, stmt.explicitType) ?: return
        if (initType == ScriptType.VOID) {
            errors.add(ScriptCompileError("type-mismatch", "Cannot assign void expression to '${stmt.name}'", stmt.pos))
            return
        }
        if (stmt.explicitType != null && !RwcmdCompiler.isAssignable(stmt.explicitType, initType)) {
            errors.add(
                ScriptCompileError(
                    "type-mismatch",
                    "Local '${stmt.name}' declared as ${stmt.explicitType.wireName} cannot hold ${initType.wireName}",
                    stmt.pos,
                ),
            )
        }
        locals[stmt.name] = stmt.explicitType ?: initType
    }

    private fun checkSet(stmt: StmtAst.SetStmt, locals: MutableMap<String, ScriptType>) {
        val targetType = if (stmt.isState) {
            stateByName[stmt.targetName]?.type ?: run {
                errors.add(ScriptCompileError("unknown-state-var", "Undeclared state variable 'state.${stmt.targetName}'", stmt.pos))
                null
            }
        } else {
            locals[stmt.targetName] ?: run {
                errors.add(ScriptCompileError("unknown-variable", "Undeclared local variable '${stmt.targetName}'", stmt.pos))
                null
            }
        } ?: return
        val rhsType = checkExpr(stmt.value, locals, targetType.takeIf { stmt.unitKey == null }) ?: return
        if (stmt.unitKey != null) {
            val name = "${stmt.targetName}.var.${stmt.unitKey}"
            val previous = locals[name] ?: inferredKeyType(stmt.unitKey)
            if (targetType != ScriptType.UNIT || !rhsType.isNumeric && rhsType != ScriptType.STRING && rhsType != ScriptType.BOOL ||
                stmt.op != AssignOp.SET && (!rhsType.isNumeric || previous?.isNumeric == false)) {
                errors.add(ScriptCompileError("type-mismatch", "Expected unit and scalar value for $name", stmt.pos))
            } else {
                val type = if (stmt.op != AssignOp.SET && previous == ScriptType.FLOAT) previous else rhsType
                locals[name] = type
                // Adding an integer to an unknown key cannot establish its storage type.
                if (collecting && (stmt.op == AssignOp.SET || rhsType == ScriptType.FLOAT)) {
                    unitKeys.getOrPut(stmt.unitKey) { mutableSetOf() }.add(type)
                }
            }
            return
        }
        if (stmt.op == AssignOp.ADD_ASSIGN || stmt.op == AssignOp.SUB_ASSIGN) {
            if (!targetType.isNumeric || !rhsType.isNumeric) {
                errors.add(
                    ScriptCompileError(
                        "type-mismatch",
                        "Compound assignment requires numeric operands (found ${targetType.wireName} and ${rhsType.wireName})",
                        stmt.pos,
                    ),
                )
            } else if (targetType == ScriptType.INT && rhsType == ScriptType.FLOAT) {
                errors.add(
                    ScriptCompileError(
                        "type-mismatch",
                        "Cannot assign float expression to int target '${stmt.targetName}'",
                        stmt.pos,
                    ),
                )
            }
        } else if (!RwcmdCompiler.isAssignable(targetType, rhsType)) {
            errors.add(
                ScriptCompileError(
                    "type-mismatch",
                    "Cannot assign ${rhsType.wireName} to ${targetType.wireName} target '${stmt.targetName}'",
                    stmt.pos,
                ),
            )
        }
    }

    private fun checkIf(stmt: StmtAst.IfStmt, locals: Map<String, ScriptType>) {
        for (b in stmt.branches) {
            val ct = checkExpr(b.condition, locals)
            if (ct != null && ct != ScriptType.BOOL) {
                errors.add(ScriptCompileError("type-mismatch", "Condition of 'if' must be bool (found ${ct.wireName})", b.pos))
            }
            checkBlock(b.body, locals)
        }
        stmt.elseBody?.let { checkBlock(it, locals) }
    }

    private fun checkProcCall(stmt: StmtAst.ProcCallStmt, locals: Map<String, ScriptType>) {
        val qname = resolvedCallTargets[stmt] ?: return
        val decl = procLookup[qname] ?: return
        if (stmt.args.size != decl.params.size) {
            errors.add(
                ScriptCompileError(
                    "arg-count-mismatch",
                    "Proc '${decl.name}' expects ${decl.params.size} argument(s), got ${stmt.args.size}",
                    stmt.pos,
                ),
            )
            return
        }
        for (i in stmt.args.indices) {
            val at = checkExpr(stmt.args[i], locals) ?: continue
            val pt = decl.params[i].type
            if (!RwcmdCompiler.isAssignable(pt, at)) {
                errors.add(
                    ScriptCompileError(
                        "type-mismatch",
                        "Argument ${i + 1} of '${decl.name}' expects ${pt.wireName}, got ${at.wireName}",
                        stmt.args[i].pos,
                    ),
                )
            }
        }
    }

    private fun checkCommand(cmd: StmtAst.CommandStmt, locals: Map<String, ScriptType>) {
        val isZoneCmd = cmd.verb == "zone"
        val isRichCmd = cmd.verb == "msg" || cmd.verb == "objective" || cmd.verb == "text" || cmd.verb == "button"
        val allStatic = cmd.args.all { it is CommandArgAst.RawLiteral }

        for (arg in cmd.args) {
            when (arg) {
                is CommandArgAst.RawLiteral -> {
                    if (arg.isObjectRef) {
                        val markerArea = cmd.verb == "marker" && (cmd.args.firstOrNull() as? CommandArgAst.RawLiteral)?.text == "area"
                        validateObjectRef(arg.text, arg.pos, requireRegion = isZoneCmd || markerArea, requireZonePolygon = isZoneCmd)
                    } else if (cmd.verb == "sfx" && arg.text.startsWith("at=@")) {
                        validateObjectRef(arg.text.substringAfter('='), arg.pos, requireRegion = false, requireZonePolygon = false)
                    } else if (arg.isSelector) {
                        validateSelector(arg.text, arg.pos)
                    }
                    if (isRichCmd && arg.wasQuoted) {
                        validateRichTextStrict(arg.text, arg.pos)
                    }
                }
                is CommandArgAst.VarRef -> checkExpr(arg.expr, locals)
                is CommandArgAst.InterpolatedString -> {
                    for (e in arg.exprs) checkExpr(e, locals)
                    if (isRichCmd && arg.rawTemplate.isNotEmpty()) {
                        val staticSkeleton = arg.literalPieces.joinToString("X")
                        validateRichTextStrict(staticSkeleton, arg.pos)
                    }
                }
            }
        }

        if (allStatic) {
            val reconstructed = buildString {
                append(cmd.verb)
                for ((index, a) in cmd.args.withIndex()) {
                    val lit = a as CommandArgAst.RawLiteral
                    append(' ')
                    if (worldCatalog.isPlacedTarget(cmd,index,lit)) append("placed") else if (lit.wasQuoted) {
                        append('"')
                        append(
                            lit.text
                                .replace("\\", "\\\\")
                                .replace("\"", "\\\"")
                                .replace("\n", "\\n")
                                .replace("\t", "\\t"),
                        )
                        append('"')
                    } else {
                        append(lit.text)
                    }
                }
            }
            val parsed = WorldPrimitiveParser.parse(reconstructed, requireLeadingSlash = false)
            val control = (parsed as? WorldPrimitiveParseResult.Parsed)?.command as?
                com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.WorldControl
            val camera = (parsed as? WorldPrimitiveParseResult.Parsed)?.command as?
                com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Camera
            val cameraWorld = (camera?.target as?
                com.rustedwarfare.reforge.core.sim.primitives.CameraTargetSpec.Coordinates)?.worldId
            if (cameraWorld != null && cameraWorld !in worldCatalog.objectsByWorldId) {
                errors.add(ScriptCompileError("unknown-sub-world", "Unknown sub-world '$cameraWorld'", cmd.pos))
            }
            if (control != null) {
                for (id in control.ids + listOfNotNull(control.fallback)) {
                    if (id !in worldCatalog.objectsByWorldId) {
                        errors.add(ScriptCompileError("unknown-sub-world", "Unknown sub-world '$id'", cmd.pos))
                    }
                }
            }
            if (parsed is WorldPrimitiveParseResult.Rejected) {
                errors.add(
                    ScriptCompileError(
                        "invalid-command-syntax",
                        "Command '${cmd.verb}' rejected by WorldPrimitiveParser (${parsed.code} at col ${parsed.position})",
                        cmd.pos,
                    ),
                )
            }
        }
    }

    private fun validateRichTextStrict(text: String, pos: ScriptSourcePos) {
        val res = RichTextParser.parse(text, strict = true)
        if (res is RichTextParseResult.Error) {
            errors.add(
                ScriptCompileError(
                    "invalid-rich-text",
                    "Invalid rich-text tag (${res.error.code}) at offset ${res.error.offset}",
                    pos,
                ),
            )
        }
    }

    private fun validateSelector(raw: String, pos: ScriptSourcePos) {
        val (sel, err) = WorldPrimitiveParser.parseEntitySelector(raw)
        if (sel == null || err != null) {
            errors.add(ScriptCompileError("invalid-selector", "Invalid entity selector '$raw' (${err ?: "syntax"})", pos))
            return
        }
        if (sel.worldId != null && sel.worldId !in worldCatalog.objectsByWorldId) {
            errors.add(ScriptCompileError("unknown-sub-world", "Unknown sub-world '${sel.worldId}' in selector '$raw'", pos))
        }
        sel.inObject?.let { ref ->
            val refStr = if (ref.worldId != null) "@${ref.worldId}:${ref.objectName}" else "@${ref.objectName}"
            validateObjectRef(refStr, pos, requireRegion = true, requireZonePolygon = false)
        }
    }

    private fun validateObjectRef(
        rawRef: String,
        pos: ScriptSourcePos,
        requireRegion: Boolean,
        requireZonePolygon: Boolean,
    ): MapObjectDefinition? {
        val parsed = WorldPrimitiveParser.parseObjectRef(rawRef, requireAtPrefix = true)
        if (parsed == null) {
            errors.add(ScriptCompileError("invalid-object-ref", "Malformed map object reference '$rawRef'", pos))
            return null
        }
        val wid = parsed.worldId ?: worldCatalog.defaultWorldId
        val objs = worldCatalog.objectsByWorldId[wid]
        if (objs == null) {
            errors.add(ScriptCompileError("unknown-sub-world", "Unknown sub-world '$wid' in '$rawRef'", pos))
            return null
        }
        val matches = objs.filter { it.name == parsed.objectName }
        if (matches.isEmpty()) {
            errors.add(ScriptCompileError("unknown-map-object", "Unknown map object '${parsed.objectName}' in sub-world '$wid'", pos))
            return null
        }
        if (matches.size > 1) {
            errors.add(ScriptCompileError("ambiguous-map-object", "Ambiguous map object '${parsed.objectName}' in sub-world '$wid'", pos))
            return null
        }
        val obj = matches[0]
        if (requireZonePolygon && obj.shape !is MapObjectShape.Rect && obj.shape !is MapObjectShape.Polygon) {
            errors.add(
                ScriptCompileError(
                    "invalid-object-geometry",
                    "Zone command requires rect or polygon MapObject for '$rawRef'",
                    pos,
                ),
            )
        } else if (requireRegion && obj.shape is MapObjectShape.Point) {
            errors.add(
                ScriptCompileError(
                    "invalid-object-geometry",
                    "Region trigger/query requires non-point region MapObject for '$rawRef'",
                    pos,
                ),
            )
        }
        return obj
    }

    private fun inferredKeyType(key: String): ScriptType? {
        if (collecting) return null
        val types = unitKeys[key] ?: return null
        return types.singleOrNull() ?: ScriptType.FLOAT.takeIf { types.all { it.isNumeric } }
    }

    private fun checkExpr(expr: ExprAst, locals: Map<String, ScriptType>, expected: ScriptType? = null): ScriptType? = when (expr) {
        is ExprAst.LiteralExpr -> expr.literal.type
        is ExprAst.VarExpr -> {
            locals[expr.name] ?: run {
                errors.add(ScriptCompileError("unknown-variable", "Undeclared variable '${expr.name}'", expr.pos))
                null
            }
        }
        is ExprAst.StateVarExpr -> {
            stateByName[expr.name]?.type ?: run {
                errors.add(ScriptCompileError("unknown-state-var", "Undeclared state variable 'state.${expr.name}'", expr.pos))
                null
            }
        }
        is ExprAst.ObjectRefExpr -> {
            val obj = validateObjectRef(expr.rawRef, expr.pos, requireRegion = false, requireZonePolygon = false)
            if (obj?.preplaced == true) ScriptType.UNIT else ScriptType.OBJECT
        }
        is ExprAst.SelectorExpr -> {
            validateSelector(expr.rawSelector, expr.pos)
            ScriptType.STRING
        }
        is ExprAst.ObjectPropExpr -> {
            val obj = validateObjectRef(expr.rawRef, expr.pos, requireRegion = false, requireZonePolygon = false)
            if (obj == null) null else when (obj.props[expr.propKey]) {
                is MapObjectPropValue.StringValue -> ScriptType.STRING
                is MapObjectPropValue.NumberValue -> ScriptType.FLOAT
                is MapObjectPropValue.BooleanValue -> ScriptType.BOOL
                is MapObjectPropValue.ArrayValue, is MapObjectPropValue.ObjectValue -> ScriptType.STRING
                MapObjectPropValue.NullValue, null -> {
                    errors.add(
                        ScriptCompileError(
                            "unknown-object-prop",
                            "Map object '${expr.rawRef}' has no static prop '${expr.propKey}'",
                            expr.pos,
                        ),
                    )
                    null
                }
            }
        }
        is ExprAst.MemberAccessExpr -> {
            val namespace = expr.receiver as? ExprAst.MemberAccessExpr
            if (namespace?.member == "var") {
                if (checkExpr(namespace.receiver, locals) != ScriptType.UNIT) {
                    errors.add(ScriptCompileError("type-mismatch", "Expected unit before .var", expr.pos))
                    return null
                }
                val receiver = (namespace.receiver as? ExprAst.VarExpr)?.name
                val inferred = locals["$receiver.var.${expr.member}"] ?: inferredKeyType(expr.member)
                val type = if (expected == ScriptType.FLOAT && inferred == ScriptType.INT) expected else inferred ?:
                    expected?.takeIf { it.isNumeric || it == ScriptType.BOOL || it == ScriptType.STRING } ?: ScriptType.INT
                expr.unitVarType = type
                return type
            }
            val recType = checkExpr(expr.receiver, locals) ?: return null
            expr.unitProperty = recType == ScriptType.UNIT
            val map = when (recType) {
                ScriptType.UNIT -> SCRIPT_UNIT_PROP_TYPES
                ScriptType.POINT -> POINT_PROP_TYPES
                else -> null
            }
            val propType = map?.get(expr.member)
            if (propType == null) {
                errors.add(ScriptCompileError("unknown-member", "Type ${recType.wireName} has no member '${expr.member}'", expr.pos))
            }
            propType
        }
        is ExprAst.UnaryExpr -> {
            val opType = checkExpr(expr.operand, locals) ?: return null
            when (expr.op) {
                UnaryOp.NOT -> if (opType != ScriptType.BOOL) {
                    errors.add(ScriptCompileError("type-mismatch", "Operator '!' requires bool (found ${opType.wireName})", expr.pos))
                    null
                } else ScriptType.BOOL
                UnaryOp.NEG -> if (!opType.isNumeric) {
                    errors.add(ScriptCompileError("type-mismatch", "Unary '-' requires numeric operand (found ${opType.wireName})", expr.pos))
                    null
                } else opType
            }
        }
        is ExprAst.BinaryExpr -> checkBinary(expr, locals)
        is ExprAst.BuiltinCallExpr -> checkBuiltin(expr, locals)
    }

    private fun checkBinary(expr: ExprAst.BinaryExpr, locals: Map<String, ScriptType>): ScriptType? {
        val lt = checkExpr(expr.left, locals) ?: return null
        val rt = checkExpr(expr.right, locals) ?: return null
        return when (expr.op) {
            BinaryOp.ADD -> when {
                lt == ScriptType.STRING && rt == ScriptType.STRING -> ScriptType.STRING
                lt.isNumeric && rt.isNumeric -> if (lt == ScriptType.FLOAT || rt == ScriptType.FLOAT) ScriptType.FLOAT else ScriptType.INT
                else -> {
                    errors.add(ScriptCompileError("type-mismatch", "Cannot apply '+' to ${lt.wireName} and ${rt.wireName}", expr.pos))
                    null
                }
            }
            BinaryOp.SUB, BinaryOp.MUL, BinaryOp.DIV, BinaryOp.MOD -> {
                if (!lt.isNumeric || !rt.isNumeric) {
                    errors.add(ScriptCompileError("type-mismatch", "Arithmetic operator requires numeric operands (${lt.wireName}, ${rt.wireName})", expr.pos))
                    null
                } else if (lt == ScriptType.FLOAT || rt == ScriptType.FLOAT) ScriptType.FLOAT else ScriptType.INT
            }
            BinaryOp.LT, BinaryOp.LTE, BinaryOp.GT, BinaryOp.GTE -> {
                if (!lt.isNumeric || !rt.isNumeric) {
                    errors.add(ScriptCompileError("type-mismatch", "Comparison operator requires numeric operands (${lt.wireName}, ${rt.wireName})", expr.pos))
                    null
                } else ScriptType.BOOL
            }
            BinaryOp.EQ, BinaryOp.NEQ -> {
                if (lt == rt || (lt.isNumeric && rt.isNumeric)) ScriptType.BOOL else {
                    errors.add(ScriptCompileError("type-mismatch", "Cannot compare ${lt.wireName} with ${rt.wireName}", expr.pos))
                    null
                }
            }
            BinaryOp.AND, BinaryOp.OR -> {
                if (lt != ScriptType.BOOL || rt != ScriptType.BOOL) {
                    errors.add(ScriptCompileError("type-mismatch", "Logical operator requires bool operands (${lt.wireName}, ${rt.wireName})", expr.pos))
                    null
                } else ScriptType.BOOL
            }
        }
    }

    private fun checkBuiltin(expr: ExprAst.BuiltinCallExpr, locals: Map<String, ScriptType>): ScriptType? {
        val builtin = ScriptBuiltinKind.fromWireName(expr.builtinName)
        if (builtin == null) {
            errors.add(ScriptCompileError("unknown-builtin", "Unknown built-in function '${expr.builtinName}'", expr.pos))
            return null
        }
        // Reject unknown named arguments on all builtins (only `rand.point` accepts `passable=...`)
        for (namedKey in expr.namedArgs.keys) {
            if (builtin != ScriptBuiltinKind.RAND_POINT || namedKey != "passable") {
                errors.add(
                    ScriptCompileError(
                        "unknown-named-arg",
                        "Built-in '${builtin.wireName}' does not accept named argument '$namedKey'",
                        expr.pos,
                    ),
                )
                return null
            }
        }
        val posCount = expr.positionalArgs.size
        if (posCount < builtin.minArgs || posCount > builtin.maxArgs) {
            errors.add(
                ScriptCompileError(
                    "arg-count-mismatch",
                    "Built-in '${builtin.wireName}' expects ${builtin.minArgs}..${builtin.maxArgs} positional args, got $posCount",
                    expr.pos,
                ),
            )
            return null
        }
        val argTypes = expr.positionalArgs.map { checkExpr(it, locals) ?: return null }
        return when (builtin) {
            ScriptBuiltinKind.SPAWN -> {
                val coords = argTypes[1].isNumeric
                val owner = if (coords) 3 else 2
                if (argTypes[0] != ScriptType.STRING || (coords && !argTypes[2].isNumeric) ||
                    (!coords && argTypes[1] != ScriptType.OBJECT && argTypes[1] != ScriptType.POINT) ||
                    argTypes.getOrNull(owner) != ScriptType.STRING || argTypes.size > owner + 2 ||
                    (argTypes.size > owner + 1 && argTypes.last() != ScriptType.INT)) {
                    errors.add(ScriptCompileError("type-mismatch", builtin.syntax, expr.pos))
                    null
                } else ScriptType.UNIT
            }
            ScriptBuiltinKind.IS_ALIVE -> if (argTypes[0] != ScriptType.UNIT) {
                errors.add(ScriptCompileError("type-mismatch", "is_alive() requires unit handle", expr.pos))
                null
            } else ScriptType.BOOL
            ScriptBuiltinKind.COUNT -> if (expr.positionalArgs[0] !is ExprAst.SelectorExpr) {
                errors.add(ScriptCompileError("type-mismatch", "count() requires @e[...] selector", expr.pos))
                null
            } else ScriptType.INT
            ScriptBuiltinKind.CREDITS_OF -> if (argTypes[0] != ScriptType.STRING) {
                errors.add(ScriptCompileError("type-mismatch", "credits_of() requires string playerId", expr.pos))
                null
            } else ScriptType.INT
            ScriptBuiltinKind.RAND_INT -> if (argTypes[0] != ScriptType.INT || argTypes[1] != ScriptType.INT) {
                errors.add(ScriptCompileError("type-mismatch", "rand.int(min, max) requires int arguments", expr.pos))
                null
            } else ScriptType.INT
            ScriptBuiltinKind.RAND_FLOAT -> if (!argTypes[0].isNumeric || !argTypes[1].isNumeric) {
                errors.add(ScriptCompileError("type-mismatch", "rand.float(min, max) requires numeric arguments", expr.pos))
                null
            } else ScriptType.FLOAT
            ScriptBuiltinKind.RAND_CHANCE -> if (!argTypes[0].isNumeric) {
                errors.add(ScriptCompileError("type-mismatch", "rand.chance(p) requires numeric probability", expr.pos))
                null
            } else ScriptType.BOOL
            ScriptBuiltinKind.RAND_PICK -> {
                val first = argTypes[0]
                if (argTypes.any { it != first }) {
                    errors.add(ScriptCompileError("type-mismatch", "rand.pick(...) arguments must all share the same type", expr.pos))
                    null
                } else first
            }
            ScriptBuiltinKind.RAND_POINT -> {
                val firstArg = expr.positionalArgs[0]
                if (firstArg !is ExprAst.ObjectRefExpr) {
                    errors.add(ScriptCompileError("type-mismatch", "rand.point() first argument must be @region", expr.pos))
                    return null
                }
                validateObjectRef(firstArg.rawRef, firstArg.pos, requireRegion = true, requireZonePolygon = false)
                expr.namedArgs["passable"]?.let { mode ->
                    if (mode.lowercase() !in VALID_PASSABLE_MODES) {
                        errors.add(ScriptCompileError("invalid-passable-mode", "Invalid passable='$mode' for rand.point()", expr.pos))
                        return null
                    }
                }
                ScriptType.POINT
            }
            ScriptBuiltinKind.MIN, ScriptBuiltinKind.MAX -> if (!argTypes[0].isNumeric || !argTypes[1].isNumeric) {
                errors.add(ScriptCompileError("type-mismatch", "${builtin.wireName}() requires numeric arguments", expr.pos))
                null
            } else if (argTypes[0] == ScriptType.FLOAT || argTypes[1] == ScriptType.FLOAT) ScriptType.FLOAT else ScriptType.INT
            ScriptBuiltinKind.ABS -> if (!argTypes[0].isNumeric) {
                errors.add(ScriptCompileError("type-mismatch", "abs() requires numeric argument", expr.pos))
                null
            } else argTypes[0]
            ScriptBuiltinKind.FLOOR, ScriptBuiltinKind.CEIL, ScriptBuiltinKind.ROUND -> if (!argTypes[0].isNumeric) {
                errors.add(ScriptCompileError("type-mismatch", "${builtin.wireName}() requires numeric argument", expr.pos))
                null
            } else ScriptType.INT
        }
    }

    companion object {
        private val VALID_PASSABLE_MODES = setOf("land", "water", "hover", "air")
        private val REGION_TRIGGER_KINDS = setOf(
            TriggerKind.ON_ENTER,
            TriggerKind.ON_LEAVE,
            TriggerKind.ON_AREA_HOLD,
            TriggerKind.ON_AREA_CLEAR,
        )
        private val POINT_PROP_TYPES: Map<String, ScriptType> = mapOf(
            "x" to ScriptType.FLOAT,
            "y" to ScriptType.FLOAT,
            "world" to ScriptType.STRING,
        )
    }
}
