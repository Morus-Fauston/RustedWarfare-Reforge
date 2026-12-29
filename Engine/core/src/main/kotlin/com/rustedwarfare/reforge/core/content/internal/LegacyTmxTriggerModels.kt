package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import org.w3c.dom.Element

internal data class LegacyMission(
    val info: MapTriggerInfo,
    val objects: List<MapObjectDefinition>,
    val scripts: Map<String, String>,
)

internal data class LegacyNode(
    val index: Int, val id: String, val kind: String, val fields: Map<String, String>,
    val geometry: MapObjectDefinition,
) {
    val name get() = geometry.name!!
    val active get() = "state.a$index"
    operator fun get(key: String) = fields[key.lowercase()]
    fun links(key: String) = get(key).orEmpty().lowercase().split(',').map { it.trim() }.filter { it.isNotEmpty() }
    fun flag(key: String) = get(key)?.lowercase()?.toBooleanStrict() ?: false
    fun ticks(key: String): Int? = get(key)?.lowercase()?.let {
        val ticks = when {
            it.endsWith("ms") -> it.dropLast(2).toDouble() * 0.06
            it.endsWith("s") -> it.dropLast(1).toDouble() * 60
            it.endsWith("t") -> it.dropLast(1).toDouble()
            else -> it.toDouble() * 0.06
        }
        require(ticks in 0.0..Int.MAX_VALUE.toDouble()) { "$id: invalid $key" }
        kotlin.math.ceil(ticks).toInt()
    }
    val owner get() = get("team")?.let(::missionPlayer)
}

internal fun missionPlayer(team: String): String {
    if (team.equals("none", true) || team == "-1") return "neutral"
    return "p" + (team.toInt().also { require(it in 0..255) } + 1)
}

internal class LegacyObjects(private val path: Path) {
    private val objects = mutableListOf<MapObjectDefinition>()
    private val nodes = mutableListOf<LegacyNode>()
    private val rules = linkedMapOf<String, String>()

    private inline fun <T> checked(name: String, block: () -> T): T = try {
        block()
    } catch (e: IllegalArgumentException) {
        reject(ContentErrorCode.UNSUPPORTED_FEATURE, path, "Triggers", name, reason = e.message ?: "Invalid map object")
    }

    fun add(e: Element, group: Element, raw: Map<String, String>): Boolean = checked(e.getAttribute("name")) {
        val p = raw.entries.associate { it.key.lowercase() to it.value.trim() }
        val label = e.getAttribute("name").trim()
        val kind = e.getAttribute("type").ifBlank { e.getAttribute("class") }.trim().lowercase()
        if (kind == "team_info" || label.equals("team_info", true)) {
            val player = missionPlayer(requireNotNull(p["team"]) { "Missing team_info.team" })
            rules["seat.$player.present"] = "true"
            p["credits"]?.let { rules["seat.$player.credits"] = it.toLong().also { n -> require(n >= 0) }.toString() }
            p["allygroup"]?.let { rules["seat.$player.ally"] = it.toInt().toString() }
            if ("disabledai" in p) rules["seat.$player.disableAi"] = "true"
            p["disableai"]?.let { rules["seat.$player.disableAi"] = it.lowercase().toBooleanStrict().toString() }
            for (key in p.keys) require(key in teamKeys) { "Unsupported team_info.$key" }
            return@checked true
        }
        val unit = p["customunit"] ?: p["unit"]
        if (kind.isBlank() || kind == "point") {
            require(unit != null || p.keys.all { it == "id" }) { "Unsupported point properties: ${p.keys}" }
        }
        if (kind == "unitadd" && p["spawnunits"].isNullOrBlank() && p.isEmpty()) return@checked false
        val uid = objects.size + 1
        val shape = shape(e, group)
        val name = "area$uid"
        if (unit != null) {
            require(unit.isNotBlank())
            val team = requireNotNull(p["team"]) { "Missing unit team" }
            if (!com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(team)) {
                rules["seat.${missionPlayer(team)}.present"] = "true"
            }
            val props = linkedMapOf(
                "unitType" to MapObjectPropValue.StringValue(unit),
                "team" to MapObjectPropValue.StringValue(team),
                "isCustomUnit" to MapObjectPropValue.BooleanValue("customunit" in p),
            )
            p["type"]?.let { props["variantType"] = MapObjectPropValue.StringValue(it) }
            for (key in p.keys) require(key in unitKeys) { "Unsupported unitObjects.$key" }
            val point = shape.center()
            val angle = if (e.hasAttribute("rotation")) e.number("rotation") - 90.0 else 0.0
            objects += MapObjectDefinition(uid, name, MapObjectKind.UNIT, shape = MapObjectShape.Point(point.x, point.y, angle), props = props)
        } else {
            val id = (p["id"] ?: label).ifBlank { name }.lowercase()
            val objectKind = when (kind) {
                "movecamera", "camera_start" -> MapObjectKind.CAMERA
                "maptext" -> MapObjectKind.TEXT
                "point", "" -> MapObjectKind.WAYPOINT
                else -> MapObjectKind.REGION
            }
            // Only the trigger publishes the label. Suppress the static fallback to the generated target name.
            val props = if (objectKind == MapObjectKind.TEXT) mapOf("text" to MapObjectPropValue.StringValue("")) else emptyMap()
            val obj = MapObjectDefinition(uid, name, objectKind, shape = shape, props = props)
            objects += obj
            nodes += LegacyNode(uid, id, kind, p, obj)
        }
        true
    }

