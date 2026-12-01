package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UpgradeActionProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import java.math.BigInteger

/** Open capability-driven upgrade validation over loaded definitions (zero hardcoded unit IDs). */
internal object UpgradeRules {
    fun validate(input: Scenario, registration: UpgradeRegistration = UpgradeRegistration()): SimulationError? {
        fun invalid() = SimulationError("unsupported-upgrade", "Expected a complete finite ordinary upgrade registration")
        val cycleGraph = LinkedHashMap<String, List<UpgradeActionProfile>>()
        val incomingEdges = HashMap<String, MutableList<Pair<UnitDefinition, UpgradeActionProfile>>>()
        for ((key, source) in input.unitDefinitions) {
            if (source.className == "AuthoredEconomicBuilding" || source.className == "AuthoredBuilding") continue
            val profile = source.upgrades ?: continue
            if (key != source.id) continue
            val exitProfile = source.production?.exitProfile
            if (exitProfile in FACTORY_EXIT_PROFILES) continue
            if (economicEligible(source) || (eligible(source) && registration.turrets[source.id] == null)) {
                cycleGraph[source.id] = profile.actions
            }
            if (economicEligible(source) || eligible(source)) {
                for (action in profile.actions) {
                    incomingEdges.getOrPut(action.targetTypeId) { ArrayList(2) }.add(source to action)
                }
            }
        }
        if (cycleGraph.isNotEmpty() && hasInvalidOrExploitableCycle(cycleGraph)) return invalid()

        for ((key, source) in input.unitDefinitions) {
            if (source.className == "AuthoredEconomicBuilding") {
                if (input.economyContract == null || key != source.id ||
                    com.rustedwarfare.reforge.core.content.AuthorEconomicRules.invalidAction(source, input.unitDefinitions) != null)
                    return invalid()
                continue
            }
            val profile = source.upgrades ?: continue
            if (profile.actions.any { it.completionCredits < 0L || (it.completionCredits > 0L && it.price != 0L) }) return invalid()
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
            if (exitProfile in FACTORY_EXIT_PROFILES) {
                val validFactory: (UnitDefinition) -> Boolean = when (exitProfile) {
                    FactoryExitProfile.NATIVE_LAND -> { u -> u.production?.exitProfile == FactoryExitProfile.NATIVE_LAND }
                    FactoryExitProfile.NATIVE_SEA -> FactoryExit::supportsSeaFactory
                    FactoryExitProfile.NATIVE_AIR -> FactoryExit::supportsAirFactory
                    FactoryExitProfile.CUSTOM_MECH -> FactoryExit::supportsMechFactory
                    FactoryExitProfile.NATIVE_EXPERIMENTAL -> com.rustedwarfare.reforge.core.content.ExperimentalFactoryRules::supports
                    else -> { _ -> false }
                }
                if (input.economyContract == null || key != source.id || !validFactory(source) || profile.actions.isEmpty() ||
                    profile.actions.map { it.actionKey }.distinct().size != profile.actions.size) return invalid()
                for (action in profile.actions) {
                    if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
                        !action.rate.isFinite() || action.rate <= 0f || action.completionCredits != 0L) return invalid()
                    val target = input.unitDefinitions[action.targetTypeId] ?: return invalid()
                    if (target.id != action.targetTypeId || !validFactory(target) ||
                        (target.techLevel <= source.techLevel && target.upgrades != null)) return invalid()
                }
                continue
            }
            val isEconomic = economicEligible(source)
            if (!isEconomic && !eligible(source)) return invalid()
            if (input.economyContract == null || key != source.id || profile.actions.isEmpty() ||
                profile.actions.map { it.actionKey }.distinct().size != profile.actions.size) return invalid()
            val explicitTargets = if (isEconomic) null else registration.turrets[source.id]
            if (explicitTargets != null && (profile.actions.size != explicitTargets.size || explicitTargets.isEmpty() ||
                    profile.actions.map { it.actionKey }.toSet() != explicitTargets.keys)) return invalid()

            for (action in profile.actions) {
                if (action.actionKey.isBlank() || action.targetTypeId == source.id || action.price < 0L ||
                    !action.rate.isFinite() || action.rate <= 0f) return invalid()
                val target = input.unitDefinitions[action.targetTypeId] ?: return invalid()
                val downgrade = action.completionCredits > 0L
                if (target.id != action.targetTypeId ||
                    target.radius != source.radius ||
                    target.building?.footprint != source.building?.footprint ||
                    target.building?.placementFootprint != source.building?.placementFootprint ||
                    target.building?.anchor != source.building?.anchor ||
                    target.building?.requiresResourcePool != source.building?.requiresResourcePool ||
                    target.building?.foundationMovementType != source.building?.foundationMovementType ||
                    invalidDowngradeOrRefund(source, target, action, input, incomingEdges)) return invalid()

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
                        target.movement != source.movement) return invalid()
                } else {
                    if (!eligible(target) ||
                        (source.combat != null || source.pointDefense != null) != (target.combat != null || target.pointDefense != null)) {
                        return invalid()
                    }
                    if (explicitTargets != null) {
                        val regTarget = explicitTargets[action.actionKey] ?: return invalid()
                        if (action.completionCredits != 0L || action.targetTypeId != regTarget.targetTypeId || target.upgrades != null ||
                            (target.combat?.projectile?.ground != null) != regTarget.groundProjectile) return invalid()
                    }
                }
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

