package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.core.content.*
import kotlin.test.*

class ModAnimationTest {
    @Test fun laterUnboundActionDoesNotCancelThePulse() {
        val clip = VisualClip("kick",setOf("shoot"),emptyList(),10f,false,0f,0f)
        val names = mapOf("mod-action:deploy" to "kick")
        val events = listOf("mod-action:deploy","mod-action:other").map {
            com.rustedwarfare.reforge.core.sim.Event(it,"a")
        }
        assertSame(clip,animationPulse("a",events,listOf(clip),names))
        assertNull(animationPulse("b",events,listOf(clip),names))
    }

    @Test fun channelsTransitionAndReverse() {
        val keys = listOf(KeyPoint(0f,0f),KeyPoint(10f,100f))
        val clip = VisualClip("walk",setOf("move"),listOf(AnimationTrack("arm1","dir",keys)),10f,true,4f,4f)
        val player = KeyframeAnimationPlayer()
        player.select(clip,0f)
        assertEquals(10f,player.value("arm1","dir",2f))
        assertEquals(80f,player.value("arm1","dir",12f))
        player.select(null,12f)
        assertEquals(40f,player.value("arm1","dir",14f))
        assertEquals(0f,player.value("arm1","dir",16f))
    }
}
