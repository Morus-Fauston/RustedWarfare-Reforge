package com.rustedwarfare.reforge.core.sim.economy

import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.MatchTimelineSample
import com.rustedwarfare.reforge.core.sim.MatchTimelineSeries
import com.rustedwarfare.reforge.core.sim.PlayerEliminationBreakpoint
import com.rustedwarfare.reforge.core.sim.PlayerTimelinePoint
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import kotlin.math.roundToLong

/**
 * Precomputed cumulative invested cost table per [UnitDefinition.id]:
 * - Base units/buildings use `siteConstruction?.price ?: construction?.price ?: build?.price ?: 0L`.
 * - Completed upgrade targets (`T2`/`T3`, excluding downgrade/sell actions with `completionCredits > 0`)
 *   accumulate `base + upgradeAction.price` along their upgrade chain so living army value and enemy
 *   kill value reflect true total invested cost without adding fields to [MutableUnit].
 */
internal class UnitCumulativeCostTable private constructor(
    private val costsByTypeId: HashMap<String, Long>,
) {
    fun costOf(typeId: String): Long = costsByTypeId[typeId] ?: 0L

    companion object {
        fun build(definitions: Map<String, UnitDefinition>): UnitCumulativeCostTable {
            val costs = HashMap<String, Long>(definitions.size * 2)
            for ((id, def) in definitions) {
                val base = def.siteConstruction?.price
                    ?: def.construction?.price
                    ?: def.build?.price
                    ?: 0L
                costs[id] = base.coerceAtLeast(0L)
            }
            // Relax forward upgrade edges up to definitions.size passes (cycle-safe bounded Bellman-Ford).
            val maxPasses = definitions.size.coerceAtMost(16)
            for (pass in 0 until maxPasses) {
                var changed = false
                for ((fromId, def) in definitions) {
                    val actions = def.upgrades?.actions ?: continue
                    val fromCost = costs[fromId] ?: 0L
                    for (action in actions) {
                        if (action.completionCredits > 0L || action.price <= 0L) continue
                        val targetId = action.targetTypeId
                        if (targetId == fromId || !definitions.containsKey(targetId)) continue
                        val candidate = fromCost + action.price
                        val prev = costs[targetId] ?: 0L
                        if (candidate > prev) {
                            costs[targetId] = candidate
                            changed = true
                        }
                    }
                }
                if (!changed) break
            }
            return UnitCumulativeCostTable(costs)
        }
    }
}

/**
 * Authoritative 300-step (`5s`) 4-metric timeline sampler backed by compact primitive arrays:
 * - Non-sample ticks incur strictly `0 B/step` heap allocation and `O(playerCount)` ping-pong fork copy;
 * - Excludes neutral seats (`-3` passive / `-2` hostile) from chart series while crediting kills of
 *   `-2` hostile neutrals to the killer's cumulative kill value;
 * - Ignores production/upgrade/blueprint cancellation & reclaim refunds so income slope cannot be farmed;
 * - Freezes eliminated seats to flat horizontal lines (`armyValue = 0, unitCount = 0`, constant income/kill)
 *   after their exact `eliminatedAtStep`.
 */
