package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

enum class SandboxInitialState { READY, DAMAGED }

/** Host identities for explicitly enabled offline test evidence only. */
data class SandboxProjectileEvidence(val objectId: Long, val kind: String, val position: Position,
    val interceptorUnitId: String? = null)

sealed interface SandboxCommand {
    data object Help : SandboxCommand
    data class Credits(val playerId: String, val amount: Long) : SandboxCommand
    data class Destroy(val unitId: String) : SandboxCommand
    data class Health(val unitId: String, val amount: Double) : SandboxCommand
    data class Spawn(val typeId: String, val position: Position, val ownerPlayerId: String,
                     val heading: Double = 0.0, val state: SandboxInitialState = SandboxInitialState.READY) : SandboxCommand
    data class Deployment(val alias: String, val spawn: Spawn)
    data class SpawnBatch(val entries: List<Deployment>) : SandboxCommand
    data class ProjectileDeployment(val alias: String, val sourceUnitId: String, val targetUnitId: String,
        val weapon: String?)
    data class ProjectileBatch(val entries: List<ProjectileDeployment>) : SandboxCommand

    sealed interface TeleportSource {
        data class UnitId(val unitId: String) : TeleportSource
        data class RegionObject(val worldId: String?, val objectName: String) : TeleportSource
    }

    sealed interface TeleportDestination {
        data class Coordinates(val worldId: String?, val position: Position) : TeleportDestination
        data class RegionObject(val worldId: String?, val objectName: String) : TeleportDestination
    }

    data class Teleport(
        val source: TeleportSource,
        val destination: TeleportDestination,
        val deadzoneTiles: Double = SandboxCommands.DEFAULT_TP_DEADZONE_TILES,
    ) : SandboxCommand

    data class Zone(
        val unlock: Boolean,
        val worldId: String?,
        val objectName: String,
    ) : SandboxCommand
}

sealed interface SandboxParseResult {
    data class Parsed(val command: SandboxCommand) : SandboxParseResult
    /** Character positions are one-based, including a missing argument just beyond the input. */
    data class Rejected(val code: String, val position: Int, val failedEntry: Int? = null) : SandboxParseResult
}

/** Finite author commands shared by local UI, headless callers and command replay. */
object SandboxCommands {
    const val DEFAULT_TP_DEADZONE_TILES: Double = 3.0
    const val HELP = "/help\n/spawn <type> (<x> <y>|@[world:]obj) <owner|-3|-2> [heading=<deg>] [state=ready|damaged] [hp_ratio=<0..1>] [tag=<t>] [neutral_group=<g>]\n" +
        "/spawn-batch <alias> <type> <x> <y> <owner> [options] | <alias> …\n" +
        "/credits <player> <+amount|-amount>\n/destroy <unit|@e[...]>\n/remove <unit|@e[...]>\n" +
        "/damage <unit|@e[...]> <amount> [source=<owner>]\n/heal <unit|@e[...]> <amount>\n" +
        "/health <unit|@e[...]> <+amount|-amount>\n/owner <unit|@e[...]> <owner|-3|-2>\n" +
        "/tag <add|remove> <unit|@e[...]> <tag>\n" +
        "/tp <unit|@[world:]obj|@e[...]> <@[world:]obj|[world] x y> [deadzone=<tiles>]\n" +
        "/zone <unlock|lock> <@[world:]obj|[world:]obj>\n" +
        "/rule protect_remove <add|clear> [owner=...] [team=...] [type=...] [tag=...]"
    internal const val MAX_BATCH_SIZE = 32
    private val identifier = Regex("[A-Za-z0-9._:-]+")

    fun parse(text: String): SandboxParseResult {
        return when (val parsed = com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser.parse(text, requireLeadingSlash = true)) {
            is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Rejected ->
                SandboxParseResult.Rejected(parsed.code, parsed.position, parsed.failedEntry)
            is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Parsed -> {
                val legacy = toLegacySandboxCommandOrNull(parsed.command)
                    ?: return SandboxParseResult.Rejected("requires-world-primitive", 1)
                SandboxParseResult.Parsed(legacy)
            }
        }
    }

