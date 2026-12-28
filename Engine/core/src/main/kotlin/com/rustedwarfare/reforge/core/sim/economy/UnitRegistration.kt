package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.AttachmentSlotDefinition
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.ScoutBotRules
import java.util.UUID
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal data class ConstructionRegistration(val unit: MutableUnit, val ledger: ProductionLedger,
    val upgrades: OrdinaryUpgrades?)

/** Creates and inserts units in the current candidate; world publication remains at the caller's commit. */
internal object UnitRegistration {
    fun initial(state: StepState, input: Scenario, spawn: UnitSpawn): MutableUnit {
        val definition = input.unitDefinitions.getValue(spawn.typeId)
        val chassis = definition.attachmentLayout?.generic == false && !spawn.exhibitionPedestal
        val resolvedHeight = when {
            chassis -> if (spawn.exhibitionKeepAlive || spawn.initialAttachmentOverrides.isNotEmpty()) spawn.height
                else UnitAttachments.OPENING_HEIGHT
            spawn.initialSubmarineSurfaced == true ->
                definition.movement.flight?.startingHeightOffset
                    ?: definition.effectiveSubmersible?.surfaceHeight
                    ?: 0.0
            spawn.initialSubmarineSurfaced == false -> when {
                definition.amphibiousJet != null -> -8.0
                com.rustedwarfare.reforge.core.content.NautilusRules.supports(definition) -> -10.0
                SubmarineMotion.effectiveProfile(definition) != null ->
                    checkNotNull(SubmarineMotion.effectiveProfile(definition)).submergedHeight
                else -> -8.0
            }
            else -> definition.movement.flight?.startingHeightOffset ?: spawn.height
        }
        return register(
            state,
            input,
            spawn.copy(
                ownerPlayerId = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.normalizeOwnerId(spawn.ownerPlayerId),
                heading = if (chassis) 90.0 else ScreenPlane.normalize(spawn.heading),
                height = resolvedHeight,
            ),
            input.combatContract?.unitObjectIds?.getValue(spawn.unitId)
                ?: if (input.compiledScript != null) state.nextObjectId.also { state.nextObjectId = Math.incrementExact(it) } else null,
        ) { unit ->
            if (spawn.initialSubmarineSurfaced != null) {
                if (definition.amphibiousJet != null) {
                    val flying = spawn.initialSubmarineSurfaced
                    unit.amphibiousState = AmphibiousJetState(
                        flyingIntent = flying,
                        wingFold = if (flying) 0f else 1f,
                        surfacePresentation = flying,
                    )
                } else if (SubmarineMotion.isSubmersible(definition)) {
                    unit.submarineSurfaceIntent = spawn.initialSubmarineSurfaced
                    unit.submarineSurfacePresentation = spawn.initialSubmarineSurfaced
                }
            }
            if (spawn.initialPatrolWaypoints.size >= 2) {
                var queue = UnitTaskQueue()
                spawn.initialPatrolWaypoints.forEachIndexed { idx, wp ->
                    queue = queue.append(UnitTask(UnitTaskKind.PATROL, "init-patrol:${spawn.unitId}:$idx", target = wp))
                }
                unit.taskQueue = queue
            }
            spawn.initialAttackTargetId?.let { tid ->
                unit.attackCommand = ManualAttackCommand(tid, "init-attack:${spawn.unitId}", null)
                unit.sharedWeaponTargetId = tid
                unit.combat?.targetId = tid
            }
        }
    }

    fun attached(
        state: StepState,
        input: Scenario,
        parent: MutableUnit,
        slot: AttachmentSlotDefinition,
        initialTypeIdOverride: String = slot.initialTypeId,
        ownerOverride: String? = null,
        heightOffset: Double = 0.0,
        directionOffset: Double = 0.0,
    ): MutableUnit {
        val identity = nextIdentity(state)
        // The public handle stays stable through conversion without encoding the chassis or slot.
        val token = UUID.nameUUIDFromBytes("reforge:attachment:${input.combatContract?.worldSeed}:${identity.objectId}".encodeToByteArray())
        val raw = UnitAttachments.position(parent, slot)
        val point = if (slot.policy == null) raw else UnitAttachments.bounded(raw, input.unitDefinitions.getValue(initialTypeIdOverride), input.map)
        val spawn = UnitSpawn(UnitAttachments.UNIT_PREFIX + token, ownerOverride ?: parent.ownerPlayerId,
            initialTypeIdOverride, point, ScreenPlane.normalize(UnitAttachments.heading(parent, slot) + directionOffset), parent.height + heightOffset)
        return register(state, input, spawn, identity.objectId, identity.updateKey, identity = identity) { child ->
            child.attachment = AttachmentBinding(parent.unitId, slot, if (slot.policy == null) 0.0 else parent.heading,
                keptOwner = ownerOverride, heightOffset = heightOffset, directionOffset = directionOffset, explicitOwner = ownerOverride != null)
            state.attachedUnitIds.add(child.unitId)
        }
    }

