package com.rustedwarfare.reforge.client.render
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.nio.file.Path
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.session.*

internal fun unitDrawOrder(units: List<UnitObservation>): List<UnitObservation> {
    fun layer(unit: UnitObservation): Int = when {
        unit.flightPose != null && unit.height > 0.0 -> 3
        !unit.alive -> 0
        unit.amphibiousJet?.surfacePresentation == false -> 1
        unit.amphibiousJet?.surfacePresentation == true || unit.flightPose != null -> 3
        else -> 2
    }
    val byId = units.associateBy { it.unitId }
    return units.sortedWith(compareBy({ unit ->
        val host = unit.attachment?.let { byId[it.parentUnitId] }
        layer(host ?: unit)
    }, { it.attachment != null }))
}

/**
 * Battlefield renderer facade coordinating [BattlefieldAtlasLoader], [TerrainCacheRenderer],
 * [MinimapRenderer], unit entity/beam batching, and [BattlefieldOverlayRenderer] (`ENG-P024-006`).
 */
internal class SandboxGraphics private constructor(
    private val resources: SandboxRenderResources,
    private val rootPath: Path,
    private val fullBattlefield: Boolean,
    private val uiTheme: UiTheme = UiTheme.DEFAULT,
    private val subWorldGroundGids: Map<String, IntArray> = emptyMap(),
) : AutoCloseable {
    val projection = MapProjection(
        resources.widthTiles.toDouble() * resources.tileWidth,
        resources.heightTiles.toDouble() * resources.tileHeight,
        if (fullBattlefield) MapArea(0.0, 0.0, 960.0, 640.0) else MapArea(16.0, 64.0, 704.0, 512.0),
        fillViewport = fullBattlefield,
    )
    internal val atlases = BattlefieldAtlasStore()
    private val subWorldSlots = LinkedHashMap<String, SubWorldRenderSlot>()
    private var activeSubWorldId: String = resources.defaultWorldId
    private var terrainRenderer = TerrainCacheRenderer(resources, projection, atlases) { missing ->
        ensureDynamicTileGidsLoaded(resources, atlases, missing)
    }
    private var minimapRenderer = MinimapRenderer(resources, projection, atlases, fullBattlefield) { missing ->
        ensureDynamicTileGidsLoaded(resources, atlases, missing)
    }

    init {
        subWorldSlots[activeSubWorldId] = SubWorldRenderSlot(
            activeSubWorldId, resources, atlases, terrainRenderer, minimapRenderer, false,
        )
    }

    internal fun retireStages(ids: Set<String>) {
        for (id in ids) {
            check(id != activeSubWorldId)
            subWorldSlots.remove(id)?.release()?.let { throw it }
        }
    }

    private fun ensureDynamicTileGidsLoaded(
        targetResources: SandboxRenderResources,
        store: BattlefieldAtlasStore,
        missingGids: Set<Int>,
    ) {
        if (missingGids.isEmpty() || Gdx.gl == null) return
        val actuallyMissing = missingGids.filterTo(LinkedHashSet()) { it != 0 && it !in store.tiles }
        if (actuallyMissing.isEmpty()) return
        BattlefieldAtlasLoader.loadTilesOnly(targetResources, rootPath, actuallyMissing, store, atlases.white)
    }

    private var lastAspectScreenW: Int = 0
    private var lastAspectScreenH: Int = 0
    private var lastAspectStageW: Float = 0f
    private var lastAspectStageH: Float = 0f
    private var lastAspectDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP
    private var lastAspectSafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO

    val minimapWellArea: MapArea get() = minimapRenderer.minimapWellArea
    val minimap: Minimap get() = minimapRenderer.minimap

    fun updateMinimapAspect(
        screenWidth: Int,
        screenHeight: Int,
        stageWidth: Float,
        stageHeight: Float,
        minimapDock: MinimapDockPosition = MinimapDockPosition.SIDEBAR_TOP,
        safeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
    ) {
        lastAspectScreenW = screenWidth
        lastAspectScreenH = screenHeight
        lastAspectStageW = stageWidth
        lastAspectStageH = stageHeight
        lastAspectDock = minimapDock
        lastAspectSafeInsets = safeInsets
        minimapRenderer.updateAspect(screenWidth, screenHeight, stageWidth, stageHeight, minimapDock, safeInsets)
    }

    /**
     * Switches the active battlefield projection, static terrain cache, and minimap renderer to
     * [targetWorldId] with zero offscreen FBO allocations (`ENG-P039-004`).
     */
    internal fun switchActiveWorld(targetWorldId: String, nextCamera: MapCamera? = null): Boolean {
        val targetRes = if (targetWorldId == resources.defaultWorldId) {
            resources
        } else {
            resources.subWorldResources[targetWorldId] ?: return false
        }
        val nextW = targetRes.widthTiles.toDouble() * targetRes.tileWidth
        val nextH = targetRes.heightTiles.toDouble() * targetRes.tileHeight
        if (activeSubWorldId != targetWorldId) modRenderer?.reset()
        projection.reconfigureWorldBounds(nextW, nextH, nextCamera)
        val slot = subWorldSlots.getOrPut(targetWorldId) {
            val tileStore = BattlefieldAtlasStore()
            try {
                val gids = collectActiveGids(targetRes, subWorldGroundGids[targetWorldId] ?: intArrayOf())
                BattlefieldAtlasLoader.loadTilesOnly(targetRes, rootPath, gids, tileStore, atlases.white)
                SubWorldRenderSlot(
                    worldId = targetWorldId,
                    resources = targetRes,
                    tileStore = tileStore,
                    terrainRenderer = TerrainCacheRenderer(targetRes, projection, tileStore) { missing ->
                        ensureDynamicTileGidsLoaded(targetRes, tileStore, missing)
                    },
                    minimapRenderer = MinimapRenderer(targetRes, projection, tileStore, fullBattlefield) { missing ->
                        ensureDynamicTileGidsLoaded(targetRes, tileStore, missing)
                    },
                    ownsTileStore = true,
                )
            } catch (failure: Exception) {
                tileStore.dispose()?.let { failure.addSuppressed(it) }
                throw failure
            }
        }
        activeSubWorldId = targetWorldId
        terrainRenderer = slot.terrainRenderer
        minimapRenderer = slot.minimapRenderer
        cachedFrameContext = null
        if (lastAspectScreenW > 0 && lastAspectScreenH > 0 && lastAspectStageW > 0f && lastAspectStageH > 0f) {
            minimapRenderer.updateAspect(
                lastAspectScreenW, lastAspectScreenH, lastAspectStageW, lastAspectStageH,
                lastAspectDock, lastAspectSafeInsets,
            )
        }
        return true
    }

    private val scratchRegion = TextureRegion()
    private val batchOverlayScratch = ArrayList<UnitSceneProjector.ProjectedUnit>(4)
    private val fogGhostLayersScratch = ArrayList<BuildingGhostProjection.ProjectedGhostLayer>(8)
    private val fogGhostSizeScratch = IntArray(2)
    private var fogGhostActiveTypeId: String = ""
    private val fogGhostSizeLookup = BuildingGhostProjection.GhostRegionSizeLookup { slot, weaponName, outSize ->
        val region = resolveGhostLayerRegion(fogGhostActiveTypeId, slot, weaponName) ?: return@GhostRegionSizeLookup false
        outSize[0] = region.regionWidth
        outSize[1] = region.regionHeight
        true
    }

    internal fun dynamicUnitIds() = resources.units.filterValues { !it.preload }.keys.toSet()

    val unitAtlasPageCount: Int get() = atlases.unitAtlasPageCount
    val iconAtlasPageCount: Int get() = atlases.iconAtlasPageCount
    val standaloneEntityTextureCount: Int get() = atlases.standaloneEntityTextureCount
    val shadowPixmapDecodeCount: Int get() = atlases.shadowPixmapDecodeCount
    val entityGlTextureCount: Int get() = unitAtlasPageCount + standaloneEntityTextureCount
    internal val loadedTerrainTextureCount: Int get() = atlases.loadedTerrainTextureCount
    val terrainSpriteCacheBuildCount: Int get() = terrainRenderer.terrainSpriteCacheBuildCount
    val dirtyTerrainChunkRebuildCount: Int get() = terrainRenderer.dirtyChunkRebuildCount
    val lastRebuiltTerrainChunks: Set<Pair<Int, Int>> get() = terrainRenderer.lastRebuiltDirtyChunks
    val isStaticTerrainCacheActive: Boolean get() = terrainRenderer.isStaticTerrainCacheActive
    val fogMaskLastScanCellVisits: Int get() = terrainRenderer.fogMaskLastScanCellVisits
    val minimapLastScanCellVisits: Int get() = minimapRenderer.lastScanCellVisits

    private var cachedFrameContext: BattlefieldFrameContext? = null
    internal val modRenderer = if (resources.units.values.any { it.visuals != null })
        UnitDecalBatchRenderer(atlases,projection,resources) else null
    private val afterburnTrails = AfterburnTrailPresentation()
    private val nuclearPresentation = NuclearPresentation()
    private val specialVisuals = UnitSpecialVisualRenderer(projection)
    private val overlayRenderer = BattlefieldOverlayRenderer(resources, projection, specialVisuals, nuclearPresentation)
    internal var playerColorShader: ShaderProgram? = null
        private set
    private var fogGhostShader: ShaderProgram? = null

    internal fun frameContext(frame: SandboxFrame): BattlefieldFrameContext {
        val bounds = ViewportWorldBounds.fromProjection(projection)
        val prev = cachedFrameContext
        if (prev != null && prev.frame === frame && prev.viewportBounds == bounds) {
            return prev
        }
        return BattlefieldFrameContext(frame, bounds).also { cachedFrameContext = it }
    }

    fun unitIcon(typeId: String): TextureRegion? {
        val id = if (typeId.startsWith(ACTION_SPRITE_PREFIX)) {
            val token = typeId.removePrefix(ACTION_SPRITE_PREFIX)
            token.substringAfter('/').take(token.substringBefore('/').toIntOrNull()?.takeIf { it > 0 } ?: return null)
        } else typeId
        atlases.ensure(id)
        return atlases.compositeUnitIcons[typeId]
            ?: resources.units[typeId]?.iconWeaponName?.let { atlases.namedTurrets[typeId to it] }
            ?: atlases.units[typeId]
    }

    internal fun unitBodyRegion(typeId: String): TextureRegion? = atlases.apply { ensure(typeId) }.units[typeId]

    companion object {
        internal val DESKTOP_MINIMAP_AREA = MapArea(752.0, 464.0, 184.0, 160.0)

        fun load(
            resources: SandboxRenderResources,
            root: Path,
            fullBattlefield: Boolean = false,
            uiTheme: UiTheme = UiTheme.DEFAULT,
            subWorldGroundGids: Map<String, IntArray> = emptyMap(),
        ): SandboxGraphics = loadPrepared(resources, root, intArrayOf(), fullBattlefield, uiTheme, subWorldGroundGids)

        fun load(
            loaded: LoadedSandbox,
            root: Path,
            fullBattlefield: Boolean = false,
            uiTheme: UiTheme? = null,
        ): SandboxGraphics = loadPrepared(
            loaded.renderResources.withPackOwnership(loaded.contentPack),
            root,
            loaded.scenario.map.groundGids,
            fullBattlefield,
            uiTheme ?: loaded.visuals?.uiTheme ?: UiTheme.DEFAULT,
            if (loaded.scenario.isMultiWorld) {
                loaded.scenario.subWorlds.associate { it.worldId to it.map.groundGids }
            } else emptyMap(),
        )

        fun load(scenario: Scenario, root: Path, visuals: PreparedVisualAssets? = null): SandboxGraphics {
            val resources = SandboxRenderResources.from(scenario)
            return loadPrepared(
                visuals?.let { resources.withVisuals(it) } ?: resources,
                root,
                scenario.map.groundGids,
                false,
                visuals?.uiTheme ?: UiTheme.DEFAULT,
                if (scenario.isMultiWorld) {
                    scenario.subWorlds.associate { it.worldId to it.map.groundGids }
                } else emptyMap(),
            )
        }

        private fun collectActiveGids(resources: SandboxRenderResources, ground: IntArray): Set<Int> {
            val activeGids = LinkedHashSet<Int>(256)
            if (ground.isEmpty()) activeGids.addAll(resources.groundTiles)
            if (resources.visualLayers.isNotEmpty()) {
                activeGids.addAll(TilesetAtlasResolver.collectActiveVisualGids(resources.visualLayers))
            }
            for (gid in ground) {
                val clean = GroundRules.stripFlipFlags(gid)
                if (clean != 0) activeGids.add(clean)
            }
            return activeGids
        }

        private fun loadPrepared(
            resources: SandboxRenderResources,
            root: Path,
            ground: IntArray,
            fullBattlefield: Boolean,
            uiTheme: UiTheme = UiTheme.DEFAULT,
            subWorldGroundGids: Map<String, IntArray> = emptyMap(),
        ): SandboxGraphics {
            val graphics = SandboxGraphics(resources, root, fullBattlefield, uiTheme, subWorldGroundGids)
            try {
                val activeGids = collectActiveGids(resources, ground)
                BattlefieldAtlasLoader.loadAll(resources, root, activeGids, uiTheme, graphics.specialVisuals, graphics.atlases)
                graphics.playerColorShader = graphics.modRenderer?.shader() ?: MatchPlayerColors.createPlayerColorShader()
                graphics.fogGhostShader = FogEffectShader.compileFogGhostShader()
                return graphics
            } catch (failure: Exception) {
                try { graphics.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }

    fun draw(
        batch: SpriteBatch,
        frame: SandboxFrame,
        construction: ConstructionPreview? = null,
        selectedIds: Set<String> = emptySet(),
    ) {
        drawTerrain(batch, frame)
        drawEntities(batch, frame, construction, selectedIds)
    }

    private fun syncPlayableZoneProjection(frame: SandboxFrame) {
        val activeRes = if (activeSubWorldId == resources.defaultWorldId) {
            resources
        } else {
            resources.subWorldResources[activeSubWorldId] ?: resources
        }
        val pz = frame.observation.playableZone?.takeIf { !it.isFullOpen }
        if (pz != null) {
            projection.updatePlayableBounds(
                minX = pz.activeWorldMinX(activeRes.tileWidth),
                minY = pz.activeWorldMinY(activeRes.tileHeight),
                maxX = pz.activeWorldMaxX(activeRes.tileWidth),
                maxY = pz.activeWorldMaxY(activeRes.tileHeight),
            )
        } else {
            projection.updatePlayableBounds(0.0, 0.0, projection.worldWidth, projection.worldHeight)
        }
        minimapRenderer.syncPlayableZoneWindow(frame)
    }

    fun drawTerrain(
        batch: SpriteBatch,
        frame: SandboxFrame,
        fogEffectMode: FogEffectMode = FogEffectMode.DYNAMIC_MIST,
        paused: Boolean = false,
        deltaSec: Float = 0f,
    ) {
        syncPlayableZoneProjection(frame)
        terrainRenderer.drawTerrain(batch, frame, fogEffectMode, paused, deltaSec)
    }

    private fun resolveGhostLayerRegion(typeId: String, slot: UnitImageSlot, weaponName: String?): TextureRegion? = when (slot) {
        UnitImageSlot.BACK -> atlases.backs[typeId]
        UnitImageSlot.BODY -> atlases.units[typeId]
        UnitImageSlot.ARM1, UnitImageSlot.ARM2 -> atlases.wings[typeId to slot]
        UnitImageSlot.TURRET -> weaponName?.let { atlases.namedTurrets[typeId to it] } ?: atlases.turrets[typeId]
        UnitImageSlot.ROTOR -> atlases.rotors[typeId]
        else -> atlases.units[typeId]
    }

    /**
     * Draws explored-fog static enemy building ghosts as translucent cold-grey monochrome silhouettes
     * with strictly zero faction color, zero shadows, zero health bars, and zero progress bars.
     */
    private fun drawFogBuildingGhosts(batch: SpriteBatch, ctx: BattlefieldFrameContext) {
        val ghosts = ctx.observation.fogBuildingGhosts
        if (ghosts.isEmpty()) return
        val previous = batch.shader
        val shader = fogGhostShader
        if (shader != null) {
            batch.shader = shader
            batch.setColor(0.92f, 0.96f, 1.0f, 0.62f)
        } else {
            batch.setColor(0.50f, 0.56f, 0.63f, 0.58f)
        }
        try {
            for (gi in 0 until ghosts.size) {
                val ghost = ghosts[gi]
                val def = resources.units[ghost.typeId] ?: continue
                val pad = kotlin.math.max(96.0, def.displayRadius * 4.0)
                if (!ctx.viewportBounds.containsPoint(ghost.position.x, ghost.position.y, pad)) continue
                atlases.ensure(ghost.typeId, batch)
                fogGhostActiveTypeId = ghost.typeId
                BuildingGhostProjection.projectLayersInto(
                    definition = def,
                    worldPos = ghost.position,
                    projection = projection,
                    out = fogGhostLayersScratch,
                    sizeScratch = fogGhostSizeScratch,
                    regionPixelSize = fogGhostSizeLookup,
                )
                for (li in 0 until fogGhostLayersScratch.size) {
                    val layer = fogGhostLayersScratch[li]
                    val region = resolveGhostLayerRegion(ghost.typeId, layer.slot, layer.weaponName) ?: continue
                    val w = layer.drawWidth
                    val h = layer.drawHeight
                    batch.draw(
                        region,
                        layer.centerX - w / 2f,
                        layer.centerY - h / 2f,
                        w / 2f,
                        h / 2f,
                        w,
                        h,
                        1f,
                        1f,
                        layer.rotation,
                    )
                }
            }
        } finally {
            fogGhostLayersScratch.clear()
            fogGhostActiveTypeId = ""
            if (shader != null && batch.shader === shader) {
                batch.shader = previous
            }
            batch.color = Color.WHITE
        }
    }

    internal val overhead get() = overlayRenderer.overhead

    fun drawEntities(
        batch: SpriteBatch,
        frame: SandboxFrame,
        construction: ConstructionPreview? = null,
        selectedIds: Set<String> = emptySet(),
    ) {
        val ctx = frameContext(frame)
        overhead.beginOverheads(frame.observation)
        val stacked = overhead.spriteTops.isNotEmpty()
        batch.color = Color.WHITE
        val scene = UnitSceneProjector.projectScene(ctx, resources, projection, selectedIds, cullOffscreen = true)
        if (atlases.loadMissing != null) {
            for (i in scene.allUnits.indices) atlases.ensure(scene.allUnits[i].unit.typeId, batch)
            atlases.dynamic?.ensureProjectiles(frame, batch)
            if (construction != null) atlases.ensure(construction.typeId,batch)
        }
        drawFogBuildingGhosts(batch, ctx)
        val trails = afterburnTrails.project(frame.observation, resources, ctx.unitsById)
        for (ti in 0 until trails.size) {
            val drawing = trails[ti]
            if (!ctx.viewportBounds.containsPoint(drawing.center.x, drawing.center.y, 96.0)) continue
            atlases.dynamic?.ensureAppearance(drawing.images, batch)
            val region = atlases.trailImages.getValue(requireNotNull(drawing.images.afterburnTrailImagePath))
            val size = drawing.images.drawSize(UnitImageSlot.AFTERBURN_TRAIL, region.regionWidth, region.regionHeight)
            val width = (size.width * projection.scale * drawing.scale).toFloat()
            val height = (size.height * projection.scale * drawing.scale).toFloat()
            batch.setColor(1f, 227f / 255f, 43f / 255f, drawing.alpha)
            batch.draw(
                region,
                projection.x(drawing.center.x) - width / 2,
                projection.y(drawing.center.y) - height / 2,
                width / 2,
                height / 2,
                width,
                height,
                1f,
                1f,
                -drawing.heading.toFloat(),
            )
        }
        batch.color = Color.WHITE
        fun drawUnitBodyParts(projected: UnitSceneProjector.ProjectedUnit) {
            val unit = projected.unit
            val definition = projected.definition
            if (unit.alive) {
                val mode = (if (projected.submerged) 2 else 0) + (if (unit.constructionProgress < 1f) 1 else 0)
                batch.packedColor = MatchPlayerColors.teamVertex(projected.ownerRgb, MatchPlayerColors.materials[mode])
            } else {
                batch.setColor(projected.tintR, projected.tintG, projected.tintB, projected.unitAlpha)
            }
            val mechLegs = projected.mechLegs
            if (mechLegs.isNotEmpty() && definition.visuals?.limbs.isNullOrEmpty()) {
                val shaft = atlases.legs.getValue(unit.typeId)
                val foot = atlases.feet.getValue(unit.typeId)
                val span = shaft.v2 - shaft.v
                val footSize = definition.drawSize(UnitImageSlot.FOOT, foot.regionWidth, foot.regionHeight)
                val fw = (footSize.width * projection.scale).toFloat()
                val fh = (footSize.height * projection.scale).toFloat()
                for (li in 0 until mechLegs.size) {
                    val leg = mechLegs[li]
                    val vertical = leg.shaft
                    if (vertical != null) {
                        if (vertical.sourceHeight > 0) {
                            scratchRegion.setRegion(shaft)
                            scratchRegion.setRegion(
                                shaft.u,
                                shaft.v + span * vertical.sourceY / vertical.sourceImageHeight,
                                shaft.u2,
                                shaft.v + span * (vertical.sourceY + vertical.sourceHeight) / vertical.sourceImageHeight,
                            )
                            batch.draw(
                                scratchRegion,
                                vertical.x - vertical.width / 2f,
                                vertical.y - vertical.height / 2f,
                                vertical.width / 2f,
                                vertical.height / 2f,
                                vertical.width,
                                vertical.height,
                                1f,
                                1f,
                                vertical.rotation,
                            )
                        }
                    } else {
                        val shaftSize = definition.drawSize(UnitImageSlot.LEG, shaft.regionWidth, shaft.regionHeight)
                        val thickness = (shaftSize.height * projection.scale).toFloat()
                        batch.draw(
                            shaft,
                            leg.anchorX,
                            leg.anchorY - thickness / 2f,
                            0f,
                            thickness / 2f,
                            leg.length,
                            thickness,
                            1f,
                            1f,
                            leg.rotation,
                        )
                    }
                    batch.draw(foot, leg.footX - fw / 2f, leg.footY - fh / 2f, fw / 2f, fh / 2f, fw, fh, 1f, 1f, leg.footRotation)
                }
            }
            if (projected.hasBack) {
                atlases.backs[unit.typeId]?.let { back ->
                    val size = definition.drawSize(UnitImageSlot.BACK, back.regionWidth, back.regionHeight)
                    val bw = (size.width * projection.scale).toFloat()
                    val bh = (size.height * projection.scale).toFloat()
                    batch.draw(back, projected.backX - bw / 2f, projected.backY - bh / 2f, bw / 2f, bh / 2f, bw, bh, 1f, 1f, projected.backRotation)
                }
            }
            val baseColor = batch.packedColor
            val animated = modRenderer?.drawUnit(batch, projected, if (stacked) overhead else null) == true
            if (animated) {
                batch.packedColor = baseColor
            } else {
                val corpse = if (!unit.alive) atlases.corpses[unit.typeId] else null
                val region = corpse ?: atlases.units.getValue(unit.typeId)
                val slot = if (corpse != null) UnitImageSlot.DEAD else UnitImageSlot.BODY
                val size = definition.drawSize(slot, region.regionWidth, region.regionHeight)
                val w = (size.width * projection.scale).toFloat()
                val h = (size.height * projection.scale).toFloat()
                if (stacked) overhead.recordSprite(unit.unitId, projected.bodyY, w, h, projected.bodyRotation)
                batch.draw(region, projected.bodyX - w / 2f, projected.bodyY - h / 2f, w / 2f, h / 2f, w, h, 1f, 1f, projected.bodyRotation)
            }
            val wingsAndDoors = projected.wingsAndDoors
            for (wi in 0 until wingsAndDoors.size) {
                val part = wingsAndDoors[wi]
                val wing = atlases.wings.getValue(unit.typeId to part.slot)
                val wingSize = definition.drawSize(part.slot, wing.regionWidth, wing.regionHeight)
                val ww = (wingSize.width * projection.scale).toFloat()
                val wh = (wingSize.height * projection.scale).toFloat()
                batch.draw(wing, part.x - ww / 2f, part.y - wh / 2f, ww / 2f, wh / 2f, ww, wh, 1f, 1f, part.rotation)
            }
            val hoverArms = projected.hoverArms
            if (!animated) for (ai in 0 until hoverArms.size) {
                val arm = hoverArms[ai]
                val regionArm = atlases.wings[unit.typeId to arm.slot] ?: continue
                val armSize = definition.drawSize(arm.slot, regionArm.regionWidth, regionArm.regionHeight)
                val aw = (armSize.width * projection.scale).toFloat()
                val ah = (armSize.height * projection.scale).toFloat()
                batch.draw(regionArm, arm.x - aw / 2f, arm.y - ah / 2f, aw / 2f, ah / 2f, aw, ah, 1f, 1f, arm.rotation)
            }
            projected.rotor?.let { rotorPose ->
                atlases.rotors[unit.typeId]?.let { rotor ->
                    val rotorSize = definition.drawSize(UnitImageSlot.ROTOR, rotor.regionWidth, rotor.regionHeight)
                    val rw = (rotorSize.width * projection.scale).toFloat()
                    val rh = (rotorSize.height * projection.scale).toFloat()
                    batch.draw(rotor, rotorPose.x - rw / 2f, rotorPose.y - rh / 2f, rw / 2f, rh / 2f, rw, rh, 1f, 1f, rotorPose.rotation)
                }
            }
            if (animated) return
            val turretsList = projected.turrets
            for (ti in 0 until turretsList.size) {
                val drawing = turretsList[ti]
                val turret = drawing.weaponName?.let { atlases.namedTurrets.getValue(unit.typeId to it) } ?: atlases.turrets.getValue(unit.typeId)
                val turretSize = drawing.drawSize(turret.regionWidth, turret.regionHeight)
                val tw = (turretSize.width * projection.scale).toFloat()
                val th = (turretSize.height * projection.scale).toFloat()
                if (stacked) overhead.recordSprite(unit.unitId, drawing.y, tw, th, drawing.rotation)
                batch.draw(turret, drawing.x - tw / 2f, drawing.y - th / 2f, tw / 2f, th / 2f, tw, th, 1f, 1f, drawing.rotation)
            }
        }

        fun drawBodies(layerUnits: List<UnitSceneProjector.ProjectedUnit>, attachmentsOnly: Boolean) {
            batchOverlayScratch.clear()
            for (i in layerUnits.indices) {
                val p = layerUnits[i]
                if (p.isAttachment && p.unit.attachment?.drawOnBottom == true) {
                    if (!attachmentsOnly) drawUnitBodyParts(p)
                    continue
                }
                if (p.isAttachment == attachmentsOnly && !p.unit.alive) drawUnitBodyParts(p)
            }
            for (i in layerUnits.indices) {
                val p = layerUnits[i]
                if (p.isAttachment != attachmentsOnly || !p.unit.alive || p.unit.attachment?.drawOnBottom == true) continue
                drawUnitBodyParts(p)
                if (!attachmentsOnly && p.slotOverlay != null) batchOverlayScratch.add(p)
            }
            if (batchOverlayScratch.isNotEmpty()) {
                batch.setColor(1f, 1f, 1f, 0.55f)
                for (i in 0 until batchOverlayScratch.size) {
                    val p = batchOverlayScratch[i]
                    val overlayPose = p.slotOverlay ?: continue
                    val overlay = atlases.wings[p.unit.typeId to UnitImageSlot.SLOT_OVERLAY] ?: continue
                    val overlaySize = p.definition.drawSize(UnitImageSlot.SLOT_OVERLAY, overlay.regionWidth, overlay.regionHeight)
                    val ow = (overlaySize.width * projection.scale).toFloat()
                    val oh = (overlaySize.height * projection.scale).toFloat()
                    batch.draw(overlay, overlayPose.x - ow / 2f, overlayPose.y - oh / 2f, ow / 2f, oh / 2f, ow, oh, 1f, 1f, overlayPose.rotation)
                }
            }
        }

        val previous = batch.shader
        if (previous !== playerColorShader) batch.shader = playerColorShader
        try {
            modRenderer?.begin(frame)
            modRenderer?.particles(batch,frame,true)
            for (layer in 0 until UnitSceneProjector.LAYER_COUNT) {
                val layerUnits = scene.unitsByLayer[layer]
                if (layerUnits.isEmpty()) continue

                var hasShadows = false
                for (i in 0 until layerUnits.size) {
                    if (layerUnits[i].shadows.isNotEmpty()) { hasShadows = true; break }
                }
                if (hasShadows) {
                    for (i in 0 until layerUnits.size) {
                        val p = layerUnits[i]
                        val shadowList = p.shadows
                        if (shadowList.isEmpty()) continue
                        if (p.definition.visuals?.autoShadow == true) {
                            modRenderer?.drawShadow(batch, p)
                            continue
                        }
                        val shadow = atlases.shadows[p.unit.typeId] ?: continue
                        val shadowTint = atlases.shadowAlphas[p.unit.typeId] ?: 1f
                        if (shadowTint < 1f) {
                            batch.setColor(1f, 1f, 1f, p.unitAlpha * shadowTint)
                        } else {
                            batch.setColor(p.tintR, p.tintG, p.tintB, p.unitAlpha)
                        }
                        val size = p.definition.drawSize(UnitImageSlot.SHADOW, shadow.regionWidth, shadow.regionHeight)
                        val sw = (size.width * projection.scale).toFloat()
                        val sh = (size.height * projection.scale).toFloat()
                        for (si in 0 until shadowList.size) {
                            val sp = shadowList[si]
                            batch.draw(shadow, sp.x - sw / 2f, sp.y - sh / 2f, sw / 2f, sh / 2f, sw, sh, 1f, 1f, sp.rotation)
                        }
                    }
                }

                drawBodies(layerUnits, attachmentsOnly = false)
                drawBodies(layerUnits, attachmentsOnly = true)

                var hasOverlays = false
                for (i in 0 until layerUnits.size) {
                    val p = layerUnits[i]
                    if (p.chargeEffects.isNotEmpty() || p.shield != null) { hasOverlays = true; break }
                }
                if (hasOverlays) {
                    for (i in 0 until layerUnits.size) {
                        val p = layerUnits[i]
                        val charges = p.chargeEffects
                        for (ci in 0 until charges.size) {
                            specialVisuals.drawProjectedChargeEffect(batch, charges[ci])
                        }
                        p.shield?.let { shieldProj ->
                            specialVisuals.drawProjectedShield(batch, p.unit.typeId, p.definition, shieldProj, atlases.shields)
                        }
                    }
                }
            }
            modRenderer?.particles(batch,frame,false)
            if (modRenderer?.enabled == true) atlases.dynamic?.particlesDrawn()
        } finally {
            batchOverlayScratch.clear()
            if (previous !== playerColorShader) batch.shader = previous
            batch.color = Color.WHITE
        }
        specialVisuals.drawProjectileSprites(batch, frame, ctx.viewportBounds)
        BeamPresentation.inPasses(BeamPresentation.project(frame.observation, resources)) { drawing, caps ->
            if (!ctx.viewportBounds.intersectsSegment(drawing.start.x, drawing.start.y, drawing.end.x, drawing.end.y, 128.0)) return@inPasses
            val x = projection.x(drawing.start.x)
            val y = projection.y(drawing.start.y)
            val endX = projection.x(drawing.end.x)
            val endY = projection.y(drawing.end.y)
            val length = kotlin.math.hypot(endX - x, endY - y)
            if (!x.isFinite() || !y.isFinite() || !endX.isFinite() || !endY.isFinite() || !length.isFinite() || length == 0f) return@inPasses
            val images = drawing.images
            atlases.dynamic?.ensureAppearance(images, batch)
            if (!caps) {
                val body = atlases.beamImages.getValue(requireNotNull(images.beamImagePath))
                val size = images.drawSize(UnitImageSlot.BEAM, body.regionWidth, body.regionHeight)
                val width = (size.width * projection.scale).toFloat()
                val tileHeight = (size.height * projection.scale).toFloat()
                scratchRegion.setRegion(body)
                val phase = drawing.textureOffset / size.height.toFloat()
                scratchRegion.setRegion(body.u, body.v + phase, body.u2, body.v + phase + length / tileHeight)
                val angle = Math.toDegrees(kotlin.math.atan2((endY - y).toDouble(), (endX - x).toDouble())).toFloat() - 90f
                batch.draw(scratchRegion, x - width / 2, y, width / 2, 0f, width, length, 1f, 1f, angle)
                return@inPasses
            }
            val startCap = atlases.beamImages.getValue(requireNotNull(images.beamStartImagePath))
            val startSize = images.drawSize(UnitImageSlot.BEAM_START, startCap.regionWidth, startCap.regionHeight)
            val scw = (startSize.width * projection.scale).toFloat()
            val sch = (startSize.height * projection.scale).toFloat()
            batch.draw(startCap, x - scw / 2, y - sch / 2, scw, sch)
            val endCap = atlases.beamImages.getValue(requireNotNull(images.beamEndImagePath))
            val endSize = images.drawSize(UnitImageSlot.BEAM_END, endCap.regionWidth, endCap.regionHeight)
            val ecw = (endSize.width * projection.scale).toFloat()
            val ech = (endSize.height * projection.scale).toFloat()
            batch.draw(endCap, endX - ecw / 2, endY - ech / 2, ecw, ech)
        }
        construction?.let { preview ->
            val ghostDrawer = createBuildingGhostDrawer(batch)
            try {
                ghostDrawer.drawGhost(
                    typeId = preview.typeId,
                    worldPos = preview.position,
                    ownerPlayerId = frame.observation.playerId,
                    tint = BuildingGhostProjection.tintForPlacementState(preview.state),
                )
            } finally {
                ghostDrawer.end()
            }
        }
        batch.color = Color.WHITE
    }

    internal fun createBuildingGhostDrawer(batch: SpriteBatch): BuildingGhostBatchDrawer =
        object : BuildingGhostBatchDrawer {
            private val previous = batch.shader

            private fun resolveRegion(typeId: String, slot: UnitImageSlot, weaponName: String?): TextureRegion? = when (slot) {
                UnitImageSlot.BACK -> atlases.backs[typeId]
                UnitImageSlot.BODY -> atlases.units[typeId]
                UnitImageSlot.ARM1, UnitImageSlot.ARM2 -> atlases.wings[typeId to slot]
                UnitImageSlot.TURRET -> weaponName?.let { atlases.namedTurrets[typeId to it] } ?: atlases.turrets[typeId]
                UnitImageSlot.ROTOR -> atlases.rotors[typeId]
                else -> atlases.units[typeId]
            }

            override fun drawGhost(
                typeId: String,
                worldPos: Position,
                ownerPlayerId: String,
                tint: BuildingGhostProjection.GhostTint,
            ): Boolean {
                val definition = resources.units[typeId] ?: return false
                atlases.ensure(typeId, batch)
                val layers = BuildingGhostProjection.projectLayers(definition, worldPos, projection) { slot, weaponName ->
                    resolveRegion(typeId, slot, weaponName)?.let { it.regionWidth to it.regionHeight }
                }
                if (layers.isEmpty()) return false
                if (batch.shader !== playerColorShader) batch.shader = playerColorShader
                batch.packedColor = MatchPlayerColors.teamVertex(resolveGhostOwnerRgb(ownerPlayerId), tint)
                for (i in 0 until layers.size) {
                    val layer = layers[i]
                    val region = resolveRegion(typeId, layer.slot, layer.weaponName) ?: continue
                    val w = layer.drawWidth
                    val h = layer.drawHeight
                    batch.draw(
                        region,
                        layer.centerX - w / 2f,
                        layer.centerY - h / 2f,
                        w / 2f,
                        h / 2f,
                        w,
                        h,
                        1f,
                        1f,
                        layer.rotation,
                    )
                }
                return true
            }

            override fun end() {
                if (batch.shader !== previous) batch.shader = previous
                batch.color = Color.WHITE
            }
        }

    private fun resolveGhostOwnerRgb(ownerPlayerId: String): Int {
        if (MatchPlayerColors.isNeutralPlayer(ownerPlayerId)) return MatchPlayerColors.NEUTRAL_RGB
        if (ownerPlayerId == com.rustedwarfare.reforge.core.sim.SimulationContext.SPECTATOR_VIEWER_ID) {
            return MatchPlayerColors.activePaletteRgb()[0]
        }
        return resources.playerColorRgb(ownerPlayerId)
    }

    internal fun drawSandboxPick(shapes: ShapeRenderer, frame: SandboxFrame, preview: SandboxPickPreview) {
        shapes.color = when (preview.mode) {
            is SandboxPick.Spawn -> Color.GOLD
            SandboxPick.Destroy -> Color.RED
            is SandboxPick.Health -> Color.CYAN
        }
        val x = preview.cursor.x.toFloat()
        val y = preview.cursor.y.toFloat()
        shapes.line(x - 7f, y, x - 2f, y)
        shapes.line(x + 2f, y, x + 7f, y)
        shapes.line(x, y - 7f, x, y - 2f)
        shapes.line(x, y + 2f, x, y + 7f)
        val target = preview.targetId?.let { frame.unitsById[it] } ?: return
        val center = target.displayedBodyPosition()
        val radius = (resources.units.getValue(target.typeId).displayRadius * projection.scale).toFloat() + 4f
        shapes.circle(projection.x(center.x), projection.y(center.y), radius, 32)
    }

    fun drawGroundActionAreaFill(shapes: ShapeRenderer, preview: GroundActionPreview) {
        if (preview.areaRadius <= 0.0) return
        val x = projection.x(preview.position.x)
        val y = projection.y(preview.position.y)
        val r = (preview.areaRadius * projection.scale).toFloat()
        if (r <= 1f) return
        Gdx.gl.glEnable(GL20.GL_BLEND)
        Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
        shapes.begin(ShapeRenderer.ShapeType.Filled)
        if (preview.valid) {
            shapes.setColor(UiTokens.RUST.r, UiTokens.RUST.g, UiTokens.RUST.b, 0.14f)
        } else {
            shapes.setColor(UiTokens.FOE.r, UiTokens.FOE.g, UiTokens.FOE.b, 0.14f)
        }
        shapes.circle(x, y, r, 72)
        shapes.end()
    }

    fun drawHealthBarFills(
        batch: SpriteBatch,
        frame: SandboxFrame,
        selectedIds: Set<String>,
        alwaysShowHealthBars: Boolean = false,
    ) {
        overlayRenderer.drawHealthBarFills(
            batch = batch,
            white = atlases.white,
            context = frameContext(frame),
            selectedIds = selectedIds,
            alwaysShowHealthBars = alwaysShowHealthBars,
        )
    }

    fun drawOrderRipples(
        batch: SpriteBatch,
        ripples: List<OrderRippleEffect>,
        nowNanos: Long,
    ) {
        BattlefieldOverlayRenderer.drawOrderRipplesBatched(
            batch = batch,
            white = atlases.white,
            ripples = ripples,
            projection = projection,
            nowNanos = nowNanos,
        )
    }

    fun drawOverlay(
        shapes: ShapeRenderer,
        frame: SandboxFrame,
        selectedIds: Set<String>,
        box: Pair<Position, Position>? = null,
        construction: ConstructionPreview? = null,
        groundAction: GroundActionPreview? = null,
        primaryId: String? = null,
        drawLegacyRallyAndPatrol: Boolean = true,
        alwaysShowHealthBars: Boolean = false,
    ) {
        overlayRenderer.drawOverlay(
            shapes = shapes,
            context = frameContext(frame),
            selectedIds = selectedIds,
            box = box,
            construction = construction,
            groundAction = groundAction,
            primaryId = primaryId,
            drawLegacyRallyAndPatrol = drawLegacyRallyAndPatrol,
            alwaysShowHealthBars = alwaysShowHealthBars,
        )
    }

    fun drawEngineeringFx(
        shapes: ShapeRenderer,
        frame: SandboxFrame,
        deltaSec: Float,
        paused: Boolean,
    ) = overlayRenderer.drawEngineeringFx(shapes, frameContext(frame), deltaSec, paused)

    fun drawFlameEffects(shapes: ShapeRenderer, frame: SandboxFrame) =
        overlayRenderer.drawFlameEffects(shapes, frameContext(frame))

    fun drawMinimap(
        shapes: ShapeRenderer,
        frame: SandboxFrame,
        batch: SpriteBatch? = null,
        pulseWorld: com.rustedwarfare.reforge.core.sim.Position? = null,
        pulseProgress: Float = -1f,
        holdWorld: com.rustedwarfare.reforge.core.sim.Position? = null,
        holdProgress: Float = -1f,
    ) = minimapRenderer.drawMinimap(
        shapes = shapes,
        frame = frame,
        batch = batch,
        pulseWorld = pulseWorld,
        pulseProgress = pulseProgress,
        holdWorld = holdWorld,
        holdProgress = holdProgress,
    )

    internal fun drawMinimapEnhanced(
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
    ) = minimapRenderer.drawMinimap(
        shapes = shapes,
        frame = frame,
        batch = batch,
        pulseWorld = pulseWorld,
        pulseProgress = pulseProgress,
        holdWorld = holdWorld,
        holdProgress = holdProgress,
        colorMode = colorMode,
        viewerPlayerId = viewerPlayerId,
        isAlliedProvider = isAlliedProvider,
        strategicProjections = strategicProjections,
    )

    override fun close() {
        var failure: Exception? = null
        fun record(err: Exception?) {
            if (err == null) return
            val existing = failure
            if (existing == null) failure = err else existing.addSuppressed(err)
        }
        for (slot in subWorldSlots.values) record(slot.release())
        record(atlases.dispose())
        subWorldSlots.clear()
        playerColorShader?.let { sp ->
            try { sp.dispose() } catch (error: Exception) { record(error) }
        }
        playerColorShader = null
        fogGhostShader?.let { sp ->
            try { sp.dispose() } catch (error: Exception) { record(error) }
        }
        fogGhostShader = null
        cachedFrameContext = null
        overlayRenderer.clear()
        specialVisuals.clear()
        failure?.let { throw it }
    }
}
