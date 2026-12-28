package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

/**
 * Movement, building, production/builder, attachment, upgrade/action, mech, arm, and maintenance readers extracted
 * from [CoreUnitContentReader].
 */
internal object CoreUnitMotionAndBuildingReader {
    data class ParsedMovement(
        val movementType: MovementType,
        val movement: MovementProfile,
        val amphibiousJet: AmphibiousJetProfile?,
        val afterburn: AfterburnProfile?,
        val afterburnTrailImage: Path?,
        val wantsSubmersible: Boolean,
        val groundHeight: GroundHeightProfile?,
    )

    data class ParsedProductionAndBuilder(
        val constructIds: List<String>,
        val production: ProductionProfile?,
        val builder: BuilderProfile?,
    )

    data class ParsedArms(
        val arms: List<ArmAttachment>,
        val arm1Image: Path?,
        val arm2Image: Path?,
    )

    data class ParsedMaintenance(
        val maintenance: MaintenanceProfile?,
        val authoredMaintenance: AuthoredMaintenance?,
    )

    fun readMovement(
        reader: CoreUnitSectionReader,
        isAttachmentModule: Boolean,
        isNautilusTransport: Boolean,
    ): ParsedMovement {
        val sections = reader.sections
        val movSec = sections["movement"]
        val moveTypeName = movSec?.get("movementType") ?: if (isAttachmentModule) "OVER_CLIFF_WATER" else "NONE"
        val movementType = MovementType.entries.singleOrNull {
            it.name.equals(moveTypeName, ignoreCase = reader.native) ||
                reader.native && it == MovementType.NONE && moveTypeName.equals("BUILDING", true)
        }
            ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "movement", "movementType", moveTypeName, "Unknown movementType")
        val reversePct = if (movSec?.containsKey("reverseSpeedPercentage") == true) {
            reader.number("movement", "reverseSpeedPercentage").also {
                if (it !in 0.0..1.0) reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "movement", "reverseSpeedPercentage", it.toString(), "Expected reverseSpeedPercentage in [0.0, 1.0]")
            }
        } else 0.0
        val canTurnInPlace = reader.optionalBoolean("movement", "canTurnInPlace", true)
        val linearThrottle = if (movSec?.containsKey("linearThrottle") == true) {
            reader.optionalBoolean("movement", "linearThrottle", false)
        } else null
        val hardCoreScale = MovementCollisionContent.readHardCoreScale(reader.path, reader.loaded)
        val strictExteriorWall = MovementCollisionContent.readStrictExteriorWall(reader.path, reader.loaded)
        val hardCoreShape = MovementCollisionContent.readHardCoreShape(reader.path, reader.loaded)
        val wingLeftImage = reader.resolveImage("graphics", "image_wing_left", optional = true)
        val wingRightImage = reader.resolveImage("graphics", "image_wing_right", optional = true)
        if ((wingLeftImage == null) != (wingRightImage == null)) {
            reader.invalid(
                ContentErrorCode.MISSING_REQUIRED_FIELD,
                "graphics",
                if (wingLeftImage == null) "image_wing_left" else "image_wing_right",
                reason = "Amphibious wings require both image_wing_left and image_wing_right",
            )
        }
        val amphibiousJet = if (wingLeftImage != null && wingRightImage != null) {
            AmphibiousJetProfile(wingLeftImage, wingRightImage)
        } else null
        val afterburn = sections["afterburn"]?.let { abSec ->
            val normal = abSec["normalForm"]?.takeIf { it.isNotBlank() }
                ?: reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "afterburn", "normalForm", reason = "Required afterburn normalForm")
            val boosted = abSec["boostedForm"]?.takeIf { it.isNotBlank() }
                ?: reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "afterburn", "boostedForm", reason = "Required afterburn boostedForm")
            AfterburnProfile(normal, boosted)
        }
        val afterburnTrailImage = reader.resolveImage("graphics", "afterburn_trail_image", optional = true)

        val independent = reader.optionalBoolean("movement", "moveIgnoringBody", false)
        val speed = reader.number("movement", "moveSpeed", 0.0,
            signed = reader.native && movementType == MovementType.AIR && independent)
        val moveSpeed = kotlin.math.abs(speed)
        if (speed < 0.0) reader.visualFallback("movement","moveSpeed","Signed independent flight uses reverse thrust")
        val landWhenStationary = when (val rawLand = movSec?.get("landOnGround")) {
            null, "false" -> false
            "true", "onlyIdle" -> true
            else -> reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "movement", "landOnGround", rawLand, "Expected boolean or onlyIdle")
        }
        val slowDeathFall = reader.optionalBoolean("movement", "slowDeathFall", false)
        val flightProfile = if (movementType == MovementType.AIR && amphibiousJet == null) {
            FlightProfile(
                targetHeight = reader.number("movement", "targetHeight", 30.0,signed = reader.native),
                heightDrift = reader.number("movement", "targetHeightDrift", 0.0),
                heightChangeRate = reader.number("movement", "heightChangeRate", -1.0, signed = true),
                startingHeightOffset = reader.number("movement", "startingHeightOffset", 0.0, signed = reader.native),
                landWhenStationary = landWhenStationary,
                slowDeathFall = slowDeathFall,
            )
        } else null
        val declaredTargetHeight = movSec?.get("targetHeight")?.let { reader.number("movement", "targetHeight", signed = true) }
        val explicitCanDive = if (movSec?.containsKey("canDive") == true) reader.optionalBoolean("movement", "canDive", false) else null
        val wantsSubmersible = !isNautilusTransport && movementType != MovementType.AIR && movementType != MovementType.NONE &&
            movementType != MovementType.HOVER && (
            explicitCanDive ?: (
                movSec?.containsKey("submergedHeight") == true ||
                    (movementType == MovementType.WATER && declaredTargetHeight != null && declaredTargetHeight < -1.0)
                )
            )
        val submersibleProfile = if (wantsSubmersible) {
            SubmersibleMotionProfile(
                surfaceHeight = reader.number("movement", "surfaceHeight", 1.0, signed = true),
                submergedHeight = movSec?.get("submergedHeight")?.let { reader.number("movement", "submergedHeight", signed = true) }
                    ?: declaredTargetHeight?.takeIf { it < -1.0 }
                    ?: -8.0,
                fastVerticalRate = reader.number("movement", "fastVerticalRate", 0.08, positive = true),
                fineVerticalRate = reader.number("movement", "fineVerticalRate", 0.02, positive = true),
                verticalAcceleration = reader.number("movement", "verticalAcceleration", 0.003, positive = true),
                submergedSpeed = reader.number("movement", "submergedSpeed", moveSpeed),
                submergedTurnSpeed = movSec?.get("submergedTurnSpeed")?.let { reader.number("movement", "submergedTurnSpeed", positive = true) },
                divingChangesRoute = reader.optionalBoolean("movement", "divingChangesRoute", false),
                diveRequiresOverWater = reader.optionalBoolean("movement", "diveRequiresOverWater", false),
            )
        } else null
        val hoverProfile = if (movementType == MovementType.HOVER && !isNautilusTransport) {
            val hTarget = if (movSec?.containsKey("hoverHeight") == true) reader.number("movement", "hoverHeight", 4.0)
            else reader.number("movement", "targetHeight", 4.0,signed = reader.native)
            val hDrift = if (movSec?.containsKey("hoverDrift") == true) reader.number("movement", "hoverDrift", 1.5)
            else reader.number("movement", "targetHeightDrift", 1.5)
            HoverProfile(
                targetHeight = hTarget,
                heightDrift = hDrift,
                phaseSpeed = reader.number("movement", "hoverStep", 3.0),
                heightChangeRate = reader.number("movement", "hoverPeriod", 0.1),
            )
        } else null
        val turn = reader.number("movement", "maxTurnSpeed", 0.0, signed = reader.native && moveSpeed == 0.0)
        if (turn < 0.0) reader.visualFallback("movement","maxTurnSpeed","Negative stationary turn limit locks the body")
        val maxTurnSpeed = maxOf(0.0,turn)
        val waterLandSpeed = if (movSec?.containsKey("waterMoveSpeed") == true || movSec?.containsKey("waterTurnSpeed") == true) {
            WaterLandSpeedProfile(
                waterMoveSpeed = reader.number("movement", "waterMoveSpeed", moveSpeed, positive = true),
                landMoveSpeed = moveSpeed,
                waterTurnSpeed = reader.number("movement", "waterTurnSpeed", maxTurnSpeed, positive = true),
                landTurnSpeed = maxTurnSpeed,
            )
        } else null
        val shortReverseDistance = movSec?.get("shortReverseDistance")?.let {
            reader.number("movement", "shortReverseDistance", positive = true)
        }
        val movement = MovementProfile(
            type = movementType,
            moveSpeed = moveSpeed,
            moveAccelerationSpeed = reader.number("movement", "moveAccelerationSpeed", 0.0),
            moveDecelerationSpeed = reader.number("movement", "moveDecelerationSpeed", 0.0),
            maxTurnSpeed = maxTurnSpeed,
            turnAcceleration = reader.number("movement", "turnAcceleration", 0.0),
            slidingMode = reader.optionalBoolean("movement", "moveSlidingMode", false) || speed < 0.0,
            reverseThrust = speed < 0.0,
            ignoringBody = reader.optionalBoolean("movement", "moveIgnoringBody", false),
            reverseSpeedPercentage = reversePct,
            slidingDirection = if (reader.native && movSec?.get("moveSlidingDir") == "-1") -1 else reader.integer("movement", "moveSlidingDir", 0).takeIf { movSec?.containsKey("moveSlidingDir") == true } ?: -1,
            flight = flightProfile,
            hover = hoverProfile,
            waterLandSpeed = waterLandSpeed,
            submersible = submersibleProfile,
            shortReverseDistance = shortReverseDistance,
            canTurnInPlace = canTurnInPlace,
            linearThrottle = linearThrottle,
            hardCoreScale = hardCoreScale,
            strictExteriorWall = strictExteriorWall,
            hardCoreShape = hardCoreShape,
        )
        val groundHeight = if (!isNautilusTransport && movementType != MovementType.AIR && movementType != MovementType.HOVER &&
            !wantsSubmersible && movSec?.containsKey("targetHeight") == true
        ) {
            GroundHeightProfile(reader.number("movement", "targetHeight", 0.0, signed = true).toFloat())
        } else null
        return ParsedMovement(movementType, movement, amphibiousJet, afterburn, afterburnTrailImage, wantsSubmersible, groundHeight)
    }

    private fun inheritedCenter(reader: CoreUnitSectionReader, footprint: BuildingFootprint): FootprintAnchor? {
        if (!reader.native) return null
        val row = reader.sections["core"] ?: return null
        val name = row["name"] ?: return null
        if (row["overrideAndReplace"]?.split(',')?.none { it.trim() == name } != false) return null
        val session = ContentPackReadSession.current() ?: return null
        val original = session.enabledCore[name]?.building ?: return null
        if (original.footprint != footprint || original.anchor != FootprintAnchor(10f,10f)) return null
        session.noteTranslation("core","overrideAndReplace","Retained the centered core footprint anchor for this replacement")
        return original.anchor
    }

    fun readBuilding(reader: CoreUnitSectionReader, isBuilding: Boolean): BuildingProfile? {
        if (!isBuilding) return null
        val sections = reader.sections
        fun footprint(k: String, fallback: BuildingFootprint): BuildingFootprint {
            val raw = sections["core"]?.get(k) ?: return fallback
            val parts = raw.split(',').map { it.trim().toIntOrNull() }
            if (parts.size != 4 || parts.any { it == null }) {
                reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", k, raw, "Expected 4 footprint integers")
            }
            val (l, t, r, b) = parts.map { checkNotNull(it) }
            return BuildingFootprint(l, t, r, b)
        }
        val fp = footprint("footprint", BuildingFootprint(0, 0, 0, 0)).let {
            if (reader.native && (it.left > it.right || it.top > it.bottom)) {
                reader.visualFallback("core","footprint","Empty footprint reserves the anchor tile")
                BuildingFootprint(0,0,0,0)
            } else it
        }
        val placementFp = footprint("constructionFootprint", fp).let {
            if (reader.native && (it.left > it.right || it.top > it.bottom)) {
                reader.visualFallback("core","constructionFootprint","Empty placement rectangle uses physical footprint")
                fp
            } else it
        }
        val ax = sections["core"]?.get("buildingToFootprintOffsetX")?.toFloatOrNull()
        val ay = sections["core"]?.get("buildingToFootprintOffsetY")?.toFloatOrNull()
        val anchor = if (ax != null || ay != null) FootprintAnchor(ax ?: 0f, ay ?: 0f) else inheritedCenter(reader,fp)
        val foundation = sections["core"]?.get("foundationMovementType")?.trim()?.takeIf { it.isNotEmpty() }?.let { rawFoundation ->
            MovementType.entries.singleOrNull { it.name == rawFoundation }
                ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "foundationMovementType", rawFoundation, "Unknown foundationMovementType")
        }
        return BuildingProfile(
            footprint = fp,
            backImagePath = reader.resolveImage("graphics", "image_back", optional = true),
            anchor = anchor,
            placementFootprint = placementFp,
            requiresResourcePool = reader.optionalBoolean("core", "placeOnlyOnResPool", false),
            foundationMovementType = foundation,
        )
    }

    fun readProductionAndBuilder(
        reader: CoreUnitSectionReader,
        isBuilding: Boolean,
        movementType: MovementType,
        weaponSections: List<String>,
        combat: CombatProfile?,
        options: Map<String, BuildOption> = emptyMap(),
    ): ParsedProductionAndBuilder {
        val sections = reader.sections
        val core = sections["core"].orEmpty()
        val reach = core["nanoRange"]?.let { reader.number("core","nanoRange",positive = !reader.native) }
        val declared = reader.optionalBoolean("core", "isBuilder", false)
        val nano = reach != null && reach > 0
        val repair = reader.native && listOf("canRepairBuildings","canRepairUnits","canReclaimResources","autoRepair")
            .any { reader.optionalBoolean("core",it,false) }
        val commands = if (reader.native) nativeCommands else emptySet()
        val factory = isBuilding && (reader.native || !declared && !nano)
        val buildings = ContentPackReadSession.current()?.buildingTypes.orEmpty()
        val extraProduction = options.values.filter {
            factory && !it.nano && it.id !in commands && it.id !in buildings
        }.map { it.id }
        val extraConstruction = options.keys - extraProduction.toSet() - commands
        val producedIds = sections["core"]?.get("productionUnits")
            ?.split(',')
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() }
            .orEmpty() + extraProduction
        val constructIds = (sections["core"]?.get("constructionTypes") ?: sections["canBuild_chassis"]?.get("constructionTypes"))
            ?.split(',')
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() }
            .orEmpty() + extraConstruction
        val production = if (producedIds.isNotEmpty()) {
            val defaultExit = if (isBuilding) {
                if (movementType == MovementType.WATER) FactoryExitProfile.NATIVE_SEA else FactoryExitProfile.NATIVE_LAND
            } else FactoryExitProfile.AUTHORED_MOBILE
            val explicitExit = sections["core"]?.get("exitProfile")?.let { rawExit ->
                FactoryExitProfile.entries.singleOrNull { it.name == rawExit }
                    ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "exitProfile", rawExit, "Unknown factory exitProfile")
            }
            ProductionProfile(
                unitTypeIds = producedIds,
                exitProfile = explicitExit ?: defaultExit,
                speedMultiplier = reader.number("core", "nanoFactorySpeed", 1.0, positive = true).toFloat(),
                rallyEnabled = reader.optionalBoolean("core", "rally", isBuilding),
            )
        } else null
        val nanoConstructIds = sections["core"]?.get("nanoConstructionTypes")
            ?.split(',')
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty() + options.values.filter { it.nano }.map { it.id } +
            extraConstruction.filter { reader.native && it !in buildings } +
            if ("constructionTypes" in sections["canBuild_chassis"].orEmpty() &&
                reader.optionalBoolean("canBuild_chassis", "forceNano", false)) constructIds else emptyList()
        for (nanoId in nanoConstructIds) {
            if (nanoId !in constructIds) {
                reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", "nanoConstructionTypes", nanoId, "Forced nano target must also appear in constructionTypes")
            }
        }
        val mainNanoTurret = sections["core"]?.get("mainNanoTurret")?.trim()?.takeIf { it.isNotEmpty() }
            ?: weaponSections.firstOrNull { reader.optionalBoolean(it, "isMainNanoTurret", false) }?.removePrefix("turret_")
        if (mainNanoTurret != null && mainNanoTurret !in combat?.namedWeapons?.byName.orEmpty()) {
            reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", "mainNanoTurret", mainNanoTurret, "Unknown mainNanoTurret weapon '$mainNanoTurret'")
        }
        val isBuilder = declared || nano || repair || constructIds.isNotEmpty() || options.keys.any { it in commands && it != "setRally" }
        val builder = if (isBuilder) {
            BuilderProfile(
                buildingTypeIds = constructIds,
                range = (reach ?: 85.0).toFloat(),
                preparation = reader.number("core", "builderPreparation", 30.0).toFloat(),
                decay = reader.number("core", "builderDecay", 1.3).toFloat(),
                repairRate = reader.number("core", "nanoRepairSpeed", 0.2).toFloat(),
                buildSpeedMultiplier = reader.number("core", "nanoBuildSpeed", 1.0, positive = !reader.native).toFloat(),
                mainNanoTurret = mainNanoTurret,
                nanoConstructionTypes = nanoConstructIds,
                independentNanoTurnSpeed = sections["core"]?.get("nanoTurnSpeed")?.let { reader.number("core", "nanoTurnSpeed", positive = true).toFloat() },
                buildingRangeBonus = reader.number("core", "buildingRangeBonus", 0.0).toFloat(),
            )
        } else null
        return ParsedProductionAndBuilder(constructIds, production, builder)
    }

    fun readAttachmentLayout(reader: CoreUnitSectionReader): AttachmentLayout? {
        val sections = reader.sections
        val attachmentSections = sections.keys.filter { it.startsWith("attachment_") }
        if (attachmentSections.isEmpty()) return null
        val generic = ContentPackReadSession.current()?.nativeMod == true ||
            "image_slotUi" !in sections["graphics"].orEmpty() || attachmentSections.any { sec ->
                sections.getValue(sec).keys.any { it in setOf("keepAliveWhenParentDies", "canBeAttackedAndDamaged",
                    "rotateWithParent", "resetRotationWhenNotAttacking", "prioritizeParentsMainTarget",
                    "addTransportedUnits", "isDrawLayerOnBottom") }
            }
        if (generic && attachmentSections.size > 256)
            reader.invalid(ContentErrorCode.BAD_REFERENCE,attachmentSections[256],"slotNumber",reason="Too many slots")
        val slots = attachmentSections.mapIndexed { index, sec ->
            val rawNum = if (sections[sec]?.containsKey("slotNumber") == true) {
                reader.integer(sec, "slotNumber", positive = true)
            } else if (generic) index + 1 else {
                sec.removePrefix("attachment_slot").removePrefix("attachment_").toIntOrNull()
                    ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "slotNumber", sec, "Expected numeric attachment slot identifier")
            }
            if (rawNum <= 0) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "slotNumber", rawNum.toString(), "Expected positive slot number")
            val requested = if (generic) ModCombatReader.policy(reader, sec) else null
            val initial = sections.getValue(sec)["onCreateSpawnUnitOf"]?.takeUnless { reader.native && it.isBlank() }
            val spawn = if (reader.native && generic && initial != null && !initial.equals("NONE",true)) {
                try { ModActionContentReader.mount(initial,reader.symbols,true) }
                catch (bad: IllegalArgumentException) {
                    reader.invalid(ContentErrorCode.BAD_REFERENCE,sec,"onCreateSpawnUnitOf",initial,bad.message ?: "Invalid initial attachment")
                }
            } else null
            val policy = if (requested?.transported == true && initial != null) {
                if (!reader.native) reader.invalid(ContentErrorCode.IDENTITY_CONFLICT,sec,"onCreateSpawnUnitOf",reason="Cargo slot already occupied")
                if (initial.equals("NONE",true)) requested else requested.copy(transported=false,fillVacancy=true)
            } else requested
            val initialTypeId = when {
                policy?.transported == true -> "cargo"
                spawn != null -> spawn.type
                reader.native && initial == null -> "NONE"
                else -> reader.required(sec, "onCreateSpawnUnitOf")
            }
            if (!ContentPatterns.unitId(initialTypeId,reader.native)) {
                reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "onCreateSpawnUnitOf", initialTypeId, "Expected a valid attachment unit ID")
            }
            AttachmentSlotDefinition(
                number = rawNum,
                x = reader.number(sec, "x", 0.0, signed = true),
                y = reader.number(sec, "y", 0.0, signed = true),
                idleHeading = reader.number(sec, "idleDir", 0.0, signed = true),
                initialTypeId = initialTypeId, policy = if (spawn == null) policy else
                    policy?.copy(hostile=spawn.hostile, grants=spawn.resources),
            )
        }.sortedBy { it.number }
        val slotNumbers = slots.map { it.number }.toSet()
        if (slotNumbers.size != slots.size) {
            reader.invalid(ContentErrorCode.IDENTITY_CONFLICT, attachmentSections.first(), "slotNumber", reason = "Duplicate attachment slot number")
        }
        val offsetActions = linkedMapOf<String, AttachmentOffsetAction>()
        for (sec in sections.keys) {
            if (!sec.startsWith("action_")) continue
            val mapSec = sections.getValue(sec)
            if (!mapSec.containsKey("attachmentSlot")) continue
            val slotNum = reader.integer(sec, "attachmentSlot", positive = true)
            if (slotNum !in slotNumbers) {
                reader.invalid(ContentErrorCode.BAD_REFERENCE, sec, "attachmentSlot", slotNum.toString(), "Unknown attachment slot $slotNum")
            }
            offsetActions[sec.removePrefix("action_")] = AttachmentOffsetAction(
                slot = slotNum,
                x = reader.number(sec, "attachmentX", signed = true),
                y = reader.number(sec, "attachmentY", signed = true),
            )
        }
        val slotUiImage = if (generic) reader.resolveImage("graphics", "image") ?: reader.resolveImage("core", "image", false)!!
            else reader.resolveImage("graphics", "image_slotUi")
            ?: reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "graphics", "image_slotUi", reason = "Attachment layout requires graphics.image_slotUi")
        return AttachmentLayout(slots, slotUiImage, offsetActions)
    }

    fun readAttachmentModule(
        reader: CoreUnitSectionReader,
        isAttachmentModule: Boolean,
        hasAttachmentInstallActions: Boolean,
        weaponSections: List<String>,
    ): AttachmentModuleProfile? {
        if (!isAttachmentModule) return null
        val sections = reader.sections
        val isEmptySlot = reader.optionalBoolean(
            "core",
            "attachmentEmptySlot",
            hasAttachmentInstallActions && !sections.containsKey("action_cancel") && !sections.containsKey("action_reclaim"),
        )
        if (isEmptySlot) {
            val installs = sections.entries.mapNotNull { (sec, vals) ->
                if (!sec.startsWith("action_") || vals["setBuilt"] != "0") return@mapNotNull null
                val target = vals["convertTo"]?.takeIf { it.isNotBlank() }
                    ?: reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, sec, "convertTo", reason = "Attachment install action requires convertTo")
                if (!ContentPatterns.unitId(target)) {
                    reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "convertTo", target, "Expected a valid attachment target ID")
                }
                val cost = vals["price"]?.toLongOrNull()?.takeIf { it >= 0L }
                    ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "price", vals["price"], "Expected nonnegative install price")
                AttachmentInstall(sec.removePrefix("action_"), target, cost)
            }
            return AttachmentModuleProfile(empty = true, installs = installs)
        }
        val selfBuildRate = if (reader.native && reader.sections["core"]?.get("selfBuildRate")?.endsWith('s') == true)
            reader.parseBuildRate("core","selfBuildRate") else reader.number("core", "selfBuildRate", 0.0).toFloat()
        val cancel = sections["action_cancel"]?.let { vals ->
            val target = reader.required("action_cancel", "convertTo")
            if (!ContentPatterns.unitId(target)) {
                reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "action_cancel", "convertTo", target, "Expected a valid cancel target ID")
            }
            val refund = vals["refundCredits"]?.toLongOrNull()?.takeIf { it >= 0L }
                ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "action_cancel", "refundCredits", vals["refundCredits"], "Expected nonnegative refundCredits")
            val ticks = reader.parseTimeTicks("action_cancel", "addAllActionCooldownsTime", 120.0).toFloat()
            AttachmentRemoval(target, refund, ticks)
        }
        val reclaim = sections["action_reclaim"]?.let { vals ->
            val target = reader.required("action_reclaim", "convertTo")
            if (!ContentPatterns.unitId(target)) {
                reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "action_reclaim", "convertTo", target, "Expected a valid reclaim target ID")
            }
            val refund = vals["refundCredits"]?.toLongOrNull()?.takeIf { it >= 0L }
                ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "action_reclaim", "refundCredits", vals["refundCredits"], "Expected nonnegative refundCredits")
            val ticks = reader.parseTimeTicks("action_reclaim", "buildSpeed", 180.0).toFloat()
            AttachmentRemoval(target, refund, ticks)
        }
        val moduleUpgrades = sections.entries.mapNotNull { (sec, vals) ->
            if (!sec.startsWith("action_") || sec == "action_cancel" || sec == "action_reclaim") return@mapNotNull null
            if (vals["setBuilt"] == "0") return@mapNotNull null
            val target = vals["convertTo"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (!ContentPatterns.unitId(target)) {
                reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "convertTo", target, "Expected a valid module upgrade target ID")
            }
            val cost = vals["price"]?.toLongOrNull()?.takeIf { it >= 0L }
                ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "price", vals["price"], "Expected nonnegative upgrade price")
            val ticks = reader.parseTimeTicks(sec, "buildSpeed").toFloat()
            AttachmentUpgrade(sec.removePrefix("action_"), target, cost, ticks)
        }
        val autoAction: AttachmentAutomaticAction? = sections.entries.firstNotNullOfOrNull { (sec, vals) ->
            if (!sec.startsWith("hiddenAction_")) return@firstNotNullOfOrNull null
            val takeRes = vals["takeResources"]?.trim()
            val autoTrigger = vals["autoTrigger"]?.trim()
            when {
                takeRes != null && takeRes.startsWith("shield=-") && reader.optionalBoolean(sec, "takeResources_includeParent", false) -> {
                    val amount = takeRes.removePrefix("shield=-").toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
                        ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "takeResources", takeRes, "Expected positive parent shield restoration amount")
                    AttachmentAutomaticAction.RestoreParentShield(amount)
                }
                autoTrigger == "if self.completed" && !vals["convertTo"].isNullOrBlank() -> {
                    val target = vals.getValue("convertTo").trim()
                    if (!ContentPatterns.unitId(target)) {
                        reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "convertTo", target, "Expected a valid completion target ID")
                    }
                    AttachmentAutomaticAction.ConvertWhenBuilt(target)
                }
                else -> null
            }
        }
        val parentSpeed = sections["core"]?.get("attachmentParentSpeed")?.let {
            val speed = AttachmentSpeed(
                maximum = reader.number("core", "attachmentParentSpeed", positive = true),
                priority = reader.integer("core", "attachmentParentSpeedPriority", 1, positive = true),
                readyOnly = reader.optionalBoolean("core", "attachmentParentSpeedReadyOnly", false),
            )
            if (!speed.isValid()) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "attachmentParentSpeed", it, "Invalid attachmentParentSpeed")
            speed
        }
        val parentBlink = sections.entries.firstNotNullOfOrNull { (sec, vals) ->
            if (!sec.startsWith("action_")) return@firstNotNullOfOrNull null
            if (vals["sendMessageTo"] != "parent" || vals["sendMessageWithTags"] != "blink") return@firstNotNullOfOrNull null
            val turretName = vals["fireTurretXAtGround"]?.takeIf { it.isNotBlank() } ?: return@firstNotNullOfOrNull null
            val turretSec = "turret_$turretName"
            if (turretSec !in sections) {
                reader.invalid(ContentErrorCode.BAD_REFERENCE, sec, "fireTurretXAtGround", turretName, "Unknown blink range turret '$turretName'")
            }
            val range = reader.number(turretSec, "limitingRange", positive = true)
            val cooldown = reader.integer(sec, "addActionCooldownTime", positive = true)
            val duration = reader.integer(sec, "blinkDuration", ModularSpiderUtilityForms.BLINK_DURATION, positive = true)
            BlinkProfile(range, duration, cooldown)
        }
        val moduleInterception = if (reader.native) null else weaponSections.firstNotNullOfOrNull { w ->
            val vals = sections[w] ?: return@firstNotNullOfOrNull null
            if (!vals.containsKey("interceptProjectiles_withTags") && !vals.containsKey("interceptProjectiles_andUnderDistance")) {
                return@firstNotNullOfOrNull null
            }
            val tag = vals["interceptProjectiles_withTags"]?.trim()
            if (tag != null && tag != "nuke") {
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "interceptProjectiles_withTags", tag, "Unsupported interception tag '$tag'")
            }
            ProjectileInterceptionProfile(
                landingRange = reader.number(w, "interceptProjectiles_andTargetingGroundUnderDistance", 500.0, positive = true).toFloat(),
                trackingRange = reader.number(w, "interceptProjectiles_andUnderDistance", 1100.0, positive = true).toFloat(),
                minimumHeight = reader.number(w, "interceptProjectiles_andOverHeight", 50.0).toFloat(),
            )
        }
        return AttachmentModuleProfile(
            empty = false,
            selfBuildRate = selfBuildRate,
            cancel = cancel,
            reclaim = reclaim,
            upgrades = moduleUpgrades,
            automaticAction = autoAction,
            parentSpeed = parentSpeed,
            parentBlink = parentBlink,
            interception = moduleInterception,
        )
    }

    fun readUpgrades(
        reader: CoreUnitSectionReader,
        isBuilding: Boolean,
        constructionProfile: ConstructionProfile?,
    ): UpgradeProfile? {
        if (!isBuilding || constructionProfile == null) return null
        val sections = reader.sections
        val upgradeActions = sections.keys.filter { it.startsWith("action_") }.mapNotNull { sec ->
            val targetId = sections[sec]?.get("convertTo")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (!ContentPatterns.unitId(targetId)) {
                reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "convertTo", targetId, "Expected a valid upgrade target identity")
            }
            val key = sec.removePrefix("action_")
            val actionPrice = sections[sec]?.get("price")?.let { rawPrice ->
                rawPrice.toLongOrNull()?.takeIf { it in 0..999_999_999L }
                    ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "price", rawPrice, "Expected bounded nonnegative action price")
            } ?: 0L
            val rate = reader.parseBuildRate(sec, "buildSpeed")
            val addCreditsRaw = sections[sec]?.get("addCredits")
                ?: sections[sec]?.get("addResources")?.removePrefix("credits=")?.trim()
            val completionCredits = addCreditsRaw?.let { rawCredits ->
                rawCredits.toLongOrNull()?.takeIf { it in 0..999_999_999L }
                    ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "addCredits", rawCredits, "Expected bounded nonnegative completionCredits")
            } ?: 0L
            UpgradeActionProfile(key, targetId, actionPrice, rate, completionCredits)
        }
        return if (upgradeActions.isNotEmpty()) UpgradeProfile(upgradeActions) else null
    }

    fun readCustomActions(
        reader: CoreUnitSectionReader,
        isBuilding: Boolean,
        constructionProfile: ConstructionProfile?,
        isAttachmentModule: Boolean,
        blink: BlinkProfile?,
    ): CustomActionsProfile? {
        val sections = reader.sections
        fun parseAutoCondition(sec: String, rawCond: String): AutomaticActionCondition = when (rawCond.trim()) {
            "OVER_WATER", "if self.overWater()" -> AutomaticActionCondition.OVER_WATER
            "NOT_OVER_WATER", "if not self.overWater()" -> AutomaticActionCondition.NOT_OVER_WATER
            else -> AutomaticActionCondition.entries.singleOrNull { it.name == rawCond.trim() }
                ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "autoTrigger", rawCond, "Unknown automatic action condition")
        }

        val customActionDefs = if ((!isBuilding || constructionProfile == null) && !isAttachmentModule) {
            sections.keys.filter { it.startsWith("action_") || it.startsWith("hiddenAction_") }.mapNotNull { sec ->
                val mapSec = sections.getValue(sec)
                if (mapSec.containsKey("attachmentSlot") || mapSec["tags"] == "blink") return@mapNotNull null
                val isHidden = sec.startsWith("hiddenAction_")
                val key = if (isHidden) sec.removePrefix("hiddenAction_") else sec.removePrefix("action_")
                val actionId = mapSec["actionId"]?.takeIf { it.isNotBlank() } ?: key
                val convertTo = mapSec["convertTo"]?.takeIf { it.isNotBlank() }
                val launchTurret = mapSec["fireTurretXAtGround"]?.takeIf { it.isNotBlank() }
                val ammoCount = mapSec["addResources"]?.trim()
                    ?.takeIf { it.startsWith("ammo=") }
                    ?.removePrefix("ammo=")?.trim()?.toIntOrNull()
                if (convertTo == null && launchTurret == null && ammoCount == null) return@mapNotNull null
                val actionPrice = mapSec["price"]?.let { rawPrice ->
                    rawPrice.toLongOrNull()?.takeIf { it in 0..999_999_999L }
                        ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "price", rawPrice, "Expected bounded nonnegative action price")
                } ?: 0L
                val autoCond = mapSec["autoTrigger"]?.trim()?.let { parseAutoCondition(sec, it) }
                val rawBuildSpeed = mapSec["buildSpeed"]
                val rate = when {
                    rawBuildSpeed == null -> 1000f
                    autoCond != null && rawBuildSpeed.toDoubleOrNull() == 0.0 -> 0f
                    else -> reader.parseBuildRate(sec, "buildSpeed")
                }
                val isActiveExpr = mapSec["isActive"]?.trim()
                val requiresOverWater = reader.optionalBoolean(sec, "requiresOverWater", false) ||
                    isActiveExpr == "if self.isOverwater"
                when {
                    convertTo != null -> {
                        if (!ContentPatterns.unitId(convertTo)) {
                            reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "convertTo", convertTo, "Expected a valid conversion target identity")
                        }
                        if (actionPrice != 0L) {
                            reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "price", actionPrice.toString(), "Conversion unit action does not support nonzero price")
                        }
                        CustomActionDefinition(
                            name = key,
                            actionId = actionId,
                            targetTypeId = convertTo,
                            rate = rate,
                            energySet = mapSec["resourceAmount_setValue"]?.let { reader.number(sec, "resourceAmount_setValue").toFloat() },
                            cooldown = if (mapSec.containsKey("addActionCooldownTime")) reader.parseTimeMillis(sec, "addActionCooldownTime").toInt() else 0,
                            canPlayerCancel = reader.optionalBoolean(sec, "canPlayerCancel", autoCond == null),
                            allowMultipleInQueue = reader.optionalBoolean(sec, "allowMultipleInQueue", false),
                            automatic = autoCond,
                            visible = if (isHidden) false else reader.optionalBoolean(sec, "isVisible", autoCond == null),
                            cannotMove = reader.optionalBoolean(sec, "whenBuilding_cannotMove", reader.optionalBoolean(sec, "cannotMove", false)),
                            rotateTo = mapSec["whenBuilding_rotateTo"]?.let { reader.number(sec, "whenBuilding_rotateTo", signed = true) },
                            rotateToOrBackwards = reader.optionalBoolean(sec, "whenBuilding_rotateTo_orBackwards", false),
                            highPriority = reader.optionalBoolean(sec, "highPriorityQueue", false),
                            requiresOverWater = requiresOverWater,
                            ignoreFactorySpeed = reader.optionalBoolean(sec, "ignoreFactorySpeed", false),
                        )
                    }
                    launchTurret != null -> {
                        val turretSec = "turret_$launchTurret"
                        if (turretSec !in sections) {
                            reader.invalid(ContentErrorCode.BAD_REFERENCE, sec, "fireTurretXAtGround", launchTurret, "Unknown launch turret '$launchTurret'")
                        }
                        val range = reader.number(turretSec, "limitingRange", positive = true)
                        val passableName = mapSec["fireTurretXAtGround_onlyOverPassableTileOf"]?.trim() ?: "HOVER"
                        val passable = MovementType.entries.singleOrNull { it.name == passableName }
                            ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "fireTurretXAtGround_onlyOverPassableTileOf", passableName, "Unknown passable movement type")
                        val startProj = mapSec["fireTurretXAtGround_withProjectile"]?.takeIf { it.isNotBlank() }
                            ?: sections[turretSec]?.get("projectile")
                            ?: reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, turretSec, "projectile", reason = "Ground launch turret requires projectile")
                        val payloadUnit = reader.resolveSpawnPayloadUnit(startProj)
                            ?: reader.invalid(ContentErrorCode.BAD_REFERENCE, sec, "fireTurretXAtGround", startProj, "Ground launch projectile chain must declare spawnUnit")
                        CustomActionDefinition(
                            name = key,
                            actionId = actionId,
                            targetTypeId = null,
                            rate = rate,
                            energySet = null,
                            cooldown = if (mapSec.containsKey("addActionCooldownTime")) reader.parseTimeMillis(sec, "addActionCooldownTime").toInt() else 0,
                            canPlayerCancel = reader.optionalBoolean(sec, "canPlayerCancel", true),
                            allowMultipleInQueue = reader.optionalBoolean(sec, "allowMultipleInQueue", false),
                            visible = if (isHidden) false else reader.optionalBoolean(sec, "isVisible", true),
                            cannotMove = reader.optionalBoolean(sec, "whenBuilding_cannotMove", reader.optionalBoolean(sec, "cannotMove", false)),
                            highPriority = reader.optionalBoolean(sec, "highPriorityQueue", false),
                            groundLaunch = GroundLaunchProfile(launchTurret, actionPrice, range, passable, payloadUnit),
                        )
                    }
                    else -> {
                        if (ammoCount != 1) reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "addResources", mapSec["addResources"], "Only ammo=1 increment is currently supported")
                        val queueLimit = mapSec["ammoLimit"]?.toIntOrNull()
                            ?: isActiveExpr?.let { expr ->
                                Regex("""ammoIncludingQueued\(\s*lessThan\s*=\s*(\d+)\s*\)""").find(expr)?.groupValues?.get(1)?.toIntOrNull()
                            }
                            ?: 12
                        CustomActionDefinition(
                            name = key,
                            actionId = actionId,
                            targetTypeId = null,
                            rate = rate,
                            energySet = null,
                            canPlayerCancel = reader.optionalBoolean(sec, "canPlayerCancel", true),
                            allowMultipleInQueue = reader.optionalBoolean(sec, "allowMultipleInQueue", true),
                            ammoProduction = AmmoProductionProfile(actionPrice, queueLimit),
                        )
                    }
                }
            }
        } else emptyList()
        val allCustomActionDefs = customActionDefs + blink?.actions()?.actions.orEmpty()
        return if (allCustomActionDefs.isNotEmpty()) CustomActionsProfile(allCustomActionDefs) else null
    }

    fun readMech(reader: CoreUnitSectionReader): MechDefinition? {
        val sections = reader.sections
        val legSections = sections.keys.filter { it.startsWith("leg_") }
            .sortedBy { it.removePrefix("leg_").toIntOrNull() ?: Int.MAX_VALUE }
        if (legSections.isEmpty()) return null
        val kind = MechKind.entries.singleOrNull { it.legCount == legSections.size }
            ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, legSections.first(), "x", reason = "Unsupported leg count ${legSections.size}")
        var firstLegImage: Path? = reader.resolveImage("core", "image_leg", optional = true)
        var firstFootImage: Path? = reader.resolveImage("core", "image_foot", optional = true)
        val legs = legSections.map { sec ->
            fun sprite(key: String, first: Path?): Path {
                val image = reader.resolveImage(sec,key,optional = reader.native || first != null)
                if (image != null) return image
                if (first != null && (!reader.native || key !in sections.getValue(sec))) return first
                return checkNotNull(SharedProceduralSprites.resolve("SHARED:blank.png"))
            }
            val legImg = sprite("image_leg",firstLegImage)
            val footImg = sprite("image_foot",firstFootImage)
            if (firstLegImage == null) firstLegImage = legImg
            if (firstFootImage == null) firstFootImage = footImg
            val warmRaw = sections[sec]?.get("moveWarmUp")
            val warm = if (warmRaw != null) {
                (if (warmRaw.endsWith('s')) warmRaw.dropLast(1).toDoubleOrNull()?.times(60.0) else warmRaw.toDoubleOrNull())
                    ?.takeIf { it.isFinite() && it >= 0.0 }
                    ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "moveWarmUp", warmRaw, "Expected nonnegative moveWarmUp")
            } else 0.0
            val maxMoving = when {
                sections[sec]?.containsKey("maxLegsMoving") == true -> reader.integer(sec, "maxLegsMoving", positive = true)
                sections[sec]?.containsKey("holdDisMin_maxMovingLegs") == true -> reader.integer(sec, "holdDisMin_maxMovingLegs", positive = true)
                else -> minOf(3, kind.movingLegLimit)
            }
            MechLegDefinition(
                x = reader.number(sec, "x", signed = true),
                y = reader.number(sec, "y", signed = true),
                attachX = reader.number(sec, "attach_x", 0.0, signed = true),
                attachY = reader.number(sec, "attach_y", 0.0, signed = true),
                moveSpeed = reader.number(sec, "moveSpeed", 1.5, positive = true),
                warmUp = warm,
                rotateSpeed = reader.number(sec, "rotateSpeed", 3.0),
                heightSpeed = reader.number(sec, "heightSpeed", 0.4, positive = true),
                holdMinimum = reader.number(sec, "holdDisMin", 10.0),
                holdWithMovingNeighbour = reader.number(sec, "holdDisMax", 25.0),
                predictionMultiplier = reader.number(sec, "estimatingPositionMultiplier", 1.0),
                legImage = legImg,
                footImage = footImg,
                resetAngle = reader.number(sec, "resetAngle", 20.0, signed = true),
                liftOffset = reader.number(sec, "liftOffset", 2.0),
                targetHeight = reader.number(sec, "leg_targetHeight", 0.0, signed = true),
                hardLimit = reader.number(sec, "hardLimit", 50.0, positive = true),
                favourOppositeSideNeighbours = reader.optionalBoolean(sec, "favourOppositeSideNeighbours", true),
                maximumMovingLegs = maxMoving,
                endDirectionOffset = reader.number(sec, "endDirOffset", 0.0, signed = true),
                lockMovement = reader.optionalBoolean(sec, "lockMovement", false),
            )
        }
        val bodyTurnSpeed = reader.number("core", "mechBodyTurnSpeed", 0.0)
        val bodyTurnAccel = reader.number("core", "mechBodyTurnAcceleration", 1.0)
        val bodyResetAngle = reader.number("core", "mechBodyResetAngle", 0.0)
        val bodyMaxTurn = reader.number("core", "mechBodyMaxTurn", 180.0)
        val lockBodyRotationWithMainTurret = reader.optionalBoolean(
            "graphics",
            "lock_body_rotation_with_main_turret",
            kind == MechKind.TWO_LEGGED,
        )
        return MechDefinition(
            MechBodyDefinition(bodyTurnSpeed, bodyTurnAccel, bodyResetAngle, bodyMaxTurn, 0.0, 0.0, 0.0, 0),
            legs,
            kind,
            lockBodyRotationWithMainTurret,
        )
    }

    fun readArms(reader: CoreUnitSectionReader): ParsedArms {
        val sections = reader.sections
        val armSections = sections.keys.filter { it.startsWith("arm_") }
            .sortedBy { it.removePrefix("arm_").toIntOrNull() ?: Int.MAX_VALUE }
        val armImageCache = mutableMapOf<String, Path?>()
        fun resolveArmFields(sec: String, visited: MutableSet<String>): Pair<Map<String, String>, Path?> {
            if (!visited.add(sec)) {
                reader.invalid(ContentErrorCode.BAD_REFERENCE, sec, "copyFrom", sections[sec]?.get("copyFrom"), "Cyclic arm copyFrom reference")
            }
            val own = sections[sec]
                ?: reader.invalid(ContentErrorCode.BAD_REFERENCE, sec, "copyFrom", sec, "Unknown arm section '$sec'")
            val ownImage = if (own.containsKey("image_end")) {
                armImageCache.getOrPut(sec) { reader.resolveImage(sec, "image_end", optional = true) }
            } else null
            val copyRaw = own["copyFrom"]?.trim()?.takeIf { it.isNotEmpty() } ?: return own to ownImage
            val targetSec = if (copyRaw.startsWith("arm_")) copyRaw else "arm_$copyRaw"
            val (baseFields, baseImage) = resolveArmFields(targetSec, visited)
            return (baseFields + own) to (if (own.containsKey("image_end")) ownImage else baseImage)
        }
        val arms = armSections.map { sec ->
            val (merged, armImage) = resolveArmFields(sec, linkedSetOf())
            fun armNumber(key: String, default: Double): Double = merged[key]?.let { raw ->
                raw.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, key, raw, "Expected finite number")
            } ?: default
            fun armBoolean(key: String, default: Boolean): Boolean = when (val raw = merged[key]) {
                null -> default
                "true" -> true
                "false" -> false
                else -> reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, key, raw, "Expected boolean")
            }
            ArmAttachment(
                name = sec.removePrefix("arm_"),
                x = armNumber("x", 0.0),
                y = armNumber("y", 0.0),
                imagePath = armImage,
                drawDirOffset = armNumber("drawDirOffset", 0.0),
                spinRate = armNumber("spinRate", 0.0),
                drawUnderUnits = armBoolean("drawUnderUnits", false),
                hidden = if (reader.native && merged["hidden"]?.startsWith("if ",true) == true) {
                    ContentPackReadSession.current()?.noteTranslation(sec,"hidden","Dynamic limb opacity is unavailable")
                    false
                } else armBoolean("hidden", false),
            )
        }
        val distinctArmImages = arms.mapNotNull { it.imagePath }.distinct()
        val arm1Image = reader.resolveImage("graphics", "image_arm1", optional = true) ?: distinctArmImages.getOrNull(0)
        val arm2Image = reader.resolveImage("graphics", "image_arm2", optional = true) ?: distinctArmImages.getOrNull(1)
        return ParsedArms(arms, arm1Image, arm2Image)
    }

    fun readMaintenance(
        reader: CoreUnitSectionReader,
        isRepairBayAbility: Boolean,
        isBuilding: Boolean,
        builder: BuilderProfile?,
        constructIds: List<String>,
    ): ParsedMaintenance {
        val coreSec = reader.sections["core"]
        val explicitMaintenance = coreSec?.get("maintenanceProfile")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            MaintenanceProfile.entries.singleOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "maintenanceProfile", raw, "Unknown maintenanceProfile '$raw'")
        }
        val hasMaintenanceFlags = coreSec != null && listOf("canRepairBuildings", "canRepairUnits", "autoRepair", "canReclaimResources").any { coreSec.containsKey(it) }
        val maintenance = when {
            explicitMaintenance != null -> explicitMaintenance
            isRepairBayAbility -> MaintenanceProfile.NATIVE_REPAIR_BAY
            builder != null && (!isBuilding || reader.native && hasMaintenanceFlags) && (hasMaintenanceFlags || constructIds.isEmpty()) -> MaintenanceProfile.AUTHORED
            else -> null
        }
        val repairKeys = setOf("nanoRangeForRepair","nanoRangeForRepairIsMelee","canRepairUnitsOnlyWithTags")
        val reclaimKeys = setOf("nanoRangeForReclaim","nanoRangeForReclaimIsMelee","canReclaimUnitsOnlyWithTags","nanoReclaimSpeed")
        fun range(key: String) = coreSec?.get(key)?.takeUnless { it == "-1" }?.let { raw ->
            if (reader.native && reader.optionalBoolean("core",key+"IsMelee",false) && raw.toIntOrNull() != null)
                raw.toInt().toDouble()
            else reader.integer("core",key).toDouble()
        }
        fun tags(key: String) = coreSec?.get(key)?.lowercase()?.split(',')?.map(String::trim)?.toSet()?.also { values ->
            if ("" in values) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX,"core",key,reason="Empty maintenance tag")
        }.orEmpty()
        for (key in coreSec.orEmpty().keys) {
            if (key !in repairKeys && key !in reclaimKeys) continue
            if (maintenance == null && reader.native && builder != null && key == "nanoRangeForRepairIsMelee") {
                reader.optionalBoolean("core",key,false)
                reader.visualFallback("core",key,"Repair proximity is inactive on a construction-only unit")
                continue
            }
            if (maintenance != MaintenanceProfile.AUTHORED)
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE,"core",key,coreSec?.get(key),"Missing maintenance capability")
        }
        val authoredMaintenance = if (maintenance == MaintenanceProfile.AUTHORED) {
            AuthoredMaintenance(
                canRepairUnits = reader.optionalBoolean("core", "canRepairUnits", constructIds.isEmpty()),
                canRepairBuildings = reader.optionalBoolean("core", "canRepairBuildings", true),
                canReclaim = reader.optionalBoolean("core", "canReclaimResources", constructIds.isNotEmpty()),
                autoRepair = reader.optionalBoolean("core", "autoRepair", constructIds.isEmpty() &&
                    (!reader.native || reader.optionalBoolean("core","canRepairBuildings",true) ||
                        reader.optionalBoolean("core","canRepairUnits",true))),
                repairRange = range("nanoRangeForRepair"), reclaimRange = range("nanoRangeForReclaim"),
                nearRepair = reader.optionalBoolean("core","nanoRangeForRepairIsMelee",false),
                nearReclaim = reader.optionalBoolean("core","nanoRangeForReclaimIsMelee",false),
                reclaimRate = coreSec?.get("nanoReclaimSpeed")?.let {
                    reader.number("core","nanoReclaimSpeed").toFloat().also { rate ->
                        if (!rate.isFinite()) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX,"core","nanoReclaimSpeed",
                            reason = "Invalid reclaim speed")
                    }
                },
                repairTags = tags("canRepairUnitsOnlyWithTags"), reclaimTags = tags("canReclaimUnitsOnlyWithTags"),
            )
        } else null
        if (authoredMaintenance != null) for (key in coreSec.orEmpty().keys) {
            if (key in repairKeys && !authoredMaintenance.canRepairUnits && !authoredMaintenance.canRepairBuildings ||
                key in reclaimKeys && !authoredMaintenance.canReclaim)
                if (reader.native && key in setOf("nanoRangeForReclaimIsMelee","nanoRangeForReclaim"))
                    reader.visualFallback("core",key,"Reclaim proximity is inactive while reclaim is disabled")
                else reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE,"core",key,coreSec?.get(key),"Disabled maintenance capability")
        }
        return ParsedMaintenance(maintenance, authoredMaintenance)
    }
}
