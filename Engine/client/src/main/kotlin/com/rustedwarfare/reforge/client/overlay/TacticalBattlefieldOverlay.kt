package com.rustedwarfare.reforge.client.overlay
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

internal data class QueuedBuildGhostView(
    val builderUnitId: String,
    val builderPosition: Position,
    val queueIndex: Int,
    val buildingTypeId: String,
    val position: Position,
    val displayRadius: Double,
    val blueprintId: String? = null,
)

/**
 * Thin compatibility facade delegating directly to [BattlefieldOverlayRenderer] (`ENG-P023-003`).
 */
internal object TacticalBattlefieldOverlay {
    const val MAX_MULTI_SELECT_RANGE_CIRCLES: Int = BattlefieldOverlayRenderer.MAX_MULTI_SELECT_RANGE_CIRCLES
    const val QUEUED_GHOST_ALPHA: Float = BattlefieldOverlayRenderer.QUEUED_GHOST_ALPHA

    fun filterRangeCircleUnits(
        selectedUnits: List<UnitObservation>,
        primaryUnitId: String?,
    ): List<UnitObservation> = BattlefieldOverlayRenderer.filterRangeCircleUnits(selectedUnits, primaryUnitId)

    fun drawOutOfBoundsVoidAndMapFogBase(
        shapes: ShapeRenderer,
        projection: MapProjection,
    ) = BattlefieldOverlayRenderer.drawOutOfBoundsVoidAndMapFogBase(shapes, projection)

    fun drawConstructionGhosts(
        batch: SpriteBatch,
        session: SandboxSession,
        projection: MapProjection,
        activePreview: ConstructionPreview?,
        spriteProvider: (String) -> TextureRegion?,
        stampPreview: BlueprintStampPreview? = null,
        rebuildMode: Boolean = false,
        ghostDrawer: BuildingGhostBatchDrawer? = null,
        linePreviews: List<ConstructionPreview> = emptyList(),
    ) = BattlefieldOverlayRenderer.drawConstructionGhosts(
        batch = batch,
        session = session,
        projection = projection,
        activePreview = activePreview,
        spriteProvider = spriteProvider,
        stampPreview = stampPreview,
        rebuildMode = rebuildMode,
        ghostDrawer = ghostDrawer,
        linePreviews = linePreviews,
    )

    fun drawTacticalWireframes(
        shapes: ShapeRenderer,
        session: SandboxSession,
        projection: MapProjection,
        constructionPreview: ConstructionPreview?,
        theme: UiTheme,
        stampPreview: BlueprintStampPreview? = null,
        rebuildMode: Boolean = false,
        blueprintDragBox: Pair<Position, Position>? = null,
        blueprintDragBoxKind: BlueprintDragBoxKind? = null,
        linePreviews: List<ConstructionPreview> = emptyList(),
    ) = BattlefieldOverlayRenderer.drawTacticalWireframes(
        shapes = shapes,
        session = session,
        projection = projection,
        constructionPreview = constructionPreview,
        theme = theme,
        stampPreview = stampPreview,
        rebuildMode = rebuildMode,
        blueprintDragBox = blueprintDragBox,
        blueprintDragBoxKind = blueprintDragBoxKind,
        linePreviews = linePreviews,
    )
}
