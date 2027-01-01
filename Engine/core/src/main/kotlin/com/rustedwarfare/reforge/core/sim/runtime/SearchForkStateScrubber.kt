package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.navigation.UnitNavigationState
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Physical fog-of-war entity, projectile, scenario, spatial-index, and knowledge scrubbing helpers
 * extracted from [FogSafeSearchFork].
 */
internal object SearchForkStateScrubber {
    private const val PRODUCED_PREFIX = "~produced/"

    data class CanonicalUnitsResult(
        val units: MutableMap<String, MutableUnit>,
        val nextObjectId: Long,
        val lastBirthSerial: Long,
    )

    data class ScrubbedProjectilesResult(
        val projectiles: MutableList<MutableProjectile>,
        val activeBeams: OrderedIdTable<OrderedIdTable<MutableProjectile>>,
        val inFlightNuclearCount: Int,
        val nextObjectId: Long,
    )

    fun sanitizeUnitForFork(
        unit: MutableUnit,
        authorizedOwners: Set<String>,
        survivingIds: Set<String>,
        blueprintIdRemap: Map<String, String>,
        usedBuildingNoncesByOwner: Map<String, Set<String>>,
    ) {
        unit.clearOriginsForFork(clearProduction = false, clearScout = true)

        scrubImplicitPrngCombatState(unit.combat)
        unit.namedWeaponSlots?.forEach(::scrubImplicitPrngCombatState)

        if (unit.ownerPlayerId !in authorizedOwners) {
            sanitizeVisibleEnemyUnit(unit)
            return
        }
        sanitizeAuthorizedUnit(
            unit = unit,
            survivingIds = survivingIds,
            blueprintIdRemap = blueprintIdRemap,
            usedBuildingNonces = usedBuildingNoncesByOwner[unit.ownerPlayerId].orEmpty(),
        )
    }

    private fun sanitizeVisibleEnemyUnit(unit: MutableUnit) {
        unit.taskQueue = UnitTaskQueue()
        unit.attackCommand = null
        unit.nav = UnitNavigationState.EMPTY
        unit.sharedWeaponTargetId = null
        unit.tacticalCombatTargetId = null
        unit.lastAttackPathAttemptStep = null
        unit.clearOriginsForFork(clearProduction = true, clearScout = true)
        unit.birthRemaining = 0f
        unit.factoryExitPhasing = false
        unit.centrifugalEjecting = false
        unit.ejectSaturationStreak = 0
        unit.softRelaxationClamped = false
        unit.holdPosition = false

        unit.transportState?.let { ts ->
            // Hidden passengers have already been removed. Keep links to authorized occupants.
            unit.transportState = ts.copy(unloading = false)
        }
        unit.transportExit = null

        if (unit.specialRuntime != null) {
            unit.ordnance = SpecialSystemsRuntime.DEFAULT_ORDNANCE
            unit.customActionState = SpecialSystemsRuntime.DEFAULT_CUSTOM_ACTION
            unit.pointDefense = unit.definition.pointDefense?.let {
                MutablePointDefense(it.initialEnergy, it.initialEnergy <= 0f)
            }
        }

        if (unit.attachmentRuntime != null) {
            unit.attachmentOrder = null
            unit.blinkRequest = null
            unit.spiderBlink = null
            unit.blinkCooldownUntil = 0.0
            unit.attachmentCooldown = 0f
            unit.attachmentAutomaticCooldown = 0f
            unit.selectedAttachmentSlot = null
            unit.attachmentInterceptor = AttachmentRuntime.DEFAULT_INTERCEPTOR
        }

        unit.submersibleRuntime?.let { sub ->
            val surfaced = unit.height >= com.rustedwarfare.reforge.core.navigation.UnitLocomotion.SUBMERGED_DEPTH
            unit.submarineSurfaceIntent = surfaced
            unit.submarineSurfacePresentation = surfaced
            unit.submarineVerticalSpeed = 0f
            sub.amphibiousState?.let { amp ->
                unit.amphibiousState = amp.copy(flyingIntent = amp.surfacePresentation, verticalSpeed = 0f)
            }
        }

        if (unit.builderRuntime != null) {
            unit.constructionElapsed = 0f
            unit.constructionWorking = false
            unit.constructionRetryTime = -9999
            unit.constructionPreparation = 0f
            unit.nanoHeading = null
            unit.previousWorkTargetActive = false
            unit.repairScanElapsed = 0f
            unit.incomeElapsed = 0f
            unit.productionSide = false
            unit.factoryRally = null
            unit.autoRecruitCooldownUntilStep = -1L
            unit.autoRebalanceCooldownUntilStep = -1L
            unit.resetTouchdownYieldWait()
            unit.autoUpgradeChain = emptyList()
        }

        scrubEnemyCombatState(unit.combat)
        unit.namedWeaponSlots?.forEach(::scrubEnemyCombatState)
    }

