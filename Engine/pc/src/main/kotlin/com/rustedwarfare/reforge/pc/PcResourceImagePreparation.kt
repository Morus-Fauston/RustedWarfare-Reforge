package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.assets.PreparedVisualAssets
import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import java.nio.file.Path

/** Worker adapter for local tools. Uses the application importer/resolver and never applies or saves. */
object PcResourceImagePreparation {
    fun prepare(highToLow: List<Path>, cacheRoot: Path, content: ContentPackChoice? = null): PreparedVisualAssets {
        require(highToLow.isNotEmpty()) { "Select at least one local image pack" }
        val root = cacheRoot.toAbsolutePath().normalize()
        return PcVisualAssetSettings.prepareImages(highToLow, root, content)
    }
}
