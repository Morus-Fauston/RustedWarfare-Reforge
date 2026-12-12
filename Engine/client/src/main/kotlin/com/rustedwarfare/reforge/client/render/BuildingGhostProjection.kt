package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.abs
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Pure-computation, zero-GL building ghost projection & three-state tint contract (`ENG-P025-006`).
 *
 * Unifies sprite-layer layout (`BACK -> BODY -> ARM1/ARM2 -> TURRET/NAMED_TURRET -> ROTOR`),
 * true `UnitAppearance.drawSize(...)` aspect ratio, and true `building.footprint` screen bounding
 * rectangles across:
 * 1. Live cursor placement previews (`ConstructionPreview`),
 * 2. Pending construction blueprints (`obs.constructionBlueprints`),
 * 3. Legacy queued builder ghosts,
 * 4. Composite blueprint stamp previews (`BlueprintStampPreview`),
 * 5. Destroyed own building ruin ghosts (`obs.destroyedBuildings`).
 */
internal object BuildingGhostProjection {
    data class GhostTint(
        val r: Float,
        val g: Float,
        val b: Float,
        val a: Float,
    )

    enum class GhostLayerKind {
        BACK,
        BODY,
        ARM,
        TURRET,
        ROTOR,
    }

    /** One projected sprite layer of a ghost building in screen coordinates. */
    data class ProjectedGhostLayer(
        val kind: GhostLayerKind,
        val slot: UnitImageSlot,
        val weaponName: String? = null,
        val centerX: Float,
        val centerY: Float,
        val drawWidth: Float,
        val drawHeight: Float,
        val rotation: Float = 0f,
    )

    /** Screen-space bounding rectangle aligned strictly to a building's true tile `footprint`. */
    data class ScreenRect(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
    ) {
        val centerX: Float get() = x + width * 0.5f
        val centerY: Float get() = y + height * 0.5f
    }

    // Visual three-state tints per ENG-P025-006 / Spec §2.6:
    // - Pending blueprint: light cool-cyan translucent wash so playerColorShader faction hue stays crisp
    val BLUEPRINT_UNSELECTED_TINT = GhostTint(0.74f, 0.94f, 1.0f, 0.42f)
    val BLUEPRINT_SELECTED_TINT = GhostTint(0.86f, 0.97f, 1.0f, 0.58f)
    val QUEUED_GHOST_TINT = GhostTint(0.72f, 0.96f, 0.92f, 0.44f)

    // - Live placement & composite stamp preview: legal green / blocked red / unexplored yellow
    val PREVIEW_CLEAR_TINT = GhostTint(0.68f, 1.0f, 0.72f, 0.56f)
    val PREVIEW_BLOCKED_TINT = GhostTint(1.0f, 0.45f, 0.45f, 0.56f)
    val PREVIEW_UNEXPLORED_TINT = GhostTint(1.0f, 0.88f, 0.48f, 0.56f)

    // - Destroyed building ruin ghost: subtle muted normally, bright amber in R rebuild mode
    val RUIN_NORMAL_TINT = GhostTint(0.66f, 0.62f, 0.56f, 0.24f)
    val RUIN_REBUILD_TINT = GhostTint(1.0f, 0.82f, 0.42f, 0.58f)

    fun tintForPlacementState(state: PlacementState): GhostTint = when (state) {
        PlacementState.CLEAR -> PREVIEW_CLEAR_TINT
        PlacementState.BLOCKED -> PREVIEW_BLOCKED_TINT
        PlacementState.UNEXPLORED -> PREVIEW_UNEXPLORED_TINT
    }

    /** Pair-free region size lookup callback for steady-state zero-allocation ghost projection. */
    fun interface GhostRegionSizeLookup {
        /** Writes `(width, height)` into `outSize[0]` and `outSize[1]` and returns `true`, or `false` if absent. */
        fun lookup(slot: UnitImageSlot, weaponName: String?, outSize: IntArray): Boolean
    }

