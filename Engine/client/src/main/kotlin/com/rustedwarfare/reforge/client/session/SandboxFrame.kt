package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.client.outgame.SeatPersonality
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.VisibleUnitWeapon
import java.util.AbstractList
import java.util.Collections
import java.util.RandomAccess
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*

/**
 * Match Fog of War modes.
 * Keep `NO_FOG(0)`, `MEMORY(1)`, `HARDCORE(2)` ordinals intact for legacy Android setup probes,
 * with `BASIC_FOG(3)` mapped bidirectionally by [SkirmishFogMode].
 */
internal enum class SandboxMode { NO_FOG, MEMORY, HARDCORE, BASIC_FOG }

data class SandboxOptions internal constructor(
    internal val mode: SandboxMode = SandboxMode.NO_FOG,
    val shareAlliedVision: Boolean = false,
    val deploymentEnabled: Boolean = false,
    val nukesEnabled: Boolean = true,
    val cameraJoystickEnabled: Boolean = false,
    val localPlayerId: String? = null,
    val playerColorOverrides: Map<String, Int> = emptyMap(),
    val matchRulesContract: MatchRulesContract? = null,
    val seatDisplayNames: Map<String, String> = emptyMap(),
    internal val seatAiDifficulties: Map<String, SkirmishAiDifficulty> = emptyMap(),
    internal val seatAiPersonalities: Map<String, SeatPersonality> = emptyMap(),
    internal val unitLocalizedTexts: Map<String, LocalizedUnitText> = emptyMap(),
    val spectatorMode: Boolean = false,
    val developerMode: Boolean = false,
) {
    constructor(deploymentEnabled: Boolean = false) : this(mode = SandboxMode.NO_FOG, deploymentEnabled = deploymentEnabled)
    internal constructor(mode: SandboxMode, shareAlliedVision: Boolean) : this(mode, shareAlliedVision, false)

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

internal data class TerrainFrameCell(val column: Int, val row: Int, val gid: Int?, val visible: Boolean) {
    val known: Boolean get() = gid != null
}

/**
 * Authorized client render frame (`ENG-P023-003` H-05):
 * Directly holds the chunked COW [KnowledgeSnapshot] (or shared static `groundGids` in `NO_FOG` / post-match full-map
 * replay) with zero eager `122,500`-cell `TerrainFrameCell` allocations and zero `List.equals(122_500)` scans.
 * Also provides single-build lazy `unitsById` and `weaponsByUnitId` indices shared across all render passes.
 */
internal class SandboxFrame private constructor(
    val observation: PlayerObservation,
    val widthTiles: Int,
    val heightTiles: Int,
    val knowledge: KnowledgeSnapshot?,
    private val staticGroundGids: IntArray?,
    private val explicitTerrain: List<TerrainFrameCell>?,
    existingTerrainView: List<TerrainFrameCell>?,
    existingUnitsById: Map<String, UnitObservation>?,
    existingWeaponsByUnitId: Map<String, List<VisibleUnitWeapon>>?,
) {
    internal constructor(observation: PlayerObservation, terrain: List<TerrainFrameCell>) : this(
        observation = observation,
        widthTiles = inferWidth(terrain),
        heightTiles = inferHeight(terrain),
        knowledge = null,
        staticGroundGids = null,
        explicitTerrain = Collections.unmodifiableList(ArrayList(terrain)),
        existingTerrainView = null,
        existingUnitsById = null,
        existingWeaponsByUnitId = null,
    )

    val cellCount: Int = explicitTerrain?.size ?: (widthTiles * heightTiles)
    val knowledgeRevision: Long get() = knowledge?.revision ?: -1L
    val terrainRevision: Long get() = knowledge?.terrainRevision ?: -1L
    internal val isExplicitSyntheticTerrain: Boolean get() = explicitTerrain != null

    @Volatile
    private var cachedUnitsById: Map<String, UnitObservation>? = existingUnitsById

    @Volatile
    private var cachedWeaponsByUnitId: Map<String, List<VisibleUnitWeapon>>? = existingWeaponsByUnitId

    /** Single shared `unitId -> UnitObservation` lookup for all render/overlay/message consumers of this frame. */
    val unitsById: Map<String, UnitObservation>
        get() {
            cachedUnitsById?.let { return it }
            val built = UnitSceneProjector.indexUnitsById(observation)
            cachedUnitsById = built
            return built
        }

    /** Single shared `unitId -> List<VisibleUnitWeapon>` lookup for all render/beam consumers of this frame. */
    val weaponsByUnitId: Map<String, List<VisibleUnitWeapon>>
        get() {
            cachedWeaponsByUnitId?.let { return it }
            val built = UnitSceneProjector.indexWeaponsByUnitId(observation)
            cachedWeaponsByUnitId = built
            return built
        }

    /** Zero-allocation check whether cell [index] (`row * widthTiles + col`) has authorized terrain knowledge. */
    fun isCellKnownAt(index: Int): Boolean {
        val explicit = explicitTerrain
        if (explicit != null) return explicit[index].known
        val snap = knowledge
        if (snap != null) return snap.cellAt(index).lastKnownGroundGid != null
        return staticGroundGids != null && index in staticGroundGids.indices
    }

    /** Zero-allocation check whether cell [index] is currently inside live vision. */
    fun isCellVisibleAt(index: Int): Boolean {
        val explicit = explicitTerrain
        if (explicit != null) return explicit[index].visible
        val snap = knowledge
        if (snap != null) return snap.cellAt(index).visible
        return true
    }

    /** Zero-allocation lookup of the authorized ground GID (`null` when unexplored under fog). */
    fun cellGroundGidAt(index: Int): Int? {
        val explicit = explicitTerrain
        if (explicit != null) return explicit[index].gid
        val snap = knowledge
        if (snap != null) return snap.cellAt(index).lastKnownGroundGid
        return staticGroundGids?.get(index)
    }

    fun terrainCellAt(index: Int): TerrainFrameCell {
        val explicit = explicitTerrain
        if (explicit != null) return explicit[index]
        if (index !in 0 until cellCount) throw IndexOutOfBoundsException("Terrain cell $index outside $cellCount")
        val col = if (widthTiles > 0) index % widthTiles else 0
        val row = if (widthTiles > 0) index / widthTiles else 0
        val snap = knowledge
        return if (snap != null) {
            val c = snap.cellAt(index)
            TerrainFrameCell(col, row, c.lastKnownGroundGid, c.visible)
        } else {
            TerrainFrameCell(col, row, checkNotNull(staticGroundGids)[index], true)
        }
    }

    /**
     * Lazy, unmodifiable RandomAccess `List<TerrainFrameCell>` view over the underlying COW [KnowledgeSnapshot]
     * or `staticGroundGids` — allocates 0 elements on the render hot path while remaining 100% compatible with
     * existing tests and diagnostic serializers.
     */
    val terrain: List<TerrainFrameCell> = explicitTerrain ?: existingTerrainView
        ?: Collections.unmodifiableList(object : AbstractList<TerrainFrameCell>(), RandomAccess {
            override val size: Int get() = cellCount
            override fun get(index: Int): TerrainFrameCell = terrainCellAt(index)
        })

    internal fun hasSameTerrainBacking(
        w: Int,
        h: Int,
        nextKnowledge: KnowledgeSnapshot?,
        nextStaticGround: IntArray?,
        nextSubWorldId: String = observation.subWorldId,
    ): Boolean {
        if (explicitTerrain != null || widthTiles != w || heightTiles != h) return false
        if (observation.subWorldId != nextSubWorldId) return false
        if (nextKnowledge != null || knowledge != null) {
            return knowledge !== null && nextKnowledge !== null &&
                (knowledge === nextKnowledge ||
                    (knowledge.worldId == nextKnowledge.worldId &&
                        knowledge.playerId == nextKnowledge.playerId &&
                        knowledge.revision == nextKnowledge.revision &&
                        knowledge.terrainRevision == nextKnowledge.terrainRevision))
        }
        return staticGroundGids === nextStaticGround
    }

    internal fun withObservation(nextObservation: PlayerObservation): SandboxFrame {
        if (nextObservation === observation) return this
        return SandboxFrame(
            observation = nextObservation,
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            knowledge = knowledge,
            staticGroundGids = staticGroundGids,
            explicitTerrain = explicitTerrain,
            existingTerrainView = terrain,
            existingUnitsById = null,
            existingWeaponsByUnitId = null,
        )
    }

    internal companion object {
        fun fromAuthorized(
            observation: PlayerObservation,
            widthTiles: Int,
            heightTiles: Int,
            knowledge: KnowledgeSnapshot?,
            staticGroundGids: IntArray?,
        ): SandboxFrame = SandboxFrame(
            observation = observation,
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            knowledge = knowledge,
            staticGroundGids = staticGroundGids,
            explicitTerrain = null,
            existingTerrainView = null,
            existingUnitsById = null,
            existingWeaponsByUnitId = null,
        )

        private fun inferWidth(terrain: List<TerrainFrameCell>): Int =
            if (terrain.isEmpty()) 0 else (terrain.maxOf { it.column } + 1)

        private fun inferHeight(terrain: List<TerrainFrameCell>): Int =
            if (terrain.isEmpty()) 0 else (terrain.maxOf { it.row } + 1)
    }
}
