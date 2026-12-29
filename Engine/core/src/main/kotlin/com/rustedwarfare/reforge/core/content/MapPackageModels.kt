package com.rustedwarfare.reforge.core.content

import java.util.Collections

/** Pure spatial map object category per ADR-031 (no hardcoded portal object kind). */
enum class MapObjectKind(val wireName: String) {
    SPAWN("spawn"),
    REGION("region"),
    WAYPOINT("waypoint"),
    CAMERA("camera"),
    TEXT("text"),
    UNIT("unit"),
    ;

    companion object {
        fun fromWireName(raw: String): MapObjectKind? =
            entries.firstOrNull { it.wireName == raw }
    }
}

/** Immutable 2D world vertex for polygon and polyline map objects. */
data class MapObjectVertex(val x: Double, val y: Double)

/** Immutable axis-aligned bounding box for spatial queries. */
data class MapObjectBounds(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double)

/** Pure spatial geometry attached to a [MapObjectDefinition]. */
sealed class MapObjectShape {
    abstract fun center(): MapObjectVertex
    abstract fun bounds(): MapObjectBounds

    /** Pure rational point-in-shape check with zero transcendental math. */
    abstract fun containsPoint(px: Double, py: Double): Boolean

    data class Point(val x: Double, val y: Double, val rotation: Double = 0.0) : MapObjectShape() {
        override fun center(): MapObjectVertex = MapObjectVertex(x, y)
        override fun bounds(): MapObjectBounds = MapObjectBounds(x, y, x, y)
        override fun containsPoint(px: Double, py: Double): Boolean = px == x && py == y
    }

    data class Rect(val x: Double, val y: Double, val width: Double, val height: Double) : MapObjectShape() {
        override fun center(): MapObjectVertex = MapObjectVertex(x + width * 0.5, y + height * 0.5)
        override fun bounds(): MapObjectBounds = MapObjectBounds(x, y, x + width, y + height)
        override fun containsPoint(px: Double, py: Double): Boolean =
            px >= x && px <= x + width && py >= y && py <= y + height
    }

    data class Circle(val x: Double, val y: Double, val radius: Double) : MapObjectShape() {
        override fun center(): MapObjectVertex = MapObjectVertex(x, y)
        override fun bounds(): MapObjectBounds = MapObjectBounds(x - radius, y - radius, x + radius, y + radius)
        override fun containsPoint(px: Double, py: Double): Boolean {
            val dx = px - x
            val dy = py - y
            return dx * dx + dy * dy <= radius * radius
        }
    }

    data class Ellipse(val x: Double, val y: Double, val radiusX: Double, val radiusY: Double) : MapObjectShape() {
        override fun center(): MapObjectVertex = MapObjectVertex(x, y)
        override fun bounds(): MapObjectBounds = MapObjectBounds(x - radiusX, y - radiusY, x + radiusX, y + radiusY)
        override fun containsPoint(px: Double, py: Double): Boolean {
            val dx = px - x
            val dy = py - y
            val rx2 = radiusX * radiusX
            val ry2 = radiusY * radiusY
            return (dx * dx) * ry2 + (dy * dy) * rx2 <= rx2 * ry2
        }
    }

    class Polygon(vertices: List<MapObjectVertex>) : MapObjectShape() {
        val points: List<MapObjectVertex> = Collections.unmodifiableList(ArrayList(vertices))

        init {
            require(points.size >= 3) { "Polygon requires at least 3 vertices" }
        }

        private val cachedBounds: MapObjectBounds by lazy(LazyThreadSafetyMode.PUBLICATION) {
            var minX = Double.POSITIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            for (p in points) {
                if (p.x < minX) minX = p.x
                if (p.y < minY) minY = p.y
                if (p.x > maxX) maxX = p.x
                if (p.y > maxY) maxY = p.y
            }
            MapObjectBounds(minX, minY, maxX, maxY)
        }

