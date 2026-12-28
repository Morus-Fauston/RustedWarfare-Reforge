package com.rustedwarfare.reforge.client.outgame
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import java.nio.file.Path
import java.util.Locale
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Victory rule modes exposed in the Skirmish Lobby (Phase VIII Spec §3.1 & UI Supplement §4.2).
 */
internal enum class SkirmishWinMode(val labelKey: String) {
    STANDARD("lobby.win.standard"),
    ELIMINATION("lobby.win.elimination"),
    SANDBOX("lobby.win.sandbox"),
    ;

    fun toCoreWinMode(): MatchWinMode = when (this) {
        STANDARD -> MatchWinMode.STANDARD
        ELIMINATION -> MatchWinMode.ELIMINATION
        SANDBOX -> MatchWinMode.SANDBOX
    }

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    data class MappingResult(
        val mode: SkirmishWinMode,
        val fallbackNoticeKey: String? = null,
    )

    companion object {
        /**
         * Maps original `.tmx` `winCondition` metadata to [SkirmishWinMode] (UI Supplement §4.2 & DEC-P006-010 §7):
         * - `none` -> [SANDBOX]
         * - `allUnitsAndBuildings` -> [ELIMINATION]
         * - `allBuildings` / `mainBuildings` / `commandCenter` / absent -> [STANDARD]
         * - `requiredObjectives` -> [STANDARD] + localized fallback notice (`lobby.win.objectivesFallbackNotice`)
         */
        fun mapFromWinCondition(rawWinCondition: String?): MappingResult {
            val normalized = rawWinCondition?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when (normalized) {
                "none" -> MappingResult(SANDBOX, null)
                "allunitsandbuildings" -> MappingResult(ELIMINATION, null)
                "requiredobjectives" -> MappingResult(STANDARD, "lobby.win.objectivesFallbackNotice")
                "", "allbuildings", "mainbuildings", "mainbuilings", "commandcenter" -> MappingResult(STANDARD, null)
                else -> MappingResult(STANDARD, null)
            }
        }

        fun extractRawWinCondition(map: MapDefinition): String? {
            for ((k, v) in map.triggerInfo.properties) {
                if (k.equals("winCondition", ignoreCase = true) || k.equals("win_condition", ignoreCase = true)) {
                    return v
                }
            }
            for ((k, v) in map.mapProperties) {
                if (k.equals("winCondition", ignoreCase = true) || k.equals("win_condition", ignoreCase = true)) {
                    return v
                }
            }
            return null
        }

        fun mapFromMapDefinition(map: MapDefinition): MappingResult =
            mapFromWinCondition(extractRawWinCondition(map))
    }
}

/**
 * 4-tier Fog of War selector (Phase VIII Spec §4 & UI Supplement §4.2).
 */
