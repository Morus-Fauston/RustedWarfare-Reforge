package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Unified declarative `v2` unit reader for `reforge:core` and general authored units across INI, JSON, and Hjson
 * (ADR-007 / ADR-017). Contains zero unit-ID whitelists, zero fixed PNG dimension locks, and full support for
 * camelCase identities, `overrideAndReplace`, `ADR-018` capsule/kinematics fields, `#1~#21` world sound events,
 * data-driven projectile appearance, and 9% `ai_*` equivalent annotations.
 */
internal object CoreUnitContentReader {
    private val coreFields = setOf(
        "name", "overrideAndReplace", "class", "displayLocaleKey",
        "displayText", "displayText_zh", "displayDescription", "displayDescription_zh",
        "price", "reclaimPrice", "maxHp", "mass", "techLevel", "buildSpeed",
        "radius", "displayRadius", "fogOfWarSightRange",
        "isBio", "isBuilding", "footprint", "constructionFootprint", "foundationMovementType",
        "buildingSelectionOffset", "buildingToFootprintOffsetX", "buildingToFootprintOffsetY",
        "placeOnlyOnResPool", "softCollisionOnAll", "transportSlotsNeeded",
        "selfRegenRate", "maxShield", "shieldRegen", "startShieldAtZero", "shieldDirectional", "directionalShield",
        "energyMax", "energyRegen", "energyRegenWhenRecharging", "energyNeedsToRechargeToFull", "dieOnZeroEnergy",
        "generation_resources", "generation_credits", "generation_delay",
        "nanoRange", "nanoRepairSpeed", "nanoBuildSpeed", "buildingRangeBonus", "nanoTurnSpeed",
        "canRepairBuildings", "canRepairUnits", "autoRepair", "canReclaimResources", "isBuilder",
        "nanoFactorySpeed", "productionUnits", "constructionTypes", "nanoConstructionTypes", "mainNanoTurret",
        "exitProfile", "initialWeaponFlagZero",
        "showRangeUIGuide", "explodeTypeOnDeath", "effectOnDeath", "hideScorchMark", "numBitsOnDeath",
        "death_sound", "death_sound_vol", "death_sound_event",
    ) + AiHintContent.allFields

    private val graphicsFields = setOf(
        "total_frames", "image", "image_wreak", "image_turret", "image_back",
        "image_back_always_use_full_image", "image_shadow", "image_shield",
        "image_rotor", "rotorSpinRate", "image_arm1", "image_arm2",
        "image_wing_left", "image_wing_right", "afterburn_trail_image",
        "imageScale", "turretImageScale", "shadowOffsetX", "shadowOffsetY",
        "animation_moving_start", "animation_moving_end", "animation_moving_speed", "dustEffect",
        "lock_body_rotation_with_main_turret", "lock_leg_rotation_with_main_turret",
    )

    private val attackFields = setOf(
        "canAttack", "canAttackFlyingUnits", "canAttackLandUnits", "canAttackUnderwaterUnits",
        "turretSize", "turretTurnSpeed", "maxAttackRange", "shootDelay",
        "turretMultiTargeting", "turretRotateWithBody", "attackMovement",
    )

    private val turretFields = setOf(
        "x", "y", "projectile", "delay", "limitingRange", "limitingMinRange",
        "canAttackLandUnits", "canAttackFlyingUnits", "canAttackUnderwaterUnits",
        "warmup", "warmupCallDownRate", "warmupNoReset", "warmupShootDelayTransfer",
        "canShoot", "canAttack", "canAttackMaxAngle", "turnSpeed", "turnSpeedAcceleration", "turnSpeedDeceleration",
        "attachedTo", "slave", "linkDelayWithTurret", "limitingAngle", "idleDir", "idleDirReversing",
        "canAttackCondition", "barrelY", "size", "barrelX", "barrelOffsetX_onOddShots",
        "recoilOffset", "recoilOutTime", "recoilReturnTime",
        "shoot_sound", "shoot_sound_vol", "shoot_sound_pitch_min", "shoot_sound_pitch_max", "shoot_sound_event",
        "shoot_flame", "shoot_light", "invisible", "image", "image_drawOffsetX", "image_drawOffsetY",
        "energyUsage", "idleSweepAngle", "idleSweepDelay", "idleSweepSpeed", "idleSweepAddRandomDelay", "idleSweepCondition", "idleSpin", "shouldResetTurret",
        "chargeEffectImage", "interceptProjectiles_withTags",
        "interceptProjectiles_andTargetingGroundUnderDistance", "interceptProjectiles_andUnderDistance",
        "interceptProjectiles_andOverHeight", "resourceUsage", "laserDefenceEnergyUse",
    )

    private val projectileFields = setOf(
        "directDamage", "life", "speed", "speedSpread", "targetSpeed", "targetSpeedAcceleration",
        "frame", "drawType", "drawSize", "color", "image",
        "ballistic", "ballistic_delaymove_height", "ballistic_height", "autoTargetingOnDeadTarget",
        "targetGround", "targetGroundSpread", "areaDamage", "areaRadius", "areaExpandTime",
        "initialUnguidedSpeedHeight", "gravity", "trueGravity",
        "instant", "instantReuseLast", "lightingEffect", "laserEffect",
        "beamImage", "beamStartImage", "beamEndImage",
        "shieldDamage", "shieldDamageMultiplier", "shieldDefection", "shieldDeflectionMultiplier", "buildingDamage", "buildingDamageMultiplier",
        "deflectionPower", "flameWeapon", "turnSpeed", "turnSpeedWhenNear",
        "spawnProjectilesOnEndOfLife", "largeHitEffect", "lightColor", "lightSize",
        "hit_sound", "hit_sound_vol", "hit_sound_event",
    )

    private val movementFields = setOf(
        "movementType", "moveSpeed", "waterMoveSpeed", "moveAccelerationSpeed", "moveDecelerationSpeed",
        "maxTurnSpeed", "waterTurnSpeed", "turnAcceleration", "moveSlidingMode", "moveIgnoringBody", "moveSlidingDir",
        "reverseSpeedPercentage", "shortReverseDistance", "canTurnInPlace", "linearThrottle",
        "targetHeight", "targetHeightDrift", "heightChangeRate", "startingHeightOffset", "slowDeathFall", "landOnGround",
        "hoverHeight", "hoverDrift", "hoverStep", "hoverPeriod",
        "canDive", "submergedHeight", "surfaceHeight", "submergedSpeed", "submergedTurnSpeed",
        "fastVerticalRate", "fineVerticalRate", "verticalAcceleration", "divingChangesRoute", "diveRequiresOverWater",
    ) + MovementCollisionContent.fields

    private val aiSectionFields = setOf(
        "buildPriority", "upgradedFrom", "maxEachBase", "maxGlobal",
        "noneInBaseExtraPriority", "noneGlobalExtraPriority",
        "recommendedInEachBasePriorityIfUnmet", "recommendedInEachBaseNum",
    ) + AiHintContent.allFields

    private val actionFields = setOf(
        "convertTo", "price", "buildSpeed", "addCredits", "addResources", "text", "description", "descriptionAddUnitStats",
        "displayType", "iconExtraImage", "iconExtraColor", "canPlayerCancel", "allowMultipleInQueue",
        "cannotMove", "highPriorityQueue", "ignoreFactorySpeed", "isVisible", "requiresOverWater", "autoTrigger",
        "whenBuilding_cannotMove", "whenBuilding_rotateTo", "whenBuilding_rotateTo_orBackwards",
        "resourceAmount", "resourceAmount_setValue", "addActionCooldownTime",
    )

    private val legFields = setOf(
        "x", "y", "attach_x", "attach_y", "moveSpeed", "moveWarmUp", "rotateSpeed", "heightSpeed",
        "holdDisMin", "holdDisMax", "estimatingPositionMultiplier", "image_leg", "image_foot",
        "resetAngle", "favourOppositeSideNeighbours", "dust_effect", "liftOffset", "hardLimit",
        "lockMovement", "maxLegsMoving", "endDirOffset", "leg_height", "leg_targetHeight",
    )

    private val armFields = setOf(
        "x", "y", "image_end", "drawDirOffset", "spinRate", "moveSpeed", "drawUnderUnits", "hidden", "copyFrom",
    )

    private val afterburnFields = setOf("normalForm", "boostedForm")

    private val fields = mapOf(
        "core" to coreFields,
        "graphics" to graphicsFields,
        "attack" to attackFields,
        "turret_1" to turretFields,
        "projectile_1" to projectileFields,
        "movement" to movementFields,
        "ai" to aiSectionFields,
        "action_1" to actionFields,
        "leg_1" to legFields,
        "arm_1" to armFields,
        "afterburn" to afterburnFields,
    )