        private val cachedCenter: MapObjectVertex by lazy(LazyThreadSafetyMode.PUBLICATION) {
            var sx = 0.0
            var sy = 0.0
            for (p in points) {
                sx += p.x
                sy += p.y
            }
            MapObjectVertex(sx / points.size, sy / points.size)
        }

        override fun center(): MapObjectVertex = cachedCenter
        override fun bounds(): MapObjectBounds = cachedBounds

        override fun containsPoint(px: Double, py: Double): Boolean {
            val b = cachedBounds
            if (px < b.minX || px > b.maxX || py < b.minY || py > b.maxY) return false
            var inside = false
            val n = points.size
            var j = n - 1
            for (i in 0 until n) {
                val pi = points[i]
                val pj = points[j]
                if (pointOnSegment(px, py, pj.x, pj.y, pi.x, pi.y)) return true
                val intersects = ((pi.y > py) != (pj.y > py)) &&
                    (px < (pj.x - pi.x) * (py - pi.y) / (pj.y - pi.y) + pi.x)
                if (intersects) inside = !inside
                j = i
            }
            return inside
        }

        override fun equals(other: Any?): Boolean = other is Polygon && points == other.points
        override fun hashCode(): Int = points.hashCode()
        override fun toString(): String = "Polygon(points=$points)"
    }

    class Polyline(vertices: List<MapObjectVertex>) : MapObjectShape() {
        val points: List<MapObjectVertex> = Collections.unmodifiableList(ArrayList(vertices))

        init {
            require(points.size >= 2) { "Polyline requires at least 2 vertices" }
        }

        private val cachedBounds: MapObjectBounds by lazy(LazyThreadSafetyMode.PUBLICATION) {
            var minX = Double.POSITIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            for (p in points) {
                if (p.x < minX) minX = p.x
                if (p.y < minY) minY = p.y
                if (p.x > maxX) maxX = p.x
                if (p.y > maxY) maxY = p.y
            }
            MapObjectBounds(minX, minY, maxX, maxY)
        }

        override fun center(): MapObjectVertex {
            val mid = points[points.size / 2]
            return mid
        }

        override fun bounds(): MapObjectBounds = cachedBounds

        override fun containsPoint(px: Double, py: Double): Boolean {
            for (i in 0 until points.size - 1) {
                val a = points[i]
                val b = points[i + 1]
                if (pointOnSegment(px, py, a.x, a.y, b.x, b.y)) return true
            }
            return false
        }

        override fun equals(other: Any?): Boolean = other is Polyline && points == other.points
        override fun hashCode(): Int = points.hashCode()
        override fun toString(): String = "Polyline(points=$points)"
    }

    companion object {
        internal fun pointOnSegment(
            px: Double,
            py: Double,
            ax: Double,
            ay: Double,
            bx: Double,
            by: Double,
        ): Boolean {
            val minX = minOf(ax, bx)
            val maxX = maxOf(ax, bx)
            val minY = minOf(ay, by)
            val maxY = maxOf(ay, by)
            if (px < minX || px > maxX || py < minY || py > maxY) return false
            val cross = (px - ax) * (by - ay) - (py - ay) * (bx - ax)
            return kotlin.math.abs(cross) <= 1e-9
        }
    }
}

/** Deeply immutable static JSON property value carried on a [MapObjectDefinition]. */
sealed class MapObjectPropValue {
    data class StringValue(val value: String) : MapObjectPropValue()
    data class NumberValue(val value: Double) : MapObjectPropValue()
    data class BooleanValue(val value: Boolean) : MapObjectPropValue()
    data object NullValue : MapObjectPropValue()

    class ArrayValue(items: List<MapObjectPropValue>) : MapObjectPropValue() {
        val values: List<MapObjectPropValue> = Collections.unmodifiableList(ArrayList(items))
        override fun equals(other: Any?): Boolean = other is ArrayValue && values == other.values
        override fun hashCode(): Int = values.hashCode()
        override fun toString(): String = values.toString()
    }

