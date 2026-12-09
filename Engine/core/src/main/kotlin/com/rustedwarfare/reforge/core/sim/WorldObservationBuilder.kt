package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BomberRules
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Deep module owning lazy world-observation materialization ([LazyObservationPayload]),
 * deferred-window aggregation, per-player [PlayerObservationProjector] caches, and
 * post-match full-map authorization checks (`ENG-P024-001` / `ADR-015` / `ADR-020`).
 */
internal class WorldObservationBuilder(private val context: SimulationContext) {
    private val playerObservationProjectors = mutableMapOf<String, PlayerObservationProjector>()
    private var spectatorFullMapProjector: PlayerObservationProjector? = null
    private var spectatorFullMapViewerId: String? = null
    var materializedObservationCount: Long = 0L
        private set

    internal fun reset() {
        playerObservationProjectors.clear()
        spectatorFullMapProjector = null
        spectatorFullMapViewerId = null
    }

    internal val isPureAiSpectatorScenario: Boolean
        get() {
            val input = context.currentScenario ?: return false
            if (input.players.isEmpty()) return false
            return input.players.none { it.control == PlayerControl.LOCAL }
        }

    internal fun collectAiBatchEventsAndResults(): Triple<List<Event>, List<ActionResult>, IdentityHashMap<ActionResult, String>> {
        val state = context.currentStepState
        val isDeferredPlaceholder = state.committedObservation?.sampleId?.contains(":deferred:") == true
        val rawEvents: List<Event>
        val rawResults: List<ActionResult>
        if (isDeferredPlaceholder) {
            val defEv = state.deferredWindowEvents
            val pendEv = context.pendingEvents
            rawEvents = when {
                defEv.isEmpty() -> if (pendEv.isEmpty()) emptyList() else pendEv.toList()
                pendEv.isEmpty() -> defEv.toList()
                else -> ArrayList<Event>(defEv.size + pendEv.size).also { it.addAll(defEv); it.addAll(pendEv) }
            }
            val defRes = state.deferredWindowActionResults
            val pendRes = context.pendingActionResults
            rawResults = when {
                defRes.isEmpty() -> if (pendRes.isEmpty()) emptyList() else pendRes.toList()
                pendRes.isEmpty() -> defRes.toList()
                else -> ArrayList<ActionResult>(defRes.size + pendRes.size).also { it.addAll(defRes); it.addAll(pendRes) }
            }
        } else {
            val committed = context.committedObservation
            val latest = context.latestObservation
            if (latest != null) {
                val cEv = if (committed !== latest) committed?.events.orEmpty() else emptyList()
                val lEv = latest.events
                rawEvents = when {
                    cEv.isEmpty() -> lEv
                    lEv.isEmpty() -> cEv
                    else -> ArrayList<Event>(cEv.size + lEv.size).also { it.addAll(cEv); it.addAll(lEv) }
                }
                val cRes = if (committed !== latest) committed?.actionResults.orEmpty() else emptyList()
                val lRes = latest.actionResults
                rawResults = when {
                    cRes.isEmpty() -> lRes
                    lRes.isEmpty() -> cRes
                    else -> ArrayList<ActionResult>(cRes.size + lRes.size).also { it.addAll(cRes); it.addAll(lRes) }
                }
            } else {
                val cEv = committed?.events.orEmpty()
                val defEv = state.deferredWindowEvents
                val pendEv = context.pendingEvents
                val totalEv = cEv.size + defEv.size + pendEv.size
                rawEvents = if (totalEv == 0) emptyList() else ArrayList<Event>(totalEv).also {
                    if (cEv.isNotEmpty()) it.addAll(cEv)
                    if (defEv.isNotEmpty()) it.addAll(defEv)
                    if (pendEv.isNotEmpty()) it.addAll(pendEv)
                }
                val cRes = committed?.actionResults.orEmpty()
                val defRes = state.deferredWindowActionResults
                val pendRes = context.pendingActionResults
                val totalRes = cRes.size + defRes.size + pendRes.size
                rawResults = if (totalRes == 0) emptyList() else ArrayList<ActionResult>(totalRes).also {
                    if (cRes.isNotEmpty()) it.addAll(cRes)
                    if (defRes.isNotEmpty()) it.addAll(defRes)
                    if (pendRes.isNotEmpty()) it.addAll(pendRes)
                }
            }
        }
        val owners = IdentityHashMap<ActionResult, String>(rawResults.size * 2 + 2)
        for (i in 0 until rawResults.size) {
            val r = rawResults[i]
            context.actionResultOwners[r]?.let { owners[r] = it }
        }
        return Triple(rawEvents, rawResults, owners)
    }

