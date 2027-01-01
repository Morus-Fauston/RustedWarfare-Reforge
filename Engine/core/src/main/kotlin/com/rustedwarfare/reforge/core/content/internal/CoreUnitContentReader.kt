package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

/**
 * Unified declarative `v2` unit reader for `reforge:core` and general authored units across INI, JSON, and Hjson.
 * Contains zero unit-ID whitelists, zero fixed PNG dimension locks, and full support for camelCase identities,
 * `overrideAndReplace`, capsule/kinematics fields, world sound events, data-driven projectile appearance, and
 * `ai_*` equivalent annotations.
 */
internal object CoreUnitContentReader {
    private val coreFields = setOf("altNames", "dieOnConstruct", "isLockedIfGameModeNoNuke",
        "extraBuildRangeWhenBuildingThis", "fogOfWarSightRangeWhileNotBuilt", "autoTriggerCheckWhileNotBuilt", "onNewMapSpawn",
        "armour", "armor", "armourMinDamageToKeep", "armorMinDamageToKeep",
        "autoTriggerCooldownTime", "autoTriggerCheckRate", "autoTriggerCooldownTime_allowDangerousHighCPU",
        "generation_free", "generation_active", "updateUnitMemory", "updateUnitMemoryRate",
        "canNotBeDamaged", "disableDeathOnZeroHp", "disableAllUnitCollisions", "ignoreInUnitCapCalculation",
        "isUnrepairableUnit", "canNotBeGivenOrdersByPlayer", "canOnlyBeAttackedByUnitsWithTags",
        "createNeutral", "stayNeutral", "isBug", "explodeOnDeath", "unitsSpawnedOnDeath", "fireTurretXAtSelfOnDeath",
        "unitsSpawnedOnDeath_setToTeamOfLastAttacker", "createOnAggressiveTeam",
        "name", "overrideAndReplace", "class", "displayLocaleKey",
        "displayText", "displayText_zh", "displayDescription", "displayDescription_zh",
        "price", "reclaimPrice", "maxHp", "mass", "techLevel", "buildSpeed",
        "radius", "displayRadius", "fogOfWarSightRange",
        "isBio", "isBuilding", "footprint", "constructionFootprint", "foundationMovementType",
        "buildingSelectionOffset", "buildingToFootprintOffsetX", "buildingToFootprintOffsetY",
        "placeOnlyOnResPool", "softCollisionOnAll", "transportSlotsNeeded",
        "selfRegenRate", "maxShield", "shieldRegen", "startShieldAtZero", "shieldDirectional", "directionalShield",
        "energyMax", "energyRegen", "energyRegenWhenRecharging", "energyNeedsToRechargeToFull", "energyStartingPercentage", "dieOnZeroEnergy",
        "generation_resources", "generation_credits", "generation_delay",
        "nanoRange", "nanoRepairSpeed", "nanoBuildSpeed", "buildingRangeBonus", "nanoTurnSpeed",
        "builderPreparation", "builderDecay",
        "canRepairBuildings", "canRepairUnits", "autoRepair", "canReclaimResources", "isBuilder",
        "nanoFactorySpeed", "productionUnits", "constructionTypes", "nanoConstructionTypes", "mainNanoTurret",
        "exitProfile", "rally", "transportProfile", "maintenanceProfile", "initialWeaponFlagZero",
        "showRangeUIGuide", "explodeTypeOnDeath", "effectOnDeath", "hideScorchMark", "numBitsOnDeath",
        "death_sound", "death_sound_vol", "death_sound_event",
        "isUnselectable", "canNotBeDirectlyAttacked", "selfBuildRate",
        "isPickableStartingUnit", "startFalling", "startFallingWhenStartingUnit", "tags", "defineUnitMemory",
        "exit_x", "exit_y", "exit_dirOffset", "exit_moveAwayAmount", "exit_heightOffset",
        "maxTransportingUnits", "transportUnitsRequireMovementType", "transportUnitsCanUnloadUnits",
        "transportUnitsRequireTag", "transportUnitsKeepBuiltUnits",
        "nukeOnDeath", "nukeOnDeathRange", "nukeOnDeathDamage", "nukeOnDeathDisableWhenNoNuke",
        "image", "image_dead", "image_turret", "image_leg", "image_foot",
        "attachmentModule", "attachmentEmptySlot",
        "attachmentParentSpeed", "attachmentParentSpeedPriority", "attachmentParentSpeedReadyOnly",
        "mechBodyTurnSpeed", "mechBodyTurnAcceleration", "mechBodyResetAngle", "mechBodyMaxTurn",
        "omitDurability",
    ) + AiHintContent.allFields

    private val graphicsFields = setOf(
        "total_frames", "image", "image_wreak", "image_turret", "image_back",
        "image_back_always_use_full_image", "image_shadow", "image_shield", "image_slotUi",
        "image_rotor", "rotorSpinRate", "image_arm1", "image_arm2",
        "image_wing_left", "image_wing_right", "afterburn_trail_image",
        "imageScale", "turretImageScale", "imageOffsetY", "shadowOffsetX", "shadowOffsetY",
        "animation_moving_start", "animation_moving_end", "animation_moving_speed", "dustEffect",
        "lock_body_rotation_with_main_turret", "lock_leg_rotation_with_main_turret",
    )