    private val numericFields = setOf(
        "price", "reclaimPrice", "maxHp", "mass", "techLevel", "buildSpeed",
        "radius", "displayRadius", "fogOfWarSightRange", "buildingSelectionOffset",
        "buildingToFootprintOffsetX", "buildingToFootprintOffsetY", "softCollisionOnAll",
        "transportSlotsNeeded", "selfRegenRate", "maxShield", "shieldRegen",
        "energyMax", "energyRegen", "energyRegenWhenRecharging",
        "generation_credits", "generation_delay", "nanoRange", "nanoRepairSpeed", "nanoBuildSpeed", "buildingRangeBonus", "nanoTurnSpeed",
        "nanoFactorySpeed", "numBitsOnDeath", "death_sound_vol",
        "total_frames", "imageScale", "turretImageScale", "shadowOffsetX", "shadowOffsetY", "rotorSpinRate",
        "animation_moving_start", "animation_moving_end", "animation_moving_speed",
        "turretSize", "turretTurnSpeed", "maxAttackRange", "shootDelay",
        "x", "y", "delay", "limitingRange", "limitingMinRange",
        "warmup", "warmupCallDownRate", "warmupShootDelayTransfer", "canAttackMaxAngle",
        "turnSpeed", "turnSpeedAcceleration", "turnSpeedDeceleration", "limitingAngle",
        "idleDir", "idleDirReversing", "barrelY", "size", "barrelX", "barrelOffsetX_onOddShots",
        "recoilOffset", "recoilOutTime", "recoilReturnTime", "shoot_sound_vol",
        "shoot_sound_pitch_min", "shoot_sound_pitch_max", "image_drawOffsetX", "image_drawOffsetY",
        "energyUsage", "idleSweepAngle", "idleSweepDelay", "idleSweepSpeed", "idleSweepAddRandomDelay", "idleSpin",
        "whenBuilding_rotateTo",
        "interceptProjectiles_andTargetingGroundUnderDistance", "interceptProjectiles_andUnderDistance",
        "interceptProjectiles_andOverHeight", "laserDefenceEnergyUse",
        "attach_x", "attach_y", "moveWarmUp", "rotateSpeed", "heightSpeed", "holdDisMin", "holdDisMax",
        "estimatingPositionMultiplier", "resetAngle", "liftOffset", "hardLimit", "maxLegsMoving",
        "endDirOffset", "leg_height", "leg_targetHeight", "spinRate", "drawDirOffset",
        "directDamage", "life", "speed", "speedSpread", "targetSpeed", "targetSpeedAcceleration",
        "frame", "drawType", "drawSize", "ballistic_delaymove_height", "ballistic_height",
        "targetGroundSpread", "areaDamage", "areaRadius", "areaExpandTime",
        "initialUnguidedSpeedHeight", "gravity", "trueGravity",
        "shieldDamage", "shieldDamageMultiplier", "shieldDefection", "shieldDeflectionMultiplier", "buildingDamage", "buildingDamageMultiplier",
        "deflectionPower", "turnSpeedWhenNear", "lightSize", "hit_sound_vol",
        "moveSpeed", "waterMoveSpeed", "moveAccelerationSpeed", "moveDecelerationSpeed", "maxTurnSpeed", "waterTurnSpeed", "turnAcceleration",
        "moveSlidingDir", "reverseSpeedPercentage", "shortReverseDistance", "targetHeight", "targetHeightDrift", "heightChangeRate", "startingHeightOffset",
        "hoverHeight", "hoverDrift", "hoverStep", "hoverPeriod",
        "submergedHeight", "surfaceHeight", "submergedSpeed", "submergedTurnSpeed",
        "fastVerticalRate", "fineVerticalRate", "verticalAcceleration",
        "buildPriority", "maxEachBase", "maxGlobal", "noneInBaseExtraPriority", "noneGlobalExtraPriority",
        "recommendedInEachBasePriorityIfUnmet", "recommendedInEachBaseNum", "addCredits",
        "resourceAmount", "resourceAmount_setValue",
    ) + MovementCollisionContent.dimensions + AiHintContent.numericFields

    private val booleanFields = setOf(
        "dont_load", "isBio", "isBuilding", "placeOnlyOnResPool", "startShieldAtZero", "shieldDirectional", "directionalShield",
        "energyNeedsToRechargeToFull", "dieOnZeroEnergy", "canRepairBuildings", "canRepairUnits",
        "autoRepair", "canReclaimResources", "isBuilder", "initialWeaponFlagZero",
        "showRangeUIGuide", "hideScorchMark", "image_back_always_use_full_image",
        "lock_body_rotation_with_main_turret", "lock_leg_rotation_with_main_turret",
        "canAttack", "canAttackFlyingUnits", "canAttackLandUnits", "canAttackUnderwaterUnits",
        "turretMultiTargeting", "turretRotateWithBody", "warmupNoReset", "canShoot", "slave",
        "invisible", "shouldResetTurret", "ballistic", "autoTargetingOnDeadTarget", "targetGround",
        "instant", "instantReuseLast", "lightingEffect", "laserEffect", "flameWeapon", "largeHitEffect",
        "moveSlidingMode", "moveIgnoringBody", "canTurnInPlace", "linearThrottle", "slowDeathFall",
        "canDive", "divingChangesRoute", "diveRequiresOverWater",
        "favourOppositeSideNeighbours", "dust_effect", "dustEffect", "lockMovement", "drawUnderUnits", "hidden",
        "canPlayerCancel", "allowMultipleInQueue", "cannotMove", "highPriorityQueue", "ignoreFactorySpeed", "isVisible",
        "requiresOverWater", "whenBuilding_cannotMove", "whenBuilding_rotateTo_orBackwards",
    )

    private val textFields = (fields.values.flatten().toSet() - numericFields - booleanFields)

    private val schema = UnitContentSchema(
        fields = fields,
        numericFields = numericFields,
        booleanFields = booleanFields,
        textFields = textFields,
        dynamicWeapons = true,
        dynamicActions = true,
        dynamicLegs = true,
        timeFields = setOf("buildSpeed", "shootDelay", "delay"),
        timeFieldLocations = setOf("action_1" to "buildSpeed", "leg_1" to "moveWarmUp"),
        landAttackCondition = true,
        structuredAbilities = true,
        blinkAbility = true,
        transportAbility = true,
        pointDefenseAbility = true,
        navalInterceptionAbility = true,
        deathExplosionAbility = true,
        nuclearSiloAbility = true,
        repairBayAbility = true,
        allowIniCollisionShape = true,
    )

    fun readWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        UnitSourceReader(schema, preRead = validatePath).load(path) { loaded ->
            definition(path, loaded, validatePath)
        }

    private fun definition(
        path: Path,
        loaded: UnitSourceReader.EffectiveSections,
        validatePath: (Path) -> Unit,
    ): UnitDefinition {
        val sections = loaded.values
        fun invalid(code: ContentErrorCode, s: String, key: String, ref: String? = null, reason: String): Nothing {
            val origin = loaded.origins[s to key] ?: UnitSourceReader.Origin(path, s, key)
            val context = if (origin.chain.size > 1 || origin.section != s) {
                "; inheritance=${origin.chain.joinToString(" -> ")}; consumer=[$s].$key"
            } else ""
            reject(code, origin.path, origin.section, origin.field, ref, reason + context)
        }

        fun required(s: String, key: String): String = sections[s]?.get(key)?.takeIf { it.isNotBlank() }
            ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, s, key, reason = "Required unit field is absent or empty")

        fun number(s: String, key: String, default: Double? = null, positive: Boolean = false, signed: Boolean = false): Double {
            val raw = sections[s]?.get(key) ?: return default ?: required(s, key).toDouble()
            val value = raw.toDoubleOrNull()
            if (value == null || !value.isFinite() || (!signed && value < 0.0) || (positive && value <= 0.0)) {
                invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected finite number")
            }
            return value
        }

        fun integer(s: String, key: String, default: Int? = null, positive: Boolean = false): Int {
            val raw = sections[s]?.get(key) ?: return default ?: required(s, key).toInt()
            val value = raw.toIntOrNull()
            if (value == null || value < 0 || (positive && value == 0)) {
                invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected integer")
            }
            return value
        }

