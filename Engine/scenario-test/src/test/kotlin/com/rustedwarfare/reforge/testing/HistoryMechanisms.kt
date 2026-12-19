package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

/** Independent binary32 command clocks. Only current state and outstanding work survive a step. */
internal class HistoryMechanisms(private val policy: JsonObject, private val owner: JsonElement) {
    private data class State(var form: String, var timer: Int = 0, var deadline: Int = 0,
        var order: String? = null, var progress: Float = 0f, var draining: Boolean = false)
    private val units = mutableMapOf<String, State>()
    private val silos = mutableMapOf<String, Silo>()
    private val spider = if ("spiderMixedModules" in policy) SpiderHistory() else null
    private val map = policy["nautilusTerrain"]?.jsonObject
    private val water = map?.arrayAt("waterCells")?.map { it.jsonPrimitive.int }?.toSet().orEmpty()
    private var clock = 0
    private var born = 0L
    private var impacts = 0L

    fun action(row: JsonObject) {
        if (row["type"] != s("UnitAction")) return
        val id = row.id("unitId")
        val name = row.id("actionName")
        spider?.action(row)
        silos[id]?.order(row)
        units[id]?.let {
            check(it.order == null && row["cancelQueued"] == b(false))
            check(name == when (it.form) {
                "mechBunker" -> "deploy"
                "mechBunkerDeployed" -> "undeploy"
                "nautilusSubmarine" -> "surface"
                "nautilusSubmarineSurface" -> "dive"
                "aaBeamGunship" -> "afterBurn"
                "aaBeamGunship_afterburn" -> "cancelBurn"
                else -> error("Invalid action on ${it.form}")
            })
            it.order = name
        }
    }

    fun observe(phase: String, sample: JsonObject, current: Map<String, JsonObject>) {
        val step = phase == "step"
        if (step) clock = (clock.toFloat() + 16.666666f).toInt()
        spider?.observe(phase, sample, current)
        val expected = mutableListOf<Pair<String, String>>()
        var launched = 0
        for ((id, u) in current) {
            val type = u.id("typeId")
            if (type == "nukeLauncherC" || type == "antiNukeLauncherC") {
                check(u.number("nuclearDoors") in 0.0..1.0)
                if (u["ownerPlayerId"] != owner) {
                    check(id !in silos && (u["unitActions"] ?: JsonNull) == JsonNull)
                    continue
                }
                val silo = silos.getOrPut(id) { Silo(type == "antiNukeLauncherC") }
                val completion = silo.advance(step, u, sample)
                if (completion != null) {
                    if (completion == "launchNuke") launched++
                    if (completion != "buildAntiNuke") expected.add(id to "unit-action-completed")
                }
            }
            if (u["ownerPlayerId"] != owner) continue
            val aa = "unitActionStages" in policy && type in setOf("aaBeamGunship", "aaBeamGunship_afterburn")
            val bunker = "bunkerStages" in policy && type in setOf("mechBunker", "mechBunkerDeployed")
            val naval = map != null && type.startsWith("nautilusSubmarine")
            if (!aa && !bunker && !naval) { check(id !in units); continue }
            val first = id !in units
            val state = units.getOrPut(id) { State(if (aa) "aaBeamGunship" else type) }
            if (!first && step && u["alive"] == b(true) && (!naval || u.number("constructionProgress") == 1.0)) {
                if (advanceOrder(state)) expected.add(id to "unit-action-completed")
                if (naval || state.form == "aaBeamGunship_afterburn") state.timer = maxOf(0, state.timer - 1)
                if (state.timer == 0 && state.form == "aaBeamGunship_afterburn" && state.draining) {
                    state.form = "aaBeamGunship"
                    state.timer = 60
                    expected.add(id to "unit-action-automatic")
                }
                if (naval && state.timer == 0) {
                    val wet = wet(u.objectAt("position"))
                    if (!wet || state.form == "nautilusSubmarineLand") {
                        state.form = if (wet) "nautilusSubmarineSurface" else "nautilusSubmarineLand"
                        state.timer = 60
                        state.order = null
                        state.progress = 0f
                        expected.add(id to "unit-action-automatic")
                    }
                }
            }
            check(type == state.form) { "$id expected ${state.form}, got $type" }
            val controls = u.objectAt("unitActions")
            check(controls.number("automaticCooldown") == state.timer.toDouble())
            if (aa) {
                val energy = u.objectAt("energy")
                state.draining = type.endsWith("_afterburn") && energy["recharging"] == b(false) &&
                    energy.number("current").toFloat() - .02f <= 0f
                check(controls.valueAt("actions.afterBurn.cooldownRemaining").jsonPrimitive.int == maxOf(0, state.deadline - clock))
            } else for ((name, field) in controls.objectAt("actions")) {
                val action = field.jsonObject
                if (name == state.order) check(action.integer("queueIndex") == 0L && action.number("progress").toFloat() == state.progress)
                else check(action["queueIndex"] == JsonNull && action["progress"] == JsonNull)
            }
        }
        if (step && (units.isNotEmpty() || silos.isNotEmpty())) {
            val actual = sample.objects("events").filter {
                (it["unitId"]?.jsonPrimitive?.content in units || silos[it["unitId"]?.jsonPrimitive?.content]?.interceptor == false) &&
                    it.text("kind") in setOf("unit-action-completed", "unit-action-automatic")
            }.map { it.id("unitId") to it.text("kind") }
            check(actual.groupingBy { it }.eachCount() == expected.groupingBy { it }.eachCount()) {
                "Completion expected $expected, got $actual"
            }
        }
        if (step && policy["nuclearHistory"] == b(true)) {
            val shots = sample.objects("projectileEvents").filter { it["appearance"] == s("NUCLEAR") }
            val births = shots.filter { it["kind"] == s("born") }.sumOf { it.integer("occurrences") }
            check(births == launched.toLong())
            born += births
            impacts += shots.filter { it["kind"] == s("impact") }.sumOf { it.integer("occurrences") }
        }
    }

