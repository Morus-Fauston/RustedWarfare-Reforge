package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
import com.rustedwarfare.reforge.core.content.MechKind
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Per-unit single-tick advancement and vertical/pose post-work collaborator owned by
 * [SimulationStepRunner].
 */
internal class SimulationUnitStepAdvance(private val context: SimulationContext) {
    private var activePoseUnit: MutableUnit? = null
    private var activePoseScenario: Scenario? = null

    private val sharedAcceptsHeight: (Double) -> Boolean = { height ->
        val u = checkNotNull(activePoseUnit)
        val sc = checkNotNull(activePoseScenario)
        val allowed = UnitContact.canChangeHeight(u, height, context.spatialIndex, sc.map, context.buildingTerrain)
        if (!allowed) {
            val blocked = Event("movement-blocked", u.unitId)
            if (blocked !in context.pendingEvents) context.pendingEvents += blocked
        }
        allowed
    }

    private val sharedAcceptsSurfacingOrHeight: (Double) -> Boolean = { height ->
        val u = checkNotNull(activePoseUnit)
        val sc = checkNotNull(activePoseScenario)
        val allowed = BuoyantDepenetration.canSurfaceAndDepenetrate(
            u, height, context.units, context.spatialIndex, sc.map, context.buildingTerrain,
        )
        if (!allowed) {
            val blocked = Event("movement-blocked", u.unitId)
            if (blocked !in context.pendingEvents) context.pendingEvents += blocked
        }
        allowed
    }

    private fun heldByShot(unit: MutableUnit, step: Long): Boolean {
        val overlay = context.currentStepState.slots.overlay(unit) ?: return false
        val hold = overlay.patches["weapon:hold"] ?: return false
        if (step < hold.untilStep && overlay.traits?.stunImmune != true) return true
        overlay.patch("weapon:hold", null)
        return false
    }

    internal fun resetTransientPoseRefs() {
        activePoseUnit = null
        activePoseScenario = null
    }