    private val attackFields = setOf(
        "canAttack", "canAttackFlyingUnits", "canAttackLandUnits", "canAttackUnderwaterUnits",
        "canAttackNotTouchingWaterUnits",
        "turretSize", "turretTurnSpeed", "maxAttackRange", "shootDelay",
        "turretMultiTargeting", "turretRotateWithBody", "attackMovement", "shootDamageMultiplier",
    )

    private val turretFields = setOf(
        "x", "y", "projectile", "delay", "limitingRange", "limitingMinRange",
        "canAttackLandUnits", "canAttackFlyingUnits", "canAttackUnderwaterUnits", "canAttackNotTouchingWaterUnits",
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
        "interceptProjectiles_andOverHeight", "resourceUsage", "laserDefenceEnergyUse", "isMainNanoTurret",
    )

    private val projectileFields = setOf(
        "directDamage", "life", "speed", "speedSpread", "targetSpeed", "targetSpeedAcceleration",
        "frame", "drawType", "drawSize", "color", "image",
        "ballistic", "ballistic_delaymove_height", "ballistic_height", "autoTargetingOnDeadTarget",
        "targetGround", "targetGroundSpread", "areaDamage", "areaRadius", "areaExpandTime",
        "initialUnguidedSpeedHeight", "gravity", "trueGravity",
        "instant", "instantReuseLast", "lightingEffect", "laserEffect",
        "beamImage", "beamStartImage", "beamEndImage",
        "shieldDamage", "shieldDamageMultiplier", "shieldDefection", "shieldDefectionMultiplier", "shieldDeflectionMultiplier",
        "buildingDamage", "buildingDamageMultiplier",
        "deflectionPower", "flameWeapon", "turnSpeed", "turnSpeedWhenNear",
        "tags", "spawnProjectilesOnHit", "spawnProjectilesOnExplode", "armourIgnoreAmount", "armorIgnoreAmount",
        "spawnProjectilesOnEndOfLife", "spawnUnit", "teleportSource", "shouldRevealFog",
        "wobbleAmplitude", "wobbleFrequency",
        "trailEffect", "explodeEffect", "effectOnCreate", "largeHitEffect", "lightColor", "lightSize",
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
    ) + MovementCollisionContent.fields + MovementCollisionContent.softContactFields

    private val aiSectionFields = setOf(
        "buildPriority", "upgradedFrom", "maxEachBase", "maxGlobal",
        "noneInBaseExtraPriority", "noneGlobalExtraPriority",
        "recommendedInEachBasePriorityIfUnmet", "recommendedInEachBaseNum",
    ) + AiHintContent.allFields

    private val actionFields = setOf(
        "id", "actionId", "convertTo", "price", "buildSpeed", "addCredits", "addResources", "text", "description", "descriptionAddUnitStats",
        "displayType", "iconExtraImage", "iconExtraColor", "canPlayerCancel", "allowMultipleInQueue",
        "cannotMove", "highPriorityQueue", "ignoreFactorySpeed", "isVisible", "isActive", "isLocked", "requiresOverWater", "autoTrigger",
        "whenBuilding_cannotMove", "whenBuilding_rotateTo", "whenBuilding_rotateTo_orBackwards",
        "resourceAmount", "resourceAmount_setValue", "addActionCooldownTime", "addAllActionCooldownsTime",
        "refundCredits", "setBuilt", "ammoLimit", "tags",
        "fireTurretXAtGround", "fireTurretXAtGround_onlyOverPassableTileOf", "fireTurretXAtGround_withProjectile",
        "sendMessageTo", "sendMessageWithTags", "sendMessageWithData", "blinkDuration",
        "attachmentSlot", "attachmentX", "attachmentY",
    )

    private val hiddenActionFields = setOf(
        "actionId", "autoTrigger", "convertTo", "buildSpeed",
        "takeResources", "takeResources_includeParent", "takeResources_discardCollected",
    )

    private val attachmentFields = setOf(
        "keepAliveWhenParentDies", "canBeAttackedAndDamaged", "rotateWithParent", "resetRotationWhenNotAttacking",
        "prioritizeParentsMainTarget", "addTransportedUnits", "keepWaypointsNeedingMovement", "isDrawLayerOnBottom",
        "slotNumber", "x", "y", "idleDir", "idleDirReversing", "onCreateSpawnUnitOf",
        "lockRotation", "redirectDamageToParent", "redirectDamageToParent_shieldOnly",
    )

    private val canBuildChassisFields = setOf("constructionTypes", "forceNano")
    private val defenseEnergyFields = setOf("energyMax", "energyRegen")

    private val legFields = setOf(
        "x", "y", "attach_x", "attach_y", "moveSpeed", "moveWarmUp", "rotateSpeed", "heightSpeed",
        "holdDisMin", "holdDisMax", "estimatingPositionMultiplier", "image_leg", "image_foot",
        "resetAngle", "favourOppositeSideNeighbours", "dust_effect", "liftOffset", "hardLimit",
        "lockMovement", "maxLegsMoving", "holdDisMin_maxMovingLegs", "endDirOffset", "leg_height", "leg_targetHeight",
    )

    private val armFields = setOf(
        "x", "y", "image_end", "drawDirOffset", "spinRate", "moveSpeed", "drawUnderUnits", "hidden", "copyFrom",
    )

    private val afterburnFields = setOf("normalForm", "boostedForm")

