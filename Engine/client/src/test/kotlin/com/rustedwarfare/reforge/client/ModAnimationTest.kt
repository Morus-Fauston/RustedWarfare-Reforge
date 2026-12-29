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

    @Test fun terminalPulseCueIsEmittedOnceEvenAcrossSkippedFrames() {
        val start = EffectCue(0f,listOf("start"),0f,0f)
        val end = EffectCue(3f,listOf("finish"),0f,0f)
        val pulse = VisualClip("fire",setOf("attack"),emptyList(),3f,false,0f,0f,listOf(start,end))
        for (time in listOf(13f,15f)) {
            val player = KeyframeAnimationPlayer()
            player.select(pulse,10f,true)
            val received = mutableListOf<EffectCue>()
            for (now in listOf(10f,12f,time,time)) player.crossed(now) { received.add(it) }
            assertEquals(listOf(start,end),received)
        }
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

    @Test fun legacyRangesHoldFramesAndParticleFramesBounce() {
        val track = AnimationTrack("body","frame",listOf(KeyPoint(0f,0f),KeyPoint(4f,1f),KeyPoint(8f,2f)))
        val clip = VisualClip("animation_moving_",setOf("moving"),listOf(track),12f,false,0f,0f)
        val player = KeyframeAnimationPlayer()
        player.select(clip,0f)
        assertEquals(listOf(0f,1f,2f,0f),listOf(3f,4f,11f,12f).map { player.value("body","frame",it) })
        val seq = EffectFrames("shockwave",1,3,.5f,true,true,emptyMap())
        assertEquals(listOf(1,2,3,2,1,2),(0..5).map { seq.frame(it*2f) })
    }
}
