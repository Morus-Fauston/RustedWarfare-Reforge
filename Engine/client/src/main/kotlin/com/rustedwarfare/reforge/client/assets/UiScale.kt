package com.rustedwarfare.reforge.client.assets
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import com.rustedwarfare.reforge.client.*

/**
 * Physical screen form factor orthogonal to `effectiveTouchControls` (`ADR-023` §6 / `UI-P006-008`):
 * - [DESKTOP]: PC client or Android with external mouse/keyboard (`effectiveTouchControls == false`).
 * - [PHONE]: Android touch device with `smallestScreenWidthDp < 600`.
 * - [TABLET]: Android touch device with `smallestScreenWidthDp >= 600` (11-inch baseline, PC standard right rail + 110% scale).
 */
enum class DeviceFormFactor {
    DESKTOP,
    PHONE,
    TABLET,
}

/**
 * Raw physical pixel display cutouts (`API 28+`) and rounded-corner radii (`API 31+`) collected from Android `WindowInsets`.
 */
data class RawDisplayInsetsPx(
    val cutoutLeftPx: Int = 0,
    val cutoutRightPx: Int = 0,
    val cutoutTopPx: Int = 0,
    val cutoutBottomPx: Int = 0,
    val cornerTopLeftRadiusPx: Int = 0,
    val cornerTopRightRadiusPx: Int = 0,
    val cornerBottomLeftRadiusPx: Int = 0,
    val cornerBottomRightRadiusPx: Int = 0,
) {
    companion object {
        val ZERO: RawDisplayInsetsPx = RawDisplayInsetsPx()
    }
}

/**
 * Logical Stage reference-unit safe-area margins (`ADR-023` §6 / `UI-P006-008`).
 * Battlefield & backdrops stay 100% edge-to-edge; when opt-in safe-area avoidance is enabled,
 * in-game HUD edge controls inset cleanly inside these bounds.
 */
internal data class DisplaySafeInsets(
    val left: Float = 0f,
    val right: Float = 0f,
    val top: Float = 0f,
    val bottom: Float = 0f,
) {
    val isZero: Boolean get() = left <= 0f && right <= 0f && top <= 0f && bottom <= 0f

    companion object {
        val ZERO: DisplaySafeInsets = DisplaySafeInsets()

        /** Shell pages have interactive controls on both edges, unlike the in-match sidebar. */
        fun fromShellPixels(raw: RawDisplayInsetsPx, scale: Float): DisplaySafeInsets {
            if (scale <= 0f || !scale.isFinite()) return ZERO
            return DisplaySafeInsets(
                left = maxOf(0, raw.cutoutLeftPx, raw.cornerTopLeftRadiusPx, raw.cornerBottomLeftRadiusPx) / scale,
                right = maxOf(0, raw.cutoutRightPx, raw.cornerTopRightRadiusPx, raw.cornerBottomRightRadiusPx) / scale,
                top = raw.cutoutTopPx.coerceAtLeast(0) / scale,
                bottom = raw.cutoutBottomPx.coerceAtLeast(0) / scale,
            )
        }
        const val MAX_SAFE_LEFT_REF: Float = 120f
        const val MAX_SAFE_RIGHT_REF: Float = 16f
        const val MAX_SAFE_VERTICAL_REF: Float = 48f

        /**
         * Exact horizontal chord intrusion of a circular corner with physical radius [radiusPx]
         * at vertical distance [edgeMarginPx] from the top/bottom display edge:
         * `R - sqrt(max(0, R^2 - (R - dy)^2))`.
         */
        fun roundedCornerHorizontalClearancePx(radiusPx: Int, edgeMarginPx: Float): Float {
            if (radiusPx <= 0) return 0f
            val r = radiusPx.toDouble()
            val dy = edgeMarginPx.coerceAtLeast(0f).toDouble()
            if (dy >= r) return 0f
            val rem = r - dy
            val chord = r - sqrt((r * r - rem * rem).coerceAtLeast(0.0))
            return chord.toFloat().coerceIn(0f, r.toFloat())
        }

        /**
         * Converts physical Android `DisplayCutout` and `RoundedCorner` pixel readings into logical Stage
         * reference units using active [scale] for in-game edge controls.
         *
         * Policy (Option A / `ADR-023` §6):
         * - Pure horizontal avoidance for rounded corners (zero vertical corner padding in landscape so
         *   top/bottom height and right-sidebar top minimap stay 100% flush with zero wasted strip);
         * - Left edge clears both physical left cutouts and left rounded corners;
         * - Right edge clears ONLY physical right rounded corners (intentionally ignores `cutoutRightPx`);
         * - Top/bottom remain `0` unless an actual physical top/bottom display cutout is reported.
         */
        fun fromPhysicalPixels(
            raw: RawDisplayInsetsPx,
            scale: Float,
            edgeMarginRef: Float = UiTokens.SCREEN_MARGIN,
        ): DisplaySafeInsets {
            if (scale <= 0f || !scale.isFinite()) return ZERO
            val marginPx = edgeMarginRef.coerceAtLeast(0f) * scale
            val safeTopPx = raw.cutoutTopPx.coerceAtLeast(0).toFloat()
            val safeBottomPx = raw.cutoutBottomPx.coerceAtLeast(0).toFloat()

            val leftCornerClearPx = maxOf(
                roundedCornerHorizontalClearancePx(raw.cornerTopLeftRadiusPx, safeTopPx + marginPx),
                roundedCornerHorizontalClearancePx(raw.cornerBottomLeftRadiusPx, safeBottomPx + marginPx),
            )
            val rightCornerClearPx = maxOf(
                roundedCornerHorizontalClearancePx(raw.cornerTopRightRadiusPx, safeTopPx + marginPx),
                roundedCornerHorizontalClearancePx(raw.cornerBottomRightRadiusPx, safeBottomPx + marginPx),
            )

            val safeLeftPx = maxOf(raw.cutoutLeftPx.coerceAtLeast(0).toFloat(), leftCornerClearPx)
            // Right edge intentionally ignores raw.cutoutRightPx and subtracts the sidebar's built-in
            // horizontal inner padding (`SIDEBAR_PAD_H`) so enabling safe-area avoidance never creates
            // a wide dead grey band along the right sidebar edge.
            val netRightRef = ((rightCornerClearPx / scale) - UiTokens.SIDEBAR_PAD_H).coerceIn(0f, MAX_SAFE_RIGHT_REF)

            return DisplaySafeInsets(
                left = (safeLeftPx / scale).coerceIn(0f, MAX_SAFE_LEFT_REF),
                right = netRightRef,
                top = (safeTopPx / scale).coerceIn(0f, MAX_SAFE_VERTICAL_REF),
                bottom = (safeBottomPx / scale).coerceIn(0f, MAX_SAFE_VERTICAL_REF),
            )
        }
    }
}

