package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.core.sim.MatchEliminationReason
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProjectileAppearance
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan
import kotlin.math.hypot
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Message origin channel; `CHAT` is structurally reserved for `2.0` multiplayer text chat
 * without altering the single-stream layout (UI Supplement §11).
 */
internal enum class MatchMessageSource {
    SYSTEM,
    CHAT,
}

internal enum class MatchFeedCategory {
    SEAT_STATUS,
    ALERT_BASE_UNDER_ATTACK,
    ALERT_UNIT_UNDER_ATTACK,
    ALERT_NUKE_DETECTED,
    MILESTONE_BUILDING_DONE,
    MILESTONE_UNIT_PRODUCED,
    MILESTONE_UPGRADE_DONE,
    MILESTONE_NUKE_READY,
    CHAT,
}

internal data class MatchFeedEntry(
    val id: Long,
    val stepIndex: Long,
    val source: MatchMessageSource,
    val senderLabel: String,
    val bodyText: String,
    val bodySpans: List<StyledTextSpan>? = null,
    val worldJump: Position? = null,
    val category: MatchFeedCategory,
    val unitTypeIdForMerge: String? = null,
    val mergeCount: Int = 1,
    val createdAtSec: Float = 0f,
    val isAlert: Boolean = false,
) {
    fun ageSecondsAt(currentElapsedSec: Float): Float =
        (currentElapsedSec - createdAtSec).coerceAtLeast(0f)

    fun coordinateLabel(tileWidth: Int = 20, tileHeight: Int = 20): String? {
        val pos = worldJump ?: return null
        val col = (pos.x / tileWidth.coerceAtLeast(1)).roundToInt()
        val row = (pos.y / tileHeight.coerceAtLeast(1)).roundToInt()
        return "[$col, $row]"
    }
}

/**
 * Pure stateful ingestor & anti-spam coalescer for the bottom-left MC-style match message stream
 * (`ENG-P018-007`, Phase VIII Spec §3.3 & UI Supplement §11).
 */
