package com.rustedwarfare.reforge.client.assets

import com.rustedwarfare.reforge.core.content.StructuredNumberLexemes
import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.ParseException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Collections

/**
 * Pure client-presentation logical BGM slots.
 * Strictly isolated from `Engine/core` simulation and `.rwcmd` script bytecode.
 */
internal enum class BgmSlot(val wireKey: String) {
    SHELL("shell"),
    MATCH("match"),
    SETTLEMENT_VICTORY("settlementVictory"),
    SETTLEMENT_DEFEAT("settlementDefeat"),
    ;

    companion object {
        private val byWire: Map<String, BgmSlot> = entries.associateBy { it.wireKey }

        fun fromWireOrNull(key: String): BgmSlot? = byWire[key]
    }
}

/**
 * Declarative `sounds/bgm.json` (`formatVersion = 1`) manifest parser with strict zero-reflection
 * validation and path-traversal guards.
 */
internal class ResourceBgmManifest private constructor(
    val formatVersion: Int,
    slots: Map<BgmSlot, SlotDeclaration>,
) {
    data class TrackDeclaration(
        val id: ResourceId,
        val file: String,
        val gain: Float = 1.0f,
        val loopStartSec: Double = 0.0,
        val stems: Map<String, String> = emptyMap(),
        val title: String? = null,
        val artist: String? = null,
    ) {
        init {
            require(gain.isFinite() && gain in 0.0f..MAX_TRACK_GAIN) {
                "BGM track gain must be finite and within [0.0, $MAX_TRACK_GAIN]: $gain"
            }
            require(loopStartSec.isFinite() && loopStartSec >= 0.0) {
                "BGM loopStartSec must be finite and >= 0.0: $loopStartSec"
            }
        }
    }

    data class SlotDeclaration(
        val tracks: List<TrackDeclaration>,
        val append: Boolean = false,
    ) {
        val isEmpty: Boolean get() = tracks.isEmpty()
    }

    val slots: Map<BgmSlot, SlotDeclaration> = Collections.unmodifiableMap(LinkedHashMap(slots))

    fun declarationFor(slot: BgmSlot): SlotDeclaration? = slots[slot]

    val isAllEmpty: Boolean
        get() = slots.values.all { it.isEmpty }

    companion object {
        const val FORMAT_VERSION: Int = 1
        const val MAX_MANIFEST_BYTES: Int = 1 * 1024 * 1024
        const val MAX_TRACK_GAIN: Float = 4.0f
        const val MAX_TRACKS_PER_SLOT: Int = 64

        val EMPTY: ResourceBgmManifest = ResourceBgmManifest(
            FORMAT_VERSION,
            BgmSlot.entries.associateWith { SlotDeclaration(emptyList(), append = false) },
        )

        fun read(bytes: ByteArray, source: String): ResourceBgmManifest {
            fun bad(field: String, reason: String): Nothing =
                throw IllegalArgumentException("RESOURCE_PACK_BGM_INVALID: $source / $field: $reason")

            if (bytes.size > MAX_MANIFEST_BYTES) {
                bad("size", "Exceeds $MAX_MANIFEST_BYTES byte safety limit")
            }
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                bad("encoding", "Expected UTF-8 BGM manifest")
            }
            val parsed = try {
                when {
                    source.endsWith(".json", ignoreCase = true) -> JsonValue.readJSON(text)
                    source.endsWith(".hjson", ignoreCase = true) -> JsonValue.readHjson(text)
                    else -> bad("format", "Expected .json or .hjson BGM manifest")
                }
            } catch (failure: ParseException) {
                bad("syntax", "${failure.line}:${failure.column}: ${failure.message}")
            }

            fun requireObject(value: JsonValue, allowed: Set<String>, where: String, optional: Set<String> = emptySet()): JsonObject {
                if (!value.isObject) bad(where, "Expected an object")
                val obj = value.asObject()
                val seen = HashSet<String>()
                for (member in obj) {
                    if (!seen.add(member.name)) bad("$where.${member.name}", "Duplicate member")
                    if (member.name !in allowed) bad("$where.${member.name}", "Unknown member")
                }
                for (requiredKey in allowed - optional) {
                    if (obj.get(requiredKey) == null) bad("$where.$requiredKey", "Required member")
                }
                return obj
            }

            fun validateRelativeOgg(rawPath: String, where: String): String {
                val fileName = rawPath.substringAfterLast('/')
                if (rawPath.isBlank() ||
                    !rawPath.endsWith(".ogg", ignoreCase = true) ||
                    fileName.length <= 4 ||
                    rawPath.startsWith("/") ||
                    rawPath.any { it == ':' || it == '\\' || it.isISOControl() } ||
                    rawPath.split('/').any { it.isBlank() || it == "." || it == ".." }
                ) {
                    bad(where, "Expected a package-relative .ogg path without parent or absolute segments")
                }
                return rawPath
            }

            fun parseTrack(value: JsonValue, where: String): TrackDeclaration {
                val obj = requireObject(
                    value = value,
                    allowed = setOf("id", "file", "gain", "loopStartSec", "stems", "title", "artist"),
                    where = where,
                    optional = setOf("gain", "loopStartSec", "stems", "title", "artist"),
                )
                val idVal = obj.get("id")
                if (!idVal.isString) bad("$where.id", "Expected a namespaced resource ID string")
                val id = try {
                    ResourceId.parse(idVal.asString())
                } catch (e: IllegalArgumentException) {
                    bad("$where.id", e.message ?: "Invalid resource ID")
                }
                val fileVal = obj.get("file")
                if (!fileVal.isString) bad("$where.file", "Expected a package-relative .ogg path string")
                val file = validateRelativeOgg(fileVal.asString(), "$where.file")

                val gain = obj.get("gain")?.let { g ->
                    if (!g.isNumber) bad("$where.gain", "Expected a finite non-negative number")
                    val d = g.asDouble()
                    if (!d.isFinite() || d < 0.0 || d > MAX_TRACK_GAIN.toDouble()) {
                        bad("$where.gain", "Expected gain within [0.0, $MAX_TRACK_GAIN]")
                    }
                    d.toFloat()
                } ?: 1.0f

                val loopStartSec = obj.get("loopStartSec")?.let { l ->
                    if (!l.isNumber) bad("$where.loopStartSec", "Expected a finite non-negative number")
                    val d = l.asDouble()
                    if (!d.isFinite() || d < 0.0) bad("$where.loopStartSec", "Expected loopStartSec >= 0.0")
                    d
                } ?: 0.0

                val stems = obj.get("stems")?.let { stemsVal ->
                    if (!stemsVal.isObject) bad("$where.stems", "Expected an object mapping stem name to relative .ogg path")
                    val out = LinkedHashMap<String, String>()
                    val seenStems = HashSet<String>()
                    for (m in stemsVal.asObject()) {
                        val key = m.name.trim()
                        if (key.isEmpty()) bad("$where.stems", "Empty stem key")
                        if (!seenStems.add(key)) bad("$where.stems.$key", "Duplicate stem key")
                        if (!m.value.isString) bad("$where.stems.$key", "Expected relative .ogg path string")
                        out[key] = validateRelativeOgg(m.value.asString(), "$where.stems.$key")
                    }
                    Collections.unmodifiableMap(out)
                } ?: emptyMap()

                fun credit(key: String): String? {
                    val raw = obj.get(key) ?: return null
                    if (!raw.isString) bad("$where.$key", "Expected a string")
                    val label = raw.asString()
                    if (label.isBlank()) return null
                    if (label.length > 128 || label.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
                        bad("$where.$key", "Expected a single line of up to 128 characters")
                    }
                    return label.trim()
                }
                return TrackDeclaration(id, file, gain, loopStartSec, stems, credit("title"), credit("artist"))
            }

            fun parseTrackArray(arrayVal: JsonValue, where: String): List<TrackDeclaration> {
                if (!arrayVal.isArray) bad(where, "Expected an array of track declarations")
                val arr = arrayVal.asArray()
                if (arr.size() > MAX_TRACKS_PER_SLOT) bad(where, "Too many tracks (max $MAX_TRACKS_PER_SLOT)")
                val seenIds = HashSet<ResourceId>()
                val out = ArrayList<TrackDeclaration>(arr.size())
                for (i in 0 until arr.size()) {
                    val track = parseTrack(arr.get(i), "$where[$i]")
                    if (!seenIds.add(track.id)) bad("$where[$i].id", "Duplicate track ID ${track.id} in slot")
                    out.add(track)
                }
                return Collections.unmodifiableList(out)
            }

            val root = requireObject(parsed, setOf("formatVersion", "slots"), "bgm")
            val verVal = root.get("formatVersion")
            val numLexemes = runCatching { StructuredNumberLexemes.read(text, parsed) }.getOrNull()
            val rawVerLexeme = numLexemes?.get(verVal)
            if (!verVal.isNumber ||
                verVal.toString().trim() != FORMAT_VERSION.toString() ||
                (rawVerLexeme != null && rawVerLexeme != FORMAT_VERSION.toString())
            ) {
                bad("formatVersion", "Unsupported formatVersion: ${rawVerLexeme ?: verVal} (expected integer $FORMAT_VERSION)")
            }

            val slotsVal = root.get("slots")
            if (!slotsVal.isObject) bad("slots", "Expected an object of BGM slot declarations")
            val slotsObj = slotsVal.asObject()
            val seenSlots = HashSet<String>()
            val parsedSlots = LinkedHashMap<BgmSlot, SlotDeclaration>()
            for (member in slotsObj) {
                if (!seenSlots.add(member.name)) bad("slots.${member.name}", "Duplicate slot declaration")
                val slot = BgmSlot.fromWireOrNull(member.name)
                    ?: bad("slots.${member.name}", "Unknown BGM slot '${member.name}'")
                val slotWhere = "slots.${member.name}"
                val decl = when {
                    member.value.isArray -> SlotDeclaration(
                        tracks = parseTrackArray(member.value, slotWhere),
                        append = false,
                    )
                    member.value.isObject -> {
                        val slotObj = requireObject(
                            value = member.value,
                            allowed = setOf("tracks", "append"),
                            where = slotWhere,
                            optional = setOf("append"),
                        )
                        val append = slotObj.get("append")?.let { a ->
                            if (!a.isBoolean) bad("$slotWhere.append", "Expected boolean")
                            a.asBoolean()
                        } ?: false
                        SlotDeclaration(
                            tracks = parseTrackArray(slotObj.get("tracks"), "$slotWhere.tracks"),
                            append = append,
                        )
                    }
                    else -> bad(slotWhere, "Expected a track array or { tracks, append } object")
                }
                parsedSlots[slot] = decl
            }
            return ResourceBgmManifest(FORMAT_VERSION, parsedSlots)
        }
    }
}
