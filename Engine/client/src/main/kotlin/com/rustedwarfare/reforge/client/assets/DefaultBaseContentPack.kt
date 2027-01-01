package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.core.content.CoreModCatalog

import com.rustedwarfare.reforge.client.*
/**
 * Single shared source of truth for the default base content pack identity and relative paths
 * across client settings, PC launch options, and Android host startup (`ENG-P018-002`, `ENG-P021-006`).
 *
 * Points to built-in `"reforge:core"` (`reforge-core`, 112 standard skirmish identities / 115 declarations).
 */
object DefaultBaseContentPack {
    const val ID: String = CoreModCatalog.CORE_PACK_ID
    const val DISPLAY_FALLBACK_NAME: String = "Rusted Warfare Reforge Core"
    const val SANDBOX_PACKAGE_RELATIVE_PATH: String = "reforge-core"
    const val LEGACY_ANDROID_ASSET_SUBPATH: String = "sandbox-inputs/P002-知识沙盒输入"
}
