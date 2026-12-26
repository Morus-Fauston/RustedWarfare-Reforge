package com.rustedwarfare.reforge.client.input

import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import java.util.Collections

/**
 * Orthogonal hotkey scopes (`ENG-P041-005` / `ADR-031` Decision 5):
 * Actions in different scopes may freely reuse the same [KeyChord] with zero conflict warnings.
 */
internal enum class KeyBindingScope(val code: String, val labelKey: String) {
    IN_MATCH("in_match", "settings.keybindings.scope.inMatch"),
    REPLAY("replay", "settings.keybindings.scope.replay"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)
}

/**
 * Immutable keyboard chord (`keycode` + optional `Ctrl / Shift / Alt` modifiers) with zero-reflection
 * wire encoding and compact HUD keycap badge formatting.
 */
internal data class KeyChord(
    val keycode: Int,
    val ctrl: Boolean = false,
    val shift: Boolean = false,
    val alt: Boolean = false,
) {
    val isUnbound: Boolean get() = keycode == UNBOUND_KEYCODE

    /**
     * Checks whether a physical key event matches this chord.
     *
     * When [ignoreOptionalShift] or [ignoreOptionalAlt] is true AND this chord itself requires no
     * modifiers, holding `Shift` (RTS command-queue append) or `Alt` (formation escort) does not
     * suppress the command.
     */
    fun matches(
        pressedKeycode: Int,
        ctrlPressed: Boolean = false,
        shiftPressed: Boolean = false,
        altPressed: Boolean = false,
        ignoreOptionalShift: Boolean = false,
        ignoreOptionalAlt: Boolean = false,
    ): Boolean {
        if (isUnbound || pressedKeycode != keycode) return false
        if (ctrl != ctrlPressed) return false
        val shiftOk = if (!ctrl && !shift && !alt && ignoreOptionalShift) true else (shift == shiftPressed)
        val altOk = if (!ctrl && !shift && !alt && ignoreOptionalAlt) true else (alt == altPressed)
        return shiftOk && altOk
    }

    /** Compact badge text rendered on HUD action cards and Settings keycap buttons. */
    fun shortBadgeLabel(language: UiLanguage = UiStrings.currentLanguage): String {
        if (isUnbound) return UiStrings.get("settings.keybindings.unbound", language)
        val base = formatBaseKeyName(keycode)
        val sb = StringBuilder(16)
        if (ctrl) sb.append("Ctrl+")
        if (alt) sb.append("Alt+")
        if (shift) sb.append("Shift+")
        sb.append(base)
        return sb.toString()
    }

    /** Canonical lossless wire representation persisted in `settings.json`. */
    fun encodeWire(): String {
        if (isUnbound) return WIRE_UNBOUND
        val keyToken = encodeKeycodeToken(keycode) ?: return WIRE_UNBOUND
        val sb = StringBuilder(20)
        if (ctrl) sb.append("CTRL+")
        if (alt) sb.append("ALT+")
        if (shift) sb.append("SHIFT+")
        sb.append(keyToken)
        return sb.toString()
    }

    companion object {
        const val UNBOUND_KEYCODE: Int = -1
        const val WIRE_UNBOUND: String = "UNBOUND"
        val UNBOUND: KeyChord = KeyChord(UNBOUND_KEYCODE)

        val RESERVED_NON_PRIMARY_KEYS: Set<Int> = setOf(
            Input.Keys.ESCAPE,
            Input.Keys.BACK,
            Input.Keys.SHIFT_LEFT,
            Input.Keys.SHIFT_RIGHT,
            Input.Keys.CONTROL_LEFT,
            Input.Keys.CONTROL_RIGHT,
            Input.Keys.ALT_LEFT,
            Input.Keys.ALT_RIGHT,
            Input.Keys.SYM,
            Input.Keys.UNKNOWN,
        )

        fun isAllowedPrimaryKey(keycode: Int): Boolean =
            keycode > 0 && keycode !in RESERVED_NON_PRIMARY_KEYS && keycode <= Input.Keys.MAX_KEYCODE

        private val TOKEN_TO_KEYCODE: Map<String, Int> = buildMap {
            for (c in 'A'..'Z') put(c.toString(), Input.Keys.A + (c - 'A'))
            for (d in '0'..'9') put("NUM_$d", Input.Keys.NUM_0 + (d - '0'))
            for (f in 1..12) put("F$f", Input.Keys.F1 + (f - 1))
            put("UP", Input.Keys.UP)
            put("DOWN", Input.Keys.DOWN)
            put("LEFT", Input.Keys.LEFT)
            put("RIGHT", Input.Keys.RIGHT)
            put("SPACE", Input.Keys.SPACE)
            put("TAB", Input.Keys.TAB)
            put("ENTER", Input.Keys.ENTER)
            put("BACKSPACE", Input.Keys.BACKSPACE)
            put("DEL", Input.Keys.DEL)
            put("FORWARD_DEL", Input.Keys.FORWARD_DEL)
            put("INSERT", Input.Keys.INSERT)
            put("HOME", Input.Keys.HOME)
            put("END", Input.Keys.END)
            put("PAGE_UP", Input.Keys.PAGE_UP)
            put("PAGE_DOWN", Input.Keys.PAGE_DOWN)
            put("PERIOD", Input.Keys.PERIOD)
            put("COMMA", Input.Keys.COMMA)
            put("SLASH", Input.Keys.SLASH)
            put("BACKSLASH", Input.Keys.BACKSLASH)
            put("SEMICOLON", Input.Keys.SEMICOLON)
            put("APOSTROPHE", Input.Keys.APOSTROPHE)
            put("LEFT_BRACKET", Input.Keys.LEFT_BRACKET)
            put("RIGHT_BRACKET", Input.Keys.RIGHT_BRACKET)
            put("MINUS", Input.Keys.MINUS)
            put("EQUALS", Input.Keys.EQUALS)
            put("PLUS", Input.Keys.PLUS)
            put("GRAVE", Input.Keys.GRAVE)
            put("NUMPAD_ADD", Input.Keys.NUMPAD_ADD)
            put("NUMPAD_SUBTRACT", Input.Keys.NUMPAD_SUBTRACT)
            for (d in 0..9) put("NUMPAD_$d", Input.Keys.NUMPAD_0 + d)
        }

        private val KEYCODE_TO_TOKEN: Map<Int, String> = TOKEN_TO_KEYCODE.entries.associate { (k, v) -> v to k }

        internal fun encodeKeycodeToken(keycode: Int): String? {
            KEYCODE_TO_TOKEN[keycode]?.let { return it }
            return if (isAllowedPrimaryKey(keycode)) "KEY_$keycode" else null
        }

        fun decodeWire(raw: String): KeyChord? {
            val trimmed = raw.trim().uppercase()
            if (trimmed.isEmpty()) return null
            if (trimmed == WIRE_UNBOUND) return UNBOUND
            val parts = trimmed.split('+').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            var ctrl = false
            var alt = false
            var shift = false
            var keyToken: String? = null
            for (i in parts.indices) {
                val part = parts[i]
                if (i < parts.lastIndex) {
                    when (part) {
                        "CTRL" -> ctrl = true
                        "ALT" -> alt = true
                        "SHIFT" -> shift = true
                        else -> return null
                    }
                } else {
                    keyToken = part
                }
            }
            val token = keyToken ?: return null
            val keycode = TOKEN_TO_KEYCODE[token]
                ?: token.removePrefix("KEY_").takeIf { token.startsWith("KEY_") }?.toIntOrNull()
                ?: return null
            if (!isAllowedPrimaryKey(keycode)) return null
            return KeyChord(keycode = keycode, ctrl = ctrl, shift = shift, alt = alt)
        }

        internal fun formatBaseKeyName(keycode: Int): String = when (keycode) {
            Input.Keys.UP -> "↑"
            Input.Keys.DOWN -> "↓"
            Input.Keys.LEFT -> "←"
            Input.Keys.RIGHT -> "→"
            Input.Keys.SPACE -> "Space"
            Input.Keys.TAB -> "Tab"
            Input.Keys.ENTER -> "Enter"
            Input.Keys.BACKSPACE -> "Bksp"
            Input.Keys.FORWARD_DEL, Input.Keys.DEL -> "Del"
            Input.Keys.PAGE_UP -> "PgUp"
            Input.Keys.PAGE_DOWN -> "PgDn"
            Input.Keys.HOME -> "Home"
            Input.Keys.END -> "End"
            Input.Keys.INSERT -> "Ins"
            Input.Keys.PERIOD -> "."
            Input.Keys.COMMA -> ","
            Input.Keys.SLASH -> "/"
            Input.Keys.BACKSLASH -> "\\"
            Input.Keys.SEMICOLON -> ";"
            Input.Keys.APOSTROPHE -> "'"
            Input.Keys.LEFT_BRACKET -> "["
            Input.Keys.RIGHT_BRACKET -> "]"
            Input.Keys.MINUS, Input.Keys.NUMPAD_SUBTRACT -> "-"
            Input.Keys.EQUALS, Input.Keys.PLUS, Input.Keys.NUMPAD_ADD -> "+"
            Input.Keys.GRAVE -> "`"
            in Input.Keys.A..Input.Keys.Z -> ('A' + (keycode - Input.Keys.A)).toString()
            in Input.Keys.NUM_0..Input.Keys.NUM_9 -> ('0' + (keycode - Input.Keys.NUM_0)).toString()
            in Input.Keys.F1..Input.Keys.F12 -> "F${keycode - Input.Keys.F1 + 1}"
            in Input.Keys.NUMPAD_0..Input.Keys.NUMPAD_9 -> "Num${keycode - Input.Keys.NUMPAD_0}"
            else -> Input.Keys.toString(keycode)?.takeIf { it.isNotBlank() } ?: "Key$keycode"
        }
    }
}