    /**
     * Direct lightweight AI seat observation (`ENG-P026-005` / `ADR-022` / `ADR-019`):
     * projects only units authorized by [playerId]'s active [VisionSnapshot] straight from
     * live step state without materializing a full-map UI [Observation].
     */
    internal fun observeAiSeatDirectly(
        world: WorldHandle,
        input: Scenario,
        playerId: String,
        rawEvents: List<Event>,
        rawActionResults: List<ActionResult>,
        actionResultOwners: IdentityHashMap<ActionResult, String>,
        reclaimedOwners: Map<String, String>,
    ): PlayerObservation {
        val state = context.currentStepState
        val vision = context.automaticVisionSnapshots?.getValue(playerId)
        val knowledge = context.knowledgeStores?.getValue(playerId)?.snapshot(world)
        val bldKnow = context.buildingKnowledge[playerId]
        val buildingRevision = bldKnow?.revision ?: -1L
        val projector = playerObservationProjectors[playerId] ?: PlayerObservationProjector(world, input, playerId).also {
            playerObservationProjectors[playerId] = it
        }
        val map = input.map
        val stateUnits = state.units
        val ledger = state.productionLedger
        val observedTime = context.simulationTime

        // Pass 1: collect visible MutableUnits only (zero UnitObservation allocation for hidden units)
        val visibleMutable = ArrayList<MutableUnit>()
        val visibleIds = HashSet<String>()
        if (vision == null || !vision.isEmpty()) {
            for (u in stateUnits.values) {
                if (u.reclaimed || u.carriedBy != null) continue
                val queryPos = if (u.nativeTransportPlacement) {
                    Transport.queryPosition(u.position, true, map)
                } else {
                    u.position
                }
                if (projector.isVisible(vision, queryPos)) {
                    visibleMutable.add(u)
                    visibleIds.add(u.unitId)
                }
            }
            if (visibleMutable.size > 1) {
                visibleMutable.sortBy { it.unitId }
            }
        }

        // Pass 2: construct directly sanitized UnitObservation per visible unit (zero double-allocation `.copy(...)`)
        val visibleObs = ArrayList<UnitObservation>(visibleMutable.size)
        val visibleById = HashMap<String, UnitObservation>((visibleMutable.size * 4) / 3 + 2)
        val commandCapable = projector.isCommandCapableForAi
        var factoryQueues: ArrayList<FactoryQueueObservation>? = null
        var upgradeQueues: ArrayList<UpgradeQueueObservation>? = null
        val hasUpgrades = state.ordinaryUpgrades != null && ledger != null

        fun actionQueueFor(unit: MutableUnit): List<PendingUnitAction> =
            if (unit.definition.production != null) checkNotNull(ledger).actionQueue(unit.unitId)
            else unit.customActionState.queue

        for (i in 0 until visibleMutable.size) {
            val unit = visibleMutable[i]
            val own = unit.ownerPlayerId == playerId
            val def = unit.definition
            val subObs = if (SubmarineMotion.isSubmersible(def)) {
                SubmarineObservation(
                    surfaceIntent = if (own) unit.submarineSurfaceIntent else null,
                    verticalSpeed = if (own) unit.submarineVerticalSpeed else null,
                    underwater = UnitLocomotion.isSubmerged(unit),
                    surfacePresentation = unit.submarineSurfacePresentation,
                    maximumSpeed = UnitLocomotion.movement(unit).moveSpeed,
                    attackRange = if (def.combat != null) UnitCombat.range(unit) else 0.0,
                )
            } else null
            val rawAmphib = AmphibiousJetMotion.observation(unit, map)
            val amphibObs = if (rawAmphib == null || own) rawAmphib else rawAmphib.copy(
                flyingIntent = null,
                verticalSpeed = null,
                canDive = null,
            )
            val obsUnit = if (!own) {
                UnitObservation(
                    unitId = unit.unitId,
                    ownerPlayerId = unit.ownerPlayerId,
                    typeId = unit.typeId,
                    position = unit.position,
                    heading = unit.heading,
                    speed = unit.speed,
                    angularVelocity = unit.angularVelocity,
                    moveTarget = null,
                    pathPoints = EMPTY_UNMODIFIABLE_POSITIONS,
                    movementState = unit.movementState,
                    health = unit.health,
                    maxHealth = def.maximumHealth,
                    shield = def.shield?.let { ShieldObservation(unit.shield, it.maximum, unit.shieldDisplayDamage) },
                    energy = def.energy?.let { EnergyObservation(unit.energy, it.maximum, unit.energyRecharging) },
                    unitActions = null,
                    nuclearDoors = def.nuclearSilo?.let { unit.ordnance.doors },
                    attachment = unit.attachment?.takeIf { it.parentId in visibleIds }?.let {
                        AttachedUnitObservation(it.parentId, it.slot.number, checkNotNull(def.attachmentModule).empty)
                    },
                    attachmentOverview = null,
                    factoryRally = null,
                    submarine = subObs,
                    amphibiousJet = amphibObs,
                    carriedBy = unit.carriedBy,
                    transport = null,
                    transportExit = null,
                    alive = unit.alive,
                    attackTargetId = null,
                    turretHeading = unit.combat?.turretHeading ?: unit.heading,
                    cooldown = null,
                    height = unit.height,
                    pointDefense = null,
                    tasks = emptyList(),
                    moveArrival = null,
                    cohortEscortYielding = false,
                    holdPosition = false,
                    factoryExitPhasing = false,
                    constructionProgress = unit.constructionProgress,
                    mechPose = null,
                    waterPose = null,
                    hoverPose = null,
                    flightPose = null,
                    constructionTargetId = null,
                    diedAtStep = if (!unit.alive) state.wreckDeathSteps[unit.unitId] else null,
                )
            } else {
                val rawTasks = unit.tasks
                var tasksChanged = false
                val ownerTasks: List<UnitTask> = if (rawTasks.isEmpty()) {
                    emptyList()
                } else {
                    for (ti in 0 until rawTasks.size) {
                        val tid = rawTasks[ti].targetUnitId
                        if (tid != null && tid !in visibleIds) {
                            tasksChanged = true
                            break
                        }
                    }
                    if (!tasksChanged) {
                        rawTasks
                    } else {
                        val sanitized = ArrayList<UnitTask>(rawTasks.size)
                        for (ti in 0 until rawTasks.size) {
                            val task = rawTasks[ti]
                            sanitized.add(
                                if (task.targetUnitId != null && task.targetUnitId !in visibleIds) task.copy(targetUnitId = null) else task,
                            )
                        }
                        Collections.unmodifiableList(sanitized)
                    }
                }
                val rawAttackTargetId = when (rawTasks.firstOrNull()?.kind) {
                    UnitTaskKind.PATROL -> unit.primaryCombatTargetId
                    UnitTaskKind.ATTACK_MOVE, UnitTaskKind.GUARD -> unit.tacticalCombatTargetId
                    else -> unit.attackCommand?.targetUnitId
                }
                val hideAttack = rawAttackTargetId != null && rawAttackTargetId !in visibleIds
                val rawConstructTargetId = rawTasks.firstOrNull()?.takeIf {
                    unit.alive && unit.constructionWorking && (it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM) &&
                        stateUnits[it.targetUnitId]?.alive == true
                }?.targetUnitId
                val hideConstruct = rawConstructTargetId != null && rawConstructTargetId !in visibleIds
                val attachments = UnitAttachments.overview(state, unit)
                val factoryRally = unit.factoryRally.takeIf { def.production?.rallyEnabled == true && unit.alive }
                val uObs = UnitObservation(
                    unitId = unit.unitId,
                    ownerPlayerId = unit.ownerPlayerId,
                    typeId = unit.typeId,
                    position = unit.position,
                    heading = unit.heading,
                    speed = unit.speed,
                    angularVelocity = unit.angularVelocity,
                    moveTarget = if (hideAttack) null else unit.moveTarget,
                    pathPoints = if (hideAttack || unit.pathPoints.isEmpty()) EMPTY_UNMODIFIABLE_POSITIONS else immutable(unit.pathPoints),
                    movementState = unit.movementState,
                    health = unit.health,
                    maxHealth = def.maximumHealth,
                    shield = def.shield?.let { ShieldObservation(unit.shield, it.maximum, unit.shieldDisplayDamage) },
                    energy = def.energy?.let { EnergyObservation(unit.energy, it.maximum, unit.energyRecharging) },
                    unitActions = attachments?.let { UnitAttachments.observe(state, unit, it, observedTime) }
                        ?: NuclearOrdnance.observe(unit, nukesEnabled = input.nukesEnabled)
                        ?: CustomUnitActions.observe(unit, state.actionClock, input, actionQueueFor(unit), observedTime),
                    nuclearDoors = def.nuclearSilo?.let { unit.ordnance.doors },
                    attachment = unit.attachment?.let {
                        AttachedUnitObservation(it.parentId, it.slot.number, checkNotNull(def.attachmentModule).empty)
                    },
                    attachmentOverview = attachments,
                    factoryRally = factoryRally,
                    submarine = subObs,
                    amphibiousJet = amphibObs,
                    carriedBy = unit.carriedBy,
                    transport = Transport.observe(unit, stateUnits),
                    transportExit = unit.transportExit,
                    alive = unit.alive,
                    attackTargetId = if (hideAttack) null else rawAttackTargetId,
                    turretHeading = unit.combat?.turretHeading ?: unit.heading,
                    cooldown = unit.combat?.cooldown,
                    height = unit.height,
                    pointDefense = unit.pointDefense?.let { PointDefenseObservation(it.energy, it.exhausted) },
                    tasks = ownerTasks,
                    moveArrival = unit.moveArrival,
                    cohortEscortYielding = unit.cohortEscortYielding,
                    holdPosition = unit.holdPosition,
                    factoryExitPhasing = unit.factoryExitPhasing,
                    constructionProgress = unit.constructionProgress,
                    mechPose = null,
                    waterPose = null,
                    hoverPose = null,
                    flightPose = null,
                    constructionTargetId = if (hideConstruct) null else rawConstructTargetId,
                    diedAtStep = if (!unit.alive) state.wreckDeathSteps[unit.unitId] else null,
                )
                if (commandCapable && unit.alive) {
                    if (projector.isFactoryType(unit.typeId)) {
                        val rawQ = ledger?.queue(unit.unitId)
                        val items = if (rawQ.isNullOrEmpty()) emptyList() else ArrayList<ProductionQueueItem>(rawQ.size).also { list ->
                            for (qi in 0 until rawQ.size) {
                                val item = rawQ[qi]
                                list.add(ProductionQueueItem(item.typeId, item.progress))
                            }
                        }
                        val fqs = factoryQueues ?: ArrayList<FactoryQueueObservation>(8).also { factoryQueues = it }
                        fqs.add(FactoryQueueObservation(unit.unitId, items, factoryRally))
                    }
                    if (projector.isUpgradeType(unit.typeId)) {
                        val rawUq = if (hasUpgrades) ledger.upgradeQueue(unit.unitId) else null
                        val uItems = if (rawUq.isNullOrEmpty()) emptyList() else ArrayList<UpgradeQueueItem>(rawUq.size).also { list ->
                            for (qi in 0 until rawUq.size) {
                                val item = rawUq[qi]
                                list.add(UpgradeQueueItem(item.actionKey, item.targetTypeId, item.progress))
                            }
                        }
                        val uqs = upgradeQueues ?: ArrayList<UpgradeQueueObservation>(8).also { upgradeQueues = it }
                        uqs.add(UpgradeQueueObservation(unit.unitId, uItems))
                    }
                }
                uObs
            }
            visibleObs.add(obsUnit)
            visibleById[unit.unitId] = obsUnit
        }

        val credits = ledger?.rawPreciseBalances?.get(playerId)
        val balance = credits?.toLong() ?: ledger?.balances?.get(playerId)
        val matchOutcome = state.matchRuntime?.observe()
        return projector.observeDirectForAi(
            stepIndex = context.stepIndex,
            simulationTime = observedTime,
            hasAdvanced = context.hasAdvanced,
            vision = vision,
            knowledge = knowledge,
            buildingRevision = buildingRevision,
            authorizedBuildings = bldKnow,
            visibleUnits = visibleObs,
            visibleIds = visibleIds,
            visibleById = visibleById,
            rawEvents = rawEvents,
            rawActionResults = rawActionResults,
            actionResultOwners = actionResultOwners,
            reclaimedOwners = reclaimedOwners,
            balance = balance,
            credits = credits,
            factoryQueues = factoryQueues ?: emptyList(),
            upgradeQueues = upgradeQueues ?: emptyList(),
            matchOutcome = matchOutcome,
            ownBlueprints = state.blueprintPool.forOwner(playerId),
            ownDestroyed = state.destroyedBuildingLog.forOwner(playerId),
            rememberedBuildings = state.fogBuildingGhosts.forViewer(playerId),
        )
    }

