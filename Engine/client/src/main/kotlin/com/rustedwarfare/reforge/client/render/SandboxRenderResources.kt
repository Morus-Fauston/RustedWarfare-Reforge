package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.sim.Scenario
import com.badlogic.gdx.graphics.Color
import com.rustedwarfare.reforge.core.content.ProjectileProfile
import com.rustedwarfare.reforge.core.content.TurretMount
import com.rustedwarfare.reforge.core.content.WeaponRecoil
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.VisibleUnitWeapon
import java.nio.file.Path
import java.util.Collections
import kotlin.math.cos
import kotlin.math.sin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.*

internal data class WeaponAppearance(val imagePath: Path?, val imageScale: Double,
    val invisible: Boolean = false, val offsetX: Double = 0.0, val offsetY: Double = 0.0,
    val logicalSize: ImageLogicalSize? = null, val mountX: Double = 0.0, val mountY: Double = 0.0,
    val chargeEffectImagePath: Path? = null, val maxWarmup: Double = 0.0,
    val height: Double = 0.0, val barrelHeight: Double = 0.0)
internal data class TurretDrawing(val weaponName: String?, val imagePath: Path, val imageScale: Double,
    val pivot: Position, val heading: Double, val logicalSize: ImageLogicalSize? = null) {
    fun drawSize(pixelWidth: Int, pixelHeight: Int) = ImageDrawSize(
        (logicalSize?.width ?: pixelWidth) * imageScale, (logicalSize?.height ?: pixelHeight) * imageScale)
}

internal data class WingDrawing(val slot: UnitImageSlot, val imagePath: Path, val center: Position, val heading: Double)

private val amphibiousImageSlots = setOf(UnitImageSlot.BODY, UnitImageSlot.DEAD, UnitImageSlot.SHADOW,
    UnitImageSlot.LEFT_WING, UnitImageSlot.RIGHT_WING)

