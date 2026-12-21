package com.rustedwarfare.reforge.client.assets

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.utils.Align

/** GL-thread-only first frame. Does not depend on the installed packs or settings store. */
internal class StartupTransitionRenderer(private val chinese: Boolean) : AutoCloseable {
    private val waiting = if (chinese) "正在准备游戏资源…" else "Preparing game assets..."
    private val failure = if (chinese) "资源准备失败，请检查存储空间并重启游戏" else "Setup failed. Check storage and restart."
    private val batch = SpriteBatch()
    private val shapes = ShapeRenderer()
    private val title = "RUSTED WARFARE  /  REFORGE"
    private val font = FreeTypeFontGenerator(Gdx.files.classpath(UiFontSet.REGULAR_FONT_PATH)).let { generator ->
        try {
            generator.generateFont(FreeTypeFontGenerator.FreeTypeFontParameter().apply {
                characters = title + waiting + failure
                size = 36
            })
        } finally {
            generator.dispose()
        }
    }
    private var clock = 0f

    fun draw(failed: Boolean) {
        val w = Gdx.graphics.width.toFloat()
        val h = Gdx.graphics.height.toFloat()
        val scale = minOf(w / 1280f, h / 720f)
        clock = (clock + Gdx.graphics.deltaTime) % 2f
        Gdx.gl.glClearColor(0.052f, 0.085f, 0.094f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        batch.projectionMatrix = batch.projectionMatrix.setToOrtho2D(0f, 0f, w, h)
        shapes.projectionMatrix = batch.projectionMatrix
        shapes.begin(ShapeRenderer.ShapeType.Filled)
        shapes.setColor(.19f, .26f, .28f, 1f)
        shapes.rect(w / 2 - 240 * scale, h / 2, 480 * scale, 5 * scale)
        if (failed) shapes.setColor(.96f, .39f, .19f, 1f) else shapes.setColor(.44f, .85f, .65f, 1f)
        val dx = if (failed) 0f else 360f * kotlin.math.abs(clock - 1)
        shapes.rect(w / 2 + (dx - 240) * scale, h / 2, (if (failed) 480f else 120f) * scale, 5 * scale)
        shapes.end()
        batch.begin()
        font.color = Color.WHITE
        font.data.setScale(scale)
        font.draw(batch, title, 0f, h / 2 + 86 * scale, w, Align.center, false)
        font.data.setScale(scale * .72f)
        font.draw(batch, if (failed) failure else waiting, 0f, h / 2 - 31 * scale, w, Align.center, false)
        batch.end()
    }

    override fun close() {
        font.dispose()
        shapes.dispose()
        batch.dispose()
    }
}
