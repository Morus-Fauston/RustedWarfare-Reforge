package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.floor
import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.ParseException

/**
 * Pure spatial `objects.json` parser & validator per ADR-031 Decision 1.
 *
 * Strictly rejects `kind = "portal"` and any legacy coupled trigger/wiring fields.
 */
internal object MapObjectReader {
    private val allowedRootKeys = setOf("formatVersion", "objects")
    private val unitFields = setOf("typeId", "owner", "heading", "hpRatio", "neutralGroup", "displayName", "stats", "traits")
    private val allowedObjectKeys = setOf("uid", "name", "kind", "tags", "shape", "props") + unitFields
    private val forbiddenLegacyPropKeys = setOf(
        "activatedby", "deactivatedby", "alsoactivate", "portal", "portaltarget", "targetportal",
        "trigger", "triggers", "action", "actions", "condition", "conditions",
        "onenter", "onleave", "script", "command", "commands", "warmup", "resetactivationafter",
        "delay", "repeatdelay",
    )

    fun read(bytes: ByteArray, source: Path): List<MapObjectDefinition> {
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "objects.json", reason = "Expected UTF-8 encoding")
        }
        val parsed = try {
            JsonValue.readJSON(text)
        } catch (failure: ParseException) {
            reject(
                ContentErrorCode.MALFORMED_SYNTAX,
                source,
                "objects.json",
                reason = "Invalid JSON at ${failure.line}:${failure.column}: ${failure.message}",
            )
        }
        if (!parsed.isObject) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "objects.json", reason = "Expected top-level JSON object")
        }
        val root = strictObject(parsed.asObject(), allowedRootKeys, source, "objects.json")
        root["formatVersion"]?.let { v ->
            val ver = exactInt(v, source, "objects.json", "formatVersion")
            if (ver != 1) {
                reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, "objects.json", "formatVersion", ver.toString(), "Only formatVersion 1 is supported")
            }
        }
        val objectsVal = root["objects"]
            ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, "objects.json", "objects", reason = "Missing objects array")
        if (!objectsVal.isArray) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "objects.json", "objects", reason = "Expected JSON array")
        }

        val seenUids = HashSet<Int>()
        val seenNames = HashSet<String>()
        val result = ArrayList<MapObjectDefinition>()
        for ((idx, item) in objectsVal.asArray().withIndex()) {
            val section = "objects[$idx]"
            if (!item.isObject) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, reason = "Expected JSON object")
            }
            val obj = strictObject(item.asObject(), allowedObjectKeys, source, section)
            val uidVal = obj["uid"]
                ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, section, "uid", reason = "Missing uid")
            val uid = exactInt(uidVal, source, section, "uid")
            if (uid <= 0) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "uid", uid.toString(), "uid must be >= 1")
            }
            if (!seenUids.add(uid)) {
                reject(ContentErrorCode.IDENTITY_CONFLICT, source, section, "uid", uid.toString(), "Duplicate object uid in sub-world")
            }

            val nameVal = obj["name"]
            val name = if (nameVal == null || nameVal.isNull) {
                null
            } else {
                if (!nameVal.isString) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "name", reason = "Expected string name")
                }
                val rawName = nameVal.asString()
                if (rawName.isBlank() || rawName != rawName.trim() || rawName.any { it.isISOControl() }) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "name", rawName, "Invalid object name")
                }
                if (!seenNames.add(rawName)) {
                    reject(ContentErrorCode.IDENTITY_CONFLICT, source, section, "name", rawName, "Duplicate object name in sub-world")
                }
                rawName
            }

            val kindVal = obj["kind"]
                ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, section, "kind", reason = "Missing kind")
            if (!kindVal.isString) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "kind", reason = "Expected string kind")
            }
            val rawKind = kindVal.asString()
            if (rawKind.equals("portal", ignoreCase = true)) {
                reject(
                    ContentErrorCode.UNSUPPORTED_FEATURE,
                    source,
                    section,
                    "kind",
                    rawKind,
                    "Dedicated portal objects are forbidden by ADR-031; use a region MapObject with tp primitive",
                )
            }
            val kind = MapObjectKind.fromWireName(rawKind)
                ?: reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, section, "kind", rawKind, "Unsupported MapObject kind")

            val tags = parseTags(obj["tags"], source, section)
            val shapeVal = obj["shape"]
                ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, section, "shape", reason = "Missing shape")
            val shape = parseShape(shapeVal, source, section)
            val props = parseProps(obj["props"], source, section).toMutableMap()
            for (k in unitFields) {
                val raw = obj[k] ?: continue
                if (kind != MapObjectKind.UNIT || k in props) {
                    reject(ContentErrorCode.UNSUPPORTED_FIELD, source, section, k, reason = "Duplicate or misplaced unit property")
                }
                props[k] = convertPropValue(raw, source, "$section.$k", depth = 0)
            }
            val definition = MapObjectDefinition(uid, name, kind, tags, shape, props)
            if (kind == MapObjectKind.UNIT && props.keys.any { it in unitFields }) {
                try {
                    com.rustedwarfare.reforge.core.sim.runtime.PreplacedUnitMaterializer.decode(definition)
                } catch (error: IllegalArgumentException) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, reason = error.message ?: "Invalid unit")
                }
            }
            result.add(definition)
        }
        return result
    }

    /** Maps `kind = "spawn"` objects into starting units for the owning sub-world. */
    fun extractStartingUnits(
        objects: List<MapObjectDefinition>,
        widthTiles: Int,
        heightTiles: Int,
        tileWidth: Int,
        tileHeight: Int,
    ): List<MapStartingUnit> {
        val spawns = ArrayList<MapStartingUnit>()
        for (obj in objects) {
            if (obj.kind != MapObjectKind.SPAWN) continue
            val center = obj.shape.center()
            val col = floor(center.x / tileWidth.toDouble()).toInt().coerceIn(0, widthTiles - 1)
            val row = floor(center.y / tileHeight.toDouble()).toInt().coerceIn(0, heightTiles - 1)
            val unitType = (obj.props["unitType"] as? MapObjectPropValue.StringValue)?.value?.trim()?.takeIf { it.isNotEmpty() }
                ?: "commandCenter"
            val team = when (val t = obj.props["team"]) {
                is MapObjectPropValue.StringValue -> t.value.trim().takeIf { it.isNotEmpty() }
                is MapObjectPropValue.NumberValue -> {
                    val asInt = t.value.toInt()
                    if (asInt.toDouble() == t.value) asInt.toString() else t.value.toString()
                }
                else -> null
            }
            val variantType = (obj.props["variantType"] as? MapObjectPropValue.StringValue)?.value?.trim()?.takeIf { it.isNotEmpty() }
            val isCustomUnit = (obj.props["isCustomUnit"] as? MapObjectPropValue.BooleanValue)?.value ?: false
            spawns.add(MapStartingUnit(unitType, team, col, row, center.x, center.y, variantType, isCustomUnit))
        }
        return spawns
    }

    private fun parseTags(raw: JsonValue?, source: Path, section: String): List<String> {
        if (raw == null || raw.isNull) return emptyList()
        if (!raw.isArray) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "tags", reason = "Expected array of strings")
        val tags = ArrayList<String>()
        val seen = HashSet<String>()
        for (el in raw.asArray()) {
            if (!el.isString) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "tags", reason = "Tag must be a string")
            val tag = el.asString()
            if (tag.isBlank() || tag != tag.trim() || tag.any { it.isISOControl() }) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "tags", tag, "Invalid tag")
            }
            if (seen.add(tag)) tags.add(tag)
        }
        return tags
    }

    private fun parseShape(raw: JsonValue, source: Path, section: String): MapObjectShape {
        if (!raw.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "shape", reason = "Expected shape object")
        val obj = raw.asObject()
        val seen = HashSet<String>()
        val fields = LinkedHashMap<String, JsonValue>()
        for (member in obj) {
            if (!seen.add(member.name)) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.shape", member.name, reason = "Duplicate shape key")
            }
            fields[member.name] = member.value
        }
        val typeVal = fields["type"]
            ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, "$section.shape", "type", reason = "Missing shape type")
        if (!typeVal.isString) reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.shape", "type", reason = "Expected string type")
        return when (val type = typeVal.asString()) {
            "point" -> {
                validateKeys(fields.keys, setOf("type", "x", "y", "rotation"), source, "$section.shape")
                val x = finiteDouble(fields["x"], source, "$section.shape", "x")
                val y = finiteDouble(fields["y"], source, "$section.shape", "y")
                val rot = fields["rotation"]?.let { finiteDouble(it, source, "$section.shape", "rotation") } ?: 0.0
                MapObjectShape.Point(x, y, rot)
            }
            "rect" -> {
                validateKeys(fields.keys, setOf("type", "x", "y", "width", "height"), source, "$section.shape")
                val x = finiteDouble(fields["x"], source, "$section.shape", "x")
                val y = finiteDouble(fields["y"], source, "$section.shape", "y")
                val w = positiveFiniteDouble(fields["width"], source, "$section.shape", "width")
                val h = positiveFiniteDouble(fields["height"], source, "$section.shape", "height")
                MapObjectShape.Rect(x, y, w, h)
            }
            "circle" -> {
                validateKeys(fields.keys, setOf("type", "x", "y", "radius"), source, "$section.shape")
                val x = finiteDouble(fields["x"], source, "$section.shape", "x")
                val y = finiteDouble(fields["y"], source, "$section.shape", "y")
                val r = positiveFiniteDouble(fields["radius"], source, "$section.shape", "radius")
                MapObjectShape.Circle(x, y, r)
            }
            "ellipse" -> {
                validateKeys(fields.keys, setOf("type", "x", "y", "radiusX", "radiusY"), source, "$section.shape")
                val x = finiteDouble(fields["x"], source, "$section.shape", "x")
                val y = finiteDouble(fields["y"], source, "$section.shape", "y")
                val rx = positiveFiniteDouble(fields["radiusX"], source, "$section.shape", "radiusX")
                val ry = positiveFiniteDouble(fields["radiusY"], source, "$section.shape", "radiusY")
                MapObjectShape.Ellipse(x, y, rx, ry)
            }
            "polygon" -> {
                validateKeys(fields.keys, setOf("type", "points"), source, "$section.shape")
                val pts = parseVertices(fields["points"], minCount = 3, source = source, section = "$section.shape")
                validatePolygon(pts, source, "$section.shape")
                MapObjectShape.Polygon(pts)
            }
            "polyline" -> {
                validateKeys(fields.keys, setOf("type", "points"), source, "$section.shape")
                val pts = parseVertices(fields["points"], minCount = 2, source = source, section = "$section.shape")
                validatePolyline(pts, source, "$section.shape")
                MapObjectShape.Polyline(pts)
            }
            else -> reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, "$section.shape", "type", type, "Unsupported shape type")
        }
    }

    private fun parseVertices(raw: JsonValue?, minCount: Int, source: Path, section: String): List<MapObjectVertex> {
        if (raw == null || !raw.isArray) {
            reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, section, "points", reason = "Expected vertex array")
        }
        val arr = raw.asArray()
        if (arr.size() < minCount) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "points", arr.size().toString(), "Expected at least $minCount vertices")
        }
        val result = ArrayList<MapObjectVertex>(arr.size())
        for ((i, el) in arr.withIndex()) {
            val v = when {
                el.isObject -> {
                    val m = strictObject(el.asObject(), setOf("x", "y"), source, "$section.points[$i]")
                    MapObjectVertex(
                        finiteDouble(m["x"], source, "$section.points[$i]", "x"),
                        finiteDouble(m["y"], source, "$section.points[$i]", "y"),
                    )
                }
                el.isArray && el.asArray().size() == 2 -> {
                    val pair = el.asArray()
                    MapObjectVertex(
                        finiteDouble(pair.get(0), source, "$section.points[$i]", "x"),
                        finiteDouble(pair.get(1), source, "$section.points[$i]", "y"),
                    )
                }
                else -> reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.points[$i]", reason = "Expected {x, y} or [x, y] vertex")
            }
            result.add(v)
        }
        return result
    }

    private fun validatePolygon(points: List<MapObjectVertex>, source: Path, section: String) {
        val n = points.size
        var twiceArea = 0.0
        for (i in 0 until n) {
            val a = points[i]
            val b = points[(i + 1) % n]
            if (a.x == b.x && a.y == b.y) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "points", reason = "Polygon contains consecutive duplicate vertex")
            }
            twiceArea += a.x * b.y - b.x * a.y
        }
        if (!twiceArea.isFinite() || abs(twiceArea) <= 1e-6) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "points", reason = "Degenerate zero-area polygon")
        }
        // Reject self-intersecting non-adjacent edges.
        for (i in 0 until n) {
            val a1 = points[i]
            val a2 = points[(i + 1) % n]
            for (j in i + 2 until n) {
                if (i == 0 && j == n - 1) continue
                val b1 = points[j]
                val b2 = points[(j + 1) % n]
                if (segmentsIntersect(a1, a2, b1, b2)) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "points", reason = "Self-intersecting polygon is unsupported")
                }
            }
        }
    }

    private fun validatePolyline(points: List<MapObjectVertex>, source: Path, section: String) {
        var anyNonZero = false
        for (i in 0 until points.size - 1) {
            val a = points[i]
            val b = points[i + 1]
            if (a.x != b.x || a.y != b.y) {
                anyNonZero = true
                break
            }
        }
        if (!anyNonZero) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "points", reason = "Degenerate zero-length polyline")
        }
    }

    private fun segmentsIntersect(a1: MapObjectVertex, a2: MapObjectVertex, b1: MapObjectVertex, b2: MapObjectVertex): Boolean {
        fun orient(p: MapObjectVertex, q: MapObjectVertex, r: MapObjectVertex): Int {
            val v = (q.x - p.x) * (r.y - p.y) - (q.y - p.y) * (r.x - p.x)
            return when {
                v > 1e-9 -> 1
                v < -1e-9 -> -1
                else -> 0
            }
        }
        val o1 = orient(a1, a2, b1)
        val o2 = orient(a1, a2, b2)
        val o3 = orient(b1, b2, a1)
        val o4 = orient(b1, b2, a2)
        if (o1 != o2 && o3 != o4) return true
        if (o1 == 0 && MapObjectShape.pointOnSegment(b1.x, b1.y, a1.x, a1.y, a2.x, a2.y)) return true
        if (o2 == 0 && MapObjectShape.pointOnSegment(b2.x, b2.y, a1.x, a1.y, a2.x, a2.y)) return true
        if (o3 == 0 && MapObjectShape.pointOnSegment(a1.x, a1.y, b1.x, b1.y, b2.x, b2.y)) return true
        if (o4 == 0 && MapObjectShape.pointOnSegment(a2.x, a2.y, b1.x, b1.y, b2.x, b2.y)) return true
        return false
    }

    private fun parseProps(raw: JsonValue?, source: Path, section: String): Map<String, MapObjectPropValue> {
        if (raw == null || raw.isNull) return emptyMap()
        if (!raw.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "props", reason = "Expected JSON object")
        val result = LinkedHashMap<String, MapObjectPropValue>()
        for (member in raw.asObject()) {
            if (member.name in result) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.props", member.name, reason = "Duplicate property")
            }
            val normalizedPropKey = member.name.lowercase().replace("_", "").replace("-", "")
            if (normalizedPropKey in forbiddenLegacyPropKeys) {
                reject(
                    ContentErrorCode.UNSUPPORTED_PROPERTY,
                    source,
                    "$section.props",
                    member.name,
                    reason = "Legacy coupled trigger/portal wiring property is forbidden in pure spatial MapObject props",
                )
            }
            result[member.name] = convertPropValue(member.value, source, "$section.props.${member.name}", depth = 0)
        }
        return result
    }

    private fun convertPropValue(value: JsonValue, source: Path, where: String, depth: Int): MapObjectPropValue {
        if (depth > 16) reject(ContentErrorCode.MALFORMED_SYNTAX, source, where, reason = "Property nesting depth exceeds limit")
        return when {
            value.isNull -> MapObjectPropValue.NullValue
            value.isBoolean -> MapObjectPropValue.BooleanValue(value.asBoolean())
            value.isString -> MapObjectPropValue.StringValue(value.asString())
            value.isNumber -> {
                val d = value.asDouble()
                if (!d.isFinite()) reject(ContentErrorCode.MALFORMED_SYNTAX, source, where, reason = "Non-finite numeric property")
                MapObjectPropValue.NumberValue(d)
            }
            value.isArray -> MapObjectPropValue.ArrayValue(
                value.asArray().mapIndexed { i, el -> convertPropValue(el, source, "$where[$i]", depth + 1) },
            )
            value.isObject -> {
                val map = LinkedHashMap<String, MapObjectPropValue>()
                for (m in value.asObject()) {
                    if (m.name in map) reject(ContentErrorCode.MALFORMED_SYNTAX, source, where, m.name, reason = "Duplicate nested property")
                    map[m.name] = convertPropValue(m.value, source, "$where.${m.name}", depth + 1)
                }
                MapObjectPropValue.ObjectValue(map)
            }
            else -> reject(ContentErrorCode.MALFORMED_SYNTAX, source, where, reason = "Unsupported JSON value")
        }
    }

    private fun strictObject(obj: JsonObject, allowed: Set<String>, source: Path, section: String): Map<String, JsonValue> {
        val result = LinkedHashMap<String, JsonValue>()
        for (member in obj) {
            if (member.name in result) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, member.name, reason = "Duplicate field")
            }
            if (member.name !in allowed) {
                reject(ContentErrorCode.UNSUPPORTED_FIELD, source, section, member.name, reason = "Unknown or forbidden field")
            }
            result[member.name] = member.value
        }
        return result
    }

    private fun validateKeys(keys: Set<String>, allowed: Set<String>, source: Path, section: String) {
        for (k in keys) {
            if (k !in allowed) reject(ContentErrorCode.UNSUPPORTED_FIELD, source, section, k, reason = "Unknown shape field")
        }
    }

    private fun finiteDouble(value: JsonValue?, source: Path, section: String, field: String): Double {
        if (value == null) reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, section, field, reason = "Missing numeric field")
        if (!value.isNumber) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, reason = "Expected finite number")
        val d = value.asDouble()
        if (!d.isFinite()) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, reason = "Coordinate must be finite")
        return d
    }

    private fun positiveFiniteDouble(value: JsonValue?, source: Path, section: String, field: String): Double {
        val d = finiteDouble(value, source, section, field)
        if (d <= 0.0) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, d.toString(), "Dimension must be positive")
        return d
    }

    private fun exactInt(value: JsonValue, source: Path, section: String, field: String): Int {
        if (!value.isNumber) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, reason = "Expected integer")
        val d = value.asDouble()
        val i = d.toInt()
        if (!d.isFinite() || i.toDouble() != d) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, d.toString(), "Expected exact integer")
        }
        return i
    }
}
