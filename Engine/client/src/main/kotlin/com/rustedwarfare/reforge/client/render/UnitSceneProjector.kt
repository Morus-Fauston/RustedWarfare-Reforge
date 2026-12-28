package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.VisibleUnitWeapon
import java.nio.file.Path
import java.util.Collections
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import com.rustedwarfare.reforge.client.*

/**
 * Pure-computation, zero-GL battlefield unit pose & attachment projector (`ENG-P021-005`).
 *
 * Consolidates all 7 formerly scattered presentation calculations:
 * 1. Vertical height shift & submerged deep-sea tint/shadow suppression (`Flight`/`Hover`/`Water`)
 * 2. Aquatic leg retraction & native vertical leg-shaft cropping (`MechPresentation`)
 * 3. Amphibious wing-fold mounts, nuclear silo doors, and hover/deployed arm attachments
 * 4. Single-turret recoil & multi-turret offset/height projection
 * 5. Weapon warmup charge glow mounts & directional/isotropic shield projection
 * 6. O(1)-indexed point-defense and builder nano beams (eliminating O(U*W) linear scans)
 * 7. Zero per-frame boxed `listOf(...).any { !it.isFinite() }` allocations.
 */
internal object UnitSceneProjector {
    const val LAYER_WRECK: Int = 0
    const val LAYER_SUBMERGED: Int = 1
    const val LAYER_SURFACE: Int = 2
    const val LAYER_AIR: Int = 3
    const val LAYER_COUNT: Int = 4

    data class ProjectedShadow(
        val x: Float,
        val y: Float,
        val rotation: Float,
    )

    data class ProjectedSprite(
        val x: Float,
        val y: Float,
        val rotation: Float,
    )

    data class ProjectedPart(
        val slot: UnitImageSlot,
        val x: Float,
        val y: Float,
        val rotation: Float,
    )

    data class ProjectedTurret(
        val weaponName: String?,
        val imagePath: Path,
        val imageScale: Double,
        val x: Float,
        val y: Float,
        val rotation: Float,
        val logicalSize: ImageLogicalSize?,
    ) {
        fun drawSize(pixelWidth: Int, pixelHeight: Int): ImageDrawSize = ImageDrawSize(
            (logicalSize?.width ?: pixelWidth) * imageScale,
            (logicalSize?.height ?: pixelHeight) * imageScale,
        )
    }

    data class ProjectedChargeEffect(
        val weaponName: String,
        val effectPath: Path,
        val x: Float,
        val y: Float,
        val rotation: Float,
        val imageScale: Double,
        val glowScale: Float,
        val alpha: Float,
    )

    data class ProjectedShield(
        val x: Float,
        val y: Float,
        val rotation: Float,
        val opacity: Float,
        val directional: Boolean,
    )

    data class ProjectedUnit(
        val unit: UnitObservation,
        val definition: UnitAppearance,
        val drawLayer: Int,
        val isAttachment: Boolean,
        val ownerRgb: Int,
        val submerged: Boolean,
        val unitAlpha: Float,
        val tintR: Float,
        val tintG: Float,
        val tintB: Float,
        val bodyX: Float,
        val bodyY: Float,
        val bodyRotation: Float,
        val shadows: List<ProjectedShadow>,
        val mechLegs: List<MechLegFrame>,
        val hasBack: Boolean,
        val backX: Float,
        val backY: Float,
        val backRotation: Float,
        val slotOverlay: ProjectedSprite?,
        val wingsAndDoors: List<ProjectedPart>,
        val hoverArms: List<ProjectedPart>,
        val rotor: ProjectedSprite?,
        val turrets: List<ProjectedTurret>,
        val chargeEffects: List<ProjectedChargeEffect>,
        val shield: ProjectedShield?,
    )

    data class ProjectedScene(
        val unitsByLayer: List<List<ProjectedUnit>>,
        val allUnits: List<ProjectedUnit>,
        val unitsById: Map<String, UnitObservation>,
        val weaponsByUnitId: Map<String, List<VisibleUnitWeapon>>,
    )

    fun displayedVerticalShift(unit: UnitObservation, includeEnergy: Boolean = false): Double =
        if (unit.flightPose != null || unit.waterPose != null || unit.hoverPose != null ||
            unit.amphibiousJet != null || unit.mechPose != null || unit.attachment != null ||
            (includeEnergy && unit.energy != null)
        ) unit.height else 0.0

