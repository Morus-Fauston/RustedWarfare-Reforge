package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.content.OrdinaryUpgradeContent
import com.rustedwarfare.reforge.core.content.UnitDefinition
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/** Open upgrade registration override; optional extra constraints for scenario harnesses. */
internal class UpgradeRegistration(extraTurrets: Map<String, Map<String, OrdinaryUpgradeContent.TurretTarget>> = emptyMap()) {
    val turrets: Map<String, Map<String, OrdinaryUpgradeContent.TurretTarget>> = Collections.unmodifiableMap(
        extraTurrets.mapValues { Collections.unmodifiableMap(LinkedHashMap(it.value)) })
}

internal data class OrdinaryUpgradeChange(val upgrades: OrdinaryUpgrades, val ledger: ProductionLedger,
    val events: List<Event> = emptyList())
internal sealed interface OrdinaryUpgradeRequest {
    data class Accepted(val change: OrdinaryUpgradeChange) : OrdinaryUpgradeRequest
    data class Rejected(val error: SimulationError) : OrdinaryUpgradeRequest
}

/**
 * Single-ledger ordinary & factory building upgrade coordinator (ENG-P021-003).
 *
 * All upgradeable buildings (factories and non-factory towers/extractors/outposts) share
 * [ProductionLedger] as the single authoritative work ledger—preserving exact FIFO mutual
 * exclusion between production and upgrade on factories while eliminating dual-ledger splits
 * and observation map merging.
 */
internal class OrdinaryUpgrades private constructor(private val definitions: Map<String, UnitDefinition>) {
    companion object {
        fun validate(input: Scenario, registration: UpgradeRegistration = UpgradeRegistration()): SimulationError? =
            UpgradeRules.validate(input, registration)

        fun prepare(input: Scenario, registration: UpgradeRegistration = UpgradeRegistration()): OrdinaryUpgrades? {
            check(validate(input, registration) == null) { "Invalid ordinary upgrade registration" }
            if (input.unitDefinitions.values.none { it.upgrades != null }) return null
            return OrdinaryUpgrades(Collections.unmodifiableMap(LinkedHashMap(input.unitDefinitions)))
        }

        fun canContinueTarget(builderTypes: List<String>, targetTypeId: String, definitions: Map<String, UnitDefinition>): Boolean {
            if (targetTypeId in builderTypes) return true
            val queue = ArrayDeque<String>()
            val visited = mutableSetOf<String>()
            for (root in builderTypes) {
                if (visited.add(root)) queue.addLast(root)
            }
            while (queue.isNotEmpty()) {
                val currentId = queue.removeFirst()
                val actions = definitions[currentId]?.upgrades?.actions.orEmpty()
                for (action in actions) {
                    if (action.targetTypeId == targetTypeId) return true
                    if (visited.add(action.targetTypeId)) queue.addLast(action.targetTypeId)
                }
            }
            return false
        }
    }

    /** Registers a non-factory upgradeable building into the single [ProductionLedger]. */
    fun register(unitId: String, ownerPlayerId: String, definition: UnitDefinition, ledger: ProductionLedger): ProductionLedger {
        val upgradeActions = definition.upgrades?.actions ?: return ledger
        if (definition.production != null || ledger.isActive(unitId)) return ledger
        return ledger.register(
            unitId,
            FactoryProductionSpec(ownerPlayerId, emptyMap(), upgradeActions, retainsUpgradeObservation = true),
        )
    }

    fun request(unit: MutableUnit, actionKey: String, cancel: Boolean, ledger: ProductionLedger): OrdinaryUpgradeRequest {
        fun rejected(code: String, message: String) = OrdinaryUpgradeRequest.Rejected(SimulationError(code, message))
        val profile = unit.definition.upgrades ?: return rejected("cannot-upgrade", "Unit cannot upgrade")
        val action = profile.actions.singleOrNull { it.actionKey == actionKey }
            ?: return rejected("unsupported-upgrade", "Unit cannot perform this upgrade")
        val paid = if (cancel) {
            val removal = ledger.cancelUpgrade(unit.unitId, actionKey)
            val removed = removal.removed.singleOrNull()
                ?: return rejected("empty-upgrade-queue", "No matching upgrade is queued")
            removal.ledger.refund(unit.ownerPlayerId, removed.cost)
        } else {
            if (ledger.upgradeQueue(unit.unitId).any { it.actionKey == actionKey })
                return rejected("duplicate-upgrade", "This upgrade is already queued")
            val charged = ledger.charge(unit.ownerPlayerId, action.price)
                ?: return rejected("insufficient-funds", "Insufficient funds")
            charged.enqueueUpgrade(unit.unitId, action)
        }
        return OrdinaryUpgradeRequest.Accepted(
            OrdinaryUpgradeChange(this, paid, listOf(Event(if (cancel) "upgrade-cancelled" else "upgrade-queued", unit.unitId))),
        )
    }

