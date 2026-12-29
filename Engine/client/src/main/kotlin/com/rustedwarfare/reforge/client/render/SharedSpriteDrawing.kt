package com.rustedwarfare.reforge.client.render

import com.badlogic.gdx.graphics.Pixmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Generate only the requested atlas entry. Coordinates are local to the sprite. */
internal object SharedSpriteDrawing {
    fun draw(name: String, size: Int): Pixmap {
        val pm = Pixmap(size, size, Pixmap.Format.RGBA8888)
        pm.blending = Pixmap.Blending.None
        val key = name.removeSuffix(".png")
        if (key.startsWith("insect_")) drawInsect(pm,key.removePrefix("insect_"))
        else if (key.startsWith("icon_") || key == "no_icon") drawIcon(pm, key)
        else if ("turret" in key) drawTurret(pm, key)
        else for (j in 0 until size) for (i in 0 until size) {
            val x = (2.0 * i + 1) / size - 1.0
            val y = (2.0 * j + 1) / size - 1.0
            val r = StrictMath.hypot(x,y)
            val fade = max(0.0, 1.0 - r)
            val a = when (key) {
                "white_pixel" -> 1.0
                "blank" -> 0.0
                "spark" -> max(fade,1 - min(abs(x),abs(y))*9) * fade * 2
                "glow_sharp" -> fade * fade * fade * 2.5
                "shockwave_normal_128", "area_guide" -> 1 - abs(r - .84)*16
                "cone_inverted_normal_128" -> if (abs(x) < (1-y)*.45) (y+1)*.5 else 0.0
                "ripple", "ripple_normal_128" -> (.5+.5*StrictMath.cos(r*24))*fade
                "debug_marker" -> if (abs(x)<.08 || abs(y)<.08) 1.0 else 0.0
                "beam1", "beam3" -> (1-abs(x)) * (if (key == "beam3") 1.5 else 1.0)
                "beam1_start" -> (1-abs(x)) * (.5+.5*y)
                "beam1_end" -> (1-abs(x)) * (.5-.5*y)
                "lighting_charge", "lighting_charge2" -> fade * (1 + StrictMath.cos(8*StrictMath.atan2(y,x)+r*6))
                "lightning_shock" -> 1 - abs(x - .2*StrictMath.sin(13*y))*8
                else -> fade*fade
            }
            val color = when (key) {
                "glow_green" -> 0x80ff96
                "debug_marker" -> 0xff6476
                "lighting_charge", "lighting_charge2", "lightning_shock" -> 0x9de3ff
                else -> 0xffffff
            }
            pm.drawPixel(i,j,(color shl 8) or (255*a.coerceIn(0.0,1.0)).roundToInt())
        }
        return pm
    }

    private fun drawInsect(p: Pixmap, kind: String) {
        val shell = 0x263044ff
        val rim = 0x94c4aaff.toInt()
        val team = 0x00b300ff
        val highlight = 0xe8ffdbff.toInt()
        fun disc(x: Int, y: Int, r: Int, color: Int) {
            p.setColor(shell)
            p.fillCircle(x,y,r)
            p.setColor(color)
            p.fillCircle(x,y,r-2)
            p.setColor(highlight)
            p.fillCircle(x-r/3,y-r/3,1)
        }
        if (kind in setOf("bugNest","bugGenerator","bugExtractor","bugTurret")) {
            val n = when (kind) { "bugNest" -> 6; "bugGenerator" -> 3; "bugExtractor" -> 4; else -> 5 }
            for (i in 0 until n) {
                val angle = 2 * StrictMath.PI * i / n
                disc(24 + (14 * StrictMath.cos(angle)).roundToInt(),24 + (14 * StrictMath.sin(angle)).roundToInt(),8,rim)
            }
            disc(24,24,12,team)
            if (kind == "bugTurret") {
                p.setColor(shell)
                p.fillRectangle(21,2,7,22)
                p.setColor(rim)
                p.fillRectangle(22,2,3,19)
            } else disc(24,24,if (kind == "bugNest") 7 else 5,0xd79358ff.toInt())
            return
        }
        for (side in listOf(-1,1)) {
            p.setColor(shell)
            for (i in 0..2) {
                val y = 15 + 9*i
                p.drawLine(24,y,24+side*17,y+5*(i-1))
                p.drawLine(24+side*17,y+5*(i-1),24+side*20,y+8*(i-1))
            }
            p.fillTriangle(24,16,24+side*11,10,24+side*8,2)
            if (kind == "bugFly") disc(24+side*13,25,9,0x90daedba.toInt())
        }
        disc(24,14,8,rim)
        disc(24,28,if (kind == "ladybug") 15 else 12,team)
        if (kind == "bugSpore") disc(24,29,7,0xe0b469ff.toInt())
        else {
            p.setColor(shell)
            p.drawLine(24,18,24,39)
            for (x in listOf(18,30)) p.fillCircle(x,28,if (kind == "ladybug") 4 else 2)
        }
    }

    private fun drawIcon(p: Pixmap, key: String) {
        p.setColor(0.06f,.14f,.2f,.95f)
        p.fillCircle(16,16,15)
        p.setColor(.45f,.91f,1f,1f)
        p.drawCircle(16,16,14)
        when (key) {
            "icon_on" -> { p.drawCircle(16,17,8); p.fillRectangle(15,6,3,11) }
            "icon_off", "no_icon" -> { p.drawCircle(16,16,8); p.drawLine(8,8,24,24) }
            "icon_build" -> { p.fillRectangle(6,14,20,4); p.fillRectangle(14,6,4,20) }
            "icon_attack_point" -> {
                p.drawCircle(16,16,7); p.drawLine(16,4,16,28); p.drawLine(4,16,28,16)
            }
            "icon_nuke_stockpile" -> { p.fillTriangle(16,5,10,23,22,23); p.fillCircle(16,25,2) }
            "icon_sell_top" -> { p.drawCircle(16,13,7); p.drawLine(16,6,16,20); p.fillRectangle(9,23,14,2) }
            else -> {
                val top = if (key == "icon_downgrade") 25 else 7
                p.fillTriangle(16,top,7,16,25,16)
                p.fillRectangle(14, min(16,32-top),5,9)
                if (key.endsWith("_top")) p.fillRectangle(7,4,18,2)
            }
        }
    }

    private fun drawTurret(p: Pixmap, key: String) {
        val large = key.startsWith("large") || key.startsWith("mega") || key.startsWith("experimental")
        p.setColor(.16f,.21f,.24f,1f)
        p.fillCircle(15,16,if (large) 12 else 9)
        p.setColor(.55f,.64f,.68f,1f)
        p.fillRectangle(9,10,12,13)
        p.fillRectangle(18,14,14,5)
        if (large) p.fillRectangle(17,9,13,3)
        p.setColor(.1f,.9f,.18f,1f)
        p.fillRectangle(10,12,5,9)
        if ("laser" in key || "nano" in key) {
            p.setColor(.35f,.95f,1f,1f)
            p.fillCircle(28,16,3)
        }
    }
}