internal enum class SkirmishFogMode(val labelKey: String) {
    NONE("lobby.fog.none"),
    BASIC_TERRAIN("lobby.fog.basic"),
    MEMORY("lobby.fog.memory"),
    HARDCORE("lobby.fog.hardcore"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    /**
     * Maps 4-tier Skirmish fog mode into authoritative [SandboxMode] (`ENG-P018-003`).
     */
    fun toCurrentSandboxMode(): SandboxMode = when (this) {
        NONE -> SandboxMode.NO_FOG
        BASIC_TERRAIN -> SandboxMode.BASIC_FOG
        MEMORY -> SandboxMode.MEMORY
        HARDCORE -> SandboxMode.HARDCORE
    }

    companion object {
        fun fromSandboxMode(mode: SandboxMode): SkirmishFogMode = when (mode) {
            SandboxMode.NO_FOG -> NONE
            SandboxMode.BASIC_FOG -> BASIC_TERRAIN
            SandboxMode.MEMORY -> MEMORY
            SandboxMode.HARDCORE -> HARDCORE
        }
    }
}

/**
 * Starting credits presets for Skirmish (`$1,000 .. $50,000`) and Free Sandbox (`无限`).
 */
internal enum class SkirmishStartingCredits(
    val amount: Long,
    private val fixedDisplay: String?,
    private val labelKey: String? = null,
) {
    INFINITE(-1L, null, "lobby.funds.infinite"),
    CREDITS_1000(1_000L, "$1,000"),
    CREDITS_2000(2_000L, "$2,000"),
    CREDITS_4000(4_000L, "$4,000"),
    CREDITS_10000(10_000L, "$10,000"),
    CREDITS_50000(50_000L, "$50,000"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        fixedDisplay ?: UiStrings.get(requireNotNull(labelKey), language)

    companion object {
        val SKIRMISH_OPTIONS: List<SkirmishStartingCredits> = listOf(
            CREDITS_1000,
            CREDITS_2000,
            CREDITS_4000,
            CREDITS_10000,
            CREDITS_50000,
        )

        val SANDBOX_OPTIONS: List<SkirmishStartingCredits> = listOf(
            INFINITE,
            CREDITS_1000,
            CREDITS_2000,
            CREDITS_4000,
            CREDITS_10000,
            CREDITS_50000,
        )
    }
}

/**
 * Passive income rate multiplier in `更多设置` (UI Supplement §4.2).
 */
internal enum class SkirmishIncomeMultiplier(val factor: Float, val displayText: String) {
    X0_5(0.5f, "0.5×"),
    X1_0(1.0f, "1×"),
    X1_5(1.5f, "1.5×"),
    X2_0(2.0f, "2×"),
    X3_0(3.0f, "3×"),
}

/**
 * Spawn assignment mode in `更多设置` (UI Supplement §4.2).
 */
internal enum class SkirmishSpawnAssignment(val labelKey: String) {
    FIXED("lobby.spawn.fixed"),
    RANDOM("lobby.spawn.random"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)
}

/**
 * Starting unit composition mode in `更多设置` (UI Supplement §4.2).
 */
internal enum class SkirmishStartingUnits(val labelKey: String) {
    MAP_DEFAULT("lobby.units.mapDefault"),
    STANDARD_BASE("lobby.units.standardBase"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)
}

/**
 * Low-frequency match rules grouped into the centered `更多设置` modal (UI Supplement §4.2).
 */
internal data class MoreMatchRules(
    val incomeMultiplier: SkirmishIncomeMultiplier = SkirmishIncomeMultiplier.X1_0,
    val sharedVision: Boolean = true,
    val spawnAssignment: SkirmishSpawnAssignment = SkirmishSpawnAssignment.FIXED,
    val startingUnits: SkirmishStartingUnits = SkirmishStartingUnits.MAP_DEFAULT,
    val noNukes: Boolean = false,
    val developerMode: Boolean = false,
    val startingUnitId: String? = null,
) {
    val hasNonDefault: Boolean
        get() = this != DEFAULT

    companion object {
        val DEFAULT = MoreMatchRules()
        val SANDBOX_DEFAULT = MoreMatchRules(developerMode = true)
    }
}

internal enum class MatchSeatKind {
    LOCAL_HUMAN,
    REMOTE_HUMAN,
    AI,
}

/**
 * AI difficulty seat configuration mapped directly to Phase IX [BasicAiDifficulty]
 * (`IDLE` -> `NoOpAiController`, `EASY`/`NORMAL`/`HARD` -> `BasicSkirmishAiController`).
 */
internal enum class SkirmishAiDifficulty(val labelKey: String) {
    IDLE("lobby.ai.idle"),
    EASY("lobby.ai.easy"),
    NORMAL("lobby.ai.normal"),
    HARD("lobby.ai.hard"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    fun toCoreAiDifficulty(): BasicAiDifficulty? = when (this) {
        IDLE -> null
        EASY -> BasicAiDifficulty.EASY
        NORMAL -> BasicAiDifficulty.NORMAL
        HARD -> BasicAiDifficulty.HARD
    }

    companion object {
        val SKIRMISH_OPTIONS: List<SkirmishAiDifficulty> = listOf(EASY, NORMAL, HARD)
        val SANDBOX_OPTIONS: List<SkirmishAiDifficulty> = listOf(IDLE, EASY, NORMAL, HARD)
    }
}

/**
 * Single participant seat configuration in the 1–10 seat table (`MatchSlotTableView`).
 */
internal data class MatchSeatConfig(
    val seatId: Int,
    val kind: MatchSeatKind,
    val colorIndex: Int,
    val ordinalInKind: Int = 1,
    val customName: String? = null,
    val aiDifficulty: SkirmishAiDifficulty = SkirmishAiDifficulty.NORMAL,
    val teamIndex: Int = 0,
    val spawnPoint: Int = 1,
    val sandboxDummyName: Boolean = false,
    val aiPersonality: SkirmishAiPersonality = SkirmishAiPersonality.BALANCED,
) {
    init {
        require(colorIndex in 0 until MAX_PALETTE_COLORS) { "colorIndex out of 0..9: $colorIndex" }
        require(teamIndex in 0 until MAX_TEAMS) { "teamIndex out of 0..9: $teamIndex" }
        require(spawnPoint in 1..MAX_SEATS) { "spawnPoint out of 1..10: $spawnPoint" }
    }

    val colorSlotLabel: String
        get() = "P${colorIndex + 1}"

    val teamLabel: String
        get() = ('A' + teamIndex).toString()

    fun displayName(language: UiLanguage = UiStrings.currentLanguage): String {
        customName?.takeIf { it.isNotBlank() }?.let { return it }
        return when (kind) {
            MatchSeatKind.LOCAL_HUMAN -> UiStrings.get("lobby.seat.you", language)
            MatchSeatKind.REMOTE_HUMAN -> UiStrings.format("lobby.seat.playerN", "N" to ordinalInKind, language = language)
            MatchSeatKind.AI -> if (sandboxDummyName) {
                if (ordinalInKind <= 1) {
                    UiStrings.get("lobby.seat.dummy", language)
                } else {
                    UiStrings.format("lobby.seat.dummyN", "N" to ordinalInKind, language = language)
                }
            } else {
                UiStrings.format("lobby.seat.aiN", "N" to ordinalInKind, language = language)
            }
        }
    }

    companion object {
        const val MAX_SEATS: Int = 10
        const val MAX_PALETTE_COLORS: Int = 10
        const val MAX_TEAMS: Int = 10
    }
}

/**
 * Immutable Phase VIII pt1 -> pt2 skirmish / free-sandbox launch contract (`UI-P004-003`).
 *
 * All UI rule & 1–10 seat configurations are frozen into this value object when clicking
 * `开始对局` or `进入自由沙盒`. Fields already supported by `Engine/core` take immediate effect
 * via [applyToSandboxOptions]; pt2 rules remain cleanly preserved for core consumption.
 */
internal class SkirmishLaunchConfig private constructor(
    val mapId: String,
    val mapSlug: String,
    val mapDisplayName: String,
    val tmxPath: Path?,
    val catalogSceneId: String?,
    val maxSpawns: Int,
    val winMode: SkirmishWinMode,
    val winConditionFallbackNoticeKey: String?,
    val fogMode: SkirmishFogMode,
    val startingCredits: SkirmishStartingCredits,
    val moreRules: MoreMatchRules,
    val fastBuild: Boolean,
    val isFreeSandbox: Boolean,
    val seats: List<MatchSeatConfig>,
    val randomSeed: Long,
    val spectatorMode: Boolean = false,
) {
    val immutableSeats: List<MatchSeatConfig>
        get() = seats

    /** True iff this config launches a pure all-AI offline spectator match with zero human seats (`ENG-P024-009`). */
    val isAllAiSpectator: Boolean
        get() = !isFreeSandbox &&
            seats.size >= 2 &&
            seats.none { it.kind == MatchSeatKind.LOCAL_HUMAN } &&
            seats.all { it.kind == MatchSeatKind.AI }

    init {
        require(seats.size in 1..MatchSeatConfig.MAX_SEATS) {
            "Expected 1..10 seats, got ${seats.size}"
        }
        require(maxSpawns in 2..MatchSeatConfig.MAX_SEATS) {
            "Expected maxSpawns in 2..10, got $maxSpawns"
        }
        require(seats.all { it.spawnPoint in 1..maxSpawns }) {
            "Every seat spawnPoint must fall within 1..$maxSpawns: ${seats.map { it.spawnPoint }}"
        }
    }

    fun applyToSandboxOptions(
        base: SandboxOptions,
        allowSandboxDeployment: Boolean = moreRules.developerMode || isFreeSandbox,
    ): SandboxOptions {
        val allAiSpectator = isAllAiSpectator
        val fixedLocalId = if (allAiSpectator) {
            null
        } else {
            seats.firstOrNull { it.kind == MatchSeatKind.LOCAL_HUMAN }?.let { "p${it.spawnPoint}" }
        }
        val fixedColors = seats.associate { seat ->
            "p${seat.spawnPoint}" to MatchPlayerColors.PALETTE_RGB[seat.colorIndex]
        }
        val fixedNames = seats.associate { seat ->
            "p${seat.spawnPoint}" to seat.displayName()
        }
        val fixedAiDifficulties = LinkedHashMap<String, SkirmishAiDifficulty>().apply {
            for (seat in seats) {
                if (seat.kind == MatchSeatKind.AI) {
                    put("p${seat.spawnPoint}", seat.aiDifficulty)
                }
            }
        }
        val matchDeveloperMode = moreRules.developerMode || isFreeSandbox
        return base.copy(
            mode = fogMode.toCurrentSandboxMode(),
            shareAlliedVision = moreRules.sharedVision,
            nukesEnabled = !moreRules.noNukes,
            deploymentEnabled = if (allAiSpectator) false else allowSandboxDeployment,
            localPlayerId = if (allAiSpectator) null else (fixedLocalId ?: base.localPlayerId),
            playerColorOverrides = fixedColors,
            matchRulesContract = MatchRulesContract(
                winMode = winMode.toCoreWinMode(),
                incomeMultiplier = moreRules.incomeMultiplier.factor,
            ),
            seatDisplayNames = fixedNames,
            seatAiDifficulties = fixedAiDifficulties.toMap(),
            seatAiPersonalities = seats.associateBy { "p${it.spawnPoint}" }.personalityChoices(),
            spectatorMode = allAiSpectator,
            developerMode = matchDeveloperMode,
        )
    }

    fun copy(
        mapId: String = this.mapId,
        mapSlug: String = this.mapSlug,
        mapDisplayName: String = this.mapDisplayName,
        tmxPath: Path? = this.tmxPath,
        catalogSceneId: String? = this.catalogSceneId,
        maxSpawns: Int = this.maxSpawns,
        winMode: SkirmishWinMode = this.winMode,
        winConditionFallbackNoticeKey: String? = this.winConditionFallbackNoticeKey,
        fogMode: SkirmishFogMode = this.fogMode,
        startingCredits: SkirmishStartingCredits = this.startingCredits,
        moreRules: MoreMatchRules = this.moreRules,
        fastBuild: Boolean = this.fastBuild,
        isFreeSandbox: Boolean = this.isFreeSandbox,
        seats: List<MatchSeatConfig> = this.seats,
        randomSeed: Long = this.randomSeed,
        spectatorMode: Boolean = this.spectatorMode,
    ): SkirmishLaunchConfig = invoke(
        mapId = mapId,
        mapSlug = mapSlug,
        mapDisplayName = mapDisplayName,
        tmxPath = tmxPath,
        catalogSceneId = catalogSceneId,
        maxSpawns = maxSpawns,
        winMode = winMode,
        winConditionFallbackNoticeKey = winConditionFallbackNoticeKey,
        fogMode = fogMode,
        startingCredits = startingCredits,
        moreRules = moreRules,
        fastBuild = fastBuild,
        isFreeSandbox = isFreeSandbox,
        seats = seats,
        randomSeed = randomSeed,
        spectatorMode = spectatorMode,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SkirmishLaunchConfig) return false
        return mapId == other.mapId &&
            mapSlug == other.mapSlug &&
            mapDisplayName == other.mapDisplayName &&
            tmxPath == other.tmxPath &&
            catalogSceneId == other.catalogSceneId &&
            maxSpawns == other.maxSpawns &&
            winMode == other.winMode &&
            winConditionFallbackNoticeKey == other.winConditionFallbackNoticeKey &&
            fogMode == other.fogMode &&
            startingCredits == other.startingCredits &&
            moreRules == other.moreRules &&
            fastBuild == other.fastBuild &&
            isFreeSandbox == other.isFreeSandbox &&
            seats == other.seats && randomSeed == other.randomSeed &&
            spectatorMode == other.spectatorMode
    }

    override fun hashCode(): Int {
        var result = mapId.hashCode()
        result = 31 * result + mapSlug.hashCode()
        result = 31 * result + mapDisplayName.hashCode()
        result = 31 * result + (tmxPath?.hashCode() ?: 0)
        result = 31 * result + (catalogSceneId?.hashCode() ?: 0)
        result = 31 * result + maxSpawns
        result = 31 * result + winMode.hashCode()
        result = 31 * result + (winConditionFallbackNoticeKey?.hashCode() ?: 0)
        result = 31 * result + fogMode.hashCode()
        result = 31 * result + startingCredits.hashCode()
        result = 31 * result + moreRules.hashCode()
        result = 31 * result + fastBuild.hashCode()
        result = 31 * result + isFreeSandbox.hashCode()
        result = 31 * result + seats.hashCode()
        result = 31 * result + randomSeed.hashCode()
        result = 31 * result + spectatorMode.hashCode()
        return result
    }

    override fun toString(): String =
        "SkirmishLaunchConfig(mapId=$mapId, winMode=$winMode, fogMode=$fogMode, credits=$startingCredits, seats=${seats.size}, spectator=$spectatorMode)"

    companion object {
        operator fun invoke(
            mapId: String,
            mapSlug: String,
            mapDisplayName: String,
            tmxPath: Path?,
            catalogSceneId: String? = null,
            maxSpawns: Int,
            winMode: SkirmishWinMode,
            winConditionFallbackNoticeKey: String? = null,
            fogMode: SkirmishFogMode,
            startingCredits: SkirmishStartingCredits,
            moreRules: MoreMatchRules,
            fastBuild: Boolean = false,
            isFreeSandbox: Boolean = false,
            seats: List<MatchSeatConfig>,
            randomSeed: Long = 0L,
            spectatorMode: Boolean = !isFreeSandbox && seats.size >= 2 && seats.none { it.kind == MatchSeatKind.LOCAL_HUMAN },
        ): SkirmishLaunchConfig = SkirmishLaunchConfig(
            mapId = mapId,
            mapSlug = mapSlug,
            mapDisplayName = mapDisplayName,
            tmxPath = tmxPath,
            catalogSceneId = catalogSceneId,
            maxSpawns = maxSpawns,
            winMode = winMode,
            winConditionFallbackNoticeKey = winConditionFallbackNoticeKey,
            fogMode = fogMode,
            startingCredits = startingCredits,
            moreRules = moreRules,
            fastBuild = fastBuild,
            isFreeSandbox = isFreeSandbox,
            seats = java.util.Collections.unmodifiableList(seats.toList()),
            randomSeed = randomSeed,
            spectatorMode = spectatorMode,
        )
    }
}