    private fun sanitizeAuthorizedUnit(
        unit: MutableUnit,
        survivingIds: Set<String>,
        blueprintIdRemap: Map<String, String>,
        usedBuildingNonces: Set<String>,
    ) {
        var lostActiveCombatTarget = false
        if (unit.attackCommand?.targetUnitId?.let { it !in survivingIds } == true) {
            unit.attackCommand = null
            lostActiveCombatTarget = true
        }
        if (unit.sharedWeaponTargetId != null && unit.sharedWeaponTargetId !in survivingIds) {
            unit.sharedWeaponTargetId = null
        }
        if (unit.tacticalCombatTargetId != null && unit.tacticalCombatTargetId !in survivingIds) {
            unit.tacticalCombatTargetId = null
        }
        unit.combat?.let { c ->
            if (c.targetId != null && c.targetId !in survivingIds) c.targetId = null
        }
        unit.namedWeaponSlots?.forEach { c ->
            if (c.targetId != null && c.targetId !in survivingIds) c.targetId = null
        }

        val waitBp = unit.touchdownYieldWaitBlueprintId
        if (waitBp != null) {
            val mapped = blueprintIdRemap[waitBp]
            if (mapped != null) {
                unit.touchdownYieldWaitBlueprintId = mapped
            } else {
                unit.resetTouchdownYieldWait()
            }
        }
        if (unit.tasks.isNotEmpty()) {
            val headTask = unit.tasks.first()
            val headRemoved = headTask.targetUnitId != null && headTask.targetUnitId !in survivingIds
            val pruned = remapAndPruneTaskQueue(
                unitId = unit.unitId,
                queue = unit.taskQueue,
                survivingIds = survivingIds,
                blueprintIdRemap = blueprintIdRemap,
                usedBuildingNonces = usedBuildingNonces,
            )
            if (pruned !== unit.taskQueue) {
                unit.taskQueue = pruned
            }
            if (headRemoved) {
                lostActiveCombatTarget = true
            }
        }

        if (lostActiveCombatTarget) {
            unit.cancelRoute(clearRequested = true)
        }
        val currentNav = unit.nav
        val filteredOccupants = if (currentNav.routeOccupantIds.isEmpty()) {
            currentNav.routeOccupantIds
        } else {
            currentNav.routeOccupantIds.filter { it in survivingIds }
        }
        val remappedOriginMoveId = remapStringBlueprintIds(currentNav.originMoveId, blueprintIdRemap)
        val resetKnowRev = if (currentNav.lastPlannedKnowledgeRevision >= 0L) 0L else -1L
        val resetBldRev = if (currentNav.lastPlannedBuildingRevision >= 0L) 0L else -1L
        if (currentNav.passageEntry != null ||
            currentNav.landingMember != null ||
            currentNav.indexedLandingBody != null ||
            currentNav.lastPlannedKnowledgeRevision != resetKnowRev ||
            currentNav.lastPlannedBuildingRevision != resetBldRev ||
            remappedOriginMoveId != currentNav.originMoveId ||
            filteredOccupants.size != currentNav.routeOccupantIds.size
        ) {
            unit.nav = currentNav.copy(
                originMoveId = remappedOriginMoveId,
                lastPlannedKnowledgeRevision = resetKnowRev,
                lastPlannedBuildingRevision = resetBldRev,
                routeOccupantIds = filteredOccupants,
                passageEntry = null,
                landingMember = null,
                indexedLandingBody = null,
            )
        }
    }

