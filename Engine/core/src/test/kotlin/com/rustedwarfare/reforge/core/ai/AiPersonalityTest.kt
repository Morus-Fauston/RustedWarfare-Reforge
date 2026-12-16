package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*

class AiPersonalityTest {
    @Test
    fun executionLimitsFollowDifficultyAndWeightsOnlyChangePreferences() {
        for (difficulty in BasicAiDifficulty.entries) {
            val base = BasicAiProfile.forDifficulty(difficulty)
            assertSame(base, BasicAiProfile.forMatch(difficulty, AiPersonality.BALANCED))
            for (style in AiPersonality.entries) {
                val controller = assertIs<BasicSkirmishAiController>(BasicAiControllerFactory.create(difficulty, style))
                val profile = controller.profile
                assertEquals(style, profile.personality)
                assertEquals(base.tacticalCadenceSeconds, profile.tacticalCadenceSeconds)
                assertEquals(base.economyCadenceSeconds, profile.economyCadenceSeconds)
                assertEquals(base.maxTechTier, profile.maxTechTier)
                assertEquals(base.enableHardUnitRetreatRepair, profile.enableHardUnitRetreatRepair)
                assertEquals(base.maxCommands, profile.maxCommands)
                assertEquals(base.maxSquads, profile.maxSquads)
                assertEquals(base.maxFactoryUpgradeDepth, profile.maxFactoryUpgradeDepth)
            }
        }
        for (style in AiPersonality.entries) {
            val tiers = BasicAiDifficulty.entries.map { BasicAiProfile.forMatch(it, style) }
            for ((slower, faster) in tiers.zipWithNext()) {
                assertTrue(slower.tacticalCadenceSeconds > faster.tacticalCadenceSeconds)
                assertTrue(slower.economyCadenceSeconds > faster.economyCadenceSeconds)
                assertTrue(slower.maxCommands < faster.maxCommands && slower.maxSquads < faster.maxSquads)
                assertTrue(slower.maxFactoryUpgradeDepth < faster.maxFactoryUpgradeDepth)
                assertTrue(slower.maxTechTier.level <= faster.maxTechTier.level)
            }
            assertEquals(listOf(false, true, true), tiers.map { it.enableActiveBuilderMaintenance })
            assertEquals(listOf(false, false, true), tiers.map { it.enableHardUnitRetreatRepair })
        }
    }

    private data class Opening(
        var departure: Long = Long.MAX_VALUE, var rally: RallyThresholdTier? = null,
        var defense: Int = 0, var air: Int = 0, var mines: Int = 0, var upgrades: Int = 0,
    )