    internal fun advanceSingleUnitInStep(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        candidate: CandidateStep,
        passageWaiting: Set<String>,
        seaDepartureWaiting: Set<String>,
        hasMultipleAliveOwners: Boolean,
        buildingChangedForPhasing: Boolean,
        loopTimers: LongArray?,
    ) {
        if (PlayableZoneRuntime.isUnitDormant(unit, context.units, currentScenario.map)) {
            return
        }
        val posAtStepStart = unit.position
        val attachment = unit.attachment
        if (attachment != null) {
            advanceAttachedChildUnit(unit, attachment, currentScenario, step, hasMultipleAliveOwners)
            return
        }
        if (unit.deathPending) {
            unit.deathPending = false
            context.combat.processDeath(unit)
        }
        if (!unit.alive) {
            advanceCorpseUnit(unit, currentScenario, step)
            return
        }
        if (unit.carriedBy != null) {
            unit.factoryExitPhasing = false
            return
        }
        unit.headTask?.let { task ->
            task.remainingModTime?.let { left ->
                if (left > step.delta) unit.taskQueue = unit.taskQueue.replaceHead(task.copy(remainingModTime = left - step.delta))
                else {
                    unit.taskQueue = unit.taskQueue.pop()
                    unit.attackCommand = null
                    unit.cancelRoute(clearRequested = true)
                    context.currentStepState.movePlanning.cancel(unit.unitId)
                    context.currentStepState.pendingFlowStart.remove(unit.unitId)
                }
            }
        }
        val mvTypeForPhasing = UnitLocomotion.movement(unit).type
        if (unit.factoryExitPhasing && (buildingChangedForPhasing || unit.reclaimed ||
                unit.definition.building != null ||
                mvTypeForPhasing == MovementType.NONE || mvTypeForPhasing == MovementType.AIR ||
                unit.spiderBlink != null ||
                CustomUnitActions.movementLocked(unit, context.matchRules.unitActionHead(unit)) ||
                (unit.producerId != null && context.units[unit.producerId]?.alive != true))
        ) {
            BuildingOverlapEscape.refreshFactoryExitPhasing(
                currentScenario.map, context.currentStepState.buildingTerrain, context.units, unit, context.spatialIndex,
            )
        }
        val hBeforeFall = unit.height
        UnitAttachments.advanceOpeningFall(unit, step.delta.toFloat())
        if (unit.height != hBeforeFall) context.spatialIndex.relocate(unit)
        if (unit.definition.energy?.dieOnZero == true && !unit.exhibitionKeepAlive && BuildingWork.isReady(unit)) {
            WeaponEnergy.advance(unit, step.delta)
            if (unit.energy <= 0f) {
                unit.health = 0.0
                context.combat.processDeath(unit)
                return
            }
        }
        val overlay = context.currentStepState.slots.overlay(unit)
        val limits = overlay?.stats
        val shieldBefore = unit.shield
        UnitShield.advance(unit, step.delta.toFloat())
        if (limits?.maxShield != null || limits?.extra?.containsKey("shieldregen") == true) {
            val cap = limits.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f
            val regen = limits.extra["shieldregen"]?.toFloat() ?: unit.definition.shield?.regeneration ?: 0f
            unit.shield = (shieldBefore + regen * step.delta.toFloat()).coerceIn(0f,cap)
        }
        if (overlay?.invulnerable == true && unit.shield < shieldBefore) unit.shield = shieldBefore
        limits?.maxHp?.let { unit.health = unit.health?.coerceAtMost(it) }
        val hBeforeBunker = unit.height
        Bunker.advanceHeight(unit, step.delta)
        if (unit.height != hBeforeBunker) context.spatialIndex.relocate(unit)
        if (unit.combat == null) MechBody.advance(unit, step.delta)
        val previousRequest = unit.beginMovementStep()
        val headKind = unit.headTask?.kind
        val constructionActivity = (unit.definition.builder != null || unit.definition.maintenance != null) &&
            (headKind == UnitTaskKind.BUILD || headKind == UnitTaskKind.CONSTRUCT || headKind == UnitTaskKind.RECLAIM)
        if (unit.birthRemaining > 0f) {
            unit.birthRemaining = maxOf(0f, unit.birthRemaining - 1f)
            if (unit.birthRemaining == 0f) {
                context.spatialIndex.lastRelaxDelta = Double.NaN
                if (headKind == UnitTaskKind.PATROL || headKind == UnitTaskKind.GUARD || headKind == UnitTaskKind.UNLOAD ||
                    headKind == UnitTaskKind.BUILD || headKind == UnitTaskKind.CONSTRUCT || headKind == UnitTaskKind.RECLAIM
                ) unit.cancelRoute()
                else context.commands.resumeProductionRoute(unit, currentScenario.map, step.stepIndex)
            }
        }
        advanceTransportLoadingForUnit(unit, currentScenario, step, loopTimers)
        if (unit.carriedBy != null) {
            unit.factoryExitPhasing = false
            return
        }
        unit.snapshotDispatchWindow()
        if ((unit.definition.builder != null || unit.definition.maintenance != null) && BuildingWork.isReady(unit)) {
            val planT0 = if (loopTimers != null && constructionActivity) System.nanoTime() else 0L
            ModBuildOrders.advance(context, currentScenario, unit, step)
            if (planT0 != 0L && loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
        }
        if (unit.definition.maintenance != null || unit.definition.authoredMaintenance != null || unit.definition.builder != null) {
            context.buildingWork.advanceAutomatic(unit, currentScenario, step.delta,context.currentStepState.slots) {
                checkNotNull(context.missileTargets).repairCandidates(
                    unit.position.x.toFloat(),
                    unit.position.y.toFloat(),
                    BuildingWork.automaticRange(unit,currentScenario),
                    context.units,
                )
            }
        }
        val factoryWork = unit.definition.production != null
        val factoryActionAtHead = factoryWork && context.matchRules.unitActionHead(unit) != null
        if (factoryWork && !factoryActionAtHead && BuildingWork.isReady(unit)) {
            if (checkNotNull(context.productionLedger).upgradeAtHead(unit.unitId)) context.matchRules.advanceUpgrade(unit)
            else context.matchRules.advanceProduction(unit, currentScenario)
            if (unit.autoUpgradeChain.isNotEmpty()) context.matchRules.advanceAutoUpgradeChain(unit)
        }
        val economicBuilding = unit.definition.income != null && unit.definition.construction != null
        if (economicBuilding && BuildingWork.isReady(unit)) {
            context.matchRules.advanceUpgrade(unit)
            if (unit.autoUpgradeChain.isNotEmpty()) context.matchRules.advanceAutoUpgradeChain(unit)
        }
        if (unit.definition.income != null && BuildingWork.isReady(unit)) {
            context.matchRules.advanceIncome(unit, step.delta.toFloat())
        }
        if (!constructionActivity) {
            context.tacticalTasks.advanceTacticalTasks(unit, currentScenario, step, candidate, previousRequest, loopTimers)
        }
        val fourLegged = unit.definition.mech?.kind == MechKind.FOUR_LEGGED
        context.commands.advanceUnitQueuedMoveHandoff(unit, currentScenario, step, candidate, loopTimers)
        val trackAvoid = loopTimers != null && unit.definition.movement.type != MovementType.NONE &&
            (unit.moveTarget != null || unit.speed != 0.0 || unit.angularVelocity != 0.0 ||
                unit.definition.movement.type == MovementType.AIR || unit.definition.movement.hover != null ||
                unit.definition.groundHeight != null || unit.definition.amphibiousJet != null ||
                unit.transportState != null)
        val holdShowcasePose = context.currentStepState.orderHolds(unit, currentScenario) || heldByShot(unit, step.stepIndex) || unit.exhibitionPedestal || unit.immortalTarget || unit.exhibitionHoldPosition
        if (fourLegged && !holdShowcasePose) {
            val avoidT0 = if (trackAvoid) System.nanoTime() else 0L
            context.movementPlanning.updateUnit(
                unit,
                currentScenario.map,
                step.delta,
                step.stepIndex,
                candidate,
                passageWaiting = unit.unitId in passageWaiting,
                departureWaiting = unit.unitId in seaDepartureWaiting,
            )
            if (avoidT0 != 0L && loopTimers != null) loopTimers[1] += (System.nanoTime() - avoidT0).coerceAtLeast(0L)
        }
        val blinkCooldown = unit.blinkCooldownUntil
        if (BuildingWork.isReady(unit)) {
            advanceReadyCombatAndActions(unit, currentScenario, step, hasMultipleAliveOwners, factoryWork, factoryActionAtHead)
        }
        val avoidPoseT0 = if (trackAvoid) System.nanoTime() else 0L
        if (unit.definition.blink != null && unit.blinkCooldownUntil > blinkCooldown) {
            if (unit.factoryExitPhasing) {
                BuildingOverlapEscape.refreshFactoryExitPhasing(
                    currentScenario.map, context.currentStepState.buildingTerrain, context.units, unit, context.spatialIndex,
                )
            }
            context.combat.expandStepOwnerBounds(unit.ownerPlayerId, unit.position)
            context.commands.resumeProductionRoute(unit, currentScenario.map, step.stepIndex)
        } else if (!fourLegged && !holdShowcasePose && !heldByShot(unit, step.stepIndex)) {
            val airIntermediateTarget = PlayableZoneRuntime.advanceAirCorridorWaypoint(unit, currentScenario.map)
            if (airIntermediateTarget != null) {
                val savedNavTarget = unit.moveTarget
                val savedTasks = unit.taskQueue
                unit.updateNavigation { it.copy(moveTarget = airIntermediateTarget) }
                context.movementPlanning.updateUnit(
                    unit,
                    currentScenario.map,
                    step.delta,
                    step.stepIndex,
                    candidate,
                    passageWaiting = unit.unitId in passageWaiting,
                    departureWaiting = unit.unitId in seaDepartureWaiting,
                )
                if (savedNavTarget != null && unit.pathPoints.size > 1) {
                    unit.updateNavigation { it.copy(moveTarget = savedNavTarget) }
                    if (unit.taskQueue !== savedTasks && unit.taskQueue.size < savedTasks.size) {
                        unit.taskQueue = savedTasks
                    }
                }
            } else {
                context.movementPlanning.updateUnit(
                    unit,
                    currentScenario.map,
                    step.delta,
                    step.stepIndex,
                    candidate,
                    passageWaiting = unit.unitId in passageWaiting,
                    departureWaiting = unit.unitId in seaDepartureWaiting,
                )
            }
        }
        advanceUnitPosesAndPostWork(unit, currentScenario, step, economicBuilding, factoryWork, avoidPoseT0, loopTimers)
        FormationHoldCoordinator.stepHoldReturn(context, unit, currentScenario, step, candidate.state)
        if (unit.alive && unit.carriedBy == null && unit.attachment == null && unit.definition.building == null) {
            PlayableZoneRuntime.enforceHardBoundary(unit, currentScenario.map, posAtStepStart, context.spatialIndex)
        }
    }

    private inline fun measureCombat(block: () -> Unit) {
        val prof = context.hotspotCollector
        if (prof == null) block() else prof.measure(SimHotspotStage.SIM_COMBAT, block)
    }

    private fun advanceAttachedChildUnit(
        unit: MutableUnit,
        attachment: AttachmentBinding,
        currentScenario: Scenario,
        step: Step,
        hasMultipleAliveOwners: Boolean,
    ) {
        if (!unit.alive) return
        val parent = context.units[attachment.parentId]?.takeIf { it.alive && it.carriedBy == null && !it.reclaimed } ?: return
        if (parent.deathPending && attachment.slot.number in parent.attachmentOffsets) return
        UnitAttachments.synchronize(parent, unit, attachment.slot, currentScenario.map, context.currentStepState)
        context.spatialIndex.relocate(unit)
        if (BuildingWork.isReady(unit)) {
            measureCombat {
                context.combat.updatePointDefense(unit, step.delta)
                context.combat.updateProjectileInterception(unit, currentScenario)
            }
        }
        if (attachment.slot.policy == null)
            UnitAttachments.advance(context.currentStepState, currentScenario, parent, unit, step.delta.toFloat())
        if (BuildingWork.isReady(unit)) {
            AttachmentBlink.finishSlot(context.currentStepState, step, parent, unit)
            if (unit.definition.attachmentModule?.interception != null) {
                measureCombat { AttachmentInterceptor.advance(context.currentStepState, unit, step.delta.toFloat()) }
            }
            context.matchRules.advanceIncome(unit, step.delta.toFloat())
            UnitAttachments.advanceAutomatic(context.currentStepState, currentScenario, parent, unit, step.delta.toFloat())
            val policy = attachment.slot.policy
            measureCombat {
                val preferredTarget = if (policy != null && !policy.prioritize && !policy.only && !policy.always) null else
                    context.units[parent.attackCommand?.targetUnitId ?: parent.tacticalCombatTargetId ?: parent.primaryCombatTargetId]
                context.combat.updateWeapon(unit, step.delta, preferredTarget, hasAnyHostileOnMap = hasMultipleAliveOwners)
                context.combat.advanceWeaponCooldown(unit, step.delta)
            }
            context.combat.regenerateHealth(unit, step.delta.toFloat())
        }
    }

    private fun advanceCorpseUnit(unit: MutableUnit, currentScenario: Scenario, step: Step) {
        unit.factoryExitPhasing = false
        AmphibiousJetMotion.advanceCorpse(unit, currentScenario.map, step.delta)
        WaterBody.advanceCorpse(unit, currentScenario.map, step.delta)
        HoverMotion.advanceCorpse(unit, currentScenario.map, step.delta)
        Transport.advanceCorpse(unit, currentScenario.map, step.delta)
        val corpseCargo = unit.transportState?.passengerIds
        NautilusMotion.advanceCorpse(unit, context.units, currentScenario.map, step.delta)
        if (corpseCargo != null && unit.transportState?.passengerIds.isNullOrEmpty()) {
            for (cid in corpseCargo) {
                context.units[cid]?.let { passenger ->
                    context.spatialIndex.relocate(passenger)
                    context.combat.expandStepOwnerBounds(passenger.ownerPlayerId, passenger.position)
                }
            }
        }
        AaBeamGunship.advanceCorpse(unit, currentScenario.map, step.delta)
    }

    private fun advanceTransportLoadingForUnit(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        loopTimers: LongArray?,
    ) {
        val loading = Transport.advanceLoading(unit, context.units)
        loading?.event?.let { context.pendingEvents += it }
        loading?.boardedUnitId?.let { id ->
            context.commands.cancelBoardedMove(id)
            UnitAttachments.boarded(context.currentStepState, id, currentScenario)
        }
        val target = loading?.approach ?: return
        unit.requestMovement(target)
        val endpoint = unit.moveTarget
        if (endpoint != null && ScreenPlane.distanceSquared(endpoint, target) < 441.0 && unit.pathPoints.isNotEmpty()) return
        val planT0 = if (loopTimers != null) System.nanoTime() else 0L
        val loadTask = unit.tasks.first()
        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = currentScenario.map,
            actionId = loadTask.actionId,
            atStep = loadTask.atStep,
            target = target,
            reason = PathSearchReason.USER_MOVE,
            executionStep = step.stepIndex,
            targetRange = 21.0,
            isRepair = false,
        )
        if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
        when (res) {
            TacticalRouteResolution.Pending -> Unit
            is TacticalRouteResolution.Unreachable -> unit.cancelRoute()
            is TacticalRouteResolution.Ready -> {
                val loadEnd = res.points.last()
                val loadContract = loadTask.motionContract ?: MotionContract.rangeApproach(
                    center = target,
                    range = 21.0,
                    tracksRouteStall = false,
                    enableLocalAvoidance = false,
                    isBoardingApproach = true,
                )
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = loadEnd,
                        originMoveId = loadTask.actionId,
                        originAtStep = loadTask.atStep,
                        contract = loadContract,
                    )
                }
                unit.adoptRoute(
                    res.points,
                    loadEnd,
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
        }
    }