    fun displayedBodyPosition(unit: UnitObservation): Position {
        val shift = displayedVerticalShift(unit)
        return if (shift != 0.0) Position(unit.position.x, unit.position.y - shift) else unit.position
    }

    fun isSubmerged(unit: UnitObservation): Boolean =
        unit.alive && (unit.submarine?.underwater == true || unit.amphibiousJet?.underwater == true || unit.height < -1.0)

    fun drawLayerFor(unit: UnitObservation, unitsById: Map<String, UnitObservation>): Int {
        val host = unit.attachment?.let { unitsById[it.parentUnitId] } ?: unit
        return rawLayer(host)
    }

    internal fun rawLayer(unit: UnitObservation): Int = when {
        unit.flightPose != null && unit.height > 0.0 -> LAYER_AIR
        !unit.alive -> LAYER_WRECK
        unit.amphibiousJet?.surfacePresentation == false -> LAYER_SUBMERGED
        unit.amphibiousJet?.surfacePresentation == true || unit.flightPose != null -> LAYER_AIR
        else -> LAYER_SURFACE
    }

    fun projectFlightUnit(unit: UnitObservation, projection: MapProjection): FlightUnitFrame? {
        if (!unit.alive && unit.height == 0.0) return null
        val pose = unit.flightPose ?: return null
        val centerY = unit.position.y - displayedVerticalShift(unit)
        val x = projection.x(unit.position.x)
        val y = projection.y(centerY)
        val rotorY = projection.y(centerY - pose.rotorHeightOffset)
        val bodyRotation = -unit.heading.toFloat()
        val rotorRotation = -pose.rotorHeading.toFloat()
        if (!x.isFinite() || !y.isFinite() || !rotorY.isFinite() || !bodyRotation.isFinite() || !rotorRotation.isFinite()) {
            return null
        }
        return FlightUnitFrame(unit.unitId, x, y, bodyRotation, x, rotorY, rotorRotation, unit.alive && unit.height > 0.0)
    }

    fun projectHoverUnit(
        unit: UnitObservation,
        projection: MapProjection,
        useUnitHeading: Boolean = false,
    ): HoverUnitFrame? {
        if (unit.hoverPose == null) return null
        val centerY = unit.position.y - displayedVerticalShift(unit)
        val bx = projection.x(unit.position.x)
        val by = projection.y(centerY)
        val rot = -(if (useUnitHeading) unit.heading else unit.turretHeading).toFloat()
        val sx = projection.x(unit.position.x)
        val sy = projection.y(unit.position.y)
        if (!bx.isFinite() || !by.isFinite() || !rot.isFinite() || !sx.isFinite() || !sy.isFinite()) return null
        return HoverUnitFrame(bx, by, rot, sx, sy, unit.alive)
    }

    fun projectWaterUnit(unit: UnitObservation, projection: MapProjection): WaterUnitFrame? {
        if (unit.waterPose == null) return null
        val centerY = unit.position.y - displayedVerticalShift(unit)
        val x = projection.x(unit.position.x)
        val y = projection.y(centerY)
        val rotation = -unit.heading.toFloat()
        if (!x.isFinite() || !y.isFinite() || !rotation.isFinite()) return null
        return WaterUnitFrame(unit.unitId, x, y, rotation, isSubmerged(unit))
    }