    class ObjectValue(entries: Map<String, MapObjectPropValue>) : MapObjectPropValue() {
        val fields: Map<String, MapObjectPropValue> = Collections.unmodifiableMap(LinkedHashMap(entries))
        override fun equals(other: Any?): Boolean = other is ObjectValue && fields == other.fields
        override fun hashCode(): Int = fields.hashCode()
        override fun toString(): String = fields.toString()
    }
}

/** Immutable pure spatial map object loaded from `objects.json`. */
class MapObjectDefinition(
    val uid: Int,
    val name: String?,
    val kind: MapObjectKind,
    tags: List<String> = emptyList(),
    val shape: MapObjectShape,
    props: Map<String, MapObjectPropValue> = emptyMap(),
) {
    val tags: List<String> = Collections.unmodifiableList(ArrayList(tags))
    val props: Map<String, MapObjectPropValue> = Collections.unmodifiableMap(LinkedHashMap(props))

    // The normalized property tree is also the canonical map hash and embedded replay representation.
    val preplaced: Boolean get() = kind == MapObjectKind.UNIT && "typeId" in props
    internal fun instanceId(worldId: String): String = "placed:$worldId:$uid"

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is MapObjectDefinition &&
                uid == other.uid &&
                name == other.name &&
                kind == other.kind &&
                tags == other.tags &&
                shape == other.shape &&
                props == other.props
            )

    override fun hashCode(): Int {
        var result = uid
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + kind.hashCode()
        result = 31 * result + tags.hashCode()
        result = 31 * result + shape.hashCode()
        result = 31 * result + props.hashCode()
        return result
    }

    override fun toString(): String =
        "MapObjectDefinition(uid=$uid, name=$name, kind=$kind, tags=$tags, shape=$shape, props=$props)"
}

/** Immutable tileset entry declared in `map.json`. */
data class MapPackageTilesetSpec(
    val firstGid: Int,
    val name: String,
    val image: String,
    val tileWidth: Int,
    val tileHeight: Int,
    val margin: Int,
    val spacing: Int,
    val columns: Int,
    val tileCount: Int,
    val transparentColor: String?,
)

/** Immutable loaded map sub-world belonging to a [LoadedMapPackage]. */
class LoadedMapSubWorld(
    val id: String,
    val widthTiles: Int,
    val heightTiles: Int,
    val tileSize: Int,
    val tilesFile: String,
    val objectsFile: String?,
    initialZones: List<String>,
    val wakeOnEnter: Boolean,
    rulesOverride: Map<String, String>,
    val backgroundColor: String?,
    objects: List<MapObjectDefinition>,
    val map: MapDefinition,
    val initiallySelectable: Boolean = true,
) {
    val initialZones: List<String> = Collections.unmodifiableList(ArrayList(initialZones))
    val rulesOverride: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(rulesOverride))
    val objects: List<MapObjectDefinition> = Collections.unmodifiableList(ArrayList(objects))

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is LoadedMapSubWorld &&
                id == other.id &&
                widthTiles == other.widthTiles &&
                heightTiles == other.heightTiles &&
                tileSize == other.tileSize &&
                tilesFile == other.tilesFile &&
                objectsFile == other.objectsFile &&
                initialZones == other.initialZones &&
                wakeOnEnter == other.wakeOnEnter &&
                initiallySelectable == other.initiallySelectable &&
                rulesOverride == other.rulesOverride &&
                backgroundColor == other.backgroundColor &&
                objects == other.objects &&
                map.semanticEquals(other.map)
            )

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + widthTiles
        result = 31 * result + heightTiles
        result = 31 * result + tileSize
        result = 31 * result + tilesFile.hashCode()
        result = 31 * result + (objectsFile?.hashCode() ?: 0)
        result = 31 * result + initialZones.hashCode()
        result = 31 * result + wakeOnEnter.hashCode()
        result = 31 * result + initiallySelectable.hashCode()
        result = 31 * result + rulesOverride.hashCode()
        result = 31 * result + (backgroundColor?.hashCode() ?: 0)
        result = 31 * result + objects.hashCode()
        return result
    }
}

