package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.content.TileCellDelta
import com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation
import com.rustedwarfare.reforge.core.sim.MatchMessageChannel
import com.rustedwarfare.reforge.core.sim.ObjectiveEntry
import com.rustedwarfare.reforge.core.sim.ObjectiveStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.primitives.AudienceSpec
import com.rustedwarfare.reforge.core.sim.primitives.DynamicMatchRulesState
import com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef
import com.rustedwarfare.reforge.core.sim.primitives.PendingTileSetMutation
import com.rustedwarfare.reforge.core.sim.primitives.RemoveProtectionPredicate
import com.rustedwarfare.reforge.core.sim.primitives.ScopedAuthoritativeMessage
import com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable
import com.rustedwarfare.reforge.core.sim.primitives.TileLayerValueSpec
import com.rustedwarfare.reforge.core.sim.primitives.TileSetConflictPolicy
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import com.rustedwarfare.reforge.core.sim.script.ScriptEdge
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
import com.rustedwarfare.reforge.core.sim.script.ScriptBusState
import com.rustedwarfare.reforge.core.sim.script.ScriptFaultRecord
import com.rustedwarfare.reforge.core.sim.script.ScriptPointValue
import com.rustedwarfare.reforge.core.sim.script.ScriptRuntimeState
import com.rustedwarfare.reforge.core.sim.script.ScriptSourcePos
import com.rustedwarfare.reforge.core.sim.script.ScriptType
import com.rustedwarfare.reforge.core.sim.script.ScriptUnitHandle
import com.rustedwarfare.reforge.core.sim.script.ScriptUnitHandleResolver
import com.rustedwarfare.reforge.core.sim.script.ScriptValue
import com.rustedwarfare.reforge.core.sim.script.ScriptVmStatus
import com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor
import com.rustedwarfare.reforge.core.sim.text.ScreenTextEntry
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan
import com.rustedwarfare.reforge.core.sim.text.WorldTextEntry
import com.rustedwarfare.reforge.core.sim.text.WorldTextVisibility

/**
 * Full-state `RWRESAVE FORMAT = 3` codec for B-wave dynamic gameplay state (`ADR-031 §7` / `ENG-P040-006`):
 * - Multi-layer sparse `Tile Delta` patches (`ground/details/details2/items` + packed 10-bit semantics);
 * - Unit script sidecar (`tags`, `neutralGroup`, `firedDamageThresholds`) & `protect_remove` rules;
 * - Dynamic diplomacy, AI overrides, forbidden builds, ordered `objectives`, authoritative messages,
 *   and dual-mode `WorldText` + `ScreenText` tables;
 * - Isolated `16 Bytes` `Xoroshiro128++` `MapLogicRng`;
 * - `.rwcmd` VM persistent `state` table, `FAULTED_SUSPENDED` state, signal queue, and native
 *   trigger bus timers/bitmaps (with stable `(unitId, objectId)` entity handle rebinding).
 */
internal fun StateWriter.writeSubWorldTileDeltaTable(table: SubWorldTileDeltaTable) {
    stream.long(table.revision)
    val sorted = table.deltas().sortedWith(compareBy<TileCellDelta>({ it.row }, { it.col }))
    stream.int(sorted.size)
    for (d in sorted) {
        stream.int(d.col)
        stream.int(d.row)
        stream.int(d.groundGid)
        stream.int(d.detailsGid)
        stream.int(d.details2Gid)
        stream.int(d.itemsGid)
        stream.int(d.semantics.toInt())
    }
}

internal fun StateReader.readSubWorldTileDeltaTable(): SubWorldTileDeltaTable {
    val rev = stream.long().also { require(it >= 0L) { "Negative tile delta revision: $it" } }
    val count = stream.int()
    require(count in 0..1_048_576) { "Invalid tile delta patch count: $count" }
    if (count == 0 && rev == 0L) return SubWorldTileDeltaTable.EMPTY
    val list = ArrayList<TileCellDelta>(minOf(count, 4096))
    repeat(count) {
        val col = stream.int().also { require(it in 0 until terrain.widthTiles) { "Tile delta col out of bounds: $it" } }
        val row = stream.int().also { require(it in 0 until terrain.heightTiles) { "Tile delta row out of bounds: $it" } }
        list.add(
            TileCellDelta(
                col = col,
                row = row,
                groundGid = stream.int(),
                detailsGid = stream.int(),
                details2Gid = stream.int(),
                itemsGid = stream.int(),
                semantics = stream.int().toShort(),
            ),
        )
    }
    return SubWorldTileDeltaTable.restore(rev, list)
}

internal fun StateWriter.writeDynamicWorldAndScriptState(context: SimulationContext, state: StepState) {
    stream.long(state.nextOrderActionSeq)
    stream.long(state.nextCameraCueSeq)
    stream.long(state.scriptSpawnSequence)
    writeButtons(state)
    writePendingTileMutations(state.pendingTileMutations)
    writeScriptSidecar(state)
    writeRemoveProtectionRules(state)
    writeDynamicRulesAndText(state)
    writeDisplays(state)
    writeScriptVmAndBusState(context, state)
    writeMatchTimeline(state.matchTimeline)
}

