package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.ai.AiPersonality
import com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory
import com.rustedwarfare.reforge.core.ai.BasicSkirmishAiController
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.SingleSelectionButton
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.client.save.LocalMatchState
import com.rustedwarfare.reforge.client.replay.RecordingPlan
import com.rustedwarfare.reforge.client.replay.ReplayPlaybackController
import com.rustedwarfare.reforge.client.replay.ReplaySpeed
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*

class SandboxSession internal constructor(
    scenario: Scenario,
    private val evidence: ClientEvidence = ClientEvidence.NONE,
    val options: SandboxOptions = SandboxOptions(),
    clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    val generation: Long = 1L,
    cameraCues: List<OfflineCameraCue> = emptyList(),
    singleSelectionButtons: Map<String, SingleSelectionButton> = emptyMap(),
    private val catalogAutoDrive: ScenarioCatalogEntry? = null,
    restored: RestoredMatch? = null,
    restoredView: com.rustedwarfare.reforge.client.save.SavedView? = null,
    recording: RecordingPlan? = null,
    private val playback: ReplayDriver? = null,
) : LiveSessionView, AutoCloseable {
    constructor(
        scenario: Scenario,
        evidence: ClientEvidence,
        options: SandboxOptions,
        clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    ) : this(scenario, evidence, options, clockMillis, 1L)

    internal val replayController: ReplayPlaybackController? = playback?.let { ReplayPlaybackController(it) }
    val isReplaySession: Boolean get() = replayController != null
    internal var onReplaySeeked: ((ReplayPlaybackController.SeekResult) -> Unit)? = null
    internal var onSoundBaselineRebind: ((AuthorizedSoundBatch) -> Unit)? = null

    internal val scenario: Scenario = playback?.scenario ?: restored?.scenario ?: scenario.copy(
        automaticVision = options.knowledgeRules(),
        nukesEnabled = options.nukesEnabled,
        matchRulesContract = if ("missionWin" in scenario.map.mapProperties) scenario.matchRulesContract
            else options.matchRulesContract ?: scenario.matchRulesContract,
    )
    private val liveCommandHost: OfflineSandboxHost? = if (replayController != null) null else restored?.let { requireNotNull(it.host) } ?: OfflineSandboxHost(
        this.scenario,
        options.deploymentEnabled && this.scenario.players.any { it.control == PlayerControl.LOCAL },
        generation,
        cameraCues,
    )
    private val commandHost: OfflineSandboxHost get() = replayController?.driver?.host ?: checkNotNull(liveCommandHost)
    private val context: SimulationContext get() = commandHost.context
    internal val commandContextInternal: SimulationContext get() = context
    internal val parallelAvoidanceBatches: Long get() = context.shardedAvoidanceStats().parallelBatches
    internal var avoidanceThreads: Int
        get() = context.kinematicsConfig.avoidanceThreads
        set(count) {
            if (count != avoidanceThreads) {
                context.configureKinematics(context.kinematicsConfig.copy(avoidanceThreads = count))
            }
        }

    private val commandWorld: WorldHandle get() = context.world
    internal val multiWorldState: MultiWorldSessionState = MultiWorldSessionState(this.scenario)
    private val cheatsBridge = SandboxCheatsBridge(commandHost, commandWorld, commandHost.generation, evidence, activeWorldIdProvider = { multiWorldState.activeWorldId }) { nextStep }

    val activeWorldId: String get() = multiWorldState.activeWorldId
    val isMultiWorld: Boolean get() = multiWorldState.isMultiWorld
    val subWorldIds: List<String> get() = multiWorldState.worldOrder
    val activeWorldRevision: Long get() = multiWorldState.activeWorldRevision
    val ownUnitsPresenceRevision: Long get() = multiWorldState.ownUnitsPresenceRevision
    val activeMapDefinition: com.rustedwarfare.reforge.core.content.MapDefinition get() = multiWorldState.activeMap()
    internal var mapSounds = emptyMap<String, com.rustedwarfare.reforge.core.content.MapPackageBinaryAsset>()
    internal var onStagesDestroyed: ((Set<String>) -> Unit)? = null
    internal var onActiveWorldChanged: ((previousWorldId: String, targetWorldId: String, focusPosition: Position?) -> Unit)? = null
    internal val refreshFrameAfterWorldSwitch: () -> Unit = {
        orderRipples.clear()
        menuObservation = null
        publishFrame()
    }

    val lastSandboxReceipt: SandboxCommandReceipt? get() = cheatsBridge.lastSandboxReceipt
    val sandboxCommandFeedback: String get() = cheatsBridge.sandboxCommandFeedback
    override val isAllAiSpectator: Boolean = playback != null || context.isPureAiSpectatorScenario
    val developerMode: Boolean = options.developerMode
    override val localPlayerId: String = if (isAllAiSpectator) {
        SimulationContext.SPECTATOR_VIEWER_ID
    } else {
        (restoredView?.localPlayerId ?: options.localPlayerId)?.takeIf { candidate ->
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
        this.scenario.players.map { it.playerId }.filterNot {
            com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(it)
        },
    )
    private var activeSpectatorViewPlayerId: String? = restoredView?.spectatorViewPlayerId
    override val spectatorViewPlayerId: String?
        get() = if (isAllAiSpectator) activeSpectatorViewPlayerId else null
    internal var cachedScoreboardSampleId: String? = null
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

    internal var cachedLocalIncomeSampleId: String? = null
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
        onSoundBaselineRebind?.invoke(consumeSilentSoundBaseline())
        feedback = if (playerId == null) "Spectator: Full Map" else "Spectator: $playerId"
        return true
    }

    fun setSpectatorPerspectiveBySlot(slotIndexZeroBased: Int): Boolean {
        val targetId = spectatorParticipantIds.getOrNull(slotIndexZeroBased) ?: return false
        return setSpectatorPerspective(targetId)
    }

    val canDeploy: Boolean get() = isOpen && playback == null && options.deploymentEnabled && !isAllAiSpectator

    internal val hasPendingRuntimeCameraMotions: Boolean
        get() = isOpen && commandHost.hasPendingRuntimeCameraMotions(observation.playerId)

    internal fun updateCamera(camera: OfflineCameraController) {
        val view = observation
        val motions = commandHost.takeCameraMotions(view.playerId)
        camera.advance(
            stepIndex = view.stepIndex,
            motions = motions,
            currentWorldId = { activeWorldId },
            onSwitchWorld = { wid -> switchActiveWorld(wid) },
            authorizedPosition = { id ->
                observation.units.firstOrNull { it.unitId == id && it.alive }?.position
            },
        )
    }

    internal fun clickCampaignButton(id: String) = apply(
        ScriptButtonAction(localState.nextActionId(), localPlayerId, id, context.world, nextStep, activeWorldId),
    )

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
    internal val projectileCountForProfiler: Int get() = if (isOpen) context.projectileCountForProfiler else 0
    internal val liveUnitCountForProfiler: Int
        get() = if (isOpen) context.liveUnitCountForProfiler else 0
    internal val activeFlowFieldCountForProfiler: Int
        get() = if (isOpen) context.activeFlowFieldCountForProfiler else 0
    internal val cachedFlowFieldCountForProfiler: Int
        get() = if (isOpen) context.cachedFlowFieldCountForProfiler else 0
    internal val frame: SandboxFrame get() = checkNotNull(latestFrame) { "Match is closed" }
    override val observation: PlayerObservation get() = frame.observation
    override val unitsById: Map<String, UnitObservation> get() = if (isOpen) frame.unitsById else emptyMap()
    internal val viewSnapshot: MatchViewSnapshot get() = this

    private val diagnosticTracker = DiagnosticSceneProjector.LiveTracker(this.scenario.unitDefinitions)
    internal val diagnosticScene: DiagnosticFrameScene
        get() = diagnosticTracker.updateAndProjectPlayer(observation)
    internal val debugMap: com.rustedwarfare.reforge.core.content.MapDefinition
        get() = activeMapDefinition

    private val actionCatalogue = ActionCatalogue(
        definitions = this.scenario.unitDefinitions,
        nukesEnabled = this.scenario.nukesEnabled,
        singleSelectionButtons = singleSelectionButtons,
        incomeMultiplier = this.scenario.matchRulesContract?.incomeMultiplier ?: 1f,
        unitLocalizedTexts = options.unitLocalizedTexts,
    )
    internal var menuObservation: PlayerObservation? = null
    private var menuSelectionRevision = -1L
    private var menu: ActionMenuView? = null
    val matchOutcome: MatchOutcomeObservation?
        get() = if (isOpen) observation.matchOutcome else null
    val isMatchFinished: Boolean
        get() = replayController?.ended ?: (matchOutcome?.isFinished == true)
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
        return apply(SurrenderAction(localState.nextActionId(), localPlayerId, context.world))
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

    internal val currentMenu: ActionMenuView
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

    internal val localState = LocalMatchState(commandHost, restoredView?.actionNumber ?: 0L)
    var nextStep = playback?.nextStep ?: restored?.nextStep ?: 0L
        internal set
    var isOpen = true
        private set
    var feedback = "Ready"
        private set
    private var rejectedFeedback = false
    internal var productionNotice: ProductionNotice? = null
        private set

    internal val selectionController: SelectionController = SelectionController(
        host = object : SelectionSessionHost {
            override val isOpen: Boolean get() = this@SandboxSession.isOpen
            override val canDeploy: Boolean get() = this@SandboxSession.canDeploy
            override val isPostMatchFullMapReplay: Boolean get() = this@SandboxSession.isPostMatchFullMapReplay
            override val isAllAiSpectator: Boolean get() = this@SandboxSession.isAllAiSpectator
            override val spectatorViewPlayerId: String? get() = this@SandboxSession.spectatorViewPlayerId
            override val activeWorldId: String get() = this@SandboxSession.activeWorldId
            override val isMultiWorld: Boolean get() = this@SandboxSession.isMultiWorld
            override val localPlayerId: String get() = this@SandboxSession.localPlayerId
            override val scenario: Scenario get() = this@SandboxSession.scenario
            override val renderResources: SandboxRenderResources get() = this@SandboxSession.renderResources
            override val world: WorldHandle get() = context.world
            override val frame: SandboxFrame get() = this@SandboxSession.frame
            override val observation: PlayerObservation get() = this@SandboxSession.observation
            override val evidence: ClientEvidence get() = this@SandboxSession.evidence
            override fun ownUnitsAcrossSubWorlds(): Map<String, OwnedUnitWorldLocator>? =
                if (this@SandboxSession.isMultiWorld && !this@SandboxSession.isAllAiSpectator) {
                    multiWorldState.allOwnUnitsAcrossWorlds()
                } else null
            override fun resolveRemoteGroupChase(memberIds: Collection<String>): RemoteGroupChaseTarget? =
                multiWorldState.resolveRemoteGroupChase(memberIds, this@SandboxSession.activeWorldId)
            override fun switchActiveWorldForGroupChase(targetWorldId: String, focusPosition: Position): Boolean =
                this@SandboxSession.switchActiveWorld(targetWorldId, focusPosition)
            override fun isControllable(unit: UnitObservation): Boolean = controllable(unit)
            override fun isAlliedPlayer(otherPlayerId: String): Boolean = this@SandboxSession.isAlliedPlayer(otherPlayerId)
            override fun isBuilding(typeId: String): Boolean = this@SandboxSession.isBuilding(typeId)
            override fun nextActionId(): String = localState.nextActionId()
            override fun submitAction(action: Action, deferPublish: Boolean): ActionResult = apply(action, deferPublish = deferPublish)
            override fun publishFrameNow() = publishFrame()
            override fun updateFeedback(message: String, rejected: Boolean) {
                this@SandboxSession.feedback = message
                this@SandboxSession.rejectedFeedback = rejected
            }
        },
        clockMillis = clockMillis,
    )

    internal val orderRipples = ArrayList<OrderRippleEffect>(16)

    internal fun emitOrderRipple(position: Position, kind: OrderRippleKind, nowNanos: Long = System.nanoTime()) =
        emitOrderRippleInternal(position, kind, nowNanos)

    internal fun activeOrderRipples(nowNanos: Long = System.nanoTime()): List<OrderRippleEffect> =
        activeOrderRipplesInternal(nowNanos)

    internal val orderDispatcher: MatchOrderDispatcher = MatchOrderDispatcher(
        host = object : OrderDispatcherHost {
            override val isOpen: Boolean get() = this@SandboxSession.isOpen
            override val localPlayerId: String get() = this@SandboxSession.localPlayerId
            override val scenario: Scenario get() = this@SandboxSession.scenario
            override val activeWorldId: String get() = this@SandboxSession.activeWorldId
            override val activeMap: com.rustedwarfare.reforge.core.content.MapDefinition get() = this@SandboxSession.activeMapDefinition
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
            override fun nextActionId(): String = localState.nextActionId()
            override fun requestGroupMove(members: Set<String>, target: Position, cohortEscort: Boolean): GroupMoveRequest? =
                context.requestGroupMove(localPlayerId, members, target, cohortEscort = cohortEscort)
            override fun requestFormationGroupMove(
                slotsByUnit: Map<String, Position>,
                midpoint: Position,
                cohortEscort: Boolean,
            ): GroupMoveRequest? =
                context.requestFormationGroupMove(localPlayerId, slotsByUnit, midpoint, cohortEscort = cohortEscort)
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
    override val hasAliveBuilder: Boolean
        get() = isOpen && !isAllAiSpectator && BlueprintPlanningModel.hasAliveBuilder(observation, localPlayerId, scenario.unitDefinitions)
    internal val availableConstruction: List<ConstructionActionView>
        get() = if (!isOpen || isAllAiSpectator) emptyList() else BlueprintPlanningModel.globalBuildCatalog(
            observation = observation,
            localPlayerId = localPlayerId,
            definitions = scenario.unitDefinitions,
            titleProvider = { typeId -> localizedUnitTitle(typeId, UiStrings.currentLanguage, panel = true) },
        ).filter { it.typeId !in observation.forbiddenBuildTypes }
    override fun isUpgradedBlueprintTarget(typeId: String): Boolean =
        BlueprintPlanningModel.isUpgradedTargetType(typeId, scenario.unitDefinitions)
    override fun resolveBaseTierTypeId(typeId: String): String =
        BlueprintPlanningModel.resolveBaseTierTypeId(typeId, scenario.unitDefinitions)
    override fun isBlueprintPlaceableType(typeId: String): Boolean =
        BlueprintPlanningModel.isBlueprintPlaceableType(typeId, scenario.unitDefinitions)
    override fun groupCount(index: Int): Int = selectionController.groupCount(index)

    internal val lastCommandBatch: SelectionCommandBatch? get() = orderDispatcher.lastCommandBatch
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
        val liveAllies = latestFrame?.observation?.alliedPlayerIds
        if (liveAllies != null && liveAllies.isNotEmpty()) {
            return otherPlayerId in liveAllies
        }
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
    val hasEconomicConstruction: Boolean = this.scenario.unitDefinitions.values.any { it.isEconomicBuilding }
    val selectedUnitInfo: String? get() = actionMenu.selectedUnitInfo
    override fun nominalIncome(typeId: String): Float? = actionCatalogue.nominalIncome(typeId)
    val totalNominalIncome: Float get() = actionMenu.totalNominalIncome

    private val activeAi = linkedMapOf<String, BasicSkirmishAiController>()
    internal val activeAiInternal: MutableMap<String, BasicSkirmishAiController> get() = activeAi
    internal val aiSummary = AiSummary(this, activeAi)

    internal var recorder: ReplayRecorder? = null
        private set

    private val registeredAiControllers: LinkedHashMap<String, String> = LinkedHashMap()
    val registeredAiControllerIds: Map<String, String>
        get() = java.util.Collections.unmodifiableMap(registeredAiControllers)

    init {
        try {
            for (player in this.scenario.players) {
                if (player.control != PlayerControl.AI) continue
                val difficulty = options.seatAiDifficulties[player.playerId]?.toCoreAiDifficulty()
                val style = options.seatAiPersonalities[player.playerId]?.resolve(this.scenario.aiWorldSeed()) ?: AiPersonality.BALANCED
                val controller = if (restored != null || playback != null) {
                    checkNotNull(context.aiControllerFor(commandWorld, player.playerId))
                } else {
                    BasicAiControllerFactory.create(difficulty, style).also {
                        context.registerAiController(commandWorld, player.playerId, it)
                    }
                }
                registeredAiControllers[player.playerId] = controller.id
                if (controller is BasicSkirmishAiController) activeAi[player.playerId] = controller
            }
            if (activeAi.isNotEmpty()) evidence.record("ai-seats") {
                mapOf(
                    "worldSeed" to this.scenario.aiWorldSeed(),
                    "seats" to activeAi.mapValues { (_, ai) -> ai.profile.difficulty.name + "/" + ai.profile.personality.name },
                )
            }
            if (playback == null) recorder = recording?.start(commandHost)
            if (playback == null && restored == null && catalogAutoDrive?.autoIssueOrdersInLiveSandbox == true) {
                catalogAutoDrive.issueOrders(context)
            }
            restoredView?.let { orderDispatcher.restoreUnloads(it.unloads) }
            if (this.scenario.isMultiWorld && !isAllAiSpectator && isOpen) {
                multiWorldState.refreshOwnUnitsAcrossWorlds(context.observeOwnUnitsAcrossSubWorlds(context.world, localPlayerId))
            }
            val initial = makeFrame()
            latestFrame = initial
            if (evidence.capturesObservations) diagnosticTracker.ingestPlayer(initial.observation)
            if (evidence.capturesObservations) evidence.recordObservation("initial", observation)
        } catch (failure: Exception) {
            // A restored host stays with its SavedGame until construction succeeds.
            if (restored == null) preserveFailure(failure) { commandHost.close() }
            isOpen = false
            throw failure
        }
    }

    val selectedFactoryQueue: FactoryQueueObservation? get() = actionMenu.factoryQueue
    val productionPrice: Long? get() = productionAction?.price
    internal val productionAction: ProductionActionView? get() = actionMenu.production.firstOrNull()
    internal val productionActions: List<ProductionActionView> get() = actionMenu.production
    fun produce(typeId: String? = actionMenu.production.firstOrNull()?.typeId): ActionResult? = orderDispatcher.produce(typeId)
    fun cancelProduction(
        typeId: String? = actionMenu.production.firstOrNull()?.typeId,
        singleFactoryOnly: Boolean = false,
    ): ActionResult? = orderDispatcher.cancelProduction(typeId, singleFactoryOnly = singleFactoryOnly)

    internal val constructionActions: List<ConstructionActionView> get() = actionMenu.construction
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
    internal fun previewConstruction(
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

    override fun stockpileCapacity(typeId: String): Int? = MultiWorldSessionHelpers.stockpileCapacity(scenario, typeId)
    override fun siteConstructionPrice(typeId: String): Long? = MultiWorldSessionHelpers.siteConstructionPrice(scenario, typeId)
    override fun isAfterburnBoosted(typeId: String): Boolean =
        scenario.unitDefinitions[typeId]?.afterburn?.boostedForm == typeId
    override fun bunkerDeployedState(typeId: String): Boolean? = MultiWorldSessionHelpers.bunkerDeployedState(scenario, typeId)
    override fun nautilusSurfaceState(typeId: String): Boolean? = MultiWorldSessionHelpers.nautilusSurfaceState(scenario, typeId)

    override fun isBuilding(typeId: String): Boolean = scenario.unitDefinitions[typeId]?.building != null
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
    override val canCohortCommand: Boolean get() = orderDispatcher.canCohortCommand
    override val pendingFullRallyMissionId: Long? get() = pendingFullRallyMissionId()
    override val activeCohortMissionSummary: CohortMissionSummary?
        get() = resolveActiveCohortMissionSummaryInternal()
    override val latestCohortMissionEvent: CohortMissionEvent?
        get() = recentCohortMissionEvent?.takeIf { observation.stepIndex - it.stepIndex <= 180L }
    internal var recentCohortMissionEvent: CohortMissionEvent? = null
    fun previewFormation(
        spec: FormationSpec,
        members: Set<String> = selectedIds,
    ): com.rustedwarfare.reforge.core.sim.tactics.FormationPlanResult =
        orderDispatcher.cohortDispatcher.previewFormation(spec, members)
    fun deployFormation(
        spec: FormationSpec,
        orderKind: UnitTaskKind = UnitTaskKind.MOVE,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = selectedIds,
    ): ActionResult? = orderDispatcher.cohortDispatcher.deployFormation(spec, orderKind, append, cohortEscort, members)
    fun rallyWait(
        position: Position,
        tier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = selectedIds,
    ): ActionResult? = orderDispatcher.cohortDispatcher.rallyWait(position, tier, append, cohortEscort, members)
    fun releaseRally(missionId: Long): ActionResult? = orderDispatcher.cohortDispatcher.releaseRally(missionId)
    fun pendingFullRallyMissionId(): Long? = resolvePendingFullRallyMissionIdInternal()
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
    internal fun previewGroundAction(name: String, target: Position): GroundActionPreview? =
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
            unit.alive && unit.canPickMount(true) && !scenario.unitDefinitions.getValue(unit.typeId).movement.unselectable &&
            unit.ownerPlayerId == localPlayerId &&
            scenario.players.any { it.playerId == localPlayerId && it.control == PlayerControl.LOCAL }

    fun commandTargetAt(position: Position): String? = selectionController.unitAt(position)
    fun command(position: Position, append: Boolean = false, cohortEscort: Boolean = false): ActionResult? =
        if (isAllAiSpectator) null else orderDispatcher.command(position, append, cohortEscort)

    private val nativeSounds by lazy {
        buildMap {
            fun bind(profile: com.rustedwarfare.reforge.core.content.FireSoundProfile?) {
                if (profile != null && profile.nativeChoices.isNotEmpty()) put(profile.eventId, profile.nativeChoices)
            }
            for (unit in scenario.unitDefinitions.values) {
                bind(unit.deathSound)
                bind(unit.combat?.fireSound)
                bind(unit.combat?.projectile?.hitSound)
                unit.combat?.namedWeapons?.ordered?.forEach { bind(it.fireSound) }
                unit.projectileTable.values.forEach { bind(it.hitSound) }
            }
        }
    }

    fun consumeSounds(listener: SoundListener): AuthorizedSoundBatch {
        val audienceId = when {
            activeSpectatorViewPlayerId != null -> activeSpectatorViewPlayerId!!
            !isAllAiSpectator -> localPlayerId
            else -> spectatorParticipantIds.firstOrNull() ?: scenario.players.first().playerId
        }
        return context.consumeSounds(context.world, audienceId, listener.copy(worldId = activeWorldId)).withLocalSamples(nativeSounds)
    }

    internal fun requiresPerStepObservation(hasScriptedCamera: Boolean): Boolean =
        evidence.capturesObservations || hasScriptedCamera || orderDispatcher.hasPendingUnloadTargets ||
            (canDeploy && cheatsBridge.hasDeployedProjectileEvidence)

    fun tick() = tick(publishRenderFrame = true)

    internal var hasUnpublishedStep = false

    fun tick(publishRenderFrame: Boolean) {
        val ctrl = replayController
        if (ctrl != null) {
            if (ctrl.ended) return
            if (!ctrl.shouldAdvanceOnClockSubstep()) return
            val effectivePublish = publishRenderFrame || requiresPerStepObservation(false)
            ctrl.advance(effectivePublish)
            nextStep = ctrl.nextStep
            hasUnpublishedStep = true
            if (!effectivePublish) return
            flushPendingRenderFrame()
            return
        }
        if (catalogAutoDrive?.autoIssueOrdersInLiveSandbox == true) {
            catalogAutoDrive.onStep(context, nextStep)
        }
        val saveDue = localState.saveDue(nextStep)
        val effectivePublish = publishRenderFrame || saveDue || requiresPerStepObservation(false)
        commandHost.advance(Step(nextStep, 1.0, "sim-tick"), materializeObservation = effectivePublish)
        recorder?.committed()
        nextStep++
        cheatsBridge.onTickAdvanced(canDeploy)
        hasUnpublishedStep = true
        if (!effectivePublish) return
        flushPendingRenderFrame()
        if (saveDue) localState.periodicSave?.invoke()
    }

    fun flushPendingRenderFrame() {
        if (!hasUnpublishedStep) return
        hasUnpublishedStep = false
        publishFrame()
        val ingestStart = System.nanoTime()
        if (playback == null) orderDispatcher.processPendingUnloadsAfterPublish()
        if (evidence.capturesObservations) diagnosticTracker.ingestPlayer(observation)
        lastPublishFrameNanos += (System.nanoTime() - ingestStart).coerceAtLeast(0L)
        orderDispatcher.recordImmobileRejections(observation.actionResults)
        if (observation.cohortMissionEvents.isNotEmpty()) {
            recentCohortMissionEvent = observation.cohortMissionEvents.last()
        }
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
        if (evidence.capturesObservations) evidence.recordObservation("step", observation)
    }

    fun select(position: Position) = selectionController.select(position, SelectionMode.REPLACE)
    internal fun select(position: Position, mode: SelectionMode = SelectionMode.REPLACE) = selectionController.select(position, mode)
    fun selectPrimary(unitId: String): Boolean = selectionController.selectPrimary(unitId)
    fun selectPrimaryByType(typeId: String): Boolean = selectionController.selectPrimaryByType(typeId)
    fun retainSelectedType(typeId: String): Boolean = selectionController.retainSelectedType(typeId)
    fun removeSelectedType(typeId: String): Boolean = selectionController.removeSelectedType(typeId)
    fun idleBuilderIds(): List<String> = selectionController.idleBuilderIds()
    fun selectNextIdleBuilder(): Position? = selectionController.selectNextIdleBuilder()
    fun selectAllCombatUnits(): Int = selectionController.selectAllCombatUnits()
    fun cyclePrimarySelection(): Boolean = selectionController.cyclePrimarySelection()
    fun findHomeFocusPosition(): Position? = selectionController.findHomeFocusPosition()
    internal fun selectVisibleSameTypeInBounds(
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

    internal fun queuedBuildGhostViews(): List<QueuedBuildGhostView> =
        SessionInspectionAndBlueprintFacade.queuedBuildGhostViews(this)

    internal val selectionControllerForExtensions: SelectionController get() = selectionController
    internal val orderDispatcherForExtensions: MatchOrderDispatcher get() = orderDispatcher

    internal val mapTileSizeForView: Pair<Int, Int>
        get() = activeMapDefinition.tileWidth to activeMapDefinition.tileHeight

    fun selectDeployedUnit(unitId: String): Boolean = selectionController.selectDeployedUnit(unitId)

    fun clearSelection() = selectionController.clearSelection()

    fun hasControllableSelection(): Boolean = !isAllAiSpectator && orderDispatcher.hasControllableSelection()

    /**
     * Context-aware smart touch tap state machine (`ADR-023` §5 / `UI-P006-002`):
     * Replaces legacy naive `tap()` with priority disambiguation across attack, transport boarding/loading,
     * builder repair/resume/expedite-blueprint, own unit toggle/double-tap same-type, move/rally, blueprint
     * selection, and empty-ground clear.
     */
    internal fun smartTouchTap(
        position: Position,
        append: Boolean = false,
        minWorldRadius: Double = 0.0,
        sameTypeViewportBounds: Pair<Position, Position>? = null,
    ): SmartTouchTapOutcome = SessionInspectionAndBlueprintFacade.smartTouchTap(
        session = this,
        selectionController = selectionController,
        orderDispatcher = orderDispatcher,
        position = position,
        append = append,
        minWorldRadius = minWorldRadius,
        sameTypeViewportBounds = sameTypeViewportBounds,
        onClearSelectionFeedback = {
            feedback = "No selection"
            rejectedFeedback = false
        },
    )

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

    internal fun selectBox(
        start: Position,
        end: Position,
        mode: SelectionMode = SelectionMode.REPLACE,
        selectionAtStart: Set<String> = selectedIds,
    ) = selectionController.selectBox(start, end, mode, selectionAtStart)

    private fun apply(action: Action, moveGroup: GroupMoveRequest? = null, deferPublish: Boolean = false): ActionResult {
        if (isAllAiSpectator) {
            return ActionResult.Rejected(action.actionId, SimulationError("spectator-readonly", "Spectator mode is read-only"))
        }
        if (!deferPublish && evidence.capturesObservations) evidence.recordObservation("before-action", observation)
        val result = when {
            moveGroup == null -> context.submit(action)
            action is MoveAction -> context.submitGroupMove(action, moveGroup)
            action is AttackMoveAction -> context.submitGroupAttackMove(action, moveGroup)
            action is PatrolAction -> context.submitGroupPatrol(action, moveGroup)
            action is RallyWaitAction -> context.submitGroupRallyWait(action, moveGroup)
            else -> context.submit(action)
        }
        if (!deferPublish) publishFrame()
        feedback = when (result) {
            is ActionResult.Rejected -> result.error.code
            is ActionResult.Accepted -> result.events.lastOrNull()?.kind ?: "Accepted"
        }
        rejectedFeedback = result is ActionResult.Rejected
        evidence.record("action") { SessionInspectionAndBlueprintFacade.actionEvidencePayload(action, result) }
        if (!deferPublish && evidence.capturesObservations) evidence.recordObservation("after-action", observation)
        return result
    }

    private fun makeFrame(): SandboxFrame {
        syncStageDirectory()
        val wid = activeWorldId
        val view = when {
            isAllAiSpectator -> {
                val targetSeat = activeSpectatorViewPlayerId
                if (targetSeat == null) {
                    context.observeSpectatorFullMap(context.world, null, wid)
                } else {
                    context.observePlayer(context.world, targetSeat, wid)
                }
            }
            isPostMatchFullMapReplay && context.observe().matchOutcome?.isFinished == true -> {
                context.observePostMatchFullMap(context.world, localPlayerId, wid)
            }
            else -> {
                context.observePlayer(context.world, localPlayerId, wid)
            }
        }
        val map = activeMapDefinition
        val knowledge = view.knowledge
        val ground = if (knowledge == null) {
            if (wid == scenario.defaultWorldId) staticGroundGids else map.groundGids
        } else null
        val previous = latestFrame
        if (previous != null && previous.hasSameTerrainBacking(map.widthTiles, map.heightTiles, knowledge, ground, wid)) {
            return previous.withObservation(view)
        }
        return SandboxFrame.fromAuthorized(view, map.widthTiles, map.heightTiles, knowledge, ground)
    }

    private fun publishFrame() {
        val observeStart = System.nanoTime()
        if (this.scenario.isMultiWorld && !isAllAiSpectator && isOpen) {
            multiWorldState.refreshOwnUnitsAcrossWorlds(context.observeOwnUnitsAcrossSubWorlds(context.world, localPlayerId))
        }
        val previousWorld = activeWorldId
        val next = makeFrame()
        latestFrame = next
        if (previousWorld != activeWorldId) {
            orderRipples.clear()
            menuObservation = null
            onActiveWorldChanged?.invoke(previousWorld, activeWorldId, null)
        }
        if (next.observation.stages.destroyed.isNotEmpty()) onStagesDestroyed?.invoke(next.observation.stages.destroyed)
        publishedFrameCount++
        val ownAcross = if (this.scenario.isMultiWorld && !isAllAiSpectator) context.livingOwnUnitIds(context.world, localPlayerId) else null
        if (selectionController.reconcile(next.observation, next.unitsById, ownAcross)) {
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
            if (evidence.capturesObservations) evidence.recordObservation("before-close", observation)
        } finally {
            if (replayController != null) replayController.close() else liveCommandHost?.close()
            cheatsBridge.clear()
            orderDispatcher.clear()
            isOpen = false
            multiWorldState.clear()
            onActiveWorldChanged = null
            onStagesDestroyed = null
            onReplaySeeked = null
            onSoundBaselineRebind = null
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

internal fun SandboxSession.prewarmNavigationTerrains() = commandContextInternal.prewarmNavigationTerrains()
