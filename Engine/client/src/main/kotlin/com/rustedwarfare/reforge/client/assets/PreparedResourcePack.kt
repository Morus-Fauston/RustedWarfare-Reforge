package com.rustedwarfare.reforge.client.assets
import java.nio.file.Path
import java.util.Collections
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*

internal data class VisualUnitResourceIds(val body: ResourceId, val back: ResourceId?, val turret: ResourceId?,
    val dead: ResourceId?, val totalFrames: Int, val logicalImages: UnitImageLogicalSizes? = null,
    val leg: ResourceId? = null, val foot: ResourceId? = null, val rotor: ResourceId? = null,
    val weaponTurrets: Map<String, ResourceId> = emptyMap(), val shadow: ResourceId? = null, val shield: ResourceId? = null,
    val leftWing: ResourceId? = null, val rightWing: ResourceId? = null,
    val beam: ResourceId? = null, val beamStart: ResourceId? = null, val beamEnd: ResourceId? = null, val afterburnTrail: ResourceId? = null,
    val arm1: ResourceId? = null, val arm2: ResourceId? = null, val slotOverlay: ResourceId? = null) {
    fun resourceFor(slot: UnitImageSlot): ResourceId? = when (slot) {
        UnitImageSlot.BODY -> body
        UnitImageSlot.BACK -> back
        UnitImageSlot.TURRET -> turret
        UnitImageSlot.DEAD -> dead
        UnitImageSlot.LEG -> leg
        UnitImageSlot.FOOT -> foot
        UnitImageSlot.ROTOR -> rotor
        UnitImageSlot.SHADOW -> shadow
        UnitImageSlot.SHIELD -> shield
        UnitImageSlot.LEFT_WING -> leftWing
        UnitImageSlot.RIGHT_WING -> rightWing
        UnitImageSlot.BEAM -> beam
        UnitImageSlot.BEAM_START -> beamStart
        UnitImageSlot.BEAM_END -> beamEnd
        UnitImageSlot.AFTERBURN_TRAIL -> afterburnTrail
        UnitImageSlot.ARM1 -> arm1
        UnitImageSlot.ARM2 -> arm2
        UnitImageSlot.SLOT_OVERLAY -> slotOverlay
    }

    companion object {
        fun fromSlotMap(
            slots: Map<UnitImageSlot, ResourceId>,
            totalFrames: Int,
            logicalImages: UnitImageLogicalSizes? = null,
            weaponTurrets: Map<String, ResourceId> = emptyMap(),
        ): VisualUnitResourceIds = VisualUnitResourceIds(
            body = requireNotNull(slots[UnitImageSlot.BODY]) { "A unit requires a body resource ID" },
            back = slots[UnitImageSlot.BACK],
            turret = slots[UnitImageSlot.TURRET],
            dead = slots[UnitImageSlot.DEAD],
            totalFrames = totalFrames,
            logicalImages = logicalImages,
            leg = slots[UnitImageSlot.LEG],
            foot = slots[UnitImageSlot.FOOT],
            rotor = slots[UnitImageSlot.ROTOR],
            weaponTurrets = Collections.unmodifiableMap(LinkedHashMap(weaponTurrets)),
            shadow = slots[UnitImageSlot.SHADOW],
            shield = slots[UnitImageSlot.SHIELD],
            leftWing = slots[UnitImageSlot.LEFT_WING],
            rightWing = slots[UnitImageSlot.RIGHT_WING],
            beam = slots[UnitImageSlot.BEAM],
            beamStart = slots[UnitImageSlot.BEAM_START],
            beamEnd = slots[UnitImageSlot.BEAM_END],
            afterburnTrail = slots[UnitImageSlot.AFTERBURN_TRAIL],
            arm1 = slots[UnitImageSlot.ARM1],
            arm2 = slots[UnitImageSlot.ARM2],
            slotOverlay = slots[UnitImageSlot.SLOT_OVERLAY],
        )
    }
}

/** Immutable logical bindings for an already prepared generation; lookup never performs IO. */
internal class PreparedResourcePack private constructor(val metadata: ResourcePackMetadata, resources: Map<ResourceId, Path>,
    unitBindings: Map<String, VisualUnitResourceIds>, terrainBindings: Map<String, ResourceId>) {
    val resources: Map<ResourceId, Path> = Collections.unmodifiableMap(LinkedHashMap(resources))
    val unitBindings: Map<String, VisualUnitResourceIds> = Collections.unmodifiableMap(LinkedHashMap(unitBindings))
    val terrainBindings: Map<String, ResourceId> = Collections.unmodifiableMap(LinkedHashMap(terrainBindings))

    fun resolve(id: ResourceId): Path = requireNotNull(resources[id]) {
        "RESOURCE_PACK_BINDING_INVALID: ${metadata.id} / $id: Missing prepared resource"
    }

    companion object {
        internal fun fromBindings(metadata: ResourcePackMetadata, units: Map<String, VisualUnitImages>,
            terrain: Map<String, Path>): PreparedResourcePack {
            val resources = linkedMapOf<ResourceId, Path>()
            fun bind(address: String, path: Path): ResourceId {
                val id = ResourceId.parse(address)
                require(resources.putIfAbsent(id, path) == null) {
                    "RESOURCE_PACK_BINDING_INVALID: ${metadata.id} / $id: Conflicting logical resource identity"
                }
                return id
            }
            val names = units.keys.groupingBy(::logicalImageName).eachCount()
            val unitBindings = units.mapValues { (unitId, images) ->
                val key = logicalImageName(unitId).let {
                    if (names.getValue(it) == 1) it else "encoded/" + unitId.toByteArray(Charsets.UTF_8).toHexString()
                }
                val prefix = "reforge:units/$key/"
                require(images.totalFrames > 0) { "RESOURCE_PACK_BINDING_INVALID: ${metadata.id} / $unitId: Invalid frame count" }
                images.bindings().map { part, image ->
                    BoundUnitImage(bind(prefix + part.suffix, image.resource), image.logicalSize, image.totalFrames)
                }.resourceIds()
            }
            val terrainBindings = terrain.mapValues { (layout, image) -> bind("reforge:terrain/$layout", image) }
            return PreparedResourcePack(metadata, resources, unitBindings, terrainBindings)
        }
    }
}