internal data class UnitAppearance(val displayRadius: Double, val imagePath: Path, val imageScale: Double, val totalFrames: Int,
    val turretImagePath: Path? = null, val deadImagePath: Path? = null, val turretImageScale: Double = 1.0,
    val backImagePath: Path? = null, val turretMount: TurretMount = TurretMount(),
    val defenseMuzzleOffset: Position? = null, val recoil: WeaponRecoil? = null, val shootDelay: Double = 0.0,
    val economicBuilding: Boolean = false, val logicalImages: UnitImageLogicalSizes? = null,
    val weaponImages: Map<String, WeaponAppearance> = emptyMap(),
    val legImagePath: Path? = null, val footImagePath: Path? = null, val rotorImagePath: Path? = null,
    val mechKind: com.rustedwarfare.reforge.core.content.MechKind? = null, val shadowImagePath: Path? = null,
    val shieldImagePath: Path? = null, val shieldRadius: Double = 0.0,
    val leftWingImagePath: Path? = null, val rightWingImagePath: Path? = null,
    val beamImagePath: Path? = null, val beamStartImagePath: Path? = null, val beamEndImagePath: Path? = null,
    val afterburnTrailImagePath: Path? = null, val repairRange: Double? = null,
    val iconWeaponName: String? = null, val nanoWeaponName: String? = null,
    val nativeLegSize: ImageLogicalSize? = null, val arm1ImagePath: Path? = null, val arm2ImagePath: Path? = null,
    val nuclearSiloKind: NuclearSiloKind? = null, val shadowOffset: Position? = null,
    val slotOverlayImagePath: Path? = null,
    val pointDefense: com.rustedwarfare.reforge.core.content.PointDefenseProfile? = null,
    val rotatedAmphibiousImages: Set<UnitImageSlot> = emptySet(),
    val directionalShield: Boolean = false,
    val projectileImages: Map<String, Path> = emptyMap(),
    val arms: List<ArmAttachmentAppearance> = emptyList(),
    val imageOffsetY: Double = 0.0,
    val hoverBodyUsesUnitHeading: Boolean = false,
    val visuals: com.rustedwarfare.reforge.core.content.UnitVisuals? = null,
    val spawned: Boolean = false,
    val preload: Boolean = true) {

    data class ArmAttachmentAppearance(
        val x: Double,
        val y: Double,
        val slot: UnitImageSlot,
        val drawDirOffset: Double = 0.0,
        val drawUnderUnits: Boolean = false,
        val hidden: Boolean = false,
    )
    internal fun amphibiousImageHeading(slot: UnitImageSlot, heading: Double): Double =
        if (slot in rotatedAmphibiousImages) heading - 90.0 else heading

    internal fun nuclearDoors(unit: UnitObservation): List<WingDrawing> {
        val amount = unit.nuclearDoors ?: return emptyList()
        if (!unit.alive) return emptyList()
        val forward = Math.toRadians(unit.heading); val side = Math.toRadians(unit.heading + 90.0)
        val offsets = if (nuclearSiloKind == NuclearSiloKind.INTERCEPTOR)
            listOf(Position(1.0 + 5f * amount, 12.0), Position(-2.0 - 5f * amount, 11.0))
        else listOf(Position(3.0 + 10f * amount, -1.0 - 8f * amount), Position(-5.0 - 9f * amount, 9.0 + 5f * amount))
        return listOf(Triple(UnitImageSlot.ARM1, arm1ImagePath, offsets[0]),
            Triple(UnitImageSlot.ARM2, arm2ImagePath, offsets[1])).map { (slot, path, offset) ->
            WingDrawing(slot, requireNotNull(path), Position(
                unit.position.x + sin(forward) * offset.y + sin(side) * offset.x,
                unit.position.y - cos(forward) * offset.y - cos(side) * offset.x), unit.heading)
        }
    }
    internal fun amphibiousWings(unit: UnitObservation, weapons: List<VisibleUnitWeapon>): List<WingDrawing> {
        if (!unit.alive || unit.amphibiousJet == null) return emptyList()
        val poses = weapons.filter { it.unitId == unit.unitId }.associateBy { it.weaponName }
        val heading = requireNotNull(poses["body"]) { "Amphibious body requires an authorized pose" }.turretHeading
        return listOf(Triple(UnitImageSlot.LEFT_WING, leftWingImagePath, "left"),
            Triple(UnitImageSlot.RIGHT_WING, rightWingImagePath, "right")).map { (slot, path, name) ->
            val pivot = requireNotNull(poses[name]).pivot
            WingDrawing(slot, requireNotNull(path), Position(pivot.x, pivot.y - unit.height),
                amphibiousImageHeading(slot, heading))
        }
    }
    internal fun turretDrawings(unit: UnitObservation, weapons: List<VisibleUnitWeapon>): List<TurretDrawing> {
        if (!unit.alive) return emptyList()
        if (weapons.isNotEmpty()) {
            val byName = weapons.associateBy { it.weaponName }
            check(weapons.all { it.unitId == unit.unitId } && byName.size == weapons.size && byName.keys == weaponImages.keys) {
                "Visible weapon poses must match the prepared unit catalog"
            }
            return weaponImages.mapNotNull { (name, image) -> if (image.invisible) null else image.imagePath?.let { path ->
                val pose = byName.getValue(name)
                val forward = Math.toRadians(pose.turretHeading)
                val side = Math.toRadians(pose.turretHeading + 90.0)
                val pivot = Position(pose.pivot.x + sin(forward) * image.offsetY + sin(side) * image.offsetX,
                    pose.pivot.y - cos(forward) * image.offsetY - cos(side) * image.offsetX - image.height -
                        unit.displayedVerticalShift(includeEnergy = true))
                TurretDrawing(name, path, image.imageScale, pivot, pose.turretHeading,
                    image.logicalSize ?: logicalImages?.turret?.takeIf { path == turretImagePath })
            } }
        }
        check(weaponImages.size <= 1) { "A multi-weapon unit requires authorized weapon poses" }
        return turretImagePath?.let { listOf(TurretDrawing(null, it, turretImageScale,
            turretPosition(unit), unit.turretHeading, logicalImages?.turret)) } ?: emptyList()
    }
    fun drawSize(slot: UnitImageSlot, pixelWidth: Int, pixelHeight: Int,
                 turretScale: Double = turretImageScale): ImageDrawSize {
        val logical = logicalImages?.forSlot(slot)
        val scale = when (slot) {
            UnitImageSlot.TURRET -> turretScale
            UnitImageSlot.SHIELD -> shieldRadius * 2.0 / 87.0 * 1.25
            else -> imageScale
        }
        return ImageDrawSize((logical?.width ?: pixelWidth) * scale, (logical?.height ?: pixelHeight) * scale)
    }
    fun isDrawn(unit: UnitObservation): Boolean = unit.alive || (!economicBuilding && unit.mechPose == null) ||
        unit.constructionProgress >= 1f && deadImagePath != null
    fun turretPosition(unit: UnitObservation): Position {
        val forward = Math.toRadians(unit.heading)
        val side = Math.toRadians(unit.heading + 90.0)
        val cooldown = unit.cooldown ?: 0.0
        val elapsed = shootDelay - cooldown
        val distance = recoil?.let { if (cooldown <= 0.0) 0.0 else when {
            elapsed < it.outTime -> elapsed / it.outTime * it.offset
            elapsed < it.outTime + it.returnTime -> it.offset - (elapsed - it.outTime) / it.returnTime * it.offset
            else -> 0.0
        } } ?: 0.0
        val turret = Math.toRadians(unit.turretHeading)
        return Position(unit.position.x + sin(forward) * turretMount.localY + sin(side) * turretMount.localX + sin(turret) * distance,
            unit.position.y - cos(forward) * turretMount.localY - cos(side) * turretMount.localX - cos(turret) * distance -
                (weaponImages.values.singleOrNull()?.height ?: 0.0) - unit.displayedVerticalShift(includeEnergy = true))
    }
}

