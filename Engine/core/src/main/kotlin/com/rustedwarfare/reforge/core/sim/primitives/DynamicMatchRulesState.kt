package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation
import com.rustedwarfare.reforge.core.sim.MatchMessageChannel
import com.rustedwarfare.reforge.core.sim.ObjectiveEntry
import com.rustedwarfare.reforge.core.sim.ObjectiveStatus
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.economy.MatchRuleEngine
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.ScreenTextDisplayTable
import com.rustedwarfare.reforge.core.sim.text.ScreenTextEntry
import com.rustedwarfare.reforge.core.sim.text.SubWorldTextDisplayTable
import com.rustedwarfare.reforge.core.sim.text.WorldTextEntry
import java.util.Collections

/** Audience selector for `msg` and `camera` authoritative primitives (`ENG-P040-002`). */
sealed interface AudienceSpec {
    data object All : AudienceSpec
    data class Team(val teamId: String) : AudienceSpec
    data class PlayerId(val playerId: String) : AudienceSpec
}

internal data class ScopedAuthoritativeMessage(
    val audience: AudienceSpec,
    val observation: AuthoritativeMessageObservation,
)

/**
 * Rollback-safe global dynamic rules, diplomacy, objectives, and message counter state stored on
 * [com.rustedwarfare.reforge.core.sim.runtime.StepState].
 *
 * Uses the immutable [EMPTY] singleton on standard matches so untouched ticks incur zero allocation.
 */
