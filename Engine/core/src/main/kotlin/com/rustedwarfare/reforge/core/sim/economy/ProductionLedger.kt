package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.sim.runtime.FrozenRows
import com.rustedwarfare.reforge.core.content.BuildProfile
import com.rustedwarfare.reforge.core.navigation.*
import java.math.BigDecimal
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/** Trusted factory or upgrade-capable building registration; command authority remains the simulation's responsibility. */
internal class FactoryProductionSpec(
    val ownerPlayerId: String,
    products: Map<String, BuildProfile>,
    upgradeActions: List<com.rustedwarfare.reforge.core.content.UpgradeActionProfile> = emptyList(),
    val retainsUpgradeObservation: Boolean = products.isEmpty() && upgradeActions.isNotEmpty(),
) {
    constructor(ownerPlayerId: String, typeId: String, build: BuildProfile) : this(ownerPlayerId, mapOf(typeId to build))
    val products: Map<String, BuildProfile> = Collections.unmodifiableMap(LinkedHashMap(products))
    val upgradeActions = immutable(upgradeActions)
    fun valid(): Boolean = (products.isNotEmpty() || upgradeActions.isNotEmpty() || retainsUpgradeObservation) && products.all { (id, build) ->
        id.isNotBlank() && build.price >= 0L && build.rate.isFinite() && build.rate > 0f
    } &&
        upgradeActions.all {
            it.actionKey.isNotBlank() && it.targetTypeId.isNotBlank() &&
                it.price >= 0L && it.rate.isFinite() && it.rate > 0f
        }
}
internal sealed interface PendingFactoryWork {
    val progress: Float
    val cost: Long
    val rate: Float
}
internal data class PendingUpgrade(
    val actionKey: String,
    val targetTypeId: String,
    override val progress: Float,
    override val cost: Long,
    override val rate: Float,
) : PendingFactoryWork
internal data class PendingProduction(
    val typeId: String,
    val unitNonce: String,
    override val progress: Float,
    override val cost: Long,
    override val rate: Float,
) : PendingFactoryWork
internal data class FactoryUpgradeTick(val ledger: ProductionLedger, val completed: PendingUpgrade? = null)
internal data class FactoryUpgradeRemoval(val ledger: ProductionLedger, val removed: List<PendingUpgrade>)
internal data class ProductionCompletion(val factoryId: String, val ownerPlayerId: String, val typeId: String, val unitNonce: String)
internal data class ProductionTick(val ledger: ProductionLedger, val completed: ProductionCompletion? = null)
internal enum class ProductionError {
    UNKNOWN_FACTORY, INACTIVE_FACTORY, INVALID_TYPE, INVALID_NONCE,
    DUPLICATE_NONCE, INSUFFICIENT_FUNDS, EMPTY_QUEUE,
}
internal sealed interface ProductionChange {
    data class Accepted(val ledger: ProductionLedger) : ProductionChange
    data class Rejected(val error: ProductionError) : ProductionChange
}
internal sealed interface SandboxCreditAdjustment {
    data class Accepted(val ledger: ProductionLedger, val change: SandboxCreditChange) : SandboxCreditAdjustment
    data class Rejected(val code: String) : SandboxCreditAdjustment
}

