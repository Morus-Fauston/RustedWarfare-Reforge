package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.content.UnitDefinition
import java.nio.file.Path
import java.util.Collections
import java.util.Locale
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

private val plainImageName = Regex("[a-zA-Z0-9_.-]+")

/** Keep native names out of logical paths. The extra segment separates encoded and literal IDs. */
internal fun logicalImageName(name: String): String =
    if (plainImageName.matches(name) && name != "." && name != "..") name.lowercase(Locale.ROOT)
    else "encoded/" + name.toByteArray(Charsets.UTF_8).toHexString()

/** One address space for ordinary parts and independently pictured named turrets. */
internal data class UnitImagePart(val slot: UnitImageSlot, val weaponName: String? = null) {
    init {
        require(weaponName == null || slot == UnitImageSlot.TURRET)
    }

    val visualKey: VisualSlotKey
        get() = weaponName?.let { VisualSlotKey.NamedTurret(it) } ?: VisualSlotKey.UnitPart(slot)

    val suffix: String
        get() = weaponName?.let { "weapons/${logicalImageName(it)}/turret" }
            ?: slot.name.lowercase(Locale.ROOT)
}

internal data class BoundUnitImage<T>(val resource: T, val logicalSize: ImageLogicalSize?, val totalFrames: Int = 1)

/** Immutable effective layout backed by unified slot keys; transformations preserve identity, logical size and frame count. */
internal class UnitImageBindings<T>(images: Map<UnitImagePart, BoundUnitImage<T>>) {
    val images: Map<UnitImagePart, BoundUnitImage<T>> = Collections.unmodifiableMap(LinkedHashMap(images))

    init {
        require(UnitImagePart(UnitImageSlot.BODY) in images) { "A unit requires a body image" }
        require(images.all { (part, image) ->
            image.totalFrames > 0 && (part == UnitImagePart(UnitImageSlot.BODY) || image.totalFrames == 1)
        }) { "Invalid unit image frame count" }
    }

    operator fun get(slot: UnitImageSlot): BoundUnitImage<T>? = images[UnitImagePart(slot)]
    val body: BoundUnitImage<T> get() = requireNotNull(this[UnitImageSlot.BODY])
    val weapons: Map<String, BoundUnitImage<T>>
        get() = images.entries.filter { it.key.weaponName != null }
            .associate { requireNotNull(it.key.weaponName) to it.value }

    fun <R> map(transform: (UnitImagePart, BoundUnitImage<T>) -> BoundUnitImage<R>): UnitImageBindings<R> =
        UnitImageBindings(images.mapValues { (part, image) -> transform(part, image) })

    fun slotResources(): Map<UnitImageSlot, T> {
        val result = LinkedHashMap<UnitImageSlot, T>(UnitImageSlot.entries.size)
        for (slot in UnitImageSlot.entries) {
            this[slot]?.resource?.let { result[slot] = it }
        }
        return result
    }

    fun logicalSizes(): UnitImageLogicalSizes? = body.logicalSize?.let { size ->
        UnitImageLogicalSizes(
            size,
            this[UnitImageSlot.BACK]?.logicalSize,
            this[UnitImageSlot.TURRET]?.logicalSize,
            this[UnitImageSlot.DEAD]?.logicalSize,
            this[UnitImageSlot.LEG]?.logicalSize,
            this[UnitImageSlot.FOOT]?.logicalSize,
            this[UnitImageSlot.ROTOR]?.logicalSize,
            Collections.unmodifiableMap(weapons.mapNotNull { (name, image) -> image.logicalSize?.let { name to it } }.toMap()),
            this[UnitImageSlot.SHADOW]?.logicalSize,
            this[UnitImageSlot.SHIELD]?.logicalSize,
            this[UnitImageSlot.LEFT_WING]?.logicalSize,
            this[UnitImageSlot.RIGHT_WING]?.logicalSize,
            this[UnitImageSlot.BEAM]?.logicalSize,
            this[UnitImageSlot.BEAM_START]?.logicalSize,
            this[UnitImageSlot.BEAM_END]?.logicalSize,
            this[UnitImageSlot.AFTERBURN_TRAIL]?.logicalSize,
            this[UnitImageSlot.ARM1]?.logicalSize,
            this[UnitImageSlot.ARM2]?.logicalSize,
            this[UnitImageSlot.SLOT_OVERLAY]?.logicalSize,
        )
    }

