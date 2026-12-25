package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import com.rustedwarfare.reforge.client.*

/** UI uses y-up; the core uses y-down. Letterboxing is outside this map area. */
internal data class MapArea(val left: Double, val bottom: Double, val width: Double, val height: Double)
internal data class MapCamera(val center: Position, val zoom: Double = 1.0)

/** Invert the axis-aligned UI viewport in double precision before projecting onto the map. */
internal fun battlefieldPoint(
    screenX: Int,
    screenY: Int,
    windowHeight: Int,
    viewportLeft: Int,
    viewportBottom: Int,
    viewportWidth: Int,
    viewportHeight: Int,
    battlefieldWidth: Double,
    battlefieldHeight: Double,
): Position? {
    if (viewportWidth <= 0 || viewportHeight <= 0) return null
    return Position(
        (screenX.toDouble() - viewportLeft) * battlefieldWidth / viewportWidth,
        (windowHeight.toDouble() - screenY - viewportBottom) * battlefieldHeight / viewportHeight,
    )
}

/**
 * Battlefield world-to-UI projection (`ENG-P018-007` Camera Overscroll Fence & physical pixel-ratio zoom).
 *
 * When [fillViewport] is `true` (live battlefield projection):
 * - [overscrollFenceEnabled] is active: camera center can pan all the way to the 4 physical map edges
 *   (compensating for [sidebarRightInset] so ANY map edge tile can sit at the exact center of the
 *   main battlefield viewport `(mapArea.width - sidebarRightInset) * 0.5, mapArea.height * 0.5`);
 * - Maximum zoom is governed by physical pixel ratio (`1` world pixel `= 4.5` screen pixels) rather
 *   than a fixed `4.0` multiplier, so even `350×350` (`7000×7000`) maps zoom in to full crispness;
 * - Minimum zoom fits the entire map inside the main battlefield area with `~8%` outer fence margin.
 *
 * Legacy callers with `fillViewport = false` preserve exact `[1.0..4.0]` zoom and inner edge clamping.
 */