    /**
     * Exact O(V + E) + Tarjan SCC / scaled Bellman-Ford cycle check:
     * 1. Rejects any cycle composed purely of zero-refund (`completionCredits == 0L`) edges.
     * 2. Across all edges in non-trivial SCCs, rejects any simple cycle with `sum(price - completionCredits) <= 0`.
     */
    private fun hasInvalidOrExploitableCycle(graph: Map<String, List<UpgradeActionProfile>>): Boolean {
        // 1. Standard 3-color DFS on pure zero-refund subgraph.
        val zeroColor = HashMap<String, Int>(graph.size)
        fun hasZeroRefundCycle(u: String): Boolean {
            zeroColor[u] = 1
            for (action in graph[u].orEmpty()) {
                if (action.completionCredits != 0L) continue
                val v = action.targetTypeId
                if (v !in graph) continue
                val c = zeroColor[v] ?: 0
                if (c == 1 || (c == 0 && hasZeroRefundCycle(v))) return true
            }
            zeroColor[u] = 2
            return false
        }
        for (node in graph.keys) {
            if ((zeroColor[node] ?: 0) == 0 && hasZeroRefundCycle(node)) return true
        }

        // 2. Tarjan SCC decomposition on full graph + exact scaled negative-cycle check per SCC.
        var nextIndex = 0
        val index = HashMap<String, Int>(graph.size)
        val lowlink = HashMap<String, Int>(graph.size)
        val onStack = HashSet<String>(graph.size)
        val sccStack = ArrayDeque<String>()
        val sccs = ArrayList<Set<String>>()

        fun strongConnect(v: String) {
            val curIdx = nextIndex++
            index[v] = curIdx
            lowlink[v] = curIdx
            sccStack.addLast(v)
            onStack.add(v)
            for (action in graph[v].orEmpty()) {
                val w = action.targetTypeId
                if (w !in graph) continue
                val wIdx = index[w]
                if (wIdx == null) {
                    strongConnect(w)
                    lowlink[v] = minOf(lowlink.getValue(v), lowlink.getValue(w))
                } else if (w in onStack) {
                    lowlink[v] = minOf(lowlink.getValue(v), wIdx)
                }
            }
            if (lowlink.getValue(v) == curIdx) {
                val component = LinkedHashSet<String>()
                while (true) {
                    val w = sccStack.removeLast()
                    onStack.remove(w)
                    component.add(w)
                    if (w == v) break
                }
                sccs.add(component)
            }
        }

        for (node in graph.keys) {
            if (node !in index) strongConnect(node)
        }

        for (comp in sccs) {
            if (comp.size == 1) {
                val single = comp.first()
                if (graph[single].orEmpty().any { it.targetTypeId == single && it.price - it.completionCredits <= 0L }) {
                    return true
                }
                continue
            }
            val scale = BigInteger.valueOf(comp.size.toLong() + 1L)
            data class ScaledEdge(val u: String, val v: String, val weight: BigInteger)
            val edges = ArrayList<ScaledEdge>()
            for (u in comp) {
                for (action in graph[u].orEmpty()) {
                    val v = action.targetTypeId
                    if (v in comp) {
                        val w = BigInteger.valueOf(action.price)
                            .subtract(BigInteger.valueOf(action.completionCredits))
                            .multiply(scale)
                            .subtract(BigInteger.ONE)
                        edges.add(ScaledEdge(u, v, w))
                    }
                }
            }
            val dist = HashMap<String, BigInteger>(comp.size)
            for (v in comp) dist[v] = BigInteger.ZERO
            repeat(comp.size - 1) {
                var updated = false
                for (e in edges) {
                    val cand = dist.getValue(e.u).add(e.weight)
                    if (cand < dist.getValue(e.v)) {
                        dist[e.v] = cand
                        updated = true
                    }
                }
                if (!updated) return@repeat
            }
            for (e in edges) {
                if (dist.getValue(e.u).add(e.weight) < dist.getValue(e.v)) {
                    return true
                }
            }
        }
        return false
    }

    private val FACTORY_EXIT_PROFILES = setOf(
        FactoryExitProfile.NATIVE_LAND,
        FactoryExitProfile.NATIVE_SEA,
        FactoryExitProfile.NATIVE_AIR,
        FactoryExitProfile.CUSTOM_MECH,
        FactoryExitProfile.NATIVE_EXPERIMENTAL,
    )

    private fun eligible(unit: UnitDefinition): Boolean = unit.movement.type == MovementType.NONE &&
        unit.building != null && unit.income == null && unit.builder == null && unit.durability != null &&
        unit.production == null && (unit.combat == null || unit.combat.maxHp == unit.durability.maxHp) &&
        unit.durability.maxHp.toFloat().let { it.isFinite() && it > 0f }

    private fun economicEligible(unit: UnitDefinition): Boolean = unit.movement.type == MovementType.NONE &&
        unit.building != null && unit.construction != null && unit.income != null && unit.durability != null &&
        unit.combat == null && unit.production == null && unit.pointDefense == null && unit.builder == null &&
        unit.durability.maxHp.toFloat().let { it.isFinite() && it > 0f }
}
