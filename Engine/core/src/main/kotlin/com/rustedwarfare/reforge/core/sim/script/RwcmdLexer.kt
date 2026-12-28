package com.rustedwarfare.reforge.core.sim.script

import kotlin.math.roundToLong

internal enum class RwcmdTokenKind {
    IDENT,
    INT,
    FLOAT,
    TIME,
    STRING,
    OBJECT_REF,
    SELECTOR,
    LBRACE,
    RBRACE,
    LPAREN,
    RPAREN,
    LBRACKET,
    RBRACKET,
    COMMA,
    COLON,
    DOT,
    DOLLAR,
    SEMI,
    NEWLINE,
    ASSIGN,
    PLUS_ASSIGN,
    MINUS_ASSIGN,
    PLUS,
    MINUS,
    STAR,
    SLASH,
    PERCENT,
    EQ,
    NEQ,
    LT,
    LTE,
    GT,
    GTE,
    AND,
    OR,
    BANG,
    EOF,
}

internal data class RwcmdToken(
    val kind: RwcmdTokenKind,
    val text: String,
    val pos: ScriptSourcePos,
    val startOffset: Int,
    val endOffset: Int,
    val timeTicks: Long = 0L,
)

/**
 * Pure-Kotlin zero-dependency lexer for `.rwcmd` script files (`ENG-P040-004`).
 *
 * Supports `#` and `//` single-line comments, `{ ... }` blocks, newline or `;` statement
 * terminators, first-class `@[world:]object` tokens, `@e[...]` entity selectors, and
 * deterministic time literals (`10s`, `0.5s`, `150t`) folded at `60 ticks = 1s`.
 */
internal object RwcmdLexer {
    private val SINGLE_CHAR_TOKENS: Map<Char, RwcmdTokenKind> = mapOf(
        '{' to RwcmdTokenKind.LBRACE,
        '}' to RwcmdTokenKind.RBRACE,
        '(' to RwcmdTokenKind.LPAREN,
        ')' to RwcmdTokenKind.RPAREN,
        '[' to RwcmdTokenKind.LBRACKET,
        ']' to RwcmdTokenKind.RBRACKET,
        ',' to RwcmdTokenKind.COMMA,
        ':' to RwcmdTokenKind.COLON,
        '.' to RwcmdTokenKind.DOT,
        '$' to RwcmdTokenKind.DOLLAR,
        ';' to RwcmdTokenKind.SEMI,
        '=' to RwcmdTokenKind.ASSIGN,
        '+' to RwcmdTokenKind.PLUS,
        '-' to RwcmdTokenKind.MINUS,
        '*' to RwcmdTokenKind.STAR,
        '/' to RwcmdTokenKind.SLASH,
        '%' to RwcmdTokenKind.PERCENT,
        '<' to RwcmdTokenKind.LT,
        '>' to RwcmdTokenKind.GT,
        '!' to RwcmdTokenKind.BANG,
    )

    private val TWO_CHAR_TOKENS: Map<String, RwcmdTokenKind> = mapOf(
        "+=" to RwcmdTokenKind.PLUS_ASSIGN,
        "-=" to RwcmdTokenKind.MINUS_ASSIGN,
        "==" to RwcmdTokenKind.EQ,
        "!=" to RwcmdTokenKind.NEQ,
        "<=" to RwcmdTokenKind.LTE,
        ">=" to RwcmdTokenKind.GTE,
        "&&" to RwcmdTokenKind.AND,
        "||" to RwcmdTokenKind.OR,
    )

