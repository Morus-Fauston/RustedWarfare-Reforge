package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.core.content.CoreModCatalog
import com.rustedwarfare.reforge.core.content.ContentSourceIdentity
import org.hjson.JsonValue
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.diagnostics.*

internal data class LocalizedUnitText(
    val titleZh: String? = null,
    val titleEn: String? = null,
    val descriptionZh: String? = null,
    val descriptionEn: String? = null,
) {
    fun titleFor(language: UiLanguage): String? = when (language) {
        UiLanguage.ZH -> titleZh?.takeIf(String::isNotBlank)
        UiLanguage.EN -> titleEn?.takeIf(String::isNotBlank)
    }

    fun fallbackTitle(): String? = titleEn?.takeIf(String::isNotBlank) ?: titleZh?.takeIf(String::isNotBlank)

    fun descriptionFor(language: UiLanguage): String? = when (language) {
        UiLanguage.ZH -> descriptionZh?.takeIf(String::isNotBlank)
        UiLanguage.EN -> descriptionEn?.takeIf(String::isNotBlank)
    }

    fun fallbackDescription(): String? = descriptionEn?.takeIf(String::isNotBlank) ?: descriptionZh?.takeIf(String::isNotBlank)
}

/**
 * Localized display text resolver for resource packs, content packs, and unit definitions (UI Supplement §8.4).
 *
 * Rules:
 * - In Simplified Chinese (`UiLanguage.ZH`), prefers `displayText_zh` / `title_zh` / `name_zh`
 *   and `displayDescription_zh` / `description_zh`, falling back cleanly to original `displayText` / `title` / `name` / `description`.
 * - In English (`UiLanguage.EN`), prefers `displayText_en` / `displayDescription_en` if present, otherwise original.
 * - Supports `ResourcePackMetadata`, Rusted Warfare `mod-info.txt` (`[mod]` INI), optional `pack-i18n.json` / `unit-i18n.json`,
 *   unit INI `[core]` / JSON / Hjson files (`displayText*` & `displayDescription*`), and repository built-in sandbox content packs
 *   without requiring `Engine/core` schema changes.
 */
internal object LocalizedMetadata {
    private val unitPackCache = ConcurrentHashMap<Path, Map<String, LocalizedUnitText>>()
    private data class PackTextOverride(
        val zhName: String,
        val enName: String,
        val zhDescription: String,
        val enDescription: String,
    )

    private val builtInContentPackTexts: Map<String, PackTextOverride> = mapOf(
        CoreModCatalog.CORE_PACK_ID to PackTextOverride(
            zhName = "核心基础内容包",
            enName = "Reforge Core Content Pack",
            zhDescription = "112 单位内置基础玩法包 · 底层必选",
            enDescription = "Built-in 112-unit base gameplay pack · Required",
        ),
        "phase-seven.json" to PackTextOverride(
            zhName = "现行综合试玩包",
            enName = "Phase VII Sandbox Pack",
            zhDescription = "基础玩法内容包 · 底层必选",
            enDescription = "Base gameplay content pack · Required",
        ),
        "phase-six-a.json" to PackTextOverride(
            zhName = "六期 A 综合沙盒包",
            enName = "Phase VI-A Sandbox Pack",
            zhDescription = "六期 A 代表单位验证内容包",
            enDescription = "Phase VI-A representative unit content pack",
        ),
    )

    fun resourcePackName(metadata: ResourcePackMetadata, language: UiLanguage = UiStrings.currentLanguage): String =
        when (language) {
            UiLanguage.ZH -> metadata.displayTextZh?.takeIf(String::isNotBlank) ?: metadata.name
            UiLanguage.EN -> metadata.displayTextEn?.takeIf(String::isNotBlank) ?: metadata.name
        }

    fun resourcePackDescription(metadata: ResourcePackMetadata, language: UiLanguage = UiStrings.currentLanguage): String =
        when (language) {
            UiLanguage.ZH -> metadata.descriptionZh?.takeIf(String::isNotBlank) ?: metadata.description
            UiLanguage.EN -> metadata.descriptionEn?.takeIf(String::isNotBlank) ?: metadata.description
        }

    /**
     * Resolves display text from a generic key-value map (e.g. parsed INI `[mod]` / `[core]` section or JSON map).
     */
    private fun isUnresolvedI18nKey(raw: String): Boolean = raw.startsWith("i:", ignoreCase = true)

