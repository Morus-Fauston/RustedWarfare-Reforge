package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.SingleSelectionButton
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path

data class ProductionActionView(
    val typeId: String,
    val title: String,
    val imagePath: Path,
    val totalFrames: Int,
    val price: Long,
    val rate: Float,
    val maximumHealth: Double?,
    val moveSpeed: Double,
    val count: Int,
    val progress: Float?,
    val affordable: Boolean,
    val durationSeconds: Double? = null,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
) {
    private var tooltipBuilder: (() -> String)? = null
    private var cachedTooltip: String? = null

    internal fun withLazyTooltip(builder: () -> String): ProductionActionView = apply {
        tooltipBuilder = builder
        cachedTooltip = null
    }

    val tooltip: String
        get() = cachedTooltip ?: (tooltipBuilder?.invoke() ?: "").also { cachedTooltip = it }
}

data class ProductionNotice(val text: String, val step: Long)
data class ConstructionActionView(
    val typeId: String,
    val title: String,
    val imagePath: Path,
    val price: Long,
    val maximumHealth: Double,
    val rate: Float,
    val panelTitle: String = title,
    val durationSeconds: Double? = null,
    val nominalIncome: Float? = null,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
) {
    private var tooltipBuilder: (() -> String)? = null
    private var cachedTooltip: String? = null

    internal fun withLazyTooltip(builder: () -> String): ConstructionActionView = apply {
        tooltipBuilder = builder
        cachedTooltip = null
    }

    val tooltip: String
        get() = cachedTooltip ?: (tooltipBuilder?.invoke() ?: "").also { cachedTooltip = it }
}

enum class PlacementState { CLEAR, BLOCKED, UNEXPLORED }
data class ConstructionPreview(
    val typeId: String,
    val position: Position,
    val state: PlacementState,
    val cells: List<Pair<Int, Int>>,
)

data class GroundActionPreview(
    val source: Position,
    val position: Position,
    val valid: Boolean,
    val minimumRange: Double = 260.0,
    val maximumRange: Double = 9999.0,
    val areaRadius: Double = 250.0,
    val rejection: String? = null,
)

