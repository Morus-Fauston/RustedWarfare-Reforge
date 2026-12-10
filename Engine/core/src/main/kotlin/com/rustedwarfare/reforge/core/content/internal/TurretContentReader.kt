package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths

/** The three finite land turrets and their one local template. */
internal object TurretContentReader {
    private val actionFields = setOf("convertTo", "price", "text", "description", "descriptionAddUnitStats",
        "displayType", "buildSpeed", "iconExtraImage", "iconExtraColor")
    private val fields = mapOf(
        "core" to setOf("name", "class", "copyFrom", "dont_load", "overrideAndReplace", "displayLocaleKey",
            "price", "maxHp", "mass", "techLevel", "buildSpeed", "radius", "displayRadius", "fogOfWarSightRange",
            "isBio", "isBuilding", "footprint", "constructionFootprint", "buildingSelectionOffset",
            "buildingToFootprintOffsetX", "buildingToFootprintOffsetY", "fogOfWarSightRangeWhileNotBuilt"),
        "graphics" to setOf("total_frames", "image", "image_wreak", "image_turret", "imageScale", "turretImageScale",
            "image_shadow", "shadowOffsetX", "shadowOffsetY"),
        "attack" to setOf("canAttack", "canAttackFlyingUnits", "canAttackLandUnits", "canAttackUnderwaterUnits",
            "turretTurnSpeed", "turretSize", "maxAttackRange", "shootDelay"),
        "turret_1" to setOf("x", "y", "canShoot", "projectile", "shouldResetTurret", "idleSweepAngle", "idleSweepDelay",
            "idleSweepSpeed", "turnSpeedAcceleration", "turnSpeedDeceleration", "recoilOffset", "recoilOutTime",
            "recoilReturnTime", "shoot_sound", "shoot_sound_vol", "shoot_flame", "shoot_light", "turnSpeed",
            "barrelX", "barrelOffsetX_onOddShots"),
        "movement" to setOf("movementType", "moveSpeed", "moveAccelerationSpeed", "moveDecelerationSpeed", "maxTurnSpeed", "turnAcceleration"),
        "projectile_1" to setOf("directDamage", "life", "speed", "frame", "targetGround", "areaDamage", "areaRadius",
            "targetGroundSpread", "initialUnguidedSpeedHeight", "gravity", "drawType", "drawSize", "color",
            "largeHitEffect", "lightColor", "lightCastOnGround"),
        "ai" to setOf("upgradedFrom", "buildPriority", "noneInBaseExtraPriority", "maxEachBase"),
        "action_upgrade_gun" to actionFields, "action_upgrade_artillery" to actionFields,
        "action_upgrade_flame" to actionFields, "action_upgrade_lightning" to actionFields,
        "action_upgrade_gunT3" to actionFields, "action_upgrade_artilleryT2" to actionFields,
    )
    private val retained = setOf("core.price", "core.buildSpeed", "core.techLevel", "core.isBio",
        "core.displayLocaleKey", "core.buildingSelectionOffset", "graphics.image_shadow", "graphics.shadowOffsetX",
        "graphics.shadowOffsetY", "turret_1.shoot_sound", "turret_1.shoot_sound_vol", "turret_1.shoot_flame",
        "turret_1.shoot_light", "projectile_1.frame", "movement.moveAccelerationSpeed", "movement.moveDecelerationSpeed",
        "movement.turnAcceleration", "core.fogOfWarSightRangeWhileNotBuilt", "projectile_1.drawType",
        "projectile_1.drawSize", "projectile_1.color", "projectile_1.largeHitEffect", "projectile_1.lightColor",
        "projectile_1.lightCastOnGround")

