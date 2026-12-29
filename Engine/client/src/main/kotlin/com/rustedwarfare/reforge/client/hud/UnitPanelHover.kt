package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2

internal class UnitPanelHover(private val renderer: HudActionKeyRenderer) {
    private val cursor = Vector2()

    fun draw(overlay: InGameHudOverlay, snapshot: HudSnapshot, card: Rectangle?, batch: Batch, white: TextureRegion, alpha: Float) {
        val tip = snapshot.selectionCard?.modified ?: return
        val stage = overlay.stage ?: return
        val input = Gdx.input ?: return
        if (card == null) return
        stage.screenToStageCoordinates(cursor.set(input.x.toFloat(), input.y.toFloat()))
        if (card.contains(cursor)) {
            renderer.drawHoverTooltip(batch, white, tip, card.x, card.y + card.height,
                stage.height, false, snapshot.language, alpha)
        }
    }
}
