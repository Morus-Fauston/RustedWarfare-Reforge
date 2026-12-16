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
    val waveEscalationStepMultiplier: Double = 0.0,
    val maxWaveEscalationSteps: Int = 0,
    val extractorUpgradeSurplusMultiplier: Double = 2.40,
    val maxUpgradedExtractors: Int = Int.MAX_VALUE,
    val maxFactoryUpgradeDepth: Int = 2,
    val maxUpgradedFactories: Int = Int.MAX_VALUE,
    val maxCombatUnitCost: Long = Long.MAX_VALUE,
    val personality: AiPersonality = AiPersonality.BALANCED,
) {
    /** One whole group order is one dispatch, regardless of how many members receive it. */
    val maxCommands: Int get() = when (difficulty) {
        BasicAiDifficulty.EASY -> 12
        BasicAiDifficulty.NORMAL -> 24
        BasicAiDifficulty.HARD -> 48
    }
    val maxSquads: Int get() = when (difficulty) {
        BasicAiDifficulty.EASY -> 3
        BasicAiDifficulty.NORMAL -> 6
        BasicAiDifficulty.HARD -> 10
    }

    init {
        require(economyCadenceSeconds > 0.0 && economyCadenceSeconds.isFinite()) { "economyCadenceSeconds must be positive" }
        require(tacticalCadenceSeconds > 0.0 && tacticalCadenceSeconds.isFinite()) { "tacticalCadenceSeconds must be positive" }
        require(excessBufferWindowSeconds > 0.0 && excessBufferWindowSeconds.isFinite()) { "excessBufferWindowSeconds must be positive" }
        require(targetBuilders >= 1) { "targetBuilders must be >= 1" }
        require(maxFactoryQueueDepth >= 1) { "maxFactoryQueueDepth must be >= 1" }
        require(waveEscalationStepMultiplier >= 0.0 && waveEscalationStepMultiplier.isFinite()) { "waveEscalationStepMultiplier must be >= 0" }
        require(maxWaveEscalationSteps >= 0) { "maxWaveEscalationSteps must be >= 0" }
        require(extractorUpgradeSurplusMultiplier >= 1.0 && extractorUpgradeSurplusMultiplier.isFinite()) { "extractorUpgradeSurplusMultiplier must be >= 1.0" }
        require(maxUpgradedExtractors >= 0) { "maxUpgradedExtractors must be >= 0" }
        require(maxFactoryUpgradeDepth >= 0) { "maxFactoryUpgradeDepth must be >= 0" }
        require(maxUpgradedFactories >= 0) { "maxUpgradedFactories must be >= 0" }
        require(maxCombatUnitCost > 0L) { "maxCombatUnitCost must be positive" }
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
            targetBuilders = 1,
            highFundsBonusBuilders = 1,
            maxExtractors = 4,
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
            waveEscalationStepMultiplier = 0.0,
            maxWaveEscalationSteps = 0,
            extractorUpgradeSurplusMultiplier = 3.50,
            maxUpgradedExtractors = 0,
            maxFactoryUpgradeDepth = 0,
            maxUpgradedFactories = 0,
            maxCombatUnitCost = 950L,
        )

        val NORMAL: BasicAiProfile = BasicAiProfile(
            difficulty = BasicAiDifficulty.NORMAL,
            economyCadenceSeconds = 2.0,
            tacticalCadenceSeconds = 0.8,
            maxTechTier = AiUnitTier.T2,
            allowExperimentalUnits = false,
            allowOffensiveNukes = false,
            allowAntiNuke = true,
            targetBuilders = 2,
            highFundsBonusBuilders = 2,
            maxExtractors = 8,
            maxExtractorUpgradeDepth = 1,
            targetBaseFactories = 2,
            highFundsBonusFactories = 3,
            targetPassiveGenerators = 0,
            targetAntiAirTurrets = 1,
            targetGroundTurrets = 1,
            targetRepairBays = 0,
            emergencyReserveCredits = 340.0,
            excessBufferWindowSeconds = 12.0,
            maxFactoryQueueDepth = 2,
            highFundsFactoryQueueDepth = 3,
            squadMinUnits = 4,
            squadMinTotalValue = 2_000.0,
            scoutCount = 1,
            enableThreatAntiAirBoost = true,
            enableDomainCounterComposition = false,
            enableActiveBuilderMaintenance = true,
            enableHardUnitRetreatRepair = false,
            waveEscalationStepMultiplier = 0.25,
            maxWaveEscalationSteps = 3,
            extractorUpgradeSurplusMultiplier = 2.40,
            maxUpgradedExtractors = 1,
            maxFactoryUpgradeDepth = 1,
            maxUpgradedFactories = 1,
            maxCombatUnitCost = 1_550L,
        )

        val HARD: BasicAiProfile = BasicAiProfile(
            difficulty = BasicAiDifficulty.HARD,
            economyCadenceSeconds = 1.0,
            tacticalCadenceSeconds = 0.5,
            maxTechTier = AiUnitTier.EXPERIMENTAL,
            allowExperimentalUnits = true,
            allowOffensiveNukes = true,
            allowAntiNuke = true,
            targetBuilders = 3,
            highFundsBonusBuilders = 3,
            maxExtractors = 28,
            maxExtractorUpgradeDepth = 3,
            targetBaseFactories = 4,
            highFundsBonusFactories = 4,
            targetPassiveGenerators = 1,
            targetAntiAirTurrets = 2,
            targetGroundTurrets = 1,
            targetRepairBays = 1,
            emergencyReserveCredits = 300.0,
            excessBufferWindowSeconds = 11.0,
            maxFactoryQueueDepth = 3,
            highFundsFactoryQueueDepth = 4,
            squadMinUnits = 4,
            squadMinTotalValue = 1_850.0,
            scoutCount = 1,
            enableThreatAntiAirBoost = true,
            enableDomainCounterComposition = true,
            enableActiveBuilderMaintenance = true,
            enableHardUnitRetreatRepair = true,
            waveEscalationStepMultiplier = 0.25,
            maxWaveEscalationSteps = 3,
            extractorUpgradeSurplusMultiplier = 1.65,
            maxUpgradedExtractors = Int.MAX_VALUE,
            maxFactoryUpgradeDepth = 2,
            maxUpgradedFactories = Int.MAX_VALUE,
            maxCombatUnitCost = Long.MAX_VALUE,
        )

        fun forMatch(difficulty: BasicAiDifficulty, personality: AiPersonality): BasicAiProfile =
            personality.applyTo(forDifficulty(difficulty))

        fun forDifficulty(difficulty: BasicAiDifficulty): BasicAiProfile = when (difficulty) {
            BasicAiDifficulty.EASY -> EASY
            BasicAiDifficulty.NORMAL -> NORMAL
            BasicAiDifficulty.HARD -> HARD
        }
    }
}