class MapProjection internal constructor(
    worldWidth: Double,
    worldHeight: Double,
    mapArea: MapArea = MapArea(24.0, 100.0, 600.0, 400.0),
    private val fillViewport: Boolean = false,
    overscrollFence: Boolean = false,
) {
    var worldWidth: Double = worldWidth
        private set
    var worldHeight: Double = worldHeight
        private set
    var activeMinX: Double = 0.0
        private set
    var activeMinY: Double = 0.0
        private set
    var activeMaxX: Double = worldWidth
        private set
    var activeMaxY: Double = worldHeight
        private set
    val activeWorldWidth: Double get() = (activeMaxX - activeMinX).coerceAtLeast(1.0)
    val activeWorldHeight: Double get() = (activeMaxY - activeMinY).coerceAtLeast(1.0)
    constructor(worldWidth: Double, worldHeight: Double) : this(
        worldWidth = worldWidth,
        worldHeight = worldHeight,
        mapArea = MapArea(24.0, 100.0, 600.0, 400.0),
    )

    internal var mapArea = mapArea
        private set
    internal var camera = MapCamera(Position(worldWidth / 2, worldHeight / 2))
        private set
    var overscrollFenceEnabled: Boolean = fillViewport && overscrollFence
        private set

    var sidebarRightInset: Double = 0.0
        private set
    var screenPixelsPerUiUnit: Double = 1.0
        private set

    init {
        require(listOf(worldWidth, worldHeight, mapArea.width, mapArea.height).all { it.isFinite() && it > 0 })
        require(mapArea.left.isFinite() && mapArea.bottom.isFinite())
    }

    private var fitScale = baseScale()
    private fun baseScale(): Double = if (fillViewport) max(mapArea.width / worldWidth, mapArea.height / worldHeight)
    else min(mapArea.width / worldWidth, mapArea.height / worldHeight)

    val minZoom: Double
        get() {
            if (!overscrollFenceEnabled) return 1.0
            val bfW = (mapArea.width - sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(64.0)
            val bfH = mapArea.height.coerceAtLeast(64.0)
            val minUiScale = min(bfW / activeWorldWidth, bfH / activeWorldHeight) * MIN_FIT_MARGIN_RATIO
            return (minUiScale / fitScale).coerceIn(0.02, maxZoom)
        }

    val maxZoom: Double
        get() {
            if (!overscrollFenceEnabled) return 4.0
            val pxPerUi = screenPixelsPerUiUnit.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
            val maxUiScale = MAX_SCREEN_PIXELS_PER_WORLD_PIXEL / pxPerUi
            return max(1.0, maxUiScale / fitScale)
        }

    fun updateViewportMetrics(
        width: Double,
        height: Double = mapArea.height,
        rightInset: Double = sidebarRightInset,
        pixelsPerUiUnit: Double = screenPixelsPerUiUnit,
    ) {
        if (!fillViewport || !width.isFinite() || width <= 0 || !height.isFinite() || height <= 0) return
        val cleanInset = rightInset.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val cleanPx = pixelsPerUiUnit.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        if (width == mapArea.width && height == mapArea.height &&
            cleanInset == sidebarRightInset && cleanPx == screenPixelsPerUiUnit &&
            overscrollFenceEnabled
        ) {
            return
        }
        overscrollFenceEnabled = true
        sidebarRightInset = cleanInset
        screenPixelsPerUiUnit = cleanPx
        mapArea = mapArea.copy(width = width, height = height)
        fitScale = baseScale()
        val nextZoom = camera.zoom.coerceIn(minZoom, maxZoom)
        camera = MapCamera(clamp(camera.center, nextZoom), nextZoom)
    }

    internal fun resizeBattlefield(width: Double, height: Double = mapArea.height) {
        updateViewportMetrics(width, height, sidebarRightInset, screenPixelsPerUiUnit)
    }

    /** Rebinds world dimensions and camera when switching `activeWorldId` across sub-worlds (`ENG-P039-004`). */
    internal fun reconfigureWorldBounds(
        nextWorldWidth: Double,
        nextWorldHeight: Double,
        nextCamera: MapCamera? = null,
    ) {
        require(nextWorldWidth.isFinite() && nextWorldWidth > 0.0 && nextWorldHeight.isFinite() && nextWorldHeight > 0.0)
        cancelSmoothZoom()
        worldWidth = nextWorldWidth
        worldHeight = nextWorldHeight
        activeMinX = 0.0
        activeMinY = 0.0
        activeMaxX = nextWorldWidth
        activeMaxY = nextWorldHeight
        fitScale = baseScale()
        val target = nextCamera ?: MapCamera(Position(worldWidth * 0.5, worldHeight * 0.5), 1.0)
        val z = target.zoom.coerceIn(minZoom, maxZoom)
        camera = MapCamera(clamp(target.center, z), z)
    }

    /**
     * Updates the camera's active playable AABB fence (`ENG-P039-005`).
     * Expanding bounds on `/zone unlock` preserves the exact current camera world center with
     * zero jump; shrinking bounds or initial focus gently clamps only if the camera sits outside.
     */
    internal fun updatePlayableBounds(
        minX: Double,
        minY: Double,
        maxX: Double,
        maxY: Double,
    ) {
        val loX = minX.coerceIn(0.0, worldWidth)
        val hiX = maxX.coerceIn(loX, worldWidth)
        val loY = minY.coerceIn(0.0, worldHeight)
        val hiY = maxY.coerceIn(loY, worldHeight)
        if (loX == activeMinX && loY == activeMinY && hiX == activeMaxX && hiY == activeMaxY) return
        activeMinX = loX
        activeMinY = loY
        activeMaxX = hiX
        activeMaxY = hiY
        val nextZoom = camera.zoom.coerceIn(minZoom, maxZoom)
        camera = MapCamera(clamp(camera.center, nextZoom), nextZoom)
    }

    val scale: Double get() = fitScale * camera.zoom
    val width: Double get() = worldWidth * scale
    val height: Double get() = worldHeight * scale
    val left: Double get() = mapArea.left + mapArea.width / 2 - camera.center.x * scale
    val bottom: Double get() = mapArea.bottom + mapArea.height / 2 - (worldHeight - camera.center.y) * scale

    /** UI-space center of the main visible battlefield excluding the right HUD sidebar. */
    val mainBattlefieldCenterUi: Position
        get() {
            val bfW = (mapArea.width - sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
            return Position(mapArea.left + bfW * 0.5, mapArea.bottom + mapArea.height * 0.5)
        }

    private var smoothZoomActive: Boolean = false
    private var smoothTargetZoom: Double = 1.0
    private var smoothAnchorWorld: Position = Position(worldWidth / 2, worldHeight / 2)
    private var smoothAnchorUiX: Double = mapArea.left + mapArea.width / 2
    private var smoothAnchorUiY: Double = mapArea.bottom + mapArea.height / 2
    private var smoothKeepCenter: Boolean = false

    val hasPendingSmoothZoom: Boolean get() = smoothZoomActive

    fun cancelSmoothZoom() {
        smoothZoomActive = false
        smoothTargetZoom = camera.zoom
    }

    /** Atomically sets camera center and clamped zoom for 3D scripted camera interpolation (`ENG-P040-002`). */
    fun setCamera(center: Position, zoom: Double) {
        if (!center.x.isFinite() || !center.y.isFinite() || !zoom.isFinite() || zoom <= 0.0) return
        cancelSmoothZoom()
        val clampedZoom = zoom.coerceIn(minZoom, maxZoom)
        camera = MapCamera(clamp(center, clampedZoom), clampedZoom)
    }

    /**
     * Queues a damped smooth zoom step anchored at ([uiX], [uiY]) (`ENG-P024-009`).
     * Subsequent frames converge via [stepSmoothZoom] while locking the world anchor under cursor.
     */
    fun requestSmoothZoomAt(
        uiX: Double,
        uiY: Double,
        scroll: Double,
        keepCenter: Boolean = false,
        sensitivity: Double = 1.0,
    ) {
        if (!scroll.isFinite() || !sensitivity.isFinite() || sensitivity <= 0.0) return
        val anchor = resolveZoomAnchor(uiX, uiY) ?: return
        val baseZoom = if (smoothZoomActive) smoothTargetZoom else camera.zoom
        val nextTarget = (baseZoom * 1.2.pow(-scroll * sensitivity)).coerceIn(minZoom, maxZoom)
        smoothTargetZoom = nextTarget
        smoothAnchorWorld = anchor
        smoothAnchorUiX = uiX
        smoothAnchorUiY = uiY
        smoothKeepCenter = keepCenter
        smoothZoomActive = abs(nextTarget - camera.zoom) > 1e-5
        if (!smoothZoomActive) {
            applyZoomTowardAnchor(nextTarget, anchor, uiX, uiY, keepCenter)
        }
    }

    /** Advances smooth zoom damping by [deltaSeconds]; returns `true` iff camera changed. */
    fun stepSmoothZoom(deltaSeconds: Double): Boolean {
        if (!smoothZoomActive) return false
        if (!deltaSeconds.isFinite() || deltaSeconds <= 0.0) return false
        val clampedDt = deltaSeconds.coerceIn(0.0, 0.1)
        val alpha = 1.0 - exp(-SMOOTH_ZOOM_DAMPING_RATE * clampedDt)
        val target = smoothTargetZoom.coerceIn(minZoom, maxZoom)
        val nextZoom = if (abs(target - camera.zoom) <= 1e-4 * max(1.0, target)) {
            smoothZoomActive = false
            target
        } else {
            (camera.zoom + (target - camera.zoom) * alpha).coerceIn(minZoom, maxZoom)
        }
        val prev = camera
        applyZoomTowardAnchor(nextZoom, smoothAnchorWorld, smoothAnchorUiX, smoothAnchorUiY, smoothKeepCenter)
        if (abs(nextZoom - target) <= 1e-4 * max(1.0, target)) {
            smoothZoomActive = false
        }
        return camera != prev
    }

    private fun resolveZoomAnchor(uiX: Double, uiY: Double): Position? {
        val raw = groundPoint(uiX, uiY, inclusiveEdges = true) ?: return null
        if (!overscrollFenceEnabled) {
            return Position(raw.x.coerceIn(0.0, worldWidth), raw.y.coerceIn(0.0, worldHeight))
        }
        // Prevent anchor drift when scrolling while cursor sits outside the map in overscroll fence margin
        return Position(raw.x.coerceIn(0.0, worldWidth), raw.y.coerceIn(0.0, worldHeight))
    }

    private fun applyZoomTowardAnchor(
        zoom: Double,
        anchor: Position,
        uiX: Double,
        uiY: Double,
        keepCenter: Boolean,
    ) {
        val nextScale = fitScale * zoom
        val center = if (keepCenter) camera.center else Position(
            anchor.x - (uiX - mapArea.left - mapArea.width / 2) / nextScale,
            anchor.y + (uiY - mapArea.bottom - mapArea.height / 2) / nextScale,
        )
        camera = MapCamera(clamp(center, zoom), zoom)
    }

    fun zoomAt(
        uiX: Double,
        uiY: Double,
        scroll: Double,
        keepCenter: Boolean = false,
        sensitivity: Double = 1.0,
    ) {
        if (!scroll.isFinite() || !sensitivity.isFinite() || sensitivity <= 0.0) return
        val anchor = resolveZoomAnchor(uiX, uiY) ?: return
        val zoom = (camera.zoom * 1.2.pow(-scroll * sensitivity)).coerceIn(minZoom, maxZoom)
        cancelSmoothZoom()
        applyZoomTowardAnchor(zoom, anchor, uiX, uiY, keepCenter)
    }

    /** Directly sets absolute zoom while keeping the world point under ([uiX], [uiY]) anchored (used by touch pinch). */
    fun setZoomPreservingAnchor(
        targetZoom: Double,
        uiX: Double,
        uiY: Double,
        keepCenter: Boolean = false,
    ) {
        if (!targetZoom.isFinite() || targetZoom <= 0.0) return
        val anchor = resolveZoomAnchor(uiX, uiY) ?: return
        val clamped = targetZoom.coerceIn(minZoom, maxZoom)
        cancelSmoothZoom()
        applyZoomTowardAnchor(clamped, anchor, uiX, uiY, keepCenter)
    }

    /** Queues damped smooth convergence to an absolute [targetZoom] (used by classic touch vertical zoom slider). */
    fun requestSmoothZoomAbsolute(
        targetZoom: Double,
        uiX: Double = mainBattlefieldCenterUi.x,
        uiY: Double = mainBattlefieldCenterUi.y,
        keepCenter: Boolean = true,
    ) {
        if (!targetZoom.isFinite() || targetZoom <= 0.0) return
        val anchor = resolveZoomAnchor(uiX, uiY) ?: camera.center
        val nextTarget = targetZoom.coerceIn(minZoom, maxZoom)
        smoothTargetZoom = nextTarget
        smoothAnchorWorld = anchor
        smoothAnchorUiX = uiX
        smoothAnchorUiY = uiY
        smoothKeepCenter = keepCenter
        smoothZoomActive = abs(nextTarget - camera.zoom) > 1e-5
        if (!smoothZoomActive) {
            applyZoomTowardAnchor(nextTarget, anchor, uiX, uiY, keepCenter)
        }
    }

    /** Logarithmic `[0f..1f]` slider fraction for the active zoom value (linear feel across wide zoom ranges). */
    val normalizedZoomSliderFraction: Float
        get() {
            val lo = minZoom.coerceAtLeast(1e-4)
            val hi = maxZoom.coerceAtLeast(lo + 1e-4)
            val cur = (if (smoothZoomActive) smoothTargetZoom else camera.zoom).coerceIn(lo, hi)
            val denom = kotlin.math.ln(hi / lo)
            if (!denom.isFinite() || denom <= 1e-6) return 0f
            return (kotlin.math.ln(cur / lo) / denom).toFloat().coerceIn(0f, 1f)
        }

    /** Inverse logarithmic mapping from `[0f..1f]` zoom slider fraction back to absolute zoom factor. */
    fun zoomFromSliderFraction(fraction: Float): Double {
        val lo = minZoom.coerceAtLeast(1e-4)
        val hi = maxZoom.coerceAtLeast(lo + 1e-4)
        val t = fraction.takeIf(Float::isFinite)?.coerceIn(0f, 1f)?.toDouble() ?: 0.0
        return (lo * (hi / lo).pow(t)).coerceIn(lo, hi)
    }

    private fun shiftSmoothZoomAnchor(dx: Double, dy: Double) {
        if (!smoothZoomActive || smoothKeepCenter) return
        if (dx == 0.0 && dy == 0.0) return
        // Preserve full clamped camera displacement without clipping to [0, worldWidth/Height] so
        // overscrollFence edge pans with off-center cursors never rubber-band inward on stepSmoothZoom.
        smoothAnchorWorld = Position(
            smoothAnchorWorld.x + dx,
            smoothAnchorWorld.y + dy,
        )
    }

    fun panBy(uiDx: Double, uiDy: Double) {
        if (!uiDx.isFinite() || !uiDy.isFinite()) return
        centerOn(Position(camera.center.x - uiDx / scale, camera.center.y + uiDy / scale), cancelZoom = false)
    }

    fun centerOn(position: Position, cancelZoom: Boolean = false) {
        if (!position.x.isFinite() || !position.y.isFinite()) return
        val prevCenter = camera.center
        if (cancelZoom) cancelSmoothZoom()
        val nextCenter = clamp(position, camera.zoom)
        camera = camera.copy(center = nextCenter)
        if (!cancelZoom) {
            shiftSmoothZoomAnchor(nextCenter.x - prevCenter.x, nextCenter.y - prevCenter.y)
        }
    }

    /**
     * Centers [worldPos] at the exact middle of the main visible battlefield area
     * `(mapArea.width - sidebarRightInset) * 0.5, mapArea.height * 0.5`.
     */
    fun centerBattlefieldOn(worldPos: Position, cancelZoom: Boolean = false) {
        if (!worldPos.x.isFinite() || !worldPos.y.isFinite()) return
        if (!overscrollFenceEnabled || sidebarRightInset <= 0.0) {
            centerOn(worldPos, cancelZoom = cancelZoom)
            return
        }
        val clampedX = worldPos.x.coerceIn(activeMinX, activeMaxX)
        val clampedY = worldPos.y.coerceIn(activeMinY, activeMaxY)
        centerOn(Position(clampedX + (sidebarRightInset * 0.5) / scale, clampedY), cancelZoom = cancelZoom)
    }

    internal fun restoreCamera(state: MapCamera) {
        cancelSmoothZoom()
        val z = state.zoom.coerceIn(minZoom, maxZoom)
        camera = MapCamera(clamp(state.center, z), z)
    }

    private fun clamp(position: Position, zoom: Double): Position {
        if (overscrollFenceEnabled) {
            val nextScale = (fitScale * zoom).coerceAtLeast(1e-6)
            val halfInsetWorld = (sidebarRightInset.coerceAtLeast(0.0) * 0.5) / nextScale
            return Position(
                position.x.coerceIn(activeMinX + halfInsetWorld, activeMaxX + halfInsetWorld),
                position.y.coerceIn(activeMinY, activeMaxY),
            )
        }
        val actW = activeWorldWidth
        val actH = activeWorldHeight
        val halfWidth = min(actW / 2.0, mapArea.width / (fitScale * zoom) / 2.0)
        val halfHeight = min(actH / 2.0, mapArea.height / (fitScale * zoom) / 2.0)
        return Position(
            position.x.coerceIn(activeMinX + halfWidth, activeMaxX - halfWidth),
            position.y.coerceIn(activeMinY + halfHeight, activeMaxY - halfHeight),
        )
    }

    fun toWorld(uiX: Double, uiY: Double): Position? {
        val point = groundPoint(uiX, uiY, inclusiveEdges = false) ?: return null
        return point.takeIf { it.x >= 0.0 && it.x <= worldWidth && it.y >= 0.0 && it.y <= worldHeight }
    }

    internal fun groundPoint(uiX: Double, uiY: Double, inclusiveEdges: Boolean = false): Position? {
        if (!uiX.isFinite() || !uiY.isFinite()) return null
        val outOfBounds = if (inclusiveEdges) {
            uiX < mapArea.left || uiX > mapArea.left + mapArea.width ||
                uiY < mapArea.bottom || uiY > mapArea.bottom + mapArea.height
        } else {
            uiX < mapArea.left || uiX >= mapArea.left + mapArea.width ||
                uiY <= mapArea.bottom || uiY > mapArea.bottom + mapArea.height
        }
        if (outOfBounds) return null
        val x = (uiX - left) / scale
        val y = worldHeight - (uiY - bottom) / scale
        return if (x.isFinite() && y.isFinite()) Position(x, y) else null
    }

    /** A map-owned drag may end outside its viewport; clip only that endpoint. */
    fun clippedWorld(uiX: Double, uiY: Double): Position? {
        if (!uiX.isFinite() || !uiY.isFinite()) return null
        val x = uiX.coerceIn(mapArea.left, mapArea.left + mapArea.width)
        val y = uiY.coerceIn(mapArea.bottom, mapArea.bottom + mapArea.height)
        return Position(
            ((x - left) / scale).coerceIn(0.0, worldWidth),
            (worldHeight - (y - bottom) / scale).coerceIn(0.0, worldHeight),
        )
    }

    fun x(worldX: Double): Float = (left + worldX * scale).toFloat()
    fun y(worldY: Double): Float = (bottom + (worldHeight - worldY) * scale).toFloat()

    companion object {
        const val MAX_SCREEN_PIXELS_PER_WORLD_PIXEL: Double = 4.5
        /** Fits the entire map inside the main battlefield area with ~8% outer fence margin. */
        const val MIN_FIT_MARGIN_RATIO: Double = 0.86
        /** Exponential damping rate (1/s) for smooth zoom convergence (~95% in 0.16s). */
        const val SMOOTH_ZOOM_DAMPING_RATE: Double = 18.0
    }
}