internal fun StateReader.readDynamicWorldAndScriptState(
    context: SimulationContext,
    state: StepState,
    root: Scenario,
) {
    state.nextOrderActionSeq = stream.long().also { require(it >= 0L) { "Negative nextOrderActionSeq: $it" } }
    state.nextCameraCueSeq = stream.long().also { require(it >= 0L) { "Negative nextCameraCueSeq: $it" } }
    state.scriptSpawnSequence = stream.long().also { require(it >= 0L) { "Negative scriptSpawnSequence: $it" } }
    readButtons(state, root)
    state.pendingTileMutations.clear()
    state.pendingTileMutations.addAll(readPendingTileMutations())
    readScriptSidecar(state)
    readRemoveProtectionRules(state)
    readDynamicRulesAndText(state)
    readDisplays(state, root)
    readScriptVmAndBusState(context, state, root)
    state.matchTimeline = readMatchTimeline(state, root)
    if (state.dynamicRules.diplomacyRevision > 0L) {
        syncRestoredDiplomacyTeams(state, root)
    }
    context.subWorldCoordinator.syncViewsWithCurrentState()
}

private fun syncRestoredDiplomacyTeams(state: StepState, root: Scenario) {
    val effectivePlayers = state.dynamicRules.resolveEffectivePlayers(root.players)
    val teamByPlayer = effectivePlayers.associate { it.playerId to (it.teamId ?: it.playerId) }
    fun refresh(s: StepState) {
        s.spatialIndex.teamByPlayerId = teamByPlayer
        for (u in s.units.values) {
            u.ownerTeamResolved = false
            u.ownerTeamId = null
        }
    }
    refresh(state)
    state.subWorlds?.values?.forEach { slot ->
        refresh(slot.state)
    }
}

private fun StateWriter.writePendingTileMutations(list: List<PendingTileSetMutation>) {
    stream.list(list) { m ->
        string(m.worldId)
        list(m.cells) { (c, r) -> int(c); int(r) }
        writeOptionalTileLayerSpec(m.groundSpec)
        writeOptionalTileLayerSpec(m.detailsSpec)
        writeOptionalTileLayerSpec(m.details2Spec)
        writeOptionalTileLayerSpec(m.itemsSpec)
        optional(m.semanticsOverride) { string(it) }
        int(m.conflictPolicy.ordinal)
    }
}

private fun StateReader.readPendingTileMutations(): List<PendingTileSetMutation> = stream.list {
    PendingTileSetMutation(
        worldId = string(),
        cells = list { int() to int() },
        groundSpec = readOptionalTileLayerSpec(),
        detailsSpec = readOptionalTileLayerSpec(),
        details2Spec = readOptionalTileLayerSpec(),
        itemsSpec = readOptionalTileLayerSpec(),
        semanticsOverride = optional { string() },
        conflictPolicy = ordinal(TileSetConflictPolicy.entries),
    )
}

private fun StateWriter.writeOptionalTileLayerSpec(spec: TileLayerValueSpec?) {
    optional(spec) { s ->
        when (s) {
            TileLayerValueSpec.Clear -> stream.int(0)
            is TileLayerValueSpec.TileRef -> {
                stream.int(1)
                stream.string(s.tilesetName)
                optional(s.localId) { stream.int(it) }
                optional(s.col) { stream.int(it) }
                optional(s.row) { stream.int(it) }
            }
        }
    }
}

private fun StateReader.readOptionalTileLayerSpec(): TileLayerValueSpec? = optional {
    when (stream.int()) {
        0 -> TileLayerValueSpec.Clear
        1 -> TileLayerValueSpec.TileRef(
            tilesetName = stream.string(),
            localId = optional { stream.int() },
            col = optional { stream.int() },
            row = optional { stream.int() },
        )
        else -> throw IllegalArgumentException("Invalid TileLayerValueSpec tag")
    }
}

private fun StateWriter.writeScriptSidecar(state: StepState) {
    val entries = state.scriptSidecar.exportEntries().filter { it.neutralGroup != null || it.firedDamageThresholds.isNotEmpty() }
    stream.int(entries.size)
    for ((uid, _, group, thresholds) in entries) {
        stream.string(uid)
        optional(group) { stream.string(it) }
        stream.list(thresholds) { int(it) }
    }
}

private fun StateReader.readScriptSidecar(state: StepState) {
    val count = stream.int().also { require(it in 0..1_000_000) }
    if (count == 0) return
    val sidecar = state.ensureMutableScriptSidecar()
    repeat(count) {
        val uid = stream.string()
        val group = optional { stream.string() }
        val thresholds = stream.list { int() }
        if (group != null) sidecar.setNeutralGroup(uid, group)
        for (th in thresholds) sidecar.markDamageThresholdFired(uid, th)
    }
}

private fun StateWriter.writeRemoveProtectionRules(state: StepState) {
    val preds = state.removeProtectionRules.all()
    stream.list(preds) { p ->
        optional(p.owner) { string(it) }
        optional(p.team) { string(it) }
        optional(p.typeId) { string(it) }
        optional(p.tag) { string(it) }
    }
}