    private val limbFields = setOf("image", "image_end", "image_leg", "image_foot", "attach_x", "attach_y",
        "drawDirOffset", "drawUnderUnits", "drawOverBody", "hidden", "total_frames", "imageScale", "alpha", "teamColors")
    private val fields = mapOf(
        "animation_1" to setOf("KeyframeTimeScale", "onActions", "pingPong", "blendIn", "blendOut", "start", "end", "speed"),
        "decal_1" to setOf("imageScaleX", "imageScaleY", "frame_width", "frame_height", "image", "imageStack", "total_frames", "layer", "order", "isVisible", "onlyWhileAlive",
            "onlyOnNonPreview", "basePositionFromLegEnd", "basePositionFromTurret", "teamColors", "xOffsetRelative",
            "yOffsetRelative", "xOffsetAbsolute", "yOffsetAbsolute", "dirOffset", "imageScale", "alpha", "frame"),
        "effect_1" to AnimationDecalEffectReader.effectsFields + setOf("image", "total_frames", "totalFrames", "life", "scaleFrom", "scaleTo", "alpha", "color",
            "fadeInTime", "fadeOut", "xOffsetRelative", "yOffsetRelative", "xSpeedRelative", "ySpeedRelative",
            "hSpeed", "dirOffset", "attachedToUnit", "drawUnderUnits", "alsoEmitEffects"),
        "core" to coreFields + setOf("borrowResourcesWhileAlive", "borrowResourcesWhileBuilt",
            "switchPriceWithStreamingCost","allowCaptureWhenNeutralByAI","startEnergyAtZero", "resourceRate", "canReclaimResourcesOnlyWithTags", "canReclaimResourcesNextSearchRange",
            "resourceReclaimMultiplier", "resourceMaxConcurrentReclaimingThis", "similarResourcesHaveTag",
            "transportUnitsHealBy", "transportUnitsKeepWaypoints", "whileNeutralTransportAnyTeam",
            "whileNeutralConvertToTransportedTeam", "convertToNeutralIfNotTransporting", "transportUnitsBlockOtherTransports","transportUnitsOnTeamChangeKeepCurrentTeam",
            "nanoRangeForReclaim","nanoRangeForRepair","nanoRangeForReclaimIsMelee",
            "nanoRangeForRepairIsMelee","nanoReclaimSpeed","canRepairUnitsOnlyWithTags","canReclaimUnitsOnlyWithTags",
            "transportUnitsEachUnitAlwaysUsesSingleSlot", "transportUnitsKillOnDeath",
            "transportUnitsAddUnloadOption", "transportUnitsBlockAirAndWaterUnits", "transportUnitsUnloadDelayBetweenEachUnit",
            "isUnselectableAsTarget"),
        "graphics" to graphicsFields + AnimationDecalEffectReader.graphics,
        "attack" to attackFields + OrdnanceReader.attack + "setMainTurretAs",
        "turret_1" to turretFields + OrdnanceReader.weapon,
        "projectile_1" to projectileFields + OrdnanceReader.projectile,
        "movement" to movementFields + setOf("joinsGroupFormations", "ignoreMoveOrders"),
        "ai" to aiSectionFields,
        "action_1" to actionFields + ModActionContentReader.fields + AnimationDecalEffectReader.actionKeys + "addUnitsIntoTransport",
        "hiddenAction_1" to hiddenActionFields + ModActionContentReader.fields + AnimationDecalEffectReader.actionKeys + "addUnitsIntoTransport",
        "attachment_1" to attachmentFields + setOf("hidden","unloadInCurrentPosition","height","isVisible","lockDir",
            "isUnselectable", "isUnselectableAsTarget", "canAttack",
            "setDrawLayerOnTop", "setDrawLayerOnBottom", "lockLegMovement", "deattachIfWantingToMove",
            "createIncompleteIfParentIs", "showAllActionsFrom", "alwaysAllowedToAttackParentsMainTarget",
            "onlyAttackParentsMainTarget", "onParentTeamChangeKeepCurrentTeam"),
        "placementRule_1" to CanBuildSectionReader.placementFields + setOf("checkEachTile", "excludeNonBuildings"),
        "canBuild_1" to CanBuildSectionReader.fields,
        "canBuild_chassis" to canBuildChassisFields + CanBuildSectionReader.fields,
        "defenseEnergy" to defenseEnergyFields,
        "leg_1" to legFields + limbFields,
        "arm_1" to armFields + limbFields,
        "afterburn" to afterburnFields,
    )

