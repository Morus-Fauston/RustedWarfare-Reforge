package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.MapUnitNames
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.*
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount

internal object ScriptUnits {
    fun placed(ctx: SimulationContext, ref: MapObjectRef): ScriptValue {
        val root = checkNotNull(ctx.rootScenario)
        val wid = ref.worldId ?: root.defaultWorldId
        val obj = root.subWorld(wid)?.map?.findMapObjectByName(ref.objectName) ?: return ScriptValue.NullVal
        return capture(ctx, obj.instanceId(wid))
    }

    private fun capture(ctx: SimulationContext, id: String): ScriptValue {
        val state = ctx.currentStepState
        SubWorldStateMount.syncMounted(state)
        val unit = SubWorldStateMount.findUnit(state, id) ?: return ScriptValue.NullVal
        if (!unit.alive || unit.reclaimed || unit.deathPending) return ScriptValue.NullVal
        val wid = SubWorldStateMount.findUnitWorldId(state, id) ?: return ScriptValue.NullVal
        return ScriptValue.UnitVal(ScriptUnitHandleResolver.capture(ctx, wid, unit))
    }

    fun scalar(value: ScriptValue) = value is ScriptValue.IntVal || value is ScriptValue.BoolVal ||
        value is ScriptValue.StrVal || value is ScriptValue.FloatVal && value.value.isFinite()

    fun read(ctx: SimulationContext, receiver: ScriptValue, key: String, ordinal: Int): ScriptValue? {
        val h = (receiver as? ScriptValue.UnitVal)?.handle
        val resolved = h?.let { ScriptUnitHandleResolver.resolveAlive(ctx, it) }
        val value = resolved?.let { (wid, unit) ->
            val outer = ctx.currentStepState
            val state = outer.subWorlds?.get(wid)?.state ?: outer
            state.slots.overlay(unit)?.variables?.get(key)
        }
        return when (ScriptType.entries.getOrNull(ordinal)) {
            ScriptType.BOOL -> (value ?: ScriptValue.BoolVal(false)) as? ScriptValue.BoolVal
            ScriptType.STRING -> (value ?: ScriptValue.StrVal("")) as? ScriptValue.StrVal
            ScriptType.INT -> (value ?: ScriptValue.IntVal(0)) as? ScriptValue.IntVal
            ScriptType.FLOAT -> if (value == null) ScriptValue.FloatVal(0.0) else
                value.asDouble().takeIf(Double::isFinite)?.let { ScriptValue.FloatVal(it) }
            else -> (value ?: ScriptValue.IntVal(0)).takeIf { it is ScriptValue.IntVal || it is ScriptValue.FloatVal }
        }
    }

    fun write(ctx: SimulationContext, receiver: ScriptValue?, key: String, value: ScriptValue): Boolean {
        require(scalar(value))
        val h = (receiver as? ScriptValue.UnitVal)?.handle ?: return false
        val (wid,unit) = ScriptUnitHandleResolver.resolveAlive(ctx, h) ?: return false
        if (ctx.currentStepState.subWorlds?.get(wid)?.frozen == true) return false
        ctx.subWorldCoordinator.withMountedSubWorld(wid) {
            ctx.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
            val data = ctx.currentStepState.slots.edit(ctx.units.getValue(unit.unitId))
            val vars = data.variables ?: sortedMapOf<String, ScriptValue>().also { data.variables = it }
            vars[key] = value
            SubWorldStateMount.syncMounted(ctx.currentStepState)
        }
        return true
    }

    fun spawn(ctx: SimulationContext, args: List<ScriptValue>, step: Long): Pair<ScriptValue?, String?> {
        val type = (args[0] as? ScriptValue.StrVal)?.value ?: return null to "invalid-type"
        val canonical = MapUnitNames.resolve(type, checkNotNull(ctx.rootScenario).unitDefinitions.keys) ?: type
        val at = when (val target = args[1]) {
            is ScriptValue.ObjVal -> SpawnPlacement.RegionObject(target.ref)
            is ScriptValue.PointVal -> SpawnPlacement.Coordinates(target.point.worldId, Position(target.point.x, target.point.y))
            else -> {
                val x = target.asDouble()
                val y = args[2].asDouble()
                if (!x.isFinite() || !y.isFinite()) return null to "invalid-position"
                SpawnPlacement.Coordinates(null, Position(x, y))
            }
        }
        val i = if (args[1] is ScriptValue.ObjVal || args[1] is ScriptValue.PointVal) 2 else 3
        val owner = (args.getOrNull(i) as? ScriptValue.StrVal)?.value ?: return null to "invalid-owner"
        val count = (args.getOrNull(i+1) as? ScriptValue.IntVal)?.value ?: 1L
        if (count !in 1L..SandboxCommands.MAX_BATCH_SIZE.toLong()) return null to "invalid-count"
        val spawn = WorldPrimitiveCommand.Spawn(canonical, at, owner)
        var first: ScriptValue? = null
        repeat(count.toInt()) {
            val receipt = ctx.worldPrimitives.execute(spawn, step)
            val id = receipt.unitId ?: return (first ?: ScriptValue.NullVal) to null
            if (first == null) first = capture(ctx, id)
        }
        return first to null
    }
}
