package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.content.LoadedContentSet
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue

enum class SaveMatchMode { SKIRMISH, FREE_SANDBOX }

enum class SaveCompatibilityStatus {
    COMPATIBLE, ENGINE_VERSION_MISMATCH, CONTENT_PACK_MISMATCH, MAP_MISSING, CORRUPTED
}

data class SaveRequirements(
    val engineVersion: String,
    val contentDigestSha256: String,
    val mapAvailable: (String) -> Boolean,
) {
    constructor(engineVersion: String, content: LoadedContentSet, mapAvailable: (String) -> Boolean) :
        this(engineVersion, content.fingerprint, mapAvailable)

    internal fun status(header: SaveSlotHeader) = when {
        header.engineVersion != engineVersion -> SaveCompatibilityStatus.ENGINE_VERSION_MISMATCH
        header.contentDigestSha256 != contentDigestSha256 -> SaveCompatibilityStatus.CONTENT_PACK_MISMATCH
        !mapAvailable(header.mapId) -> SaveCompatibilityStatus.MAP_MISSING
        else -> SaveCompatibilityStatus.COMPATIBLE
    }
}

data class SaveSlotHeader(
    val slotId: String,
    val matchMode: SaveMatchMode,
    val mapId: String,
    val mapTitle: String,
    val stepIndex: Long,
    val simSeconds: Double,
    val seatSummary: String,
    val savedEpochMillis: Long,
    val engineVersion: String,
    val contentDigestSha256: String,
    val activePackIds: List<String>,
) {
    init {
        require(slotId in MatchSaveRepository.slots)
        require(mapId.isNotBlank() && engineVersion.isNotBlank())
        require(stepIndex >= 0 && simSeconds.isFinite() && simSeconds >= 0 && savedEpochMillis >= 0)
        require(digestPattern.matches(contentDigestSha256))
        require(activePackIds.none(String::isBlank) && activePackIds.distinct().size == activePackIds.size)
    }

    internal fun encode(): ByteArray = JsonObject()
        .add("slotId", slotId).add("matchMode", matchMode.name)
        .add("mapId", mapId).add("mapTitle", mapTitle)
        .add("stepIndex", stepIndex).add("simSeconds", simSeconds).add("seatSummary", seatSummary)
        .add("savedEpochMillis", savedEpochMillis).add("engineVersion", engineVersion)
        .add("contentDigestSha256", contentDigestSha256)
        .add("activePackIds", JsonArray().also { array -> activePackIds.forEach { array.add(it) } })
        .toString().encodeToByteArray(throwOnInvalidSequence = true)

    internal companion object {
        private val digestPattern = Regex("[a-f0-9]{64}")

        fun decode(bytes: ByteArray): SaveSlotHeader {
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            // The only nested structure in this format is the array of pack ids.
            var quoted = false
            var escaped = false
            var depth = 0
            for (ch in text) {
                when {
                    escaped -> escaped = false
                    ch == '\\' && quoted -> escaped = true
                    ch == '"' -> quoted = !quoted
                    !quoted && (ch == '[' || ch == '{') -> require(++depth <= 2)
                    !quoted && (ch == ']' || ch == '}') -> require(--depth >= 0)
                }
            }
            val obj = JsonValue.readJSON(text).asObject()
            require(obj.names().size == 11)
            return SaveSlotHeader(
                obj["slotId"].asString(), SaveMatchMode.valueOf(obj["matchMode"].asString()),
                obj["mapId"].asString(), obj["mapTitle"].asString(), obj["stepIndex"].asLong(),
                obj["simSeconds"].asDouble(), obj["seatSummary"].asString(), obj["savedEpochMillis"].asLong(),
                obj["engineVersion"].asString(), obj["contentDigestSha256"].asString(),
                obj["activePackIds"].asArray().map { it.asString() },
            )
        }
    }
}