/**
 * Continuous uniform UI scale calculator (HUD Spec §2.1–2.3, ADR-023 §6).
 *
 * - Reference short edge is 640 reference units (at 960x640, 1 ref unit = 1 physical pixel).
 * - Base scale from `r = min(width, height) / 640f`:
 *   - Small windows (`r <= 1`): linear `max(0.5f, r)`.
 *   - Large windows (`r > 1`): gentle nonlinear growth with minimum proportion floor
 *     `max(r^0.55, 0.50f * r)` (caps logical short edge at 1280, keeping 16:9 sidebar >= 10.2%).
 * - Desktop: `scale = sBase` (pure pixel short-edge, no desktop EDID/PPI auto-boost).
 * - Phone touch: `scale = max(sBase, 5.8mm * pxPerMm / 58)`.
 * - Tablet touch (11-inch baseline): `scale = 1.10 * max(sBase, 8.0mm * pxPerMm / 58)`.
 * - Zero non-uniform stretching; wider windows allocate all extra width to the battlefield while
 *   keeping the right HUD sidebar content fixed at `UiTokens.SIDEBAR_WIDTH` (232 ref units).
 */
internal data class UiMetrics(
    val pixelWidth: Int,
    val pixelHeight: Int,
    val scale: Float,
    val touch: Boolean,
    val pxPerMm: Float,
    val formFactor: DeviceFormFactor = if (touch) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP,
) {
    /** Total logical reference width of the viewport (`pixelWidth / scale`). */
    val logicalWidth: Float get() = if (scale > 0f) pixelWidth / scale else 960f

    /** Total logical reference height of the viewport (`pixelHeight / scale`). */
    val logicalHeight: Float get() = if (scale > 0f) pixelHeight / scale else 640f

    /** Logical width available to the battlefield outside the right sidebar. */
    val battlefieldLogicalWidth: Float get() = (logicalWidth - UiTokens.SIDEBAR_WIDTH).coerceAtLeast(1f)

    /** Converts reference units to physical pixels (Float). */
    fun px(refUnits: Float): Float = refUnits * scale

    /** Converts reference units to rounded physical pixels (at least 1px for positive values). */
    fun pxInt(refUnits: Float): Int {
        if (refUnits <= 0f) return 0
        return (refUnits * scale).roundToInt().coerceAtLeast(1)
    }

    /** Computes actual pixel size for a font at [refSize] reference units. */
    fun fontPixelSize(refSize: Int): Int = (refSize * scale).roundToInt().coerceIn(8, 128)
}

