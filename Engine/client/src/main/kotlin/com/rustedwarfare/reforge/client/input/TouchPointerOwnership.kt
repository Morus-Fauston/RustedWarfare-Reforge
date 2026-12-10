package com.rustedwarfare.reforge.client.input

import com.rustedwarfare.reforge.client.*
/**
 * Ownership categories for active touch pointers (`ADR-023` & `UI-P006-001`).
 *
 * Isolating pointer ownership by `pointerId` abolishes the legacy `pointer != 0` single-finger
 * lock so a player can hold a left-side control (joystick, zoom slider, modifier capsule) while
 * concurrently operating the battlefield, minimap, or right-rail HUD with another finger.
 */
internal enum class TouchPointerOwner {
    HUD_CONTROL,
    JOYSTICK,
    ZOOM_SLIDER,
    MODIFIER_CAPSULE,
    BATTLEFIELD_SINGLE,
    BATTLEFIELD_DUAL,
}

/** Snapshot of an active touch point currently claimed by the battlefield gesture pool. */
internal data class BattlefieldTouchPoint(
    val pointerId: Int,
    val screenX: Int,
    val screenY: Int,
    val downMillis: Long,
)

/** Outcome of attempting to register a touch-down in the battlefield pool. */
internal enum class BattlefieldClaimResult {
    /** Rejected because this pointer is already owned by another non-battlefield control. */
    REJECTED_OWNED_BY_OTHER,
    /** Ignored because 2 battlefield pointers are already active (3rd+ finger must not break dual-touch). */
    IGNORED_EXTRA_FINGER,
    /** Claimed as the sole active battlefield pointer. */
    SINGLE,
    /** Claimed as the 2nd active battlefield pointer, upgrading the battlefield pool into dual-touch mode. */
    DUAL_ENTERED,
}

/** Outcome of releasing a battlefield pointer. */
internal data class BattlefieldReleaseResult(
    val released: Boolean,
    val wasDualActive: Boolean,
    val remainingCount: Int,
)

/**
 * Deep module tracking per-pointer ownership, bounded 2-finger battlefield pool, dual-release
 * single-tap suppression window (`180ms`), and unified lifecycle/cancel cleanup (`ADR-023` / `CODE-007`).
 */