    fun produced(state: StepState, input: Scenario, factory: MutableUnit, completed: ProductionCompletion,
                 map: MapDefinition = input.map, world: WorldHandle? = null): MutableUnit {
        check(completed.ownerPlayerId == factory.ownerPlayerId)
        val definition = input.unitDefinitions.getValue(completed.typeId)
        val publicId = "produced:${factory.ownerPlayerId}:${completed.unitNonce}"
        check(publicId !in state.units) { "A paid production nonce must identify a new unit" }
        val birth = FactoryExit.birth(factory, definition, map)
        val customProducer = factory.definition.production?.exitProfile == FactoryExitProfile.CUSTOM_NAUTILUS
        require(customProducer || MapBounds.containsHull(input.map, birth.position, birth.heading, definition.movementCollision)) {
            val hull = if (definition.movementCollision is MovementCollisionShape.Circle) "collision circle" else "movement hull"
            "Produced unit $hull must remain within the map"
        }
        val identity = nextIdentity(state)
        val spawn = UnitSpawn(publicId, factory.ownerPlayerId, completed.typeId, birth.position, birth.heading,
            if (customProducer) factory.height else definition.movement.flight?.startingHeightOffset ?: 0.0)
        val reachable = MapBounds.containsHull(input.map, birth.target, birth.heading, definition.movementCollision)
        val born = register(state, input, spawn, identity.objectId, identity.updateKey,
            ProducedOrigin(factory.unitId, factory.typeId, completed.typeId, factory.definition.production?.exitProfile), birth.protection, identity) { unit ->
            if (customProducer) {
                unit.nativeTransportPlacement = true
                state.hasVisibilityMetadataUnits = true
            }
            val rally = factory.factoryRally.takeIf { factory.definition.production?.rallyEnabled == true }
            if (reachable) {
                val exitId = "production-exit:$publicId"
                val hasQueuedExitTask = rally != null ||
                    definition.transport == com.rustedwarfare.reforge.core.content.TransportProfile.NATIVE_DROPSHIP ||
                    definition.energy != null
                val useNoRallyFanCluster = rally == null && !hasQueuedExitTask && !customProducer &&
                    world != null &&
                    factory.definition.production?.exitProfile != FactoryExitProfile.NATIVE_SEA &&
                    definition.movementCollision.boundingRadius > 0.0 &&
                    definition.movement.type != com.rustedwarfare.reforge.core.content.MovementType.AIR &&
                    definition.movement.type != com.rustedwarfare.reforge.core.content.MovementType.NONE
                if (useNoRallyFanCluster) {
                    val fanPlan = selectFactoryFanPlan(state, factory, birth, definition, map)
                    val fanTarget = fanPlan.target
                    val stagingGroup = factoryStagingGroup(state, input, factory, birth, definition, world)
                    val fanContract = MotionContract(
                        goal = MotionGoalGeometry.SharedCluster(
                            anchor = fanTarget,
                            completesOnCapture = true,
                        ),
                        allowPassageYield = false,
                        traversalMode = TraversalMode.INDEPENDENT,
                        enableLocalAvoidance = true,
                        allowsManeuverFollow = false,
                        preparesRouteSuccessor = false,
                        tracksRouteStall = false,
                        tracksHardContactLimit = false,
                        gatheringTarget = null,
                    )
                    unit.updateNavigation {
                        it.bindCommandTarget(
                            target = fanTarget,
                            originMoveId = exitId,
                            originAtStep = null,
                            contract = fanContract,
                            landingMember = LandingMember(stagingGroup),
                        )
                    }
                    unit.adoptRoute(fanPlan.waypoints, fanTarget, -1L)
                } else {
                    val seaBerthAfterExit = if (rally == null && !hasQueuedExitTask &&
                        factory.definition.production?.exitProfile == FactoryExitProfile.NATIVE_SEA &&
                        definition.movementCollision is MovementCollisionShape.Rectangle
                    ) {
                        selectSeaFactoryParallelBerth(state, factory, birth, definition, map)
                    } else null
                    // ENG-TEST015-004: When a non-air stationary factory doorway is already occupied by prior
                    // units (e.g. AI rally traffic or continuous heavy production), eject the newborn at full
                    // exit speed and gently alternate its exit lane so hulls push through cleanly instead of
                    // stacking concentrically at `(factory.x, factory.y + 5)`.
                    val unitLayer = UnitContact.layer(unit)
                    val isGroundStationaryExit = !customProducer &&
                        factory.definition.building != null &&
                        factory.definition.production?.exitProfile != FactoryExitProfile.NATIVE_SEA &&
                        definition.movement.type != com.rustedwarfare.reforge.core.content.MovementType.AIR &&
                        definition.movement.type != com.rustedwarfare.reforge.core.content.MovementType.NONE &&
                        unitLayer != null
                    var crowdedExit = false
                    if (isGroundStationaryExit) {
                        val sLayer = SpatialLayer.fromContact(checkNotNull(unitLayer))
                        state.spatialIndex.forEachInBoundsUnordered(
                            sLayer,
                            factory.position.x - 42.0, factory.position.x + 42.0,
                            factory.position.y - 20.0, factory.position.y + 92.0,
                        ) { other ->
                            if (other !== unit && other.alive && other.carriedBy == null &&
                                other.definition.building == null && other.attachment == null
                            ) {
                                crowdedExit = true
                                return@forEachInBoundsUnordered true
                            }
                            false
                        }
                    }
                    var exitTarget = birth.target
                    if (crowdedExit) {
                        unit.speed = definition.movement.moveSpeed
                        if (rally != null && factory.definition.production?.exitProfile != FactoryExitProfile.CUSTOM_MECH) {
                            val collisionMap = state.buildingTerrain?.collisionMap ?: map
                            val terrainGrid = HullTerrainGrid.authoritative(collisionMap, definition.movement.type)
                            val preferred = if (factory.productionSide) 18.0 else -18.0
                            val offsets = doubleArrayOf(preferred, -preferred)
                            for (lateral in offsets) {
                                val candidateExit = Position(birth.target.x + lateral, birth.target.y)
                                if (MapBounds.containsHull(map, candidateExit, birth.heading, definition.movementCollision) &&
                                    UnitContact.poseFits(definition.movementCollision, candidateExit, birth.heading, terrainGrid)
                                ) {
                                    exitTarget = candidateExit
                                    factory.productionSide = !factory.productionSide
                                    break
                                }
                            }
                        }
                    }
                    val exitContract = MotionContract.factoryExit(
                        target = exitTarget,
                        hasQueuedExitTask = hasQueuedExitTask || seaBerthAfterExit != null,
                        hasRally = rally != null || seaBerthAfterExit != null,
                    )
                    unit.updateNavigation {
                        it.bindCommandTarget(
                            target = exitTarget,
                            originMoveId = exitId,
                            originAtStep = null,
                            contract = exitContract,
                        )
                    }
                    if (hasQueuedExitTask || seaBerthAfterExit != null)
                        unit.taskQueue = UnitTaskQueue().append(UnitTask(UnitTaskKind.MOVE, exitId, exitTarget,
                            factoryExit = rally != null || seaBerthAfterExit != null, motionContract = exitContract))
                    if (seaBerthAfterExit != null) {
                        unit.taskQueue = unit.taskQueue.append(
                            UnitTask(UnitTaskKind.MOVE, "production-berth:$publicId", seaBerthAfterExit, startsAfterFactoryExit = true)
                        )
                    }
                    unit.adoptRoute(listOf(exitTarget), exitTarget, -1L)
                }
            }
            if (rally != null) unit.taskQueue = unit.taskQueue.append(UnitTask(UnitTaskKind.MOVE, "production-rally:$publicId", rally, startsAfterFactoryExit = true))
        }
        if (born.definition.attachmentLayout != null && !born.exhibitionPedestal) {
            UnitAttachments.initialize(state, input, born)
        }
        if (factory.definition.production?.exitProfile == FactoryExitProfile.CUSTOM_MECH) {
            factory.productionSide = !factory.productionSide
            if (birth.fallback) state.pendingEvents += Event("production-exit-fallback", publicId)
        }
        if (customProducer) {
            factory.productionSide = !factory.productionSide
            if (factory.definition.movement.type != com.rustedwarfare.reforge.core.content.MovementType.HOVER || birth.fallback) {
                Transport.retainProduced(factory, born)
                state.scriptEdges?.emit(TriggerKind.ON_UNIT_LOADED, state, born, factory)
                state.modBus?.emit(factory,"transportingNewUnit",born)
                state.modBus?.emit(born,"enteredTransport",factory)
                state.spatialIndex.relocate(born)
                state.pendingEvents += Event("unit-loaded", factory.unitId)
            }
            if (birth.fallback) state.pendingEvents += Event("production-exit-fallback", publicId)
        }
        // ADR-006 / ADR-022 / ENG-P026-001: One-way factory-exit phasing — set ONLY at birth inside
        // a stationary production building footprint for non-air mobile units; permanently cleared
        // once the unit's collision hull clears its producer footprint.
        if (factory.definition.building != null &&
            factory.definition.production != null &&
            born.alive &&
            born.carriedBy == null &&
            born.attachment == null &&
            born.definition.building == null &&
            born.definition.movement.type != com.rustedwarfare.reforge.core.content.MovementType.AIR &&
            born.definition.movement.type != com.rustedwarfare.reforge.core.content.MovementType.NONE &&
            BuildingOverlapEscape.overlapsProducerFootprint(map, state.buildingTerrain, born, factory)
        ) {
            born.factoryExitPhasing = true
            born.phasingCenterInBuilding = true
            BuildingOverlapEscape.refreshFactoryExitPhasing(map, state.buildingTerrain, state.units, born, state.spatialIndex)
        }
        if (!reachable) {
            state.pendingEvents += Event("movement-cancelled", publicId)
            state.pendingEvents += Event("path-unreachable", publicId)
        }
        state.pendingEvents += Event("unit-produced", publicId)
        state.modBus?.emit(factory,"queuedUnitFinished",born,born.definition.initialActionTags)
        return born
    }

