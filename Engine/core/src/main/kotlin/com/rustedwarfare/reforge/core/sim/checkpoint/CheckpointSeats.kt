package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/** Host-provided plugins receive only their own private payload. */
interface CheckpointAiController : AiController {
    fun saveState(): ByteArray
    fun restoreState(bytes: ByteArray)
}

internal fun StateWriter.writeSeats(host: AiSessionHost) {
    require(host.unitSkillPoliciesByPlayer.isEmpty()) { "Custom unit skills cannot be checkpointed" }
    writeAiSessionHost(host)
    stream.map(host.aiControllers) { player, controller ->
        string(player)
        host.seatRandom.getValue(player).writeTo(this)
        when (controller) {
            NoOpAiController -> int(0)
            is BasicSkirmishAiController -> {
                int(1)
                writeBasicAiProfile(controller.profile)
                writeAiPlacementConfig(controller.placementAdvisor.config)
                boolean(controller.useCohorts)
                val module = controller.tacticalModule
                require(module == null || module is AiTacticalSquadCoordinator)
                optional(module) {
                    writeAiPlacementConfig(it.placementAdvisor.config)
                    boolean(it.useCohorts)
                }
                list(controller.decisionHistory()) { writeDecisionAuditRecord(it) }
                writeStrategy(controller)
            }
            is CheckpointAiController -> {
                int(2)
                string(controller.id)
                list(controller.saveState().asList()) { int(it.toInt()) }
            }
            else -> error("Controller has no checkpoint support")
        }
    }
}

internal fun StateReader.readSeats(host: AiSessionHost, plugins: (String) -> CheckpointAiController?) {
    restoreAiSessionHost(host)
    val restored = stream.list {
        val player = string()
        val random = SeatRandom.readFrom(this)
        when (int()) {
            0 -> require(host.aiControllers[player] === NoOpAiController)
            1 -> {
                val profile = readBasicAiProfile()
                val advisor = AiPlacementAdvisor(readAiPlacementConfig())
                val cohorts = boolean()
                val tactics = optional { AiTacticalSquadCoordinator(AiPlacementAdvisor(readAiPlacementConfig()), boolean()) }
                val controller = BasicSkirmishAiController(profile, advisor, cohorts, tactics)
                host.registerAiController(world, player, controller)
                list { readDecisionAuditRecord() }.forEach(controller.history::add)
                readStrategy(controller)
            }
            2 -> {
                val id = string()
                val controller = requireNotNull(plugins(id))
                require(controller.id == id)
                host.registerAiController(world, player, controller)
                controller.restoreState(list { int().toByte() }.toByteArray())
            }
            else -> error("Unknown controller")
        }
        host.seatRandom.getValue(player).resumeFrom(random)
        player
    }
    require(restored == host.aiControllers.keys.toList())
}

private fun StateWriter.writeStrategy(ai: BasicSkirmishAiController) {
    writeBasicSkirmishAiController(ai)
    val economy = checkNotNull(ai.buildPlanner)
    writeAiReachabilityAndGeometry(economy.reachability)
    writeAiNonceSequence(economy.nonceSequence)
    writeAiConstructionDispatcher(economy.construction)
    writeAiFactoryProductionDirector(economy.production)
    writeAiEconomyExpansionPolicy(economy.economyPolicy)
    val tactics = ai.tacticalModule as? AiTacticalSquadCoordinator ?: return
    writeAiTacticalSquadCoordinator(tactics)
    writeAiReachabilityAndGeometry(tactics.reachability)
    writeAiIntelAndThreatTracker(tactics.intelTracker)
    tactics.intelTracker.sectorMap?.let { writeTacticalSectorMap(it) }
    writeAiSquadMissions(tactics.missions)
    writeAiDefenseAndScoutingDriver(tactics.defenseAndScouting)
    writeAiSpecialOrdnanceAndSlotDirector(tactics.specialOrdnance)
    writeAiFieldMaintenanceAndRetreatDirector(tactics.fieldMaintenance)
    writeOffensiveRoutePlanner(tactics.routes)
    writeAttackWaveTracker(tactics.routes.waves)
}

private fun StateReader.readStrategy(ai: BasicSkirmishAiController) {
    restoreBasicSkirmishAiController(ai)
    val economy = checkNotNull(ai.buildPlanner)
    restoreAiReachabilityAndGeometry(economy.reachability)
    restoreAiNonceSequence(economy.nonceSequence)
    restoreAiConstructionDispatcher(economy.construction)
    restoreAiFactoryProductionDirector(economy.production)
    restoreAiEconomyExpansionPolicy(economy.economyPolicy)
    val tactics = ai.tacticalModule as? AiTacticalSquadCoordinator ?: return
    restoreAiTacticalSquadCoordinator(tactics)
    restoreAiReachabilityAndGeometry(tactics.reachability)
    restoreAiIntelAndThreatTracker(tactics.intelTracker)
    tactics.intelTracker.sectorMap?.let { restoreTacticalSectorMap(it) }
    restoreAiSquadMissions(tactics.missions)
    restoreAiDefenseAndScoutingDriver(tactics.defenseAndScouting)
    restoreAiSpecialOrdnanceAndSlotDirector(tactics.specialOrdnance)
    restoreAiFieldMaintenanceAndRetreatDirector(tactics.fieldMaintenance)
    restoreOffensiveRoutePlanner(tactics.routes)
    restoreAttackWaveTracker(tactics.routes.waves)
    val tracker = tactics.routes.waves
    for (wave in tracker.waves) for (id in wave.members.keys) {
        require(tracker.assignments.put(id, wave) == null)
    }
}