/** Pure candidate bookkeeping. Completion describes work; it never fabricates or publishes a unit. */
internal class ProductionLedger(
    internal val integerBalances: Map<String, Long>?,
    internal val factories: Map<String, FactoryProductionSpec>,
    internal val queues: Map<String, List<PendingFactoryWork>> = emptyMap(),
    internal val nonces: Map<String, Set<String>> = emptyMap(),
    internal val inactive: Set<String> = emptySet(),
    internal val preciseBalances: Map<String, Double>? = null,
    internal val incomeEnabled: Boolean = false,
) {
    val balances: Map<String, Long>
        get() = integerBalances ?: Collections.unmodifiableMap(
            checkNotNull(preciseBalances).mapValuesTo(linkedMapOf()) { it.value.toLong() },
        )
    internal val rawPreciseBalances: Map<String, Double>? get() = preciseBalances
    init {
        require((integerBalances == null) != (preciseBalances == null))
    }

    companion object {
        const val INCOME_LIMIT = 999999999.0
        private const val MAX_EXACT_DOUBLE_INTEGER = 9007199254740991L
        private val nonceFormat = Regex("[0-9a-f]{32}")
        private fun <K, V> freeze(values: Map<K, V>): Map<K, V> =
            Collections.unmodifiableMap(LinkedHashMap(values))

        fun initial(
            balances: Map<String, Long>,
            factories: Map<String, FactoryProductionSpec>,
            incomeEnabled: Boolean = false,
            maintenanceEnabled: Boolean = false,
        ): ProductionLedger {
            require(balances.values.all { it >= 0L }) { "Initial balances must be nonnegative" }
            require(factories.values.all { it.ownerPlayerId in balances && it.valid() }) { "Invalid factory production registration" }
            val precise = incomeEnabled || maintenanceEnabled
            return ProductionLedger(
                balances.takeUnless { precise }?.let { freeze(it) },
                freeze(factories),
                queues = freeze(emptyMap()),
                nonces = freeze(emptyMap()),
                inactive = Collections.unmodifiableSet(LinkedHashSet()),
                preciseBalances = balances.takeIf { precise }?.mapValues { it.value.toDouble() }?.let { freeze(it) },
                incomeEnabled = incomeEnabled,
            )
        }
    }

    private fun withTrustedState(
        integerBalances: Map<String, Long>? = this.integerBalances,
        preciseBalances: Map<String, Double>? = this.preciseBalances,
        queues: Map<String, List<PendingFactoryWork>> = this.queues,
        nonces: Map<String, Set<String>> = this.nonces,
        inactive: Set<String> = this.inactive,
        factories: Map<String, FactoryProductionSpec> = this.factories,
    ): ProductionLedger = ProductionLedger(
        integerBalances = integerBalances,
        factories = factories,
        queues = queues,
        nonces = nonces,
        inactive = inactive,
        preciseBalances = preciseBalances,
        incomeEnabled = incomeEnabled,
    )

    private fun withUpdatedPreciseBalance(owner: String, nextBalance: Double): ProductionLedger {
        val current = checkNotNull(preciseBalances)
        val prev = current.getValue(owner)
        if (prev.toRawBits() == nextBalance.toRawBits()) return this
        return withTrustedState(preciseBalances = FrozenRows.replace(current, owner, nextBalance))
    }

    private fun withUpdatedIntegerBalance(owner: String, nextBalance: Long): ProductionLedger {
        val current = checkNotNull(integerBalances)
        val prev = current.getValue(owner)
        if (prev == nextBalance) return this
        return withTrustedState(integerBalances = FrozenRows.replace(current, owner, nextBalance))
    }

    private fun changedQueue(factoryId: String, items: List<PendingFactoryWork>): Map<String, List<PendingFactoryWork>> {
        val updated = LinkedHashMap<String, List<PendingFactoryWork>>((queues.size * 4) / 3 + 2)
        updated.putAll(queues)
        updated[factoryId] = immutable(items)
        return Collections.unmodifiableMap(updated)
    }

    private fun replacedQueueHead(
        factoryId: String,
        items: List<PendingFactoryWork>,
        newHead: PendingFactoryWork,
    ): Map<String, List<PendingFactoryWork>> {
        val nextList = ArrayList<PendingFactoryWork>(items.size)
        nextList.add(newHead)
        for (i in 1 until items.size) nextList.add(items[i])
        return FrozenRows.replace(queues, factoryId, Collections.unmodifiableList(nextList))
    }

    private fun poppedQueueHead(
        factoryId: String,
        items: List<PendingFactoryWork>,
    ): Map<String, List<PendingFactoryWork>> {
        val nextItems: List<PendingFactoryWork> = if (items.size <= 1) {
            emptyList()
        } else {
            val nextList = ArrayList<PendingFactoryWork>(items.size - 1)
            for (i in 1 until items.size) nextList.add(items[i])
            Collections.unmodifiableList(nextList)
        }
        val updated = LinkedHashMap<String, List<PendingFactoryWork>>((queues.size * 4) / 3 + 2)
        updated.putAll(queues)
        updated[factoryId] = nextItems
        return Collections.unmodifiableMap(updated)
    }

    private fun reservedNonce(owner: String, nonce: String): Map<String, Set<String>> {
        val used = LinkedHashSet(nonces[owner].orEmpty())
        used += nonce
        val updated = LinkedHashMap<String, Set<String>>((nonces.size * 4) / 3 + 2)
        updated.putAll(nonces)
        updated[owner] = Collections.unmodifiableSet(used)
        return Collections.unmodifiableMap(updated)
    }

    fun register(factoryId: String, spec: FactoryProductionSpec): ProductionLedger {
        val hasOwnerBalance = if (integerBalances != null) spec.ownerPlayerId in integerBalances else spec.ownerPlayerId in checkNotNull(preciseBalances)
        require(factoryId !in factories && hasOwnerBalance && spec.valid()) { "Invalid factory registration" }
        val updated = LinkedHashMap<String, FactoryProductionSpec>((factories.size * 4) / 3 + 2)
        updated.putAll(factories)
        updated[factoryId] = spec
        return withTrustedState(factories = Collections.unmodifiableMap(updated))
    }

    private fun work(factoryId: String): List<PendingFactoryWork> = queues[factoryId].orEmpty()
    /** Classification projections never determine advancement order. */
    fun queue(factoryId: String): List<PendingProduction> = immutable(work(factoryId).filterIsInstance<PendingProduction>())
    fun queuedUnitCount(owner: String, counted: (String) -> Boolean = { true }): Int = queues.entries.sumOf { (factoryId, items) ->
        if (factories.getValue(factoryId).ownerPlayerId == owner) items.count { it is PendingProduction && counted(it.typeId) } else 0
    }
    fun upgradeQueue(factoryId: String): List<PendingUpgrade> = immutable(work(factoryId).filterIsInstance<PendingUpgrade>())
    fun upgradeAtHead(factoryId: String): Boolean = work(factoryId).firstOrNull() is PendingUpgrade
    fun actionQueue(factoryId: String): List<PendingUnitAction> = immutable(work(factoryId).filterIsInstance<PendingUnitAction>())
    fun actionAtHead(factoryId: String): PendingUnitAction? = work(factoryId).firstOrNull() as? PendingUnitAction

    /** Reconcile an action projection without reordering existing production or losing saved progress. */
    fun replaceActions(factoryId: String, actions: List<PendingUnitAction>): ProductionLedger {
        require(isActive(factoryId))
        val currentWork = work(factoryId)
        if (actions.isEmpty() && currentWork.none { it is PendingUnitAction }) return this
        require(actions.map { it.orderId }.distinct().size == actions.size)
        val byOrder = actions.associateBy { it.orderId }
        val previousOrders = actionQueue(factoryId).mapTo(mutableSetOf()) { it.orderId }
        val updated = currentWork.mapNotNull { item ->
            if (item is PendingUnitAction) byOrder[item.orderId] else item
        }.toMutableList()
        for (item in actions.filter { it.orderId !in previousOrders }) {
            val index = if (item.action.highPriority) updated.indexOfFirst {
                it !is PendingUnitAction || !it.action.highPriority
            }.takeIf { it >= 0 } ?: updated.size else updated.size
            updated.add(index, item)
        }
        return withTrustedState(queues = changedQueue(factoryId, updated))
    }

    fun enqueueUpgrade(factoryId: String, action: com.rustedwarfare.reforge.core.content.UpgradeActionProfile): ProductionLedger {
        val currentWork = work(factoryId)
        require(
            isActive(factoryId) && action in factories.getValue(factoryId).upgradeActions &&
                currentWork.none { it is PendingUpgrade && it.actionKey == action.actionKey },
        )
        return withTrustedState(
            queues = changedQueue(
                factoryId,
                currentWork + PendingUpgrade(action.actionKey, action.targetTypeId, 0f, action.price, action.rate),
            ),
        )
    }

    fun retainUpgrades(factoryId: String, allowed: Set<String>): FactoryUpgradeRemoval {
        val removed = upgradeQueue(factoryId).filter { it.actionKey !in allowed }
        if (removed.isEmpty()) return FactoryUpgradeRemoval(this, emptyList())
        return FactoryUpgradeRemoval(
            withTrustedState(
                queues = changedQueue(
                    factoryId,
                    work(factoryId).filter { it !is PendingUpgrade || it.actionKey in allowed },
                ),
            ),
            removed,
        )
    }

    fun cancelUpgrade(factoryId: String, actionKey: String): FactoryUpgradeRemoval =
        retainUpgrades(factoryId, upgradeQueue(factoryId).mapTo(mutableSetOf()) { it.actionKey } - actionKey)

    fun advanceUpgrade(factoryId: String): FactoryUpgradeTick {
        if (!isActive(factoryId)) return FactoryUpgradeTick(this)
        val items = work(factoryId)
        val head = items.firstOrNull() as? PendingUpgrade ?: return FactoryUpgradeTick(this)
        val progress = head.progress + head.rate
        require(progress.isFinite()) { "Factory upgrade progress must remain finite" }
        return if (progress >= 1f) {
            FactoryUpgradeTick(withTrustedState(queues = poppedQueueHead(factoryId, items)), head)
        } else {
            FactoryUpgradeTick(withTrustedState(queues = replacedQueueHead(factoryId, items, head.copy(progress = progress))))
        }
    }

    fun upgradeObservation(): Map<String, List<PendingUpgradeObservation>> = factories.filter { (id, spec) ->
        spec.retainsUpgradeObservation || spec.upgradeActions.isNotEmpty() || work(id).any { it is PendingUpgrade }
    }.mapValues { (id, _) ->
        upgradeQueue(id).map {
            PendingUpgradeObservation(it.actionKey, it.targetTypeId, it.progress, it.cost, it.rate)
        }
    }

    /** Zero-allocation structural audit of pending upgrades & custom actions (`ENG-P023-002` §4). */
    fun validateUpgrades(units: Map<String, MutableUnit>) {
        for ((id, queue) in queues) {
            if (queue.isEmpty()) continue
            val unit = units.getValue(id)
            for (i in 0 until queue.size) {
                when (val item = queue[i]) {
                    is PendingUpgrade -> {
                        val actions = unit.definition.upgrades?.actions
                        var matched: com.rustedwarfare.reforge.core.content.UpgradeActionProfile? = null
                        var matchCount = 0
                        if (actions != null) {
                            for (ai in 0 until actions.size) {
                                val act = actions[ai]
                                if (act.actionKey == item.actionKey) {
                                    matched = act
                                    matchCount++
                                }
                            }
                        }
                        require(
                            unit.alive && matchCount == 1 && matched != null &&
                                item.targetTypeId == matched.targetTypeId &&
                                item.cost == matched.price && item.rate == matched.rate &&
                                item.progress.isFinite() && item.progress in 0f..<1f,
                        ) { "Invalid upgrade candidate" }
                    }
                    is PendingUnitAction -> {
                        val customActions = unit.definition.customActions?.actions
                        var anyMatch = false
                        if (customActions != null) {
                            for (ci in 0 until customActions.size) {
                                val act = customActions[ci]
                                if (act.automatic == null && item.matches(act)) {
                                    anyMatch = true
                                    break
                                }
                            }
                        }
                        require(unit.alive && unit.customActionState.queue.isEmpty() && anyMatch)
                    }
                    is PendingProduction -> Unit
                }
            }
        }
    }

    fun replaceFactory(factoryId: String, spec: FactoryProductionSpec): ProductionLedger {
        require(isActive(factoryId) && spec.valid() && factories.getValue(factoryId).ownerPlayerId == spec.ownerPlayerId)
        var refunded = this
        val currentWork = work(factoryId)
        for (i in 0 until currentWork.size) {
            val item = currentWork[i]
            if (item is PendingProduction && item.typeId !in spec.products) {
                refunded = refunded.refund(spec.ownerPlayerId, item.cost)
            }
        }
        val updatedFactories = LinkedHashMap<String, FactoryProductionSpec>((refunded.factories.size * 4) / 3 + 2)
        updatedFactories.putAll(refunded.factories)
        updatedFactories[factoryId] = spec
        return refunded.withTrustedState(
            factories = Collections.unmodifiableMap(updatedFactories),
            queues = refunded.changedQueue(factoryId, currentWork.filter { it !is PendingProduction || it.typeId in spec.products }),
        )
    }

    fun observe(): EconomyObservation = EconomyObservation(
        balances,
        factories.entries.filter { it.value.products.isNotEmpty() }.map { it.key }.sorted().associateWith { factoryId ->
            queue(factoryId).map { QueuedProductionObservation(it.typeId, it.unitNonce, it.progress, it.cost, it.rate) }
        },
        preciseBalances,
    )

    fun isActive(factoryId: String): Boolean = factoryId in factories && factoryId !in inactive

    fun charge(owner: String, credits: Long): ProductionLedger? {
        require(credits >= 0L)
        preciseBalances?.let {
            val balance = it.getValue(owner)
            if (balance < credits.toDouble()) return null
            return withUpdatedPreciseBalance(owner, balance - credits.toDouble())
        }
        val balance = checkNotNull(integerBalances).getValue(owner)
        if (balance < credits) return null
        return withUpdatedIntegerBalance(owner, Math.subtractExact(balance, credits))
    }

    fun setModCredits(owner: String, amount: Double): ProductionLedger {
        require(amount.isFinite())
        if (owner !in balances) return this
        val next = amount.coerceIn(0.0, if (incomeEnabled) INCOME_LIMIT else MAX_EXACT_DOUBLE_INTEGER.toDouble())
        return if (preciseBalances != null) withUpdatedPreciseBalance(owner, next) else withUpdatedIntegerBalance(owner, next.toLong())
    }

    fun refund(owner: String, credits: Long): ProductionLedger {
        require(credits >= 0L)
        preciseBalances?.let {
            return withUpdatedPreciseBalance(owner, it.getValue(owner) + credits.toDouble())
        }
        val amounts = checkNotNull(integerBalances)
        return withUpdatedIntegerBalance(owner, Math.addExact(amounts.getValue(owner), credits))
    }

    fun adjustSandboxCredits(owner: String, amount: Long, otherRefunds: () -> Sequence<Long>): SandboxCreditAdjustment {
        fun rejected(code: String) = SandboxCreditAdjustment.Rejected(code)
        fun applied(next: ProductionLedger, before: Number, after: Number) =
            SandboxCreditAdjustment.Accepted(next, SandboxCreditChange(owner, before.toString(), after.toString()))
        preciseBalances?.let {
            val before = it.getValue(owner)
            val delta = amount.toDouble()
            if (amount > 0L && incomeEnabled && before > INCOME_LIMIT - delta)
                return rejected("amount-out-of-range")
            val after = before + delta
            if (after < 0.0) return rejected("insufficient-funds")
            if (amount !in -MAX_EXACT_DOUBLE_INTEGER..MAX_EXACT_DOUBLE_INTEGER)
                return rejected("amount-out-of-range")
            // At whole-credit precision, compare the exact values represented by the two balances.
            if (Math.ulp(maxOf(before, after)) >= 1.0 &&
                BigDecimal(after).subtract(BigDecimal(before)).compareTo(BigDecimal.valueOf(amount)) != 0
            ) return rejected("amount-out-of-range")
            val next = if (amount == 0L) this else withUpdatedPreciseBalance(owner, after)
            return applied(next, before, after)
        }
        val amounts = checkNotNull(integerBalances)
        val before = amounts.getValue(owner)
        if (amount < -before) return rejected("insufficient-funds")
        if (amount == 0L) return applied(this, before, before)
        if (amount > Long.MAX_VALUE - before) return rejected("amount-out-of-range")
        val after = before + amount
        if (amount > 0L) {
            // Preserve room for the refunds available before this command.
            var room = Long.MAX_VALUE - after
            val factoryRefunds = queues.asSequence().filter { (id, _) -> factories.getValue(id).ownerPlayerId == owner }
                .flatMap { (_, items) -> items.asSequence().map { it.cost } }
            for (refund in factoryRefunds + otherRefunds()) {
                if (refund > room) return rejected("amount-out-of-range")
                room -= refund
            }
        }
        return applied(withUpdatedIntegerBalance(owner, after), before, after)
    }

    fun creditIncome(owner: String, credits: Float): ProductionLedger {
        require(credits.isFinite() && credits >= 0f)
        val amounts = checkNotNull(preciseBalances)
        return withUpdatedPreciseBalance(owner, minOf(amounts.getValue(owner) + credits.toDouble(), INCOME_LIMIT))
    }

    fun creditReclaim(owner: String, credits: Double): ProductionLedger {
        require(credits.isFinite() && credits >= 0.0)
        val amounts = checkNotNull(preciseBalances)
        return withUpdatedPreciseBalance(owner, amounts.getValue(owner) + credits)
    }

    /** Zero-allocation candidate invariant gate preserving all finite/nonnegative/progress checks (`ENG-P023-002` §4). */
    fun validateCandidate(strict: Boolean = true) {
        integerBalances?.let { map ->
            for (v in map.values) {
                require(v >= 0L) { "Production balance must remain finite and nonnegative" }
            }
        }
        preciseBalances?.let { map ->
            for (v in map.values) {
                require(v.isFinite() && v >= 0.0) { "Production balance must remain finite and nonnegative" }
            }
        }
        for ((factoryId, queue) in queues) {
            if (queue.isEmpty()) continue
            val factory = factories.getValue(factoryId)
            require(factoryId !in inactive) { "Inactive factory must not retain pending work" }
            val ownerNonces = if (strict) nonces[factory.ownerPlayerId].orEmpty() else emptySet()
            for (i in 0 until queue.size) {
                val item = queue[i]
                if (item is PendingUpgrade) {
                    for (j in 0 until i) {
                        val prior = queue[j]
                        require(prior !is PendingUpgrade || prior.actionKey != item.actionKey)
                    }
                }
                require(
                    item.cost >= 0L && item.progress.isFinite() &&
                        (if (item is PendingProduction) item.progress in 0f..1f else item.progress in 0f..<1f) &&
                        item.rate.isFinite() && item.rate > 0f &&
                        (!strict || item !is PendingProduction || (item.typeId in factory.products && item.unitNonce in ownerNonces)),
                ) { "Invalid factory work candidate" }
            }
        }
    }

    fun enqueue(factoryId: String, typeId: String, unitNonce: String): ProductionChange {
        val factory = factories[factoryId] ?: return ProductionChange.Rejected(ProductionError.UNKNOWN_FACTORY)
        if (!isActive(factoryId)) return ProductionChange.Rejected(ProductionError.INACTIVE_FACTORY)
        val build = factory.products[typeId] ?: return ProductionChange.Rejected(ProductionError.INVALID_TYPE)
        if (!nonceFormat.matches(unitNonce)) return ProductionChange.Rejected(ProductionError.INVALID_NONCE)
        if (unitNonce in nonces[factory.ownerPlayerId].orEmpty()) return ProductionChange.Rejected(ProductionError.DUPLICATE_NONCE)
        val paid = charge(factory.ownerPlayerId, build.price)
            ?: return ProductionChange.Rejected(ProductionError.INSUFFICIENT_FUNDS)
        val next = paid.withTrustedState(
            queues = paid.changedQueue(factoryId, work(factoryId) + PendingProduction(typeId, unitNonce, 0f, build.price, build.rate)),
            nonces = paid.reservedNonce(factory.ownerPlayerId, unitNonce),
        )
        return ProductionChange.Accepted(next)
    }

    fun cancel(factoryId: String, typeId: String): ProductionChange {
        val factory = factories[factoryId] ?: return ProductionChange.Rejected(ProductionError.UNKNOWN_FACTORY)
        if (!isActive(factoryId)) return ProductionChange.Rejected(ProductionError.INACTIVE_FACTORY)
        if (typeId !in factory.products) return ProductionChange.Rejected(ProductionError.INVALID_TYPE)
        val queue = work(factoryId)
        val index = queue.indexOfLast { it is PendingProduction && it.typeId == typeId }
        if (index < 0) return ProductionChange.Rejected(ProductionError.EMPTY_QUEUE)
        val kept = queue.filterIndexed { itemIndex, _ -> itemIndex != index }
        val refunded = refund(factory.ownerPlayerId, queue[index].cost)
        return ProductionChange.Accepted(refunded.withTrustedState(queues = refunded.changedQueue(factoryId, kept)))
    }

    /** One fixed sim-tick, one head; excess progress is never transferred to another item. */
    fun advance(
        factoryId: String,
        speedMultiplier: Float = 1f,
        completionAllowed: Boolean = true,
        canPlace: (String) -> Boolean = { true },
    ): ProductionTick {
        require(speedMultiplier.isFinite() && speedMultiplier > 0f)
        if (!isActive(factoryId)) return ProductionTick(this)
        val queue = work(factoryId)
        val head = queue.firstOrNull() as? PendingProduction ?: return ProductionTick(this)
        val progress = head.progress + head.rate * speedMultiplier
        require(progress.isFinite()) { "Production progress must remain finite" }
        if (progress < 1f) {
            return ProductionTick(withTrustedState(queues = replacedQueueHead(factoryId, queue, head.copy(progress = progress))))
        }
        if (!completionAllowed || !canPlace(head.typeId)) {
            if (head.progress == 1f) return ProductionTick(this)
            return ProductionTick(withTrustedState(queues = replacedQueueHead(factoryId, queue, head.copy(progress = 1f))))
        }
        val completed = ProductionCompletion(factoryId, factories.getValue(factoryId).ownerPlayerId, head.typeId, head.unitNonce)
        return ProductionTick(withTrustedState(queues = poppedQueueHead(factoryId, queue)), completed)
    }

    /** Pending work is refunded before the returned factory becomes inactive. */
    fun transferFactory(id: String, spec: FactoryProductionSpec?): ProductionLedger {
        val retired = destroyFactory(id)
        if (spec == null) return retired
        if (id !in factories) return retired.register(id,spec)
        require(spec.valid() && spec.ownerPlayerId in balances)
        return retired.withTrustedState(
            factories = Collections.unmodifiableMap(LinkedHashMap(retired.factories).also { it[id] = spec }),
            inactive = Collections.unmodifiableSet(LinkedHashSet(retired.inactive).also { it.remove(id) }))
    }

    /** Drop a retired stage's work without refunds, kills or construction events. */
    internal fun retireStage(ids: Set<String>): ProductionLedger = withTrustedState(
        factories = factories.filterKeys { it !in ids },
        queues = queues.filterKeys { it !in ids },
        inactive = inactive - ids,
    )

    internal fun clearFactory(factoryId: String, refund: Boolean): ProductionLedger {
        val factory = factories[factoryId] ?: return this
        val orders = work(factoryId)
        if (orders.isEmpty()) return this
        var ledger = this
        if (refund) for (order in orders) ledger = ledger.refund(factory.ownerPlayerId,order.cost)
        return ledger.withTrustedState(queues = ledger.changedQueue(factoryId,emptyList()))
    }

    fun destroyFactory(factoryId: String): ProductionLedger {
        if (!isActive(factoryId)) return this
        val factory = factories.getValue(factoryId)
        var refunded = this
        val currentWork = work(factoryId)
        for (i in 0 until currentWork.size) {
            refunded = refunded.refund(factory.ownerPlayerId, currentWork[i].cost)
        }
        return refunded.withTrustedState(
            queues = refunded.changedQueue(factoryId, emptyList()),
            inactive = Collections.unmodifiableSet(LinkedHashSet(refunded.inactive).also { it += factoryId }),
        )
    }

    /**
     * Produces a fog-scrubbed [ProductionLedger] for [forkForForwardSearch] (`ENG-P027-008`).
     *
     * - Players in [authorizedOwners] retain their exact balances, active/inactive factory specs
     *   (for surviving units), queues, and reserved nonces.
     * - Players outside [authorizedOwners] have their balances reset to [hypothesizedBalances] or
     *   public [defaultBalances] (`0L` fallback), all production/upgrade/action queues & nonces
     *   physically erased, and factory registrations rebuilt solely from surviving units.
     */
    internal fun scrubForPerspective(
        authorizedOwners: Set<String>,
        survivingUnits: Map<String, MutableUnit>,
        defaultBalances: Map<String, Long>,
        hypothesizedBalances: Map<String, Long>,
        factorySpecBuilder: (MutableUnit) -> FactoryProductionSpec?,
    ): ProductionLedger {
        val nextIntBalances: Map<String, Long>? = integerBalances?.let { src ->
            val out = LinkedHashMap<String, Long>(src.size * 2)
            for ((pid, bal) in src) {
                out[pid] = if (pid in authorizedOwners) {
                    bal
                } else {
                    (hypothesizedBalances[pid] ?: defaultBalances[pid] ?: 0L).coerceAtLeast(0L)
                }
            }
            Collections.unmodifiableMap(out)
        }
        val nextPreciseBalances: Map<String, Double>? = preciseBalances?.let { src ->
            val out = LinkedHashMap<String, Double>(src.size * 2)
            for ((pid, bal) in src) {
                out[pid] = if (pid in authorizedOwners) {
                    bal
                } else {
                    (hypothesizedBalances[pid] ?: defaultBalances[pid] ?: 0L).coerceAtLeast(0L).toDouble()
                }
            }
            Collections.unmodifiableMap(out)
        }
        val nextFactories = LinkedHashMap<String, FactoryProductionSpec>()
        val nextQueues = LinkedHashMap<String, List<PendingFactoryWork>>()
        val nextInactive = LinkedHashSet<String>()
        for ((uid, unit) in survivingUnits) {
            if (unit.ownerPlayerId in authorizedOwners) {
                val existingSpec = factories[uid]
                if (existingSpec != null) {
                    nextFactories[uid] = existingSpec
                    if (uid in inactive) {
                        nextInactive.add(uid)
                    } else {
                        val q = queues[uid]
                        if (q != null && q.isNotEmpty()) {
                            nextQueues[uid] = immutable(q)
                        }
                    }
                } else if (unit.alive && BuildingWork.isReady(unit)) {
                    factorySpecBuilder(unit)?.let { nextFactories[uid] = it }
                }
            } else if (unit.alive && BuildingWork.isReady(unit)) {
                factorySpecBuilder(unit)?.let { nextFactories[uid] = it }
            }
        }
        val nextNonces = LinkedHashMap<String, Set<String>>()
        for ((pid, used) in nonces) {
            if (pid in authorizedOwners && used.isNotEmpty()) {
                nextNonces[pid] = Collections.unmodifiableSet(LinkedHashSet(used))
            }
        }
        return ProductionLedger(
            integerBalances = nextIntBalances,
            factories = Collections.unmodifiableMap(nextFactories),
            queues = Collections.unmodifiableMap(nextQueues),
            nonces = Collections.unmodifiableMap(nextNonces),
            inactive = Collections.unmodifiableSet(nextInactive),
            preciseBalances = nextPreciseBalances,
            incomeEnabled = incomeEnabled,
        )
    }
}