    private data class FactoryFanPlan(val target: Position, val waypoints: List<Position>)

    /**
     * Selects a deterministic passable fan-out staging point on expanding forward semicircle arcs
     * in front of [factory] for continuous no-rally production (ENG-P017-008).
     *
     * Always tries the exact [birth.target] first so isolated/single-unit exits remain bit-identical;
     * when the doorway anchor is already occupied or claimed by prior units, picks the nearest open
     * passable arc slot alternating left/right with an optional doorway-clearing intermediate waypoint.
     */
    private fun selectFactoryFanPlan(
        state: StepState,
        factory: MutableUnit,
        birth: FactoryBirth,
        product: com.rustedwarfare.reforge.core.content.UnitDefinition,
        map: MapDefinition,
    ): FactoryFanPlan {
        val defaultPlan = FactoryFanPlan(birth.target, listOf(birth.target))
        if (factory.definition.production?.exitProfile == FactoryExitProfile.NATIVE_SEA) return defaultPlan
        val dx = birth.target.x - birth.position.x
        val dy = birth.target.y - birth.position.y
        val dist = kotlin.math.hypot(dx, dy)
        if (dist <= 1e-4) return defaultPlan
        val dirX = dx / dist
        val dirY = dy / dist
        val rightX = -dirY
        val rightY = dirX

        val shape = product.movementCollision
        val prodR = maxOf(4.0, shape.boundingRadius)
        val collisionMap = state.buildingTerrain?.collisionMap ?: map
        val moveType = product.movement.type
        val terrainGrid = HullTerrainGrid.authoritative(collisionMap, moveType)
        val spatialLayer = if (UnitLocomotion.isUnderwater(product, 0.0)) SpatialLayer.SUBMERGED else SpatialLayer.SURFACE

        if (shape is MovementCollisionShape.Rectangle) {
            val width = shape.capRadius * 2.0
            val length = shape.boundingRadius * 2.0
            // Permeable lane spacing (>= 2.15 * width leaves a > width navigable corridor between
            // parked hulls so large multi-factory no-rally streams glide smoothly to outer shells).
            val latStep = maxOf(width * 2.15, width + maxOf(24.0, width * 0.85))
            val rankStep = maxOf(length + maxOf(18.0, width * 0.65), length * 1.40)
            val maxShell = 22
            val claimScanR = maxOf(520.0, (maxShell + 3) * maxOf(latStep, rankStep) * 1.5)
            val claimScanR2 = claimScanR * claimScanR
            val claimedTargets = ArrayList<Position>(64)
            for (u in state.units.values) {
                if (!u.alive || u.carriedBy != null || u.definition.building != null) continue
                val mt = u.moveTarget ?: continue
                if (ScreenPlane.distanceSquared(mt, birth.target) <= claimScanR2) {
                    claimedTargets.add(mt)
                }
            }
            val minClaimSepSq = (minOf(latStep, rankStep) * 0.82).let { it * it }
            fun berthOpen(cand: Position, minUnitClearance: Double): Boolean {
                if (!MapBounds.containsHull(map, cand, birth.heading, shape)) return false
                if (!UnitContact.poseFits(shape, cand, birth.heading, terrainGrid)) return false
                val q = prodR + maxOf(40.0, latStep)
                state.spatialIndex.forEachInBoundsUnordered(
                    spatialLayer, cand.x - q, cand.x + q, cand.y - q, cand.y + q,
                ) { occupant ->
                    if (occupant.alive && occupant.carriedBy == null && occupant.definition.building == null &&
                        UnitContact.poseClearance(
                            shape, cand, birth.heading, occupant.definition.movementCollision, occupant.position, occupant.heading,
                        ) < minUnitClearance
                    ) return false
                    false
                }
                for (i in 0 until claimedTargets.size) {
                    if (ScreenPlane.distanceSquared(claimedTargets[i], cand) < minClaimSepSq) return false
                }
                return true
            }
            // First unit / empty staging anchor always uses exact birth.target (preserves lone-unit equivalence).
            if (berthOpen(birth.target, minUnitClearance = 3.0)) return defaultPlan
            val outerClearance = maxOf(14.0, width * 0.5)
            // Ensure the doorway-clearing intermediate waypoint sits fully clear of the entire
            // adjacent factory row (including waypoint handoff radius) before the capsule turns
            // sideways toward an outer flank slot.
            val doorClear = maxOf(dist, factory.definition.radius + prodR + 24.0)
            val doorExit = Position(birth.position.x + dirX * doorClear, birth.position.y + dirY * doorClear)
            val doorExitFits = UnitContact.poseFits(shape, doorExit, birth.heading, terrainGrid)
            fun makePlan(cand: Position): FactoryFanPlan {
                val wps = if (doorExitFits && ScreenPlane.distanceSquared(doorExit, cand) > 16.0) {
                    listOf(doorExit, cand)
                } else {
                    listOf(cand)
                }
                return FactoryFanPlan(cand, wps)
            }
            fun trySlot(rank: Int, col: Int): FactoryFanPlan? {
                val along = rank * rankStep
                val signs = if (col == 0) intArrayOf(0) else intArrayOf(1, -1)
                for (sign in signs) {
                    if (rank == 0 && col == 0) continue
                    val lat = col * latStep * sign
                    val cand = Position(
                        birth.target.x + dirX * along + rightX * lat,
                        birth.target.y + dirY * along + rightY * lat,
                    )
                    if (berthOpen(cand, outerClearance)) return makePlan(cand)
                }
                return null
            }
            // Pass 1: Expanding forward fan shells (0 <= rank <= maxShell, 0 <= col <= rank + 4).
            // Try parallel lateral berths on front ranks before stepping deeper straight ahead.
            for (shell in 1..maxShell) {
                val minRankForCol = (shell - 4).coerceAtLeast(0)
                for (rank in minRankForCol until shell) {
                    trySlot(rank, shell)?.let { return it }
                }
                for (col in 0..shell) {
                    trySlot(shell, col)?.let { return it }
                }
            }
            // Pass 2: Wider flank & rear fallback when the forward cone is constrained by terrain/map border.
            for (rank in 0..maxShell) {
                for (col in (rank + 5)..maxShell) {
                    trySlot(rank, col)?.let { return it }
                }
            }
            for (rank in -1 downTo -6) {
                for (col in 1..maxShell) {
                    trySlot(rank, col)?.let { return it }
                }
            }
            return defaultPlan
        }

        if (shape !is MovementCollisionShape.Circle) return defaultPlan
        // Permeable fan spacing (>= 4.3 * R leaves a > 2R navigable lane between staged units so
        // trailing rings glide through inner rings without building a doorway dam).
        val slotSpacing = maxOf(prodR * 4.3, 24.0)
        val occupiedR2 = (slotSpacing * 0.72) * (slotSpacing * 0.72)
        val doorClear = minOf(dist * 0.55, factory.definition.radius + prodR + 6.0)
        val baseArcR = maxOf(dist - doorClear, prodR * 3.5)
        val maxCircleRings = 20
        val circleClaimR = maxOf(320.0, baseArcR + (maxCircleRings + 2) * slotSpacing)
        val circleClaimR2 = circleClaimR * circleClaimR
        val claimedTargets = state.units.values.mapNotNull { u ->
            if (!u.alive || u.carriedBy != null || u.definition.building != null) null
            else u.moveTarget?.takeIf { ScreenPlane.distanceSquared(it, birth.target) <= circleClaimR2 }
        }

        fun isUnitClear(cand: Position): Boolean {
            val q = slotSpacing
            state.spatialIndex.forEachInBoundsUnordered(
                spatialLayer, cand.x - q, cand.x + q, cand.y - q, cand.y + q,
            ) { occupant ->
                if (occupant.alive && occupant.carriedBy == null && occupant.definition.building == null) {
                    val minSep = prodR + UnitContact.boundingRadius(occupant.definition.movementCollision) + 2.5
                    if (ScreenPlane.distanceSquared(occupant.position, cand) < minSep * minSep) return false
                }
                false
            }
            for (i in claimedTargets.indices) {
                if (ScreenPlane.distanceSquared(claimedTargets[i], cand) < occupiedR2) return false
            }
            return true
        }

        fun isSlotOpen(cand: Position): Boolean {
            if (!MapBounds.containsHull(map, cand, birth.heading, product.movementCollision)) return false
            if (!UnitContact.poseFits(product.movementCollision, cand, birth.heading, terrainGrid)) return false
            return isUnitClear(cand)
        }

        // First unit / empty staging anchor always uses exact birth.target (100% preserves single-unit & building-crossing exits).
        if (isUnitClear(birth.target)) return defaultPlan

        val doorExit = Position(birth.position.x + dirX * doorClear, birth.position.y + dirY * doorClear)
        val maxAngleRad = Math.toRadians(60.0)
        for (ring in 0..maxCircleRings) {
            val r = baseArcR + ring * slotSpacing
            val dTheta = maxOf(0.16, slotSpacing / maxOf(r, slotSpacing))
            val maxSteps = kotlin.math.floor(maxAngleRad / dTheta).toInt().coerceAtLeast(1)
            val stepOrder = (0..maxSteps).toList()
            for (step in stepOrder) {
                val signs = if (step == 0) intArrayOf(0) else intArrayOf(1, -1)
                for (sign in signs) {
                    val theta = step * dTheta * sign
                    val c = kotlin.math.cos(theta)
                    val s = kotlin.math.sin(theta)
                    val cand = Position(
                        doorExit.x + (dirX * c + rightX * s) * r,
                        doorExit.y + (dirY * c + rightY * s) * r,
                    )
                    if (!isSlotOpen(cand)) continue
                    return FactoryFanPlan(cand, listOf(cand))
                }
            }
        }
        return defaultPlan
    }

