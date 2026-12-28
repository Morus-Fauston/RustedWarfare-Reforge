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
        val id = UnitRegistration.sandboxId(
            com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.normalizeOwnerId(command.ownerPlayerId),
            generation,
            sequence,
        )
        return context.worldPrimitives.validateSpawn(
            com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Spawn(
                typeId = command.typeId,
                placement = com.rustedwarfare.reforge.core.sim.primitives.SpawnPlacement.Coordinates(null, command.position),
                ownerPlayerId = command.ownerPlayerId,
                heading = command.heading,
                state = command.state,
            ),
            id,
            targetSubWorldId,
        )
    }

    fun validatePrimitiveSpawn(
        command: com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Spawn,
        generation: Long,
        sequence: Long,
        targetSubWorldId: String? = null,
    ): SimulationError? {
        val canonicalOwner = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.normalizeOwnerId(command.ownerPlayerId)
        val id = UnitRegistration.sandboxId(canonicalOwner, generation, sequence)
        return context.worldPrimitives.validateSpawn(command, id, targetSubWorldId)
    }

    internal fun sandboxRefundsForPrimitives(player: String): Sequence<Long> = sandboxRefunds(player)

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
        if (!com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isDeclaredOrSystemOwner(command.ownerPlayerId, input.players)) return rejected("unknown-owner")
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
    ): Pair<Observation, List<SandboxCommandReceipt>> = advanceSandboxPrimitives(
        step = step,
        commands = commands.map { (req, cmd) -> Triple(req, cmd, SandboxCommands.toWorldPrimitive(cmd)) },
        materializeObservation = materializeObservation,
    )

    fun advanceSandboxPrimitives(
        step: Step,
        commands: List<Triple<SandboxCommandRequest, SandboxCommand?, com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand>>,
        materializeObservation: Boolean = true,
    ): Pair<Observation, List<SandboxCommandReceipt>> {
        val results = mutableListOf<SandboxCommandReceipt>()
        val observation = context.advanceInternal(step, materializeObservation = materializeObservation) {
            for ((request, legacyCommand, primitive) in commands) {
                when (primitive) {
                    com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Help ->
                        error("Help cannot be queued")
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.SpawnBatch ->
                        results += applySandboxBatch(request, primitive.legacy, step.stepIndex)
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.ProjectileBatch ->
                        results += applySandboxProjectiles(request, primitive.legacy, step.stepIndex)
                    else -> results += executePrimitiveForRequest(request, legacyCommand, primitive, step.stepIndex)
                }
            }
        }
        return observation to results
    }

    private fun executePrimitiveForRequest(
        request: SandboxCommandRequest,
        shellCommand: SandboxCommand?,
        primitive: com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand,
        stepIndex: Long,
    ): SandboxCommandReceipt {
        val res = context.worldPrimitives.execute(
            command = primitive,
            stepIndex = stepIndex,
            defaultSubWorldId = request.defaultSubWorldId,
            spawnUnitIdProvider = { owner -> UnitRegistration.sandboxId(owner, request.generation, request.sequence) },
        )
        return SandboxCommandReceipt(
            sequence = request.sequence,
            generation = request.generation,
            worldId = context.world.id,
            status = res.status,
            command = shellCommand,
            stepIndex = res.stepIndex,
            unitId = res.unitId,
            code = res.code,
            errorPosition = res.errorPosition,
            generated = res.generated,
            failedEntry = res.failedEntry,
            projectileIds = res.projectileIds,
            credits = res.credits,
            unitChange = res.unitChange,
            affectedUnitIds = res.affectedUnitIds,
            protectedSkippedCount = res.protectedSkippedCount,
            protectedSkippedUnitIds = res.protectedSkippedUnitIds,
            primitiveCommand = primitive,
        )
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
        if (context.currentStepState.subWorlds?.get(targetWid)?.frozen == true) {
            return SandboxCommandReceipt(request.sequence, request.generation, context.world.id,
                SandboxCommandStatus.REJECTED, batch, atStep, code = "inactive-sub-world")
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
        if (context.currentStepState.subWorlds?.get(targetWid)?.frozen == true) {
            return SandboxCommandReceipt(request.sequence, request.generation, context.world.id,
                SandboxCommandStatus.REJECTED, batch, atStep, code = "inactive-sub-world")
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
