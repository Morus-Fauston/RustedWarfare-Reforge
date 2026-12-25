package com.rustedwarfare.reforge.core.sim.text

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectPropValue
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.primitives.AudienceSpec

/** Visibility policy for World Text Display entries (`ENG-P040-003`). */
enum class WorldTextVisibility(val wireName: String) {
    /** Visible only when anchor tile is currently visible or in explored terrain memory (and playable). */
    FOG("fog"),

    /** Always visible inside active playable zones regardless of fog of war. */
    ALWAYS("always"),
    ;

    companion object {
        fun fromWireName(raw: String): WorldTextVisibility? =
            entries.firstOrNull { it.wireName.equals(raw.trim(), ignoreCase = true) }
    }
}

/** Semantic screen anchor slots for Screen / HUD Text Display (`ENG-P040-003`). */
enum class ScreenTextAnchor(val wireName: String) {
    TOP_CENTER("top_center"),
    TOP_LEFT("top_left"),
    TOP_RIGHT("top_right"),
    CENTER("center"),
    BOTTOM_CENTER("bottom_center"),
    ;

    companion object {
        fun fromWireName(raw: String): ScreenTextAnchor? =
            entries.firstOrNull { it.wireName.equals(raw.trim(), ignoreCase = true) }
    }
}

/** Authoritative world-space text entry stored per sub-world. */
data class WorldTextEntry(
    val id: String,
    val position: Position,
    val rawText: String,
    val spans: List<StyledTextSpan>,
    val visibility: WorldTextVisibility = WorldTextVisibility.FOG,
    val colorRgb: Int? = null,
    val scale: Double = 1.0,
    val offsetY: Double = 0.0,
)

/** Authoritative screen-space text entry stored globally on StepState. */
data class ScreenTextEntry(
    val id: String,
    val anchor: ScreenTextAnchor,
    val rawText: String,
    val spans: List<StyledTextSpan>,
    val audience: AudienceSpec = AudienceSpec.All,
    val colorRgb: Int? = null,
    val priority: Int = 0,
)

/** Shared quota and bounds constants per Phase 13 spec §5 (`ENG-P040-003`). */
object TextDisplayLimits {
    const val MAX_WORLD_TEXTS_PER_SUBWORLD: Int = 256
    const val MAX_SCREEN_TEXTS_GLOBAL: Int = 32
    const val MAX_SCREEN_TEXTS_PER_ANCHOR: Int = 8
    const val MAX_TEXT_CHARS: Int = 512
    const val MAX_TEXT_LINES: Int = 8
    const val MIN_WORLD_SCALE: Double = 0.25
    const val MAX_WORLD_SCALE: Double = 4.0

    fun validateTextBody(raw: String): String? {
        if (raw.length > MAX_TEXT_CHARS) return "text-too-long"
        var lines = 1
        for (i in raw.indices) {
            if (raw[i] == '\n') {
                lines++
                if (lines > MAX_TEXT_LINES) return "text-too-many-lines"
            }
        }
        return null
    }
}

/**
 * Per-sub-world rollback-safe World Text Display table using an immutable [EMPTY] singleton on
 * maps without world texts so standard skirmishes incur zero steady-state allocation (`ENG-P040-003`).
 */