    /**
     * When a sea factory continuously produces slender ships without a rally point and an earlier
     * sibling ship from the SAME factory has already completed departure and parked on [birth.target],
     * selects an open side-by-side parallel berth aligned with [birth.heading] so ships fan out cleanly
     * without clogging the slipway (preserving 100% of initial `birth.target` departure invariants).
     */
    private fun selectSeaFactoryParallelBerth(
        state: StepState,
        factory: MutableUnit,
        birth: FactoryBirth,
        product: com.rustedwarfare.reforge.core.content.UnitDefinition,
        map: MapDefinition,
    ): Position? {
        val shape = product.movementCollision as? MovementCollisionShape.Rectangle ?: return null
        val bTerrain = state.buildingTerrain
        val siblingParkedAtExit = state.units.values.any { u ->
            u.alive && u.carriedBy == null &&
                u.productionOrigin?.producerId == factory.unitId &&
                u.birthRemaining == 0f &&
                u.moveTarget == null && u.tasks.isEmpty() &&
                (bTerrain == null || !BuildingOverlapEscape.overlapsProducerFootprint(map, bTerrain, u, factory)) &&
                ScreenPlane.distanceSquared(u.position, birth.target) <= maxOf(shape.boundingRadius * 1.35, 68.0).let { it * it }
        }
        if (!siblingParkedAtExit) return null
        val dx = birth.target.x - birth.position.x
        val dy = birth.target.y - birth.position.y
        val dist = kotlin.math.hypot(dx, dy)
        val fwd = if (dist > 1e-4) Position(dx / dist, dy / dist) else ScreenPlane.displacement(birth.heading, 1.0)
        val rightX = -fwd.y
        val rightY = fwd.x
        val width = shape.capRadius * 2.0
        val length = shape.boundingRadius * 2.0
        val latStep = maxOf(width * 2.2 + 12.0, width + 22.0)
        val rankStep = length + maxOf(14.0, width * 0.6)
        val factorySouth = factory.definition.building?.let { b ->
            val cells = BuildingTerrain.footprint(map, factory.position, b.footprint, b.anchor)
            (cells.maxOfOrNull { it.second }?.plus(1)?.times(map.tileHeight))?.toDouble()
        } ?: (factory.position.y + factory.definition.radius)
        val baseAlong = maxOf(0.0, (factorySouth + length + 24.0) - birth.target.y)
        val collisionMap = state.buildingTerrain?.collisionMap ?: map
        val terrainGrid = HullTerrainGrid.authoritative(collisionMap, product.movement.type)
        val spatialLayer = if (UnitLocomotion.isUnderwater(product, 0.0)) SpatialLayer.SUBMERGED else SpatialLayer.SURFACE
        val claimedBerths = state.units.values.flatMap { u ->
            if (!u.alive || u.carriedBy != null || u.productionOrigin?.producerId != factory.unitId) {
                emptyList()
            } else {
                buildList {
                    for (t in u.tasks) t.target?.let(::add)
                    u.moveTarget?.let(::add)
                    u.landingMember?.group?.click?.let(::add)
                    if (u.moveTarget == null && u.moveArrival != null) add(u.position)
                }
            }
        }
        for (rank in 0..4) {
            val along = baseAlong + rank * rankStep
            for (col in 0..4) {
                val signs = if (col == 0) intArrayOf(0) else intArrayOf(-1, 1)
                for (sign in signs) {
                    if (rank == 0 && col == 0) continue
                    val cand = Position(
                        birth.target.x + fwd.x * along + rightX * (col * latStep * sign),
                        birth.target.y + fwd.y * along + rightY * (col * latStep * sign),
                    )
                    if (!MapBounds.containsHull(map, cand, birth.heading, shape)) continue
                    if (!UnitContact.poseFits(shape, cand, birth.heading, terrainGrid)) continue
                    val q = shape.boundingRadius + 40.0
                    val near = state.spatialIndex.queryBounds(spatialLayer, cand.x - q, cand.x + q, cand.y - q, cand.y + q)
                    val unitClear = near.none { other ->
                        other.alive && other.carriedBy == null && other.definition.building == null &&
                            UnitContact.poseClearance(shape, cand, birth.heading, other.definition.movementCollision, other.position, other.heading) < 4.0
                    }
                    if (!unitClear) continue
                    if (claimedBerths.any { ScreenPlane.distanceSquared(it, cand) < (latStep * 0.8) * (latStep * 0.8) }) continue
                    return cand
                }
            }
        }
        return null
    }

