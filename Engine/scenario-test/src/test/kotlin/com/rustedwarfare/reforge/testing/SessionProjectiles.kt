package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

internal class SessionProjectiles(private val policy: JsonObject, private val tokenBudget: Int = 65_536) {
    private val missing = policy.objects("minimumBirths").toMutableSet()
    private val visible = mutableMapOf<String, String>()
    private val spider = mutableMapOf<String, Pair<Long, JsonElement>>()
    private val styles = setOf("STANDARD", "SUBMARINE_MISSILE", "SUBMARINE_TORPEDO", "AA_BEAM", "NUCLEAR",
        "SPIDER_LIGHTNING", "AMPHIBIOUS_LIGHTNING", "INTERCEPTOR", "SCOUT_PAYLOAD", "MECH_FLAME",
        "BOMBER_BOMB", "BOMBER_DEPTH_CHARGE")

    fun observe(sample: JsonObject, units: Map<String, JsonObject>, prior: Map<String, JsonObject>) {
        val tick = sample.integer("stepIndex")
        val retired = sample.objects("events").filter { it.text("kind") in
            setOf("attachment-slot-destroyed", "attachment-slot-emptied") }.map { it["unitId"] }
        val active = sample.objects("projectiles")
        val events = sample.objects("projectileEvents")
        for (shot in events + active) {
            val key = shot.text("token")
            val style = shot["appearance"]?.jsonPrimitive?.content ?: "STANDARD"
            val born = shot["kind"] == s("born")
            if (born) check(key in visible || visible.size < tokenBudget) {
                "Insufficient evidence: projectile identity budget $tokenBudget exceeded"
            }
            val source = shot["sourceUnitId"] ?: (shot["beam"] as? JsonObject)?.get("visibleSourceUnitId")
            val id = source?.jsonPrimitive?.contentOrNull
            var unit = units[id]
            val mount = shot["sourceWeaponName"]?.jsonPrimitive?.contentOrNull
            val proof = spider[key]
            if (proof != null) {
                check(!born || proof.first == tick)
                if (id != null) check(source == proof.second && mount == if (style == "INTERCEPTOR") "silo" else "1")
            } else {
                if (source in retired && unit?.get("typeId") == s("modularSpider_emptySlot") &&
                    prior[id]?.number("constructionProgress") == 1.0) unit = prior[id]
                val type = unit?.id("typeId")
                if (type != null) check(when (type) {
                    "attackSubmarine" -> style in setOf("SUBMARINE_MISSILE", "SUBMARINE_TORPEDO")
                    "amphibiousJet" -> style == "AMPHIBIOUS_LIGHTNING" && mount in setOf("left", "right")
                    "modularSpider_lightning" -> style == "SPIDER_LIGHTNING" && mount == "1"
                    "modularSpider_antinuke" -> style == "INTERCEPTOR" && mount == "silo"
                    "modularSpider", "nukeLauncherC" -> style == "NUCLEAR"
                    "antiNukeLauncherC" -> style == "INTERCEPTOR"
                    "mechFlame" -> style == "MECH_FLAME" && mount in setOf("2", "3")
                    "aaBeamGunship", "aaBeamGunship_afterburn" -> style == "AA_BEAM" && mount == "1"
                    "bomber" -> style == mapOf("1" to "BOMBER_BOMB", "2" to "BOMBER_DEPTH_CHARGE")[mount]
                    "nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand" ->
                        style == mapOf("botTurret" to "SCOUT_PAYLOAD", "antiNuke" to "INTERCEPTOR").getOrDefault(mount, "STANDARD")
                    else -> style == "STANDARD"
                }) { "$type/$mount invalid appearance $style" }
                if (born && type in setOf("modularSpider_lightning", "modularSpider_antinuke"))
                    spider[key] = tick to requireNotNull(source)
            }
            check(style in styles && (key !in visible || visible[key] == style))
            if (born) {
                visible[key] = style
                if (unit != null) missing.removeAll { wanted ->
                    unit["ownerPlayerId"] == wanted["ownerPlayerId"] && unit["typeId"] == wanted["typeId"] &&
                        (shot["sourceWeaponName"] ?: JsonNull) in wanted.arrayAt("weaponNames") && shot["targetUnitId"] == wanted["targetUnitId"]
                }
            }
            if ("kind" !in shot && policy["projectileBirthsRequired"] == b(true)) check(key in visible) { "Missing birth $key" }
            geometry(style, shot)
        }
        for (weapon in sample.objects("weapons")) check(units.getValue(weapon.id("unitId"))["alive"] == b(true))
    }

    private fun geometry(style: String, shot: JsonObject) {
        if (style == "MECH_FLAME") check((shot["targetUnitId"] ?: JsonNull) == JsonNull)
        val beam = style == "AA_BEAM"
        val lightning = style.endsWith("_LIGHTNING")
        if (!beam) check((shot["beam"] ?: JsonNull) == JsonNull)
        if (!lightning) check((shot["lightning"] ?: JsonNull) == JsonNull)
        if (!beam && !lightning) return
        check(listOf("ground", "missile", "ballistic", "areaExpansion").all { (shot[it] ?: JsonNull) == JsonNull })
        val line = shot.objectAt(if (beam) "beam" else "lightning")
        check(line.objectAt("end").size == 2)
        TraceSampleValidators.point(line.objectAt("end"))
        line.number("endHeight")
        if (beam) {
            check(line.size == 3 && line.number("textureOffset") >= 0)
            if ("kind" in shot) check(shot.text("kind") in setOf("born", "rearmed", "impact", "expired", "target-ended"))
            else check("sourceUnitId" !in shot)
        } else check(line.size == 2)
    }

    fun finish() = check(missing.isEmpty()) { "Missing projectile births $missing" }
}