    companion object {
        fun <T> fromSlotLookup(
            totalFrames: Int,
            logical: UnitImageLogicalSizes?,
            weapons: Map<String, T>,
            lookup: (UnitImageSlot) -> T?,
        ): UnitImageBindings<T> {
            val parts = LinkedHashMap<UnitImagePart, BoundUnitImage<T>>(UnitImageSlot.entries.size + weapons.size)
            for (slot in UnitImageSlot.entries) {
                val value = lookup(slot) ?: continue
                parts[UnitImagePart(slot)] = BoundUnitImage(
                    value,
                    logical?.forSlot(slot),
                    if (slot == UnitImageSlot.BODY) totalFrames else 1,
                )
            }
            for ((name, value) in weapons) {
                parts[UnitImagePart(UnitImageSlot.TURRET, name)] = BoundUnitImage(value, logical?.weaponTurrets?.get(name))
            }
            return UnitImageBindings(parts)
        }
    }
}

internal fun VisualUnitImages.bindings(): UnitImageBindings<Path> =
    UnitImageBindings.fromSlotLookup(totalFrames, logicalImages, weaponTurrets, ::pathFor)

internal fun VisualUnitResourceIds.bindings(): UnitImageBindings<ResourceId> =
    UnitImageBindings.fromSlotLookup(totalFrames, logicalImages, weaponTurrets, ::resourceFor)

internal fun UnitImageBindings<Path>.visualImages(): VisualUnitImages =
    VisualUnitImages.fromSlotMap(
        slots = slotResources(),
        totalFrames = body.totalFrames,
        logicalImages = logicalSizes(),
        weaponTurrets = weapons.mapValues { it.value.resource },
    )

internal fun UnitImageBindings<ResourceId>.resourceIds(): VisualUnitResourceIds =
    VisualUnitResourceIds.fromSlotMap(
        slots = slotResources(),
        totalFrames = body.totalFrames,
        logicalImages = logicalSizes(),
        weaponTurrets = weapons.mapValues { it.value.resource },
    )

internal fun UnitDefinition.imageBindings(): UnitImageBindings<Path> {
    val turretPath = combat?.turretImagePath
    val weapons = combat?.namedWeapons?.ordered.orEmpty()
        .filter { it.imagePath != null && it.imagePath != turretPath }
        .associate { it.name to requireNotNull(it.imagePath) }
    return UnitImageBindings.fromSlotLookup(totalFrames, null, weapons) { slot ->
        when (slot) {
            UnitImageSlot.BODY -> imagePath
            UnitImageSlot.BACK -> building?.backImagePath
            UnitImageSlot.TURRET -> turretPath
            UnitImageSlot.DEAD -> durability?.deadImagePath ?: combat?.deadImagePath
            UnitImageSlot.LEG -> mech?.legs?.first()?.legImage
            UnitImageSlot.FOOT -> mech?.legs?.first()?.footImage
            UnitImageSlot.ROTOR -> rotor?.imagePath
            UnitImageSlot.SHADOW -> shadowImagePath
            UnitImageSlot.SHIELD -> shieldImagePath
            UnitImageSlot.LEFT_WING -> amphibiousJet?.leftWingImagePath
            UnitImageSlot.RIGHT_WING -> amphibiousJet?.rightWingImagePath
            UnitImageSlot.BEAM -> combat?.projectile?.beam?.image
            UnitImageSlot.BEAM_START -> combat?.projectile?.beam?.startImage
            UnitImageSlot.BEAM_END -> combat?.projectile?.beam?.endImage
            UnitImageSlot.AFTERBURN_TRAIL -> afterburnTrailImagePath
            UnitImageSlot.ARM1 -> arm1ImagePath ?: nuclearSilo?.arm1ImagePath
            UnitImageSlot.ARM2 -> arm2ImagePath ?: nuclearSilo?.arm2ImagePath
            UnitImageSlot.SLOT_OVERLAY -> attachmentLayout?.slotImagePath
        }
    }
}

