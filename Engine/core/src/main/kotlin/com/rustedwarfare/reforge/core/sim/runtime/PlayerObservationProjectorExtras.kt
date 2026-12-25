package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation
import com.rustedwarfare.reforge.core.sim.CohortMissionSummary
import com.rustedwarfare.reforge.core.sim.ConstructionBlueprint
import com.rustedwarfare.reforge.core.sim.ConstructionBlueprintPool
import com.rustedwarfare.reforge.core.sim.DestroyedBuildingLog
import com.rustedwarfare.reforge.core.sim.DestroyedBuildingRecord
import com.rustedwarfare.reforge.core.sim.FogBuildingGhost
import com.rustedwarfare.reforge.core.sim.FogBuildingGhostMemory
import com.rustedwarfare.reforge.core.sim.ObjectiveEntry
import com.rustedwarfare.reforge.core.sim.Observation
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.TileCellDeltaObservation
import com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState
import com.rustedwarfare.reforge.core.sim.primitives.ScopedAuthoritativeMessage
import com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable
import java.util.Collections
import java.util.IdentityHashMap

/** Captured on the simulation owner thread; no mutable world objects or live callbacks escape. */
internal class PlayerObservationFrame(
    val current: Observation,
    val committed: Observation?,
    val vision: VisionSnapshot?,
    val knowledge: KnowledgeSnapshot?,
    val actionRevision: Long,
    val hasAdvanced: Boolean,
    resultOwners: Map<ActionResult, String>,
    reclaimedOwners: Map<String, String>,
    nativeTransportPlacements: Set<String> = emptySet(),
    val buildingRevision: Long = -1L,
    val authorizedBuildings: BuildingKnowledge? = null,
    val blueprintRevision: Long = 0L,
    val ownBlueprints: List<ConstructionBlueprint> = ConstructionBlueprintPool.EMPTY_UNMODIFIABLE_BLUEPRINTS,
    val destroyedBuildingRevision: Long = 0L,
    val ownDestroyedBuildings: List<DestroyedBuildingRecord> = DestroyedBuildingLog.EMPTY_UNMODIFIABLE_RECORDS,
    val fogBuildingGhostRevision: Long = 0L,
    val rememberedBuildings: List<FogBuildingGhost> = FogBuildingGhostMemory.EMPTY_UNMODIFIABLE_GHOSTS,
    val cohortMissionRevision: Long = 0L,
    val ownCohortMissions: List<CohortMissionSummary> = emptyList(),
    val ownUnitCohortMissionIds: Map<String, Long> = emptyMap(),
    val playableZoneMask: com.rustedwarfare.reforge.core.content.PlayableZoneMask? = null,
    val extras: PlayerObservationProjectorExtras.ProjectedExtras = PlayerObservationProjectorExtras.EMPTY,
) {
    // Copy by reference identity: equal rejected results can belong to different actors.
    private val owners = IdentityHashMap<ActionResult, String>().also { it.putAll(resultOwners) }
    private val reclaimed = Collections.unmodifiableMap(LinkedHashMap(reclaimedOwners))
    val nativeTransportPlacements: Set<String> = Collections.unmodifiableSet(HashSet(nativeTransportPlacements))
    fun resultOwner(result: ActionResult): String? = owners[result]
    fun reclaimedOwner(unitId: String?): String? = reclaimed[unitId]
}

/**
 * Projection helpers for Wave B dynamic terrain deltas, authoritative messages, objectives,
 * dynamic diplomacy, and forbidden build types (`ENG-P040-002`), extracted so
 * [PlayerObservationProjector] remains under the 950-line gate.
 */
internal object PlayerObservationProjectorExtras {
    data class ProjectedExtras(
        val tileDeltaRevision: Long,
        val tileDeltas: List<TileCellDeltaObservation>,
        val authoritativeMessages: List<AuthoritativeMessageObservation>,
        val objectives: List<ObjectiveEntry>,
        val alliedPlayerIds: Set<String>,
        val forbiddenBuildTypes: Set<String>,
    )

    val EMPTY: ProjectedExtras = ProjectedExtras(
        tileDeltaRevision = 0L,
        tileDeltas = emptyList(),
        authoritativeMessages = emptyList(),
        objectives = emptyList(),
        alliedPlayerIds = emptySet(),
        forbiddenBuildTypes = emptySet(),
    )

    fun extrasSignature(
        tileDeltaRevision: Long,
        dynamicRules: DynamicMatchRulesState,
        pendingMessages: List<ScopedAuthoritativeMessage>,
        viewerPlayerId: String?,
    ): Long {
        var h = tileDeltaRevision * 31L
        h = h * 31L + dynamicRules.diplomacyRevision
        h = h * 31L + dynamicRules.objectivesRevision
        h = h * 31L + (if (viewerPlayerId != null) dynamicRules.forbidBuildRevision else 0L)
        h = h * 31L + (pendingMessages.lastOrNull()?.observation?.messageId ?: 0L)
        return h
    }

    fun project(
        input: Scenario,
        viewerPlayerId: String?,
        knowledge: KnowledgeSnapshot?,
        tileDeltaTable: SubWorldTileDeltaTable?,
        dynamicRules: DynamicMatchRulesState,
        pendingMessages: List<ScopedAuthoritativeMessage>,
    ): ProjectedExtras {
        val rev = tileDeltaTable?.revision ?: 0L
        val deltas = if (tileDeltaTable == null || tileDeltaTable.isEmpty()) {
            emptyList()
        } else {
            val all = tileDeltaTable.toObservations()
            if (knowledge == null) {
                all
            } else {
                val w = knowledge.width
                all.filter { d ->
                    val idx = d.row * w + d.col
                    idx in 0 until (w * knowledge.height) && knowledge.cellAt(idx).lastKnownGroundGid != null
                }
            }
        }
        val messages = if (pendingMessages.isEmpty()) {
            emptyList()
        } else {
            val out = ArrayList<AuthoritativeMessageObservation>(pendingMessages.size)
            for (m in pendingMessages) {
                if (dynamicRules.matchesAudience(input, m.audience, viewerPlayerId)) {
                    out.add(m.observation)
                }
            }
            out
        }
        val objectives = dynamicRules.objectivesSnapshot()
        val allied = if (viewerPlayerId != null) {
            dynamicRules.alliedPlayerIdsFor(input, viewerPlayerId)
        } else {
            emptySet()
        }
        val forbidden = if (viewerPlayerId != null) {
            dynamicRules.forbiddenBuildTypesFor(viewerPlayerId)
        } else {
            emptySet()
        }
        return ProjectedExtras(
            tileDeltaRevision = rev,
            tileDeltas = deltas,
            authoritativeMessages = messages,
            objectives = objectives,
            alliedPlayerIds = allied,
            forbiddenBuildTypes = forbidden,
        )
    }
}