/**
 * Unified rebindable keyboard actions across both orthogonal scopes (`IN_MATCH` & `REPLAY`),
 * retiring `ENG-P041-003`'s `ReplayDirectorHotkeys` frontier stub (`ENG-P041-005`).
 */
internal enum class KeyBindAction(
    val id: String,
    val scope: KeyBindingScope,
    val labelKey: String,
    val defaultChord: KeyChord,
    val allowUnbind: Boolean = true,
) {
    // --- IN_MATCH scope ---
    CAMERA_UP("camera_up", KeyBindingScope.IN_MATCH, "keybind.cameraUp", KeyChord(Input.Keys.UP)),
    CAMERA_DOWN("camera_down", KeyBindingScope.IN_MATCH, "keybind.cameraDown", KeyChord(Input.Keys.DOWN)),
    CAMERA_LEFT("camera_left", KeyBindingScope.IN_MATCH, "keybind.cameraLeft", KeyChord(Input.Keys.LEFT)),
    CAMERA_RIGHT("camera_right", KeyBindingScope.IN_MATCH, "keybind.cameraRight", KeyChord(Input.Keys.RIGHT)),
    ATTACK_MOVE("attack_move", KeyBindingScope.IN_MATCH, "keybind.attackMove", KeyChord(Input.Keys.A)),
    STOP("stop", KeyBindingScope.IN_MATCH, "keybind.stop", KeyChord(Input.Keys.S)),
    PATROL("patrol", KeyBindingScope.IN_MATCH, "keybind.patrol", KeyChord(Input.Keys.P)),
    GUARD("guard", KeyBindingScope.IN_MATCH, "keybind.guard", KeyChord(Input.Keys.G)),
    HOLD_POSITION("hold_position", KeyBindingScope.IN_MATCH, "keybind.holdPosition", KeyChord(Input.Keys.D)),
    FORMATION_DEPLOY("formation_deploy", KeyBindingScope.IN_MATCH, "keybind.formationDeploy", KeyChord(Input.Keys.F)),
    RALLY_WAIT("rally_wait", KeyBindingScope.IN_MATCH, "keybind.rallyWait", KeyChord(Input.Keys.V)),
    UPGRADE("upgrade", KeyBindingScope.IN_MATCH, "keybind.upgrade", KeyChord(Input.Keys.U)),
    BUILD_TURRET_T1("build_turret_t1", KeyBindingScope.IN_MATCH, "keybind.buildTurret", KeyChord(Input.Keys.X)),
    BUILD_LASER_DEFENCE("build_laser_defence", KeyBindingScope.IN_MATCH, "keybind.buildLaser", KeyChord(Input.Keys.J)),
    TOGGLE_GLOBAL_BUILD_PANEL("toggle_global_build", KeyBindingScope.IN_MATCH, "keybind.globalBuild", KeyChord(Input.Keys.B)),
    BLUEPRINT_PIPETTE("blueprint_pipette", KeyBindingScope.IN_MATCH, "keybind.pipette", KeyChord(Input.Keys.Q)),
    BLUEPRINT_COPY_AREA("blueprint_copy_area", KeyBindingScope.IN_MATCH, "keybind.copyArea", KeyChord(Input.Keys.C)),
    BLUEPRINT_REBUILD_MODE("blueprint_rebuild", KeyBindingScope.IN_MATCH, "keybind.rebuild", KeyChord(Input.Keys.R)),
    DELETE_SELECTED("delete_selected", KeyBindingScope.IN_MATCH, "keybind.delete", KeyChord(Input.Keys.FORWARD_DEL)),
    FOCUS_BASE("focus_base", KeyBindingScope.IN_MATCH, "keybind.focusBase", KeyChord(Input.Keys.H)),
    CYCLE_PRIMARY("cycle_primary", KeyBindingScope.IN_MATCH, "keybind.cyclePrimary", KeyChord(Input.Keys.TAB)),
    SELECT_IDLE_BUILDER("select_idle_builder", KeyBindingScope.IN_MATCH, "keybind.idleBuilder", KeyChord(Input.Keys.PERIOD)),
    SELECT_ALL_COMBAT("select_all_combat", KeyBindingScope.IN_MATCH, "keybind.allCombat", KeyChord(Input.Keys.F2)),
    PREV_SUB_WORLD("prev_sub_world", KeyBindingScope.IN_MATCH, "keybind.prevWorld", KeyChord(Input.Keys.PAGE_UP)),
    NEXT_SUB_WORLD("next_sub_world", KeyBindingScope.IN_MATCH, "keybind.nextWorld", KeyChord(Input.Keys.PAGE_DOWN)),
    JUMP_RECENT_ALERT("jump_recent_alert", KeyBindingScope.IN_MATCH, "keybind.recentAlert", KeyChord(Input.Keys.BACKSPACE)),
    TOGGLE_MINIMAP_COLOR("toggle_minimap_color", KeyBindingScope.IN_MATCH, "keybind.minimapColor", KeyChord(Input.Keys.F, alt = true)),
    TOGGLE_PAUSE("toggle_pause", KeyBindingScope.IN_MATCH, "keybind.togglePause", KeyChord(Input.Keys.SPACE)),
    SPEED_UP("speed_up", KeyBindingScope.IN_MATCH, "keybind.speedUp", KeyChord(Input.Keys.EQUALS)),
    SPEED_DOWN("speed_down", KeyBindingScope.IN_MATCH, "keybind.speedDown", KeyChord(Input.Keys.MINUS)),
    OPEN_MESSAGE_HISTORY("open_message_history", KeyBindingScope.IN_MATCH, "keybind.messageHistory", KeyChord(Input.Keys.T)),
    TOGGLE_DEBUG("toggle_debug", KeyBindingScope.IN_MATCH, "keybind.toggleDebug", KeyChord(Input.Keys.F3)),
    QUICK_SAVE("quick_save", KeyBindingScope.IN_MATCH, "keybind.quickSave", KeyChord(Input.Keys.F5)),
    QUICK_LOAD("quick_load", KeyBindingScope.IN_MATCH, "keybind.quickLoad", KeyChord(Input.Keys.F9)),

    // --- REPLAY scope (orthogonal to IN_MATCH; same keys may be reused freely) ---
    REPLAY_TOGGLE_PAUSE("replay_toggle_pause", KeyBindingScope.REPLAY, "keybind.replayTogglePause", KeyChord(Input.Keys.SPACE)),
    REPLAY_BACK_10S("replay_back_10s", KeyBindingScope.REPLAY, "keybind.replayBack10", KeyChord(Input.Keys.COMMA)),
    REPLAY_FWD_10S("replay_fwd_10s", KeyBindingScope.REPLAY, "keybind.replayFwd10", KeyChord(Input.Keys.PERIOD)),
    REPLAY_CYCLE_PERSPECTIVE("replay_cycle_perspective", KeyBindingScope.REPLAY, "keybind.replayPerspective", KeyChord(Input.Keys.TAB)),
    REPLAY_TOGGLE_TIMELINE_CHART("replay_toggle_chart", KeyBindingScope.REPLAY, "keybind.replayChart", KeyChord(Input.Keys.M)),
    REPLAY_TOGGLE_DIRECTOR_DRAWER("replay_toggle_director", KeyBindingScope.REPLAY, "keybind.replayDirectorDrawer", KeyChord(Input.Keys.G)),
    REPLAY_DIRECTOR_ADD_KEYFRAME("replay_add_keyframe", KeyBindingScope.REPLAY, "keybind.directorAddKf", KeyChord(Input.Keys.K)),
    REPLAY_DIRECTOR_TOGGLE_FOLLOW("replay_toggle_follow", KeyBindingScope.REPLAY, "keybind.directorFollow", KeyChord(Input.Keys.L)),
    REPLAY_DIRECTOR_PREV_KEYFRAME("replay_prev_keyframe", KeyBindingScope.REPLAY, "keybind.directorPrevKf", KeyChord(Input.Keys.LEFT_BRACKET)),
    REPLAY_DIRECTOR_NEXT_KEYFRAME("replay_next_keyframe", KeyBindingScope.REPLAY, "keybind.directorNextKf", KeyChord(Input.Keys.RIGHT_BRACKET)),
    REPLAY_TOGGLE_CINEMA_MODE("replay_toggle_cinema", KeyBindingScope.REPLAY, "keybind.cinemaMode", KeyChord(Input.Keys.F10)),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    companion object {
        private val byId: Map<String, KeyBindAction> = entries.associateBy { it.id }

        fun fromIdOrNull(id: String): KeyBindAction? = byId[id]

        fun actionsForScope(scope: KeyBindingScope): List<KeyBindAction> =
            entries.filter { it.scope == scope }
    }
}