    private fun advanceReadyCombatAndActions(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        hasMultipleAliveOwners: Boolean,
        factoryWork: Boolean,
        factoryActionAtHead: Boolean,
    ) {
        val actionForm = unit.definition
        val actionLayerBefore = UnitContact.layer(unit)
        val actionHeightBefore = unit.height
        measureCombat {
            context.combat.updateWeapon(unit, step.delta, hasAnyHostileOnMap = hasMultipleAliveOwners)
        }
        if (unit.definition.nuclearSilo != null) {
            val ammo = unit.ordnance.ammo
            NuclearOrdnance.advance(unit, step.delta)?.let { work ->
                context.currentStepState.scriptEdges?.ammunition(context.currentStepState, unit, ammo)
                context.pendingEvents += Event("unit-action-completed", unit.unitId)
                if (work.action == OrdnanceAction.LAUNCH) {
                    val id = context.allocateObjectId()
                    val shot = NuclearOrdnance.projectile(unit, work, id)
                    context.combat.registerProjectile(shot)
                    context.pendingProjectileEvents += ProjectileEventObservation("born", context.combat.projectileObservation(shot))
                    context.pendingEvents += Event("projectile-fired", unit.unitId)
                    context.currentStepState.pendingSoundTriggers += SoundTriggerObservation("reforge:events/nuke-launch", shot.position, .27f)
                }
            }
        }
        measureCombat {
            context.combat.updatePointDefense(unit, step.delta)
            context.combat.updateProjectileInterception(unit, currentScenario)
        }
        if (unit.definition.energy?.dieOnZero != true && unit.definition.energy != null) {
            WeaponEnergy.advance(unit, step.delta)
        }
        if (actionForm.customActions == null) return
        val ammoBefore = unit.ordnance.ammo
        val queueBeforeAction = context.matchRules.unitActionQueue(unit)
        val actionCompleted = (!factoryWork || factoryActionAtHead) && context.matchRules.withUnitActionQueue(unit) {
            CustomUnitActions.advanceQueue(
                unit,
                currentScenario.unitDefinitions,
                step.delta,
                context.currentStepState.actionClock,
                context.currentStepState,
                currentScenario.map,
            ) { launch, target ->
                context.combat.launchScoutPayload(unit, launch.turretName, target, launch.payloadUnitTypeId)
            }
        }
        if (actionCompleted) context.currentStepState.scriptEdges?.ammunition(context.currentStepState, unit, ammoBefore)
        if (actionCompleted) context.pendingEvents += Event("unit-action-completed", unit.unitId)
        if (actionForm !== unit.definition) {
            context.currentStepState.scriptEdges?.upgraded(context.currentStepState, unit, actionForm.techLevel)
            context.spatialIndex.relocate(unit)
            if (unit.factoryExitPhasing) {
                BuildingOverlapEscape.refreshFactoryExitPhasing(
                    currentScenario.map, context.currentStepState.buildingTerrain, context.units, unit, context.spatialIndex,
                )
            }
            if (actionLayerBefore == ContactLayer.SUBMERGED && UnitContact.layer(unit) == ContactLayer.SURFACE) {
                val posBeforeDepen = unit.position
                if (!BuoyantDepenetration.depenetrateOnSurface(unit, context.units, context.spatialIndex, currentScenario.map, context.buildingTerrain)) {
                    unit.height = actionHeightBefore
                    context.spatialIndex.relocate(unit)
                    val blocked = Event("movement-blocked", unit.unitId)
                    if (blocked !in context.pendingEvents) context.pendingEvents += blocked
                } else if (unit.position != posBeforeDepen) {
                    context.combat.expandStepOwnerBounds(unit.ownerPlayerId, unit.position)
                }
            }
            context.productionLedger = CustomUnitActions.reconcilePostConversion(
                unit, actionForm, currentScenario.unitDefinitions, queueBeforeAction, actionCompleted, context.productionLedger,
            )
        }
        CustomUnitActions.constrain(unit, step.delta, context.matchRules.unitActionHead(unit))
    }

