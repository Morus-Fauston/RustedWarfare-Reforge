package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.core.knowledge.CellKnowledge
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.sim.*
import kotlinx.serialization.json.*

internal class CoreAdapter(private val input: LoadedScenario) : AutoCloseable {
    private val context = when (val result = SimulationContext.initialize(input.core)) {
        is InitResult.Accepted -> result.context
        is InitResult.Rejected -> throw CoreFailure("Initialization rejected: ${result.error}")
    }
    private val coordNamesByShape = HashMap<Pair<Int, Int>, Array<String>>()
    private val cellJsonByValue = HashMap<CellKnowledge, JsonObject>()
    private val knowledgeJsonByObserver = HashMap<String, Pair<KnowledgeSnapshot, JsonObject>>()

    private fun knowledgeJson(observerId: String, knowledge: KnowledgeSnapshot): JsonObject {
        val prev = knowledgeJsonByObserver[observerId]
        if (prev != null) {
            val snap = prev.first
            if (snap === knowledge || (
                    snap.worldId == knowledge.worldId &&
                    snap.playerId == knowledge.playerId &&
                    snap.width == knowledge.width &&
                    snap.height == knowledge.height &&
                    snap.revision == knowledge.revision &&
                    snap.cells == knowledge.cells
                )
            ) {
                return prev.second
            }
        }
        val names = coordNamesByShape.getOrPut(knowledge.width to knowledge.height) {
            Array(knowledge.width * knowledge.height) { idx ->
                "c${idx % knowledge.width}r${idx / knowledge.width}"
            }
        }
        val cellsList = knowledge.cells
        val cellEntries = LinkedHashMap<String, JsonElement>(cellsList.size * 4 / 3 + 1)
        for (index in cellsList.indices) {
            val cell = cellsList[index]
            val encodedCell = cellJsonByValue.getOrPut(cell) {
                obj(
                    "visible" to b(cell.visible),
                    "lastKnownBlocked" to cell.lastKnownBlocked?.let(::b),
                    "lastKnownGroundGid" to cell.lastKnownGroundGid?.let(::n),
                )
            }
            cellEntries[names[index]] = encodedCell
        }
        val encoded = obj(
            "width" to n(knowledge.width),
            "height" to n(knowledge.height),
            "revision" to n(knowledge.revision),
            "cells" to JsonObject(cellEntries),
        )
        knowledgeJsonByObserver[observerId] = knowledge to encoded
        return encoded
    }
    fun initial(): Observation = initialSample().also(::validateInitial)
    fun initialSample(): Observation = context.observe()
    fun validateInitial(observation: Observation) {
        val expected = input.core.units.associateBy { it.unitId }
        fun verify(path: String, wanted: Any?, actual: Any?) {
            if (wanted != actual) throw CoreFailure("Initial $path expected $wanted, got $actual")
        }
        verify("scenarioId", input.core.scenarioId, observation.scenarioId)
        verify("simulationTime", 0.0, observation.simulationTime)
        verify("units.size", expected.size, observation.units.size)
        verify("events.size", 0, observation.events.size)
        verify("actionResults.size", 0, observation.actionResults.size)
        for (actual in observation.units) {
            val id = actual.unitId
            val spawn = expected[id] ?: throw CoreFailure("Initial units expected ${expected.keys}, got $id")
            verify("$id.ownerPlayerId", spawn.ownerPlayerId, actual.ownerPlayerId)
            verify("$id.typeId", spawn.typeId, actual.typeId)
            verify("$id.position", spawn.position, actual.position)
            verify("$id.heading", spawn.heading, actual.heading)
            verify("$id.speed", 0.0, actual.speed)
            verify("$id.angularVelocity", 0.0, actual.angularVelocity)
            verify("$id.moveTarget", null, actual.moveTarget)
            verify("$id.pathPoints.size", 0, actual.pathPoints.size)
            verify("$id.movementState", MovementState.IDLE, actual.movementState)
        }
    }
    fun submit(value: JsonObject): ActionResult {
        val id = value.id("actionId")
        val actor = value.id("actor")
        val unit = value.id("unitId")
        // Submit at the current explicit boundary; preserve file order and the core's permission checks.
        val action = when (value.text("kind")) {
            "unit-action" -> UnitAction(id, actor, unit, value.id("actionName"), context.world,
                value.required("cancelQueued").jsonPrimitive.boolean, target = value["target"]?.let { position(it.jsonObject) })
            "load" -> LoadAction(
                id, actor, unit, value.id("targetUnitId"), LoadDirection.valueOf(value.text("direction")), context.world,
                append = value["append"]?.jsonPrimitive?.boolean ?: false,
            )
            "unload" -> UnloadAction(
                id, actor, unit, value.required("unloading").jsonPrimitive.boolean, context.world,
                target = value["target"]?.takeIf { it != JsonNull }?.let { position(it.jsonObject) },
                append = value["append"]?.jsonPrimitive?.boolean ?: false,
            )
            "submarine-depth" -> SubmarineDepthAction(id, actor, unit, value.required("surface").jsonPrimitive.boolean, context.world)
            "amphibious-flight" -> AmphibiousFlightAction(id, actor, unit, value.required("flying").jsonPrimitive.boolean, context.world)
            "move" -> MoveAction(
                id, actor, unit, position(value.objectAt("target")), context.world,
                cohortEscort = value["cohortEscort"]?.jsonPrimitive?.boolean ?: false,
                append = value["append"]?.jsonPrimitive?.boolean ?: false,
            )
            "attack-move" -> AttackMoveAction(
                id, actor, unit, position(value.objectAt("target")), context.world,
                cohortEscort = value["cohortEscort"]?.jsonPrimitive?.boolean ?: false,
                append = value["append"]?.jsonPrimitive?.boolean ?: false,
            )
            "guard" -> GuardAction(
                id, actor, unit,
                target = value["target"]?.takeIf { it != JsonNull }?.let { position(it.jsonObject) },
                targetUnitId = value["targetUnitId"]?.takeIf { it != JsonNull }?.let { value.id("targetUnitId") },
                world = context.world,
                cohortEscort = value["cohortEscort"]?.jsonPrimitive?.boolean ?: false,
                append = value["append"]?.jsonPrimitive?.boolean ?: false,
            )
            "build" -> BuildAction(id, actor, unit, value.id("buildingTypeId"), position(value.objectAt("target")),
                value.id("buildingNonce"), context.world, append = value.required("append").jsonPrimitive.boolean)
            "stop" -> StopAction(id, actor, unit, context.world)
            "select" -> SelectAction(id, actor, unit, context.world)
            "produce" -> ProduceAction(id, actor, unit, value.id("productionTypeId"), value.id("unitNonce"), context.world)
            "cancel-production" -> CancelProductionAction(id, actor, unit, value.id("productionTypeId"), context.world)
            "attack" -> AttackAction(
                id, actor, unit, value.id("targetUnitId"), context.world,
                append = value["append"]?.jsonPrimitive?.boolean ?: false,
            )
            "patrol" -> PatrolAction(
                id, actor, unit, position(value.objectAt("target")), value.required("append").jsonPrimitive.boolean, context.world,
                cohortEscort = value["cohortEscort"]?.jsonPrimitive?.boolean ?: false,
            )
            "upgrade" -> UpgradeAction(id, actor, unit, value.id("upgradeId"), context.world)
            "cancel-upgrade" -> CancelUpgradeAction(id, actor, unit, value.id("upgradeId"), context.world)
            "repair" -> RepairUnitAction(id, actor, unit, value.id("targetUnitId"), context.world,
                append = value.required("append").jsonPrimitive.boolean)
            "reclaim" -> ReclaimUnitAction(id, actor, unit, value.id("targetUnitId"), context.world,
                append = value.required("append").jsonPrimitive.boolean)
            "resume-construction" -> ResumeConstructionAction(id, actor, unit, value.id("targetUnitId"), context.world,
                append = value.required("append").jsonPrimitive.boolean)
            else -> throw InputError("Unsupported action")
        }
        return context.submit(action)
    }
    fun advance(step: Step) = context.advance(step)
    fun observe() = context.observe()
    // The host archive labels these as player views; all fields come from the authorized core DTO.
    fun playerViews(): JsonObject? = input.scenarioDocument["automaticVision"]?.jsonObject?.let { rules ->
        JsonObject(rules.arrayAt("observers").associate { observer ->
            val id = observer.jsonPrimitive.content
            val view = context.observePlayer(context.world, id)
            val capabilities = if (input.core.combatContract == null && input.core.economyContract == null) emptyMap() else mapOf(
                "units" to array(view.units.map { it.json(true) }), "balance" to view.balance?.let(::n),
                "credits" to view.credits?.let(::n),
                "factoryQueues" to JsonObject(view.factoryQueues.associate { it.factoryId to array(it.items.map { item -> obj("typeId" to s(item.typeId), "progress" to n(item.progress)) }) }),
                "upgradeQueues" to JsonObject(view.upgradeQueues.associate { it.unitId to array(it.items.map { item -> obj("actionKey" to s(item.actionKey), "targetTypeId" to s(item.targetTypeId), "progress" to n(item.progress)) }) }))
            // Every sample describes the current authorized projection, including an empty result.
            // A factory can introduce the first named weapon after the initial world was archived.
            val namedWeapons = mapOf(
                "weapons" to array(view.weapons.map { it.json() }),
                "projectiles" to array(view.projectiles.map { obj("token" to s(it.token), "multiplicity" to n(it.multiplicity),
                    "appearance" to s(it.appearance.name),
                    "position" to it.position.json(), "heading" to n(it.heading), "height" to n(it.height),
                    "parentToken" to it.parentToken?.let(::s), "areaRadius" to it.areaRadius?.let(::n),
                    "lightning" to it.lightning?.json(), "beam" to it.beam?.json()) }),
                "projectileEvents" to array(view.projectileEvents.map { it.json() }))
            id to JsonObject(obj("playerId" to s(view.playerId), "worldId" to s(view.worldId),
                "stepIndex" to n(view.stepIndex), "simulationTime" to n(view.simulationTime),
                "visibleUnitIds" to array(view.units.map { s(it.unitId) }),
                "actionResults" to array(view.actionResults.map { it.json() }),
                "events" to array(view.events.map { it.json() }),
                "knowledge" to view.knowledge?.let { knowledge -> knowledgeJson(id, knowledge) }).toMutableMap().apply {
                        capabilities.forEach { (key, value) -> put(key, value ?: JsonNull) }
                        putAll(namedWeapons)
                    })
        })
    }
    fun reopen(): Observation {
        when (val result = context.reopen(input.core)) {
            is InitResult.Accepted -> Unit
            is InitResult.Rejected -> throw CoreFailure("Reopen rejected: ${result.error}")
        }
        return initial()
    }
    override fun close() { context.close() }
}

