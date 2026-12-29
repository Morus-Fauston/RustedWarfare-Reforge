package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.MaintenanceProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.content.canConstruct
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

internal data class BuildingRoute(val points: List<Position>, val knowledgeRevision: Long, val buildingRevision: Long)
internal sealed interface BuildingRouteResolution {
    data class Ready(val route: BuildingRoute) : BuildingRouteResolution
    data object Unreachable : BuildingRouteResolution
    data object Pending : BuildingRouteResolution
}
internal interface BuildingWorkAccess {
    fun path(worker: MutableUnit, target: Position, range: Double, task: UnitTask, step: Long): BuildingRouteResolution
    fun construct(ownerPlayerId: String, typeId: String, position: Position, nonce: String,
                  paidLedger: ProductionLedger): ConstructionRegistration
}
internal data class BuildingWorkFrame(
    val input: Scenario,
    val units: Map<String, MutableUnit>,
    val step: Step,
    val view: VisionSnapshot?,
    val access: BuildingWorkAccess,
    val faultHook: ((MutableUnit) -> Unit)? = null,
    val buildingTerrain: BuildingTerrain? = null,
    val spatialIndex: WorldSpatialIndex? = null,
    val slots: UnitSlots? = null,
    val billing: StepState? = null,
    val touchdownBlockerCheck: ((MutableUnit, String, Position, UnitDefinition, Set<Pair<Int, Int>>, Long) -> BlueprintWorkScheduler.TouchdownClearanceResult)? = null,
)
internal data class BuildingWorkChange(val work: BuildingWork, val ledger: ProductionLedger,
    val upgrades: OrdinaryUpgrades?, val created: MutableUnit? = null, val events: List<Event> = emptyList(),
    val reclaimedUnitId: String? = null, val timedOutBlueprintId: String? = null)
internal data class SiteCancellationChange(val ledger: ProductionLedger?, val upgrades: OrdinaryUpgrades?,
    val events: List<Event> = emptyList(), val cancelledUnitId: String)
internal data class BuildingPreparation(val ready: Boolean, val events: List<Event> = emptyList())