    private fun scrubImplicitPrngCombatState(combat: MutableCombat?) {
        if (combat == null) return
        combat.offset = Position(0.0, 0.0)
        combat.randomCounter = 0
        combat.idleBaseHeading = combat.turretHeading
        combat.idleTimer = 0f
        combat.idleOffset = 0.0
        combat.idleDirection = -1
        combat.idleReached = false
        combat.idleHold = 0f
    }

    private fun scrubEnemyCombatState(combat: MutableCombat?) {
        if (combat == null) return
        combat.targetId = null
        combat.angularVelocity = 0.0
        combat.cooldown = 0.0
        combat.warmup = 0.0
        combat.oddShot = false
        combat.aimReady = false
        combat.patrolSearchTimer = 0f
        combat.patrolDispatchTimer = 0f
    }

    private fun remapStringBlueprintIds(raw: String?, blueprintIdRemap: Map<String, String>): String? {
        if (raw == null || blueprintIdRemap.isEmpty()) return raw
        var out: String = raw
        for ((oldId, newId) in blueprintIdRemap) {
            if (oldId != newId && out.contains(oldId)) {
                out = out.replace(oldId, newId)
            }
        }
        return out
    }

    private fun canonicalBlueprintNonce(
        newBlueprintId: String,
        builderUnitId: String,
        actionId: String,
        usedNonces: Set<String>,
        batchNonces: MutableSet<String>,
    ): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val hex = "0123456789abcdef"
        var salt = 0
        while (true) {
            md.reset()
            val seed = if (salt == 0) "$newBlueprintId|$builderUnitId|$actionId" else "$newBlueprintId|$builderUnitId|$actionId|$salt"
            val digest = md.digest(seed.toByteArray(Charsets.UTF_8))
            val chars = CharArray(32)
            for (i in 0 until 16) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = hex[v ushr 4]
                chars[i * 2 + 1] = hex[v and 0x0F]
            }
            val candidate = String(chars)
            if (candidate !in usedNonces && batchNonces.add(candidate)) return candidate
            salt++
        }
    }

    private fun remapAndPruneTaskQueue(
        unitId: String,
        queue: UnitTaskQueue,
        survivingIds: Set<String>,
        blueprintIdRemap: Map<String, String>,
        usedBuildingNonces: Set<String>,
    ): UnitTaskQueue {
        var changed = false
        for (task in queue.tasks) {
            val targetDangling = task.targetUnitId != null && task.targetUnitId !in survivingIds
            val bpNeedsRemap = task.blueprintId != null && blueprintIdRemap[task.blueprintId] != task.blueprintId
            if (targetDangling || bpNeedsRemap) {
                changed = true
                break
            }
        }
        if (!changed) return queue
        val batchNonces = HashSet<String>()
        var rebuilt = UnitTaskQueue()
        for (task in queue.tasks) {
            if (task.targetUnitId != null && task.targetUnitId !in survivingIds) continue
            val bpId = task.blueprintId
            val updatedTask = if (bpId != null) {
                val mapped = blueprintIdRemap[bpId]
                if (mapped == null) {
                    continue
                } else if (mapped != bpId) {
                    val newActionId = task.actionId.replace(bpId, mapped)
                    val newNonce = if (task.buildingNonce != null) {
                        canonicalBlueprintNonce(mapped, unitId, newActionId, usedBuildingNonces, batchNonces)
                    } else {
                        null
                    }
                    task.copy(actionId = newActionId, blueprintId = mapped, buildingNonce = newNonce)
                } else {
                    task
                }
            } else {
                task
            }
            rebuilt = rebuilt.append(updatedTask)
        }
        return rebuilt
    }

    fun canonicalizeUnits(
        units: List<MutableUnit>,
        hasCombatContract: Boolean,
    ): CanonicalUnitsResult {
        val staticUnits = ArrayList<MutableUnit>(units.size)
        val producedUnits = ArrayList<MutableUnit>()
        for (u in units) {
            if (u.productionOrigin != null && u.updateKey.startsWith(PRODUCED_PREFIX)) {
                producedUnits.add(u)
            } else {
                staticUnits.add(u)
            }
        }
        staticUnits.sortBy { it.unitId }
        producedUnits.sortBy { it.unitId }

        var nextObjId = 1L
        var birthSerial = 0L
        val ordered = LinkedHashMap<String, MutableUnit>((units.size * 4) / 3 + 2)

        for (u in staticUnits) {
            val assignedId = if (hasCombatContract) nextObjId++ else null
            val rebuilt = u.copy(objectId = assignedId, updateKey = u.unitId)
            rebuilt.copyEpoch = u.copyEpoch
            ordered[rebuilt.unitId] = rebuilt
        }
        for (u in producedUnits) {
            birthSerial += 1L
            val canonicalKey = PRODUCED_PREFIX + birthSerial.toString().padStart(20, '0')
            val assignedId = if (hasCombatContract) nextObjId++ else null
            val rebuilt = u.copy(objectId = assignedId, updateKey = canonicalKey)
            rebuilt.copyEpoch = u.copyEpoch
            ordered[rebuilt.unitId] = rebuilt
        }
        return CanonicalUnitsResult(
            units = ordered,
            nextObjectId = nextObjId,
            lastBirthSerial = birthSerial,
        )
    }

    fun scrubAndCanonicalizeProjectiles(
        parent: SimulationContext,
        parentState: StepState,
        perspectivePlayerId: String,
        authorizedOwners: Set<String>,
        survivingUnitIds: Set<String>,
        startingObjectId: Long,
    ): ScrubbedProjectilesResult {
        val visible = ArrayList<MutableProjectile>()
        for (p in parentState.projectiles) {
            if (!p.alive) continue
            val isAuthorizedSource = p.sourceOwnerId in authorizedOwners || p.sourceUnitId in survivingUnitIds
            val isVisiblePos = p.alwaysVisibleInFog || parent.matchRules.isVisibleTo(perspectivePlayerId, p.position)
            if (isAuthorizedSource || isVisiblePos) {
                visible.add(p)
            }
        }
        visible.sortWith(
            compareBy<MutableProjectile> { if (it.interception == null) 0 else 1 }
                .thenBy { if (it.sourceUnitId in survivingUnitIds) it.sourceUnitId else "" }
                .thenBy { if (it.sourceUnitId in survivingUnitIds) (it.sourceWeaponName ?: "") else "" }
                .thenBy { it.position.x.toRawBits() }
                .thenBy { it.position.y.toRawBits() }
                .thenBy { it.height.toRawBits() }
                .thenBy { it.heading.toRawBits() }
                .thenBy { it.remainingLife.toRawBits() },
        )

        val oldToNewId = HashMap<Long, Long>((visible.size * 4) / 3 + 2)
        var nextObjId = startingObjectId
        val outProjectiles = ArrayList<MutableProjectile>(visible.size)
        val outBeams = OrderedIdTable<OrderedIdTable<MutableProjectile>>()
        var inFlightNukes = 0

        for (p in visible) {
            val mappedInterception = p.interception?.let { course ->
                val remappedTarget = oldToNewId[course.targetId]
                if (remappedTarget != null && remappedTarget < nextObjId) {
                    course.copy(targetId = remappedTarget)
                } else {
                    null
                }
            }
            if (p.interception != null && mappedInterception == null) {
                continue
            }
            val newId = nextObjId++
            oldToNewId[p.objectId] = newId
            val safeTargetId = p.targetUnitId?.takeIf { it in survivingUnitIds }
            val safeSourceId = if (p.sourceUnitId in survivingUnitIds) p.sourceUnitId else ""
            val isInFlightNuke = p.alive && p.nuclearTarget != null && ProjectileInterception.isInFlight(p)
            val cloned = p.copy(
                objectId = newId,
                sourceUnitId = safeSourceId,
                targetUnitId = safeTargetId,
                interception = mappedInterception,
                areaHits = p.areaHits.intersect(survivingUnitIds),
                expansion = p.expansion?.let { area ->
                    area.copy(hitUnitIds = area.hitUnitIds.filterTo(OrderedIds()) { it in survivingUnitIds })
                },
                countedAsInFlightNuke = isInFlightNuke,
            )
            if (isInFlightNuke) inFlightNukes++
            outProjectiles.add(cloned)
            if (cloned.beam && cloned.alive && cloned.sourceUnitId.isNotEmpty()) {
                val weaponKey = cloned.sourceWeaponName ?: ""
                outBeams.getOrPut(cloned.sourceUnitId) { OrderedIdTable() }[weaponKey] = cloned
            }
        }
        return ScrubbedProjectilesResult(
            projectiles = outProjectiles,
            activeBeams = outBeams,
            inFlightNuclearCount = inFlightNukes,
            nextObjectId = nextObjId,
        )
    }

    fun buildScrubbedScenario(
        parentScenario: Scenario,
        canonicalUnits: Map<String, MutableUnit>,
        searchSeed: Int,
        nextObjectId: Long,
    ): Scenario {
        val scrubbedSpawns = ArrayList<UnitSpawn>(canonicalUnits.size)
        val scrubbedObjectIds = LinkedHashMap<String, Long>(canonicalUnits.size * 2)
        for (u in canonicalUnits.values) {
            if (!u.alive || u.carriedBy != null || u.attachment != null) continue
            scrubbedSpawns.add(
                UnitSpawn(
                    unitId = u.unitId,
                    ownerPlayerId = u.ownerPlayerId,
                    typeId = u.typeId,
                    position = u.position,
                    heading = u.heading,
                    height = u.height,
                ),
            )
            u.objectId?.let { scrubbedObjectIds[u.unitId] = it }
        }
        val scrubbedCombatContract = parentScenario.combatContract?.copy(
            worldSeed = searchSeed,
            unitObjectIds = Collections.unmodifiableMap(scrubbedObjectIds),
            nextObjectId = nextObjectId,
        )
        return parentScenario.copy(
            units = Collections.unmodifiableList(scrubbedSpawns),
            combatContract = scrubbedCombatContract,
        )
    }

    fun buildFreshSpatialIndex(
        units: Collection<MutableUnit>,
        players: List<Player>,
        strictHardHull: Boolean,
    ): WorldSpatialIndex {
        val index = WorldSpatialIndex()
        index.forceStrictHardHull = strictHardHull
        index.teamByPlayerId = players.associate { it.playerId to (it.teamId ?: it.playerId) }
        for (u in units) {
            if (u.alive && u.carriedBy == null && u.attachment == null) {
                index.insert(u)
            }
        }
        return index
    }

    fun copyModState(parent: StepState, fork: StepState, input: Scenario, owners: Set<String>, retained: Set<String>) {
        fork.initCustomResources(input)
        fork.balanceRevision = parent.balanceRevision
        for (owner in owners) parent.customBalances[owner]?.let { fork.customBalances[owner] = it.toSortedMap() }
        val bus = parent.modBus?.let { ModEventActionBus() }
        fork.modBus = bus
        if (bus != null) for (owner in owners) parent.modBus?.teamTags?.get(owner)?.let { bus.teamTags[owner] = it.toSortedSet() }
        for ((id, unit) in fork.units) {
            if (!unit.alive || unit.reclaimed) continue
            val authorized = id in retained && unit.ownerPlayerId in owners
            if (authorized) {
                val copy = parent.slots.overlay(parent.units.getValue(id))?.fork()
                copy?.remapVisible(parent.slots,fork,retained)
                fork.slots.install(unit,copy)
            }
            if (bus != null && fork.actionSet(unit,input) != null) {
                val key = unit.worldId to id
                val actor = if (authorized) parent.modBus?.actors?.get(key)?.fork() else null
                if (actor != null && actor.touching !in retained) actor.touching = null
                if (actor != null) for (index in actor.queue.indices) {
                    val order = actor.queue[index]
                    if (order.target != null && order.target !in retained) actor.queue[index] = order.copy(target=null, point=null)
                }
                bus.actors[key] = actor ?: ModActor(ready=true)
            }
        }
    }

    fun buildFactorySpecIfNeeded(unit: MutableUnit, scenario: Scenario): FactoryProductionSpec? {
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(unit.ownerPlayerId)) return null
        val prod = unit.definition.production
        if (prod != null) {
            val products = prod.unitTypeIds.associateWith {
                val base = checkNotNull(scenario.unitDefinitions.getValue(it).build)
                unit.definition.buildOptions[it]?.creditPrice()?.let { price -> base.copy(price=price) } ?: base
            }
            return FactoryProductionSpec(unit.ownerPlayerId, products, unit.definition.upgrades?.actions.orEmpty())
        }
        val upgrades = unit.definition.upgrades?.actions
        if (upgrades != null && upgrades.isNotEmpty()) {
            return FactoryProductionSpec(unit.ownerPlayerId, emptyMap(), upgrades, retainsUpgradeObservation = true)
        }
        return null
    }

    fun scrubMatchRuntime(
        parentRuntime: MatchRuntimeState,
        authorizedOwners: Set<String>,
    ): MatchRuntimeState {
        val copiedParticipants = LinkedHashMap<String, MutablePlayerMatchStats>((parentRuntime.participants.size * 4) / 3 + 2)
        for ((pid, stats) in parentRuntime.participants) {
            copiedParticipants[pid] = if (pid in authorizedOwners) {
                stats.copy()
            } else {
                MutablePlayerMatchStats(
                    playerId = stats.playerId,
                    teamId = stats.teamId,
                    normalizedTeamKey = stats.normalizedTeamKey,
                    status = stats.status,
                    eliminationReason = stats.eliminationReason,
                    eliminatedAtStep = stats.eliminatedAtStep,
                )
            }
        }
        return MatchRuntimeState(
            publishMatchOutcome = parentRuntime.publishMatchOutcome,
            winMode = parentRuntime.winMode,
            incomeMultiplier = parentRuntime.incomeMultiplier,
            initialDistinctTeamCount = parentRuntime.initialDistinctTeamCount,
            participants = copiedParticipants,
            outcomeKind = parentRuntime.outcomeKind,
            winningTeamId = parentRuntime.winningTeamId,
            winningPlayerIds = parentRuntime.winningPlayerIds,
            finishedAtStep = parentRuntime.finishedAtStep,
            finishedAtTime = parentRuntime.finishedAtTime,
        )
    }

    fun buildScrubbedKnowledgeStores(
        parentStores: Map<String, PlayerTerrainKnowledge>?,
        rules: KnowledgeRules?,
        scenario: Scenario,
        forkWorld: WorldHandle,
        authorizedOwners: Set<String>,
    ): Map<String, PlayerTerrainKnowledge>? {
        if (parentStores == null || rules == null) return null
        val map = scenario.map
        val groundGids = map.groundGids
        val layerMasks = map.staticLayerBlockMasks
        val stores = LinkedHashMap<String, PlayerTerrainKnowledge>(scenario.players.size * 2)
        for (player in scenario.players) {
            val pid = player.playerId
            val existing = parentStores[pid]
            stores[pid] = if (pid in authorizedOwners && existing != null) {
                existing.cloneForWorld(forkWorld)
            } else {
                PlayerTerrainKnowledge.createWithStaticTerrain(
                    world = forkWorld,
                    playerId = pid,
                    width = map.widthTiles,
                    height = map.heightTiles,
                    rules = rules,
                    blocking = map.blocking,
                    groundGids = groundGids,
                    layerBlockMasks = layerMasks,
                )
            }
        }
        return Collections.unmodifiableMap(stores)
    }

    fun buildScrubbedBuildingKnowledge(
        parentBuildingKnowledge: Map<String, BuildingKnowledge>,
        scenario: Scenario,
        authorizedOwners: Set<String>,
    ): Map<String, BuildingKnowledge> {
        if (parentBuildingKnowledge.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, BuildingKnowledge>(scenario.players.size * 2)
        for (player in scenario.players) {
            val pid = player.playerId
            out[pid] = if (pid in authorizedOwners) {
                val existing = parentBuildingKnowledge[pid]
                BuildingKnowledge.projected(null, existing?.cells ?: emptySet())
            } else {
                BuildingKnowledge.projected(null, emptySet())
            }
        }
        return Collections.unmodifiableMap(out)
    }
}