internal class SubWorldTextDisplayTable(
    private val readOnlySingleton: Boolean = false,
) {
    var revision: Long = 0L
        private set
    private val entries = LinkedHashMap<String, WorldTextEntry>()
    private var clearedStaticIds: HashSet<String>? = null
    private var clearedAllStatic: Boolean = false

    val size: Int get() = entries.size
    fun isEmpty(): Boolean = entries.isEmpty() && clearedStaticIds == null && !clearedAllStatic
    fun values(): Collection<WorldTextEntry> = entries.values
    operator fun get(id: String): WorldTextEntry? = entries[id]

    /**
     * Merges static `kind = "text"` objects from [map] with dynamic overrides and tombstones,
     * keeping untouched maps on the zero-allocation [EMPTY] singleton (`ENG-P040-003`).
     */
    fun effectiveEntries(map: MapDefinition): List<WorldTextEntry> {
        val staticList = staticEntriesFromMap(map)
        if (staticList.isEmpty() && entries.isEmpty()) return emptyList()
        val out = ArrayList<WorldTextEntry>(staticList.size + entries.size)
        if (!clearedAllStatic) {
            val cleared = clearedStaticIds
            for (s in staticList) {
                if (cleared != null && s.id in cleared) continue
                if (s.id in entries) continue
                out.add(s)
            }
        }
        for (d in entries.values) {
            out.add(d)
        }
        return out
    }

    fun put(entry: WorldTextEntry, map: MapDefinition? = null): String? {
        check(!readOnlySingleton) { "Cannot mutate EMPTY SubWorldTextDisplayTable" }
        TextDisplayLimits.validateTextBody(entry.rawText)?.let { return it }
        val activeCount = if (map != null) effectiveEntries(map).size else entries.size
        val alreadyPresent = entry.id in entries ||
            (map != null && !clearedAllStatic && clearedStaticIds?.contains(entry.id) != true &&
                staticEntriesFromMap(map).any { it.id == entry.id })
        if (!alreadyPresent && activeCount >= TextDisplayLimits.MAX_WORLD_TEXTS_PER_SUBWORLD) {
            return "world-text-limit"
        }
        clearedStaticIds?.remove(entry.id)
        entries[entry.id] = entry
        revision++
        return null
    }

    fun clear(idOrWildcard: String, map: MapDefinition? = null): Int {
        check(!readOnlySingleton) { "Cannot mutate EMPTY SubWorldTextDisplayTable" }
        if (idOrWildcard == "*") {
            val prev = if (map != null) effectiveEntries(map).size else entries.size
            val hadChanges = prev > 0 || !clearedAllStatic
            entries.clear()
            clearedStaticIds = null
            clearedAllStatic = true
            if (hadChanges) revision++
            return prev
        }
        var removed = if (entries.remove(idOrWildcard) != null) 1 else 0
        if (!clearedAllStatic) {
            val hasStatic = map == null || staticEntriesFromMap(map).any { it.id == idOrWildcard }
            if (hasStatic) {
                val set = clearedStaticIds ?: HashSet<String>().also { clearedStaticIds = it }
                if (set.add(idOrWildcard) && removed == 0) removed = 1
            }
        }
        if (removed > 0) revision++
        return removed
    }

    fun exportCheckpoint(
        builder: (revision: Long, clearedAllStatic: Boolean, clearedStaticIds: List<String>, entries: List<WorldTextEntry>) -> Unit,
    ) {
        builder(
            revision,
            clearedAllStatic,
            clearedStaticIds?.sorted().orEmpty(),
            ArrayList(entries.values),
        )
    }

    fun fork(): SubWorldTextDisplayTable {
        if (readOnlySingleton || (isEmpty() && revision == 0L)) return EMPTY
        val copy = SubWorldTextDisplayTable()
        copy.revision = revision
        copy.entries.putAll(entries)
        clearedStaticIds?.let { copy.clearedStaticIds = HashSet(it) }
        copy.clearedAllStatic = clearedAllStatic
        return copy
    }

    companion object {
        val EMPTY: SubWorldTextDisplayTable = SubWorldTextDisplayTable(readOnlySingleton = true)

        fun restore(
            revision: Long,
            clearedAllStatic: Boolean,
            clearedStaticIds: List<String>,
            entriesList: List<WorldTextEntry>,
        ): SubWorldTextDisplayTable {
            if (revision == 0L && !clearedAllStatic && clearedStaticIds.isEmpty() && entriesList.isEmpty()) return EMPTY
            val tbl = SubWorldTextDisplayTable()
            tbl.revision = revision
            tbl.clearedAllStatic = clearedAllStatic
            if (clearedStaticIds.isNotEmpty()) tbl.clearedStaticIds = HashSet(clearedStaticIds)
            for (e in entriesList) tbl.entries[e.id] = e
            return tbl
        }

        fun staticEntriesFromMap(map: MapDefinition): List<WorldTextEntry> {
            val objs = map.mapObjects
            if (objs.isEmpty()) return emptyList()
            var out: ArrayList<WorldTextEntry>? = null
            for (obj in objs) {
                if (obj.kind != MapObjectKind.TEXT) continue
                val props = obj.props
                val rawText = propString(props["text"]) ?: propString(props["label"]) ?: obj.name ?: continue
                if (rawText.isEmpty()) continue
                val charClipped = if (rawText.length > TextDisplayLimits.MAX_TEXT_CHARS) {
                    rawText.substring(0, TextDisplayLimits.MAX_TEXT_CHARS)
                } else rawText
                val clipped = clipToMaxLines(charClipped, TextDisplayLimits.MAX_TEXT_LINES)
                val id = obj.name?.takeIf { it.isNotBlank() } ?: "text_${obj.uid}"
                val center = obj.shape.center()
                val vis = propString(props["visibility"])?.let(WorldTextVisibility::fromWireName)
                    ?: WorldTextVisibility.FOG
                val color = RichTextParser.parseColorSpec(propString(props["color"]))
                val scale = (propDouble(props["scale"]) ?: 1.0)
                    .coerceIn(TextDisplayLimits.MIN_WORLD_SCALE, TextDisplayLimits.MAX_WORLD_SCALE)
                val offsetY = propDouble(props["offsetY"]) ?: propDouble(props["offset_y"]) ?: 0.0
                val list = out ?: ArrayList<WorldTextEntry>().also { out = it }
                if (list.size >= TextDisplayLimits.MAX_WORLD_TEXTS_PER_SUBWORLD) break
                list.add(
                    WorldTextEntry(
                        id = id,
                        position = Position(center.x, center.y),
                        rawText = clipped,
                        spans = RichTextParser.parseLenient(clipped),
                        visibility = vis,
                        colorRgb = color,
                        scale = scale,
                        offsetY = offsetY,
                    ),
                )
            }
            return out ?: emptyList()
        }

        private fun clipToMaxLines(text: String, maxLines: Int): String {
            var newlines = 0
            for (i in text.indices) {
                if (text[i] == '\n') {
                    newlines++
                    if (newlines >= maxLines) return text.substring(0, i)
                }
            }
            return text
        }

        private fun propString(v: MapObjectPropValue?): String? = when (v) {
            is MapObjectPropValue.StringValue -> v.value
            else -> null
        }

        private fun propDouble(v: MapObjectPropValue?): Double? = when (v) {
            is MapObjectPropValue.NumberValue -> v.value.takeIf { it.isFinite() }
            is MapObjectPropValue.StringValue -> v.value.toDoubleOrNull()?.takeIf { it.isFinite() }
            else -> null
        }
    }
}

