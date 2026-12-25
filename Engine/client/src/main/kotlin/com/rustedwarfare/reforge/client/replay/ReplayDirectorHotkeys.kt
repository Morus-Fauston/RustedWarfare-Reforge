package com.rustedwarfare.reforge.client.replay

import com.badlogic.gdx.Input

/**
 * Centralized default hotkeys for cinema mode and replay camera director controls (`ENG-P041-003`).
 * FRONTIER-STUB: replaced by ENG-P041-005 (unified dual-scope persistent KeyBindings in Settings tab 8).
 */
internal object ReplayDirectorHotkeys {
    const val TOGGLE_CINEMA_MODE: Int = Input.Keys.F10
    const val ADD_DIRECTOR_KEYFRAME: Int = Input.Keys.K
    const val TOGGLE_DIRECTOR_FOLLOW: Int = Input.Keys.L
    const val PREV_DIRECTOR_KEYFRAME: Int = Input.Keys.LEFT_BRACKET
    const val NEXT_DIRECTOR_KEYFRAME: Int = Input.Keys.RIGHT_BRACKET
}
