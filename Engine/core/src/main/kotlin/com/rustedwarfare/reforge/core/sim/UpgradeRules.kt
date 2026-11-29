package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.OrdinaryUpgradeContent

/** Open capability-driven upgrade validation over loaded definitions (zero hardcoded unit IDs). */
internal object UpgradeRules {
    fun validate(input: Scenario, registration: UpgradeRegistration = UpgradeRegistration()): SimulationError? {
        fun invalid() = SimulationError("unsupported-upgrade", "Expected a complete finite ordinary upgrade registration")
        for ((key, source) in input.unitDefinitions) {
            if (source.className == "AuthoredEconomicBuilding") {
                if (input.economyContract == null || key != source.id ||
                    com.rustedwarfare.reforge.core.content.AuthorEconomicRules.invalidAction(source, input.unitDefinitions) != null)
                    return invalid()
                continue
            }
            val profile = source.upgrades ?: continue
            if (profile.actions.any { it.completionCredits != 0L }) return invalid()
            if (source.className == "AuthoredBuilding") {
                val target = profile.actions.singleOrNull()?.targetTypeId?.let(input.unitDefinitions::get)
                    ?: return invalid()
                if (input.economyContract == null || key != source.id ||
                    !com.rustedwarfare.reforge.core.content.AuthorFactoryRules.supports(source, input.unitDefinitions) ||
                    !com.rustedwarfare.reforge.core.content.AuthorFactoryRules.supports(target, input.unitDefinitions) ||
                    !com.rustedwarfare.reforge.core.content.AuthorFactoryRules.upgrade(source, target)) return invalid()
                continue
            }
            val exitProfile = source.production?.exitProfile
            if (exitProfile in setOf(
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA,
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_AIR,
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.CUSTOM_MECH,
                )) {
                val validFactory = when (exitProfile) {
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA -> FactoryExit::supportsSeaFactory
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_AIR -> FactoryExit::supportsAirFactory
                    com.rustedwarfare.reforge.core.content.FactoryExitProfile.CUSTOM_MECH -> FactoryExit::supportsMechFactory
                    else -> { _ -> false }
                }
                if (input.economyContract == null || key != source.id || !validFactory(source) || profile.actions.isEmpty() ||
                    profile.actions.map { it.actionKey }.distinct().size != profile.actions.size) return invalid()
                for (action in profile.actions) {
                    if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
                        !action.rate.isFinite() || action.rate <= 0f) return invalid()
                    val target = input.unitDefinitions[action.targetTypeId] ?: return invalid()
                    if (target.id != action.targetTypeId || !validFactory(target) ||
                        (target.techLevel <= source.techLevel && target.upgrades != null)) return invalid()
                }
                continue
            }
            if (economicEligible(source)) {
                if (input.economyContract == null || key != source.id || profile.actions.isEmpty() ||
                    profile.actions.map { it.actionKey }.distinct().size != profile.actions.size ||
                    hasUpgradeCycle(source.id, input.unitDefinitions)) return invalid()
                for (action in profile.actions) {
                    if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
                        !action.rate.isFinite() || action.rate <= 0f) return invalid()
                    val target = input.unitDefinitions[action.targetTypeId] ?: return invalid()
                    val sourcePrice = input.maintenanceContract?.basePrices?.get(source.id) ?: source.construction?.price
                    val targetPrice = input.maintenanceContract?.basePrices?.get(target.id) ?: target.construction?.price
                    val maintenanceMismatch = sourcePrice != null && targetPrice != null && sourcePrice + action.price != targetPrice
                    val legacyEconomicMismatch = source.className == "CustomEconomicBuilding" &&
                        action.actionKey != (if (target.upgrades != null) "upgrade_t2" else "upgrade_t3")
                    if (target.id != action.targetTypeId || !economicEligible(target) ||
                        target.techLevel < source.techLevel ||
                        legacyEconomicMismatch ||
                        maintenanceMismatch ||
                        target.movement != source.movement || target.radius != source.radius ||
                        target.building?.footprint != source.building?.footprint ||
                        target.building?.placementFootprint != source.building?.placementFootprint ||
                        target.building?.anchor != source.building?.anchor ||
                        target.building?.requiresResourcePool != source.building?.requiresResourcePool) return invalid()
                }
                continue
            }
            if (input.economyContract == null || key != source.id || !eligible(source) || profile.actions.isEmpty() ||
                profile.actions.map { it.actionKey }.distinct().size != profile.actions.size) return invalid()
            val explicitTargets = registration.turrets[source.id]
            if (explicitTargets != null && (profile.actions.size != explicitTargets.size || explicitTargets.isEmpty() ||
                    profile.actions.map { it.actionKey }.toSet() != explicitTargets.keys)) return invalid()
            if (explicitTargets == null && hasUpgradeCycle(source.id, input.unitDefinitions)) return invalid()
            for (action in profile.actions) {
                if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
                    !action.rate.isFinite() || action.rate <= 0f) return invalid()
                val target = input.unitDefinitions[action.targetTypeId] ?: return invalid()
                if (target.id != action.targetTypeId || !eligible(target) ||
                    target.radius != source.radius || target.building?.footprint != source.building?.footprint ||
                    target.building?.anchor != source.building?.anchor) return invalid()
                if (explicitTargets != null) {
                    val regTarget = explicitTargets[action.actionKey] ?: return invalid()
                    if (action.targetTypeId != regTarget.targetTypeId || target.upgrades != null ||
                        (target.combat?.projectile?.ground != null) != regTarget.groundProjectile) return invalid()
                }
            }
        }
        return null
    }

    private fun hasUpgradeCycle(startId: String, definitions: Map<String, UnitDefinition>): Boolean {
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        fun dfs(id: String): Boolean {
            if (!visiting.add(id)) return true
            if (visited.add(id)) {
                for (action in definitions[id]?.upgrades?.actions.orEmpty()) {
                    if (dfs(action.targetTypeId)) return true
                }
            }
            visiting.remove(id)
            return false
        }
        return dfs(startId)
    }

    private fun eligible(unit: UnitDefinition): Boolean = unit.movement.type == MovementType.NONE &&
        unit.building != null && (unit.combat != null || unit.pointDefense != null) && unit.durability != null &&
        unit.production == null && (unit.combat == null || unit.combat.maxHp == unit.durability.maxHp) &&
        unit.durability.maxHp.toFloat().let { it.isFinite() && it > 0f }

    private fun economicEligible(unit: UnitDefinition): Boolean = unit.movement.type == MovementType.NONE &&
        unit.building != null && unit.construction != null && unit.income != null && unit.durability != null &&
        unit.combat == null && unit.production == null && unit.pointDefense == null && unit.builder == null &&
        unit.durability.maxHp.toFloat().let { it.isFinite() && it > 0f }
}
