package com.rustedwarfare.reforge.client.assets

import com.rustedwarfare.reforge.client.readUpToBytes
import org.hjson.JsonValue
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Collections

internal class ExternalLanguagePack(
    val code: String,
    val name: String,
    val base: UiLanguage,
    val translations: Map<String, String>,
    val font: Path?,
)

/** Read only flat UTF-8 dictionaries and sibling fonts from the application's private lang directory. */
internal object ExternalLanguagePackLoader {
    private const val JSON_LIMIT = 512 * 1024
    private const val FONT_LIMIT = 16 * 1024 * 1024
    private val locale = Regex("[A-Za-z][A-Za-z0-9_-]{0,31}")
    private val filename = Regex("""[\p{L}\p{N}_-][\p{L}\p{N} _.-]{0,119}\.(ttf|otf)""", RegexOption.IGNORE_CASE)

    fun discover(root: Path): Map<String, ExternalLanguagePack> {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return emptyMap()
        val packs = sortedMapOf<String, ExternalLanguagePack>()
        runCatching {
            Files.newDirectoryStream(root, "*.json").use { paths ->
                for (file in paths.sortedBy { it.fileName.toString() }) {
                    val code = file.fileName.toString().removeSuffix(".json")
                    if (!locale.matches(code) || code.lowercase() in setOf("zh", "en")) continue
                    val pack = runCatching { load(file, code) }.getOrNull() ?: continue
                    packs[code] = pack
                }
            }
        }
        return Collections.unmodifiableMap(packs)
    }

    private fun checkFile(file: Path, limit: Int) {
        require(Files.isDirectory(file.parent, NOFOLLOW_LINKS) && Files.isRegularFile(file, NOFOLLOW_LINKS))
        require(file.toRealPath().parent == file.parent.toRealPath() && Files.size(file) in 1L..limit.toLong())
    }

    private fun bytes(file: Path, limit: Int): ByteArray {
        checkFile(file, limit)
        return Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readUpToBytes(limit + 1) }
            .also { require(it.size in 1..limit) }
    }

    fun fontBytes(file: Path): ByteArray = bytes(file, FONT_LIMIT)

    private fun load(file: Path, code: String): ExternalLanguagePack {
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes(file, JSON_LIMIT))).toString()
        // Limit nesting before the recursive JSON reader sees untrusted data.
        var quoted = false
        var escaped = false
        var depth = 0
        for (ch in text) {
            when {
                escaped -> escaped = false
                quoted && ch == '\\' -> escaped = true
                ch == '"' -> quoted = !quoted
                !quoted && ch == '{' -> require(++depth <= 2)
                !quoted && ch == '}' -> require(--depth >= 0)
                !quoted && ch == '[' -> error("Arrays are not language dictionaries")
            }
        }
        val obj = JsonValue.readJSON(text.removePrefix("\uFEFF")).asObject()
        val entries = linkedMapOf<String, String>()
        fun put(key: String, value: JsonValue) {
            require(key.isNotBlank() && key.length <= 160 && key !in entries)
            val translation = value.asString()
            require(translation.isNotBlank() && translation.length <= 4096)
            entries[key] = translation
        }
        val seen = mutableSetOf<String>()
        for (member in obj) {
            require(seen.add(member.name))
            when (member.name) {
                "name", "base", "font" -> require(member.value.isString)
                "translations" -> for (item in member.value.asObject()) put(item.name, item.value)
                else -> put(member.name, member.value)
            }
        }
        require(entries.isNotEmpty() && entries.values.flatMapTo(hashSetOf()) { it.toList() }.size <= 4096)
        val name = obj.get("name")?.asString()?.trim() ?: code
        require(name.isNotEmpty() && name.length <= 48 && name.none { it.isISOControl() })
        val base = when (obj.get("base")?.asString()) {
            "zh" -> UiLanguage.ZH
            "en", null -> UiLanguage.EN
            else -> error("Invalid language base")
        }
        val font = obj.get("font")?.asString()?.let {
            require(filename.matches(it) && ".." !in it)
            file.resolveSibling(it).also { path -> checkFile(path, FONT_LIMIT) }
        }
        return ExternalLanguagePack(code, name, base, Collections.unmodifiableMap(entries), font)
    }
}
