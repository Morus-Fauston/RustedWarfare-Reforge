package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.MatchMessageChannel
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.primitives.AudienceSpec
import com.rustedwarfare.reforge.core.sim.primitives.UnitScriptSidecar
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveReceipt
import com.rustedwarfare.reforge.core.sim.runtime.EndOfTickTransferMailbox
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import com.rustedwarfare.reforge.core.sim.runtime.TransferArrivalRecord
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan

/**
 * Authoritative 4-phase per-step script trigger bus, native zero-alloc centroid-crossing bitmap
 * differ, and `/trigger` developer debug handler (`ADR-031 §6` / `ENG-P040-006`).
 *
 * 4-Phase Single-Step Handshake:
 * 1. Before step 0 simulation: baseline initialization + `on start` (+ signal drain);
 * 2. Post-physics & hysteresis lock refresh, pre-mailbox settlement:
 *    clocks (`after` / `every`) -> native centroid bitmap diff (`enter` / `leave` / `area_hold` /
 *    `area_clear`) -> combat & production (`unit_born` / `unit_damaged` / `unit_died`) ->
 *    economy & elimination (`credits_reach` / `player_eliminated`) -> `on signal` queue drain;
 * 3. Post-mailbox atomic settlement (`tp` / `zone` / `tile set`), pre-vision recompute:
 *    immediate `on transfer_arrive` using remaining step bytecode budget (re-`tp` of any unit
 *    already transferred this step stays queued for the next step -> zero same-step ping-pong);
 * 4. Step end on first match finish transition: one-shot `on end`.
 */
internal class ScriptStepBus {
    private val vm = RwcmdVirtualMachine()
    // Pre-allocated scratch buffers reused across steps so idle/dwelling steps allocate 0 bytes
    private var enterSlotsScratch = IntArray(256)
    private var leaveObjIdsScratch = LongArray(256)
    private val regionMatchedUnitsScratch = ArrayList<Pair<String, MutableUnit>>(16)
    private val bornScratch = ArrayList<Pair<String, MutableUnit>>(8)
    private val damagedScratch = ArrayList<Triple<String, MutableUnit, Double>>(8)
    private val diedScratch = ArrayList<AliveUnitDeathSnapshot>(8)

    /** Phase 1: Fires `on start` once before step 0 simulation begins. */
    fun onBeforeStepZero(context: SimulationContext, rootScenario: Scenario, stepIndex: Long) {
        val program = rootScenario.compiledScript ?: return
        if (stepIndex != 0L) return
        val rules = context.currentStepState.ensureMutableDynamicRules()
        val bus = rules.ensureScriptBusState(program, rootScenario)
        if (bus.startFired) return
        val runtime = rules.ensureScriptRuntimeState(program)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return

        // Capture opening baselines so pre-placed units do not spuriously fire `on enter` or `on unit_born`
        initializeBaselines(context, rootScenario, bus)
        bus.startFired = true
        vm.beginStepBudget()
        for (i in program.triggers.indices) {
            if (program.triggers[i].kind == TriggerKind.ON_START && bus.isTriggerEnabled(i)) {
                vm.executeTrigger(context, program, i, stepIndex = stepIndex)
                if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
            }
        }
        drainSignals(context, program, bus, runtime, stepIndex)
        if (context.currentStepState.pendingZoneMutations.isNotEmpty()) {
            PlayableZoneRuntime.settlePendingMutations(context, context.currentStepState, rootScenario)
        }
        if (context.currentStepState.pendingTileMutations.isNotEmpty()) {
            com.rustedwarfare.reforge.core.sim.primitives.TileDeltaRuntime.settlePendingMutations(
                context, context.currentStepState, rootScenario,
            )
        }
        // Re-sync born/region baselines for any units created or zones unlocked during `on start`
        refreshBaselinesAfterStart(context, rootScenario, bus)
    }