/** Immutable binary asset value wrapper providing byte-content equality. */
class MapPackageBinaryAsset(bytes: ByteArray) {
    private val data: ByteArray = bytes.copyOf()
    val sizeBytes: Int get() = data.size
    fun bytes(): ByteArray = data.copyOf()

    override fun equals(other: Any?): Boolean = other is MapPackageBinaryAsset && data.contentEquals(other.data)
    override fun hashCode(): Int = data.contentHashCode()
}

/**
 * Immutable native `.map` package loaded identically from `<name>.map/` directories and
 * `<name>.map` managed ZIP archives (ADR-031 Decision 1).
 */
class LoadedMapPackage(
    val formatVersion: Int,
    val id: String,
    val title: String,
    dependencies: List<String>,
    val defaultWorldId: String,
    val entryScript: String?,
    tilesets: List<MapPackageTilesetSpec>,
    worlds: List<LoadedMapSubWorld>,
    rulesOverride: Map<String, String>,
    val previewImage: MapPackageBinaryAsset?,
    privateAssets: Map<String, MapPackageBinaryAsset>,
    scripts: Map<String, String> = emptyMap(),
    val compiledScript: com.rustedwarfare.reforge.core.sim.script.CompiledMapScript? = null,
) {
    val dependencies: List<String> = Collections.unmodifiableList(ArrayList(dependencies))
    val tilesets: List<MapPackageTilesetSpec> = Collections.unmodifiableList(ArrayList(tilesets))
    val worlds: List<LoadedMapSubWorld> = Collections.unmodifiableList(ArrayList(worlds))
    val rulesOverride: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(rulesOverride))
    val privateAssets: Map<String, MapPackageBinaryAsset> = Collections.unmodifiableMap(LinkedHashMap(privateAssets))
    val scripts: Map<String, String> = if (scripts.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(scripts))

    private val worldsById: Map<String, LoadedMapSubWorld> =
        Collections.unmodifiableMap(worlds.associateByTo(LinkedHashMap()) { it.id })

    val lobby: MapLobby get() = defaultSubWorld.map.lobby
    val defaultSubWorld: LoadedMapSubWorld
        get() = worldsById.getValue(defaultWorldId)

    fun worldById(worldId: String): LoadedMapSubWorld? = worldsById[worldId]

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is LoadedMapPackage &&
                formatVersion == other.formatVersion &&
                id == other.id &&
                title == other.title &&
                dependencies == other.dependencies &&
                defaultWorldId == other.defaultWorldId &&
                entryScript == other.entryScript &&
                tilesets == other.tilesets &&
                worlds == other.worlds &&
                rulesOverride == other.rulesOverride &&
                previewImage == other.previewImage &&
                privateAssets == other.privateAssets &&
                scripts == other.scripts &&
                lobby == other.lobby && compiledScript == other.compiledScript
            )

    override fun hashCode(): Int {
        var result = formatVersion
        result = 31 * result + id.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + dependencies.hashCode()
        result = 31 * result + defaultWorldId.hashCode()
        result = 31 * result + (entryScript?.hashCode() ?: 0)
        result = 31 * result + tilesets.hashCode()
        result = 31 * result + worlds.hashCode()
        result = 31 * result + rulesOverride.hashCode()
        result = 31 * result + (previewImage?.hashCode() ?: 0)
        result = 31 * result + privateAssets.hashCode()
        result = 31 * result + scripts.hashCode()
        result = 31 * result + lobby.hashCode()
        result = 31 * result + (compiledScript?.hashCode() ?: 0)
        return result
    }
}

/** In seat order: local player, then AI. Team numbers are one-based. Empty means ordinary setup. */
data class MapLobby(
    val category: String = "skirmish",
    val briefing: String = "",
    val teams: List<Int> = emptyList(),
    val locked: Boolean = false,
)