    private val SILO_ARM_SLOTS = arrayOf(UnitImageSlot.ARM1, UnitImageSlot.ARM2)
    private val SILO_INTERCEPTOR_OFF_X = doubleArrayOf(1.0, -2.0)
    private val SILO_INTERCEPTOR_OFF_Y = doubleArrayOf(12.0, 11.0)
    private val SILO_LAUNCHER_OFF_X = doubleArrayOf(3.0, -5.0)
    private val SILO_LAUNCHER_OFF_Y = doubleArrayOf(-1.0, 9.0)

    /**
     * Projects the ordered sprite layers of a building ghost at [worldPos] (default orientation 0°)
     * using exact `UnitAppearance.drawSize(...)` dimensions and mount/image offsets.
     *
     * [regionPixelSize] resolves `(width, height)` in source pixels for `(slot, weaponName)` or returns
     * `null` if that texture region is absent in the loaded atlas.
     */
    fun projectLayers(
        definition: UnitAppearance,
        worldPos: Position,
        projection: MapProjection,
        regionPixelSize: (slot: UnitImageSlot, weaponName: String?) -> Pair<Int, Int>?,
    ): List<ProjectedGhostLayer> {
        val layers = ArrayList<ProjectedGhostLayer>(5)
        val sizeScratch = IntArray(2)
        projectLayersInto(definition, worldPos, projection, layers, sizeScratch) { slot, weaponName, outSize ->
            val pair = regionPixelSize(slot, weaponName) ?: return@projectLayersInto false
            outSize[0] = pair.first
            outSize[1] = pair.second
            true
        }
        return layers
    }

