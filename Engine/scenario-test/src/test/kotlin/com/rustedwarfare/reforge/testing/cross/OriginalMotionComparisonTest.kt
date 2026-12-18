package com.rustedwarfare.reforge.testing.cross

import com.rustedwarfare.reforge.testing.*
import kotlin.test.*
import kotlinx.serialization.json.*

/** Literal tool evidence exercises the public file entry; it is never original runtime evidence. */
class OriginalMotionComparisonTest {
    @Test fun `deceleration platform survives transition band and never selects a later first low interval`() {
        fun events(speeds: List<Double>): Map<String,MotionInterval> {
            var x=300.0
            val points=listOf(MotionPoint(0,0.0,0,0,x,200.0,90.0,obj("x" to n(360),"y" to n(200)),obj()))+
                speeds.mapIndexed{i,v->x+=v;MotionPoint(i+1,(i+1).toDouble(),0,0,x,200.0,90.0,obj("x" to n(360),"y" to n(200)),obj())}
            return MotionRules.events(MotionTrace("core",points,obj("inputs" to array(emptyList()))),obj("category" to s("arrival-deceleration-settle"),"move" to array(listOf(n(360),n(200)))))
        }
        val observed=events(List(7){1.1}+listOf(1.04,1.02,1.02))["arrival-deceleration"]!!
        assertEquals(8.0,observed.low);assertEquals(9.0,observed.high);assertEquals(10,observed.confirmed)
        assertNull(events(List(7){1.1}+listOf(1.04,1.02,1.04,1.02,1.02))["arrival-deceleration"])
    }

    @Test fun `local event width insufficiency cannot hide confirmed numeric failure and cannot grant a pass`() {
        fun trace(role: String,offset: Double): MotionTrace {
            val times=if(role=="original")listOf(0.0,1.5)+(2..218).map{it.toDouble()}else(0..218).map{it.toDouble()}
            val points=times.mapIndexed{i,q->val x=300+minOf(q,200.0)+(if(q>=2)offset else 0.0)
                MotionPoint(i,q,0,0,x,200.0,90.0,if(q<200)obj("x" to n(500),"y" to n(200))else JsonNull,obj("fixture" to s("width-$q")))}
            val input=obj("sequence" to n(0),"q" to n(0),"action" to s("move"),"target" to obj("x" to n(500),"y" to n(200)),"raw" to obj())
            return MotionTrace(role,points,obj("inputs" to array(listOf(input))))
        }
        val case=obj("id" to s("OM01E"),"category" to s("aligned-horizontal"),"move" to array(listOf(n(500),n(200))))
        val unavailable=MotionRules.compare(case,trace("core",0.0),trace("original",0.0))
        assertEquals(3,unavailable.code);assertTrue(unavailable.details.arrayAt("unavailableComparisons").isNotEmpty())
        val failed=MotionRules.compare(case,trace("core",5.0),trace("original",0.0))
        assertEquals(2,failed.code);assertNotEquals(JsonNull,failed.first)
        assertTrue(failed.details.arrayAt("unavailableComparisons").isNotEmpty())
    }

    @Test fun `native deceleration confirmation uses its own pre post despite an intervening zero delta displacement`() {
        var x=300.0
        val target=obj("x" to n(360),"y" to n(200))
        val points=mutableListOf(MotionPoint(0,0.0,0,0,x,200.0,90.0,target,obj()))
        for((i,speed)in (List(7){1.1}+listOf(1.04,1.02)).withIndex()){x+=speed;points+=MotionPoint(i+1,(i+1).toDouble(),0,0,x,200.0,90.0,target,obj())}
        // The extra observed zero-I state is retained. The next positive callback's pre is authoritative.
        x+=5;points+=MotionPoint(10,9.0,0,0,x,200.0,90.0,target,obj())
        val values=MutableList(50){n(0)};values[9]=n(x.toFloat().toRawBits());values[10]=n(200f.toRawBits());values[11]=n(0f.toRawBits());values[19]=n(1)
        values[22]=n(360f.toRawBits());values[23]=n(200f.toRawBits());values[30]=n(1f.toRawBits())
        points+=MotionPoint(11,10.0,0,0,x+1.02,200.0,90.0,target,obj("raw" to obj("values" to array(values))))
        val case=obj("category" to s("arrival-deceleration-settle"),"move" to array(listOf(n(360),n(200))))
        val event=MotionRules.events(MotionTrace("original",points,obj("inputs" to array(emptyList()))),case)["arrival-deceleration"]!!
        assertEquals(9.0,event.high);assertEquals(11,event.confirmed)
    }

    @Test fun `partial metric RMSE cannot prove failure of the missing fixed full set`() {
        fun trace(role: String): MotionTrace {
            val times=if(role=="original")listOf(0,3,24)else(0..24).toList()
            val points=times.mapIndexed{i,q->MotionPoint(i,q.toDouble(),0,0,300.0,200.0,if(role=="core" && q>0)97.0 else 90.0,
                obj("x" to n(500),"y" to n(200)),obj("fixture" to s("partial-$q")))}
            return MotionTrace(role,points,obj("inputs" to array(listOf(obj("sequence" to n(0),"q" to n(0),"action" to s("move"),"target" to obj("x" to n(500),"y" to n(200)),"raw" to obj())))))
        }
        val case=obj("id" to s("OM01E"),"category" to s("aligned-horizontal"),"move" to array(listOf(n(500),n(200))))
        val result=MotionRules.compare(case,trace("core"),trace("original"))
        assertEquals(3,result.code,result.toString());assertEquals(JsonNull,result.first)
        val heading=result.details.objectAt("metrics").objectAt("heading")
        assertTrue(heading.number("rmse")>5);assertEquals(b(false),heading["completeMetricCoverage"])
    }
}
