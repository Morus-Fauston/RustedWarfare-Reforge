package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.content.ContentSetValidator
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NativeFactoryRules
import com.rustedwarfare.reforge.core.content.OrdinaryUpgradeContent
import com.rustedwarfare.reforge.core.content.UpgradeActionProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.*

/** Open capability-driven upgrade validation over loaded definitions (zero hardcoded unit IDs). */
internal object UpgradeRules {
    fun validate(input: Scenario, registration: UpgradeRegistration = UpgradeRegistration()): SimulationError? {
        fun invalid() = SimulationError("unsupported-upgrade", "Expected a complete finite ordinary upgrade registration")
        val seal = ContentSetValidator.sealOf(input.unitDefinitions)
        if (seal != null && seal.validatedUpgradeGraph &&
            input.maintenanceContract == null && registration.turrets.isEmpty()
        ) {
            if (seal.hasUpgrades && input.economyContract == null) return invalid()
            return null
        }
        val cycleGraph = LinkedHashMap<String, List<UpgradeActionProfile>>()
        val incomingEdges = HashMap<String, MutableList<Pair<UnitDefinition, UpgradeActionProfile>>>()
        for ((key, source) in input.unitDefinitions) {
            if (source.className == "AuthoredEconomicBuilding" || source.className == "AuthoredBuilding") continue
            val profile = source.upgrades ?: continue
            if (key != source.id) continue
            val exitProfile = source.production?.exitProfile
            if (exitProfile in NativeFactoryRules.FACTORY_EXIT_PROFILES) continue
            if (economicEligible(source) || (eligible(source) && registration.turrets[source.id] == null)) {
                cycleGraph[source.id] = profile.actions
            }
            if (economicEligible(source) || eligible(source)) {
                for (action in profile.actions) {
                    incomingEdges.getOrPut(action.targetTypeId) { ArrayList(2) }.add(source to action)
                }
            }
        }
        if (cycleGraph.isNotEmpty() && ContentSetValidator.hasInvalidOrExploitableUpgradeCycle(cycleGraph)) return invalid()

        for ((key, source) in input.unitDefinitions) {
            validateSourceUpgrades(key, source, input, registration, incomingEdges)?.let { return it }
        }
        return null
    }

    private fun validateSourceUpgrades(
        key: String,
        source: UnitDefinition,
        input: Scenario,
        registration: UpgradeRegistration,
        incomingEdges: Map<String, List<Pair<UnitDefinition, UpgradeActionProfile>>>,
    ): SimulationError? {
        fun invalid() = SimulationError("unsupported-upgrade", "Expected a complete finite ordinary upgrade registration")
        if (source.className == "AuthoredEconomicBuilding") {
            return if (input.economyContract == null || key != source.id ||
                com.rustedwarfare.reforge.core.content.AuthorEconomicRules.invalidAction(source, input.unitDefinitions) != null
            ) invalid() else null
        }
        val profile = source.upgrades ?: return null
        if (profile.actions.any { it.completionCredits < 0L || (it.completionCredits > 0L && it.price != 0L) }) return invalid()
        if (source.className == "AuthoredBuilding") {
            val target = profile.actions.singleOrNull()?.targetTypeId?.let(input.unitDefinitions::get)
                ?: return invalid()
            return if (input.economyContract == null || key != source.id ||
                !com.rustedwarfare.reforge.core.content.AuthorFactoryRules.supports(source, input.unitDefinitions) ||
                !com.rustedwarfare.reforge.core.content.AuthorFactoryRules.supports(target, input.unitDefinitions) ||
                !com.rustedwarfare.reforge.core.content.AuthorFactoryRules.upgrade(source, target)
            ) invalid() else null
        }
        val exitProfile = source.production?.exitProfile
        if (exitProfile in NativeFactoryRules.FACTORY_EXIT_PROFILES) {
            return validateNativeFactoryUpgrades(key, source, checkNotNull(exitProfile), profile.actions, input)
        }
        val isEconomic = economicEligible(source)
        if (!isEconomic && !eligible(source)) return invalid()
        if (input.economyContract == null || key != source.id || profile.actions.isEmpty() ||
            profile.actions.map { it.actionKey }.distinct().size != profile.actions.size
        ) return invalid()
        val explicitTargets = if (isEconomic) null else registration.turrets[source.id]
        if (explicitTargets != null && (profile.actions.size != explicitTargets.size || explicitTargets.isEmpty() ||
                profile.actions.map { it.actionKey }.toSet() != explicitTargets.keys)
        ) return invalid()

        for (action in profile.actions) {
            validateBuildingUpgradeAction(source, action, isEconomic, explicitTargets, input, incomingEdges)?.let { return it }
        }
        return null
    }