private fun StateReader.readRemoveProtectionRules(state: StepState) {
    val preds = stream.list {
        RemoveProtectionPredicate(
            owner = optional { string() },
            team = optional { string() },
            typeId = optional { string() },
            tag = optional { string() },
        )
    }
    if (preds.isNotEmpty()) {
        val rules = state.ensureMutableRemoveProtectionRules()
        for (p in preds) rules.add(p)
    }
}

private fun StateWriter.writeDynamicRulesAndText(state: StepState) {
    val rules = state.dynamicRules
    val hasRules = !rules.isEmpty() || state.recentAuthoritativeMessages.isNotEmpty()
    stream.boolean(hasRules)
    if (!hasRules) return

    val snap = rules.exportCheckpointSnapshot()
    stream.long(snap.diplomacyRevision)
    stream.long(snap.forbidBuildRevision)
    stream.long(snap.objectivesRevision)
    stream.long(snap.textDisplayRevision)
    stream.long(snap.nextMessageId)
    stream.map(snap.effectiveTeamByPlayerId.toSortedMap()) { k, v -> string(k); optional(v) { string(it) } }
    stream.list(snap.disabledAiPlayers) { string(it) }
    stream.list(snap.enabledAiPlayers) { string(it) }
    optional(snap.globalDisableAiOverride) { stream.boolean(it) }
    stream.map(snap.forbiddenBuildByScope.toSortedMap()) { k, set -> string(k); list(set) { string(it) } }

    stream.list(snap.objectives) { obj ->
        string(obj.id)
        int(obj.status.ordinal)
        string(obj.text)
        writeStyledSpans(obj.spans)
    }
    stream.list(state.recentAuthoritativeMessages) { m ->
        writeAudienceSpec(m.audience)
        long(m.observation.messageId)
        long(m.observation.stepIndex)
        int(m.observation.channel.ordinal)
        string(m.observation.text)
        int(m.observation.durationTicks)
        writeStyledSpans(m.observation.spans)
    }
    stream.list(snap.screenTexts) { e ->
        string(e.id)
        int(e.anchor.ordinal)
        string(e.rawText)
        writeStyledSpans(e.spans)
        writeAudienceSpec(e.audience)
        optional(e.colorRgb) { int(it) }
        int(e.priority)
    }
    stream.map(snap.worldTextTables.toSortedMap()) { wid, tbl ->
        string(wid)
        long(tbl.revision)
        boolean(tbl.clearedAllStatic)
        list(tbl.clearedStaticIds) { string(it) }
        list(tbl.entries) { e ->
            string(e.id)
            writePosition(e.position)
            string(e.rawText)
            writeStyledSpans(e.spans)
            int(e.visibility.ordinal)
            optional(e.colorRgb) { int(it) }
            double(e.scale)
            double(e.offsetY)
        }
    }
    optional(rules.currentMapLogicRngOrNull()) { rng ->
        stream.long(rng.s0)
        stream.long(rng.s1)
    }
}

private fun StateReader.readDynamicRulesAndText(state: StepState) {
    if (!stream.boolean()) return
    val rules = state.ensureMutableDynamicRules()
    val diplomacyRev = stream.long().also { require(it >= 0L) { "Negative diplomacyRevision: $it" } }
    val forbidRev = stream.long().also { require(it >= 0L) { "Negative forbidBuildRevision: $it" } }
    val objRev = stream.long().also { require(it >= 0L) { "Negative objectivesRevision: $it" } }
    val textRev = stream.long().also { require(it >= 0L) { "Negative textDisplayRevision: $it" } }
    val nextMsgId = stream.long().also { require(it >= 1L) { "Invalid nextMessageId: $it" } }
    val teams = stream.map { string() to optional { string() } }
    val disAi = stream.list { string() }
    val enAi = stream.list { string() }
    val globalAi = optional { stream.boolean() }
    val forbidden = stream.map { string() to list { string() } }

    val objectives = stream.list {
        ObjectiveEntry(
            id = string(),
            status = ordinal(ObjectiveStatus.entries),
            text = string(),
            spans = readStyledSpans(),
        )
    }
    val messages = stream.list {
        ScopedAuthoritativeMessage(
            audience = readAudienceSpec(),
            observation = AuthoritativeMessageObservation(
                messageId = long().also { require(it >= 1L) { "Invalid messageId: $it" } },
                stepIndex = long().also { require(it >= 0L) { "Negative message stepIndex: $it" } },
                channel = ordinal(MatchMessageChannel.entries),
                text = string(),
                durationTicks = int().also { require(it >= 1) { "Invalid message durationTicks: $it" } },
                spans = readStyledSpans(),
            ),
        )
    }
    val screenTexts = stream.list {
        ScreenTextEntry(
            id = string(),
            anchor = ordinal(ScreenTextAnchor.entries),
            rawText = string(),
            spans = readStyledSpans(),
            audience = readAudienceSpec(),
            colorRgb = optional { int() },
            priority = int(),
        )
    }
    val worldTexts = stream.map {
        val wid = string()
        val rev = long().also { require(it >= 0L) { "Negative worldText revision: $it" } }
        val clearedAll = boolean()
        val clearedIds = list { string() }
        val entries = list {
            val id = string()
            val pos = readPosition()
            require(pos.x.isFinite() && pos.y.isFinite()) { "Non-finite WorldText position for '$id'" }
            val rawText = string()
            val spans = readStyledSpans()
            val vis = ordinal(WorldTextVisibility.entries)
            val colorRgb = optional { int() }
            val scale = double().also { require(it.isFinite() && it > 0.0) { "Invalid WorldText scale: $it" } }
            val offsetY = double().also { require(it.isFinite()) { "Non-finite WorldText offsetY: $it" } }
            WorldTextEntry(
                id = id,
                position = pos,
                rawText = rawText,
                spans = spans,
                visibility = vis,
                colorRgb = colorRgb,
                scale = scale,
                offsetY = offsetY,
            )
        }
        wid to DynamicMatchRulesState.WorldTextTableCheckpointData(rev, clearedAll, clearedIds, entries)
    }
    rules.restoreCheckpointSnapshot(
        DynamicMatchRulesState.RulesCheckpointSnapshot(
            diplomacyRevision = diplomacyRev,
            forbidBuildRevision = forbidRev,
            objectivesRevision = objRev,
            textDisplayRevision = textRev,
            nextMessageId = nextMsgId,
            effectiveTeamByPlayerId = teams,
            disabledAiPlayers = disAi,
            enabledAiPlayers = enAi,
            globalDisableAiOverride = globalAi,
            forbiddenBuildByScope = forbidden,
            objectives = objectives,
            screenTexts = screenTexts,
            worldTextTables = worldTexts,
        ),
    )
    state.recentAuthoritativeMessages.clear()
    state.recentAuthoritativeMessages.addAll(messages)

    optional {
        val s0 = stream.long()
        val s1 = stream.long()
        rules.restoreMapLogicRng(s0, s1)
    }
}