    fun projectMechUnit(
        unit: UnitObservation,
        projection: MapProjection,
        appearance: UnitAppearance?,
        mainBodyWeapon: VisibleUnitWeapon?,
    ): MechUnitFrame? {
        if (!unit.alive) return null
        val pose = unit.mechPose ?: return null
        val origin = mainBodyWeapon?.pivot ?: unit.position
        val bodyX = projection.x(origin.x)
        val bodyY = projection.y(origin.y - unit.height)
        val shadowOffset = appearance?.shadowOffset
        require(bodyX.isFinite() && bodyY.isFinite()) { "Non-finite projected mech body" }
        val hideAquaticLegs = unit.typeId == "nautilusSubmarineSurface" || unit.typeId == "nautilusSubmarine" ||
            isSubmerged(unit) || unit.waterPose != null || (unit.hoverPose != null && unit.transport != null)
        val projectedLegs = if (hideAquaticLegs) {
            emptyList()
        } else {
            val out = ArrayList<MechLegFrame>(pose.legs.size)
            for (i in 0 until pose.legs.size) {
                val leg = pose.legs[i]
                val ax = projection.x(leg.anchor.x)
                val ay = projection.y(leg.anchor.y - unit.height)
                val fx = projection.x(leg.foot.x)
                val fy = projection.y(leg.foot.y - unit.height - leg.height)
                require(ax.isFinite() && ay.isFinite() && fx.isFinite() && fy.isFinite()) {
                    "Non-finite projected mech geometry"
                }
                val dx = (fx - ax).toDouble()
                val dy = (fy - ay).toDouble()
                val shaft = appearance?.let { unitAppearance ->
                    val nativeSize = unitAppearance.nativeLegSize
                        ?: unitAppearance.logicalImages?.leg?.takeIf { it.height > it.width }
                        ?: return@let null
                    val sx = leg.anchor.x - leg.foot.x
                    val sy = leg.anchor.y - leg.foot.y
                    val squared = sx * sx + sy * sy
                    require(squared.isFinite()) { "Non-finite native shaft separation" }
                    val size = unitAppearance.logicalImages?.leg ?: nativeSize
                    val halfHeight = size.height / 2f
                    val threshold = (halfHeight - 2f) * (halfHeight - 2f)
                    val half = if (squared < threshold) Math.round(sqrt(squared.toInt().toDouble())).toInt() else halfHeight.toInt()
                    MechShaftFrame(
                        (halfHeight - half).toInt(),
                        half * 2,
                        finiteFloat((size.width / 2 * 2.0) * unitAppearance.imageScale * projection.scale),
                        finiteFloat(half * 2.0 * unitAppearance.imageScale * projection.scale),
                        fx,
                        fy,
                        finiteFloat(Math.toDegrees(atan2(-sy, sx)) - 90.0),
                        size.height,
                    )
                }
                out.add(
                    MechLegFrame(
                        leg.index,
                        ax,
                        ay,
                        fx,
                        fy,
                        finiteFloat(hypot(dx, dy)),
                        finiteFloat(Math.toDegrees(atan2(dy, dx))),
                        finiteFloat(-leg.heading),
                        shaft,
                    ),
                )
            }
            Collections.unmodifiableList(out)
        }
        return MechUnitFrame(
            unit.unitId,
            finiteFloat(-(mainBodyWeapon?.turretHeading ?: pose.forwardHeading)),
            projectedLegs,
            bodyX,
            bodyY,
            !hideAquaticLegs && (unit.height > 0.0 || shadowOffset != null),
            projection.x(unit.position.x + (shadowOffset?.x ?: 0.0)),
            projection.y(unit.position.y + (shadowOffset?.y ?: 0.0)),
        )
    }

    /** O(U + E) defense beam projection using a prebuilt unit lookup map (replaces O(E*U) linear scan). */
    internal fun projectDefenseBeams(
        observation: PlayerObservation,
        resources: SandboxRenderResources,
        unitsById: Map<String, UnitObservation> = indexUnitsById(observation),
    ): List<DefenseBeam> {
        val events = observation.projectileEvents
        if (events.isEmpty()) return emptyList()
        val result = ArrayList<DefenseBeam>(4)
        for (i in 0 until events.size) {
            val event = events[i]
            if (event.kind != "deflected") continue
            val interceptorId = event.interceptorUnitId ?: continue
            val tower = unitsById[interceptorId] ?: continue
            val appearance = resources.units[tower.typeId] ?: continue
            val muzzle = appearance.pointDefense?.muzzle(tower.position, tower.heading)
                ?: appearance.defenseMuzzleOffset?.let { Position(tower.position.x + it.x, tower.position.y + it.y) }
                ?: continue
            result.add(DefenseBeam(muzzle, event.position))
        }
        return result
    }

