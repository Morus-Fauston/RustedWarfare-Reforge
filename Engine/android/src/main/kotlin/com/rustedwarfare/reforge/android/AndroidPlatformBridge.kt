package com.rustedwarfare.reforge.android

import android.content.Context
import android.os.Build
import com.rustedwarfare.reforge.client.BootstrapScreen
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.view.Window
import android.view.WindowInsets
import java.lang.reflect.Proxy
import kotlin.math.abs

/** Keep newer platform types local to guarded instructions, including synthetic methods. */
@Suppress("DEPRECATION")
internal class AndroidPlatformBridge(private val sdk: Int = android.os.Build.VERSION.SDK_INT) {
    fun socName(hardware: String?, board: String?): String {
        if (sdk >= 31) {
            return chipName(Build.SOC_MANUFACTURER, Build.SOC_MODEL, hardware, board)
        }
        return chipName(null, null, hardware, board)
    }

    private var power: PowerManager? = null
    private var listener: Any? = null
    @Volatile var thermalStatus = -1
        private set

    private var hint: Any? = null
    private var target = 0L
    private var unavailable = false

    fun insets(insets: WindowInsets?): IntArray {
        if (sdk < 28 || insets == null) return IntArray(8)
        var cutL = 0
        var cutR = 0
        var cutT = 0
        var cutB = insets.systemWindowInsetBottom
        if (sdk >= 29) cutB = maxOf(cutB, insets.mandatorySystemGestureInsets.bottom)
        if (sdk >= android.os.Build.VERSION_CODES.P) {
            val cutout = insets.displayCutout
            if (cutout != null) {
                cutL = cutout.safeInsetLeft
                cutR = cutout.safeInsetRight
                cutT = cutout.safeInsetTop
                cutB = maxOf(cutB, cutout.safeInsetBottom)
            }
        }
        var cTL = 0
        var cTR = 0
        var cBL = 0
        var cBR = 0
        if (sdk >= android.os.Build.VERSION_CODES.S) {
            cTL = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
            cTR = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0
            cBL = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0
            cBR = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0
        }
        return intArrayOf(cutL, cutR, cutT, cutB, cTL, cTR, cBL, cBR)
    }

    fun applyCutout(window: Window?) {
        val win = window ?: return
        if (sdk >= android.os.Build.VERSION_CODES.P) {
            val desiredMode = if (sdk >= android.os.Build.VERSION_CODES.R) {
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            val attrs = win.attributes
            if (attrs.layoutInDisplayCutoutMode != desiredMode) {
                attrs.layoutInDisplayCutoutMode = desiredMode
                win.attributes = attrs
            }
        }
    }

    fun requestMode(window: Window?, fps: Int) {
        if (sdk < 28 || window == null) return
        runCatching {
            val display = window.windowManager.defaultDisplay
            val current = display.mode
            var best = current
            for (candidate in display.supportedModes) {
                if (candidate.physicalWidth != current.physicalWidth || candidate.physicalHeight != current.physicalHeight) continue
                if (prefer(candidate.refreshRate, best.refreshRate, fps)) best = candidate
            }
            val attrs = window.attributes
            attrs.preferredDisplayModeId = best.modeId
            window.attributes = attrs
        }
    }

    fun prefer(hz: Float, best: Float, fps: Int): Boolean {
        if (fps == 0) return hz > best
        val delta = abs(hz - fps)
        val previous = abs(best - fps)
        return delta < previous || (delta == previous && hz > best)
    }

    fun observeThermal(context: Context?) {
        if (sdk < 29 || context == null || listener != null) return
        runCatching {
            val service = context.getSystemService(PowerManager::class.java) ?: return
            power = service
            thermalStatus = service.currentThermalStatus
            // A compiled SAM adapter would implement an API 29 interface outside the bridge.
            val type = PowerManager.OnThermalStatusChangedListener::class.java
            val callback = Proxy.newProxyInstance(context.classLoader, arrayOf(type)) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "ThermalObserver"
                    "onThermalStatusChanged" -> {
                        if (proxy === listener) thermalStatus = args!![0] as Int
                        null
                    }
                    else -> null
                }
            }
            listener = callback
            service.addThermalStatusListener(callback as PowerManager.OnThermalStatusChangedListener)
        }
    }

    fun closeThermal() {
        if (sdk < 29) return
        val old = listener ?: return
        listener = null
        runCatching { power?.removeThermalStatusListener(old as PowerManager.OnThermalStatusChangedListener) }
        power = null
    }

    // Simulation stepping and drawing share the application render thread.
    @Synchronized fun beginWork(context: Context?, nanos: Long) {
        if (sdk < 31 || context == null || unavailable || target == nanos) return
        runCatching {
            if (hint == null) {
                hint = context.getSystemService(PerformanceHintManager::class.java)
                    ?.createHintSession(intArrayOf(android.os.Process.myTid()), nanos)
                unavailable = hint == null
            } else {
                (hint as PerformanceHintManager.Session).updateTargetWorkDuration(nanos)
            }
            target = nanos
        }.onFailure { closeHints(); unavailable = true }
    }

    @Synchronized fun finishWork(nanos: Long) {
        if (sdk < 31 || hint == null) return
        runCatching { (hint as PerformanceHintManager.Session).reportActualWorkDuration(nanos.coerceAtLeast(1L)) }
            .onFailure { closeHints(); unavailable = true }
    }

    @Synchronized fun closeHints() {
        if (sdk < 31) return
        runCatching { (hint as? PerformanceHintManager.Session)?.close() }
        hint = null
        target = 0L
        unavailable = false
    }
}

private fun known(text: String?) = text?.trim()?.takeUnless { it.isEmpty() || it.equals("unknown", true) }

private fun prefixed(maker: String?, model: String): String =
    if (maker == null || model.startsWith(maker, ignoreCase = true)) model else "$maker $model"

internal fun deviceName(market: String?, maker: String?, model: String?): String =
    known(market) ?: known(model)?.let { prefixed(known(maker), it) } ?: known(maker) ?: "Android"

internal fun chipName(maker: String?, model: String?, hardware: String?, board: String?): String {
    val vendor = known(maker)
    val chip = known(model)
    return if (vendor != null && chip != null) prefixed(vendor, chip)
    else known(hardware) ?: known(board) ?: "Unknown"
}

// Called once on the launch worker. Only request the factory market name.
internal fun AndroidPlatformBridge.environment(): BootstrapScreen.Environment {
    val market = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", "ro.product.marketname").start()
        try {
            if (process.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS) && process.exitValue() == 0) {
                process.inputStream.bufferedReader().use { it.readLine() }
            } else null
        } finally {
            process.destroy()
        }
    }.getOrNull()
    return BootstrapScreen.Environment(
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", deviceName(market, Build.MANUFACTURER, Build.MODEL),
        socName(Build.HARDWARE, Build.BOARD),
    )
}