private fun StateWriter.writeScriptVmAndBusState(context: SimulationContext, state: StepState) {
    val rules = state.dynamicRules
    val rt = rules.currentScriptRuntimeStateOrNull()
    optional(rt) { r ->
        stream.int(r.status.ordinal)
        optional(r.lastFault) { f ->
            stream.long(f.stepIndex)
            stream.string(f.code)
            stream.string(f.pos.file)
            stream.int(f.pos.line)
            stream.int(f.pos.column)
            stream.string(f.message)
        }
        stream.long(r.staleHandleNoopCount)
        stream.long(r.totalInstructionsExecuted)
        stream.int(r.stateValues.size)
        for (v in r.stateValues) writeScriptValue(v)
        stream.list(r.emittedSignals.toList()) { string(it) }
    }

    val bus = rules.currentScriptBusStateOrNull()
    optional(bus) { b ->
        stream.int(b.triggerCount)
        stream.boolean(b.startFired)
        stream.boolean(b.endFired)
        for (en in b.enabledTriggers) stream.boolean(en)
        for (af in b.afterFired) stream.boolean(af)
        for (ev in b.everyNextFireStep) stream.long(ev)
        for (cr in b.creditsReachFired) stream.boolean(cr)
        for (ht in b.areaHoldTicks) stream.int(ht)
        for (ho in b.areaHadOccupant) stream.boolean(ho)
        stream.long(b.lastSeenBornObjectId)
        val occupants = b.exportStableRegionOccupants(state)
        stream.list(occupants) { regionList ->
            list(regionList) { (uid, oid) -> string(uid); long(oid) }
        }
        stream.list(b.pendingDepartedObjectIds.toList()) { depList ->
            list(depList.sorted()) { oid -> long(oid) }
        }
        stream.list(b.eliminatedPlayersSeen.sorted()) { string(it) }
        stream.list(b.edges.retired.sorted()) { long(it) }
        stream.map(b.edges.lastFire.toSortedMap()) { index, times ->
            int(index)
            map(times.toSortedMap()) { id, step -> long(id); long(step) }
        }
        stream.map(b.edges.spotted.toSortedMap()) { wid, visible ->
            string(wid)
            map(visible.toSortedMap()) { index, ids -> int(index); list(ids.sorted()) { long(it) } }
        }
        stream.list(b.edges.pending) { edge ->
            int(edge.trigger)
            writeScriptValue(ScriptValue.UnitVal(edge.self))
            optional(edge.other) { writeScriptValue(ScriptValue.UnitVal(it)) }
        }
    }
}

