package com.rustedwarfare.reforge.client.outgame

import com.rustedwarfare.reforge.core.content.MapLobby

/**
 * Pure JVM state machine backing [SkirmishLobbyScreen], [MoreMatchSettingsModal], and `004` Free Sandbox.
 *
 * Enforces:
 * - 1–10 dynamic seats (host seat `LOCAL_HUMAN` cannot be removed);
 * - Automatic 10-color swap when picking an already-occupied player color;
 * - Automatic spawn-point swap when picking an already-occupied spawn index;
 * - `混战` (FFA) and `双队平分` (2 Teams) quick team assignment;
 * - Automatic `winCondition` -> [SkirmishWinMode] initial mapping on map change while preserving seats & rules.
 */
internal class SkirmishLobbyState(
    initialMap: MapPickerEntry = OutGameMapCatalog.defaultEntry(),
    val freeSandboxMode: Boolean = false,
) {
    var customStartingOptions: Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition>? = null
    var selectedMap: MapPickerEntry = initialMap
        private set

    var winMode: SkirmishWinMode = if (freeSandboxMode) {
        SkirmishWinMode.SANDBOX
    } else {
        SkirmishWinMode.mapFromMapDefinition(initialMap.mapDefinition).mode
    }
        private set

    var winConditionFallbackNoticeKey: String? = if (freeSandboxMode) {
        null
    } else {
        SkirmishWinMode.mapFromMapDefinition(initialMap.mapDefinition).fallbackNoticeKey
    }
        private set

    var fogMode: SkirmishFogMode = if (freeSandboxMode) SkirmishFogMode.NONE else SkirmishFogMode.MEMORY
    var startingCredits: SkirmishStartingCredits = if (freeSandboxMode) {
        SkirmishStartingCredits.INFINITE
    } else {
        SkirmishStartingCredits.CREDITS_4000
    }
    var moreRules: MoreMatchRules = if (freeSandboxMode) MoreMatchRules.SANDBOX_DEFAULT else MoreMatchRules.DEFAULT
    var fastBuild: Boolean = false
    /** When true (non-sandbox only), zero human seats participate so the user enters as an all-AI offline spectator. */
    var spectatorMode: Boolean = false
        private set

    private var nextSeatId: Int = 1
    private var seatsCustomized: Boolean = false
    private val mutableSeats = ArrayList<MatchSeatConfig>()
    /** Currently highlighted seat ID in the lobby table; defaults to local host or seat 0 when null. */
    var selectedSeatId: Int? = null
        private set

    val seats: List<MatchSeatConfig>
        get() = mutableSeats.toList()

    val seatsLocked get() = selectedMap.mapDefinition.lobby.locked

    val canAddSeat: Boolean
        get() = !seatsLocked && mutableSeats.size < MatchSeatConfig.MAX_SEATS

    /** Effective selectable spawn count (`2..10`), expanding smoothly if seats exceed map's base player count. */
    val availableSpawnCount: Int
        get() = maxOf(selectedMap.maxPlayers, mutableSeats.size).coerceIn(2, MatchSeatConfig.MAX_SEATS)

    init {
        resetDefaultSeatsForMap(initialMap)
    }

    private fun resetDefaultSeatsForMap(entry: MapPickerEntry) {
        mutableSeats.clear()
        nextSeatId = 1
        selectedSeatId = null
        val roster = entry.mapDefinition.lobby
        if (roster.teams.isNotEmpty()) {
            spectatorMode = false
            mutableSeats.addAll(roster.initialSeats())
            nextSeatId += mutableSeats.size
            if (roster.locked) {
                moreRules = if (freeSandboxMode) MoreMatchRules.SANDBOX_DEFAULT else MoreMatchRules.DEFAULT
            }
            return
        }
        if (freeSandboxMode) {
            mutableSeats += MatchSeatConfig(
                seatId = nextSeatId++,
                kind = MatchSeatKind.LOCAL_HUMAN,
                colorIndex = 0,
                ordinalInKind = 1,
                teamIndex = 0,
                spawnPoint = 1,
            )
            mutableSeats += MatchSeatConfig(
                seatId = nextSeatId++,
                kind = MatchSeatKind.AI,
                colorIndex = 1,
                ordinalInKind = 1,
                aiDifficulty = SkirmishAiDifficulty.IDLE,
                teamIndex = 1,
                spawnPoint = 2,
                sandboxDummyName = true,
            )
            return
        }

        // ENG-P024-009 out-of-the-box 3-click-to-battle default: 1v1 NORMAL AI (+ standard credits $4,000).
        if (spectatorMode) {
            mutableSeats += MatchSeatConfig(
                seatId = nextSeatId++,
                kind = MatchSeatKind.AI,
                colorIndex = 0,
                ordinalInKind = 1,
                aiDifficulty = SkirmishAiDifficulty.NORMAL,
                teamIndex = 0,
                spawnPoint = 1,
            )
            mutableSeats += MatchSeatConfig(
                seatId = nextSeatId++,
                kind = MatchSeatKind.AI,
                colorIndex = 1,
                ordinalInKind = 2,
                aiDifficulty = SkirmishAiDifficulty.NORMAL,
                teamIndex = 1,
                spawnPoint = 2,
            )
            return
        }

        mutableSeats += MatchSeatConfig(
            seatId = nextSeatId++,
            kind = MatchSeatKind.LOCAL_HUMAN,
            colorIndex = 0,
            ordinalInKind = 1,
            teamIndex = 0,
            spawnPoint = 1,
        )
        mutableSeats += MatchSeatConfig(
            seatId = nextSeatId++,
            kind = MatchSeatKind.AI,
            colorIndex = 1,
            ordinalInKind = 1,
            aiDifficulty = SkirmishAiDifficulty.NORMAL,
            teamIndex = 1,
            spawnPoint = 2,
        )
    }

    /** Toggles pure all-AI offline spectator mode (`ENG-P024-009`). Ignored in free sandbox mode. */
    fun setSpectatorMode(enabled: Boolean): Boolean {
        if (seatsLocked) return false
        if (freeSandboxMode) return false
        if (spectatorMode == enabled) return false
        spectatorMode = enabled
        seatsCustomized = true
        if (enabled) {
            for (i in mutableSeats.indices) {
                val seat = mutableSeats[i]
                if (seat.kind == MatchSeatKind.LOCAL_HUMAN || seat.kind == MatchSeatKind.REMOTE_HUMAN) {
                    mutableSeats[i] = seat.copy(
                        kind = MatchSeatKind.AI,
                        customName = null,
                        aiDifficulty = SkirmishAiDifficulty.NORMAL,
                    )
                }
            }
            while (mutableSeats.size < 2 && canAddSeat) {
                addAiSeat(SkirmishAiDifficulty.NORMAL)
            }
            renumberAiOrdinals()
            reconcileSeatSpawns()
        } else {
            if (mutableSeats.none { it.kind == MatchSeatKind.LOCAL_HUMAN }) {
                if (mutableSeats.isNotEmpty()) {
                    val first = mutableSeats[0]
                    mutableSeats[0] = first.copy(
                        kind = MatchSeatKind.LOCAL_HUMAN,
                        ordinalInKind = 1,
                        customName = null,
                    )
                } else {
                    mutableSeats += MatchSeatConfig(
                        seatId = nextSeatId++,
                        kind = MatchSeatKind.LOCAL_HUMAN,
                        colorIndex = 0,
                        ordinalInKind = 1,
                        teamIndex = 0,
                        spawnPoint = 1,
                    )
                }
            }
            renumberAiOrdinals()
            reconcileSeatSpawns()
        }
        return true
    }

    fun toggleSpectatorMode(): Boolean = setSpectatorMode(!spectatorMode)

    /** Resolves the active seat index targeted by direct map-preview spawn pin clicks. */
    fun effectiveSelectedSeatIndex(): Int {
        if (mutableSeats.isEmpty()) return -1
        selectedSeatId?.let { sid ->
            val idx = mutableSeats.indexOfFirst { it.seatId == sid }
            if (idx >= 0) return idx
        }
        return if (!spectatorMode) {
            mutableSeats.indexOfFirst { it.kind == MatchSeatKind.LOCAL_HUMAN }.takeIf { it >= 0 } ?: 0
        } else {
            0
        }
    }

    /** Selects [seatIndex] (`0..seats.lastIndex`) so subsequent map-preview spawn pin clicks move/swap that seat. */
    fun selectSeatIndex(seatIndex: Int): Boolean {
        if (seatIndex !in mutableSeats.indices) return false
        selectedSeatId = mutableSeats[seatIndex].seatId
        return true
    }

    /**
     * Direct map-preview spawn pin click: moves the currently selected seat
     * (human or AI; defaults to local host or seat 0) to [spawnPoint], automatically swapping on collision.
     */
    fun clickSpawnPointOnPreview(spawnPoint: Int): Boolean {
        if (seatsLocked) return false
        if (spawnPoint !in 1..availableSpawnCount || mutableSeats.isEmpty()) return false
        val targetSeatIdx = effectiveSelectedSeatIndex()
        if (targetSeatIdx !in mutableSeats.indices) return false
        val before = mutableSeats[targetSeatIdx].spawnPoint
        if (before == spawnPoint) return false
        assignSeatSpawnPoint(targetSeatIdx, spawnPoint)
        return mutableSeats[targetSeatIdx].spawnPoint == spawnPoint
    }

    /** Selects a new [MapPickerEntry] and updates `winMode` from map `winCondition` (when switching maps) while preserving custom seats & rules. */
    fun selectMapEntry(entry: MapPickerEntry) {
        val previous = selectedMap.mapDefinition.lobby
        val incoming = entry.mapDefinition.lobby
        val rosterChanged = previous.teams != incoming.teams || previous.locked != incoming.locked
        val mapChanged = rosterChanged || entry.id != selectedMap.id
        selectedMap = entry
        if (mapChanged) beginNextGame()
        if (rosterChanged || mapChanged && incoming.teams.isNotEmpty()) {
            seatsCustomized = false
            resetDefaultSeatsForMap(entry)
            if (freeSandboxMode) return
        }
        if (!freeSandboxMode && mapChanged) {
            val mapped = SkirmishWinMode.mapFromMapDefinition(entry.mapDefinition)
            winMode = mapped.mode
            winConditionFallbackNoticeKey = mapped.fallbackNoticeKey
            if (!seatsCustomized) {
                resetDefaultSeatsForMap(entry)
                return
            }
        }
        reconcileSeatSpawns()
    }

    private fun reconcileSeatSpawns() {
        val maxSpawn = availableSpawnCount
        val usedSpawns = HashSet<Int>()
        for (idx in mutableSeats.indices) {
            val cur = mutableSeats[idx]
            val validSpawn = if (cur.spawnPoint in 1..maxSpawn && usedSpawns.add(cur.spawnPoint)) {
                cur.spawnPoint
            } else {
                val fallback = (1..maxSpawn).firstOrNull { it !in usedSpawns } ?: (idx + 1).coerceAtMost(maxSpawn)
                usedSpawns.add(fallback)
                fallback
            }
            if (validSpawn != cur.spawnPoint) {
                mutableSeats[idx] = cur.copy(spawnPoint = validSpawn)
            }
        }
    }

    fun updateWinMode(mode: SkirmishWinMode) {
        if (!freeSandboxMode && winMode != mode) {
            winMode = mode
            winConditionFallbackNoticeKey = null
        }
    }

    fun restoreMoreRulesDefaults() {
        moreRules = if (freeSandboxMode) MoreMatchRules.SANDBOX_DEFAULT else MoreMatchRules.DEFAULT
    }

    /** Adds an AI seat (up to 10 seats total); returns newly added seat or null if already at 10 seats. */
    fun addAiSeat(
        difficulty: SkirmishAiDifficulty = if (freeSandboxMode) SkirmishAiDifficulty.IDLE else SkirmishAiDifficulty.NORMAL,
    ): MatchSeatConfig? {
        if (!canAddSeat) return null
        seatsCustomized = true
        val usedColors = mutableSeats.map { it.colorIndex }.toSet()
        val color = (0 until MatchSeatConfig.MAX_PALETTE_COLORS).firstOrNull { it !in usedColors }
            ?: (mutableSeats.size % MatchSeatConfig.MAX_PALETTE_COLORS)
        val maxSpawn = maxOf(selectedMap.maxPlayers, mutableSeats.size + 1).coerceIn(2, MatchSeatConfig.MAX_SEATS)
        val usedSpawns = mutableSeats.map { it.spawnPoint }.toSet()
        val spawn = (1..maxSpawn).firstOrNull { it !in usedSpawns } ?: (mutableSeats.size + 1)
        val nextAiOrd = (mutableSeats.filter { it.kind == MatchSeatKind.AI }.maxOfOrNull { it.ordinalInKind } ?: 0) + 1
        val nextTeam = if (mutableSeats.size % 2 == 0) 0 else 1
        val created = MatchSeatConfig(
            seatId = nextSeatId++,
            kind = MatchSeatKind.AI,
            colorIndex = color,
            ordinalInKind = nextAiOrd,
            aiDifficulty = difficulty,
            teamIndex = nextTeam,
            spawnPoint = spawn,
            sandboxDummyName = freeSandboxMode,
        )
        mutableSeats += created
        return created
    }

    /** Adds a non-host human seat (`玩家 N`, supporting the `踢出` action contract for `2.0` & headless verification). */
    fun addRemoteHumanSeat(customName: String? = null): MatchSeatConfig? {
        if (!canAddSeat) return null
        seatsCustomized = true
        val usedColors = mutableSeats.map { it.colorIndex }.toSet()
        val color = (0 until MatchSeatConfig.MAX_PALETTE_COLORS).firstOrNull { it !in usedColors }
            ?: (mutableSeats.size % MatchSeatConfig.MAX_PALETTE_COLORS)
        val maxSpawn = maxOf(selectedMap.maxPlayers, mutableSeats.size + 1).coerceIn(2, MatchSeatConfig.MAX_SEATS)
        val usedSpawns = mutableSeats.map { it.spawnPoint }.toSet()
        val spawn = (1..maxSpawn).firstOrNull { it !in usedSpawns } ?: (mutableSeats.size + 1)
        val humanCount = mutableSeats.count { it.kind != MatchSeatKind.AI }
        val created = MatchSeatConfig(
            seatId = nextSeatId++,
            kind = MatchSeatKind.REMOTE_HUMAN,
            colorIndex = color,
            ordinalInKind = humanCount + 1,
            customName = customName,
            teamIndex = if (mutableSeats.size % 2 == 0) 0 else 1,
            spawnPoint = spawn,
        )
        mutableSeats += created
        return created
    }

    /** Removes an AI seat or remote seat; protects local host and keeps >= 2 seats in spectator mode. */
    fun removeOrKickSeat(seatIndex: Int): Boolean {
        if (seatsLocked) return false
        if (seatIndex !in mutableSeats.indices) return false
        val target = mutableSeats[seatIndex]
        if (target.kind == MatchSeatKind.LOCAL_HUMAN) return false
        if (spectatorMode && mutableSeats.size <= 2) return false
        seatsCustomized = true
        mutableSeats.removeAt(seatIndex)
        if (selectedSeatId == target.seatId) selectedSeatId = null
        renumberAiOrdinals()
        reconcileSeatSpawns()
        return true
    }

    private fun renumberAiOrdinals() {
        var aiOrd = 1
        var remoteOrd = 2
        for (i in mutableSeats.indices) {
            val s = mutableSeats[i]
            when (s.kind) {
                MatchSeatKind.LOCAL_HUMAN -> Unit
                MatchSeatKind.AI -> {
                    if (s.ordinalInKind != aiOrd) mutableSeats[i] = s.copy(ordinalInKind = aiOrd)
                    aiOrd++
                }
                MatchSeatKind.REMOTE_HUMAN -> {
                    if (s.ordinalInKind != remoteOrd) mutableSeats[i] = s.copy(ordinalInKind = remoteOrd)
                    remoteOrd++
                }
            }
        }
    }

    /** Cycles seat [seatIndex] to the next color in the 10-color palette, swapping on collision. */
    fun cycleSeatColor(seatIndex: Int) {
        if (seatsLocked) return
        if (seatIndex !in mutableSeats.indices) return
        val nextColor = (mutableSeats[seatIndex].colorIndex + 1) % MatchSeatConfig.MAX_PALETTE_COLORS
        assignSeatColor(seatIndex, nextColor)
    }

    /** Assigns [targetColorIndex] (`0..9`) to [seatIndex], automatically swapping with any current holder. */
    fun assignSeatColor(seatIndex: Int, targetColorIndex: Int) {
        if (seatsLocked) return
        if (seatIndex !in mutableSeats.indices) return
        val normColor = Math.floorMod(targetColorIndex, MatchSeatConfig.MAX_PALETTE_COLORS)
        val current = mutableSeats[seatIndex]
        if (current.colorIndex == normColor) return
        seatsCustomized = true
        val holderIdx = mutableSeats.indexOfFirst { it.colorIndex == normColor }
        mutableSeats[seatIndex] = current.copy(colorIndex = normColor)
        if (holderIdx >= 0 && holderIdx != seatIndex) {
            mutableSeats[holderIdx] = mutableSeats[holderIdx].copy(colorIndex = current.colorIndex)
        }
    }

    /** Assigns [targetSpawnPoint] (`1..availableSpawnCount`) to [seatIndex], swapping with any current holder. */
    fun assignSeatSpawnPoint(seatIndex: Int, targetSpawnPoint: Int) {
        if (seatsLocked) return
        if (seatIndex !in mutableSeats.indices) return
        val clamped = targetSpawnPoint.coerceIn(1, availableSpawnCount)
        val current = mutableSeats[seatIndex]
        if (current.spawnPoint == clamped) return
        seatsCustomized = true
        val holderIdx = mutableSeats.indexOfFirst { it.spawnPoint == clamped }
        mutableSeats[seatIndex] = current.copy(spawnPoint = clamped)
        if (holderIdx >= 0 && holderIdx != seatIndex) {
            mutableSeats[holderIdx] = mutableSeats[holderIdx].copy(spawnPoint = current.spawnPoint)
        }
    }

    fun assignSeatTeam(seatIndex: Int, teamIndex: Int) {
        if (seatsLocked) return
        if (seatIndex !in mutableSeats.indices) return
        seatsCustomized = true
        val clamped = Math.floorMod(teamIndex, MatchSeatConfig.MAX_TEAMS)
        mutableSeats[seatIndex] = mutableSeats[seatIndex].copy(teamIndex = clamped)
    }

    fun assignSeatAiPersonality(seatIndex: Int, personality: SkirmishAiPersonality) {
        if (seatsLocked) return
        val seat = mutableSeats.getOrNull(seatIndex) ?: return
        if (seat.kind != MatchSeatKind.AI) return
        seatsCustomized = true
        mutableSeats[seatIndex] = seat.copy(aiPersonality = personality)
    }

    fun assignSeatAiDifficulty(seatIndex: Int, difficulty: SkirmishAiDifficulty) {
        if (seatsLocked) return
        if (seatIndex !in mutableSeats.indices) return
        val cur = mutableSeats[seatIndex]
        if (cur.kind == MatchSeatKind.AI) {
            seatsCustomized = true
            mutableSeats[seatIndex] = cur.copy(aiDifficulty = difficulty)
        }
    }

    /** `混战` (FFA): assigns each active seat its own distinct team (`A, B, C...`). */
    fun applyFreeForAllTeams() {
        if (seatsLocked) return
        seatsCustomized = true
        for (i in mutableSeats.indices) {
            mutableSeats[i] = mutableSeats[i].copy(teamIndex = i % MatchSeatConfig.MAX_TEAMS)
        }
    }

    /** `双队平分` (2 Teams): splits active seats evenly between Team `A` (`0`) and Team `B` (`1`). */
    fun applyTwoTeamsSplit() {
        if (seatsLocked) return
        seatsCustomized = true
        val firstHalfCount = (mutableSeats.size + 1) / 2
        for (i in mutableSeats.indices) {
            val team = if (i < firstHalfCount) 0 else 1
            mutableSeats[i] = mutableSeats[i].copy(teamIndex = team)
        }
    }

    /** Freezes current lobby state into an immutable [SkirmishLaunchConfig] snapshot. */
    private var pendingSeed = System.nanoTime()

    fun beginNextGame() {
        pendingSeed = System.nanoTime()
    }

    fun buildLaunchConfig(randomSeed: Long = pendingSeed): SkirmishLaunchConfig = SkirmishLaunchConfig(
        mapId = selectedMap.id,
        mapSlug = selectedMap.slug,
        mapDisplayName = selectedMap.localizedTitle(),
        tmxPath = selectedMap.tmxPath,
        catalogSceneId = selectedMap.catalogSceneId,
        maxSpawns = availableSpawnCount,
        winMode = if (freeSandboxMode) SkirmishWinMode.SANDBOX else winMode,
        winConditionFallbackNoticeKey = if (freeSandboxMode) null else winConditionFallbackNoticeKey,
        fogMode = fogMode,
        startingCredits = startingCredits,
        moreRules = if (seatsLocked) moreRules.copy(spawnAssignment = SkirmishSpawnAssignment.FIXED) else moreRules,
        fastBuild = fastBuild,
        isFreeSandbox = freeSandboxMode,
        seats = mutableSeats.toList(),
        randomSeed = randomSeed,
        spectatorMode = !freeSandboxMode && spectatorMode,
    )
}

internal fun MapLobby.initialSeats() = teams.mapIndexed { index, team ->
    MatchSeatConfig(
        seatId = index + 1, colorIndex = index, teamIndex = team - 1, spawnPoint = index + 1,
        kind = if (index == 0) MatchSeatKind.LOCAL_HUMAN else MatchSeatKind.AI, ordinalInKind = maxOf(1, index),
    )
}