    /**
     * Zero-list-allocation variant of [projectLayers] writing layers directly into [out] and querying
     * source pixel dimensions via [GhostRegionSizeLookup] without allocating `Pair<Int, Int>`.
     */
    fun projectLayersInto(
        definition: UnitAppearance,
        worldPos: Position,
        projection: MapProjection,
        out: MutableList<ProjectedGhostLayer>,
        sizeScratch: IntArray,
        regionPixelSize: GhostRegionSizeLookup,
    ) {
        out.clear()
        val scale = projection.scale
        val cx = projection.x(worldPos.x)
        val cy = projection.y(worldPos.y)

        // 1. BACK (factory base plate, extractor base, command center pad, etc.)
        if (definition.backImagePath != null && regionPixelSize.lookup(UnitImageSlot.BACK, null, sizeScratch)) {
            val size = definition.drawSize(UnitImageSlot.BACK, sizeScratch[0], sizeScratch[1])
            out.add(
                ProjectedGhostLayer(
                    kind = GhostLayerKind.BACK,
                    slot = UnitImageSlot.BACK,
                    centerX = cx,
                    centerY = cy,
                    drawWidth = (size.width * scale).toFloat(),
                    drawHeight = (size.height * scale).toFloat(),
                ),
            )
        }

        // 2. BODY (frame 0)
        if (regionPixelSize.lookup(UnitImageSlot.BODY, null, sizeScratch)) {
            val size = definition.drawSize(UnitImageSlot.BODY, sizeScratch[0], sizeScratch[1])
            out.add(
                ProjectedGhostLayer(
                    kind = GhostLayerKind.BODY,
                    slot = UnitImageSlot.BODY,
                    centerX = cx,
                    centerY = cy,
                    drawWidth = (size.width * scale).toFloat(),
                    drawHeight = (size.height * scale).toFloat(),
                ),
            )
        }

        // 3. ARM1 / ARM2 (closed nuclear silo doors or explicit arm attachments at heading = 0°)
        if (definition.nuclearSiloKind != null && definition.arm1ImagePath != null && definition.arm2ImagePath != null) {
            val offX = if (definition.nuclearSiloKind == NuclearSiloKind.INTERCEPTOR) SILO_INTERCEPTOR_OFF_X else SILO_LAUNCHER_OFF_X
            val offY = if (definition.nuclearSiloKind == NuclearSiloKind.INTERCEPTOR) SILO_INTERCEPTOR_OFF_Y else SILO_LAUNCHER_OFF_Y
            for (i in 0 until 2) {
                val slot = SILO_ARM_SLOTS[i]
                if (regionPixelSize.lookup(slot, null, sizeScratch)) {
                    val size = definition.drawSize(slot, sizeScratch[0], sizeScratch[1])
                    out.add(
                        ProjectedGhostLayer(
                            kind = GhostLayerKind.ARM,
                            slot = slot,
                            centerX = projection.x(worldPos.x + offX[i]),
                            centerY = projection.y(worldPos.y - offY[i]),
                            drawWidth = (size.width * scale).toFloat(),
                            drawHeight = (size.height * scale).toFloat(),
                        ),
                    )
                }
            }
        } else if (definition.arms.isNotEmpty()) {
            for (i in 0 until definition.arms.size) {
                val arm = definition.arms[i]
                if (arm.hidden) continue
                if (regionPixelSize.lookup(arm.slot, null, sizeScratch)) {
                    val size = definition.drawSize(arm.slot, sizeScratch[0], sizeScratch[1])
                    out.add(
                        ProjectedGhostLayer(
                            kind = GhostLayerKind.ARM,
                            slot = arm.slot,
                            centerX = projection.x(worldPos.x + arm.x),
                            centerY = projection.y(worldPos.y - arm.y),
                            drawWidth = (size.width * scale).toFloat(),
                            drawHeight = (size.height * scale).toFloat(),
                            rotation = -arm.drawDirOffset.toFloat(),
                        ),
                    )
                }
            }
        } else if (definition.arm1ImagePath != null || definition.arm2ImagePath != null) {
            val lateral = definition.displayRadius * 0.48
            if (definition.arm1ImagePath != null && regionPixelSize.lookup(UnitImageSlot.ARM1, null, sizeScratch)) {
                val size = definition.drawSize(UnitImageSlot.ARM1, sizeScratch[0], sizeScratch[1])
                out.add(
                    ProjectedGhostLayer(
                        kind = GhostLayerKind.ARM,
                        slot = UnitImageSlot.ARM1,
                        centerX = projection.x(worldPos.x - lateral),
                        centerY = cy,
                        drawWidth = (size.width * scale).toFloat(),
                        drawHeight = (size.height * scale).toFloat(),
                    ),
                )
            }
            if (definition.arm2ImagePath != null && regionPixelSize.lookup(UnitImageSlot.ARM2, null, sizeScratch)) {
                val size = definition.drawSize(UnitImageSlot.ARM2, sizeScratch[0], sizeScratch[1])
                out.add(
                    ProjectedGhostLayer(
                        kind = GhostLayerKind.ARM,
                        slot = UnitImageSlot.ARM2,
                        centerX = projection.x(worldPos.x + lateral),
                        centerY = cy,
                        drawWidth = (size.width * scale).toFloat(),
                        drawHeight = (size.height * scale).toFloat(),
                    ),
                )
            }
        }

        // 4. TURRET / visible NAMED_TURRET (heading = 0° -> forward=(0,-1), side=(1,0))
        if (definition.weaponImages.isNotEmpty()) {
            for ((weaponName, weapon) in definition.weaponImages) {
                if (weapon.invisible) continue
                val path = weapon.imagePath ?: continue
                if (regionPixelSize.lookup(UnitImageSlot.TURRET, weaponName, sizeScratch)) {
                    val logical = weapon.logicalSize
                        ?: definition.logicalImages?.turret?.takeIf { path == definition.turretImagePath }
                    val dw = ((logical?.width ?: sizeScratch[0]) * weapon.imageScale * scale).toFloat()
                    val dh = ((logical?.height ?: sizeScratch[1]) * weapon.imageScale * scale).toFloat()
                    val wx = worldPos.x + weapon.mountX + weapon.offsetX
                    val wy = worldPos.y - weapon.mountY - weapon.offsetY
                    out.add(
                        ProjectedGhostLayer(
                            kind = GhostLayerKind.TURRET,
                            slot = UnitImageSlot.TURRET,
                            weaponName = weaponName,
                            centerX = projection.x(wx),
                            centerY = projection.y(wy),
                            drawWidth = dw,
                            drawHeight = dh,
                        ),
                    )
                }
            }
        } else if (definition.turretImagePath != null && regionPixelSize.lookup(UnitImageSlot.TURRET, null, sizeScratch)) {
            val size = definition.drawSize(UnitImageSlot.TURRET, sizeScratch[0], sizeScratch[1])
            val wx = worldPos.x + definition.turretMount.localX
            val wy = worldPos.y - definition.turretMount.localY
            out.add(
                ProjectedGhostLayer(
                    kind = GhostLayerKind.TURRET,
                    slot = UnitImageSlot.TURRET,
                    centerX = projection.x(wx),
                    centerY = projection.y(wy),
                    drawWidth = (size.width * scale).toFloat(),
                    drawHeight = (size.height * scale).toFloat(),
                ),
            )
        }

        // 5. ROTOR (if any)
        if (definition.rotorImagePath != null && regionPixelSize.lookup(UnitImageSlot.ROTOR, null, sizeScratch)) {
            val size = definition.drawSize(UnitImageSlot.ROTOR, sizeScratch[0], sizeScratch[1])
            out.add(
                ProjectedGhostLayer(
                    kind = GhostLayerKind.ROTOR,
                    slot = UnitImageSlot.ROTOR,
                    centerX = cx,
                    centerY = cy,
                    drawWidth = (size.width * scale).toFloat(),
                    drawHeight = (size.height * scale).toFloat(),
                ),
            )
        }
    }

