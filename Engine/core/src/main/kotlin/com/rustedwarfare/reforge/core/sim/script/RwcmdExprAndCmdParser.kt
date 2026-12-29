package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveRegistry

/** Shared mutable token cursor used by [RwcmdParser] and [RwcmdExprAndCmdParser]. */
internal class RwcmdTokenCursor(
    val file: String,
    val tokens: List<RwcmdToken>,
    val errors: MutableList<ScriptCompileError> = ArrayList(),
) {
    var idx: Int = 0

    fun peek(offset: Int = 0): RwcmdToken =
        tokens[(idx + offset).coerceIn(0, tokens.lastIndex)]

    fun prevToken(): RwcmdToken =
        tokens[(idx - 1).coerceAtLeast(0)]

    fun isAtEnd(): Boolean = peek().kind == RwcmdTokenKind.EOF

    fun advance(): RwcmdToken {
        val t = peek()
        if (idx < tokens.lastIndex) idx++
        return t
    }

    fun skipSeparators() {
        while (peek().kind == RwcmdTokenKind.NEWLINE || peek().kind == RwcmdTokenKind.SEMI) {
            advance()
        }
    }

    fun match(kind: RwcmdTokenKind): Boolean {
        if (peek().kind == kind) {
            advance()
            return true
        }
        return false
    }

    fun expect(kind: RwcmdTokenKind, code: String, msg: String): RwcmdToken? {
        if (peek().kind == kind) return advance()
        errors.add(ScriptCompileError(code, "$msg (found '${peek().text.ifEmpty { peek().kind.name }}')", peek().pos))
        return null
    }

    fun syncToNextStatement() {
        while (!isAtEnd()) {
            val k = peek().kind
            if (k == RwcmdTokenKind.NEWLINE || k == RwcmdTokenKind.SEMI) {
                advance()
                return
            }
            if (k == RwcmdTokenKind.RBRACE) return
            advance()
        }
    }

    fun parseIdentifierOrString(): String? {
        val tok = peek()
        return when (tok.kind) {
            RwcmdTokenKind.IDENT, RwcmdTokenKind.STRING -> { advance(); tok.text }
            else -> {
                errors.add(ScriptCompileError("expected-identifier", "Expected identifier or string", tok.pos))
                null
            }
        }
    }
}

/**
 * Recursive-descent expression & `WorldPrimitives`-command parser split from [RwcmdParser]
 * to keep each parser file cohesive and well below complexity/line limits (`ENG-P040-004`).
 */