internal class TouchPointerOwnership(
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val owners = LinkedHashMap<Int, TouchPointerOwner>(6)
    private val battlefieldPointers = LinkedHashMap<Int, BattlefieldTouchPoint>(2)
    private var dualSessionActive: Boolean = false

    var suppressSingleTapUntilMs: Long = 0L
        private set

    val activePointerCount: Int
        get() = owners.size

    val activeBattlefieldCount: Int
        get() = battlefieldPointers.size

    val isDualBattlefieldActive: Boolean
        get() = dualSessionActive || battlefieldPointers.size >= 2

    fun ownerOf(pointerId: Int): TouchPointerOwner? = owners[pointerId]

    fun isOwnedBy(pointerId: Int, owner: TouchPointerOwner): Boolean = owners[pointerId] == owner

    fun hasOwner(owner: TouchPointerOwner): Boolean = owners.values.any { it == owner }

    fun activeBattlefieldPointers(): List<BattlefieldTouchPoint> = battlefieldPointers.values.toList()

    /**
     * Claims [pointerId] for a non-battlefield control (HUD widget, joystick, zoom slider, or modifier capsule).
     * Returns `false` if already claimed by a different owner.
     */
    fun claim(pointerId: Int, owner: TouchPointerOwner): Boolean {
        if (pointerId < 0) return false
        val existing = owners[pointerId]
        if (existing != null && existing != owner) return false
        owners[pointerId] = owner
        return true
    }

    /** Releases a previously claimed pointer. If it belonged to the battlefield pool, delegates to [releaseBattlefield]. */
    fun release(pointerId: Int): TouchPointerOwner? {
        val existing = owners[pointerId] ?: return null
        if (existing == TouchPointerOwner.BATTLEFIELD_SINGLE || existing == TouchPointerOwner.BATTLEFIELD_DUAL) {
            releaseBattlefield(pointerId)
            return existing
        }
        return owners.remove(pointerId)
    }

    /**
     * Claims [pointerId] for the battlefield gesture pool (bounded to at most 2 concurrent fingers).
     * Non-battlefield owners (e.g. a held joystick on pointer 0) do not count against the 2-finger battlefield cap.
     */
    fun claimBattlefield(pointerId: Int, screenX: Int, screenY: Int): BattlefieldClaimResult {
        if (pointerId < 0) return BattlefieldClaimResult.REJECTED_OWNED_BY_OTHER
        val existing = owners[pointerId]
        if (existing != null && existing != TouchPointerOwner.BATTLEFIELD_SINGLE && existing != TouchPointerOwner.BATTLEFIELD_DUAL) {
            return BattlefieldClaimResult.REJECTED_OWNED_BY_OTHER
        }
        if (pointerId !in battlefieldPointers && battlefieldPointers.size >= MAX_BATTLEFIELD_POINTERS) {
            return BattlefieldClaimResult.IGNORED_EXTRA_FINGER
        }
        val now = clockMillis()
        battlefieldPointers[pointerId] = BattlefieldTouchPoint(pointerId, screenX, screenY, now)
        if (battlefieldPointers.size >= 2) {
            dualSessionActive = true
            for (pid in battlefieldPointers.keys) {
                owners[pid] = TouchPointerOwner.BATTLEFIELD_DUAL
            }
            return BattlefieldClaimResult.DUAL_ENTERED
        }
        owners[pointerId] = TouchPointerOwner.BATTLEFIELD_SINGLE
        return BattlefieldClaimResult.SINGLE
    }

    /** Updates screen coordinates of an active battlefield pointer; returns `false` if not in the battlefield pool. */
    fun updateBattlefield(pointerId: Int, screenX: Int, screenY: Int): Boolean {
        val prev = battlefieldPointers[pointerId] ?: return false
        battlefieldPointers[pointerId] = prev.copy(screenX = screenX, screenY = screenY)
        return true
    }

    /**
     * Releases [pointerId] from the battlefield pool.
     * Whenever a dual-touch gesture drops a finger, activates the `180ms` [suppressSingleTapUntilMs] guard
     * so releasing the remaining finger does not accidentally issue a battlefield tap/move/clear command.
     */
    fun releaseBattlefield(pointerId: Int): BattlefieldReleaseResult {
        val removed = battlefieldPointers.remove(pointerId)
        val wasDual = dualSessionActive
        if (removed == null) {
            return BattlefieldReleaseResult(released = false, wasDualActive = wasDual, remainingCount = battlefieldPointers.size)
        }
        owners.remove(pointerId)
        if (wasDual) {
            suppressSingleTapUntilMs = maxOf(suppressSingleTapUntilMs, clockMillis() + DUAL_RELEASE_SUPPRESS_MS)
        }
        if (battlefieldPointers.isEmpty()) {
            dualSessionActive = false
        } else {
            for (pid in battlefieldPointers.keys) {
                owners[pid] = if (dualSessionActive) TouchPointerOwner.BATTLEFIELD_DUAL else TouchPointerOwner.BATTLEFIELD_SINGLE
            }
        }
        return BattlefieldReleaseResult(
            released = true,
            wasDualActive = wasDual,
            remainingCount = battlefieldPointers.size,
        )
    }

    /** Returns `true` while within the post-dual-touch accidental single-tap suppression window. */
    fun isSingleTapSuppressed(nowMs: Long = clockMillis()): Boolean = nowMs < suppressSingleTapUntilMs

    /** Clears all active ownership and timers (invoked on `touchCancelled`, `cancelTouchFocus`, `pause`, `resize`, hot-swap). */
    fun clearAll() {
        owners.clear()
        battlefieldPointers.clear()
        dualSessionActive = false
        suppressSingleTapUntilMs = 0L
    }

    companion object {
        const val MAX_BATTLEFIELD_POINTERS: Int = 2
        const val DUAL_RELEASE_SUPPRESS_MS: Long = 180L
    }
}
