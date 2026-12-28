package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.ContentErrorCode
import com.rustedwarfare.reforge.core.content.ContentReadException
import com.rustedwarfare.reforge.core.content.reject
import java.nio.file.Path

/**
 * Deterministic sandboxed `${...}` arithmetic & section-property evaluator for ADR-007
 * INI/JSON/Hjson shared unit definitions (e.g. `${core.fogOfWarSightRange * 20 - 40}`).
 */
internal object IniExpressionEvaluator {
    private const val MAX_EVAL_DEPTH = 16

    fun expandAll(
        path: Path,
        target: MutableMap<String, MutableMap<String, String>>,
        origins: Map<Pair<String, String>, UnitSourceReader.Origin>,
        parentsOnly: Boolean = false,
        defer: ((ContentReadException) -> Unit)? = null,
    ) {
        var hasExpression = false
        outer@ for (sectionMap in target.values) {
            for (value in sectionMap.values) {
                if (value.contains("\${")) {
                    hasExpression = true
                    break@outer
                }
            }
        }
        if (!hasExpression) return

        val resolving = linkedSetOf<Pair<String, String>>()
        val resolved = mutableMapOf<Pair<String, String>, String>()

        fun fail(
            section: String,
            key: String,
            ref: String?,
            reason: String,
            code: ContentErrorCode = ContentErrorCode.MALFORMED_SYNTAX,
        ): Nothing {
            val origin = origins[section to key] ?: UnitSourceReader.Origin(path, section, key)
            try {
                reject(code, origin.path, origin.section, origin.field, ref, reason)
            } catch (e: ContentReadException) {
                throw ContentReadException(origin.locate(e.error, "[$section].$key"))
            }
        }

        fun expandText(section: String, key: String, raw: String, depth: Int): String {
            if (!raw.contains("\${")) return raw
            val sb = StringBuilder(raw.length)
            var idx = 0
            while (idx < raw.length) {
                val start = raw.indexOf("\${", idx)
                if (start < 0) {
                    sb.append(raw, idx, raw.length)
                    break
                }
                sb.append(raw, idx, start)
                val end = findClosingBrace(raw, start + 2)
                if (end < 0) fail(section, key, raw, "Unclosed \${...} expression")
                val inner = raw.substring(start + 2, end).trim()
                if (inner.isEmpty()) fail(section, key, raw, "Empty \${...} expression")

                fun resolveField(refSection: String, refKey: String, nextDepth: Int): String {
                    val pair = refSection to refKey
                    resolved[pair]?.let { return it }
                    val refRaw = target[refSection]?.get(refKey)
                        ?: fail(section, key, "$refSection.$refKey", "Unknown property reference '$refSection.$refKey'", ContentErrorCode.BAD_REFERENCE)
                    if (nextDepth > MAX_EVAL_DEPTH || !resolving.add(pair)) {
                        fail(section, key, refRaw, "Cyclic or overly deep \${...} expression reference", ContentErrorCode.BAD_REFERENCE)
                    }
                    val evaluated = try {
                        expandText(refSection, refKey, refRaw, nextDepth)
                    } finally {
                        resolving.remove(pair)
                    }
                    resolved[pair] = evaluated
                    target.getValue(refSection)[refKey] = evaluated
                    return evaluated
                }

                fun binding(name: String): Pair<String, String> {
                    val native = ContentPackReadSession.current()?.nativeMod == true
                    if ('.' in name) {
                        val source = name.substringBefore('.')
                        return (if (native && source == "section") section else source) to name.substringAfter('.')
                    }
                    val symbol = "@define $name"
                    if (target[section]?.containsKey(symbol) == true) return section to symbol
                    if (native && target["@globals"]?.containsKey(symbol) == true) return "@globals" to symbol
                    return section to name
                }
                if (inner.matches(Regex("[a-zA-Z_][a-zA-Z_0-9]*(?:[.][a-zA-Z_][a-zA-Z_0-9]*)?"))) {
                    val (source, field) = binding(inner)
                    val ref = resolveField(source, field, depth + 1)
                    if (sb.length + ref.length > 65536) fail(section, key, inner, "Expanded value too long")
                    sb.append(ref)
                    idx = end + 1
                    continue
                }
                val parser = ArithmeticParser(
                    expr = inner,
                    saturated = {
                        val session = ContentPackReadSession.current()
                        if (session?.nativeMod != true) fail(section, key, inner, "Division by zero in expression '$inner'")
                        val origin = origins[section to key] ?: UnitSourceReader.Origin(path, section, key)
                        session.degrade(origin.path, origin.section ?: section, origin.field, 1, SATURATION_NOTE)
                    },
                    onError = { msg -> fail(section, key, inner, msg) },
                    onResolveRef = { refToken ->
                        if (refToken.count { it == '.' } > 1) fail(section, key, refToken, "Invalid property reference '$refToken'")
                        val (refSection, refKey) = binding(refToken)
                        if (target[refSection]?.containsKey(refKey) != true) {
                            fail(section, key, refToken, "Unknown property reference '$refToken'", ContentErrorCode.BAD_REFERENCE)
                        }
                        val refText = resolveField(refSection, refKey, depth + 1).trim()
                        val number = refText.toDoubleOrNull()
                        if (number == null || !number.isFinite()) {
                            fail(section, key, refText, "Property '$refToken' did not evaluate to a finite number")
                        }
                        number
                    },
                )
                val value = parser.parseAll()
                if (!value.isFinite()) fail(section, key, inner, "Expression evaluated to non-finite value")
                sb.append(formatNumber(value))
                idx = end + 1
            }
            return sb.toString()
        }

        val fieldKeys = target.entries.flatMap { (sec, map) -> map.keys.map { sec to it } }
        for ((sec, key) in fieldKeys) {
            if (parentsOnly && key != "@copyFromSection") continue
            if (ContentPackReadSession.current()?.nativeMod == true && (sec.startsWith("template_") ||
                    sec == "@globals" || key.startsWith("@define ") || key.startsWith("descriptionAdd") ||
                    key == "textAddUnitName")) continue
            val raw = target[sec]?.get(key) ?: continue
            if (raw.contains("\${") && (sec to key) !in resolved) {
                resolving.clear()
                resolving.add(sec to key)
                try {
                    val value = expandText(sec, key, raw, 0)
                    resolved[sec to key] = value
                    target.getValue(sec)[key] = value
                } catch (failure: ContentReadException) {
                    if (defer == null) throw failure
                    defer(failure)
                } finally {
                    resolving.clear()
                }
            }
        }
    }

