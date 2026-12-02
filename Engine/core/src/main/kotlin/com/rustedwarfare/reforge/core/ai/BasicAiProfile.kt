package com.rustedwarfare.reforge.core.ai

/**
 * Skirmish AI difficulty tiers (`SPEC §4` / `ADR-019`).
 *
 * All three tiers operate with **zero** credit cheating and **zero** fog-of-war maphack:
 * strength differences come strictly from decision cadence, expansion/upgrade depth, tech ceiling,
 * squad staging discipline, threat-reactive counter composition, and repair/retreat discipline.
 */
enum class BasicAiDifficulty {
    EASY,
    NORMAL,
    HARD,
}

/**
 * Pure data-driven tuning profile for [BasicSkirmishAiController] (`SPEC §4` / `ENG-P022-003`–`005`).
 */
data class BasicAiProfile(
    val difficulty: BasicAiDifficulty,
    val economyCadenceSeconds: Double,
    val tacticalCadenceSeconds: Double,
    val maxTechTier: AiUnitTier,
    val allowExperimentalUnits: Boolean,
    val allowOffensiveNukes: Boolean,
    val allowAntiNuke: Boolean,
    val targetBuilders: Int,
    val highFundsBonusBuilders: Int,
    val maxExtractors: Int,
    val maxExtractorUpgradeDepth: Int,
    val targetBaseFactories: Int,
    val highFundsBonusFactories: Int,
    val targetPassiveGenerators: Int,
    val targetAntiAirTurrets: Int,
    val targetGroundTurrets: Int,
    val targetRepairBays: Int,
    val emergencyReserveCredits: Double,
    val excessBufferWindowSeconds: Double,
    val maxFactoryQueueDepth: Int,
    val highFundsFactoryQueueDepth: Int,
    val squadMinUnits: Int,
    val squadMinTotalValue: Double,
    val scoutCount: Int,
    val enableThreatAntiAirBoost: Boolean,
    val enableDomainCounterComposition: Boolean,
    val enableActiveBuilderMaintenance: Boolean,
    val enableHardUnitRetreatRepair: Boolean,
) {
    init {
        require(economyCadenceSeconds > 0.0 && economyCadenceSeconds.isFinite()) { "economyCadenceSeconds must be positive" }
        require(tacticalCadenceSeconds > 0.0 && tacticalCadenceSeconds.isFinite()) { "tacticalCadenceSeconds must be positive" }
        require(excessBufferWindowSeconds > 0.0 && excessBufferWindowSeconds.isFinite()) { "excessBufferWindowSeconds must be positive" }
        require(targetBuilders >= 1) { "targetBuilders must be >= 1" }
        require(maxFactoryQueueDepth >= 1) { "maxFactoryQueueDepth must be >= 1" }
    }

    companion object {
        const val TICKS_PER_SECOND: Int = 60

        val EASY: BasicAiProfile = BasicAiProfile(
            difficulty = BasicAiDifficulty.EASY,
            economyCadenceSeconds = 4.0,
            tacticalCadenceSeconds = 1.5,
            maxTechTier = AiUnitTier.T2,
            allowExperimentalUnits = false,
            allowOffensiveNukes = false,
            allowAntiNuke = false,
            targetBuilders = 2,
            highFundsBonusBuilders = 1,
            maxExtractors = 2,
            maxExtractorUpgradeDepth = 0,
            targetBaseFactories = 1,
            highFundsBonusFactories = 2,
            targetPassiveGenerators = 0,
            targetAntiAirTurrets = 1,
            targetGroundTurrets = 1,
            targetRepairBays = 0,
            emergencyReserveCredits = 420.0,
            excessBufferWindowSeconds = 18.0,
            maxFactoryQueueDepth = 1,
            highFundsFactoryQueueDepth = 2,
            squadMinUnits = 3,
            squadMinTotalValue = 1_400.0,
            scoutCount = 1,
            enableThreatAntiAirBoost = false,
            enableDomainCounterComposition = false,
            enableActiveBuilderMaintenance = false,
            enableHardUnitRetreatRepair = false,
        )

        val NORMAL: BasicAiProfile = BasicAiProfile(
            difficulty = BasicAiDifficulty.NORMAL,
            economyCadenceSeconds = 2.0,
            tacticalCadenceSeconds = 0.8,
            maxTechTier = AiUnitTier.T2,
            allowExperimentalUnits = false,
            allowOffensiveNukes = false,
            allowAntiNuke = true,
            targetBuilders = 3,
            highFundsBonusBuilders = 2,
            maxExtractors = 7,
            maxExtractorUpgradeDepth = 2,
            targetBaseFactories = 3,
            highFundsBonusFactories = 3,
            targetPassiveGenerators = 2,
            targetAntiAirTurrets = 2,
            targetGroundTurrets = 2,
            targetRepairBays = 1,
            emergencyReserveCredits = 340.0,
            excessBufferWindowSeconds = 12.0,
            maxFactoryQueueDepth = 2,
            highFundsFactoryQueueDepth = 3,
            squadMinUnits = 5,
            squadMinTotalValue = 2_400.0,
            scoutCount = 1,
            enableThreatAntiAirBoost = true,
            enableDomainCounterComposition = false,
            enableActiveBuilderMaintenance = true,
            enableHardUnitRetreatRepair = false,
        )

        val HARD: BasicAiProfile = BasicAiProfile(
            difficulty = BasicAiDifficulty.HARD,
            economyCadenceSeconds = 1.0,
            tacticalCadenceSeconds = 0.5,
            maxTechTier = AiUnitTier.EXPERIMENTAL,
            allowExperimentalUnits = true,
            allowOffensiveNukes = true,
            allowAntiNuke = true,
            targetBuilders = 4,
            highFundsBonusBuilders = 3,
            maxExtractors = 28,
            maxExtractorUpgradeDepth = 3,
            targetBaseFactories = 5,
            highFundsBonusFactories = 4,
            targetPassiveGenerators = 4,
            targetAntiAirTurrets = 3,
            targetGroundTurrets = 3,
            targetRepairBays = 1,
            emergencyReserveCredits = 240.0,
            excessBufferWindowSeconds = 8.0,
            maxFactoryQueueDepth = 3,
            highFundsFactoryQueueDepth = 4,
            squadMinUnits = 6,
            squadMinTotalValue = 3_200.0,
            scoutCount = 2,
            enableThreatAntiAirBoost = true,
            enableDomainCounterComposition = true,
            enableActiveBuilderMaintenance = true,
            enableHardUnitRetreatRepair = true,
        )

        fun forDifficulty(difficulty: BasicAiDifficulty): BasicAiProfile = when (difficulty) {
            BasicAiDifficulty.EASY -> EASY
            BasicAiDifficulty.NORMAL -> NORMAL
            BasicAiDifficulty.HARD -> HARD
        }
    }
}