private fun StateReader.readScriptVmAndBusState(
    context: SimulationContext,
    state: StepState,
    root: Scenario,
) {
    val program = root.compiledScript
    val hasRt = stream.boolean()
    if (hasRt) {
        require(program != null) { "Checkpoint contains script VM state for unscripted map" }
        val status = stream.ordinal(ScriptVmStatus.entries)
        val fault = optional {
            val fStep = stream.long().also { require(it >= 0L) { "Negative fault stepIndex: $it" } }
            val fCode = stream.string()
            val fFile = stream.string()
            val fLine = stream.int().also { require(it >= 1) { "Invalid fault line: $it" } }
            val fCol = stream.int().also { require(it >= 1) { "Invalid fault column: $it" } }
            ScriptFaultRecord(
                stepIndex = fStep,
                code = fCode,
                pos = ScriptSourcePos(fFile, fLine, fCol),
                message = stream.string(),
            )
        }
        val noopCount = stream.long().also { require(it >= 0L) { "Negative staleHandleNoopCount: $it" } }
        val totalInstr = stream.long().also { require(it >= 0L) { "Negative totalInstructionsExecuted: $it" } }
        val valCount = stream.int().also { require(it == program.stateVars.size) { "Script state slot count mismatch: $it != ${program.stateVars.size}" } }
        val values = Array(valCount) { idx ->
            val v = readScriptValue(context)
            validateScriptStateSlotType(program.stateVars[idx].type, v)
            v
        }
        val signals = stream.list { string() }
        val restored = ScriptRuntimeState.restore(values, status, fault, noopCount, totalInstr)
        for (s in signals) restored.emittedSignals.addLast(s)
        state.ensureMutableDynamicRules().restoreScriptRuntimeState(restored)
    }

    val hasBus = stream.boolean()
    if (hasBus) {
        require(program != null) { "Checkpoint contains script bus state for unscripted map" }
        val trigCount = stream.int().also { require(it == program.triggers.size) { "Script trigger count mismatch: $it != ${program.triggers.size}" } }
        val startFired = stream.boolean()
        val endFired = stream.boolean()
        val enabled = BooleanArray(trigCount) { stream.boolean() }
        val afterFired = BooleanArray(trigCount) { stream.boolean() }
        val everyNext = LongArray(trigCount) { stream.long() }
        val creditsFired = BooleanArray(trigCount) { stream.boolean() }
        val areaHold = IntArray(trigCount) { stream.int().also { require(it >= 0) { "Negative areaHoldTicks: $it" } } }
        val areaHad = BooleanArray(trigCount) { stream.boolean() }
        val lastBornObj = stream.long().also { require(it >= 0L) { "Negative lastSeenBornObjectId: $it" } }
        val occupants = stream.list { list { string() to long() } }
        val departed = stream.list { list { long() } }
        val elimSeen = stream.list { string() }
        val bus = state.ensureMutableDynamicRules().ensureScriptBusState(program, root)
        val edges = bus.editEdges()
        edges.retired.clear()
        edges.retired.addAll(stream.list { long().also { require(it > 0) } })
        edges.lastFire.clear()
        edges.lastFire.putAll(stream.map {
            val index = int()
            val t = program.triggers[index]
            require(t.once || t.cooldownTicks != null || t.belowHpPercent != null)
            index to map { long() to long().also { require(it >= 0) } }
        })
        edges.spotted.clear()
        edges.spotted.putAll(stream.map {
            string() to map {
                val index = int()
                require(program.triggers[index].kind == TriggerKind.ON_UNIT_SPOTTED)
                index to list { long() }.toSet()
            }
        })
        fun subject() = (readScriptValue(context) as ScriptValue.UnitVal).handle
        edges.pending.clear()
        edges.pending.addAll(stream.list {
            val index = int()
            require(index in program.triggers.indices && program.triggers[index].kind.defaultParamType == ScriptType.UNIT)
            ScriptEdge(index, subject(), optional { subject() })
        })
        require(occupants.size == bus.watchedRegions.size) {
            "Watched region occupant count mismatch: ${occupants.size} != ${bus.watchedRegions.size}"
        }
        require(departed.size == bus.watchedRegions.size) {
            "Watched region departed count mismatch: ${departed.size} != ${bus.watchedRegions.size}"
        }
        bus.startFired = startFired
        bus.endFired = endFired
        enabled.copyInto(bus.enabledTriggers)
        afterFired.copyInto(bus.afterFired)
        everyNext.copyInto(bus.everyNextFireStep)
        creditsFired.copyInto(bus.creditsReachFired)
        areaHold.copyInto(bus.areaHoldTicks)
        areaHad.copyInto(bus.areaHadOccupant)
        bus.lastSeenBornObjectId = lastBornObj
        bus.restoreStableRegionOccupants(state, occupants)
        for (ri in bus.pendingDepartedObjectIds.indices) {
            bus.pendingDepartedObjectIds[ri].clear()
            bus.pendingDepartedObjectIds[ri].addAll(departed[ri])
        }
        bus.eliminatedPlayersSeen.clear()
        bus.eliminatedPlayersSeen.addAll(elimSeen)
    }
}

private fun validateScriptStateSlotType(expected: ScriptType, value: ScriptValue) {
    val valid = when (expected) {
        ScriptType.INT -> value is ScriptValue.IntVal
        ScriptType.FLOAT -> value is ScriptValue.FloatVal
        ScriptType.BOOL -> value is ScriptValue.BoolVal
        ScriptType.STRING -> value is ScriptValue.StrVal
        ScriptType.UNIT -> value is ScriptValue.UnitVal || value is ScriptValue.NullVal
        ScriptType.OBJECT -> value is ScriptValue.ObjVal || value is ScriptValue.NullVal
        ScriptType.POINT -> value is ScriptValue.PointVal || value is ScriptValue.NullVal
        ScriptType.VOID -> value is ScriptValue.NullVal
    }
    require(valid) { "Checkpoint script state slot type mismatch: expected ${expected.wireName}, got $value" }
}