internal data class DefenseBeam(val start: Position, val end: Position)

class SandboxRenderResources private constructor(
    val widthTiles: Int, val heightTiles: Int, val tileWidth: Int, val tileHeight: Int,
    tileSets: List<VisualTileAtlas>, internal val units: Map<String, UnitAppearance>,
    private val playerTeams: Map<String, String?>,
    val visualLayers: List<MapVisualLayer> = emptyList(),
    val playerOrder: List<String> = playerTeams.keys.toList(),
    val localPlayerId: String? = null,
    private val playerColorOverrides: Map<String, Int> = emptyMap(),
    val sharedEffects: Map<String, Path> = emptyMap(),
    internal val subWorldResources: Map<String, SandboxRenderResources> = emptyMap(),
    internal val defaultWorldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
    internal val groundTiles: Set<Int> = emptySet(),
) {
    // The minimap resolves resource pools once per cell. Sort only at construction.
    internal val tileSets: List<VisualTileAtlas> = TilesetAtlasResolver.plan(tileSets)

    // Android recreates GL resources from the session, without the initial LoadedSandbox wrapper.
    private var dynamicOnResume: Set<String>? = null

    internal fun rememberOwnership(graphics: SandboxGraphics) {
        dynamicOnResume = graphics.dynamicUnitIds()
    }

    private fun resumeUnits(): Map<String, UnitAppearance> {
        val dynamic = dynamicOnResume ?: return units
        return Collections.unmodifiableMap(units.mapValues { (id, image) -> image.copy(preload = id !in dynamic) })
    }

    internal fun withPackOwnership(pack: ContentPackChoice?): SandboxRenderResources {
        val provenance = pack?.content?.provenance ?: return this
        // Built-in rigs can also have decals and scripted actions. Ownership overrides the scene heuristic.
        return withUnits(units.mapValues { (id, image) ->
            val source = provenance[id] ?: return@mapValues image
            val resident = source.packageId == DefaultBaseContentPack.ID
            if (image.preload == resident) image else image.copy(preload = resident)
        })
    }

    internal fun withUnits(images: Map<String, UnitAppearance>) = SandboxRenderResources(
        widthTiles, heightTiles, tileWidth, tileHeight, tileSets, images, playerTeams, visualLayers,
        playerOrder, localPlayerId, playerColorOverrides, sharedEffects, subWorldResources, defaultWorldId, groundTiles,
    )

    fun withVisuals(visuals: PreparedVisualAssets): SandboxRenderResources {
        visuals.verify()
        return bindVisuals(visuals)
    }

    internal fun resourcesForSubWorld(worldId: String): SandboxRenderResources =
        if (worldId == defaultWorldId) this else subWorldResources[worldId] ?: this

    fun withPlayerColorOverrides(overrides: Map<String, Int>, localPlayerOverride: String? = null): SandboxRenderResources {
        val nextLocal = localPlayerOverride?.takeIf { it in playerTeams } ?: localPlayerId
        if (overrides == playerColorOverrides && nextLocal == localPlayerId) return this
        val nextSubs = if (subWorldResources.isEmpty()) emptyMap() else Collections.unmodifiableMap(
            subWorldResources.mapValues { (_, sub) -> sub.withPlayerColorOverrides(overrides, localPlayerOverride) },
        )
        return SandboxRenderResources(
            widthTiles, heightTiles, tileWidth, tileHeight, tileSets, units, playerTeams, visualLayers, playerOrder,
            localPlayerId = nextLocal,
            playerColorOverrides = Collections.unmodifiableMap(LinkedHashMap(overrides)),
            sharedEffects = sharedEffects,
            subWorldResources = nextSubs,
            defaultWorldId = defaultWorldId, groundTiles = groundTiles,
        )
    }

    /** Pure worker binding. The loader verifies the complete descriptor after binding, before publishing it. */
    internal fun bindVisuals(
        visuals: PreparedVisualAssets,
        useScenarioTerrain: Boolean = false,
        originalTilesetRoot: Path? = null,
        unitVisualAliases: Map<String, List<String>> = emptyMap(),
    ): SandboxRenderResources {
        val mappedUnits = resumeUnits().mapValues { (id, before) ->
            val neededSlots = before.imageBindings().images.keys
            val resolvedId = if (id in visuals.units) {
                id
            } else {
                unitVisualAliases[id]?.firstOrNull { cand ->
                    val img = visuals.units[cand]
                    img != null && neededSlots.all { slot -> slot in img.bindings().images }
                } ?: id
            }
            val image = requireNotNull(visuals.units[resolvedId]) { "VISUAL_MAPPING_UNSUPPORTED: unit $id" }
            val replacements = image.bindings()
            val mapped = before.withImages(before.imageBindings().map { part, _ ->
                requireNotNull(replacements.images[part]) { "VISUAL_MAPPING_UNSUPPORTED: unit $id ${part.suffix}" }
            }).let { baseMapped ->
                if (visuals.sharedEffects.isEmpty()) baseMapped else baseMapped.copy(
                    weaponImages = Collections.unmodifiableMap(baseMapped.weaponImages.mapValues { (_, w) ->
                        w.copy(chargeEffectImagePath = SpecialVisualEffects.resolveEffectPath(w.chargeEffectImagePath, visuals.sharedEffects))
                    }),
                    projectileImages = Collections.unmodifiableMap(baseMapped.projectileImages.mapValues { (_, path) ->
                        SpecialVisualEffects.resolveEffectPath(path, visuals.sharedEffects) ?: path
                    }),
                )
            }
            if (before.leftWingImagePath == null || before.rightWingImagePath == null) mapped else {
                val addresses = visuals.resourcePack.unitBindings.getValue(resolvedId).bindings()
                // Certified PC imports already turned the native sprites clockwise. The native
                // renderer used their original axes, so undo that rotation only on winning PC parts.
                mapped.copy(rotatedAmphibiousImages = amphibiousImageSlots.filterTo(mutableSetOf()) { slot ->
                    val provider = addresses[slot]?.resource?.let { visuals.resolvedImages?.providers?.get(it) }
                    provider?.startsWith("reforge:pc-original-resources-") == true ||
                        (provider == VisualAssetSource.ORIGINAL.resourcePackId && visuals.profileId.startsWith("rw.pc."))
                })
            }
        }
        val mappedTiles = if (useScenarioTerrain) tileSets else resolveTiles(visuals, originalTilesetRoot)
        val sharedMap = Collections.unmodifiableMap(LinkedHashMap(visuals.sharedEffects))
        val unmodUnits = Collections.unmodifiableMap(mappedUnits)
        val mappedSubs = if (subWorldResources.isEmpty()) emptyMap() else Collections.unmodifiableMap(
            subWorldResources.mapValues { (_, sub) ->
                val subTiles = if (useScenarioTerrain) sub.tileSets else sub.resolveTiles(visuals, originalTilesetRoot)
                SandboxRenderResources(
                    sub.widthTiles, sub.heightTiles, sub.tileWidth, sub.tileHeight,
                    Collections.unmodifiableList(subTiles), unmodUnits, playerTeams, sub.visualLayers, playerOrder,
                    localPlayerId = localPlayerId, playerColorOverrides = playerColorOverrides,
                    sharedEffects = sharedMap, defaultWorldId = sub.defaultWorldId, groundTiles = sub.groundTiles,
                )
            },
        )
        return SandboxRenderResources(widthTiles, heightTiles, tileWidth, tileHeight,
            Collections.unmodifiableList(mappedTiles), unmodUnits, playerTeams, visualLayers, playerOrder,
            localPlayerId = localPlayerId, playerColorOverrides = playerColorOverrides,
            sharedEffects = sharedMap, subWorldResources = mappedSubs, defaultWorldId = defaultWorldId, groundTiles = groundTiles)
    }

    /** Resolves terrain tilesets through ADR-013 four-tier priority even when PreparedVisualAssets is absent. */
    internal fun resolveTileAtlases(visuals: PreparedVisualAssets? = null, originalTilesetRoot: Path? = null): SandboxRenderResources {
        val mappedSubs = if (subWorldResources.isEmpty()) emptyMap() else Collections.unmodifiableMap(
            subWorldResources.mapValues { (_, sub) -> sub.resolveTileAtlases(visuals, originalTilesetRoot) },
        )
        return SandboxRenderResources(widthTiles, heightTiles, tileWidth, tileHeight,
            Collections.unmodifiableList(resolveTiles(visuals, originalTilesetRoot)), resumeUnits(), playerTeams, visualLayers, playerOrder,
            localPlayerId = localPlayerId, playerColorOverrides = playerColorOverrides,
            sharedEffects = visuals?.sharedEffects ?: sharedEffects,
            subWorldResources = mappedSubs, defaultWorldId = defaultWorldId, groundTiles = groundTiles)
    }

    private fun resolveTiles(visuals: PreparedVisualAssets?, originalTilesetRoot: Path?): List<VisualTileAtlas> = tileSets.map { atlas ->
        TilesetAtlasResolver.resolve(atlas, visuals, originalTilesetRoot)
    }

    /** Both endpoints come from the authorized player view and immutable appearance metadata (O(U + E) indexed). */
    internal fun defenseBeams(observation: PlayerObservation): List<DefenseBeam> =
        UnitSceneProjector.projectDefenseBeams(observation, this)

    internal fun defenseBeams(frame: SandboxFrame): List<DefenseBeam> =
        UnitSceneProjector.projectDefenseBeams(frame.observation, this, frame.unitsById)

    /** Work state and both visible endpoints come from the authorized player observation (O(U + W) indexed). */
    internal fun nanoBeams(observation: PlayerObservation): List<DefenseBeam> =
        UnitSceneProjector.projectNanoBeams(observation, this)

    internal fun nanoBeams(frame: SandboxFrame): List<DefenseBeam> =
        UnitSceneProjector.projectNanoBeams(frame.observation, this, frame.unitsById, frame.weaponsByUnitId)

    fun unitCircleColor(viewerPlayerId: String, ownerPlayerId: String): Color {
        require(ownerPlayerId in playerTeams)
        if (viewerPlayerId !in playerTeams) {
            return playerColor(ownerPlayerId)
        }
        val viewerTeam = playerTeams[viewerPlayerId]
        return when {
            ownerPlayerId == viewerPlayerId -> Color(0.45f, 0.91f, 0.65f, 1f)
            viewerTeam != null && viewerTeam == playerTeams[ownerPlayerId] -> Color(1f, 0.72f, 0.3f, 1f)
            else -> Color(1f, 0f, 0f, 1f)
        }
    }

    /** 10 色对局玩家色（支持大厅选色覆写与色觉无障碍色板实时映射，中立灰 #9AA3A8），用于战场着色、小地图、折线图与敌方卡片色条。 */
    fun playerColorRgb(ownerPlayerId: String): Int {
        val raw = playerColorOverrides[ownerPlayerId]
        return if (raw != null) {
            MatchPlayerColors.resolveEffectiveRgb(raw)
        } else {
            MatchPlayerColors.rgbForPlayer(ownerPlayerId, playerOrder)
        }
    }

    fun playerColor(ownerPlayerId: String, alpha: Float = 1f): Color =
        MatchPlayerColors.rgbToColor(playerColorRgb(ownerPlayerId), alpha)

    /** Zero-allocation 24-bit RGB version of [selectionRingColor] for inner render loops (`ENG-P023-003`). */
    fun selectionRingColorRgb(viewerPlayerId: String, ownerPlayerId: String): Int {
        if (MatchPlayerColors.isNeutralPlayer(ownerPlayerId)) {
            return MatchPlayerColors.NEUTRAL_RGB
        }
        if (viewerPlayerId !in playerTeams) {
            // Neutral full-map spectator has no allegiance; color every participant by its own faction color.
            return playerColorRgb(ownerPlayerId)
        }
        val viewerTeam = playerTeams[viewerPlayerId]
        val friendly = ownerPlayerId == viewerPlayerId || (viewerTeam != null && viewerTeam == playerTeams[ownerPlayerId])
        return if (friendly) {
            playerColorRgb(ownerPlayerId)
        } else {
            MatchPlayerColors.FOE_SELECTION_RGB
        }
    }

    /**
     * High-HP (`ratio > 0.58f`) health bar faction fill RGB: when the high-contrast colorblind
     * palette is active, renders every non-neutral seat (including distinct enemy factions under a
     * normal player viewer) in its own seat color so multi-enemy skirmishes remain distinguishable
     * while preserving mid/low-HP damage semantics and classic `FOE_SELECTION_RGB` selection rings.
     */
    fun healthBarHighColorRgb(
        viewerPlayerId: String,
        ownerPlayerId: String,
        colorblind: Boolean = MatchPlayerColors.colorblindModeEnabled,
    ): Int {
        if (MatchPlayerColors.isNeutralPlayer(ownerPlayerId)) {
            return MatchPlayerColors.NEUTRAL_RGB
        }
        return if (colorblind) {
            playerColorRgb(ownerPlayerId)
        } else {
            selectionRingColorRgb(viewerPlayerId, ownerPlayerId)
        }
    }

    /** 战场选中单位的单层选中圈配色：己方与盟友取对局玩家色，敌方统一 FOE 红 #E0564A，中立取中立灰。 */
    fun selectionRingColor(viewerPlayerId: String, ownerPlayerId: String): Color =
        MatchPlayerColors.rgbToColor(selectionRingColorRgb(viewerPlayerId, ownerPlayerId))
    companion object {
        private fun groundTiles(map: com.rustedwarfare.reforge.core.content.MapDefinition): Set<Int> =
            map.groundGids.mapTo(linkedSetOf()) { com.rustedwarfare.reforge.core.content.GroundRules.stripFlipFlags(it) }
                .apply { remove(0) }

        fun from(scenario: Scenario): SandboxRenderResources {
            val initial = scenario.units.mapTo(hashSetOf()) { it.typeId }
            val unitsMap = Collections.unmodifiableMap(scenario.unitDefinitions.mapValues { (id, unit) ->
                val images = unit.imageBindings().visualImages()
                val mounts = unit.combat?.namedWeapons?.ordered.orEmpty()
                val drawingOrder = if (unit.attachmentModule != null) mounts.sortedBy { it.attachedTo != null } else mounts
                UnitAppearance(unit.displayRadius, images.body, unit.imageScale, images.totalFrames,
                    images.turret, images.dead, unit.combat?.turretImageScale ?: 1.0, images.back,
                    unit.combat?.mount ?: TurretMount(),
                    unit.pointDefense?.let { Position(it.muzzleOffsetX, it.muzzleOffsetY) },
                    unit.combat?.recoil, unit.combat?.shootDelay ?: 0.0,
                    economicBuilding = unit.income != null && unit.construction != null,
                    weaponImages = Collections.unmodifiableMap(drawingOrder
                        .associate {
                            it.name to WeaponAppearance(
                                it.imagePath, it.imageScale, it.invisible, it.imageOffsetX, it.imageOffsetY,
                                mountX = it.mount.localX, mountY = it.mount.localY,
                                height = it.firing?.height ?: 0.0, barrelHeight = it.firing?.barrelHeight ?: 0.0,
                                chargeEffectImagePath = it.chargeEffectImagePath, maxWarmup = it.warmup,
                            )
                        }),
                    legImagePath = images.leg, footImagePath = images.foot,
                    rotorImagePath = images.rotor, mechKind = unit.mech?.kind, shadowImagePath = images.shadow,
                    shieldImagePath = images.shield, shieldRadius = unit.radius,
                    directionalShield = unit.shield?.directional == true,
                    projectileImages = Collections.unmodifiableMap(buildMap {
                        fun bind(profile: ProjectileProfile?) {
                            val desc = profile?.appearance ?: return
                            val path = desc.imagePath ?: return
                            put(desc.imageKey ?: path.fileName.toString(), path)
                        }
                        // Spawned payloads may have their own key without a turret of their own.
                        for (profile in unit.projectileTable.values) bind(profile)
                        bind(unit.combat?.projectile)
                        for (mount in mounts) bind(mount.projectile)
                    }),
                    leftWingImagePath = images.leftWing, rightWingImagePath = images.rightWing,
                    beamImagePath = images.beam, beamStartImagePath = images.beamStart, beamEndImagePath = images.beamEnd,
                    afterburnTrailImagePath = images.afterburnTrail,
                    arm1ImagePath = images.arm1, arm2ImagePath = images.arm2, nuclearSiloKind = unit.nuclearSilo?.kind,
                    arms = Collections.unmodifiableList(unit.arms.mapNotNull { arm ->
                        val slot = when (arm.imagePath) {
                            null -> null
                            unit.arm1ImagePath ?: images.arm1 -> UnitImageSlot.ARM1
                            unit.arm2ImagePath ?: images.arm2 -> UnitImageSlot.ARM2
                            else -> null
                        } ?: return@mapNotNull null
                        UnitAppearance.ArmAttachmentAppearance(
                            x = arm.x,
                            y = arm.y,
                            slot = slot,
                            drawDirOffset = arm.drawDirOffset,
                            drawUnderUnits = arm.drawUnderUnits,
                            hidden = arm.hidden,
                        )
                    }),
                    slotOverlayImagePath = images.slotOverlay,
                    pointDefense = unit.pointDefense,
                    repairRange = if (unit.maintenance != null) unit.builder?.range?.toDouble() ?: 230.0 else null,
                    iconWeaponName = when {
                        unit.maintenance == com.rustedwarfare.reforge.core.content.MaintenanceProfile.MECH_ENGINEER -> "body"
                        unit.attachmentModule?.empty == false -> mounts.firstOrNull()?.name
                        else -> null
                    },
                    nanoWeaponName = unit.builder?.mainNanoTurret,
                    shadowOffset = if (unit.id == "mechFlame") Position(2.0, 2.0) else null,
                    nativeLegSize = when {
                        unit.attachmentLayout != null -> ImageLogicalSize(10, 84)
                        unit.maintenance == com.rustedwarfare.reforge.core.content.MaintenanceProfile.SCOUT_BOT -> ImageLogicalSize(24, 102)
                        unit.maintenance == com.rustedwarfare.reforge.core.content.MaintenanceProfile.MECH_ENGINEER -> ImageLogicalSize(19, 82)
                        unit.id == "mechFlame" || unit.id == "nautilusSubmarineLand" ||
                            unit.mech?.kind == com.rustedwarfare.reforge.core.content.MechKind.FOUR_LEGGED -> ImageLogicalSize(16, 68)
                        unit.mech?.kind == com.rustedwarfare.reforge.core.content.MechKind.SIX_LEGGED -> ImageLogicalSize(10, 68)
                        else -> null
                    },
                    visuals = unit.visuals, spawned = id in initial,
                    preload = unit.visuals == null && unit.modActions == null && scenario.unitDefinitions.size <= 128,
                    imageOffsetY = unit.imageOffsetY,
                    hoverBodyUsesUnitHeading = unit.movement.type == com.rustedwarfare.reforge.core.content.MovementType.HOVER && run {
                        val firstWeapon = unit.combat?.namedWeapons?.ordered?.firstOrNull()
                        if (firstWeapon != null) !firstWeapon.canShoot else unit.combat == null
                    })
            })
            val teamsMap = Collections.unmodifiableMap(scenario.players.associate { it.playerId to it.teamId })
            val orderList = Collections.unmodifiableList(scenario.players.map { it.playerId })
            val localId = scenario.players.firstOrNull { it.control == PlayerControl.LOCAL }?.playerId
            val subMap = if (!scenario.isMultiWorld) emptyMap() else Collections.unmodifiableMap(
                LinkedHashMap<String, SandboxRenderResources>().apply {
                    for (sw in scenario.subWorlds) {
                        if (sw.worldId == scenario.defaultWorldId) continue
                        put(
                            sw.worldId,
                            SandboxRenderResources(
                                sw.map.widthTiles, sw.map.heightTiles, sw.map.tileWidth, sw.map.tileHeight,
                                Collections.unmodifiableList(sw.map.tileSets.map(VisualTileAtlas::from)),
                                unitsMap, teamsMap, Collections.unmodifiableList(sw.map.visualLayers),
                                orderList, localPlayerId = localId, defaultWorldId = sw.worldId,
                                groundTiles = groundTiles(sw.map),
                            ),
                        )
                    }
                },
            )
            return SandboxRenderResources(
                scenario.map.widthTiles, scenario.map.heightTiles, scenario.map.tileWidth, scenario.map.tileHeight,
                Collections.unmodifiableList(scenario.map.tileSets.map(VisualTileAtlas::from)),
                unitsMap, teamsMap, Collections.unmodifiableList(scenario.map.visualLayers),
                orderList, localPlayerId = localId, subWorldResources = subMap, defaultWorldId = scenario.defaultWorldId,
                groundTiles = groundTiles(scenario.map),
            )
        }
    }
}
