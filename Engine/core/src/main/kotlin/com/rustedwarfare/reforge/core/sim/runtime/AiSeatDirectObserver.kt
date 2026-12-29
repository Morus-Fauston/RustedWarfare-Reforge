package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Direct zero-copy AI-seat observation helper owned by [WorldObservationBuilder].
 *
 * Projects only units authorized by a player's active [VisionSnapshot] straight from live
 * [StepState] without materializing a full-map UI [Observation].
 */
internal class AiSeatDirectObserver(
    private val context: SimulationContext,
    private val projectorFor: (world: WorldHandle, input: Scenario, playerId: String) -> PlayerObservationProjector,
) {
    private val emptyPositions: List<Position> = Collections.emptyList()

    internal fun observeAiSeatDirectly(
        world: WorldHandle,
        input: Scenario,
        playerId: String,
        baseline: PublicationWindow.Baseline,
        reclaimedOwners: Map<String, String>,
    ): PlayerObservation {
        val state = context.currentStepState
        val vision = context.automaticVisionSnapshots?.getValue(playerId)
        val knowledge = context.knowledgeStores?.getValue(playerId)?.snapshot(world)
        val bldKnow = context.buildingKnowledge[playerId]
        val buildingRevision = bldKnow?.revision ?: -1L
        val projector = projectorFor(world, input, playerId)
        val map = input.map
        val stateUnits = state.units
        val ledger = state.productionLedger
        val observedTime = context.simulationTime

        val visibleMutable = ArrayList<MutableUnit>()
        val visibleIds = HashSet<String>()
        if (vision == null || !vision.isEmpty()) {
            for (u in stateUnits.values) {
                if (u.reclaimed || u.carriedBy != null) continue
                if (PlayableZoneRuntime.isUnitDormant(u, stateUnits, map)) continue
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
                buildForeignVisibleUnitObservation(unit, state, subObs, amphibObs, visibleIds)
            } else {
                val uObs = buildOwnVisibleUnitObservation(
                    unit = unit,
                    state = state,
                    input = input,
                    observedTime = observedTime,
                    subObs = subObs,
                    amphibObs = amphibObs,
                    visibleIds = visibleIds,
                    actionQueueFor = ::actionQueueFor,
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
                        fqs.add(FactoryQueueObservation(unit.unitId, items, uObs.factoryRally))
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
        val cohortEvents = if (baseline.missions.isEmpty()) emptyList() else
            baseline.missions.filter { it.ownerPlayerId == playerId }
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
            rawEvents = baseline.events,
            rawActionResults = baseline.results,
            actionResultOwners = baseline.owners,
            reclaimedOwners = reclaimedOwners,
            balance = balance,
            credits = credits,
            factoryQueues = factoryQueues ?: emptyList(),
            upgradeQueues = upgradeQueues ?: emptyList(),
            matchOutcome = matchOutcome,
            ownBlueprints = state.blueprintPool.forOwner(playerId),
            ownDestroyed = state.destroyedBuildingLog.forOwner(playerId),
            rememberedBuildings = state.fogBuildingGhosts.forViewer(playerId),
            cohortMissions = state.cohortMissions.summariesForPlayer(playerId),
            ownUnitCohortMissionIds = state.cohortMissions.unitMissionMapForPlayer(playerId),
            cohortMissionEvents = cohortEvents,
            playableZoneMask = map.playableZoneMask,
        )
    }

    private fun buildForeignVisibleUnitObservation(
        unit: MutableUnit,
        state: StepState,
        subObs: SubmarineObservation?,
        amphibObs: AmphibiousJetObservation?,
        visibleIds: HashSet<String>,
    ): UnitObservation {
        val def = unit.definition
        return UnitObservation(
            unitId = unit.unitId,
            ownerPlayerId = unit.ownerPlayerId,
            typeId = unit.typeId,
            position = unit.position,
            heading = unit.heading,
            speed = unit.speed,
            angularVelocity = unit.angularVelocity,
            moveTarget = null,
            pathPoints = emptyPositions,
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
            worldId = unit.worldId,
        )
    }

    private fun buildOwnVisibleUnitObservation(
        unit: MutableUnit,
        state: StepState,
        input: Scenario,
        observedTime: Double,
        subObs: SubmarineObservation?,
        amphibObs: AmphibiousJetObservation?,
        visibleIds: HashSet<String>,
        actionQueueFor: (MutableUnit) -> List<PendingUnitAction>,
    ): UnitObservation {
        val def = unit.definition
        val stateUnits = state.units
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
        return UnitObservation(
            unitId = unit.unitId,
            ownerPlayerId = unit.ownerPlayerId,
            typeId = unit.typeId,
            position = unit.position,
            heading = unit.heading,
            speed = unit.speed,
            angularVelocity = unit.angularVelocity,
            moveTarget = if (hideAttack) null else unit.moveTarget,
            pathPoints = if (hideAttack || unit.pathPoints.isEmpty()) emptyPositions else immutable(unit.pathPoints),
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
            transport = Transport.observe(unit, stateUnits,Transport.permitsUnload(unit,state,input)),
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
            worldId = unit.worldId,
        )
    }
}
