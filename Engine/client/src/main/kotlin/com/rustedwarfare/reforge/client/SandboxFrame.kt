package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import java.util.Collections

/**
 * Match Fog of War modes.
 * Keep `NO_FOG(0)`, `MEMORY(1)`, `HARDCORE(2)` ordinals intact for legacy Android setup probes,
 * with `BASIC_FOG(3)` mapped bidirectionally by [SkirmishFogMode].
 */
enum class SandboxMode { NO_FOG, MEMORY, HARDCORE, BASIC_FOG }

data class SandboxOptions(
    val mode: SandboxMode = SandboxMode.NO_FOG,
    val shareAlliedVision: Boolean = false,
    val deploymentEnabled: Boolean = false,
    val nukesEnabled: Boolean = true,
    val cameraJoystickEnabled: Boolean = false,
    val localPlayerId: String? = null,
    val playerColorOverrides: Map<String, Int> = emptyMap(),
    val matchRulesContract: MatchRulesContract? = null,
    val seatDisplayNames: Map<String, String> = emptyMap(),
    val unitLocalizedTexts: Map<String, LocalizedUnitText> = emptyMap(),
) {
    constructor(mode: SandboxMode, shareAlliedVision: Boolean) : this(mode, shareAlliedVision, false)

    internal fun knowledgeRules(): KnowledgeRules? = when (mode) {
        SandboxMode.NO_FOG -> null
        SandboxMode.BASIC_FOG -> KnowledgeRules(
            TerrainRetention.MEMORY,
            PathInformationSource.PLAYER_KNOWLEDGE,
            shareAlliedVision,
            initialTerrainKnown = true,
        )
        SandboxMode.MEMORY -> KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision)
        SandboxMode.HARDCORE -> KnowledgeRules(TerrainRetention.HARDCORE_FORGET, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision)
    }
}

data class TerrainFrameCell(val column: Int, val row: Int, val gid: Int?, val visible: Boolean) {
    val known: Boolean get() = gid != null
}

class SandboxFrame private constructor(
    val observation: PlayerObservation,
    val terrain: List<TerrainFrameCell>,
    @Suppress("UNUSED_PARAMETER") shared: Unit,
) {
    internal constructor(observation: PlayerObservation, terrain: List<TerrainFrameCell>) :
        this(observation, Collections.unmodifiableList(ArrayList(terrain)), Unit)

    internal fun withObservation(observation: PlayerObservation): SandboxFrame = SandboxFrame(observation, terrain, Unit)
}