    fun resolveTextFromMap(
        fields: Map<String, String?>,
        primaryBaseKeys: List<String> = listOf("displayText", "title", "name"),
        language: UiLanguage = UiStrings.currentLanguage,
    ): String? {
        val normalized = HashMap<String, String>(fields.size)
        for ((k, v) in fields) {
            val trimmed = v?.trim()?.takeIf { it.isNotEmpty() && !isUnresolvedI18nKey(it) } ?: continue
            normalized[k.trim().lowercase()] = trimmed
        }
        val langSuffixes = when (language) {
            UiLanguage.ZH -> listOf("_zh", "_zh_cn")
            UiLanguage.EN -> listOf("_en")
        }
        for (base in primaryBaseKeys) {
            val lowerBase = base.lowercase()
            for (suffix in langSuffixes) {
                normalized[lowerBase + suffix]?.let { return it }
            }
        }
        for (base in primaryBaseKeys) {
            normalized[base.lowercase()]?.let { return it }
        }
        return null
    }

    fun resolveDescriptionFromMap(
        fields: Map<String, String?>,
        language: UiLanguage = UiStrings.currentLanguage,
    ): String? = resolveTextFromMap(fields, listOf("description", "desc"), language)

    /**
     * Resolves localized title & description for a content pack directory (`mod-info.txt` or `pack-i18n.json`),
     * falling back to built-in repository pack translations and finally [fallbackName] / [fallbackDescription].
     */
    fun contentPackName(
        packId: String,
        fallbackName: String,
        packRoot: Path? = null,
        language: UiLanguage = UiStrings.currentLanguage,
    ): String {
        val sidecar = packRoot?.let(::readDirectorySidecarFields)
        if (!sidecar.isNullOrEmpty()) {
            resolveTextFromMap(sidecar, listOf("displayText", "title", "name"), language)?.let { return it }
        }
        builtInContentPackTexts[packId]?.let { builtin ->
            return if (language == UiLanguage.ZH) builtin.zhName else builtin.enName
        }
        return fallbackName
    }

    fun contentPackDescription(
        packId: String,
        fallbackDescription: String = "",
        packRoot: Path? = null,
        language: UiLanguage = UiStrings.currentLanguage,
    ): String {
        val sidecar = packRoot?.let(::readDirectorySidecarFields)
        if (!sidecar.isNullOrEmpty()) {
            resolveDescriptionFromMap(sidecar, language)?.let { return it }
        }
        builtInContentPackTexts[packId]?.let { builtin ->
            return if (language == UiLanguage.ZH) builtin.zhDescription else builtin.enDescription
        }
        return fallbackDescription
    }