internal object UiScale {
    const val REFERENCE_SHORT_EDGE: Float = 640f
    const val MIN_SCALE_FLOOR: Float = 0.5f
    const val LARGE_WINDOW_EXPONENT: Double = 0.55
    const val MIN_LINEAR_PROPORTION_FLOOR: Float = 0.50f
    const val TOUCH_ACTION_KEY_HEIGHT_REF: Float = 58f
    const val TOUCH_MIN_KEY_MM: Float = 5.8f
    const val TABLET_MIN_KEY_MM: Float = 8.0f
    const val TABLET_SCALE_BOOST: Float = 1.10f
    /** Scale change threshold for triggering font atlas rebuild. */
    const val FONT_REBUILD_EPSILON: Float = 0.02f
    /** Debounce window (seconds) after window resize drag settles before rebuilding FreeType fonts. */
    const val FONT_REBUILD_DEBOUNCE_SECONDS: Float = 0.16f

    /**
     * Computes the continuous nonlinear base scale from pixel dimensions:
     * - `r <= 1`: linear `max(0.5, r)`
     * - `r > 1`: `max(r^0.55, 0.50 * r)`
     */
    fun computeBaseScale(widthPixels: Int, heightPixels: Int): Float {
        val safeW = widthPixels.coerceAtLeast(1)
        val safeH = heightPixels.coerceAtLeast(1)
        val ratio = min(safeW, safeH).toFloat() / REFERENCE_SHORT_EDGE
        if (ratio <= 1f) return ratio.coerceAtLeast(MIN_SCALE_FLOOR)
        val nonlinear = ratio.toDouble().pow(LARGE_WINDOW_EXPONENT).toFloat()
        val proportionFloor = MIN_LINEAR_PROPORTION_FLOOR * ratio
        return maxOf(nonlinear, proportionFloor)
    }

    /**
     * Computes continuous uniform UI scale for a given [DeviceFormFactor] and pixel density (`pxPerMm`).
     * Defensive lower clamp `0.5f` only guards degenerate sub-320px windows.
     */
    fun computeScaleFromPxPerMm(
        widthPixels: Int,
        heightPixels: Int,
        formFactor: DeviceFormFactor,
        pxPerMm: Float = 0f,
    ): Float {
        val base = computeBaseScale(widthPixels, heightPixels)
        return when (formFactor) {
            DeviceFormFactor.DESKTOP -> base.coerceAtLeast(MIN_SCALE_FLOOR)
            DeviceFormFactor.PHONE -> {
                val sTouch = if (pxPerMm > 0f) (TOUCH_MIN_KEY_MM * pxPerMm) / TOUCH_ACTION_KEY_HEIGHT_REF else 0f
                maxOf(base, sTouch).coerceAtLeast(MIN_SCALE_FLOOR)
            }
            DeviceFormFactor.TABLET -> {
                val sTabletFloor = if (pxPerMm > 0f) (TABLET_MIN_KEY_MM * pxPerMm) / TOUCH_ACTION_KEY_HEIGHT_REF else 0f
                (TABLET_SCALE_BOOST * maxOf(base, sTabletFloor)).coerceAtLeast(MIN_SCALE_FLOOR)
            }
        }
    }

    /**
     * Computes continuous uniform UI scale from window pixel dimensions and pixel density (`pxPerMm`).
     * Defensive lower clamp `0.5f` only guards degenerate sub-320px windows.
     */
    fun computeScaleFromPxPerMm(widthPixels: Int, heightPixels: Int, touch: Boolean = false, pxPerMm: Float = 0f): Float =
        computeScaleFromPxPerMm(
            widthPixels = widthPixels,
            heightPixels = heightPixels,
            formFactor = if (touch) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP,
            pxPerMm = pxPerMm,
        )