    private val numericFields = setOf("extraBuildRangeWhenBuildingThis", "fogOfWarSightRangeWhileNotBuilt",
        "addWaypoint_target_randomUnit_maxRange", "addWaypoint_target_nearestUnit_maxRange",
        "resourceRate", "resourceReclaimMultiplier", "resourceMaxConcurrentReclaimingThis", "canReclaimResourcesNextSearchRange",
        "transportUnitsHealBy", "transportUnitsUnloadDelayBetweenEachUnit", "maxTransportingUnits", "height",
        "attachments_deleteNumUnits", "deleteNumUnitsFromTransport", "forceUnloadTransportNow_onlyOnSlot",
        "unloadUpToXUnitsFromSource", "convertResource_multiplyAmountBy", "convertResource_maxAmount",
        "armour", "armor", "armourMinDamageToKeep", "armorMinDamageToKeep", "armourIgnoreAmount", "armorIgnoreAmount",
        "pos", "tech", "searchOffsetX", "searchOffsetY", "searchDistance", "minCount", "maxCount",
        "price", "reclaimPrice", "maxHp", "mass", "techLevel", "buildSpeed",
        "radius", "displayRadius", "fogOfWarSightRange", "buildingSelectionOffset",
        "buildingToFootprintOffsetX", "buildingToFootprintOffsetY", "softCollisionOnAll",
        "transportSlotsNeeded", "selfRegenRate", "maxShield", "shieldRegen",
        "energyMax", "energyRegen", "energyRegenWhenRecharging", "energyStartingPercentage",
        "generation_credits", "generation_delay", "nanoRange", "nanoRepairSpeed", "nanoBuildSpeed", "buildingRangeBonus", "nanoTurnSpeed",
        "builderPreparation", "builderDecay",
        "nanoFactorySpeed", "numBitsOnDeath", "death_sound_vol",
        "selfBuildRate", "exit_x", "exit_y", "exit_dirOffset", "exit_moveAwayAmount", "exit_heightOffset",
        "maxTransportingUnits", "nukeOnDeathRange", "nukeOnDeathDamage",
        "attachmentParentSpeed", "attachmentParentSpeedPriority",
        "mechBodyTurnSpeed", "mechBodyTurnAcceleration", "mechBodyResetAngle", "mechBodyMaxTurn",
        "total_frames", "imageScale", "turretImageScale", "imageOffsetY", "shadowOffsetX", "shadowOffsetY", "rotorSpinRate",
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
        "estimatingPositionMultiplier", "resetAngle", "liftOffset", "hardLimit", "maxLegsMoving", "holdDisMin_maxMovingLegs",
        "endDirOffset", "leg_height", "leg_targetHeight", "spinRate", "drawDirOffset",
        "directDamage", "life", "speed", "speedSpread", "targetSpeed", "targetSpeedAcceleration",
        "frame", "drawType", "drawSize", "ballistic_delaymove_height", "ballistic_height",
        "barrelHeight", "idleSweepAddRandomAngle", "leadTargetingSpeedCalculation", "targetGroundHeightOffset",
        "initialUnguidedSpeedX", "initialUnguidedSpeedY", "hullDamageMultiplier", "areaIgnoreUnitsCloserThan",
        "targetGroundSpread", "areaDamage", "areaRadius", "areaExpandTime",
        "initialUnguidedSpeedHeight", "gravity", "trueGravity",
        "shieldDamage", "shieldDamageMultiplier", "shieldDefection", "shieldDefectionMultiplier", "shieldDeflectionMultiplier",
        "buildingDamage", "buildingDamageMultiplier",
        "deflectionPower", "turnSpeedWhenNear", "wobbleAmplitude", "wobbleFrequency", "lightSize", "hit_sound_vol",
        "moveSpeed", "waterMoveSpeed", "moveAccelerationSpeed", "moveDecelerationSpeed", "maxTurnSpeed", "waterTurnSpeed", "turnAcceleration",
        "moveSlidingDir", "reverseSpeedPercentage", "shortReverseDistance", "targetHeight", "targetHeightDrift", "heightChangeRate", "startingHeightOffset",
        "hoverHeight", "hoverDrift", "hoverStep", "hoverPeriod",
        "submergedHeight", "surfaceHeight", "submergedSpeed", "submergedTurnSpeed",
        "fastVerticalRate", "fineVerticalRate", "verticalAcceleration",
        "buildPriority", "maxEachBase", "maxGlobal", "noneInBaseExtraPriority", "noneGlobalExtraPriority",
        "recommendedInEachBasePriorityIfUnmet", "recommendedInEachBaseNum", "addCredits",
        "resourceAmount_setValue", "refundCredits", "setBuilt", "ammoLimit", "blinkDuration",
        "slotNumber", "attachmentSlot", "attachmentX", "attachmentY",
    ) + MovementCollisionContent.dimensions + MovementCollisionContent.softContactNumericFields + AiHintContent.numericFields

