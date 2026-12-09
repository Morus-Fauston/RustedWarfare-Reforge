package com.rustedwarfare.reforge.client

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
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Message origin channel; `CHAT` is structurally reserved for `2.0` multiplayer text chat
 * without altering the single-stream layout (UI Supplement §11).
 */
enum class MatchMessageSource {
    SYSTEM,
    CHAT,
}

enum class MatchFeedCategory {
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

data class MatchFeedEntry(
    val id: Long,
    val stepIndex: Long,
    val source: MatchMessageSource,
    val senderLabel: String,
    val bodyText: String,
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
class MatchMessageStreamState(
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

/**
 * Bottom-left borderless MC-style message overlay (`ENG-P018-007` & UI Supplement §11, Demo §7).
 *
 * Floats directly over battlefield terrain with crisp dark drop-shadow text (zero background card in
 * normal play) and clickable underlined `[col, row]` coordinate links that jump the camera.
 */
internal class MatchMessageFeedOverlay(
    private val skin: Skin,
    private val state: MatchMessageStreamState,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val tileSizeProvider: () -> Pair<Int, Int>,
    private val onJumpToWorld: (Position) -> Unit,
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val touchControlsProvider: () -> Boolean = { false },
    private val touchOwnership: TouchPointerOwnership? = null,
    private val onHistoryToggled: () -> Unit = {},
) : Group() {
    private val colors: UiThemeColors get() = themeProvider.currentTheme().colors
    private val outGame: UiThemeOutGameColors get() = themeProvider.currentTheme().outGame
    private val drawPrimitives = HudDrawPrimitives()
    private val touchControls: Boolean get() = touchControlsProvider()

    private data class RenderedLinkHit(val rect: Rectangle, val entryId: Long, val worldTarget: Position)
    private val linkHits = ArrayList<RenderedLinkHit>(12)
    private var hoveredEntryId: Long? = null
    private var feedLeft: Float = 12f
    private var textLeft: Float = 12f
    private var feedBottom: Float = 12f
    private var feedMaxTopY: Float = Float.POSITIVE_INFINITY
    private var feedWidth: Float = 440f
    private var textWidth: Float = 440f
    private var language: UiLanguage = UiLanguage.ZH
    private val historyBtnRect = Rectangle()

    private val historyToggleBtn = object : Actor() {
        var pressed: Boolean = false
            private set
        private var capturedPtr: Int = -1

        fun cancelPress() {
            val ptr = capturedPtr
            capturedPtr = -1
            pressed = false
            if (ptr != -1 && touchControls) touchOwnership?.release(ptr)
        }

        init {
            touchable = Touchable.disabled
            isVisible = false
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (!touchControls || capturedPtr != -1 || button != Input.Buttons.LEFT) return false
                    if (touchOwnership != null && !touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                    capturedPtr = pointer
                    pressed = true
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPtr) return
                    val wasPressed = pressed
                    cancelPress()
                    if (!wasPressed || event.isTouchFocusCancel) return
                    if (x in 0f..width && y in 0f..height) {
                        if (state.historyOpen) state.closeHistory() else state.openHistory()
                        lastLayoutKey = null
                        onHistoryToggled()
                    }
                }
            })
        }
    }

    private var hitDragPointer: Int = -1
    private var hitPressStageX: Float = 0f
    private var hitPressStageY: Float = 0f
    private var hitLastDragY: Float = 0f
    private var hitDragAccumY: Float = 0f
    private var hitDragged: Boolean = false

    private fun cancelHitOverlayDrag() {
        val ptr = hitDragPointer
        hitDragPointer = -1
        hitDragAccumY = 0f
        hitDragged = false
        if (ptr != -1) {
            touchOwnership?.release(ptr)
        }
    }