    private fun findClosingBrace(text: String, fromIndex: Int): Int {
        var i = fromIndex
        while (i < text.length) {
            if (text[i] == '}') return i
            i++
        }
        return -1
    }

    private fun formatNumber(value: Double): String {
        val rounded = value.toLong()
        return if (value == rounded.toDouble() && value in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble()) {
            rounded.toString()
        } else {
            value.toString()
        }
    }

    private class ArithmeticParser(
        private val expr: String,
        private val saturated: () -> Unit,
        private val onError: (String) -> Nothing,
        private val onResolveRef: (String) -> Double,
    ) {
        private var pos = 0

        fun parseAll(): Double {
            val value = parseExpression()
            skipWhitespace()
            if (pos < expr.length) {
                onError("Unexpected token '${expr[pos]}' in expression '$expr'")
            }
            return value
        }

        private fun parseExpression(): Double {
            var left = parseTerm()
            while (true) {
                skipWhitespace()
                if (pos >= expr.length) break
                val op = expr[pos]
                if (op == '+' || op == '-') {
                    pos++
                    val right = parseTerm()
                    left = if (op == '+') left + right else left - right
                    if (!left.isFinite()) onError("Non-finite arithmetic result")
                } else {
                    break
                }
            }
            return left
        }

        private fun parseTerm(): Double {
            var left = parseUnary()
            while (true) {
                skipWhitespace()
                if (pos >= expr.length) break
                val op = expr[pos]
                if (op == '*' || op == '/' || op == '%') {
                    pos++
                    val right = parseUnary()
                    left = when (op) {
                        '*' -> left * right
                        '/' -> {
                            if (right != 0.0) left / right else {
                                if (!left.isFinite() || left == 0.0) onError("Indeterminate quotient in '$expr'")
                                saturated()
                                iniQuotient(left, right)
                            }
                        }
                        else -> {
                            if (right == 0.0) onError("Modulo by zero in expression '$expr'")
                            left % right
                        }
                    }
                    if (!left.isFinite()) onError("Non-finite arithmetic result")
                } else {
                    break
                }
            }
            return left
        }

        private fun parseUnary(): Double {
            skipWhitespace()
            if (pos < expr.length) {
                if (expr[pos] == '+') {
                    pos++
                    return parseUnary()
                }
                if (expr[pos] == '-') {
                    pos++
                    return -parseUnary()
                }
            }
            return parsePrimary()
        }

        private fun parsePrimary(): Double {
            skipWhitespace()
            if (pos >= expr.length) onError("Unexpected end of expression '$expr'")
            if (expr[pos] == '(') {
                pos++
                val value = parseExpression()
                skipWhitespace()
                if (pos >= expr.length || expr[pos] != ')') {
                    onError("Expected ')' in expression '$expr'")
                }
                pos++
                return value
            }
            val start = pos
            val first = expr[pos]
            if (first.isDigit() || first == '.') {
                while (pos < expr.length && (expr[pos].isDigit() || expr[pos] == '.')) pos++
                if (pos < expr.length && (expr[pos] == 'e' || expr[pos] == 'E')) {
                    pos++
                    if (pos < expr.length && (expr[pos] == '+' || expr[pos] == '-')) pos++
                    while (pos < expr.length && expr[pos].isDigit()) pos++
                }
                val token = expr.substring(start, pos)
                val num = token.toDoubleOrNull()
                if (num == null || !num.isFinite()) onError("Malformed numeric literal '$token' in expression '$expr'")
                return num
            }
            if (first.isLetter() || first == '_') {
                while (pos < expr.length && (expr[pos].isLetterOrDigit() || expr[pos] == '_' || expr[pos] == '.')) {
                    pos++
                }
                val token = expr.substring(start, pos)
                skipWhitespace()
                if (ContentPackReadSession.current()?.nativeMod == true && pos < expr.length && expr[pos] == '(') {
                    val value = parsePrimary()
                    if (!value.isFinite()) onError("Non-finite function argument")
                    return when (token) {
                        "int" -> value.toInt().toDouble()
                        "sin" -> StrictMath.sin(StrictMath.toRadians(value))
                        "cos" -> StrictMath.cos(StrictMath.toRadians(value))
                        "sqrt" -> StrictMath.sqrt(value)
                        else -> onError("Unknown function $token")
                    }
                }
                return onResolveRef(token)
            }
            onError("Unexpected character '${expr[pos]}' in expression '$expr'")
        }

        private fun skipWhitespace() {
            while (pos < expr.length && expr[pos].isWhitespace()) pos++
        }
    }
}

internal const val MAX_FINITE_INI_VALUE = 1.0e9
internal const val SATURATION_NOTE = "Nonzero division by zero saturates at +/-1000000000"

internal class IndeterminateQuotient : IllegalArgumentException("Indeterminate quotient 0/0")

internal fun iniQuotient(a: Double, b: Double): Double {
    require(a.isFinite() && b.isFinite())
    if (b != 0.0) return (a / b).also { require(it.isFinite()) }
    if (a == 0.0) throw IndeterminateQuotient()
    return if (a < 0) -MAX_FINITE_INI_VALUE else MAX_FINITE_INI_VALUE
}
