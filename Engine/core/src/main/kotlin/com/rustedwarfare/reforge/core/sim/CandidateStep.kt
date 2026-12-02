package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NautilusRules
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import com.rustedwarfare.reforge.core.navigation.PathSearchSample
import com.rustedwarfare.reforge.core.navigation.PlanningWorkSample
import com.rustedwarfare.reforge.core.knowledge.*
import java.util.IdentityHashMap

internal data class AutomaticKnowledgeCommit(
    val stores: Map<String, PlayerTerrainKnowledge>,
    val views: Map<String, VisionSnapshot>,
    val discoveries: Map<String, MutableMap<Pair<Int, Int>, Long>>,
    val visionState: AutomaticVisionState,
)

internal class BuildingCommit(
    val truth: BuildingTerrain,
    val owners: Map<String, BuildingKnowledge>,
    val discoveries: Map<String, Map<Pair<Int, Int>, Long>>,
    val visibilityMasks: LongArray? = null,
    val maskWordsPerPlayer: Int = 0,
)

/** Mutable ownership for one working step; immutable gameplay values are shared until replaced.
 * Add candidate state here, and isolate mutable containers in [fork]. Projection caches that
 * only observePlayer mutates belong to that layer, outside this single-writer transaction.
 */
internal data class StepState(
    var units: MutableMap<String, MutableUnit> = linkedMapOf(),
    var projectiles: MutableList<MutableProjectile> = mutableListOf(),
    var temporaryVision: List<TemporaryVision> = emptyList(),
    var combatFrame: Int = -1,
    var actionClock: Int = 0,
    var nextObjectId: Long = 1L,
    var lastBirthSerial: Long = 0L,
    var buildingWork: BuildingWork = BuildingWork.initial(),
    var productionLedger: ProductionLedger? = null,
    var ordinaryUpgrades: OrdinaryUpgrades? = null,
    var missileTargets: MissileTargetIndex? = null,
    var spatialIndex: WorldSpatialIndex = WorldSpatialIndex(),
    var buildingTerrain: BuildingTerrain? = null,
    var buildingKnowledge: Map<String, BuildingKnowledge> = emptyMap(),
    var pendingBuildingDiscoveries: Map<String, Map<Pair<Int, Int>, Long>> = emptyMap(),
    var stepIndex: Long = 0,
    var simulationTime: Double = 0.0,
    var hasAdvanced: Boolean = false,
    var revision: Long = 0L,
    var pendingEvents: MutableList<Event> = mutableListOf(),
    var pendingProjectileEvents: MutableList<ProjectileEventObservation> = mutableListOf(),
    var pendingSoundTriggers: MutableList<SoundTriggerObservation> = mutableListOf(),
    var pendingActionResults: MutableList<ActionResult> = mutableListOf(),
    var deferredWindowEvents: MutableList<Event> = mutableListOf(),
    var deferredWindowProjectileEvents: MutableList<ProjectileEventObservation> = mutableListOf(),
    var deferredWindowActionResults: MutableList<ActionResult> = mutableListOf(),
    var deferredWindowSoundTriggers: MutableList<Pair<Long, SoundTriggerObservation>> = mutableListOf(),
    var latestObservation: Observation? = null,
    var committedObservation: Observation? = null,
    var unmaterializedObservations: MutableList<Observation> = mutableListOf(),
    var scheduledActions: MutableList<Action> = mutableListOf(),
    var movePlanning: MovePlanning = MovePlanning(),
    var flowFields: ChunkedFlowFieldAdapter = ChunkedFlowFieldAdapter(),
    var pendingFlowStart: MutableSet<String> = linkedSetOf(),
    var gateWorkDeferred: Boolean = false,
    var driverPassages: DriverPassageSurvey = DriverPassageSurvey(),
    var passageTracker: MutableMap<String, PassageEntry> = HashMap(),
    var landingOccupancy: LandingOccupancy = LandingOccupancy(),
    var landingsShortOfBudget: Boolean = false,
    var separationInterventions: Long = 0,
    var landingSites: MutableMap<GroupMoveRequest, SharedLandingSites> = mutableMapOf(),
    var factoryStagingGroups: MutableMap<String, GroupMoveRequest> = HashMap(),
    var factoryRallyGroups: MutableMap<String, GroupMoveRequest> = HashMap(),
    var actionResultOwners: IdentityHashMap<ActionResult, String> = IdentityHashMap(),
    var playerActionRevisions: MutableMap<String, Long> = mutableMapOf(),
    var terrainSpace: AuthorizedTerrainSpace = AuthorizedTerrainSpace(),
    var attachedUnitIds: MutableSet<String> = linkedSetOf(),
    var knowledgeStores: Map<String, PlayerTerrainKnowledge>? = null,
    var automaticVisionSnapshots: Map<String, VisionSnapshot>? = null,
    var automaticVisionState: AutomaticVisionState? = null,
    var pathDiagnostics: MutableList<PathSearchSample>? = null,
    var planningWorkDiagnostics: MutableList<PlanningWorkSample>? = null,
    var motionDiagnostics: MutableList<MotionStepSample>? = null,
    var routeContinuationDiagnostics: MutableList<RouteContinuationSample>? = null,
    var pendingKnowledgeDiscoveries: MutableMap<String, MutableMap<Pair<Int, Int>, Long>> = mutableMapOf(),
    var matchRuntime: MatchRuntimeState? = null,
    var scheduledActionGroups: IdentityHashMap<Action, GroupMoveRequest> = IdentityHashMap(),
    var queuedTaskGroups: HashMap<String, GroupMoveRequest> = HashMap(),
    var activeBeamsBySource: MutableMap<String, MutableMap<String, MutableProjectile>> = linkedMapOf(),
    var interceptableDirty: Boolean = true,
    var interceptableIndex: InterceptableProjectileIndex? = null,
    var inFlightNuclearCount: Int = 0,
) {
    fun fork(planningRollback: PathSearchRollback): StepState {
        val forkedUnits = LinkedHashMap<String, MutableUnit>((units.size * 4) / 3 + 2)
        for ((unitId, unit) in units) {
            forkedUnits[unitId] = unit.forkCopy()
        }
        val forkedProjectiles = ArrayList<MutableProjectile>(projectiles.size)
        val forkedBeams = linkedMapOf<String, MutableMap<String, MutableProjectile>>()
        var forkedInFlightNukes = 0
        for (projectile in projectiles) {
            val isInFlightNuke = projectile.alive && projectile.nuclearTarget != null && ProjectileInterception.isInFlight(projectile)
            val cloned = projectile.copy(
                expansion = projectile.expansion?.let { area -> area.copy(hitUnitIds = LinkedHashSet(area.hitUnitIds)) },
                countedAsInFlightNuke = isInFlightNuke,
            )
            if (isInFlightNuke) forkedInFlightNukes++
            forkedProjectiles.add(cloned)
            if (cloned.beam && cloned.alive) {
                val weaponKey = cloned.sourceWeaponName ?: ""
                forkedBeams.getOrPut(cloned.sourceUnitId) { linkedMapOf() }[weaponKey] = cloned
            }
        }
        return copy(
        units = forkedUnits,
        spatialIndex = spatialIndex.fork(forkedUnits),
        projectiles = forkedProjectiles,
        activeBeamsBySource = forkedBeams,
        interceptableDirty = true,
        interceptableIndex = null,
        inFlightNuclearCount = forkedInFlightNukes,
        pendingEvents = pendingEvents.toMutableList(),
        pendingProjectileEvents = pendingProjectileEvents.toMutableList(),
        pendingSoundTriggers = pendingSoundTriggers.toMutableList(),
        pendingActionResults = pendingActionResults.toMutableList(),
        deferredWindowEvents = if (deferredWindowEvents.isEmpty()) mutableListOf() else deferredWindowEvents.toMutableList(),
        deferredWindowProjectileEvents = if (deferredWindowProjectileEvents.isEmpty()) mutableListOf() else deferredWindowProjectileEvents.toMutableList(),
        deferredWindowActionResults = if (deferredWindowActionResults.isEmpty()) mutableListOf() else deferredWindowActionResults.toMutableList(),
        deferredWindowSoundTriggers = if (deferredWindowSoundTriggers.isEmpty()) mutableListOf() else deferredWindowSoundTriggers.toMutableList(),
        unmaterializedObservations = mutableListOf(),
        scheduledActions = scheduledActions.toMutableList(),
        scheduledActionGroups = IdentityHashMap(scheduledActionGroups),
        queuedTaskGroups = HashMap(queuedTaskGroups),
        movePlanning = movePlanning.fork(planningRollback),
        flowFields = flowFields.fork(planningRollback),
        pendingFlowStart = LinkedHashSet(pendingFlowStart),
        driverPassages = driverPassages.fork(planningRollback),
        passageTracker = HashMap(passageTracker),
        landingOccupancy = landingOccupancy.fork(planningRollback),
        landingSites = landingSites.mapValuesTo(mutableMapOf()) { it.value.fork(planningRollback) },
        factoryStagingGroups = HashMap(factoryStagingGroups),
        factoryRallyGroups = HashMap(factoryRallyGroups),
        actionResultOwners = IdentityHashMap(actionResultOwners),
        playerActionRevisions = HashMap(playerActionRevisions),
        terrainSpace = terrainSpace.fork(),
        attachedUnitIds = if (attachedUnitIds.isEmpty()) linkedSetOf() else LinkedHashSet(attachedUnitIds),
        pathDiagnostics = pathDiagnostics?.toMutableList(),
        pendingKnowledgeDiscoveries = pendingKnowledgeDiscoveries.mapValuesTo(linkedMapOf()) {
            (_, cells) -> LinkedHashMap(cells) },
        matchRuntime = matchRuntime?.fork(),
        // Motion samples are staged separately and appended only on successful publication.
        // Do not recopy the already committed, potentially long diagnostic history per step.
        // Vision source counts and knowledge blocks are immutable; sharing them is a fork.
        )
    }

    fun validate(input: Scenario) {
        val strict = strictCandidateValidation
        if (temporaryVision.isNotEmpty()) {
            val players = input.players
            for (ti in 0 until temporaryVision.size) {
                val tv = temporaryVision[ti]
                var knownOwner = false
                for (pi in 0 until players.size) {
                    if (players[pi].playerId == tv.owner) {
                        knownOwner = true
                        break
                    }
                }
                require(knownOwner && tv.position.x.isFinite() && tv.position.y.isFinite() &&
                    tv.remaining.isFinite() && tv.remaining >= 0f)
            }
        }
        Transport.validate(units)
        val needsObjectIds = input.combatContract != null || projectiles.isNotEmpty()
        val fastCap = if (needsObjectIds && nextObjectId in 1L..65536L) nextObjectId.toInt() else -1
        val seenMark: IntArray?
        val seenEpoch: Int
        val objectIds: HashSet<Long>?
        if (fastCap > 0) {
            val scratch = objectIdValidateScratch.get()
            seenMark = scratch.ensure(fastCap)
            seenEpoch = scratch.nextEpoch()
            objectIds = null
        } else {
            seenMark = null
            seenEpoch = 0
            objectIds = if (needsObjectIds) HashSet(((units.size + projectiles.size) * 4) / 3 + 2) else null
        }
        var previousKey: String? = null
        for (unit in units.values) {
            UnitAttachments.validateCandidateUnit(this, unit)
            require(input.unitDefinitions[unit.typeId] === unit.definition) { "Unit definition must remain registered" }
            require(unit.position.x.isFinite() && unit.position.y.isFinite() && unit.heading.isFinite() &&
                unit.speed.isFinite() && unit.angularVelocity.isFinite() && unit.height.isFinite() &&
                unit.health?.isFinite() != false) { "Unit candidate must remain finite" }
            MechMotion.requireFiniteStateScalars(unit)
            unit.definition.energy?.let { profile ->
                require(unit.energy.isFinite() && unit.energy in 0f..profile.maximum) { "Weapon energy candidate must be bounded" }
            }
            require(unit.flightIdleTime in 0f..4f && unit.bomberApproach?.angle?.isFinite() != false) {
                "Flight timers and approach must remain finite"
            }
            require(unit.sinkSpeed.isFinite() && unit.sinkSpeed >= 0f) { "Water-body sink state must remain finite" }
            val maxSubRate = SubmarineMotion.maxVerticalRate(unit.definition)
            require(unit.submarineVerticalSpeed.isFinite() && unit.submarineVerticalSpeed in 0f..maxSubRate) {
                "Submarine vertical speed must remain finite and bounded"
            }
            val origin = unit.productionOrigin
            val birthDefinition = origin?.let { input.unitDefinitions[it.factoryTypeId] }
            val birthLimit = birthDefinition?.production?.exitProfile
                .let { when (it) {
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.CUSTOM_MECH,
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.CUSTOM_NAUTILUS -> 45f
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_EXPERIMENTAL -> 120f
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA -> 80f
                    else -> 30f
                } }
            require(unit.birthRemaining.isFinite() && unit.birthRemaining in 0f..birthLimit) { "Invalid birth timer" }
            unit.taskQueue.validateCandidate()
            require(unit.repairScanElapsed.isFinite() && unit.repairScanElapsed >= 0f) { "Invalid repair scan timer" }
            require(unit.nanoHeading?.isFinite() != false) { "Nano heading must stay finite" }
            CustomUnitActions.validateCandidate(unit)
            NuclearOrdnance.validate(unit)
            unit.nav.requestAudit.validate()
            require(previousKey?.let { it < unit.updateKey } != false) { "Unit update keys must remain strictly ordered" }
            previousKey = unit.updateKey
            if (input.combatContract != null) {
                val id = checkNotNull(unit.objectId)
                val unique = if (seenMark != null && id > 0L && id < fastCap.toLong()) {
                    val idx = id.toInt()
                    if (seenMark[idx] == seenEpoch) false else { seenMark[idx] = seenEpoch; true }
                } else {
                    checkNotNull(objectIds).add(id)
                }
                require(id > 0L && id < nextObjectId && unique) { "Invalid or duplicate unit object ID" }
            }
            origin?.let { birth ->
                if (strict || unit.birthRemaining > 0f) {
                    val producer = units[birth.producerId]
                    val bornDefinition = input.unitDefinitions.getValue(birth.unitTypeId)
                    val convertedProduct = CustomUnitActions.supports(bornDefinition) && CustomUnitActions.supports(unit.definition) &&
                        bornDefinition.customActions?.actions?.any { it.targetTypeId == unit.typeId } == true
                    val producerValid = producer == null || (
                        producer.ownerPlayerId == unit.ownerPlayerId &&
                            birthDefinition != null &&
                            (producer.typeId == birthDefinition.id || birthDefinition.upgrades?.actions?.any {
                                it.targetTypeId == producer.typeId
                            } == true ||
                                birthDefinition.customActions?.actions?.any {
                                    it.targetTypeId == producer.typeId
                                } == true ||
                                producer.definition.customActions?.actions?.any {
                                    it.targetTypeId == birthDefinition.id
                                } == true ||
                                com.rustedwarfare.reforge.core.content.NautilusRules.supports(birthDefinition) &&
                                com.rustedwarfare.reforge.core.content.NautilusRules.supports(producer.definition))
                        )
                    val serial = parsePositiveLongAfterPrefix(unit.updateKey, "~produced/")
                    require(
                        producerValid &&
                            birthDefinition?.production?.unitTypeIds?.contains(birth.unitTypeId) == true &&
                            (unit.typeId == birth.unitTypeId || convertedProduct) &&
                            hasValidProducedUnitId(unit.unitId, unit.ownerPlayerId) &&
                            serial in 1L..lastBirthSerial,
                    ) {
                        "Invalid produced unit identity"
                    }
                } else {
                    require(birthDefinition != null && birth.unitTypeId in input.unitDefinitions) {
                        "Invalid produced unit identity"
                    }
                }
            }
            unit.scoutOrigin?.let { birth ->
                if (strict) {
                    val source = units[birth.sourceUnitId]
                    require(
                        com.rustedwarfare.reforge.core.content.ScoutBotRules.supportsPayload(unit.definition) &&
                            (source == null || NautilusRules.supports(source.definition)) &&
                            unit.productionOrigin == null &&
                            birth.projectileId in 1L..<checkNotNull(unit.objectId) &&
                            unit.unitId == "scout:${unit.ownerPlayerId}:${birth.projectileId}" &&
                            unit.updateKey.startsWith("~produced/"),
                    ) { "Invalid scout bot birth identity" }
                } else {
                    require(unit.productionOrigin == null && birth.projectileId >= 1L) {
                        "Invalid scout bot birth identity"
                    }
                }
            }
            require(UnitAttachments.containsChild(units, unit, input.map)) {
                "Unit movement hull must remain within the map"
            }
            unit.health?.let { require((it >= 0.0 || it == -1.0) && it <= checkNotNull(unit.definition.maximumHealth) &&
                (!unit.deathPending || it == -1.0 && unit.carriedBy == null) &&
                unit.alive == (it > 0.0 || unit.deathPending)) { "Invalid unit life state" } }
            require(!unit.destroyedWithoutHealth || unit.health == null && unit.definition.maximumHealth == null &&
                !unit.deathPending) { "Invalid destroyed unit without health" }
            val namedSlots = unit.namedWeaponSlots
            if (namedSlots != null) {
                for (si in namedSlots.indices) {
                    val state = namedSlots[si]
                    require(
                        state.turretHeading.isFinite() && state.angularVelocity.isFinite() &&
                            state.cooldown.isFinite() && state.offset.x.isFinite() && state.offset.y.isFinite() &&
                            state.idleBaseHeading.isFinite() && state.idleOffset.isFinite() && state.warmup.isFinite(),
                    ) { "Weapon candidate must remain finite" }
                    require(state.warmup >= 0.0) { "Warmup must remain nonnegative" }
                    require(
                        state.idleTimer.isFinite() && state.idleHold.isFinite() && state.idleHold >= 0f &&
                            (state.idleDirection == -1 || state.idleDirection == 1),
                    ) { "Invalid idle candidate" }
                    require(
                        state.patrolSearchTimer.isFinite() && state.patrolSearchTimer >= 0f &&
                            state.patrolDispatchTimer.isFinite() && state.patrolDispatchTimer >= 0f,
                    ) { "Invalid patrol combat timers" }
                }
            } else {
                val state = unit.combat
                if (state != null) {
                    require(
                        state.turretHeading.isFinite() && state.angularVelocity.isFinite() &&
                            state.cooldown.isFinite() && state.offset.x.isFinite() && state.offset.y.isFinite() &&
                            state.idleBaseHeading.isFinite() && state.idleOffset.isFinite() && state.warmup.isFinite(),
                    ) { "Weapon candidate must remain finite" }
                    require(state.warmup >= 0.0) { "Warmup must remain nonnegative" }
                    require(
                        state.idleTimer.isFinite() && state.idleHold.isFinite() && state.idleHold >= 0f &&
                            (state.idleDirection == -1 || state.idleDirection == 1),
                    ) { "Invalid idle candidate" }
                    require(
                        state.patrolSearchTimer.isFinite() && state.patrolSearchTimer >= 0f &&
                            state.patrolDispatchTimer.isFinite() && state.patrolDispatchTimer >= 0f,
                    ) { "Invalid patrol combat timers" }
                }
            }
            if (unit.combat != null) require(OrdinaryWeapon.hasFiniteGeometry(unit)) { "Weapon geometry must remain finite" }
            unit.pointDefense?.let { state ->
                require(state.energy.isFinite() && state.energy in 0f..1f) { "Defense energy candidate must remain finite and bounded" }
                val muzzle = PointDefense.muzzle(unit)
                require(muzzle.x.isFinite() && muzzle.y.isFinite()) { "Defense muzzle must remain finite" }
            }
        }
        var prevProjectileId = 0L
        var actualInFlightNukes = 0
        for (pi in 0 until projectiles.size) {
            val projectile = projectiles[pi]
            require(
                projectile.position.x.isFinite() && projectile.position.y.isFinite() &&
                    projectile.height.isFinite() && projectile.heading.isFinite() &&
                    projectile.remainingLife.isFinite() && projectile.speed.isFinite() &&
                    projectile.speed >= 0.0 &&
                    projectile.age.isFinite() && projectile.age >= 0f && projectile.deflectionHealth.isFinite() &&
                    projectile.verticalSpeed.isFinite() && projectile.groundDistanceSquared?.isFinite() != false &&
                    projectile.ballisticRawAz.isFinite() && !(projectile.ballistic != null && projectile.missile != null) &&
                    projectile.interception?.let { course ->
                        course.targetId in 1L..<projectile.objectId && course.height.isFinite() &&
                            course.position.x.isFinite() && course.position.y.isFinite() &&
                            course.launchTarget.x.isFinite() && course.launchTarget.y.isFinite()
                    } != false &&
                    projectile.ground?.let { it.x.isFinite() && it.y.isFinite() && it.height.isFinite() } != false &&
                    projectile.scoutPayload?.let {
                        it.target.x.isFinite() && it.target.y.isFinite() &&
                            it.stage.guided && projectile.ballistic != null && projectile.nonDeflectable &&
                            projectile.remainingLife > 0.0 && projectile.remainingLife <= it.stage.life
                    } != false &&
                    (projectile.missile == null || projectile.speed.toFloat().let { it.isFinite() && it >= 0f } && projectile.missileRawAz.isFinite()),
            ) {
                "Projectile candidate must remain finite"
            }
            val pId = projectile.objectId
            require(pId > prevProjectileId) { "Projectile object IDs must remain strictly ascending" }
            prevProjectileId = pId
            if (projectile.alive && projectile.nuclearTarget != null && ProjectileInterception.isInFlight(projectile)) {
                actualInFlightNukes++
            }
            val pUnique = if (seenMark != null && pId > 0L && pId < fastCap.toLong()) {
                val idx = pId.toInt()
                if (seenMark[idx] == seenEpoch) false else { seenMark[idx] = seenEpoch; true }
            } else {
                checkNotNull(objectIds).add(pId)
            }
            require(pId > 0L && pId < nextObjectId && pUnique) {
                "Invalid or duplicate projectile object ID"
            }
        }
        require(actualInFlightNukes == inFlightNuclearCount) {
            "In-flight nuclear count mismatch: tracked=$inFlightNuclearCount actual=$actualInFlightNukes"
        }
        productionLedger?.validateCandidate(strict = strict)
        if (strict) {
            productionLedger?.validateUpgrades(units)
            missileTargets?.validate(units)
        }
        if (strict || strictSpatialIndexValidation) {
            spatialIndex.validate(units)
        }
        // Ended/event-only objects also enter the public window; removing them from the active
        // container must not let an invalid numeric candidate bypass the S4 publication gate.
        for (ei in 0 until pendingProjectileEvents.size) {
            val event = pendingProjectileEvents[ei]
            val projectile = event.projectile
            require(
                projectile.position.x.isFinite() && projectile.position.y.isFinite() &&
                    projectile.height.isFinite() && projectile.heading.isFinite() &&
                    projectile.remainingLife.isFinite() && event.damage?.isFinite() != false &&
                    projectile.age.isFinite() && projectile.age >= 0f && projectile.deflectionHealth.isFinite() &&
                    projectile.ground?.let {
                        it.targetPosition.x.isFinite() && it.targetPosition.y.isFinite() &&
                            it.targetHeight.isFinite() && it.verticalSpeed.isFinite() && it.distanceSquared?.isFinite() != false
                    } != false &&
                    projectile.missile?.let { it.speed.isFinite() && it.speed >= 0f && it.rawAz.isFinite() } != false,
            ) {
                "Projectile event candidate must remain finite"
            }
        }
        for (sound in pendingSoundTriggers) require(sound.position.x.isFinite() && sound.position.y.isFinite() &&
            sound.volume.isFinite() && sound.volume > 0f && sound.volume <= 1f && sound.eventId.isNotBlank()) {
            "Sound trigger candidate must remain finite and bounded"
        }
    }

    companion object {
        @Volatile
        internal var strictCandidateValidation: Boolean =
            java.lang.Boolean.getBoolean("reforge.validate.strict")

        @Volatile
        internal var strictSpatialIndexValidation: Boolean =
            java.lang.Boolean.getBoolean("reforge.validate.spatialIndex")

        internal fun hasValidProducedUnitId(unitId: String, ownerPlayerId: String): Boolean {
            val prefixLen = 9 + ownerPlayerId.length + 1 // "produced:" + owner + ":"
            if (unitId.length != prefixLen + 32) return false
            if (!unitId.startsWith(SimulationContext.PRODUCED_UNIT_PREFIX)) return false
            if (!unitId.regionMatches(9, ownerPlayerId, 0, ownerPlayerId.length)) return false
            if (unitId[9 + ownerPlayerId.length] != ':') return false
            for (i in prefixLen until prefixLen + 32) {
                val c = unitId[i]
                if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false
            }
            return true
        }

        internal fun parsePositiveLongAfterPrefix(value: String, prefix: String): Long {
            if (!value.startsWith(prefix) || value.length <= prefix.length) return -1L
            var acc = 0L
            for (i in prefix.length until value.length) {
                val c = value[i]
                if (c < '0' || c > '9') return -1L
                val digit = (c - '0').toLong()
                if (acc > (Long.MAX_VALUE - digit) / 10L) return -1L
                acc = acc * 10L + digit
            }
            return acc
        }

        internal fun isLowerHex32(value: String): Boolean {
            if (value.length != 32) return false
            for (i in 0 until 32) {
                val c = value[i]
                if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false
            }
            return true
        }
    }
}