    fun observe(): Observation {
        check(!context.isClosed) { "Simulation is closed" }
        return context.latestObservation ?: recordObservation()
    }

    fun observePlayer(world: WorldHandle, playerId: String): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        var declared = false
        for (i in 0 until input.players.size) {
            if (input.players[i].playerId == playerId) {
                declared = true
                break
            }
        }
        if (!declared) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        val observation = observe()
        return observePlayerWithBaseline(
            world = world,
            input = input,
            playerId = playerId,
            observation = observation,
            committed = context.committedObservation,
            owners = null,
            reclaimedOwners = null,
            nativeTransportPlacements = null,
        )
    }

    internal fun buildActionResultOwners(
        observation: Observation,
        committed: Observation?,
    ): IdentityHashMap<ActionResult, String> {
        val owners = IdentityHashMap<ActionResult, String>()
        committed?.actionResults?.let { committedResults ->
            for (i in 0 until committedResults.size) {
                val result = committedResults[i]
                context.actionResultOwners[result]?.let { owners[result] = it }
            }
        }
        val obsResults = observation.actionResults
        for (i in 0 until obsResults.size) {
            val result = obsResults[i]
            context.actionResultOwners[result]?.let { owners[result] = it }
        }
        return owners
    }

    internal fun buildUnitVisibilityMetadata(): Pair<Map<String, String>, Set<String>> {
        if (!context.currentStepState.hasVisibilityMetadataUnits) {
            return EMPTY_VISIBILITY_METADATA
        }
        var reclaimedOwners: LinkedHashMap<String, String>? = null
        var nativeTransportPlacements: HashSet<String>? = null
        for (unit in context.units.values) {
            if (unit.reclaimed) {
                val map = reclaimedOwners ?: LinkedHashMap<String, String>().also { reclaimedOwners = it }
                map[unit.unitId] = unit.ownerPlayerId
            }
            if (unit.nativeTransportPlacement) {
                val set = nativeTransportPlacements ?: HashSet<String>().also { nativeTransportPlacements = it }
                set.add(unit.unitId)
            }
        }
        if (reclaimedOwners == null && nativeTransportPlacements == null) {
            context.currentStepState.hasVisibilityMetadataUnits = false
            return EMPTY_VISIBILITY_METADATA
        }
        return (reclaimedOwners ?: emptyMap()) to (nativeTransportPlacements ?: emptySet())
    }

    private companion object {
        val EMPTY_VISIBILITY_METADATA: Pair<Map<String, String>, Set<String>> = emptyMap<String, String>() to emptySet()
        val EMPTY_UNMODIFIABLE_POSITIONS: List<Position> = Collections.unmodifiableList(ArrayList(0))
    }

    internal fun observePlayerWithBaseline(
        world: WorldHandle,
        input: Scenario,
        playerId: String,
        observation: Observation,
        committed: Observation?,
        owners: IdentityHashMap<ActionResult, String>?,
        reclaimedOwners: Map<String, String>?,
        nativeTransportPlacements: Set<String>?,
    ): PlayerObservation {
        val vision = context.automaticVisionSnapshots?.getValue(playerId)
        val knowledge = context.knowledgeStores?.getValue(playerId)?.snapshot(world)
        val bldKnow = context.buildingKnowledge[playerId]
        val buildingRevision = bldKnow?.revision ?: -1L
        val actionRevision = context.playerActionRevisions[playerId] ?: 0L
        val blueprintPool = context.currentStepState.blueprintPool
        val destroyedLog = context.currentStepState.destroyedBuildingLog
        val fogGhosts = context.currentStepState.fogBuildingGhosts
        val blueprintRevision = blueprintPool.revision
        val destroyedBuildingRevision = destroyedLog.revision
        val fogBuildingGhostRevision = fogGhosts.revision
        val existingProjector = playerObservationProjectors[playerId]
        if (existingProjector != null) {
            existingProjector.cachedIfUnchanged(
                observation = observation,
                committed = committed,
                hasVision = vision != null,
                visionEpoch = vision?.epoch ?: 0L,
                hasKnowledge = knowledge != null,
                knowledgeRevision = knowledge?.revision ?: 0L,
                buildingRevision = buildingRevision,
                actionRevision = actionRevision,
                blueprintRevision = blueprintRevision,
                destroyedBuildingRevision = destroyedBuildingRevision,
                fogBuildingGhostRevision = fogBuildingGhostRevision,
            )?.let { return it }
        }
        val projector = existingProjector ?: PlayerObservationProjector(world, input, playerId).also {
            playerObservationProjectors[playerId] = it
        }
        val resolvedOwners = owners ?: buildActionResultOwners(observation, committed)
        val resolvedMeta = if (reclaimedOwners != null && nativeTransportPlacements != null) {
            reclaimedOwners to nativeTransportPlacements
        } else {
            buildUnitVisibilityMetadata()
        }
        val frame = PlayerObservationFrame(
            observation,
            committed,
            vision,
            knowledge,
            actionRevision,
            context.hasAdvanced,
            resolvedOwners,
            resolvedMeta.first,
            resolvedMeta.second,
            buildingRevision = buildingRevision,
            authorizedBuildings = bldKnow,
            blueprintRevision = blueprintRevision,
            ownBlueprints = blueprintPool.forOwner(playerId),
            destroyedBuildingRevision = destroyedBuildingRevision,
            ownDestroyedBuildings = destroyedLog.forOwner(playerId),
            fogBuildingGhostRevision = fogBuildingGhostRevision,
            rememberedBuildings = fogGhosts.forViewer(playerId),
        )
        return projector.observe(frame)
    }

    /**
     * Read-only post-match full-map replay observation (`ENG-P018-004` / `ADR-015`).
     * Strictly throws if the match has not reached a terminal outcome, physically preventing
     * mid-match eliminated players (e.g. 2v2 eliminated teammate) from unlocking enemy fog.
     */
    fun observePostMatchFullMap(world: WorldHandle, viewerPlayerId: String): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        if (input.players.none { it.playerId == viewerPlayerId }) {
            throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
        }
        if (!context.matchRules.isMatchFinished) {
            throw IllegalStateException("POST_MATCH_REPLAY_FORBIDDEN: Match is still ongoing (ADR-015)")
        }
        return projectFullMapObservation(world, input, viewerPlayerId, reuseSpectatorCache = false)
    }

    /**
     * Real-time full-map no-fog observation strictly gated to pure all-AI offline spectator
     * matches (zero [PlayerControl.LOCAL] seats) or finished matches (`ENG-P024-009` / `ADR-015`).
     * Any match containing an active [PlayerControl.LOCAL] seat throws immediately before reading
     * unauthorized world state.
     */
    fun observeSpectatorFullMap(world: WorldHandle, viewerPlayerId: String? = null): PlayerObservation {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        val hasLocalHuman = input.players.any { it.control == PlayerControl.LOCAL }
        if (hasLocalHuman && !context.matchRules.isMatchFinished) {
            throw IllegalStateException("SPECTATOR_FULL_MAP_FORBIDDEN: Match has active human player (ADR-015)")
        }
        val effectiveViewerId = if (viewerPlayerId != null) {
            if (input.players.none { it.playerId == viewerPlayerId }) {
                throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
            }
            viewerPlayerId
        } else {
            SimulationContext.SPECTATOR_VIEWER_ID
        }
        return projectFullMapObservation(world, input, effectiveViewerId, reuseSpectatorCache = true)
    }

    /**
     * Authoritative per-second credits income for [playerId], summing all alive ready income-bearing
     * units owned by [playerId] with the active match `incomeMultiplier` (`ENG-TEST015-002`).
     * Single source of truth shared with [observeSpectatorScoreboard].
     */
    fun observePlayerIncomePerSecond(world: WorldHandle, playerId: String): Double {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        val incomeMult = activeIncomeMultiplier(input)
        var total = 0.0
        for (unit in context.units.values) {
            if (!unit.alive || unit.ownerPlayerId != playerId) continue
            total += unitNetIncomePerSecond(unit, incomeMult)
        }
        return total
    }

    private fun activeIncomeMultiplier(input: Scenario): Float =
        context.currentStepState.matchRuntime?.incomeMultiplier
            ?: input.matchRulesContract?.incomeMultiplier
            ?: 1.0f

    private fun unitNetIncomePerSecond(unit: MutableUnit, incomeMult: Float): Double {
        val inc = unit.definition.income ?: return 0.0
        if (inc.period <= 0f || !BuildingWork.isReady(unit)) return 0.0
        val eff = if (inc.credits > 0f && incomeMult != 1.0f) inc.credits * incomeMult else inc.credits
        return eff.toDouble() * (60.0 / inc.period.toDouble())
    }

    /**
     * Read-only economy and army comparison scoreboard strictly gated to pure all-AI offline
     * spectator matches (zero [PlayerControl.LOCAL] seats) or finished matches (`ENG-P024-009` / `ADR-015`).
     */
    fun observeSpectatorScoreboard(world: WorldHandle): List<SpectatorPlayerSummary> {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        val hasLocalHuman = input.players.any { it.control == PlayerControl.LOCAL }
        if (hasLocalHuman && !context.matchRules.isMatchFinished) {
            throw IllegalStateException("SPECTATOR_SCOREBOARD_FORBIDDEN: Match has active human player (ADR-015)")
        }
        val participants = input.players.filterNot { it.playerId.equals("neutral", ignoreCase = true) }
        if (participants.isEmpty()) return emptyList()

        val mobileCounts = LinkedHashMap<String, Int>(participants.size * 2)
        val buildingCounts = LinkedHashMap<String, Int>(participants.size * 2)
        val incomePerSec = LinkedHashMap<String, Double>(participants.size * 2)
        for (p in participants) {
            mobileCounts[p.playerId] = 0
            buildingCounts[p.playerId] = 0
            incomePerSec[p.playerId] = 0.0
        }
        val incomeMult = activeIncomeMultiplier(input)
        for (unit in context.units.values) {
            if (!unit.alive) continue
            val owner = unit.ownerPlayerId
            if (owner !in mobileCounts) continue
            if (unit.definition.building != null) {
                buildingCounts[owner] = (buildingCounts[owner] ?: 0) + 1
            } else {
                mobileCounts[owner] = (mobileCounts[owner] ?: 0) + 1
            }
            val unitInc = unitNetIncomePerSecond(unit, incomeMult)
            if (unitInc != 0.0) {
                incomePerSec[owner] = (incomePerSec[owner] ?: 0.0) + unitInc
            }
        }
        val ledger = context.productionLedger
        val preciseBalances = ledger?.rawPreciseBalances
        val intBalances = ledger?.balances
        val matchStats = context.currentStepState.matchRuntime?.participants
        val out = ArrayList<SpectatorPlayerSummary>(participants.size)
        for (p in participants) {
            val pid = p.playerId
            val credits = preciseBalances?.get(pid)?.toLong()
                ?: intBalances?.get(pid)
                ?: input.economyContract?.initialBalances?.get(pid)
                ?: 0L
            val mob = mobileCounts[pid] ?: 0
            val bld = buildingCounts[pid] ?: 0
            val status = matchStats?.get(pid)?.status
            val eliminated = status == MatchPlayerStatus.ELIMINATED || (status == null && mob + bld == 0)
            out += SpectatorPlayerSummary(
                playerId = pid,
                teamId = p.teamId,
                credits = credits,
                incomePerSecond = incomePerSec[pid] ?: 0.0,
                mobileUnitCount = mob,
                buildingCount = bld,
                totalAliveCount = mob + bld,
                eliminated = eliminated,
            )
        }
        return Collections.unmodifiableList(out)
    }

    private fun projectFullMapObservation(
        world: WorldHandle,
        input: Scenario,
        viewerPlayerId: String,
        reuseSpectatorCache: Boolean,
    ): PlayerObservation {
        val observation = observe()
        val committed = context.committedObservation
        val allBuildingCells = context.buildingTerrain?.cells ?: emptySet()
        val fullMapBuildingRev = allBuildingCells.hashCode().toLong()
        val isNeutralSpectator = viewerPlayerId == SimulationContext.SPECTATOR_VIEWER_ID
        val actionRevision = if (isNeutralSpectator) 0L else (context.playerActionRevisions[viewerPlayerId] ?: 0L)
        val blueprintPool = context.currentStepState.blueprintPool
        val destroyedLog = context.currentStepState.destroyedBuildingLog
        val blueprintRevision = if (isNeutralSpectator) 0L else blueprintPool.revision
        val destroyedBuildingRevision = if (isNeutralSpectator) 0L else destroyedLog.revision

        if (reuseSpectatorCache) {
            val existing = spectatorFullMapProjector
            if (existing != null && spectatorFullMapViewerId == viewerPlayerId) {
                existing.cachedIfUnchanged(
                    observation = observation,
                    committed = committed,
                    hasVision = false,
                    visionEpoch = 0L,
                    hasKnowledge = false,
                    knowledgeRevision = 0L,
                    buildingRevision = fullMapBuildingRev,
                    actionRevision = actionRevision,
                    blueprintRevision = blueprintRevision,
                    destroyedBuildingRevision = destroyedBuildingRevision,
                )?.let { return it }
            }
        }

        val owners = buildActionResultOwners(observation, committed)
        val meta = buildUnitVisibilityMetadata()
        val fullMapBuildings = if (allBuildingCells.isEmpty()) null else BuildingKnowledge.projected(null, allBuildingCells)
        val frame = PlayerObservationFrame(
            current = observation,
            committed = committed,
            vision = null,
            knowledge = null,
            actionRevision = actionRevision,
            hasAdvanced = context.hasAdvanced,
            resultOwners = owners,
            reclaimedOwners = meta.first,
            nativeTransportPlacements = meta.second,
            buildingRevision = fullMapBuildingRev,
            authorizedBuildings = fullMapBuildings,
            blueprintRevision = blueprintRevision,
            ownBlueprints = if (isNeutralSpectator) {
                ConstructionBlueprintPool.EMPTY_UNMODIFIABLE_BLUEPRINTS
            } else {
                blueprintPool.forOwner(viewerPlayerId)
            },
            destroyedBuildingRevision = destroyedBuildingRevision,
            ownDestroyedBuildings = if (isNeutralSpectator) {
                DestroyedBuildingLog.EMPTY_UNMODIFIABLE_RECORDS
            } else {
                destroyedLog.forOwner(viewerPlayerId)
            },
        )
        val projector = if (reuseSpectatorCache) {
            val cached = spectatorFullMapProjector
            if (cached != null && spectatorFullMapViewerId == viewerPlayerId) {
                cached
            } else {
                PlayerObservationProjector(
                    world = world,
                    scenario = input,
                    playerId = viewerPlayerId,
                    spectatorIncludeAllQueues = true,
                ).also {
                    spectatorFullMapProjector = it
                    spectatorFullMapViewerId = viewerPlayerId
                }
            }
        } else {
            PlayerObservationProjector(
                world = world,
                scenario = input,
                playerId = viewerPlayerId,
                spectatorIncludeAllQueues = true,
            )
        }
        return projector.observe(frame)
    }

    internal fun projectorCacheHitsForTest(playerId: String): Long =
        playerObservationProjectors[playerId]?.cacheHits ?: 0L

    internal fun projectorFullProjectionsForTest(playerId: String): Long =
        playerObservationProjectors[playerId]?.fullProjections ?: 0L


    internal fun materializeRetainedSnapshotsBeforeInPlaceMutation() {
        if (context.aiSession.inAiBatchSubmission) return
        val state = context.currentStepState
        // Never drain `deferredWindow*` or replace a `:deferred:` placeholder here: its payload supplier is
        // stateless/empty, and any deferred events/projectiles/sounds must remain intact until a real external
        // `observe()` or a rendering-frame `CandidateStep.publish(materializeObservation = true)` merges them.
        if (state.committedObservation?.sampleId?.contains(":deferred:") != true) {
            context.committedObservation?.ensureMaterialized()
        }
        context.latestObservation?.ensureMaterialized()
        if (state.unmaterializedObservations.isNotEmpty()) {
            val pending = state.unmaterializedObservations.toList()
            state.unmaterializedObservations.clear()
            for (obs in pending) {
                obs.ensureMaterialized()
            }
        }
    }

    private fun recordObservation(): Observation {
        val state = context.currentStepState
        val wasDeferredPlaceholder = state.committedObservation?.sampleId?.contains(":deferred:") == true
        if (wasDeferredPlaceholder) {
            val hasBetweenStepPending = context.pendingEvents.isNotEmpty() ||
                context.pendingActionResults.isNotEmpty() ||
                context.pendingProjectileEvents.isNotEmpty() ||
                state.pendingSoundTriggers.isNotEmpty()
            val settledCommitted = makeObservation(
                observedStep = context.stepIndex,
                observedTime = context.simulationTime,
                advanced = context.hasAdvanced,
                observedRevision = context.revision,
                includeDeferredWindow = true,
                includeCurrentPending = false,
            )
            context.setCommittedObservation(settledCommitted)
            val built = if (hasBetweenStepPending) {
                makeObservation(
                    observedStep = context.stepIndex,
                    observedTime = context.simulationTime,
                    advanced = context.hasAdvanced,
                    observedRevision = context.revision,
                    includeDeferredWindow = false,
                    includeCurrentPending = true,
                )
            } else {
                settledCommitted
            }
            context.setLatestObservation(built)
            return built
        }
        val built = makeObservation(context.stepIndex, context.simulationTime, context.hasAdvanced, context.revision)
        context.setLatestObservation(built)
        return built
    }

    internal fun makeObservation(
        observedStep: Long,
        observedTime: Double,
        advanced: Boolean,
        observedRevision: Long,
        includeDeferredWindow: Boolean = true,
        includeCurrentPending: Boolean = true,
        drainDeferredWindow: Boolean = true,
        registerUnmaterialized: Boolean = true,
    ): Observation {
        val currentScenario = checkNotNull(context.currentScenario)
        val capturedState = context.currentStepState
        val deferredEvents = if (includeDeferredWindow && capturedState.deferredWindowEvents.isNotEmpty()) {
            capturedState.deferredWindowEvents.toList().also {
                if (drainDeferredWindow) capturedState.deferredWindowEvents.clear()
            }
        } else emptyList()
        val deferredResults = if (includeDeferredWindow && capturedState.deferredWindowActionResults.isNotEmpty()) {
            capturedState.deferredWindowActionResults.toList().also {
                if (drainDeferredWindow) capturedState.deferredWindowActionResults.clear()
            }
        } else emptyList()
        val deferredProjEvents = if (includeDeferredWindow && capturedState.deferredWindowProjectileEvents.isNotEmpty()) {
            capturedState.deferredWindowProjectileEvents.toList().also {
                if (drainDeferredWindow) capturedState.deferredWindowProjectileEvents.clear()
            }
        } else emptyList()

        val mergedEvents = when {
            deferredEvents.isEmpty() -> if (includeCurrentPending) context.pendingEvents.toList() else emptyList()
            !includeCurrentPending || context.pendingEvents.isEmpty() -> deferredEvents
            else -> deferredEvents + context.pendingEvents
        }
        val mergedActionResults = when {
            deferredResults.isEmpty() -> if (includeCurrentPending) context.pendingActionResults.toList() else emptyList()
            !includeCurrentPending || context.pendingActionResults.isEmpty() -> deferredResults
            else -> deferredResults + context.pendingActionResults
        }
        val mergedProjectileEvents = when {
            deferredProjEvents.isEmpty() -> if (includeCurrentPending) context.pendingProjectileEvents.toList() else emptyList()
            !includeCurrentPending || context.pendingProjectileEvents.isEmpty() -> deferredProjEvents
            else -> deferredProjEvents + context.pendingProjectileEvents
        }
        val timedSounds: List<Pair<Long, SoundTriggerObservation>>?
        val mergedSounds: List<SoundTriggerObservation>
        val hasDeferredSounds = includeDeferredWindow && capturedState.deferredWindowSoundTriggers.isNotEmpty()
        val currentSounds = if (includeCurrentPending) capturedState.pendingSoundTriggers else emptyList()
        if (!hasDeferredSounds) {
            timedSounds = null
            mergedSounds = currentSounds.toList()
        } else {
            val combined = ArrayList<Pair<Long, SoundTriggerObservation>>(
                capturedState.deferredWindowSoundTriggers.size + currentSounds.size,
            )
            combined.addAll(capturedState.deferredWindowSoundTriggers)
            for (trigger in currentSounds) {
                combined.add(observedStep to trigger)
            }
            if (drainDeferredWindow) {
                capturedState.deferredWindowSoundTriggers.clear()
            }
            timedSounds = Collections.unmodifiableList(combined)
            mergedSounds = combined.map { it.second }
        }
        val gen = context.currentWorldGeneration
        lateinit var obsRef: Observation
        val ledger = capturedState.productionLedger
        val lazyCombat = currentScenario.combatContract?.let {
            CombatObservation(capturedState.combatFrame, capturedState.nextObjectId) {
                checkNotNull(obsRef.ensureMaterialized().combat).weapons
            }
        }
        val lazyEconomy = ledger?.let {
            EconomyObservation(it.rawPreciseBalances) {
                checkNotNull(obsRef.ensureMaterialized().economy)
            }
        }
        val lazyProduction = ledger?.let {
            ProductionObservation(capturedState.lastBirthSerial) {
                checkNotNull(obsRef.ensureMaterialized().production).units
            }
        }
        val lazyUpgrades = capturedState.ordinaryUpgrades?.let {
            UpgradeObservation {
                checkNotNull(obsRef.ensureMaterialized().upgrades).queues
            }
        }
        val lazyConstruction = if (MatchRuleEngine.constructionNamespaceEnabled(currentScenario)) {
            ConstructionObservation(capturedState.buildingWork.clock) {
                checkNotNull(obsRef.ensureMaterialized().construction)
            }
        } else null

        obsRef = Observation(
            sampleId = "${currentScenario.scenarioId}:$gen:${if (advanced) "step$observedStep" else "initial"}:$observedRevision",
            worldId = "${currentScenario.scenarioId}:$gen",
            scenarioId = currentScenario.scenarioId,
            stepIndex = observedStep,
            simulationTime = observedTime,
            events = mergedEvents,
            actionResults = mergedActionResults,
            projectileEvents = mergedProjectileEvents,
            soundTriggers = mergedSounds,
            combat = lazyCombat,
            economy = lazyEconomy,
            production = lazyProduction,
            upgrades = lazyUpgrades,
            construction = lazyConstruction,
            timedSoundTriggers = timedSounds,
            matchOutcome = capturedState.matchRuntime?.observe(),
        ) {
            buildWorldObservationPayload(currentScenario, capturedState, observedTime)
        }
        if (registerUnmaterialized) {
            capturedState.unmaterializedObservations.removeAll { it.isMaterialized }
            capturedState.unmaterializedObservations += obsRef
        }
        return obsRef
    }

    private fun buildWorldObservationPayload(
        currentScenario: Scenario,
        capturedState: StepState,
        observedTime: Double,
    ): LazyObservationPayload {
        materializedObservationCount++
        val stateUnits = capturedState.units
        val ordered = stateUnits.values
        val ledger = capturedState.productionLedger
        fun actionQueueFor(unit: MutableUnit): List<PendingUnitAction> =
            if (unit.definition.production != null) checkNotNull(ledger).actionQueue(unit.unitId)
            else unit.customActionState.queue

        val unitObs = ordered.filter { !it.reclaimed }.sortedBy { it.unitId }.map { unit ->
            val attachments = UnitAttachments.overview(capturedState, unit)
            UnitObservation(
                unitId = unit.unitId,
                ownerPlayerId = unit.ownerPlayerId,
                typeId = unit.typeId,
                position = unit.position,
                heading = unit.heading,
                speed = unit.speed,
                angularVelocity = unit.angularVelocity,
                moveTarget = unit.moveTarget,
                pathPoints = if (unit.pathPoints.isEmpty()) EMPTY_UNMODIFIABLE_POSITIONS else immutable(unit.pathPoints),
                movementState = unit.movementState,
                health = unit.health,
                maxHealth = unit.definition.maximumHealth,
                shield = unit.definition.shield?.let { ShieldObservation(unit.shield, it.maximum, unit.shieldDisplayDamage) },
                energy = unit.definition.energy?.let { EnergyObservation(unit.energy, it.maximum, unit.energyRecharging) },
                unitActions = attachments?.let { UnitAttachments.observe(capturedState, unit, it, observedTime) }
                    ?: NuclearOrdnance.observe(unit, nukesEnabled = currentScenario.nukesEnabled)
                    ?: CustomUnitActions.observe(unit, capturedState.actionClock, currentScenario, actionQueueFor(unit), observedTime),
                nuclearDoors = unit.definition.nuclearSilo?.let { unit.ordnance.doors },
                attachment = unit.attachment?.let {
                    AttachedUnitObservation(it.parentId, it.slot.number, checkNotNull(unit.definition.attachmentModule).empty)
                },
                attachmentOverview = attachments,
                factoryRally = unit.factoryRally.takeIf { unit.definition.production?.rallyEnabled == true && unit.alive },
                submarine = if (SubmarineMotion.isSubmersible(unit.definition)) SubmarineObservation(
                    unit.submarineSurfaceIntent,
                    unit.submarineVerticalSpeed,
                    UnitLocomotion.isSubmerged(unit),
                    unit.submarineSurfacePresentation,
                    UnitLocomotion.movement(unit).moveSpeed,
                    if (unit.definition.combat != null) UnitCombat.range(unit) else 0.0,
                ) else null,
                amphibiousJet = AmphibiousJetMotion.observation(unit, currentScenario.map),
                carriedBy = unit.carriedBy,
                transport = Transport.observe(unit, stateUnits),
                transportExit = unit.transportExit,
                alive = unit.alive,
                attackTargetId = when (unit.tasks.firstOrNull()?.kind) {
                    UnitTaskKind.PATROL -> unit.primaryCombatTargetId
                    UnitTaskKind.ATTACK_MOVE, UnitTaskKind.GUARD -> unit.tacticalCombatTargetId
                    else -> unit.attackCommand?.targetUnitId
                },
                turretHeading = unit.combat?.turretHeading ?: unit.heading,
                cooldown = unit.combat?.cooldown,
                height = unit.height,
                pointDefense = unit.pointDefense?.let { PointDefenseObservation(it.energy, it.exhausted) },
                tasks = unit.tasks,
                moveArrival = unit.moveArrival,
                cohortEscortYielding = unit.cohortEscortYielding,
                holdPosition = unit.holdPosition,
                factoryExitPhasing = unit.factoryExitPhasing,
                constructionProgress = unit.constructionProgress,
                mechPose = MechMotion.pose(unit),
                waterPose = if (unit.definition.movement.type == MovementType.WATER && unit.definition.fixedUnderwaterTarget == null)
                    WaterPose(unit.bodyReversing, unit.sinkSpeed, unit.waterSettled) else null,
                hoverPose = if (unit.definition.movement.hover != null) HoverPose(unit.flightVelocity, unit.heightPhase) else null,
                flightPose = if (unit.definition.movement.type == MovementType.AIR && unit.amphibiousState == null) FlightPose(
                    unit.flightVelocity,
                    unit.height,
                    unit.heightPhase,
                    unit.rotorPhase,
                    ScreenPlane.normalize(unit.heading + unit.rotorPhase),
                    unit.rotorHeightOffset,
                    if (unit.definition.afterburn != null || BomberRules.supports(unit.definition)) FlightFallPose(
                        unit.sinkSpeed,
                        unit.flightLanded,
                        unit.flightLandedInWater,
                        unit.waterSettled,
                    ) else null,
                ) else null,
                constructionTargetId = unit.tasks.firstOrNull()?.takeIf {
                    unit.alive && unit.constructionWorking && (it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM) &&
                        stateUnits[it.targetUnitId]?.alive == true
                }?.targetUnitId,
                diedAtStep = if (!unit.alive) capturedState.wreckDeathSteps[unit.unitId] else null,
            )
        }

        val reclaimedUnitIds = if (currentScenario.maintenanceContract != null ||
            currentScenario.unitDefinitions.values.any { it.maintenance != null }
        ) ordered.filter { unit -> unit.reclaimed }.map { unit -> unit.unitId }.sorted() else null

        val projectileObs = capturedState.projectiles.map(context.combat::projectileObservation)
        val economyObs = ledger?.observe()
        val incomeObs = ordered.filter { it.definition.income != null }.map {
            IncomeStateObservation(it.unitId, it.incomeElapsed)
        }
        val upgradesObs = capturedState.ordinaryUpgrades?.observe(checkNotNull(ledger))
        val constructionObs = if (MatchRuleEngine.constructionNamespaceEnabled(currentScenario)) ConstructionObservation(
            capturedState.buildingWork.clock,
            ordered.filter { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) }.map {
                ConstructedBuildingObservation(it.unitId, checkNotNull(it.objectId), it.updateKey, it.constructionProgress)
            },
            ordered.filter { !it.reclaimed && (it.definition.builder != null || it.definition.maintenance != null) }.map {
                ConstructionWorkerObservation(
                    it.unitId,
                    it.constructionElapsed,
                    it.constructionRetryTime,
                    it.constructionPreparation,
                    it.constructionWorking,
                    it.previousWorkTargetActive,
                    it.singleNodePathCount,
                    it.logicalRequestX,
                    it.logicalRequestY,
                    it.movementRequested,
                    Collections.unmodifiableList(it.pendingPathNodeCounts.toList()),
                    Collections.unmodifiableList(it.consumedPathNodeCounts.toList()),
                    it.qBeforeDispatch,
                )
            },
            capturedState.buildingWork.nonces,
        ) else null

        val productionObs = ledger?.let {
            ProductionObservation(
                capturedState.lastBirthSerial,
                ordered.mapNotNull { unit ->
                    unit.producerId?.let { producer ->
                        ProducedUnitObservation(unit.unitId, checkNotNull(unit.objectId), unit.updateKey, producer, unit.birthRemaining)
                    }
                },
            )
        }

        val combatObs = currentScenario.combatContract?.let {
            CombatObservation(
                capturedState.combatFrame,
                capturedState.nextObjectId,
                ordered.flatMap { unit ->
                    val slots = unit.namedWeaponSlots
                    if (slots != null) {
                        val assembly = checkNotNull(unit.definition.combat).weaponAssembly
                        val assembled = assembly.slots
                        List(slots.size) { i ->
                            NamedWeaponRuntime.observationSlot(unit, assembly, assembled[i], slots[i])
                        }
                    } else listOfNotNull(
                        unit.combat?.let {
                            UnitWeaponObservation(
                                unit.unitId,
                                checkNotNull(unit.objectId),
                                it.randomCounter,
                                it.offset,
                                it.targetId,
                                it.angularVelocity,
                                OrdinaryWeapon.pivot(unit),
                                OrdinaryWeapon.muzzle(unit),
                                it.cooldown,
                                it.oddShot,
                                idle = WeaponIdleObservation(
                                    it.idleBaseHeading,
                                    it.idleTimer,
                                    it.idleOffset,
                                    it.idleDirection,
                                    it.idleReached,
                                    it.idleHold,
                                ),
                            )
                        },
                    )
                },
            )
        }

        return LazyObservationPayload(
            units = unitObs,
            projectiles = projectileObs,
            combat = combatObs,
            economy = economyObs,
            production = productionObs,
            upgrades = upgradesObs,
            construction = constructionObs,
            incomeStates = incomeObs,
            reclaimedUnitIds = reclaimedUnitIds,
        )
    }
}
