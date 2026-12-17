package com.rustedwarfare.reforge.client.outgame

import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.core.ai.AiPersonality
import java.util.Collections
import java.util.Random

internal enum class SkirmishAiPersonality(val key: String, private val style: AiPersonality?) {
    BALANCED("balanced", AiPersonality.BALANCED),
    AGGRESSIVE("aggressive", AiPersonality.AGGRESSIVE),
    DEFENSIVE("defensive", AiPersonality.DEFENSIVE),
    ECONOMIC("economic", AiPersonality.ECONOMIC),
    RANDOM("random", null);

    fun label() = UiStrings.get("lobby.personality.$key")

    fun resolve(seed: Long, seatId: Int): AiPersonality {
        if (style != null) return style
        // Stable across spawn shuffles. Never consume simulation or spawn-shuffle random streams.
        val random = Random(seed xor (seatId.toLong() * -7046029254386353131L))
        return AiPersonality.entries[random.nextInt(AiPersonality.entries.size)]
    }
}

internal fun MatchSeatConfig.styleEnabled(interactive: Boolean) =
    interactive && kind == MatchSeatKind.AI && aiDifficulty != SkirmishAiDifficulty.IDLE

internal data class SeatPersonality(val seatId: Int, val selection: SkirmishAiPersonality) {
    fun resolve(worldSeed: Long) = selection.resolve(worldSeed, seatId)
}

internal fun Map<String, MatchSeatConfig>.personalityChoices(): Map<String, SeatPersonality> =
    Collections.unmodifiableMap(filterValues { it.kind == MatchSeatKind.AI }.mapValues { (_, seat) ->
        SeatPersonality(seat.seatId, seat.aiPersonality)
    })

internal val SkirmishLaunchConfig.combatSeed: Int get() = (randomSeed xor (randomSeed ushr 32)).toInt()