/** Immutable building-work state; complete worker activity lives on the candidate unit. */
internal data class SitePayment(val owner: String, val workerId: String, val workerType: String, val credits: Long)
internal class BuildingWork(val clock: Int, val nonces: Map<String, Set<String>>,
                            val payments: Map<String, SitePayment> = emptyMap()) {
    fun withPayments(value: Map<String, SitePayment>) = BuildingWork(clock, nonces, value)
    companion object {
        private fun nativeBay(worker: MutableUnit) = worker.definition.maintenance ==
            com.rustedwarfare.reforge.core.content.MaintenanceProfile.NATIVE_REPAIR_BAY

        private fun unitMaintenance(worker: MutableUnit) = worker.definition.maintenance != null

        fun automaticRange(worker: MutableUnit, input: Scenario? = null, target: MutableUnit? = null): Float {
            if (nativeBay(worker)) return 230f
            val normal = worker.effectiveStats?.extra?.get("nanorange")?.toFloat() ?: worker.definition.builder?.range ?: 0f
            val settings = worker.definition.authoredMaintenance ?: return normal
            val cap = if (settings.nearRepair) target?.definition?.radius
                ?: input?.unitDefinitions?.values?.maxOfOrNull { it.radius } ?: 0.0 else 0.0
            val repair = settings.range(false,worker.definition.radius.toInt().toDouble() + cap.toInt(),normal.toDouble()).toFloat()
            return if (target == null) maxOf(normal,repair) else if (isReady(target)) repair else normal
        }

        private fun repairRate(worker: MutableUnit) = if (nativeBay(worker)) .2f else checkNotNull(worker.definition.builder).repairRate
        fun initial() = BuildingWork(0, emptyMap())

        fun isReady(unit: MutableUnit): Boolean = unit.constructionProgress >= 1f

        fun finishActivity(worker: MutableUnit, units: Map<String, MutableUnit>, delta: Double) {
            val target = worker.tasks.firstOrNull()?.takeIf {
                it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM }?.targetUnitId?.let { units[it] }
            val active = worker.constructionWorking && target?.alive == true
            if (!worker.previousWorkTargetActive || !active) worker.constructionPreparation =
                maxOf(0f, worker.constructionPreparation - (if (nativeBay(worker)) 4f else
                    checkNotNull(worker.definition.builder).decay) * delta.toFloat())
            worker.previousWorkTargetActive = active
        }

        private fun canContinue(worker: MutableUnit, target: MutableUnit, input: Scenario, slots: UnitSlots?): Boolean {
            if (isReady(target) && target.definition.rules?.noRepair == true) return false
            if (unitMaintenance(worker)) {
                if (target === worker || !target.alive || target.carriedBy != null || target.attachment != null ||
                    target.health == null || !isReady(target) && target.definition.siteConstruction == null) return false
                val builderTypes = worker.definition.builder?.buildingTypeIds
                return canRepairAuthored(worker, target, input,slots) || !isReady(target) &&
                    target.ownerPlayerId == worker.ownerPlayerId &&
                    builderTypes != null &&
                    (target.typeId in builderTypes ||
                        OrdinaryUpgrades.canContinueTarget(builderTypes, target.typeId, input.unitDefinitions))
            }
            if (input.maintenanceContract?.basePrices?.containsKey(target.typeId) == true &&
                worker.definition.builder != null && target.definition.building != null) return true
            val types = checkNotNull(worker.definition.builder).buildingTypeIds
            if (target.typeId in types) return true
            return target.definition.construction != null &&
                OrdinaryUpgrades.canContinueTarget(types, target.typeId, input.unitDefinitions)
        }

        private fun matchesTags(target: MutableUnit, tags: Set<String>, slots: UnitSlots?): Boolean =
            tags.isEmpty() || tags.any { slots?.hasTag(target,it)
                ?: (it in target.definition.customSchema.tags || it in target.definition.initialActionTags) }

        private fun canRepairAuthored(worker: MutableUnit, target: MutableUnit, input: Scenario, slots: UnitSlots?): Boolean {
            val settings = worker.definition.authoredMaintenance ?: return true
            val team = CombatTargetQuery.teamId(worker, input.players)
            return settings.canRepair(target.definition) && matchesTags(target, settings.repairTags,slots) &&
                (worker.ownerPlayerId == target.ownerPlayerId ||
                    team != null && CombatTargetQuery.teamId(target, input.players) == team)
        }

        private fun reclaimRate(worker: MutableUnit) =
            worker.definition.authoredMaintenance?.reclaimRate?.toDouble() ?: (repairRate(worker) * 5.1f).toDouble()

        private fun authoredHealthCanChange(worker: MutableUnit, target: MutableUnit, reclaim: Boolean): Boolean {
            if (worker.definition.authoredMaintenance == null) return true
            if (!isReady(target)) return true
            val health = checkNotNull(target.health)
            return if (reclaim) health - reclaimRate(worker) < health
                else health >= checkNotNull(target.effectiveStats?.maxHp ?: target.definition.maximumHealth) || health + repairRate(worker) > health
        }

        fun validateEnvelope(action: Action): SimulationError? {
            if (action !is BuildAction) return null
            if (!action.target.x.isFinite() || !action.target.y.isFinite())
                return SimulationError("invalid-target", "Target coordinates must be finite")
            if (!StepState.isLowerHex32(action.buildingNonce))
                return SimulationError("invalid-building-nonce", "Building nonce must be 32 lowercase hexadecimal characters")
            return null
        }
    }

    fun advanceClock(delta: Double) = BuildingWork((clock.toFloat() + delta.toFloat() * 16.666666f).toInt(), nonces, payments)

    /** Retains only [authorizedOwners] building nonces with a deterministic clock for fog-safe forks. */
    internal fun scrubForPerspective(authorizedOwners: Set<String>): BuildingWork {
        val retained = LinkedHashMap<String, Set<String>>()
        for ((owner, used) in nonces) {
            if (owner in authorizedOwners && used.isNotEmpty()) {
                retained[owner] = Collections.unmodifiableSet(LinkedHashSet(used))
            }
        }
        return BuildingWork(clock = clock, nonces = Collections.unmodifiableMap(retained),
            payments = payments.filterValues { it.owner in authorizedOwners })
    }

    /** Native post-parent update: selecting a task does not execute repair in this call. */
    fun advanceAutomatic(worker: MutableUnit, input: Scenario, delta: Double, slots: UnitSlots? = null, candidates: () -> List<MutableUnit>) {
        if (!unitMaintenance(worker) || worker.definition.maintenance == MaintenanceProfile.SCOUT_BOT ||
            worker.definition.authoredMaintenance?.autoRepair == false ||
            !worker.alive || worker.carriedBy != null || !isReady(worker)) return
        worker.repairScanElapsed += delta.toFloat()
        require(worker.repairScanElapsed.isFinite()) { "Repair scan timer must remain finite" }
        if (worker.repairScanElapsed <= 40f || worker.tasks.isNotEmpty()) return
        worker.repairScanElapsed = 0f
        val team = CombatTargetQuery.teamId(worker, input.players)
        var chosen: MutableUnit? = null
        var bestHealth = -1f
        for (target in candidates()) {
            if (PlayableZoneRuntime.isUnitDormant(target, input.map)) continue
            if (!canContinue(worker, target, input,slots) || !canRepairAuthored(worker, target, input,slots) || target.health == null ||
                isReady(target) && target.health!! >= checkNotNull(target.effectiveStats?.maxHp ?: target.definition.maximumHealth) ||
                !authoredHealthCanChange(worker, target, reclaim = false)) continue
            if (target.ownerPlayerId != worker.ownerPlayerId &&
                (team == null || CombatTargetQuery.teamId(target, input.players) != team)) continue
            val dx = worker.position.x.toFloat() - target.position.x.toFloat()
            val dy = worker.position.y.toFloat() - target.position.y.toFloat()
            val range = automaticRange(worker,target = target)
            if (dx * dx + dy * dy >= range * range) continue
            val health = checkNotNull(target.health).toFloat()
            if (bestHealth == -1f || health < bestHealth) { chosen = target; bestHealth = health }
        }
        chosen?.let { worker.taskQueue = worker.taskQueue.append(UnitTask(UnitTaskKind.CONSTRUCT,
            "automatic-repair:${worker.unitId}", targetUnitId = it.unitId, automaticRepair = true)) }
    }

    private fun recordBirth(owner: String, nonce: String) = BuildingWork(clock, Collections.unmodifiableMap(
        nonces + (owner to Collections.unmodifiableSet(LinkedHashSet(nonces[owner].orEmpty() + nonce)))), payments)

    private fun visible(target: MutableUnit, input: Scenario, view: VisionSnapshot?, units: Map<String, MutableUnit>? = null): Boolean {
        val dormant = if (units != null) {
            PlayableZoneRuntime.isUnitDormant(target, units, input.map)
        } else {
            PlayableZoneRuntime.isUnitDormant(target, input.map)
        }
        if (dormant) return false
        if (view == null) return true
        val map = input.map
        if (!MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight, target.position, 0.0)) return false
        return view.contains(MapBounds.cell(target.position.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(target.position.y, map.tileHeight, map.heightTiles))
    }

    private fun canSeeMobilePlacement(position: Position, definition: UnitDefinition, input: Scenario,
                                      view: VisionSnapshot): Boolean {
        val map = input.map
        val contact = input.unitDefinitions.values.maxOf { candidate ->
            val building = candidate.building
            if (building == null) maxOf(11.0, definition.radius + candidate.radius) else {
                val footprint = building.placementFootprint
                maxOf(ConstructionPlacement.centerReach(map.tileWidth, footprint.left, footprint.right, building.anchor?.offsetX),
                    ConstructionPlacement.centerReach(map.tileHeight, footprint.top, footprint.bottom, building.anchor?.offsetY))
            }
        }
        val left = MapBounds.cell((position.x - contact).coerceAtLeast(0.0), map.tileWidth, map.widthTiles)
        val right = MapBounds.cell((position.x + contact).coerceAtMost(map.widthTiles.toDouble() * map.tileWidth),
            map.tileWidth, map.widthTiles)
        val top = MapBounds.cell((position.y - contact).coerceAtLeast(0.0), map.tileHeight, map.heightTiles)
        val bottom = MapBounds.cell((position.y + contact).coerceAtMost(map.heightTiles.toDouble() * map.tileHeight),
            map.tileHeight, map.heightTiles)
        return (left..right).all { x -> (top..bottom).all { y -> view.contains(x, y) } }
    }

    private fun salvageAllowed(worker: MutableUnit, target: MutableUnit, units: Map<String,MutableUnit>?,
                               slots: UnitSlots?): Boolean {
        val tags = worker.definition.rules?.balances?.salvageTags.orEmpty()
        if (tags.isNotEmpty()) {
            if (!matchesTags(target,tags,slots)) return false
        } else if (!matchesTags(target,worker.definition.authoredMaintenance?.reclaimTags.orEmpty(),slots)) return false
        if (worker.ownerPlayerId != target.ownerPlayerId && (tags.isEmpty() ||
                !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(target.ownerPlayerId))) return false
        val limit = target.definition.rules?.balances?.concurrent ?: return true
        if (limit == Int.MAX_VALUE || units == null) return true
        return units.values.count {
            it !== worker && it.alive && !it.reclaimed && it.carriedBy == null &&
                it.headTask?.kind == UnitTaskKind.RECLAIM && it.headTask?.targetUnitId == target.unitId
        } < limit
    }

    private fun validateMaintenance(worker: MutableUnit, target: MutableUnit?, input: Scenario,
                                    view: VisionSnapshot?, reclaim: Boolean = false,
                                    units: Map<String, MutableUnit>? = null, slots: UnitSlots? = null): SimulationError? {
        val contract = input.maintenanceContract
        if (!unitMaintenance(worker) && (contract == null || worker.definition.builder == null))
            return SimulationError("cannot-maintain", "Unit cannot maintain buildings")
        val authored = worker.definition.authoredMaintenance
        if (authored != null && (if (reclaim) !authored.canReclaim else !authored.canRepairUnits && !authored.canRepairBuildings))
            return SimulationError("cannot-maintain", "Unit lacks the requested maintenance capability")
        if (target == null || target === worker || !target.alive || target.carriedBy != null || target.health == null ||
            !reclaim && target.definition.rules?.noRepair == true ||
            reclaim && !salvageAllowed(worker,target,units,slots) ||
            authored != null && (target.attachment != null || !reclaim && !canRepairAuthored(worker, target, input,slots)) ||
            !reclaim && !unitMaintenance(worker) && target.ownerPlayerId != worker.ownerPlayerId ||
            !unitMaintenance(worker) && (target.definition.building == null || target.typeId !in checkNotNull(contract).basePrices) ||
            reclaim && target.definition.reclaimPrice == null && target.definition.build == null &&
                target.definition.construction == null && contract?.basePrices?.containsKey(target.typeId) != true ||
            !visible(target, input, view, units))
            return SimulationError("invalid-maintenance-target", "Maintenance target is not available")
        if (!authoredHealthCanChange(worker, target, reclaim))
            return SimulationError("maintenance-rate-too-small", "The maintenance rate cannot change this target's health")
        return null
    }

    fun requestTarget(action: Action, worker: MutableUnit, input: Scenario, units: Map<String, MutableUnit>,
                      view: VisionSnapshot? = null, slots: UnitSlots? = null): SimulationError? {
        val targetId: String
        val append: Boolean
        val kind: UnitTaskKind
        when (action) {
            is ResumeConstructionAction -> { targetId = action.targetUnitId; append = action.append; kind = UnitTaskKind.CONSTRUCT }
            is RepairUnitAction -> { targetId = action.targetUnitId; append = action.append; kind = UnitTaskKind.CONSTRUCT }
            is ReclaimUnitAction -> { targetId = action.targetUnitId; append = action.append; kind = UnitTaskKind.RECLAIM }
            else -> error("Expected a building continuation or maintenance action")
        }
        val target = units[targetId]
        if (action is ResumeConstructionAction) {
            val builder = worker.definition.builder ?: return SimulationError("cannot-build", "Unit cannot construct buildings")
            val canAssistType = target != null && (
                target.typeId in builder.buildingTypeIds ||
                    OrdinaryUpgrades.canContinueTarget(builder.buildingTypeIds, target.typeId, input.unitDefinitions)
                )
            if (target == null || !target.alive || target.ownerPlayerId != worker.ownerPlayerId ||
                !canAssistType || isReady(target) || !visible(target, input, view, units))
                return SimulationError("invalid-construction-target", "Construction target is not available")
        } else validateMaintenance(worker, target, input, view, action is ReclaimUnitAction, units,slots)?.let { return it }
        if (!append || worker.tasks.isEmpty()) {
            worker.attackCommand = null
            worker.cancelRoute()
            worker.constructionElapsed = 0f
            worker.constructionWorking = false
        }
        worker.taskQueue = (if (append) worker.taskQueue else UnitTaskQueue()).append(UnitTask(kind, action.actionId,
            targetUnitId = targetId, atStep = action.atStep))
        return null
    }

    /** Shared approach and preparation for construction, repair and reclaim. */
    private fun isWaterFoundationBuilding(targetDefinition: UnitDefinition): Boolean =
        targetDefinition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA ||
            (targetDefinition.building != null && targetDefinition.foundationMovementType == com.rustedwarfare.reforge.core.content.MovementType.WATER)

    private fun workRangeBonus(worker: MutableUnit, targetDefinition: UnitDefinition, task: UnitTask?): Double {
        val explicitBuildingBonus = if (targetDefinition.building != null) {
            worker.definition.builder?.buildingRangeBonus?.toDouble() ?: 0.0
        } else {
            0.0
        }
        val waterBonus = if (isWaterFoundationBuilding(targetDefinition)) 110.0 else 0.0
        return maxOf(waterBonus, explicitBuildingBonus) + (task?.extraWorkRange?.toDouble() ?: 0.0) +
            (targetDefinition.rules?.construction?.range ?: 0.0)
    }

    fun prepareTarget(worker: MutableUnit, target: MutableUnit, wasWorking: Boolean,
                      frame: BuildingWorkFrame): BuildingPreparation {
        // Native sea-factory a(worker) returns 110 for mobile and fixed workers alike;
        // work reach is measured directly to the building center (no extra outer-footprint-edge extension).
        val activeTask = worker.tasks.firstOrNull()
        val bonus = workRangeBonus(worker, target.definition, activeTask)
        if (nativeBay(worker)) {
            val range = 230.0 + bonus + if (wasWorking) 5.0 else 0.0
            if (ScreenPlane.distanceSquared(worker.position, target.position) > range * range) {
                worker.taskQueue = worker.taskQueue.pop()
                worker.constructionElapsed = 0f
                worker.cancelRoute()
                return BuildingPreparation(false)
            }
            worker.cancelRoute()
            worker.constructionWorking = true
            worker.constructionPreparation = 0f
            return BuildingPreparation(true)
        }
        val profile = checkNotNull(worker.definition.builder)
        val authored = worker.definition.authoredMaintenance
        val normal = worker.effectiveStats?.extra?.get("nanorange") ?: profile.range.toDouble()
        val baseRange = (if (!isReady(target) || authored == null) normal else
            authored.range(activeTask?.kind == UnitTaskKind.RECLAIM, worker.definition.radius.toInt().toDouble() + target.definition.radius.toInt(), normal)) + bonus
        val range = baseRange + if (wasWorking) 5.0 else 0.0
        if (ScreenPlane.distanceSquared(worker.position, target.position) > range * range) {
            if (activeTask?.automaticRepair == true) {
                worker.taskQueue = worker.taskQueue.pop()
                worker.constructionElapsed = 0f
                worker.cancelRoute()
                return BuildingPreparation(false)
            }
            val events = route(worker, target.position, baseRange, checkNotNull(activeTask), frame)
            return BuildingPreparation(false, events)
        }
        worker.cancelRoute()
        val difference = turnForWork(worker, target.position, frame)
        if (kotlin.math.abs(difference) >= 30.0) return BuildingPreparation(false)
        worker.constructionWorking = true
        if (worker.constructionPreparation < profile.preparation) {
            worker.constructionPreparation += frame.step.delta.toFloat()
            return BuildingPreparation(false)
        }
        worker.constructionPreparation = profile.preparation
        return BuildingPreparation(true)
    }

    private fun turnForWork(worker: MutableUnit, target: Position, frame: BuildingWorkFrame): Double {
        val profile = checkNotNull(worker.definition.builder)
        val independentTurn = profile.independentNanoTurnSpeed
        if (independentTurn != null) {
            val heading = worker.nanoHeading ?: worker.heading
            val desired = ScreenPlane.desired(worker.position, target)
            val limit = independentTurn * frame.step.delta
            val difference = ScreenPlane.difference(desired, heading)
            val updated = ScreenPlane.normalize(heading + difference.coerceIn(-limit, limit))
            worker.nanoHeading = updated
            return ScreenPlane.difference(desired, updated)
        }
        val name = profile.mainNanoTurret
            ?: return AcceleratedSteering.turn(worker, target, frame.step.delta, frame.faultHook)
        val assembly = checkNotNull(worker.definition.combat).weaponAssembly
        val slot = assembly.byName.getValue(name)
        val state = checkNotNull(worker.namedWeaponSlots)[slot.index]
        state.idleHold = 70f
        val origin = NamedWeaponRuntime.pivotSlot(worker, assembly, slot, state)
        return OrdinaryWeapon.turnTo(worker, ScreenPlane.desired(origin, target), frame.step.delta, state, slot.profile)
    }

    private fun route(worker: MutableUnit, target: Position, range: Double, task: UnitTask,
                      frame: BuildingWorkFrame): List<Event> {
        worker.requestMovement(target)
        if (worker.moveTarget == target && worker.pathPoints.isNotEmpty()) return emptyList()
        return when (val resolution = frame.access.path(worker, target, range, task, frame.step.stepIndex)) {
            BuildingRouteResolution.Pending -> emptyList()
            BuildingRouteResolution.Unreachable -> {
                if (task.kind == UnitTaskKind.BUILD) {
                    worker.pauseRoute()
                    return emptyList()
                }
                worker.taskQueue = worker.taskQueue.pop()
                worker.constructionElapsed = 0f
                worker.cancelRoute()
                listOf(Event("path-unreachable", worker.unitId))
            }
            is BuildingRouteResolution.Ready -> {
                val path = resolution.route
                val contract = task.motionContract ?: MotionContract.rangeApproach(
                    center = target,
                    range = range,
                    tracksRouteStall = true,
                    enableLocalAvoidance = true,
                )
                worker.updateNavigation {
                    it.bindCommandTarget(
                        target = target,
                        originMoveId = task.actionId,
                        originAtStep = task.atStep,
                        contract = contract,
                    )
                }
                worker.adoptRoute(path.points, target, path.knowledgeRevision, path.buildingRevision)
                emptyList()
            }
        }
    }

    fun advanceActivity(worker: MutableUnit, frame: BuildingWorkFrame, ledger: ProductionLedger,
                        upgrades: OrdinaryUpgrades?): BuildingWorkChange {
        val wasWorking = worker.constructionWorking
        worker.constructionWorking = false
        try {
            val head = worker.tasks.firstOrNull()
            val kind = head?.kind
            val change = if (kind == UnitTaskKind.BUILD || kind == UnitTaskKind.CONSTRUCT || kind == UnitTaskKind.RECLAIM)
                dispatch(worker, frame, wasWorking, ledger, upgrades) else BuildingWorkChange(this, ledger, upgrades)
            if (head?.automaticRepair == true && worker.tasks.firstOrNull() === head && worker.tasks.size > 1 &&
                worker.tasks[1].kind != UnitTaskKind.PATROL) {
                worker.taskQueue = worker.taskQueue.pop()
                worker.constructionElapsed = 0f
                worker.cancelRoute()
            }
            return change
        } finally { finishActivity(worker, frame.units, frame.step.delta) }
    }

    fun dispatch(worker: MutableUnit, frame: BuildingWorkFrame, wasWorking: Boolean,
                 ledger: ProductionLedger, upgrades: OrdinaryUpgrades?): BuildingWorkChange {
        val task = worker.tasks.firstOrNull() ?: return BuildingWorkChange(this, ledger, upgrades)
        require(task.kind == UnitTaskKind.BUILD || task.kind == UnitTaskKind.CONSTRUCT || task.kind == UnitTaskKind.RECLAIM)
        val input = frame.input
        val delta = frame.step.delta
        worker.constructionElapsed += delta.toFloat()
        if (task.kind == UnitTaskKind.RECLAIM) return reclaim(worker, frame, wasWorking, ledger, upgrades)
        if (task.kind == UnitTaskKind.CONSTRUCT) {
            val target = frame.units[task.targetUnitId]
            val autoConstructionAssistOnly = task.actionId.startsWith(BlueprintWorkScheduler.AUTO_SITE_ASSIST_ACTION_PREFIX)
            if (target == null || !target.alive || target.carriedBy != null ||
                PlayableZoneRuntime.isUnitDormant(target, frame.units, input.map) ||
                !unitMaintenance(worker) && target.ownerPlayerId != worker.ownerPlayerId ||
                !canContinue(worker, target, input,frame.slots) || !authoredHealthCanChange(worker, target, reclaim = false) ||
                isReady(target) && (autoConstructionAssistOnly || checkNotNull(target.health) >= checkNotNull(target.effectiveStats?.maxHp ?: target.definition.maximumHealth))) {
                worker.taskQueue = worker.taskQueue.pop()
                worker.constructionElapsed = 0f
                worker.cancelRoute()
                return BuildingWorkChange(this, ledger, upgrades)
            }
            val preparation = prepareTarget(worker, target, wasWorking, frame)
            if (!preparation.ready) return BuildingWorkChange(this, ledger, upgrades, events = preparation.events)
            if (!isReady(target)) {
                val next = minOf(1f, target.constructionProgress +
                    checkNotNull(target.definition.siteConstruction).rate *
                    (when (target.definition.techLevel) { 2 -> .5f; 3 -> .25f; else -> 1f }) *
                    (worker.definition.builder?.buildSpeedMultiplier ?: 1f) * delta.toFloat())
                val paid = if (target.definition.streamPrice.isEmpty()) ledger else StreamedBuildPrice.settle(
                    checkNotNull(frame.billing),ledger,target.ownerPlayerId,target.definition,target.constructionProgress,next)
                    ?: return BuildingWorkChange(this,ledger,upgrades)
                target.constructionProgress = next
                if (isReady(target)) frame.billing?.scriptEdges?.emit(TriggerKind.ON_UNIT_READY, frame.billing, target)
                return BuildingWorkChange(this, paid, upgrades, events =
                    if (isReady(target)) listOf(Event("construction-completed", target.unitId)) else emptyList())
            }
            val currentHealth = checkNotNull(target.health)
            val currentMaximum = checkNotNull(target.effectiveStats?.maxHp ?: target.definition.maximumHealth)
            val authored = worker.definition.authoredMaintenance != null
            val repair = repairRate(worker)
            val health = if (authored) currentHealth + repair.toDouble() * delta
                else (currentHealth.toFloat() + repair * delta.toFloat()).toDouble()
            val maximum = if (authored || target.effectiveStats?.maxHp != null) currentMaximum else currentMaximum.toFloat().toDouble()
            target.health = minOf(maximum, health)
            frame.billing?.scriptEdges?.health(frame.billing, target, currentHealth, worker)
            if (health > maximum) {
                worker.taskQueue = worker.taskQueue.pop()
                worker.constructionElapsed = 0f
            }
            return BuildingWorkChange(this, ledger, upgrades)
        }
        val order = checkNotNull(task.target)
        val targetTypeId = checkNotNull(task.buildingTypeId)
        val preDefinition = input.unitDefinitions[targetTypeId]
        val bonus = if (preDefinition != null) workRangeBonus(worker, preDefinition, task) else task.extraWorkRange.toDouble()
        val range = (worker.effectiveStats?.extra?.get("nanorange") ?: checkNotNull(worker.definition.builder).range.toDouble()) + bonus
        if (ScreenPlane.distanceSquared(worker.position, order) > range * range) {
            val events = route(worker, order, range, task, frame)
            if (worker.moveTarget != null && worker.singleNodePathCount > 3) {
                worker.taskQueue = worker.taskQueue.pop()
                worker.constructionElapsed = 0f
                worker.resetTouchdownYieldWait()
                worker.cancelRoute()
            }
            return BuildingWorkChange(this, ledger, upgrades, events = events)
        }
        worker.cancelRoute()
        val difference = turnForWork(worker, order, frame)
        if (kotlin.math.abs(difference) > 30.0 || !ConstructionRetryRules.isDue(worker.constructionRetryTime, clock))
            return BuildingWorkChange(this, ledger, upgrades)
        val nonce = checkNotNull(task.buildingNonce)
        if (nonce in nonces[worker.ownerPlayerId].orEmpty()) return unavailable(worker, ledger, upgrades)
        val definition = input.unitDefinitions.getValue(checkNotNull(task.buildingTypeId))
        if ((definition.nuclearSilo != null || definition.rules?.construction?.noNuke == true) && !input.nukesEnabled) return unavailable(worker, ledger, upgrades)
        // A force-nano mobile project uses the ordinary one-cell placement anchor, without becoming a building.
        val building = definition.building ?: com.rustedwarfare.reforge.core.content.BuildingProfile(
            com.rustedwarfare.reforge.core.content.BuildingFootprint(0, 0, 0, 0))
        val position = ConstructionPlacement.snap(order, building.anchor)
        val cells = try { BuildingTerrain.footprint(input.map, position, building.placementFootprint, building.anchor) }
            catch (_: BuildingInitializationException) { emptySet() }
        val view = frame.view
        if (view != null && cells.any { !view.contains(it.first, it.second) }) return BuildingWorkChange(this, ledger, upgrades)
        val mobile = definition.building == null
        if (mobile && view != null && !canSeeMobilePlacement(position, definition, input, view))
            return BuildingWorkChange(this, ledger, upgrades)
        val poolAtCenter = input.map.isResourcePool(MapBounds.cell(position.x, input.map.tileWidth, input.map.widthTiles),
            MapBounds.cell(position.y, input.map.tileHeight, input.map.heightTiles))
        val outsidePlayable = !PlayableZoneRuntime.isPositionPlayable(position, input.map) ||
            cells.any { !PlayableZoneRuntime.isCellPlayable(it.first, it.second, input.map) }
        val terrainBlocked = outsidePlayable || if (building.requiresResourcePool) !poolAtCenter else
            cells.any { input.map.isFoundationBlocked(it.first, it.second, definition.foundationMovementType) }
        val spIdx = frame.spatialIndex
        val mobileContact = if (!mobile) false else if (spIdx != null) {
            var maxOtherR = 0.0
            for (def in input.unitDefinitions.values) {
                if (def.radius > maxOtherR) maxOtherR = def.radius
            }
            val queryR = maxOf(16.0, definition.radius + maxOtherR + 4.0)
            var hit = false
            spIdx.forEachInAllLayersCenterBoxUnordered(position, queryR) { other ->
                if (!hit && other !== worker && other.alive && other.carriedBy == null && other.attachment == null &&
                    ConstructionPlacement.mobileOverlaps(
                        position, definition.radius, other.position, other.definition.radius, other.definition.building != null,
                    )
                ) {
                    hit = true
                }
            }
            hit
        } else {
            frame.units.values.any { other ->
                other !== worker && other.alive && other.carriedBy == null && other.attachment == null && ConstructionPlacement.mobileOverlaps(
                    position, definition.radius, other.position, other.definition.radius, other.definition.building != null)
            }
        }
        val bldTerrain = frame.buildingTerrain
        val buildingPlacementBlocked = if (bldTerrain != null) {
            cells.any { (c, r) -> bldTerrain.isPlacementCellOccupied(c, r) }
        } else {
            frame.units.values.any { other ->
                other.alive && other.definition.building?.let { profile ->
                    BuildingTerrain.footprint(input.map, other.position, profile.placementFootprint,
                        profile.anchor, clipToMap = true).any { it in cells }
                } == true
            }
        }
        val blocked = cells.isEmpty() || !ConstructionPlacement.contains(input.map.widthTiles, input.map.heightTiles,
            input.map.tileWidth, input.map.tileHeight, position, definition.radius) ||
            terrainBlocked || mobileContact || buildingPlacementBlocked
        val reused = if (blocked && !mobile) {
            val maxReuseDist = definition.radius * 2.0
            val maxReuseSq = maxReuseDist * maxReuseDist
            if (spIdx != null) {
                var earliestMatch: MutableUnit? = null
                spIdx.forEachInAllLayersCenterBoxUnordered(position, maxReuseDist + 4.0) { other ->
                    if (other.alive && other.definition.building != null &&
                        other.ownerPlayerId == worker.ownerPlayerId && other.typeId == definition.id &&
                        ScreenPlane.distanceSquared(position, other.position) < maxReuseSq
                    ) {
                        val prev = earliestMatch
                        if (prev == null || other.updateKey < prev.updateKey) {
                            earliestMatch = other
                        }
                    }
                }
                earliestMatch
            } else {
                frame.units.values.firstOrNull { other ->
                    other.alive && other.definition.building != null &&
                        other.ownerPlayerId == worker.ownerPlayerId && other.typeId == definition.id &&
                        ScreenPlane.distanceSquared(position, other.position) < maxReuseSq
                }
            }
        } else null
        if (blocked && reused == null) return unavailable(worker, ledger, upgrades)
        val taskBpId = task.blueprintId
        if (reused == null && !mobile && taskBpId == null && frame.foundationOverlapsMobile(position, building, cells)) {
            return unavailable(worker, ledger, upgrades)
        }
        if (reused == null && !mobile && taskBpId != null) {
            val check = frame.touchdownBlockerCheck
            if (check != null) {
                when (check(worker, taskBpId, position, definition, cells, frame.step.stepIndex)) {
                    BlueprintWorkScheduler.TouchdownClearanceResult.CLEAR -> Unit
                    BlueprintWorkScheduler.TouchdownClearanceResult.RETRY_WAIT ->
                        return BuildingWorkChange(this, ledger, upgrades)
                    BlueprintWorkScheduler.TouchdownClearanceResult.TIMED_OUT_BLOCKED ->
                        return unavailable(worker, ledger, upgrades).copy(timedOutBlueprintId = taskBpId)
                }
            }
        }
        var paid = ledger
        var next = this
        var registered = upgrades
        var created: MutableUnit? = null
        val target = reused ?: run {
            val paidCredits = worker.definition.buildOptions[definition.id]?.creditPrice() ?: checkNotNull(definition.siteConstruction).price
            val charged = ledger.charge(worker.ownerPlayerId, paidCredits)
            if (charged == null) {
                worker.constructionRetryTime = clock
                if (worker.constructionElapsed >= 1000f) {
                    worker.taskQueue = worker.taskQueue.pop()
                    worker.constructionElapsed = 0f
                    worker.resetTouchdownYieldWait()
                }
                return BuildingWorkChange(this, ledger, upgrades,
                    events = listOf(Event("construction-insufficient-funds", worker.unitId)))
            }
            val birth = frame.access.construct(worker.ownerPlayerId, definition.id, position, nonce, charged)
            val unit = birth.unit
            paid = birth.ledger
            registered = birth.upgrades
            next = recordBirth(worker.ownerPlayerId, nonce)
            val option = worker.definition.buildOptions[definition.id]
            if (option?.price != null || !option?.reward.isNullOrEmpty()) {
                val receipt = SitePayment(worker.ownerPlayerId, worker.unitId, worker.typeId, paidCredits)
                next = next.withPayments(payments + (unit.unitId to receipt))
            }
            created = unit
            unit
        }
        worker.constructionRetryTime = -9999
        worker.resetTouchdownYieldWait()
        worker.taskQueue = worker.taskQueue.replaceHead(UnitTask(UnitTaskKind.CONSTRUCT, task.actionId,
            targetUnitId = target.unitId, atStep = task.atStep))
        return BuildingWorkChange(next, paid, registered, created,
            if (created == null) emptyList() else listOf(Event("construction-created", target.unitId)))
    }

    private fun reclaim(worker: MutableUnit, frame: BuildingWorkFrame, wasWorking: Boolean,
                        ledger: ProductionLedger, upgrades: OrdinaryUpgrades?): BuildingWorkChange {
        val target = frame.units[checkNotNull(worker.tasks.firstOrNull()).targetUnitId]
        if (target == null || !target.alive ||
            validateMaintenance(worker, target, frame.input, frame.view, reclaim = true, units = frame.units,slots = frame.slots) != null) {
            worker.taskQueue = worker.taskQueue.pop()
            worker.constructionElapsed = 0f
            worker.cancelRoute()
            return BuildingWorkChange(this, ledger, upgrades)
        }
        val preparation = prepareTarget(worker, target, wasWorking, frame)
        if (!preparation.ready) return BuildingWorkChange(this, ledger, upgrades, events = preparation.events)
        if (worker.constructionElapsed < 100f &&
            (target.constructionProgress < .5f || target.constructionProgress >= .5f &&
                checkNotNull(target.health).toFloat() / checkNotNull(target.effectiveStats?.maxHp ?: target.definition.maximumHealth).toFloat() < .5f))
            return BuildingWorkChange(this, ledger, upgrades)
        val finished = if (!isReady(target)) {
            target.constructionProgress = maxOf(0f, target.constructionProgress - .001f * 5.1f * frame.step.delta.toFloat())
            target.constructionProgress <= 0f
        } else {
            val current = checkNotNull(target.health)
            val rate = reclaimRate(worker) * (target.definition.rules?.balances?.rate ?: 1.0)
            target.health = if (worker.definition.authoredMaintenance != null)
                maxOf(0.0, current - rate * frame.step.delta)
            else maxOf(0f, current.toFloat() - rate.toFloat() * frame.step.delta.toFloat()).toDouble()
            frame.billing?.scriptEdges?.health(frame.billing, target, current, worker)
            checkNotNull(target.health) <= 0.0
        }
        if (!finished) return BuildingWorkChange(this, ledger, upgrades)
        val terminalPrice = target.definition.reclaimPrice?.toDouble() ?: run {
            val price = if (unitMaintenance(worker)) target.definition.build?.price ?: target.definition.construction?.price ?:
                checkNotNull(frame.input.maintenanceContract).basePrices.getValue(target.typeId)
                else checkNotNull(frame.input.maintenanceContract).basePrices.getValue(target.typeId)
            price.toDouble() * .8f.toDouble()
        }
        val multiplier = worker.definition.rules?.balances?.multiplier ?: 1.0
        var paid = ledger.creditReclaim(worker.ownerPlayerId, terminalPrice * multiplier)
        if (target.definition.nuclearSilo != null) paid = NuclearOrdnance.discard(target, paid)
        val discarded = if (target.definition.production == null) upgrades?.discard(target, paid) else null
        paid = discarded?.ledger ?: paid
        if (paid.isActive(target.unitId)) paid = paid.destroyFactory(target.unitId)
        target.health = 0.0
        target.reclaimed = true
        target.factoryExitPhasing = false
        target.attackCommand = null
        target.taskQueue = UnitTaskQueue()
        target.cancelRoute(clearRequested = true)
        target.constructionWorking = false
        target.clearWeaponTargets()
        val range = worker.definition.rules?.balances?.nextRange ?: 0.0
        val similar = target.definition.rules?.balances?.similarTags.orEmpty()
        val next = if (range > 0 && worker.tasks.size == 1) frame.units.values.asSequence().filter { other ->
            other !== target && matchesTags(other,similar,frame.slots) && ScreenPlane.distanceSquared(target.position,other.position) <= range * range &&
                validateMaintenance(worker,other,frame.input,frame.view,true,frame.units,frame.slots) == null
        }.minWithOrNull(compareBy({ ScreenPlane.distanceSquared(target.position,it.position) }, { it.unitId })) else null
        if (next != null) {
            worker.taskQueue = worker.taskQueue.replaceHead(checkNotNull(worker.headTask).copy(targetUnitId=next.unitId))
            worker.constructionElapsed = 0f
        } else if (!unitMaintenance(worker)) {
            worker.taskQueue = worker.taskQueue.pop()
            worker.constructionElapsed = 0f
        }
        worker.constructionWorking = false
        worker.cancelRoute()
        return BuildingWorkChange(this, paid, discarded?.upgrades ?: upgrades,
            events = discarded?.events.orEmpty() + listOf(Event("building-reclaimed", target.unitId),
                Event("maintenance-completed", worker.unitId)), reclaimedUnitId = target.unitId)
    }

    /** Returns the site construction price refundable if [target] is cancelled while under construction. */
    fun siteCancellationRefund(target: MutableUnit, input: Scenario): Long {
        if (!target.alive || target.reclaimed || target.carriedBy != null || target.attachment != null) return 0L
        if (target.definition.building == null || isReady(target)) return 0L
        return payments[target.unitId]?.credits ?: target.definition.siteConstruction?.price
            ?: target.definition.construction?.price
            ?: target.definition.build?.price
            ?: input.maintenanceContract?.basePrices?.get(target.typeId)
            ?: 0L
    }

    /** Cancels an own under-construction building immediately, refunding its site construction price and releasing any active worker targeting it. */
    fun cancelSite(target: MutableUnit, units: Map<String, MutableUnit>, input: Scenario,
                   ledger: ProductionLedger?, upgrades: OrdinaryUpgrades?): SiteCancellationChange? {
        if (!target.alive || target.reclaimed || target.carriedBy != null || target.attachment != null) return null
        if (target.definition.building == null || isReady(target)) return null
        val refundPrice = siteCancellationRefund(target, input)
        // Compute and validate ledger/upgrade updates BEFORE mutating any unit state so failures leave state untouched.
        var paid = ledger
        if (paid != null) {
            if (refundPrice > 0L) {
                paid = try {
                    paid.refund(target.ownerPlayerId, refundPrice)
                } catch (_: ArithmeticException) {
                    return null
                }
            }
        }
        val discarded = if (paid != null && target.definition.production == null) {
            try {
                upgrades?.discard(target, paid)
            } catch (_: ArithmeticException) {
                return null
            }
        } else null
        paid = discarded?.ledger ?: paid
        if (paid != null && paid.isActive(target.unitId)) {
            paid = try {
                paid.destroyFactory(target.unitId)
            } catch (_: ArithmeticException) {
                return null
            }
        }
        if (paid != null && target.definition.nuclearSilo != null) {
            paid = try {
                NuclearOrdnance.discard(target, paid)
            } catch (_: ArithmeticException) {
                return null
            }
        }
        target.health = 0.0
        target.reclaimed = true
        target.factoryExitPhasing = false
        target.attackCommand = null
        target.taskQueue = UnitTaskQueue()
        target.cancelRoute(clearRequested = true)
        target.constructionWorking = false
        target.clearWeaponTargets()
        for (other in units.values) {
            if (!other.alive || other === target) continue
            val head = other.tasks.firstOrNull()
            val hadTarget = other.tasks.any {
                (it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM) && it.targetUnitId == target.unitId
            }
            if (!hadTarget) continue
            val remaining = other.tasks.filterNot {
                (it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM) && it.targetUnitId == target.unitId
            }
            var rebuilt = UnitTaskQueue()
            for (t in remaining) rebuilt = rebuilt.append(t)
            other.taskQueue = rebuilt
            if (head != null && (head.kind == UnitTaskKind.CONSTRUCT || head.kind == UnitTaskKind.RECLAIM) &&
                head.targetUnitId == target.unitId) {
                other.constructionElapsed = 0f
                other.constructionWorking = false
                other.cancelRoute()
            }
        }
        return SiteCancellationChange(
            ledger = paid,
            upgrades = discarded?.upgrades ?: upgrades,
            events = discarded?.events.orEmpty() + listOf(Event("construction-cancelled", target.unitId)),
            cancelledUnitId = target.unitId,
        )
    }

    private fun unavailable(worker: MutableUnit, ledger: ProductionLedger, upgrades: OrdinaryUpgrades?): BuildingWorkChange {
        worker.taskQueue = worker.taskQueue.pop()
        worker.constructionElapsed = 0f
        worker.resetTouchdownYieldWait()
        return BuildingWorkChange(this, ledger, upgrades, events = listOf(Event("construction-unavailable", worker.unitId)))
    }

    fun request(action: BuildAction, worker: MutableUnit, input: Scenario): SimulationError? {
        if (worker.definition.builder == null) return SimulationError("cannot-build", "Unit cannot construct buildings")
        if (!input.nukesEnabled && input.unitDefinitions[action.buildingTypeId]?.let { it.nuclearSilo != null || it.rules?.construction?.noNuke == true } == true)
            return SimulationError("nukes-disabled", "Nuclear construction is disabled for this game")
        val target = input.unitDefinitions[action.buildingTypeId]
        if (target == null || !worker.definition.canConstruct(target))
            return SimulationError("unsupported-construction-type", "Unit cannot construct this type")
        if (!MapBounds.contains(input.map.widthTiles.toDouble() * input.map.tileWidth,
                input.map.heightTiles.toDouble() * input.map.tileHeight, action.target, 0.0))
            return SimulationError("invalid-target", "Target must be within the map")
        val building = target.building ?: BuildingProfile(com.rustedwarfare.reforge.core.content.BuildingFootprint(0, 0, 0, 0))
        val snapped = ConstructionPlacement.snap(action.target, building.anchor)
        val placementCells = try { BuildingTerrain.footprint(input.map, snapped, building.placementFootprint, building.anchor) }
            catch (_: BuildingInitializationException) { emptySet() }
        if (!PlayableZoneRuntime.isPositionPlayable(action.target, input.map) ||
            !PlayableZoneRuntime.isPositionPlayable(snapped, input.map) ||
            placementCells.any { !PlayableZoneRuntime.isCellPlayable(it.first, it.second, input.map) }
        ) {
            return SimulationError("target-outside-playable-zone", "Target is outside the playable zone")
        }
        if (action.buildingNonce in nonces[worker.ownerPlayerId].orEmpty())
            return SimulationError("duplicate-building-nonce", "Building nonce has already been used")
        if (!action.append || worker.tasks.isEmpty()) {
            worker.attackCommand = null
            worker.cancelRoute()
            worker.constructionElapsed = 0f
            worker.constructionWorking = false
        }
        worker.taskQueue = (if (action.append) worker.taskQueue else UnitTaskQueue()).append(UnitTask(UnitTaskKind.BUILD,
            action.actionId, action.target, atStep = action.atStep, buildingTypeId = action.buildingTypeId,
            buildingNonce = action.buildingNonce))
        return null
    }
}