/** The former per-field rollback list is now a complete state identity. */
private data class StepCheckpoint(val state: StepState)

/** One entry for all step commit/rollback. Gameplay callbacks preserve their existing order;
 * neither the callback nor future gameplay modules have to coordinate a second rollback list.
 */
internal class CandidateSteps {
    var current: StepState = StepState()
        private set

    fun reset() {
        current = StepState()
    }

    fun advance(input: Scenario, step: Step, actions: List<Action>,
                observe: (Long, Double, Long) -> Observation,
                update: (CandidateStep) -> Unit): Observation =
        advance(input, step, actions, observe, materializeObservation = true, update = update)

    fun advance(input: Scenario, step: Step, actions: List<Action>,
                observe: (Long, Double, Long) -> Observation,
                materializeObservation: Boolean,
                worldId: String = current.committedObservation?.worldId ?: input.scenarioId,
                profiler: SimHotspotCollector? = null,
                update: (CandidateStep) -> Unit): Observation {
        val previous = StepCheckpoint(current)
        val planningRollback = PathSearchRollback()
        val forkStart = if (profiler != null) System.nanoTime() else 0L
        val forkedState = previous.state.fork(planningRollback)
        if (profiler != null) profiler.addNanos(SimHotspotStage.SIM_FORK_COMMIT, System.nanoTime() - forkStart)
        val candidate = CandidateStep(forkedState, step)
        current = candidate.state
        try {
            update(candidate)
            val observation = candidate.publish(input, actions, observe, materializeObservation, worldId, profiler)
            val commitStart = if (profiler != null) System.nanoTime() else 0L
            candidate.releasePreviousKnowledge(previous.state)
            planningRollback.commit()
            if (profiler != null) {
                profiler.addNanos(SimHotspotStage.SIM_FORK_COMMIT, System.nanoTime() - commitStart)
                profiler.recordStepCompleted()
            }
            return observation
        } catch (failure: Exception) {
            current = previous.state
            planningRollback.restore()
            candidate.abort()
            throw failure
        }
    }
}

