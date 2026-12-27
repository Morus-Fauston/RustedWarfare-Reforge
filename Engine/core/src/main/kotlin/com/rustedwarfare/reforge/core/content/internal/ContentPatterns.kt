package com.rustedwarfare.reforge.core.content.internal

/** Precompiled identity validation patterns shared across content readers (zero per-call Regex compilation). */
internal object ContentPatterns {
    val UNIT_ID_REGEX = Regex("[A-Za-z][A-Za-z0-9_.-]*")
    fun unitId(id: String, native: Boolean = ContentPackReadSession.current()?.nativeMod == true): Boolean = if (native)
        id.isNotBlank() && id.none { it.isISOControl() || it in ",()[]" }
    else UNIT_ID_REGEX.matches(id)
    val LOWER_ID_REGEX = Regex("[a-z][a-z0-9_.-]*")
    val PACKAGE_ID_REGEX = Regex("[a-z][a-z0-9_.-]*(?::[a-z][a-z0-9_.-]*)?")
    val EXPRESSION_PATTERN = Regex("\\$\\{([^}]*)\\}")
}
