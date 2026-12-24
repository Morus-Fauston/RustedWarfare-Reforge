package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import java.nio.file.Path
import java.util.Collections
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*

internal data class VisualUnitImages(val body: Path, val back: Path? = null, val turret: Path? = null,
    val dead: Path? = null, val totalFrames: Int = 1, val logicalImages: UnitImageLogicalSizes? = null,
    val leg: Path? = null, val foot: Path? = null, val rotor: Path? = null,
    val weaponTurrets: Map<String, Path> = emptyMap(), val shadow: Path? = null, val shield: Path? = null,
    val leftWing: Path? = null, val rightWing: Path? = null,
    val beam: Path? = null, val beamStart: Path? = null, val beamEnd: Path? = null, val afterburnTrail: Path? = null,
    val arm1: Path? = null, val arm2: Path? = null, val slotOverlay: Path? = null) {
    fun pathFor(slot: UnitImageSlot): Path? = when (slot) {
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
            slots: Map<UnitImageSlot, Path>,
            totalFrames: Int = 1,
            logicalImages: UnitImageLogicalSizes? = null,
            weaponTurrets: Map<String, Path> = emptyMap(),
        ): VisualUnitImages = VisualUnitImages(
            body = requireNotNull(slots[UnitImageSlot.BODY]) { "A unit requires a body image" },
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

/** Immutable paths and generation identity, with no core or GL ownership. */
class PreparedVisualAssets private constructor(val selection: VisualAssetSelection, val profileId: String, val identity: String,
    units: Map<String, VisualUnitImages>, terrain: Map<String, Path>, private val validate: () -> Unit,
    val resolvedImages: ResolvedResourceImages?, val resolvedSounds: ResolvedResourceSounds?,
    private val boundContent: ContentPackChoice? = null,
    val uiTheme: UiTheme = UiTheme.DEFAULT,
    val uiThemeAssetResolver: UiThemeAssetResolver = UiThemeAssetResolver(),
    val uiThemePatches: List<UiThemePatch> = emptyList(),
    val sharedEffects: Map<String, Path> = emptyMap()) {
    internal constructor(selection: VisualAssetSelection, profileId: String, identity: String,
        units: Map<String, VisualUnitImages>, terrain: Map<String, Path>, validate: () -> Unit = {}) :
        this(selection, profileId, identity, units, terrain, validate, null, null, null, UiTheme.DEFAULT, UiThemeAssetResolver(), emptyList(), emptyMap())

    internal constructor(selection: VisualAssetSelection, profileId: String, identity: String,
        units: Map<String, VisualUnitImages>, terrain: Map<String, Path>, validate: () -> Unit,
        sharedEffects: Map<String, Path>) :
        this(selection, profileId, identity, units, terrain, validate, null, null, null, UiTheme.DEFAULT, UiThemeAssetResolver(), emptyList(), sharedEffects)

    internal val resourcePack: PreparedResourcePack = PreparedResourcePack.fromBindings(BuiltInResourcePacks.forSource(selection.source), units, terrain)
    internal val units: Map<String, VisualUnitImages> = Collections.unmodifiableMap(resourcePack.unitBindings.mapValues { (_, binding) ->
        binding.bindings().map { _, image ->
            BoundUnitImage(resourcePack.resolve(image.resource), image.logicalSize, image.totalFrames)
        }.visualImages()
    })
    val terrain: Map<String, Path> = Collections.unmodifiableMap(resourcePack.terrainBindings.mapValues { (_, id) -> resourcePack.resolve(id) })
    val resourceIds: Set<ResourceId> get() = resourcePack.resources.keys
    val unitVisualCount: Int get() = units.size
    fun verify() = validate()
    /** Worker-only publication check; GL recovery verifies frozen generations without rereading user sources. */
    fun verifyForPublication() { verify(); resolvedImages?.layers?.forEach { it.verifyInputs() } }

    fun withConfiguration(selection: VisualAssetSelection, profileId: String = this.profileId, identity: String = this.identity) =
        PreparedVisualAssets(selection, profileId, identity, units, terrain, validate, resolvedImages, resolvedSounds, boundContent, uiTheme, uiThemeAssetResolver, uiThemePatches, sharedEffects)

    fun withResourceSounds(resolved: ResolvedResourceSounds) =
        PreparedVisualAssets(selection, profileId, identity, units, terrain, validate, resolvedImages, resolved, boundContent, uiTheme, uiThemeAssetResolver, uiThemePatches, sharedEffects)

    internal fun isBoundTo(choice: ContentPackChoice): Boolean = boundContent?.unitId == choice.unitId &&
        boundContent.content.sources == choice.content.sources

    internal fun withContentBinding(choice: ContentPackChoice) = PreparedVisualAssets(selection, profileId, identity,
        units, terrain, validate, resolvedImages, resolvedSounds, choice, uiTheme, uiThemeAssetResolver, uiThemePatches, sharedEffects)

    fun withUiTheme(theme: UiTheme, assetResolver: UiThemeAssetResolver = this.uiThemeAssetResolver, patches: List<UiThemePatch> = this.uiThemePatches) =
        PreparedVisualAssets(selection, profileId, identity, units, terrain, validate, resolvedImages, resolvedSounds,
            boundContent, theme, assetResolver, patches, sharedEffects)

    /** Re-composes resource-pack theme patches on top of any built-in base theme (DARK / WHITE / BONE). */
    fun composeUiTheme(base: UiTheme): UiTheme =
        if (uiThemePatches.isEmpty() && base == UiTheme.DEFAULT) uiTheme
        else UiThemeComposer.compose(base = base, overridesHighToLow = uiThemePatches)

    /** Pure binding of an already checked combination; fixed-generation checks remain explicit. */
    fun withResourceImages(resolved: ResolvedResourceImages, verifyAdditional: () -> Unit = {}): PreparedVisualAssets {
        fun image(id: ResourceId) = requireNotNull(resolved.images[id]) { "RESOURCE_PACK_BINDING_INVALID: $id: Missing resolved resource" }
        val mapped = resourcePack.unitBindings.mapValues { (_, binding) ->
            binding.bindings().map { _, bound ->
                val resolvedImage = image(bound.resource)
                BoundUnitImage(resolvedImage.path,
                    ImageLogicalSize(resolvedImage.declaration.frameWidth, resolvedImage.declaration.frameHeight),
                    resolvedImage.declaration.totalFrames)
            }.visualImages()
        }
        val tiles = resourcePack.terrainBindings.mapValues { (_, id) -> image(id).path }
        return PreparedVisualAssets(selection, profileId, identity, mapped, tiles,
            { this.verify(); verifyAdditional() }, resolved, resolvedSounds?.let { ResourceSoundComposer.compose(resolved) },
            boundContent, uiTheme, uiThemeAssetResolver, uiThemePatches, sharedEffects)
    }
}

/** Render-only atlas metadata; replacing it cannot create a core TileSetDefinition. */
internal data class VisualTileAtlas(
    val firstGid: Int,
    val name: String,
    val tileWidth: Int,
    val tileHeight: Int,
    val imagePath: Path,
    val blockedTileIds: Set<Int>,
    val tileCount: Int,
    val columns: Int,
    val spacing: Int,
    val margin: Int,
    val transparentColor: String?,
    val resourcePoolTileIds: Set<Int>,
    val pixelTileWidth: Int = tileWidth,
    val pixelTileHeight: Int = tileHeight,
    val imageSource: String = imagePath.fileName?.toString() ?: "",
    val tsxSource: String? = null,
    val isPlaceholderFallback: Boolean = false,
    val embeddedImageBytes: ByteArray? = null,
    val embeddedImageSha256: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is VisualTileAtlas &&
                firstGid == other.firstGid &&
                name == other.name &&
                tileWidth == other.tileWidth &&
                tileHeight == other.tileHeight &&
                imagePath == other.imagePath &&
                blockedTileIds == other.blockedTileIds &&
                tileCount == other.tileCount &&
                columns == other.columns &&
                spacing == other.spacing &&
                margin == other.margin &&
                transparentColor == other.transparentColor &&
                resourcePoolTileIds == other.resourcePoolTileIds &&
                pixelTileWidth == other.pixelTileWidth &&
                pixelTileHeight == other.pixelTileHeight &&
                imageSource == other.imageSource &&
                tsxSource == other.tsxSource &&
                isPlaceholderFallback == other.isPlaceholderFallback &&
                embeddedImageSha256 == other.embeddedImageSha256
            )

    override fun hashCode(): Int {
        var result = firstGid
        result = 31 * result + name.hashCode()
        result = 31 * result + imagePath.hashCode()
        result = 31 * result + tileCount
        result = 31 * result + columns
        result = 31 * result + pixelTileWidth
        result = 31 * result + pixelTileHeight
        result = 31 * result + imageSource.hashCode()
        result = 31 * result + (embeddedImageSha256?.hashCode() ?: 0)
        return result
    }

    companion object {
        fun from(value: TileSetDefinition) = VisualTileAtlas(
            firstGid = value.firstGid,
            name = value.name,
            tileWidth = value.tileWidth,
            tileHeight = value.tileHeight,
            imagePath = value.imagePath,
            blockedTileIds = value.blockedTileIds,
            tileCount = value.tileCount,
            columns = value.columns,
            spacing = value.spacing,
            margin = value.margin,
            transparentColor = value.transparentColor,
            resourcePoolTileIds = value.resourcePoolTileIds,
            imageSource = value.imageSource,
            tsxSource = value.tsxSource,
            embeddedImageBytes = value.embeddedImageBytes(),
            embeddedImageSha256 = value.embeddedImageSha256,
        )

        fun normalizeAtlasKey(raw: String): String {
            val cleaned = raw.lowercase()
                .replace('\\', '/')
                .substringAfterLast('/')
                .substringBeforeLast('.')
                .replace(Regex("[^a-z0-9_.-]+"), "-")
                .trim('-', '.')
                .ifEmpty { "tileset" }
            return cleaned
        }
    }

    /** Stable resource-pack override identifier per ADR-013 (e.g. reforge:tileset/longgrass). */
    fun normalizedResourceKey(): String {
        val raw = imageSource.ifBlank { name }
        return "reforge:tileset/${normalizeAtlasKey(raw)}"
    }

    /** Legacy 6 built-in test layout key when matched, or null for arbitrary standard TMX tilesets. */
    fun legacyLayoutOrNull(): String? {
        if (tileWidth != 20 || tileHeight != 20 || spacing != 0 || margin != 0) return null
        return when {
            name == "naval-ground" && columns == 5 && tileCount == 40 && resourcePoolTileIds.isEmpty() &&
                (blockedTileIds.isEmpty() || blockedTileIds == setOf(2)) -> "naval-ground-40"
            columns == 5 && tileCount == 40 && blockedTileIds == setOf(16) && resourcePoolTileIds.isEmpty() -> "controlled-ground-40"
            columns == 7 && tileCount == 35 && blockedTileIds == setOf(7, 8, 21, 22, 28, 29) && resourcePoolTileIds.isEmpty() -> "controlled-rock-35"
            columns == 5 && tileCount == 5 && blockedTileIds == setOf(1, 2) && resourcePoolTileIds == setOf(4) -> "construction-strip-5"
            columns == 2 && tileCount == 2 && blockedTileIds == setOf(1) && resourcePoolTileIds.isEmpty() -> "controlled-strip-2"
            columns == 4 && tileCount == 4 && blockedTileIds == setOf(2, 3) && resourcePoolTileIds.isEmpty() -> "demo-strip-4"
            else -> null
        }
    }
}