    private fun factoryStagingGroup(
        state: StepState,
        input: Scenario,
        factory: MutableUnit,
        birth: FactoryBirth,
        product: com.rustedwarfare.reforge.core.content.UnitDefinition,
        world: WorldHandle,
    ): GroupMoveRequest {
        val existing = state.factoryStagingGroups[factory.unitId]
        // Reuse stable staging cluster identity per (factory.unitId, owner) so alternating exits
        // (e.g. CUSTOM_MECH productionSide flips) and mixed product sizes share ONE cluster identity.
        if (existing != null && existing.actor == factory.ownerPlayerId) {
            return existing
        }
        val dx = birth.target.x - birth.position.x
        val dy = birth.target.y - birth.position.y
        val dist = kotlin.math.hypot(dx, dy)
        val isCircle = product.movementCollision is MovementCollisionShape.Circle
        val hasCircleCore = isCircle || product.hardCoreCollision is MovementCollisionShape.Circle
        val corridor = if (dist > 1e-4 && hasCircleCore) {
            val dirX = dx / dist
            val dirY = dy / dist
            val prodR = maxOf(4.0, product.movementCollision.boundingRadius)
            val clearDist = if (isCircle) {
                minOf(maxOf(0.0, dist - maxOf(14.0, prodR * 2.2)), factory.definition.radius + prodR * 1.4)
            } else {
                minOf(maxOf(0.0, dist - 10.0), factory.definition.radius + prodR * 0.9)
            }
            val halfWidth = maxOf(prodR * 1.6, 10.0)
            val minSettleAlong = minOf(
                clearDist,
                maxOf(0.0, factory.definition.radius + if (isCircle) prodR else prodR * 0.65),
            )
            NoParkingCorridor(
                originX = birth.position.x,
                originY = birth.position.y,
                dirX = dirX,
                dirY = dirY,
                clearDist = clearDist,
                halfWidth = halfWidth,
                minSettleAlong = minSettleAlong,
            )
        } else null
        val maxRadii = mutableMapOf<com.rustedwarfare.reforge.core.content.MovementType, Double>()
        maxRadii[product.movement.type] = product.movementCollision.boundingRadius
        factory.definition.production?.unitTypeIds?.forEach { typeId ->
            val def = input.unitDefinitions[typeId] ?: return@forEach
            val mt = def.movement.type
            val r = def.movementCollision.boundingRadius
            val prev = maxRadii[mt]
            if (prev == null || r > prev) maxRadii[mt] = r
        }
        val created = GroupMoveRequest(
            world = world,
            completedStep = state.stepIndex,
            actor = factory.ownerPlayerId,
            click = birth.target,
            members = emptySet(),
            maxRadiusByMovement = maxRadii,
            dynamicCluster = true,
            noParkingCorridor = corridor,
        )
        state.factoryStagingGroups[factory.unitId] = created
        return created
    }