    private class Scanner(
        private val file: String,
        private val source: String,
    ) {
        val tokens = ArrayList<RwcmdToken>(source.length / 4 + 16)
        val errors = ArrayList<ScriptCompileError>()
        private val n = source.length
        private var i = 0
        private var line = 1
        private var col = 1

        private fun pos() = ScriptSourcePos(file, line, col)

        private fun advance(): Char {
            val c = source[i++]
            if (c == '\n') {
                line++
                col = 1
            } else {
                col++
            }
            return c
        }

        fun scanAll() {
            while (i < n) {
                val c = source[i]
                when {
                    c == ' ' || c == '\t' || c == '\r' -> advance()
                    c == '\n' -> {
                        val p = pos()
                        val start = i
                        advance()
                        tokens.add(RwcmdToken(RwcmdTokenKind.NEWLINE, "\n", p, start, i))
                    }
                    c == '#' && i >= 6 && source.startsWith("color=", i - 6) -> {
                        val start = i
                        val p = pos()
                        advance()
                        while (i < n && source[i].digitToIntOrNull(16) != null) advance()
                        tokens.add(RwcmdToken(RwcmdTokenKind.IDENT, source.substring(start, i), p, start, i))
                    }
                    c == '#' || (c == '/' && i + 1 < n && source[i + 1] == '/') -> skipLineComment()
                    c == '"' -> readString()
                    c == '@' -> readAtToken()
                    c.isDigit() -> readNumberOrTime()
                    isIdentStart(c) -> readIdentifier()
                    else -> readPunctuation()
                }
            }
            tokens.add(RwcmdToken(RwcmdTokenKind.EOF, "", pos(), n, n))
        }

        private fun skipLineComment() {
            while (i < n && source[i] != '\n') advance()
        }

        private fun readString() {
            val p = pos()
            val start = i
            advance() // opening quote
            val sb = StringBuilder()
            var closed = false
            while (i < n) {
                val ch = source[i]
                if (ch == '\n' || ch == '\r') break
                if (ch == '\\') {
                    advance()
                    if (i >= n || source[i] == '\n' || source[i] == '\r') break
                    sb.append(decodeEscape(advance()))
                } else if (ch == '"') {
                    advance()
                    closed = true
                    break
                } else {
                    sb.append(advance())
                }
            }
            if (!closed) {
                errors.add(ScriptCompileError("unterminated-string", "Unterminated string literal", p))
            } else {
                tokens.add(RwcmdToken(RwcmdTokenKind.STRING, sb.toString(), p, start, i))
            }
        }

        private fun readAtToken() {
            val p = pos()
            val start = i
            advance()
            val isSelectorHead = i < n && source[i] == 'e' &&
                (i + 1 >= n || source[i + 1] == '[' || !isObjectBodyChar(source[i + 1]))
            if (isSelectorHead) {
                readSelectorBody(p, start)
                return
            }
            while (i < n && isObjectBodyChar(source[i])) advance()
            val raw = source.substring(start, i)
            if (raw.length <= 1) {
                errors.add(ScriptCompileError("invalid-object-ref", "Expected map object name after '@'", p))
            } else {
                tokens.add(RwcmdToken(RwcmdTokenKind.OBJECT_REF, raw, p, start, i))
            }
        }

        private fun readSelectorBody(p: ScriptSourcePos, start: Int) {
            advance() // 'e'
            if (i >= n || source[i] != '[') {
                tokens.add(RwcmdToken(RwcmdTokenKind.SELECTOR, "@e", p, start, i))
                return
            }
            var depth = 0
            var closed = false
            while (i < n) {
                val ch = source[i]
                if (ch == '\n' || ch == '\r') break
                advance()
                if (ch == '[') depth++
                else if (ch == ']') {
                    depth--
                    if (depth == 0) {
                        closed = true
                        break
                    }
                }
            }
            if (!closed) {
                errors.add(ScriptCompileError("unclosed-selector", "Unclosed @e[...] entity selector", p))
            } else {
                tokens.add(RwcmdToken(RwcmdTokenKind.SELECTOR, source.substring(start, i), p, start, i))
            }
        }

        private fun readNumberOrTime() {
            val p = pos()
            val start = i
            while (i < n && source[i].isDigit()) advance()
            var isFloat = false
            if (i + 1 < n && source[i] == '.' && source[i + 1].isDigit()) {
                isFloat = true
                advance()
                while (i < n && source[i].isDigit()) advance()
            }
            val hasTimeSuffix = i < n && (source[i] == 's' || source[i] == 't') &&
                (i + 1 >= n || !isIdentContinue(source[i + 1]))
            if (hasTimeSuffix) {
                val suffix = advance()
                val numText = source.substring(start, i - 1)
                val rawText = source.substring(start, i)
                val ticks = foldTimeLiteral(numText, suffix, isFloat)
                if (ticks == null || ticks <= 0L) {
                    errors.add(ScriptCompileError("invalid-time-literal", "Invalid time literal '$rawText'", p))
                } else {
                    tokens.add(RwcmdToken(RwcmdTokenKind.TIME, rawText, p, start, i, timeTicks = ticks))
                }
            } else {
                val raw = source.substring(start, i)
                val kind = if (isFloat) RwcmdTokenKind.FLOAT else RwcmdTokenKind.INT
                tokens.add(RwcmdToken(kind, raw, p, start, i))
            }
        }

        private fun readIdentifier() {
            val p = pos()
            val start = i
            while (i < n && isIdentContinue(source[i])) advance()
            tokens.add(RwcmdToken(RwcmdTokenKind.IDENT, source.substring(start, i), p, start, i))
        }

        private fun readPunctuation() {
            val p = pos()
            val start = i
            if (i + 1 < n) {
                val pair = source.substring(i, i + 2)
                val twoKind = TWO_CHAR_TOKENS[pair]
                if (twoKind != null) {
                    advance()
                    advance()
                    tokens.add(RwcmdToken(twoKind, pair, p, start, i))
                    return
                }
            }
            val c = advance()
            val single = SINGLE_CHAR_TOKENS[c]
            if (single != null) {
                tokens.add(RwcmdToken(single, c.toString(), p, start, i))
            } else {
                errors.add(ScriptCompileError("unexpected-character", "Unexpected character '$c'", p))
            }
        }
    }

    fun tokenize(file: String, source: String): Pair<List<RwcmdToken>, List<ScriptCompileError>> {
        val scanner = Scanner(file, source)
        scanner.scanAll()
        return scanner.tokens to scanner.errors
    }

    internal fun foldTimeLiteral(numText: String, suffix: Char, isFloat: Boolean): Long? = when (suffix) {
        't' -> if (isFloat) null else numText.toLongOrNull()?.takeIf { it > 0L }
        's' -> {
            val secs = numText.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return null
            val ticksDouble = secs * SCRIPT_TICKS_PER_SECOND.toDouble()
            if (!ticksDouble.isFinite() || ticksDouble > Long.MAX_VALUE / 2) return null
            ticksDouble.roundToLong().coerceAtLeast(1L)
        }
        else -> null
    }

    private fun decodeEscape(esc: Char): Char = when (esc) {
        'n' -> '\n'
        't' -> '\t'
        '\\' -> '\\'
        '"' -> '"'
        else -> esc
    }

    private fun isIdentStart(c: Char): Boolean = c.isLetter() || c == '_'
    private fun isIdentContinue(c: Char): Boolean = c.isLetterOrDigit() || c == '_'
    private fun isObjectBodyChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '-' || c == ':'
}