    private val booleanFields = setOf("dieOnConstruct", "autoTriggerCheckWhileNotBuilt",
        "startEnergyAtZero", "switchToAggressiveTeam", "switchToNeutralTeam", "convertHitToSourceTeam", "lockDir",
        "transportUnitsKeepWaypoints", "whileNeutralTransportAnyTeam", "whileNeutralConvertToTransportedTeam",
        "convertToNeutralIfNotTransporting", "forceUnloadTransportNow", "startUnloadingTransport", "disconnectFromParent",
        "attachments_disconnect", "attachments_unload", "unloadInCurrentPosition",
        "keepAliveWhenParentDies", "canBeAttackedAndDamaged", "rotateWithParent", "resetRotationWhenNotAttacking",
        "prioritizeParentsMainTarget", "addTransportedUnits", "keepWaypointsNeedingMovement", "isDrawLayerOnBottom", "excludeIncompleteBuildings", "blocksPlacement",
        "dont_load", "isBio", "isBuilding", "placeOnlyOnResPool", "startShieldAtZero", "shieldDirectional", "directionalShield",
        "energyNeedsToRechargeToFull", "dieOnZeroEnergy", "canRepairBuildings", "canRepairUnits",
        "autoRepair", "canReclaimResources", "isBuilder", "initialWeaponFlagZero",
        "isUnselectable", "canNotBeDirectlyAttacked", "isPickableStartingUnit", "startFalling", "startFallingWhenStartingUnit",
        "transportUnitsKeepBuiltUnits", "nukeOnDeath", "nukeOnDeathDisableWhenNoNuke",
        "attachmentModule", "attachmentEmptySlot", "attachmentParentSpeedReadyOnly", "omitDurability",
        "showRangeUIGuide", "hideScorchMark", "image_back_always_use_full_image",
        "lock_body_rotation_with_main_turret", "lock_leg_rotation_with_main_turret",
        "canAttack", "canAttackFlyingUnits", "canAttackLandUnits", "canAttackUnderwaterUnits", "canAttackNotTouchingWaterUnits",
        "turretMultiTargeting", "turretRotateWithBody", "warmupNoReset", "canShoot", "slave", "isMainNanoTurret",
        "invisible", "shouldResetTurret", "ballistic", "autoTargetingOnDeadTarget", "targetGround",
        "alwaysVisibleInFog", "disableLeadTargeting", "targetGround_includeTargetHeight",
        "instantReuseLast_alsoChangeTurretAim", "instantReuseLast_keepAreaDamageList",
        "instant", "instantReuseLast", "lightingEffect", "laserEffect", "flameWeapon", "largeHitEffect",
        "teleportSource", "shouldRevealFog",
        "moveSlidingMode", "moveIgnoringBody", "canTurnInPlace", "linearThrottle", "slowDeathFall",
        MovementCollisionContent.strictExteriorWallField,
        "canDive", "divingChangesRoute", "diveRequiresOverWater",
        "favourOppositeSideNeighbours", "dust_effect", "dustEffect", "lockMovement", "drawUnderUnits", "hidden",
        "canPlayerCancel", "allowMultipleInQueue", "cannotMove", "highPriorityQueue", "ignoreFactorySpeed", "isVisible",
        "addWaypoint_target_mapMustBeReachable", "resetToDefaultTags", "whenBuilding_rotateTo_aimAtActionTarget", "whenBuilding_rotateTo_waitTillRotated",
        "buildSpeed_ignoreFactorySpeedModifiers", "removeAllQueuedItemsWithoutRefund", "refundAllQueuedItems",
        "isLockedIfGameModeNoNuke", "requiresOverWater", "whenBuilding_cannotMove", "whenBuilding_rotateTo_orBackwards",
        "forceNano", "lockRotation", "redirectDamageToParent", "redirectDamageToParent_shieldOnly",
        "takeResources_includeParent", "takeResources_discardCollected",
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
        dynamicAttachments = true,
        timeFields = setOf("addActionCooldownFor", "addAllActionCooldownsTime", "addAllActionCooldownsFor", "delayedStartTimer", "buildSpeed", "shootDelay", "delay"),
        timeFieldLocations = setOf(
            "core" to "autoTriggerCooldownTime",
            "action_1" to "buildSpeed",
            "action_1" to "addActionCooldownTime",
            "action_1" to "addAllActionCooldownsTime",
            "hiddenAction_1" to "buildSpeed",
            "leg_1" to "moveWarmUp",
        ),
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

    fun preview(path: Path, session: ContentPackReadSession) =
        UnitSourceReader(schema, preRead = session).preview(path, session)

    fun readWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        UnitSourceReader(schema, preRead = validatePath).load(
            path,
            retainedFields = setOf("onCreateSpawnUnitOf", "convertTo", "constructionTypes"),
        ) { loaded ->
            definition(path, loaded, validatePath)
        }

    private fun radii(reader: CoreUnitSectionReader): Pair<Double,Double> {
        val sections = reader.sections
        val intangible = reader.native && reader.optionalBoolean("core","disableAllUnitCollisions",false) &&
            reader.optionalBoolean("core","isUnselectable",false)
        val radius = if (intangible && sections["core"]?.get("radius")?.toDoubleOrNull() == -1.0) {
            reader.visualFallback("core","radius","Negative radius sentinel uses a point collision shape.")
            0.0
        } else reader.number("core", "radius", positive = !reader.native)
        val displayRadius = if (intangible && sections["core"]?.get("displayRadius")?.toDoubleOrNull() == -1.0) {
            reader.visualFallback("core","displayRadius","No selection circle on an unselectable unit.")
            0.0
        } else reader.number("core", "displayRadius", radius, positive = !reader.native)
        return radius to displayRadius
    }

    private data class BuildTerms(val streamed: Boolean, val costs: Map<String,Double>, val fullPrice: Long?,
                                  val price: Long?, val buildRate: Float?)

    private fun buildTerms(reader: CoreUnitSectionReader,id: String): BuildTerms {
        val sections = reader.sections
        val streamed = reader.optionalBoolean("core","switchPriceWithStreamingCost",false)
        if (streamed && "resourceRate" in sections["core"].orEmpty())
            reader.invalid(ContentErrorCode.IDENTITY_CONFLICT,"core","resourceRate",reason="Reclaim rate conflicts with streamed price")
        val costs = ContentPackReadSession.current()?.productionCosts?.get(id).orEmpty()
        val fullPrice = sections["core"]?.get("price")?.let { raw ->
            ContentPackReadSession.current()?.productionCosts?.get(id)?.let { it["credits"]?.toLong()?.coerceAtLeast(0L) ?: 0L }
                ?: raw.toLongOrNull()?.takeIf { it >= 0L }
                ?: reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "price", raw, "Expected nonnegative integer price")
        }
        val price = if (streamed && fullPrice != null) 0L else fullPrice
        val buildRate = if (sections["core"]?.containsKey("buildSpeed") == true) reader.parseBuildRate("core", "buildSpeed")
            else if (reader.native) 1f else null
        return BuildTerms(streamed,costs,fullPrice,price,buildRate)
    }