/**
 * Global rollback-safe Screen / HUD Text Display table using an immutable [EMPTY] singleton
 * (`ENG-P040-003`). Enforces `<= 32` global entries and `<= 8` entries per anchor.
 */
internal class ScreenTextDisplayTable(
    private val readOnlySingleton: Boolean = false,
) {
    var revision: Long = 0L
        private set
    private val entries = LinkedHashMap<String, ScreenTextEntry>()

    val size: Int get() = entries.size
    fun isEmpty(): Boolean = entries.isEmpty()
    fun values(): Collection<ScreenTextEntry> = entries.values
    operator fun get(id: String): ScreenTextEntry? = entries[id]

    fun put(entry: ScreenTextEntry): String? {
        check(!readOnlySingleton) { "Cannot mutate EMPTY ScreenTextDisplayTable" }
        TextDisplayLimits.validateTextBody(entry.rawText)?.let { return it }
        val existing = entries[entry.id]
        if (existing == null && entries.size >= TextDisplayLimits.MAX_SCREEN_TEXTS_GLOBAL) {
            return "screen-text-limit"
        }
        val anchorCount = entries.values.count { it.anchor == entry.anchor && it.id != entry.id }
        if (anchorCount >= TextDisplayLimits.MAX_SCREEN_TEXTS_PER_ANCHOR) {
            return "screen-anchor-limit"
        }
        entries[entry.id] = entry
        revision++
        return null
    }

    fun clear(idOrWildcard: String): Int {
        check(!readOnlySingleton) { "Cannot mutate EMPTY ScreenTextDisplayTable" }
        if (idOrWildcard == "*") {
            val n = entries.size
            if (n > 0) {
                entries.clear()
                revision++
            }
            return n
        }
        return if (entries.remove(idOrWildcard) != null) {
            revision++
            1
        } else 0
    }

    fun fork(): ScreenTextDisplayTable {
        if (readOnlySingleton || (entries.isEmpty() && revision == 0L)) return EMPTY
        val copy = ScreenTextDisplayTable()
        copy.revision = revision
        copy.entries.putAll(entries)
        return copy
    }

    companion object {
        val EMPTY: ScreenTextDisplayTable = ScreenTextDisplayTable(readOnlySingleton = true)

        fun restore(entriesList: List<ScreenTextEntry>, revision: Long = entriesList.size.toLong()): ScreenTextDisplayTable {
            if (entriesList.isEmpty() && revision == 0L) return EMPTY
            val tbl = ScreenTextDisplayTable()
            tbl.revision = revision
            for (e in entriesList) tbl.entries[e.id] = e
            return tbl
        }
    }
}