    private fun validateNativeFactoryUpgrades(
        key: String,
        source: UnitDefinition,
        exitProfile: com.rustedwarfare.reforge.core.content.FactoryExitProfile,
        actions: List<UpgradeActionProfile>,
        input: Scenario,
    ): SimulationError? {
        fun invalid() = SimulationError("unsupported-upgrade", "Expected a complete finite ordinary upgrade registration")
        if (input.economyContract == null || key != source.id ||
            !NativeFactoryRules.supportsByExitProfile(exitProfile, source) ||
            actions.isEmpty() || actions.map { it.actionKey }.distinct().size != actions.size
        ) return invalid()
        for (action in actions) {
            if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
                !action.rate.isFinite() || action.rate <= 0f || action.completionCredits != 0L
            ) return invalid()
            val target = input.unitDefinitions[action.targetTypeId] ?: return invalid()
            if (target.id != action.targetTypeId || !NativeFactoryRules.supportsByExitProfile(exitProfile, target) ||
                (target.techLevel <= source.techLevel && target.upgrades != null)
            ) return invalid()
        }
        return null
    }

    private fun validateBuildingUpgradeAction(
        source: UnitDefinition,
        action: UpgradeActionProfile,
        isEconomic: Boolean,
        explicitTargets: Map<String, OrdinaryUpgradeContent.TurretTarget>?,
        input: Scenario,
        incomingEdges: Map<String, List<Pair<UnitDefinition, UpgradeActionProfile>>>,
    ): SimulationError? {
        fun invalid() = SimulationError("unsupported-upgrade", "Expected a complete finite ordinary upgrade registration")
        if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
            !action.rate.isFinite() || action.rate <= 0f
        ) return invalid()
        val target = input.unitDefinitions[action.targetTypeId] ?: return invalid()
        val downgrade = action.completionCredits > 0L
        if (target.id != action.targetTypeId ||
            target.radius != source.radius ||
            target.building?.footprint != source.building?.footprint ||
            target.building?.placementFootprint != source.building?.placementFootprint ||
            target.building?.anchor != source.building?.anchor ||
            target.building?.requiresResourcePool != source.building?.requiresResourcePool ||
            target.building?.foundationMovementType != source.building?.foundationMovementType ||
            invalidDowngradeOrRefund(source, target, action, input, incomingEdges)
        ) return invalid()

        if (isEconomic) {
            val sourcePrice = effectivePrice(source, input)
            val targetPrice = effectivePrice(target, input)
            val targetHasRefund = target.upgrades?.actions?.any { it.completionCredits > 0L } == true
            val maintenanceMismatch = !downgrade && !targetHasRefund &&
                sourcePrice != null && targetPrice != null && sourcePrice + action.price != targetPrice
            val legacyEconomicMismatch = source.className == "CustomEconomicBuilding" &&
                action.actionKey != (if (target.upgrades != null) "upgrade_t2" else "upgrade_t3")
            if (!economicEligible(target) ||
                (!downgrade && target.techLevel < source.techLevel) ||
                (downgrade && target.techLevel > source.techLevel) ||
                legacyEconomicMismatch ||
                maintenanceMismatch ||
                target.movement != source.movement
            ) return invalid()
        } else {
            if (!eligible(target) ||
                (source.combat != null || source.pointDefense != null) != (target.combat != null || target.pointDefense != null)
            ) {
                return invalid()
            }
            if (explicitTargets != null) {
                val regTarget = explicitTargets[action.actionKey] ?: return invalid()
                if (action.completionCredits != 0L || action.targetTypeId != regTarget.targetTypeId || target.upgrades != null ||
                    (target.combat?.projectile?.ground != null) != regTarget.groundProjectile
                ) return invalid()
            }
        }
        return null
    }

    private fun effectivePrice(unit: UnitDefinition, input: Scenario): Long? =
        input.maintenanceContract?.basePrices?.get(unit.id) ?: unit.construction?.price ?: unit.build?.price

    private fun effectiveReclaimValue(unit: UnitDefinition, input: Scenario): Double {
        unit.reclaimPrice?.let { return it.toDouble() }
        val base = effectivePrice(unit, input) ?: return 0.0
        return base.toDouble() * 0.8f.toDouble()
    }

    private fun invalidDowngradeOrRefund(
        source: UnitDefinition,
        target: UnitDefinition,
        action: UpgradeActionProfile,
        input: Scenario,
        incomingEdges: Map<String, List<Pair<UnitDefinition, UpgradeActionProfile>>>,
    ): Boolean {
        val sourcePrice = effectivePrice(source, input)
        val targetPrice = effectivePrice(target, input)
        if (sourcePrice != null && source.reclaimPrice != null && source.reclaimPrice > sourcePrice) return true
        if (targetPrice != null && target.reclaimPrice != null && target.reclaimPrice > targetPrice) return true
        if (action.completionCredits == 0L) {
            return target.upgrades?.actions.orEmpty().any {
                it.targetTypeId == source.id && it.completionCredits > 0L &&
                    (it.price != 0L || it.completionCredits !in 1L..action.price)
            }
        }
        if (action.price != 0L) return true
        val targetReclaim = effectiveReclaimValue(target, input)
        val incoming = incomingEdges[source.id].orEmpty()
        for ((parent, parentAction) in incoming) {
            if (parentAction.completionCredits == 0L) {
                if (parentAction.price < action.completionCredits) return true
                val parentPrice = effectivePrice(parent, input)
                if (parentPrice != null &&
                    (parentPrice + parentAction.price).toDouble() - action.completionCredits.toDouble() < targetReclaim - 1e-6) {
                    return true
                }
            }
        }
        if (sourcePrice != null) {
            if (action.completionCredits > sourcePrice) return true
            if (targetPrice != null && sourcePrice - action.completionCredits < targetPrice) return true
            if (sourcePrice.toDouble() - action.completionCredits.toDouble() < targetReclaim - 1e-6) return true
        } else if (incoming.none { it.second.completionCredits == 0L }) {
            return true
        }
        return false
    }

    private fun eligible(unit: UnitDefinition): Boolean = unit.movement.type == MovementType.NONE &&
        unit.building != null && unit.income == null && unit.builder == null && unit.durability != null &&
        unit.production == null && (unit.combat == null || unit.combat.maxHp == unit.durability.maxHp) &&
        unit.durability.maxHp.toFloat().let { it.isFinite() && it > 0f }

    private fun economicEligible(unit: UnitDefinition): Boolean = unit.movement.type == MovementType.NONE &&
        unit.building != null && unit.construction != null && unit.income != null && unit.durability != null &&
        unit.combat == null && unit.production == null && unit.pointDefense == null && unit.builder == null &&
        unit.durability.maxHp.toFloat().let { it.isFinite() && it > 0f }
}
