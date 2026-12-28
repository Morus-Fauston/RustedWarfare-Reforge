package com.rustedwarfare.reforge.core.sim.script

/**
 * Pure-Kotlin recursive-descent parser for `.rwcmd` top-level declarations, triggers,
 * and structured control flow (`ENG-P040-004`). Expressions & commands delegate to [RwcmdExprAndCmdParser].
 */
internal class RwcmdParser private constructor(
    private val cursor: RwcmdTokenCursor,
) {
    private val exprParser = RwcmdExprAndCmdParser(cursor)
    val errors: MutableList<ScriptCompileError> get() = cursor.errors

    private fun parseModule(): ParsedScriptModule {
        val uses = ArrayList<UseDeclAst>()
        val states = ArrayList<StateDeclAst>()
        val procs = ArrayList<ProcDeclAst>()
        val triggers = ArrayList<TriggerDeclAst>()

        cursor.skipSeparators()
        while (!cursor.isAtEnd()) {
            val tok = cursor.peek()
            if (tok.kind == RwcmdTokenKind.IDENT) {
                when (tok.text) {
                    "use" -> parseUse()?.let(uses::add)
                    "state" -> parseState()?.let(states::add)
                    "export" -> {
                        val expPos = cursor.advance().pos
                        if (cursor.peek().kind == RwcmdTokenKind.IDENT && cursor.peek().text == "proc") {
                            parseProc(exported = true, startPos = expPos)?.let(procs::add)
                        } else {
                            errors.add(ScriptCompileError("expected-proc", "Expected 'proc' after 'export'", cursor.peek().pos))
                            cursor.syncToNextStatement()
                        }
                    }
                    "proc" -> parseProc(exported = false, startPos = tok.pos)?.let(procs::add)
                    "on" -> parseOnTrigger()?.let(triggers::add)
                    "after" -> parseClockTrigger(TriggerKind.AFTER)?.let(triggers::add)
                    "every" -> parseClockTrigger(TriggerKind.EVERY)?.let(triggers::add)
                    else -> {
                        errors.add(
                            ScriptCompileError(
                                "unexpected-top-level",
                                "Unexpected top-level token '${tok.text}'; expected use, state, proc, on, after, or every",
                                tok.pos,
                            ),
                        )
                        cursor.syncToNextStatement()
                    }
                }
            } else {
                errors.add(ScriptCompileError("unexpected-top-level", "Unexpected token '${tok.text}' at top level", tok.pos))
                cursor.advance()
                cursor.syncToNextStatement()
            }
            cursor.skipSeparators()
        }
        return ParsedScriptModule(cursor.file, uses, states, procs, triggers)
    }

    private fun parseUse(): UseDeclAst? {
        val start = cursor.advance()
        val pathTok = cursor.expect(RwcmdTokenKind.STRING, "expected-use-path", "Expected quoted script path after 'use'")
            ?: run { cursor.syncToNextStatement(); return null }
        var alias: String? = null
        if (cursor.peek().kind == RwcmdTokenKind.IDENT && cursor.peek().text == "as") {
            cursor.advance()
            val aliasTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-use-alias", "Expected identifier after 'as'")
                ?: run { cursor.syncToNextStatement(); return null }
            alias = aliasTok.text
        }
        return UseDeclAst(pathTok.text, alias, start.pos)
    }

    private fun parseState(): StateDeclAst? {
        val start = cursor.advance()
        val nameTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-state-name", "Expected state variable name")
            ?: run { cursor.syncToNextStatement(); return null }
        cursor.expect(RwcmdTokenKind.COLON, "expected-colon", "Expected ':' after state name '${nameTok.text}'")
            ?: run { cursor.syncToNextStatement(); return null }
        val typeTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-type", "Expected state type")
            ?: run { cursor.syncToNextStatement(); return null }
        val scriptType = ScriptType.fromWireName(typeTok.text)
        if (scriptType == null || !scriptType.isPersistableStateType) {
            errors.add(
                ScriptCompileError(
                    "invalid-state-type",
                    "State variable '${nameTok.text}' must have type int, float, bool, or string (found '${typeTok.text}')",
                    typeTok.pos,
                ),
            )
            cursor.syncToNextStatement()
            return null
        }
        cursor.expect(RwcmdTokenKind.ASSIGN, "expected-assign", "Expected '=' and initial literal for state '${nameTok.text}'")
            ?: run { cursor.syncToNextStatement(); return null }
        val lit = parseLiteral() ?: run { cursor.syncToNextStatement(); return null }
        return StateDeclAst(nameTok.text, scriptType, lit, start.pos)
    }

    private fun parseLiteral(): ScriptLiteral? {
        val tok = cursor.peek()
        return when (tok.kind) {
            RwcmdTokenKind.MINUS -> {
                cursor.advance()
                val num = cursor.peek()
                when (num.kind) {
                    RwcmdTokenKind.INT -> {
                        cursor.advance()
                        ("-" + num.text).toLongOrNull()?.let { ScriptLiteral.IntLit(it) } ?: run {
                            errors.add(ScriptCompileError("invalid-int-literal", "Invalid integer literal '-${num.text}'", tok.pos))
                            null
                        }
                    }
                    RwcmdTokenKind.FLOAT -> {
                        cursor.advance()
                        ("-" + num.text).toDoubleOrNull()?.takeIf { it.isFinite() }?.let { ScriptLiteral.FloatLit(it) } ?: run {
                            errors.add(ScriptCompileError("invalid-float-literal", "Invalid float literal '-${num.text}'", tok.pos))
                            null
                        }
                    }
                    else -> {
                        errors.add(ScriptCompileError("expected-literal", "Expected number after '-'", num.pos))
                        null
                    }
                }
            }
            RwcmdTokenKind.INT -> {
                cursor.advance()
                tok.text.toLongOrNull()?.let { ScriptLiteral.IntLit(it) } ?: run {
                    errors.add(ScriptCompileError("invalid-int-literal", "Invalid integer literal '${tok.text}'", tok.pos))
                    null
                }
            }
            RwcmdTokenKind.FLOAT -> {
                cursor.advance()
                tok.text.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { ScriptLiteral.FloatLit(it) } ?: run {
                    errors.add(ScriptCompileError("invalid-float-literal", "Invalid float literal '${tok.text}'", tok.pos))
                    null
                }
            }
            RwcmdTokenKind.TIME -> { cursor.advance(); ScriptLiteral.IntLit(tok.timeTicks) }
            RwcmdTokenKind.STRING -> { cursor.advance(); ScriptLiteral.StringLit(tok.text) }
            RwcmdTokenKind.IDENT -> when (tok.text) {
                "true" -> { cursor.advance(); ScriptLiteral.BoolLit(true) }
                "false" -> { cursor.advance(); ScriptLiteral.BoolLit(false) }
                "null" -> { cursor.advance(); ScriptLiteral.NullLit }
                else -> {
                    errors.add(ScriptCompileError("expected-literal", "Expected literal value, found '${tok.text}'", tok.pos))
                    null
                }
            }
            else -> {
                errors.add(ScriptCompileError("expected-literal", "Expected literal value, found '${tok.text}'", tok.pos))
                null
            }
        }
    }

    private fun parseProc(exported: Boolean, startPos: ScriptSourcePos): ProcDeclAst? {
        cursor.advance()
        val nameTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-proc-name", "Expected procedure name after 'proc'")
            ?: run { cursor.syncToNextStatement(); return null }
        cursor.expect(RwcmdTokenKind.LPAREN, "expected-lparen", "Expected '(' after proc '${nameTok.text}'")
            ?: run { cursor.syncToNextStatement(); return null }
        val params = ArrayList<ProcParam>()
        val seenParamNames = HashSet<String>()
        if (cursor.peek().kind != RwcmdTokenKind.RPAREN) {
            while (true) {
                val pName = cursor.expect(RwcmdTokenKind.IDENT, "expected-param-name", "Expected parameter name")
                    ?: run { cursor.syncToNextStatement(); return null }
                cursor.expect(RwcmdTokenKind.COLON, "expected-colon", "Expected ':' after parameter '${pName.text}'")
                    ?: run { cursor.syncToNextStatement(); return null }
                val pTypeTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-param-type", "Expected parameter type")
                    ?: run { cursor.syncToNextStatement(); return null }
                val pType = ScriptType.fromWireName(pTypeTok.text)?.takeIf { it != ScriptType.VOID }
                if (pType == null) {
                    errors.add(ScriptCompileError("invalid-param-type", "Unknown parameter type '${pTypeTok.text}'", pTypeTok.pos))
                    cursor.syncToNextStatement()
                    return null
                }
                if (!seenParamNames.add(pName.text)) {
                    errors.add(ScriptCompileError("duplicate-param", "Duplicate parameter '${pName.text}'", pName.pos))
                }
                params.add(ProcParam(pName.text, pType))
                if (!cursor.match(RwcmdTokenKind.COMMA)) break
            }
        }
        cursor.expect(RwcmdTokenKind.RPAREN, "expected-rparen", "Expected ')' after proc parameters")
            ?: run { cursor.syncToNextStatement(); return null }
        cursor.skipSeparators()
        val body = parseBlock() ?: return null
        return ProcDeclAst(nameTok.text, exported, params, body, startPos)
    }

    private fun parseClockTrigger(kind: TriggerKind): TriggerDeclAst? {
        val start = cursor.advance()
        val ticks = parseTicksToken() ?: run { cursor.syncToNextStatement(); return null }
        var warmupTicks: Long? = null
        var once = false
        var cooldown: Long? = null
        val seen = HashSet<String>()
        var explicitId: String? = null
        while (cursor.peek().kind == RwcmdTokenKind.IDENT) {
            val k = cursor.advance()
            cursor.expect(RwcmdTokenKind.ASSIGN, "expected-assign", "Expected '=' after '${k.text}'")
                ?: run { cursor.syncToNextStatement(); return null }
            checkOption(k, kind, seen)
            when (k.text.lowercase()) {
                "once" -> once = onceValue()
                "cooldown" -> cooldown = parseTicksToken()
                "warmup" -> {
                    if (kind != TriggerKind.EVERY) {
                        errors.add(ScriptCompileError("unexpected-option", "'warmup' is only valid on 'every' triggers", k.pos))
                    }
                    warmupTicks = parseTicksToken() ?: run { cursor.syncToNextStatement(); return null }
                }
                "id" -> explicitId = cursor.parseIdentifierOrString() ?: run { cursor.syncToNextStatement(); return null }
                else -> {
                    errors.add(ScriptCompileError("unknown-trigger-option", "Unknown trigger option '${k.text}'", k.pos))
                    cursor.syncToNextStatement()
                    return null
                }
            }
        }
        cursor.skipSeparators()
        val body = parseBlock() ?: return null
        return TriggerDeclAst(
            explicitId = explicitId,
            kind = kind,
            delayTicks = if (kind == TriggerKind.AFTER) ticks else null,
            intervalTicks = if (kind == TriggerKind.EVERY) ticks else null,
            warmupTicks = warmupTicks,
            once = once,
            cooldownTicks = cooldown,
            body = body,
            pos = start.pos,
        )
    }

    private fun parseOnTrigger(): TriggerDeclAst? {
        val start = cursor.advance()
        val eventTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-event-name", "Expected trigger event name after 'on'")
            ?: run { cursor.syncToNextStatement(); return null }
        val kind = TriggerKind.fromWireName(eventTok.text)
        if (kind == null) {
            errors.add(ScriptCompileError("unknown-trigger-event", "Unknown trigger event '${eventTok.text}'", eventTok.pos))
            cursor.syncToNextStatement()
            return null
        }
        if (kind == TriggerKind.AFTER || kind == TriggerKind.EVERY) {
            cursor.idx--
            return parseClockTrigger(kind)
        }

        var objectRefRaw: String? = null
        var holdTicks: Long? = null
        var ownerFilter: String? = null
        var typeFilter: String? = null
        var tagFilter: String? = null
        var belowHpPercent: Double? = null
        var aboveHpPercent: Double? = null
        var other: String? = null
        var unit: String? = null
        var observer: String? = null
        var once = false
        var cooldown: Long? = null
        var tech: Int? = null
        var count: Int? = null
        val seen = HashSet<String>()
        var creditsPlayerId: String? = null
        var creditsThreshold: Long? = null
        var signalName: String? = null
        var paramName: String? = null
        var explicitId: String? = null

        when (kind) {
            TriggerKind.ON_START, TriggerKind.ON_END -> Unit
            TriggerKind.ON_ENTER, TriggerKind.ON_LEAVE -> {
                val objTok = cursor.expect(RwcmdTokenKind.OBJECT_REF, "expected-region-ref", "Expected @region reference for 'on ${kind.wireName}'")
                    ?: run { cursor.syncToNextStatement(); return null }
                objectRefRaw = objTok.text
            }
            TriggerKind.ON_AREA_CLEAR -> {
                val objTok = cursor.expect(RwcmdTokenKind.OBJECT_REF, "expected-region-ref", "Expected @region reference for 'on area_clear'")
                    ?: run { cursor.syncToNextStatement(); return null }
                objectRefRaw = objTok.text
                if (cursor.peek().kind == RwcmdTokenKind.TIME || cursor.peek().kind == RwcmdTokenKind.INT) {
                    holdTicks = parseTicksToken() ?: run { cursor.syncToNextStatement(); return null }
                }
            }
            TriggerKind.ON_AREA_HOLD -> {
                val objTok = cursor.expect(RwcmdTokenKind.OBJECT_REF, "expected-region-ref", "Expected @region reference for 'on area_hold'")
                    ?: run { cursor.syncToNextStatement(); return null }
                objectRefRaw = objTok.text
                holdTicks = parseTicksToken() ?: run { cursor.syncToNextStatement(); return null }
            }
            TriggerKind.ON_CREDITS_REACH -> {
                creditsPlayerId = cursor.parseIdentifierOrString() ?: run { cursor.syncToNextStatement(); return null }
                val amtTok = cursor.expect(RwcmdTokenKind.INT, "expected-credits-amount", "Expected integer credit threshold")
                    ?: run { cursor.syncToNextStatement(); return null }
                creditsThreshold = amtTok.text.toLongOrNull()?.takeIf { it >= 0L } ?: run {
                    errors.add(ScriptCompileError("invalid-credits-amount", "Invalid credit threshold '${amtTok.text}'", amtTok.pos))
                    cursor.syncToNextStatement()
                    return null
                }
            }
            TriggerKind.ON_BUTTON, TriggerKind.ON_SIGNAL -> {
                signalName = cursor.parseIdentifierOrString() ?: run { cursor.syncToNextStatement(); return null }
            }
            TriggerKind.ON_TRANSFER_ARRIVE -> if (cursor.peek().kind == RwcmdTokenKind.OBJECT_REF) {
                objectRefRaw = cursor.advance().text
            }
            TriggerKind.ON_PLAYER_ELIMINATED -> if (cursor.peek().kind == RwcmdTokenKind.IDENT && cursor.peek(1).kind != RwcmdTokenKind.ASSIGN) {
                ownerFilter = cursor.advance().text
            }
            else -> Unit
        }

        while (cursor.peek().kind != RwcmdTokenKind.LBRACE && !cursor.isAtEnd() && cursor.peek().kind != RwcmdTokenKind.NEWLINE) {
            if (cursor.peek().kind == RwcmdTokenKind.LPAREN) {
                cursor.advance()
                val pTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-bind-param", "Expected trigger binding variable name")
                    ?: run { cursor.syncToNextStatement(); return null }
                if (paramName != null) errors.add(ScriptCompileError("duplicate-binding", "Multiple binding lists", pTok.pos))
                if (cursor.match(RwcmdTokenKind.COMMA)) {
                    other = cursor.expect(RwcmdTokenKind.IDENT, "expected-bind-param", "Expected other subject")?.text
                }
                cursor.expect(RwcmdTokenKind.RPAREN, "expected-rparen", "Expected ')' after trigger binding variable")
                    ?: run { cursor.syncToNextStatement(); return null }
                paramName = pTok.text
                continue
            }
            if (cursor.peek().kind == RwcmdTokenKind.IDENT && cursor.peek(1).kind == RwcmdTokenKind.ASSIGN) {
                val k = cursor.advance()
                cursor.advance()
                checkOption(k, kind, seen)
                when (k.text.lowercase()) {
                    "id" -> explicitId = cursor.parseIdentifierOrString()
                    "owner" -> ownerFilter = parseOptionValueText()
                    "type" -> typeFilter = parseOptionValueText()
                    "tag" -> tagFilter = parseOptionValueText()
                    "once" -> once = onceValue()
                    "cooldown" -> cooldown = parseTicksToken()
                    "unit" -> unit = cursor.expect(RwcmdTokenKind.OBJECT_REF, "expected-unit", "Expected @unit")?.text
                    "by" -> observer = parseOptionValueText()
                    "to_tech" -> tech = positiveInt()
                    "count" -> count = positiveInt()
                    "below_hp", "above_hp" -> {
                        val above = k.text.equals("above_hp", ignoreCase = true)
                        val numTok = cursor.peek()
                        val v = if (numTok.kind == RwcmdTokenKind.INT || numTok.kind == RwcmdTokenKind.FLOAT) {
                            cursor.advance().text.toDoubleOrNull()
                        } else null
                        cursor.match(RwcmdTokenKind.PERCENT)
                        if (v == null || !v.isFinite() || v <= 0.0 || v > 100.0 || v == 100.0 && !above) {
                            errors.add(ScriptCompileError(if (above) "invalid-above-hp" else "invalid-below-hp", "Invalid health threshold", numTok.pos))
                            cursor.syncToNextStatement()
                            return null
                        }
                        if (above) aboveHpPercent = v else belowHpPercent = v
                    }
                    else -> {
                        errors.add(ScriptCompileError("unknown-trigger-option", "Unknown trigger option '${k.text}'", k.pos))
                        cursor.syncToNextStatement()
                        return null
                    }
                }
            } else {
                errors.add(ScriptCompileError("unexpected-trigger-token", "Unexpected token '${cursor.peek().text}' in trigger header", cursor.peek().pos))
                cursor.syncToNextStatement()
                return null
            }
        }

        cursor.skipSeparators()
        val body = parseBlock() ?: return null
        return TriggerDeclAst(
            explicitId = explicitId,
            kind = kind,
            objectRefRaw = objectRefRaw,
            delayTicks = holdTicks,
            ownerFilter = ownerFilter,
            typeFilter = typeFilter,
            tagFilter = tagFilter,
            belowHpPercent = belowHpPercent,
            aboveHpPercent = aboveHpPercent,
            unitRef = unit,
            observer = observer,
            toTech = tech,
            count = count,
            once = once,
            cooldownTicks = cooldown,
            otherName = other,
            creditsPlayerId = creditsPlayerId,
            creditsThreshold = creditsThreshold,
            signalName = signalName,
            paramName = paramName,
            body = body,
            pos = start.pos,
        )
    }

    private fun parseTicksToken(): Long? {
        val tok = cursor.peek()
        return when (tok.kind) {
            RwcmdTokenKind.TIME -> { cursor.advance(); tok.timeTicks }
            RwcmdTokenKind.INT -> {
                cursor.advance()
                tok.text.toLongOrNull()?.takeIf { it > 0L } ?: run {
                    errors.add(ScriptCompileError("invalid-time-literal", "Duration ticks must be positive integer", tok.pos))
                    null
                }
            }
            else -> {
                errors.add(ScriptCompileError("expected-time-literal", "Expected time literal (e.g. 10s, 0.5s, 150t)", tok.pos))
                null
            }
        }
    }

    private fun onceValue(): Boolean {
        val tok = cursor.expect(RwcmdTokenKind.IDENT, "expected-bool", "Expected true or false") ?: return false
        return tok.text.toBooleanStrictOrNull() ?: run {
            errors.add(ScriptCompileError("expected-bool", "Expected true or false", tok.pos))
            false
        }
    }

    private fun positiveInt(): Int? {
        val tok = cursor.expect(RwcmdTokenKind.INT, "expected-int", "Expected positive integer") ?: return null
        val n = tok.text.toIntOrNull()?.takeIf { it > 0 }
        if (n == null) errors.add(ScriptCompileError("invalid-int", "Expected positive integer", tok.pos))
        return n
    }

    private fun checkOption(k: RwcmdToken, kind: TriggerKind, seen: MutableSet<String>) {
        val key = k.text.lowercase()
        val required = when (key) {
            "by" -> TriggerKind.ON_UNIT_SPOTTED
            "below_hp" -> TriggerKind.ON_UNIT_DAMAGED
            "above_hp" -> TriggerKind.ON_UNIT_HEALED
            "to_tech" -> TriggerKind.ON_UNIT_UPGRADED
            "count" -> TriggerKind.ON_UNIT_STOCKPILE_REACH
            else -> kind
        }
        if (required != kind || !seen.add(key)) {
            errors.add(ScriptCompileError("invalid-option", "Unexpected or duplicate option $key", k.pos))
        }
    }

    private fun parseOptionValueText(): String {
        val first = cursor.advance()
        val sb = StringBuilder(first.text)
        var prevEnd = first.endOffset
        while (!cursor.isAtEnd()) {
            val next = cursor.peek()
            if (next.startOffset != prevEnd || next.kind in OPTION_STOP_TOKENS) break
            sb.append(next.text)
            prevEnd = next.endOffset
            cursor.advance()
        }
        return sb.toString()
    }

    private fun parseBlock(): List<StmtAst>? {
        cursor.expect(RwcmdTokenKind.LBRACE, "expected-lbrace", "Expected '{' to open block")
            ?: run { cursor.syncToNextStatement(); return null }
        val stmts = ArrayList<StmtAst>()
        cursor.skipSeparators()
        while (!cursor.isAtEnd() && cursor.peek().kind != RwcmdTokenKind.RBRACE) {
            parseStatement()?.let(stmts::add)
            cursor.skipSeparators()
        }
        cursor.expect(RwcmdTokenKind.RBRACE, "expected-rbrace", "Expected '}' to close block") ?: return null
        return stmts
    }

    private fun parseStatement(): StmtAst? {
        val tok = cursor.peek()
        if (tok.kind == RwcmdTokenKind.SLASH && cursor.peek(1).kind == RwcmdTokenKind.IDENT) {
            cursor.advance()
            return exprParser.parseCommandStmt()
        }
        if (tok.kind == RwcmdTokenKind.IDENT) {
            return when (tok.text) {
                "let" -> parseLetStmt()
                "set" -> parseSetStmt()
                "if" -> parseIfStmt()
                "for" -> parseForStmt()
                "call" -> parseCallStmt(explicitCallKeyword = true)
                "emit" -> parseEmitStmt()
                "return" -> { cursor.advance(); StmtAst.ReturnStmt(tok.pos) }
                else -> if (isProcCallLookahead()) {
                    parseCallStmt(explicitCallKeyword = false)
                } else {
                    exprParser.parseCommandStmt()
                }
            }
        }
        errors.add(ScriptCompileError("unexpected-statement", "Unexpected token '${tok.text}' at start of statement", tok.pos))
        cursor.syncToNextStatement()
        return null
    }

    private fun isProcCallLookahead(): Boolean =
        cursor.peek(1).kind == RwcmdTokenKind.LPAREN ||
            (cursor.peek(1).kind == RwcmdTokenKind.DOT &&
                cursor.peek(2).kind == RwcmdTokenKind.IDENT &&
                cursor.peek(3).kind == RwcmdTokenKind.LPAREN)

    private fun parseLetStmt(): StmtAst.LetStmt? {
        val start = cursor.advance()
        val nameTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-var-name", "Expected local variable name after 'let'")
            ?: run { cursor.syncToNextStatement(); return null }
        var explicitType: ScriptType? = null
        if (cursor.match(RwcmdTokenKind.COLON)) {
            val typeTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-type", "Expected type after ':'")
                ?: run { cursor.syncToNextStatement(); return null }
            explicitType = ScriptType.fromWireName(typeTok.text)?.takeIf { it != ScriptType.VOID }
            if (explicitType == null) {
                errors.add(ScriptCompileError("invalid-type", "Unknown type '${typeTok.text}'", typeTok.pos))
                cursor.syncToNextStatement()
                return null
            }
        }
        cursor.expect(RwcmdTokenKind.ASSIGN, "expected-assign", "Expected '=' in let binding '${nameTok.text}'")
            ?: run { cursor.syncToNextStatement(); return null }
        val initExpr = exprParser.parseExpression() ?: run { cursor.syncToNextStatement(); return null }
        return StmtAst.LetStmt(nameTok.text, explicitType, initExpr, start.pos)
    }

    private fun parseSetStmt(): StmtAst.SetStmt? {
        val start = cursor.advance()
        val first = cursor.expect(RwcmdTokenKind.IDENT, "expected-target", "Expected target variable after 'set'")
            ?: run { cursor.syncToNextStatement(); return null }
        val isState: Boolean
        val targetName: String
        if (first.text == "state" && cursor.match(RwcmdTokenKind.DOT)) {
            val fieldTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-state-field", "Expected state variable name after 'state.'")
                ?: run { cursor.syncToNextStatement(); return null }
            isState = true
            targetName = fieldTok.text
        } else {
            isState = false
            targetName = first.text
        }
        val unitKey = if (!isState && cursor.match(RwcmdTokenKind.DOT)) {
            val field = cursor.expect(RwcmdTokenKind.IDENT, "expected-var", "Expected var") ?: return null
            if (field.text != "var") {
                errors.add(ScriptCompileError("expected-var", "Only unit.var keys can be written", field.pos))
                return null
            }
            cursor.expect(RwcmdTokenKind.DOT, "expected-key", "Expected .key") ?: return null
            cursor.expect(RwcmdTokenKind.IDENT, "expected-key", "Expected key")?.text ?: return null
        } else null
        val opTok = cursor.peek()
        val op = when (opTok.kind) {
            RwcmdTokenKind.ASSIGN -> { cursor.advance(); AssignOp.SET }
            RwcmdTokenKind.PLUS_ASSIGN -> { cursor.advance(); AssignOp.ADD_ASSIGN }
            RwcmdTokenKind.MINUS_ASSIGN -> { cursor.advance(); AssignOp.SUB_ASSIGN }
            else -> {
                errors.add(ScriptCompileError("expected-assign-op", "Expected '=', '+=' or '-=' in set statement", opTok.pos))
                cursor.syncToNextStatement()
                return null
            }
        }
        val valueExpr = exprParser.parseExpression() ?: run { cursor.syncToNextStatement(); return null }
        return StmtAst.SetStmt(isState, targetName, op, unitKey, valueExpr, start.pos)
    }

    private fun parseIfStmt(): StmtAst.IfStmt? {
        val start = cursor.advance()
        val branches = ArrayList<StmtAst.IfBranch>()
        val firstCond = exprParser.parseExpression() ?: run { cursor.syncToNextStatement(); return null }
        cursor.skipSeparators()
        val firstBody = parseBlock() ?: return null
        branches.add(StmtAst.IfBranch(firstCond, firstBody, start.pos))

        var elseBody: List<StmtAst>? = null
        while (true) {
            val savedIdx = cursor.idx
            cursor.skipSeparators()
            if (cursor.peek().kind == RwcmdTokenKind.IDENT && cursor.peek().text == "else") {
                cursor.advance()
                if (cursor.peek().kind == RwcmdTokenKind.IDENT && cursor.peek().text == "if") {
                    val eiPos = cursor.advance().pos
                    val cond = exprParser.parseExpression() ?: run { cursor.syncToNextStatement(); return null }
                    cursor.skipSeparators()
                    val body = parseBlock() ?: return null
                    branches.add(StmtAst.IfBranch(cond, body, eiPos))
                } else {
                    cursor.skipSeparators()
                    elseBody = parseBlock() ?: return null
                    break
                }
            } else {
                cursor.idx = savedIdx
                break
            }
        }
        return StmtAst.IfStmt(branches, elseBody, start.pos)
    }

    private fun parseForStmt(): StmtAst.ForEachStmt? {
        val start = cursor.advance()
        val varTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-loop-var", "Expected loop variable name after 'for'")
            ?: run { cursor.syncToNextStatement(); return null }
        val inTok = cursor.expect(RwcmdTokenKind.IDENT, "expected-in", "Expected 'in' after loop variable '${varTok.text}'")
            ?: run { cursor.syncToNextStatement(); return null }
        if (inTok.text != "in") {
            errors.add(ScriptCompileError("expected-in", "Expected 'in' keyword in for loop, found '${inTok.text}'", inTok.pos))
            cursor.syncToNextStatement()
            return null
        }
        val selTok = cursor.expect(RwcmdTokenKind.SELECTOR, "expected-selector", "Expected @e[...] entity selector in for loop")
            ?: run { cursor.syncToNextStatement(); return null }
        cursor.skipSeparators()
        val body = parseBlock() ?: return null
        return StmtAst.ForEachStmt(varTok.text, selTok.text, body, start.pos)
    }

    private fun parseCallStmt(explicitCallKeyword: Boolean): StmtAst.ProcCallStmt? {
        val startPos = cursor.peek().pos
        if (explicitCallKeyword) cursor.advance()
        val first = cursor.expect(RwcmdTokenKind.IDENT, "expected-proc-name", "Expected procedure name")
            ?: run { cursor.syncToNextStatement(); return null }
        var alias: String? = null
        val procName: String
        if (cursor.match(RwcmdTokenKind.DOT)) {
            alias = first.text
            val second = cursor.expect(RwcmdTokenKind.IDENT, "expected-proc-name", "Expected procedure name after '${first.text}.'")
                ?: run { cursor.syncToNextStatement(); return null }
            procName = second.text
        } else {
            procName = first.text
        }
        cursor.expect(RwcmdTokenKind.LPAREN, "expected-lparen", "Expected '(' in procedure call '$procName'")
            ?: run { cursor.syncToNextStatement(); return null }
        val args = ArrayList<ExprAst>()
        if (cursor.peek().kind != RwcmdTokenKind.RPAREN) {
            while (true) {
                val arg = exprParser.parseExpression() ?: run { cursor.syncToNextStatement(); return null }
                args.add(arg)
                if (!cursor.match(RwcmdTokenKind.COMMA)) break
            }
        }
        cursor.expect(RwcmdTokenKind.RPAREN, "expected-rparen", "Expected ')' after procedure call arguments")
            ?: run { cursor.syncToNextStatement(); return null }
        return StmtAst.ProcCallStmt(alias, procName, args, startPos)
    }

    private fun parseEmitStmt(): StmtAst.EmitStmt? {
        val start = cursor.advance()
        val sig = cursor.parseIdentifierOrString() ?: run { cursor.syncToNextStatement(); return null }
        return StmtAst.EmitStmt(sig, start.pos)
    }

    companion object {
        private val OPTION_STOP_TOKENS = setOf(
            RwcmdTokenKind.NEWLINE,
            RwcmdTokenKind.SEMI,
            RwcmdTokenKind.LBRACE,
            RwcmdTokenKind.RBRACE,
            RwcmdTokenKind.LPAREN,
            RwcmdTokenKind.RPAREN,
        )

        fun parse(file: String, source: String): Pair<ParsedScriptModule, List<ScriptCompileError>> {
            val (tokens, lexErrors) = RwcmdLexer.tokenize(file, source)
            val cursor = RwcmdTokenCursor(file, tokens)
            val parser = RwcmdParser(cursor)
            val module = parser.parseModule()
            val allErrors = ArrayList<ScriptCompileError>(lexErrors.size + parser.errors.size)
            allErrors.addAll(lexErrors)
            allErrors.addAll(parser.errors)
            return module to allErrors
        }
    }
}