internal fun StateWriter.writeStyledSpans(spans: List<StyledTextSpan>) {
    stream.list(spans) { s ->
        string(s.text)
        optional(s.colorRgb) { int(it) }
        boolean(s.bold)
        boolean(s.italic)
    }
}

internal fun StateReader.readStyledSpans(): List<StyledTextSpan> = stream.list {
    StyledTextSpan(
        text = string(),
        colorRgb = optional { int() },
        bold = boolean(),
        italic = boolean(),
    )
}

internal fun StateWriter.writeAudienceSpec(a: AudienceSpec) {
    when (a) {
        AudienceSpec.All -> stream.int(0)
        is AudienceSpec.Team -> { stream.int(1); stream.string(a.teamId) }
        is AudienceSpec.PlayerId -> { stream.int(2); stream.string(a.playerId) }
    }
}

internal fun StateReader.readAudienceSpec(): AudienceSpec = when (stream.int()) {
    0 -> AudienceSpec.All
    1 -> AudienceSpec.Team(stream.string())
    2 -> AudienceSpec.PlayerId(stream.string())
    else -> throw IllegalArgumentException("Invalid AudienceSpec tag")
}

internal fun StateWriter.writeScriptValue(v: ScriptValue) {
    when (v) {
        ScriptValue.NullVal -> stream.int(0)
        is ScriptValue.IntVal -> { stream.int(1); stream.long(v.value) }
        is ScriptValue.FloatVal -> { stream.int(2); stream.double(v.value) }
        is ScriptValue.BoolVal -> { stream.int(3); stream.boolean(v.value) }
        is ScriptValue.StrVal -> { stream.int(4); stream.string(v.value) }
        is ScriptValue.UnitVal -> {
            stream.int(5)
            stream.string(v.handle.worldId)
            stream.string(v.handle.unitId)
            stream.long(v.handle.objectId)
        }
        is ScriptValue.ObjVal -> {
            stream.int(6)
            optional(v.ref.worldId) { stream.string(it) }
            stream.string(v.ref.objectName)
        }
        is ScriptValue.PointVal -> {
            stream.int(7)
            stream.string(v.point.worldId)
            stream.double(v.point.x)
            stream.double(v.point.y)
        }
    }
}

internal fun StateReader.readScriptValue(context: SimulationContext?): ScriptValue = when (stream.int()) {
    0 -> ScriptValue.NullVal
    1 -> ScriptValue.IntVal(stream.long())
    2 -> ScriptValue.FloatVal(stream.double().also { require(it.isFinite()) { "Non-finite ScriptValue.FloatVal: $it" } })
    3 -> ScriptValue.BoolVal(stream.boolean())
    4 -> ScriptValue.StrVal(stream.string())
    5 -> {
        val wid = stream.string()
        val uid = stream.string()
        val oid = stream.long()
        // Rebind stable `(unitId, objectId)` onto fresh post-`rebuildSlots` generational slot!
        val probe = ScriptUnitHandle(wid, -1, -1L, uid, oid)
        val alive = ScriptUnitHandleResolver.resolveAlive(requireNotNull(context), probe)
        val bound = if (alive != null) ScriptUnitHandleResolver.capture(context, alive.first, alive.second) else probe
        ScriptValue.UnitVal(bound)
    }
    6 -> ScriptValue.ObjVal(MapObjectRef(optional { stream.string() }, stream.string()))
    7 -> {
        val wid = stream.string()
        val x = stream.double().also { require(it.isFinite()) { "Non-finite ScriptValue.PointVal.x: $it" } }
        val y = stream.double().also { require(it.isFinite()) { "Non-finite ScriptValue.PointVal.y: $it" } }
        ScriptValue.PointVal(ScriptPointValue(wid, x, y))
    }
    else -> throw IllegalArgumentException("Invalid ScriptValue tag")
}

internal fun StateWriter.writeMatchTimeline(tracker: com.rustedwarfare.reforge.core.sim.economy.PostMatchTimelineTracker?) {
    optional(tracker) { t ->
        val pCount = t.playerCount
        stream.int(pCount)
        for (i in 0 until pCount) stream.string(t.participantIds[i])
        for (i in 0 until pCount) stream.double(t.cumulativeIncomeCredits[i])
        for (i in 0 until pCount) stream.long(t.cumulativeKillValueCredits[i])
        for (i in 0 until pCount) stream.long(t.eliminatedAtStep[i])
        for (i in 0 until pCount) stream.long(t.eliminatedIncomeCredits[i])
        for (i in 0 until pCount) stream.long(t.eliminatedKillValueCredits[i])
        stream.boolean(t.finalSampleRecorded)
        val sCount = t.sampleCount
        stream.int(sCount)
        for (s in 0 until sCount) {
            stream.long(t.sampleSteps[s])
            stream.double(t.sampleTimes[s])
            val base = s * pCount
            for (i in 0 until pCount) {
                stream.long(t.incomeSeries[base + i])
                stream.long(t.armyValueSeries[base + i])
                stream.long(t.killValueSeries[base + i])
                stream.int(t.unitCountSeries[base + i])
            }
        }
    }
}

