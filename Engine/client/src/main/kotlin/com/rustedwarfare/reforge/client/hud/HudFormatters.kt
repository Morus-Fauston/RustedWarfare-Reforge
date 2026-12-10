package com.rustedwarfare.reforge.client.hud

import com.rustedwarfare.reforge.client.*
/**
 * Shared zero-Locale-churn numeric and clock formatters for in-game and settlement HUD (`ENG-P023-004`).
 *
 * Eliminates per-frame `NumberFormat.getIntegerInstance(Locale.US)` and `String.format(Locale.US, "%,d", ...)`
 * allocations across `HudSidebarProjection`, `HudActionProjection`, and `MatchSettlementOverlay`.
 */
internal object HudFormatters {
    private const val MAX_PRICE_CACHE_ENTRIES = 256
    private val smallNonNegativeInts: Array<String> = Array(1000) { it.toString() }
    private val smallNonNegativePrices: Array<String> = Array(1000) { "$$it" }

    private val priceCache = object : LinkedHashMap<Long, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?): Boolean =
            size > MAX_PRICE_CACHE_ENTRIES
    }

    fun formatGroupedInt(value: Int): String {
        if (value in 0..999) return smallNonNegativeInts[value]
        return formatGroupedLong(value.toLong())
    }

    fun formatGroupedLong(value: Long): String {
        if (value in 0L..999L) return smallNonNegativeInts[value.toInt()]
        if (value == Long.MIN_VALUE) return "-9,223,372,036,854,775,808"
        val negative = value < 0L
        var remaining = if (negative) -value else value
        val buf = CharArray(27)
        var pos = buf.size
        var digitsInGroup = 0
        while (remaining > 0L) {
            if (digitsInGroup == 3) {
                buf[--pos] = ','
                digitsInGroup = 0
            }
            buf[--pos] = ('0'.code + (remaining % 10L).toInt()).toChar()
            remaining /= 10L
            digitsInGroup++
        }
        if (negative) {
            buf[--pos] = '-'
        }
        return String(buf, pos, buf.size - pos)
    }

    fun formatPrice(amount: Long): String {
        if (amount in 0L..999L) return smallNonNegativePrices[amount.toInt()]
        synchronized(priceCache) {
            priceCache[amount]?.let { return it }
        }
        val formatted = "$" + formatGroupedLong(amount)
        synchronized(priceCache) {
            priceCache[amount] = formatted
        }
        return formatted
    }

    fun formatClockMmSs(totalSeconds: Long): String {
        val clamped = totalSeconds.coerceAtLeast(0L)
        val minutes = clamped / 60L
        val seconds = (clamped % 60L).toInt()
        if (minutes < 100L) {
            val m = minutes.toInt()
            val chars = charArrayOf(
                ('0'.code + m / 10).toChar(),
                ('0'.code + m % 10).toChar(),
                ':',
                ('0'.code + seconds / 10).toChar(),
                ('0'.code + seconds % 10).toChar(),
            )
            return String(chars)
        }
        val secSuffix = if (seconds < 10) "0$seconds" else seconds.toString()
        return "$minutes:$secSuffix"
    }
}