    /** Parses Rusted Warfare `mod-info.txt` INI text (`[mod]` section or top-level keys) safely in memory. */
    fun parseModInfoIni(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var currentSection = ""
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                currentSection = line.substring(1, line.length - 1).trim().lowercase()
                continue
            }
            if (currentSection.isNotEmpty() && currentSection != "mod") continue
            val sep = line.indexOf(':').let { colon ->
                val eq = line.indexOf('=')
                when {
                    colon < 0 -> eq
                    eq < 0 -> colon
                    else -> minOf(colon, eq)
                }
            }
            if (sep <= 0) continue
            val key = line.substring(0, sep).trim()
            val value = line.substring(sep + 1).trim().replace("\\n", " ")
            if (key.isNotEmpty() && value.isNotEmpty()) {
                out[key] = value
            }
        }
        return out
    }

    private fun readDirectorySidecarFields(packRoot: Path): Map<String, String> {
        val dir = runCatching {
            val norm = packRoot.toAbsolutePath().normalize()
            if (Files.isRegularFile(norm, NOFOLLOW_LINKS)) norm.parent else norm
        }.getOrNull() ?: return emptyMap()
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return emptyMap()

        val i18nJson = dir.resolve("pack-i18n.json")
        if (Files.isRegularFile(i18nJson, NOFOLLOW_LINKS)) {
            readBoundedUtf8(i18nJson)?.let { jsonText ->
                runCatching {
                    val parsed = JsonValue.readJSON(jsonText)
                    if (parsed.isObject) {
                        val map = LinkedHashMap<String, String>()
                        for (m in parsed.asObject()) {
                            if (m.value.isString) map[m.name] = m.value.asString()
                        }
                        if (map.isNotEmpty()) return map
                    }
                }
            }
        }

        val modInfo = dir.resolve("mod-info.txt")
        if (Files.isRegularFile(modInfo, NOFOLLOW_LINKS)) {
            readBoundedUtf8(modInfo)?.let { iniText ->
                val parsed = parseModInfoIni(iniText)
                if (parsed.isNotEmpty()) return parsed
            }
        }
        return emptyMap()
    }

    private val rwBulletRegex = Regex("""\[\[\s*(.*?)\s*]]""")

    /** Formats Rusted Warfare `[[bullet]]` description markup cleanly into `" · "`-separated prose. */
    fun cleanUnitDescription(raw: String): String {
        val trimmed = raw.trim().replace("\\n", " ")
        if (!trimmed.contains("[[")) return trimmed
        val matches = rwBulletRegex.findAll(trimmed)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (matches.isNotEmpty()) return matches.joinToString(" · ")
        return trimmed.replace("[[", "").replace("]]", "").trim()
    }

    /** Extracts localized unit display titles & descriptions from a generic field map (e.g. unit `[core]` INI or JSON). */
    fun extractUnitLocalization(fields: Map<String, String?>): LocalizedUnitText? {
        val norm = HashMap<String, String>(fields.size)
        for ((k, v) in fields) {
            val clean = v?.trim()?.replace("\\n", " ")?.takeIf { it.isNotEmpty() && !isUnresolvedI18nKey(it) } ?: continue
            norm[k.trim().lowercase()] = clean
        }
        val baseTitle = norm["displaytext"] ?: norm["title"]
        val zhTitle = norm["displaytext_zh"] ?: norm["displaytext_zh_cn"] ?: norm["title_zh"] ?: norm["name_zh"]
        val enTitle = norm["displaytext_en"] ?: norm["title_en"] ?: baseTitle
        val baseDesc = norm["displaydescription"] ?: norm["description"] ?: norm["desc"]
        val zhDesc = (norm["displaydescription_zh"] ?: norm["displaydescription_zh_cn"] ?: norm["description_zh"] ?: norm["desc_zh"])
            ?.let(::cleanUnitDescription)?.takeIf(String::isNotBlank)
        val enDesc = (norm["displaydescription_en"] ?: norm["description_en"] ?: baseDesc)
            ?.let(::cleanUnitDescription)?.takeIf(String::isNotBlank)
        if (zhTitle == null && enTitle == null && zhDesc == null && enDesc == null) return null
        return LocalizedUnitText(
            titleZh = zhTitle,
            titleEn = enTitle,
            descriptionZh = zhDesc,
            descriptionEn = enDesc,
        )
    }

    /** Parses Rusted Warfare unit INI `[core]` fields (`name`, `displayText*`, `displayDescription*`). */
    fun parseUnitCoreIni(text: String): Pair<String, LocalizedUnitText>? {
        val coreFields = LinkedHashMap<String, String?>()
        var currentSection = ""
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                currentSection = line.substring(1, line.length - 1).trim().lowercase()
                continue
            }
            if (currentSection != "core") continue
            val sep = line.indexOf(':').let { colon ->
                val eq = line.indexOf('=')
                when {
                    colon < 0 -> eq
                    eq < 0 -> colon
                    else -> minOf(colon, eq)
                }
            }
            if (sep <= 0) continue
            val key = line.substring(0, sep).trim()
            val value = line.substring(sep + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                coreFields[key] = value
            }
        }
        val unitName = coreFields.entries.firstOrNull { it.key.equals("name", ignoreCase = true) }?.value?.trim()?.takeIf(String::isNotEmpty)
            ?: return null
        val loc = extractUnitLocalization(coreFields) ?: return null
        return unitName to loc
    }

    private fun parseUnitJsonOrHjson(text: String, fallbackFileStem: String? = null): Map<String, LocalizedUnitText> {
        val out = LinkedHashMap<String, LocalizedUnitText>()
        runCatching {
            val root = JsonValue.readHjson(text)
            if (!root.isObject) return emptyMap()
            val obj = root.asObject()
            val unitsMember = obj.get("units")
            if (unitsMember != null && unitsMember.isObject) {
                for (entry in unitsMember.asObject()) {
                    if (!entry.value.isObject) continue
                    val map = LinkedHashMap<String, String?>()
                    for (f in entry.value.asObject()) {
                        if (f.value.isString) map[f.name] = f.value.asString()
                    }
                    extractUnitLocalization(map)?.let { out[entry.name] = it }
                }
            }
            val directFields = LinkedHashMap<String, String?>()
            for (f in obj) {
                if (f.value.isString) directFields[f.name] = f.value.asString()
            }
            val coreObj = obj.get("core")?.takeIf { it.isObject }?.asObject()
            if (coreObj != null) {
                for (f in coreObj) {
                    if (f.value.isString) directFields[f.name] = f.value.asString()
                }
            }
            val unitId = directFields["id"] ?: directFields["name"] ?: fallbackFileStem
            if (!unitId.isNullOrBlank()) {
                extractUnitLocalization(directFields)?.let { out[unitId] = it }
            }
        }
        return out
    }

    private fun mergeUnitText(prev: LocalizedUnitText?, next: LocalizedUnitText): LocalizedUnitText =
        if (prev == null) next else LocalizedUnitText(
            titleZh = next.titleZh ?: prev.titleZh,
            titleEn = next.titleEn ?: prev.titleEn,
            descriptionZh = next.descriptionZh ?: prev.descriptionZh,
            descriptionEn = next.descriptionEn ?: prev.descriptionEn,
        )

    /** Reads localized unit display metadata from content-pack sources and/or pack root directory. */
    fun readUnitTexts(
        sources: List<ContentSourceIdentity> = emptyList(),
        packRoot: Path? = null,
    ): Map<String, LocalizedUnitText> {
        val merged = LinkedHashMap<String, LocalizedUnitText>()
        val candidateDirs = LinkedHashSet<Path>()
        packRoot?.let { runCatching { it.toAbsolutePath().normalize() }.getOrNull() }?.let { norm ->
            val dir = if (Files.isRegularFile(norm, NOFOLLOW_LINKS)) norm.parent else norm
            if (dir != null) candidateDirs.add(dir)
        }
        for (src in sources) {
            val p = runCatching { src.path.toAbsolutePath().normalize() }.getOrNull() ?: continue
            val nameLower = p.fileName?.toString()?.lowercase().orEmpty()
            if (nameLower == "pack.json") p.parent?.let(candidateDirs::add)
            if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) continue
            when {
                nameLower.endsWith(".ini") -> {
                    readBoundedUtf8(p, 128 * 1024)?.let(::parseUnitCoreIni)?.let { (uid, loc) ->
                        merged[uid] = mergeUnitText(merged[uid], loc)
                    }
                }
                (nameLower.endsWith(".json") || nameLower.endsWith(".hjson")) && nameLower != "pack.json" -> {
                    val stem = p.fileName?.toString()?.substringBeforeLast('.')
                    readBoundedUtf8(p, 128 * 1024)?.let { txt ->
                        for ((uid, loc) in parseUnitJsonOrHjson(txt, stem)) {
                            merged[uid] = mergeUnitText(merged[uid], loc)
                        }
                    }
                }
            }
        }
        for (dir in candidateDirs) {
            for ((uid, loc) in readPackDirectoryUnitTexts(dir)) {
                merged[uid] = mergeUnitText(merged[uid], loc)
            }
        }
        return if (merged.isEmpty()) emptyMap() else Collections.unmodifiableMap(merged)
    }

    fun readPackDirectoryUnitTexts(packDir: Path): Map<String, LocalizedUnitText> {
        val norm = runCatching {
            val abs = packDir.toAbsolutePath().normalize()
            if (Files.isRegularFile(abs, NOFOLLOW_LINKS)) abs.parent else abs
        }.getOrNull() ?: return emptyMap()
        if (!Files.isDirectory(norm, NOFOLLOW_LINKS)) return emptyMap()
        unitPackCache[norm]?.let { return it }
        val result = LinkedHashMap<String, LocalizedUnitText>()
        for (sidecarName in listOf("pack-i18n.json", "unit-i18n.json")) {
            val f = norm.resolve(sidecarName)
            if (Files.isRegularFile(f, NOFOLLOW_LINKS)) {
                readBoundedUtf8(f, 256 * 1024)?.let { txt ->
                    for ((uid, loc) in parseUnitJsonOrHjson(txt)) {
                        result[uid] = mergeUnitText(result[uid], loc)
                    }
                }
            }
        }
        val unitsDir = norm.resolve("units")
        if (Files.isDirectory(unitsDir, NOFOLLOW_LINKS)) {
            runCatching {
                Files.walk(unitsDir, 4).use { stream ->
                    stream.forEach { p ->
                        if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) return@forEach
                        val fn = p.fileName?.toString()?.lowercase().orEmpty()
                        when {
                            fn.endsWith(".ini") -> {
                                readBoundedUtf8(p, 128 * 1024)?.let(::parseUnitCoreIni)?.let { (uid, loc) ->
                                    result[uid] = mergeUnitText(result[uid], loc)
                                }
                            }
                            fn.endsWith(".json") || fn.endsWith(".hjson") -> {
                                val stem = p.fileName?.toString()?.substringBeforeLast('.')
                                readBoundedUtf8(p, 128 * 1024)?.let { txt ->
                                    for ((uid, loc) in parseUnitJsonOrHjson(txt, stem)) {
                                        result[uid] = mergeUnitText(result[uid], loc)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val immutable = if (result.isEmpty()) emptyMap() else Collections.unmodifiableMap(result)
        unitPackCache[norm] = immutable
        return immutable
    }

    internal fun clearUnitPackCacheForTest() {
        unitPackCache.clear()
    }

    private fun readBoundedUtf8(file: Path, maxBytes: Int = 64 * 1024): String? = runCatching {
        val bytes = Files.newInputStream(file).use { it.readUpToBytes(maxBytes + 1) }
        if (bytes.size > maxBytes) return null
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    }.recoverCatching { err ->
        if (err is CharacterCodingException) null else null
    }.getOrNull()
}
