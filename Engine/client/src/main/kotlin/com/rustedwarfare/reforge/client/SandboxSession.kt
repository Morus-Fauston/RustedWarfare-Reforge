package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.content.SingleSelectionButton
import com.rustedwarfare.reforge.core.content.siteConstruction
import java.util.UUID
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
    val tooltip: String = "",
    val durationSeconds: Double? = null,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
)

data class ProductionNotice(val text: String, val step: Long)
data class ConstructionActionView(
    val typeId: String,
    val title: String,
    val imagePath: Path,
    val price: Long,
    val maximumHealth: Double,
    val rate: Float,
    val panelTitle: String = title,
    val tooltip: String = "",
    val durationSeconds: Double? = null,
    val nominalIncome: Float? = null,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
)
enum class PlacementState { CLEAR, BLOCKED, UNEXPLORED }
data class ConstructionPreview(val typeId: String, val position: Position, val state: PlacementState,
    val cells: List<Pair<Int, Int>>)
data class GroundActionPreview(val source: Position, val position: Position, val valid: Boolean,
    val minimumRange: Double = 260.0, val maximumRange: Double = 9999.0, val areaRadius: Double = 250.0,
    val rejection: String? = null)

class SandboxSession(scenario: Scenario, private val evidence: ClientEvidence = ClientEvidence.NONE,
                     val options: SandboxOptions = SandboxOptions(),
                     clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
                     val generation: Long = 1L,
                     cameraCues: List<OfflineCameraCue> = emptyList(),
                     singleSelectionButtons: Map<String, SingleSelectionButton> = emptyMap()) : AutoCloseable {
    constructor(scenario: Scenario, evidence: ClientEvidence, options: SandboxOptions, clockMillis: () -> Long) :
        this(scenario, evidence, options, clockMillis, 1L)

    private val scenario: Scenario = scenario.copy(
        automaticVision = options.knowledgeRules(),
        nukesEnabled = options.nukesEnabled,
        matchRulesContract = options.matchRulesContract ?: scenario.matchRulesContract,
    )
    val localPlayerId: String = options.localPlayerId?.takeIf { candidate ->
        this.scenario.players.any { it.playerId == candidate }
    } ?: this.scenario.players.firstOrNull { it.control == PlayerControl.LOCAL }?.playerId
        ?: this.scenario.players.first().playerId
    val seatDisplayNames: Map<String, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(options.seatDisplayNames))
    val hasConstructorDefinitions: Boolean = this.scenario.unitDefinitions.values.any { it.builder != null }
    val hasProductionDefinitions: Boolean = this.scenario.unitDefinitions.values.any { it.production != null }
    val renderResources: SandboxRenderResources = SandboxRenderResources.from(this.scenario)
        .withPlayerColorOverrides(options.playerColorOverrides, localPlayerId)
    private val commandHost = OfflineSandboxHost(this.scenario, options.deploymentEnabled, generation, cameraCues)
    private val context = commandHost.context
    private val commandWorld = context.world
    private var commandSequence = 0L
    private val pendingSandboxRequests = linkedMapOf<Long, SandboxCommandRequest>()
    private val bridgeSequences = linkedMapOf<String, Long>()
    private val deployedProjectileIds = linkedSetOf<Long>()
    var lastSandboxReceipt: SandboxCommandReceipt? = null
        private set
    var sandboxCommandFeedback: String = SandboxCommands.HELP
        private set
    val canDeploy: Boolean get() = isOpen && options.deploymentEnabled

    internal fun prewarmNavigationTerrains() {
        context.prewarmNavigationTerrains()
    }

    internal fun updateCamera(camera: OfflineCameraController) {
        val view = observation
        camera.advance(view.stepIndex, commandHost.takeCameraMotions(view.playerId)) { id ->
            view.units.firstOrNull { it.unitId == id && it.alive }?.position
        }
    }

    fun submitSandboxCommand(text: String): SandboxCommandReceipt = submitSandboxRequest { sequence ->
        SandboxCommandRequest(sequence, commandWorld, generation, text)
    }

    fun submitSandboxBatch(batch: SandboxCommand.SpawnBatch): SandboxCommandReceipt = submitSandboxRequest { sequence ->
        SandboxCommandRequest(sequence, commandWorld, generation, batch)
    }

    fun submitSandboxProjectiles(batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt = submitSandboxRequest { sequence ->
        SandboxCommandRequest(sequence, commandWorld, generation, batch)
    }

    internal fun submitSandboxProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt {
        val sequence = bridgeSequences[requestId]
        if (sequence != null) return commandHost.submit(SandboxCommandRequest(sequence, commandWorld, generation, batch))
        val receipt = submitSandboxProjectiles(batch)
        if (receipt.status == SandboxCommandStatus.QUEUED || commandHost.receipt(receipt.sequence) != null)
            bridgeSequences[requestId] = receipt.sequence
        return receipt
    }

    private fun submitSandboxRequest(requestFor: (Long) -> SandboxCommandRequest): SandboxCommandReceipt {
        commandSequence = Math.incrementExact(commandSequence)
        val request = requestFor(commandSequence)
        val result = commandHost.submit(request)
        if (result.status == SandboxCommandStatus.QUEUED) pendingSandboxRequests[result.sequence] = request
        recordSandboxReceipt(request, result)
        return result
    }

    private fun recordSandboxReceipt(request: SandboxCommandRequest, result: SandboxCommandReceipt) {
        lastSandboxReceipt = result
        deployedProjectileIds.addAll(result.projectileIds.values)
        val funding = result.credits
        val unitChange = result.unitChange
        sandboxCommandFeedback = when (result.status) {
            SandboxCommandStatus.HELP -> SandboxCommands.HELP
            SandboxCommandStatus.QUEUED -> "Queued for next simulation step"
            SandboxCommandStatus.APPLIED -> when {
                funding != null -> "Credits for ${funding.playerId} ${funding.before} to ${funding.after}"
                unitChange?.destroyed == true -> "Destroyed ${unitChange.unitId}"
                unitChange != null -> "Health for ${unitChange.unitId} ${unitChange.healthBefore} to ${unitChange.healthAfter}"
                result.unitId != null -> "Spawned ${result.unitId}"
                result.projectileIds.isNotEmpty() -> "Deployed ${result.projectileIds.size} projectiles"
                else -> "Spawned ${result.generated.size} units"
            }
            SandboxCommandStatus.REJECTED -> "Rejected: ${result.code}" +
                (result.errorPosition?.let { " at character $it" } ?: "") +
                (result.failedEntry?.let { " in entry ${it + 1}" } ?: "")
        }
        evidence.recordWhenEnabled("sandbox-command") {
            val command = result.command as? SandboxCommand.Spawn
            val credits = result.command as? SandboxCommand.Credits
            val unitControl = when (val operation = result.command) {
                is SandboxCommand.Destroy -> mapOf("operation" to "destroy", "unitId" to operation.unitId)
                is SandboxCommand.Health -> mapOf("operation" to "health", "unitId" to operation.unitId, "amount" to operation.amount)
                else -> null
            }
            mapOf("requestSequence" to result.sequence, "generation" to result.generation,
                "worldId" to result.worldId, "stepIndex" to (result.stepIndex ?: nextStep),
                "status" to result.status.name, "input" to request.text.take(512),
                "parameters" to command?.let { mapOf("type" to it.typeId, "x" to it.position.x,
                    "y" to it.position.y, "owner" to it.ownerPlayerId, "heading" to it.heading,
                    "state" to it.state.name.lowercase(java.util.Locale.ROOT)) },
                "unitId" to result.unitId, "generated" to result.generated, "failedEntry" to result.failedEntry,
                "projectileIds" to result.projectileIds.takeIf { it.isNotEmpty() },
                "credits" to credits?.let { mapOf("player" to it.playerId, "amount" to it.amount.toString(),
                    "before" to result.credits?.before, "after" to result.credits?.after) },
                "unitControl" to unitControl?.plus(mapOf("healthBefore" to unitChange?.healthBefore,
                    "healthAfter" to unitChange?.healthAfter, "destroyed" to unitChange?.destroyed)),
                "code" to result.code, "errorPosition" to result.errorPosition)
        }
    }

    internal fun sandboxReceipt(sequence: Long): SandboxCommandReceipt? = commandHost.receipt(sequence)

    private var terrainKnowledge: List<com.rustedwarfare.reforge.core.knowledge.CellKnowledge>? = null
    private var latestFrame: SandboxFrame? = null
    internal var publishedFrameCount: Long = 0L
        private set
    internal val materializedObservationCountForTest: Long
        get() = context.materializedObservationCount
    internal val simHotspotCollector: com.rustedwarfare.reforge.core.sim.SimHotspotCollector =
        com.rustedwarfare.reforge.core.sim.SimHotspotCollector().also { context.hotspotCollector = it }
    internal var lastPublishFrameNanos: Long = 0L
        private set
    internal val liveUnitCountForProfiler: Int
        get() = if (isOpen) context.liveUnitCountForProfiler else 0
    internal val activeFlowFieldCountForProfiler: Int
        get() = if (isOpen) context.activeFlowFieldCountForProfiler else 0
    internal val cachedFlowFieldCountForProfiler: Int
        get() = if (isOpen) context.cachedFlowFieldCountForProfiler else 0
    val frame: SandboxFrame get() = checkNotNull(latestFrame) { "Match is closed" }
    val observation: PlayerObservation get() = frame.observation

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
        get() = matchOutcome?.statusOf(localPlayerId) == MatchPlayerStatus.ELIMINATED
    var isPostMatchFullMapReplay: Boolean = false
        private set
    val canSurrender: Boolean
        get() = isOpen &&
            !isPostMatchFullMapReplay &&
            !isMatchFinished &&
            !isLocalPlayerEliminated &&
            scenario.matchRulesContract?.let { it.winMode != MatchWinMode.SANDBOX } == true &&
            scenario.players.any { it.playerId == localPlayerId && it.control == PlayerControl.LOCAL }

    /** Voluntary surrender in Standard / Elimination modes; rejected or ignored in Sandbox mode. */
    fun surrender(): ActionResult? {
        if (!canSurrender) return null
        return apply(SurrenderAction("click-${++actionNumber}", localPlayerId, context.world))
    }

    /**
     * Switches the offline client into read-only full-map post-match replay view (`ENG-P018-004` / `ADR-015`).
     * Strictly returns `false` while the match is still ongoing (even if the local player was eliminated early
     * in a team/FFA match), guaranteeing zero mid-match fog-of-war bypass.
     */
    fun enterPostMatchFullMapReplay(): Boolean {
        if (!isOpen || !isMatchFinished) return false
        if (!isPostMatchFullMapReplay) {
            isPostMatchFullMapReplay = true
            terrainKnowledge = null
            menuObservation = null
            publishFrame()
        }
        return true
    }

    val actionMenu: ActionMenuView
        get() {
            if (!isOpen) return ActionMenuView()
            val view = observation
            if (menuObservation !== view || menuSelectionRevision != selectionRevision) {
                val localGameplayActive = !isPostMatchFullMapReplay && !isMatchFinished && !isLocalPlayerEliminated &&
                    scenario.players.any { it.playerId == localPlayerId && it.control == PlayerControl.LOCAL }
                menu = actionCatalogue.menu(view, selectedIds, selectedId,
                    localGameplayActive,
                    scenario.maintenanceContract != null)
                menuObservation = view
                menuSelectionRevision = selectionRevision
            }
            return checkNotNull(menu)
        }
    private val selection = SelectionState(clockMillis)
    val selectedId: String? get() = selection.primaryId
    val selectedIds: Set<String> get() = selection.selectedIds
    val selectionRevision: Long get() = selection.revision
    fun saveGroup(index: Int) {
        if (!isOpen) return
        selection.saveGroup(index)
        evidence.recordWhenEnabled("group-save") { mapOf("group" to index, "count" to groupCount(index)) }
    }

    fun appendGroup(index: Int) {
        if (!isOpen) return
        selection.appendGroup(index)
        evidence.recordWhenEnabled("group-append") { mapOf("group" to index, "count" to groupCount(index)) }
    }
    fun groupCount(index: Int): Int {
        if (!isOpen) return 0
        val members = selection.groupMembers(index)
        if (members.isEmpty()) return 0
        var alive = 0
        val units = observation.units
        for (i in 0 until units.size) {
            val u = units[i]
            if (u.alive && u.unitId in members) alive++
        }
        return alive
    }
    fun recallGroup(index: Int, additive: Boolean = false): Position? {
        if (!isOpen) return null
        val alive = observation.units.filter { it.alive }.map { it.unitId }.toSet()
        val candidates = selection.groupMembers(index).filter { it in alive }
        val batchRecall = candidates.size > 1 && !evidence.capturesObservations
        val eligible = if (isPostMatchFullMapReplay) {
            candidates.toSet()
        } else {
            candidates.filter { id ->
                apply(SelectAction("click-${++actionNumber}", localPlayerId, id, context.world), deferPublish = batchRecall) is ActionResult.Accepted
            }.toSet()
        }
        if (!isPostMatchFullMapReplay && batchRecall && candidates.isNotEmpty()) {
            publishFrame()
        }
        val centerId = selection.recallGroup(index, eligible, additive)
        val center = observation.units.firstOrNull { it.unitId == centerId }?.position
        rejectedFeedback = false
        feedback = "Group $index: ${selectedIds.size} selected"
        evidence.recordWhenEnabled("group-recall") { mapOf("group" to index, "additive" to additive,
            "selectedIds" to selectedIds.toList(), "selectionRevision" to selectionRevision, "center" to center?.fields()) }
        return center
    }
    var lastCommandBatch: SelectionCommandBatch? = null
        private set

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
    private var arrivalCommandStep = 0L
    private val pendingUnloadTargets = LinkedHashMap<String, Position>()
    /** True when the given unit (or primary selected unit) is currently moving to a target unload point. */
    fun hasPendingUnload(unitId: String? = selectedId): Boolean = unitId != null && unitId in pendingUnloadTargets
    /** True when the primary selected transport can pick a ground point to move and unload (even if currently over liquid). */
    fun canTargetUnload(): Boolean {
        val tr = actionMenu.transportAction ?: return false
        val uid = selectedId ?: return false
        val unit = observation.units.firstOrNull { it.unitId == uid && it.alive } ?: return false
        return tr.unloading && tr.passengerCount > 0 && canMove(unit)
    }
    private val immobileMoveMembers = mutableSetOf<String>()
    private val selectedArrivals: List<MoveArrival>
        get() {
            val values = observation.units.filter { it.ownerPlayerId == observation.playerId && it.unitId in selectedIds }
                .mapNotNull { it.moveArrival }.filter { it.stepIndex >= arrivalCommandStep }
            val latest = values.maxOfOrNull { it.stepIndex } ?: return emptyList()
            return values.takeIf { observation.stepIndex - latest < 180L }.orEmpty()
        }
    val moveArrivalMarker: MoveArrival?
        get() = selectedArrivals.singleOrNull().takeIf { selectedIds.size == 1 }

    internal val selectedMoveArrivals: List<MoveArrival>
        get() = selectedArrivals

    /** Player copy is separate from the original diagnostic feedback and identifiers. */
    val playerFeedback: String
        get() {
            val arrivals = selectedArrivals
            val immobile = selectedIds.count { it in immobileMoveMembers }
            if ((!rejectedFeedback || immobile > 0) && arrivals.isNotEmpty()) return if (selectedIds.size > 1)
                "${arrivals.size} units stopped near target" + if (immobile == 0) "" else
                    "; $immobile ${if (immobile == 1) "unit" else "units"} cannot move"
            else "Reached nearest accessible position; ${java.lang.String.format(java.util.Locale.ROOT, "%.1f", arrivals.single().distance)} from target"
            return when {
            feedback.startsWith("Selected ") -> if (selectedIds.size > 1) "${selectedIds.size} units selected"
                else observation.units.firstOrNull { it.unitId == selectedId }?.let { "${unitTitle(it.typeId)} selected" } ?: "No selection"
            feedback == "insufficient-funds" || feedback == "construction-insufficient-funds" -> "Insufficient funds"
            feedback == "construction-unavailable" -> "Cannot build here"
            feedback.substringBefore(';') == "construction-queue-full" -> "Construction queue is full"
            feedback == "production-queued" -> "Added to production queue"
            feedback == "production-cancelled" -> "Production cancelled; funds returned"
            feedback == "empty-production-queue" -> "Production queue is empty"
            feedback == "path-unreachable" -> "Destination is unreachable"
            feedback == "immobile-unit" -> "Unit cannot move"
            feedback == "invalid-target" -> "Target is outside the map"
            feedback.startsWith("No destination for ") -> feedback
            feedback == "action-target-out-of-range" -> "Location too far"
            feedback == "action-target-impassable" -> "Invalid map location (must be passable by HOVER)"
            feedback == "unit-action-cooldown" -> "Action is cooling down"
            feedback == "unit-produced" -> "Unit created"
            feedback == "unit-damaged" -> "Unit under attack"
            feedback == "unit-died" -> "Unit destroyed"
            feedback in setOf("Ready", "Accepted", "No selection", "Match closed") -> feedback
            feedback.startsWith("Group ") || feedback.startsWith("Accepted ") || feedback.startsWith("Added ") -> feedback.substringBefore(';')
            rejectedFeedback -> "Order unavailable"
            else -> "Order received"
        }
        }

    internal fun unitTitle(type: String) = actionCatalogue.title(type)
    fun localizedUnitTitle(type: String, language: UiLanguage = UiStrings.currentLanguage, panel: Boolean = false): String =
        actionCatalogue.localizedTitle(type, language, panel)
    fun localizedUnitDescription(type: String, language: UiLanguage = UiStrings.currentLanguage): String =
        actionCatalogue.localizedDescription(type, language)
    fun isAlliedPlayer(otherPlayerId: String): Boolean {
        if (otherPlayerId == localPlayerId) return true
        val ownTeam = scenario.players.firstOrNull { it.playerId == localPlayerId }?.teamId ?: return false
        val otherTeam = scenario.players.firstOrNull { it.playerId == otherPlayerId }?.teamId ?: return false
        return ownTeam == otherTeam
    }
    fun playerDisplayName(playerId: String, language: UiLanguage = UiStrings.currentLanguage): String {
        seatDisplayNames[playerId]?.takeIf(String::isNotBlank)?.let { return it }
        val num = playerId.removePrefix("p").removePrefix("P").toIntOrNull()
        return if (num != null) UiStrings.format("playerSlot", "N" to num, language = language) else playerId
    }
    fun friendlyGuardTargetAt(position: Position): String? {
        val hitId = unitAt(position, selectionOnly = true) ?: return null
        val singleSelected = selectedIds.singleOrNull()
        if (singleSelected != null && hitId == singleSelected) return null
        val candidate = observation.units.firstOrNull { it.unitId == hitId && it.alive && it.carriedBy == null && it.attachment == null }
            ?: return null
        return candidate.unitId.takeIf { isAlliedPlayer(candidate.ownerPlayerId) }
    }
    internal fun isEmptyAttachmentModule(typeId: String): Boolean = scenario.unitDefinitions[typeId]?.attachmentModule?.empty == true
    val hasEconomicConstruction: Boolean get() = scenario.unitDefinitions.containsKey("extractorT1")
    val selectedUnitInfo: String? get() = actionMenu.selectedUnitInfo
    fun nominalIncome(typeId: String): Float? = actionCatalogue.nominalIncome(typeId)
    val totalNominalIncome: Float get() = actionMenu.totalNominalIncome

    init {
        try {
            val initial = makeFrame()
            latestFrame = initial
            diagnosticTracker.ingestPlayer(initial.observation)
            capture("initial")
        }
        catch (failure: Exception) { context.close(); isOpen = false; throw failure }
    }

    val selectedFactoryQueue: FactoryQueueObservation? get() = actionMenu.factoryQueue
    private val productionTypeIds: List<String> get() = actionMenu.production.map { it.typeId }
    val productionPrice: Long? get() = productionAction?.price
    val productionAction: ProductionActionView? get() = actionMenu.production.firstOrNull()
    val productionActions: List<ProductionActionView> get() = actionMenu.production

    fun produce(typeId: String? = productionTypeIds.firstOrNull()): ActionResult? = typeId?.takeIf { it in productionTypeIds }?.let { type ->
        apply(ProduceAction("click-${++actionNumber}", localPlayerId, checkNotNull(selectedId), type,
            UUID.randomUUID().toString().replace("-", ""), context.world))
    }

    fun cancelProduction(typeId: String? = productionTypeIds.firstOrNull()): ActionResult? = typeId?.takeIf { it in productionTypeIds }?.let { type ->
        apply(CancelProductionAction("click-${++actionNumber}", localPlayerId, checkNotNull(selectedId), type, context.world))
    }

    val constructionActions: List<ConstructionActionView> get() = actionMenu.construction
    val canMaintain: Boolean get() = actionMenu.canMaintain
    val canRepair: Boolean get() = actionMenu.canRepair
    /** Owner-only queue copy, derived with the rest of the selected menu. */
    val selectedWorkerQueueText: String? get() = actionMenu.workerQueueText

    fun reclaimTargetAt(position: Position): String? {
        if (!hasSelectedMaintainer()) return null
        val id = unitAt(position)
        return observation.units.singleOrNull { it.unitId == id && maintenanceTarget(it, reclaim = true) }?.unitId
    }

    fun reclaim(position: Position, append: Boolean = false): ActionResult? = reclaim(reclaimTargetAt(position) ?: "", append)

    fun reclaim(targetUnitId: String, append: Boolean = false): ActionResult? {
        lastCommandBatch = null
        if (!hasSelectedMaintainer()) return null
        val target = observation.units.singleOrNull { it.unitId == targetUnitId && maintenanceTarget(it, reclaim = true) }
        if (target == null) {
            feedback = if (hasSelectedNativeMaintainer()) "Select own unit" else "Select own building"
            rejectedFeedback = false
            return null
        }
        return dispatch(applicable = { worker -> canMaintainTarget(worker, target, reclaim = true) }) { worker -> ReclaimUnitAction("click-${++actionNumber}", localPlayerId, worker, target.unitId, context.world, append = append) }
    }

    fun repairTargetAt(position: Position): String? {
        if (!canRepair) return null
        val id = unitAt(position)
        return observation.units.singleOrNull { it.unitId == id && it.unitId !in selectedIds &&
            maintenanceTarget(it, reclaim = false, explicit = true) }?.unitId
    }

    fun repair(targetUnitId: String, append: Boolean = false): ActionResult? {
        lastCommandBatch = null
        if (!canRepair) return null
        val target = observation.units.singleOrNull { it.unitId == targetUnitId && it.unitId !in selectedIds &&
            maintenanceTarget(it, reclaim = false, explicit = true) }
        if (target == null) {
            feedback = "Select repairable unit"; rejectedFeedback = false; return null
        }
        return dispatch(applicable = { worker -> canMaintainTarget(worker, target, reclaim = false, explicit = true) }) { worker ->
            RepairUnitAction("click-${++actionNumber}", localPlayerId, worker, target.unitId, context.world, append = append)
        }
    }

    fun build(
        typeId: String,
        position: Position,
        append: Boolean = false,
        checkQueuedSelfOverlap: Boolean = false,
    ): ActionResult? {
        lastCommandBatch = null
        if (!hasSelectedConstructor(typeId)) return null
        if (previewConstruction(
                typeId = typeId,
                order = position,
                checkQueuedSelfOverlap = checkQueuedSelfOverlap,
                replacingSelectedQueue = !append,
            )?.state == PlacementState.BLOCKED
        ) {
            feedback = "construction-unavailable"
            rejectedFeedback = false
            return null
        }
        val result = dispatch { worker -> BuildAction("click-${++actionNumber}", localPlayerId, worker, typeId, position,
            UUID.randomUUID().toString().replace("-", ""), context.world, append = append) }
        if (!append && checkNotNull(lastCommandBatch).accepted > 0) selection.select(emptyList())
        return result
    }

    /** Dispatch eligibility is independent of the deliberately limited mixed-selection menu. */
    private fun hasSelectedConstructor(typeId: String): Boolean = isOpen &&
        (scenario.nukesEnabled || scenario.unitDefinitions[typeId]?.nuclearSilo == null) && observation.units.any { unit ->
        unit.unitId in selectedIds && controllable(unit) &&
            typeId in scenario.unitDefinitions.getValue(unit.typeId).builder?.buildingTypeIds.orEmpty()
    }

    private fun hasSelectedNativeMaintainer(): Boolean = isOpen && observation.units.any { unit ->
        unit.unitId in selectedIds && controllable(unit) && scenario.unitDefinitions.getValue(unit.typeId).maintenance != null }

    private fun hasSelectedMaintainer(): Boolean = hasSelectedNativeMaintainer() ||
        isOpen && scenario.maintenanceContract != null && observation.units.any { unit ->
            unit.unitId in selectedIds && controllable(unit) && unit.typeId == "builder" &&
                scenario.unitDefinitions.getValue(unit.typeId).builder != null }

    private fun maintenanceTarget(target: UnitObservation, reclaim: Boolean, explicit: Boolean = false): Boolean =
        observation.units.any { it.unitId in selectedIds && canMaintainTarget(it, target, reclaim, explicit) }

    private fun canMaintainTarget(worker: UnitObservation, target: UnitObservation, reclaim: Boolean, explicit: Boolean = false): Boolean {
        if (!controllable(worker) || worker.carriedBy != null || worker.constructionProgress < 1f ||
            worker.unitId == target.unitId || !target.alive || target.carriedBy != null ||
            target.attachment != null || target.health == null) return false
        val workerType = scenario.unitDefinitions.getValue(worker.typeId)
        val targetType = scenario.unitDefinitions.getValue(target.typeId)
        val stockBuilding = scenario.maintenanceContract?.basePrices?.containsKey(target.typeId) == true
        if (workerType.maintenance == null)
            return worker.typeId == "builder" && workerType.builder != null && target.ownerPlayerId == localPlayerId &&
                targetType.building != null && stockBuilding
        val authored = workerType.authoredMaintenance
        if (reclaim) return authored?.canReclaim != false && target.ownerPlayerId == localPlayerId &&
            (targetType.build != null || targetType.construction != null || targetType.reclaimPrice != null || stockBuilding)
        val ownTeam = scenario.players.single { it.playerId == localPlayerId }.teamId
        val friendly = target.ownerPlayerId == localPlayerId || ownTeam != null &&
            scenario.players.single { it.playerId == target.ownerPlayerId }.teamId == ownTeam
        return authored?.let { friendly && it.canRepair(targetType) } ?: (explicit || friendly)
    }

    /** Uses only the player's published terrain and visible units, never placement truth. */
    @JvmOverloads
    fun previewConstruction(
        typeId: String,
        order: Position,
        checkQueuedSelfOverlap: Boolean = true,
        replacingSelectedQueue: Boolean = false,
    ): ConstructionPreview? {
        if (constructionActions.none { it.typeId == typeId } || !order.x.isFinite() || !order.y.isFinite()) return null
        val map = scenario.map
        val definition = scenario.unitDefinitions.getValue(typeId)
        val position = ConstructionPlacement.snap(order, definition.building?.anchor)
        fun cells(point: Position, building: com.rustedwarfare.reforge.core.content.BuildingProfile): List<Pair<Int, Int>> {
            return try {
                ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight,
                    point, building.placementFootprint, building.anchor).cells
            } catch (_: IllegalArgumentException) { emptyList() }
        }
        val building = definition.building ?: com.rustedwarfare.reforge.core.content.BuildingProfile(
            com.rustedwarfare.reforge.core.content.BuildingFootprint(0, 0, 0, 0))
        val candidate = cells(position, building)
        var blocked = candidate.isEmpty() || !ConstructionPlacement.contains(map.widthTiles, map.heightTiles,
            map.tileWidth, map.tileHeight, position, definition.radius)
        var unknown = false
        if (building.requiresResourcePool) {
            val centerCol = if (position.x == map.widthTiles.toDouble() * map.tileWidth) map.widthTiles - 1
                else kotlin.math.floor(position.x / map.tileWidth).toInt()
            val centerRow = if (position.y == map.heightTiles.toDouble() * map.tileHeight) map.heightTiles - 1
                else kotlin.math.floor(position.y / map.tileHeight).toInt()
            if (centerCol !in 0 until map.widthTiles || centerRow !in 0 until map.heightTiles) {
                blocked = true
            } else {
                val centerCell = frame.terrain[centerRow * map.widthTiles + centerCol]
                if (!centerCell.known) unknown = true
                else if (!map.isResourcePool(centerCol, centerRow)) blocked = true
            }
        }
        for ((col, row) in candidate) {
            if (col !in 0 until map.widthTiles || row !in 0 until map.heightTiles) { blocked = true; continue }
            val cell = frame.terrain[row * map.widthTiles + col]
            if (!cell.known) { unknown = true; continue }
            if (!building.requiresResourcePool && map.isFoundationBlocked(col, row, definition.foundationMovementType)) {
                blocked = true
            }
        }
        if (observation.units.any { unit -> unit.alive && scenario.unitDefinitions.getValue(unit.typeId).building?.let {
                cells(unit.position, it).any { cell -> cell in candidate }
            } == true }) blocked = true
        // ENG-P018-007: Mark cells overlapping any own alive builder's Shift-queued Build footprint as BLOCKED (anti-self-overlap)
        if (!blocked && checkQueuedSelfOverlap && candidate.isNotEmpty()) {
            val candidateSet = candidate.toHashSet()
            val overlapsOwnQueuedBuild = observation.units.any { unit ->
                unit.alive && unit.ownerPlayerId == localPlayerId &&
                    (!replacingSelectedQueue || unit.unitId !in selectedIds) &&
                    unit.tasks.any { task ->
                        if (task.kind != UnitTaskKind.BUILD) return@any false
                        val qType = task.buildingTypeId ?: return@any false
                        val qBuilding = scenario.unitDefinitions[qType]?.building ?: return@any false
                        val qPos = task.snappedBuildPosition(scenario.unitDefinitions) ?: task.target ?: return@any false
                        cells(qPos, qBuilding).any { it in candidateSet }
                    }
            }
            if (overlapsOwnQueuedBuild) blocked = true
        }
        if (definition.building == null) {
            val constructors = observation.units.filter { it.unitId in selectedIds && controllable(it) &&
                typeId in scenario.unitDefinitions.getValue(it.typeId).builder?.buildingTypeIds.orEmpty() }
            if (constructors.all { creator -> observation.units.any { other ->
                val shape = scenario.unitDefinitions.getValue(other.typeId)
                other.unitId != creator.unitId && other.alive && other.carriedBy == null && other.attachment == null &&
                    ConstructionPlacement.mobileOverlaps(position, definition.radius, other.position, shape.radius, shape.building != null)
            } }) blocked = true
        }
        return ConstructionPreview(typeId, position, when {
            blocked -> PlacementState.BLOCKED
            unknown -> PlacementState.UNEXPLORED
            else -> PlacementState.CLEAR
        }, java.util.Collections.unmodifiableList(candidate))
    }

    val selectedUpgrades: List<com.rustedwarfare.reforge.core.content.UpgradeActionProfile>
        get() = java.util.Collections.unmodifiableList(actionMenu.upgrades.map { it.profile })
    val selectedUpgradeQueue: UpgradeQueueObservation? get() = actionMenu.upgradeQueue
    val economicUpgradeTooltip: String?
        get() = actionMenu.upgrades.singleOrNull()?.takeIf { it.kind == UpgradePresentationKind.ECONOMIC }?.tooltip

    fun upgrade(actionKey: String): ActionResult? = selectedUpgrades.firstOrNull { it.actionKey == actionKey }?.let {
        apply(UpgradeAction("click-${++actionNumber}", localPlayerId, checkNotNull(selectedId), it.actionKey, context.world))
    }

    fun cancelUpgrade(actionKey: String): ActionResult? = selectedUpgrades.firstOrNull { it.actionKey == actionKey }?.let {
        apply(CancelUpgradeAction("click-${++actionNumber}", localPlayerId, checkNotNull(selectedId), it.actionKey, context.world))
    }

    /** True if the current primary unit is an own under-construction building that can cancel construction. */
    fun canCancelConstruction(): Boolean {
        if (!isOpen) return false
        val primary = observation.units.firstOrNull { it.unitId == selectedId } ?: return false
        return controllable(primary) && primary.constructionProgress < 1f &&
            scenario.unitDefinitions[primary.typeId]?.building != null
    }

    /** Cancels construction of the currently selected own under-construction building, refunding its construction price. */
    fun cancelConstruction(): ActionResult? {
        if (!canCancelConstruction()) return null
        val unitId = checkNotNull(selectedId)
        val result = apply(CancelConstructionAction("click-${++actionNumber}", localPlayerId, unitId, context.world))

        return result
    }

    /** Returns the stockpile capacity for a unit if it produces/stores ordnance, or null if not a stockpile unit. */
    fun stockpileCapacity(typeId: String): Int? {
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
            return 12 // ModularSpiderUtilityForms.ANTI_NUKE_AMMO_LIMIT
        }
        return null
    }

    /** Returns the site construction price for a unit type if known, used for cancel-construction refund tooltips. */
    fun siteConstructionPrice(typeId: String): Long? {
        val def = scenario.unitDefinitions[typeId] ?: return null
        return def.siteConstruction?.price
            ?: def.construction?.price
            ?: def.build?.price
            ?: scenario.maintenanceContract?.basePrices?.get(typeId)
    }

    /** Returns true if the unit definition is an afterburn boosted form. */
    fun isAfterburnBoosted(typeId: String): Boolean =
        scenario.unitDefinitions[typeId]?.afterburn?.boostedForm == typeId

    /** Returns true if the unit definition has a bunker deploy/undeploy pair (deployed or mobile). */
    fun bunkerDeployedState(typeId: String): Boolean? {
        val actions = scenario.unitDefinitions[typeId]?.customActions?.actions ?: return null
        if (actions.any { it.name == "undeploy" && it.visible }) return true
        if (actions.any { it.name == "deploy" && it.visible }) return false
        return null
    }

    /** Returns true if the unit definition is a custom nautilus surface/submerged unit. */
    fun nautilusSurfaceState(typeId: String): Boolean? {
        val actions = scenario.unitDefinitions[typeId]?.customActions?.actions ?: return null
        if (typeId.startsWith("nautilusSubmarine")) {
            if (actions.any { it.name == "dive" && it.visible }) return true
            if (actions.any { it.name == "surface" && it.visible }) return false
        }
        return null
    }

    /** Returns true if the unit definition is a building. */
    fun isBuilding(typeId: String): Boolean = scenario.unitDefinitions[typeId]?.building != null

    /** True if any currently selected own unit can perform reclaim maintenance. */
    fun hasMaintainerInSelection(): Boolean = hasSelectedMaintainer()

    /** Returns the active nuclear launcher member for the current selection (matches ActionPresentation & unitAction). */
    fun selectedNuclearLauncher(): UnitObservation? =
        if (selectedIds.size > 1) nuclearLaunchMember(observation, selectedIds)
        else observation.units.firstOrNull { it.unitId == selectedId }

    /** Returns true if the unit has an energy profile or point defense that can enter recharge lock. */
    fun isEnergyLocked(unit: UnitObservation): Boolean =
        unit.energy?.recharging == true || unit.pointDefense?.exhausted == true

    fun move(position: Position, cohortEscort: Boolean = false, append: Boolean = false): ActionResult? {
        val selection = selectedIds
        val group = if (selection.size > 1) context.requestGroupMove(localPlayerId, selection, position, cohortEscort = cohortEscort) else null
        return dispatch(selection, ::canMove, group) { id ->
            MoveAction("click-${++actionNumber}", localPlayerId, id, position, context.world, cohortEscort = cohortEscort, append = append)
        }
    }

    val canAttackMove: Boolean
        get() = isOpen && observation.units.any { unit ->
            unit.unitId in selectedIds && canMove(unit) && hasCombatWeapon(unit)
        }

    val canGuard: Boolean
        get() = isOpen && observation.units.any { it.unitId in selectedIds && canMove(it) }

    private fun hasCombatWeapon(unit: UnitObservation): Boolean {
        val def = scenario.unitDefinitions.getValue(unit.typeId)
        if (def.combat != null) return true
        val slots = unit.attachmentOverview?.slots ?: return false
        return slots.any { slot -> scenario.unitDefinitions[slot.typeId]?.combat != null }
    }

    fun attackMove(
        position: Position,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = selectedIds,
    ): ActionResult? {
        val group = if (members.size > 1) context.requestGroupMove(localPlayerId, members, position, cohortEscort = cohortEscort) else null
        return dispatch(members, ::canMove, group) { id ->
            AttackMoveAction("click-${++actionNumber}", localPlayerId, id, position, context.world, cohortEscort = cohortEscort, append = append)
        }
    }

    fun guard(
        targetPosition: Position? = null,
        targetUnitId: String? = null,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = selectedIds,
    ): ActionResult? = dispatch(members, ::canMove) { id ->
        GuardAction(
            actionId = "click-${++actionNumber}",
            actorPlayerId = localPlayerId,
            unitId = id,
            target = targetPosition,
            targetUnitId = targetUnitId,
            world = context.world,
            cohortEscort = cohortEscort,
            append = append,
        )
    }

    val canPatrol: Boolean get() = isOpen && observation.units.any { it.unitId in selectedIds && canMove(it) }
    private fun canMove(unit: UnitObservation): Boolean = controllable(unit) && unit.carriedBy == null &&
        scenario.unitDefinitions.getValue(unit.typeId).movement.type != com.rustedwarfare.reforge.core.content.MovementType.NONE
    fun patrol(position: Position, append: Boolean, members: Set<String> = selectedIds, cohortEscort: Boolean = false): ActionResult? = dispatch(members, ::canMove) { id ->
        PatrolAction("click-${++actionNumber}", localPlayerId, id, position, append, context.world, cohortEscort = cohortEscort)
    }
    fun stop(): ActionResult? = dispatch { id ->
        StopAction("click-${++actionNumber}", localPlayerId, id, context.world)
    }

    fun unitAction(name: String, cancelQueued: Boolean = false, target: Position? = null): ActionResult? = actionMenu.unitActions.singleOrNull { it.name == name }?.let {
        val member = if (name == "launchNuke") nuclearLaunchMember(observation, selectedIds, cancelQueued)?.unitId else selectedId
        member?.let { id -> apply(UnitAction("click-${++actionNumber}", localPlayerId, id, name, context.world, cancelQueued, target = target)) }
    }

    fun previewGroundAction(name: String, target: Position): GroundActionPreview? {
        if (name == "transport-unload-target") {
            if (!canTargetUnload()) return null
            val selected = observation.units.singleOrNull { it.unitId == selectedId } ?: return null
            val inBounds = target.x.isFinite() && target.y.isFinite() &&
                target.x in 0.0..(scenario.map.widthTiles.toDouble() * scenario.map.tileWidth) &&
                target.y in 0.0..(scenario.map.heightTiles.toDouble() * scenario.map.tileHeight)
            return GroundActionPreview(selected.position, target, inBounds, 0.0, 0.0, 0.0)
        }
        if (!isOpen || actionMenu.unitActions.none { it.name == name && it.available && it.groundTargeted }) return null
        val selected = if (name == "launchNuke") nuclearLaunchMember(observation, selectedIds)
            else observation.units.singleOrNull { it.unitId == selectedId }
        val definition = selected?.let { scenario.unitDefinitions.getValue(it.typeId) }
        val source = if (name == "blink" && selected?.attachmentOverview != null) {
            val overview = checkNotNull(selected.attachmentOverview)
            val slot = overview.slots.singleOrNull { it.number == overview.selectedSlot } ?: return null
            observation.units.singleOrNull { it.unitId == slot.unitId } ?: return null
        } else selected ?: return null
        val origin = source.position
        if (name == "setRally") return GroundActionPreview(origin, target, target.x.isFinite() && target.y.isFinite() &&
            target.x in 0.0..(scenario.map.widthTiles.toDouble() * scenario.map.tileWidth) &&
            target.y in 0.0..(scenario.map.heightTiles.toDouble() * scenario.map.tileHeight), 0.0, 0.0, 0.0)
        val x = target.x.toFloat() - origin.x.toFloat(); val y = target.y.toFloat() - origin.y.toFloat()
        val squared = x * x + y * y
        if (name == "launchNuke") return GroundActionPreview(origin, target, squared.isFinite() &&
            squared >= 260f * 260f && squared <= 9999f * 9999f)
        val blink = name == "blink"
        val sourceDefinition = scenario.unitDefinitions.getValue(source.typeId)
        val launchProfile = if (blink) null else definition?.customActions?.actions?.singleOrNull { it.name == name }?.groundLaunch
        val range = if (blink) (sourceDefinition.attachmentModule?.parentBlink ?: sourceDefinition.blink)?.range
            else launchProfile?.range
        if (range == null) return null
        val map = scenario.map
        val (column, row) = if (blink) BlinkTarget.cell(target, map) else
            kotlin.math.floor(target.x / map.tileWidth).toInt() to kotlin.math.floor(target.y / map.tileHeight).toInt()
        val finite = target.x.toFloat().isFinite() && target.y.toFloat().isFinite() && squared.isFinite()
        val inRange = finite && squared <= range * range
        val inBounds = column in 0 until map.widthTiles && row in 0 until map.heightTiles
        // ADR-015: Never consult authoritative static terrain on unexplored cells (`!cell.known`).
        val knownCellBlocked = if (!inBounds) {
            true
        } else {
            val cell = frame.terrain[row * map.widthTiles + column]
            if (!cell.known) {
                false
            } else if (blink) {
                map.hoverBlocking.isBlocked(column, row)
            } else {
                when (launchProfile?.movementType) {
                    MovementType.OVER_CLIFF -> map.overCliffBlocking.isBlocked(column, row)
                    MovementType.OVER_CLIFF_WATER -> map.overCliffWaterBlocking.isBlocked(column, row)
                    MovementType.WATER -> map.waterBlocking.isBlocked(column, row)
                    MovementType.HOVER, null -> map.hoverBlocking.isBlocked(column, row)
                    MovementType.AIR, MovementType.NONE -> false
                    MovementType.LAND -> map.blocking.isBlocked(column, row)
                }
            }
        }
        val openGround = finite && inRange && inBounds && !knownCellBlocked
        // Use the live collision footprint of observed buildings without revealing hidden units.
        val occupied = openGround && observation.units.any { unit ->
            unit.alive && scenario.unitDefinitions.getValue(unit.typeId).building?.let { building ->
                (column to row) in ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth,
                    map.tileHeight, unit.position, building.footprint, building.anchor).cells
            } == true
        }
        val valid = openGround && !occupied
        val rejectionCode = when {
            valid || !blink -> null
            !finite -> "invalid-action-target"
            !inRange -> "action-target-out-of-range"
            else -> "action-target-impassable"
        }
        return GroundActionPreview(origin, target, valid, 0.0, range, 0.0, rejectionCode)
    }

    internal fun groundTargetRejected(reason: String) {
        feedback = reason
        rejectedFeedback = true
    }

    fun submarineDepth(surface: Boolean): ActionResult? = actionMenu.depthAction?.takeIf { it.surface == surface }?.let {
        apply(SubmarineDepthAction("click-${++actionNumber}", localPlayerId, checkNotNull(selectedId), surface, context.world))
    }

    fun amphibiousFlight(flying: Boolean): ActionResult? = actionMenu.flightAction
        ?.takeIf { it.flying == flying && it.available }?.let {
            apply(AmphibiousFlightAction("click-${++actionNumber}", localPlayerId, checkNotNull(selectedId), flying, context.world))
        }

    fun unload(unloading: Boolean): ActionResult? {
        val unitId = selectedId ?: return null
        if (!unloading && pendingUnloadTargets.remove(unitId) != null) {
            return apply(StopAction("click-${++actionNumber}", localPlayerId, unitId, context.world))
        }
        return actionMenu.transportAction
            ?.takeIf { it.available && it.unloading == unloading }?.let {
                pendingUnloadTargets.remove(unitId)
                apply(UnloadAction("click-${++actionNumber}", localPlayerId, unitId, unloading, context.world))
            }
    }

    /** Moves the selected transport to [position] and triggers unload automatically upon arrival (or immediately if close and legal here). */
    fun unloadAt(position: Position, append: Boolean = false): ActionResult? {
        if (!canTargetUnload()) return null
        val unitId = selectedId ?: return null
        val unit = observation.units.firstOrNull { it.unitId == unitId && it.alive } ?: return null
        val tr = unit.transport ?: return null
        if (append && unit.tasks.isNotEmpty()) {
            return apply(UnloadAction("click-${++actionNumber}", localPlayerId, unitId, true, context.world, target = position, append = true))
        }
        val dist = kotlin.math.hypot(position.x - unit.position.x, position.y - unit.position.y)
        if (dist <= 24.0 && tr.canUnload) {
            pendingUnloadTargets.remove(unitId)
            return apply(UnloadAction("click-${++actionNumber}", localPlayerId, unitId, true, context.world))
        }
        pendingUnloadTargets.remove(unitId)
        val moveRes = apply(MoveAction("click-${++actionNumber}", localPlayerId, unitId, position, context.world))
        if (moveRes is ActionResult.Accepted) {
            pendingUnloadTargets[unitId] = position
        }
        return moveRes
    }

    private fun dispatch(selectionAtPress: Set<String> = selectedIds, applicable: (UnitObservation) -> Boolean = ::controllable,
                         moveGroup: GroupMoveRequest? = null,
                         action: (String) -> Action): ActionResult? {
        val members = selectionAtPress.sorted()
        val revision = selectionRevision
        val results = mutableListOf<SelectionCommandMember>()
        var skipped = 0
        arrivalCommandStep = nextStep
        immobileMoveMembers.clear()
        lastCommandBatch = null
        val batchMulti = members.size > 1 && !evidence.capturesObservations
        for (id in members) {
            if (members.size > 1 && observation.units.none { it.unitId == id && applicable(it) }) { skipped++; continue }
            pendingUnloadTargets.remove(id)
            results += SelectionCommandMember(id, apply(action(id), moveGroup, deferPublish = batchMulti))
        }
        if (batchMulti && results.isNotEmpty()) {
            publishFrame()
        }
        val batch = SelectionCommandBatch(results, skipped)
        lastCommandBatch = batch
        if (members.isEmpty()) {
            feedback = "No selection"
            rejectedFeedback = false
        } else if (members.size > 1) {
            feedback = (if (batch.withoutDestination > 0)
                "Accepted ${batch.dispatched}, no destination ${batch.withoutDestination}, rejected ${batch.rejected}, skipped ${batch.skipped}"
                else if (batch.queueFull == members.size) "construction-queue-full"
                else if (batch.queueFull > 0) "Added ${batch.added}, queue full ${batch.queueFull}, rejected ${batch.rejected}, skipped ${batch.skipped}"
                else "Accepted ${batch.accepted}, rejected ${batch.rejected}, skipped ${batch.skipped}") +
                results.mapNotNull { (it.result as? ActionResult.Rejected)?.error?.code }.distinct().joinToString(", ", prefix = "; ")
            rejectedFeedback = batch.rejected > 0
        }
        evidence.recordWhenEnabled("selection-command") { mapOf("accepted" to batch.accepted,
            "added" to batch.added, "queueFull" to batch.queueFull, "rejected" to batch.rejected, "skipped" to batch.skipped,
            "withoutDestination" to batch.withoutDestination,
            "selectionRevision" to revision, "selectionAtPress" to members,
            "members" to results.map { mapOf("unitId" to it.unitId, "result" to it.result.fields()) }) }
        return results.lastOrNull()?.result
    }

    private fun controllable(unit: UnitObservation): Boolean =
        !isPostMatchFullMapReplay && !isMatchFinished && !isLocalPlayerEliminated &&
            unit.alive && unit.attachment == null && unit.ownerPlayerId == localPlayerId &&
            scenario.players.any { it.playerId == localPlayerId && it.control == PlayerControl.LOCAL }
    /** Read-only hit identity from this player's published observation. */
    fun commandTargetAt(position: Position): String? = unitAt(position)

    fun command(position: Position, append: Boolean = false, cohortEscort: Boolean = false): ActionResult? {
        val targetId = unitAt(position)
        val target = observation.units.firstOrNull { it.unitId == targetId }
        if (target != null && target.ownerPlayerId == localPlayerId) {
            if (target.transport != null && selectedIds.any { it != target.unitId })
                return dispatch { actor -> LoadAction("click-${++actionNumber}", localPlayerId, actor, target.unitId, LoadDirection.INTO, context.world, append = append) }
            if (observation.units.any { it.unitId in selectedIds && controllable(it) && it.transport != null })
                return dispatch { actor -> LoadAction("click-${++actionNumber}", localPlayerId, actor, target.unitId, LoadDirection.UP, context.world, append = append) }
        }
        if (hasSelectedMaintainer() && target != null && maintenanceTarget(target, reclaim = false) &&
            (target.constructionProgress < 1f || target.health!! < target.maxHealth!!))
            return dispatch(applicable = { worker -> canMaintainTarget(worker, target, reclaim = false) }) { worker ->
                RepairUnitAction("click-${++actionNumber}", localPlayerId, worker, target.unitId, context.world, append = append)
            }
        if (target != null && target.ownerPlayerId == localPlayerId && target.constructionProgress < 1f &&
            hasSelectedConstructor(target.typeId))
            return dispatch { worker -> ResumeConstructionAction("click-${++actionNumber}", localPlayerId, worker, target.unitId, context.world, append = append) }
        return if (target != null && target.ownerPlayerId != localPlayerId)
            dispatch { actor -> AttackAction("click-${++actionNumber}", localPlayerId, actor, target.unitId, context.world, append = append) }
        else move(position, cohortEscort = cohortEscort, append = append)
    }
    /** Host-authorized sound parameters only; player truth is never read by a playback backend. */
    fun consumeSounds(listener: SoundListener): AuthorizedSoundBatch = context.consumeSounds(context.world, localPlayerId, listener)

    internal fun requiresPerStepObservation(hasScriptedCamera: Boolean): Boolean =
        evidence.capturesObservations || hasScriptedCamera || pendingUnloadTargets.isNotEmpty() ||
            (canDeploy && deployedProjectileIds.isNotEmpty() && evidence !== ClientEvidence.NONE)

    fun tick() = tick(publishRenderFrame = true)

    private var hasUnpublishedStep = false

    fun tick(publishRenderFrame: Boolean) {
        val effectivePublish = publishRenderFrame || requiresPerStepObservation(false)
        commandHost.advance(Step(nextStep, 1.0, "sim-tick"), materializeObservation = effectivePublish)
        nextStep++
        for ((sequence, request) in pendingSandboxRequests.toMap()) {
            val result = checkNotNull(commandHost.receipt(sequence))
            if (result.status != SandboxCommandStatus.QUEUED) {
                recordSandboxReceipt(request, result)
                pendingSandboxRequests.remove(sequence)
            }
        }
        if (canDeploy && deployedProjectileIds.isNotEmpty()) evidence.recordWhenEnabled("sandbox-projectile-sample") {
            val samples = commandHost.projectileEvidence(deployedProjectileIds)
            deployedProjectileIds.retainAll(samples.filter { it.kind == "live" }.map { it.objectId }.toSet())
            mapOf("generation" to generation, "stepIndex" to (nextStep - 1),
                "projectiles" to samples.map { mapOf("objectId" to it.objectId, "kind" to it.kind,
                    "x" to it.position.x, "y" to it.position.y, "interceptorUnitId" to it.interceptorUnitId) })
        }
        hasUnpublishedStep = true
        if (!effectivePublish) return
        flushPendingRenderFrame()
    }

    /** Publishes the end-of-frame observation if an intermediate substep finished early due to frame-budget pacing. */
    fun flushPendingRenderFrame() {
        if (!hasUnpublishedStep) return
        hasUnpublishedStep = false
        publishFrame()
        val ingestStart = System.nanoTime()
        if (pendingUnloadTargets.isNotEmpty()) {
            val iter = pendingUnloadTargets.entries.iterator()
            while (iter.hasNext()) {
                val (uid, dest) = iter.next()
                val unit = observation.units.firstOrNull { it.unitId == uid && it.alive }
                val tr = unit?.transport
                if (unit == null || tr == null || tr.passengerCount == 0 || tr.unloading) {
                    iter.remove()
                    continue
                }
                val dist = kotlin.math.hypot(dest.x - unit.position.x, dest.y - unit.position.y)
                if (dist <= 32.0) {
                    iter.remove()
                    if (tr.canUnload) {
                        apply(UnloadAction("click-${++actionNumber}", localPlayerId, uid, true, context.world))
                    }
                } else if (unit.moveTarget == null) {
                    // Carrier stopped prematurely / path blocked far from target: cancel pending unload instead of dumping cargo in wrong spot
                    iter.remove()
                }
            }
        }
        diagnosticTracker.ingestPlayer(observation)
        lastPublishFrameNanos += (System.nanoTime() - ingestStart).coerceAtLeast(0L)
        for (result in observation.actionResults.filterIsInstance<ActionResult.Rejected>()) {
            if (result.error.code == "immobile-unit") {
                val member = lastCommandBatch?.members?.firstOrNull { it.result.actionId == result.actionId } ?: continue
                immobileMoveMembers += member.unitId
                feedback = result.error.code
                rejectedFeedback = true
            }
        }
        observation.events.lastOrNull { it.kind == "unit-produced" }?.let { event ->
            observation.units.firstOrNull { it.unitId == event.unitId && it.ownerPlayerId == observation.playerId }?.let { unit ->
                productionNotice = ProductionNotice("${unitTitle(unit.typeId)} created", observation.stepIndex)
            }
        }
        if (!rejectedFeedback) {
            val missingDestinations = observation.events.count { it.kind == "group-destination-unavailable" }
            if (missingDestinations > 0) feedback = "No destination for $missingDestinations"
            else observation.events.lastOrNull()?.let { feedback = it.kind }
        }
        capture("step")
    }

    fun select(position: Position, mode: SelectionMode = SelectionMode.REPLACE) {
        selectAt(unitAt(position, selectionOnly = true), mode)
        evidence.recordWhenEnabled("selection") { mapOf("selectedId" to selectedId, "selectedIds" to selectedIds.sorted(),
            "selectionRevision" to selectionRevision, "world" to position.fields()) }
    }

    /** Switches the primary selected unit to another member already in [selectedIds] without changing selection membership. */
    fun selectPrimary(unitId: String): Boolean {
        if (!isOpen || unitId !in selectedIds) return false
        val changed = selection.setPrimary(unitId)
        if (changed) {
            evidence.recordWhenEnabled("primary-selection") { mapOf("primaryId" to selectedId, "selectedIds" to selectedIds.sorted(), "selectionRevision" to selectionRevision) }
        }
        return changed
    }

    /** Switches the primary selected unit to the first selected member of [typeId] without changing [selectedIds]. */
    fun selectPrimaryByType(typeId: String): Boolean {
        if (!isOpen) return false
        val candidate = observation.units.firstOrNull { it.alive && it.unitId in selectedIds && it.typeId == typeId } ?: return false
        return selectPrimary(candidate.unitId)
    }

    /** Cycles the primary selected unit (`Tab` hotkey): cycles across distinct types first, or across individual members if single-type. */
    fun cyclePrimarySelection(): Boolean {
        if (!isOpen || selectedIds.size < 2) return false
        val selectedUnits = observation.units.filter { it.alive && it.unitId in selectedIds }
        if (selectedUnits.size < 2) return false
        val curPrimaryId = selectedId
        val curPrimary = selectedUnits.firstOrNull { it.unitId == curPrimaryId } ?: selectedUnits.first()
        val distinctTypes = selectedUnits.map { it.typeId }.distinct()
        return if (distinctTypes.size >= 2) {
            val idx = distinctTypes.indexOf(curPrimary.typeId).coerceAtLeast(0)
            val nextType = distinctTypes[(idx + 1) % distinctTypes.size]
            selectPrimaryByType(nextType)
        } else {
            val idx = selectedUnits.indexOfFirst { it.unitId == curPrimary.unitId }.coerceAtLeast(0)
            val nextUnit = selectedUnits[(idx + 1) % selectedUnits.size]
            selectPrimary(nextUnit.unitId)
        }
    }

    /** Resolves local player's home/key base position (`H` hotkey): commandCenter -> production building -> builder -> any own unit. */
    fun findHomeFocusPosition(): Position? {
        if (!isOpen) return null
        val ownAlive = observation.units.filter { it.alive && it.ownerPlayerId == localPlayerId && it.carriedBy == null && it.attachment == null }
        if (ownAlive.isEmpty()) return null
        ownAlive.firstOrNull { it.typeId == "commandCenter" || it.typeId.contains("commandCenter", ignoreCase = true) }?.let { return it.position }
        ownAlive.firstOrNull { scenario.unitDefinitions[it.typeId]?.production != null && isBuilding(it.typeId) }?.let { return it.position }
        ownAlive.firstOrNull { scenario.unitDefinitions[it.typeId]?.builder != null && !isBuilding(it.typeId) }?.let { return it.position }
        ownAlive.firstOrNull { isBuilding(it.typeId) }?.let { return it.position }
        return ownAlive.first().position
    }

    /** Double-click selection: selects all controllable own units of [typeId] inside the visible world rectangle `[minX..maxX, minY..maxY]`. */
    fun selectVisibleSameTypeInBounds(
        typeId: String,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        mode: SelectionMode = SelectionMode.REPLACE,
    ): Int {
        if (!isOpen) return 0
        val left = minOf(minX, maxX)
        val right = maxOf(minX, maxX)
        val top = minOf(minY, maxY)
        val bottom = maxOf(minY, maxY)
        val candidates = observation.units.filter { u ->
            controllable(u) && u.typeId == typeId &&
                u.displayedBodyPosition().let { p -> p.x in left..right && p.y in top..bottom }
        }.sortedBy { it.unitId }
        if (candidates.isEmpty()) return 0
        val batchSelect = candidates.size > 1 && !evidence.capturesObservations
        val accepted = candidates.mapNotNull { unit ->
            unit.unitId.takeIf {
                apply(SelectAction("click-${++actionNumber}", localPlayerId, it, context.world), deferPublish = batchSelect) is ActionResult.Accepted
            }
        }
        if (batchSelect && candidates.isNotEmpty()) {
            publishFrame()
        }
        selection.select(accepted, mode)
        rejectedFeedback = false
        feedback = selectedId?.let { "Selected ${selectedIds.size}: $it" } ?: "No selection"
        evidence.recordWhenEnabled("selection-same-type") {
            mapOf("typeId" to typeId, "selectedIds" to selectedIds.toList(), "mode" to mode.name)
        }
        return accepted.size
    }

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
    fun selectDeployedUnit(unitId: String): Boolean {
        if (!canDeploy || observation.units.none { it.unitId == unitId && controllable(it) }) return false
        selectAt(unitId, SelectionMode.REPLACE)
        evidence.recordWhenEnabled("selection") { mapOf("selectedId" to selectedId, "selectedIds" to selectedIds.sorted(),
            "selectionRevision" to selectionRevision, "source" to "deployment-alias") }
        return selectedId == unitId
    }

    private fun selectAt(id: String?, mode: SelectionMode) {
        rejectedFeedback = false
        if (id != null) {
            if (isPostMatchFullMapReplay) {
                if (observation.units.any { it.unitId == id && it.alive }) {
                    selection.select(listOf(id), mode)
                }
            } else if (apply(SelectAction("click-${++actionNumber}", localPlayerId, id, context.world)) is ActionResult.Accepted) {
                selection.select(listOf(id), mode)
            }
        } else if (mode == SelectionMode.REPLACE) selection.select(emptyList())
        feedback = selectedId?.let { "Selected $it" } ?: "No selection"
    }

    fun tap(position: Position) {
        if (unitAt(position, selectionOnly = true) != null) select(position) else move(position)
    }

    fun selectBox(start: Position, end: Position, mode: SelectionMode = SelectionMode.REPLACE,
                  selectionAtStart: Set<String> = selectedIds) {
        if (!isOpen || listOf(start.x, start.y, end.x, end.y).any { !it.isFinite() }) return
        val left = minOf(start.x, end.x); val right = maxOf(start.x, end.x)
        val top = minOf(start.y, end.y); val bottom = maxOf(start.y, end.y)
        val candidates = observation.units.filter { controllable(it) &&
            it.displayedBodyPosition().let { center -> center.x in left..right && center.y in top..bottom } }
        val mobile = candidates.filter { scenario.unitDefinitions.getValue(it.typeId).movement.type !=
            com.rustedwarfare.reforge.core.content.MovementType.NONE }
        val selectedCandidates = (mobile.ifEmpty { candidates }).sortedBy { it.unitId }
        val batchSelect = selectedCandidates.size > 1 && !evidence.capturesObservations
        val accepted = selectedCandidates.mapNotNull { unit ->
            unit.unitId.takeIf { apply(SelectAction("click-${++actionNumber}", localPlayerId, it, context.world), deferPublish = batchSelect) is ActionResult.Accepted }
        }
        if (batchSelect && selectedCandidates.isNotEmpty()) {
            publishFrame()
        }
        val visible = observation.units.filter { it.alive }.map { it.unitId }.toSet()
        selection.select(selectionAtStart.filter { it in visible })
        selection.select(accepted, mode)
        rejectedFeedback = false
        feedback = selectedId?.let { "Selected ${selectedIds.size}: $it" } ?: "No selection"
        evidence.recordWhenEnabled("selection-box") { mapOf("selectedIds" to selectedIds.toList(),
            "start" to start.fields(), "end" to end.fields(), "mode" to mode.name) }
    }

    internal fun sandboxPickTargetAt(position: Position, requiresHealth: Boolean): String? =
        unitAt(position, eligible = { unit ->
            (!requiresHealth || unit.health != null) && renderResources.units.getValue(unit.typeId).isDrawn(unit)
        })

    private fun unitAt(position: Position, selectionOnly: Boolean = false,
                       eligible: (UnitObservation) -> Boolean = { true }): String? = observation.units.asSequence()
        .filter { unit -> unit.alive && scenario.unitDefinitions.getValue(unit.typeId).attachmentModule
            ?.let { !selectionOnly && !it.empty } != false && eligible(unit) }
        .map { unit ->
            val center = unit.displayedBodyPosition()
            val dx = center.x - position.x
            val dy = center.y - position.y
            unit to (dx * dx + dy * dy)
        }
        .filter { (unit, distance) ->
            val radius = renderResources.units.getValue(unit.typeId).displayRadius
            distance <= radius * radius
        }
        .sortedWith(compareBy<Pair<UnitObservation, Double>> { it.second }.thenBy { it.first.unitId })
        .firstOrNull()?.first?.unitId

    private fun apply(action: Action, moveGroup: GroupMoveRequest? = null, deferPublish: Boolean = false): ActionResult {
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
        evidence.recordWhenEnabled("action") { mapOf("type" to action.javaClass.simpleName,
            "actorPlayerId" to action.actorPlayerId, "unitId" to action.unitId,
            "target" to when (action) { is MoveAction -> action.target.fields(); is AttackMoveAction -> action.target.fields(); is GuardAction -> action.target?.fields(); is PatrolAction -> action.target.fields(); is BuildAction -> action.target.fields(); is UnloadAction -> action.target?.fields(); is UnitAction -> action.target?.fields(); else -> null },
            "append" to when (action) { is MoveAction -> action.append.takeIf { it }; is AttackMoveAction -> action.append; is GuardAction -> action.append; is AttackAction -> action.append.takeIf { it }; is PatrolAction -> action.append; is BuildAction -> action.append;
                is ResumeConstructionAction -> action.append; is RepairUnitAction -> action.append;
                is ReclaimUnitAction -> action.append; is LoadAction -> action.append.takeIf { it }; is UnloadAction -> action.append.takeIf { it }; else -> null },
            "targetUnitId" to when (action) { is AttackAction -> action.targetUnitId; is GuardAction -> action.targetUnitId; is ResumeConstructionAction -> action.targetUnitId;
                is RepairUnitAction -> action.targetUnitId; is ReclaimUnitAction -> action.targetUnitId;
                is LoadAction -> action.targetUnitId; else -> null },
            "upgradeId" to when (action) { is UpgradeAction -> action.upgradeId; is CancelUpgradeAction -> action.upgradeId; else -> null },
            "result" to result.fields()) + (if (action is BuildAction) mapOf("buildingTypeId" to action.buildingTypeId) else emptyMap()) +
            (if (action is SubmarineDepthAction) mapOf("surface" to action.surface) else emptyMap()) +
            (if (action is AmphibiousFlightAction) mapOf("flying" to action.flying) else emptyMap()) +
            (if (action is UnitAction) mapOf("actionName" to action.actionName, "cancelQueued" to action.cancelQueued) else emptyMap()) +
            (if (action is LoadAction) mapOf("direction" to action.direction.name) else emptyMap()) +
            (if (action is UnloadAction) mapOf("unloading" to action.unloading) else emptyMap()) +
            (if ((action is MoveAction && action.cohortEscort) || (action is AttackMoveAction && action.cohortEscort) || (action is GuardAction && action.cohortEscort)) mapOf("cohortEscort" to true) else emptyMap()) }
        if (!deferPublish) capture("after-action")
        return result
    }

    private fun capture(phase: String) {
        if (evidence.capturesObservations) evidence.recordObservation(phase, observation)
    }

    private fun makeFrame(): SandboxFrame {
        val view = if (isPostMatchFullMapReplay && context.observe().matchOutcome?.isFinished == true) {
            context.observePostMatchFullMap(context.world, localPlayerId)
        } else {
            context.observePlayer(context.world, localPlayerId)
        }
        val map = scenario.map
        val knowledge = view.knowledge
        val previous = latestFrame
        if (previous != null && !isPostMatchFullMapReplay && (knowledge?.cells === terrainKnowledge || knowledge?.cells == terrainKnowledge)) {
            return previous.withObservation(view)
        }
        // NoFog and post-match full-map replay explicitly authorize the local host's entire ground layout.
        val ground = if (knowledge == null) map.groundGids else null
        val terrain = List(map.widthTiles * map.heightTiles) { index ->
            val column = index % map.widthTiles
            val row = index / map.widthTiles
            val cell = knowledge?.cell(column, row)
            TerrainFrameCell(column, row, if (cell == null) checkNotNull(ground)[index] else cell.lastKnownGroundGid,
                cell?.visible ?: true)
        }
        terrainKnowledge = knowledge?.cells
        return SandboxFrame(view, terrain)
    }

    private fun publishFrame() {
        val observeStart = System.nanoTime()
        val next = makeFrame()
        latestFrame = next
        publishedFrameCount++
        val previous = selectedIds
        selection.reconcile(observation.units.filter { it.alive }.map { it.unitId }.toSet(),
            observation.units.filter { !it.alive }.map { it.unitId }.toSet() +
                observation.events.filter {
                    it.kind == "building-reclaimed" || it.kind == "construction-cancelled"
                }.mapNotNull { it.unitId })
        if (previous.isNotEmpty() && selectedIds.isEmpty()) {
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
        try { capture("before-close") }
        finally {
            commandHost.close()
            pendingSandboxRequests.clear()
            pendingUnloadTargets.clear()
            isOpen = false
            selection.clear()
            latestFrame = null
            diagnosticTracker.reset()
            menuObservation = null
            menu = null
            terrainKnowledge = null
            productionNotice = null
            feedback = "Match closed"
        }
        evidence.record("closed", emptyMap())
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