internal sealed interface KeyRebindResult {
    data class Applied(val bindings: KeyBindings, val swappedWith: KeyBindAction? = null) : KeyRebindResult
    data class Conflict(val conflictingAction: KeyBindAction, val candidate: KeyChord) : KeyRebindResult
    data object RejectedReserved : KeyRebindResult
}

/**
 * Immutable dual-scope keybinding table with same-scope conflict detection, atomic conflict swap,
 * cross-scope reuse, and compact non-default persistence (`ENG-P041-005`).
 */
internal class KeyBindings private constructor(
    bindings: Map<KeyBindAction, KeyChord>,
) {
    val map: Map<KeyBindAction, KeyChord> = Collections.unmodifiableMap(LinkedHashMap(bindings))

    fun chordOf(action: KeyBindAction): KeyChord = map[action] ?: action.defaultChord

    fun badgeOf(action: KeyBindAction, language: UiLanguage = UiStrings.currentLanguage): String =
        chordOf(action).shortBadgeLabel(language)

    fun isDefault(action: KeyBindAction): Boolean = chordOf(action) == action.defaultChord

    fun matches(
        action: KeyBindAction,
        keycode: Int,
        ctrl: Boolean = false,
        shift: Boolean = false,
        alt: Boolean = false,
        ignoreOptionalShift: Boolean = false,
        ignoreOptionalAlt: Boolean = false,
    ): Boolean = chordOf(action).matches(keycode, ctrl, shift, alt, ignoreOptionalShift, ignoreOptionalAlt)

    /** Returns `true` when any action in [scope] matches the exact modifier chord `(keycode, ctrl, shift, alt)`. */
    fun hasExactMatchInScope(
        scope: KeyBindingScope,
        keycode: Int,
        ctrl: Boolean = false,
        shift: Boolean = false,
        alt: Boolean = false,
    ): Boolean = KeyBindAction.entries.any { action ->
        action.scope == scope && chordOf(action).matches(keycode, ctrl, shift, alt, ignoreOptionalShift = false, ignoreOptionalAlt = false)
    }

    /** Returns `true` when any action in [scope] is currently bound to [chord]. */
    fun isChordBoundInScope(scope: KeyBindingScope, chord: KeyChord): Boolean {
        if (chord.isUnbound) return false
        return KeyBindAction.entries.any { action -> action.scope == scope && chordOf(action) == chord }
    }

    /** Returns `true` when any camera pan binding currently uses [keycode]. */
    fun isKeycodeUsedByCameraPan(keycode: Int): Boolean =
        chordOf(KeyBindAction.CAMERA_UP).keycode == keycode ||
            chordOf(KeyBindAction.CAMERA_DOWN).keycode == keycode ||
            chordOf(KeyBindAction.CAMERA_LEFT).keycode == keycode ||
            chordOf(KeyBindAction.CAMERA_RIGHT).keycode == keycode

    /** Finds a conflicting action strictly within [action.scope]; cross-scope collisions never conflict. */
    fun findSameScopeConflict(action: KeyBindAction, candidate: KeyChord): KeyBindAction? {
        if (candidate.isUnbound) return null
        for (other in KeyBindAction.entries) {
            if (other != action && other.scope == action.scope && chordOf(other) == candidate) {
                return other
            }
        }
        return null
    }

    /**
     * Attempts to bind [action] to [candidate].
     * - Rejects system-reserved primary keys (`Esc / Shift / Ctrl / Alt`);
     * - Allows unbinding via [KeyChord.UNBOUND] when `action.allowUnbind`;
     * - Detects same-scope conflicts and either reports [KeyRebindResult.Conflict] or atomically
     *   swaps the two bindings when [swapOnConflict] is `true`.
     */
    fun rebind(action: KeyBindAction, candidate: KeyChord, swapOnConflict: Boolean = false): KeyRebindResult {
        if (candidate.isUnbound) {
            if (!action.allowUnbind) return KeyRebindResult.RejectedReserved
            val next = LinkedHashMap(map)
            next[action] = KeyChord.UNBOUND
            return KeyRebindResult.Applied(KeyBindings(next), swappedWith = null)
        }
        if (!KeyChord.isAllowedPrimaryKey(candidate.keycode)) return KeyRebindResult.RejectedReserved
        val conflict = findSameScopeConflict(action, candidate)
        if (conflict != null) {
            if (!swapOnConflict) return KeyRebindResult.Conflict(conflict, candidate)
            val prevChord = chordOf(action)
            val next = LinkedHashMap(map)
            next[action] = candidate
            next[conflict] = prevChord
            return KeyRebindResult.Applied(KeyBindings(next), swappedWith = conflict)
        }
        val next = LinkedHashMap(map)
        next[action] = candidate
        return KeyRebindResult.Applied(KeyBindings(next), swappedWith = null)
    }

    /** Restores a single [action] to its default chord, swapping cleanly if another same-scope action occupies it. */
    fun resetAction(action: KeyBindAction): KeyBindings {
        val result = rebind(action, action.defaultChord, swapOnConflict = true)
        return (result as? KeyRebindResult.Applied)?.bindings ?: this
    }

    /** Serializes only non-default overrides so `settings.json` stays minimal and forward-compatible. */
    fun toWireMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (action in KeyBindAction.entries) {
            val chord = chordOf(action)
            if (chord != action.defaultChord) {
                out[action.id] = chord.encodeWire()
            }
        }
        return Collections.unmodifiableMap(out)
    }

    override fun equals(other: Any?): Boolean = other is KeyBindings && map == other.map
    override fun hashCode(): Int = map.hashCode()

    companion object {
        val DEFAULT: KeyBindings = run {
            val defaults = LinkedHashMap<KeyBindAction, KeyChord>(KeyBindAction.entries.size * 2)
            for (scope in KeyBindingScope.entries) {
                val used = HashSet<KeyChord>()
                for (action in KeyBindAction.actionsForScope(scope)) {
                    require(used.add(action.defaultChord)) {
                        "Default keybinding conflict in scope $scope for ${action.id}: ${action.defaultChord}"
                    }
                    defaults[action] = action.defaultChord
                }
            }
            KeyBindings(defaults)
        }

        fun fromWireMap(raw: Map<String, String>): KeyBindings {
            if (raw.isEmpty()) return DEFAULT
            var current = DEFAULT
            for ((actionId, chordWire) in raw) {
                val action = KeyBindAction.fromIdOrNull(actionId.trim()) ?: continue
                val chord = KeyChord.decodeWire(chordWire) ?: continue
                val res = current.rebind(action, chord, swapOnConflict = true)
                if (res is KeyRebindResult.Applied) {
                    current = res.bindings
                }
            }
            return current
        }
    }
}
