package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.SpectatorPlayerSummary
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

/**
 * Narrow read-only view seam on the output side of [SandboxSession] (`ENG-P023-004`).
 *
 * Allows `HudSidebarProjection` and `HudActionProjection` to project HUD snapshots and lazy
 * tooltips purely from authorized observation/menu state without coupling to simulation hosts,
 * command dispatch, or GL resources, enabling fast hostless HUD unit tests.
 */
internal interface MatchViewSnapshot {
    val observation: PlayerObservation
    val unitsById: Map<String, UnitObservation>
    fun unitById(unitId: String?): UnitObservation? = if (unitId != null) unitsById[unitId] else null
    val actionMenu: ActionMenuView
    val selectedId: String?
    val selectedIds: Set<String>
    val selectionRevision: Long
    val groupCountsRevision: Long
    val localPlayerId: String
    val seatDisplayNames: Map<String, String>
    val canSurrender: Boolean
    val canPatrol: Boolean
    val canAttackMove: Boolean
    val canGuard: Boolean
    val canFormationMove: Boolean get() = false
    val canCohortCommand: Boolean get() = canFormationMove
    val pendingFullRallyMissionId: Long? get() = null
    val activeCohortMissionSummary: com.rustedwarfare.reforge.core.sim.CohortMissionSummary? get() = null
    val latestCohortMissionEvent: com.rustedwarfare.reforge.core.sim.CohortMissionEvent? get() = null
    val canHoldPosition: Boolean get() = canPatrol
    val isHoldPositionActive: Boolean get() = false
    val idleBuilderCount: Int get() = 0
    val hasAliveBuilder: Boolean get() = false
    val selectedBlueprintId: String? get() = null
    val selectedBlueprint: com.rustedwarfare.reforge.core.sim.ConstructionBlueprint?
        get() = selectedBlueprintId?.let { id -> observation.constructionBlueprints.firstOrNull { it.blueprintId == id } }
    val globalConstructionActions: List<ConstructionActionView> get() = emptyList()
    fun isUpgradedBlueprintTarget(typeId: String): Boolean = false
    fun isBlueprintPlaceableType(typeId: String): Boolean = false
    fun resolveBaseTierTypeId(typeId: String): String = typeId

    fun groupCount(index: Int): Int
    fun canCancelConstruction(): Boolean
    fun hasMaintainerInSelection(): Boolean
    fun hasPendingUnload(unitId: String? = selectedId): Boolean
    fun canTargetUnload(): Boolean
    fun selectedNuclearLauncher(): UnitObservation?
    fun isBuilding(typeId: String): Boolean
    fun isEmptyAttachmentModule(typeId: String): Boolean
    fun siteConstructionPrice(typeId: String): Long?
    fun stockpileCapacity(typeId: String): Int?
    fun isEnergyLocked(unit: UnitObservation): Boolean
    fun nominalIncome(typeId: String): Float?
    fun bunkerDeployedState(typeId: String): Boolean?
    fun nautilusSurfaceState(typeId: String): Boolean?
    fun isAfterburnBoosted(typeId: String): Boolean
    fun isAlliedPlayer(otherPlayerId: String): Boolean
    fun playerColorRgb(playerId: String): Int
    fun localizedUnitTitle(type: String, language: UiLanguage = UiStrings.currentLanguage, panel: Boolean = false): String
    fun localizedUnitDescription(type: String, language: UiLanguage = UiStrings.currentLanguage): String

    /** True iff this match has zero human seats and runs in pure all-AI offline spectator mode (`ENG-P024-009`). */
    val isAllAiSpectator: Boolean get() = false

    /** Active spectator perspective: `null` = full-map no-fog, non-null = that seat's authorized fog/vision. */
    val spectatorViewPlayerId: String? get() = null

    /** Ordered non-neutral participant player IDs for spectator perspective hot-switching. */
    val spectatorParticipantIds: List<String> get() = emptyList()

    /** Live read-only per-seat economy/army summary (non-empty only in pure all-AI spectator mode). */
    val spectatorScoreboard: List<SpectatorPlayerSummary> get() = emptyList()

    /** Authoritative net credits-per-second income for the active local player (`ENG-TEST015-002`). */
    val localIncomePerSecond: Double? get() = null
}
