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
 * Controlled deterministic random stream seam for `@e[..., sort=random]`, backed by
 * the isolated `Xoroshiro128++` `MapLogicRng` (`ENG-P040-005`).
 */
fun interface SelectorRandomSource {
    fun nextInt(bound: Int): Int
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
    val filters: List<String> = emptyList(),
    val enemy: String? = null,
    val ally: String? = null,
    val tech: Int? = null,
    val teamTag: String? = null,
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
    data class TeamTag(val playerId: String, val tag: String, val add: Boolean) : WorldPrimitiveCommand
    data class Credits(val playerId: String, val amount: Long, val absolute: Boolean = false) : WorldPrimitiveCommand

    data class Spawn(
        val typeId: String,
        val placement: SpawnPlacement,
        val ownerPlayerId: String,
        val heading: Double = 0.0,
        val state: SandboxInitialState = SandboxInitialState.READY,
        val hpRatio: Double? = null,
        val tags: List<String> = emptyList(),
        val neutralGroup: String? = null,
        val height: Double = 0.0,
        val stats: Map<String, String> = emptyMap(),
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

    data class Order(
        val target: TargetSpec,
        val kind: OrderKind,
        val destination: OrderTargetSpec? = null,
        val append: Boolean = false,
        val cohortEscort: Boolean = false,
    ) : WorldPrimitiveCommand

    data class Ally(
        val targetA: String,
        val targetB: String,
        val allied: Boolean,
    ) : WorldPrimitiveCommand

    data class RuleDisableAi(
        val playerOrAll: String,
        val disabled: Boolean,
    ) : WorldPrimitiveCommand

    data class RuleForbidBuild(
        val operation: ForbidBuildOperation,
        val scopePlayerId: String? = null,
        val typeId: String? = null,
    ) : WorldPrimitiveCommand

    data class TileSet(
        val target: TileSetTargetSpec,
        val ground: TileLayerValueSpec? = null,
        val details: TileLayerValueSpec? = null,
        val details2: TileLayerValueSpec? = null,
        val items: TileLayerValueSpec? = null,
        val semanticsOverride: String? = null,
        val onConflict: TileSetConflictPolicy = TileSetConflictPolicy.REJECT,
    ) : WorldPrimitiveCommand

    data class Camera(
        val kind: CameraCommandKind,
        val target: CameraTargetSpec,
        val durationTicks: Int = 60,
        val zoom: Double? = null,
        val audience: AudienceSpec = AudienceSpec.All,
    ) : WorldPrimitiveCommand

    data class Message(
        val audience: AudienceSpec,
        val text: String,
        val channel: com.rustedwarfare.reforge.core.sim.MatchMessageChannel =
            com.rustedwarfare.reforge.core.sim.MatchMessageChannel.FEED,
        val durationTicks: Int = 180,
        val preParsedSpans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>? = null,
    ) : WorldPrimitiveCommand

    data class Objective(
        val clear: Boolean,
        val id: String,
        val status: com.rustedwarfare.reforge.core.sim.ObjectiveStatus? = null,
        val text: String? = null,
        val preParsedSpans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>? = null,
    ) : WorldPrimitiveCommand

    data class Outcome(
        val kind: OutcomeDirectiveKind,
        val target: String? = null,
    ) : WorldPrimitiveCommand

    data class WorldTextSet(
        val id: String,
        val target: WorldTextTargetSpec,
        val text: String,
        val visibility: com.rustedwarfare.reforge.core.sim.text.WorldTextVisibility =
            com.rustedwarfare.reforge.core.sim.text.WorldTextVisibility.FOG,
        val colorSpec: String? = null,
        val scale: Double = 1.0,
        val offsetY: Double = 0.0,
        val preParsedSpans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>? = null,
    ) : WorldPrimitiveCommand

    data class WorldTextClear(
        val idOrWildcard: String,
        val worldId: String? = null,
    ) : WorldPrimitiveCommand

    data class ScreenTextSet(
        val id: String,
        val anchor: com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor,
        val text: String,
        val audience: AudienceSpec = AudienceSpec.All,
        val colorSpec: String? = null,
        val priority: Int = 0,
        val preParsedSpans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>? = null,
    ) : WorldPrimitiveCommand

    data class ScreenTextClear(
        val idOrWildcard: String,
    ) : WorldPrimitiveCommand

    data class Modify(
        val kind: String, val target: TargetSpec, val clear: Boolean, val options: Map<String, String>,
    ) : WorldPrimitiveCommand

    data class Display(
        val id: String,
        val kind: String,
        val target: String? = null,
        val shape: String = "",
        val color: Int = 0xffbe42,
        val pulse: Boolean = true,
        val offscreen: Boolean = false,
        val minimap: String = "none",
        val fog: Boolean = true,
        val audience: AudienceSpec = AudienceSpec.All,
        val text: String = "",
        val ttl: Int? = null,
        val offsetY: Double = 0.0,
        val preParsedSpans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>? = null,
    ) : WorldPrimitiveCommand

    data class Sound(
        val event: String,
        val at: String?,
        val point: Position?,
        val volume: Float,
        val audience: AudienceSpec,
    ) : WorldPrimitiveCommand

    data class Button(
        val operation: String,
        val id: String,
        val target: String = "",
        val text: String = "",
        val audience: AudienceSpec = AudienceSpec.All,
        val enabled: Boolean = true,
        val cooldown: Int = 0,
        val hotkey: String? = null,
        val disabledHint: String? = null,
        val preParsedSpans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>? = null,
    ) : WorldPrimitiveCommand

    data class WorldControl(
        val operation: String,
        val ids: List<String>,
        val audience: AudienceSpec = AudienceSpec.All,
        val fallback: String? = null,
        val label: String? = null,
        val hideTab: Boolean = true,
    ) : WorldPrimitiveCommand

    /** Authoritative `/trigger <list|fire|enable|disable> [triggerId]` developer command (`ENG-P040-006`). */
    data class TriggerDebug(
        val operation: String,
        val triggerId: String? = null,
    ) : WorldPrimitiveCommand
}

sealed interface WorldTextTargetSpec {
    data class Coordinates(val worldId: String?, val position: Position) : WorldTextTargetSpec
    data class AnchorObject(val ref: MapObjectRef) : WorldTextTargetSpec
}

enum class OrderKind {
    MOVE,
    ATTACK_MOVE,
    PATROL,
    GUARD,
    STOP,
}

sealed interface OrderTargetSpec {
    data class Coordinates(val worldId: String?, val position: Position) : OrderTargetSpec
    data class AnchorObject(val ref: MapObjectRef) : OrderTargetSpec
    data class UnitTarget(val target: TargetSpec) : OrderTargetSpec
}

enum class CameraCommandKind {
    LOCATE,
    PAN,
    FOLLOW,
    ACTIVATE,
}

sealed interface CameraTargetSpec {
    data class Coordinates(val worldId: String?, val position: Position) : CameraTargetSpec
    data class AnchorObject(val ref: MapObjectRef) : CameraTargetSpec
    data class UnitTarget(val target: TargetSpec) : CameraTargetSpec
}

enum class OutcomeDirectiveKind {
    VICTORY,
    DEFEAT,
    DRAW,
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
