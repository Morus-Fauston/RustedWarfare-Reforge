package com.rustedwarfare.reforge.core.content.internal

/** Precompiled identity validation patterns shared across content readers (zero per-call Regex compilation). */
internal object ContentPatterns {
    val UNIT_ID_REGEX = Regex("[A-Za-z][A-Za-z0-9_.-]*")
    val LOWER_ID_REGEX = Regex("[a-z][a-z0-9_.-]*")
    val PACKAGE_ID_REGEX = Regex("[a-z][a-z0-9_.-]*(?::[a-z][a-z0-9_.-]*)?")
    val EXPRESSION_PATTERN = Regex("\\$\\{([^}]*)\\}")
}