    /**
     * Computes the exact screen-space bounding rectangle aligned to the building's real tile `footprint`
     * (`UnitDefinition.building.footprint`, e.g., 3x3 for `landFactory`, 3x4 for `seaFactory`, 2x2 for `turret`,
     * 1x1 for `extractor`), falling back to `fallbackRadius` only when no building profile is available.
     */
    fun footprintRect(
        observation: PlayerObservation,
        definitions: Map<String, UnitDefinition>,
        typeId: String,
        worldPos: Position,
        projection: MapProjection,
        fallbackRadius: Double,
    ): ScreenRect = footprintRect(
        observation = observation,
        definition = definitions[typeId],
        worldPos = worldPos,
        projection = projection,
        fallbackRadius = fallbackRadius,
    )

    fun footprintRect(
        observation: PlayerObservation,
        definition: UnitDefinition?,
        worldPos: Position,
        projection: MapProjection,
        fallbackRadius: Double,
    ): ScreenRect {
        val wTiles = observation.mapWidthTiles
        val hTiles = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        val building = definition?.building
        if (building != null && wTiles > 0 && hTiles > 0 && tw > 0 && th > 0) {
            val cells = try {
                ConstructionPlacement.footprint(
                    wTiles,
                    hTiles,
                    tw,
                    th,
                    worldPos,
                    building.footprint,
                    building.anchor,
                    clipToMap = false,
                ).cells
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
            if (cells.isNotEmpty()) {
                var minCol = Int.MAX_VALUE
                var maxCol = Int.MIN_VALUE
                var minRow = Int.MAX_VALUE
                var maxRow = Int.MIN_VALUE
                for (i in 0 until cells.size) {
                    val c = cells[i].first
                    val r = cells[i].second
                    if (c < minCol) minCol = c
                    if (c > maxCol) maxCol = c
                    if (r < minRow) minRow = r
                    if (r > maxRow) maxRow = r
                }
                val x1 = projection.x(minCol * tw.toDouble())
                val x2 = projection.x((maxCol + 1) * tw.toDouble())
                val y1 = projection.y((maxRow + 1) * th.toDouble())
                val y2 = projection.y(minRow * th.toDouble())
                val left = minOf(x1, x2)
                val bottom = minOf(y1, y2)
                val width = abs(x2 - x1).coerceAtLeast(8f)
                val height = abs(y2 - y1).coerceAtLeast(8f)
                return ScreenRect(left, bottom, width, height)
            }
        }
        val half = (fallbackRadius * projection.scale).toFloat().coerceAtLeast(8f)
        val cx = projection.x(worldPos.x)
        val cy = projection.y(worldPos.y)
        return ScreenRect(cx - half, cy - half, half * 2f, half * 2f)
    }
}

/**
 * Batched multi-layer faction-colored building ghost drawer backed by [SandboxGraphics].
 * Always pair calls with `try { ... } finally { end() }` so `playerColorShader` is restored.
 */
internal interface BuildingGhostBatchDrawer {
    fun drawGhost(
        typeId: String,
        worldPos: Position,
        ownerPlayerId: String,
        tint: BuildingGhostProjection.GhostTint,
    ): Boolean

    fun end()
}