internal fun Position.json() = obj("x" to n(x), "y" to n(y))
internal fun LightningSegment.json() = obj("end" to end.json(), "endHeight" to n(endHeight))
internal fun Event.json() = obj("kind" to s(kind), "unitId" to unitId?.let(::s))
internal fun ActionResult.json(): JsonObject = when (this) {
    is ActionResult.Accepted -> obj("actionId" to s(actionId), "status" to s("accepted"),
        "queuedForStep" to queuedForStep?.let(::n), "events" to array(events.map { it.json() }))
    is ActionResult.Rejected -> obj("actionId" to s(actionId), "status" to s("rejected"),
        "error" to obj("code" to s(error.code), "message" to s(error.message)))
}
internal fun Observation.json(): JsonObject = JsonObject(obj(
    "sampleId" to s(sampleId), "worldId" to s(worldId), "scenarioId" to s(scenarioId),
    "stepIndex" to n(stepIndex), "simulationTime" to n(simulationTime),
    "units" to array(units.map { it.json(combat != null || economy != null) }),
    "events" to array(events.map { it.json() }), "actionResults" to array(actionResults.map { it.json() }),
).toMutableMap().apply {
    combat?.let { state ->
        put("combat", obj("frameCounter" to n(state.frameCounter), "nextObjectId" to n(state.nextObjectId),
            "weapons" to array(state.weapons.map { it.json() })))
        put("projectiles", array(projectiles.map { it.json() }))
        put("projectileEvents", array(projectileEvents.map { obj("kind" to s(it.kind),
            "projectile" to it.projectile.json(), "damage" to it.damage?.let(::n),
            "interceptorUnitId" to it.interceptorUnitId?.let(::s)) }))
    }
    reclaimedUnitIds?.let { put("reclaimedUnitIds", array(it.map(::s))) }
    economy?.let { state -> put("economy", obj("balances" to JsonObject(state.balances.mapValues { n(it.value) }),
        "preciseBalances" to state.preciseBalances?.let { JsonObject(it.mapValues { (_, amount) -> n(amount) }) },
        "queues" to JsonObject(state.queuedProduction.mapValues { (_, items) -> array(items.map { item -> obj(
            "typeId" to s(item.typeId), "unitNonce" to s(item.unitNonce), "progress" to n(item.progress), "cost" to n(item.cost), "rate" to n(item.rate)) }) }))) }
    production?.let { state -> put("production", obj("lastBirthSerial" to n(state.lastBirthSerial), "units" to array(state.units.map { item -> obj(
        "unitId" to s(item.unitId), "producerId" to s(item.producerId), "objectId" to n(item.objectId), "birthRemaining" to n(item.birthRemaining)) }))) }
    upgrades?.let { state -> put("upgrades", JsonObject(state.queues.mapValues { (_, items) -> array(items.map { item -> obj(
        "actionKey" to s(item.actionKey), "targetTypeId" to s(item.targetTypeId), "progress" to n(item.progress), "cost" to n(item.cost), "rate" to n(item.rate)) }) })) }
    put("incomeStates", array(incomeStates.map { obj("unitId" to s(it.unitId), "elapsed" to n(it.elapsed)) }))
    construction?.let { state -> put("construction", obj("clock" to n(state.clock),
        "buildings" to array(state.buildings.map { obj("unitId" to s(it.unitId), "objectId" to n(it.objectId),
            "updateKey" to s(it.updateKey), "progress" to n(it.progress)) }),
        "nonces" to JsonObject(state.nonces.mapValues { (_, values) -> array(values.sorted().map(::s)) }),
        "workers" to array(state.workers.map { obj("unitId" to s(it.unitId), "elapsed" to n(it.elapsed),
            "retryTime" to n(it.retryTime), "preparation" to n(it.preparation), "working" to b(it.working),
            "previousTargetActive" to b(it.previousTargetActive), "singleNodePathCount" to n(it.singleNodePathCount),
            "logicalRequestX" to it.logicalRequestX?.let(::n), "logicalRequestY" to it.logicalRequestY?.let(::n),
            "movementRequested" to b(it.movementRequested), "pendingPathNodeCounts" to array(it.pendingPathNodeCounts.map(::n)),
            "consumedPathNodeCounts" to array(it.consumedPathNodeCounts.map(::n)), "qBeforeDispatch" to n(it.qBeforeDispatch)) }))) }
})
internal fun VisibleUnitWeapon.json() = obj("unitId" to s(unitId), "weaponName" to s(weaponName),
    "turretHeading" to n(turretHeading), "pivot" to pivot.json(), "muzzle" to muzzle.json(),
    "cooldown" to cooldown?.let(::n), "warmup" to warmup?.let(::n), "targetUnitId" to targetUnitId?.let(::s))