    private val schema = UnitContentSchema(
        fields.mapValues { (_, keys) -> keys - setOf("copyFrom", "dont_load") },
        setOf("price", "buildSpeed", "maxHp", "radius", "displayRadius", "fogOfWarSightRange",
            "total_frames", "imageScale", "turretImageScale", "turretTurnSpeed", "turretSize", "maxAttackRange",
            "shootDelay", "x", "y", "turnSpeedAcceleration", "turnSpeedDeceleration", "recoilOffset",
            "recoilOutTime", "recoilReturnTime", "idleSweepAngle", "idleSweepDelay", "idleSweepSpeed", "turnSpeed",
            "barrelX", "barrelOffsetX_onOddShots", "directDamage", "life", "speed", "areaDamage", "areaRadius",
            "targetGroundSpread", "initialUnguidedSpeedHeight", "gravity", "moveSpeed", "moveAccelerationSpeed",
            "moveDecelerationSpeed", "maxTurnSpeed", "turnAcceleration", "buildingToFootprintOffsetX", "buildingToFootprintOffsetY"),
        setOf("isBio", "isBuilding", "canAttack", "canAttackFlyingUnits", "canAttackLandUnits",
            "canAttackUnderwaterUnits", "canShoot", "shouldResetTurret", "targetGround", "dont_load"),
        setOf("name", "class", "overrideAndReplace", "footprint", "constructionFootprint", "movementType",
            "image", "image_wreak", "image_turret", "projectile", "convertTo"),
        dynamicWeapons = false, timeFields = setOf("shootDelay"),
    )