    /** O(U + W) nano construction/repair beam projection using O(1) unit & weapon indices (replaces O(U*(U+W))). */
    internal fun projectNanoBeams(
        observation: PlayerObservation,
        resources: SandboxRenderResources,
        unitsById: Map<String, UnitObservation> = indexUnitsById(observation),
        weaponsByUnitId: Map<String, List<VisibleUnitWeapon>> = indexWeaponsByUnitId(observation),
    ): List<DefenseBeam> {
        val units = observation.units
        if (units.isEmpty()) return emptyList()
        val result = ArrayList<DefenseBeam>(4)
        for (i in 0 until units.size) {
            val worker = units[i]
            if (!worker.alive || worker.carriedBy != null || worker.constructionProgress < 1f) continue
            val name = resources.units[worker.typeId]?.nanoWeaponName ?: continue
            val targetId = worker.constructionTargetId ?: continue
            val target = unitsById[targetId] ?: continue
            if (!target.alive || target.carriedBy != null) continue
            val unitWeapons = weaponsByUnitId[worker.unitId] ?: continue
            var matched: VisibleUnitWeapon? = null
            var matchCount = 0
            for (wi in 0 until unitWeapons.size) {
                val w = unitWeapons[wi]
                if (w.weaponName == name) {
                    matched = w
                    matchCount++
                }
            }
            if (matchCount != 1 || matched == null) continue
            result.add(
                DefenseBeam(
                    Position(matched.muzzle.x, matched.muzzle.y - worker.height),
                    Position(target.position.x, target.position.y - target.height),
                ),
            )
        }
        return result
    }

    fun indexUnitsById(observation: PlayerObservation): Map<String, UnitObservation> {
        val units = observation.units
        val map = HashMap<String, UnitObservation>((units.size * 4) / 3 + 2)
        for (i in 0 until units.size) {
            val u = units[i]
            map[u.unitId] = u
        }
        return map
    }

    fun indexWeaponsByUnitId(observation: PlayerObservation): Map<String, List<VisibleUnitWeapon>> {
        val weapons = observation.weapons
        if (weapons.isEmpty()) return emptyMap()
        val grouped = HashMap<String, ArrayList<VisibleUnitWeapon>>((weapons.size * 4) / 3 + 2)
        for (i in 0 until weapons.size) {
            val w = weapons[i]
            grouped.getOrPut(w.unitId) { ArrayList(2) }.add(w)
        }
        return grouped
    }

    /** Full single-pass scene projection partitioned by draw layer for 3-subpass batched rendering. */
    fun projectScene(
        observation: PlayerObservation,
        resources: SandboxRenderResources,
        projection: MapProjection,
        selectedIds: Set<String> = emptySet(),
    ): ProjectedScene = projectSceneInternal(
        observation = observation,
        unitsById = indexUnitsById(observation),
        weaponsByUnitId = indexWeaponsByUnitId(observation),
        resources = resources,
        projection = projection,
        selectedIds = selectedIds,
        cullContext = null,
    )

    internal fun projectScene(
        context: BattlefieldFrameContext,
        resources: SandboxRenderResources,
        projection: MapProjection,
        selectedIds: Set<String> = emptySet(),
        cullOffscreen: Boolean = true,
    ): ProjectedScene = projectSceneInternal(
        observation = context.observation,
        unitsById = context.unitsById,
        weaponsByUnitId = context.weaponsByUnitId,
        resources = resources,
        projection = projection,
        selectedIds = selectedIds,
        cullContext = if (cullOffscreen) context else null,
    )

