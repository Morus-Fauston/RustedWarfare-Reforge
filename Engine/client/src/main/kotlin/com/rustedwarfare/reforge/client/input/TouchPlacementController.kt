package com.rustedwarfare.reforge.client.input
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.round
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Snapshot of a multi-building line-placement preview along a start/end segment (`ADR-023` §7.2 / `UI-P006-003`).
 * Every item is evaluated strictly through core `previewConstruction` / `previewBlueprint` (fog & terrain safe).
 */
internal data class TouchLinePlacementPreview(
    val typeId: String,
    val isBlueprint: Boolean,
    val items: List<ConstructionPreview>,
    val validCount: Int,
    val unitPrice: Long,
    val totalEstimatedCost: Long,
) {
    val totalCount: Int get() = items.size
    val validItems: List<ConstructionPreview>
        get() = items.filter { if (isBlueprint) it.state != PlacementState.BLOCKED else it.state == PlacementState.CLEAR }
}

/** Result of lifting a single touch finger during a two-stage touch placement session. */
internal enum class TouchPlacementLiftResult {
    /** Preview updated and left staged on the battlefield awaiting confirmation. */
    STAGED,
    /** Line placement finished dragging and locked its row of ghosts on screen awaiting confirmation. */
    LINE_LOCKED,
    /** Second tap within 1.33s / 24 ref of the staged valid ghost triggers immediate confirmation. */
    REPEAT_TAP_CONFIRM,
}

/**
 * Pure, zero-GL state machine for two-stage touch placement, near-point repeat-tap confirm (`1.33s / 24 ref`),
 * and footprint-aware line placement (`ADR-023` §7 / `UI-P006-003`).
 */