internal class RwcmdExprAndCmdParser(
    private val cursor: RwcmdTokenCursor,
) {
    fun parseCommandStmt(): StmtAst.CommandStmt? {
        val head = cursor.advance()
        val verbSb = StringBuilder(head.text)
        var prevEnd = head.endOffset
        while (!cursor.isAtEnd() && cursor.peek().startOffset == prevEnd &&
            (cursor.peek().kind == RwcmdTokenKind.MINUS || cursor.peek().kind == RwcmdTokenKind.IDENT)
        ) {
            val part = cursor.advance()
            verbSb.append(part.text)
            prevEnd = part.endOffset
        }
        val verb = verbSb.toString()
        if (verb !in WorldPrimitiveRegistry.SUPPORTED_VERBS) {
            cursor.errors.add(ScriptCompileError("unknown-command", "Unknown command or statement '$verb'", head.pos))
            cursor.syncToNextStatement()
            return null
        }

        val args = ArrayList<CommandArgAst>()
        while (!cursor.isAtEnd()) {
            val cur = cursor.peek()
            if (cur.kind == RwcmdTokenKind.NEWLINE || cur.kind == RwcmdTokenKind.SEMI || cur.kind == RwcmdTokenKind.RBRACE) {
                break
            }
            when (cur.kind) {
                RwcmdTokenKind.STRING -> {
                    cursor.advance()
                    args.add(parseCommandStringArg(cur))
                }
                RwcmdTokenKind.DOLLAR -> {
                    val expr = parseDollarSubstitution() ?: run { cursor.syncToNextStatement(); return null }
                    args.add(CommandArgAst.VarRef(expr, cur.pos))
                }
                RwcmdTokenKind.OBJECT_REF -> {
                    cursor.advance()
                    args.add(CommandArgAst.RawLiteral(cur.text, wasQuoted = false, isObjectRef = true, pos = cur.pos))
                }
                RwcmdTokenKind.SELECTOR -> {
                    cursor.advance()
                    args.add(CommandArgAst.RawLiteral(cur.text, wasQuoted = false, isSelector = true, pos = cur.pos))
                }
                else -> {
                    args.add(parseCommandWordArg() ?: run { cursor.syncToNextStatement(); return null })
                }
            }
        }
        return StmtAst.CommandStmt(verb, args, head.pos)
    }

    private fun parseCommandWordArg(): CommandArgAst? {
        val start = cursor.peek()
        val pieces = ArrayList<String>()
        val exprs = ArrayList<ExprAst>()
        val curLit = StringBuilder()
        var prevEnd = start.startOffset

        while (!cursor.isAtEnd()) {
            val cur = cursor.peek()
            if ((cur.startOffset != prevEnd && pieces.isNotEmpty()) || (curLit.isNotEmpty() && cur.startOffset != prevEnd)) {
                break
            }
            if (cur.kind == RwcmdTokenKind.STRING && curLit.toString() in setOf("label=", "disabled_hint=", "color=", "display_name=")) {
                cursor.advance()
                return CommandArgAst.RawLiteral(curLit.toString() + cur.text, wasQuoted = true, pos = start.pos)
            }
            if (cur.kind == RwcmdTokenKind.NEWLINE || cur.kind == RwcmdTokenKind.SEMI ||
                cur.kind == RwcmdTokenKind.RBRACE || cur.kind == RwcmdTokenKind.STRING
            ) {
                break
            }
            if (cur.kind == RwcmdTokenKind.DOLLAR) {
                pieces.add(curLit.toString())
                curLit.setLength(0)
                val expr = parseDollarSubstitution() ?: return null
                exprs.add(expr)
                prevEnd = cursor.prevToken().endOffset
                continue
            }
            cursor.advance()
            curLit.append(cur.text)
            prevEnd = cur.endOffset
        }
        if (exprs.isEmpty()) {
            return CommandArgAst.RawLiteral(curLit.toString(), wasQuoted = false, pos = start.pos)
        }
        pieces.add(curLit.toString())
        return CommandArgAst.InterpolatedString(
            rawTemplate = "",
            literalPieces = pieces,
            exprs = exprs,
            pos = start.pos,
        )
    }

    private fun parseDollarSubstitution(): ExprAst? {
        val dollar = cursor.advance()
        if (cursor.peek().kind == RwcmdTokenKind.LPAREN) {
            cursor.advance()
            val expr = parseExpression() ?: return null
            cursor.expect(RwcmdTokenKind.RPAREN, "expected-rparen", "Expected ')' to close \$(...) expression") ?: return null
            return expr
        }
        val ident = cursor.expect(RwcmdTokenKind.IDENT, "expected-var-ref", "Expected variable name after '$'") ?: return null
        var expr: ExprAst = if (ident.text == "state" && cursor.match(RwcmdTokenKind.DOT)) {
            val field = cursor.expect(RwcmdTokenKind.IDENT, "expected-state-field", "Expected state variable after '\$state.'") ?: return null
            ExprAst.StateVarExpr(field.text, dollar.pos)
        } else {
            ExprAst.VarExpr(ident.text, ident.pos)
        }
        while (cursor.peek().kind == RwcmdTokenKind.DOT && cursor.peek().startOffset == cursor.prevToken().endOffset) {
            cursor.advance()
            val mem = cursor.expect(RwcmdTokenKind.IDENT, "expected-member", "Expected property name after '.'") ?: return null
            expr = ExprAst.MemberAccessExpr(expr, mem.text, mem.pos)
        }
        return expr
    }

    private fun parseCommandStringArg(strTok: RwcmdToken): CommandArgAst {
        val raw = strTok.text
        if ('{' !in raw && '}' !in raw) {
            return CommandArgAst.RawLiteral(raw, wasQuoted = true, pos = strTok.pos)
        }
        val pieces = ArrayList<String>()
        val exprs = ArrayList<ExprAst>()
        val litBuf = StringBuilder()
        var i = 0
        val n = raw.length
        while (i < n) {
            val c = raw[i]
            if (c == '{') {
                if (i + 1 < n && raw[i + 1] == '{') {
                    litBuf.append('{')
                    i += 2
                    continue
                }
                val close = raw.indexOf('}', i + 1)
                if (close < 0) {
                    cursor.errors.add(ScriptCompileError("unclosed-interpolation", "Unclosed '{...}' string interpolation", strTok.pos))
                    return CommandArgAst.RawLiteral(raw, wasQuoted = true, pos = strTok.pos)
                }
                val inner = raw.substring(i + 1, close).trim()
                if (inner.isEmpty()) {
                    cursor.errors.add(ScriptCompileError("empty-interpolation", "Empty '{}' string interpolation", strTok.pos))
                    return CommandArgAst.RawLiteral(raw, wasQuoted = true, pos = strTok.pos)
                }
                val expr = parseInterpolatedExpr(inner, strTok.pos)
                    ?: return CommandArgAst.RawLiteral(raw, wasQuoted = true, pos = strTok.pos)
                pieces.add(litBuf.toString())
                litBuf.setLength(0)
                exprs.add(expr)
                i = close + 1
            } else if (c == '}' && i + 1 < n && raw[i + 1] == '}') {
                litBuf.append('}')
                i += 2
            } else {
                litBuf.append(c)
                i++
            }
        }
        pieces.add(litBuf.toString())
        return if (exprs.isEmpty()) {
            CommandArgAst.RawLiteral(pieces.firstOrNull().orEmpty(), wasQuoted = true, pos = strTok.pos)
        } else {
            CommandArgAst.InterpolatedString(raw, pieces, exprs, strTok.pos)
        }
    }

    private fun parseInterpolatedExpr(inner: String, pos: ScriptSourcePos): ExprAst? {
        val (subTokens, subLexErrs) = RwcmdLexer.tokenize(cursor.file, inner)
        if (subLexErrs.isNotEmpty()) {
            cursor.errors.add(ScriptCompileError("invalid-interpolation", subLexErrs.first().message, pos))
            return null
        }
        val subCursor = RwcmdTokenCursor(cursor.file, subTokens)
        val expr = RwcmdExprAndCmdParser(subCursor).parseExpression()
        if (expr == null || subCursor.errors.isNotEmpty() || !subCursor.isAtEnd()) {
            val msg = subCursor.errors.firstOrNull()?.message ?: "Invalid interpolation expression '$inner'"
            cursor.errors.add(ScriptCompileError("invalid-interpolation", msg, pos))
            return null
        }
        return expr
    }

    // ---- Recursive-descent expression grammar ----

    fun parseExpression(): ExprAst? = parseOr()

    private fun parseOr(): ExprAst? {
        var left = parseAnd() ?: return null
        while (cursor.peek().kind == RwcmdTokenKind.OR) {
            val op = cursor.advance()
            val right = parseAnd() ?: return null
            left = ExprAst.BinaryExpr(BinaryOp.OR, left, right, op.pos)
        }
        return left
    }

    private fun parseAnd(): ExprAst? {
        var left = parseEquality() ?: return null
        while (cursor.peek().kind == RwcmdTokenKind.AND) {
            val op = cursor.advance()
            val right = parseEquality() ?: return null
            left = ExprAst.BinaryExpr(BinaryOp.AND, left, right, op.pos)
        }
        return left
    }

    private fun parseEquality(): ExprAst? {
        var left = parseComparison() ?: return null
        while (cursor.peek().kind == RwcmdTokenKind.EQ || cursor.peek().kind == RwcmdTokenKind.NEQ) {
            val op = cursor.advance()
            val bop = if (op.kind == RwcmdTokenKind.EQ) BinaryOp.EQ else BinaryOp.NEQ
            val right = parseComparison() ?: return null
            left = ExprAst.BinaryExpr(bop, left, right, op.pos)
        }
        return left
    }

    private fun parseComparison(): ExprAst? {
        var left = parseTerm() ?: return null
        while (cursor.peek().kind in COMPARISON_TOKENS) {
            val op = cursor.advance()
            val bop = when (op.kind) {
                RwcmdTokenKind.LT -> BinaryOp.LT
                RwcmdTokenKind.LTE -> BinaryOp.LTE
                RwcmdTokenKind.GT -> BinaryOp.GT
                else -> BinaryOp.GTE
            }
            val right = parseTerm() ?: return null
            left = ExprAst.BinaryExpr(bop, left, right, op.pos)
        }
        return left
    }

    private fun parseTerm(): ExprAst? {
        var left = parseFactor() ?: return null
        while (cursor.peek().kind == RwcmdTokenKind.PLUS || cursor.peek().kind == RwcmdTokenKind.MINUS) {
            val op = cursor.advance()
            val bop = if (op.kind == RwcmdTokenKind.PLUS) BinaryOp.ADD else BinaryOp.SUB
            val right = parseFactor() ?: return null
            left = ExprAst.BinaryExpr(bop, left, right, op.pos)
        }
        return left
    }

    private fun parseFactor(): ExprAst? {
        var left = parseUnary() ?: return null
        while (cursor.peek().kind == RwcmdTokenKind.STAR || cursor.peek().kind == RwcmdTokenKind.SLASH || cursor.peek().kind == RwcmdTokenKind.PERCENT) {
            val op = cursor.advance()
            val bop = when (op.kind) {
                RwcmdTokenKind.STAR -> BinaryOp.MUL
                RwcmdTokenKind.SLASH -> BinaryOp.DIV
                else -> BinaryOp.MOD
            }
            val right = parseUnary() ?: return null
            left = ExprAst.BinaryExpr(bop, left, right, op.pos)
        }
        return left
    }

    private fun parseUnary(): ExprAst? {
        val tok = cursor.peek()
        if (tok.kind == RwcmdTokenKind.BANG) {
            cursor.advance()
            val inner = parseUnary() ?: return null
            return ExprAst.UnaryExpr(UnaryOp.NOT, inner, tok.pos)
        }
        if (tok.kind == RwcmdTokenKind.MINUS) {
            cursor.advance()
            val inner = parseUnary() ?: return null
            return ExprAst.UnaryExpr(UnaryOp.NEG, inner, tok.pos)
        }
        return parsePostfix()
    }

    private fun parsePostfix(): ExprAst? {
        var expr = parsePrimary() ?: return null
        while (cursor.peek().kind == RwcmdTokenKind.DOT) {
            cursor.advance()
            val mem = cursor.expect(RwcmdTokenKind.IDENT, "expected-member", "Expected property name after '.'") ?: return null
            if (expr is ExprAst.ObjectRefExpr && mem.text == "props") {
                cursor.expect(RwcmdTokenKind.DOT, "expected-prop-key", "Expected '.<propKey>' after '${expr.rawRef}.props'") ?: return null
                val key = cursor.expect(RwcmdTokenKind.IDENT, "expected-prop-key", "Expected property key after '.props.'") ?: return null
                expr = ExprAst.ObjectPropExpr(expr.rawRef, key.text, key.pos)
            } else {
                expr = ExprAst.MemberAccessExpr(expr, mem.text, mem.pos)
            }
        }
        return expr
    }

    private fun parsePrimary(): ExprAst? {
        val tok = cursor.peek()
        return when (tok.kind) {
            RwcmdTokenKind.INT -> {
                cursor.advance()
                val v = tok.text.toLongOrNull()
                if (v == null) {
                    cursor.errors.add(ScriptCompileError("invalid-int-literal", "Invalid integer '${tok.text}'", tok.pos))
                    null
                } else ExprAst.LiteralExpr(ScriptLiteral.IntLit(v), tok.pos)
            }
            RwcmdTokenKind.FLOAT -> {
                cursor.advance()
                val v = tok.text.toDoubleOrNull()?.takeIf { it.isFinite() }
                if (v == null) {
                    cursor.errors.add(ScriptCompileError("invalid-float-literal", "Invalid float '${tok.text}'", tok.pos))
                    null
                } else ExprAst.LiteralExpr(ScriptLiteral.FloatLit(v), tok.pos)
            }
            RwcmdTokenKind.TIME -> {
                cursor.advance()
                ExprAst.LiteralExpr(ScriptLiteral.IntLit(tok.timeTicks), tok.pos)
            }
            RwcmdTokenKind.STRING -> {
                cursor.advance()
                ExprAst.LiteralExpr(ScriptLiteral.StringLit(tok.text), tok.pos)
            }
            RwcmdTokenKind.OBJECT_REF -> {
                cursor.advance()
                ExprAst.ObjectRefExpr(tok.text, tok.pos)
            }
            RwcmdTokenKind.SELECTOR -> {
                cursor.advance()
                ExprAst.SelectorExpr(tok.text, tok.pos)
            }
            RwcmdTokenKind.LPAREN -> {
                cursor.advance()
                val inner = parseExpression() ?: return null
                cursor.expect(RwcmdTokenKind.RPAREN, "expected-rparen", "Expected ')' to close parenthesized expression") ?: return null
                inner
            }
            RwcmdTokenKind.IDENT -> parseIdentifierPrimary()
            else -> {
                cursor.errors.add(ScriptCompileError("expected-expression", "Expected expression, found '${tok.text}'", tok.pos))
                null
            }
        }
    }

    private fun parseIdentifierPrimary(): ExprAst? {
        val tok = cursor.advance()
        return when (tok.text) {
            "true" -> ExprAst.LiteralExpr(ScriptLiteral.BoolLit(true), tok.pos)
            "false" -> ExprAst.LiteralExpr(ScriptLiteral.BoolLit(false), tok.pos)
            "state" -> {
                cursor.expect(RwcmdTokenKind.DOT, "expected-state-field", "Expected '.<name>' after 'state'") ?: return null
                val field = cursor.expect(RwcmdTokenKind.IDENT, "expected-state-field", "Expected state variable name") ?: return null
                ExprAst.StateVarExpr(field.text, tok.pos)
            }
            "rand" -> {
                cursor.expect(RwcmdTokenKind.DOT, "expected-rand-fn", "Expected '.<fn>' after 'rand'") ?: return null
                val fn = cursor.expect(RwcmdTokenKind.IDENT, "expected-rand-fn", "Expected rand function name") ?: return null
                parseBuiltinCall("rand.${fn.text}", tok.pos)
            }
            else -> if (cursor.peek().kind == RwcmdTokenKind.LPAREN) {
                parseBuiltinCall(tok.text, tok.pos)
            } else {
                ExprAst.VarExpr(tok.text, tok.pos)
            }
        }
    }

    private fun parseBuiltinCall(builtinName: String, startPos: ScriptSourcePos): ExprAst.BuiltinCallExpr? {
        cursor.expect(RwcmdTokenKind.LPAREN, "expected-lparen", "Expected '(' after '$builtinName'") ?: return null
        val positional = ArrayList<ExprAst>()
        val named = LinkedHashMap<String, String>()
        if (cursor.peek().kind != RwcmdTokenKind.RPAREN) {
            while (true) {
                if (cursor.peek().kind == RwcmdTokenKind.IDENT && cursor.peek(1).kind == RwcmdTokenKind.ASSIGN) {
                    val k = cursor.advance()
                    cursor.advance()
                    val v = cursor.parseIdentifierOrString() ?: return null
                    named[k.text] = v
                } else {
                    val arg = parseExpression() ?: return null
                    positional.add(arg)
                }
                if (!cursor.match(RwcmdTokenKind.COMMA)) break
            }
        }
        cursor.expect(RwcmdTokenKind.RPAREN, "expected-rparen", "Expected ')' after '$builtinName' arguments") ?: return null
        return ExprAst.BuiltinCallExpr(builtinName, positional, named, startPos)
    }

    companion object {
        private val COMPARISON_TOKENS = setOf(
            RwcmdTokenKind.LT,
            RwcmdTokenKind.LTE,
            RwcmdTokenKind.GT,
            RwcmdTokenKind.GTE,
        )
    }
}