internal fun UnitWeaponObservation.json() = obj("unitId" to s(unitId), "weaponName" to weaponName?.let(::s),
    "objectId" to n(objectId), "randomCounter" to n(randomCounter), "offset" to offset.json(),
    "targetUnitId" to targetUnitId?.let(::s), "angularVelocity" to n(angularVelocity),
    "pivot" to pivot?.json(), "muzzle" to muzzle?.json(), "cooldown" to n(cooldown),
    "oddShot" to b(oddShot), "warmup" to n(warmup), "turretHeading" to turretHeading?.let(::n),
    "idle" to idle?.let { obj("baseHeading" to n(it.baseHeading), "timer" to n(it.timer),
        "offset" to n(it.offset), "direction" to n(it.direction), "reached" to b(it.reached), "hold" to n(it.hold)) })
internal fun ProjectileObservation.json() = obj("objectId" to n(objectId), "sourceUnitId" to s(sourceUnitId),
    "appearance" to s(appearance.name),
    "sourceWeaponName" to sourceWeaponName?.let(::s), "targetUnitId" to targetUnitId?.let(::s),
    "position" to position.json(), "heading" to n(heading), "remainingLife" to n(remainingLife),
    "offset" to offset.json(), "scatter" to n(scatter), "height" to n(height), "age" to n(age),
    "deflectionHealth" to n(deflectionHealth), "intercepted" to b(intercepted),
    "ground" to ground?.let { obj("targetPosition" to it.targetPosition.json(), "targetHeight" to n(it.targetHeight),
        "verticalSpeed" to n(it.verticalSpeed), "distanceSquared" to it.distanceSquared?.let(::n)) },
    "missile" to missile?.let { obj("speed" to n(it.speed), "reachedApex" to b(it.reachedApex), "rawAz" to n(it.rawAz)) },
    "areaExpansion" to areaExpansion?.let { obj("remaining" to n(it.remaining), "radius" to n(it.radius),
        "hitUnitIds" to array(it.hitUnitIds.map(::s))) }).let { fields ->
        JsonObject((ballistic?.let { fields + ("ballistic" to obj("speed" to n(it.speed),
            "reachedApex" to b(it.reachedApex), "rawAz" to n(it.rawAz))) } ?: fields) +
            (lightning?.let { mapOf("lightning" to it.json()) } ?: emptyMap()) +
            (beam?.let { mapOf("beam" to it.json()) } ?: emptyMap()))
    }