internal class DynamicMatchRulesState(
    private val readOnlySingleton: Boolean = false,
) {
    var diplomacyRevision: Long = 0L
        private set
    var forbidBuildRevision: Long = 0L
        private set
    var objectivesRevision: Long = 0L
        private set
    var textDisplayRevision: Long = 0L
        private set
    private var effectiveTeamByPlayerId: LinkedHashMap<String, String?>? = null
    private var disabledAiPlayers: LinkedHashSet<String>? = null
    private var enabledAiPlayers: LinkedHashSet<String>? = null
    private var globalDisableAiOverride: Boolean? = null
    private var forbiddenBuildByScope: LinkedHashMap<String, LinkedHashSet<String>>? = null
    private var objectivesMap: LinkedHashMap<String, ObjectiveEntry>? = null
    private var screenTextTable: ScreenTextDisplayTable = ScreenTextDisplayTable.EMPTY
    private var worldTextTablesByWorldId: LinkedHashMap<String, SubWorldTextDisplayTable>? = null
    private var mapLogicRng: com.rustedwarfare.reforge.core.sim.script.MapLogicRng? = null
    private var scriptRuntimeState: com.rustedwarfare.reforge.core.sim.script.ScriptRuntimeState? = null
    private var scriptBusState: com.rustedwarfare.reforge.core.sim.script.ScriptBusState? = null
    var nextMessageId: Long = 1L
        private set

    fun isEmpty(): Boolean =
        diplomacyRevision == 0L &&
            forbidBuildRevision == 0L &&
            objectivesRevision == 0L &&
            textDisplayRevision == 0L &&
            effectiveTeamByPlayerId == null &&
            disabledAiPlayers == null &&
            enabledAiPlayers == null &&
            globalDisableAiOverride == null &&
            forbiddenBuildByScope == null &&
            objectivesMap == null &&
            screenTextTable === ScreenTextDisplayTable.EMPTY &&
            worldTextTablesByWorldId == null &&
            mapLogicRng == null &&
            scriptRuntimeState == null &&
            scriptBusState == null &&
            nextMessageId == 1L

    fun fork(): DynamicMatchRulesState {
        if (readOnlySingleton || isEmpty()) return EMPTY
        val copy = DynamicMatchRulesState()
        copy.diplomacyRevision = diplomacyRevision
        copy.forbidBuildRevision = forbidBuildRevision
        copy.objectivesRevision = objectivesRevision
        copy.textDisplayRevision = textDisplayRevision
        effectiveTeamByPlayerId?.let { copy.effectiveTeamByPlayerId = LinkedHashMap(it) }
        disabledAiPlayers?.let { copy.disabledAiPlayers = LinkedHashSet(it) }
        enabledAiPlayers?.let { copy.enabledAiPlayers = LinkedHashSet(it) }
        copy.globalDisableAiOverride = globalDisableAiOverride
        forbiddenBuildByScope?.let { src ->
            val dst = LinkedHashMap<String, LinkedHashSet<String>>(src.size * 2)
            for ((k, v) in src) {
                if (v.isNotEmpty()) dst[k] = LinkedHashSet(v)
            }
            if (dst.isNotEmpty()) copy.forbiddenBuildByScope = dst
        }
        objectivesMap?.let { copy.objectivesMap = LinkedHashMap(it) }
        copy.screenTextTable = screenTextTable.fork()
        worldTextTablesByWorldId?.let { src ->
            val dst = LinkedHashMap<String, SubWorldTextDisplayTable>(src.size * 2)
            for ((wid, tbl) in src) {
                val forked = tbl.fork()
                if (forked !== SubWorldTextDisplayTable.EMPTY) dst[wid] = forked
            }
            if (dst.isNotEmpty()) copy.worldTextTablesByWorldId = dst
        }
        copy.nextMessageId = nextMessageId
        copy.mapLogicRng = mapLogicRng?.copy()
        copy.scriptRuntimeState = scriptRuntimeState?.fork()
        copy.scriptBusState = scriptBusState?.fork()
        return copy
    }

    fun resolveEffectivePlayers(basePlayers: List<Player>): List<Player> {
        val overrides = effectiveTeamByPlayerId ?: return basePlayers
        if (overrides.isEmpty()) return basePlayers
        return basePlayers.map { p ->
            if (p.playerId in overrides) p.copy(teamId = overrides[p.playerId]) else p
        }
    }

    fun resolveTargets(basePlayers: List<Player>, spec: String): List<Player> {
        val effective = resolveEffectivePlayers(basePlayers)
        val trimmed = spec.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.startsWith("team:", ignoreCase = true)) {
            val teamKey = trimmed.substring(5).trim()
            return effective.filter { it.teamId.equals(teamKey, ignoreCase = true) }
        }
        if (trimmed.startsWith("allied:", ignoreCase = true)) {
            val pid = trimmed.substring(7).trim()
            val anchor = effective.firstOrNull { it.playerId == pid } ?: return emptyList()
            val team = anchor.teamId?.takeUnless { it.isBlank() || it.equals("neutral", true) }
                ?: return listOf(anchor)
            return effective.filter { it.teamId == team }
        }
        if (trimmed.startsWith("player:", ignoreCase = true)) {
            val pid = trimmed.substring(7).trim()
            return effective.filter { it.playerId == pid }
        }
        effective.firstOrNull { it.playerId == trimmed }?.let { return listOf(it) }
        return effective.filter { it.teamId != null && it.teamId.equals(trimmed, ignoreCase = true) }
    }

    fun setAlliance(
        basePlayers: List<Player>,
        targetA: String,
        targetB: String,
        allied: Boolean,
    ): Boolean {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        val groupA = resolveTargets(basePlayers, targetA).filter { !NeutralSeats.isAnyNeutral(it.playerId) }
        val groupB = resolveTargets(basePlayers, targetB).filter { !NeutralSeats.isAnyNeutral(it.playerId) }
        if (groupA.isEmpty() || groupB.isEmpty()) return false
        val aIds = groupA.mapTo(LinkedHashSet()) { it.playerId }
        val bIds = groupB.mapTo(LinkedHashSet()) { it.playerId }
        if (aIds == bIds) return false

        val effective = resolveEffectivePlayers(basePlayers)
        val map = effectiveTeamByPlayerId ?: LinkedHashMap<String, String?>(effective.size * 2).also { dst ->
            for (p in effective) dst[p.playerId] = p.teamId
            effectiveTeamByPlayerId = dst
        }
        diplomacyRevision++
        if (allied) {
            val chosenTeam = groupA.firstNotNullOfOrNull { map[it.playerId]?.takeIf(String::isNotBlank) }
                ?: groupB.firstNotNullOfOrNull { map[it.playerId]?.takeIf(String::isNotBlank) }
                ?: "ally_${diplomacyRevision}_${groupA.first().playerId}"
            for (pid in aIds) map[pid] = chosenTeam
            for (pid in bIds) map[pid] = chosenTeam
        } else {
            val aTeams = aIds.mapNotNull { map[it]?.takeIf(String::isNotBlank) }.toSet()
            val needsSplit = bIds.any { pid ->
                val t = map[pid]
                t != null && t in aTeams
            }
            if (needsSplit) {
                val freshTeam = if (bIds.size == 1) null else "hostile_${diplomacyRevision}_${groupB.first().playerId}"
                for (pid in bIds) {
                    if (pid !in aIds) map[pid] = freshTeam
                }
            }
        }
        return true
    }

    fun areAllies(input: Scenario, playerA: String, playerB: String): Boolean {
        if (playerA == playerB) return true
        if (NeutralSeats.isAnyNeutral(playerA) || NeutralSeats.isAnyNeutral(playerB)) return false
        val overrides = effectiveTeamByPlayerId
        if (overrides == null || overrides.isEmpty()) {
            return MatchRuleEngine.areAllies(input, playerA, playerB)
        }
        val tA = (if (playerA in overrides) overrides[playerA] else input.players.firstOrNull { it.playerId == playerA }?.teamId)
            ?.takeIf { it.isNotBlank() && !it.equals("neutral", ignoreCase = true) } ?: return false
        val tB = (if (playerB in overrides) overrides[playerB] else input.players.firstOrNull { it.playerId == playerB }?.teamId)
            ?.takeIf { it.isNotBlank() && !it.equals("neutral", ignoreCase = true) } ?: return false
        return tA == tB
    }

    fun alliedPlayerIdsFor(input: Scenario, viewerPlayerId: String): Set<String> {
        val out = LinkedHashSet<String>()
        for (p in input.players) {
            if (areAllies(input, viewerPlayerId, p.playerId)) {
                out.add(p.playerId)
            }
        }
        return out
    }

    fun setDisableAi(playerOrAll: String, disabled: Boolean) {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        val norm = playerOrAll.trim()
        if (norm == "*" || norm.equals("all", ignoreCase = true)) {
            globalDisableAiOverride = disabled
            disabledAiPlayers?.clear()
            enabledAiPlayers?.clear()
            return
        }
        val dis = disabledAiPlayers ?: LinkedHashSet<String>().also { disabledAiPlayers = it }
        val ena = enabledAiPlayers ?: LinkedHashSet<String>().also { enabledAiPlayers = it }
        if (disabled) {
            dis.add(norm)
            ena.remove(norm)
        } else {
            ena.add(norm)
            dis.remove(norm)
        }
    }

    fun isAiDisabled(playerId: String, mapStaticDisabled: Boolean): Boolean {
        disabledAiPlayers?.let { if (playerId in it) return true }
        enabledAiPlayers?.let { if (playerId in it) return false }
        globalDisableAiOverride?.let { return it }
        return mapStaticDisabled
    }

    fun setForbidBuild(operation: ForbidBuildOperation, scopePlayerId: String?, typeId: String?) {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        val scope = scopePlayerId?.takeIf { it.isNotBlank() } ?: GLOBAL_SCOPE
        when (operation) {
            ForbidBuildOperation.ADD -> {
                val tid = typeId?.takeIf { it.isNotBlank() } ?: return
                val map = forbiddenBuildByScope ?: LinkedHashMap<String, LinkedHashSet<String>>().also {
                    forbiddenBuildByScope = it
                }
                if (map.getOrPut(scope) { LinkedHashSet() }.add(tid)) forbidBuildRevision++
            }
            ForbidBuildOperation.REMOVE -> {
                val tid = typeId?.takeIf { it.isNotBlank() } ?: return
                val map = forbiddenBuildByScope ?: return
                val removed = if (scope == GLOBAL_SCOPE) {
                    map[GLOBAL_SCOPE]?.remove(tid) == true
                } else {
                    map[scope]?.remove(tid) == true
                }
                if (removed) forbidBuildRevision++
            }
            ForbidBuildOperation.CLEAR -> {
                val map = forbiddenBuildByScope ?: return
                val had = map.isNotEmpty()
                if (scope == GLOBAL_SCOPE && (typeId == null || typeId == "*")) {
                    map.clear()
                } else if (typeId == null || typeId == "*") {
                    map.remove(scope)
                } else {
                    map[scope]?.remove(typeId)
                }
                if (had) forbidBuildRevision++
            }
        }
    }

    fun isBuildForbidden(playerId: String, typeId: String): Boolean {
        val map = forbiddenBuildByScope ?: return false
        if (map[GLOBAL_SCOPE]?.contains(typeId) == true) return true
        return map[playerId]?.contains(typeId) == true
    }

    fun forbiddenBuildTypesFor(playerId: String): Set<String> {
        val map = forbiddenBuildByScope ?: return emptySet()
        val global = map[GLOBAL_SCOPE]
        val seat = map[playerId]
        if (global.isNullOrEmpty() && seat.isNullOrEmpty()) return emptySet()
        val out = LinkedHashSet<String>((global?.size ?: 0) + (seat?.size ?: 0))
        if (global != null) out.addAll(global)
        if (seat != null) out.addAll(seat)
        return Collections.unmodifiableSet(out)
    }

    fun setObjective(
        id: String,
        status: ObjectiveStatus,
        text: String,
        preParsedSpans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>? = null,
    ) {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        val map = objectivesMap ?: LinkedHashMap<String, ObjectiveEntry>().also { objectivesMap = it }
        map[id] = ObjectiveEntry(
            id = id,
            status = status,
            text = text,
            spans = preParsedSpans ?: RichTextParser.parseLenient(text),
        )
        objectivesRevision++
    }

    fun clearObjective(idOrWildcard: String): Int {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        val map = objectivesMap ?: return 0
        if (idOrWildcard == "*") {
            val n = map.size
            map.clear()
            if (n > 0) objectivesRevision++
            return n
        }
        return if (map.remove(idOrWildcard) != null) {
            objectivesRevision++
            1
        } else 0
    }

    fun objectivesSnapshot(): List<ObjectiveEntry> {
        val map = objectivesMap ?: return emptyList()
        if (map.isEmpty()) return emptyList()
        return Collections.unmodifiableList(ArrayList(map.values))
    }

    fun allocateMessage(
        stepIndex: Long,
        channel: MatchMessageChannel,
        text: String,
        durationTicks: Int,
        audience: AudienceSpec,
        preParsedSpans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>? = null,
    ): ScopedAuthoritativeMessage {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        val id = nextMessageId++
        return ScopedAuthoritativeMessage(
            audience = audience,
            observation = AuthoritativeMessageObservation(
                messageId = id,
                stepIndex = stepIndex,
                channel = channel,
                text = text,
                durationTicks = durationTicks.coerceAtLeast(1),
                spans = preParsedSpans ?: RichTextParser.parseLenient(text),
            ),
        )
    }

    fun currentMapLogicRngOrNull(): com.rustedwarfare.reforge.core.sim.script.MapLogicRng? = mapLogicRng

    fun ensureMapLogicRng(worldSeed: Int): com.rustedwarfare.reforge.core.sim.script.MapLogicRng {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        return mapLogicRng ?: com.rustedwarfare.reforge.core.sim.script.MapLogicRng.fromMatchSeed(worldSeed).also {
            mapLogicRng = it
        }
    }

    fun restoreMapLogicRng(s0: Long, s1: Long) {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        mapLogicRng = com.rustedwarfare.reforge.core.sim.script.MapLogicRng.fromState(s0, s1)
    }

    fun currentScriptRuntimeStateOrNull(): com.rustedwarfare.reforge.core.sim.script.ScriptRuntimeState? =
        scriptRuntimeState

    fun ensureScriptRuntimeState(
        program: com.rustedwarfare.reforge.core.sim.script.CompiledMapScript,
    ): com.rustedwarfare.reforge.core.sim.script.ScriptRuntimeState {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        return scriptRuntimeState ?: com.rustedwarfare.reforge.core.sim.script.ScriptRuntimeState.fromProgram(program).also {
            scriptRuntimeState = it
        }
    }

    fun restoreScriptRuntimeState(restored: com.rustedwarfare.reforge.core.sim.script.ScriptRuntimeState) {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        scriptRuntimeState = restored
    }

    fun currentScriptBusStateOrNull(): com.rustedwarfare.reforge.core.sim.script.ScriptBusState? =
        scriptBusState

    fun ensureScriptBusState(
        program: com.rustedwarfare.reforge.core.sim.script.CompiledMapScript,
        rootScenario: Scenario,
    ): com.rustedwarfare.reforge.core.sim.script.ScriptBusState {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        return scriptBusState ?: com.rustedwarfare.reforge.core.sim.script.ScriptBusState.fromProgram(program, rootScenario).also {
            scriptBusState = it
        }
    }

    internal data class WorldTextTableCheckpointData(
        val revision: Long,
        val clearedAllStatic: Boolean,
        val clearedStaticIds: List<String>,
        val entries: List<WorldTextEntry>,
    )

    internal data class RulesCheckpointSnapshot(
        val diplomacyRevision: Long,
        val forbidBuildRevision: Long,
        val objectivesRevision: Long,
        val textDisplayRevision: Long,
        val nextMessageId: Long,
        val effectiveTeamByPlayerId: Map<String, String?>,
        val disabledAiPlayers: List<String>,
        val enabledAiPlayers: List<String>,
        val globalDisableAiOverride: Boolean?,
        val forbiddenBuildByScope: Map<String, List<String>>,
        val objectives: List<ObjectiveEntry>,
        val screenTexts: List<ScreenTextEntry>,
        val worldTextTables: Map<String, WorldTextTableCheckpointData>,
    )

    internal fun exportCheckpointSnapshot(): RulesCheckpointSnapshot {
        val worldMap = LinkedHashMap<String, WorldTextTableCheckpointData>()
        worldTextTablesByWorldId?.forEach { (wid, tbl) ->
            tbl.exportCheckpoint { rev, clearedAll, clearedIds, entries ->
                worldMap[wid] = WorldTextTableCheckpointData(rev, clearedAll, clearedIds, entries)
            }
        }
        return RulesCheckpointSnapshot(
            diplomacyRevision = diplomacyRevision,
            forbidBuildRevision = forbidBuildRevision,
            objectivesRevision = objectivesRevision,
            textDisplayRevision = textDisplayRevision,
            nextMessageId = nextMessageId,
            effectiveTeamByPlayerId = effectiveTeamByPlayerId?.let { LinkedHashMap(it) }.orEmpty(),
            disabledAiPlayers = disabledAiPlayers?.sorted().orEmpty(),
            enabledAiPlayers = enabledAiPlayers?.sorted().orEmpty(),
            globalDisableAiOverride = globalDisableAiOverride,
            forbiddenBuildByScope = forbiddenBuildByScope?.mapValues { it.value.sorted() }.orEmpty(),
            objectives = objectivesSnapshot(),
            screenTexts = ArrayList(screenTextTable.values()),
            worldTextTables = worldMap,
        )
    }

    internal fun restoreCheckpointSnapshot(snap: RulesCheckpointSnapshot) {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        diplomacyRevision = snap.diplomacyRevision
        forbidBuildRevision = snap.forbidBuildRevision
        objectivesRevision = snap.objectivesRevision
        textDisplayRevision = snap.textDisplayRevision
        nextMessageId = snap.nextMessageId
        effectiveTeamByPlayerId = if (snap.effectiveTeamByPlayerId.isEmpty()) null else LinkedHashMap(snap.effectiveTeamByPlayerId)
        disabledAiPlayers = if (snap.disabledAiPlayers.isEmpty()) null else LinkedHashSet(snap.disabledAiPlayers)
        enabledAiPlayers = if (snap.enabledAiPlayers.isEmpty()) null else LinkedHashSet(snap.enabledAiPlayers)
        globalDisableAiOverride = snap.globalDisableAiOverride
        forbiddenBuildByScope = if (snap.forbiddenBuildByScope.isEmpty()) {
            null
        } else {
            LinkedHashMap<String, LinkedHashSet<String>>(snap.forbiddenBuildByScope.size * 2).also { dst ->
                for ((k, list) in snap.forbiddenBuildByScope) {
                    if (list.isNotEmpty()) dst[k] = LinkedHashSet(list)
                }
            }
        }
        objectivesMap = if (snap.objectives.isEmpty()) {
            null
        } else {
            LinkedHashMap<String, ObjectiveEntry>(snap.objectives.size * 2).also { dst ->
                for (o in snap.objectives) dst[o.id] = o
            }
        }
        screenTextTable = ScreenTextDisplayTable.restore(snap.screenTexts, snap.textDisplayRevision)
        worldTextTablesByWorldId = if (snap.worldTextTables.isEmpty()) {
            null
        } else {
            LinkedHashMap<String, SubWorldTextDisplayTable>(snap.worldTextTables.size * 2).also { dst ->
                for ((wid, data) in snap.worldTextTables) {
                    val tbl = SubWorldTextDisplayTable.restore(
                        data.revision, data.clearedAllStatic, data.clearedStaticIds, data.entries,
                    )
                    if (tbl !== SubWorldTextDisplayTable.EMPTY) dst[wid] = tbl
                }
            }
        }
    }

    fun putWorldText(worldId: String, entry: WorldTextEntry, map: com.rustedwarfare.reforge.core.content.MapDefinition?): String? {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        val tables = worldTextTablesByWorldId ?: LinkedHashMap<String, SubWorldTextDisplayTable>().also {
            worldTextTablesByWorldId = it
        }
        val tbl = tables.getOrPut(worldId) { SubWorldTextDisplayTable() }
        val err = tbl.put(entry, map)
        if (err == null) textDisplayRevision++
        return err
    }

    fun clearWorldText(worldId: String, idOrWildcard: String, map: com.rustedwarfare.reforge.core.content.MapDefinition?): Int {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        val tables = worldTextTablesByWorldId ?: LinkedHashMap<String, SubWorldTextDisplayTable>().also {
            worldTextTablesByWorldId = it
        }
        val tbl = tables.getOrPut(worldId) { SubWorldTextDisplayTable() }
        val removed = tbl.clear(idOrWildcard, map)
        if (removed > 0 || idOrWildcard == "*") textDisplayRevision++
        return removed
    }

    fun worldTextTableFor(worldId: String): SubWorldTextDisplayTable =
        worldTextTablesByWorldId?.get(worldId) ?: SubWorldTextDisplayTable.EMPTY

    fun worldTextTablesSnapshot(): Map<String, SubWorldTextDisplayTable> {
        val src = worldTextTablesByWorldId ?: return emptyMap()
        if (src.isEmpty()) return emptyMap()
        val copy = LinkedHashMap<String, SubWorldTextDisplayTable>(src.size * 2)
        for ((wid, tbl) in src) copy[wid] = tbl.fork()
        return Collections.unmodifiableMap(copy)
    }

    fun putScreenText(entry: ScreenTextEntry): String? {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        if (screenTextTable === ScreenTextDisplayTable.EMPTY) {
            screenTextTable = ScreenTextDisplayTable()
        }
        val err = screenTextTable.put(entry)
        if (err == null) textDisplayRevision++
        return err
    }

    fun clearScreenText(idOrWildcard: String): Int {
        check(!readOnlySingleton) { "Cannot mutate EMPTY DynamicMatchRulesState" }
        if (screenTextTable === ScreenTextDisplayTable.EMPTY) return 0
        val removed = screenTextTable.clear(idOrWildcard)
        if (removed > 0) textDisplayRevision++
        return removed
    }

    fun screenTextValues(): Collection<ScreenTextEntry> = screenTextTable.values()

    fun matchesAudience(input: Scenario, audience: AudienceSpec, viewerPlayerId: String?): Boolean {
        return when (audience) {
            AudienceSpec.All -> true
            is AudienceSpec.PlayerId -> viewerPlayerId == null || viewerPlayerId == audience.playerId
            is AudienceSpec.Team -> {
                if (viewerPlayerId == null) return true
                val effective = resolveEffectivePlayers(input.players)
                val viewerTeam = effective.firstOrNull { it.playerId == viewerPlayerId }?.teamId
                viewerTeam != null && viewerTeam.equals(audience.teamId, ignoreCase = true)
            }
        }
    }

    companion object {
        const val GLOBAL_SCOPE: String = "*"
        val EMPTY: DynamicMatchRulesState = DynamicMatchRulesState(readOnlySingleton = true)
    }
}

enum class ForbidBuildOperation {
    ADD,
    REMOVE,
    CLEAR,
}