    /**
     * Computes continuous uniform UI scale from window pixel dimensions and optional touch PPI.
     *
     * @param widthPixels client pixel width
     * @param heightPixels client pixel height
     * @param touch whether touch controls are active
     * @param ppi pixels-per-inch (`Gdx.graphics.ppiY` or `density * 160`); ignored when <= 0
     */
    fun computeScale(
        widthPixels: Int,
        heightPixels: Int,
        touch: Boolean = false,
        ppi: Float = 0f,
        formFactor: DeviceFormFactor = if (touch) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP,
    ): Float {
        val pxPerMm = if (ppi > 0f) ppi / 25.4f else 0f
        return computeScaleFromPxPerMm(widthPixels, heightPixels, formFactor, pxPerMm)
    }

    /** Builds [UiMetrics] preferring `ppcY / 10` per HUD Spec §2.2, falling back to `ppiY / 25.4`, with optional user multiplier. */
    fun metricsFromDensity(
        widthPixels: Int,
        heightPixels: Int,
        touch: Boolean = false,
        ppcY: Float = 0f,
        ppiY: Float = 0f,
        userScaleMultiplier: Float = 1.0f,
        formFactor: DeviceFormFactor = if (touch) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP,
    ): UiMetrics {
        val pxPerMm = when {
            ppcY > 0f -> ppcY / 10f
            ppiY > 0f -> ppiY / 25.4f
            else -> 0f
        }
        val effectiveFactor = if (!touch) DeviceFormFactor.DESKTOP else formFactor
        val safeMultiplier = userScaleMultiplier.takeIf(Float::isFinite)?.coerceIn(UserSettings.MIN_UI_SCALE_MULTIPLIER, UserSettings.MAX_UI_SCALE_MULTIPLIER) ?: 1.0f
        val effectiveScale = (computeScaleFromPxPerMm(widthPixels, heightPixels, effectiveFactor, pxPerMm) * safeMultiplier)
            .coerceAtLeast(MIN_SCALE_FLOOR)
        return UiMetrics(
            pixelWidth = widthPixels.coerceAtLeast(1),
            pixelHeight = heightPixels.coerceAtLeast(1),
            scale = effectiveScale,
            touch = touch,
            pxPerMm = pxPerMm,
            formFactor = effectiveFactor,
        )
    }

    fun metrics(
        widthPixels: Int,
        heightPixels: Int,
        touch: Boolean = false,
        ppi: Float = 0f,
        userScaleMultiplier: Float = 1.0f,
        formFactor: DeviceFormFactor = if (touch) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP,
    ): UiMetrics =
        metricsFromDensity(widthPixels, heightPixels, touch, ppcY = 0f, ppiY = ppi, userScaleMultiplier = userScaleMultiplier, formFactor = formFactor)

    /** True when the scale delta warrants regenerating pixel-crisp FreeType glyph atlases. */
    fun needsFontRebuild(oldScale: Float, newScale: Float): Boolean =
        oldScale <= 0f || abs(newScale - oldScale) >= FONT_REBUILD_EPSILON
}

/**
 * Pure-logic debounce tracker for window-resize font regeneration so dragging window borders
 * does not regenerate FreeType textures on every resize event.
 */
internal class FontRebuildDebouncer(private val delaySeconds: Float = UiScale.FONT_REBUILD_DEBOUNCE_SECONDS) {
    private var appliedScale: Float = 0f
    private var pendingScale: Float? = null
    private var elapsed: Float = 0f

    val currentAppliedScale: Float get() = appliedScale
    val hasPendingRebuild: Boolean get() = pendingScale != null

    fun markApplied(scale: Float) {
        appliedScale = scale
        pendingScale = null
        elapsed = 0f
    }

    /** Schedules a rebuild if [newScale] differs significantly from [appliedScale]. */
    fun onScaleChanged(newScale: Float) {
        if (!UiScale.needsFontRebuild(appliedScale, newScale)) {
            pendingScale = null
            elapsed = 0f
            return
        }
        pendingScale = newScale
        elapsed = 0f
    }

    /** Advances debounce timer by [deltaSeconds]; returns target scale when ready to rebuild, else null. */
    fun pollReadyScale(deltaSeconds: Float): Float? {
        val target = pendingScale ?: return null
        elapsed += deltaSeconds.coerceAtLeast(0f)
        if (elapsed >= delaySeconds) {
            pendingScale = null
            elapsed = 0f
            appliedScale = target
            return target
        }
        return null
    }
}