    /** Phase 2: Post-physics & hysteresis lock refresh, pre-mailbox settlement. */
    fun onPostPhysicsPreMailbox(context: SimulationContext, rootScenario: Scenario, stepIndex: Long) {
        val unitsState = context.currentStepState
        if (unitsState.subWorlds?.get(unitsState.activeSubWorldId)?.frozen != true && !unitsState.scriptSidecar.isEmpty()) {
            for (slot in 0 until unitsState.slots.limit) {
                val unit = unitsState.slots[slot] ?: continue
                if (!unitsState.scriptSidecar.hasTag(unit.unitId, "physics:descending")) continue
                unit.height = (unit.height - 1.5).coerceAtLeast(0.0)
                if (unit.height == 0.0) unitsState.ensureMutableScriptSidecar().changeTag(unitsState.slots, unit, "physics:descending", false)
            }
        }
        val program = rootScenario.compiledScript ?: return
        val rules = context.currentStepState.ensureMutableDynamicRules()
        val bus = rules.ensureScriptBusState(program, rootScenario)
        val runtime = rules.ensureScriptRuntimeState(program)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return

        vm.beginStepBudget()
        for (click in unitsState.buttonClicks) {
            for (index in program.triggers.indices) {
                val trigger = program.triggers[index]
                if (trigger.kind != TriggerKind.ON_BUTTON || trigger.signalName != click.buttonId || !bus.isTriggerEnabled(index)) continue
                vm.executeTrigger(context, program, index, ScriptValue.StrVal(click.actorPlayerId), stepIndex)
                if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
            }
        }
        dispatchClocks(context, program, bus, runtime, stepIndex)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return

        dispatchWatchedRegionDiffs(context, rootScenario, program, bus, runtime, stepIndex)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return

        dispatchUnitLifecycleAndCombat(context, rootScenario, program, bus, runtime, stepIndex)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return

        dispatchEconomyAndElimination(context, rootScenario, program, bus, runtime, stepIndex)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return

        drainSignals(context, program, bus, runtime, stepIndex)
    }

    /** Phase 3: Post-mailbox atomic settlement, pre-vision recompute (`on transfer_arrive`). */
    fun onPostMailboxSettlement(
        context: SimulationContext,
        rootScenario: Scenario,
        arrivals: List<TransferArrivalRecord>,
        stepIndex: Long,
    ) {
        val program = rootScenario.compiledScript ?: return
        if (arrivals.isEmpty()) return
        val rules = context.currentStepState.ensureMutableDynamicRules()
        val bus = rules.ensureScriptBusState(program, rootScenario)
        val runtime = rules.ensureScriptRuntimeState(program)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return

        // Use remaining step bytecode budget (do NOT reset quota!)
        val state = context.currentStepState
        SubWorldStateMount.syncMounted(state)
        for (arrival in arrivals) {
            val swState = ScriptBusState.subWorldState(state, arrival.targetWorldId) ?: continue
            val unit = swState.units[arrival.unitId] ?: continue
            if (!unit.alive || unit.reclaimed || unit.deathPending) continue
            val handle = ScriptUnitHandleResolver.capture(context, arrival.targetWorldId, unit)
            for (i in program.triggers.indices) {
                val trig = program.triggers[i]
                if (trig.kind != TriggerKind.ON_TRANSFER_ARRIVE || !bus.isTriggerEnabled(i)) continue
                if (trig.objectRef != null) {
                    val expectedWid = trig.objectRef.worldId ?: rootScenario.defaultWorldId
                    if (expectedWid != arrival.targetWorldId || trig.objectRef.objectName != arrival.targetObjectName) {
                        continue
                    }
                }
                if (!matchesUnitFilters(trig, unit, state.scriptSidecar)) continue
                vm.executeTrigger(context, program, i, ScriptValue.UnitVal(handle), stepIndex)
                if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
            }
        }
        drainSignals(context, program, bus, runtime, stepIndex)
        if (state.pendingZoneMutations.isNotEmpty()) {
            PlayableZoneRuntime.settlePendingMutations(context, state, rootScenario)
        }
        if (state.pendingTileMutations.isNotEmpty()) {
            com.rustedwarfare.reforge.core.sim.primitives.TileDeltaRuntime.settlePendingMutations(
                context, state, rootScenario,
            )
        }
    }

    /** Phase 4: Fires any newly-detected `on player_eliminated`, then unique `on end` on first match finish transition. */
    fun onStepEndOutcomeCheck(context: SimulationContext, rootScenario: Scenario, stepIndex: Long) {
        val program = rootScenario.compiledScript ?: return
        val state = context.currentStepState
        val runtimeObj = state.matchRuntime ?: return
        val rules = state.ensureMutableDynamicRules()
        val bus = rules.ensureScriptBusState(program, rootScenario)
        val runtime = rules.ensureScriptRuntimeState(program)
        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return

        if (bus.hasPlayerEliminatedTriggers) {
            dispatchPlayerEliminated(context, program, bus, runtime, stepIndex)
            if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
            drainSignals(context, program, bus, runtime, stepIndex)
            if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
        }

        if (runtimeObj.outcomeKind == MatchOutcomeKind.ONGOING) return
        if (bus.endFired) return

        bus.endFired = true
        for (i in program.triggers.indices) {
            if (program.triggers[i].kind == TriggerKind.ON_END && bus.isTriggerEnabled(i)) {
                vm.executeTrigger(context, program, i, stepIndex = stepIndex)
                if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
            }
        }
        drainSignals(context, program, bus, runtime, stepIndex)
        if (state.pendingZoneMutations.isNotEmpty()) {
            PlayableZoneRuntime.settlePendingMutations(context, state, rootScenario)
        }
        if (state.pendingTileMutations.isNotEmpty()) {
            com.rustedwarfare.reforge.core.sim.primitives.TileDeltaRuntime.settlePendingMutations(
                context, state, rootScenario,
            )
        }
    }

