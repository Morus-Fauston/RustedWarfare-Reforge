package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MaintenanceProfile
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.navigation.PathSearchReason
import kotlin.math.abs
import kotlin.math.hypot
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Guard escort/alert/assist and transport unload task state-machine driver extracted from
 * [TacticalTaskDriver].
 */
internal class GuardAndUnloadTaskDriver(
    private val context: SimulationContext,
    private val driver: TacticalTaskDriver,
) {
    private fun hasGuardRepairOrBuild(unit: MutableUnit): Boolean =
        BuildingWork.isReady(unit) &&
            unit.definition.maintenance != MaintenanceProfile.SCOUT_BOT &&
            (unit.definition.builder != null || unit.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY)

    private fun guardWorkRange(unit: MutableUnit): Double {
        if (unit.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY) return 230.0
        unit.definition.builder?.let { return it.range.toDouble() }
        return 0.0
    }

    private fun canGuardAssistUnit(worker: MutableUnit, target: MutableUnit, input: Scenario): Boolean {
        if (target === worker || !target.alive || target.reclaimed || target.carriedBy != null || target.attachment != null) return false
        if (target.health == null || target.definition.maximumHealth == null) return false
        if (!context.commands.isFriendly(worker.ownerPlayerId, target.ownerPlayerId, input.players)) return false
        val unfinished = !BuildingWork.isReady(target)
        val damaged = target.health!! < (target.effectiveStats?.maxHp ?: target.definition.maximumHealth!!)
        if (!unfinished && !damaged) return false
        val builder = worker.definition.builder
        val authored = worker.definition.authoredMaintenance
        if (unfinished) {
            if (builder == null) return false
            return target.typeId in builder.buildingTypeIds || target.definition.building != null
        }
        if (authored != null) {
            return authored.canRepair(target.definition)
        }
        return builder != null
    }

    private fun findGuardAssistTarget(
        worker: MutableUnit,
        anchorPos: Position,
        preferredWard: MutableUnit?,
        searchRadius: Double,
        input: Scenario,
    ): MutableUnit? {
        if (preferredWard != null && canGuardAssistUnit(worker, preferredWard, input)) {
            return preferredWard
        }
        val searchRadiusSq = searchRadius * searchRadius
        var best: MutableUnit? = null
        var bestRank = Int.MAX_VALUE
        var bestDistSq = Double.POSITIVE_INFINITY
        context.spatialIndex.forEachInAllLayersCenterBoxUnordered(anchorPos, searchRadius) { candidate ->
            if (!canGuardAssistUnit(worker, candidate, input)) return@forEachInAllLayersCenterBoxUnordered
            if (ScreenPlane.distanceSquared(anchorPos, candidate.position) > searchRadiusSq) return@forEachInAllLayersCenterBoxUnordered
            val rank = if (!BuildingWork.isReady(candidate)) 0 else 1
            val distSq = ScreenPlane.distanceSquared(worker.position, candidate.position)
            val cur = best
            val better = if (cur == null) {
                true
            } else if (rank != bestRank) {
                rank < bestRank
            } else if (distSq != bestDistSq) {
                distSq < bestDistSq
            } else {
                candidate.unitId < cur.unitId
            }
            if (better) {
                best = candidate
                bestRank = rank
                bestDistSq = distSq
            }
        }
        return best
    }

    private fun performGuardAssistTick(worker: MutableUnit, target: MutableUnit, delta: Double) {
        val profile = worker.definition.builder
        val headingDiff = if (profile != null) {
            val independentTurn = profile.independentNanoTurnSpeed
            if (independentTurn != null) {
                val cur = worker.nanoHeading ?: worker.heading
                val desired = ScreenPlane.desired(worker.position, target.position)
                val lim = independentTurn * delta
                val diff = ScreenPlane.difference(desired, cur)
                val next = ScreenPlane.normalize(cur + diff.coerceIn(-lim, lim))
                worker.nanoHeading = next
                ScreenPlane.difference(desired, next)
            } else {
                val turretName = profile.mainNanoTurret
                val slots = worker.namedWeaponSlots
                val combat = worker.definition.combat
                if (turretName != null && slots != null && combat?.namedWeapons != null) {
                    val assembly = combat.weaponAssembly
                    val slot = assembly.byName.getValue(turretName)
                    val st = slots[slot.index]
                    st.idleHold = 70f
                    val origin = NamedWeaponRuntime.pivotSlot(worker, assembly, slot, st)
                    OrdinaryWeapon.turnTo(worker, ScreenPlane.desired(origin, target.position), delta, st, slot.profile)
                } else {
                    AcceleratedSteering.turn(worker, target.position, delta, context.steeringFaultHook)
                }
            }
        } else 0.0
        if (abs(headingDiff) >= 30.0) return

        worker.constructionWorking = true
        if (!BuildingWork.isReady(target)) {
            val site = target.definition.siteConstruction ?: return
            val techMult = when (target.definition.techLevel) {
                2 -> 0.5f
                3 -> 0.25f
                else -> 1f
            }
            val speedMult = profile?.buildSpeedMultiplier ?: 1f
            val next = minOf(1f, target.constructionProgress + site.rate * techMult * speedMult * delta.toFloat())
            if (!com.rustedwarfare.reforge.core.sim.economy.StreamedBuildPrice.advanceSite(context.currentStepState,target,next)) return
            if (BuildingWork.isReady(target)) {
                if (target.definition.building != null) {
                    context.matchRules.recordBuildingConstructedFromAssist(target.ownerPlayerId)
                }
                context.pendingEvents += Event("construction-completed", target.unitId)
            }
            return
        }
        val curHp = target.health ?: return
        val maxHp = target.effectiveStats?.maxHp ?: target.definition.maximumHealth ?: return
        if (curHp >= maxHp) return
        val rate = if (worker.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY) {
            0.2f
        } else {
            profile?.repairRate ?: 0.5f
        }
        val authored = worker.definition.authoredMaintenance != null
        val nextHp = if (authored) curHp + rate.toDouble() * delta else (curHp.toFloat() + rate * delta.toFloat()).toDouble()
        val capHp = if (authored || target.effectiveStats?.maxHp != null) maxHp else maxHp.toFloat().toDouble()
        target.health = minOf(capHp, nextHp)
        context.currentStepState.scriptEdges?.health(context.currentStepState, target, curHp, worker)
    }

    internal fun updateGuardRoute(unit: MutableUnit, input: Scenario, step: Step) {
        var task = unit.headTask ?: return
        val map = input.map
        val stepState = context.currentStepState
        val alertRadius = driver.guardAlertRadius(unit, map)
        val leashRadius = alertRadius + 160.0
        val weaponRange = driver.maxDirectWeaponRange(unit)
        val vision = context.matchRules.visionFor(unit.ownerPlayerId)

        if (task.targetUnitId != null) {
            val rawWard = context.units[task.targetUnitId]
            val effectiveWard = rawWard?.let { rw -> rw.carriedBy?.let { context.units[it]?.takeIf { c -> c.alive } } ?: rw }
            if (rawWard == null || !rawWard.alive || rawWard.reclaimed ||
                effectiveWard == null ||
                !context.commands.isFriendly(unit.ownerPlayerId, rawWard.ownerPlayerId, input.players) ||
                !context.matchRules.isVisibleTo(unit.ownerPlayerId, effectiveWard.position, effectiveWard.nativeTransportPlacement)
            ) {
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                unit.cancelRoute()
                unit.taskQueue = unit.taskQueue.pop()
                return
            }
            val wardPos = Transport.queryPosition(effectiveWard, map)
            val escortRadius = maxOf(52.0, unit.definition.radius + effectiveWard.definition.radius + 26.0)
            val distToWard = hypot(unit.position.x - wardPos.x, unit.position.y - wardPos.y)

            var returning = task.guardReturningToAnchor
            if (!returning && distToWard > alertRadius) {
                returning = true
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                task = task.copy(guardReturningToAnchor = true)
                unit.taskQueue = unit.taskQueue.replaceHead(task)
            } else if (returning && distToWard <= escortRadius + 24.0) {
                returning = false
                task = task.copy(guardReturningToAnchor = false)
                unit.taskQueue = unit.taskQueue.replaceHead(task)
            }

            if (returning) {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                driver.steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:pullback",
                    atStep = task.atStep,
                    destination = wardPos,
                    targetRange = escortRadius,
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.USER_MOVE,
                    cohortEscort = task.cohortEscort,
                )
                return
            }

            if (weaponRange > 0.0) {
                val retained = unit.tacticalCombatTargetId?.let { context.units[it] }?.takeIf {
                    driver.canUnitEngageTarget(unit, it, input, vision) && distToWard <= alertRadius
                }
                val enemy = retained ?: run {
                    val ownTeam = CombatTargetQuery.teamId(unit, input.players)
                    if (!context.combat.hasHostileOwnerBoxInRange(unit.ownerPlayerId, ownTeam, wardPos, alertRadius + 64.0, input.players)) {
                        null
                    } else {
                        val alertRadiusSq = alertRadius * alertRadius
                        var best: MutableUnit? = null
                        var bestDistSq = Double.POSITIVE_INFINITY
                        context.spatialIndex.forEachInAllLayersCenterBoxUnordered(wardPos, alertRadius) { candidate ->
                            if (!driver.canUnitEngageTarget(unit, candidate, input, vision)) return@forEachInAllLayersCenterBoxUnordered
                            val distSq = ScreenPlane.distanceSquared(wardPos, candidate.position)
                            if (distSq > alertRadiusSq) return@forEachInAllLayersCenterBoxUnordered
                            val cur = best
                            if (cur == null || distSq < bestDistSq || (distSq == bestDistSq && candidate.unitId < cur.unitId)) {
                                best = candidate
                                bestDistSq = distSq
                            }
                        }
                        best
                    }
                }
                if (enemy != null) {
                    if (unit.tacticalCombatTargetId != enemy.unitId) {
                        unit.tacticalCombatTargetId = enemy.unitId
                        unit.lastAttackPathAttemptStep = null
                    }
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
                    val stopRange = maxOf(12.0, weaponRange - 4.0)
                    if (!bomber && ScreenPlane.distanceSquared(unit.position, enemy.position) <= stopRange * stopRange) {
                        if (unit.moveTarget != null) unit.cancelRoute()
                        if (unit.definition.combat?.rotateWithBody == true) {
                            AcceleratedSteering.turn(unit, enemy.position, step.delta, context.steeringFaultHook)
                        }
                        return
                    }
                    val dest = if (bomber) FlightMotion.bomberAttackDestination(unit, enemy.position, map) else enemy.position
                    driver.steerTacticalApproach(
                        unit = unit,
                        originMoveId = "${task.actionId}:intercept",
                        atStep = task.atStep,
                        destination = dest,
                        targetRange = if (bomber || enemy.definition.building == null) 0.0 else maxOf(0.0, weaponRange - 8.0),
                        map = map,
                        executionStep = step.stepIndex,
                        reason = PathSearchReason.ATTACK_PURSUIT,
                        cohortEscort = task.cohortEscort,
                    )
                    return
                } else if (unit.tacticalCombatTargetId != null) {
                    unit.tacticalCombatTargetId = null
                    unit.lastAttackPathAttemptStep = null
                    unit.cancelRoute()
                }
            }

            if (hasGuardRepairOrBuild(unit)) {
                val workRange = guardWorkRange(unit)
                val assistScan = minOf(alertRadius, maxOf(workRange + 48.0, escortRadius + workRange))
                val assist = findGuardAssistTarget(unit, wardPos, effectiveWard, assistScan, input)
                if (assist != null) {
                    val seaBonus = if (assist.definition.production?.exitProfile == FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                    val effRange = workRange + seaBonus
                    if (ScreenPlane.distanceSquared(unit.position, assist.position) <= effRange * effRange) {
                        stepState.movePlanning.cancel(unit.unitId)
                        stepState.pendingFlowStart.remove(unit.unitId)
                        if (unit.moveTarget != null) unit.cancelRoute()
                        performGuardAssistTick(unit, assist, step.delta)
                        return
                    } else if (ScreenPlane.distanceSquared(wardPos, assist.position) <= alertRadius * alertRadius) {
                        driver.steerTacticalApproach(
                            unit = unit,
                            originMoveId = "${task.actionId}:assist",
                            atStep = task.atStep,
                            destination = assist.position,
                            targetRange = maxOf(24.0, effRange * 0.85),
                            map = map,
                            executionStep = step.stepIndex,
                            reason = PathSearchReason.CONSTRUCTION_APPROACH,
                            cohortEscort = task.cohortEscort,
                        )
                        return
                    }
                }
            }

            if (distToWard > escortRadius + 16.0) {
                driver.steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:escort",
                    atStep = task.atStep,
                    destination = wardPos,
                    targetRange = escortRadius,
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.USER_MOVE,
                    cohortEscort = task.cohortEscort,
                )
            } else {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                if (unit.moveTarget != null) unit.cancelRoute()
            }
            return
        }

        // Ground point guard (`task.target != null`)
        val anchor = checkNotNull(task.target)
        val distToAnchor = hypot(unit.position.x - anchor.x, unit.position.y - anchor.y)
        val settleRadius = 28.0
        val hysteresisResetRadius = maxOf(48.0, minOf(100.0, alertRadius * 0.4))

        var returning = task.guardReturningToAnchor
        if (!returning && distToAnchor > leashRadius) {
            returning = true
            unit.tacticalCombatTargetId = null
            unit.lastAttackPathAttemptStep = null
            task = task.copy(guardReturningToAnchor = true)
            unit.taskQueue = unit.taskQueue.replaceHead(task)
        } else if (returning && distToAnchor <= hysteresisResetRadius) {
            returning = false
            task = task.copy(guardReturningToAnchor = false)
            unit.taskQueue = unit.taskQueue.replaceHead(task)
        }

        if (returning) {
            stepState.movePlanning.cancel(unit.unitId)
            stepState.pendingFlowStart.remove(unit.unitId)
            driver.steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:leash",
                atStep = task.atStep,
                destination = anchor,
                targetRange = settleRadius * 0.5,
                map = map,
                executionStep = step.stepIndex,
                reason = PathSearchReason.USER_MOVE,
                cohortEscort = task.cohortEscort,
            )
            return
        }

        if (weaponRange > 0.0) {
            val retained = unit.tacticalCombatTargetId?.let { context.units[it] }?.takeIf {
                driver.canUnitEngageTarget(unit, it, input, vision) && distToAnchor <= leashRadius
            }
            val enemy = retained ?: run {
                val ownTeam = CombatTargetQuery.teamId(unit, input.players)
                if (!context.combat.hasHostileOwnerBoxInRange(unit.ownerPlayerId, ownTeam, anchor, alertRadius + 64.0, input.players)) {
                    null
                } else {
                    val alertRadiusSq = alertRadius * alertRadius
                    var best: MutableUnit? = null
                    var bestDistSq = Double.POSITIVE_INFINITY
                    context.spatialIndex.forEachInAllLayersCenterBoxUnordered(anchor, alertRadius) { candidate ->
                        if (!driver.canUnitEngageTarget(unit, candidate, input, vision)) return@forEachInAllLayersCenterBoxUnordered
                        if (ScreenPlane.distanceSquared(anchor, candidate.position) > alertRadiusSq) return@forEachInAllLayersCenterBoxUnordered
                        val distSq = ScreenPlane.distanceSquared(unit.position, candidate.position)
                        val cur = best
                        if (cur == null || distSq < bestDistSq || (distSq == bestDistSq && candidate.unitId < cur.unitId)) {
                            best = candidate
                            bestDistSq = distSq
                        }
                    }
                    best
                }
            }
            if (enemy != null) {
                if (unit.tacticalCombatTargetId != enemy.unitId) {
                    unit.tacticalCombatTargetId = enemy.unitId
                    unit.lastAttackPathAttemptStep = null
                }
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
                val stopRange = maxOf(12.0, weaponRange - 4.0)
                if (!bomber && ScreenPlane.distanceSquared(unit.position, enemy.position) <= stopRange * stopRange) {
                    if (unit.moveTarget != null) unit.cancelRoute()
                    if (unit.definition.combat?.rotateWithBody == true) {
                        AcceleratedSteering.turn(unit, enemy.position, step.delta, context.steeringFaultHook)
                    }
                    return
                }
                val dest = if (bomber) FlightMotion.bomberAttackDestination(unit, enemy.position, map) else enemy.position
                driver.steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:intercept",
                    atStep = task.atStep,
                    destination = dest,
                    targetRange = if (bomber || enemy.definition.building == null) 0.0 else maxOf(0.0, weaponRange - 8.0),
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.ATTACK_PURSUIT,
                    cohortEscort = task.cohortEscort,
                )
                return
            } else if (unit.tacticalCombatTargetId != null) {
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                unit.cancelRoute()
            }
        }

        if (distToAnchor > settleRadius + 8.0) {
            driver.steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:anchor",
                atStep = task.atStep,
                destination = anchor,
                targetRange = settleRadius * 0.5,
                map = map,
                executionStep = step.stepIndex,
                reason = PathSearchReason.USER_MOVE,
                cohortEscort = task.cohortEscort,
            )
            return
        }

        stepState.movePlanning.cancel(unit.unitId)
        stepState.pendingFlowStart.remove(unit.unitId)
        if (unit.moveTarget != null) unit.cancelRoute()
        if (hasGuardRepairOrBuild(unit)) {
            val workRange = guardWorkRange(unit)
            val assist = findGuardAssistTarget(unit, unit.position, null, workRange + 110.0, input)
            if (assist != null) {
                val seaBonus = if (assist.definition.production?.exitProfile == FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                val effRange = workRange + seaBonus
                if (ScreenPlane.distanceSquared(unit.position, assist.position) <= effRange * effRange) {
                    performGuardAssistTick(unit, assist, step.delta)
                }
            }
        }
    }

    internal fun advanceUnloadTask(unit: MutableUnit, input: Scenario, executionStep: Long) {
        val task = unit.headTask ?: return
        val trState = unit.transportState
        if (trState == null || trState.passengerIds.isEmpty()) {
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            unit.taskQueue = unit.taskQueue.pop()
            return
        }
        val target = task.target
        if (target != null && !trState.unloading && ScreenPlane.distanceSquared(unit.position, target) > 24.0 * 24.0) {
            val reachable = driver.steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:unload-approach",
                atStep = task.atStep,
                destination = target,
                targetRange = 16.0,
                map = input.map,
                executionStep = executionStep,
                reason = PathSearchReason.USER_MOVE,
            )
            if (!reachable) {
                unit.taskQueue = unit.taskQueue.pop()
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            }
            return
        }
        context.currentStepState.movePlanning.cancel(unit.unitId)
        if (unit.moveTarget != null) unit.cancelRoute()
        if (!trState.unloading) {
            val err = Transport.requestUnload(unit, true, input.map, Transport.permitsUnload(unit,context.currentStepState,input))
            if (err != null) {
                unit.taskQueue = unit.taskQueue.pop()
                context.pendingEvents += Event("unload-blocked", unit.unitId)
            } else {
                context.pendingEvents += Event("unload-started", unit.unitId)
            }
        }
    }
}