    private val hitOverlay = Actor().apply {
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (button != Input.Buttons.LEFT) return false
                if (!touchControls && pointer != 0) return false
                val stagePtX = this@MatchMessageFeedOverlay.x + x
                val stagePtY = this@MatchMessageFeedOverlay.y + y
                val link = findLinkAtStage(stagePtX, stagePtY)
                if (!touchControls) {
                    if (link != null) {
                        onJumpToWorld(link.worldTarget)
                        return true
                    }
                    return state.historyOpen && containsHistoryPanelPoint(stagePtX, stagePtY)
                }
                val inPanel = state.historyOpen && containsHistoryPanelPoint(stagePtX, stagePtY)
                if (link == null && !inPanel) return false
                if (hitDragPointer != -1) return false
                if (touchOwnership != null && !touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                hitDragPointer = pointer
                hitPressStageX = stagePtX
                hitPressStageY = stagePtY
                hitLastDragY = stagePtY
                hitDragAccumY = 0f
                hitDragged = false
                return true
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (!touchControls || pointer != hitDragPointer) return
                val stagePtX = this@MatchMessageFeedOverlay.x + x
                val stagePtY = this@MatchMessageFeedOverlay.y + y
                if (!hitDragged && hypot((stagePtX - hitPressStageX).toDouble(), (stagePtY - hitPressStageY).toDouble()) > 8.0) {
                    hitDragged = true
                }
                if (state.historyOpen && hitDragged) {
                    val dy = stagePtY - hitLastDragY
                    hitLastDragY = stagePtY
                    hitDragAccumY += dy
                    // Dragging down reveals older entries (higher scrollOffset); dragging up moves toward newest.
                    while (hitDragAccumY <= -ROW_HEIGHT) {
                        state.scrollHistory(1)
                        hitDragAccumY += ROW_HEIGHT
                        lastLayoutKey = null
                    }
                    while (hitDragAccumY >= ROW_HEIGHT) {
                        state.scrollHistory(-1)
                        hitDragAccumY -= ROW_HEIGHT
                        lastLayoutKey = null
                    }
                } else {
                    hitLastDragY = stagePtY
                }
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (!touchControls || pointer != hitDragPointer) return
                val wasDragged = hitDragged
                cancelHitOverlayDrag()
                if (event.isTouchFocusCancel || wasDragged) return
                val stagePtX = this@MatchMessageFeedOverlay.x + x
                val stagePtY = this@MatchMessageFeedOverlay.y + y
                findLinkAtStage(stagePtX, stagePtY)?.let { link ->
                    onJumpToWorld(link.worldTarget)
                }
            }

            override fun mouseMoved(event: InputEvent, x: Float, y: Float): Boolean {
                val stagePtX = this@MatchMessageFeedOverlay.x + x
                val stagePtY = this@MatchMessageFeedOverlay.y + y
                hoveredEntryId = findLinkAtStage(stagePtX, stagePtY)?.entryId
                return false
            }

            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
                if (!state.historyOpen) return false
                val delta = if (amountY > 0f) -1 else if (amountY < 0f) 1 else 0
                if (delta != 0) state.scrollHistory(delta)
                return true
            }
        })
    }

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        addActor(hitOverlay)
        addActor(historyToggleBtn)
    }

    fun cancelActivePresses() {
        historyToggleBtn.cancelPress()
        cancelHitOverlayDrag()
    }

    fun drawnActions(): List<DrawnAction> {
        if (!isVisible || !touchControls || !historyToggleBtn.isVisible || historyToggleBtn.touchable != Touchable.enabled) {
            return emptyList()
        }
        val label = UiStrings.get(if (state.historyOpen) "touch.feedClose" else "touch.feedHistory", language)
        return listOf(DrawnAction("message-feed-history-toggle", historyToggleBtn, label, enabled = true))
    }

    internal fun historyToggleActorForTest(): Actor = historyToggleBtn

    internal val isHistoryButtonVisible: Boolean
        get() = isVisible && historyToggleBtn.isVisible && historyToggleBtn.touchable == Touchable.enabled

    internal fun willShowHistoryButton(curTouch: Boolean, overlayVisible: Boolean): Boolean =
        overlayVisible && curTouch && (state.allEntries.isNotEmpty() || state.historyOpen)

    private fun bodyFont(): BitmapFont = fontsProvider()?.body ?: fallbackFontProvider()
    private fun monoFont(): BitmapFont = fontsProvider()?.smallMono ?: fallbackFontProvider()

    private data class FeedLayoutKey(
        val stageWidth: Float,
        val stageHeight: Float,
        val leftClearanceX: Float,
        val bottomClearanceY: Float,
        val maxTopY: Float,
        val sidebarLeftX: Float,
        val visible: Boolean,
        val touchControls: Boolean,
        val hasAnyEntries: Boolean,
        val lang: UiLanguage,
        val visibleSig: Long,
    )
    private var lastLayoutKey: FeedLayoutKey? = null

    fun updateLayout(
        stageWidth: Float,
        stageHeight: Float,
        bottomClearanceY: Float,
        sidebarLeftX: Float,
        visible: Boolean,
        lang: UiLanguage = UiStrings.currentLanguage,
        leftClearanceX: Float = 12f,
        maxTopY: Float = Float.POSITIVE_INFINITY,
    ) {
        val curTouch = touchControls
        val hasEntries = state.allEntries.isNotEmpty()
        val sig = if (visible) state.visibleLayoutSignature() else 0L
        val key = FeedLayoutKey(stageWidth, stageHeight, leftClearanceX, bottomClearanceY, maxTopY, sidebarLeftX, visible, curTouch, hasEntries, lang, sig)
        if (key == lastLayoutKey) return
        lastLayoutKey = key

        language = lang
        isVisible = visible
        if (!visible) {
            cancelHitOverlayDrag()
            hitOverlay.touchable = Touchable.disabled
            historyToggleBtn.cancelPress()
            historyToggleBtn.isVisible = false
            historyToggleBtn.touchable = Touchable.disabled
            historyBtnRect.set(0f, 0f, 0f, 0f)
            linkHits.clear()
            return
        }
        if (!curTouch && hitDragPointer != -1) {
            cancelHitOverlayDrag()
        }
        setBounds(0f, 0f, stageWidth, stageHeight)
        feedLeft = if (curTouch) leftClearanceX.coerceAtLeast(UiTokens.SCREEN_MARGIN) else leftClearanceX.coerceAtLeast(12f)
        feedBottom = bottomClearanceY.coerceAtLeast(12f)
        feedMaxTopY = maxTopY
        feedWidth = 440f.coerceAtMost((sidebarLeftX - feedLeft - 12f).coerceAtLeast(180f))

        val showToggleBtn = curTouch && (hasEntries || state.historyOpen)
        if (showToggleBtn) {
            val btnW = TouchHudLeftControls.CAPSULE_WIDTH
            val btnH = TouchHudLeftControls.CAPSULE_HEIGHT
            historyBtnRect.set(feedLeft, feedBottom, btnW, btnH)
            historyToggleBtn.setBounds(historyBtnRect.x, historyBtnRect.y, historyBtnRect.width, historyBtnRect.height)
            historyToggleBtn.isVisible = true
            historyToggleBtn.touchable = Touchable.enabled
            textLeft = feedLeft + btnW + 8f
            textWidth = (feedWidth - btnW - 8f).coerceAtLeast(140f)
        } else {
            historyToggleBtn.cancelPress()
            historyToggleBtn.isVisible = false
            historyToggleBtn.touchable = Touchable.disabled
            historyBtnRect.set(0f, 0f, 0f, 0f)
            textLeft = feedLeft
            textWidth = feedWidth
        }

        rebuildLinkGeometries()

        val hasInteractive = state.historyOpen || linkHits.isNotEmpty()
        if (hasInteractive) {
            hitOverlay.setBounds(0f, 0f, stageWidth, stageHeight)
            hitOverlay.touchable = Touchable.enabled
        } else {
            hitOverlay.touchable = Touchable.disabled
        }
    }

    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
        if (!isVisible) return null
        if (historyToggleBtn.isVisible && historyToggleBtn.touchable == Touchable.enabled && historyBtnRect.contains(x, y)) {
            return historyToggleBtn
        }
        if (findLinkAtStage(x, y) != null) return hitOverlay
        if (state.historyOpen && containsHistoryPanelPoint(x, y)) return hitOverlay
        return null
    }

    val defaultScrollActor: Actor get() = hitOverlay

    fun scrollTarget(hit: Actor?): Actor? =
        if (isVisible && state.historyOpen && hit === hitOverlay) hitOverlay else null

    /** Programmatic coordinate-link click helper for deterministic unit testing. */
    fun clickCoordinateLinkForTest(stageX: Float, stageY: Float): Boolean {
        val hit = findLinkAtStage(stageX, stageY) ?: return false
        onJumpToWorld(hit.worldTarget)
        return true
    }

    fun latestLinkCenterForTest(): Pair<Float, Float>? {
        rebuildLinkGeometries()
        val last = linkHits.lastOrNull() ?: return null
        return (last.rect.x + last.rect.width * 0.5f) to (last.rect.y + last.rect.height * 0.5f)
    }

    private fun findLinkAtStage(stageX: Float, stageY: Float): RenderedLinkHit? =
        linkHits.firstOrNull { it.rect.contains(stageX, stageY) }

    private fun displayedRows(): List<MatchFeedEntry> {
        val all = state.visibleEntries()
        if (all.isEmpty() || !feedMaxTopY.isFinite()) return all
        val availH = (feedMaxTopY - feedBottom - 8f).coerceAtLeast(ROW_HEIGHT)
        val maxRows = (availH / ROW_HEIGHT).toInt().coerceAtLeast(1)
        return if (all.size <= maxRows) all else all.takeLast(maxRows)
    }

    private fun containsHistoryPanelPoint(stageX: Float, stageY: Float): Boolean {
        if (!state.historyOpen) return false
        val rows = displayedRows().size.coerceAtLeast(1)
        val totalH = rows * ROW_HEIGHT + 8f
        return stageX in textLeft..(textLeft + textWidth) && stageY in feedBottom..(feedBottom + totalH)
    }

    private fun rebuildLinkGeometries() {
        linkHits.clear()
        val visibleRows = displayedRows()
        if (visibleRows.isEmpty() && !state.historyOpen) return
        val font = bodyFont()
        val mFont = monoFont()
        val (tw, th) = tileSizeProvider()
        val nowSec = state.elapsedSeconds
        var rowY = feedBottom
        // Render oldest at top, newest at bottom (classic MC chat/feed flow)
        for (idx in visibleRows.indices.reversed()) {
            val item = visibleRows[idx]
            val alpha = MatchMessageStreamState.alphaForAge(item.ageSecondsAt(nowSec), state.historyOpen)
            if (alpha > 0.05f && item.worldJump != null) {
                val prefix = "<${item.senderLabel}> "
                val prefixW = drawPrimitives.measureWidth(font, prefix)
                val coordStr = item.coordinateLabel(tw, th).orEmpty()
                val linkW = drawPrimitives.measureWidth(mFont, coordStr)
                val maxBodyW = (textWidth - prefixW - linkW - 14f).coerceAtLeast(40f)
                val body = drawPrimitives.ellipsize(font, item.bodyText, maxBodyW)
                val bodyW = drawPrimitives.measureWidth(font, body)
                val linkX = textLeft + prefixW + bodyW + 6f
                linkHits += RenderedLinkHit(
                    rect = Rectangle(linkX - 2f, rowY, linkW + 6f, ROW_HEIGHT),
                    entryId = item.id,
                    worldTarget = item.worldJump,
                )
            }
            rowY += ROW_HEIGHT
        }
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val visibleRows = displayedRows()
        val showBtn = historyToggleBtn.isVisible && touchControls
        if (visibleRows.isEmpty() && !showBtn) return
        rebuildLinkGeometries()
        val white = skin.getRegion("white")
        val origColor = batch.packedColor
        val font = bodyFont()
        val mFont = monoFont()
        val (tw, th) = tileSizeProvider()
        val nowSec = state.elapsedSeconds

        if (showBtn) {
            val r = historyBtnRect
            val active = state.historyOpen
            val bg = when {
                active -> colors.rust
                historyToggleBtn.pressed -> colors.cell
                else -> colors.rail
            }
            val border = if (active) colors.rust else colors.line
            val fg = if (active) colors.well else colors.text
            drawPrimitives.fillRect(batch, white, r.x, r.y, r.width, r.height, bg, parentAlpha)
            drawPrimitives.strokeRect(batch, white, r.x, r.y, r.width, r.height, border, parentAlpha)
            val btnLabel = if (active) "×" else UiStrings.get("touch.feedHistory", language)
            drawPrimitives.drawTextCenter(batch, fontsProvider()?.small ?: fallbackFontProvider(), btnLabel, r.x + r.width * 0.5f, r.y + r.height * 0.5f, fg, parentAlpha)
        }

        if (state.historyOpen && visibleRows.isNotEmpty() && touchControls) {
            val totalH = visibleRows.size * ROW_HEIGHT + 8f
            drawPrimitives.fillRect(batch, white, textLeft - 4f, feedBottom - 2f, textWidth + 8f, totalH, colors.rail, parentAlpha * 0.72f)
            drawPrimitives.strokeRect(batch, white, textLeft - 4f, feedBottom - 2f, textWidth + 8f, totalH, colors.line, parentAlpha * 0.8f)
        }

        var rowY = feedBottom
        // Pure borderless shadowed lines in BOTH live pop-up and T history view (UI Supplement §10.2 & §11)
        for (idx in visibleRows.indices.reversed()) {
            val item = visibleRows[idx]
            val itemAlpha = parentAlpha * MatchMessageStreamState.alphaForAge(item.ageSecondsAt(nowSec), state.historyOpen)
            if (itemAlpha <= 0.02f) {
                rowY += ROW_HEIGHT
                continue
            }
            val cy = rowY + ROW_HEIGHT * 0.5f
            val prefix = "<${item.senderLabel}> "
            val tagColor = when {
                item.isAlert -> colors.debugLegendHard
                item.source == MatchMessageSource.CHAT -> outGame.ally
                else -> colors.disabledText
            }
            val prefixW = drawPrimitives.drawShadowedTextLeft(batch, font, prefix, textLeft, cy, tagColor, itemAlpha)

            val coordStr = item.coordinateLabel(tw, th)
            val linkW = if (coordStr != null) drawPrimitives.measureWidth(mFont, coordStr) else 0f
            val maxBodyW = (textWidth - prefixW - (if (coordStr != null) linkW + 10f else 0f)).coerceAtLeast(40f)
            val bodyDraw = drawPrimitives.ellipsize(font, item.bodyText, maxBodyW)
            val bodyColor = if (item.isAlert) colors.debugLegendHard else colors.debugText
            val bodyW = drawPrimitives.drawShadowedTextLeft(batch, font, bodyDraw, textLeft + prefixW, cy, bodyColor, itemAlpha)

            if (coordStr != null) {
                val lx = textLeft + prefixW + bodyW + 6f
                val isHovered = hoveredEntryId == item.id
                // Theme-bound engineering amber gold for coordinate hyperlinks, debugText on hover (UI Supplement §2.1)
                val linkColor = if (isHovered) colors.debugText else colors.debugLegendHard
                val drawnLinkW = drawPrimitives.drawShadowedTextLeft(batch, mFont, coordStr, lx, cy, linkColor, itemAlpha)
                // Crisp 1px underline with dark shadow
                batch.setColor(0f, 0f, 0f, 0.85f * itemAlpha)
                batch.draw(white, lx + 1f, rowY + 2f, drawnLinkW, 1f)
                batch.setColor(linkColor.r, linkColor.g, linkColor.b, itemAlpha)
                batch.draw(white, lx, rowY + 3f, drawnLinkW, 1f)
            }
            rowY += ROW_HEIGHT
        }

        batch.packedColor = origColor
    }

    companion object {
        const val ROW_HEIGHT: Float = 22f
        const val HINT_BAR_HEIGHT: Float = 26f
    }
}