    private fun projectSceneInternal(
        observation: PlayerObservation,
        unitsById: Map<String, UnitObservation>,
        weaponsByUnitId: Map<String, List<VisibleUnitWeapon>>,
        resources: SandboxRenderResources,
        projection: MapProjection,
        selectedIds: Set<String>,
        cullContext: BattlefieldFrameContext?,
    ): ProjectedScene {
        val units = observation.units
        val layerBuckets = Array(LAYER_COUNT) { ArrayList<ProjectedUnit>() }
        val allProjected = ArrayList<ProjectedUnit>(units.size)

        for (i in 0 until units.size) {
            val unit = units[i]
            val definition = resources.units.getValue(unit.typeId)
            if (unit.attachment?.visible == false || !definition.isDrawn(unit)) continue
            if (cullContext != null) {
                val anchorUnit = unit.attachment?.let { unitsById[it.parentUnitId] } ?: unit
                val anchorDef = if (anchorUnit === unit) definition else resources.units.getValue(anchorUnit.typeId)
                if (!cullContext.isUnitInViewport(anchorUnit, anchorDef)) continue
            }
            val unitWeapons = weaponsByUnitId[unit.unitId].orEmpty()
            var mainBodyWeapon: VisibleUnitWeapon? = null
            var amphBodyWeapon: VisibleUnitWeapon? = null
            if (unitWeapons.isNotEmpty() && (unit.mechPose != null || unit.amphibiousJet != null)) {
                for (wi in 0 until unitWeapons.size) {
                    val w = unitWeapons[wi]
                    if (w.weaponName == "mainBody") mainBodyWeapon = w
                    if (w.weaponName == "body") amphBodyWeapon = w
                }
            }
            val flight = projectFlightUnit(unit, projection)
            val water = projectWaterUnit(unit, projection)
            val hover = projectHoverUnit(unit, projection, useUnitHeading = definition.hoverBodyUsesUnitHeading)
            val mech = projectMechUnit(unit, projection, definition, mainBodyWeapon)
            if (unit.alive && unit.flightPose != null && flight == null) continue
            if (unit.waterPose != null && water == null) continue
            if (unit.hoverPose != null && hover == null) continue

            val submerged = isSubmerged(unit)
            val wreckFadeAlpha = if (!unit.alive) {
                com.rustedwarfare.reforge.core.sim.BattlefieldWreckRules.fadeAlpha(unit.diedAtStep, observation.stepIndex)
            } else 1f
            val unitAlpha = (if (unit.alive && unit.constructionProgress < 1f) 0.45f else 1f) *
                (if (submerged) 0.62f else 1f) *
                wreckFadeAlpha
            val tintR = if (submerged) 0.36f else 1f
            val tintG = if (submerged) 0.62f else 1f
            val tintB = if (submerged) 0.92f else 1f

            val jetHeading = if (unit.amphibiousJet != null) {
                amphBodyWeapon?.turretHeading ?: unit.heading
            } else null

            val heightAdjustedCenter = if (unit.amphibiousJet != null || unit.attachment != null) {
                displayedBodyPosition(unit)
            } else null

            val bodySlot = if (!unit.alive && definition.deadImagePath != null) UnitImageSlot.DEAD else UnitImageSlot.BODY
            val imageHeading = jetHeading?.let { definition.amphibiousImageHeading(bodySlot, it) } ?: unit.heading
            val rawBodyX = flight?.bodyX ?: mech?.bodyX ?: water?.bodyX ?: hover?.bodyX
                ?: projection.x(heightAdjustedCenter?.x ?: unit.position.x)
            val rawBodyY = flight?.bodyY ?: mech?.bodyY ?: water?.bodyY ?: hover?.bodyY
                ?: projection.y(heightAdjustedCenter?.y ?: unit.position.y)
            val bodyRotation = flight?.bodyRotation ?: mech?.rotation ?: water?.bodyRotation ?: hover?.rotation
                ?: -imageHeading.toFloat()
            val bodyX: Float
            val bodyY: Float
            if (definition.imageOffsetY != 0.0) {
                val worldOffset = definition.imageOffsetY * definition.imageScale
                val rad = Math.toRadians(-bodyRotation.toDouble())
                bodyX = rawBodyX + (sin(rad) * worldOffset * projection.scale).toFloat()
                bodyY = rawBodyY + (cos(rad) * worldOffset * projection.scale).toFloat()
            } else {
                bodyX = rawBodyX
                bodyY = rawBodyY
            }

            val shadows = if (!submerged && definition.shadowImagePath != null) {
                val list = ArrayList<ProjectedShadow>(2)
                if (flight?.drawShadow == true) {
                    list.add(ProjectedShadow(projection.x(unit.position.x), projection.y(unit.position.y), -unit.heading.toFloat()))
                }
                if (hover?.drawShadow == true) {
                    list.add(ProjectedShadow(hover.shadowX, hover.shadowY, hover.rotation))
                }
                if (unit.amphibiousJet != null && unit.alive && unit.height > 0.0) {
                    list.add(
                        ProjectedShadow(
                            projection.x(unit.position.x),
                            projection.y(unit.position.y),
                            -definition.amphibiousImageHeading(UnitImageSlot.SHADOW, requireNotNull(jetHeading)).toFloat(),
                        ),
                    )
                }
                if (mech?.drawShadow == true) {
                    list.add(ProjectedShadow(mech.shadowX, mech.shadowY, mech.rotation))
                }
                if (list.isEmpty() && definition.visuals?.autoShadow == true && unit.alive) {
                    val offset = (projection.scale * 3).toFloat()
                    list.add(ProjectedShadow(bodyX + offset, bodyY - offset, bodyRotation))
                }
                list
            } else emptyList()

            val slotOverlay = if (unit.alive && unit.unitId in selectedIds && definition.slotOverlayImagePath != null) {
                val center = displayedBodyPosition(unit)
                ProjectedSprite(projection.x(center.x), projection.y(center.y), -unit.heading.toFloat())
            } else null

            val wingsAndDoors = projectWingsAndDoors(unit, definition, unitWeapons, projection)
            val hoverArms = projectHoverArms(unit, definition, projection)
            val rotor = if (flight != null && definition.rotorImagePath != null) {
                ProjectedSprite(flight.rotorX, flight.rotorY, flight.rotorRotation)
            } else null
            val turrets = projectTurrets(unit, definition, unitWeapons, projection)
            val chargeEffects = projectChargeEffects(unit, definition, unitWeapons, resources, projection)
            val shield = projectShield(unit, definition, projection)

            val drawLayer = drawLayerFor(unit, unitsById)
            val projected = ProjectedUnit(
                unit = unit,
                definition = definition,
                drawLayer = drawLayer,
                isAttachment = unit.attachment != null,
                ownerRgb = resources.playerColorRgb(unit.ownerPlayerId),
                submerged = submerged,
                unitAlpha = unitAlpha,
                tintR = tintR,
                tintG = tintG,
                tintB = tintB,
                bodyX = bodyX,
                bodyY = bodyY,
                bodyRotation = bodyRotation,
                shadows = shadows,
                mechLegs = mech?.legs.orEmpty(),
                hasBack = unit.alive && definition.backImagePath != null,
                backX = projection.x(unit.position.x),
                backY = projection.y(unit.position.y),
                backRotation = -unit.heading.toFloat(),
                slotOverlay = slotOverlay,
                wingsAndDoors = wingsAndDoors,
                hoverArms = hoverArms,
                rotor = rotor,
                turrets = turrets,
                chargeEffects = chargeEffects,
                shield = shield,
            )
            layerBuckets[drawLayer].add(projected)
            allProjected.add(projected)
        }

        return ProjectedScene(
            unitsByLayer = layerBuckets.asList(),
            allUnits = allProjected,
            unitsById = unitsById,
            weaponsByUnitId = weaponsByUnitId,
        )
    }

