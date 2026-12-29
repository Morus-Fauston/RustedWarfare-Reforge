package com.rustedwarfare.reforge.client.outgame

import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.core.content.*
import java.util.Locale

internal fun book(key: String) = UiStrings.get("encyclopedia.$key")

internal class UnitEncyclopediaDetailView(val entry: UnitEntry, catalog: UnitEncyclopediaCatalog) {
    data class Line(val text: String, val heading: Boolean = false, val target: String? = null)
    val lines = mutableListOf<Line>()
    private val unit = entry.definition
    private fun number(value: Number?) = value?.let {
        String.format(Locale.ROOT,"%.3f",it.toDouble()).trimEnd('0').trimEnd('.')
    } ?: "—"

    private fun section(title: String) { lines.add(Line(title,true)) }
    private fun row(vararg parts: Pair<String, Any>) {
        lines.add(Line(parts.joinToString("     /     ") { (key,value) -> book(key) + "  " + value }))
    }

    init {
        section(book("basic"))
        row("hp" to number(unit.maximumHealth), "armor" to number(unit.durability?.armor?.reduction ?: 0),
            "shield" to number(unit.shield?.maximum ?: 0))
        row("speed" to number(unit.movement.moveSpeed), "sight" to unit.fogOfWarSightRange,
            "capacity" to (unit.transportSettings?.capacity ?: when (unit.transport) {
                null -> 0
                TransportProfile.NAUTILUS_SUBMERGED -> 3
                else -> 4
            }))
        when (val hull = unit.movementCollision) {
            is MovementCollisionShape.Circle -> row("circle" to number(hull.radius))
            is MovementCollisionShape.Rectangle -> row("capsule" to (number(hull.length)+" × "+number(hull.width)))
        }
        section(book("cost"))
        val rate = unit.construction?.rate ?: unit.build?.rate
        val time = rate?.takeIf { it > 0 }?.let { number(1.0/(it*60.0))+" "+book("seconds") } ?: "—"
        val price = entry.price ?: number(unit.construction?.price ?: unit.build?.price)
        val parts = price.split(',', '|').map { token ->
            val key = token.trim().substringBefore('=').substringBefore(':').trim()
            val local = unit.customSchema.local[key]
            val global = unit.customSchema.global[key]
            val label = when {
                local != null -> book("local")+" "+local.displayName
                global != null -> book("global")+" "+global.displayName
                key == "credits" || key.toDoubleOrNull() != null -> book("credits")
                else -> key
            }
            if (token == "—") token else "$label " + token.substringAfter('=').substringAfter(':').trim()
        }
        lines.add(Line(parts.joinToString("    +    ")+"     /     "+time))

        unit.combat?.let { combat ->
            val weapons = combat.namedWeapons?.ordered
            if (weapons == null) weapon(combat, null) else weapons.filter { it.canShoot }.forEach { weapon(combat,it) }
        }
        for (kind in listOf("factory","build","transform","mount")) {
            val ids = entry.links[kind] ?: continue
            section(book(kind))
            for (id in ids) {
                val next = catalog.entries[id] ?: continue
                val flag = if (next.hidden) "     /     "+book("hiddenFlag") else ""
                lines.add(Line("→   "+next.title+flag,target = id))
            }
        }
    }

    private fun weapon(combat: CombatProfile, mount: NamedWeaponDefinition?) {
        val p = mount?.projectile ?: combat.projectile
        val name = mount?.name ?: "1"
        val shot = mount?.projectileName ?: p.appearance?.key ?: "1"
        section(book("weapon")+"  "+name+"     /     "+book("projectile")+"  "+shot)
        val splash = p.ground?.areaDamage ?: p.splash?.damage ?: 0f
        val radius = p.ground?.areaRadius ?: p.splash?.radius ?: 0f
        val edge = if (radius == 0f) splash else splash*.1f
        row("direct" to number(p.directDamage), "pierce" to number(p.damageModifiers.piercing),
            "velocity" to number(p.speed), "life" to number(p.life))
        row("splash" to (number(splash)+" / "+number(edge)), "radius" to number(radius))
        val delay = mount?.shootDelay ?: combat.shootDelay
        val range = number(mount?.minimumRange ?: 0)+"–"+number(mount?.maximumRange ?: combat.attackRange)
        val targets = buildList {
            if (mount?.canAttackLandUnits ?: unit.canAttackLandUnits) {
                // Firing conditions (including overWater) restrict the shooter, not the target medium.
                add(book("LAND"))
                add(book("SEA"))
            }
            if (mount?.canAttackFlyingUnits ?: unit.canAttackFlyingUnits) add(book("AIR"))
            if (mount?.canAttackUnderwaterUnits ?: unit.canAttackUnderwaterUnits) add(book("sub"))
        }
        row("range" to range, "rate" to number(if (delay > 0) 60.0/delay else null),
            "target" to targets.joinToString(" · ").ifBlank { "—" })
        val traits = buildList {
            if (p.instant) add(book("instant"))
            if (p.missile != null || p.steering != null) add(book("guided"))
            if (p.beam != null || p.laserEffect) add(book("beam"))
            if (p.lightning) add(book("electric"))
            if (p.flame) add(book("fire"))
            if (p.retargetOnDeath) add(book("retarget"))
            if (p.ballistic != null || p.ground != null) add(book("ballistic"))
            if (p.nonDeflectable) add(book("undeflect"))
            if (p.damageModifiers.effects?.let { it.hit.isNotEmpty() || it.explode.isNotEmpty() || it.expiry.isNotEmpty() } == true)
                add(book("split"))
        }
        row("special" to traits.joinToString(" · ").ifBlank { book("normal") })
    }
}
