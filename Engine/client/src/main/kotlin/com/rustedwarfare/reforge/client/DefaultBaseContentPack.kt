package com.rustedwarfare.reforge.client

/**
 * Single shared source of truth for the default base content pack identity and relative paths
 * across client settings, PC launch options, and Android host startup (ENG-P018-002).
 *
 * Kept pointing to `"phase-seven.json"` / `phase-seven-sandbox` during Phase VIII pt2 so Phase VIII pt3
 * can switch to `reforge:core` in one place.
 */
object DefaultBaseContentPack {
    const val ID: String = "phase-seven.json"
    const val DISPLAY_FALLBACK_NAME: String = "Phase VII Sandbox Pack"
    const val SANDBOX_PACKAGE_RELATIVE_PATH: String = "phase-seven-sandbox/json/package"
    const val LEGACY_ANDROID_ASSET_SUBPATH: String = "TestLab/local/P002-知识沙盒输入"
}