class SandboxSession(
    scenario: Scenario,
    private val evidence: ClientEvidence = ClientEvidence.NONE,
    val options: SandboxOptions = SandboxOptions(),
    clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    val generation: Long = 1L,
    cameraCues: List<OfflineCameraCue> = emptyList(),
    singleSelectionButtons: Map<String, SingleSelectionButton> = emptyMap(),
    private val catalogAutoDrive: ScenarioCatalogEntry? = null,
) : MatchViewSnapshot, AutoCloseable {
    constructor(
        scenario: Scenario,
        evidence: ClientEvidence,
        options: SandboxOptions,
        clockMillis: () -> Long,
    ) : this(scenario, evidence, options, clockMillis, 1L)

    private val scenario: Scenario = scenario.copy(
        automaticVision = options.knowledgeRules(),
        nukesEnabled = options.nukesEnabled,
        matchRulesContract = options.matchRulesContract ?: scenario.matchRulesContract,
    )
    private val commandHost = OfflineSandboxHost(this.scenario, options.deploymentEnabled, generation, cameraCues)
    private val context = commandHost.context
    private val commandWorld = context.world
    private val cheatsBridge = SandboxCheatsBridge(commandHost, commandWorld, generation, evidence) { nextStep }

    val lastSandboxReceipt: SandboxCommandReceipt? get() = cheatsBridge.lastSandboxReceipt
    val sandboxCommandFeedback: String get() = cheatsBridge.sandboxCommandFeedback
    override val isAllAiSpectator: Boolean = context.isPureAiSpectatorScenario
    val developerMode: Boolean = options.developerMode
    override val localPlayerId: String = if (isAllAiSpectator) {
        SimulationContext.SPECTATOR_VIEWER_ID
    } else {
        options.localPlayerId?.takeIf { candidate ->
            this.scenario.players.any { it.playerId == candidate }
        } ?: this.scenario.players.firstOrNull { it.control == PlayerControl.LOCAL }?.playerId
            ?: this.scenario.players.first().playerId
    }
    override val seatDisplayNames: Map<String, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(options.seatDisplayNames))
    val hasConstructorDefinitions: Boolean = this.scenario.unitDefinitions.values.any { it.builder != null }
    val hasProductionDefinitions: Boolean = this.scenario.unitDefinitions.values.any { it.production != null }
    val renderResources: SandboxRenderResources = SandboxRenderResources.from(this.scenario)
        .withPlayerColorOverrides(options.playerColorOverrides, if (isAllAiSpectator) null else localPlayerId)
    override val spectatorParticipantIds: List<String> = java.util.Collections.unmodifiableList(
        this.scenario.players.map { it.playerId }.filterNot { it.equals("neutral", ignoreCase = true) },
    )
    private var activeSpectatorViewPlayerId: String? = null
    override val spectatorViewPlayerId: String?
        get() = if (isAllAiSpectator) activeSpectatorViewPlayerId else null
    private var cachedScoreboardSampleId: String? = null
    private var cachedScoreboard: List<SpectatorPlayerSummary> = emptyList()
    override val spectatorScoreboard: List<SpectatorPlayerSummary>
        get() {
            if (!isOpen || !isAllAiSpectator) return emptyList()
            val curSampleId = latestFrame?.observation?.sampleId
            if (curSampleId != null && curSampleId == cachedScoreboardSampleId) {
                return cachedScoreboard
            }
            val fresh = context.observeSpectatorScoreboard(context.world)
            cachedScoreboardSampleId = curSampleId
            cachedScoreboard = fresh
            return fresh
        }

    private var cachedLocalIncomeSampleId: String? = null
    private var cachedLocalIncomePerSecond: Double? = null
    override val localIncomePerSecond: Double?
        get() {
            if (!isOpen || isAllAiSpectator) return null
            val curSampleId = latestFrame?.observation?.sampleId
            if (curSampleId != null && curSampleId == cachedLocalIncomeSampleId) {
                return cachedLocalIncomePerSecond
            }
            val fresh = context.observePlayerIncomePerSecond(context.world, localPlayerId)
            cachedLocalIncomeSampleId = curSampleId
            cachedLocalIncomePerSecond = fresh
            return fresh
        }

    /**
     * Switches live perspective in pure all-AI offline spectator mode (`ENG-P024-009`):
     * `null` = real-time full-map no-fog; non-null = authorized effective vision of that seat.
     * Strictly no-op when a human player is participating (`isAllAiSpectator == false`).
     */
    fun setSpectatorPerspective(playerId: String?): Boolean {
        if (!isOpen || !isAllAiSpectator) return false
        if (playerId != null && playerId !in spectatorParticipantIds) return false
        if (activeSpectatorViewPlayerId == playerId) return true
        activeSpectatorViewPlayerId = playerId
        menuObservation = null
        publishFrame()
        feedback = if (playerId == null) "Spectator: Full Map" else "Spectator: $playerId"
        return true
    }

    fun setSpectatorPerspectiveBySlot(slotIndexZeroBased: Int): Boolean {
        val targetId = spectatorParticipantIds.getOrNull(slotIndexZeroBased) ?: return false
        return setSpectatorPerspective(targetId)
    }

    val canDeploy: Boolean get() = isOpen && options.deploymentEnabled && !isAllAiSpectator

    internal fun prewarmNavigationTerrains() {
        context.prewarmNavigationTerrains()
    }

    internal fun updateCamera(camera: OfflineCameraController) {
        val view = observation
        camera.advance(view.stepIndex, commandHost.takeCameraMotions(view.playerId)) { id ->
            view.units.firstOrNull { it.unitId == id && it.alive }?.position
        }
    }

    fun submitSandboxCommand(text: String): SandboxCommandReceipt = cheatsBridge.submitCommand(text)
    fun submitSandboxBatch(batch: SandboxCommand.SpawnBatch): SandboxCommandReceipt = cheatsBridge.submitBatch(batch)
    fun submitSandboxProjectiles(batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt = cheatsBridge.submitProjectiles(batch)
    internal fun submitSandboxProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt =
        cheatsBridge.submitProjectiles(requestId, batch)
    internal fun sandboxReceipt(sequence: Long): SandboxCommandReceipt? = cheatsBridge.receipt(sequence)

    private val staticGroundGids: IntArray = this.scenario.map.groundGids
    private var latestFrame: SandboxFrame? = null
    internal var publishedFrameCount: Long = 0L
        private set
    internal val materializedObservationCountForTest: Long
        get() = context.materializedObservationCount
    internal val simHotspotCollector: SimHotspotCollector =
        SimHotspotCollector().also { context.hotspotCollector = it }
    internal var lastPublishFrameNanos: Long = 0L
        private set
    internal val liveUnitCountForProfiler: Int
        get() = if (isOpen) context.liveUnitCountForProfiler else 0
    internal val activeFlowFieldCountForProfiler: Int
        get() = if (isOpen) context.activeFlowFieldCountForProfiler else 0
    internal val cachedFlowFieldCountForProfiler: Int
        get() = if (isOpen) context.cachedFlowFieldCountForProfiler else 0
    val frame: SandboxFrame get() = checkNotNull(latestFrame) { "Match is closed" }
    override val observation: PlayerObservation get() = frame.observation
    override val unitsById: Map<String, UnitObservation> get() = if (isOpen) frame.unitsById else emptyMap()
    val viewSnapshot: MatchViewSnapshot get() = this

    private val diagnosticTracker = DiagnosticSceneProjector.LiveTracker(this.scenario.unitDefinitions)
    internal val diagnosticScene: DiagnosticFrameScene
        get() = diagnosticTracker.updateAndProjectPlayer(observation)
    internal val debugMap: com.rustedwarfare.reforge.core.content.MapDefinition
        get() = scenario.map
    internal fun unitDefinitionForView(typeId: String): com.rustedwarfare.reforge.core.content.UnitDefinition? =
        scenario.unitDefinitions[typeId]
    internal fun movementCollisionForView(unit: UnitObservation): MovementCollisionShape? =
        DiagnosticSceneProjector.mobileShapeForView(unit, scenario.unitDefinitions)
    internal fun hasContactLayerForView(unit: UnitObservation): Boolean =
        DiagnosticSceneProjector.hasContactLayerForView(unit, scenario.unitDefinitions)

    private val actionCatalogue = ActionCatalogue(
        definitions = this.scenario.unitDefinitions,
        nukesEnabled = this.scenario.nukesEnabled,
        singleSelectionButtons = singleSelectionButtons,
        incomeMultiplier = this.scenario.matchRulesContract?.incomeMultiplier ?: 1f,
        unitLocalizedTexts = options.unitLocalizedTexts,
    )
    private var menuObservation: PlayerObservation? = null
    private var menuSelectionRevision = -1L
    private var menu: ActionMenuView? = null
    val matchOutcome: MatchOutcomeObservation?
        get() = if (isOpen) observation.matchOutcome else null
    val isMatchFinished: Boolean
        get() = matchOutcome?.isFinished == true
    val isLocalPlayerEliminated: Boolean
        get() = !isAllAiSpectator &&
            scenario.players.any { it.playerId == localPlayerId && it.control == PlayerControl.LOCAL } &&
            matchOutcome?.statusOf(localPlayerId) == MatchPlayerStatus.ELIMINATED
    var isPostMatchFullMapReplay: Boolean = false
        private set
    override val canSurrender: Boolean
        get() = isOpen &&
            !isPostMatchFullMapReplay &&
            !isMatchFinished &&
            !isLocalPlayerEliminated &&
            scenario.matchRulesContract?.let { it.winMode != MatchWinMode.SANDBOX } == true &&
            scenario.players.any { it.playerId == localPlayerId && it.control == PlayerControl.LOCAL }

    fun surrender(): ActionResult? {
        if (!canSurrender) return null
        return apply(SurrenderAction("click-${++actionNumber}", localPlayerId, context.world))
    }

    fun enterPostMatchFullMapReplay(): Boolean {
        if (!isOpen || !isMatchFinished) return false
        if (!isPostMatchFullMapReplay) {
            isPostMatchFullMapReplay = true
            menuObservation = null
            publishFrame()
        }
        return true
    }

    override val actionMenu: ActionMenuView
        get() {
            if (!isOpen) return ActionMenuView()
            val curFrame = frame
            val view = curFrame.observation
            if (menuObservation !== view || menuSelectionRevision != selectionRevision) {
                val localGameplayActive = !isPostMatchFullMapReplay && !isMatchFinished && !isLocalPlayerEliminated &&
                    scenario.players.any { it.playerId == localPlayerId && it.control == PlayerControl.LOCAL }
                menu = actionCatalogue.menu(
                    view = view,
                    ids = selectedIds,
                    primary = selectedId,
                    localControl = localGameplayActive,
                    maintenance = scenario.maintenanceContract != null,
                    unitsById = curFrame.unitsById,
                )
                menuObservation = view
                menuSelectionRevision = selectionRevision
            }
            return checkNotNull(menu)
        }

    private var actionNumber = 0L
    var nextStep = 0L
        private set
    var isOpen = true
        private set
    var feedback = "Ready"
        private set
    private var rejectedFeedback = false
    var productionNotice: ProductionNotice? = null
        private set

    internal val selectionController: SelectionController = SelectionController(
        host = object : SelectionSessionHost {
            override val isOpen: Boolean get() = this@SandboxSession.isOpen
            override val canDeploy: Boolean get() = this@SandboxSession.canDeploy
            override val isPostMatchFullMapReplay: Boolean get() = this@SandboxSession.isPostMatchFullMapReplay
            override val isAllAiSpectator: Boolean get() = this@SandboxSession.isAllAiSpectator
            override val spectatorViewPlayerId: String? get() = this@SandboxSession.spectatorViewPlayerId
            override val localPlayerId: String get() = this@SandboxSession.localPlayerId
            override val scenario: Scenario get() = this@SandboxSession.scenario
            override val renderResources: SandboxRenderResources get() = this@SandboxSession.renderResources
            override val world: WorldHandle get() = context.world
            override val frame: SandboxFrame get() = this@SandboxSession.frame
            override val observation: PlayerObservation get() = this@SandboxSession.observation
            override val evidence: ClientEvidence get() = this@SandboxSession.evidence
            override fun isControllable(unit: UnitObservation): Boolean = controllable(unit)
            override fun isAlliedPlayer(otherPlayerId: String): Boolean = this@SandboxSession.isAlliedPlayer(otherPlayerId)
            override fun isBuilding(typeId: String): Boolean = this@SandboxSession.isBuilding(typeId)
            override fun nextActionId(): String = "click-${++actionNumber}"
            override fun submitAction(action: Action, deferPublish: Boolean): ActionResult = apply(action, deferPublish = deferPublish)
            override fun publishFrameNow() = publishFrame()
            override fun updateFeedback(message: String, rejected: Boolean) {
                this@SandboxSession.feedback = message
                this@SandboxSession.rejectedFeedback = rejected
            }
        },
        clockMillis = clockMillis,
    )

    private val orderRipples = ArrayList<OrderRippleEffect>(16)

    fun emitOrderRipple(
        position: Position,
        kind: OrderRippleKind,
        nowNanos: Long = System.nanoTime(),
    ) {
        if (!position.x.isFinite() || !position.y.isFinite()) return
        if (orderRipples.size >= 16) {
            orderRipples.removeAt(0)
        }
        orderRipples.add(OrderRippleEffect(position.x, position.y, kind, nowNanos))
    }

    fun activeOrderRipples(nowNanos: Long = System.nanoTime()): List<OrderRippleEffect> {
        if (orderRipples.isEmpty()) return emptyList()
        var idx = 0
        while (idx < orderRipples.size) {
            val r = orderRipples[idx]
            val ageSec = (nowNanos - r.createdAtNanos).coerceAtLeast(0L) / 1_000_000_000f
            if (ageSec >= r.durationSec) {
                orderRipples.removeAt(idx)
            } else {
                idx++
            }
        }
        return orderRipples
    }

    internal val orderDispatcher: MatchOrderDispatcher = MatchOrderDispatcher(
        host = object : OrderDispatcherHost {
            override val isOpen: Boolean get() = this@SandboxSession.isOpen
            override val localPlayerId: String get() = this@SandboxSession.localPlayerId
            override val scenario: Scenario get() = this@SandboxSession.scenario
            override val world: WorldHandle get() = context.world
            override val frame: SandboxFrame get() = this@SandboxSession.frame
            override val observation: PlayerObservation get() = this@SandboxSession.observation
            override val actionMenu: ActionMenuView get() = this@SandboxSession.actionMenu
            override val selectedId: String? get() = this@SandboxSession.selectedId
            override val selectedIds: Set<String> get() = this@SandboxSession.selectedIds
            override val selectedBlueprintId: String? get() = this@SandboxSession.selectedBlueprintId
            override val selectionRevision: Long get() = this@SandboxSession.selectionRevision
            override val nextStep: Long get() = this@SandboxSession.nextStep
            override val feedback: String get() = this@SandboxSession.feedback
            override val rejectedFeedback: Boolean get() = this@SandboxSession.rejectedFeedback
            override val evidence: ClientEvidence get() = this@SandboxSession.evidence
            override fun isControllable(unit: UnitObservation): Boolean = controllable(unit)
            override fun unitTitle(typeId: String): String = this@SandboxSession.unitTitle(typeId)
            override fun unitAt(position: Position, selectionOnly: Boolean): String? =
                selectionController.unitAt(position, selectionOnly)
            override fun clearSelection() = selectionController.clearSelection()
            override fun clearBlueprintSelection() = selectionController.clearBlueprintSelection()
            override fun nextActionId(): String = "click-${++actionNumber}"
            override fun requestGroupMove(members: Set<String>, target: Position, cohortEscort: Boolean): GroupMoveRequest? =
                context.requestGroupMove(localPlayerId, members, target, cohortEscort = cohortEscort)
            override fun submitAction(action: Action, moveGroup: GroupMoveRequest?, deferPublish: Boolean): ActionResult =
                apply(action, moveGroup, deferPublish)
            override fun publishFrameNow() = publishFrame()
            override fun updateFeedback(message: String, rejected: Boolean) {
                this@SandboxSession.feedback = message
                this@SandboxSession.rejectedFeedback = rejected
            }
            override fun emitOrderRipple(position: Position, kind: OrderRippleKind) {
                this@SandboxSession.emitOrderRipple(position, kind)
            }
        },
    )

    override val selectedId: String? get() = selectionController.selectedId
    override val selectedIds: Set<String> get() = selectionController.selectedIds
    override val selectedBlueprintId: String? get() = selectionController.selectedBlueprintId
    override val selectionRevision: Long get() = selectionController.selectionRevision
    override val groupCountsRevision: Long get() = selectionController.groupCountsRevision
    fun selectBlueprint(blueprintId: String?): Boolean = selectionController.selectBlueprint(blueprintId)
    override val hasAliveBuilder: Boolean
        get() = isOpen && !isAllAiSpectator && BlueprintPlanningModel.hasAliveBuilder(observation, localPlayerId, scenario.unitDefinitions)
    override val globalConstructionActions: List<ConstructionActionView>
        get() = if (!isOpen || isAllAiSpectator) emptyList() else BlueprintPlanningModel.globalBuildCatalog(
            observation = observation,
            localPlayerId = localPlayerId,
            definitions = scenario.unitDefinitions,
            titleProvider = { typeId -> localizedUnitTitle(typeId, UiStrings.currentLanguage, panel = true) },
        )
    override fun isUpgradedBlueprintTarget(typeId: String): Boolean =
        BlueprintPlanningModel.isUpgradedTargetType(typeId, scenario.unitDefinitions)
    override fun resolveBaseTierTypeId(typeId: String): String =
        BlueprintPlanningModel.resolveBaseTierTypeId(typeId, scenario.unitDefinitions)
    override fun isBlueprintPlaceableType(typeId: String): Boolean =
        BlueprintPlanningModel.isBlueprintPlaceableType(typeId, scenario.unitDefinitions)
    fun blueprintAt(
        position: Position,
        minWorldRadius: Double = 0.0,
    ): com.rustedwarfare.reforge.core.sim.ConstructionBlueprint? =
        if (!isOpen) null else BlueprintPlanningModel.blueprintAt(observation, scenario.unitDefinitions, position, minWorldRadius)
    fun destroyedRuinAt(
        position: Position,
        minWorldRadius: Double = 0.0,
    ): com.rustedwarfare.reforge.core.sim.DestroyedBuildingRecord? =
        if (!isOpen) null else BlueprintPlanningModel.destroyedRuinAt(observation, scenario.unitDefinitions, position, minWorldRadius)
    fun extractBlueprintStamp(a: Position, b: Position): BlueprintStampTemplate? =
        if (!isOpen) null else BlueprintPlanningModel.extractBlueprintStamp(observation, localPlayerId, scenario.unitDefinitions, a, b)
    fun previewBlueprintStamp(template: BlueprintStampTemplate, cursor: Position, forceBaseTier: Boolean): BlueprintStampPreview? =
        if (!isOpen) null else BlueprintPlanningModel.previewBlueprintStamp(observation, scenario.unitDefinitions, template, cursor, forceBaseTier)
    fun previewBlueprint(typeId: String, order: Position, checkQueuedSelfOverlap: Boolean = true): ConstructionPreview? =
        orderDispatcher.previewBlueprint(typeId, order, checkQueuedSelfOverlap)
    fun placeBlueprints(placements: List<com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest>): ActionResult? =
        if (isAllAiSpectator) null else orderDispatcher.placeBlueprints(placements)
    fun cancelBlueprints(
        blueprintIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
    ): ActionResult? = if (isAllAiSpectator) null else orderDispatcher.cancelBlueprints(blueprintIds, areaMin, areaMax)
    fun expediteBlueprint(blueprintId: String, builderUnitIds: List<String>, append: Boolean = false): ActionResult? =
        if (isAllAiSpectator) null else orderDispatcher.expediteBlueprint(blueprintId, builderUnitIds, append)
    fun rebuildDestroyed(
        recordIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
        forceBaseTier: Boolean = false,
    ): ActionResult? = if (isAllAiSpectator) null else orderDispatcher.rebuildDestroyed(recordIds, areaMin, areaMax, forceBaseTier)
    fun eraseDestroyedRecords(
        recordIds: Set<String> = emptySet(),
        areaMin: Position? = null,
        areaMax: Position? = null,
    ): ActionResult? = if (isAllAiSpectator) null else orderDispatcher.eraseDestroyedRecords(recordIds, areaMin, areaMax)
    fun deleteSelected(): ActionResult? = if (isAllAiSpectator) null else orderDispatcher.deleteSelected()
    fun isEmptyOrBuildersOnlySelection(): Boolean =
        isOpen && BlueprintPlanningModel.isEmptyOrBuildersOnly(selectedIds, frame.unitsById, localPlayerId, scenario.unitDefinitions)
    fun saveGroup(index: Int) = selectionController.saveGroup(index)
    fun appendGroup(index: Int) = selectionController.appendGroup(index)
    fun stealGroup(index: Int, appendToTarget: Boolean = false) = selectionController.stealGroup(index, appendToTarget)
    override fun groupCount(index: Int): Int = selectionController.groupCount(index)
    fun recallGroup(index: Int, additive: Boolean = false): Position? = selectionController.recallGroup(index, additive)

    val lastCommandBatch: SelectionCommandBatch? get() = orderDispatcher.lastCommandBatch
    val lastProductionPartialShortFunds: Boolean get() = orderDispatcher.lastProductionPartialShortFunds
    val lastUpgradePartialShortFunds: Boolean get() = orderDispatcher.lastUpgradePartialShortFunds
    override fun hasPendingUnload(unitId: String?): Boolean = orderDispatcher.hasPendingUnload(unitId)
    override fun canTargetUnload(): Boolean = orderDispatcher.canTargetUnload()
    internal val hasRallyCapableFactorySelected: Boolean get() = orderDispatcher.hasRallyCapableFactorySelected()
    val moveArrivalMarker: MoveArrival? get() = orderDispatcher.moveArrivalMarker
    internal val selectedMoveArrivals: List<MoveArrival> get() = orderDispatcher.selectedArrivals
    val playerFeedback: String get() = orderDispatcher.playerFeedback

    internal fun unitTitle(type: String) = actionCatalogue.title(type)
    override fun localizedUnitTitle(type: String, language: UiLanguage, panel: Boolean): String =
        actionCatalogue.localizedTitle(type, language, panel)
    override fun localizedUnitDescription(type: String, language: UiLanguage): String =
        actionCatalogue.localizedDescription(type, language)
    override fun isAlliedPlayer(otherPlayerId: String): Boolean {
        if (isAllAiSpectator) return false
        if (otherPlayerId == localPlayerId) return true
        val ownTeam = scenario.players.firstOrNull { it.playerId == localPlayerId }?.teamId ?: return false
        val otherTeam = scenario.players.firstOrNull { it.playerId == otherPlayerId }?.teamId ?: return false
        return ownTeam == otherTeam
    }
    override fun playerColorRgb(playerId: String): Int = renderResources.playerColorRgb(playerId)
    fun playerDisplayName(playerId: String, language: UiLanguage = UiStrings.currentLanguage): String {
        seatDisplayNames[playerId]?.takeIf(String::isNotBlank)?.let { return it }
        val num = playerId.removePrefix("p").removePrefix("P").toIntOrNull()
        return if (num != null) UiStrings.format("playerSlot", "N" to num, language = language) else playerId
    }
    fun friendlyGuardTargetAt(position: Position): String? = selectionController.friendlyGuardTargetAt(position)
    override fun isEmptyAttachmentModule(typeId: String): Boolean = scenario.unitDefinitions[typeId]?.attachmentModule?.empty == true
    val hasEconomicConstruction: Boolean get() = scenario.unitDefinitions.containsKey("extractorT1")
    val selectedUnitInfo: String? get() = actionMenu.selectedUnitInfo
    override fun nominalIncome(typeId: String): Float? = actionCatalogue.nominalIncome(typeId)
    val totalNominalIncome: Float get() = actionMenu.totalNominalIncome

    private val registeredAiControllers: LinkedHashMap<String, String> = LinkedHashMap()
    val registeredAiControllerIds: Map<String, String>
        get() = java.util.Collections.unmodifiableMap(registeredAiControllers)

    init {
        try {
            for (player in this.scenario.players) {
                if (player.control != PlayerControl.AI) continue
                val difficulty = options.seatAiDifficulties[player.playerId]?.toCoreAiDifficulty()
                val controller = BasicAiControllerFactory.create(difficulty)
                context.registerAiController(commandWorld, player.playerId, controller)
                registeredAiControllers[player.playerId] = controller.id
            }
            if (catalogAutoDrive?.autoIssueOrdersInLiveSandbox == true) {
                catalogAutoDrive.issueOrders(context)
            }
            val initial = makeFrame()
            latestFrame = initial
            diagnosticTracker.ingestPlayer(initial.observation)
            capture("initial")
        } catch (failure: Exception) {
            context.close()
            isOpen = false
            throw failure
        }
    }

    val selectedFactoryQueue: FactoryQueueObservation? get() = actionMenu.factoryQueue
    val productionPrice: Long? get() = productionAction?.price
    val productionAction: ProductionActionView? get() = actionMenu.production.firstOrNull()
    val productionActions: List<ProductionActionView> get() = actionMenu.production
    fun produce(typeId: String? = actionMenu.production.firstOrNull()?.typeId): ActionResult? = orderDispatcher.produce(typeId)
    fun cancelProduction(
        typeId: String? = actionMenu.production.firstOrNull()?.typeId,
        singleFactoryOnly: Boolean = false,
    ): ActionResult? = orderDispatcher.cancelProduction(typeId, singleFactoryOnly = singleFactoryOnly)

    val constructionActions: List<ConstructionActionView> get() = actionMenu.construction
    val canMaintain: Boolean get() = actionMenu.canMaintain
    val canRepair: Boolean get() = actionMenu.canRepair
    val selectedWorkerQueueText: String? get() = actionMenu.workerQueueText

    fun reclaimTargetAt(position: Position): String? = orderDispatcher.reclaimTargetAt(position)
    fun reclaim(position: Position, append: Boolean = false): ActionResult? = orderDispatcher.reclaim(position, append)
    fun reclaim(targetUnitId: String, append: Boolean = false): ActionResult? = orderDispatcher.reclaim(targetUnitId, append)
    fun repairTargetAt(position: Position): String? = orderDispatcher.repairTargetAt(position)
    fun repair(targetUnitId: String, append: Boolean = false): ActionResult? = orderDispatcher.repair(targetUnitId, append)
    fun build(
        typeId: String,
        position: Position,
        append: Boolean = false,
        checkQueuedSelfOverlap: Boolean = false,
        clearSelectionOnSingle: Boolean = !append,
    ): ActionResult? = orderDispatcher.build(typeId, position, append, checkQueuedSelfOverlap, clearSelectionOnSingle)

    @JvmOverloads
    fun previewConstruction(
        typeId: String,
        order: Position,
        checkQueuedSelfOverlap: Boolean = true,
        replacingSelectedQueue: Boolean = false,
    ): ConstructionPreview? = orderDispatcher.previewConstruction(typeId, order, checkQueuedSelfOverlap, replacingSelectedQueue)

    val selectedUpgrades: List<com.rustedwarfare.reforge.core.content.UpgradeActionProfile>
        get() = java.util.Collections.unmodifiableList(actionMenu.upgrades.map { it.profile })
    val selectedUpgradeQueue: UpgradeQueueObservation? get() = actionMenu.upgradeQueue
    val economicUpgradeTooltip: String?
        get() = actionMenu.upgrades.singleOrNull()?.takeIf { it.kind == UpgradePresentationKind.ECONOMIC }?.tooltip
    fun upgrade(actionKey: String): ActionResult? = orderDispatcher.upgrade(actionKey)
    fun cancelUpgrade(actionKey: String, singleUnitOnly: Boolean = false): ActionResult? =
        orderDispatcher.cancelUpgrade(actionKey, singleUnitOnly = singleUnitOnly)
    override fun canCancelConstruction(): Boolean = orderDispatcher.canCancelConstruction()
    fun cancelConstruction(): ActionResult? = orderDispatcher.cancelConstruction()

    override fun stockpileCapacity(typeId: String): Int? {
        val def = scenario.unitDefinitions[typeId] ?: return null
        def.nuclearSilo?.kind?.let { kind ->
            return when (kind) {
                com.rustedwarfare.reforge.core.content.NuclearSiloKind.LAUNCHER -> 4
                com.rustedwarfare.reforge.core.content.NuclearSiloKind.INTERCEPTOR -> 12
            }
        }
        def.customActions?.actions?.firstOrNull { it.ammoProduction != null }?.ammoProduction?.let {
            return it.queueLimit
        }
        if (def.attachmentModule?.interception != null) {
            return 12
        }
        return null
    }

    override fun siteConstructionPrice(typeId: String): Long? {
        val def = scenario.unitDefinitions[typeId] ?: return null
        return def.siteConstruction?.price
            ?: def.construction?.price
            ?: def.build?.price
            ?: scenario.maintenanceContract?.basePrices?.get(typeId)
    }

    override fun isAfterburnBoosted(typeId: String): Boolean =
        scenario.unitDefinitions[typeId]?.afterburn?.boostedForm == typeId

    override fun bunkerDeployedState(typeId: String): Boolean? {
        val actions = scenario.unitDefinitions[typeId]?.customActions?.actions ?: return null
        if (actions.any { it.name == "undeploy" && it.visible }) return true
        if (actions.any { it.name == "deploy" && it.visible }) return false
        return null
    }

    override fun nautilusSurfaceState(typeId: String): Boolean? {
        val actions = scenario.unitDefinitions[typeId]?.customActions?.actions ?: return null
        if (typeId.startsWith("nautilusSubmarine")) {
            if (actions.any { it.name == "dive" && it.visible }) return true
            if (actions.any { it.name == "surface" && it.visible }) return false
        }
        return null
    }

    override fun isBuilding(typeId: String): Boolean = scenario.unitDefinitions[typeId]?.building != null
    internal fun unitDisplayRadius(typeId: String): Double = scenario.unitDefinitions[typeId]?.displayRadius ?: 20.0
    internal fun isBuilderType(typeId: String): Boolean = scenario.unitDefinitions[typeId]?.builder != null
    override fun hasMaintainerInSelection(): Boolean = orderDispatcher.hasSelectedMaintainer()
    override fun selectedNuclearLauncher(): UnitObservation? =
        if (selectedIds.size > 1) nuclearLaunchMember(observation, selectedIds)
        else selectedId?.let { frame.unitsById[it] }
    override fun isEnergyLocked(unit: UnitObservation): Boolean =
        unit.energy?.recharging == true || unit.pointDefense?.exhausted == true

    fun move(position: Position, cohortEscort: Boolean = false, append: Boolean = false): ActionResult? =
        orderDispatcher.move(position, cohortEscort, append)
    override val canAttackMove: Boolean get() = orderDispatcher.canAttackMove
    override val canGuard: Boolean get() = orderDispatcher.canGuard
    override val canFormationMove: Boolean get() = orderDispatcher.canFormationMove
    override val canPatrol: Boolean get() = orderDispatcher.canPatrol
    override val canHoldPosition: Boolean get() = orderDispatcher.canHoldPosition
    override val isHoldPositionActive: Boolean get() = orderDispatcher.isHoldPositionActive
    override val idleBuilderCount: Int get() = selectionController.idleBuilderCount()
    fun attackMove(
        position: Position,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = selectedIds,
    ): ActionResult? = orderDispatcher.attackMove(position, append, cohortEscort, members)
    fun guard(
        targetPosition: Position? = null,
        targetUnitId: String? = null,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = selectedIds,
    ): ActionResult? = orderDispatcher.guard(targetPosition, targetUnitId, append, cohortEscort, members)
    fun patrol(
        position: Position,
        append: Boolean,
        members: Set<String> = selectedIds,
        cohortEscort: Boolean = false,
    ): ActionResult? = orderDispatcher.patrol(position, append, members, cohortEscort)
    fun stop(): ActionResult? = orderDispatcher.stop()
    fun holdPosition(members: Set<String> = selectedIds): ActionResult? = orderDispatcher.holdPosition(members)
    fun unitAction(name: String, cancelQueued: Boolean = false, target: Position? = null): ActionResult? =
        orderDispatcher.unitAction(name, cancelQueued, target)
    fun previewGroundAction(name: String, target: Position): GroundActionPreview? =
        orderDispatcher.previewGroundAction(name, target)
    internal fun groundTargetRejected(reason: String) {
        feedback = reason
        rejectedFeedback = true
    }
    fun submarineDepth(surface: Boolean): ActionResult? = orderDispatcher.submarineDepth(surface)
    fun amphibiousFlight(flying: Boolean): ActionResult? = orderDispatcher.amphibiousFlight(flying)
    fun unload(unloading: Boolean): ActionResult? = orderDispatcher.unload(unloading)
    fun unloadAt(position: Position, append: Boolean = false): ActionResult? = orderDispatcher.unloadAt(position, append)

    private fun controllable(unit: UnitObservation): Boolean =
        !isAllAiSpectator && !isPostMatchFullMapReplay && !isMatchFinished && !isLocalPlayerEliminated &&
            unit.alive && unit.attachment == null && unit.ownerPlayerId == localPlayerId &&
            scenario.players.any { it.playerId == localPlayerId && it.control == PlayerControl.LOCAL }

    fun commandTargetAt(position: Position): String? = selectionController.unitAt(position)
    fun command(position: Position, append: Boolean = false, cohortEscort: Boolean = false): ActionResult? =
        if (isAllAiSpectator) null else orderDispatcher.command(position, append, cohortEscort)

    fun consumeSounds(listener: SoundListener): AuthorizedSoundBatch {
        val audienceId = when {
            activeSpectatorViewPlayerId != null -> activeSpectatorViewPlayerId!!
            !isAllAiSpectator -> localPlayerId
            else -> spectatorParticipantIds.firstOrNull() ?: scenario.players.first().playerId
        }
        return context.consumeSounds(context.world, audienceId, listener)
    }

    internal fun requiresPerStepObservation(hasScriptedCamera: Boolean): Boolean =
        evidence.capturesObservations || hasScriptedCamera || orderDispatcher.hasPendingUnloadTargets ||
            (canDeploy && cheatsBridge.hasDeployedProjectileEvidence)

    fun tick() = tick(publishRenderFrame = true)

    private var hasUnpublishedStep = false

    fun tick(publishRenderFrame: Boolean) {
        if (catalogAutoDrive?.autoIssueOrdersInLiveSandbox == true) {
            catalogAutoDrive.onStep(context, nextStep)
        }
        val effectivePublish = publishRenderFrame || requiresPerStepObservation(false)
        commandHost.advance(Step(nextStep, 1.0, "sim-tick"), materializeObservation = effectivePublish)
        nextStep++
        cheatsBridge.onTickAdvanced(canDeploy)
        hasUnpublishedStep = true
        if (!effectivePublish) return
        flushPendingRenderFrame()
    }

    fun flushPendingRenderFrame() {
        if (!hasUnpublishedStep) return
        hasUnpublishedStep = false
        publishFrame()
        val ingestStart = System.nanoTime()
        orderDispatcher.processPendingUnloadsAfterPublish()
        diagnosticTracker.ingestPlayer(observation)
        lastPublishFrameNanos += (System.nanoTime() - ingestStart).coerceAtLeast(0L)
        orderDispatcher.recordImmobileRejections(observation.actionResults)
        if (observation.events.isNotEmpty()) {
            observation.events.lastOrNull { it.kind == "unit-produced" }?.let { event ->
                event.unitId?.let { frame.unitsById[it] }?.takeIf { it.ownerPlayerId == observation.playerId }?.let { unit ->
                    productionNotice = ProductionNotice("${unitTitle(unit.typeId)} created", observation.stepIndex)
                }
            }
            if (!rejectedFeedback) {
                val missingDestinations = observation.events.count { it.kind == "group-destination-unavailable" }
                if (missingDestinations > 0) feedback = "No destination for $missingDestinations"
                else observation.events.lastOrNull()?.let { feedback = it.kind }
            }
        }
        capture("step")
    }

    fun select(position: Position, mode: SelectionMode = SelectionMode.REPLACE) = selectionController.select(position, mode)
    fun selectPrimary(unitId: String): Boolean = selectionController.selectPrimary(unitId)
    fun selectPrimaryByType(typeId: String): Boolean = selectionController.selectPrimaryByType(typeId)
    fun retainSelectedType(typeId: String): Boolean = selectionController.retainSelectedType(typeId)
    fun removeSelectedType(typeId: String): Boolean = selectionController.removeSelectedType(typeId)
    fun idleBuilderIds(): List<String> = selectionController.idleBuilderIds()
    fun selectNextIdleBuilder(): Position? = selectionController.selectNextIdleBuilder()
    fun selectAllCombatUnits(): Int = selectionController.selectAllCombatUnits()
    fun cyclePrimarySelection(): Boolean = selectionController.cyclePrimarySelection()
    fun findHomeFocusPosition(): Position? = selectionController.findHomeFocusPosition()
    fun selectVisibleSameTypeInBounds(
        typeId: String,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        mode: SelectionMode = SelectionMode.REPLACE,
    ): Int = selectionController.selectVisibleSameTypeInBounds(typeId, minX, maxX, minY, maxY, mode)

    fun hasSelectedQueuedBuildTasks(): Boolean {
        if (!isOpen || selectedIds.isEmpty()) return false
        return observation.units.any { u ->
            u.alive && u.ownerPlayerId == localPlayerId && u.unitId in selectedIds &&
                u.tasks.any { it.kind == UnitTaskKind.BUILD }
        }
    }

    fun queuedBuildGhostViews(): List<QueuedBuildGhostView> {
        if (!isOpen) return emptyList()
        val out = ArrayList<QueuedBuildGhostView>()
        for (u in observation.units) {
            if (!u.alive || u.ownerPlayerId != localPlayerId) continue
            var qIdx = 0
            for (task in u.tasks) {
                if (task.kind != UnitTaskKind.BUILD) continue
                val bType = task.buildingTypeId ?: continue
                val pos = task.snappedBuildPosition(scenario.unitDefinitions) ?: task.target ?: continue
                out += QueuedBuildGhostView(
                    builderUnitId = u.unitId,
                    builderPosition = u.position,
                    queueIndex = qIdx++,
                    buildingTypeId = bType,
                    position = pos,
                    displayRadius = displayRadiusForView(bType),
                    blueprintId = task.blueprintId,
                )
            }
        }
        return out
    }

    internal fun displayRadiusForView(typeId: String): Double =
        renderResources.units[typeId]?.displayRadius ?: (scenario.unitDefinitions[typeId]?.radius ?: 16.0)

    internal val mapTileSizeForView: Pair<Int, Int>
        get() = scenario.map.tileWidth to scenario.map.tileHeight

    internal fun typeAttackOrRepairRange(typeId: String): Pair<Double, Double>? {
        val def = scenario.unitDefinitions[typeId] ?: return null
        val combat = def.combat
        if (combat != null) {
            var maxR = combat.attackRange
            var minR = 0.0
            combat.namedWeapons?.byName?.values?.forEach { w ->
                val wMax = w.maximumRange ?: combat.attackRange
                if (w.canShoot && wMax > maxR) maxR = wMax
                if (w.canShoot && w.minimumRange > minR) minR = w.minimumRange
            }
            def.customActions?.actions?.forEach { a ->
                val gl = a.groundLaunch
                if (gl != null && gl.range > maxR) maxR = gl.range
            }
            if (def.nuclearSilo?.kind == com.rustedwarfare.reforge.core.content.NuclearSiloKind.LAUNCHER) {
                minR = 260.0
                if (maxR < 9999.0) maxR = 9999.0
            }
            if (maxR > 0.0) return minR to maxR
        }
        val repair = def.builder?.range?.toDouble()
        if (repair != null && repair > 0.0 && def.building != null) {
            return 0.0 to repair
        }
        def.pointDefense?.takeIf { it.authored && it.range > 0.0 }?.let { pd ->
            return 0.0 to pd.range
        }
        return null
    }

    internal fun unitAttackRange(unit: UnitObservation): Pair<Double, Double>? {
        var best: Pair<Double, Double>? = typeAttackOrRepairRange(unit.typeId)
        unit.attachmentOverview?.slots?.forEach { slot ->
            val slotRange = typeAttackOrRepairRange(slot.typeId)
            val curBest = best
            if (slotRange != null && (curBest == null || slotRange.second > curBest.second)) {
                best = slotRange
            }
        }
        return best
    }

    internal fun resolveTaskTargetPosition(
        task: UnitTask,
        visibleById: Map<String, UnitObservation>,
    ): Position? = when (task.kind) {
        UnitTaskKind.BUILD -> task.snappedBuildPosition(scenario.unitDefinitions) ?: task.target
        UnitTaskKind.ATTACK,
        UnitTaskKind.CONSTRUCT,
        UnitTaskKind.RECLAIM,
        UnitTaskKind.LOAD_INTO,
        UnitTaskKind.LOAD_UP,
        -> task.targetUnitId?.let { visibleById[it]?.position } ?: task.target
        UnitTaskKind.GUARD -> task.targetUnitId?.let { visibleById[it]?.position } ?: task.target
        UnitTaskKind.MOVE,
        UnitTaskKind.ATTACK_MOVE,
        UnitTaskKind.PATROL,
        UnitTaskKind.UNLOAD,
        -> task.target
    }

    fun selectDeployedUnit(unitId: String): Boolean = selectionController.selectDeployedUnit(unitId)

    fun clearSelection() = selectionController.clearSelection()

    fun hasControllableSelection(): Boolean = !isAllAiSpectator && orderDispatcher.hasControllableSelection()

    internal fun touchUnitAt(position: Position, minWorldRadius: Double = 0.0): String? =
        selectionController.unitAt(position, selectionOnly = true, minWorldRadius = minWorldRadius)

    /** True when a short touch tap on [target] would issue a smart command rather than select [target] (so 0.40s long-press inspects/re-selects it). */
    internal fun isTouchInspectableCommandTarget(target: UnitObservation): Boolean {
        if (!hasControllableSelection()) return false
        if (target.ownerPlayerId != localPlayerId) return true
        return orderDispatcher.canBoardOwnTransport(target) ||
            orderDispatcher.hasSelectedTransportForUnit(target) ||
            orderDispatcher.canMaintainOrResumeTarget(target)
    }

    /**
     * Context-aware smart touch tap state machine (`ADR-023` §5 / `UI-P006-002`):
     * Replaces legacy naive `tap()` with priority disambiguation across attack, transport boarding/loading,
     * builder repair/resume/expedite-blueprint, own unit toggle/double-tap same-type, move/rally, blueprint
     * selection, and empty-ground clear.
     */
    fun smartTouchTap(
        position: Position,
        append: Boolean = false,
        minWorldRadius: Double = 0.0,
        sameTypeViewportBounds: Pair<Position, Position>? = null,
    ): SmartTouchTapOutcome {
        if (!isOpen) return SmartTouchTapOutcome.NO_OP
        val hitId = selectionController.unitAt(position, selectionOnly = true, minWorldRadius = minWorldRadius)
        val hitUnit = hitId?.let { frame.unitsById[it]?.takeIf { u -> u.alive } }
        val hitBp = if (hitUnit == null) blueprintAt(position, minWorldRadius = minWorldRadius) else null
        val controllableSel = hasControllableSelection()

        if (controllableSel) {
            if (hitUnit != null) {
                if (hitUnit.ownerPlayerId != localPlayerId) {
                    if (!isAlliedPlayer(hitUnit.ownerPlayerId)) {
                        if (orderDispatcher.hasArmedSelected()) {
                            val res = orderDispatcher.commandSmartTarget(position, target = hitUnit, hitBlueprintId = null, append = append)
                            val accepted = orderDispatcher.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                            return if (accepted > 0) SmartTouchTapOutcome.ATTACK_ORDERED else SmartTouchTapOutcome.ORDER_REJECTED
                        }
                        selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
                        return SmartTouchTapOutcome.SELECTED_UNIT
                    }
                    // Allied teammate: repair if eligible builder selected, else inspect
                    if (orderDispatcher.canMaintainOrResumeTarget(hitUnit)) {
                        val res = orderDispatcher.commandSmartTarget(position, target = hitUnit, hitBlueprintId = null, append = append)
                        val accepted = orderDispatcher.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                        return if (accepted > 0) SmartTouchTapOutcome.ORDER_ISSUED else SmartTouchTapOutcome.ORDER_REJECTED
                    }
                    selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
                    return SmartTouchTapOutcome.SELECTED_UNIT
                }
                // Own unit hit while own controllable selection active
                if (orderDispatcher.canBoardOwnTransport(hitUnit) ||
                    orderDispatcher.hasSelectedTransportForUnit(hitUnit) ||
                    orderDispatcher.canMaintainOrResumeTarget(hitUnit)
                ) {
                    val res = orderDispatcher.commandSmartTarget(position, target = hitUnit, hitBlueprintId = null, append = append)
                    val accepted = orderDispatcher.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                    return if (accepted > 0) SmartTouchTapOutcome.ORDER_ISSUED else SmartTouchTapOutcome.ORDER_REJECTED
                }
                if (append) {
                    selectionController.selectUnitById(hitUnit.unitId, SelectionMode.TOGGLE, position)
                    return SmartTouchTapOutcome.SELECTED_UNIT
                }
                if (sameTypeViewportBounds != null) {
                    val (tl, br) = sameTypeViewportBounds
                    selectVisibleSameTypeInBounds(
                        typeId = hitUnit.typeId,
                        minX = tl.x,
                        maxX = br.x,
                        minY = tl.y,
                        maxY = br.y,
                        mode = SelectionMode.REPLACE,
                    )
                    return SmartTouchTapOutcome.SELECTED_SAME_TYPE
                }
                selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
                return SmartTouchTapOutcome.SELECTED_UNIT
            }
            if (hitBp != null) {
                if (orderDispatcher.selectedExpediteBuilderIds().isNotEmpty()) {
                    val res = orderDispatcher.commandSmartTarget(position, target = null, hitBlueprintId = hitBp.blueprintId, append = append)
                    return if (res is ActionResult.Accepted) SmartTouchTapOutcome.ORDER_ISSUED else SmartTouchTapOutcome.ORDER_REJECTED
                }
                selectBlueprint(hitBp.blueprintId)
                return SmartTouchTapOutcome.SELECTED_BLUEPRINT
            }
            // Empty ground with own controllable selection
            if (orderDispatcher.hasMovableSelected() || orderDispatcher.hasRallyCapableFactorySelected()) {
                val res = orderDispatcher.commandSmartTarget(position, target = null, hitBlueprintId = null, append = append)
                val accepted = orderDispatcher.lastCommandBatch?.accepted ?: if (res is ActionResult.Accepted) 1 else 0
                return if (accepted > 0) SmartTouchTapOutcome.ORDER_ISSUED else SmartTouchTapOutcome.ORDER_REJECTED
            }
            selectionController.clearSelection()
            feedback = "No selection"
            rejectedFeedback = false
            return SmartTouchTapOutcome.CLEARED_SELECTION
        }

        // Empty selection or non-controllable (enemy / blueprint / spectator) selection
        if (hitUnit != null) {
            selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
            return SmartTouchTapOutcome.SELECTED_UNIT
        }
        if (hitBp != null) {
            selectBlueprint(hitBp.blueprintId)
            return SmartTouchTapOutcome.SELECTED_BLUEPRINT
        }
        if (selectedIds.isNotEmpty() || selectedBlueprintId != null) {
            selectionController.clearSelection()
            feedback = "No selection"
            rejectedFeedback = false
            return SmartTouchTapOutcome.CLEARED_SELECTION
        }
        return SmartTouchTapOutcome.NO_OP
    }

    /** Long-press (`0.40s`) inspect/re-select override for enemy units, own transports, and pending blueprints. */
    fun touchLongPressInspect(position: Position, minWorldRadius: Double = 0.0): Boolean {
        if (!isOpen) return false
        val hitId = selectionController.unitAt(position, selectionOnly = true, minWorldRadius = minWorldRadius)
        val hitUnit = hitId?.let { frame.unitsById[it]?.takeIf { u -> u.alive } }
        if (hitUnit != null) {
            selectionController.selectUnitById(hitUnit.unitId, SelectionMode.REPLACE, position)
            return true
        }
        val hitBp = blueprintAt(position, minWorldRadius = minWorldRadius)
        if (hitBp != null) {
            return selectBlueprint(hitBp.blueprintId)
        }
        return false
    }

    fun tap(position: Position) {
        smartTouchTap(position)
    }

    fun selectBox(
        start: Position,
        end: Position,
        mode: SelectionMode = SelectionMode.REPLACE,
        selectionAtStart: Set<String> = selectedIds,
    ) = selectionController.selectBox(start, end, mode, selectionAtStart)

    internal fun sandboxPickTargetAt(position: Position, requiresHealth: Boolean): String? =
        selectionController.sandboxPickTargetAt(position, requiresHealth)

    private fun apply(action: Action, moveGroup: GroupMoveRequest? = null, deferPublish: Boolean = false): ActionResult {
        if (isAllAiSpectator) {
            return ActionResult.Rejected(action.actionId, SimulationError("spectator-readonly", "Spectator mode is read-only"))
        }
        if (!deferPublish) capture("before-action")
        val result = when {
            moveGroup == null -> context.submit(action)
            action is MoveAction -> context.submitGroupMove(action, moveGroup)
            action is AttackMoveAction -> context.submitGroupAttackMove(action, moveGroup)
            else -> context.submit(action)
        }
        if (!deferPublish) publishFrame()
        feedback = when (result) {
            is ActionResult.Rejected -> result.error.code
            is ActionResult.Accepted -> result.events.lastOrNull()?.kind ?: "Accepted"
        }
        rejectedFeedback = result is ActionResult.Rejected
        evidence.record("action") {
            mapOf(
                "type" to action.javaClass.simpleName,
                "actorPlayerId" to action.actorPlayerId,
                "unitId" to action.unitId,
                "target" to when (action) {
                    is MoveAction -> action.target.fields()
                    is AttackMoveAction -> action.target.fields()
                    is GuardAction -> action.target?.fields()
                    is PatrolAction -> action.target.fields()
                    is BuildAction -> action.target.fields()
                    is UnloadAction -> action.target?.fields()
                    is UnitAction -> action.target?.fields()
                    else -> null
                },
                "append" to when (action) {
                    is MoveAction -> action.append.takeIf { it }
                    is AttackMoveAction -> action.append
                    is GuardAction -> action.append
                    is AttackAction -> action.append.takeIf { it }
                    is PatrolAction -> action.append
                    is BuildAction -> action.append
                    is ResumeConstructionAction -> action.append
                    is RepairUnitAction -> action.append
                    is ReclaimUnitAction -> action.append
                    is LoadAction -> action.append.takeIf { it }
                    is UnloadAction -> action.append.takeIf { it }
                    else -> null
                },
                "targetUnitId" to when (action) {
                    is AttackAction -> action.targetUnitId
                    is GuardAction -> action.targetUnitId
                    is ResumeConstructionAction -> action.targetUnitId
                    is RepairUnitAction -> action.targetUnitId
                    is ReclaimUnitAction -> action.targetUnitId
                    is LoadAction -> action.targetUnitId
                    else -> null
                },
                "upgradeId" to when (action) {
                    is UpgradeAction -> action.upgradeId
                    is CancelUpgradeAction -> action.upgradeId
                    else -> null
                },
                "result" to result.fields(),
            ) + (if (action is BuildAction) mapOf("buildingTypeId" to action.buildingTypeId) else emptyMap()) +
                (if (action is SubmarineDepthAction) mapOf("surface" to action.surface) else emptyMap()) +
                (if (action is AmphibiousFlightAction) mapOf("flying" to action.flying) else emptyMap()) +
                (if (action is UnitAction) mapOf("actionName" to action.actionName, "cancelQueued" to action.cancelQueued) else emptyMap()) +
                (if (action is LoadAction) mapOf("direction" to action.direction.name) else emptyMap()) +
                (if (action is UnloadAction) mapOf("unloading" to action.unloading) else emptyMap()) +
                (if ((action is MoveAction && action.cohortEscort) ||
                        (action is AttackMoveAction && action.cohortEscort) ||
                        (action is GuardAction && action.cohortEscort)
                    ) mapOf("cohortEscort" to true) else emptyMap()
                )
        }
        if (!deferPublish) capture("after-action")
        return result
    }

    private fun capture(phase: String) {
        if (evidence.capturesObservations) evidence.recordObservation(phase, observation)
    }

    private fun makeFrame(): SandboxFrame {
        val view = when {
            isAllAiSpectator -> {
                val targetSeat = activeSpectatorViewPlayerId
                if (targetSeat == null) {
                    context.observeSpectatorFullMap(context.world, null)
                } else {
                    context.observePlayer(context.world, targetSeat)
                }
            }
            isPostMatchFullMapReplay && context.observe().matchOutcome?.isFinished == true -> {
                context.observePostMatchFullMap(context.world, localPlayerId)
            }
            else -> {
                context.observePlayer(context.world, localPlayerId)
            }
        }
        val map = scenario.map
        val knowledge = view.knowledge
        val ground = if (knowledge == null) staticGroundGids else null
        val previous = latestFrame
        if (previous != null && previous.hasSameTerrainBacking(map.widthTiles, map.heightTiles, knowledge, ground)) {
            return previous.withObservation(view)
        }
        return SandboxFrame.fromAuthorized(view, map.widthTiles, map.heightTiles, knowledge, ground)
    }

    private fun publishFrame() {
        val observeStart = System.nanoTime()
        val next = makeFrame()
        latestFrame = next
        publishedFrameCount++
        if (selectionController.reconcile(next.observation, next.unitsById)) {
            feedback = "No selection"
        }
        lastPublishFrameNanos += (System.nanoTime() - observeStart).coerceAtLeast(0L)
    }

    internal fun drainPublishFrameNanos(): Long {
        val ns = lastPublishFrameNanos
        lastPublishFrameNanos = 0L
        return ns
    }

    override fun close() {
        if (!isOpen) return
        try {
            capture("before-close")
        } finally {
            commandHost.close()
            cheatsBridge.clear()
            orderDispatcher.clear()
            isOpen = false
            selectionController.clearAll()
            latestFrame = null
            diagnosticTracker.reset()
            menuObservation = null
            menu = null
            productionNotice = null
            feedback = "Match closed"
        }
        evidence.record("closed") { emptyMap() }
    }
}

data class SelectionCommandMember(val unitId: String, val result: ActionResult)

class SelectionCommandBatch(members: List<SelectionCommandMember>, val skipped: Int) {
    val members: List<SelectionCommandMember> = java.util.Collections.unmodifiableList(ArrayList(members))
    val accepted: Int get() = members.count { it.result is ActionResult.Accepted }
    val rejected: Int get() = members.count { it.result is ActionResult.Rejected }
    val withoutDestination: Int get() = members.count { member ->
        (member.result as? ActionResult.Accepted)?.events?.any { it.kind == "group-destination-unavailable" } == true
    }
    val dispatched: Int get() = accepted - withoutDestination
    val queueFull: Int get() = members.count { member ->
        (member.result as? ActionResult.Accepted)?.events?.any { it.kind == "construction-queue-full" } == true
    }
    val added: Int get() = accepted - queueFull
}