internal fun UnitAppearance.imageBindings(): UnitImageBindings<Path> {
    val weapons = weaponImages
        .filterValues { it.imagePath != null && it.imagePath != turretImagePath }
        .mapValues { requireNotNull(it.value.imagePath) }
    return UnitImageBindings.fromSlotLookup(totalFrames, logicalImages, weapons) { slot ->
        when (slot) {
            UnitImageSlot.BODY -> imagePath
            UnitImageSlot.BACK -> backImagePath
            UnitImageSlot.TURRET -> turretImagePath
            UnitImageSlot.DEAD -> deadImagePath
            UnitImageSlot.LEG -> legImagePath
            UnitImageSlot.FOOT -> footImagePath
            UnitImageSlot.ROTOR -> rotorImagePath
            UnitImageSlot.SHADOW -> shadowImagePath
            UnitImageSlot.SHIELD -> shieldImagePath
            UnitImageSlot.LEFT_WING -> leftWingImagePath
            UnitImageSlot.RIGHT_WING -> rightWingImagePath
            UnitImageSlot.BEAM -> beamImagePath
            UnitImageSlot.BEAM_START -> beamStartImagePath
            UnitImageSlot.BEAM_END -> beamEndImagePath
            UnitImageSlot.AFTERBURN_TRAIL -> afterburnTrailImagePath
            UnitImageSlot.ARM1 -> arm1ImagePath
            UnitImageSlot.ARM2 -> arm2ImagePath
            UnitImageSlot.SLOT_OVERLAY -> slotOverlayImagePath
        }
    }
}

internal fun UnitAppearance.withImages(images: UnitImageBindings<Path>): UnitAppearance = copy(
    imagePath = images.body.resource,
    totalFrames = images.body.totalFrames,
    logicalImages = images.logicalSizes(),
    backImagePath = images[UnitImageSlot.BACK]?.resource,
    turretImagePath = images[UnitImageSlot.TURRET]?.resource,
    deadImagePath = images[UnitImageSlot.DEAD]?.resource,
    legImagePath = images[UnitImageSlot.LEG]?.resource,
    footImagePath = images[UnitImageSlot.FOOT]?.resource,
    rotorImagePath = images[UnitImageSlot.ROTOR]?.resource,
    shadowImagePath = images[UnitImageSlot.SHADOW]?.resource,
    shieldImagePath = images[UnitImageSlot.SHIELD]?.resource,
    leftWingImagePath = images[UnitImageSlot.LEFT_WING]?.resource,
    rightWingImagePath = images[UnitImageSlot.RIGHT_WING]?.resource,
    beamImagePath = images[UnitImageSlot.BEAM]?.resource,
    beamStartImagePath = images[UnitImageSlot.BEAM_START]?.resource,
    beamEndImagePath = images[UnitImageSlot.BEAM_END]?.resource,
    afterburnTrailImagePath = images[UnitImageSlot.AFTERBURN_TRAIL]?.resource,
    arm1ImagePath = images[UnitImageSlot.ARM1]?.resource,
    arm2ImagePath = images[UnitImageSlot.ARM2]?.resource,
    slotOverlayImagePath = images[UnitImageSlot.SLOT_OVERLAY]?.resource,
    weaponImages = Collections.unmodifiableMap(weaponImages.mapValues { (name, weapon) ->
        if (weapon.imagePath == null) weapon else {
            val part = UnitImagePart(UnitImageSlot.TURRET, name.takeUnless { weapon.imagePath == turretImagePath })
            val image = requireNotNull(images.images[part]) { "VISUAL_MAPPING_UNSUPPORTED: weapon $name" }
            weapon.copy(imagePath = image.resource, logicalSize = image.logicalSize)
        }
    }),
)

internal const val ACTION_SPRITE_PREFIX = "\u0001icon/"

internal fun actionSpriteKey(type: String, action: String) = "${ACTION_SPRITE_PREFIX}${type.length}/$type/$action"