internal class MatchMessageStreamState(
    private val maxHistoryEntries: Int = MAX_HISTORY_ENTRIES,
) {
    private val entries = ArrayList<MatchFeedEntry>(maxHistoryEntries)
    private var nextId: Long = 1L
    var historyOpen: Boolean = false
        private set
    var historyScrollOffset: Int = 0
        private set

    private var lastSampleId: String? = null
    private val knownSeatStatuses = HashMap<String, MatchPlayerStatus>()
    private val knownCompletedOwnBuildings = HashSet<String>()
    private val seenNuclearProjectileTokens = HashSet<String>()
    private val ownLauncherStockpiles = HashMap<String, Int>()
    private var initializedFromFirstFrame = false

    private var totalElapsedSec: Float = 0f
    private var lastAlertJumpAtSec: Float = -100f
    private var lastAlertJumpIndex: Int = -1
    private var lastAlertJumpRevision: Long = -1L
    var entriesRevision: Long = 0L
        private set

    val elapsedSeconds: Float get() = totalElapsedSec
    val allEntries: List<MatchFeedEntry> get() = entries

    fun clear() {
        entries.clear()
        historyOpen = false
        historyScrollOffset = 0
        lastSampleId = null
        knownSeatStatuses.clear()
        knownCompletedOwnBuildings.clear()
        seenNuclearProjectileTokens.clear()
        ownLauncherStockpiles.clear()
        initializedFromFirstFrame = false
        totalElapsedSec = 0f
        lastAlertJumpAtSec = -100f
        lastAlertJumpIndex = -1
        lastAlertJumpRevision = -1L
        entriesRevision++
    }

    fun openHistory() {
        historyOpen = true
        historyScrollOffset = 0
    }

    fun closeHistory(): Boolean {
        if (!historyOpen) return false
        historyOpen = false
        historyScrollOffset = 0
        return true
    }

    fun scrollHistory(deltaLines: Int) {
        if (!historyOpen) return
        val maxOffset = (entries.size - HISTORY_VISIBLE_ROWS).coerceAtLeast(0)
        historyScrollOffset = (historyScrollOffset + deltaLines).coerceIn(0, maxOffset)
    }

    fun update(deltaSeconds: Float) {
        val dt = deltaSeconds.takeIf { it.isFinite() && it > 0f } ?: return
        totalElapsedSec += dt
    }

    /**
     * Resolves the world jump target for desktop `Backspace` quick-jump (`D-127 §3.5`).
     * Repeated presses within [ALERT_JUMP_CYCLE_WINDOW_SEC] cycle reverse-chronologically through
     * recent alerts carrying world coordinates; new alerts or window expiry reset to the newest.
     */
    fun nextAlertJumpPosition(nowElapsedSec: Float = totalElapsedSec): Position? {
        val candidates = ArrayList<Position>(ALERT_JUMP_MAX_CYCLE)
        // Prefer alert entries with world coordinates; fall back to any coordinate-bearing system entry.
        for (i in entries.indices.reversed()) {
            val e = entries[i]
            val pos = e.worldJump ?: continue
            if (e.isAlert) {
                candidates.add(pos)
                if (candidates.size >= ALERT_JUMP_MAX_CYCLE) break
            }
        }
        if (candidates.isEmpty()) {
            for (i in entries.indices.reversed()) {
                val pos = entries[i].worldJump ?: continue
                candidates.add(pos)
                if (candidates.size >= ALERT_JUMP_MAX_CYCLE) break
            }
        }
        if (candidates.isEmpty()) return null
        val withinWindow = lastAlertJumpRevision == entriesRevision &&
            (nowElapsedSec - lastAlertJumpAtSec) in 0f..ALERT_JUMP_CYCLE_WINDOW_SEC
        val nextIdx = if (withinWindow) (lastAlertJumpIndex + 1) % candidates.size else 0
        lastAlertJumpAtSec = nowElapsedSec
        lastAlertJumpIndex = nextIdx
        lastAlertJumpRevision = entriesRevision
        return candidates[nextIdx]
    }

    fun visibleLayoutSignature(): Long {
        val modeBits = if (historyOpen) {
            0x8000L or (historyScrollOffset.coerceAtLeast(0).toLong() and 0x7FFFL)
        } else {
            val now = totalElapsedSec
            var count = 0
            for (i in entries.indices.reversed()) {
                if (entries[i].ageSecondsAt(now) < LIVE_TOTAL_DURATION_SEC) {
                    count++
                    if (count >= LIVE_MAX_ROWS) break
                }
            }
            count.toLong() and 0x7FFFL
        }
        return (entriesRevision shl 16) xor modeBits
    }

    fun visibleEntries(): List<MatchFeedEntry> {
        if (entries.isEmpty()) return emptyList()
        if (historyOpen) {
            val maxOffset = (entries.size - HISTORY_VISIBLE_ROWS).coerceAtLeast(0)
            val clamped = historyScrollOffset.coerceIn(0, maxOffset)
            val endExclusive = (entries.size - clamped).coerceIn(0, entries.size)
            val startInclusive = (endExclusive - HISTORY_VISIBLE_ROWS).coerceAtLeast(0)
            return entries.subList(startInclusive, endExclusive).toList()
        }
        val now = totalElapsedSec
        var count = 0
        for (i in entries.indices.reversed()) {
            if (entries[i].ageSecondsAt(now) < LIVE_TOTAL_DURATION_SEC) {
                count++
                if (count >= LIVE_MAX_ROWS) break
            }
        }
        if (count == 0) return emptyList()
        val picked = arrayOfNulls<MatchFeedEntry>(count)
        var writeIdx = count - 1
        for (i in entries.indices.reversed()) {
            val e = entries[i]
            if (e.ageSecondsAt(now) < LIVE_TOTAL_DURATION_SEC) {
                picked[writeIdx--] = e
                if (writeIdx < 0) break
            }
        }
        @Suppress("UNCHECKED_CAST")
        return (picked as Array<MatchFeedEntry>).asList()
    }

    fun pushEntry(
        stepIndex: Long,
        bodyText: String,
        category: MatchFeedCategory,
        worldJump: Position? = null,
        isAlert: Boolean = false,
        source: MatchMessageSource = MatchMessageSource.SYSTEM,
        senderLabel: String = UiStrings.get("feed.tag.system"),
        unitTypeIdForMerge: String? = null,
        unitBaseTitle: String? = null,
        language: UiLanguage = UiStrings.currentLanguage,
        mergeTileWidth: Int = 20,
        bodySpans: List<StyledTextSpan>? = null,
    ): MatchFeedEntry {
        // 6.0s same-zone (~6 tiles) under-attack alert cooldown coalescing (refreshes timestamp & count)
        val isUnderAttack = category == MatchFeedCategory.ALERT_BASE_UNDER_ATTACK ||
            category == MatchFeedCategory.ALERT_UNIT_UNDER_ATTACK
        if (isUnderAttack && worldJump != null) {
            val mergeRadiusWorld = DAMAGE_ALERT_RADIUS_TILES * mergeTileWidth.coerceAtLeast(1).toDouble()
            val existingIdx = entries.indexOfLast { prev ->
                val prevPos = prev.worldJump
                prev.category == category &&
                    prevPos != null &&
                    prev.ageSecondsAt(totalElapsedSec) <= DAMAGE_ALERT_COOLDOWN_SEC &&
                    hypot(prevPos.x - worldJump.x, prevPos.y - worldJump.y) <= mergeRadiusWorld
            }
            if (existingIdx >= 0) {
                val prev = entries[existingIdx]
                val nextCount = prev.mergeCount + 1
                val baseBody = prev.bodyText.substringBefore(" ×")
                val updated = prev.copy(
                    stepIndex = stepIndex,
                    bodyText = "$baseBody ×$nextCount",
                    worldJump = worldJump,
                    mergeCount = nextCount,
                    createdAtSec = totalElapsedSec,
                )
                entries.removeAt(existingIdx)
                entries.add(updated)
                entriesRevision++
                return updated
            }
        }

        // 3.0s same-type unit production coalescing (e.g. "轻型坦克 ×3 生产完成")
        if (category == MatchFeedCategory.MILESTONE_UNIT_PRODUCED && unitTypeIdForMerge != null && unitBaseTitle != null) {
            val existingIdx = entries.indexOfLast {
                it.category == MatchFeedCategory.MILESTONE_UNIT_PRODUCED &&
                    it.unitTypeIdForMerge == unitTypeIdForMerge &&
                    it.ageSecondsAt(totalElapsedSec) <= PRODUCTION_MERGE_WINDOW_SEC
            }
            if (existingIdx >= 0) {
                val prev = entries[existingIdx]
                val nextCount = prev.mergeCount + 1
                val mergedBody = UiStrings.format(
                    "feed.unitProducedMulti",
                    "NAME" to unitBaseTitle,
                    "N" to nextCount,
                    language = language,
                )
                val updated = prev.copy(
                    stepIndex = stepIndex,
                    bodyText = mergedBody,
                    worldJump = worldJump ?: prev.worldJump,
                    mergeCount = nextCount,
                    createdAtSec = totalElapsedSec,
                )
                entries.removeAt(existingIdx)
                entries.add(updated)
                entriesRevision++
                return updated
            }
        }

        val entry = MatchFeedEntry(
            id = nextId++,
            stepIndex = stepIndex,
            source = source,
            senderLabel = senderLabel,
            bodyText = bodyText,
            bodySpans = bodySpans,
            worldJump = worldJump,
            category = category,
            unitTypeIdForMerge = unitTypeIdForMerge,
            mergeCount = 1,
            createdAtSec = totalElapsedSec,
            isAlert = isAlert,
        )
        entries.add(entry)
        while (entries.size > maxHistoryEntries) {
            entries.removeAt(0)
        }
        entriesRevision++
        return entry
    }

    /**
     * Ingests authorized [PlayerObservation] deltas into the feed and triggers local `#29` / `#30` audio cues.
     * Strictly uses ONLY [session.observation] — zero authoritative world/fog leaks (`ADR-015`).
     */
    internal fun ingestSessionObservation(
        session: SandboxSession,
        viewportWorldBounds: Rectangle?,
        audioRouter: ClientUiAudioRouter?,
        language: UiLanguage = UiStrings.currentLanguage,
    ) {
        val obs = session.observation
        if (obs.sampleId == lastSampleId) return
        lastSampleId = obs.sampleId
        val sysTag = UiStrings.get("feed.tag.system", language)
        val isSpectator = session.isAllAiSpectator

        if (!initializedFromFirstFrame) {
            initializedFromFirstFrame = true
            obs.matchOutcome?.playerStats?.forEach { st ->
                knownSeatStatuses[st.playerId] = st.status
            }
            if (!isSpectator) {
                for (u in obs.units) {
                    if (u.alive && u.ownerPlayerId == obs.playerId) {
                        if (session.isBuilding(u.typeId) && u.constructionProgress >= 1f) {
                            knownCompletedOwnBuildings.add(u.unitId)
                        }
                        val cap = session.stockpileCapacity(u.typeId)
                        if (cap == 4 && u.unitActions?.stockpile != null) {
                            ownLauncherStockpiles[u.unitId] = u.unitActions?.stockpile ?: 0
                        }
                    }
                }
            }
            for (proj in obs.projectiles) {
                if (proj.appearance == ProjectileAppearance.NUCLEAR) {
                    seenNuclearProjectileTokens.add(proj.token)
                }
            }
            return
        }

        // 1. Seat elimination / surrender transitions (neutral public announcements in all-AI spectator)
        obs.matchOutcome?.playerStats?.forEach { st ->
            val prev = knownSeatStatuses.put(st.playerId, st.status)
            if (prev != MatchPlayerStatus.ELIMINATED && st.status == MatchPlayerStatus.ELIMINATED) {
                val pName = session.playerDisplayName(st.playerId, language)
                val key = if (st.eliminationReason == MatchEliminationReason.SURRENDERED) {
                    "feed.seatSurrendered"
                } else {
                    "feed.seatEliminated"
                }
                val isSelfElimination = !isSpectator && st.playerId == session.localPlayerId
                pushEntry(
                    stepIndex = obs.stepIndex,
                    bodyText = UiStrings.format(key, "PLAYER" to pName, language = language),
                    category = MatchFeedCategory.SEAT_STATUS,
                    isAlert = isSelfElimination,
                    senderLabel = sysTag,
                    language = language,
                )
                audioRouter?.play(
                    if (isSelfElimination) ClientUiSoundCue.ALERT_WARNING else ClientUiSoundCue.UI_MESSAGE,
                )
            }
        }

        val unitsById = session.frame.unitsById

        // 2. Visible nuclear launch detection (strictly from authorized obs.projectileEvents / obs.projectiles;
        //    all-AI spectator announces launches from every team without ignoring team A / p1)
        for (pe in obs.projectileEvents) {
            if (pe.appearance == ProjectileAppearance.NUCLEAR && pe.kind == "born" && seenNuclearProjectileTokens.add(pe.token)) {
                val sourceUnit = pe.sourceUnitId?.let { sid -> unitsById[sid] }
                val isFriendlyLaunch = !isSpectator && sourceUnit != null && session.isAlliedPlayer(sourceUnit.ownerPlayerId)
                if (!isFriendlyLaunch) {
                    pushEntry(
                        stepIndex = obs.stepIndex,
                        bodyText = UiStrings.get("feed.nukeDetected", language),
                        category = MatchFeedCategory.ALERT_NUKE_DETECTED,
                        worldJump = pe.position,
                        isAlert = true,
                        senderLabel = sysTag,
                        language = language,
                    )
                    audioRouter?.play(ClientUiSoundCue.ALERT_WARNING)
                }
            }
        }
        for (proj in obs.projectiles) {
            if (proj.appearance == ProjectileAppearance.NUCLEAR && seenNuclearProjectileTokens.add(proj.token)) {
                pushEntry(
                    stepIndex = obs.stepIndex,
                    bodyText = UiStrings.get("feed.nukeDetected", language),
                    category = MatchFeedCategory.ALERT_NUKE_DETECTED,
                    worldJump = proj.position,
                    isAlert = true,
                    senderLabel = sysTag,
                    language = language,
                )
                audioRouter?.play(ClientUiSoundCue.ALERT_WARNING)
            }
        }

        // Pure all-AI spectator only broadcasts neutral public match events (seat elimination, nuclear launches),
        // never attributing any AI seat's personal building/unit/under-attack notices to the spectator (`ENG-P025-005`).
        if (isSpectator) return

        // 3. Own building completion & own nuclear warhead ready
        for (u in obs.units) {
            if (!u.alive || u.ownerPlayerId != obs.playerId) continue
            if (session.isBuilding(u.typeId) && u.constructionProgress >= 1f && knownCompletedOwnBuildings.add(u.unitId)) {
                val title = session.localizedUnitTitle(u.typeId, language)
                pushEntry(
                    stepIndex = obs.stepIndex,
                    bodyText = UiStrings.format("feed.buildingDone", "NAME" to title, language = language),
                    category = MatchFeedCategory.MILESTONE_BUILDING_DONE,
                    worldJump = u.position,
                    senderLabel = sysTag,
                    language = language,
                )
                audioRouter?.play(ClientUiSoundCue.UI_MESSAGE)
            }
            val cap = session.stockpileCapacity(u.typeId)
            val curStock = u.unitActions?.stockpile
            if (cap == 4 && curStock != null) {
                val prevStock = ownLauncherStockpiles.put(u.unitId, curStock) ?: 0
                if (curStock > prevStock) {
                    pushEntry(
                        stepIndex = obs.stepIndex,
                        bodyText = UiStrings.get("feed.nukeReady", language),
                        category = MatchFeedCategory.MILESTONE_NUKE_READY,
                        worldJump = u.position,
                        senderLabel = sysTag,
                        language = language,
                    )
                    audioRouter?.play(ClientUiSoundCue.UI_MESSAGE)
                }
            }
        }

        // 4. Combat alerts & production/upgrade events
        for (event in obs.events) {
            when (event.kind) {
                "unit-damaged", "shield-damaged" -> {
                    val victim = event.unitId?.let { unitsById[it] }?.takeIf { it.ownerPlayerId == obs.playerId } ?: continue
                    val isBuilding = session.isBuilding(victim.typeId)
                    if (!isBuilding && viewportWorldBounds != null &&
                        viewportWorldBounds.contains(victim.position.x.toFloat(), victim.position.y.toFloat())
                    ) {
                        // In-viewport mobile skirmish already visible to player -> avoid noisy alert spam
                        continue
                    }
                    val alertCategory = if (isBuilding) MatchFeedCategory.ALERT_BASE_UNDER_ATTACK else MatchFeedCategory.ALERT_UNIT_UNDER_ATTACK
                    val key = if (isBuilding) "feed.baseAttacked" else "feed.unitAttacked"
                    val pushed = pushEntry(
                        stepIndex = obs.stepIndex,
                        bodyText = UiStrings.get(key, language),
                        category = alertCategory,
                        worldJump = victim.position,
                        isAlert = true,
                        senderLabel = sysTag,
                        language = language,
                        mergeTileWidth = obs.tileWidth,
                    )
                    if (pushed.mergeCount == 1) {
                        audioRouter?.play(ClientUiSoundCue.ALERT_WARNING)
                    }
                }
                "unit-produced" -> {
                    val produced = event.unitId?.let { unitsById[it] }?.takeIf { it.ownerPlayerId == obs.playerId } ?: continue
                    val title = session.localizedUnitTitle(produced.typeId, language)
                    if (session.isBuilding(produced.typeId)) {
                        if (knownCompletedOwnBuildings.add(produced.unitId)) {
                            pushEntry(
                                stepIndex = obs.stepIndex,
                                bodyText = UiStrings.format("feed.buildingDone", "NAME" to title, language = language),
                                category = MatchFeedCategory.MILESTONE_BUILDING_DONE,
                                worldJump = produced.position,
                                senderLabel = sysTag,
                                language = language,
                            )
                            audioRouter?.play(ClientUiSoundCue.UI_MESSAGE)
                        }
                    } else {
                        pushEntry(
                            stepIndex = obs.stepIndex,
                            bodyText = UiStrings.format("feed.unitProduced", "NAME" to title, language = language),
                            category = MatchFeedCategory.MILESTONE_UNIT_PRODUCED,
                            worldJump = produced.position,
                            senderLabel = sysTag,
                            unitTypeIdForMerge = produced.typeId,
                            unitBaseTitle = title,
                            language = language,
                        )
                    }
                }
                "upgrade-completed" -> {
                    val upgraded = event.unitId?.let { unitsById[it] }?.takeIf { it.ownerPlayerId == obs.playerId } ?: continue
                    val title = session.localizedUnitTitle(upgraded.typeId, language)
                    pushEntry(
                        stepIndex = obs.stepIndex,
                        bodyText = UiStrings.format("feed.upgradeDone", "NAME" to title, language = language),
                        category = MatchFeedCategory.MILESTONE_UPGRADE_DONE,
                        worldJump = upgraded.position,
                        senderLabel = sysTag,
                        language = language,
                    )
                    audioRouter?.play(ClientUiSoundCue.UI_MESSAGE)
                }
            }
        }
    }

    companion object {
        const val MAX_HISTORY_ENTRIES: Int = 40
        const val LIVE_MAX_ROWS: Int = 6
        const val HISTORY_VISIBLE_ROWS: Int = 10
        const val LIVE_HOLD_SEC: Float = 4.5f
        const val LIVE_FADE_SEC: Float = 1.5f
        const val LIVE_TOTAL_DURATION_SEC: Float = LIVE_HOLD_SEC + LIVE_FADE_SEC
        const val PRODUCTION_MERGE_WINDOW_SEC: Float = 3.0f
        const val DAMAGE_ALERT_COOLDOWN_SEC: Float = 6.0f
        const val DAMAGE_ALERT_RADIUS_TILES: Double = 6.0
        const val DAMAGE_ALERT_RADIUS_WORLD: Double = DAMAGE_ALERT_RADIUS_TILES * 20.0
        const val ALERT_JUMP_CYCLE_WINDOW_SEC: Float = 3.5f
        const val ALERT_JUMP_MAX_CYCLE: Int = 6

        fun alphaForAge(ageSeconds: Float, historyOpen: Boolean): Float {
            if (historyOpen) return 1f
            if (ageSeconds <= LIVE_HOLD_SEC) return 1f
            if (ageSeconds >= LIVE_TOTAL_DURATION_SEC) return 0f
            return ((LIVE_TOTAL_DURATION_SEC - ageSeconds) / LIVE_FADE_SEC).coerceIn(0f, 1f)
        }
    }
}

