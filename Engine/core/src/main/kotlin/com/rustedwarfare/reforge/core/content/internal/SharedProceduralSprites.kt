package com.rustedwarfare.reforge.core.content.internal

import java.nio.file.Path
import java.nio.file.Paths

/** Typed in-memory address. A real file with the same name can never enter this namespace. */
internal class SharedProceduralSprites private constructor(
    val name: String, val size: Int, address: Path = Paths.get("builtin", name),
) : Path by address {
    override fun normalize(): Path = this
    override fun toAbsolutePath(): Path = this
    override fun toString() = "SHARED:$name"

    companion object {
        private val assets = listOf(
            "light_25.png", "light_50.png", "spark.png", "blank.png",
            "white_pixel.png", "glow_sharp.png", "glow_green.png", "shockwave_normal_128.png",
            "cone_inverted_normal_128.png", "ripple.png", "ripple_normal_128.png", "lighting_charge.png",
            "lighting_charge2.png", "lightning_shock.png", "beam1.png", "beam1_start.png",
            "beam1_end.png", "beam3.png", "area_guide.png", "debug_marker.png",
            "no_icon.png", "icon_on.png", "icon_off.png", "icon_build.png",
            "icon_upgrade.png", "icon_upgrade_top.png", "icon_downgrade.png", "icon_sell_top.png",
            "icon_nuke_stockpile.png", "icon_attack_point.png", "leg.png", "foot.png", "nano_turret.png", "turret_small.png",
            "small_laser_turret.png", "small_laser_turretT2.png", "large_turret.png", "mega_tank_turret.png",
            "mega_tank_turret2.png", "experimental_tank_turret3.png",
        ).associate { name ->
            val size = when (name) {
                "white_pixel.png", "blank.png" -> 1
                "light_25.png" -> 25
                "light_50.png" -> 50
                "spark.png" -> 16
                else -> if (name.endsWith("_128.png")) 128 else 32
            }
            name.lowercase() to SharedProceduralSprites(name, size)
        }

        fun insect(id: String) = SharedProceduralSprites("insect_$id.png", 48)

        fun resolve(raw: String): SharedProceduralSprites? =
            if (raw.startsWith("SHARED:", true)) assets[raw.substring(7).lowercase()] else null
    }
}
