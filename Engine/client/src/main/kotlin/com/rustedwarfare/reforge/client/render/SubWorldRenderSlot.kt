package com.rustedwarfare.reforge.client.render

import com.rustedwarfare.reforge.client.overlay.MinimapRenderer

internal data class SubWorldRenderSlot(
    val worldId: String,
    val resources: SandboxRenderResources,
    val tileStore: BattlefieldAtlasStore,
    val terrainRenderer: TerrainCacheRenderer,
    val minimapRenderer: MinimapRenderer,
    val ownsTileStore: Boolean,
) {
    fun release(): Exception? {
        val errors = listOfNotNull(minimapRenderer.dispose(), terrainRenderer.dispose(),
            if (ownsTileStore) tileStore.dispose() else tileStore.releaseTiles())
        return errors.firstOrNull()?.also { first -> errors.drop(1).forEach(first::addSuppressed) }
    }
}