    private fun Element.number(key: String) = getAttribute(key).ifBlank { "0" }.toDouble().also { require(it.isFinite()) }

    private fun shape(e: Element, group: Element): MapObjectShape {
        val x = e.number("x") + group.number("offsetx")
        val y = e.number("y") + group.number("offsety")
        val w = e.number("width")
        val h = e.number("height")
        val polygon = e.getElementsByTagName("polygon").item(0) as? Element
        return when {
            polygon != null -> MapObjectShape.Polygon(polygon.getAttribute("points").trim().split(Regex("\\s+")).map {
                MapObjectVertex(x + it.substringBefore(',').toDouble(), y + it.substringAfter(',').toDouble())
            })
            w == 0.0 || h == 0.0 -> MapObjectShape.Point(x + w / 2, y + h / 2, e.number("rotation"))
            e.getElementsByTagName("ellipse").length != 0 -> MapObjectShape.Ellipse(x + w / 2, y + h / 2, w / 2, h / 2)
            else -> MapObjectShape.Rect(x, y, w, h)
        }
    }

    fun finish(info: MapTriggerInfo): LegacyMission = checked("map_info") {
        val props = info.properties
        for (key in props.keys) {
            require(key.lowercase() in mapKeys || key.startsWith("introText_", true)) { "Unsupported map_info.$key" }
        }
        val waves = props["survivalWaves"]
        if ((info.mapType.equals("survival", true) || waves != null && !waves.equals("false", true)) &&
            nodes.none { it.kind == "unitadd" && !it["spawnUnits"].isNullOrBlank() && !it["spawnUnits"].equals("none", true) }
        ) {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, path, "map_info", "survivalWaves",
                reason = "暂不支持 survivalWaves 默认生存波次，请使用显式 unitAdd 刷兵触发器")
        }
        val win = props["winCondition"]?.lowercase()?.let { if (it == "mainbuilings") "mainbuildings" else it }
        if (win != null) rules["missionWin"] = win
        if (nodes.isNotEmpty() || rules.isNotEmpty() || objects.isNotEmpty()) rules["missionObjects"] = "true"
        val scripts = LegacyTmxToRwcmdTranspiler(nodes, rules, win).compile()
        LegacyMission(MapTriggerInfo(info.mapType, info.fog, props + rules, info.ignoredObjectCount), objects, scripts)
    }

    companion object {
        private val teamKeys = setOf("team", "credits", "allygroup", "disableai", "disabledai")
        private val mapKeys = setOf("type", "fog", "wincondition", "disableai", "introtext", "survivalwaves", "music")
        private val unitKeys = setOf("unit", "customunit", "team", "type")
    }
}