    private fun advanceOrder(state: State): Boolean {
        val order = state.order ?: return false
        state.progress += when (order) {
            "deploy" -> .006f
            "undeploy" -> .010f
            "dive" -> (1f / 270f) * 2
            else -> 1f
        }
        if (state.progress < 1) return false
        if (order == "afterBurn") state.deadline = clock + 25000
        state.form = when (order) {
            "deploy" -> "mechBunkerDeployed"
            "undeploy" -> "mechBunker"
            "afterBurn" -> "aaBeamGunship_afterburn"
            "cancelBurn" -> "aaBeamGunship"
            "dive" -> "nautilusSubmarine"
            "surface" -> "nautilusSubmarineSurface"
            else -> error("Unexpected order $order")
        }
        state.order = null
        state.progress = 0f
        return true
    }

    private fun wet(position: JsonObject): Boolean {
        val terrain = requireNotNull(map)
        val width = terrain.integer("width").toInt()
        val x = (position.number("x").toFloat() / terrain.number("tileWidth")).toInt()
        val y = (position.number("y").toFloat() / terrain.number("tileHeight")).toInt()
        check(x in 0 until width && y in 0 until terrain.integer("height").toInt())
        return y * width + x in water
    }

    fun finish() {
        if (policy["nuclearHistory"] == b(true)) check(born > 0 && impacts > 0)
        check(units.values.none { it.order != null })
        spider?.finish()
    }
}

private class Silo(val interceptor: Boolean) {
    private data class Order(val name: String, val target: JsonElement, var progress: Float = 0f)
    private var stock = 0
    private val queue = mutableListOf<Order>()
    private var doors = 0f
    private var opened = false
    private var weight = 0f
    private var base = 0f
    private val build = if (interceptor) "buildAntiNuke" else "buildNuke"
    private val limit = if (interceptor) 12 else 4
    private fun space() = stock + queue.count { it.name == build } < limit

    fun order(row: JsonObject) {
        val name = row.id("actionName")
        check(name == build || !interceptor && name == "launchNuke")
        if (row["cancelQueued"] == b(true)) {
            queue.removeAt(queue.indexOfLast { it.name == name })
            if (name != build) stock++
        } else if (name == build) {
            check(space())
            queue.add(Order(name, JsonNull))
        } else {
            check(stock > 0)
            stock--
            queue.add(queue.takeWhile { it.name != build }.size, Order(name, row.objectAt("target")))
        }
    }

    fun advance(step: Boolean, u: JsonObject, sample: JsonObject): String? {
        var completed: String? = null
        val ready = u["alive"] == b(true) && u.number("constructionProgress") >= 1
        if (u["alive"] == b(false)) {
            stock = 0
            queue.clear()
            doors = 0f
        } else if (step && ready) {
            val head = queue.firstOrNull()
            val launch = head?.name == "launchNuke"
            if (opened != launch) { opened = launch; base = doors; weight = 1f }
            if (weight > 0) weight -= 1f / (if (opened) 120 else 150)
            val desired = if (opened) 1f else 0f
            doors = if (weight > 0) desired * (1f - weight) + base * weight else desired
            if (head != null) {
                head.progress += when { interceptor -> .0007f; launch -> 1f / 210; else -> .0003f }
                if (head.progress >= 1) {
                    completed = queue.removeAt(0).name
                    if (!launch) stock++
                }
            }
            if (interceptor) stock -= sample.objects("projectileEvents").filter {
                it["kind"] == s("born") && it["appearance"] == s("INTERCEPTOR") && it["sourceUnitId"] == u["unitId"]
            }.sumOf { it.integer("occurrences").toInt() }
        }
        check(interceptor || u.number("nuclearDoors").toFloat() == doors)
        val state = u.objectAt("unitActions")
        check(state.keys == setOf("automaticCooldown", "actions", "stockpile", "queue")) { "Unexpected nuclear state fields" }
        check(stock >= 0 && state.integer("stockpile") == stock.toLong() && state.number("automaticCooldown") == 0.0)
        val actual = state.objects("queue")
        check(actual.size == queue.size)
        for ((item, work) in actual.zip(queue)) {
            check(item.keys == setOf("name", "target", "progress")) { "Unexpected nuclear queue item fields" }
            check(item.id("name") == work.name && item["target"] == work.target && item.number("progress").toFloat() == work.progress)
        }
        val cards = state.objectAt("actions")
        check(cards.keys == if (interceptor) setOf(build) else setOf(build, "launchNuke"))
        for ((key, card) in cards) {
            check(card.jsonObject.keys == setOf("queueIndex", "progress", "cooldownRemaining", "available")) {
                "Unexpected nuclear card fields"
            }
            val i = queue.indexOfFirst { it.name == key }
            val available = ready && (if (key == build) space() else stock > 0)
            card.jsonObject.expect(obj("queueIndex" to i.takeIf { it >= 0 }?.let(::n), "progress" to actual.getOrNull(i)?.get("progress"),
                "cooldownRemaining" to n(0), "available" to b(available)))
        }
        return completed
    }
}
