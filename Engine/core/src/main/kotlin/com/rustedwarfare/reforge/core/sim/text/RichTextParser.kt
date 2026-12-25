package com.rustedwarfare.reforge.core.sim.text

/**
 * Immutable styled text segment produced by [RichTextParser] (`ENG-P040-003`).
 *
 * Pre-segmented before variable substitution so runtime values (player names, `{state.*}`) can
 * never inject tags, swallow characters, or bleed styling across messages.
 */
data class StyledTextSpan(
    val text: String,
    val colorRgb: Int? = null,
    val bold: Boolean = false,
    val italic: Boolean = false,
)

/** Compile-time or strict-validation diagnostic for bracket rich-text tags. */
data class RichTextParseError(
    val code: String,
    val offset: Int,
    val message: String,
)

/** Result of parsing bracket rich-text markup. */
sealed interface RichTextParseResult {
    data class Ok(val spans: List<StyledTextSpan>) : RichTextParseResult
    data class Error(val error: RichTextParseError) : RichTextParseResult
}

/**
 * Lightweight, injection-safe bracket rich-text parser (`ENG-P040-003`).
 *
 * Supported tags (case-insensitive):
 * - Preset semantic colors: `[red]`, `[green]`, `[gold]`, `[cyan]`, `[gray]`, `[white]`
 * - Hex RGB color: `[#RRGGBB]`
 * - Bold & geometric italic: `[b]`, `[i]`
 * - Style reset: `[r]` or `[/]`
 * - Literal `[` escape: `[[`
 *
 * Styles ALWAYS reset at the end of each parsed string. Dynamic `{placeholder}` values are
 * substituted ONLY AFTER tag parsing directly as literal span text (never re-parsed).
 */
object RichTextParser {
    val PRESET_COLORS: Map<String, Int> = linkedMapOf(
        "red" to 0xE85A5A,
        "green" to 0x5CE08A,
        "gold" to 0xF2B84B,
        "cyan" to 0x4DD2E8,
        "gray" to 0x9BA6B2,
        "white" to 0xF5F7FA,
    )

    /** Resolves a color specification (`#RRGGBB` or preset name) to packed 24-bit RGB, or null. */
    fun parseColorSpec(spec: String?): Int? {
        if (spec.isNullOrBlank()) return null
        val norm = spec.trim().lowercase()
        PRESET_COLORS[norm]?.let { return it }
        if (norm.length == 7 && norm[0] == '#') {
            return parseHexRgb6(norm, 1)
        }
        return null
    }

    /**
     * Parses [input] into immutable [StyledTextSpan] segments.
     *
     * When [strict] is `true`, unknown tags, invalid hex colors, or unclosed `[` fail with
     * [RichTextParseResult.Error] pinpointing the exact character offset (used by `.rwcmd` compile).
     * When [strict] is `false`, unrecognized or unclosed `[` sequences degrade cleanly to literal text.
     */
    fun parse(input: String, strict: Boolean = false): RichTextParseResult {
        if (input.isEmpty()) return RichTextParseResult.Ok(emptyList())
        val spans = ArrayList<StyledTextSpan>(4)
        val buf = StringBuilder(input.length)
        var curColor: Int? = null
        var curBold = false
        var curItalic = false

        fun flush() {
            if (buf.isNotEmpty()) {
                spans.add(StyledTextSpan(buf.toString(), curColor, curBold, curItalic))
                buf.setLength(0)
            }
        }

        var i = 0
        val len = input.length
        while (i < len) {
            val ch = input[i]
            if (ch != '[') {
                buf.append(ch)
                i++
                continue
            }
            if (i + 1 < len && input[i + 1] == '[') {
                buf.append('[')
                i += 2
                continue
            }
            val closeIdx = input.indexOf(']', i + 1)
            if (closeIdx < 0) {
                if (strict) {
                    return RichTextParseResult.Error(
                        RichTextParseError("unclosed-tag", i, "Unclosed rich-text tag '[' at offset $i"),
                    )
                }
                buf.append(input, i, len)
                break
            }
            // Reject nested '[' inside tag brackets (e.g. "[foo[red]")
            val nestedOpen = input.indexOf('[', i + 1)
            if (nestedOpen in (i + 1) until closeIdx) {
                if (strict) {
                    return RichTextParseResult.Error(
                        RichTextParseError("unclosed-tag", i, "Unclosed rich-text tag '[' at offset $i"),
                    )
                }
                buf.append(input, i, nestedOpen)
                i = nestedOpen
                continue
            }

            val rawTag = input.substring(i + 1, closeIdx)
            val tag = rawTag.trim().lowercase()
            when {
                tag == "r" || tag == "/" -> {
                    flush()
                    curColor = null
                    curBold = false
                    curItalic = false
                    i = closeIdx + 1
                }
                tag == "b" -> {
                    flush()
                    curBold = true
                    i = closeIdx + 1
                }
                tag == "i" -> {
                    flush()
                    curItalic = true
                    i = closeIdx + 1
                }
                tag in PRESET_COLORS -> {
                    flush()
                    curColor = PRESET_COLORS.getValue(tag)
                    i = closeIdx + 1
                }
                tag.startsWith('#') -> {
                    val rgb = if (tag.length == 7) parseHexRgb6(tag, 1) else null
                    if (rgb != null) {
                        flush()
                        curColor = rgb
                        i = closeIdx + 1
                    } else if (strict) {
                        return RichTextParseResult.Error(
                            RichTextParseError("invalid-hex-color", i, "Invalid hex color tag '[$rawTag]' at offset $i"),
                        )
                    } else {
                        buf.append(input, i, closeIdx + 1)
                        i = closeIdx + 1
                    }
                }
                else -> {
                    if (strict) {
                        return RichTextParseResult.Error(
                            RichTextParseError("unknown-tag", i, "Unknown rich-text tag '[$rawTag]' at offset $i"),
                        )
                    }
                    buf.append(input, i, closeIdx + 1)
                    i = closeIdx + 1
                }
            }
        }
        flush()
        return RichTextParseResult.Ok(spans)
    }

