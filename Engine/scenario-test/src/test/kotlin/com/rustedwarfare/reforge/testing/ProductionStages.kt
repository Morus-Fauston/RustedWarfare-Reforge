package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

internal class ProductionStages(private val family: String) {
    private val air = family == "air-transport"
    private val craft = if (air) "dropship" else "hovercraft"
    private var factory: JsonElement? = null
    private var product: JsonElement? = null
    private var worker: JsonObject? = null
    private var home = false
    private var locked = false
    private var full = false
    private var refired = false
    private var recovered = false
    private var done = false

    fun action(id: String, action: JsonObject) {
        when (id) {
            "board" -> check(action["direction"] == s("UP"))
            "start-unload", "cancel-unload", "resume-unload" -> check(action["unloading"] == b(id != "cancel-unload"))
            "move-released" -> check(worker?.get("unitId") == action["unitId"])
            "dive", "fly", "dive-again" -> if (family == "amphibious") check(action["flying"] == b(id == "fly"))
        }
    }

    fun observe(id: String?, units: Collection<JsonObject>, sample: JsonObject) {
        if (family != "aa-afterburn") return
        val plane = units.filter { it["ownerPlayerId"] == s("p1") &&
            it.id("typeId") in setOf("aaBeamGunship", "aaBeamGunship_afterburn") }.ifEmpty { return }.single()
        if (product == null) product = plane.required("unitId")
        check(product == plane["unitId"])
        val energy = plane.objectAt("energy")
        if (!home && plane["typeId"] == s("aaBeamGunship")) {
            locked = locked || energy["recharging"] == b(true)
            full = full || locked && energy["recharging"] == b(false) && energy.number("current") == 6.0
            refired = refired || full && energy.number("current") < 6
        }
        if (id == "automatic-recovery" && sample.objects("events").any {
            it["kind"] == s("unit-action-automatic") && it["unitId"] == product
        }) {
            check(plane["typeId"] == s("aaBeamGunship") && energy.number("current") == 6.0)
            check(plane.objectAt("unitActions").number("automaticCooldown") == 60.0)
            check(obj("x" to n(750), "y" to n(50)).same(plane["moveTarget"]))
            recovered = true
        }
    }

    fun end(id: String, units: Collection<JsonObject>) {
        fun owned(type: String) = units.single { it["ownerPlayerId"] == s("p1") && it["typeId"] == s(type) }
        fun x(type: String) = owned(type).objectAt("position").number("x")
        val aa = "aaBeamGunship"
        val jet = "amphibiousJet"
        if (id == "select-center" && family != "aa-afterburn")
            check(units.filter { it["ownerPlayerId"] == s("p1") }.single()["typeId"] == s("commandCenter"))
        when (family) {
            "aa-afterburn" -> when (id) {
                "wait-air-3" -> check(owned(aa).number("maxHealth") == 2500.0)
                "approach-air" -> check(x(aa) > 400)
                "stop-home" -> { check(x(aa) < 350 && owned(aa)["moveTarget"] == JsonNull); home = true }
                "burn-move" -> check(x("aaBeamGunship_afterburn") < 200)
                "final-stop" -> { check(owned(aa)["moveTarget"] == JsonNull); done = true }
            }
            "amphibious" -> when (id) {
                "finish-t1" -> {
                    val unit = owned("airFactory")
                    check(unit.number("constructionProgress") == 1.0)
                    factory = unit["unitId"]
                }
                "finish-upgrade" -> check(owned("airFactoryT2")["unitId"] == factory)
                "finish-jet" -> check(owned(jet).number("maxHealth") == 530.0)
                "fly-water", "fly" -> check(owned(jet).number("height") > 18)
                "dive" -> check(owned(jet).number("height") == -8.0)
                "move-shore" -> check(x(jet) > 350 && owned(jet).objectAt(jet)["movementType"] == s("WATER"))
                "cross-shore" -> check(x(jet) < 350)
                "stop-flight" -> check(owned(jet)["moveTarget"] == JsonNull)
                "stop-final" -> {
                    check(owned(jet)["moveTarget"] == JsonNull && owned(jet).number("height") == -8.0)
                    for ((key, health) in listOf("c" to 150, "d" to 1000))
                        check(units.single { it["unitId"] == s(key) }.number("health") < health)
                    done = true
                }
            }
            "transport", "air-transport" -> when (id) {
                if (air) "finish-t1" else "finish-factory" ->
                    check(owned(if (air) "airFactory" else "seaFactory").number("constructionProgress") == 1.0)
                if (air) "finish-air" else "produce-craft" -> check(owned(craft).number("maxHealth") == if (air) 500.0 else 450.0)
                "board" -> check(units.none { it["typeId"] == s("builder") })
                "cross-water" -> check(x(craft) > 400)
                "return-land" -> check(x(craft) < 350)
                "stop-land" -> check(owned(craft)["moveTarget"] == JsonNull)
                "resume-unload" -> {
                    val released = owned("builder")
                    check(released.number("health") == 170.0)
                    worker = released
                    done = !air
                }
                "stop-released" -> if (air) {
                    val position = requireNotNull(worker).objectAt("position")
                    val builder = owned("builder")
                    check(builder["moveTarget"] == JsonNull && x("builder") < position.number("x"))
                    check(builder.objectAt("position").number("y") > position.number("y"))
                    done = true
                }
            }
            else -> error("Unknown production contract $family")
        }
    }

    fun finish() = check(done && (family != "aa-afterburn" || home && locked && full && refired && recovered))
}