    internal fun toLegacySandboxCommandOrNull(
        cmd: com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand,
    ): SandboxCommand? = when (cmd) {
        com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Help -> SandboxCommand.Help
        is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Credits ->
            SandboxCommand.Credits(cmd.playerId, cmd.amount)
        is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.SpawnBatch -> cmd.legacy
        is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.ProjectileBatch -> cmd.legacy
        is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Spawn -> {
            val placement = cmd.placement
            if (placement is com.rustedwarfare.reforge.core.sim.primitives.SpawnPlacement.Coordinates &&
                placement.worldId == null && cmd.hpRatio == null && cmd.tags.isEmpty() && cmd.neutralGroup == null && cmd.stats.isEmpty()
            ) {
                SandboxCommand.Spawn(cmd.typeId, placement.position, cmd.ownerPlayerId, cmd.heading, cmd.state)
            } else {
                null
            }
        }
        is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Destroy -> {
            val target = cmd.target
            if (target is com.rustedwarfare.reforge.core.sim.primitives.TargetSpec.UnitId) {
                SandboxCommand.Destroy(target.unitId)
            } else {
                null
            }
        }
        is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Health -> {
            val target = cmd.target
            if (target is com.rustedwarfare.reforge.core.sim.primitives.TargetSpec.UnitId) {
                SandboxCommand.Health(target.unitId, cmd.amount)
            } else {
                null
            }
        }
        is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Teleport -> {
            val src = when (val s = cmd.source) {
                is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportSource.UnitId ->
                    SandboxCommand.TeleportSource.UnitId(s.unitId)
                is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportSource.RegionObject ->
                    SandboxCommand.TeleportSource.RegionObject(s.ref.worldId, s.ref.objectName)
                is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportSource.Selector ->
                    null
            }
            if (src != null) {
                val dst = when (val d = cmd.destination) {
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportDestination.Coordinates ->
                        SandboxCommand.TeleportDestination.Coordinates(d.worldId, d.position)
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportDestination.RegionObject ->
                        SandboxCommand.TeleportDestination.RegionObject(d.ref.worldId, d.ref.objectName)
                }
                SandboxCommand.Teleport(src, dst, cmd.deadzoneTiles)
            } else {
                null
            }
        }
        is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Zone ->
            SandboxCommand.Zone(cmd.unlock, cmd.ref.worldId, cmd.ref.objectName)
        else -> null
    }

    internal fun toWorldPrimitive(cmd: SandboxCommand): com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand =
        when (cmd) {
            SandboxCommand.Help -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Help
            is SandboxCommand.Credits -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Credits(cmd.playerId, cmd.amount)
            is SandboxCommand.Destroy -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Destroy(
                com.rustedwarfare.reforge.core.sim.primitives.TargetSpec.UnitId(cmd.unitId),
            )
            is SandboxCommand.Health -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Health(
                com.rustedwarfare.reforge.core.sim.primitives.TargetSpec.UnitId(cmd.unitId),
                cmd.amount,
            )
            is SandboxCommand.Spawn -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Spawn(
                typeId = cmd.typeId,
                placement = com.rustedwarfare.reforge.core.sim.primitives.SpawnPlacement.Coordinates(null, cmd.position),
                ownerPlayerId = cmd.ownerPlayerId,
                heading = cmd.heading,
                state = cmd.state,
            )
            is SandboxCommand.SpawnBatch -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.SpawnBatch(cmd)
            is SandboxCommand.ProjectileBatch -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.ProjectileBatch(cmd)
            is SandboxCommand.Teleport -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Teleport(
                source = when (val s = cmd.source) {
                    is SandboxCommand.TeleportSource.UnitId ->
                        com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportSource.UnitId(s.unitId)
                    is SandboxCommand.TeleportSource.RegionObject ->
                        com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportSource.RegionObject(
                            com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef(s.worldId, s.objectName),
                        )
                },
                destination = when (val d = cmd.destination) {
                    is SandboxCommand.TeleportDestination.Coordinates ->
                        com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportDestination.Coordinates(d.worldId, d.position)
                    is SandboxCommand.TeleportDestination.RegionObject ->
                        com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.TeleportDestination.RegionObject(
                            com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef(d.worldId, d.objectName),
                        )
                },
                deadzoneTiles = cmd.deadzoneTiles,
            )
            is SandboxCommand.Zone -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Zone(
                unlock = cmd.unlock,
                ref = com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef(cmd.worldId, cmd.objectName),
            )
        }

    internal fun validAlias(value: String): Boolean = value.length <= 64 && identifier.matches(value)
}