    /** Convenience tolerant parse always returning immutable spans. */
    fun parseLenient(input: String): List<StyledTextSpan> =
        (parse(input, strict = false) as RichTextParseResult.Ok).spans

    /**
     * Parses [template] tags FIRST into [StyledTextSpan]s, and ONLY THEN substitutes `{key}`
     * placeholders with [resolver] values directly as literal text inside the active span.
     *
     * Any `[red]`, `[b]`, `[[`, or unclosed `[` inside resolved variable values is rendered
     * 100% verbatim without modifying style or swallowing characters.
     */
    fun parseTemplateWithVariables(
        template: String,
        resolver: (String) -> String?,
        strict: Boolean = false,
    ): RichTextParseResult {
        return when (val parsed = parse(template, strict = strict)) {
            is RichTextParseResult.Error -> parsed
            is RichTextParseResult.Ok -> RichTextParseResult.Ok(substitutePlaceholders(parsed.spans, resolver))
        }
    }

    /**
     * Substitutes `{placeholder}` occurrences inside pre-parsed [spans] with literal text from
     * [resolver] (never re-parsing tags).
     */
    fun substitutePlaceholders(
        spans: List<StyledTextSpan>,
        resolver: (String) -> String?,
    ): List<StyledTextSpan> {
        if (spans.isEmpty()) return emptyList()
        var anyChanged = false
        val out = ArrayList<StyledTextSpan>(spans.size)
        for (span in spans) {
            val txt = span.text
            if ('{' !in txt) {
                out.add(span)
                continue
            }
            val sb = StringBuilder(txt.length + 16)
            var i = 0
            val n = txt.length
            var changed = false
            while (i < n) {
                val c = txt[i]
                if (c == '{') {
                    val end = txt.indexOf('}', i + 1)
                    if (end > i + 1) {
                        val key = txt.substring(i + 1, end)
                        val replacement = resolver(key)
                        if (replacement != null) {
                            sb.append(replacement)
                            changed = true
                            i = end + 1
                            continue
                        }
                    }
                }
                sb.append(c)
                i++
            }
            if (changed) {
                anyChanged = true
                out.add(span.copy(text = sb.toString()))
            } else {
                out.add(span)
            }
        }
        return if (anyChanged) out else spans
    }

    /** Joins plain visible text of [spans] without tag markup. */
    fun plainTextOf(spans: List<StyledTextSpan>): String {
        if (spans.isEmpty()) return ""
        if (spans.size == 1) return spans[0].text
        val sb = StringBuilder()
        for (s in spans) sb.append(s.text)
        return sb.toString()
    }

    /** Extracts double-quoted string literals from `.rwcmd` source text for static glyph prewarming. */
    fun extractRwcmdStringLiterals(source: String): List<String> {
        if (source.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            // Skip single-line comments `# ...` or `// ...`
            if (c == '#' || (c == '/' && i + 1 < n && source[i + 1] == '/')) {
                val nl = source.indexOf('\n', i)
                i = if (nl < 0) n else nl + 1
                continue
            }
            if (c == '"') {
                val sb = StringBuilder()
                i++
                while (i < n) {
                    val ch = source[i]
                    if (ch == '\\' && i + 1 < n) {
                        val next = source[i + 1]
                        when (next) {
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            else -> sb.append(next)
                        }
                        i += 2
                        continue
                    }
                    if (ch == '"') {
                        i++
                        break
                    }
                    sb.append(ch)
                    i++
                }
                if (sb.isNotEmpty()) out.add(sb.toString())
                continue
            }
            i++
        }
        return out
    }

    /** Collects all unique non-ASCII, non-control characters across [texts] in deterministic encounter order. */
    fun collectUniqueNonAsciiChars(texts: Sequence<String>): String {
        val seen = LinkedHashSet<Char>()
        for (text in texts) {
            for (ch in text) {
                if (ch.code >= 0x80 && !ch.isISOControl()) {
                    seen.add(ch)
                }
            }
        }
        if (seen.isEmpty()) return ""
        val arr = CharArray(seen.size)
        var idx = 0
        for (ch in seen) arr[idx++] = ch
        return String(arr)
    }

    private fun parseHexRgb6(str: String, start: Int): Int? {
        var rgb = 0
        for (k in 0 until 6) {
            val d = hexDigit(str[start + k])
            if (d < 0) return null
            rgb = (rgb shl 4) or d
        }
        return rgb
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
