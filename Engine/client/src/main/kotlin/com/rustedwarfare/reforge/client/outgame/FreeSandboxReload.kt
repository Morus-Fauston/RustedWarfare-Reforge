package com.rustedwarfare.reforge.client.outgame

import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.assets.TmxSkirmishScenarioBuilder
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import java.util.Collections
import java.util.Random

/** Catalog geometry stays authored. Lobby rules and seat identities belong to this launch. */
internal data class CatalogLaunch(
    val scenario: Scenario,
    val local: String? = null,
    val colors: Map<String, Int> = emptyMap(),
    val names: Map<String, String> = emptyMap(),
    val difficulties: Map<String, SkirmishAiDifficulty> = emptyMap(),
    val personalities: Map<String, SeatPersonality> = emptyMap(),
)

internal fun catalogLaunch(
    entry: ScenarioCatalogEntry,
    base: Map<String, UnitDefinition>,
    config: SkirmishLaunchConfig?,
): CatalogLaunch {
    val free = config?.takeIf { it.isFreeSandbox && it.catalogSceneId == entry.id }
    // A naval-only pack has no land template. The mass scenarios already resolve their own fleet.
    val definitions = if (free != null && entry.family == "mass-nav-p026" &&
        base.values.any { it.building == null && it.movement.type == MovementType.WATER }
    ) base else ScenarioCatalog.deriveBenchmarkDefinitions(base)
    val built = entry.buildScenario(definitions)
    val used = built.units.mapTo(linkedSetOf()) { it.typeId }
    val scene = built.copy(unitDefinitions = built.unitDefinitions.filterKeys { it in used })
    if (free == null) return CatalogLaunch(scene)
    val seats = free.immutableSeats
    val count = maxOf(free.maxSpawns, seats.maxOf { it.spawnPoint }, seats.size)
    val spawns = if (free.moreRules.spawnAssignment == SkirmishSpawnAssignment.RANDOM) {
        (1..count).toMutableList().also { Collections.shuffle(it, Random(free.randomSeed)) }
    } else seats.map { it.spawnPoint }
    val roster = seats.indices.associate { "p${spawns[it]}" to seats[it] }
    val players = roster.map { (id, seat) ->
        val control = when (seat.kind) {
            MatchSeatKind.LOCAL_HUMAN -> PlayerControl.LOCAL
            MatchSeatKind.AI -> PlayerControl.AI
            MatchSeatKind.REMOTE_HUMAN -> PlayerControl.NONE
        }
        Player(id, control, "team-${seat.teamLabel}")
    } + scene.players.filter { it.playerId !in roster && !it.playerId.matches(Regex("p[0-9]+")) }
    val credits = if (free.startingCredits == SkirmishStartingCredits.INFINITE) 999_999_999L else free.startingCredits.amount
    val options = free.applyToSandboxOptions(SandboxOptions(), allowSandboxDeployment = true)
    // A closed start must not leave an ownerless spawn. Preset scripts still address the occupied spawn IDs.
    val owners = players.mapTo(hashSetOf()) { it.playerId }
    val units = scene.units.filter { it.ownerPlayerId in owners }
    val configured = scene.copy(
        combatContract = scene.combatContract?.let { combat ->
            val ids = units.mapTo(hashSetOf()) { it.unitId }
            combat.copy(unitObjectIds = combat.unitObjectIds.filterKeys { it in ids })
        },
        players = players,
        units = units,
        automaticVision = options.knowledgeRules(),
        economyContract = EconomyContract(players.associate { it.playerId to if (it.playerId in roster) credits else 0L }),
        nukesEnabled = !free.moreRules.noNukes,
        matchRulesContract = MatchRulesContract(free.winMode.toCoreWinMode(), free.moreRules.incomeMultiplier.factor),
    )
    return CatalogLaunch(configured, roster.entries.firstOrNull { it.value.kind == MatchSeatKind.LOCAL_HUMAN }?.key,
        roster.mapValues { MatchPlayerColors.PALETTE_RGB[it.value.colorIndex] },
        roster.mapValues { it.value.displayName() },
        roster.filterValues { it.kind == MatchSeatKind.AI }.mapValues { it.value.aiDifficulty },
        roster.personalityChoices())
}

internal fun validateFreeSandbox(config: SkirmishLaunchConfig, choice: ContentPackChoice, original: Path?): Scenario {
    require(config.isFreeSandbox)
    val units = choice.revalidate().content.units
    val scene = when {
        config.catalogSceneId != null -> {
            val entry = requireNotNull(ScenarioCatalog.byId(config.catalogSceneId)) { "Unknown catalog scene ${config.catalogSceneId}" }
            catalogLaunch(entry, units, config).scenario
        }
        config.tmxPath != null -> {
            val isMapDir = java.nio.file.Files.isDirectory(config.tmxPath) &&
                java.nio.file.Files.isRegularFile(config.tmxPath.resolve("map.json"))
            check(java.nio.file.Files.isRegularFile(config.tmxPath) || isMapDir) { "Map file not found" }
            TmxSkirmishScenarioBuilder.build(config.tmxPath, units, original, config.mapDisplayName, config).scenario
        }
        else -> error("Select a sandbox map")
    }
    when (val result = SimulationContext.initialize(scene)) {
        is InitResult.Accepted -> result.context.close()
        is InitResult.Rejected -> error("${result.error.code}: ${result.error.message}")
    }
    choice.revalidate()
    return scene
}