    private fun projectWingsAndDoors(
        unit: UnitObservation,
        definition: UnitAppearance,
        unitWeapons: List<VisibleUnitWeapon>,
        projection: MapProjection,
    ): List<ProjectedPart> {
        if (!unit.alive) return emptyList()
        val hasAmph = unit.amphibiousJet != null
        val hasDoors = unit.nuclearDoors != null
        if (!hasAmph && !hasDoors) return emptyList()
        val result = ArrayList<ProjectedPart>(2)
        if (hasAmph) {
            var bodyPose: VisibleUnitWeapon? = null
            var leftPose: VisibleUnitWeapon? = null
            var rightPose: VisibleUnitWeapon? = null
            for (i in 0 until unitWeapons.size) {
                val w = unitWeapons[i]
                when (w.weaponName) {
                    "body" -> bodyPose = w
                    "left" -> leftPose = w
                    "right" -> rightPose = w
                }
            }
            val heading = requireNotNull(bodyPose) { "Amphibious body requires an authorized pose" }.turretHeading
            val lp = requireNotNull(leftPose).pivot
            val rp = requireNotNull(rightPose).pivot
            result.add(
                ProjectedPart(
                    UnitImageSlot.LEFT_WING,
                    projection.x(lp.x),
                    projection.y(lp.y - unit.height),
                    -definition.amphibiousImageHeading(UnitImageSlot.LEFT_WING, heading).toFloat(),
                ),
            )
            result.add(
                ProjectedPart(
                    UnitImageSlot.RIGHT_WING,
                    projection.x(rp.x),
                    projection.y(rp.y - unit.height),
                    -definition.amphibiousImageHeading(UnitImageSlot.RIGHT_WING, heading).toFloat(),
                ),
            )
        }
        if (hasDoors) {
            val amount = unit.nuclearDoors!!
            val forward = Math.toRadians(unit.heading)
            val side = Math.toRadians(unit.heading + 90.0)
            val sinF = sin(forward)
            val cosF = cos(forward)
            val sinS = sin(side)
            val cosS = cos(side)
            val off1x: Double
            val off1y: Double
            val off2x: Double
            val off2y: Double
            if (definition.nuclearSiloKind == NuclearSiloKind.INTERCEPTOR) {
                off1x = 1.0 + 5f * amount; off1y = 12.0
                off2x = -2.0 - 5f * amount; off2y = 11.0
            } else {
                off1x = 3.0 + 10f * amount; off1y = -1.0 - 8f * amount
                off2x = -5.0 - 9f * amount; off2y = 9.0 + 5f * amount
            }
            val rot = -unit.heading.toFloat()
            result.add(
                ProjectedPart(
                    UnitImageSlot.ARM1,
                    projection.x(unit.position.x + sinF * off1y + sinS * off1x),
                    projection.y(unit.position.y - cosF * off1y - cosS * off1x),
                    rot,
                ),
            )
            result.add(
                ProjectedPart(
                    UnitImageSlot.ARM2,
                    projection.x(unit.position.x + sinF * off2y + sinS * off2x),
                    projection.y(unit.position.y - cosF * off2y - cosS * off2x),
                    rot,
                ),
            )
        }
        return result
    }

