package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.sim.TacticalDisplay
import com.rustedwarfare.reforge.core.sim.CustomResourceObservation
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation
import com.rustedwarfare.reforge.core.sim.CohortMissionSummary
import com.rustedwarfare.reforge.core.sim.ConstructionBlueprint
import com.rustedwarfare.reforge.core.sim.ConstructionBlueprintPool
import com.rustedwarfare.reforge.core.sim.DestroyedBuildingLog
import com.rustedwarfare.reforge.core.sim.DestroyedBuildingRecord
import com.rustedwarfare.reforge.core.sim.FogBuildingGhost
import com.rustedwarfare.reforge.core.sim.FogBuildingGhostMemory
import com.rustedwarfare.reforge.core.sim.MatchOutcomeObservation
import com.rustedwarfare.reforge.core.sim.ObjectiveEntry
import com.rustedwarfare.reforge.core.sim.Observation
import com.rustedwarfare.reforge.core.sim.PlayerMatchStats
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScreenTextObservation
import com.rustedwarfare.reforge.core.sim.StageDirectory
import com.rustedwarfare.reforge.core.sim.ButtonObservation
import com.rustedwarfare.reforge.core.sim.TileCellDeltaObservation
import com.rustedwarfare.reforge.core.sim.WorldTextObservation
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
    val customResources: List<CustomResourceObservation> = emptyList(),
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
    class ProjectedExtras(
        val tileDeltaRevision: Long,
        val tileDeltas: List<TileCellDeltaObservation>,
        val authoritativeMessages: List<AuthoritativeMessageObservation>,
        val objectives: List<ObjectiveEntry>,
        val alliedPlayerIds: Set<String>,
        val forbiddenBuildTypes: Set<String>,
        val buttons: List<ButtonObservation> = emptyList(),
        val displays: List<TacticalDisplay> = emptyList(),
        val stages: StageDirectory = StageDirectory.EMPTY,
        val screenTexts: List<ScreenTextObservation> = emptyList(),
        val textDisplayRevision: Long = 0L,
        val worldTextTables: Map<String, com.rustedwarfare.reforge.core.sim.text.SubWorldTextDisplayTable> = emptyMap(),
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ProjectedExtras) return false
            return tileDeltaRevision == other.tileDeltaRevision &&
                textDisplayRevision == other.textDisplayRevision &&
                tileDeltas == other.tileDeltas &&
                authoritativeMessages == other.authoritativeMessages &&
                objectives == other.objectives &&
                alliedPlayerIds == other.alliedPlayerIds &&
                forbiddenBuildTypes == other.forbiddenBuildTypes &&
                displays == other.displays && buttons == other.buttons && stages == other.stages && screenTexts == other.screenTexts
        }

        override fun hashCode(): Int {
            var r = tileDeltaRevision.hashCode()
            r = 31 * r + textDisplayRevision.hashCode()
            r = 31 * r + tileDeltas.hashCode()
            r = 31 * r + authoritativeMessages.hashCode()
            r = 31 * r + objectives.hashCode()
            r = 31 * r + alliedPlayerIds.hashCode()
            r = 31 * r + forbiddenBuildTypes.hashCode()
            r = 31 * r + displays.hashCode()
            r = 31 * r + buttons.hashCode()
            r = 31 * r + stages.hashCode()
            r = 31 * r + screenTexts.hashCode()
            return r
        }
    }

    val EMPTY: ProjectedExtras = ProjectedExtras(
        tileDeltaRevision = 0L,
        tileDeltas = emptyList(),
        authoritativeMessages = emptyList(),
        objectives = emptyList(),
        alliedPlayerIds = emptySet(),
        forbiddenBuildTypes = emptySet(),
        screenTexts = emptyList(),
        textDisplayRevision = 0L,
        worldTextTables = emptyMap(),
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
        h = h * 31L + dynamicRules.textDisplayRevision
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
        buttons: List<ButtonObservation> = emptyList(),
        displays: List<TacticalDisplay> = emptyList(),
        stages: StageDirectory = StageDirectory.EMPTY,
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
        val rawScreenTexts = dynamicRules.screenTextValues()
        val screenTexts = if (rawScreenTexts.isEmpty()) {
            emptyList()
        } else {
            val filtered = ArrayList<ScreenTextObservation>(rawScreenTexts.size)
            for (entry in rawScreenTexts) {
                if (dynamicRules.matchesAudience(input, entry.audience, viewerPlayerId)) {
                    filtered.add(
                        ScreenTextObservation(
                            id = entry.id,
                            anchor = entry.anchor,
                            text = entry.rawText,
                            spans = entry.spans,
                            colorRgb = entry.colorRgb,
                            priority = entry.priority,
                        ),
                    )
                }
            }
            if (filtered.size > 1) {
                filtered.sortWith(
                    compareBy<ScreenTextObservation> { it.anchor.ordinal }
                        .thenByDescending { it.priority }
                        .thenBy { it.id },
                )
            }
            Collections.unmodifiableList(filtered)
        }
        val worldTextTables = dynamicRules.worldTextTablesSnapshot()
        val textRev = dynamicRules.textDisplayRevision
        if (rev == 0L && deltas.isEmpty() && messages.isEmpty() && objectives.isEmpty() &&
            allied.isEmpty() && forbidden.isEmpty() && screenTexts.isEmpty() &&
            displays.isEmpty() && buttons.isEmpty() && stages === StageDirectory.EMPTY && textRev == 0L && worldTextTables.isEmpty()
        ) {
            return EMPTY
        }
        return ProjectedExtras(
            tileDeltaRevision = rev,
            tileDeltas = deltas,
            authoritativeMessages = messages,
            objectives = objectives,
            alliedPlayerIds = allied,
            forbiddenBuildTypes = forbidden,
            displays = displays, buttons = buttons, stages = stages,
            screenTexts = screenTexts,
            textDisplayRevision = textRev,
            worldTextTables = worldTextTables,
        )
    }

    /**
     * Projects visible world-space text entries for [subWorldId]:
     * - Entries inside locked / unplayable zones are ALWAYS hidden (even when `visibility == ALWAYS`).
     * - Entries with `visibility == FOG` require the anchor tile to be visible or explored in [knowledge].
     */
    fun projectWorldTexts(
        subWorldId: String,
        map: com.rustedwarfare.reforge.core.content.MapDefinition,
        knowledge: KnowledgeSnapshot?,
        playableZoneMask: com.rustedwarfare.reforge.core.content.PlayableZoneMask?,
        extras: ProjectedExtras,
    ): List<WorldTextObservation> {
        val table = extras.worldTextTables[subWorldId]
            ?: com.rustedwarfare.reforge.core.sim.text.SubWorldTextDisplayTable.EMPTY
        val effective = table.effectiveEntries(map)
        if (effective.isEmpty()) return emptyList()
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val w = map.widthTiles
        val h = map.heightTiles
        val out = ArrayList<WorldTextObservation>(effective.size)
        for (entry in effective) {
            val col = kotlin.math.floor(entry.position.x / tw).toInt()
            val row = kotlin.math.floor(entry.position.y / th).toInt()
            if (col !in 0 until w || row !in 0 until h) continue
            if (playableZoneMask != null && !playableZoneMask.isFullOpen && !playableZoneMask.isPlayableCell(col, row)) {
                continue
            }
            if (knowledge != null && entry.visibility == com.rustedwarfare.reforge.core.sim.text.WorldTextVisibility.FOG) {
                val idx = row * w + col
                if (idx !in 0 until (knowledge.width * knowledge.height)) {
                    continue
                }
                val cell = knowledge.cellAt(idx)
                if (!cell.visible && cell.lastKnownBlocked == null && cell.lastKnownGroundGid == null) {
                    continue
                }
            }
            out.add(
                WorldTextObservation(
                    id = entry.id,
                    position = entry.position,
                    text = entry.rawText,
                    spans = entry.spans,
                    visibility = entry.visibility,
                    colorRgb = entry.colorRgb,
                    scale = entry.scale,
                    offsetY = entry.offsetY,
                ),
            )
        }
        return if (out.isEmpty()) emptyList() else Collections.unmodifiableList(out)
    }

    /**
     * Redacts foreign seats' cumulative production, construction, kill, loss, and income counters
     * from [MatchOutcomeObservation] during ongoing fog-of-war player observations while retaining
     * public seat status and elimination metadata.
     */
    fun sanitizeMatchOutcomeForViewer(
        outcome: MatchOutcomeObservation?,
        viewerPlayerId: String,
        hasFogVision: Boolean,
        spectatorIncludeAllQueues: Boolean,
    ): MatchOutcomeObservation? {
        if (outcome == null || outcome.isFinished || !hasFogVision || spectatorIncludeAllQueues) {
            return outcome
        }
        val rawStats = outcome.playerStats
        if (rawStats.isEmpty()) return outcome
        val redacted = ArrayList<PlayerMatchStats>(rawStats.size)
        for (i in 0 until rawStats.size) {
            val st = rawStats[i]
            if (st.playerId == viewerPlayerId) {
                redacted.add(st)
            } else {
                redacted.add(
                    PlayerMatchStats(
                        playerId = st.playerId,
                        teamId = st.teamId,
                        status = st.status,
                        eliminationReason = st.eliminationReason,
                        eliminatedAtStep = st.eliminatedAtStep,
                        unitsProduced = 0,
                        buildingsConstructed = 0,
                        unitsKilled = 0,
                        unitsLost = 0,
                        totalIncomeCredits = 0.0,
                    ),
                )
            }
        }
        return MatchOutcomeObservation(
            winMode = outcome.winMode,
            kind = outcome.kind,
            winningTeamId = outcome.winningTeamId,
            winningPlayerIds = outcome.winningPlayerIds,
            finishedAtStep = outcome.finishedAtStep,
            finishedAtTime = outcome.finishedAtTime,
            playerStats = redacted,
        )
    }
}
