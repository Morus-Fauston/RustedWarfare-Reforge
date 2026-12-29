package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.utils.ScreenUtils
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.core.content.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

@Tag("gl-visual")
class UnitEncyclopediaPreviewTest {
    @Test fun colorsAndMotion(@TempDir root: Path) = MenuGlHarness.run {
        ModMechScene.prepare(root)
        val result = ContentLoader.loadContentPacks(listOf(root))
        val content = assertIs<ContentResult.Success<LoadedContentSet>>(result, result.toString()).value
        val batch = SpriteBatch()
        val view = UnitEncyclopediaPreviewRenderer(content,null)
        try {
            val area = Rectangle(0f,0f,320f,320f)
            fun draw(seat: Int = 0, pose: PreviewPose = PreviewPose.IDLE, angle: Float = 0f, ticks: Float = 0f): Int {
                ScreenUtils.clear(.1f,.2f,.3f,1f)
                batch.begin()
                assertTrue(view.draw(batch,"sentinel",area,pose,seat,angle,ticks))
                batch.end()
                val image = Pixmap.createFromFrameBuffer(0,0,320,320)
                return try { image.pixels.hashCode() } finally { image.dispose() }
            }
            val first = draw()
            assertEquals(3L,view.visibleLayers)
            assertEquals(10,(0..9).map { draw(it) }.distinct().size)
            assertNotEquals(first,draw(angle = 90f))
            assertEquals(first,draw(angle = 360f))
            for (pose in PreviewPose.entries) {
                val before = draw(pose = pose)
                assertNotEquals(before,draw(pose = pose, ticks = 7f))
            }
            assertEquals(setOf("sentinel"), view.resident)
        } finally { view.close(); batch.dispose() }
        assertTrue(view.resident.isEmpty())
    }
}