private fun StateReader.readMatchTimeline(
    state: StepState,
    root: Scenario,
): com.rustedwarfare.reforge.core.sim.economy.PostMatchTimelineTracker {
    require(stream.boolean()) { "Missing required match timeline sub-domain in RWRESAVE v3" }
    val expectedParticipants = root.players
        .filter { com.rustedwarfare.reforge.core.sim.economy.MatchRuleEngine.isParticipantPlayer(it) }
        .map { it.playerId }
    val pCount = stream.int().also {
        require(it in 0..64) { "Invalid timeline playerCount: $it" }
        require(it == expectedParticipants.size) {
            "Timeline participant count mismatch: $it != ${expectedParticipants.size}"
        }
    }
    val ids = Array(pCount) { idx ->
        stream.string().also { pid ->
            require(pid == expectedParticipants[idx]) {
                "Timeline participantId[$idx] mismatch: '$pid' != '${expectedParticipants[idx]}'"
            }
        }
    }
    val authoritativeStep = state.stepIndex.also {
        require(it >= 0L) { "Negative authoritative stepIndex: $it" }
    }
    val cumIncome = DoubleArray(pCount) {
        stream.double().also { require(it.isFinite() && it >= 0.0) { "Invalid timeline cumulativeIncome: $it" } }
    }
    val cumKill = LongArray(pCount) {
        stream.long().also { require(it >= 0L) { "Negative timeline cumulativeKillValue: $it" } }
    }
    val elim = LongArray(pCount) {
        stream.long().also { step ->
            require(step == -1L || step in 0L..authoritativeStep) {
                "Out-of-range timeline eliminatedAtStep: $step (authoritativeStep=$authoritativeStep)"
            }
        }
    }
    val elimIncome = LongArray(pCount) {
        stream.long().also { require(it >= 0L) { "Negative timeline eliminatedIncomeCredits: $it" } }
    }
    val elimKill = LongArray(pCount) {
        stream.long().also { require(it >= 0L) { "Negative timeline eliminatedKillValueCredits: $it" } }
    }
    val runtime = state.matchRuntime
    for (i in 0 until pCount) {
        if (elim[i] < 0L) {
            require(elimIncome[i] == 0L && elimKill[i] == 0L) {
                "Non-eliminated participant '${ids[i]}' cannot carry elimination breakpoint totals"
            }
        }
        val rtStats = runtime?.participants?.get(ids[i])
        if (rtStats != null) {
            if (rtStats.status == com.rustedwarfare.reforge.core.sim.MatchPlayerStatus.ACTIVE) {
                require(elim[i] == -1L) {
                    "Active participant '${ids[i]}' cannot have timeline eliminatedAtStep=${elim[i]}"
                }
            } else {
                require(elim[i] >= 0L && (rtStats.eliminatedAtStep == null || elim[i] == rtStats.eliminatedAtStep)) {
                    "Eliminated participant '${ids[i]}' step mismatch: ${elim[i]} vs ${rtStats.eliminatedAtStep}"
                }
            }
        }
    }
    val finalRecorded = stream.boolean()
    val isMatchFinished = runtime?.let {
        it.publishMatchOutcome && it.outcomeKind != com.rustedwarfare.reforge.core.sim.MatchOutcomeKind.ONGOING
    } == true
    if (!isMatchFinished) {
        require(!finalRecorded) { "Ongoing match checkpoint cannot mark finalSampleRecorded=true" }
    } else if (pCount > 0) {
        require(finalRecorded) { "Finished match checkpoint must have finalSampleRecorded=true" }
    }
    val sCount = stream.int().also {
        require(it in 0..200_000) { "Invalid timeline sampleCount: $it" }
        require(it.toLong() * pCount.coerceAtLeast(1) <= 250_000L) { "Timeline cell count exceeds safety bound: $it x $pCount" }
    }
    val expectedOpeningStep = if (state.hasAdvanced) {
        state.firstCommittedStep.also {
            require(it in 0L..authoritativeStep) {
                "Invalid ledger firstCommittedStep $it for authoritative stepIndex $authoritativeStep"
            }
        }
    } else {
        -1L
    }
    val preAdvanceFinishedAtZero = state.hasAdvanced &&
        isMatchFinished &&
        runtime.finishedAtStep == 0L &&
        expectedOpeningStep > 0L
    if (pCount == 0) {
        require(sCount == 0) { "Zero-participant match cannot contain timeline samples: $sCount" }
    } else if (state.hasAdvanced) {
        if (preAdvanceFinishedAtZero) {
            require(sCount >= 2) {
                "Pre-advance step-0 finish followed by firstCommittedStep=$expectedOpeningStep requires opening samples [0, $expectedOpeningStep]"
            }
        } else {
            require(sCount >= 1) { "Advanced checkpoint must contain opening timeline sample" }
        }
    }
    val cap = maxOf(sCount, 128)
    val steps = LongArray(cap)
    val times = DoubleArray(cap)
    val flatCap = cap * pCount
    val incomes = LongArray(flatCap)
    val armies = LongArray(flatCap)
    val kills = LongArray(flatCap)
    val counts = IntArray(flatCap)
    var prevStep = -1L
    var prevTime = -1.0
    for (s in 0 until sCount) {
        val st = stream.long().also {
            require(it >= 0L && it > prevStep) { "Invalid timeline sample step: $it <= $prevStep" }
            require(it <= authoritativeStep) {
                "Future timeline sample step $it exceeds checkpoint authoritative stepIndex $authoritativeStep"
            }
        }
        if (state.hasAdvanced) {
            if (preAdvanceFinishedAtZero) {
                if (s == 0) {
                    require(st == 0L) {
                        "Pre-advance step-0 finish must carry initial timeline sample at step 0, got $st"
                    }
                } else if (s == 1) {
                    require(st == expectedOpeningStep) {
                        "Second timeline sample after pre-advance finish must match ledger firstCommittedStep $expectedOpeningStep, got $st"
                    }
                }
            } else if (s == 0) {
                require(st == expectedOpeningStep) {
                    "Initial timeline sample step $st must match ledger firstCommittedStep $expectedOpeningStep"
                }
            }
        }
        prevStep = st
        val tm = stream.double().also {
            require(it.isFinite() && it >= 0.0 && it >= prevTime) {
                "Invalid or non-monotonic timeline sample time: $it < $prevTime"
            }
            require(it <= state.simulationTime + 1e-6) {
                "Future timeline sample time $it exceeds checkpoint simulationTime ${state.simulationTime}"
            }
        }
        prevTime = tm
        steps[s] = st
        times[s] = tm
        val base = s * pCount
        for (i in 0 until pCount) {
            incomes[base + i] = stream.long().also { require(it >= 0L) { "Negative timeline income: $it" } }
            armies[base + i] = stream.long().also { require(it >= 0L) { "Negative timeline armyValue: $it" } }
            kills[base + i] = stream.long().also { require(it >= 0L) { "Negative timeline killValue: $it" } }
            counts[base + i] = stream.int().also { require(it >= 0) { "Negative timeline unitCount: $it" } }
        }
    }
    return com.rustedwarfare.reforge.core.sim.economy.PostMatchTimelineTracker.restore(
        scenario = root,
        participantIds = ids,
        cumulativeIncomeCredits = cumIncome,
        cumulativeKillValueCredits = cumKill,
        eliminatedAtStep = elim,
        sampleCount = sCount,
        sampleSteps = steps,
        sampleTimes = times,
        incomeSeries = incomes,
        armyValueSeries = armies,
        killValueSeries = kills,
        unitCountSeries = counts,
        finalSampleRecorded = finalRecorded,
        eliminatedIncomeCredits = elimIncome,
        eliminatedKillValueCredits = elimKill,
    )
}