internal class PostMatchTimelineTracker private constructor(
    val participantIds: Array<String>,
    private val participantIndexById: HashMap<String, Int>,
    val costTable: UnitCumulativeCostTable,
    val cumulativeIncomeCredits: DoubleArray,
    val cumulativeKillValueCredits: LongArray,
    val eliminatedAtStep: LongArray,
    val eliminatedIncomeCredits: LongArray,
    val eliminatedKillValueCredits: LongArray,
    var sampleCount: Int,
    var sampleSteps: LongArray,
    var sampleTimes: DoubleArray,
    var incomeSeries: LongArray,
    var armyValueSeries: LongArray,
    var killValueSeries: LongArray,
    var unitCountSeries: IntArray,
    var finalSampleRecorded: Boolean,
    var seriesRevision: Long,
    private val sharedToSeriesCounter: java.util.concurrent.atomic.AtomicLong = java.util.concurrent.atomic.AtomicLong(0L),
) {
    val playerCount: Int get() = participantIds.size
    private val scratchArmyValue = LongArray(playerCount)
    private val scratchUnitCount = IntArray(playerCount)
    private var syncedRevision: Long = seriesRevision
    val toSeriesCallCountForTest: Long
        get() = sharedToSeriesCounter.get()

    fun participantIndex(playerId: String): Int = participantIndexById[playerId] ?: -1

    fun recordIncome(playerId: String, credits: Double) {
        if (!credits.isFinite() || credits <= 0.0) return
        val idx = participantIndexById[playerId] ?: return
        if (eliminatedAtStep[idx] >= 0L) return
        cumulativeIncomeCredits[idx] += credits
    }

    fun recordKill(
        victim: MutableUnit,
        killerPlayerId: String?,
        scenario: Scenario,
        dynamicRules: com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState =
            com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState.EMPTY,
    ) {
        if (killerPlayerId == null || victim.attachment != null) return
        if (NeutralSeats.isPassive(victim.ownerPlayerId)) return
        if (killerPlayerId == victim.ownerPlayerId) return
        val killerIdx = participantIndexById[killerPlayerId] ?: return
        if (eliminatedAtStep[killerIdx] >= 0L) return
        if (!NeutralSeats.isHostile(victim.ownerPlayerId) &&
            dynamicRules.areAllies(scenario, victim.ownerPlayerId, killerPlayerId)
        ) {
            return
        }
        val victimValue = costTable.costOf(victim.typeId)
        if (victimValue > 0L) {
            cumulativeKillValueCredits[killerIdx] += victimValue
        }
    }

    fun recordEliminated(playerId: String, stepIndex: Long) {
        val idx = participantIndexById[playerId] ?: return
        if (eliminatedAtStep[idx] < 0L) {
            eliminatedAtStep[idx] = stepIndex.coerceAtLeast(0L)
            eliminatedIncomeCredits[idx] = cumulativeIncomeCredits[idx].roundToLong().coerceAtLeast(0L)
            eliminatedKillValueCredits[idx] = cumulativeKillValueCredits[idx]
            seriesRevision++
            syncedRevision = seriesRevision
        }
    }

    fun fork(recycle: PostMatchTimelineTracker?): PostMatchTimelineTracker {
        val pCount = playerCount
        if (recycle != null &&
            recycle.playerCount == pCount &&
            recycle.participantIndexById === participantIndexById &&
            recycle.costTable === costTable
        ) {
            System.arraycopy(cumulativeIncomeCredits, 0, recycle.cumulativeIncomeCredits, 0, pCount)
            System.arraycopy(cumulativeKillValueCredits, 0, recycle.cumulativeKillValueCredits, 0, pCount)
            System.arraycopy(eliminatedAtStep, 0, recycle.eliminatedAtStep, 0, pCount)
            System.arraycopy(eliminatedIncomeCredits, 0, recycle.eliminatedIncomeCredits, 0, pCount)
            System.arraycopy(eliminatedKillValueCredits, 0, recycle.eliminatedKillValueCredits, 0, pCount)
            recycle.finalSampleRecorded = finalSampleRecorded
            if (recycle.syncedRevision != seriesRevision) {
                recycle.ensureSampleCapacity(sampleCount)
                if (sampleCount > 0) {
                    System.arraycopy(sampleSteps, 0, recycle.sampleSteps, 0, sampleCount)
                    System.arraycopy(sampleTimes, 0, recycle.sampleTimes, 0, sampleCount)
                    val flat = sampleCount * pCount
                    System.arraycopy(incomeSeries, 0, recycle.incomeSeries, 0, flat)
                    System.arraycopy(armyValueSeries, 0, recycle.armyValueSeries, 0, flat)
                    System.arraycopy(killValueSeries, 0, recycle.killValueSeries, 0, flat)
                    System.arraycopy(unitCountSeries, 0, recycle.unitCountSeries, 0, flat)
                }
                recycle.sampleCount = sampleCount
                recycle.seriesRevision = seriesRevision
                recycle.syncedRevision = seriesRevision
            }
            return recycle
        }
        val cap = sampleSteps.size
        val flatCap = cap * pCount
        val copied = PostMatchTimelineTracker(
            participantIds = participantIds,
            participantIndexById = participantIndexById,
            costTable = costTable,
            cumulativeIncomeCredits = cumulativeIncomeCredits.copyOf(),
            cumulativeKillValueCredits = cumulativeKillValueCredits.copyOf(),
            eliminatedAtStep = eliminatedAtStep.copyOf(),
            eliminatedIncomeCredits = eliminatedIncomeCredits.copyOf(),
            eliminatedKillValueCredits = eliminatedKillValueCredits.copyOf(),
            sampleCount = sampleCount,
            sampleSteps = sampleSteps.copyOf(cap),
            sampleTimes = sampleTimes.copyOf(cap),
            incomeSeries = incomeSeries.copyOf(flatCap),
            armyValueSeries = armyValueSeries.copyOf(flatCap),
            killValueSeries = killValueSeries.copyOf(flatCap),
            unitCountSeries = unitCountSeries.copyOf(flatCap),
            finalSampleRecorded = finalSampleRecorded,
            seriesRevision = seriesRevision,
            sharedToSeriesCounter = sharedToSeriesCounter,
        )
        return copied
    }

    fun sampleIfDue(
        state: StepState,
        rootScenario: Scenario,
        stepIndex: Long,
        simTime: Double,
        isFinishedNow: Boolean,
    ) {
        if (playerCount == 0) return
        val openingStep = state.firstCommittedStep
        val dueBySchedule = sampleCount == 0 ||
            (openingStep >= 0L && stepIndex == openingStep) ||
            (stepIndex > 0L && stepIndex % SAMPLE_INTERVAL_STEPS == 0L)
        val dueByFinish = isFinishedNow && !finalSampleRecorded
        if (!dueBySchedule && !dueByFinish) return
        recordSample(state, rootScenario, stepIndex, simTime)
        if (isFinishedNow) {
            finalSampleRecorded = true
        }
    }

    private fun recordSample(state: StepState, rootScenario: Scenario, stepIndex: Long, simTime: Double) {
        val pCount = playerCount
        // Sync elimination markers defensively from matchRuntime (covers scripted outcome/surrender).
        val runtimeParticipants = state.matchRuntime?.participants
        if (runtimeParticipants != null) {
            for (i in 0 until pCount) {
                val stats = runtimeParticipants[participantIds[i]]
                if (stats != null && stats.status == MatchPlayerStatus.ELIMINATED && eliminatedAtStep[i] < 0L) {
                    eliminatedAtStep[i] = (stats.eliminatedAtStep ?: stepIndex).coerceAtLeast(0L)
                    eliminatedIncomeCredits[i] = cumulativeIncomeCredits[i].roundToLong().coerceAtLeast(0L)
                    eliminatedKillValueCredits[i] = cumulativeKillValueCredits[i]
                }
            }
        }
        scratchArmyValue.fill(0L)
        scratchUnitCount.fill(0)
        val swMap = state.subWorlds
        if (swMap == null) {
            accumulateLivingAssets(state, rootScenario.map)
        } else {
            SubWorldStateMount.syncMounted(state)
            for ((wid, slot) in swMap) {
                if (slot.frozen) continue
                val swMapDef = rootScenario.subWorld(wid)?.map ?: rootScenario.map
                accumulateLivingAssets(slot.state, swMapDef)
            }
        }
        // Enforce flat post-elimination lines (armyValue = 0, unitCount = 0).
        for (i in 0 until pCount) {
            if (eliminatedAtStep[i] >= 0L) {
                scratchArmyValue[i] = 0L
                scratchUnitCount[i] = 0
            }
        }

        // Overwrite in-place if this exact step was already sampled (e.g., surrender/outcome on step % 300 == 0).
        val writeIndex = if (sampleCount > 0 && sampleSteps[sampleCount - 1] == stepIndex) {
            sampleCount - 1
        } else {
            ensureSampleCapacity(sampleCount + 1)
            sampleCount++
        }
        sampleSteps[writeIndex] = stepIndex
        sampleTimes[writeIndex] = simTime.coerceAtLeast(0.0)
        val baseOffset = writeIndex * pCount
        for (i in 0 until pCount) {
            val elimStep = eliminatedAtStep[i]
            if (elimStep in 0L..stepIndex) {
                incomeSeries[baseOffset + i] = eliminatedIncomeCredits[i]
                armyValueSeries[baseOffset + i] = 0L
                killValueSeries[baseOffset + i] = eliminatedKillValueCredits[i]
                unitCountSeries[baseOffset + i] = 0
            } else {
                incomeSeries[baseOffset + i] = cumulativeIncomeCredits[i].roundToLong().coerceAtLeast(0L)
                armyValueSeries[baseOffset + i] = scratchArmyValue[i]
                killValueSeries[baseOffset + i] = cumulativeKillValueCredits[i]
                unitCountSeries[baseOffset + i] = scratchUnitCount[i]
            }
        }
        seriesRevision++
        syncedRevision = seriesRevision
    }

    private fun accumulateLivingAssets(
        scanState: StepState,
        map: com.rustedwarfare.reforge.core.content.MapDefinition,
    ) {
        val effectiveMask = scanState.playableZoneMask ?: map.playableZoneMask
        val activePz = effectiveMask?.takeIf { !it.isFullOpen }
        val tw = map.tileWidth
        val th = map.tileHeight
        val slots = scanState.slots
        for (cell in 0 until slots.limit) {
            val unit = slots[cell] ?: continue
            if (!unit.alive || unit.reclaimed || unit.attachment != null) continue
            val idx = participantIndexById[unit.ownerPlayerId] ?: continue
            if (eliminatedAtStep[idx] >= 0L) continue
            if (activePz != null && PlayableZoneRuntime.isUnitDormant(unit, scanState.units, activePz, tw, th)) continue
            scratchUnitCount[idx] += 1
            if (unit.definition.building == null || BuildingWork.isReady(unit)) {
                scratchArmyValue[idx] += costTable.costOf(unit.typeId)
            }
        }
    }

    private fun ensureSampleCapacity(required: Int) {
        if (required <= sampleSteps.size) return
        var nextCap = sampleSteps.size.coerceAtLeast(INITIAL_SAMPLE_CAPACITY)
        while (nextCap < required) nextCap *= 2
        val flatNext = nextCap * playerCount
        sampleSteps = sampleSteps.copyOf(nextCap)
        sampleTimes = sampleTimes.copyOf(nextCap)
        incomeSeries = incomeSeries.copyOf(flatNext)
        armyValueSeries = armyValueSeries.copyOf(flatNext)
        killValueSeries = killValueSeries.copyOf(flatNext)
        unitCountSeries = unitCountSeries.copyOf(flatNext)
    }

    fun toSeries(): MatchTimelineSeries {
        sharedToSeriesCounter.incrementAndGet()
        val pCount = playerCount
        if (pCount == 0 || sampleCount == 0) return MatchTimelineSeries.EMPTY
        val samples = ArrayList<MatchTimelineSample>(sampleCount)
        for (s in 0 until sampleCount) {
            val base = s * pCount
            val pts = ArrayList<PlayerTimelinePoint>(pCount)
            for (i in 0 until pCount) {
                pts.add(
                    PlayerTimelinePoint(
                        playerId = participantIds[i],
                        totalIncomeCredits = incomeSeries[base + i],
                        armyValueCredits = armyValueSeries[base + i],
                        killValueCredits = killValueSeries[base + i],
                        unitCount = unitCountSeries[base + i],
                    ),
                )
            }
            samples.add(MatchTimelineSample(sampleSteps[s], sampleTimes[s], pts))
        }
        val elimMap = LinkedHashMap<String, Long>(pCount)
        val breakpointsMap = LinkedHashMap<String, PlayerEliminationBreakpoint>(pCount)
        for (i in 0 until pCount) {
            val elimStep = eliminatedAtStep[i]
            if (elimStep >= 0L) {
                val pid = participantIds[i]
                elimMap[pid] = elimStep
                breakpointsMap[pid] = PlayerEliminationBreakpoint(
                    playerId = pid,
                    stepIndex = elimStep,
                    totalIncomeCredits = eliminatedIncomeCredits[i],
                    killValueCredits = eliminatedKillValueCredits[i],
                )
            }
        }
        return MatchTimelineSeries(
            sampleIntervalSteps = SAMPLE_INTERVAL_STEPS,
            participantIds = participantIds.toList(),
            eliminatedAtSteps = elimMap,
            samples = samples,
            eliminationBreakpoints = breakpointsMap,
        )
    }

    companion object {
        const val SAMPLE_INTERVAL_STEPS: Long = 300L
        private const val INITIAL_SAMPLE_CAPACITY: Int = 128

        fun initialize(scenario: Scenario, initialLedger: ProductionLedger?): PostMatchTimelineTracker {
            val participants = scenario.players.filter { MatchRuleEngine.isParticipantPlayer(it) }
            val ids = Array(participants.size) { participants[it].playerId }
            val indexMap = HashMap<String, Int>(ids.size * 2)
            val income = DoubleArray(ids.size)
            for (i in ids.indices) {
                val pid = ids[i]
                indexMap[pid] = i
                val initBal = initialLedger?.preciseBalances?.get(pid)
                    ?: initialLedger?.integerBalances?.get(pid)?.toDouble()
                    ?: scenario.economyContract?.initialBalances?.get(pid)?.toDouble()
                    ?: 0.0
                income[i] = initBal.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            }
            val kills = LongArray(ids.size)
            val elim = LongArray(ids.size) { -1L }
            val elimInc = LongArray(ids.size)
            val elimKill = LongArray(ids.size)
            val costTable = UnitCumulativeCostTable.build(scenario.unitDefinitions)
            return PostMatchTimelineTracker(
                participantIds = ids,
                participantIndexById = indexMap,
                costTable = costTable,
                cumulativeIncomeCredits = income,
                cumulativeKillValueCredits = kills,
                eliminatedAtStep = elim,
                eliminatedIncomeCredits = elimInc,
                eliminatedKillValueCredits = elimKill,
                sampleCount = 0,
                sampleSteps = LongArray(INITIAL_SAMPLE_CAPACITY),
                sampleTimes = DoubleArray(INITIAL_SAMPLE_CAPACITY),
                incomeSeries = LongArray(INITIAL_SAMPLE_CAPACITY * ids.size),
                armyValueSeries = LongArray(INITIAL_SAMPLE_CAPACITY * ids.size),
                killValueSeries = LongArray(INITIAL_SAMPLE_CAPACITY * ids.size),
                unitCountSeries = IntArray(INITIAL_SAMPLE_CAPACITY * ids.size),
                finalSampleRecorded = false,
                seriesRevision = 0L,
            )
        }

        fun restore(
            scenario: Scenario,
            participantIds: Array<String>,
            cumulativeIncomeCredits: DoubleArray,
            cumulativeKillValueCredits: LongArray,
            eliminatedAtStep: LongArray,
            sampleCount: Int,
            sampleSteps: LongArray,
            sampleTimes: DoubleArray,
            incomeSeries: LongArray,
            armyValueSeries: LongArray,
            killValueSeries: LongArray,
            unitCountSeries: IntArray,
            finalSampleRecorded: Boolean,
            eliminatedIncomeCredits: LongArray = LongArray(participantIds.size) { idx ->
                if (eliminatedAtStep[idx] >= 0L) cumulativeIncomeCredits[idx].roundToLong().coerceAtLeast(0L) else 0L
            },
            eliminatedKillValueCredits: LongArray = LongArray(participantIds.size) { idx ->
                if (eliminatedAtStep[idx] >= 0L) cumulativeKillValueCredits[idx] else 0L
            },
        ): PostMatchTimelineTracker {
            val indexMap = HashMap<String, Int>(participantIds.size * 2)
            for (i in participantIds.indices) indexMap[participantIds[i]] = i
            return PostMatchTimelineTracker(
                participantIds = participantIds,
                participantIndexById = indexMap,
                costTable = UnitCumulativeCostTable.build(scenario.unitDefinitions),
                cumulativeIncomeCredits = cumulativeIncomeCredits,
                cumulativeKillValueCredits = cumulativeKillValueCredits,
                eliminatedAtStep = eliminatedAtStep,
                eliminatedIncomeCredits = eliminatedIncomeCredits,
                eliminatedKillValueCredits = eliminatedKillValueCredits,
                sampleCount = sampleCount,
                sampleSteps = sampleSteps,
                sampleTimes = sampleTimes,
                incomeSeries = incomeSeries,
                armyValueSeries = armyValueSeries,
                killValueSeries = killValueSeries,
                unitCountSeries = unitCountSeries,
                finalSampleRecorded = finalSampleRecorded,
                seriesRevision = sampleCount.toLong() + 1L,
            )
        }

        fun sampleStepEnd(state: StepState, rootScenario: Scenario, stepIndex: Long, simTime: Double) {
            val tracker = state.matchTimeline ?: return
            val finished = state.matchRuntime?.let { it.publishMatchOutcome && it.outcomeKind != MatchOutcomeKind.ONGOING } == true
            tracker.sampleIfDue(state, rootScenario, stepIndex, simTime, finished)
        }
    }
}
