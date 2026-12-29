package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.*

internal object PreplacedUnitMaterializer {
    class Plan(val spawn: WorldPrimitiveCommand.Spawn, val traits: Map<String, String>)

    fun decode(obj: MapObjectDefinition): Plan {
        require(obj.preplaced && "team" !in obj.props && "unitType" !in obj.props) { "Expected typeId and owner, without legacy spawn keys" }
        val point = requireNotNull(obj.shape as? MapObjectShape.Point) { "Unit requires a point" }
        fun text(key: String): String? = obj.props[key]?.let {
            requireNotNull((it as? MapObjectPropValue.StringValue)?.value?.takeIf { v -> v.isNotBlank() }) { "Invalid $key" }
        }
        fun number(key: String): Double? = obj.props[key]?.let {
            requireNotNull((it as? MapObjectPropValue.NumberValue)?.value?.takeIf { v -> v.isFinite() }) { "Invalid $key" }
        }
        fun options(key: String): Map<String,String> {
            val raw = obj.props[key] ?: return emptyMap()
            require(raw is MapObjectPropValue.ObjectValue) { "Expected $key object" }
            return raw.fields.mapValues { (_,v) ->
                when (v) {
                    is MapObjectPropValue.StringValue -> v.value
                    is MapObjectPropValue.NumberValue -> if (v.value == v.value.toLong().toDouble()) v.value.toLong().toString() else v.value.toString()
                    is MapObjectPropValue.BooleanValue -> v.value.toString()
                    else -> throw IllegalArgumentException("Invalid $key option")
                }
            }
        }
        val stats = options("stats").toMutableMap()
        text("displayName")?.let { require(stats.put("display_name", it) == null) { "Duplicate display name" } }
        val traits = options("traits")
        require(stats.isEmpty() || UnitModifiers.valid("stat", stats)) { "Invalid unit stats" }
        require(traits.isEmpty() || UnitModifiers.valid("trait", traits)) { "Invalid unit traits" }
        val ratio = number("hpRatio")
        require(ratio == null || ratio > 0 && ratio <= 1.0) { "Invalid hpRatio" }
        val spawn = WorldPrimitiveCommand.Spawn(
            requireNotNull(text("typeId")), SpawnPlacement.Coordinates(null, Position(point.x, point.y)),
            requireNotNull(text("owner")), heading = number("heading") ?: point.rotation,
            hpRatio = ratio, stats = stats, tags = obj.tags, neutralGroup = text("neutralGroup"),
        )
        return Plan(spawn, traits)
    }

    fun install(context: SimulationContext, scenario: Scenario): SimulationError? {
        for (world in scenario.effectiveSubWorlds()) for (obj in world.map.mapObjects) {
            if (!obj.preplaced) continue
            val plan = try { decode(obj) } catch (error: IllegalArgumentException) {
                return SimulationError("invalid-unit", error.message.orEmpty())
            }
            val id = obj.instanceId(world.worldId)
            val type = MapUnitNames.resolve(plan.spawn.typeId, scenario.unitDefinitions.keys) ?: plan.spawn.typeId
            val receipt = context.worldPrimitives.execute(plan.spawn.copy(typeId = type), 0L, world.worldId, { id })
            if (receipt.status != SandboxCommandStatus.APPLIED) {
                return SimulationError("invalid-preplaced-unit", "$id ($type): ${receipt.code}")
            }
            context.subWorldCoordinator.withMountedSubWorld(world.worldId) {
                val table = context.currentStepState.slots
                val unit = context.units.getValue(id)
                if (plan.traits.isNotEmpty()) UnitModifiers.apply(table, unit, "trait", false, plan.traits, 0)
                SubWorldStateMount.syncMounted(context.currentStepState)
            }
        }
        return null
    }
}
