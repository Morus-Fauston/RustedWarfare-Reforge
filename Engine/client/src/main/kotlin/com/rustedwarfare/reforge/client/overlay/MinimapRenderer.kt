package com.rustedwarfare.reforge.client.overlay
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Deep module owning minimap layout geometry, incremental dirty-cell texture sync,
 * unit dot plotting, and camera viewport frame drawing (`ENG-P024-006`).
 */
internal class MinimapRenderer(
    private val resources: SandboxRenderResources,
    private val projection: MapProjection,
    private val atlases: BattlefieldAtlasStore,
    fullBattlefield: Boolean,
    private val onEnsureDynamicTileGidsLoaded: (Set<Int>) -> Unit = {},
) {
    private val initialBounds = if (fullBattlefield) SandboxGraphics.DESKTOP_MINIMAP_AREA else MapArea(752.0, 456.0, 176.0, 112.0)
    var minimapWellArea: MapArea = initialBounds
        private set
    val minimap = Minimap(
        projection.worldWidth,
        projection.worldHeight,
        Minimap.fitCentered(initialBounds, projection.worldWidth, projection.worldHeight),
    )

    private var minimapPixmap: Pixmap? = null
    private var minimapTexture: Texture? = null
    private var minimapSync: MinimapTextureSync? = null
    private val strategicCircleScratch = FloatArray(72 * 4)
    private var lastScreenW: Int = 0
    private var lastScreenH: Int = 0
    private var lastStageW: Float = 0f
    private var lastStageH: Float = 0f
    private var lastDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP
    private var lastSafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO
    private var lastPlayableRevision: Long = Long.MIN_VALUE
    private var lastActiveMinCol: Int = -1
    private var lastActiveMinRow: Int = -1
    private var lastActiveMaxCol: Int = -1
    private var lastActiveMaxRow: Int = -1

    private val resourcePoolFlags: BooleanArray = run {
        val count = resources.widthTiles * resources.heightTiles
        BooleanArray(count) { index ->
            val layers = resources.visualLayers
            layers.any { layer ->
                val clean = layer.cleanGidAt(index)
                val atlas = TilesetAtlasResolver.ownerOf(resources.tileSets, clean)
                atlas != null && (clean - atlas.firstGid) in atlas.resourcePoolTileIds
            }
        }
    }

    val lastScanCellVisits: Int
        get() = minimapSync?.lastScanCellVisits ?: 0

    fun updateAspect(
        screenWidth: Int,
        screenHeight: Int,
        stageWidth: Float,
        stageHeight: Float,
        minimapDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ) {
        if (screenWidth <= 0 || screenHeight <= 0 || stageWidth <= 0f || stageHeight <= 0f) return
        lastScreenW = screenWidth
        lastScreenH = screenHeight
        lastStageW = stageWidth
        lastStageH = stageHeight
        lastDock = minimapDock
        lastSafeInsets = safeInsets
        recomputeAspectLayout()
    }

    private fun recomputeAspectLayout() {
        val activeW = minimap.viewWidth.coerceAtLeast(1.0)
        val activeH = minimap.viewHeight.coerceAtLeast(1.0)
        if (lastScreenW <= 0 || lastScreenH <= 0 || lastStageW <= 0f || lastStageH <= 0f) {
            minimap.updateArea(Minimap.fitCentered(minimapWellArea, activeW, activeH))
            return
        }
        val pxPerUnitX = lastScreenW.toDouble() / lastStageW.toDouble()
        val pxPerUnitY = lastScreenH.toDouble() / lastStageH.toDouble()
        val sideW = UiTokens.SIDEBAR_WIDTH.coerceAtMost(
            (lastStageW - lastSafeInsets.left.coerceAtLeast(0f) - lastSafeInsets.right.coerceAtLeast(0f) - UiTokens.SCREEN_MARGIN * 2f).coerceAtLeast(160f),
        )
        // Keep the minimap well height synchronized with HudSidebarProjection (full map world dims)
        // so dynamic active AABB aspect changes never intrude into the credits bar below the well.
        val wellH = HudSidebarProjection.minimapHeightRef(projection.worldWidth, projection.worldHeight, sideW)
        val rect = HudOverlayLayoutEngine.computeMinimapRect(lastStageW, lastStageH, sideW, wellH, lastDock, lastSafeInsets)
        val wellBounds = MapArea(
            left = rect.x.toDouble(),
            bottom = rect.y.toDouble(),
            width = rect.width.toDouble(),
            height = rect.height.toDouble(),
        )
        minimapWellArea = wellBounds
        minimap.updateArea(Minimap.fitCentered(wellBounds, activeW, activeH, pxPerUnitX, pxPerUnitY))
    }

    internal fun syncPlayableZoneWindow(frame: SandboxFrame) {
        val pz = frame.observation.playableZone?.takeIf { !it.isFullOpen }
        val rev = pz?.revision ?: -1L
        val minC = pz?.activeMinCol ?: 0
        val minR = pz?.activeMinRow ?: 0
        val maxC = pz?.activeMaxCol ?: (resources.widthTiles - 1).coerceAtLeast(0)
        val maxR = pz?.activeMaxRow ?: (resources.heightTiles - 1).coerceAtLeast(0)
        if (rev == lastPlayableRevision &&
            minC == lastActiveMinCol && minR == lastActiveMinRow &&
            maxC == lastActiveMaxCol && maxR == lastActiveMaxRow
        ) {
            return
        }
        lastPlayableRevision = rev
        lastActiveMinCol = minC
        lastActiveMinRow = minR
        lastActiveMaxCol = maxC
        lastActiveMaxRow = maxR
        val winMinX = minC.toDouble() * resources.tileWidth
        val winMinY = minR.toDouble() * resources.tileHeight
        val winW = ((maxC - minC + 1).coerceAtLeast(1)).toDouble() * resources.tileWidth
        val winH = ((maxR - minR + 1).coerceAtLeast(1)).toDouble() * resources.tileHeight
        minimap.updateActiveWorldWindow(winMinX, winMinY, winW, winH)
        recomputeAspectLayout()
    }

    private fun ensureMinimapSync(): MinimapTextureSync = minimapSync ?: MinimapTextureSync(
        widthTiles = resources.widthTiles,
        heightTiles = resources.heightTiles,
        visualLayers = resources.visualLayers,
        tileColors = atlases.tileAverageColors,
        resourcePoolFlags = resourcePoolFlags,
    ).also { minimapSync = it }

    private fun syncMinimapTexture(frame: SandboxFrame): Texture? {
        val w = resources.widthTiles
        val h = resources.heightTiles
        if (w <= 0 || h <= 0) return null
        val deltas = frame.observation.tileDeltas
        if (deltas.isNotEmpty()) {
            val missing = LinkedHashSet<Int>()
            for (d in deltas) {
                for (raw in intArrayOf(d.groundGid, d.detailsGid, d.details2Gid, d.itemsGid)) {
                    val clean = com.rustedwarfare.reforge.core.content.GroundRules.stripFlipFlags(raw)
                    if (clean != 0 && clean !in atlases.tileAverageColors) missing.add(clean)
                }
            }
            if (missing.isNotEmpty()) onEnsureDynamicTileGidsLoaded(missing)
        }
        val pixmap = minimapPixmap ?: Pixmap(w, h, Pixmap.Format.RGBA8888).also {
            it.blending = Pixmap.Blending.None
            it.setColor(0f, 0f, 0f, 1f)
            it.fill()
            minimapPixmap = it
        }
        val syncer = ensureMinimapSync()
        val dirty = syncer.sync(frame) { col, row, rgba ->
            pixmap.drawPixel(col, row, rgba)
        }
        val tex = minimapTexture
        if (tex == null) {
            return Texture(pixmap).also {
                it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
                atlases.ownedTextures += it
                minimapTexture = it
            }
        }
        if (dirty) {
            tex.draw(pixmap, 0, 0)
        }
        return tex
    }

    private val markers = MarkerGeometry()

    fun drawMinimap(
        shapes: ShapeRenderer,
        frame: SandboxFrame,
        batch: SpriteBatch? = null,
        pulseWorld: com.rustedwarfare.reforge.core.sim.Position? = null,
        pulseProgress: Float = -1f,
        holdWorld: com.rustedwarfare.reforge.core.sim.Position? = null,
        holdProgress: Float = -1f,
        colorMode: MinimapColorMode = MinimapColorMode.FACTION,
        viewerPlayerId: String? = null,
        isAlliedProvider: (String) -> Boolean = { false },
        strategicProjections: List<MinimapStrategicProjection> = emptyList(),
    ) {
        syncPlayableZoneWindow(frame)
        val area = minimap.area
        val well = minimapWellArea
        val activePz = frame.observation.playableZone?.takeIf { !it.isFullOpen }
        if (batch != null) {
            val tex = syncMinimapTexture(frame)
            val white = atlases.white
            batch.begin()
            batch.color = Color.BLACK
            batch.draw(white, well.left.toFloat(), well.bottom.toFloat(), well.width.toFloat(), well.height.toFloat())
            if (tex != null) {
                batch.color = Color.WHITE
                if (activePz != null) {
                    val srcX = activePz.activeMinCol.coerceIn(0, (resources.widthTiles - 1).coerceAtLeast(0))
                    val srcY = activePz.activeMinRow.coerceIn(0, (resources.heightTiles - 1).coerceAtLeast(0))
                    val srcW = (activePz.activeMaxCol - activePz.activeMinCol + 1).coerceIn(1, (resources.widthTiles - srcX).coerceAtLeast(1))
                    val srcH = (activePz.activeMaxRow - activePz.activeMinRow + 1).coerceIn(1, (resources.heightTiles - srcY).coerceAtLeast(1))
                    batch.draw(
                        tex,
                        area.left.toFloat(),
                        area.bottom.toFloat(),
                        area.width.toFloat(),
                        area.height.toFloat(),
                        srcX,
                        srcY,
                        srcW,
                        srcH,
                        false,
                        false,
                    )
                } else {
                    batch.draw(tex, area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
                }
            }
            val units = frame.observation.units
            var lastRgb = Int.MIN_VALUE
            for (i in 0 until units.size) {
                val unit = units[i]
                if (!unit.alive || unit.attachment != null) continue
                val rgb = resolveUnitDotRgb(
                    unitOwnerId = unit.ownerPlayerId,
                    viewerPlayerId = viewerPlayerId,
                    isAllied = isAlliedProvider(unit.ownerPlayerId),
                    colorMode = colorMode,
                    factionRgb = resources.playerColorRgb(unit.ownerPlayerId),
                )
                if (rgb != lastRgb) {
                    batch.setColor(
                        ((rgb ushr 16) and 0xFF) / 255f,
                        ((rgb ushr 8) and 0xFF) / 255f,
                        (rgb and 0xFF) / 255f,
                        1f,
                    )
                    lastRgb = rgb
                }
                batch.draw(white, minimap.x(unit.position.x) - 2f, minimap.y(unit.position.y) - 2f, 4f, 4f)
            }
            if (frame.observation.markers.isNotEmpty()) markers.minimap(batch, white, frame.observation, minimap)
            batch.color = Color.WHITE
            batch.end()
        } else {
            val view = minimap.frame(frame)
            shapes.begin(ShapeRenderer.ShapeType.Filled)
            shapes.color = Color.BLACK
            shapes.rect(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
            val width = (area.width / resources.widthTiles).toFloat()
            val height = (area.height / resources.heightTiles).toFloat()
            for (cell in view.terrain) {
                if (!cell.known) continue
                val index = cell.row * resources.widthTiles + cell.column
                val rgba = TerrainTileColorSampler.compositeCellRgb(
                    cellIndex = index,
                    groundGid = cell.gid ?: 0,
                    visualLayers = resources.visualLayers,
                    tileColors = atlases.tileAverageColors,
                    isResourcePool = index in resourcePoolFlags.indices && resourcePoolFlags[index],
                )
                val finalRgba = if (cell.visible) rgba else TerrainTileColorSampler.darkenRgba(rgba, 0.45f)
                shapes.setColor(
                    ((finalRgba ushr 24) and 0xFF) / 255f,
                    ((finalRgba ushr 16) and 0xFF) / 255f,
                    ((finalRgba ushr 8) and 0xFF) / 255f,
                    1f,
                )
                shapes.rect(
                    minimap.x(cell.column.toDouble() * resources.tileWidth),
                    minimap.y((cell.row + 1.0) * resources.tileHeight),
                    width,
                    height,
                )
            }
            for (unit in view.units) {
                val rgb = resolveUnitDotRgb(
                    unitOwnerId = unit.owner,
                    viewerPlayerId = viewerPlayerId,
                    isAllied = isAlliedProvider(unit.owner),
                    colorMode = colorMode,
                    factionRgb = resources.playerColorRgb(unit.owner),
                )
                shapes.setColor(
                    ((rgb ushr 16) and 0xFF) / 255f,
                    ((rgb ushr 8) and 0xFF) / 255f,
                    (rgb and 0xFF) / 255f,
                    1f,
                )
                shapes.rect(minimap.x(unit.position.x) - 2f, minimap.y(unit.position.y) - 2f, 4f, 4f)
            }
            shapes.end()
        }
        shapes.begin(ShapeRenderer.ShapeType.Line)
        // Clipped strategic facility range/sight projections inside minimap viewport
        if (strategicProjections.isNotEmpty() && minimap.viewWidth > 0.0 && area.width > 2.0 && area.height > 2.0) {
            val scaleX = (area.width / minimap.viewWidth).toFloat()
            val minX = area.left.toFloat() + 1f
            val minY = area.bottom.toFloat() + 1f
            val maxX = (area.left + area.width).toFloat() - 1f
            val maxY = (area.bottom + area.height).toFloat() - 1f
            for (pi in 0 until strategicProjections.size) {
                val proj = strategicProjections[pi]
                val cx = minimap.x(proj.center.x)
                val cy = minimap.y(proj.center.y)
                val rPx = (proj.radiusWorld * scaleX).toFloat()
                if (rPx <= 1.5f) continue
                when (proj.kind) {
                    SemanticRangeKind.GROUND_GENERAL -> shapes.setColor(0.95f, 0.84f, 0.56f, 0.85f)
                    SemanticRangeKind.AIR_ONLY -> shapes.setColor(0.30f, 0.82f, 1.00f, 0.85f)
                    SemanticRangeKind.SEA_ASW_ONLY -> shapes.setColor(0.28f, 0.54f, 0.98f, 0.85f)
                    SemanticRangeKind.SIGHT_RECON -> shapes.setColor(0.84f, 0.89f, 0.94f, 0.70f)
                    SemanticRangeKind.REPAIR_SUPPORT -> shapes.setColor(0.42f, 0.88f, 0.96f, 0.80f)
                }
                val count = TacticalRangeClassifier.clippedCircleSegmentsInto(
                    cx = cx,
                    cy = cy,
                    radiusPx = rPx,
                    minX = minX,
                    minY = minY,
                    maxX = maxX,
                    maxY = maxY,
                    outCoords = strategicCircleScratch,
                    segments = 72,
                    dashed = proj.dashed,
                )
                var si = 0
                while (si + 3 < count) {
                    shapes.line(
                        strategicCircleScratch[si],
                        strategicCircleScratch[si + 1],
                        strategicCircleScratch[si + 2],
                        strategicCircleScratch[si + 3],
                    )
                    si += 4
                }
            }
        }
        val bfRight = projection.mapArea.left + (projection.mapArea.width - projection.sidebarRightInset.coerceAtLeast(0.0)).coerceAtLeast(1.0)
        val topLeft = checkNotNull(projection.clippedWorld(projection.mapArea.left, projection.mapArea.bottom + projection.mapArea.height))
        val bottomRight = checkNotNull(projection.clippedWorld(bfRight, projection.mapArea.bottom))
        val vx1 = minimap.x(topLeft.x).coerceIn(area.left.toFloat() + 1f, (area.left + area.width).toFloat() - 2f)
        val vx2 = minimap.x(bottomRight.x).coerceIn(vx1 + 1f, (area.left + area.width).toFloat() - 1f)
        val vy1 = minimap.y(bottomRight.y).coerceIn(area.bottom.toFloat() + 1f, (area.bottom + area.height).toFloat() - 2f)
        val vy2 = minimap.y(topLeft.y).coerceIn(vy1 + 1f, (area.bottom + area.height).toFloat() - 1f)
        shapes.setColor(0.95f, 0.98f, 0.96f, 1f)
        shapes.rect(vx1, vy1, vx2 - vx1, vy2 - vy1)
        if (holdWorld != null && holdProgress > 0f) {
            val hx = minimap.x(holdWorld.x).coerceIn(area.left.toFloat() + 2f, (area.left + area.width).toFloat() - 2f)
            val hy = minimap.y(holdWorld.y).coerceIn(area.bottom.toFloat() + 2f, (area.bottom + area.height).toFloat() - 2f)
            val radius = 4f + 8f * holdProgress.coerceIn(0f, 1f)
            shapes.setColor(0.90f, 0.67f, 0.18f, 1f)
            shapes.circle(hx, hy, radius, 16)
        }
        if (pulseWorld != null && pulseProgress in 0f..1f) {
            val px = minimap.x(pulseWorld.x).coerceIn(area.left.toFloat() + 2f, (area.left + area.width).toFloat() - 2f)
            val py = minimap.y(pulseWorld.y).coerceIn(area.bottom.toFloat() + 2f, (area.bottom + area.height).toFloat() - 2f)
            val radius = 3f + 16f * pulseProgress
            shapes.setColor(0.86f, 0.35f, 0.13f, (1f - pulseProgress).coerceIn(0f, 1f))
            shapes.circle(px, py, radius, 20)
        }
        shapes.end()
    }

    fun dispose(): Exception? {
        var failure: Exception? = null
        minimapPixmap?.let { pm ->
            try { pm.dispose() } catch (error: Exception) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        minimapPixmap = null
        minimapTexture = null
        minimapSync = null
        return failure
    }

    companion object {
        const val FRIEND_FOE_SELF_RGB: Int = 0x2EEA62
        const val FRIEND_FOE_ALLY_RGB: Int = 0x3A9BFF
        const val FRIEND_FOE_ENEMY_RGB: Int = 0xF23C3C
        const val FRIEND_FOE_NEUTRAL_RGB: Int = 0xC8D0D8
        const val COLORBLIND_FRIEND_FOE_SELF_RGB: Int = 0x009E73
        const val COLORBLIND_FRIEND_FOE_ALLY_RGB: Int = 0x56B4E9
        const val COLORBLIND_FRIEND_FOE_ENEMY_RGB: Int = 0xD55E00

        fun resolveUnitDotRgb(
            unitOwnerId: String,
            viewerPlayerId: String?,
            isAllied: Boolean,
            colorMode: MinimapColorMode,
            factionRgb: Int,
        ): Int {
            if (colorMode == MinimapColorMode.FACTION || viewerPlayerId == null) return factionRgb
            if (MatchPlayerColors.isNeutralPlayer(unitOwnerId)) return FRIEND_FOE_NEUTRAL_RGB
            val cb = MatchPlayerColors.colorblindModeEnabled
            if (unitOwnerId == viewerPlayerId) return if (cb) COLORBLIND_FRIEND_FOE_SELF_RGB else FRIEND_FOE_SELF_RGB
            if (isAllied) return if (cb) COLORBLIND_FRIEND_FOE_ALLY_RGB else FRIEND_FOE_ALLY_RGB
            return if (cb) COLORBLIND_FRIEND_FOE_ENEMY_RGB else FRIEND_FOE_ENEMY_RGB
        }
    }
}
