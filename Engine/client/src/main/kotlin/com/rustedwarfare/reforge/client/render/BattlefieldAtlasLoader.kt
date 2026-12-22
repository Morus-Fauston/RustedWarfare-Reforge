package com.rustedwarfare.reforge.client.render
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.PixmapPacker
import com.badlogic.gdx.graphics.g2d.TextureAtlas
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.utils.XmlReader
import java.nio.file.Path
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Deep module owning all battlefield GL texture/atlas loading: active tileset atlas slicing,
 * procedural fallback tile synthesis, unit sprite atlas packing, shadow alpha sampling, and
 * team-colored composite HUD unit icon atlas packing (`ENG-P024-006`).
 */
internal class BattlefieldAtlasStore(
    val ownedTextures: MutableList<Texture> = mutableListOf(),
    val tiles: MutableMap<Int, TextureRegion> = mutableMapOf(),
    var tileByGid: Array<TextureRegion?> = emptyArray(),
    val tileAverageColors: MutableMap<Int, TileAverageColor> = mutableMapOf(),
    val units: MutableMap<String, TextureRegion> = mutableMapOf(),
    val compositeUnitIcons: MutableMap<String, TextureRegion> = mutableMapOf(),
    val turrets: MutableMap<String, TextureRegion> = mutableMapOf(),
    val namedTurrets: MutableMap<Pair<String, String>, TextureRegion> = mutableMapOf(),
    val corpses: MutableMap<String, TextureRegion> = mutableMapOf(),
    val backs: MutableMap<String, TextureRegion> = mutableMapOf(),
    val legs: MutableMap<String, TextureRegion> = mutableMapOf(),
    val feet: MutableMap<String, TextureRegion> = mutableMapOf(),
    val rotors: MutableMap<String, TextureRegion> = mutableMapOf(),
    val shadows: MutableMap<String, TextureRegion> = mutableMapOf(),
    val shadowAlphas: MutableMap<String, Float> = mutableMapOf(),
    val shields: MutableMap<String, TextureRegion> = mutableMapOf(),
    val wings: MutableMap<Pair<String, UnitImageSlot>, TextureRegion> = mutableMapOf(),
    val beamImages: MutableMap<Path, TextureRegion> = mutableMapOf(),
    val trailImages: MutableMap<Path, TextureRegion> = mutableMapOf(),
) {
    lateinit var white: TextureRegion
    var unitAtlas: TextureAtlas? = null
    var iconAtlas: TextureAtlas? = null
    var unitAtlasPageCount: Int = 0
    var iconAtlasPageCount: Int = 0
    var standaloneEntityTextureCount: Int = 0
    var shadowPixmapDecodeCount: Int = 0
    var loadedTerrainTextureCount: Int = 0

    fun dispose(): Exception? {
        var failure: Exception? = null
        ownedTextures.forEach { texture ->
            try { texture.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        unitAtlas?.let { atlas ->
            try { atlas.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        iconAtlas?.let { atlas ->
            try { atlas.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        unitAtlas = null
        iconAtlas = null
        unitAtlasPageCount = 0
        iconAtlasPageCount = 0
        standaloneEntityTextureCount = 0
        shadowPixmapDecodeCount = 0
        loadedTerrainTextureCount = 0
        ownedTextures.clear()
        tiles.clear()
        tileByGid = emptyArray()
        tileAverageColors.clear()
        units.clear()
        compositeUnitIcons.clear()
        turrets.clear()
        namedTurrets.clear()
        corpses.clear()
        backs.clear()
        legs.clear()
        feet.clear()
        rotors.clear()
        shadows.clear()
        shadowAlphas.clear()
        shields.clear()
        wings.clear()
        beamImages.clear()
        trailImages.clear()
        return failure
    }
}

internal object BattlefieldAtlasLoader {
    private const val ATLAS_PAGE_SIZE = 2048
    private const val ICON_ATLAS_PAGE_SIZE = 1024
    private const val ATLAS_PADDING = 2
    private const val ATLAS_MAX_ITEM_SIZE = ATLAS_PAGE_SIZE - ATLAS_PADDING * 4

    fun loadAll(
        resources: SandboxRenderResources,
        root: Path,
        activeGids: Set<Int>,
        uiTheme: UiTheme,
        specialVisuals: UnitSpecialVisualRenderer,
        store: BattlefieldAtlasStore,
    ) {
        if (resources.tileSets.all { it.columns > 0 && it.tileCount != Int.MAX_VALUE }) {
            loadParsedTiles(resources, activeGids, store)
        } else {
            loadLegacyTiles(resources, root, store)
        }
        for (gid in activeGids) {
            require(store.tiles.containsKey(gid)) { "Missing tile image for gid=$gid" }
        }
        val maxGid = store.tiles.keys.maxOrNull() ?: 0
        if (maxGid in 1..65536) {
            val arr = arrayOfNulls<TextureRegion>(maxGid + 1)
            for ((k, v) in store.tiles) {
                if (k in 0..maxGid) arr[k] = v
            }
            store.tileByGid = arr
        }
        loadEntityAtlas(resources, specialVisuals, store)
        buildCompositeUnitIcons(resources, uiTheme, store)
    }

    private fun loadTexture(store: BattlefieldAtlasStore, path: Path, transparency: String? = null): Texture {
        val pixmap = Pixmap(Gdx.files.absolute(path.toString()))
        try {
            if (transparency != null) {
                val rgb = transparency.removePrefix("#").toInt(16)
                pixmap.blending = Pixmap.Blending.None
                for (y in 0 until pixmap.height) for (x in 0 until pixmap.width) {
                    if (pixmap.getPixel(x, y) ushr 8 == rgb) pixmap.drawPixel(x, y, 0)
                }
            }
            return Texture(pixmap).also {
                store.ownedTextures += it
                it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
            }
        } finally {
            pixmap.dispose()
        }
    }

    private fun loadParsedTiles(
        resources: SandboxRenderResources,
        activeGids: Set<Int>,
        store: BattlefieldAtlasStore,
    ) {
        if (resources.tileSets.isEmpty()) {
            synthesizeProceduralTerrainTiles(resources, store)
            return
        }
        val atlasesToLoad = if (activeGids.isEmpty()) resources.tileSets
        else TilesetAtlasResolver.activeAtlases(resources.tileSets, activeGids)

        data class CachedAtlasUpload(val texture: Texture, val pixmap: Pixmap)
        val uploaded = linkedMapOf<TilesetAtlasResolver.TextureUploadKey, CachedAtlasUpload>()
        try {
            for (definition in atlasesToLoad) {
                val key = TilesetAtlasResolver.textureUploadKey(definition)
                val normalizedPath = key.path
                val normalizedTrans = key.normalizedTransparentColor
                val cached = uploaded.getOrPut(key) {
                    val pixmap = Pixmap(Gdx.files.absolute(normalizedPath.toString()))
                    try {
                        if (normalizedTrans != null) {
                            val rgb = normalizedTrans.toIntOrNull(16)
                                ?: throw IllegalArgumentException("Invalid transparent color: ${definition.transparentColor}")
                            pixmap.blending = Pixmap.Blending.None
                            for (y in 0 until pixmap.height) for (x in 0 until pixmap.width) {
                                if (pixmap.getPixel(x, y) ushr 8 == rgb) pixmap.drawPixel(x, y, 0)
                            }
                        }
                        val tex = Texture(pixmap).also {
                            store.ownedTextures += it
                            it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
                        }
                        store.loadedTerrainTextureCount++
                        CachedAtlasUpload(tex, pixmap)
                    } catch (failure: Throwable) {
                        pixmap.dispose()
                        throw failure
                    }
                }
                val effectiveMargin = if (definition.isPlaceholderFallback) 0 else definition.margin
                val effectiveSpacing = if (definition.isPlaceholderFallback) 0 else definition.spacing
                val cols = definition.columns.coerceAtLeast(1)
                val stepX = (definition.pixelTileWidth + effectiveSpacing).coerceAtLeast(1)
                val stepY = (definition.pixelTileHeight + effectiveSpacing).coerceAtLeast(1)
                val availCols = ((cached.pixmap.width - 2 * effectiveMargin + effectiveSpacing) / stepX).coerceAtLeast(1)
                val availRows = ((cached.pixmap.height - 2 * effectiveMargin + effectiveSpacing) / stepY).coerceAtLeast(1)
                val maxCapacity = availCols * availRows
                for (index in 0 until definition.tileCount) {
                    val gid = definition.firstGid + index
                    if (activeGids.isNotEmpty() && gid !in activeGids) continue
                    val fitsDirect = !definition.isPlaceholderFallback && cols <= availCols && (index / cols) < availRows
                    val sampleIdx = if (fitsDirect) index else (index % maxCapacity)
                    val sampleCols = if (fitsDirect) cols else availCols
                    val rx = (effectiveMargin + (sampleIdx % sampleCols) * stepX).coerceIn(0, (cached.pixmap.width - 1).coerceAtLeast(0))
                    val ry = (effectiveMargin + (sampleIdx / sampleCols) * stepY).coerceIn(0, (cached.pixmap.height - 1).coerceAtLeast(0))
                    val isMiscRandomTreeMarker = !definition.isPlaceholderFallback &&
                        index == 9 &&
                        (definition.name.equals("misc", ignoreCase = true) ||
                            definition.imageSource.replace('\\', '/').substringAfterLast('/').equals("misc.png", ignoreCase = true)) &&
                        definition.tileCount > 10 &&
                        (10 / sampleCols) < availRows
                    val finalRx = if (isMiscRandomTreeMarker) {
                        (effectiveMargin + (10 % sampleCols) * stepX).coerceIn(0, (cached.pixmap.width - 1).coerceAtLeast(0))
                    } else rx
                    val finalRy = if (isMiscRandomTreeMarker) {
                        (effectiveMargin + (10 / sampleCols) * stepY).coerceIn(0, (cached.pixmap.height - 1).coerceAtLeast(0))
                    } else ry
                    val finalW = definition.pixelTileWidth.coerceAtMost(cached.pixmap.width - finalRx).coerceAtLeast(1)
                    val finalH = definition.pixelTileHeight.coerceAtMost(cached.pixmap.height - finalRy).coerceAtLeast(1)
                    store.tiles[gid] = TextureRegion(cached.texture, finalRx, finalRy, finalW, finalH)
                    store.tileAverageColors[gid] = TerrainTileColorSampler.samplePixmapTile(cached.pixmap, finalRx, finalRy, finalW, finalH)
                }
            }
        } finally {
            uploaded.values.forEach { it.pixmap.dispose() }
        }
    }

    private fun synthesizeProceduralTerrainTiles(
        resources: SandboxRenderResources,
        store: BattlefieldAtlasStore,
    ) {
        val tw = resources.tileWidth.coerceAtLeast(8)
        val th = resources.tileHeight.coerceAtLeast(8)
        val pm = Pixmap(tw * 2, th, Pixmap.Format.RGBA8888)
        try {
            pm.blending = Pixmap.Blending.None
            for (y in 0 until th) {
                for (x in 0 until tw) {
                    val border = x == 0 || y == 0
                    val rgba = if (border) 0x3D5836FF else 0x45633DFF
                    pm.drawPixel(x, y, rgba)
                }
            }
            for (y in 0 until th) {
                for (x in 0 until tw) {
                    val rgba = when {
                        x == 0 || y == 0 -> 0x737971FF
                        x == tw - 1 || y == th - 1 -> 0x3A3F3BFF
                        (x + y) % 5 == 0 -> 0x555B54FF
                        else -> 0x5E645DFF
                    }
                    pm.drawPixel(tw + x, y, rgba)
                }
            }
            val tex = Texture(pm).also {
                store.ownedTextures += it
                it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
            }
            store.loadedTerrainTextureCount++
            store.tiles[1] = TextureRegion(tex, 0, 0, tw, th)
            store.tiles[2] = TextureRegion(tex, tw, 0, tw, th)
            store.tileAverageColors[1] = TerrainTileColorSampler.samplePixmapTile(pm, 0, 0, tw, th)
            store.tileAverageColors[2] = TerrainTileColorSampler.samplePixmapTile(pm, tw, 0, tw, th)
        } finally {
            pm.dispose()
        }
    }

    private fun loadLegacyTiles(
        resources: SandboxRenderResources,
        root: Path,
        store: BattlefieldAtlasStore,
    ) {
        val mapFile = root.resolve("maps/p001-controlled.tmx")
        val mapXml = XmlReader().parse(Gdx.files.absolute(mapFile.toString()))
        for (reference in mapXml.getChildrenByName("tileset")) {
            val firstGid = reference.getIntAttribute("firstgid")
            val definition = resources.tileSets.single { it.firstGid == firstGid }
            val xml = reference.getAttribute("source", null)?.let {
                XmlReader().parse(Gdx.files.absolute(mapFile.parent.resolve(it).normalize().toString()))
            } ?: reference
            val image = xml.getChildByName("image") ?: error("Missing tileset image: $mapFile gid=$firstGid")
            val texture = loadTexture(store, definition.imagePath, image.getAttribute("trans", null))
            val w = definition.tileWidth
            val h = definition.tileHeight
            val margin = xml.getIntAttribute("margin", 0)
            val spacing = xml.getIntAttribute("spacing", 0)
            val imageWidth = image.getIntAttribute("width", texture.width)
            val imageHeight = image.getIntAttribute("height", texture.height)
            val columns = xml.getIntAttribute("columns", (imageWidth - 2 * margin + spacing) / (w + spacing))
            val count = xml.getIntAttribute("tilecount", columns * ((imageHeight - 2 * margin + spacing) / (h + spacing)))
            require(columns > 0 && count > 0) { "Invalid image layout: ${definition.imagePath}" }
            for (index in 0 until count) {
                store.tiles[firstGid + index] = TextureRegion(
                    texture,
                    margin + index % columns * (w + spacing),
                    margin + index / columns * (h + spacing),
                    w,
                    h,
                )
            }
        }
    }

    private fun loadEntityAtlas(
        resources: SandboxRenderResources,
        specialVisuals: UnitSpecialVisualRenderer,
        store: BattlefieldAtlasStore,
    ) {
        val packer = PixmapPacker(ATLAS_PAGE_SIZE, ATLAS_PAGE_SIZE, Pixmap.Format.RGBA8888, ATLAS_PADDING, true)
        val packedKeys = LinkedHashMap<Pair<Path, Int>, String>()
        val standaloneFallback = LinkedHashMap<Pair<Path, Int>, TextureRegion>()
        val shadowAlphaByPath = LinkedHashMap<Path, Float>()
        val repeatBeamByPath = LinkedHashMap<Path, TextureRegion>()
        val pendingRegionBindings = ArrayList<() -> Unit>(resources.units.size * 4)
        var nextKeySeq = 0

        fun norm(path: Path): Path = path.toAbsolutePath().normalize()

        fun resolvePacked(key: Pair<Path, Int>): TextureRegion {
            standaloneFallback[key]?.let { return it }
            val regionName = requireNotNull(packedKeys[key]) { "Missing packed region for $key" }
            return requireNotNull(store.unitAtlas?.findRegion(regionName)) { "Missing TextureAtlas region $regionName" }
        }

        fun ensurePackedKey(path: Path, totalFrames: Int = 1, computeShadow: Boolean = false): Pair<Path, Int> {
            val np = norm(path)
            val key = np to totalFrames
            if (key in packedKeys || key in standaloneFallback) {
                if (computeShadow && np !in shadowAlphaByPath) {
                    val pm = Pixmap(Gdx.files.absolute(np.toString()))
                    try {
                        store.shadowPixmapDecodeCount++
                        shadowAlphaByPath[np] = computeShadowAlpha(pm)
                    } finally {
                        pm.dispose()
                    }
                }
                return key
            }
            val pm = Pixmap(Gdx.files.absolute(np.toString()))
            try {
                require(pm.width % totalFrames == 0) { "Invalid unit image frames: $path" }
                if (computeShadow && np !in shadowAlphaByPath) {
                    store.shadowPixmapDecodeCount++
                    shadowAlphaByPath[np] = computeShadowAlpha(pm)
                }
                val frameW = pm.width / totalFrames
                val frameH = pm.height
                val packPm: Pixmap
                var ownsPackPm = false
                if (totalFrames > 1) {
                    packPm = Pixmap(frameW, frameH, Pixmap.Format.RGBA8888)
                    packPm.blending = Pixmap.Blending.None
                    packPm.drawPixmap(pm, 0, 0, 0, 0, frameW, frameH)
                    ownsPackPm = true
                } else {
                    packPm = pm
                }
                try {
                    if (frameW <= ATLAS_MAX_ITEM_SIZE && frameH <= ATLAS_MAX_ITEM_SIZE) {
                        val regionName = "r${nextKeySeq++}"
                        packer.pack(regionName, packPm)
                        packedKeys[key] = regionName
                    } else {
                        val tex = Texture(packPm).also {
                            it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
                            store.ownedTextures += it
                            store.standaloneEntityTextureCount++
                        }
                        standaloneFallback[key] = TextureRegion(tex)
                    }
                } finally {
                    if (ownsPackPm) packPm.dispose()
                }
            } finally {
                pm.dispose()
            }
            return key
        }

        fun loadRepeatBeam(path: Path): TextureRegion {
            val np = norm(path)
            return repeatBeamByPath.getOrPut(np) {
                val tex = loadTexture(store, np)
                tex.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.Repeat)
                store.standaloneEntityTextureCount++
                TextureRegion(tex)
            }
        }

        try {
            val specialKeys = LinkedHashMap<Path, Pair<Path, Int>>()
            for ((id, definition) in resources.units) {
                val bodyKey = ensurePackedKey(definition.imagePath, definition.totalFrames)
                pendingRegionBindings.add { store.units[id] = resolvePacked(bodyKey) }

                definition.turretImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.turrets[id] = resolvePacked(k) }
                }
                for ((name, weapon) in definition.weaponImages) {
                    if (!weapon.invisible) {
                        weapon.imagePath?.let { path ->
                            val k = ensurePackedKey(path)
                            pendingRegionBindings.add { store.namedTurrets[id to name] = resolvePacked(k) }
                        }
                    }
                    SpecialVisualEffects.resolveEffectPath(weapon.chargeEffectImagePath, resources.sharedEffects)?.let { path ->
                        val np = norm(path)
                        specialKeys.getOrPut(np) { ensurePackedKey(np) }
                    }
                }
                for ((_, rawPath) in definition.projectileImages) {
                    SpecialVisualEffects.resolveEffectPath(rawPath, resources.sharedEffects)?.let { path ->
                        val np = norm(path)
                        specialKeys.getOrPut(np) { ensurePackedKey(np) }
                    }
                }
                definition.deadImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.corpses[id] = resolvePacked(k) }
                }
                definition.backImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.backs[id] = resolvePacked(k) }
                }
                definition.legImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.legs[id] = resolvePacked(k) }
                }
                definition.footImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.feet[id] = resolvePacked(k) }
                }
                definition.rotorImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.rotors[id] = resolvePacked(k) }
                }
                definition.shadowImagePath?.let { path ->
                    val k = ensurePackedKey(path, computeShadow = true)
                    val np = k.first
                    store.shadowAlphas[id] = shadowAlphaByPath.getValue(np)
                    pendingRegionBindings.add { store.shadows[id] = resolvePacked(k) }
                }
                definition.shieldImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.shields[id] = resolvePacked(k) }
                }
                definition.leftWingImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.wings[id to UnitImageSlot.LEFT_WING] = resolvePacked(k) }
                }
                definition.rightWingImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.wings[id to UnitImageSlot.RIGHT_WING] = resolvePacked(k) }
                }
                definition.arm1ImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.wings[id to UnitImageSlot.ARM1] = resolvePacked(k) }
                }
                definition.arm2ImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.wings[id to UnitImageSlot.ARM2] = resolvePacked(k) }
                }
                definition.slotOverlayImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.wings[id to UnitImageSlot.SLOT_OVERLAY] = resolvePacked(k) }
                }
                definition.beamImagePath?.let { path -> store.beamImages[path] = loadRepeatBeam(path) }
                definition.beamStartImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.beamImages[path] = resolvePacked(k) }
                }
                definition.beamEndImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.beamImages[path] = resolvePacked(k) }
                }
                definition.afterburnTrailImagePath?.let { path ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.trailImages[path] = resolvePacked(k) }
                }
            }
            for ((_, path) in resources.sharedEffects) {
                val np = norm(path)
                specialKeys.getOrPut(np) { ensurePackedKey(np) }
            }

            // Take the center only. The surrounding texels are also white on every side.
            val solid = Pixmap(5, 5, Pixmap.Format.RGBA8888)
            try {
                solid.setColor(1f, 1f, 1f, 1f)
                solid.fill()
                packer.pack("solid", solid)
            } finally {
                solid.dispose()
            }
            run {
                val atlas = packer.generateTextureAtlas(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest, false)
                store.unitAtlas = atlas
                store.white = TextureRegion(requireNotNull(atlas.findRegion("solid")), 2, 2, 1, 1)
                store.unitAtlasPageCount = atlas.textures.size
            }
            for (bind in pendingRegionBindings) bind()
            specialVisuals.loadResources(resources) { path ->
                val np = norm(path)
                val key = specialKeys[np] ?: (np to 1)
                resolvePacked(key)
            }
        } finally {
            packer.dispose()
        }
    }

    private fun computeShadowAlpha(pm: Pixmap): Float {
        var maxAlpha = 0
        for (y in 0 until pm.height) {
            for (x in 0 until pm.width) {
                val a = pm.getPixel(x, y) and 0xFF
                if (a > maxAlpha) maxAlpha = a
                if (maxAlpha >= 200) return 0.45f
            }
        }
        return 1f
    }

    private fun buildCompositeUnitIcons(
        resources: SandboxRenderResources,
        uiTheme: UiTheme,
        store: BattlefieldAtlasStore,
    ) {
        val rawCache = mutableMapOf<Pair<Path, Int>, CompositeUnitIconBuilder.RgbaBuffer?>()
        val loader: (Path, Int) -> CompositeUnitIconBuilder.RgbaBuffer? = { path, totalFrames ->
            val normPath = path.toAbsolutePath().normalize()
            rawCache.getOrPut(normPath to totalFrames) {
                val pm = Pixmap(Gdx.files.absolute(normPath.toString()))
                try {
                    val frames = totalFrames.coerceAtLeast(1)
                    val frameW = if (pm.width % frames == 0) pm.width / frames else pm.width
                    CompositeUnitIconBuilder.RgbaBuffer.fromPixmap(pm, 0, 0, frameW, pm.height)
                } finally {
                    pm.dispose()
                }
            }
        }
        val localPlayerRgb = resources.localPlayerId?.let { resources.playerColorRgb(it) } ?: MatchPlayerColors.PALETTE_RGB[0]
        val iconPacker = PixmapPacker(ICON_ATLAS_PAGE_SIZE, ICON_ATLAS_PAGE_SIZE, Pixmap.Format.RGBA8888, ATLAS_PADDING, true)
        val packedIconIds = ArrayList<String>(resources.units.size)
        try {
            for ((id, definition) in resources.units) {
                val layers = CompositeUnitIconBuilder.planLayers(definition, loader)
                val composed = CompositeUnitIconBuilder.compose(layers, localPlayerRgb, uiTheme.unitIconTuning) ?: continue
                val pixmap = CompositeUnitIconBuilder.toPixmap(composed)
                try {
                    if (pixmap.width <= ICON_ATLAS_PAGE_SIZE - 8 && pixmap.height <= ICON_ATLAS_PAGE_SIZE - 8) {
                        iconPacker.pack(id, pixmap)
                        packedIconIds.add(id)
                    } else {
                        val tex = Texture(pixmap).also {
                            it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
                            store.ownedTextures.add(it)
                        }
                        store.compositeUnitIcons[id] = TextureRegion(tex)
                    }
                } finally {
                    pixmap.dispose()
                }
            }
            if (packedIconIds.isNotEmpty()) {
                val atlas = iconPacker.generateTextureAtlas(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear, false)
                store.iconAtlas = atlas
                store.iconAtlasPageCount = atlas.textures.size
                for (id in packedIconIds) {
                    atlas.findRegion(id)?.let { store.compositeUnitIcons[id] = it }
                }
            }
        } finally {
            iconPacker.dispose()
        }
    }
}
