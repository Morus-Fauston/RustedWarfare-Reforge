package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets

/** One parent transform also covers manual drawing and modal children of a page. */
internal class SafePageLayer(page: Actor) : Group() {
    init {
        touchable = Touchable.childrenOnly
        addActor(page)
    }

    fun fit(w: Float, h: Float, margin: DisplaySafeInsets) {
        val availableW = (w - margin.left - margin.right).coerceAtLeast(1f)
        val availableH = (h - margin.top - margin.bottom).coerceAtLeast(1f)
        // Preserve the supported minimum canvas without cropping either end.
        val factor = if (margin.isZero) 1f else minOf(1f, availableW / 960f, availableH / 640f)
        setTransform(!margin.isZero)
        setBounds(margin.left, margin.bottom, availableW / factor, availableH / factor)
        setScale(factor)
    }
}