    /** Executes `/trigger <list|fire|enable|disable> [triggerId]` developer command. */
    fun executeTriggerDebug(
        context: SimulationContext,
        command: WorldPrimitiveCommand.TriggerDebug,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "closed")
        val program = root.compiledScript
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "no-map-script")
        val rules = context.currentStepState.ensureMutableDynamicRules()
        val bus = rules.ensureScriptBusState(program, root)
        val runtime = rules.ensureScriptRuntimeState(program)

        when (command.operation.lowercase()) {
            "list" -> {
                val summary = if (program.triggers.isEmpty()) {
                    "Triggers (0) | VM=${runtime.status.name}"
                } else {
                    val items = program.triggers.mapIndexed { idx, t ->
                        val en = if (bus.isTriggerEnabled(idx)) "on" else "off"
                        "${t.id}[${t.kind.wireName}:$en]"
                    }.joinToString(", ")
                    "Triggers (${program.triggers.size}) | VM=${runtime.status.name}: $items"
                }
                val msg = rules.allocateMessage(
                    stepIndex = stepIndex,
                    channel = MatchMessageChannel.FEED,
                    text = summary,
                    durationTicks = 0,
                    audience = AudienceSpec.All,
                    preParsedSpans = listOf(StyledTextSpan(summary, 0x4DD2E8)),
                )
                context.currentStepState.appendAuthoritativeMessage(msg)
                return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
            }
            "enable", "disable" -> {
                val tid = command.triggerId
                    ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "missing-argument")
                val idx = program.triggers.indexOfFirst { it.id == tid }
                if (idx < 0) {
                    return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-trigger-id")
                }
                bus.setTriggerEnabled(idx, command.operation.equals("enable", ignoreCase = true))
                return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
            }
            "fire" -> {
                val tid = command.triggerId
                    ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "missing-argument")
                val idx = program.triggers.indexOfFirst { it.id == tid }
                if (idx < 0) {
                    return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-trigger-id")
                }
                if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) {
                    return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "script-vm-suspended")
                }
                vm.beginStepBudget()
                vm.executeTrigger(context, program, idx, stepIndex = stepIndex)
                if (runtime.status != ScriptVmStatus.FAULTED_SUSPENDED) {
                    drainSignals(context, program, bus, runtime, stepIndex)
                }
                return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
            }
            else -> return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-trigger-operation")
        }
    }

    // ---- Internal deterministic dispatch phases ----

    private fun dispatchClocks(
        context: SimulationContext,
        program: CompiledMapScript,
        bus: ScriptBusState,
        runtime: ScriptRuntimeState,
        stepIndex: Long,
    ) {
        val triggers = program.triggers
        for (i in 0 until triggers.size) {
            if (!bus.isTriggerEnabled(i)) continue
            val trig = triggers[i]
            when (trig.kind) {
                TriggerKind.AFTER -> {
                    val delay = trig.delayTicks ?: continue
                    if (!bus.afterFired[i] && stepIndex >= delay) {
                        bus.afterFired[i] = true
                        vm.executeTrigger(context, program, i, stepIndex = stepIndex)
                        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                    }
                }
                TriggerKind.EVERY -> {
                    val interval = trig.intervalTicks ?: continue
                    val nextStep = bus.everyNextFireStep[i]
                    if (nextStep >= 0L && stepIndex >= nextStep) {
                        bus.everyNextFireStep[i] = stepIndex + interval
                        vm.executeTrigger(context, program, i, stepIndex = stepIndex)
                        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                    }
                }
                else -> Unit
            }
        }
    }

    /**
     * Pure rational centroid-crossing bitmap diff across all watched regions.
     * Steady-state units dwelling inside a region produce `prevWord == currWord` -> 0 B/step heap alloc.
     */
    private fun dispatchWatchedRegionDiffs(
        context: SimulationContext,
        rootScenario: Scenario,
        program: CompiledMapScript,
        bus: ScriptBusState,
        runtime: ScriptRuntimeState,
        stepIndex: Long,
    ) {
        val watched = bus.watchedRegions
        if (watched.isEmpty()) return
        val state = context.currentStepState
        SubWorldStateMount.syncMounted(state)
        val triggers = program.triggers
        val trigCount = triggers.size

        for (ri in 0 until watched.size) {
            val r = watched[ri]
            if (state.subWorlds?.get(r.worldId)?.frozen == true) continue
            val rIdx = r.regionIndex
            val swState = ScriptBusState.subWorldState(state, r.worldId) ?: continue
            val swMap = if (state.subWorlds == null) {
                context.currentScenario?.map ?: rootScenario.map
            } else {
                context.subWorldCoordinator.scenarioViewFor(r.worldId).map
            }
            val slotLimit = swState.slots.limit
            bus.ensureSlotCapacity(rIdx, slotLimit)

            val prevWords = bus.prevOccupancyWords[rIdx]
            val currWords = bus.currOccupancyWords[rIdx]
            val prevObjIds = bus.prevSlotObjectIds[rIdx]
            val currObjIds = bus.currSlotObjectIds[rIdx]

            val wordLimit = ((slotLimit + 63) ushr 6).coerceAtLeast(1)
            for (w in 0 until currWords.size) currWords[w] = 0L
            for (s in 0 until slotLimit) currObjIds[s] = 0L

            // Fill current occupancy bitmap via pure rational centroid containment (zero sqrt/trig, zero alloc)
            for (slot in 0 until slotLimit) {
                val unit = swState.slots[slot] ?: continue
                if (!isEligibleForSpatialTrigger(unit, swMap)) continue
                if (r.shape.containsPoint(unit.position.x, unit.position.y)) {
                    val wIdx = slot ushr 6
                    currWords[wIdx] = currWords[wIdx] or (1L shl (slot and 63))
                    currObjIds[slot] = unit.objectId ?: -1L
                }
            }

            // Detect boundary flips (0 -> 1 enter, 1 -> 0 leave, or slot objectId replacement)
            var enterCount = 0
            var leaveCount = 0
            val maxWords = maxOf(wordLimit, prevWords.size)
            for (w in 0 until maxWords) {
                val prevW = if (w < prevWords.size) prevWords[w] else 0L
                val currW = if (w < currWords.size) currWords[w] else 0L
                val diff = prevW xor currW
                val both = prevW and currW
                if (diff != 0L) {
                    var enteredBits = currW and prevW.inv()
                    while (enteredBits != 0L) {
                        val tz = java.lang.Long.numberOfTrailingZeros(enteredBits)
                        val slot = (w shl 6) + tz
                        if (enterCount == enterSlotsScratch.size) enterSlotsScratch = enterSlotsScratch.copyOf(enterCount * 2)
                        enterSlotsScratch[enterCount++] = slot
                        enteredBits = enteredBits and (enteredBits - 1L)
                    }
                    var leftBits = prevW and currW.inv()
                    while (leftBits != 0L) {
                        val tz = java.lang.Long.numberOfTrailingZeros(leftBits)
                        val slot = (w shl 6) + tz
                        val oldObjId = if (slot < prevObjIds.size) prevObjIds[slot] else 0L
                        if (leaveCount == leaveObjIdsScratch.size) leaveObjIdsScratch = leaveObjIdsScratch.copyOf(leaveCount * 2)
                        leaveObjIdsScratch[leaveCount++] = oldObjId
                        leftBits = leftBits and (leftBits - 1L)
                    }
                }
                // Check same-step slot reuse (both bits set, different objectId)
                if (both != 0L) {
                    var b = both
                    while (b != 0L) {
                        val tz = java.lang.Long.numberOfTrailingZeros(b)
                        val slot = (w shl 6) + tz
                        val oldId = if (slot < prevObjIds.size) prevObjIds[slot] else 0L
                        val newId = if (slot < currObjIds.size) currObjIds[slot] else 0L
                        if (oldId != newId) {
                            if (leaveCount == leaveObjIdsScratch.size) leaveObjIdsScratch = leaveObjIdsScratch.copyOf(leaveCount * 2)
                            leaveObjIdsScratch[leaveCount++] = oldId
                            if (enterCount == enterSlotsScratch.size) enterSlotsScratch = enterSlotsScratch.copyOf(enterCount * 2)
                            enterSlotsScratch[enterCount++] = slot
                        }
                        b = b and (b - 1L)
                    }
                }
            }

            // Merge cross-subworld departed occupants captured during previous step's `rebuildSlots`
            val departed = bus.pendingDepartedObjectIds[rIdx]
            if (departed.isNotEmpty()) {
                for (di in 0 until departed.size) {
                    if (leaveCount == leaveObjIdsScratch.size) leaveObjIdsScratch = leaveObjIdsScratch.copyOf(leaveCount * 2)
                    leaveObjIdsScratch[leaveCount++] = departed[di]
                }
                departed.clear()
            }

            // Commit curr -> prev bitmap BEFORE firing callbacks so nested queries see current truth
            for (w in 0 until prevWords.size) prevWords[w] = currWords[w]
            for (s in 0 until slotLimit) prevObjIds[s] = currObjIds[s]

            // Fire `on enter` (deterministic order by objectId/unitId; skip hysteresis-locked units!)
            if (enterCount > 0) {
                regionMatchedUnitsScratch.clear()
                for (k in 0 until enterCount) {
                    val u = swState.slots[enterSlotsScratch[k]] ?: continue
                    if (EndOfTickTransferMailbox.isLockedForRegion(state, u.unitId, r.worldId, r.objectName)) {
                        continue
                    }
                    regionMatchedUnitsScratch.add(r.worldId to u)
                }
                if (regionMatchedUnitsScratch.size > 1) {
                    regionMatchedUnitsScratch.sortWith(ENTITY_PAIR_COMPARATOR)
                }
                for (tIdx in program.triggers.indices) {
                    if (bus.triggerToRegionIndex[tIdx] != rIdx || !bus.isTriggerEnabled(tIdx)) continue
                    val trig = program.triggers[tIdx]
                    if (trig.kind != TriggerKind.ON_ENTER) continue
                    for ((wid, u) in regionMatchedUnitsScratch) {
                        if (!u.alive || u.reclaimed || !matchesUnitFilters(trig, u, state.scriptSidecar)) continue
                        val handle = ScriptUnitHandleResolver.capture(context, wid, u)
                        vm.executeTrigger(context, program, tIdx, ScriptValue.UnitVal(handle), stepIndex)
                        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                    }
                }
            }

            // Fire `on leave` in deterministic ascending `objectId` order (independent of slot reuse / rebuildSlots)
            if (leaveCount > 0) {
                if (leaveCount > 1) {
                    java.util.Arrays.sort(leaveObjIdsScratch, 0, leaveCount)
                }
                for (tIdx in 0 until trigCount) {
                    if (bus.triggerToRegionIndex[tIdx] != rIdx || !bus.isTriggerEnabled(tIdx)) continue
                    val trig = program.triggers[tIdx]
                    if (trig.kind != TriggerKind.ON_LEAVE) continue
                    val hasFilters = trig.ownerFilter != null || trig.typeFilter != null || trig.tagFilter != null
                    for (k in 0 until leaveCount) {
                        val objId = leaveObjIdsScratch[k]
                        val u = findUnitByObjectId(state, rootScenario, r.worldId, objId)
                        if (u == null) {
                            if (hasFilters) continue
                        } else if (!matchesUnitFilters(trig, u, state.scriptSidecar)) {
                            continue
                        }
                        val bound = if (u != null) {
                            ScriptValue.UnitVal(ScriptUnitHandleResolver.capture(context, u.worldId, u))
                        } else ScriptValue.NullVal
                        vm.executeTrigger(context, program, tIdx, bound, stepIndex)
                        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                    }
                }
            }

            // Evaluate `on area_hold` and `on area_clear` using current occupancy bitmap (zero alloc when idle)
            for (tIdx in 0 until trigCount) {
                if (bus.triggerToRegionIndex[tIdx] != rIdx || !bus.isTriggerEnabled(tIdx)) continue
                val trig = triggers[tIdx]
                if (trig.kind != TriggerKind.ON_AREA_HOLD && trig.kind != TriggerKind.ON_AREA_CLEAR) continue
                val firstMatching = findFirstMatchingOccupant(swState, prevWords, trig, state.scriptSidecar)
                if (trig.kind == TriggerKind.ON_AREA_HOLD) {
                    val needed = (trig.delayTicks ?: 1L).toInt().coerceAtLeast(1)
                    if (firstMatching != null) {
                        val nextHold = bus.areaHoldTicks[tIdx] + 1
                        bus.areaHoldTicks[tIdx] = nextHold
                        if (nextHold == needed) {
                            val handle = ScriptUnitHandleResolver.capture(context, r.worldId, firstMatching)
                            vm.executeTrigger(context, program, tIdx, ScriptValue.UnitVal(handle), stepIndex)
                            if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                        }
                    } else {
                        bus.areaHoldTicks[tIdx] = 0
                    }
                } else {
                    // ON_AREA_CLEAR: edge transition from >=1 matching occupant -> 0 for `delayTicks` (default 1)
                    val needed = (trig.delayTicks ?: 1L).toInt().coerceAtLeast(1)
                    if (firstMatching != null) {
                        bus.areaHadOccupant[tIdx] = true
                        bus.areaHoldTicks[tIdx] = 0
                    } else if (bus.areaHadOccupant[tIdx]) {
                        val nextClear = bus.areaHoldTicks[tIdx] + 1
                        bus.areaHoldTicks[tIdx] = nextClear
                        if (nextClear >= needed) {
                            bus.areaHadOccupant[tIdx] = false
                            bus.areaHoldTicks[tIdx] = 0
                            vm.executeTrigger(context, program, tIdx, stepIndex = stepIndex)
                            if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                        }
                    }
                }
            }
        }
    }

    private fun dispatchUnitLifecycleAndCombat(
        context: SimulationContext,
        rootScenario: Scenario,
        program: CompiledMapScript,
        bus: ScriptBusState,
        runtime: ScriptRuntimeState,
        stepIndex: Long,
    ) {
        if (!bus.hasUnitBornTriggers && !bus.hasUnitDamagedTriggers && bus.pendingUnitDeaths.isEmpty()) return
        val state = context.currentStepState
        SubWorldStateMount.syncMounted(state)

        bornScratch.clear()
        damagedScratch.clear()
        diedScratch.clear()
        val prevHpMap = bus.prevUnitHealthByObjId

        if (bus.hasUnitBornTriggers || prevHpMap != null) {
            var maxSeenObjId = bus.lastSeenBornObjectId
            for (sw in rootScenario.effectiveSubWorlds()) {
                val wid = sw.worldId
                if (state.subWorlds?.get(wid)?.frozen == true) continue
                val swState = ScriptBusState.subWorldState(state, wid) ?: continue
                val swMap = context.subWorldCoordinator.scenarioViewFor(wid).map
                for (u in swState.units.values) {
                    if (!u.alive || u.deathPending || u.reclaimed) continue
                    if (PlayableZoneRuntime.isUnitDormant(u, swState.units, swMap)) continue
                    val objId = u.objectId ?: continue
                    if (bus.hasUnitBornTriggers && objId > bus.lastSeenBornObjectId) {
                        bornScratch.add(wid to u)
                        if (objId > maxSeenObjId) maxSeenObjId = objId
                    }
                    if (prevHpMap != null) {
                        val maxHp = u.effectiveStats?.maxHp ?: u.definition.maximumHealth ?: 0.0
                        val curHp = u.health ?: maxHp
                        val prevHp = prevHpMap[objId]
                        if (prevHp != null && curHp < prevHp) {
                            val hpPct = if (maxHp > 0.0) (curHp / maxHp) * 100.0 else 0.0
                            damagedScratch.add(Triple(wid, u, hpPct))
                        }
                        prevHpMap[objId] = curHp
                    }
                }
            }
            bus.lastSeenBornObjectId = maxSeenObjId
        }

        if (bus.pendingUnitDeaths.isNotEmpty()) {
            diedScratch.addAll(bus.pendingUnitDeaths)
            bus.pendingUnitDeaths.clear()
            if (prevHpMap != null) {
                for (d in diedScratch) prevHpMap.remove(d.objectId)
            }
        }

        // 1. `on unit_born`
        if (bornScratch.isNotEmpty()) {
            if (bornScratch.size > 1) bornScratch.sortWith(ENTITY_PAIR_COMPARATOR)
            for (tIdx in program.triggers.indices) {
                val trig = program.triggers[tIdx]
                if (trig.kind != TriggerKind.ON_UNIT_BORN || !bus.isTriggerEnabled(tIdx)) continue
                for ((wid, u) in bornScratch) {
                    if (!u.alive || u.reclaimed || !matchesUnitFilters(trig, u, state.scriptSidecar)) continue
                    val handle = ScriptUnitHandleResolver.capture(context, wid, u)
                    vm.executeTrigger(context, program, tIdx, ScriptValue.UnitVal(handle), stepIndex)
                    if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                }
            }
        }

        // 2. `on unit_damaged [below_hp=<pct>%]` (first-edge crossing below threshold)
        if (damagedScratch.isNotEmpty()) {
            if (damagedScratch.size > 1) {
                damagedScratch.sortWith(compareBy<Triple<String, MutableUnit, Double>>({ it.second.objectId ?: Long.MAX_VALUE }, { it.second.unitId }))
            }
            for (tIdx in program.triggers.indices) {
                val trig = program.triggers[tIdx]
                if (trig.kind != TriggerKind.ON_UNIT_DAMAGED || !bus.isTriggerEnabled(tIdx)) continue
                for ((wid, u, hpPct) in damagedScratch) {
                    if (!u.alive || u.reclaimed || !matchesUnitFilters(trig, u, state.scriptSidecar)) continue
                    val threshold = trig.belowHpPercent
                    if (threshold != null) {
                        if (hpPct > threshold) continue
                        val edgeKey = "$tIdx:${u.unitId}:${u.objectId}"
                        if (!bus.damagedBelowHpFired.add(edgeKey)) continue
                        state.ensureMutableScriptSidecar().markDamageThresholdFired(u.unitId, threshold.toInt())
                    }
                    val handle = ScriptUnitHandleResolver.capture(context, wid, u)
                    vm.executeTrigger(context, program, tIdx, ScriptValue.UnitVal(handle), stepIndex)
                    if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                }
            }
        }

        // 3. `on unit_died`
        if (diedScratch.isNotEmpty()) {
            if (diedScratch.size > 1) {
                diedScratch.sortWith(compareBy<AliveUnitDeathSnapshot>({ it.objectId }, { it.unitId }))
            }
            for (tIdx in program.triggers.indices) {
                val trig = program.triggers[tIdx]
                if (trig.kind != TriggerKind.ON_UNIT_DIED || !bus.isTriggerEnabled(tIdx)) continue
                for (snap in diedScratch) {
                    if (trig.ownerFilter != null && snap.ownerPlayerId != trig.ownerFilter) continue
                    if (trig.typeFilter != null && snap.typeId != trig.typeFilter) continue
                    if (trig.tagFilter != null && trig.tagFilter !in snap.tags) continue
                    val deadHandle = ScriptUnitHandle(snap.worldId, -1, -1L, snap.unitId, snap.objectId)
                    vm.executeTrigger(context, program, tIdx, ScriptValue.UnitVal(deadHandle), stepIndex)
                    if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                }
            }
        }
    }

    private fun dispatchEconomyAndElimination(
        context: SimulationContext,
        rootScenario: Scenario,
        program: CompiledMapScript,
        bus: ScriptBusState,
        runtime: ScriptRuntimeState,
        stepIndex: Long,
    ) {
        if (!bus.hasCreditsReachTriggers && !bus.hasPlayerEliminatedTriggers) return
        val balances = context.productionLedger?.balances
        val triggers = program.triggers
        for (tIdx in 0 until triggers.size) {
            if (!bus.isTriggerEnabled(tIdx)) continue
            val trig = triggers[tIdx]
            when (trig.kind) {
                TriggerKind.ON_CREDITS_REACH -> {
                    if (bus.creditsReachFired[tIdx]) continue
                    val pid = trig.creditsPlayerId ?: continue
                    val threshold = trig.creditsThreshold ?: continue
                    val cur = balances?.get(pid) ?: continue
                    if (cur >= threshold) {
                        bus.creditsReachFired[tIdx] = true
                        vm.executeTrigger(context, program, tIdx, stepIndex = stepIndex)
                        if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                    }
                }
                TriggerKind.ON_PLAYER_ELIMINATED -> Unit
                else -> Unit
            }
        }
        if (bus.hasPlayerEliminatedTriggers) {
            dispatchPlayerEliminated(context, program, bus, runtime, stepIndex)
        }
    }

    private fun dispatchPlayerEliminated(
        context: SimulationContext,
        program: CompiledMapScript,
        bus: ScriptBusState,
        runtime: ScriptRuntimeState,
        stepIndex: Long,
    ) {
        val participants = context.currentStepState.matchRuntime?.participants?.values ?: return
        for (tIdx in program.triggers.indices) {
            if (!bus.isTriggerEnabled(tIdx)) continue
            val trig = program.triggers[tIdx]
            if (trig.kind != TriggerKind.ON_PLAYER_ELIMINATED) continue
            for (ps in participants) {
                if (ps.status != MatchPlayerStatus.ELIMINATED) continue
                if (trig.ownerFilter != null && ps.playerId != trig.ownerFilter) continue
                val key = "$tIdx:${ps.playerId}"
                if (!bus.eliminatedPlayersSeen.add(key)) continue
                vm.executeTrigger(context, program, tIdx, ScriptValue.StrVal(ps.playerId), stepIndex)
                if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
            }
        }
    }

    private fun drainSignals(
        context: SimulationContext,
        program: CompiledMapScript,
        bus: ScriptBusState,
        runtime: ScriptRuntimeState,
        stepIndex: Long,
    ) {
        var safetyCounter = 0
        while (runtime.emittedSignals.isNotEmpty() && runtime.status == ScriptVmStatus.ACTIVE) {
            if (++safetyCounter > MAX_SIGNALS_PER_STEP) break
            val sig = runtime.emittedSignals.removeFirst()
            for (tIdx in program.triggers.indices) {
                val trig = program.triggers[tIdx]
                if (trig.kind == TriggerKind.ON_SIGNAL && trig.signalName == sig && bus.isTriggerEnabled(tIdx)) {
                    vm.executeTrigger(context, program, tIdx, stepIndex = stepIndex)
                    if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) return
                }
            }
        }
    }

    private fun initializeBaselines(context: SimulationContext, rootScenario: Scenario, bus: ScriptBusState) {
        val state = context.currentStepState
        SubWorldStateMount.syncMounted(state)
        var maxObj = 0L
        for (sw in rootScenario.effectiveSubWorlds()) {
            val wid = sw.worldId
            val swState = ScriptBusState.subWorldState(state, wid) ?: continue
            for (u in swState.units.values) {
                if (!u.alive || u.deathPending || u.reclaimed) continue
                val objId = u.objectId ?: continue
                if (objId > maxObj) maxObj = objId
                if (bus.prevUnitHealthByObjId != null) {
                    val maxHp = u.effectiveStats?.maxHp ?: u.definition.maximumHealth ?: 0.0
                    bus.prevUnitHealthByObjId[objId] = u.health ?: maxHp
                }
            }
        }
        bus.lastSeenBornObjectId = maxObj
        snapshotWatchedRegions(context, bus)
    }

    private fun refreshBaselinesAfterStart(context: SimulationContext, rootScenario: Scenario, bus: ScriptBusState) {
        val state = context.currentStepState
        SubWorldStateMount.syncMounted(state)
        var maxObj = bus.lastSeenBornObjectId
        for (sw in rootScenario.effectiveSubWorlds()) {
            val swState = ScriptBusState.subWorldState(state, sw.worldId) ?: continue
            for (u in swState.units.values) {
                if (!u.alive || u.reclaimed) continue
                val objId = u.objectId ?: continue
                if (objId > maxObj) maxObj = objId
                if (bus.prevUnitHealthByObjId != null && objId !in bus.prevUnitHealthByObjId) {
                    val maxHp = u.effectiveStats?.maxHp ?: u.definition.maximumHealth ?: 0.0
                    bus.prevUnitHealthByObjId[objId] = u.health ?: maxHp
                }
            }
        }
        bus.lastSeenBornObjectId = maxObj
        snapshotWatchedRegions(context, bus)
    }

    private fun snapshotWatchedRegions(context: SimulationContext, bus: ScriptBusState) {
        val state = context.currentStepState
        for (r in bus.watchedRegions) {
            val swState = ScriptBusState.subWorldState(state, r.worldId) ?: continue
            val swMap = context.subWorldCoordinator.scenarioViewFor(r.worldId).map
            val limit = swState.slots.limit
            bus.ensureSlotCapacity(r.regionIndex, limit)
            val prevW = bus.prevOccupancyWords[r.regionIndex]
            val prevObj = bus.prevSlotObjectIds[r.regionIndex]
            prevW.fill(0L)
            prevObj.fill(0L)
            for (slot in 0 until limit) {
                val u = swState.slots[slot] ?: continue
                if (!isEligibleForSpatialTrigger(u, swMap)) continue
                if (r.shape.containsPoint(u.position.x, u.position.y)) {
                    val wIdx = slot ushr 6
                    prevW[wIdx] = prevW[wIdx] or (1L shl (slot and 63))
                    prevObj[slot] = u.objectId ?: -1L
                }
            }
        }
    }

    private fun findFirstMatchingOccupant(
        swState: StepState,
        occupancyWords: LongArray,
        trig: TriggerSpec,
        sidecar: UnitScriptSidecar,
    ): MutableUnit? {
        var best: MutableUnit? = null
        var bestObjId = Long.MAX_VALUE
        for (wIdx in occupancyWords.indices) {
            var bits = occupancyWords[wIdx]
            while (bits != 0L) {
                val tz = java.lang.Long.numberOfTrailingZeros(bits)
                val slot = (wIdx shl 6) + tz
                val u = swState.slots[slot]
                if (u != null && u.alive && !u.reclaimed && matchesUnitFilters(trig, u, sidecar)) {
                    val oid = u.objectId ?: Long.MAX_VALUE
                    if (best == null || oid < bestObjId) {
                        best = u
                        bestObjId = oid
                    }
                }
                bits = bits and (bits - 1L)
            }
        }
        return best
    }

    private fun findUnitByObjectId(
        state: StepState,
        rootScenario: Scenario,
        preferredWorldId: String,
        objectId: Long,
    ): MutableUnit? {
        ScriptBusState.subWorldState(state, preferredWorldId)?.units?.values?.firstOrNull { it.objectId == objectId }
            ?.let { return it }
        for (sw in rootScenario.effectiveSubWorlds()) {
            if (sw.worldId == preferredWorldId) continue
            ScriptBusState.subWorldState(state, sw.worldId)?.units?.values?.firstOrNull { it.objectId == objectId }
                ?.let { return it }
        }
        return null
    }

    private fun isEligibleForSpatialTrigger(
        unit: MutableUnit,
        worldMap: MapDefinition,
    ): Boolean {
        if (!unit.alive || unit.deathPending || unit.reclaimed) return false
        if (unit.carriedBy != null || unit.attachment != null) return false
        if (PlayableZoneRuntime.isUnitDormant(unit, worldMap)) return false
        return true
    }

    private fun matchesUnitFilters(trig: TriggerSpec, unit: MutableUnit, sidecar: UnitScriptSidecar): Boolean {
        if (trig.ownerFilter != null && unit.ownerPlayerId != trig.ownerFilter) return false
        if (trig.typeFilter != null && unit.typeId != trig.typeFilter) return false
        if (trig.tagFilter != null && !sidecar.hasTag(unit.unitId, trig.tagFilter)) return false
        return true
    }

    companion object {
        private const val MAX_SIGNALS_PER_STEP: Int = 512
        private val ENTITY_PAIR_COMPARATOR = compareBy<Pair<String, MutableUnit>>(
            { it.second.objectId ?: Long.MAX_VALUE },
            { it.second.updateKey },
            { it.second.unitId },
        )
    }
}