internal fun VisibleProjectileEvent.json() = obj("token" to s(token), "kind" to s(kind), "occurrences" to n(occurrences),
    "appearance" to s(appearance.name),
    "position" to position.json(), "heading" to n(heading), "height" to n(height),
    "sourceUnitId" to sourceUnitId?.let(::s), "sourceWeaponName" to sourceWeaponName?.let(::s),
    "targetUnitId" to targetUnitId?.let(::s), "damage" to damage?.let(::n),
    "parentToken" to parentToken?.let(::s), "interceptorUnitId" to interceptorUnitId?.let(::s),
    "areaRadius" to areaRadius?.let(::n), "lightning" to lightning?.json(), "beam" to beam?.json())
internal fun UnitObservation.json(capabilities: Boolean): JsonObject = JsonObject(obj(
    "unitId" to s(unitId), "ownerPlayerId" to s(ownerPlayerId), "typeId" to s(typeId),
    "position" to position.json(), "heading" to n(heading), "speed" to n(speed),
    "angularVelocity" to n(angularVelocity), "moveTarget" to moveTarget?.json(),
    "pathPoints" to array(pathPoints.map { it.json() }), "movementState" to s(movementState.name),
    "constructionProgress" to n(constructionProgress), "constructionTargetId" to constructionTargetId?.let(::s),
    "carriedBy" to carriedBy?.let(::s),
    "transportExit" to transportExit?.let { obj("previousCarrierId" to s(it.previousCarrierId), "remaining" to n(it.remaining)) },
    "tasks" to array(tasks.map { obj("kind" to s(it.kind.name), "actionId" to s(it.actionId),
        "target" to it.target?.json(), "targetUnitId" to it.targetUnitId?.let(::s),
        "atStep" to it.atStep?.let(::n), "buildingTypeId" to it.buildingTypeId?.let(::s),
        "buildingNonce" to it.buildingNonce?.let(::s), "automaticRepair" to b(it.automaticRepair),
        "extraWorkRange" to n(it.extraWorkRange)) }),
).toMutableMap().apply {
    transport?.let { put("height", n(height)); put("transport", obj(
        "passengerIds" to it.passengerIds?.let { ids -> array(ids.map(::s)) }, "passengerCount" to n(it.passengerCount),
        "occupiedSlots" to n(it.occupiedSlots), "capacity" to n(it.capacity), "unloading" to b(it.unloading),
        "unloadRemaining" to it.unloadRemaining?.let(::n), "canUnload" to b(it.canUnload))) }
    shield?.let { put("shield", obj("current" to n(it.current), "maximum" to n(it.maximum),
        "displayDamage" to n(it.displayDamage))) }
    energy?.let { put("energy", obj("current" to n(it.current), "maximum" to n(it.maximum), "recharging" to b(it.recharging))) }
    unitActions?.let { put("unitActions", it.json()) }
    nuclearDoors?.let { put("nuclearDoors", n(it)) }
    attachment?.let {
        put("attachment", obj("parentUnitId" to s(it.parentUnitId), "slot" to n(it.slot), "empty" to b(it.empty)))
        put("height", n(height))
    }
    attachmentOverview?.let { layout ->
        put("attachmentOverview", obj("selectedSlot" to layout.selectedSlot?.let(::n), "slots" to array(layout.slots.map {
            obj("number" to n(it.number), "unitId" to s(it.unitId), "typeId" to s(it.typeId), "progress" to n(it.progress))
        })))
    }
    mechPose?.let { put("height", n(height)); put("mechPose", it.json()) }
    flightPose?.let { put("height", n(height)); put("flightPose", it.json()) }
    waterPose?.let { put("height", n(height)); put("waterPose", obj(
        "reversing" to b(it.reversing), "sinkSpeed" to n(it.sinkSpeed), "settled" to b(it.settled))) }
    submarine?.let { put("height", n(height)); put("submarine", obj("surfaceIntent" to it.surfaceIntent?.let(::b),
        "verticalSpeed" to it.verticalSpeed?.let(::n), "underwater" to b(it.underwater),
        "surfacePresentation" to b(it.surfacePresentation), "maximumSpeed" to n(it.maximumSpeed), "attackRange" to n(it.attackRange))) }
    amphibiousJet?.let { put("height", n(height)); put("amphibiousJet", obj(
        "flyingIntent" to it.flyingIntent?.let(::b), "verticalSpeed" to it.verticalSpeed?.let(::n),
        "underwater" to b(it.underwater), "surfacePresentation" to b(it.surfacePresentation),
        "movementType" to s(it.movementType.name), "maximumSpeed" to n(it.maximumSpeed), "attackRange" to n(it.attackRange),
        "wingFold" to n(it.wingFold), "phase" to n(it.phase), "sinkSpeed" to n(it.sinkSpeed), "settled" to b(it.settled),
        "canDive" to it.canDive?.let(::b))) }
    // This finite loader requires matching declared/source identity, including singular declarations.
    if (typeId == "navalUnderwaterTarget") put("height", n(height))
    if (capabilities) putAll(mapOf("health" to (health?.let(::n) ?: JsonNull),
    "maxHealth" to (maxHealth?.let(::n) ?: JsonNull), "alive" to b(alive), "attackTargetId" to (attackTargetId?.let(::s) ?: JsonNull),
    "pointDefense" to (pointDefense?.let { obj("energy" to n(it.energy), "exhausted" to b(it.exhausted)) } ?: JsonNull))) })

