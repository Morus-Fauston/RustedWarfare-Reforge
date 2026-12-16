package com.rustedwarfare.reforge.core.ai

/**
 * Factory creating Phase IX skirmish AI controllers from difficulty configuration
 * (`ENG-P022-005` / `SPEC §4` / `ADR-019`).
 *
 * - `null` (idle / sandbox dummy seats) resolves to [NoOpAiController].
 * - [BasicAiDifficulty.EASY], [BasicAiDifficulty.NORMAL], and [BasicAiDifficulty.HARD]
 *   resolve to independent [BasicSkirmishAiController] instances backed by their
 *   corresponding zero-cheat [BasicAiProfile].
 */
object BasicAiControllerFactory {
    fun create(
        difficulty: BasicAiDifficulty?, personality: AiPersonality = AiPersonality.BALANCED, useCohorts: Boolean = true,
    ): AiController =
        if (difficulty == null) {
            NoOpAiController
        } else {
            BasicSkirmishAiController(BasicAiProfile.forMatch(difficulty, personality), useCohorts = useCohorts)
        }

    fun createForProfile(profile: BasicAiProfile): BasicSkirmishAiController =
        BasicSkirmishAiController(profile)
}
