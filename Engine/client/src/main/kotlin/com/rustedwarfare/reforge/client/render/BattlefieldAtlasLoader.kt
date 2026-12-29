package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.content.SpriteStrip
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
    var dynamic: ModAtlasBindings? = null
    val special = mutableMapOf<Path, TextureRegion>()
    val extraAtlases = mutableListOf<TextureAtlas>()
    val strips = mutableMapOf<SpriteStrip, Array<TextureRegion>>()
    val bodies = mutableMapOf<String, Array<TextureRegion>>()
    val decoded = mutableSetOf<Path>()
    var loadMissing: ((String) -> Unit)? = null

    fun ensure(id: String, batch: com.badlogic.gdx.graphics.g2d.SpriteBatch? = null) {
        val load = loadMissing ?: return
        if (id in units) {
            dynamic?.touch(id)
            return
        }
        batch?.flush()
        load(id)
    }

    lateinit var spark: TextureRegion
    var bursts: Array<Array<TextureRegion>> = emptyArray()
    lateinit var white: TextureRegion
    var unitAtlas: TextureAtlas? = null
    var iconAtlas: TextureAtlas? = null
    var unitAtlasPageCount: Int = 0
    var iconAtlasPageCount: Int = 0
    var standaloneEntityTextureCount: Int = 0
    var shadowPixmapDecodeCount: Int = 0
    var loadedTerrainTextureCount: Int = 0

    // The initial stage shares a store with unit sprites. Retire only terrain allocations.
    private val terrainTextures = mutableSetOf<Texture>()

    fun trackTiles(start: Int) {
        for (i in start until ownedTextures.size) terrainTextures.add(ownedTextures[i])
    }

    fun releaseTiles(): Exception? {
        var error: Exception? = null
        for (texture in terrainTextures) {
            try { texture.dispose() } catch (failure: Exception) {
                if (error == null) error = failure else error.addSuppressed(failure)
            }
        }
        ownedTextures.removeAll(terrainTextures)
        terrainTextures.clear()
        tileByGid = emptyArray()
        loadedTerrainTextureCount = 0
        tiles.clear()
        tileAverageColors.clear()
        return error
    }

    fun dispose(): Exception? {
        var failure: Exception? = null
        try { dynamic?.close() } catch (error: Exception) { failure = error }
        dynamic = null
        special.clear()
        terrainTextures.clear()
        ownedTextures.forEach { texture ->
            try { texture.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        unitAtlas?.let { atlas ->
            try { atlas.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        iconAtlas?.let { atlas ->
            try { atlas.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        for (atlas in extraAtlases) {
            try { atlas.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        extraAtlases.clear()
        bodies.clear()
        strips.clear()
        bursts = emptyArray()
        decoded.clear()
        loadMissing = null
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


    fun loadAll(
        resources: SandboxRenderResources,
        root: Path,
        activeGids: Set<Int>,
        uiTheme: UiTheme,
        specialVisuals: UnitSpecialVisualRenderer,
        store: BattlefieldAtlasStore,
    ) {
        loadTilesIntoStore(resources, root, activeGids, store)
        loadEntityAtlas(resources, specialVisuals, store)
        buildCompositeUnitIcons(resources, uiTheme, store)
        if (resources.units.values.any { !it.preload }) {
            val dynamic = ModAtlasBindings(store, resources, specialVisuals) { group, part ->
                loadEntityAtlas(group, specialVisuals, part, dynamic = true)
                buildCompositeUnitIcons(group, uiTheme, part, dynamic = true)
            }
            store.dynamic = dynamic
            store.loadMissing = dynamic::load
            dynamic.loadSpawns()
        }
    }

    /** Loads ONLY terrain tiles into a sub-world's isolated [BattlefieldAtlasStore] (zero duplicate entity/icon atlases). */
    fun loadTilesOnly(
        resources: SandboxRenderResources,
        root: Path,
        activeGids: Set<Int>,
        store: BattlefieldAtlasStore,
        sharedWhite: TextureRegion,
    ) {
        store.white = sharedWhite
        loadTilesIntoStore(resources, root, activeGids, store)
    }

    // Generated on the atlas page with a transparent gutter around each frame.
    private fun packBursts(packer: PixmapPacker) {
        val pixels = Pixmap(32*18,4*18,Pixmap.Format.RGBA8888)
        try {
            for (kind in 0..3) for (frame in 0..31) for (y in 0..15) for (x in 0..15) {
                val dx = x - 7.5f
                val dy = y - 7.5f
                val radius = kotlin.math.hypot(dx,dy)
                val progress = frame/31f
                val size = 2f + 5f*progress
                val alpha = when (kind) {
                    0 -> 1f - radius/size
                    1 -> 1f - kotlin.math.abs(radius-size)*.72f
                    2 -> 1f - radius/(size + com.badlogic.gdx.math.MathUtils.sinDeg(72f*(x+y+frame)))
                    else -> 1f - minOf(kotlin.math.abs(dx),kotlin.math.abs(dy)) - radius/(size*1.5f)
                }.coerceIn(0f,1f)
                pixels.drawPixel(frame*18+x+1,kind*18+y+1,0xffffff00.toInt() or (alpha*255).toInt())
            }
            packer.pack("bursts",pixels)
        } finally { pixels.dispose() }
    }

    private fun loadTilesIntoStore(
        resources: SandboxRenderResources,
        root: Path,
        activeGids: Set<Int>,
        store: BattlefieldAtlasStore,
    ) {
        val start = store.ownedTextures.size
        if (resources.tileSets.all { it.tileCount != Int.MAX_VALUE }) {
            loadParsedTiles(resources, activeGids, store)
        } else {
            loadLegacyTiles(resources, root, store)
        }
        for (gid in activeGids) {
            if (!store.tiles.containsKey(gid)) {
                ensureFallbackTileForGid(gid, resources, store)
            }
            require(store.tiles.containsKey(gid)) { "Missing tile image for gid=$gid" }
        }
        store.trackTiles(start)
        val maxGid = store.tiles.keys.maxOrNull() ?: 0
        if (maxGid in 1..65536) {
            val arr = arrayOfNulls<TextureRegion>(maxGid + 1)
            for ((k, v) in store.tiles) {
                if (k in 0..maxGid) arr[k] = v
            }
            store.tileByGid = arr
        }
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
                    val embedded = definition.embeddedImageBytes
                    val pixmap = if (embedded != null) {
                        Pixmap(embedded, 0, embedded.size)
                    } else if (java.nio.file.Files.isRegularFile(normalizedPath)) {
                        Pixmap(Gdx.files.absolute(normalizedPath.toString()))
                    } else {
                        synthesizeBiomeFallbackPixmap(definition, resources.tileWidth, resources.tileHeight)
                    }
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
                val layout = TilesetAtlasResolver.computeAtlasGridLayout(
                    textureWidth = cached.pixmap.width,
                    textureHeight = cached.pixmap.height,
                    pixelTileWidth = definition.pixelTileWidth,
                    pixelTileHeight = definition.pixelTileHeight,
                    margin = definition.margin,
                    spacing = definition.spacing,
                    declaredColumns = definition.columns,
                    tileCount = definition.tileCount,
                    isPlaceholderFallback = definition.isPlaceholderFallback,
                )
                val isMisc = !definition.isPlaceholderFallback &&
                    (definition.name.equals("misc", ignoreCase = true) ||
                        definition.imageSource.replace('\\', '/').substringAfterLast('/').equals("misc.png", ignoreCase = true))
                for (index in 0 until definition.tileCount) {
                    val gid = definition.firstGid + index
                    if (activeGids.isNotEmpty() && gid !in activeGids) continue
                    val isMiscRandomTreeMarker = isMisc && index == 9 && definition.tileCount > 10 &&
                        (10 / layout.effectiveCols) < layout.availRows
                    val rect = TilesetAtlasResolver.sliceTileRect(
                        layout = layout,
                        localIndex = index,
                        overrideIndex = if (isMiscRandomTreeMarker) 10 else null,
                    )
                    store.tiles[gid] = TextureRegion(cached.texture, rect.x, rect.y, rect.width, rect.height)
                    store.tileAverageColors[gid] = TerrainTileColorSampler.samplePixmapTile(
                        cached.pixmap, rect.x, rect.y, rect.width, rect.height,
                    )
                }
            }
        } finally {
            uploaded.values.forEach { it.pixmap.dispose() }
        }
    }

    private fun synthesizeBiomeFallbackPixmap(
        definition: VisualTileAtlas,
        tileWidth: Int,
        tileHeight: Int,
    ): Pixmap {
        val tw = definition.pixelTileWidth.coerceAtLeast(tileWidth).coerceAtLeast(8)
        val th = definition.pixelTileHeight.coerceAtLeast(tileHeight).coerceAtLeast(8)
        val cols = definition.columns.takeIf { it > 0 } ?: 4
        val count = definition.tileCount.coerceIn(1, 256)
        val rows = ((count + cols - 1) / cols).coerceIn(1, 64)
        val w = (cols * tw).coerceAtMost(2048)
        val h = (rows * th).coerceAtMost(2048)
        val label = "${definition.name} ${definition.imageSource}".lowercase(java.util.Locale.ROOT)
        val (baseRgb, borderRgb) = when {
            "deep_water" in label -> 0x1D4463 to 0x16354E
            "water" in label || "sea" in label || "ocean" in label -> 0x2B5E82 to 0x234E6D
            "sand" in label || "desert" in label -> 0x9C8A58 to 0x85754A
            "snow" in label || "ice" in label -> 0xA8B5BF to 0x8D9CA8
            "lava" in label || "volcan" in label -> 0x8C3B22 to 0x6E2C18
            "cliff" in label || "mountain" in label || "ridge" in label || "rock" in label -> 0x5B615A to 0x434843
            "dirt" in label || "mud" in label -> 0x6B583F to 0x584732
            else -> 0x45633D to 0x3A5433
        }
        val pm = Pixmap(w, h, Pixmap.Format.RGBA8888)
        pm.blending = Pixmap.Blending.None
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val shade = (((r * 7 + c * 13) % 5) - 2) * 4
                val fill = adjustRgba(baseRgb, shade)
                val edge = adjustRgba(borderRgb, shade)
                val x0 = c * tw
                val y0 = r * th
                for (py in 0 until th) {
                    val yy = y0 + py
                    if (yy >= h) continue
                    for (px in 0 until tw) {
                        val xx = x0 + px
                        if (xx >= w) continue
                        pm.drawPixel(xx, yy, if (px == 0 || py == 0) edge else fill)
                    }
                }
            }
        }
        return pm
    }

    private fun adjustRgba(rgb: Int, delta: Int): Int {
        val r = (((rgb ushr 16) and 0xFF) + delta).coerceIn(0, 255)
        val g = (((rgb ushr 8) and 0xFF) + delta).coerceIn(0, 255)
        val b = ((rgb and 0xFF) + delta).coerceIn(0, 255)
        return (r shl 24) or (g shl 16) or (b shl 8) or 0xFF
    }

    private fun ensureFallbackTileForGid(
        gid: Int,
        resources: SandboxRenderResources,
        store: BattlefieldAtlasStore,
    ) {
        val tw = resources.tileWidth.coerceAtLeast(8)
        val th = resources.tileHeight.coerceAtLeast(8)
        val pm = Pixmap(tw, th, Pixmap.Format.RGBA8888)
        try {
            pm.blending = Pixmap.Blending.None
            val baseRgb = when (gid % 4) {
                0 -> 0x5B615A
                2 -> 0x2B5E82
                3 -> 0x6B583F
                else -> 0x45633D
            }
            val fill = adjustRgba(baseRgb, 0)
            val edge = adjustRgba(baseRgb, -14)
            for (y in 0 until th) for (x in 0 until tw) {
                pm.drawPixel(x, y, if (x == 0 || y == 0) edge else fill)
            }
            val tex = Texture(pm).also {
                store.ownedTextures += it
                it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
            }
            store.loadedTerrainTextureCount++
            store.tiles[gid] = TextureRegion(tex, 0, 0, tw, th)
            store.tileAverageColors[gid] = TerrainTileColorSampler.samplePixmapTile(pm, 0, 0, tw, th)
        } finally {
            pm.dispose()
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

    fun loadPreview(resources: SandboxRenderResources, projection: MapProjection, store: BattlefieldAtlasStore) {
        loadEntityAtlas(resources, UnitSpecialVisualRenderer(projection), store, dynamic = true)
    }

    private fun loadEntityAtlas(
        resources: SandboxRenderResources,
        specialVisuals: UnitSpecialVisualRenderer,
        store: BattlefieldAtlasStore,
        dynamic: Boolean = false,
    ) {
        val page = if (!dynamic) ATLAS_PAGE_SIZE else if (resources.units.values.any { it.visuals?.effects?.isNotEmpty() == true }) 1024 else 256
        var current: TextureAtlas? = null
        val packer = PixmapPacker(page, page, Pixmap.Format.RGBA8888, ATLAS_PADDING, true)
        val packedKeys = LinkedHashMap<Pair<Path, Int>, String>()
        val standaloneFallback = LinkedHashMap<Pair<Path, Int>, TextureRegion>()
        val shadowAlphaByPath = LinkedHashMap<Path, Float>()
        val repeatBeamByPath = LinkedHashMap<Path, TextureRegion>()
        val pendingRegionBindings = ArrayList<() -> Unit>(resources.units.size * 4)
        var nextKeySeq = 0

        fun norm(path: Path): Path = path.toAbsolutePath().normalize()

        val decoder = SpriteDecoder()
        fun rawRegion(key: Pair<Path, Int>): TextureRegion {
            standaloneFallback[key]?.let { return it }
            val regionName = requireNotNull(packedKeys[key]) { "Missing packed region for $key" }
            return requireNotNull(current?.findRegion(regionName)) { "Missing TextureAtlas region $regionName" }
        }

        fun resolvePacked(key: Pair<Path, Int>): TextureRegion {
            val region = rawRegion(key)
            return decoder.sizes[key]?.logical(region) ?: region
        }

        fun ensurePackedKey(path: Path, totalFrames: Int = 1, computeShadow: Boolean = false): Pair<Path, Int> {
            val np = norm(path)
            val key = np to totalFrames
            if (key in packedKeys || key in standaloneFallback) {
                if (computeShadow && np !in shadowAlphaByPath) {
                    val pm = decoder.load(np, totalFrames)
                    try {
                        store.shadowPixmapDecodeCount++
                        shadowAlphaByPath[np] = computeShadowAlpha(pm)
                    } finally {
                        pm.dispose()
                    }
                }
                return key
            }
            store.decoded.add(np)
            val pm = decoder.load(np, totalFrames)
            try {
                require(pm.width % totalFrames == 0) { "Invalid unit image frames: $path" }
                if (computeShadow && np !in shadowAlphaByPath) {
                    store.shadowPixmapDecodeCount++
                    shadowAlphaByPath[np] = computeShadowAlpha(pm)
                }
                if (pm.width <= page - 8 && pm.height <= page - 8) {
                    val regionName = "r${nextKeySeq++}"
                    packer.pack(regionName, pm)
                    packedKeys[key] = regionName
                } else {
                    val tex = Texture(pm).also {
                        it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
                        store.ownedTextures += it
                        store.standaloneEntityTextureCount++
                    }
                    standaloneFallback[key] = TextureRegion(tex)
                }
            } finally {
                pm.dispose()
            }
            return key
        }

        fun loadRepeatBeam(path: Path): TextureRegion {
            val np = norm(path)
            return repeatBeamByPath.getOrPut(np) {
                val pixels = decoder.load(np)
                val tex = try { Texture(pixels).also { store.ownedTextures += it } } finally { pixels.dispose() }
                tex.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.Repeat)
                store.standaloneEntityTextureCount++
                decoder.sizes.getValue(np to 1).logical(TextureRegion(tex))
            }
        }

        try {
            val specialKeys = LinkedHashMap<Path, Pair<Path, Int>>()
            for ((id, definition) in resources.units) {
                if (!definition.preload) continue
                fun bind(strip: SpriteStrip) {
                    if (strip in store.strips) return
                    val key = ensurePackedKey(strip.path, strip.columns)
                    pendingRegionBindings.add {
                        store.strips.getOrPut(strip) {
                            val region = rawRegion(key)
                            val width = region.regionWidth / strip.columns
                            val rows = strip.frames / strip.columns
                            val size = decoder.sizes.getValue(key)
                            Array(strip.frames) { index ->
                                val row = index / strip.columns
                                val y = row * region.regionHeight / rows
                                val height = (row + 1) * region.regionHeight / rows - y
                                val cell = if (strip.frames == 1) region else TextureRegion(region,
                                    index % strip.columns * width,y,width,height.coerceAtLeast(1))
                                if (rows == 1 || size.factor == 1) size.logical(cell)
                                else object : TextureRegion(cell) {
                                    override fun getRegionWidth() = size.logicalFrame.width
                                    override fun getRegionHeight() = size.logicalFrame.height / rows
                                }
                            }
                        }
                    }
                }
                val columns = definition.totalFrames
                val rows = definition.visuals?.sheet?.takeIf { it.columns == columns }?.rows ?: 1
                val body = SpriteStrip(definition.imagePath,columns*rows,columns)
                bind(body)
                pendingRegionBindings.add {
                    val frames = store.strips.getValue(body)
                    store.bodies[id] = frames
                    store.units[id] = frames[0]
                }
                definition.visuals?.let { rig ->
                    rig.limbs.forEach { it.image?.let(::bind); it.joint?.let(::bind) }
                    rig.decals.forEach { layer -> layer.images.forEach(::bind) }
                    rig.effects.values.forEach { it.image?.let(::bind) }
                }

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
                definition.visuals?.actionIcons?.forEach { (name, path) ->
                    val k = ensurePackedKey(path)
                    pendingRegionBindings.add { store.compositeUnitIcons[actionSpriteKey(id, name)] = resolvePacked(k) }
                }
                definition.shadowImagePath?.takeUnless { definition.visuals?.autoShadow == true }?.let { path ->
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
            if (!dynamic) for ((_, path) in resources.sharedEffects) {
                val np = norm(path)
                specialKeys.getOrPut(np) { ensurePackedKey(np) }
            }

            if (resources.units.values.any { it.visuals != null }) {
                if (resources.units.values.any { rig -> rig.visuals?.effects?.values?.any {
                        it.image == null && it.sequence != null } == true }) packBursts(packer)
                val spark = Pixmap(16,16,Pixmap.Format.RGBA8888)
                try {
                    for (x in 0..15) for (y in 0..15) {
                        val a = (1f - kotlin.math.hypot(x-7.5f,y-7.5f)/8f).coerceAtLeast(0f)
                        spark.drawPixel(x,y,0xffffff00.toInt() or (255*a*a).toInt())
                    }
                    packer.pack("spark",spark)
                } finally { spark.dispose() }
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
                current = atlas
                atlas.findRegion("spark")?.let { store.spark = it }
                atlas.findRegion("bursts")?.let { image ->
                    store.bursts = Array(4) { row -> Array(32) { frame ->
                        TextureRegion(image,frame*18+1,row*18+1,16,16)
                    } }
                }
                store.unitAtlas = atlas
                store.white = TextureRegion(requireNotNull(atlas.findRegion("solid")), 2, 2, 1, 1)
                store.unitAtlasPageCount += atlas.textures.size
            }
            for (bind in pendingRegionBindings) bind()
            for ((path, key) in specialKeys) store.special[path] = resolvePacked(key)
            if (!dynamic) specialVisuals.loadResources(resources) { store.special.getValue(norm(it)) }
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
        dynamic: Boolean = false,
    ) {
        val decoder = SpriteDecoder()
        val rawCache = mutableMapOf<Pair<Path, Int>, CompositeUnitIconBuilder.RgbaBuffer?>()
        val loader: (Path, Int) -> CompositeUnitIconBuilder.RgbaBuffer? = { path, totalFrames ->
            val normPath = path.toAbsolutePath().normalize()
            rawCache.getOrPut(normPath to totalFrames) {
                val pm = decoder.load(normPath, totalFrames)
                try {
                    val frames = totalFrames.coerceAtLeast(1)
                    val frameW = if (pm.width % frames == 0) pm.width / frames else pm.width
                    CompositeUnitIconBuilder.RgbaBuffer.fromPixmap(pm, 0, 0, frameW, pm.height)
                } finally {
                    pm.dispose()
                }
            }
        }
        val localPlayerRgb = resources.localPlayerId?.let { resources.playerColorRgb(it) } ?: MatchPlayerColors.activePaletteRgb()[0]
        val page = if (!dynamic) ICON_ATLAS_PAGE_SIZE else 128
        val iconPacker = PixmapPacker(page, page, Pixmap.Format.RGBA8888, ATLAS_PADDING, true)
        val packedIconIds = ArrayList<String>(resources.units.size)
        try {
            for ((id, definition) in resources.units) {
                if (!definition.preload) continue
                val layers = CompositeUnitIconBuilder.planLayers(definition, loader)
                val composed = CompositeUnitIconBuilder.compose(layers, localPlayerRgb, uiTheme.unitIconTuning) ?: continue
                val pixmap = CompositeUnitIconBuilder.toPixmap(composed)
                try {
                    if (pixmap.width <= page - 8 && pixmap.height <= page - 8) {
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
                store.iconAtlasPageCount += atlas.textures.size
                for (id in packedIconIds) {
                    atlas.findRegion(id)?.let { store.compositeUnitIcons[id] = it }
                }
            }
        } finally {
            iconPacker.dispose()
        }
    }
}