internal class TouchPlacementController(
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** Active staged world position for single ghost / stamp / ground-action preview. */
    var stagedWorld: Position? = null
        private set

    /** True when the user toggled the bottom-right `连排` (Line) button (MODERN single-finger line drag or CLASSIC fallback). */
    var lineModeActive: Boolean = false
        private set

    /** True after the user commits with `+` (Continuous); makes repeat-tap confirm keep placement mode open. */
    var continuousSticky: Boolean = false
        private set

    var lineStartWorld: Position? = null
        private set
    var lineEndWorld: Position? = null
        private set
    var isDraggingLine: Boolean = false
        private set
    var lineLocked: Boolean = false
        private set

    private var activePointerId: Int = -1
    private var pressStartUi: Position? = null
    private var pressDragged: Boolean = false
    private var pendingLineStartWorld: Position? = null
    private var dualLinePointerA: Int = -1
    private var dualLinePointerB: Int = -1
    private var dualLineCommitted: Boolean = false

    private var lastTapMillis: Long = -1L
    private var lastTapUi: Position? = null
    private var lastStagedGhostWorld: Position? = null

    val hasActiveLineSegment: Boolean
        get() = lineStartWorld != null && lineEndWorld != null && (isDraggingLine || lineLocked)

    val isDualLineActive: Boolean
        get() = dualLinePointerA != -1 && dualLinePointerB != -1

    /** Resets all placement preview state when exiting placement mode or cancelling input. */
    fun reset() {
        stagedWorld = null
        lineModeActive = false
        continuousSticky = false
        lineStartWorld = null
        lineEndWorld = null
        isDraggingLine = false
        lineLocked = false
        activePointerId = -1
        pressStartUi = null
        pressDragged = false
        pendingLineStartWorld = null
        dualLinePointerA = -1
        dualLinePointerB = -1
        dualLineCommitted = false
        lastTapMillis = -1L
        lastTapUi = null
        lastStagedGhostWorld = null
    }

    /** Initializes the two-stage preview at the current viewport center on entering a touch placement mode. */
    fun enterModeAtViewportCenter(map: MapProjection?, supportsLine: Boolean) {
        reset()
        if (map != null) {
            val centerUi = map.mainBattlefieldCenterUi
            stagedWorld = map.toWorld(centerUi.x, centerUi.y)
                ?: map.clippedWorld(centerUi.x, centerUi.y)
                ?: map.camera.center
        }
        if (!supportsLine) {
            lineModeActive = false
        }
    }

    fun toggleLineMode(supportsLine: Boolean): Boolean {
        if (!supportsLine) {
            lineModeActive = false
            return false
        }
        lineModeActive = !lineModeActive
        if (!lineModeActive) {
            clearLineSegment()
        }
        return lineModeActive
    }

    fun clearLineSegment() {
        pendingLineStartWorld = null
        lineStartWorld = null
        lineEndWorld = null
        isDraggingLine = false
        lineLocked = false
        dualLinePointerA = -1
        dualLinePointerB = -1
        dualLineCommitted = false
    }

    /** Clears active line after a `+` continuous commit while keeping placement mode open for the next placement. */
    fun onContinuousCommitted() {
        continuousSticky = true
        clearLineSegment()
        lastTapMillis = -1L
        lastTapUi = null
    }

    fun setStagedWorldForTest(world: Position) {
        stagedWorld = world
        lastStagedGhostWorld = world
        lastTapMillis = clockMillis()
    }

    /** Begins a single-finger interaction during touch placement mode. */
    fun onSingleDown(
        pointerId: Int,
        ui: Position,
        map: MapProjection,
        supportsLine: Boolean,
        allowUnclampedGround: Boolean = false,
    ): Boolean {
        if (activePointerId != -1) return false
        val world = resolveWorld(ui, map, applyFingerOffset = false, allowUnclampedGround = allowUnclampedGround) ?: return false
        activePointerId = pointerId
        pressStartUi = ui
        pressDragged = false
        // Defer line start until drag threshold is crossed so a 2-finger pinch-zoom in MODERN mode
        // never clobbers an already-locked multi-building line preview on first finger touchDown.
        pendingLineStartWorld = if (supportsLine && lineModeActive) world else null
        return true
    }

    /** Tracks single-finger drag during touch placement mode (single ghost with finger offset, or line drag). */
    fun onSingleDrag(
        pointerId: Int,
        ui: Position,
        map: MapProjection,
        supportsLine: Boolean,
        allowUnclampedGround: Boolean = false,
    ): Boolean {
        if (pointerId != activePointerId) return false
        val startUi = pressStartUi ?: ui
        if (!pressDragged && hypot(ui.x - startUi.x, ui.y - startUi.y) >= DRAG_THRESHOLD_UI) {
            pressDragged = true
        }
        if (pressDragged && supportsLine && lineModeActive) {
            val world = resolveWorld(ui, map, applyFingerOffset = false, allowUnclampedGround = allowUnclampedGround) ?: return true
            if (!isDraggingLine) {
                lineStartWorld = pendingLineStartWorld ?: world
                isDraggingLine = true
                lineLocked = false
                pendingLineStartWorld = null
            }
            lineEndWorld = world
            stagedWorld = world
            return true
        }
        if (pressDragged) {
            // Single-ghost drag clears any previously locked line and lifts preview slightly above fingertip
            if (lineLocked) clearLineSegment()
            val world = resolveWorld(ui, map, applyFingerOffset = true, allowUnclampedGround = allowUnclampedGround) ?: return true
            stagedWorld = world
        }
        return true
    }

    /** Finishes a single-finger placement touch-up: locks a line, confirms via repeat-tap, or repositions preview. */
    fun onSingleUp(
        pointerId: Int,
        ui: Position,
        map: MapProjection,
        supportsLine: Boolean,
        previewCurrentlyValid: Boolean,
        allowUnclampedGround: Boolean = false,
    ): TouchPlacementLiftResult? {
        if (pointerId != activePointerId) return null
        val wasDragged = pressDragged
        activePointerId = -1
        pressStartUi = null
        pressDragged = false
        pendingLineStartWorld = null

        if (supportsLine && lineModeActive && isDraggingLine) {
            val endWorld = resolveWorld(ui, map, applyFingerOffset = false, allowUnclampedGround = allowUnclampedGround)
            if (endWorld != null) {
                lineEndWorld = endWorld
                stagedWorld = endWorld
            }
            isDraggingLine = false
            lineLocked = true
            lastTapMillis = -1L
            lastTapUi = null
            return TouchPlacementLiftResult.LINE_LOCKED
        }

        if (wasDragged) {
            val finalWorld = resolveWorld(ui, map, applyFingerOffset = true, allowUnclampedGround = allowUnclampedGround)
            if (finalWorld != null) {
                stagedWorld = finalWorld
                lastStagedGhostWorld = finalWorld
            }
            lastTapMillis = clockMillis()
            lastTapUi = ui
            return TouchPlacementLiftResult.STAGED
        }

        // Short tap without drag: check original near-point repeat-tap confirmation (1.33s / 24 ref)
        val now = clockMillis()
        val prevStaged = stagedWorld
        val withinWindow = lastTapMillis >= 0L && (now - lastTapMillis) in 0L..REPEAT_TAP_CONFIRM_WINDOW_MS
        val nearGhost = prevStaged != null &&
            hypot(ui.x - map.x(prevStaged.x), ui.y - map.y(prevStaged.y)) <= REPEAT_TAP_SLOP_REF
        val nearPrevTap = lastTapUi != null &&
            hypot(ui.x - lastTapUi!!.x, ui.y - lastTapUi!!.y) <= REPEAT_TAP_SLOP_REF

        if (previewCurrentlyValid && !lineLocked && prevStaged != null && withinWindow && (nearGhost || nearPrevTap)) {
            lastTapMillis = -1L
            lastTapUi = null
            return TouchPlacementLiftResult.REPEAT_TAP_CONFIRM
        }

        // Otherwise reposition staged ghost to tapped world point (clearing any old locked line)
        if (lineLocked) clearLineSegment()
        val tappedWorld = resolveWorld(ui, map, applyFingerOffset = false, allowUnclampedGround = allowUnclampedGround)
        if (tappedWorld != null) {
            stagedWorld = tappedWorld
            lastStagedGhostWorld = tappedWorld
        }
        lastTapMillis = now
        lastTapUi = ui
        return TouchPlacementLiftResult.STAGED
    }

    /** Begins CLASSIC dual-finger direct line placement between two active battlefield pointers. */
    fun beginClassicDualLine(
        pointerA: Int,
        uiA: Position,
        pointerB: Int,
        uiB: Position,
        map: MapProjection,
    ): Boolean {
        val wA = map.toWorld(uiA.x, uiA.y) ?: map.clippedWorld(uiA.x, uiA.y) ?: return false
        val wB = map.toWorld(uiB.x, uiB.y) ?: map.clippedWorld(uiB.x, uiB.y) ?: return false
        activePointerId = -1
        pressStartUi = null
        pressDragged = false
        pendingLineStartWorld = null
        dualLinePointerA = pointerA
        dualLinePointerB = pointerB
        dualLineCommitted = false
        lineStartWorld = wA
        lineEndWorld = wB
        stagedWorld = wB
        isDraggingLine = true
        lineLocked = false
        lastTapMillis = -1L
        lastTapUi = null
        return true
    }

    fun dragClassicDualLine(pointerId: Int, ui: Position, map: MapProjection): Boolean {
        if (!isDualLineActive || dualLineCommitted) return false
        val world = map.toWorld(ui.x, ui.y) ?: map.clippedWorld(ui.x, ui.y) ?: return true
        when (pointerId) {
            dualLinePointerA -> lineStartWorld = world
            dualLinePointerB -> {
                lineEndWorld = world
                stagedWorld = world
            }
            else -> return false
        }
        return true
    }

    fun releaseClassicDualLine(pointerId: Int, remainingCount: Int): Boolean {
        if (!isDualLineActive) return false
        if (pointerId != dualLinePointerA && pointerId != dualLinePointerB) return false
        if (!dualLineCommitted) {
            dualLineCommitted = true
            isDraggingLine = false
            lineLocked = true
        }
        if (remainingCount <= 0) {
            dualLinePointerA = -1
            dualLinePointerB = -1
            dualLineCommitted = false
        }
        return true
    }

    /**
     * Called when a second battlefield pointer enters dual pinch/pan takeover (e.g. MODERN zoom/pan during placement).
     * Drops transient single-finger press & repeat-tap confirmation window while preserving any locked line or staged ghost.
     */
    fun onDualGestureTakeover() {
        activePointerId = -1
        pressStartUi = null
        pressDragged = false
        pendingLineStartWorld = null
        lastTapMillis = -1L
        lastTapUi = null
        if (isDraggingLine) {
            isDraggingLine = false
            lineLocked = lineStartWorld != null && lineEndWorld != null
        }
    }

    fun cancelActivePointerOnly() {
        activePointerId = -1
        pressStartUi = null
        pressDragged = false
        pendingLineStartWorld = null
        dualLinePointerA = -1
        dualLinePointerB = -1
        dualLineCommitted = false
        if (isDraggingLine) {
            isDraggingLine = false
            lineLocked = lineStartWorld != null && lineEndWorld != null
        }
    }

    private fun resolveWorld(
        ui: Position,
        map: MapProjection,
        applyFingerOffset: Boolean,
        allowUnclampedGround: Boolean,
    ): Position? {
        val effY = if (applyFingerOffset) ui.y + FINGER_OFFSET_UI_Y else ui.y
        return if (allowUnclampedGround) {
            map.groundPoint(ui.x, effY) ?: map.groundPoint(ui.x, ui.y)
        } else {
            map.toWorld(ui.x, effY)
                ?: map.clippedWorld(ui.x, effY)
                ?: map.toWorld(ui.x, ui.y)
                ?: map.clippedWorld(ui.x, ui.y)
        }
    }

    /**
     * Evaluates footprint-aware dense non-overlapping line placement between [lineStartWorld] and [lineEndWorld].
     * Strictly delegates every candidate cell check to core `previewConstruction` / `previewBlueprint`.
     */
    fun computeLinePreview(
        session: SandboxSession,
        effectiveTypeId: String,
        isBlueprint: Boolean,
    ): TouchLinePlacementPreview? {
        val start = lineStartWorld ?: return null
        val end = lineEndWorld ?: return null
        if (!isDraggingLine && !lineLocked) return null
        return sampleLinePlacement(
            session = session,
            effectiveTypeId = effectiveTypeId,
            isBlueprint = isBlueprint,
            start = start,
            end = end,
        )
    }

    companion object {
        const val DRAG_THRESHOLD_UI: Double = 8.0
        const val FINGER_OFFSET_UI_Y: Double = 26.0
        const val REPEAT_TAP_CONFIRM_WINDOW_MS: Long = 1330L
        const val REPEAT_TAP_SLOP_REF: Double = 24.0
        const val MAX_LINE_ITEMS: Int = 48

        /**
         * Pure footprint-aware dense line placement sampler (`ADR-023` §7.2 / `UI-P006-003`).
         * Samples along `[start -> end]` using the building's true tile footprint dimensions as minimum
         * non-overlapping step, deduplicates snapped tile positions & overlapping cells, and validates
         * every candidate strictly via core `previewConstruction` / `previewBlueprint`.
         */
        fun sampleLinePlacement(
            session: SandboxSession,
            effectiveTypeId: String,
            isBlueprint: Boolean,
            start: Position,
            end: Position,
        ): TouchLinePlacementPreview? {
            if (!session.isOpen || !start.x.isFinite() || !start.y.isFinite() || !end.x.isFinite() || !end.y.isFinite()) {
                return null
            }
            val (twInt, thInt) = session.mapTileSizeForView
            val tw = twInt.coerceAtLeast(1).toDouble()
            val th = thInt.coerceAtLeast(1).toDouble()
            val def = session.unitDefinitionForView(effectiveTypeId)
            val fp = def?.building?.placementFootprint ?: def?.building?.footprint
            val cols = if (fp != null) (fp.right - fp.left + 1).coerceAtLeast(1) else 1
            val rows = if (fp != null) (fp.bottom - fp.top + 1).coerceAtLeast(1) else 1
            val spanW = cols * tw
            val spanH = rows * th

            val dx = end.x - start.x
            val dy = end.y - start.y
            val dist = hypot(dx, dy)

            val rawCandidates = ArrayList<Position>(16)
            rawCandidates.add(start)
            if (dist >= minOf(spanW, spanH) * 0.5) {
                val ux = dx / dist
                val uy = dy / dist
                val stepX = if (abs(ux) > 1e-6) spanW / abs(ux) else Double.POSITIVE_INFINITY
                val stepY = if (abs(uy) > 1e-6) spanH / abs(uy) else Double.POSITIVE_INFINITY
                val step = minOf(stepX, stepY).coerceAtLeast(minOf(tw, th))
                val steps = floor(dist / step).toInt().coerceIn(0, MAX_LINE_ITEMS - 1)
                for (i in 1..steps) {
                    val t = i * step
                    rawCandidates.add(Position(start.x + ux * t, start.y + uy * t))
                }
            }

            val items = ArrayList<ConstructionPreview>(rawCandidates.size)
            val seenPositions = HashSet<String>(rawCandidates.size * 2)
            val occupiedCells = HashSet<Pair<Int, Int>>(rawCandidates.size * cols * rows * 2)
            var validCount = 0

            for (i in 0 until rawCandidates.size) {
                if (items.size >= MAX_LINE_ITEMS) break
                val cand = rawCandidates[i]
                val preview = if (isBlueprint) {
                    session.previewBlueprint(effectiveTypeId, cand, checkQueuedSelfOverlap = true)
                } else {
                    session.previewConstruction(effectiveTypeId, cand, checkQueuedSelfOverlap = true)
                } ?: continue
                val posKey = "${round(preview.position.x).toLong()}:${round(preview.position.y).toLong()}"
                if (!seenPositions.add(posKey)) continue
                var overlapsLine = false
                for (ci in 0 until preview.cells.size) {
                    if (preview.cells[ci] in occupiedCells) {
                        overlapsLine = true
                        break
                    }
                }
                if (overlapsLine) continue
                occupiedCells.addAll(preview.cells)
                val isValid = if (isBlueprint) preview.state != PlacementState.BLOCKED else preview.state == PlacementState.CLEAR
                if (isValid) validCount++
                items.add(preview)
            }

            if (items.isEmpty()) return null
            val unitPrice = session.siteConstructionPrice(effectiveTypeId) ?: 0L
            return TouchLinePlacementPreview(
                typeId = effectiveTypeId,
                isBlueprint = isBlueprint,
                items = items,
                validCount = validCount,
                unitPrice = unitPrice,
                totalEstimatedCost = unitPrice * validCount,
            )
        }
    }
}