    private fun projectHoverArms(
        unit: UnitObservation,
        definition: UnitAppearance,
        projection: MapProjection,
    ): List<ProjectedPart> {
        if (!unit.alive || unit.nuclearDoors != null || unit.amphibiousJet != null) return emptyList()
        val arms = definition.arms
        if (arms.isNotEmpty()) {
            val center = displayedBodyPosition(unit)
            val forwardAngle = Math.toRadians(unit.heading)
            val sideAngle = Math.toRadians(unit.heading + 90.0)
            val sinF = sin(forwardAngle)
            val cosF = cos(forwardAngle)
            val sinS = sin(sideAngle)
            val cosS = cos(sideAngle)
            val result = ArrayList<ProjectedPart>(arms.size)
            for (i in 0 until arms.size) {
                val arm = arms[i]
                if (arm.hidden) continue
                val worldX = center.x + sinF * arm.y + sinS * arm.x
                val worldY = center.y - cosF * arm.y - cosS * arm.x
                result.add(
                    ProjectedPart(
                        arm.slot,
                        projection.x(worldX),
                        projection.y(worldY),
                        -(unit.heading + arm.drawDirOffset).toFloat(),
                    ),
                )
            }
            return result
        }
        if (definition.arm1ImagePath == null && definition.arm2ImagePath == null) return emptyList()
        val center = displayedBodyPosition(unit)
        val sideAngle = Math.toRadians(unit.heading + 90.0)
        val sinS = sin(sideAngle)
        val cosS = cos(sideAngle)
        val lateral = definition.displayRadius * 0.48
        val rot = -unit.heading.toFloat()
        val result = ArrayList<ProjectedPart>(2)
        if (definition.arm1ImagePath != null) {
            result.add(
                ProjectedPart(
                    UnitImageSlot.ARM1,
                    projection.x(center.x - sinS * lateral),
                    projection.y(center.y + cosS * lateral),
                    rot,
                ),
            )
        }
        if (definition.arm2ImagePath != null) {
            result.add(
                ProjectedPart(
                    UnitImageSlot.ARM2,
                    projection.x(center.x + sinS * lateral),
                    projection.y(center.y - cosS * lateral),
                    rot,
                ),
            )
        }
        return result
    }