    private fun advanceUnitPosesAndPostWork(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        economicBuilding: Boolean,
        factoryWork: Boolean,
        avoidPoseT0: Long,
        loopTimers: LongArray?,
    ) {
        val prevPoseUnit = activePoseUnit
        val prevPoseScenario = activePoseScenario
        val posBeforePose = unit.position
        val heightBeforePose = unit.height
        val carriedBeforePose = unit.carriedBy
        activePoseUnit = unit
        activePoseScenario = currentScenario
        try {
            val freezeVerticalPose = unit.exhibitionPedestal || unit.immortalTarget
            val passengersBeforeUnload = unit.transportState?.passengerIds
            if (!unit.exhibitionPedestal && (!unit.immortalTarget || unit.definition.movement.type == MovementType.AIR)) {
                FlightMotion.advancePose(unit, currentScenario.map, step.delta, sharedAcceptsHeight)
            }
            if (!freezeVerticalPose) {
                NautilusMotion.advance(unit, step.delta, sharedAcceptsSurfacingOrHeight)
            }
            Transport.refreshTerrain(unit, currentScenario.map)
            if (unit.definition.effectiveWaterLandSpeed != null ||
                unit.transportState != null ||
                unit.definition.movement.type == MovementType.OVER_CLIFF_WATER ||
                unit.amphibiousState != null
            ) {
                unit.overLiquid = currentScenario.map.isLiquid(
                    MapBounds.cell(unit.position.x, currentScenario.map.tileWidth, currentScenario.map.widthTiles),
                    MapBounds.cell(unit.position.y, currentScenario.map.tileHeight, currentScenario.map.heightTiles),
                )
            }
            if (!freezeVerticalPose) {
                context.pendingEvents += Transport.advance(unit, context.units, currentScenario.map, step.delta, sharedAcceptsHeight,
                    Transport.permitsUnload(unit,context.currentStepState,currentScenario), context.currentStepState)
            }
            if (unit.definition.attachmentLayout?.generic == true) UnitAttachments.bindCargo(context.currentStepState, unit, currentScenario.map)
            if (passengersBeforeUnload != null) {
                val current = unit.transportState?.passengerIds.orEmpty()
                if (current.size < passengersBeforeUnload.size) for (id in passengersBeforeUnload) {
                    if (id in current) continue
                    val passenger = context.units[id] ?: continue
                    context.currentStepState.scriptEdges?.emit(TriggerKind.ON_UNIT_UNLOADED, context.currentStepState, passenger, unit)
                    context.currentStepState.modBus?.emit(unit,"transportUnloadedOrRemovedUnit",passenger)
                }
                relocateUnloadedPassengers(passengersBeforeUnload, current)
            }
            if (!unit.exhibitionPedestal && (unit.transportState == null || unit.definition.transport == TransportProfile.AUTHORED)) {
                HoverMotion.advancePose(unit, step.delta)
            }
            if (!freezeVerticalPose && SubmarineMotion.advance(unit, step.delta, sharedAcceptsSurfacingOrHeight, currentScenario.map)) {
                context.pendingEvents += Event("submarine-threshold-crossed", unit.unitId)
            }
            if (!freezeVerticalPose && AmphibiousJetMotion.advance(unit, currentScenario.map, step.delta, sharedAcceptsHeight)) {
                context.pendingEvents += Event("amphibious-threshold-crossed", unit.unitId)
            }
        } finally {
            activePoseUnit = prevPoseUnit
            activePoseScenario = prevPoseScenario
        }
        if (unit.position != posBeforePose || unit.height != heightBeforePose || unit.carriedBy != carriedBeforePose) {
            context.spatialIndex.relocate(unit)
        }
        if (!unit.exhibitionPedestal) {
            MechGait.advance(unit, step.delta)
            MechMotion.requireFinitePose(unit)
        }
        unit.finishMovementRequest()
        if (avoidPoseT0 != 0L && loopTimers != null) loopTimers[1] += (System.nanoTime() - avoidPoseT0).coerceAtLeast(0L)
        if (BuildingWork.isReady(unit) && !unit.exhibitionPedestal) {
            advanceReadyPostWork(unit, currentScenario, step, economicBuilding, factoryWork)
        }
    }