    private fun definition(
        path: Path,
        loaded: UnitSourceReader.EffectiveSections,
        validatePath: (Path) -> Unit,
    ): UnitDefinition {
        val reader = CoreUnitSectionReader(path, loaded, validatePath)
        val sections = reader.sections
        val declared = CustomResourceReader.read(path, loaded)
        val globals = ContentPackReadSession.current()?.structuredGlobals?.value.orEmpty()
        // Prices, requirements, actions and weapons all resolve the same package symbols.
        val schema = if (globals.isEmpty()) declared else
            CustomUnitSchema(declared.local, globals + declared.global, declared.memory, declared.tags)
        reader.symbols = schema
        val visuals = AnimationDecalEffectReader(reader, schema).read()
        val cargo = TransportContent.cargo(reader)
        val modActions = ModActionContentReader.read(reader, loaded.values, schema)
        val fires = modActions?.actions?.values?.any { it.fire != null } == true
        reader.scriptedFire = fires || modActions?.actions?.values?.any { it.control.turret != null } == true
        if (reader.native && sections.keys.none { it.startsWith("turret_") } &&
            (fires || sections["core"]?.get("fireTurretXAtSelfOnDeath") == "1")) {
            loaded.values["turret_1"] = linkedMapOf("x" to "0","y" to "0","canShoot" to "false")
        }
        reader.triggers = modActions?.actions?.keys.orEmpty()
        if (ContentPackReadSession.current()?.nativeMod == true) CustomResourceReader.validateActionInputs(reader, schema)

        val id = reader.required("core", "name")
        if (!ContentPatterns.unitId(id)) {
            reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "name", id, "Expected a valid unit identity")
        }
        val overrides = sections["core"]?.get("overrideAndReplace")
            ?.split(',')
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() && !it.equals("NONE", ignoreCase = true) }
            .orEmpty()

        val (radius,displayRadius) = radii(reader)
        val totalFrames = visuals?.sheet?.columns ?: reader.integer("graphics", "total_frames", 1, positive = true)
        val bodyImage = when {
            sections["graphics"]?.containsKey("image") == true -> reader.resolveImage("graphics", "image", optional = false)!!
            sections["core"]?.containsKey("image") == true -> reader.resolveImage("core", "image", optional = false)!!
            else -> reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "graphics", "image", reason = "Required unit image is missing")
        }
        fun fit(key: String, path: Path?, frames: Int = 1): Double {
            if (path == null || key !in sections["graphics"].orEmpty()) return 1.0
            val width = readPngMetadataInSession(path, reader.validatePath, allowIndexed = true, allowGrayAlpha = true).width
            val size = reader.number("graphics", key, positive = ContentPackReadSession.current()?.nativeMod != true)
            return if (size == 0.0) 1.0 else size * frames / width
        }
        val imageScale = reader.number("graphics", "imageScale", 1.0, positive = !reader.native) *
            fit("scaleImagesTo", bodyImage, totalFrames)
        val imageOffsetY = reader.number("graphics", "imageOffsetY", 0.0, signed = true)
        val sight = reader.integer("core", "fogOfWarSightRange", 15)
        val maxHp = reader.number("core", "maxHp", positive = !reader.native).let {
            if (it > 0) it else {
                ContentPackReadSession.current()?.degrade(path, "core", "maxHp", 1, "Zero starting health raised to one hit point")
                1.0
            }
        }
        val techLevel = reader.integer("core", "techLevel", 1).also {
            if (it !in 1..3) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "techLevel", it.toString(), "Expected techLevel in 1..3")
        }

        val explicitTransportProfile = sections["core"]?.get("transportProfile")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            TransportProfile.entries.singleOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "transportProfile", raw, "Unknown transportProfile '$raw'")
        }
        val isNautilusTransport = explicitTransportProfile == TransportProfile.NAUTILUS_SUBMERGED

        val isUnselectable = reader.optionalBoolean("core", "isUnselectable", false)
        val hasAttachmentInstallActions = sections.entries.any { (sec, vals) ->
            sec.startsWith("action_") && vals["setBuilt"] == "0" && !vals["convertTo"].isNullOrBlank()
        }
        val isAttachmentModule = reader.optionalBoolean("core", "attachmentModule", false) ||
            (!reader.native && isUnselectable && (
                sections["core"]?.containsKey("selfBuildRate") == true ||
                    sections.containsKey("action_cancel") ||
                    sections.containsKey("action_reclaim") ||
                    hasAttachmentInstallActions
                ))

        val parsedMovement = CoreUnitMotionAndBuildingReader.readMovement(reader, isAttachmentModule, isNautilusTransport)
        val movementType = parsedMovement.movementType
        val isBuilding = reader.optionalBoolean("core", "isBuilding", false)
        val building = CoreUnitMotionAndBuildingReader.readBuilding(reader, isBuilding)

        val (streamed,costs,fullPrice,price,buildRate) = buildTerms(reader,id)
        val constructionProfile = if (price != null && buildRate != null && isBuilding) ConstructionProfile(price, buildRate) else null

        val buildOptions = CanBuildSectionReader.read(reader, schema)
        val projectiles = CoreUnitWeaponAndCombatReader.readProjectiles(reader)
        val weaponSections = sections.keys.filter { it.startsWith("turret_") }
        val turretImage = reader.resolveImage("graphics", "image_turret", optional = true)
            ?: reader.resolveImage("core", "image_turret", optional = true)
        val deadImage = reader.resolveImage("graphics", "image_wreak", optional = true)
            ?: reader.resolveImage("core", "image_dead", optional = true)
        val turretScale = reader.number("graphics", "turretImageScale", 1.0, positive = !reader.native) * fit("scaleTurretImagesTo", turretImage)
        val combat = CoreUnitWeaponAndCombatReader.readCombatProfile(
            reader = reader,
            weaponSections = weaponSections,
            projectiles = projectiles,
            maxHp = maxHp,
            turretImage = turretImage,
            deadImage = deadImage,
            turretScale = turretScale,
            isAttachmentModule = isAttachmentModule,
            isNautilusTransport = isNautilusTransport,
        )

        val shield = ShieldContent.read(
            path,
            loaded,
            otherTypes = setOf("pointDefense", "blink", "transport", "navalInterception", "deathExplosion", "repairBay", "nuclearSilo"),
        )
        val blink = BlinkContent.read(path, loaded)
        val deathExplosion = CoreUnitWeaponAndCombatReader.readDeathExplosion(reader)
        val isRepairBayAbility = CoreUnitWeaponAndCombatReader.readIsRepairBayAbility(reader)
        val nuclearSiloKind = CoreUnitWeaponAndCombatReader.readNuclearSiloKind(reader)
        val energy = CoreUnitWeaponAndCombatReader.readEnergyProfile(reader)
        val income = if (modActions?.rules?.generation.isNullOrEmpty()) CoreUnitWeaponAndCombatReader.readIncomeProfile(reader) else null

        val aiHints = AiHintContent.read(path, loaded, price ?: 0L)
        val deathSound = reader.resolveSound("core", "death_sound", "death_sound_event", "death_sound_vol")
        val prodBuilder = CoreUnitMotionAndBuildingReader.readProductionAndBuilder(reader, isBuilding, movementType, weaponSections, combat, buildOptions)
        val attachmentLayout = CoreUnitMotionAndBuildingReader.readAttachmentLayout(reader)
        val attachmentModule = CoreUnitMotionAndBuildingReader.readAttachmentModule(reader, isAttachmentModule, hasAttachmentInstallActions, weaponSections)
        val upgrades = CoreUnitMotionAndBuildingReader.readUpgrades(reader, isBuilding, constructionProfile)
        val customActions = CoreUnitMotionAndBuildingReader.readCustomActions(reader, isBuilding, constructionProfile, isAttachmentModule, blink)
        val pointDefense = CoreUnitWeaponAndCombatReader.readPointDefense(reader, weaponSections, energy, isAttachmentModule)
        // Never drop an existing simulation gait when visual tracks are added.
        val legs = sections.keys.filter { it.startsWith("leg_") }
        val visualLegs = visuals?.limbs?.any { it.id.startsWith("leg") } == true
        val gait = MechKind.entries.any { it.legCount == legs.size } &&
            listOf("image_leg","image_foot").all { key ->
                key in sections["core"].orEmpty() || legs.any { key in sections.getValue(it) }
            }
        val mech = if (visualLegs && !gait) null else CoreUnitMotionAndBuildingReader.readMech(reader)
        val rotor = reader.resolveImage("graphics", "image_rotor", optional = true)?.let {
            RotorDefinition(it, reader.number("graphics", "rotorSpinRate", 12.0, signed = true))
        }
        val parsedArms = CoreUnitMotionAndBuildingReader.readArms(reader)
        val parsedMaint = CoreUnitMotionAndBuildingReader.readMaintenance(reader, isRepairBayAbility, isBuilding, prodBuilder.builder, prodBuilder.constructIds)
        val nuclearSilo = nuclearSiloKind?.let { kind ->
            val d1 = parsedArms.arm1Image ?: reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "graphics", "image_arm1", reason = "Nuclear silo requires graphics.image_arm1")
            val d2 = parsedArms.arm2Image ?: reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "graphics", "image_arm2", reason = "Nuclear silo requires graphics.image_arm2")
            NuclearSiloProfile(d1, d2, kind)
        }
        val buildProfile = if (price != null && buildRate != null && (!isBuilding || isRepairBayAbility || nuclearSilo != null)) {
            BuildProfile(price, buildRate)
        } else null

        val attackMovement = sections["attack"]?.get("attackMovement")?.trim()?.takeIf { it.isNotEmpty() && !(reader.native && it.equals("normal",true)) }?.let { rawMode ->
            AttackMovementProfile.entries.singleOrNull { it.name.equals(rawMode, ignoreCase = true) }
                ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "attack", "attackMovement", rawMode, "Unknown attackMovement '$rawMode'")
        }
        val transportSettings = TransportContent.native(reader, cargo) ?: TransportContent.read(path, loaded)
        val transport = explicitTransportProfile ?: if (transportSettings != null) TransportProfile.AUTHORED else null

        val authoredLandFactory = !reader.native && isBuilding && constructionProfile != null && prodBuilder.builder == null &&
            prodBuilder.production?.exitProfile == FactoryExitProfile.NATIVE_LAND && buildOptions.isNotEmpty() &&
            (sections["core"]?.get("class") ?: "CustomUnitMetadata") == "CustomUnitMetadata"
        if (transport == null && !reader.native && attachmentLayout?.slots?.any { it.policy?.transported == true } == true)
            reader.invalid(ContentErrorCode.BAD_REFERENCE, "core", "transport", reason = "Cargo mount requires a carrier")
        val authoredWaterCombat = !(reader.native && isBuilding) && !isNautilusTransport && movementType == MovementType.WATER && combat != null && !parsedMovement.wantsSubmersible
        val authoredAirCombat = movementType == MovementType.AIR && combat != null && rotor == null &&
            parsedMovement.amphibiousJet == null && parsedMovement.afterburn == null && attackMovement != AttackMovementProfile.BOMBER
        val omitDurability = reader.optionalBoolean("core", "omitDurability", false) ||
            parsedMovement.amphibiousJet != null ||
            (isAttachmentModule && combat != null)

        return UnitDefinition(
            id = id,
            className = if (authoredLandFactory) "AuthoredBuilding" else sections["core"]?.get("class") ?: "CustomUnitMetadata",
            radius = radius,
            displayRadius = displayRadius,
            totalFrames = totalFrames,
            imagePath = bodyImage,
            imageScale = imageScale,
            movement = parsedMovement.movement.copy(
                moveSpeed = if (reader.native && isBuilding) 0.0 else parsedMovement.movement.moveSpeed,
                joinsGroup = reader.optionalBoolean("movement", "joinsGroupFormations", true),
                ignoreMoves = reader.optionalBoolean("movement", "ignoreMoveOrders", false) || reader.native && isBuilding,
                unselectable = isUnselectable,
                untargetable = reader.optionalBoolean("core", "isUnselectableAsTarget", false)),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = sight,
            combat = combat,
            durability = if (omitDurability) null else DurabilityProfile(maxHp, deadImage, armor = ModCombatReader.armour(reader)),
            placementRules = OrdnanceReader.placement(reader),
            buildOptions = buildOptions,
            nativeIni = reader.native,
            resourcePrice = if (streamed) emptyMap() else costs,
            streamPrice = if (!streamed) emptyMap() else costs.ifEmpty {
                if (fullPrice == null || fullPrice == 0L) emptyMap() else mapOf("credits" to fullPrice.toDouble())
            },
            projectileTable = projectiles.mapKeys { it.key.removePrefix("projectile_") },
            building = if (authoredLandFactory && building?.foundationMovementType == null)
                checkNotNull(building).copy(foundationMovementType = MovementType.LAND) else building,
            production = prodBuilder.production,
            build = buildProfile,
            builder = prodBuilder.builder,
            construction = constructionProfile,
            upgrades = upgrades,
            income = income,
            deathExplosion = deathExplosion,
            nuclearSilo = nuclearSilo,
            attachmentLayout = attachmentLayout,
            attachmentModule = attachmentModule,
            directHitTargetKind = if (isBuilding) DirectHitTargetKind.NATIVE_BUILDING else DirectHitTargetKind.ORDINARY,
            pointDefense = pointDefense,
            authoredWaterCombat = authoredWaterCombat,
            amphibiousJet = parsedMovement.amphibiousJet,
            mech = mech,
            rotor = rotor,
            shield = shield,
            blink = blink,
            shieldImagePath = reader.resolveImage("graphics", "image_shield", optional = true),
            shadowImagePath = if (visuals?.autoShadow == true) bodyImage
                else reader.resolveImage("graphics", "image_shadow", optional = true),
            transport = transport,
            transportSettings = transportSettings,
            energy = energy,
            customActions = customActions,
            afterburnTrailImagePath = parsedMovement.afterburnTrailImage,
            maintenance = parsedMaint.maintenance,
            authoredMaintenance = parsedMaint.authoredMaintenance,
            reclaimPrice = sections["core"]?.get("reclaimPrice")?.let { reader.number("core", "reclaimPrice").toLong() },
            groundHeight = parsedMovement.groundHeight,
            selfRegenRate = reader.number("core", "selfRegenRate", 0.0, signed = reader.native).toFloat(),
            techLevel = techLevel,
            transportSlots = if (reader.native && sections["core"]?.get("transportSlotsNeeded") == "-1") {
                reader.visualFallback("core","transportSlotsNeeded","Negative slot cost treated as zero without increasing cargo capacity.")
                0
            } else reader.integer("core", "transportSlotsNeeded", 1),
            movementCollision = MovementCollisionContent.readDeclared(path, loaded),
            mass = loaded.mass(path, movable = !isAttachmentModule && movementType != MovementType.NONE && !isBuilding),
            overrideAndReplace = overrides,
            aiHints = aiHints,
            deathSound = deathSound,
            afterburn = parsedMovement.afterburn,
            attackMovement = attackMovement,
            authoredAirCombat = authoredAirCombat,
            isPickableStartingUnit = reader.optionalBoolean("core", "isPickableStartingUnit", false),
            modActions = modActions,
            visuals = visuals,
            customSchema = schema,
            startFalling = reader.optionalBoolean("core", "startFalling",
                reader.optionalBoolean("core", "startFallingWhenStartingUnit", false)),
            displayText = sections["core"]?.get("displayText"),
            displayTextZh = sections["core"]?.get("displayText_zh"),
            displayDescription = sections["core"]?.get("displayDescription"),
            displayDescriptionZh = sections["core"]?.get("displayDescription_zh"),
            isBio = reader.optionalBoolean("core", "isBio", false),
            showRangeUIGuide = reader.optionalBoolean("core", "showRangeUIGuide", false),
            arm1ImagePath = parsedArms.arm1Image,
            arm2ImagePath = parsedArms.arm2Image,
            arms = parsedArms.arms,
            imageOffsetY = imageOffsetY,
        )
    }
}