        fun optionalBoolean(s: String, key: String, default: Boolean): Boolean = when (val value = sections[s]?.get(key)) {
            null -> default
            "true" -> true
            "false" -> false
            else -> invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, value, "Expected boolean")
        }

        fun parseBuildRate(s: String, key: String): Float {
            val raw = required(s, key)
            val seconds = raw.endsWith('s')
            val parsed = (if (seconds) raw.dropLast(1) else raw).toDoubleOrNull()
            val rate = parsed?.let { if (seconds) 1.0 / (it * 60.0) else it }?.toFloat()
            if (rate == null || !rate.isFinite() || rate <= 0f) {
                invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected finite positive buildSpeed")
            }
            return rate
        }

        fun parseTimeTicks(s: String, key: String, default: Double? = null): Double {
            val raw = sections[s]?.get(key) ?: return default ?: required(s, key).toDouble()
            val seconds = raw.endsWith('s')
            val parsed = (if (seconds) raw.dropLast(1) else raw).toDoubleOrNull()
            val ticks = parsed?.let { if (seconds) it * 60.0 else it }
            if (ticks == null || !ticks.isFinite() || ticks <= 0.0) {
                invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected finite positive time")
            }
            return ticks
        }

        fun parseTimeMillis(s: String, key: String, default: Double? = null): Double {
            val raw = sections[s]?.get(key) ?: return default ?: required(s, key).toDouble()
            val millis = when {
                raw.endsWith("ms") -> raw.dropLast(2).toDoubleOrNull()
                raw.endsWith('s') -> raw.dropLast(1).toDoubleOrNull()?.let { it * 1000.0 }
                else -> raw.toDoubleOrNull()
            }
            if (millis == null || !millis.isFinite() || millis < 0.0) {
                invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, raw, "Expected finite nonnegative millisecond time")
            }
            return millis
        }

        fun resolveImage(s: String, key: String, optional: Boolean = false): Path? {
            val raw = sections[s]?.get(key) ?: if (optional) return null else required(s, key)
            if (raw.equals("NONE", ignoreCase = true)) {
                if (optional) return null
                invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, "Required image field cannot be NONE")
            }
            val originPath = loaded.origins[s to key]?.path ?: path
            return try {
                val resolved = resolveReference(originPath, raw, s, key)
                validatePath(resolved)
                readPngMetadata(resolved, allowIndexed = true, allowGrayAlpha = true)
                resolved
            } catch (failure: ContentReadException) {
                invalid(failure.error.code, s, key, failure.error.objectRef, failure.error.reason)
            } catch (failure: InvalidPathException) {
                invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, "Invalid image path")
            } catch (failure: IOException) {
                invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, failure.message ?: "Cannot read image")
            } catch (failure: IllegalArgumentException) {
                invalid(ContentErrorCode.BAD_REFERENCE, s, key, raw, "Invalid PNG: ${failure.message}")
            }
        }

        fun resolveSound(s: String, soundKey: String, eventKey: String, volKey: String, pitchMinKey: String? = null, pitchMaxKey: String? = null): FireSoundProfile? {
            val token = sections[s]?.get(eventKey) ?: sections[s]?.get(soundKey) ?: return null
            if (token.equals("NONE", ignoreCase = true)) return null
            if (WorldSoundEvents.isClientOnlySound(token)) {
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, s, eventKey, token, "Client-only UI/alert sound cannot be used in world simulation")
            }
            val vol = sections[s]?.get(volKey)?.let { raw ->
                raw.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f }
                    ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, s, volKey, raw, "Expected finite nonnegative sound volume")
            }
            val pMin = pitchMinKey?.let { sections[s]?.get(it) }?.let { raw ->
                raw.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
                    ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, s, pitchMinKey, raw, "Expected finite positive min pitch")
            }
            val pMax = pitchMaxKey?.let { sections[s]?.get(it) }?.let { raw ->
                raw.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
                    ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, s, pitchMaxKey, raw, "Expected finite positive max pitch")
            }
            val pitchRange = if (pMin != null || pMax != null) {
                val lo = pMin ?: pMax!!
                val hi = pMax ?: pMin!!
                if (hi < lo) invalid(ContentErrorCode.MALFORMED_SYNTAX, s, pitchMaxKey ?: pitchMinKey!!, "$hi", "pitchMax must be >= pitchMin")
                SoundPitchRange(lo, hi)
            } else null
            return WorldSoundEvents.resolve(token, vol, pitchRange)
                ?: invalid(ContentErrorCode.BAD_REFERENCE, s, eventKey, token, "Unknown world sound event '$token'")
        }

        val id = required("core", "name")
        if (!ContentPatterns.UNIT_ID_REGEX.matches(id)) {
            invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "name", id, "Expected a valid unit identity")
        }
        val overrides = sections["core"]?.get("overrideAndReplace")
            ?.split(',')
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() && !it.equals("NONE", ignoreCase = true) }
            .orEmpty()

        val radius = number("core", "radius", positive = true)
        val displayRadius = number("core", "displayRadius", radius, positive = true)
        val totalFrames = integer("graphics", "total_frames", 1, positive = true)
        val bodyImage = resolveImage("graphics", "image")
            ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "graphics", "image", reason = "Required unit image is missing")
        val imageScale = number("graphics", "imageScale", 1.0, positive = true)
        val sight = integer("core", "fogOfWarSightRange", 15)
        val maxHp = number("core", "maxHp", positive = true)
        val techLevel = integer("core", "techLevel", 1).also {
            if (it !in 1..3) invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "techLevel", it.toString(), "Expected techLevel in 1..3")
        }

        val movSec = sections["movement"]
        val moveTypeName = movSec?.get("movementType") ?: "NONE"
        val movementType = MovementType.entries.singleOrNull { it.name == moveTypeName }
            ?: invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "movement", "movementType", moveTypeName, "Unknown movementType")
        val reversePct = if (movSec?.containsKey("reverseSpeedPercentage") == true) {
            number("movement", "reverseSpeedPercentage").also {
                if (it !in 0.0..1.0) invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "movement", "reverseSpeedPercentage", it.toString(), "Expected reverseSpeedPercentage in [0.0, 1.0]")
            }
        } else 0.0
        val canTurnInPlace = optionalBoolean("movement", "canTurnInPlace", true)
        val linearThrottle = if (movSec?.containsKey("linearThrottle") == true) {
            optionalBoolean("movement", "linearThrottle", false)
        } else null
        val wingLeftImage = resolveImage("graphics", "image_wing_left", optional = true)
        val wingRightImage = resolveImage("graphics", "image_wing_right", optional = true)
        if ((wingLeftImage == null) != (wingRightImage == null)) {
            invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "graphics", if (wingLeftImage == null) "image_wing_left" else "image_wing_right",
                reason = "Amphibious wings require both image_wing_left and image_wing_right")
        }
        val amphibiousJet = if (wingLeftImage != null && wingRightImage != null) {
            AmphibiousJetProfile(wingLeftImage, wingRightImage)
        } else null
        val afterburn = sections["afterburn"]?.let { abSec ->
            val normal = abSec["normalForm"]?.takeIf { it.isNotBlank() }
                ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "afterburn", "normalForm", reason = "Required afterburn normalForm")
            val boosted = abSec["boostedForm"]?.takeIf { it.isNotBlank() }
                ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "afterburn", "boostedForm", reason = "Required afterburn boostedForm")
            AfterburnProfile(normal, boosted)
        }
        val afterburnTrailImage = resolveImage("graphics", "afterburn_trail_image", optional = true)

        val moveSpeed = number("movement", "moveSpeed", 0.0)
        val landWhenStationary = when (val rawLand = movSec?.get("landOnGround")) {
            null, "false" -> false
            "true", "onlyIdle" -> true
            else -> invalid(ContentErrorCode.MALFORMED_SYNTAX, "movement", "landOnGround", rawLand, "Expected boolean or onlyIdle")
        }
        val slowDeathFall = optionalBoolean("movement", "slowDeathFall", false)
        val flightProfile = if (movementType == MovementType.AIR && amphibiousJet == null) {
            FlightProfile(
                targetHeight = number("movement", "targetHeight", 30.0),
                heightDrift = number("movement", "targetHeightDrift", 0.0),
                heightChangeRate = number("movement", "heightChangeRate", -1.0, signed = true),
                startingHeightOffset = number("movement", "startingHeightOffset", 0.0),
                landWhenStationary = landWhenStationary,
                slowDeathFall = slowDeathFall,
            )
        } else null
        val declaredTargetHeight = movSec?.get("targetHeight")?.let { number("movement", "targetHeight", signed = true) }
        val explicitCanDive = if (movSec?.containsKey("canDive") == true) optionalBoolean("movement", "canDive", false) else null
        val wantsSubmersible = movementType != MovementType.AIR && movementType != MovementType.NONE &&
            movementType != MovementType.HOVER && (
            explicitCanDive ?: (
                movSec?.containsKey("submergedHeight") == true ||
                    (movementType == MovementType.WATER && declaredTargetHeight != null && declaredTargetHeight < -1.0)
                )
            )
        val submersibleProfile = if (wantsSubmersible) {
            SubmersibleMotionProfile(
                surfaceHeight = number("movement", "surfaceHeight", 1.0, signed = true),
                submergedHeight = movSec?.get("submergedHeight")?.let { number("movement", "submergedHeight", signed = true) }
                    ?: declaredTargetHeight?.takeIf { it < -1.0 }
                    ?: -8.0,
                fastVerticalRate = number("movement", "fastVerticalRate", 0.08, positive = true),
                fineVerticalRate = number("movement", "fineVerticalRate", 0.02, positive = true),
                verticalAcceleration = number("movement", "verticalAcceleration", 0.003, positive = true),
                submergedSpeed = number("movement", "submergedSpeed", moveSpeed),
                submergedTurnSpeed = movSec?.get("submergedTurnSpeed")?.let { number("movement", "submergedTurnSpeed", positive = true) },
                divingChangesRoute = optionalBoolean("movement", "divingChangesRoute", false),
                diveRequiresOverWater = optionalBoolean("movement", "diveRequiresOverWater", false),
            )
        } else null
        val hoverProfile = if (movementType == MovementType.HOVER) {
            val hTarget = if (movSec?.containsKey("hoverHeight") == true) number("movement", "hoverHeight", 4.0)
            else number("movement", "targetHeight", 4.0)
            val hDrift = if (movSec?.containsKey("hoverDrift") == true) number("movement", "hoverDrift", 1.5)
            else number("movement", "targetHeightDrift", 1.5)
            HoverProfile(
                targetHeight = hTarget,
                heightDrift = hDrift,
                phaseSpeed = number("movement", "hoverStep", 3.0),
                heightChangeRate = number("movement", "hoverPeriod", 0.1),
            )
        } else null
        val maxTurnSpeed = number("movement", "maxTurnSpeed", 0.0)
        val waterLandSpeed = if (movSec?.containsKey("waterMoveSpeed") == true || movSec?.containsKey("waterTurnSpeed") == true) {
            WaterLandSpeedProfile(
                waterMoveSpeed = number("movement", "waterMoveSpeed", moveSpeed, positive = true),
                landMoveSpeed = moveSpeed,
                waterTurnSpeed = number("movement", "waterTurnSpeed", maxTurnSpeed, positive = true),
                landTurnSpeed = maxTurnSpeed,
            )
        } else null
        val shortReverseDistance = movSec?.get("shortReverseDistance")?.let {
            number("movement", "shortReverseDistance", positive = true)
        }
        val movement = MovementProfile(
            type = movementType,
            moveSpeed = moveSpeed,
            moveAccelerationSpeed = number("movement", "moveAccelerationSpeed", 0.0),
            moveDecelerationSpeed = number("movement", "moveDecelerationSpeed", 0.0),
            maxTurnSpeed = maxTurnSpeed,
            turnAcceleration = number("movement", "turnAcceleration", 0.0),
            slidingMode = optionalBoolean("movement", "moveSlidingMode", false),
            ignoringBody = optionalBoolean("movement", "moveIgnoringBody", false),
            reverseSpeedPercentage = reversePct,
            slidingDirection = integer("movement", "moveSlidingDir", 0).takeIf { movSec?.containsKey("moveSlidingDir") == true } ?: -1,
            flight = flightProfile,
            hover = hoverProfile,
            waterLandSpeed = waterLandSpeed,
            submersible = submersibleProfile,
            shortReverseDistance = shortReverseDistance,
            canTurnInPlace = canTurnInPlace,
            linearThrottle = linearThrottle,
        )

        val isBuilding = optionalBoolean("core", "isBuilding", false)
        val building = if (isBuilding) {
            fun footprint(k: String, fallback: BuildingFootprint): BuildingFootprint {
                val raw = sections["core"]?.get(k) ?: return fallback
                val parts = raw.split(',').map { it.trim().toIntOrNull() }
                if (parts.size != 4 || parts.any { it == null }) {
                    invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", k, raw, "Expected 4 footprint integers")
                }
                val (l, t, r, b) = parts.map { checkNotNull(it) }
                return BuildingFootprint(l, t, r, b)
            }
            val fp = footprint("footprint", BuildingFootprint(0, 0, 0, 0))
            val placementFp = footprint("constructionFootprint", fp)
            val ax = sections["core"]?.get("buildingToFootprintOffsetX")?.toFloatOrNull()
            val ay = sections["core"]?.get("buildingToFootprintOffsetY")?.toFloatOrNull()
            val anchor = if (ax != null || ay != null) FootprintAnchor(ax ?: 0f, ay ?: 0f) else null
            val foundation = sections["core"]?.get("foundationMovementType")?.trim()?.takeIf { it.isNotEmpty() }?.let { rawFoundation ->
                MovementType.entries.singleOrNull { it.name == rawFoundation }
                    ?: invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "foundationMovementType", rawFoundation, "Unknown foundationMovementType")
            }
            BuildingProfile(
                footprint = fp,
                backImagePath = resolveImage("graphics", "image_back", optional = true),
                anchor = anchor,
                placementFootprint = placementFp,
                requiresResourcePool = optionalBoolean("core", "placeOnlyOnResPool", false),
                foundationMovementType = foundation,
            )
        } else null

        val price = sections["core"]?.get("price")?.let { raw ->
            raw.toLongOrNull()?.takeIf { it >= 0L }
                ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "price", raw, "Expected nonnegative integer price")
        }
        val buildRate = if (sections["core"]?.containsKey("buildSpeed") == true) parseBuildRate("core", "buildSpeed") else null
        val constructionProfile = if (price != null && buildRate != null && isBuilding) ConstructionProfile(price, buildRate) else null

        val rawProjectiles = sections.keys.filter { it.startsWith("projectile_") }.associateWith { section ->
            val targetGround = optionalBoolean(section, "targetGround", false)
            val isFlame = optionalBoolean(section, "flameWeapon", false)
            val areaDamage = sections[section]?.get("areaDamage")?.let { number(section, "areaDamage").toFloat() }
            val areaRadius = sections[section]?.get("areaRadius")?.let { number(section, "areaRadius", positive = true).toFloat() }
            val ground = if (targetGround && areaDamage != null && areaRadius != null) {
                GroundProjectileProfile(
                    areaDamage = areaDamage,
                    areaRadius = areaRadius,
                    spread = number(section, "targetGroundSpread", 0.0).toFloat(),
                    initialVerticalSpeed = number(section, "initialUnguidedSpeedHeight", 0.0).toFloat(),
                    gravity = number(section, "gravity", 0.0).toFloat(),
                    trueGravity = number(section, "trueGravity", 0.0).toFloat(),
                    speedSpread = number(section, "speedSpread", 0.0).toFloat(),
                    resolveAtSnapshot = isFlame,
                )
            } else null
            val splash = if (!targetGround && areaDamage != null && areaRadius != null) {
                OrdinarySplashProfile(areaDamage, areaRadius)
            } else null
            val accel = sections[section]?.get("targetSpeed")?.let {
                LinearProjectileAcceleration(
                    number(section, "targetSpeed", positive = true),
                    number(section, "targetSpeedAcceleration", 0.1, positive = true),
                )
            }
            val ballistic = if (optionalBoolean(section, "ballistic", false)) {
                CustomBallisticProfile(
                    number(section, "ballistic_delaymove_height", 0.0).toFloat(),
                    number(section, "ballistic_height", 0.0).toFloat(),
                )
            } else null
            val beam = if (listOf("beamImage", "beamStartImage", "beamEndImage").any { sections[section]?.containsKey(it) == true }) {
                BeamProfile(
                    resolveImage(section, "beamImage")
                        ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, section, "beamImage", reason = "Required beamImage is missing"),
                    resolveImage(section, "beamStartImage")
                        ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, section, "beamStartImage", reason = "Required beamStartImage is missing"),
                    resolveImage(section, "beamEndImage")
                        ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, section, "beamEndImage", reason = "Required beamEndImage is missing"),
                )
            } else null
            fun multiplier(vararg keys: String): Double {
                val chosen = keys.firstOrNull { sections[section]?.containsKey(it) == true } ?: return 1.0
                return number(section, chosen)
            }
            val shieldMul = multiplier("shieldDamageMultiplier", "shieldDamage")
            val shieldDeflMul = multiplier("shieldDefection", "shieldDeflectionMultiplier")
            val buildingMul = multiplier("buildingDamageMultiplier", "buildingDamage")
            val hitSound = resolveSound(section, "hit_sound", "hit_sound_event", "hit_sound_vol")
            val visual = ProjectileVisualDescriptor(
                key = section.removePrefix("projectile_"),
                imagePath = resolveImage(section, "image", optional = true),
                drawType = sections[section]?.get("drawType")?.toIntOrNull(),
                drawSize = sections[section]?.get("drawSize")?.toFloatOrNull(),
                color = sections[section]?.get("color"),
                frame = sections[section]?.get("frame")?.toIntOrNull(),
                largeHitEffect = optionalBoolean(section, "largeHitEffect", false),
            )
            val dpRaw = sections[section]?.get("deflectionPower")?.let {
                number(section, "deflectionPower", signed = true)
            }
            val nonDeflectable = dpRaw != null && dpRaw < 0.0
            val deflectionHealth = if (dpRaw != null && dpRaw > 0.0) dpRaw.toFloat() else 1f
            val turnRate = sections[section]?.get("turnSpeed")?.let {
                number(section, "turnSpeed").also { v ->
                    if (v > 360.0) invalid(ContentErrorCode.MALFORMED_SYNTAX, section, "turnSpeed", v.toString(), "Expected turn rate in 0..360")
                }
            }
            val nearTurnRate = sections[section]?.get("turnSpeedWhenNear")?.let {
                number(section, "turnSpeedWhenNear").also { v ->
                    if (v > 360.0) invalid(ContentErrorCode.MALFORMED_SYNTAX, section, "turnSpeedWhenNear", v.toString(), "Expected turn rate in 0..360")
                }
            }
            val steering = if (turnRate == null && nearTurnRate == null) null else ProjectileSteering(turnRate ?: -1.0, nearTurnRate)
            ProjectileProfile(
                directDamage = number(section, "directDamage", 0.0),
                life = number(section, "life", 60.0, positive = true),
                speed = number(section, "speed", 1.0),
                instant = optionalBoolean(section, "instant", false),
                nonDeflectable = nonDeflectable,
                deflectionHealth = deflectionHealth,
                ground = ground,
                acceleration = accel,
                splash = splash,
                retargetOnDeath = optionalBoolean(section, "autoTargetingOnDeadTarget", false),
                ballistic = ballistic,
                lightning = optionalBoolean(section, "lightingEffect", false),
                damageModifiers = ProjectileDamageModifiers(
                    shieldDamage = shieldMul,
                    shieldDeflection = shieldDeflMul,
                    building = buildingMul,
                ),
                beam = beam,
                flame = optionalBoolean(section, "flameWeapon", false),
                hitSound = hitSound,
                appearance = visual,
                laserEffect = optionalBoolean(section, "laserEffect", false),
                instantReuseLast = optionalBoolean(section, "instantReuseLast", false),
                steering = steering,
            )
        }
        val projectiles = rawProjectiles.mapValues { (section, profile) ->
            val next = sections[section]?.get("spawnProjectilesOnEndOfLife")
            if (profile.steering != null && !profile.supportsExpirySteering()) {
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, "turnSpeed", reason = "Projectile steering requires an ordinary direct projectile")
            }
            if (next == null || next.equals("NONE", ignoreCase = true)) profile else {
                val target = "projectile_$next"
                val resolved = rawProjectiles[target]
                if (target == section || resolved == null ||
                    sections[target]?.get("spawnProjectilesOnEndOfLife")?.let { !it.equals("NONE", ignoreCase = true) } == true ||
                    !profile.supportsExpirySteering() || !resolved.isTerminalExpiryPayload()
                ) {
                    invalid(ContentErrorCode.BAD_REFERENCE, section, "spawnProjectilesOnEndOfLife", next, "Expected a terminal payload projectile in the same unit")
                }
                profile.copy(endOfLife = resolved)
            }
        }

        val weaponSections = sections.keys.filter { it.startsWith("turret_") }
        val turretImage = resolveImage("graphics", "image_turret", optional = true)
        val deadImage = resolveImage("graphics", "image_wreak", optional = true)
        val turretScale = number("graphics", "turretImageScale", 1.0, positive = true)
        val canAttack = optionalBoolean("attack", "canAttack", weaponSections.isNotEmpty())
        val combat = if (canAttack && weaponSections.isNotEmpty()) {
            fun parseLandAttack(section: String, defaultFlag: Boolean, defaultCond: WeaponCondition?): Pair<Boolean, WeaponCondition?> {
                val raw = sections[section]?.get("canAttackLandUnits")?.trim() ?: return defaultFlag to defaultCond
                return when (raw) {
                    "true" -> true to null
                    "false" -> false to null
                    "NOT_FLYING", "if not self.flying", "not self.flying" -> true to WeaponCondition.NOT_FLYING
                    else -> invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, "canAttackLandUnits", raw, "Expected boolean or flying condition")
                }
            }
            val (attackDefaultLand, attackDefaultLandCondition) = parseLandAttack("attack", true, null)
            val attackDefaultAir = optionalBoolean("attack", "canAttackFlyingUnits", false)
            val attackDefaultSub = optionalBoolean("attack", "canAttackUnderwaterUnits", false)
            val defaultTurretSize = number("attack", "turretSize", 0.0)
            val defaultTurnSpeed = number("attack", "turretTurnSpeed", 5.0)
            val defaultRange = number("attack", "maxAttackRange", 140.0, positive = true)
            val defaultDelay = parseTimeTicks("attack", "shootDelay", 60.0)
            val mounts = weaponSections.map { w ->
                val projName = sections[w]?.get("projectile") ?: projectiles.keys.firstOrNull()?.removePrefix("projectile_")
                    ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, w, "projectile", reason = "Weapon missing projectile")
                val proj = projectiles["projectile_$projName"]
                    ?: invalid(ContentErrorCode.BAD_REFERENCE, w, "projectile", projName, "Unknown projectile '$projName'")
                val delay = when {
                    sections[w]?.containsKey("delay") == true -> parseTimeTicks(w, "delay")
                    sections[w]?.containsKey("linkDelayWithTurret") == true -> 9000.0
                    else -> defaultDelay
                }
                val condition = sections[w]?.get("canAttackCondition")?.trim()?.let { rawCond ->
                    when (rawCond) {
                        "NOT_FLYING", "if not self.flying", "not self.flying" -> WeaponCondition.NOT_FLYING
                        "OVER_WATER", "if self.overWater", "self.overWater" -> WeaponCondition.OVER_WATER
                        "SOURCE_FLAG_ZERO_CLEAR" -> WeaponCondition.SOURCE_FLAG_ZERO_CLEAR
                        "SUBMERGED", "if self.isUnderwater", "self.isUnderwater" -> WeaponCondition.SUBMERGED
                        "NOT_SUBMERGED", "if not self.isUnderwater", "not self.isUnderwater" -> WeaponCondition.NOT_SUBMERGED
                        else -> invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "canAttackCondition", rawCond, "Unsupported weapon condition")
                    }
                }
                val fireSound = resolveSound(w, "shoot_sound", "shoot_sound_event", "shoot_sound_vol", "shoot_sound_pitch_min", "shoot_sound_pitch_max")
                val interception = if (sections[w]?.containsKey("interceptProjectiles_withTags") == true ||
                    sections[w]?.containsKey("interceptProjectiles_andUnderDistance") == true) {
                    val tag = sections[w]?.get("interceptProjectiles_withTags")?.trim()
                    if (tag != null && tag != "nuke") {
                        invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "interceptProjectiles_withTags", tag, "Unsupported interception tag '$tag'")
                    }
                    ProjectileInterceptionProfile(
                        landingRange = number(w, "interceptProjectiles_andTargetingGroundUnderDistance", 500.0, positive = true).toFloat(),
                        trackingRange = number(w, "interceptProjectiles_andUnderDistance", 1100.0, positive = true).toFloat(),
                        minimumHeight = number(w, "interceptProjectiles_andOverHeight", 50.0).toFloat(),
                    )
                } else null
                val hasLaserPd = sections[w]?.containsKey("laserDefenceEnergyUse") == true
                val (weaponLandAttack, landCondition) = parseLandAttack(w, attackDefaultLand, attackDefaultLandCondition)
                NamedWeaponDefinition(
                    name = w.removePrefix("turret_"),
                    projectileName = projName,
                    projectile = proj,
                    mount = TurretMount(number(w, "x", 0.0, signed = true), number(w, "y", 0.0, signed = true)),
                    shootDelay = delay,
                    turretSize = number(w, "size", number(w, "barrelY", defaultTurretSize)),
                    turnSpeed = number(w, "turnSpeed", defaultTurnSpeed),
                    turnAcceleration = number(w, "turnSpeedAcceleration", 0.0),
                    imagePath = resolveImage(w, "image", optional = true) ?: turretImage,
                    imageScale = turretScale,
                    recoil = WeaponRecoil(
                        number(w, "recoilOffset", -2.0, signed = true),
                        number(w, "recoilOutTime", 4.0, positive = true),
                        number(w, "recoilReturnTime", 7.0, positive = true),
                    ),
                    fireSound = fireSound,
                    minimumRange = number(w, "limitingMinRange", 0.0),
                    maximumRange = sections[w]?.get("limitingRange")?.let { number(w, "limitingRange", positive = true) },
                    canAttackLandUnits = weaponLandAttack,
                    canAttackFlyingUnits = optionalBoolean(w, "canAttackFlyingUnits", attackDefaultAir),
                    canAttackUnderwaterUnits = optionalBoolean(w, "canAttackUnderwaterUnits", attackDefaultSub),
                    warmup = number(w, "warmup", 0.0),
                    warmupCallDownRate = number(w, "warmupCallDownRate", 4.0),
                    warmupNoReset = optionalBoolean(w, "warmupNoReset", false),
                    warmupShootDelayTransfer = number(w, "warmupShootDelayTransfer", 0.0),
                    canShoot = optionalBoolean(w, "canShoot", optionalBoolean(w, "canAttack", interception == null && !hasLaserPd)),
                    aimMaxAngle = number(w, "canAttackMaxAngle", 5.0),
                    attachedTo = sections[w]?.get("attachedTo"),
                    slave = optionalBoolean(w, "slave", false),
                    linkDelayWithTurret = sections[w]?.get("linkDelayWithTurret"),
                    limitingAngle = sections[w]?.get("limitingAngle")?.let { number(w, "limitingAngle", signed = true).takeIf { v -> v >= 0.0 } },
                    idleDirection = number(w, "idleDir", 0.0, signed = true),
                    barrelX = sections[w]?.get("barrelX")?.let { number(w, "barrelX", signed = true) },
                    oddShotOffset = sections[w]?.get("barrelOffsetX_onOddShots")?.let { number(w, "barrelOffsetX_onOddShots", signed = true) },
                    invisible = optionalBoolean(w, "invisible", false),
                    imageOffsetX = number(w, "image_drawOffsetX", 0.0, signed = true),
                    imageOffsetY = number(w, "image_drawOffsetY", 0.0, signed = true),
                    idleDirectionReversing = sections[w]?.get("idleDirReversing")?.let { number(w, "idleDirReversing", signed = true) },
                    energyUsage = number(w, "energyUsage", 0.0).toFloat(),
                    idleSweep = sections[w]?.get("idleSweepAngle")?.let {
                        IdleSweepProfile(
                            angle = number(w, "idleSweepAngle", 0.0),
                            delay = number(w, "idleSweepDelay", 0.0).toFloat(),
                            speedFactor = number(w, "idleSweepSpeed", 0.0).toFloat(),
                            randomDelayExclusive = integer(w, "idleSweepAddRandomDelay", 1),
                            onlyWhenStationary = sections[w]?.get("idleSweepCondition")?.trim() == "if not self.isMoving()",
                        )
                    },
                    interception = interception,
                    condition = condition,
                    landCondition = landCondition,
                    chargeEffectImagePath = resolveImage(w, "chargeEffectImage", optional = true),
                )
            }
            val mountByName = mounts.associateBy { it.name }
            for (mount in mounts) {
                val visited = mutableSetOf(mount.name)
                var next = mount.linkDelayWithTurret
                while (next != null) {
                    if (next !in mountByName) {
                        invalid(ContentErrorCode.BAD_REFERENCE, "turret_${mount.name}", "linkDelayWithTurret", next, "Unknown linked weapon '$next'")
                    }
                    if (!visited.add(next)) {
                        invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "turret_${mount.name}", "linkDelayWithTurret", mount.linkDelayWithTurret, "Cyclic linkDelayWithTurret reference")
                    }
                    next = mountByName.getValue(next).linkDelayWithTurret
                }
            }
            val primary = mounts.first()
            CombatProfile(
                maxHp = maxHp,
                attackRange = defaultRange,
                shootDelay = primary.shootDelay,
                turretSize = primary.turretSize,
                turretTurnSpeed = primary.turnSpeed,
                turretTurnAcceleration = primary.turnAcceleration,
                projectile = primary.projectile,
                turretImagePath = turretImage,
                deadImagePath = deadImage,
                turretImageScale = turretScale,
                mount = primary.mount,
                recoil = primary.recoil,
                idleSweep = primary.idleSweep,
                fireSound = primary.fireSound,
                namedWeapons = WeaponCatalog(mounts),
                multiTargeting = optionalBoolean("attack", "turretMultiTargeting", false),
                rotateWithBody = optionalBoolean("attack", "turretRotateWithBody", true),
                energyUsage = primary.energyUsage,
            )
        } else null

        val shield = ShieldContent.read(
            path,
            loaded,
            otherTypes = setOf("pointDefense", "blink", "transport", "navalInterception", "deathExplosion", "repairBay", "nuclearSilo"),
        )
        val blink = BlinkContent.read(path, loaded)
        val deathExplosion = DeathExplosionContent.read(path, loaded)
        val repairBayAbility = sections.entries.filter { (sec, vals) -> sec.startsWith("ability_") && vals["type"] == "repairBay" }
        if (repairBayAbility.size > 1) {
            invalid(ContentErrorCode.UNSUPPORTED_FEATURE, repairBayAbility.last().key, "type", "repairBay", "Expected at most one repairBay ability")
        }
        val isRepairBayAbility = repairBayAbility.singleOrNull()?.let { (sec, vals) ->
            val extra = vals.keys - setOf("type")
            if (extra.isNotEmpty()) invalid(ContentErrorCode.UNSUPPORTED_FIELD, sec, extra.first(), vals[extra.first()], "Unsupported repairBay parameter")
            true
        } ?: false
        val siloAbilities = sections.entries.filter { (sec, vals) -> sec.startsWith("ability_") && vals["type"] == "nuclearSilo" }
        if (siloAbilities.size > 1) {
            invalid(ContentErrorCode.UNSUPPORTED_FEATURE, siloAbilities.last().key, "type", "nuclearSilo", "Expected at most one nuclearSilo ability")
        }
        val nuclearSiloKind = siloAbilities.singleOrNull()?.let { (sec, vals) ->
            val extra = vals.keys - setOf("type", "ordnanceRole")
            if (extra.isNotEmpty()) invalid(ContentErrorCode.UNSUPPORTED_FIELD, sec, extra.first(), vals[extra.first()], "Unsupported nuclearSilo parameter")
            val rawRole = vals["ordnanceRole"]?.trim()
            NuclearSiloKind.entries.firstOrNull { it.name.equals(rawRole, ignoreCase = true) }
                ?: invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "ordnanceRole", rawRole, "Expected nuclearSilo ordnanceRole launcher or interceptor")
        }
        val energy = sections["core"]?.get("energyMax")?.let {
            val regen = number("core", "energyRegen", 0.0, signed = true)
            val rechargeRegen = if (sections["core"]?.containsKey("energyRegenWhenRecharging") == true) {
                number("core", "energyRegenWhenRecharging", 0.0)
            } else {
                maxOf(0.0, regen)
            }
            EnergyProfile(
                maximum = number("core", "energyMax", positive = true).toFloat(),
                regeneration = regen.toFloat(),
                rechargingRegeneration = rechargeRegen.toFloat(),
                needsFullRecharge = optionalBoolean("core", "energyNeedsToRechargeToFull", false),
                dieOnZero = optionalBoolean("core", "dieOnZeroEnergy", false),
            )
        }
        val income = sections["core"]?.get("generation_credits")?.let {
            IncomeProfile(
                period = number("core", "generation_delay", 40.0, positive = true).toFloat(),
                credits = number("core", "generation_credits", 0.0).toFloat(),
            )
        } ?: sections["core"]?.get("generation_resources")?.removePrefix("credits=")?.toFloatOrNull()?.let { credits ->
            IncomeProfile(40f, credits)
        }

        val unitCost = price ?: 0L
        val aiHints = AiHintContent.read(path, loaded, unitCost)
        val deathSound = resolveSound("core", "death_sound", "death_sound_event", "death_sound_vol")
        val producedIds = sections["core"]?.get("productionUnits")
            ?.split(',')
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val constructIds = sections["core"]?.get("constructionTypes")
            ?.split(',')
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val production = if (producedIds.isNotEmpty()) {
            val defaultExit = if (isBuilding) {
                if (movementType == MovementType.WATER) FactoryExitProfile.NATIVE_SEA else FactoryExitProfile.NATIVE_LAND
            } else FactoryExitProfile.AUTHORED_MOBILE
            val explicitExit = sections["core"]?.get("exitProfile")?.let { rawExit ->
                FactoryExitProfile.entries.singleOrNull { it.name == rawExit }
                    ?: invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "exitProfile", rawExit, "Unknown factory exitProfile")
            }
            ProductionProfile(
                unitTypeIds = producedIds,
                exitProfile = explicitExit ?: defaultExit,
                speedMultiplier = number("core", "nanoFactorySpeed", 1.0, positive = true).toFloat(),
            )
        } else null
        val nanoConstructIds = sections["core"]?.get("nanoConstructionTypes")
            ?.split(',')
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        for (nanoId in nanoConstructIds) {
            if (nanoId !in constructIds) {
                invalid(ContentErrorCode.BAD_REFERENCE, "core", "nanoConstructionTypes", nanoId, "Forced nano target must also appear in constructionTypes")
            }
        }
        val mainNanoTurret = sections["core"]?.get("mainNanoTurret")?.trim()?.takeIf { it.isNotEmpty() }
        if (mainNanoTurret != null && mainNanoTurret !in combat?.namedWeapons?.byName.orEmpty()) {
            invalid(ContentErrorCode.BAD_REFERENCE, "core", "mainNanoTurret", mainNanoTurret, "Unknown mainNanoTurret weapon '$mainNanoTurret'")
        }
        val isBuilder = optionalBoolean("core", "isBuilder", false) || sections["core"]?.containsKey("nanoRange") == true || constructIds.isNotEmpty()
        val builder = if (isBuilder) {
            BuilderProfile(
                buildingTypeIds = constructIds,
                range = number("core", "nanoRange", 85.0, positive = true).toFloat(),
                repairRate = number("core", "nanoRepairSpeed", 0.2).toFloat(),
                buildSpeedMultiplier = number("core", "nanoBuildSpeed", 1.0, positive = true).toFloat(),
                mainNanoTurret = mainNanoTurret,
                nanoConstructionTypes = nanoConstructIds,
                independentNanoTurnSpeed = sections["core"]?.get("nanoTurnSpeed")?.let { number("core", "nanoTurnSpeed", positive = true).toFloat() },
                buildingRangeBonus = number("core", "buildingRangeBonus", 0.0).toFloat(),
            )
        } else null

        val upgradeActions = if (isBuilding && constructionProfile != null) {
            sections.keys.filter { it.startsWith("action_") }.mapNotNull { sec ->
                val targetId = sections[sec]?.get("convertTo")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!ContentPatterns.UNIT_ID_REGEX.matches(targetId)) {
                    invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "convertTo", targetId, "Expected a valid upgrade target identity")
                }
                val key = sec.removePrefix("action_")
                val actionPrice = sections[sec]?.get("price")?.let { rawPrice ->
                    rawPrice.toLongOrNull()?.takeIf { it in 0..999_999_999L }
                        ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "price", rawPrice, "Expected bounded nonnegative action price")
                } ?: 0L
                val rate = parseBuildRate(sec, "buildSpeed")
                val addCreditsRaw = sections[sec]?.get("addCredits")
                    ?: sections[sec]?.get("addResources")?.removePrefix("credits=")?.trim()
                val completionCredits = addCreditsRaw?.let { rawCredits ->
                    rawCredits.toLongOrNull()?.takeIf { it in 0..999_999_999L }
                        ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "addCredits", rawCredits, "Expected bounded nonnegative completionCredits")
                } ?: 0L
                UpgradeActionProfile(key, targetId, actionPrice, rate, completionCredits)
            }
        } else emptyList()
        val upgrades = if (upgradeActions.isNotEmpty()) UpgradeProfile(upgradeActions) else null

        val customActionDefs = if (!isBuilding || constructionProfile == null) {
            sections.keys.filter { it.startsWith("action_") }.mapNotNull { sec ->
                val mapSec = sections.getValue(sec)
                val key = sec.removePrefix("action_")
                val convertTo = mapSec["convertTo"]?.takeIf { it.isNotBlank() }
                val ammoCount = mapSec["addResources"]?.trim()
                    ?.takeIf { it.startsWith("ammo=") }
                    ?.removePrefix("ammo=")?.trim()?.toIntOrNull()
                if (convertTo == null && ammoCount == null) return@mapNotNull null
                val actionPrice = mapSec["price"]?.let { rawPrice ->
                    rawPrice.toLongOrNull()?.takeIf { it in 0..999_999_999L }
                        ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "price", rawPrice, "Expected bounded nonnegative action price")
                } ?: 0L
                val rate = if (mapSec.containsKey("buildSpeed")) parseBuildRate(sec, "buildSpeed") else 1000f
                val autoCond = mapSec["autoTrigger"]?.trim()?.let { rawCond ->
                    AutomaticActionCondition.entries.singleOrNull { it.name == rawCond }
                        ?: invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "autoTrigger", rawCond, "Unknown automatic action condition")
                }
                if (convertTo != null) {
                    if (!ContentPatterns.UNIT_ID_REGEX.matches(convertTo)) {
                        invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "convertTo", convertTo, "Expected a valid conversion target identity")
                    }
                    if (actionPrice != 0L) {
                        invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "price", actionPrice.toString(), "Conversion unit action does not support nonzero price")
                    }
                    CustomActionDefinition(
                        name = key,
                        actionId = key,
                        targetTypeId = convertTo,
                        rate = rate,
                        energySet = mapSec["resourceAmount_setValue"]?.let { number(sec, "resourceAmount_setValue").toFloat() },
                        cooldown = if (mapSec.containsKey("addActionCooldownTime")) parseTimeMillis(sec, "addActionCooldownTime").toInt() else 0,
                        canPlayerCancel = optionalBoolean(sec, "canPlayerCancel", true),
                        allowMultipleInQueue = optionalBoolean(sec, "allowMultipleInQueue", false),
                        automatic = autoCond,
                        visible = optionalBoolean(sec, "isVisible", autoCond == null),
                        cannotMove = optionalBoolean(sec, "whenBuilding_cannotMove", optionalBoolean(sec, "cannotMove", false)),
                        rotateTo = mapSec["whenBuilding_rotateTo"]?.let { number(sec, "whenBuilding_rotateTo", signed = true) },
                        rotateToOrBackwards = optionalBoolean(sec, "whenBuilding_rotateTo_orBackwards", false),
                        highPriority = optionalBoolean(sec, "highPriorityQueue", false),
                        requiresOverWater = optionalBoolean(sec, "requiresOverWater", false),
                        ignoreFactorySpeed = optionalBoolean(sec, "ignoreFactorySpeed", false),
                    )
                } else {
                    if (ammoCount != 1) invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "addResources", mapSec["addResources"], "Only ammo=1 increment is currently supported")
                    CustomActionDefinition(
                        name = key,
                        actionId = key,
                        targetTypeId = null,
                        rate = rate,
                        energySet = null,
                        canPlayerCancel = optionalBoolean(sec, "canPlayerCancel", true),
                        allowMultipleInQueue = optionalBoolean(sec, "allowMultipleInQueue", true),
                        ammoProduction = AmmoProductionProfile(actionPrice, queueLimit = 12),
                    )
                }
            }
        } else emptyList()
        val allCustomActionDefs = customActionDefs + blink?.actions()?.actions.orEmpty()
        val customActions = if (allCustomActionDefs.isNotEmpty()) CustomActionsProfile(allCustomActionDefs) else null

        val turretLaserPd = weaponSections.mapNotNull { w ->
            val sec = sections[w] ?: return@mapNotNull null
            if (!sec.containsKey("laserDefenceEnergyUse")) return@mapNotNull null
            if (sec.containsKey("canAttackCondition")) {
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "canAttackCondition", sec["canAttackCondition"], "Point defense turret does not support canAttackCondition")
            }
            val pdEnergyUsage = number(w, "energyUsage", 0.0).toFloat()
            if (pdEnergyUsage > 0f && energy == null) {
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "energyUsage", sec["energyUsage"], "Point defense turret with energyUsage requires unit energy storage")
            }
            val defaultRange = sections["attack"]?.get("maxAttackRange")?.let { number("attack", "maxAttackRange", positive = true) } ?: 140.0
            PointDefenseProfile(
                range = number(w, "limitingRange", defaultRange, positive = true),
                muzzleOffsetX = number(w, "x", 0.0, signed = true),
                muzzleOffsetY = number(w, "y", 0.0, signed = true),
                recharge = 0.01f,
                cost = number(w, "laserDefenceEnergyUse", 0.05).toFloat(),
                initialEnergy = 1f,
                authored = true,
                fireSound = resolveSound(w, "shoot_sound", "shoot_sound_event", "shoot_sound_vol"),
                energyUsage = pdEnergyUsage,
            )
        }
        val abilityPointDefense = PointDefenseContent.read(path, loaded)
        if (abilityPointDefense != null && turretLaserPd.isNotEmpty()) {
            invalid(ContentErrorCode.IDENTITY_CONFLICT, weaponSections.first(), "laserDefenceEnergyUse", reason = "Declare point defense either via abilities or a laserDefenceEnergyUse turret")
        }
        if (turretLaserPd.size > 1) {
            invalid(ContentErrorCode.UNSUPPORTED_FEATURE, weaponSections.last(), "laserDefenceEnergyUse", reason = "At most one built-in point defense turret is supported")
        }
        val pointDefense = abilityPointDefense ?: turretLaserPd.singleOrNull()

        val legSections = sections.keys.filter { it.startsWith("leg_") }
            .sortedBy { it.removePrefix("leg_").toIntOrNull() ?: Int.MAX_VALUE }
        val mech = if (legSections.isNotEmpty()) {
            val kind = MechKind.entries.singleOrNull { it.legCount == legSections.size }
                ?: invalid(ContentErrorCode.UNSUPPORTED_FEATURE, legSections.first(), "x", reason = "Unsupported leg count ${legSections.size}")
            var firstLegImage: Path? = null
            var firstFootImage: Path? = null
            val legs = legSections.map { sec ->
                val legImg = resolveImage(sec, "image_leg", optional = firstLegImage != null) ?: checkNotNull(firstLegImage)
                val footImg = resolveImage(sec, "image_foot", optional = firstFootImage != null) ?: checkNotNull(firstFootImage)
                if (firstLegImage == null) firstLegImage = legImg
                if (firstFootImage == null) firstFootImage = footImg
                val warmRaw = sections[sec]?.get("moveWarmUp")
                val warm = if (warmRaw != null) {
                    (if (warmRaw.endsWith('s')) warmRaw.dropLast(1).toDoubleOrNull()?.times(60.0) else warmRaw.toDoubleOrNull())
                        ?.takeIf { it.isFinite() && it >= 0.0 }
                        ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, "moveWarmUp", warmRaw, "Expected nonnegative moveWarmUp")
                } else 0.0
                MechLegDefinition(
                    x = number(sec, "x", signed = true),
                    y = number(sec, "y", signed = true),
                    attachX = number(sec, "attach_x", 0.0, signed = true),
                    attachY = number(sec, "attach_y", 0.0, signed = true),
                    moveSpeed = number(sec, "moveSpeed", 1.5, positive = true),
                    warmUp = warm,
                    rotateSpeed = number(sec, "rotateSpeed", 3.0),
                    heightSpeed = number(sec, "heightSpeed", 0.4, positive = true),
                    holdMinimum = number(sec, "holdDisMin", 10.0),
                    holdWithMovingNeighbour = number(sec, "holdDisMax", 25.0),
                    predictionMultiplier = number(sec, "estimatingPositionMultiplier", 1.0),
                    legImage = legImg,
                    footImage = footImg,
                    resetAngle = number(sec, "resetAngle", 20.0, signed = true),
                    liftOffset = number(sec, "liftOffset", 2.0),
                    targetHeight = number(sec, "leg_targetHeight", 0.0, signed = true),
                    hardLimit = number(sec, "hardLimit", 50.0, positive = true),
                    favourOppositeSideNeighbours = optionalBoolean(sec, "favourOppositeSideNeighbours", true),
                    maximumMovingLegs = integer(sec, "maxLegsMoving", minOf(3, kind.movingLegLimit), positive = true),
                    endDirectionOffset = number(sec, "endDirOffset", 0.0, signed = true),
                    lockMovement = optionalBoolean(sec, "lockMovement", false),
                )
            }
            MechDefinition(MechBodyDefinition(0.0, 1.0, 0.0, 180.0, 0.0, 0.0, 0.0, 0), legs, kind)
        } else null

        val rotor = resolveImage("graphics", "image_rotor", optional = true)?.let {
            RotorDefinition(it, number("graphics", "rotorSpinRate", 12.0, signed = true))
        }
        val armSections = sections.keys.filter { it.startsWith("arm_") }
            .sortedBy { it.removePrefix("arm_").toIntOrNull() ?: Int.MAX_VALUE }
        val armImageCache = mutableMapOf<String, Path?>()
        fun resolveArmFields(sec: String, visited: MutableSet<String>): Pair<Map<String, String>, Path?> {
            if (!visited.add(sec)) {
                invalid(ContentErrorCode.BAD_REFERENCE, sec, "copyFrom", sections[sec]?.get("copyFrom"), "Cyclic arm copyFrom reference")
            }
            val own = sections[sec]
                ?: invalid(ContentErrorCode.BAD_REFERENCE, sec, "copyFrom", sec, "Unknown arm section '$sec'")
            val ownImage = if (own.containsKey("image_end")) {
                armImageCache.getOrPut(sec) { resolveImage(sec, "image_end", optional = true) }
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
                    ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, key, raw, "Expected finite number")
            } ?: default
            fun armBoolean(key: String, default: Boolean): Boolean = when (val raw = merged[key]) {
                null -> default
                "true" -> true
                "false" -> false
                else -> invalid(ContentErrorCode.MALFORMED_SYNTAX, sec, key, raw, "Expected boolean")
            }
            ArmAttachment(
                name = sec.removePrefix("arm_"),
                x = armNumber("x", 0.0),
                y = armNumber("y", 0.0),
                imagePath = armImage,
                drawDirOffset = armNumber("drawDirOffset", 0.0),
                spinRate = armNumber("spinRate", 0.0),
                drawUnderUnits = armBoolean("drawUnderUnits", false),
                hidden = armBoolean("hidden", false),
            )
        }
        val distinctArmImages = arms.mapNotNull { it.imagePath }.distinct()
        val arm1Image = resolveImage("graphics", "image_arm1", optional = true)
            ?: distinctArmImages.getOrNull(0)
        val arm2Image = resolveImage("graphics", "image_arm2", optional = true)
            ?: distinctArmImages.getOrNull(1)

        val coreSec = sections["core"]
        val hasMaintenanceFlags = coreSec != null && listOf("canRepairBuildings", "canRepairUnits", "autoRepair", "canReclaimResources").any { coreSec.containsKey(it) }
        val maintenance = when {
            isRepairBayAbility -> MaintenanceProfile.NATIVE_REPAIR_BAY
            builder != null && !isBuilding && (hasMaintenanceFlags || constructIds.isEmpty()) -> MaintenanceProfile.AUTHORED
            else -> null
        }
        val authoredMaintenance = if (maintenance == MaintenanceProfile.AUTHORED) {
            AuthoredMaintenance(
                canRepairUnits = optionalBoolean("core", "canRepairUnits", constructIds.isEmpty()),
                canRepairBuildings = optionalBoolean("core", "canRepairBuildings", true),
                canReclaim = optionalBoolean("core", "canReclaimResources", constructIds.isNotEmpty()),
                autoRepair = optionalBoolean("core", "autoRepair", constructIds.isEmpty()),
            )
        } else null
        val nuclearSilo = nuclearSiloKind?.let { kind ->
            val d1 = arm1Image ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "graphics", "image_arm1", reason = "Nuclear silo requires graphics.image_arm1")
            val d2 = arm2Image ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "graphics", "image_arm2", reason = "Nuclear silo requires graphics.image_arm2")
            NuclearSiloProfile(d1, d2, kind)
        }
        val buildProfile = if (price != null && buildRate != null && (!isBuilding || isRepairBayAbility || nuclearSilo != null)) {
            BuildProfile(price, buildRate)
        } else null

        val attackMovement = sections["attack"]?.get("attackMovement")?.trim()?.takeIf { it.isNotEmpty() }?.let { rawMode ->
            AttackMovementProfile.entries.singleOrNull { it.name.equals(rawMode, ignoreCase = true) }
                ?: invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "attack", "attackMovement", rawMode, "Unknown attackMovement '$rawMode'")
        }
        val transportSettings = TransportContent.read(path, loaded)
        val transport = if (transportSettings != null) TransportProfile.AUTHORED else null

        val authoredWaterCombat = movementType == MovementType.WATER && combat != null && !wantsSubmersible
        val authoredAirCombat = movementType == MovementType.AIR && combat != null && rotor == null &&
            amphibiousJet == null && afterburn == null && attackMovement != AttackMovementProfile.BOMBER

        return UnitDefinition(
            id = id,
            className = sections["core"]?.get("class") ?: "CustomUnitMetadata",
            radius = radius,
            displayRadius = displayRadius,
            totalFrames = totalFrames,
            imagePath = bodyImage,
            imageScale = imageScale,
            movement = movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = sight,
            combat = combat,
            durability = if (amphibiousJet != null) null else DurabilityProfile(maxHp, deadImage),
            building = building,
            production = production,
            build = buildProfile,
            builder = builder,
            construction = constructionProfile,
            upgrades = upgrades,
            income = income,
            deathExplosion = deathExplosion,
            nuclearSilo = nuclearSilo,
            directHitTargetKind = if (isBuilding) DirectHitTargetKind.NATIVE_BUILDING else DirectHitTargetKind.ORDINARY,
            pointDefense = pointDefense,
            authoredWaterCombat = authoredWaterCombat,
            amphibiousJet = amphibiousJet,
            mech = mech,
            rotor = rotor,
            shield = shield,
            blink = blink,
            shieldImagePath = resolveImage("graphics", "image_shield", optional = true),
            shadowImagePath = resolveImage("graphics", "image_shadow", optional = true),
            transport = transport,
            transportSettings = transportSettings,
            energy = energy,
            customActions = customActions,
            afterburnTrailImagePath = afterburnTrailImage,
            maintenance = maintenance,
            authoredMaintenance = authoredMaintenance,
            reclaimPrice = sections["core"]?.get("reclaimPrice")?.let { number("core", "reclaimPrice").toLong() },
            groundHeight = if (movementType != MovementType.AIR && movementType != MovementType.HOVER &&
                !wantsSubmersible && movSec?.containsKey("targetHeight") == true) {
                GroundHeightProfile(number("movement", "targetHeight", 0.0, signed = true).toFloat())
            } else null,
            selfRegenRate = number("core", "selfRegenRate", 0.0).toFloat(),
            techLevel = techLevel,
            transportSlots = integer("core", "transportSlotsNeeded", 1),
            movementCollision = MovementCollisionContent.readDeclared(path, loaded),
            mass = loaded.mass(path, movable = movementType != MovementType.NONE && !isBuilding),
            overrideAndReplace = overrides,
            aiHints = aiHints,
            deathSound = deathSound,
            afterburn = afterburn,
            attackMovement = attackMovement,
            authoredAirCombat = authoredAirCombat,
            displayText = sections["core"]?.get("displayText"),
            displayTextZh = sections["core"]?.get("displayText_zh"),
            displayDescription = sections["core"]?.get("displayDescription"),
            displayDescriptionZh = sections["core"]?.get("displayDescription_zh"),
            isBio = optionalBoolean("core", "isBio", false),
            showRangeUIGuide = optionalBoolean("core", "showRangeUIGuide", false),
            arm1ImagePath = arm1Image,
            arm2ImagePath = arm2Image,
            arms = arms,
        )
    }
}
