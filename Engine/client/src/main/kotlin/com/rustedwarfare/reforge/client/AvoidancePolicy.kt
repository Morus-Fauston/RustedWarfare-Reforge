package com.rustedwarfare.reforge.client

/** Applied between steps. Downshift immediately and resist oscillation around MODERATE. */
internal class AvoidancePolicy(private val mobile: Boolean, private val cores: Int) {
    private var hot = false
    private var coolSince: Long? = null

    fun threads(tablet: Boolean, thermal: Int?, now: Long): Int {
        if (!mobile) return 1
        if (thermal != null && thermal >= 2) {
            hot = true
            coolSince = null
        }
        if (hot) {
            if (thermal == null || thermal >= 2) return 2
            val start = coolSince ?: now.also { coolSince = it }
            if (now - start < 5_000_000_000L) return 2
            hot = false
        }
        return when {
            cores >= 8 && tablet -> 4
            cores >= 6 -> 3
            else -> 2
        }
    }
}
