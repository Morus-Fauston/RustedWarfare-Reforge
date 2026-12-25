package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.SandboxCommands
import com.rustedwarfare.reforge.core.sim.SandboxCreditChange
import com.rustedwarfare.reforge.core.sim.SandboxInitialState
import com.rustedwarfare.reforge.core.sim.SandboxUnitChange

/** Reference to a named `MapObject`, optionally scoped to a specific sub-world (`@[worldId:]objectName`). */
data class MapObjectRef(
    val worldId: String? = null,
    val objectName: String,
)

enum class SelectorSort {
    BIRTH,
    NEAREST,
    FURTHEST,
    LOWEST_HP,
    RANDOM,
}

/**
 * Controlled deterministic random stream seam for `@e[..., sort=random]`.
 * // FRONTIER-STUB: replaced by ENG-P040-005 (wired to Xoroshiro128++ `mapLogicRng`).
 */
fun interface SelectorRandomSource {
    fun nextInt(bound: Int): Int
}

/**
 * Deterministic stub RNG for `sort=random` prior to `ENG-P040-005` `Xoroshiro128++` landing.
 * // FRONTIER-STUB: replaced by ENG-P040-005
 */
internal class StubSelectorRandomSource(seed: Long) : SelectorRandomSource {
    private var state: Long = seed xor 0x9E3779B97F4A7C15uL.toLong()

    override fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive: $bound" }
        var z = state + 0x9E3779B97F4A7C15uL.toLong()
        state = z
        z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
        z = (z xor (z ushr 27)) * 0x94D049BB133111EBuL.toLong()
        val mixed = z xor (z ushr 31)
        return Math.floorMod(mixed, bound.toLong()).toInt()
    }
}

/**
 * Deterministic MC-style entity selector `@e[world=..., in=@obj, owner=..., type=..., tag=..., sort=..., limit=N]`.
 */
data class EntitySelector(
    val worldId: String? = null,
    val inObject: MapObjectRef? = null,
    val owner: String? = null,
    val typeId: String? = null,
    val tags: List<String> = emptyList(),
    val sort: SelectorSort = SelectorSort.BIRTH,
    val limit: Int? = null,
    val referencePosition: Position? = null,
)

/** Unified target specification accepting either a direct unit ID or an `@e[...]` selector. */
sealed interface TargetSpec {
    data class UnitId(val unitId: String) : TargetSpec
    data class Selector(val selector: EntitySelector) : TargetSpec
}

/** Spawn placement target: explicit coordinates or a named `@[worldId:]region` MapObject. */
sealed interface SpawnPlacement {
    data class Coordinates(val worldId: String?, val position: Position) : SpawnPlacement
    data class RegionObject(val ref: MapObjectRef) : SpawnPlacement
}

/**
 * Pure-core typed primitive command shared by both shells (`ADR-031` / `ENG-P040-001`):
 * - `/` developer console shell (queued through `OfflineSandboxHost` and recorded to `.rwrereplay`)
 * - `.rwcmd` script shell (executed directly on authoritative ticks with 0 replay action frames)
 */
sealed interface WorldPrimitiveCommand {
    data object Help : WorldPrimitiveCommand
    data class Credits(val playerId: String, val amount: Long) : WorldPrimitiveCommand

    data class Spawn(
        val typeId: String,
        val placement: SpawnPlacement,
        val ownerPlayerId: String,
        val heading: Double = 0.0,
        val state: SandboxInitialState = SandboxInitialState.READY,
        val hpRatio: Double? = null,
        val tags: List<String> = emptyList(),
        val neutralGroup: String? = null,
    ) : WorldPrimitiveCommand

    data class SpawnBatch(val legacy: SandboxCommand.SpawnBatch) : WorldPrimitiveCommand
    data class ProjectileBatch(val legacy: SandboxCommand.ProjectileBatch) : WorldPrimitiveCommand

    data class Destroy(val target: TargetSpec) : WorldPrimitiveCommand
    data class Remove(val target: TargetSpec) : WorldPrimitiveCommand
    data class Damage(val target: TargetSpec, val amount: Double, val sourceOwnerId: String? = null) : WorldPrimitiveCommand
    data class Heal(val target: TargetSpec, val amount: Double) : WorldPrimitiveCommand
    data class Health(val target: TargetSpec, val amount: Double) : WorldPrimitiveCommand
    data class Owner(val target: TargetSpec, val ownerPlayerId: String) : WorldPrimitiveCommand
    data class Tag(val add: Boolean, val target: TargetSpec, val tagName: String) : WorldPrimitiveCommand

    sealed interface TeleportSource {
        data class UnitId(val unitId: String) : TeleportSource
        data class RegionObject(val ref: MapObjectRef) : TeleportSource
        data class Selector(val selector: EntitySelector) : TeleportSource
    }

    sealed interface TeleportDestination {
        data class Coordinates(val worldId: String?, val position: Position) : TeleportDestination
        data class RegionObject(val ref: MapObjectRef) : TeleportDestination
    }

    data class Teleport(
        val source: TeleportSource,
        val destination: TeleportDestination,
        val deadzoneTiles: Double = SandboxCommands.DEFAULT_TP_DEADZONE_TILES,
    ) : WorldPrimitiveCommand

    data class Zone(
        val unlock: Boolean,
        val ref: MapObjectRef,
    ) : WorldPrimitiveCommand

    data class ProtectRemove(
        val add: Boolean,
        val predicate: RemoveProtectionPredicate? = null,
    ) : WorldPrimitiveCommand

    /**
     * // FRONTIER-STUB: replaced by ENG-P040-006
     */
    data class TriggerDebug(
        val operation: String,
        val triggerId: String? = null,
    ) : WorldPrimitiveCommand
}

sealed interface WorldPrimitiveParseResult {
    data class Parsed(val command: WorldPrimitiveCommand) : WorldPrimitiveParseResult
    data class Rejected(val code: String, val position: Int, val failedEntry: Int? = null) : WorldPrimitiveParseResult
}

data class WorldPrimitiveReceipt(
    val status: SandboxCommandStatus,
    val command: WorldPrimitiveCommand? = null,
    val stepIndex: Long? = null,
    val unitId: String? = null,
    val affectedUnitIds: List<String> = emptyList(),
    val protectedSkippedCount: Int = 0,
    val protectedSkippedUnitIds: List<String> = emptyList(),
    val code: String? = null,
    val errorPosition: Int? = null,
    val generated: Map<String, String> = emptyMap(),
    val failedEntry: Int? = null,
    val projectileIds: Map<String, Long> = emptyMap(),
    val credits: SandboxCreditChange? = null,
    val unitChange: SandboxUnitChange? = null,
)