    private fun projectTurrets(
        unit: UnitObservation,
        definition: UnitAppearance,
        unitWeapons: List<VisibleUnitWeapon>,
        projection: MapProjection,
    ): List<ProjectedTurret> {
        if (!unit.alive) return emptyList()
        if (unitWeapons.isNotEmpty()) {
            val byName = HashMap<String, VisibleUnitWeapon>(unitWeapons.size * 2 + 2)
            for (i in 0 until unitWeapons.size) {
                val w = unitWeapons[i]
                check(w.unitId == unit.unitId) { "Visible weapon poses must match the prepared unit catalog" }
                byName[w.weaponName] = w
            }
            check(byName.size == unitWeapons.size && byName.keys == definition.weaponImages.keys) {
                "Visible weapon poses must match the prepared unit catalog"
            }
            val verticalShift = displayedVerticalShift(unit, includeEnergy = true)
            val result = ArrayList<ProjectedTurret>(definition.weaponImages.size)
            for ((name, image) in definition.weaponImages) {
                if (image.invisible) continue
                val path = image.imagePath ?: continue
                val pose = byName.getValue(name)
                val forward = Math.toRadians(pose.turretHeading)
                val side = Math.toRadians(pose.turretHeading + 90.0)
                val px = pose.pivot.x + sin(forward) * image.offsetY + sin(side) * image.offsetX
                val py = pose.pivot.y - cos(forward) * image.offsetY - cos(side) * image.offsetX - verticalShift - image.height
                result.add(
                    ProjectedTurret(
                        weaponName = name,
                        imagePath = path,
                        imageScale = image.imageScale,
                        x = projection.x(px),
                        y = projection.y(py),
                        rotation = -pose.turretHeading.toFloat(),
                        logicalSize = image.logicalSize ?: definition.logicalImages?.turret?.takeIf { path == definition.turretImagePath },
                    ),
                )
            }
            return result
        }
        check(definition.weaponImages.size <= 1) { "A multi-weapon unit requires authorized weapon poses" }
        val turretPath = definition.turretImagePath ?: return emptyList()
        val pos = definition.turretPosition(unit)
        return listOf(
            ProjectedTurret(
                weaponName = null,
                imagePath = turretPath,
                imageScale = definition.turretImageScale,
                x = projection.x(pos.x),
                y = projection.y(pos.y),
                rotation = -unit.turretHeading.toFloat(),
                logicalSize = definition.logicalImages?.turret,
            ),
        )
    }

    private fun projectChargeEffects(
        unit: UnitObservation,
        definition: UnitAppearance,
        unitWeapons: List<VisibleUnitWeapon>,
        resources: SandboxRenderResources,
        projection: MapProjection,
    ): List<ProjectedChargeEffect> {
        if (!unit.alive || unitWeapons.isEmpty()) return emptyList()
        var result: ArrayList<ProjectedChargeEffect>? = null
        val verticalShift = displayedVerticalShift(unit, includeEnergy = true)
        for (i in 0 until unitWeapons.size) {
            val weaponState = unitWeapons[i]
            val warmup = weaponState.warmup ?: continue
            if (warmup <= 0.0) continue
            val weaponApp = definition.weaponImages[weaponState.weaponName] ?: continue
            if (weaponApp.maxWarmup <= 0.0) continue
            val path = SpecialVisualEffects.resolveEffectPath(weaponApp.chargeEffectImagePath, resources.sharedEffects)
                ?: continue
            val frac = (warmup / weaponApp.maxWarmup).coerceIn(0.0, 1.0).toFloat()
            val list = result ?: ArrayList<ProjectedChargeEffect>(2).also { result = it }
            list.add(
                ProjectedChargeEffect(
                    weaponName = weaponState.weaponName,
                    effectPath = path,
                    x = projection.x(weaponState.muzzle.x),
                    y = projection.y(weaponState.muzzle.y - verticalShift - weaponApp.height - weaponApp.barrelHeight),
                    rotation = -weaponState.turretHeading.toFloat(),
                    imageScale = weaponApp.imageScale,
                    glowScale = 0.35f + 0.65f * frac,
                    alpha = (0.35f + 0.65f * frac).coerceIn(0f, 1f),
                ),
            )
        }
        return result ?: emptyList()
    }

    private fun projectShield(
        unit: UnitObservation,
        definition: UnitAppearance,
        projection: MapProjection,
    ): ProjectedShield? {
        if (definition.shieldImagePath == null) return null
        val opacity = ShieldPresentation.opacity(unit) ?: return null
        val center = displayedBodyPosition(unit)
        return ProjectedShield(
            x = projection.x(center.x),
            y = projection.y(center.y),
            rotation = -unit.heading.toFloat(),
            opacity = opacity,
            directional = definition.directionalShield,
        )
    }

    private fun finiteFloat(value: Double): Float = value.toFloat().also { require(it.isFinite()) }
}