internal fun UnitActionsObservation.json(): JsonObject = obj(
    "automaticCooldown" to n(automaticCooldown), "actions" to JsonObject(actions.associate { action ->
        action.name to obj("queueIndex" to (action.queueIndex?.let(::n) ?: JsonNull),
            "progress" to (action.progress?.let(::n) ?: JsonNull),
            "cooldownRemaining" to n(action.cooldownRemaining), "available" to b(action.available)) })).let { fields ->
    JsonObject(fields + (stockpile?.let { mapOf("stockpile" to n(it)) } ?: emptyMap()) +
        (interceptorOnline?.let { mapOf("interceptorOnline" to b(it)) } ?: emptyMap()) +
        (if (stockpile != null || queue.isNotEmpty()) mapOf("queue" to array(queue.map { item ->
            obj("name" to s(item.name), "progress" to n(item.progress), "target" to item.target?.json()) })) else emptyMap()))
}

internal fun MechPose.json(): JsonObject = obj(
    "forwardHeading" to n(forwardHeading), "angularVelocity" to n(angularVelocity), "reversing" to b(reversing),
    "legs" to array(legs.map { leg -> obj("index" to n(leg.index), "anchor" to leg.anchor.json(),
        "foot" to leg.foot.json(), "height" to n(leg.height), "heading" to n(leg.heading), "phase" to s(leg.phase.name)) }))

internal fun FlightPose.json(): JsonObject = obj("velocity" to velocity.json(), "height" to n(height),
    "heightPhase" to n(heightPhase), "rotorPhase" to n(rotorPhase), "rotorHeading" to n(rotorHeading),
    "rotorHeightOffset" to n(rotorHeightOffset)).let { fields -> JsonObject(fields +
        (fall?.let { mapOf("fall" to obj("speed" to n(it.speed), "landed" to b(it.landed),
            "landedInWater" to b(it.landedInWater), "settled" to b(it.settled))) } ?: emptyMap())) }

internal fun BeamSegment.json(): JsonObject = JsonObject(
    obj("end" to end.json(), "endHeight" to n(endHeight), "textureOffset" to n(textureOffset)) +
        listOfNotNull(resourceUnitType?.let { "resourceUnitType" to s(it) },
            visibleSourceUnitId?.let { "visibleSourceUnitId" to s(it) }).toMap())
