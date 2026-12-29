package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.core.content.PngImages
import java.nio.file.Files
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*

/** Worker adapter for already prepared built-in/content images; the composer itself stays IO-free. */
object ResourceImagePreparation {
    fun baseLayer(prepared: PreparedVisualAssets, metadata: ResourcePackMetadata): ResourceImageLayer =
        contentLayer(prepared, metadata, null)

    internal fun contentLayer(prepared: PreparedVisualAssets, metadata: ResourcePackMetadata,
        choice: ContentPackChoice?): ResourceImageLayer {
        val nativeSources = choice?.content?.packages.orEmpty().asSequence().filter { it.modInfo != null }
            .flatMap { it.sources }.map { it.path }.toHashSet()
        prepared.verify()
        val bindings = prepared.resourcePack.unitBindings.values.flatMap { it.bindings().images.values }
            .associateBy { it.resource }
        val images = prepared.resourcePack.resources.mapValues { (id, path) ->
            val limit = if (path in nativeSources) 64 else 16
            val dimensions = PngImages.sharedDimensions(path) ?: run {
                val bytes = Files.newInputStream(path).use { it.readUpToBytes(limit * 1024 * 1024 + 1) }
                if (path in nativeSources) PngImages.inspectNativeSprite(bytes)
                else PngImages.inspect(bytes, allowRgb = true)
            }
            val count = bindings[id]?.totalFrames ?: 1
            val native = path in nativeSources || PngImages.sharedDimensions(path) != null
            require(native || dimensions.width % count == 0) { "RESOURCE_PACK_BINDING_INVALID: $id / $path: Invalid base frames" }
            val sampledWidth = (dimensions.width / count).coerceAtLeast(1) * count
            val logical = bindings[id]?.logicalSize
            PreparedResourceImage(path, ResourceImageDeclaration(path.fileName.toString(), logical?.width ?: (dimensions.width / count).coerceAtLeast(1),
                logical?.height ?: dimensions.height, count), sampledWidth, dimensions.height)
        }
        prepared.verify()
        return ResourceImageLayer(metadata, images, prepared.identity)
    }
}