    private fun relocateUnloadedPassengers(
        passengersBeforeUnload: List<String>,
        remaining: List<String>,
    ) {
        if (remaining.size >= passengersBeforeUnload.size) return
        for (pid in passengersBeforeUnload) {
            if (pid in remaining) continue
            val unloaded = context.units[pid] ?: continue
            context.spatialIndex.relocate(unloaded)
            context.combat.expandStepOwnerBounds(unloaded.ownerPlayerId, unloaded.position)
            if (unloaded.nativeTransportPlacement) {
                context.currentStepState.hasVisibilityMetadataUnits = true
            }
            for (cid in unloaded.attachmentIds.values) {
                context.units[cid]?.let { child ->
                    context.spatialIndex.relocate(child)
                    context.combat.expandStepOwnerBounds(child.ownerPlayerId, child.position)
                }
            }
        }
    }

    private fun advanceReadyPostWork(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        economicBuilding: Boolean,
        factoryWork: Boolean,
    ) {
        measureCombat { context.combat.advanceWeaponCooldown(unit, step.delta) }
        if (!economicBuilding && !factoryWork && !unit.immortalTarget) {
            if (unit.definition.upgrades != null) context.matchRules.advanceUpgrade(unit)
            if (unit.autoUpgradeChain.isNotEmpty()) context.matchRules.advanceAutoUpgradeChain(unit)
        }
        val beforeAutomatic = unit.definition
        if (beforeAutomatic.customActions != null && !unit.exhibitionKeepAlive && !unit.immortalTarget) {
            val autoQueueBefore = context.matchRules.unitActionQueue(unit)
            if (context.matchRules.withUnitActionQueue(unit) {
                    CustomUnitActions.advanceAutomatic(unit, currentScenario.unitDefinitions, currentScenario.map, step.delta)
                }
            ) {
                if (beforeAutomatic !== unit.definition) {
                    context.currentStepState.scriptEdges?.upgraded(context.currentStepState, unit, beforeAutomatic.techLevel)
                    context.spatialIndex.relocate(unit)
                    if (unit.factoryExitPhasing) {
                        BuildingOverlapEscape.refreshFactoryExitPhasing(
                            currentScenario.map, context.currentStepState.buildingTerrain, context.units, unit, context.spatialIndex,
                        )
                    }
                    context.productionLedger = CustomUnitActions.reconcilePostConversion(
                        unit, beforeAutomatic, currentScenario.unitDefinitions, autoQueueBefore, false, context.productionLedger,
                    )
                }
                context.pendingEvents += Event("unit-action-automatic", unit.unitId)
            }
        }
        context.combat.regenerateHealth(unit, step.delta.toFloat())
    }
}