    private fun opening(style: AiPersonality, investment: Boolean, modest: Boolean = false): Opening {
        val seats = listOf(10 to 30, 114 to 30)
        val units = buildList {
            repeat(5) { add(UnitSpawn("tank$it", "p1", "c_tank", Position(460.0, 360.0 + it * 52), 0.0)) }
            add(UnitSpawn("factory", "p1", "landFactory", Position(310.0, 410.0), 0.0))
            if (investment) {
                repeat(8) { add(UnitSpawn("builder$it", "p1", "builder", Position(120.0 + it * 40, 520.0), 0.0)) }
                repeat(2) { add(UnitSpawn("mine$it", "p1", "extractorT1", Position(110.0 + it * 100, 750.0), 0.0)) }
            }
        }
        val pools = (5..25 step 5).map { it to 37 }.toSet()
        val input = TacticalBattle.scenario(128, 64, seats, units, pools = pools)
        val funds = if (modest) 6_000L else if (investment) 60_000L else 4_000L
        val sim = TacticalBattle.open(input.copy(economyContract = EconomyContract(mapOf("p1" to funds, "p2" to funds))))
        val profile = BasicAiProfile.forMatch(BasicAiDifficulty.NORMAL, style)
        val bot = BasicSkirmishAiController(profile)
        val result = Opening()
        try {
            sim.registerAiController(sim.world, "p2", NoOpAiController)
            sim.registerAiController(sim.world, "p1", object : AiController by bot {
                lateinit var roster: AiRosterIndex
                override fun onMatchStart(context: AiMatchContext) {
                    bot.onMatchStart(context)
                    roster = AiRosterIndex.build(context)
                }
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                    bot.onStep(observation, object : AiCommandSink by sink {
                        override fun submit(action: Action): ActionResult {
                            assertFalse(action is SurrenderAction)
                            val receipt = sink.submit(action)
                            if (receipt is ActionResult.Accepted) {
                                if (action is BuildAction) {
                                    if (action.buildingTypeId in roster.allTurretTypeIds) result.defense++
                                    if (action.buildingTypeId in roster.antiAirTurretTypeIds) result.air++
                                    if (action.buildingTypeId in roster.extractorTypeIds) result.mines++
                                }
                                if (action is UpgradeAction && action.unitId.startsWith("mine")) result.upgrades++
                            }
                            return receipt
                        }
                    })
                }
            })
            var credits = funds.toDouble()
            for (s in 0L..(if (modest) 119L else if (investment) 1800L else 3600L)) {
                val frame = sim.advance(Step(s, 1.0, "sim-tick"))
                val current = assertNotNull(sim.observePlayer(sim.world, "p1").credits)
                assertTrue(current - credits < 500.0)
                credits = current
                if (!investment) {
                    val rally = frame.units.firstNotNullOfOrNull { u ->
                        u.tasks.firstOrNull { it.kind == UnitTaskKind.RALLY_WAIT }
                    } ?: continue
                    result.departure = s
                    result.rally = rally.rallyTier
                    break
                }
            }
            return result
        } finally { sim.close() }
    }

    @Test
    fun sameSeedChangesActualLaunchThresholdAndOpeningInvestment() {
        val attack = AiPersonality.entries.associateWith { opening(it, investment = false) }
        val spending = AiPersonality.entries.associateWith { opening(it, investment = true) }
        println("waves $attack spending $spending")
        val rush = attack.getValue(AiPersonality.AGGRESSIVE)
        val steady = attack.getValue(AiPersonality.DEFENSIVE)
        val balanced = attack.getValue(AiPersonality.BALANCED)
        assertEquals(RallyThresholdTier.FAST_60, rush.rally)
        assertEquals(RallyThresholdTier.STANDARD_85, steady.rally)
        assertTrue(rush.departure < balanced.departure && balanced.departure <= steady.departure)
        val defense = spending.getValue(AiPersonality.DEFENSIVE)
        val economy = spending.getValue(AiPersonality.ECONOMIC)
        val normal = spending.getValue(AiPersonality.BALANCED)
        assertTrue(defense.defense > normal.defense && defense.air > normal.air)
        assertTrue(economy.upgrades > normal.upgrades && economy.mines > 0)
        assertTrue(economy.defense < defense.defense)
        val expansion = opening(AiPersonality.ECONOMIC, investment = true, modest = true)
        val standard = opening(AiPersonality.BALANCED, investment = true, modest = true)
        assertTrue(expansion.mines > standard.mines, "expansion=$expansion standard=$standard")
    }
    @Test
    fun everyPresetWithEmptyTreasuryReceivesOnlyEarnedIncome() {
        val start = TacticalBattle.scenario(100, 60, listOf(9 to 20, 88 to 20)).copy(
            economyContract = EconomyContract(mapOf("p1" to 0L, "p2" to 0L)),
        )
        for (style in AiPersonality.entries) for (tier in BasicAiDifficulty.entries) {
            val sim = TacticalBattle.open(start)
            try {
                sim.registerAiController(sim.world, "p1", BasicAiControllerFactory.create(tier, style))
                sim.registerAiController(sim.world, "p2", NoOpAiController)
                repeat(120) { step ->
                    val frame = sim.advance(Step(step.toLong(), 1.0, "sim-tick"))
                    val stats = assertNotNull(frame.matchOutcome).playerStats.associateBy { it.playerId }
                    val earned = stats.getValue("p1").totalIncomeCredits
                    assertEquals(stats.getValue("p2").totalIncomeCredits, earned)
                    assertEquals(earned, sim.observePlayer(sim.world, "p1").credits, "$style $tier $step")
                    if (step == 119) assertTrue(earned > 0.0)
                }
            } finally { sim.close() }
        }
    }
}