    fun sandboxId(ownerPlayerId: String, generation: Long, sequence: Long): String =
        "sandbox:$ownerPlayerId:$generation:$sequence"

    fun sandboxBatchId(ownerPlayerId: String, generation: Long, sequence: Long, index: Int): String =
        "sandbox-batch:$ownerPlayerId:$generation:$sequence:$index"

    internal fun countsForLimit(unit: MutableUnit) =
        unit.alive && !unit.reclaimed && unit.definition.building == null && unit.definition.rules?.noCap != true

    fun scout(state: StepState, input: Scenario, source: MutableUnit, impact: MutableProjectile) {
        check(impact.sourceUnitId == source.unitId)
        val owner = source.ownerPlayerId
        val pending = state.productionLedger?.queuedUnitCount(owner) { input.unitDefinitions[it]?.rules?.noCap != true } ?: 0
        var counted = pending
        var total = pending
        for (unit in state.units.values) {
            if (unit.ownerPlayerId != owner || !unit.alive || unit.reclaimed) continue
            total++
            if (countsForLimit(unit)) counted++
        }
        if (counted > ScoutBotRules.OFFLINE_UNIT_CAP + 300 || total > ScoutBotRules.OFFLINE_UNIT_CAP + 25000) return
        val identity = nextIdentity(state)
        val id = "scout:$owner:${impact.objectId}"
        val origin = ScoutOrigin(source.unitId, impact.objectId)
        val payloadTypeId = checkNotNull(impact.scoutPayload) {
            "Ground-launch impact projectile must carry its explicit payloadUnitTypeId"
        }.payloadUnitTypeId
        val scoutDefinition = input.unitDefinitions.getValue(payloadTypeId)
        val authMap = state.buildingTerrain?.collisionMap ?: input.map
        val landingBlocking = authMap.hoverBlocking
        val mapW = input.map.widthTiles.toDouble() * input.map.tileWidth
        val mapH = input.map.heightTiles.toDouble() * input.map.tileHeight
        val rawCol = MapBounds.cell(impact.position.x, input.map.tileWidth, input.map.widthTiles)
        val rawRow = MapBounds.cell(impact.position.y, input.map.tileHeight, input.map.heightTiles)
        val resolvedLanding: Position? = if (!landingBlocking.isBlocked(rawCol, rawRow)) {
            impact.position
        } else {
            var best: Position? = null
            var bestDist2 = Double.POSITIVE_INFINITY
            for (ring in 1..4) {
                for (dr in -ring..ring) {
                    for (dc in -ring..ring) {
                        if (kotlin.math.abs(dc) != ring && kotlin.math.abs(dr) != ring) continue
                        val c = rawCol + dc
                        val r = rawRow + dr
                        if (c !in 0 until input.map.widthTiles || r !in 0 until input.map.heightTiles) continue
                        if (landingBlocking.isBlocked(c, r)) continue
                        val cand = Position((c + 0.5) * input.map.tileWidth, (r + 0.5) * input.map.tileHeight)
                        if (!MapBounds.contains(mapW, mapH, cand, scoutDefinition.radius)) continue
                        val d2 = ScreenPlane.distanceSquared(impact.position, cand)
                        if (d2 < bestDist2) {
                            bestDist2 = d2
                            best = cand
                        }
                    }
                }
                if (best != null) break
            }
            best
        }
        if (resolvedLanding == null) {
            state.pendingEvents += Event("unit-action-launch-blocked", source.unitId)
            return
        }
        val unit = create(input, UnitSpawn(id, owner, payloadTypeId, resolvedLanding,
            ScreenPlane.normalize(impact.heading), 0.0), identity.objectId, identity.updateKey, scoutOrigin = origin)
        unit.nativeTransportPlacement = !MapBounds.contains(mapW, mapH, unit.position, unit.definition.radius)
        if (unit.nativeTransportPlacement) state.hasVisibilityMetadataUnits = true
        registerUnit(state, input, unit, identity)
        state.pendingEvents += Event("scout-bot-spawned", id)
    }