/** Owns projected resources and the publication window, as well as the working state. */
internal class CandidateStep(val state: StepState, private val step: Step) {
    val translations = UnitContact.Translations(
        delta = step.delta,
        spatialIndex = state.spatialIndex,
        isSeparatingBirth = FactoryExit::isNativeSeaDeparture,
        containsAdjustedSlots = { moved, map, pos -> UnitAttachments.containsAdjustedSlots(state.units, moved, map, pos) },
    ) { id ->
        (state.movePlanning.pending(id) && !state.movePlanning.repairing(id)) || id in state.pendingFlowStart
    }
    val stepStartNextObjectId: Long = state.nextObjectId
    val motionSamples = state.motionDiagnostics?.let { mutableListOf<MotionStepSample>() }
    val routeContinuationSamples = state.routeContinuationDiagnostics?.let { mutableListOf<RouteContinuationSample>() }
    var planningWorkSample: PlanningWorkSample? = null
    private var knowledge: AutomaticKnowledgeCommit? = null
    private var buildings: BuildingCommit? = null
    val vision: Map<String, VisionSnapshot>? get() = knowledge?.views ?: state.automaticVisionSnapshots

    fun stageKnowledge(next: AutomaticKnowledgeCommit?) { knowledge = next }
    fun stageBuildings(next: BuildingCommit?) { buildings = next }