/** Direct orders have no blueprint yield phase. Check the actual collision tiles, including the worker. */
private fun BuildingWorkFrame.foundationOverlapsMobile(
    position: Position,
    building: BuildingProfile,
    placementCells: Set<Pair<Int, Int>>,
): Boolean {
    val map = input.map
    val cells = if (building.footprint == building.placementFootprint) placementCells else try {
        BuildingTerrain.footprint(map, position, building.footprint, building.anchor)
    } catch (_: BuildingInitializationException) {
        return true
    }
    val tw = map.tileWidth.toDouble()
    val th = map.tileHeight.toDouble()
    val mapScale = maxOf(map.widthTiles * tw, map.heightTiles * th)
    val leftEdge = cells.minOf { it.first } * tw
    val rightEdge = (cells.maxOf { it.first } + 1) * tw
    val topEdge = cells.minOf { it.second } * th
    val bottomEdge = (cells.maxOf { it.second } + 1) * th
    for (unit in units.values) {
        if (!unit.alive || unit.carriedBy != null || unit.attachment != null || unit.definition.building != null) continue
        val reach = unit.definition.movementCollision.boundingRadius
        val at = unit.position
        if (at.x + reach < leftEdge || at.x - reach > rightEdge ||
            at.y + reach < topEdge || at.y - reach > bottomEdge) continue
        val hull = UnitLocomotion.terrainHull(unit, map) ?: continue
        // Match the per-tile tolerance used by UnitContact.poseFits for circles and capsules.
        val scale = if (hull is MovementCollisionShape.Rectangle) mapScale else 0.0
        for ((col, row) in cells) {
            val left = col * tw
            val top = row * th
            if (CapsuleGeometry.overlapsAxisAlignedRect(
                    hull, at, unit.heading, left, left + tw, top, top + th, scale,
                )) return true
        }
    }
    return false
}