    fun spawnModUnit(state: StepState, input: Scenario, owner: String, type: String, position: Position, heading: Double,
                     height: Double = 0.0): MutableUnit? {
        val identity = nextIdentity(state)
        val def = input.unitDefinitions.getValue(type)
        val spawn = UnitSpawn("mod/${identity.serial}/${identity.objectId}", owner, type, position,
            ScreenPlane.normalize(heading), height + (def.movement.flight?.startingHeightOffset ?: def.fixedUnderwaterTarget?.height ?: 0.0))
        val child = create(input, spawn, identity.objectId, identity.updateKey)
        if (!UnitAttachments.containsChild(state.units, child, input.map)) return null
        registerUnit(state, input, child, identity)
        if (def.attachmentLayout != null) UnitAttachments.initialize(state, input, child)
        return child
    }

    fun sandbox(state: StepState, input: Scenario, command: SandboxCommand.Spawn,
                id: String): MutableUnit {
        val definition = input.unitDefinitions.getValue(command.typeId)
        check(id !in state.units) { "Sandbox identity must be new" }
        val identity = nextIdentity(state)
        val unit = create(input, UnitSpawn(id, command.ownerPlayerId, command.typeId, command.position,
            ScreenPlane.normalize(command.heading), definition.movement.flight?.startingHeightOffset
                ?: definition.fixedUnderwaterTarget?.height ?: 0.0), identity.objectId, identity.updateKey)
        if (command.state == SandboxInitialState.DAMAGED) unit.health = checkNotNull(definition.maximumHealth) / 2.0
        registerUnit(state, input, unit, identity)
        if (unit.definition.attachmentLayout != null && !unit.exhibitionPedestal) {
            UnitAttachments.initialize(state, input, unit)
        }
        return unit
    }

    /** Registers an unfinished site against the caller's prepared payment, without publishing a world step. */
    fun construction(state: StepState, input: Scenario, ownerPlayerId: String, typeId: String,
                     position: Position, nonce: String,
                     paidLedger: ProductionLedger = checkNotNull(state.productionLedger)): ConstructionRegistration {
        val id = "constructed:$ownerPlayerId:$nonce"
        check(id !in state.units) { "Construction identity must be new in this world" }
        val definition = input.unitDefinitions.getValue(typeId)
        val identity = nextIdentity(state)
        val unit = create(input, UnitSpawn(id, ownerPlayerId, typeId, position, 0.0,
            definition.movement.flight?.startingHeightOffset ?: 0.0), identity.objectId, identity.updateKey,
            constructionProgress = 0f)
        registerUnit(state, input, unit, identity, paidLedger)
        // Generic mounts come online only when the site finishes. Cancelling a foundation cannot yield units.
        if (unit.definition.attachmentLayout?.generic == false && !unit.exhibitionPedestal) {
            UnitAttachments.initialize(state, input, unit)
        }
        return ConstructionRegistration(unit, checkNotNull(state.productionLedger), state.ordinaryUpgrades)
    }