    private fun documents(path: Path, enableUpgrades: Boolean, enableConstruction: Boolean,
                          validatePath: (Path) -> Unit) = UnitSourceReader(schema,
        packageRoot = (validatePath as? ContentPackReadSession)?.root,
        preRead = { file ->
            validatePath(file)
            ordinary(file, path, "core", if (file == path) "name" else "copyFrom")
        },
        inputGuard = { file, input, isRoot ->
            if (isRoot) {
                val child = input.sections
                if (input.templateOnly) reject(ContentErrorCode.UNSUPPORTED_FEATURE, file, "core", "dont_load",
                    reason = "A template cannot be loaded as a unit")
                val id = child["core"]?.get("name") ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, file,
                    "core", "name", reason = "Missing turret identity")
                val replacement = when (id) {
                    "c_turret_t1" -> "turret"
                    "c_turret_t2_gun" -> "turretT2"
                    "c_turret_t1_artillery" -> "turret_artillery"
                    else -> reject(ContentErrorCode.UNSUPPORTED_FEATURE, file, "core", "name", id, "Unsupported turret identity")
                }
                val override = child["core"]?.get("overrideAndReplace") ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD,
                    file, "core", "overrideAndReplace", reason = "Missing turret identity")
                if (override != replacement) reject(ContentErrorCode.UNSUPPORTED_FEATURE, file, "core", "overrideAndReplace",
                    override, "Unsupported turret identity")
                if (enableUpgrades && !enableConstruction && id != "c_turret_t1") reject(ContentErrorCode.UNSUPPORTED_FEATURE, file,
                    "core", "name", id, "Only the basic turret can enable first upgrades")
                if (enableConstruction && !enableUpgrades && id == "c_turret_t2_gun")
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, file, "core", "name", id,
                        "Expected a qualified basic or artillery construction target")
                if (input.parents.isEmpty()) reject(ContentErrorCode.MISSING_REQUIRED_FIELD, file,
                    "core", "copyFrom", reason = "Missing land template")
                if (input.parents.size != 1) reject(ContentErrorCode.UNSUPPORTED_FEATURE, file,
                    "core", "copyFrom", reason = "Only one fixed local land template is supported")
                val parent = input.parents.single()
                reference(file, parent, "core", "copyFrom")
                if (parent !in setOf("turret_common_land.ini", "turret_common_land.json", "turret_common_land.hjson"))
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, file, "core", "copyFrom", parent, "Only the fixed local template is supported")
            } else {
                if (input.parents.isNotEmpty()) reject(ContentErrorCode.UNSUPPORTED_FEATURE, file,
                    "core", "copyFrom", reason = "Nested inheritance is unsupported by the finite turret profile")
                if (!input.templateOnly) reject(ContentErrorCode.UNSUPPORTED_FEATURE, file,
                    "core", "dont_load", reason = "Expected a template")
            }
        })

    fun read(path: Path, enableUpgrades: Boolean = false, enableConstruction: Boolean = false): UnitDefinition =
        readWithSources(path, enableUpgrades, enableConstruction).definition

    fun readWithSources(path: Path, enableUpgrades: Boolean = false, enableConstruction: Boolean = false,
                        validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        documents(path, enableUpgrades, enableConstruction, validatePath).load(path) { loaded ->
        val merged = loaded.values
        val id = merged.getValue("core").getValue("name")
        fun origin(s: String, k: String) = loaded.origins[s to k]?.path ?: path
        fun required(s: String, k: String): String =
            requiredContentField(merged[s]?.get(k), origin(s, k), s, k, "Missing turret field")
        fun only(s: String, k: String, expected: String, default: String? = null) {
            val value = merged[s]?.get(k) ?: default ?: required(s, k)
            if (value != expected) reject(ContentErrorCode.UNSUPPORTED_FEATURE, origin(s, k), s, k, value, "Only $expected is supported")
        }
        fun number(s: String, k: String, default: Double? = null, signed: Boolean = false, positive: Boolean = false): Double {
            val raw = merged[s]?.get(k)
            if (raw == null && default == null) required(s, k)
            val value = if (raw == null) default else raw.toDoubleOrNull()
            if (value == null || !value.isFinite() || (!signed && value < 0.0) || (positive && value <= 0.0))
                reject(ContentErrorCode.MALFORMED_SYNTAX, origin(s, k), s, k, raw, "Expected a finite number in range")
            return value
        }
        fun integer(s: String, k: String, default: Int? = null, positive: Boolean = false): Int {
            val raw = merged[s]?.get(k)
            if (raw == null && default == null) required(s, k)
            val value = if (raw == null) default else raw.toIntOrNull()
            if (value == null || value < 0 || (positive && value == 0))
                reject(ContentErrorCode.MALFORMED_SYNTAX, origin(s, k), s, k, raw, "Expected an integer in range")
            return value
        }
        fun binary32(s: String, k: String, positive: Boolean = false): Float {
            val value = number(s, k, signed = !positive, positive = positive).toFloat()
            if (!value.isFinite() || (positive && value <= 0f))
                reject(ContentErrorCode.MALFORMED_SYNTAX, origin(s, k), s, k, reason = "Expected a representable binary32 number")
            return value
        }
        fun time(s: String, k: String): Double {
            val raw = required(s, k)
            val seconds = raw.endsWith('s')
            val parsed = (if (seconds) raw.dropLast(1) else raw).toFloatOrNull()
            val ticks = parsed?.let { if (seconds) it * 60f else it }
            if (ticks == null || !ticks.isFinite() || ticks <= 0f)
                reject(ContentErrorCode.MALFORMED_SYNTAX, origin(s, k), s, k, raw, "Expected finite positive time")
            return ticks.toDouble()
        }
        fun footprint(k: String): BuildingFootprint {
            val values = required("core", k).split(',').map { it.trim().toIntOrNull() }
            if (values.size != 4 || values.any { it == null })
                reject(ContentErrorCode.MALFORMED_SYNTAX, origin("core", k), "core", k, reason = "Expected four footprint integers")
            val (l, t, r, b) = values.map { checkNotNull(it) }
            if (l > r || t > b || l > 0 || t > 0 || r < 0 || b < 0)
                reject(ContentErrorCode.MALFORMED_SYNTAX, origin("core", k), "core", k, reason = "Footprint must be ordered and contain its anchor")
            return BuildingFootprint(l, t, r, b)
        }
        only("core", "class", "CustomUnitMetadata"); only("core", "isBuilding", "true"); only("core", "isBio", "false")
        only("movement", "movementType", "NONE")
        for (k in listOf("moveSpeed", "maxTurnSpeed")) if (number("movement", k) != 0.0)
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, origin("movement", k), "movement", k, reason = "Fixed turret cannot move")
        for (k in listOf("moveAccelerationSpeed", "moveDecelerationSpeed", "turnAcceleration")) number("movement", k)
        for ((k, v) in mapOf("canAttack" to "true", "canAttackFlyingUnits" to "false", "canAttackLandUnits" to "true", "canAttackUnderwaterUnits" to "false")) only("attack", k, v)
        only("turret_1", "canShoot", "true", "true"); only("turret_1", "projectile", "1", "1")
        only("turret_1", "shouldResetTurret", "false")
        val shape = footprint("footprint")
        if (footprint("constructionFootprint") != shape)
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, origin("core", "constructionFootprint"), "core", "constructionFootprint", reason = "Different placement shapes are unsupported")
        val acceleration = number("turret_1", "turnSpeedAcceleration", -1.0, signed = true)
        val configuredDeceleration = number("turret_1", "turnSpeedDeceleration", -1.0, signed = true)
        if ((if (configuredDeceleration < 0.0) acceleration else configuredDeceleration) != acceleration)
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, origin("turret_1", "turnSpeedDeceleration"), "turret_1", "turnSpeedDeceleration", reason = "Asymmetric turret acceleration is unsupported")
        val recoil = WeaponRecoil(number("turret_1", "recoilOffset", signed = true),
            number("turret_1", "recoilOutTime", positive = true), number("turret_1", "recoilReturnTime", positive = true))
        if (!(recoil.outTime + recoil.returnTime).isFinite())
            reject(ContentErrorCode.MALFORMED_SYNTAX, origin("turret_1", "recoilReturnTime"), "turret_1", "recoilReturnTime", reason = "Recoil duration overflow")
        val idle = if (id == "c_turret_t1_artillery" &&
            listOf("idleSweepAngle", "idleSweepDelay", "idleSweepSpeed").none { merged["turret_1"]?.containsKey(it) == true }) null
        else {
            val delay = binary32("turret_1", "idleSweepDelay", true)
            IdleSweepProfile(number("turret_1", "idleSweepAngle", positive = true), delay,
                binary32("turret_1", "idleSweepSpeed", true), if (delay > 200f) 20 else if (delay > 50f) 5 else 1)
        }
        val ground = if (id == "c_turret_t1_artillery") {
            only("projectile_1", "targetGround", "true")
            fun fixed(k: String, expected: Float): Float {
                val value = binary32("projectile_1", k, true)
                if (value != expected) reject(ContentErrorCode.UNSUPPORTED_FEATURE, origin("projectile_1", k),
                    "projectile_1", k, reason = "Only the finite first artillery profile is supported")
                return value
            }
            GroundProjectileProfile(fixed("areaDamage", 80f), fixed("areaRadius", 55f), fixed("targetGroundSpread", 10f),
                fixed("initialUnguidedSpeedHeight", 1.2f), fixed("gravity", .18f))
        } else {
            if (listOf("targetGround", "areaDamage", "areaRadius", "targetGroundSpread", "initialUnguidedSpeedHeight", "gravity")
                .any { merged["projectile_1"]?.containsKey(it) == true })
                reject(ContentErrorCode.UNSUPPORTED_FEATURE, path, "projectile_1", reason = "Only artillery supports ground shots")
            null
        }
        fun image(k: String): Path {
            val file = origin("graphics", k)
            val result = reference(file, required("graphics", k), "graphics", k)
            validatePath(result)
            try { readPngMetadata(result) } catch (failure: Exception) {
                reject(ContentErrorCode.BAD_REFERENCE, file, "graphics", k, reason = "Invalid PNG: ${failure.message}")
            }
            return result
        }
        val body = image("image"); val dead = image("image_wreak"); val top = image("image_turret")
        val hp = integer("core", "maxHp", positive = true).toDouble()
        val radius = number("core", "radius", positive = true)
        val weapon = CombatProfile(hp, number("attack", "maxAttackRange", positive = true),
            if (ground != null) time("attack", "shootDelay") else number("attack", "shootDelay", positive = true),
            number("attack", "turretSize"), if (merged["turret_1"]?.containsKey("turnSpeed") == true) number("turret_1", "turnSpeed")
                else number("attack", "turretTurnSpeed"), maxOf(0.0, acceleration),
            ProjectileProfile(integer("projectile_1", "directDamage", if (ground != null) 0 else null).toDouble(),
                number("projectile_1", "life", positive = true), number("projectile_1", "speed", positive = true), ground = ground),
            top, dead, number("graphics", "turretImageScale", 1.0, positive = true),
            TurretMount(number("turret_1", "x", signed = true), number("turret_1", "y", signed = true)), recoil, idle,
            number("turret_1", "barrelX", 0.0, signed = true), number("turret_1", "barrelOffsetX_onOddShots", 0.0, signed = true),
            rotateWithBody = false)
        val consumed = mutableSetOf<String>()
        val siteProfile = if (enableConstruction) {
            val rawPrice = required("core", "price")
            val price = rawPrice.toLongOrNull()
            if (price == null || price <= 0L) reject(ContentErrorCode.MALFORMED_SYNTAX, origin("core", "price"),
                "core", "price", rawPrice, "Expected a positive credit amount")
            required("core", "buildSpeed")
            val rate = binary32("core", "buildSpeed", true)
            val expectedPrice = when (id) {
                "c_turret_t2_gun" -> 1500L
                "c_turret_t1_artillery" -> 2100L
                else -> 500L
            }
            if (price != expectedPrice) reject(ContentErrorCode.UNSUPPORTED_FEATURE, origin("core", "price"),
                "core", "price", rawPrice, "Expected the qualified turret construction price")
            if (rate != .0008f) reject(ContentErrorCode.UNSUPPORTED_FEATURE, origin("core", "buildSpeed"),
                "core", "buildSpeed", reason = "Only the fixed basic turret construction rate is supported")
            consumed += setOf("core.price", "core.buildSpeed")
            ConstructionProfile(price, rate)
        } else null
        val upgrades = if (enableUpgrades && id == "c_turret_t1") UpgradeProfile(OrdinaryUpgradeContent.turret.map { (action, relation) ->
            val target = relation.targetTypeId
            val section = "action_$action"
            only(section, "convertTo", target)
            val rawPrice = required(section, "price")
            val price = rawPrice.toLongOrNull()
            if (price == null || price < 0L) reject(ContentErrorCode.MALFORMED_SYNTAX, origin(section, "price"),
                section, "price", rawPrice, "Expected a nonnegative credit amount")
            val rate = binary32(section, "buildSpeed", true)
            listOf("convertTo", "price", "buildSpeed").forEach { consumed += "$section.$it" }
            UpgradeActionProfile(action, target, price, rate)
        }) else null
        val kept = merged.flatMap { (s, values) -> values.keys.map { "$s.$it" }.filter {
            (it in retained || s == "ai" || s.startsWith("action_upgrade_")) && it !in consumed } }.toSet()
        UnitDefinition(id, "CustomUnitMetadata", radius,
            number("core", "displayRadius", radius, positive = true), integer("graphics", "total_frames", positive = true),
            body, number("graphics", "imageScale", 1.0, positive = true),
            MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), kept,
            integer("core", "fogOfWarSightRange", 15), weapon, DurabilityProfile(hp, dead),
            BuildingProfile(shape, anchor = FootprintAnchor(binary32("core", "buildingToFootprintOffsetX"), binary32("core", "buildingToFootprintOffsetY"))),
            build = siteProfile?.takeIf { id == "c_turret_t2_gun" }?.let { BuildProfile(it.price, it.rate) },
            upgrades = upgrades, construction = siteProfile?.takeUnless { id == "c_turret_t2_gun" },
            techLevel = if (enableConstruction && id != "c_turret_t1") 2 else 1,
            mass = loaded.mass(path, movable = false))
    }

    private fun ordinary(file: Path, source: Path, section: String, field: String) {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !Files.isReadable(file) ||
            file.toRealPath() != file || file.parent.toRealPath() != file.parent)
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, reason = "Expected ordinary content file")
    }

    private fun reference(source: Path, value: String, section: String, field: String): Path {
        val name = try { Paths.get(value) } catch (failure: java.nio.file.InvalidPathException) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, value, "Invalid reference")
        }
        if (name.isAbsolute || name.any { it.toString() == ".." })
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, value, "Reference must remain in the content directory")
        val file = source.parent.resolve(name).normalize()
        if (!file.startsWith(source.parent)) reject(ContentErrorCode.BAD_REFERENCE, source, section, field, value, "Reference escapes content directory")
        ordinary(file, source, section, field)
        return file
    }

}
