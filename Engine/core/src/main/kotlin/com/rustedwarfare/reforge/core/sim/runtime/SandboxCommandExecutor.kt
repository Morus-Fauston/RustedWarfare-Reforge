package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.content.ModularSpiderUtilityForms.ANTI_NUKE_AMMO_COST
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.CenterTerrain
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Sandbox batch injection, credit-delta, unit-spawn validation, and projectile evidence
 * executor extracted from legacy CommandExecution (ENG-P024-001 / ADR-020).
 */
internal class SandboxCommandExecutor(private val context: SimulationContext) {
    fun validateSandboxSpawn(
        command: SandboxCommand.Spawn,
        generation: Long,
        sequence: Long,
        targetSubWorldId: String? = null,
    ): SimulationError? {
        val root = checkNotNull(context.rootScenario)
        val wid = targetSubWorldId ?: root.defaultWorldId
        if (root.subWorld(wid) == null) return SimulationError("unknown-sub-world", "Sandbox spawn rejected: unknown-sub-world")
        val id = UnitRegistration.sandboxId(command.ownerPlayerId, generation, sequence)
        return context.subWorldCoordinator.withMountedSubWorld(wid) {
            validateSandboxSpawn(command, id, context.currentStepState)
        }
    }

    private fun validateSandboxSpawn(command: SandboxCommand.Spawn, id: String, state: StepState): SimulationError? {
        val input = checkNotNull(context.currentScenario)
        fun rejected(code: String) = SimulationError(code, "Sandbox spawn rejected: $code")
        val definition = input.unitDefinitions[command.typeId] ?: return rejected("unknown-type")
        if (definition.attachmentModule != null)
            return rejected("opening-only-type")
        val neededIds = 1L + (definition.attachmentLayout?.slots?.size?.toLong() ?: 0L)
        if (state.nextObjectId > Long.MAX_VALUE - neededIds || state.lastBirthSerial > Long.MAX_VALUE - neededIds)
            return rejected("deployment-identities-exhausted")
        if (id in state.units)
            return rejected("duplicate-unit-id")
        if (input.players.none { it.playerId == command.ownerPlayerId }) return rejected("unknown-owner")
        if (command.state == SandboxInitialState.DAMAGED && definition.maximumHealth == null)
            return rejected("unsupported-state")
        if (definition.production != null && state.productionLedger == null) return rejected("unsupported-type")
        if (!command.heading.isFinite() || !MapBounds.containsHull(
                input.map,
                command.position,
                command.heading,
                definition.movementCollision,
            ) || !PlayableZoneRuntime.isHullPlayable(
                command.position,
                command.heading,
                definition.movementCollision,
                input.map,
            )
        ) return rejected("invalid-placement")
        if (definition.building?.requiresResourcePool != true && definition.movement.type != MovementType.AIR &&
            CenterTerrain.intersects(
                state.buildingTerrain?.collisionMap ?: input.map,
                command.position,
                definition.foundationMovementType,
            )
        ) return rejected("invalid-placement")
        if (definition.building != null) {
            val cells = try {
                BuildingTerrain.placementCells(input.map, definition, command.position, state.buildingTerrain?.cells.orEmpty())
            } catch (_: BuildingInitializationException) {
                return rejected("invalid-placement")
            }
            val minX = cells.minOf { it.first } * input.map.tileWidth.toDouble()
            val maxX = (cells.maxOf { it.first } + 1) * input.map.tileWidth.toDouble()
            val minY = cells.minOf { it.second } * input.map.tileHeight.toDouble()
            val maxY = (cells.maxOf { it.second } + 1) * input.map.tileHeight.toDouble()
            if (state.spatialIndex.queryAllLayersBounds(minX, maxX, minY, maxY).any { unit ->
                    unit.alive && unit.definition.building == null && UnitLocomotion.movement(unit).type != MovementType.AIR &&
                        (MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles) to
                            MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles)) in cells
                }
            ) return rejected("invalid-placement")
        }
        return null
    }

    fun advanceSandbox(
        step: Step,
        commands: List<Pair<SandboxCommandRequest, SandboxCommand>>,
        materializeObservation: Boolean = true,
    ): Pair<Observation, List<SandboxCommandReceipt>> {
        val results = mutableListOf<SandboxCommandReceipt>()
        val observation = context.advanceInternal(step, materializeObservation = materializeObservation) {
            for ((request, command) in commands) {
                when (command) {
                    SandboxCommand.Help -> error("Help cannot be queued")
                    is SandboxCommand.Credits -> results += applySandboxCredits(request, command, step.stepIndex)
                    is SandboxCommand.Destroy -> results += applySandboxUnitChange(request, command, command.unitId, null, step.stepIndex)
                    is SandboxCommand.Health -> results += applySandboxUnitChange(request, command, command.unitId, command.amount, step.stepIndex)
                    is SandboxCommand.SpawnBatch -> results += applySandboxBatch(request, command, step.stepIndex)
                    is SandboxCommand.ProjectileBatch -> results += applySandboxProjectiles(request, command, step.stepIndex)
                    is SandboxCommand.Teleport -> results += applySandboxTeleport(request, command, step.stepIndex)
                    is SandboxCommand.Zone -> results += applySandboxZone(request, command, step.stepIndex)
                    is SandboxCommand.Spawn -> {
                        val root = checkNotNull(context.rootScenario)
                        val targetWid = request.defaultSubWorldId ?: root.defaultWorldId
                        if (root.subWorld(targetWid) == null) {
                            results += SandboxCommandReceipt(
                                request.sequence,
                                request.generation,
                                context.world.id,
                                SandboxCommandStatus.REJECTED,
                                command,
                                step.stepIndex,
                                code = "unknown-sub-world",
                            )
                        } else {
                            results += context.subWorldCoordinator.withMountedSubWorld(targetWid) {
                                val id = UnitRegistration.sandboxId(command.ownerPlayerId, request.generation, request.sequence)
                                val error = validateSandboxSpawn(command, id, context.currentStepState)
                                if (error != null) {
                                    SandboxCommandReceipt(
                                        request.sequence,
                                        request.generation,
                                        context.world.id,
                                        SandboxCommandStatus.REJECTED,
                                        command,
                                        step.stepIndex,
                                        code = error.code,
                                    )
                                } else {
                                    context.subWorldCoordinator.ensureSlotMutableAndMounted(targetWid, wake = true)
                                    val born = UnitRegistration.sandbox(context.currentStepState, checkNotNull(context.currentScenario), command, id)
                                    SubWorldStateMount.syncMounted(context.currentStepState)
                                    context.pendingEvents += Event("unit-spawned", born.unitId)
                                    SandboxCommandReceipt(
                                        request.sequence,
                                        request.generation,
                                        context.world.id,
                                        SandboxCommandStatus.APPLIED,
                                        command,
                                        step.stepIndex,
                                        born.unitId,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return observation to results
    }

    private fun applySandboxCredits(
        request: SandboxCommandRequest,
        command: SandboxCommand.Credits,
        stepIndex: Long,
    ): SandboxCommandReceipt {
        fun rejected(code: String) = SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.REJECTED,
            command,
            stepIndex,
            code = code,
        )
        val player = command.playerId
        if (checkNotNull(context.currentScenario).players.none { it.playerId == player }) return rejected("unknown-owner")
        val ledger = context.productionLedger ?: return rejected("economy-unavailable")
        return when (val adjusted = ledger.adjustSandboxCredits(player, command.amount) { sandboxRefunds(player) }) {
            is SandboxCreditAdjustment.Rejected -> rejected(adjusted.code)
            is SandboxCreditAdjustment.Accepted -> {
                context.productionLedger = adjusted.ledger
                SandboxCommandReceipt(
                    request.sequence,
                    request.generation,
                    context.world.id,
                    SandboxCommandStatus.APPLIED,
                    command,
                    stepIndex,
                    credits = adjusted.change,
                )
            }
        }
    }

    private fun sandboxRefunds(player: String): Sequence<Long> = sequence {
        val allUnits = mutableListOf<MutableUnit>()
        SubWorldStateMount.forEachSubWorldUnits(context.currentStepState) { _, unitsMap ->
            for (unit in unitsMap.values) {
                if (unit.alive && unit.ownerPlayerId == player) allUnits.add(unit)
            }
        }
        val input = context.rootScenario ?: context.currentScenario
        for (unit in allUnits) {
            input?.let { sc ->
                val siteRefund = context.buildingWork.siteCancellationRefund(unit, sc)
                if (siteRefund > 0L) yield(siteRefund)
            }
            for (item in unit.customActionState.queue) yield(item.cost)
            for (item in unit.ordnance.queue) yield(item.action.cost)
            yield(unit.attachmentInterceptor.rounds.size * ANTI_NUKE_AMMO_COST)
            when (val order = unit.attachmentOrder) {
                is AttachmentOrder.Paid -> yield(order.cost)
                is AttachmentOrder.Cancel -> {
                    yield(order.action.refund)
                    yield(order.displacedUpgrade?.cost ?: 0L)
                }
                is AttachmentOrder.Reclaim -> yield(order.action.refund)
                null -> Unit
            }
        }
    }

    private fun applySandboxUnitChange(
        request: SandboxCommandRequest,
        command: SandboxCommand,
        unitId: String,
        amount: Double?,
        stepIndex: Long,
    ): SandboxCommandReceipt {
        fun rejected(code: String) = SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.REJECTED,
            command,
            stepIndex,
            code = code,
        )
        val unitWorldId = SubWorldStateMount.findUnitWorldId(context.currentStepState, unitId)
            ?: return rejected("unknown-unit")
        return context.subWorldCoordinator.withMountedSubWorld(unitWorldId) {
            context.subWorldCoordinator.ensureSlotMutableAndMounted(unitWorldId, wake = false)
            val unit = context.units[unitId] ?: return@withMountedSubWorld rejected("unknown-unit")
            if (!unit.alive || unit.deathPending || unit.reclaimed) return@withMountedSubWorld rejected("inactive-unit")
            if (unit.definition.attachmentModule?.empty == true) return@withMountedSubWorld rejected("unit-unavailable")
            val binding = unit.attachment
            if (binding != null) {
                val parent = context.units[binding.parentId]
                if (parent == null || !parent.alive || parent.deathPending || parent.reclaimed)
                    return@withMountedSubWorld rejected("inactive-unit")
            }
            val before = unit.health
            val after = if (amount == null) before?.let { 0.0 } else {
                if (before == null) return@withMountedSubWorld rejected("health-unavailable")
                (before + amount).coerceIn(0.0, checkNotNull(unit.definition.maximumHealth))
            }
            unit.health = after
            if (after == null) unit.destroyedWithoutHealth = true
            val destroyed = amount == null || after == 0.0
            unit.sandboxPreservesPositiveAttachmentHealth = binding != null && after != null && after > 0.0 && after < 1.0
            if (binding == null && destroyed) context.combat.processDeath(unit)
            SandboxCommandReceipt(
                request.sequence,
                request.generation,
                context.world.id,
                SandboxCommandStatus.APPLIED,
                command,
                stepIndex,
                unitId,
                unitChange = SandboxUnitChange(unitId, before, after, destroyed),
            )
        }
    }

    private fun applySandboxTeleport(
        request: SandboxCommandRequest,
        command: SandboxCommand.Teleport,
        stepIndex: Long,
    ): SandboxCommandReceipt {
        fun rejected(code: String) = SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.REJECTED,
            command,
            stepIndex,
            code = code,
        )
        if (!command.deadzoneTiles.isFinite() || command.deadzoneTiles < 0.0) {
            return rejected("invalid-deadzone")
        }
        val root = checkNotNull(context.rootScenario)
        val state = context.currentStepState
        val defaultWid = request.defaultSubWorldId ?: root.defaultWorldId
        if (root.subWorld(defaultWid) == null) return rejected("unknown-sub-world")

        // Validate destination first.
        val dstWorldId: String
        val dstObjectName: String?
        val dstPoint: Position?
        when (val dst = command.destination) {
            is SandboxCommand.TeleportDestination.Coordinates -> {
                dstWorldId = dst.worldId ?: defaultWid
                if (root.subWorld(dstWorldId) == null) return rejected("unknown-sub-world")
                if (!dst.position.x.isFinite() || !dst.position.y.isFinite()) return rejected("invalid-placement")
                dstObjectName = null
                dstPoint = dst.position
            }
            is SandboxCommand.TeleportDestination.RegionObject -> {
                dstWorldId = dst.worldId ?: defaultWid
                val dstSw = root.subWorld(dstWorldId) ?: return rejected("unknown-sub-world")
                if (dstSw.map.findMapObjectByName(dst.objectName) == null) return rejected("unknown-object")
                dstObjectName = dst.objectName
                dstPoint = null
            }
        }

        // Resolve source unit(s) and enqueue into the authoritative End-of-Tick Transfer Mailbox.
        val queued = linkedMapOf<String, String>()
        var nextSeq = state.pendingTransfers.size.toLong() + 1L
        when (val src = command.source) {
            is SandboxCommand.TeleportSource.UnitId -> {
                val srcWorldId = SubWorldStateMount.findUnitWorldId(state, src.unitId)
                    ?: return rejected("unknown-unit")
                val unit = SubWorldStateMount.findUnit(state, src.unitId) ?: return rejected("unknown-unit")
                if (!unit.alive || unit.reclaimed || unit.deathPending) return rejected("inactive-unit")
                if (unit.carriedBy != null || unit.attachment != null) return rejected("unit-unavailable")
                state.pendingTransfers.add(
                    PendingUnitTransfer(
                        requestSequence = nextSeq++,
                        unitId = unit.unitId,
                        sourceWorldId = srcWorldId,
                        sourceObjectName = null,
                        targetWorldId = dstWorldId,
                        targetObjectName = dstObjectName,
                        targetPoint = dstPoint,
                        deadzoneTiles = command.deadzoneTiles,
                        respectSourceHysteresis = false,
                    ),
                )
                queued[unit.unitId] = dstWorldId
            }
            is SandboxCommand.TeleportSource.RegionObject -> {
                val srcWorldId = src.worldId ?: defaultWid
                val srcSw = root.subWorld(srcWorldId) ?: return rejected("unknown-sub-world")
                val srcObj = srcSw.map.findMapObjectByName(src.objectName) ?: return rejected("unknown-object")
                val srcUnits = if (state.subWorlds == null) {
                    state.units
                } else {
                    SubWorldStateMount.syncMounted(state)
                    checkNotNull(state.subWorlds)[srcWorldId]?.state?.units ?: emptyMap()
                }
                for (unit in srcUnits.values) {
                    if (!unit.alive || unit.reclaimed || unit.deathPending ||
                        unit.carriedBy != null || unit.attachment != null
                    ) continue
                    if (!srcObj.shape.containsPoint(unit.position.x, unit.position.y)) continue
                    if (EndOfTickTransferMailbox.isLockedForRegion(state, unit.unitId, srcWorldId, src.objectName)) {
                        state.totalHysteresisSkips++
                        continue
                    }
                    state.pendingTransfers.add(
                        PendingUnitTransfer(
                            requestSequence = nextSeq++,
                            unitId = unit.unitId,
                            sourceWorldId = srcWorldId,
                            sourceObjectName = src.objectName,
                            targetWorldId = dstWorldId,
                            targetObjectName = dstObjectName,
                            targetPoint = dstPoint,
                            deadzoneTiles = command.deadzoneTiles,
                            respectSourceHysteresis = true,
                        ),
                    )
                    queued[unit.unitId] = dstWorldId
                }
            }
        }
        return SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.APPLIED,
            command,
            stepIndex,
            unitId = queued.keys.singleOrNull(),
            generated = Collections.unmodifiableMap(queued),
        )
    }

    private fun applySandboxZone(
        request: SandboxCommandRequest,
        command: SandboxCommand.Zone,
        stepIndex: Long,
    ): SandboxCommandReceipt {
        fun rejected(code: String) = SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.REJECTED,
            command,
            stepIndex,
            code = code,
        )
        val root = checkNotNull(context.rootScenario)
        val targetWid = command.worldId ?: request.defaultSubWorldId ?: root.defaultWorldId
        val sw = root.subWorld(targetWid) ?: return rejected("unknown-sub-world")
        val obj = sw.map.findMapObjectByName(command.objectName) ?: return rejected("unknown-object")
        if (!com.rustedwarfare.reforge.core.content.PlayableZoneMask.isSupportedZoneShape(obj.shape)) {
            return rejected("invalid-zone-shape")
        }
        context.currentStepState.pendingZoneMutations.add(
            PendingZoneMutation(worldId = targetWid, objectName = command.objectName, unlock = command.unlock),
        )
        return SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.APPLIED,
            command,
            stepIndex,
            unitId = "$targetWid:${command.objectName}",
        )
    }

    private fun applySandboxBatch(
        request: SandboxCommandRequest,
        batch: SandboxCommand.SpawnBatch,
        atStep: Long,
    ): SandboxCommandReceipt {
        val root = checkNotNull(context.rootScenario)
        val targetWid = request.defaultSubWorldId ?: root.defaultWorldId
        if (root.subWorld(targetWid) == null) {
            return SandboxCommandReceipt(
                request.sequence,
                request.generation,
                context.world.id,
                SandboxCommandStatus.REJECTED,
                batch,
                atStep,
                code = "unknown-sub-world",
            )
        }
        return context.subWorldCoordinator.withMountedSubWorld(targetWid) {
            val current = context.currentStepState
            // Registration updates only the new unit and replaces the registries and terrain it touches.
            val stagedUnits = LinkedHashMap(current.units)
            val stagedAttached = LinkedHashSet(current.attachedUnitIds)
            val staged = current.copy(
                slots = current.slots.forkInto(null, shareUnits = true),
                units = stagedUnits,
                spatialIndex = current.spatialIndex.fork(stagedUnits),
                attachedUnitIds = stagedAttached,
            )
            val generated = linkedMapOf<String, String>()
            val input = checkNotNull(context.currentScenario)
            for ((index, entry) in batch.entries.withIndex()) {
                val spawn = entry.spawn
                val id = UnitRegistration.sandboxBatchId(spawn.ownerPlayerId, request.generation, request.sequence, index)
                val neededIds = 1L + (input.unitDefinitions[spawn.typeId]?.attachmentLayout?.slots?.size?.toLong() ?: 0L)
                val reason = validateSandboxSpawn(spawn, id, staged)?.code
                    ?: "deployment-identities-exhausted".takeIf {
                        staged.nextObjectId > Long.MAX_VALUE - neededIds || staged.lastBirthSerial > Long.MAX_VALUE - neededIds
                    }
                if (reason != null) return@withMountedSubWorld SandboxCommandReceipt(
                    request.sequence,
                    request.generation,
                    context.world.id,
                    SandboxCommandStatus.REJECTED,
                    batch,
                    atStep,
                    code = reason,
                    failedEntry = index,
                )
                UnitRegistration.sandbox(staged, input, spawn, id)
                generated[entry.alias] = id
            }
            context.subWorldCoordinator.ensureSlotMutableAndMounted(targetWid, wake = true)
            current.slots = staged.slots
            current.units = staged.units
            current.spatialIndex = staged.spatialIndex
            current.attachedUnitIds = staged.attachedUnitIds
            current.productionLedger = staged.productionLedger
            current.ordinaryUpgrades = staged.ordinaryUpgrades
            current.buildingTerrain = staged.buildingTerrain
            current.nextObjectId = staged.nextObjectId
            current.lastBirthSerial = staged.lastBirthSerial
            SubWorldStateMount.syncMounted(current)
            for (id in generated.values) context.pendingEvents += Event("unit-spawned", id)
            SandboxCommandReceipt(
                request.sequence,
                request.generation,
                context.world.id,
                SandboxCommandStatus.APPLIED,
                batch,
                atStep,
                generated = Collections.unmodifiableMap(generated),
            )
        }
    }

    private fun applySandboxProjectiles(
        request: SandboxCommandRequest,
        batch: SandboxCommand.ProjectileBatch,
        atStep: Long,
    ): SandboxCommandReceipt {
        val root = checkNotNull(context.rootScenario)
        val targetWid = request.defaultSubWorldId ?: root.defaultWorldId
        if (root.subWorld(targetWid) == null) {
            return SandboxCommandReceipt(
                request.sequence,
                request.generation,
                context.world.id,
                SandboxCommandStatus.REJECTED,
                batch,
                atStep,
                code = "unknown-sub-world",
            )
        }
        return context.subWorldCoordinator.withMountedSubWorld(targetWid) {
            val input = checkNotNull(context.currentScenario)
            val staged = linkedMapOf<String, MutableProjectile>()
            var id = context.nextObjectId
            for ((index, entry) in batch.entries.withIndex()) {
                fun rejectProjectile(reason: String) = SandboxCommandReceipt(
                    request.sequence,
                    request.generation,
                    context.world.id,
                    SandboxCommandStatus.REJECTED,
                    batch,
                    atStep,
                    code = reason,
                    failedEntry = index,
                )
                if (id == Long.MAX_VALUE) return@withMountedSubWorld rejectProjectile("deployment-identities-exhausted")
                if (input.combatContract == null) return@withMountedSubWorld rejectProjectile("deployment-combat-unavailable")
                val source = context.units[entry.sourceUnitId]?.takeIf { it.alive && it.carriedBy == null && BuildingWork.isReady(it) }
                    ?: return@withMountedSubWorld rejectProjectile("unknown-projectile-source")
                val target = context.units[entry.targetUnitId]?.takeIf { CombatTargetQuery.isEnemy(source, it, input.players) }
                    ?: return@withMountedSubWorld rejectProjectile("unknown-projectile-target")
                val shot = if (source.definition.nuclearSilo?.kind == NuclearSiloKind.LAUNCHER) {
                    if (entry.weapon != null && entry.weapon != "siloTop") return@withMountedSubWorld rejectProjectile("unknown-projectile-weapon")
                    if (!input.nukesEnabled) return@withMountedSubWorld rejectProjectile("nukes-disabled")
                    NuclearOrdnance.projectile(source, PendingOrdnance(OrdnanceAction.LAUNCH, target = target.position), id)
                } else {
                    // Depth and flight conversions use specialized projectile factories outside this finite setup command.
                    if (source.definition.submarine != null || source.amphibiousState != null ||
                        source.definition.transport == TransportProfile.NAUTILUS_SUBMERGED
                    ) return@withMountedSubWorld rejectProjectile("unsupported-projectile-source-form")
                    val combat = UnitCombat.profile(source) ?: return@withMountedSubWorld rejectProjectile("unknown-projectile-weapon")
                    val catalog = combat.weaponAssembly
                    val named = if (entry.weapon == null) catalog.slots.singleOrNull() else catalog.byName[entry.weapon]
                    if (named == null && (entry.weapon != null || catalog.slots.isNotEmpty()))
                        return@withMountedSubWorld rejectProjectile("unknown-projectile-weapon")
                    val definition = named?.definition
                    if (!CombatTargetQuery.canAttackAirCategory(source, target, input.map) ||
                        definition?.let {
                            !it.canShoot || !CombatTargetQuery.weaponAllows(target, it) ||
                                !CombatTargetQuery.conditionAllows(source, target, it, input.map)
                        } == true
                    ) return@withMountedSubWorld rejectProjectile("projectile-target-ineligible")
                    val effective = if (catalog.usesNamedState) named?.profile ?: combat else combat
                    val profile = effective.projectile
                    if (profile.ground != null || profile.missile != null || profile.beam != null || profile.flame || profile.lightning ||
                        profile.retargetOnDeath
                    ) return@withMountedSubWorld rejectProjectile("unsupported-deployment-projectile")
                    val heading = ScreenPlane.desired(source.position, target.position)
                    val pose = definition?.let { source.namedWeaponSlot(it.name) } ?: source.combat
                        ?: return@withMountedSubWorld rejectProjectile("unknown-projectile-weapon")
                    val aimed = pose.copy(turretHeading = heading)
                    val muzzle = if (definition == null || !catalog.usesNamedState) OrdinaryWeapon.muzzle(source, aimed, effective)
                    else NamedWeaponRuntime.muzzle(source, definition, aimed)
                    MutableProjectile(
                        id,
                        source.unitId,
                        target.unitId,
                        muzzle,
                        heading,
                        profile.life,
                        Position(0.0, 0.0),
                        0f,
                        profile.speed,
                        profile.directDamage,
                        source.height,
                        deflectionHealth = profile.deflectionHealth,
                        instant = profile.instant,
                        nonDeflectable = profile.nonDeflectable,
                        sourceWeaponName = definition?.name,
                        acceleration = profile.acceleration,
                        splash = profile.splash,
                        ballistic = profile.ballistic,
                        damageModifiers = profile.damageModifiers,
                        sourceOwnerId = source.ownerPlayerId,
                        steering = profile.steering,
                        endOfLife = profile.endOfLife,
                    )
                }
                staged[entry.alias] = shot
                id++
            }
            context.subWorldCoordinator.ensureSlotMutableAndMounted(targetWid, wake = true)
            context.nextObjectId = id
            for (shot in staged.values) {
                shot.worldId = targetWid
                context.projectiles += shot
                context.pendingProjectileEvents += ProjectileEventObservation("born", context.combat.projectileObservation(shot))
            }
            SubWorldStateMount.syncMounted(context.currentStepState)
            SandboxCommandReceipt(
                request.sequence,
                request.generation,
                context.world.id,
                SandboxCommandStatus.APPLIED,
                batch,
                atStep,
                projectileIds = Collections.unmodifiableMap(staged.mapValues { it.value.objectId }),
            )
        }
    }

    fun sandboxProjectileEvidence(ids: Set<Long>): List<SandboxProjectileEvidence> {
        val observation = context.observe()
        val live = observation.projectiles.filter { it.objectId in ids }.map {
            SandboxProjectileEvidence(it.objectId, "live", it.position)
        }
        val events = observation.projectileEvents.filter { it.projectile.objectId in ids }.map {
            SandboxProjectileEvidence(it.projectile.objectId, it.kind, it.projectile.position, it.interceptorUnitId)
        }
        return events + live
    }
}