    fun advance(unit: MutableUnit, ledger: ProductionLedger): OrdinaryUpgradeChange {
        val tick = ledger.advanceUpgrade(unit.unitId)
        val completed = tick.completed ?: return OrdinaryUpgradeChange(this, tick.ledger)
        val definition = definitions.getValue(completed.targetTypeId)
        check(unit.alive)
        val action = checkNotNull(unit.definition.upgrades?.actions?.singleOrNull {
            it.actionKey == completed.actionKey && it.targetTypeId == definition.id })
        val shield = UnitShield.afterConversion(unit, definition.shield)
        val energy = definition.energy?.let { nextEnergy ->
            unit.definition.energy?.takeIf { it.maximum > 0f }?.let { oldEnergy ->
                (unit.energy / oldEnergy.maximum * nextEnergy.maximum).coerceIn(0f, nextEnergy.maximum)
            } ?: nextEnergy.maximum
        } ?: 0f
        val oldMaximum = checkNotNull(unit.definition.maximumHealth).toFloat()
        val nextMaximum = checkNotNull(definition.maximumHealth).toFloat()
        // Native sea/air tier setters change their menu/appearance without scaling current HP.
        val nativeTier = FactoryExit.supportsSeaFactory(unit.definition) || FactoryExit.supportsAirFactory(unit.definition)
        val override = unit.effectiveStats?.maxHp
        val health = if (override != null) minOf(checkNotNull(unit.health), override) else if (nativeTier) minOf(checkNotNull(unit.health), nextMaximum.toDouble())
            else (checkNotNull(unit.health).toFloat() / oldMaximum * nextMaximum).toDouble()
        require(health.isFinite() && health in 0.0..(override ?: nextMaximum.toDouble())) { "Converted health must remain finite and bounded" }
        val oldDefinition = unit.definition
        unit.typeId = definition.id
        unit.definition = definition
        unit.health = health
        unit.shield = shield
        if (definition.shield == null) unit.shieldDisplayDamage = 0f
        unit.energy = energy
        if (definition.energy == null) unit.energyRecharging = false
        unit.pointDefense = definition.pointDefense?.let { nextPd ->
            unit.pointDefense ?: MutablePointDefense(nextPd.initialEnergy, nextPd.initialEnergy <= 0f)
        }
        unit.speed = 0.0
        val prevNamed = unit.namedWeaponSlots
        val prevIndexByName = oldDefinition.combat?.weaponAssembly?.indexByName
        val nextNamed = definition.combat
            ?.takeIf(NamedWeaponRuntime::usesNamedState)
            ?.weaponAssembly
            ?.let { assembly ->
                val slots = assembly.slots
                Array(slots.size) { i ->
                    val weapon = slots[i].definition
                    val prevIdx = if (prevNamed != null && prevIndexByName != null) prevIndexByName[weapon.name] ?: -1 else -1
                    val state = if (prevIdx in (prevNamed?.indices ?: IntRange.EMPTY)) {
                        prevNamed!![prevIdx]
                    } else {
                        MutableCombat(unit.heading)
                    }
                    state.cooldown = minOf(state.cooldown, weapon.shootDelay)
                    state
                }
            }
        unit.combat = when {
            definition.combat == null -> null
            nextNamed != null -> nextNamed[0]
            else -> (unit.combat ?: MutableCombat(unit.heading)).also {
                it.cooldown = minOf(it.cooldown, definition.combat.shootDelay)
            }
        }
        unit.namedWeaponSlots = nextNamed
        if (definition.combat == null) {
            unit.attackCommand = null
            unit.sharedWeaponTargetId = null
            unit.tacticalCombatTargetId = null
        }
        val nextProducts = definition.production?.unitTypeIds
            ?.associateWith { definitions.getValue(it).build!! }
            .orEmpty()
        val convertedLedger = tick.ledger.replaceFactory(
            unit.unitId,
            FactoryProductionSpec(
                unit.ownerPlayerId,
                nextProducts,
                definition.upgrades?.actions.orEmpty(),
                retainsUpgradeObservation = definition.production == null,
            ),
        )
        val credited = if (action.completionCredits == 0L) convertedLedger
            else convertedLedger.refund(unit.ownerPlayerId, action.completionCredits)
        val allowed = definition.upgrades?.actions?.mapTo(mutableSetOf()) { it.actionKey }.orEmpty()
        val retained = retain(unit, credited, allowed)
        return retained.copy(events = listOf(Event("upgrade-completed", unit.unitId)) + retained.events)
    }

    fun discard(unit: MutableUnit, ledger: ProductionLedger): OrdinaryUpgradeChange = retain(unit, ledger, emptySet())

    private fun retain(unit: MutableUnit, ledger: ProductionLedger, allowed: Set<String>): OrdinaryUpgradeChange {
        val validAllowed = if (allowed.isEmpty()) emptySet() else {
            val actionsByKey = unit.definition.upgrades?.actions.orEmpty().associateBy { it.actionKey }
            ledger.upgradeQueue(unit.unitId).filter { item ->
                item.actionKey in allowed && actionsByKey[item.actionKey]?.let {
                    it.targetTypeId == item.targetTypeId && it.price == item.cost && it.rate == item.rate
                } == true
            }.mapTo(mutableSetOf()) { it.actionKey }
        }
        val removal = ledger.retainUpgrades(unit.unitId, validAllowed)
        var refunded = removal.ledger
        for (item in removal.removed) refunded = refunded.refund(unit.ownerPlayerId, item.cost)
        return OrdinaryUpgradeChange(
            this,
            refunded,
            if (removal.removed.isEmpty()) emptyList() else listOf(Event("upgrade-refunded", unit.unitId)),
        )
    }

    fun observe(ledger: ProductionLedger): UpgradeObservation = UpgradeObservation(ledger.upgradeObservation())
}