    private data class Identity(val objectId: Long, val updateKey: String, val nextObjectId: Long, val serial: Long)

    private fun nextIdentity(state: StepState): Identity {
        val objectId = state.nextObjectId
        val nextObjectId = Math.addExact(state.nextObjectId, 1L)
        val serial = Math.incrementExact(state.lastBirthSerial)
        val updateKey = "~produced/" + serial.toString().padStart(20, '0')
        check(state.units.values.lastOrNull()?.updateKey?.let { it < updateKey } != false)
        return Identity(objectId, updateKey, nextObjectId, serial)
    }

    private fun resolveTeamId(players: List<Player>, ownerPlayerId: String): String? =
        com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.resolveTeamId(ownerPlayerId, players)

    private fun create(input: Scenario, spawn: UnitSpawn, objectId: Long?, updateKey: String = spawn.unitId,
                       origin: ProducedOrigin? = null, birthRemaining: Float = 0f,
                       constructionProgress: Float = 1f, scoutOrigin: ScoutOrigin? = null): MutableUnit {
        val definition = input.unitDefinitions.getValue(spawn.typeId)
        return MutableUnit(
            unitId = spawn.unitId,
            ownerPlayerId = spawn.ownerPlayerId,
            typeId = spawn.typeId,
            definition = definition,
            position = spawn.position,
            heading = spawn.heading,
            height = spawn.height,
            objectId = objectId,
            updateKey = updateKey,
            birthRemaining = birthRemaining,
            builderRuntime = BuilderRuntime.initial(definition, constructionProgress),
            specialRuntime = SpecialSystemsRuntime.initial(
                definition = definition,
                position = spawn.position,
                heading = spawn.heading,
                productionOrigin = origin,
                scoutOrigin = scoutOrigin,
                immortalTarget = spawn.immortalTarget,
                exhibitionPedestal = spawn.exhibitionPedestal,
                pacifistShowcase = spawn.pacifistShowcase,
                exhibitionHoldPosition = spawn.exhibitionHoldPosition,
                exhibitionKeepAlive = spawn.exhibitionKeepAlive,
            ),
            ownerTeamId = resolveTeamId(input.players, spawn.ownerPlayerId),
        ).apply {
            ownerTeamResolved = true
        }
    }

    private fun register(state: StepState, input: Scenario, spawn: UnitSpawn, objectId: Long?,
                         updateKey: String = spawn.unitId, origin: ProducedOrigin? = null, birthRemaining: Float = 0f,
                         identity: Identity? = null,
                         beforeInsert: (MutableUnit) -> Unit = {}): MutableUnit {
        check(spawn.unitId !in state.units) { "Unit identity must be new in this world" }
        val unit = create(input, spawn, objectId, updateKey, origin, birthRemaining)
        beforeInsert(unit)
        registerUnit(state, input, unit, identity)
        return unit
    }

    private fun registerUnit(state: StepState, input: Scenario, unit: MutableUnit, identity: Identity?,
                             paidLedger: ProductionLedger? = state.productionLedger) {
        check(unit.unitId !in state.units) { "Unit identity must be new in this world" }
        unit.worldId = state.activeSubWorldId
        val rules = unit.definition.rules
        if (unit.attachment == null && rules?.neutral == true) {
            unit.ownerPlayerId = if (rules.bug || rules.aggressive) "neutral_hostile" else "neutral_passive"
            unit.ownerTeamId = null
            unit.clearOriginsForFork(clearProduction = true, clearScout = true)
        }
        val isSystemNeutral = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(unit.ownerPlayerId)
        val baseLedger = if (isSystemNeutral) paidLedger else unit.definition.production?.let { producer ->
            checkNotNull(paidLedger).register(unit.unitId,
                FactoryProductionSpec(unit.ownerPlayerId, producer.unitTypeIds.associateWith {
                    val base = checkNotNull(input.unitDefinitions.getValue(it).build)
                    unit.definition.buildOptions[it]?.creditPrice()?.let { price -> base.copy(price = price) } ?: base
                }, unit.definition.upgrades?.actions.orEmpty()))
        } ?: paidLedger
        val ledger = if (!isSystemNeutral && baseLedger != null && state.ordinaryUpgrades != null &&
            unit.definition.production == null && unit.definition.upgrades != null
        ) {
            state.ordinaryUpgrades!!.register(unit.unitId, unit.ownerPlayerId, unit.definition, baseLedger)
        } else baseLedger
        val terrain = if (unit.definition.building == null || unit.attachment != null) state.buildingTerrain else
            BuildingTerrain.fromLive(input.map, state.units.values + unit, state.buildingTerrain)
        Transport.refreshTerrain(unit, input.map)
        unit.overLiquid = input.map.isLiquid(
            MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles),
            MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles),
        )
        state.units[unit.unitId] = unit
        state.slots.bind(unit, input.players)
        if (unit.definition.modActions != null) state.enrollModUnit(unit, preplaced = identity == null)
        state.spatialIndex.insert(unit)
        state.productionLedger = ledger
        if (rules?.balances?.emptyEnergy == true) unit.energy = 0f
        if (rules != null) state.reserveResources(unit)
        state.buildingTerrain = terrain
        identity?.let {
            state.nextObjectId = it.nextObjectId
            state.lastBirthSerial = it.serial
        }
    }
}