    fun publish(input: Scenario, actions: List<Action>, observe: (Long, Double, Long) -> Observation,
                materializeObservation: Boolean = true,
                worldId: String = state.committedObservation?.worldId ?: input.scenarioId,
                profiler: SimHotspotCollector? = null): Observation {
        val nextTime = state.simulationTime + step.delta
        require(nextTime.isFinite()) { "Simulation time must remain finite" }
        val contactStart = if (profiler != null) System.nanoTime() else 0L
        translations.finish(state.units.values, motionSamples, state.landingOccupancy)
        val publishStart = if (profiler != null) {
            val now = System.nanoTime()
            profiler.addNanos(SimHotspotStage.SIM_CONTACT, now - contactStart)
            now
        } else 0L
        state.validate(input)
        val nextRevision = state.revision + 1L
        val committedMotion = motionSamples?.let { checkNotNull(state.motionDiagnostics) }
        val observation: Observation
        val owners: IdentityHashMap<ActionResult, String>
        if (materializeObservation) {
            if (state.deferredWindowEvents.isNotEmpty()) {
                state.pendingEvents.addAll(0, state.deferredWindowEvents)
                state.deferredWindowEvents.clear()
            }
            if (state.deferredWindowProjectileEvents.isNotEmpty()) {
                state.pendingProjectileEvents.addAll(0, state.deferredWindowProjectileEvents)
                state.deferredWindowProjectileEvents.clear()
            }
            if (state.deferredWindowActionResults.isNotEmpty()) {
                state.pendingActionResults.addAll(0, state.deferredWindowActionResults)
                state.deferredWindowActionResults.clear()
            }
            observation = observe(step.stepIndex, nextTime, nextRevision)
            owners = IdentityHashMap(observation.actionResults.size)
            for (result in observation.actionResults) state.actionResultOwners[result]?.let { owners[result] = it }
        } else {
            if (state.pendingEvents.isNotEmpty()) state.deferredWindowEvents.addAll(state.pendingEvents)
            if (state.pendingProjectileEvents.isNotEmpty()) state.deferredWindowProjectileEvents.addAll(state.pendingProjectileEvents)
            state.deferredWindowActionResults.clear()
            if (state.pendingActionResults.isNotEmpty()) state.deferredWindowActionResults.addAll(state.pendingActionResults)
            if (state.pendingSoundTriggers.isNotEmpty()) {
                for (trigger in state.pendingSoundTriggers) {
                    state.deferredWindowSoundTriggers += step.stepIndex to trigger
                }
            }
            owners = IdentityHashMap(state.deferredWindowActionResults.size)
            for (result in state.deferredWindowActionResults) state.actionResultOwners[result]?.let { owners[result] = it }
            val timed = if (state.deferredWindowSoundTriggers.isEmpty()) null else immutable(state.deferredWindowSoundTriggers)
            val allTriggers = timed?.map { it.second } ?: emptyList()
            observation = Observation(
                sampleId = "${input.scenarioId}:deferred:step${step.stepIndex}:$nextRevision",
                worldId = worldId,
                scenarioId = input.scenarioId,
                stepIndex = step.stepIndex,
                simulationTime = nextTime,
                events = emptyList(),
                actionResults = emptyList(),
                projectileEvents = emptyList(),
                soundTriggers = allTriggers,
                timedSoundTriggers = timed,
                matchOutcome = state.matchRuntime?.observe(),
            ) {
                LazyObservationPayload(
                    units = emptyList(),
                    projectiles = emptyList(),
                    combat = null,
                    economy = null,
                    production = null,
                    upgrades = null,
                    construction = null,
                    incomeStates = emptyList(),
                    reclaimedUnitIds = null,
                )
            }
        }

        state.pendingKnowledgeDiscoveries.clear()
        knowledge?.let {
            state.knowledgeStores = it.stores
            state.automaticVisionSnapshots = it.views
            state.automaticVisionState = it.visionState
            state.pendingKnowledgeDiscoveries.putAll(it.discoveries)
        }
        buildings?.let {
            state.buildingTerrain = it.truth
            state.buildingKnowledge = it.owners
            state.pendingBuildingDiscoveries = it.discoveries
        }
        state.scheduledActions.removeAll(actions.toSet())
        for (act in actions) state.scheduledActionGroups.remove(act)
        if (state.queuedTaskGroups.isNotEmpty()) {
            val liveTaskIds = HashSet<String>(state.queuedTaskGroups.size * 2)
            for (u in state.units.values) {
                if (!u.alive) continue
                for (t in u.tasks) liveTaskIds.add(t.actionId)
            }
            state.queuedTaskGroups.keys.retainAll(liveTaskIds)
        }
        state.stepIndex = step.stepIndex
        state.hasAdvanced = true
        state.simulationTime = nextTime
        state.revision = nextRevision
        state.latestObservation = if (materializeObservation) observation else null
        state.committedObservation = observation
        // Retain only the committed result window and subsequent immediate results.
        state.actionResultOwners = owners
        state.pendingEvents.clear()
        state.pendingProjectileEvents.clear()
        state.pendingSoundTriggers.clear()
        state.pendingActionResults.clear()
        motionSamples?.let { checkNotNull(committedMotion).addAll(it) }
        routeContinuationSamples?.let { checkNotNull(state.routeContinuationDiagnostics).addAll(it) }
        planningWorkSample?.let { checkNotNull(state.planningWorkDiagnostics).add(it) }
        if (profiler != null) profiler.addNanos(SimHotspotStage.SIM_FORK_COMMIT, System.nanoTime() - publishStart)
        return observation
    }

    fun releasePreviousKnowledge(previous: StepState) {
        if (knowledge != null) previous.knowledgeStores?.values?.forEach { it.close() }
    }

    fun abort() { knowledge?.stores?.values?.forEach { it.close() } }
}

private class ObjectIdValidateScratch {
    private var marks: IntArray = IntArray(256)
    private var epoch: Int = 0

    fun ensure(size: Int): IntArray {
        if (marks.size < size) {
            var cap = marks.size
            while (cap < size) cap = cap shl 1
            marks = IntArray(cap)
            epoch = 0
        }
        return marks
    }

    fun nextEpoch(): Int {
        epoch++
        if (epoch == Int.MAX_VALUE) {
            marks.fill(0)
            epoch = 1
        }
        return epoch
    }
}

private val objectIdValidateScratch: ThreadLocal<ObjectIdValidateScratch> =
    ThreadLocal.withInitial { ObjectIdValidateScratch() }