private fun StateWriter.writeButtons(state: StepState) {
    stream.list(state.buttons.values.toList()) { binding ->
        val display = binding.display
        string(display.id)
        writeAudienceSpec(binding.audience)
        optional(binding.worldId) { string(it) }
        optional(binding.objectId) { long(it) }
        optional(display.anchor) { int(it.ordinal) }
        optional(display.position) { writePosition(it) }
        optional(display.unitId) { string(it) }
        writeStyledSpans(display.spans)
        boolean(display.enabled)
        int(display.cooldownTicks)
        long(display.cooldownUntilStep)
        optional(display.lastClickStep) { long(it) }
        optional(display.hotkey) { string(it) }
        optional(display.disabledHint) { string(it) }
    }
}

private fun StateReader.readButtons(state: StepState, root: Scenario) {
    val buttons = stream.list {
        val id = string().also { require(it.isNotBlank()) }
        val audience = readAudienceSpec()
        val worldId = optional { string().also { require(root.subWorld(it) != null) } }
        val objectId = optional { long() }
        val anchor = optional { ordinal(ScreenTextAnchor.entries) }
        val position = optional { readPosition() }
        val unitId = optional { string() }
        require(listOfNotNull(anchor, position, unitId).size == 1 && (anchor == null) == (worldId != null))
        val spans = readStyledSpans()
        val enabled = boolean()
        val cooldown = int().also { require(it >= 0) }
        val until = long().also { require(it >= 0) }
        val clicked = optional { long().also { require(it in 0..state.stepIndex) } }
        require(until == (clicked?.let { Math.addExact(it, cooldown.toLong()) } ?: 0L))
        val display = com.rustedwarfare.reforge.core.sim.ButtonObservation(id, anchor, position, unitId, spans,
            enabled, cooldown, until, clicked, optional { string() }, optional { string() })
        id to com.rustedwarfare.reforge.core.sim.runtime.ButtonBinding(display, audience, worldId, objectId)
    }
    require(buttons.size <= com.rustedwarfare.reforge.core.sim.runtime.ButtonDisplayState.LIMIT)
    state.buttons = buttons.toMap().also { require(it.size == buttons.size) }
}
