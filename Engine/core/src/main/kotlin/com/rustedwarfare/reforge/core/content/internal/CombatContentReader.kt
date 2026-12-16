package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import java.nio.file.InvalidPathException
import java.io.IOException

/** Explicit ordinary c_tank subset. This does not register global replacements or load game code. */
internal object CombatContentReader {
    private val fields = mapOf(
        "core" to setOf("name", "overrideAndReplace", "class", "price", "reclaimPrice", "maxHp", "mass", "techLevel",
            "buildSpeed", "radius", "displayRadius", "isBio", "softCollisionOnAll", "displayLocaleKey", "fogOfWarSightRange", "transportSlotsNeeded",
            "initialWeaponFlagZero") + AiHintContent.allFields,
        "ai" to AiHintContent.allFields,
        "graphics" to setOf("total_frames", "image", "image_wreak", "image_turret", "imageScale", "turretImageScale",
            "image_shadow", "shadowOffsetX", "shadowOffsetY", "animation_moving_start", "animation_moving_end",
            "animation_moving_speed", "dustEffect"),
        "attack" to setOf("canAttack", "canAttackFlyingUnits", "canAttackLandUnits", "canAttackUnderwaterUnits",
            "turretSize", "turretTurnSpeed", "maxAttackRange", "shootDelay", "turretMultiTargeting", "turretRotateWithBody"),
        "turret_1" to setOf("x", "y", "projectile", "delay", "limitingRange", "limitingMinRange",
            "canAttackLandUnits", "canAttackFlyingUnits", "canAttackUnderwaterUnits",
            "warmup", "warmupCallDownRate", "warmupNoReset", "warmupShootDelayTransfer",
            "canAttack", "canAttackMaxAngle", "turnSpeed",
            "attachedTo", "slave", "linkDelayWithTurret",
            "limitingAngle", "idleDir", "canAttackCondition",
            "barrelY", "size", "barrelX", "barrelOffsetX_onOddShots", "recoilOutTime", "recoilReturnTime",
            "turnSpeedAcceleration", "shoot_sound", "shoot_sound_vol",
            "shoot_flame", "shoot_light", "canShoot", "recoilOffset", "idleDirReversing"),
        "projectile_1" to setOf("directDamage", "life", "speed", "frame", "drawSize", "ballistic",
            "ballistic_delaymove_height", "ballistic_height", "autoTargetingOnDeadTarget") + InstantWeaponContent.fields,
        "movement" to setOf("movementType", "moveSpeed", "moveAccelerationSpeed", "moveDecelerationSpeed",
            "maxTurnSpeed", "turnAcceleration", "moveSlidingMode", "moveIgnoringBody",
            "reverseSpeedPercentage", "canTurnInPlace", "linearThrottle") + MovementCollisionContent.fields + MovementCollisionContent.softContactFields,
    )
    private val retained = mapOf(
        "core" to setOf("isBio", "softCollisionOnAll", "displayLocaleKey"),
        "graphics" to setOf("image_shadow", "shadowOffsetX", "shadowOffsetY", "animation_moving_start",
            "animation_moving_end", "animation_moving_speed", "dustEffect"),
        "turret_1" to setOf("shoot_sound", "shoot_sound_vol", "shoot_flame", "shoot_light"),
        "projectile_1" to setOf("frame", "drawSize"),
    )
    private val numericFields = setOf("transportSlotsNeeded", "price", "reclaimPrice", "buildSpeed", "maxHp", "radius", "displayRadius", "techLevel",
        "softCollisionOnAll", "fogOfWarSightRange", "total_frames", "imageScale", "turretImageScale",
        "turretSize", "turretTurnSpeed", "maxAttackRange", "shootDelay", "x", "y", "turnSpeedAcceleration",
        "directDamage", "life", "speed", "moveSpeed", "moveAccelerationSpeed", "moveDecelerationSpeed",
        "maxTurnSpeed", "turnAcceleration", "delay", "limitingRange", "limitingMinRange",
        "warmup", "warmupCallDownRate", "warmupShootDelayTransfer", "canAttackMaxAngle", "turnSpeed",
        "limitingAngle", "idleDir", "idleDirReversing", "barrelY", "size", "barrelX", "barrelOffsetX_onOddShots",
        "recoilOffset", "recoilOutTime", "recoilReturnTime", "ballistic_delaymove_height", "ballistic_height",
        "shieldDamage", "shieldDefection", "buildingDamage", "reverseSpeedPercentage") + MovementCollisionContent.dimensions + MovementCollisionContent.softContactNumericFields + AiHintContent.numericFields
    private val booleanFields = setOf("isBio", "canAttack", "canAttackFlyingUnits", "canAttackLandUnits",
        "canAttackUnderwaterUnits", "canShoot", "moveSlidingMode", "moveIgnoringBody", "canTurnInPlace", "linearThrottle",
        MovementCollisionContent.strictExteriorWallField,
        "dont_load", "turretMultiTargeting", "turretRotateWithBody",
        "warmupNoReset", "slave", "ballistic", "autoTargetingOnDeadTarget", "initialWeaponFlagZero") + InstantWeaponContent.booleans
    private val textFields = setOf("name", "overrideAndReplace", "class", "displayLocaleKey",
        "image", "image_wreak", "image_turret", "movementType", "projectile", "attachedTo", "linkDelayWithTurret", "canAttackCondition",
        "beamImage", "beamStartImage", "beamEndImage", MovementCollisionContent.shapeField) + MovementCollisionContent.softContactTextFields + AiHintContent.textFields

    private fun sectionKind(section: String): String = when {
        section.startsWith("turret_") -> "turret_1"
        section.startsWith("projectile_") -> "projectile_1"
        else -> section
    }

    private val schema = UnitContentSchema(fields, numericFields, booleanFields, textFields,
        requiredInlineProjectileFields = setOf("directDamage", "life", "speed"), landAttackCondition = true)

    private val tankTemplate = mapOf("movementType" to "LAND", "moveSpeed" to "1.1",
        "moveAccelerationSpeed" to "0.07", "moveDecelerationSpeed" to "0.17", "maxTurnSpeed" to "4.1",
        "turnAcceleration" to "0.25", "moveSlidingMode" to "false", "moveIgnoringBody" to "false")
    private val hoverTemplate = mapOf("movementType" to "HOVER", "moveSpeed" to "1.0",
        "moveAccelerationSpeed" to "0.04", "moveDecelerationSpeed" to "0.09", "maxTurnSpeed" to "180",
        "turnAcceleration" to "0.5", "moveSlidingMode" to "true", "moveIgnoringBody" to "true")

    fun read(path: Path): UnitDefinition = readWithSources(path).definition

    private enum class Kind { NATIVE_TANK, DECLARED_TANK, MECH, HELICOPTER, HEAVY_MECH, BATTLESHIP, AUTHOR_WATER, HOVER_TANK, AUTHOR_AIR, AUTHOR_STATIC }

    fun readWithSources(path: Path): LoadedUnitContent = readWithSources(path, Kind.NATIVE_TANK)
    fun readDeclaredWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.DECLARED_TANK, validatePath)
    fun readMechWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.MECH, validatePath)
    fun readHelicopterWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.HELICOPTER, validatePath)
    fun readAirWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.AUTHOR_AIR, validatePath)
    fun readStaticWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.AUTHOR_STATIC, validatePath)
    fun readHeavyMechWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.HEAVY_MECH, validatePath)
    fun readBattleshipWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.BATTLESHIP, validatePath)
    fun readAuthorWaterWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.AUTHOR_WATER, validatePath)
    fun readHoverTankWithSources(path: Path, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        readWithSources(path, Kind.HOVER_TANK, validatePath)

    private fun readWithSources(path: Path, kind: Kind, validatePath: (Path) -> Unit = {}): LoadedUnitContent =
        UnitSourceReader(schemaForKind(kind), preRead = validatePath).load(path, inspectInvalid = { loaded, scan ->
            CombatReadContext(path, kind, loaded, validatePath).checkFields(scan)
        }) { loaded ->
            CombatReadContext(path, kind, loaded, validatePath).build()
        }

    private fun schemaForKind(kind: Kind): UnitContentSchema = when (kind) {
        Kind.HOVER_TANK -> schema.copy(
            fields = schema.fields + ("projectile_1" to (schema.fields.getValue("projectile_1") + setOf("targetSpeed", "targetSpeedAcceleration"))),
            numericFields = schema.numericFields + setOf("targetSpeed", "targetSpeedAcceleration"),
            movementTemplates = mapOf("hoverTank" to hoverTemplate), structuredAbilities = true,
            blinkAbility = true, transportAbility = true, pointDefenseAbility = true, deathExplosionAbility = true)
        Kind.DECLARED_TANK, Kind.NATIVE_TANK -> schema.copy(movementTemplates = mapOf("tank" to tankTemplate),
            structuredAbilities = true)
        Kind.BATTLESHIP -> NavalContentFields.schema(schema)
        Kind.AUTHOR_WATER -> AuthoredRoleContentReader.waterSchema(NavalContentFields.schema(schema))
            .copy(structuredAbilities = true, navalInterceptionAbility = true)
        Kind.HEAVY_MECH -> HeavyMechContentFields.schema(schema).copy(structuredAbilities = true)
        Kind.MECH -> MechContentFields.schema(schema)
        Kind.HELICOPTER -> HelicopterContentFields.schema(schema)
        Kind.AUTHOR_AIR -> HelicopterContentFields.schema(FlameWeaponContent.schema(schema), rotor = false)
        Kind.AUTHOR_STATIC -> FlameWeaponContent.schema(schema)
    }

    private class CombatReadContext(
        private val path: Path,
        private val kind: Kind,
        private val loaded: UnitSourceReader.EffectiveSections,
        private val validatePath: (Path) -> Unit,
    ) {
        private val declared = kind != Kind.NATIVE_TANK
        private val mech = kind == Kind.MECH
        private val helicopter = kind == Kind.HELICOPTER
        private val authoredAir = kind == Kind.AUTHOR_AIR
        private val stationary = kind == Kind.AUTHOR_STATIC
        private val air = helicopter || authoredAir
        private val heavy = kind == Kind.HEAVY_MECH
        private val naval = kind == Kind.BATTLESHIP
        private val authorWater = kind == Kind.AUTHOR_WATER
        private val hover = kind == Kind.HOVER_TANK
        private val water = naval || authorWater
        private val sections = loaded.values
        private val blink = if (hover) BlinkContent.read(path, loaded) else null
        private val transport = if (hover) TransportContent.read(path, loaded) else null
        private val defense = if (hover) PointDefenseContent.read(path, loaded) else null
        private val death = if (hover) DeathExplosionContent.read(path, loaded) else null
        private val deployedBlink = blink?.locked == true && sections["movement"]?.get("movementType") == "NONE"

        private fun invalid(code: ContentErrorCode, s: String, key: String, ref: String? = null, reason: String): Nothing {
            val origin = loaded.origins[s to key] ?: UnitSourceReader.Origin(path, s, key)
            val context = if (origin.chain.size > 1 || origin.section != s)
                "; inheritance=${origin.chain.joinToString(" -> ")}; consumer=[$s].$key" else ""
            reject(code, origin.path, origin.section, origin.field, ref, reason + context)
        }

        private fun required(s: String, key: String): String = sections[s]?.get(key)?.takeIf { it.isNotBlank() }
            ?: invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, s, key, reason = "Required combat field is absent or empty")

        private fun only(s: String, key: String, expected: String) {
            val value = required(s, key)
            if (value != expected) invalid(ContentErrorCode.UNSUPPORTED_FEATURE, s, key, value, "Only $expected is supported")
        }

        // Null leaves the range to the capability reader. Some negative values are control tokens.
        private fun positiveRequirement(key: String): Boolean? =
            when (key) {
                "radius", "displayRadius", "imageScale", "turretImageScale", "maxAttackRange", "life", "targetSpeed",
                "targetSpeedAcceleration", "areaRadius", "shootDelay", "delay" -> true
                "speed" -> !mech
                "recoilOutTime", "recoilReturnTime" -> !air
                "moveSpeed", "moveAccelerationSpeed", "moveDecelerationSpeed", "maxTurnSpeed",
                "turnAcceleration", "reverseSpeedPercentage", "softCollisionOnAll", "turretSize",
                "turretTurnSpeed", "limitingRange", "limitingMinRange", "warmup", "warmupCallDownRate",
                "warmupShootDelayTransfer", "canAttackMaxAngle", "barrelY", "size" -> false
                else -> null
            }

        private fun number(s: String, key: String): Double {
            val positive = positiveRequirement(key) == true
            val value = required(s, key).toDoubleOrNull()
            if (value == null || !value.isFinite() || value < 0.0 || (positive && value == 0.0)) {
                invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, reason = "Expected finite ${if (positive) "positive" else "nonnegative"} number")
            }
            return value
        }

        private fun signedNumber(s: String, key: String): Double {
            val value = required(s, key).toDoubleOrNull()
            return value?.takeIf { it.isFinite() }
                ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, reason = "Expected finite signed number")
        }

        private fun optionalBoolean(s: String, key: String, default: Boolean): Boolean = when (val value = sections[s]?.get(key)) {
            null -> default
            "true" -> true
            "false" -> false
            else -> invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, value, "Expected a boolean")
        }

        private fun integer(s: String, key: String, positive: Boolean = false): Int {
            val value = required(s, key).toIntOrNull()
            if (value == null || value < 0 || (positive && value == 0)) {
                invalid(ContentErrorCode.MALFORMED_SYNTAX, s, key, reason = "Expected ${if (positive) "positive" else "nonnegative"} integer")
            }
            return value
        }

        private fun image(key: String): Path {
            val reference = required("graphics", key)
            return try {
                validatePath(path.parent.resolve(reference).toAbsolutePath().normalize())
                resolveReference(path, reference, "graphics", key)
            } catch (failure: ContentReadException) {
                invalid(failure.error.code, "graphics", key, failure.error.objectRef, failure.error.reason)
            } catch (failure: InvalidPathException) {
                invalid(ContentErrorCode.BAD_REFERENCE, "graphics", key, reference, "Invalid image reference path")
            } catch (failure: IOException) {
                invalid(ContentErrorCode.BAD_REFERENCE, "graphics", key, reference, failure.message ?: "Cannot resolve image reference")
            }
        }

        fun build(): UnitDefinition = try {
            buildChecked()
        } catch (failure: ContentReadException) {
            ContentPackReadSession.current()?.inspection?.let { checkFields(it, failure.error) }
            throw failure
        }

        fun checkFields(scan: PackInspection, first: ContentError? = null) {
            val rules = schemaForKind(kind)
            for ((section, values) in sections) for ((key, value) in values) {
                if (key !in rules.fields[sectionKind(section)].orEmpty()) continue
                try {
                    when {
                        key == "price" -> readPrice()
                        key == "reclaimPrice" -> readReclaimPrice()
                        key == "techLevel" -> readTechLevel()
                        key == "buildSpeed" -> readBuildRate()
                        key == "fogOfWarSightRange" -> readSight()
                        key == "maxHp" || key == "total_frames" -> integer(section, key, true)
                        key == "transportSlotsNeeded" || (key == "directDamage" && !water) -> integer(section, key)
                        key in rules.booleanFields -> {
                            if (key != "canAttackLandUnits" || value !in setOf("notFlying", "if not self.flying"))
                                optionalBoolean(section, key, false)
                        }
                        key in rules.numericFields && key !in rules.timeFields &&
                            (sectionKind(section) to key) !in rules.timeFieldLocations -> {
                            if ((water && section.startsWith("projectile_")) || positiveRequirement(key) == null)
                                signedNumber(section, key)
                            else number(section, key)
                        }
                    }
                } catch (other: ContentReadException) {
                    if (other.error != first && other.error !in scan.errors) scan.record(other.error)
                }
            }
        }

        private fun buildChecked(): UnitDefinition {
            if ((authoredAir || stationary) && !loaded.structured)
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "name", reason = "This combat capability requires structured unit content")
            if (death != null && deployedBlink) {
                val section = sections.entries.single { it.key.startsWith("ability_") && it.value["type"] == "deathExplosion" }.key
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, "type",
                    reason = "Death explosions require the mobile HOVER form")
            }
            val weapons = sections.keys.filter { it.startsWith("turret_") }
            val projectiles = sections.keys.filter { it.startsWith("projectile_") }
            validateWeaponsAndLinks(weapons, projectiles)
            val coreMeta = readAndValidateCoreMeta()
            val attackFlags = validateAttackAndAliases(weapons)
            val movementMeta = readAndValidateMovement()
            val projectileProfiles = readProjectileProfiles(projectiles)
            val turretImage = if ((mech || air || stationary || authorWater || hover) && required("graphics", "image_turret") == "NONE") null else image("image_turret")
            val deadImage = if ((mech || heavy) && required("graphics", "image_wreak") == "NONE") null else image("image_wreak")
            val imageScale = if ("imageScale" in sections["graphics"].orEmpty()) number("graphics", "imageScale") else 1.0
            val turretScale = if ("turretImageScale" in sections["graphics"].orEmpty()) number("graphics", "turretImageScale") else 1.0
            val mounts = weapons.map { weapon ->
                readWeaponMount(weapon, projectileProfiles, turretImage, turretScale, attackFlags)
            }
            val interception = if (authorWater) NavalInterceptionContent.read(path, loaded, mounts) else null
            val catalog = WeaponCatalog(mounts.map {
                if (it.name == interception?.weapon) it.copy(interception = interception.ranges) else it
            })
            val primary = catalog.ordered.first()
            if ("initialWeaponFlagZero" in sections.getValue("core") &&
                (!loaded.structured || catalog.ordered.none { it.condition == WeaponCondition.SOURCE_FLAG_ZERO_CLEAR }))
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "initialWeaponFlagZero",
                    reason = "An initial flag requires a structured weapon with that guard")
            if (catalog.ordered.any { it.projectile.beam != null && it.projectile.beam != primary.projectile.beam })
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "turret_${primary.name}", "projectile",
                    reason = "Continuous weapon beams share the primary mount's beam images")
            val shield = ShieldContent.read(path, loaded, required = heavy, otherTypes = when {
                hover -> setOf("blink", "transport", "pointDefense", "deathExplosion")
                authorWater -> setOf("navalInterception")
                else -> emptySet()
            })
            val gait = when {
                heavy -> HeavyMechContentFields.read(path, loaded, validatePath)
                mech -> MechContentFields.read(path, loaded, validatePath)
                else -> null
            }
            val flight = if (air) HelicopterContentFields.flight(path, loaded) else null
            val rotor = if (helicopter) HelicopterContentFields.rotor(path, loaded, validatePath) else null
            val profile = CombatProfile(
                integer("core", "maxHp", true).toDouble(), number("attack", "maxAttackRange"),
                primary.shootDelay, primary.turretSize, primary.turnSpeed, primary.turnAcceleration,
                primary.projectile, turretImage, deadImage, turretScale,
                mount = primary.mount,
                recoil = primary.recoil, barrelX = primary.barrelX ?: 0.0, oddShotOffset = primary.oddShotOffset ?: 0.0,
                fireSound = if (hover) FireSoundProfile.HOVER else if (water) primary.fireSound else if (mech || air || stationary || heavy) null else FireSoundProfile.TANK,
                idleSweep = if (heavy) null else gait?.body?.let { IdleSweepProfile(it.sweepAngle, it.sweepDelay.toFloat(), it.sweepTimeScale.toFloat(), it.sweepRandomDelay) },
                namedWeapons = catalog,
                multiTargeting = optionalBoolean("attack", "turretMultiTargeting", false),
                rotateWithBody = !mech && !stationary && optionalBoolean("attack", "turretRotateWithBody", true),
            )
            val nano = if (authorWater) AuthoredRoleContentReader.readWaterNano(path, loaded) else null
            val radius = number("core", "radius")
            return UnitDefinition(coreMeta.identity, if (nano == null) "CustomUnitMetadata" else "AuthoredRoleUnit",
                radius,
                number("core", "displayRadius"), integer("graphics", "total_frames", true),
                image("image"), imageScale,
                MovementProfile(movementMeta.movement, number("movement", "moveSpeed"), number("movement", "moveAccelerationSpeed"),
                    number("movement", "moveDecelerationSpeed"), number("movement", "maxTurnSpeed"),
                    number("movement", "turnAcceleration"), movementMeta.sliding, movementMeta.sliding, movementMeta.reverse,
                    if (air || heavy) integer("movement", "moveSlidingDir") else -1, flight,
                    if (hover && !deployedBlink) HoverProfile() else null,
                    canTurnInPlace = movementMeta.canTurnInPlace,
                    linearThrottle = movementMeta.linearThrottle,
                    hardCoreScale = MovementCollisionContent.readHardCoreScale(path, loaded),
                    strictExteriorWall = MovementCollisionContent.readStrictExteriorWall(path, loaded),
                    hardCoreShape = MovementCollisionContent.readHardCoreShape(path, loaded)),
                sections.flatMap { (s, values) -> values.keys.filter { it in retained[sectionKind(s)].orEmpty() } }.toSet(), coreMeta.sight, profile,
                build = BuildProfile(coreMeta.price, coreMeta.buildRate), mech = gait, rotor = rotor, reclaimPrice = coreMeta.reclaimPrice,
                building = if (stationary) BuildingProfile(BuildingFootprint(0, 0, 0, 0)) else null,
                authoredAirCombat = authoredAir,
                movementCollision = MovementCollisionContent.readDeclared(path, loaded),
                mass = loaded.mass(path, movable = movementMeta.movement != MovementType.NONE && !stationary),
                construction = if (mech) ConstructionProfile(coreMeta.price, coreMeta.buildRate) else null, techLevel = coreMeta.techLevel,
                authoredWaterCombat = authorWater, shadowImagePath = if (hover) image("image_shadow") else null,
                pointDefense = defense, deathExplosion = death,
                initialWeaponFlagZero = optionalBoolean("core", "initialWeaponFlagZero", false),
                shield = shield, shieldImagePath = if (heavy) image("image_shield") else null,
                blink = blink, customActions = blink?.actions() ?: interception?.actions,
                transport = transport?.let { TransportProfile.AUTHORED }, transportSettings = transport,
                production = nano?.production, builder = nano?.builder,
                maintenance = nano?.maintenance?.let { MaintenanceProfile.AUTHORED },
                authoredMaintenance = nano?.maintenance,
                transportSlots = if ("transportSlotsNeeded" in sections.getValue("core")) integer("core", "transportSlotsNeeded") else 1,
                aiHints = AiHintContent.read(path, loaded, coreMeta.price))
        }

        private data class CoreMeta(
            val identity: String,
            val price: Long,
            val reclaimPrice: Long?,
            val buildRate: Float,
            val techLevel: Int,
            val sight: Int,
        )

        private data class AttackFlags(
            val landDefault: Boolean,
            val airDefault: Boolean,
            val underwaterDefault: Boolean,
            val onlyWhenLanded: Boolean,
        )

        private data class MovementMeta(
            val movement: MovementType,
            val sliding: Boolean,
            val reverse: Double,
            val canTurnInPlace: Boolean,
            val linearThrottle: Boolean?,
        )

        private fun validateWeaponsAndLinks(weapons: List<String>, projectiles: List<String>) {
            if (weapons.isEmpty()) invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, "turret_1", "canShoot", reason = "A combat weapon is required")
            for (weapon in weapons) {
                val name = required(weapon, "projectile")
                if ("projectile_$name" !in projectiles)
                    invalid(ContentErrorCode.BAD_REFERENCE, weapon, "projectile", name, "Unknown named projectile")
                val parent = sections.getValue(weapon)["attachedTo"]
                if (parent != null) {
                    val parentSection = "turret_$parent"
                    if (parentSection !in weapons || parentSection == weapon)
                        invalid(ContentErrorCode.BAD_REFERENCE, weapon, "attachedTo", parent, "Expected a distinct existing parent weapon")
                    if (sections.getValue(parentSection)["attachedTo"] != null)
                        invalid(ContentErrorCode.UNSUPPORTED_FEATURE, weapon, "attachedTo", parent, "A parent weapon must be attached directly to the body")
                }
                if (optionalBoolean(weapon, "slave", false) && parent == null)
                    invalid(ContentErrorCode.UNSUPPORTED_FEATURE, weapon, "slave", reason = "A slave weapon requires attachedTo")
                sections.getValue(weapon)["linkDelayWithTurret"]?.let { link ->
                    if ("turret_$link" !in weapons || "turret_$link" == weapon)
                        invalid(ContentErrorCode.BAD_REFERENCE, weapon, "linkDelayWithTurret", link, "Expected a distinct existing linked weapon")
                }
            }
            for (weapon in weapons) {
                val visited = mutableSetOf(weapon)
                var next = sections.getValue(weapon)["linkDelayWithTurret"]
                while (next != null) {
                    val section = "turret_$next"
                    if (!visited.add(section))
                        invalid(ContentErrorCode.UNSUPPORTED_FEATURE, weapon, "linkDelayWithTurret",
                            sections.getValue(weapon)["linkDelayWithTurret"], "Cyclic links are outside this finite weapon contract")
                    next = sections.getValue(section)["linkDelayWithTurret"]
                }
            }
        }

        private fun readPrice(): Long = required("core", "price").toLongOrNull()?.takeIf { it >= 0L }
            ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "price", reason = "Expected nonnegative integer cost")

        private fun readReclaimPrice(): Long? = sections.getValue("core")["reclaimPrice"]?.let { text ->
                text.toLongOrNull()?.takeIf { it >= 0L } ?: invalid(ContentErrorCode.MALFORMED_SYNTAX,
                    "core", "reclaimPrice", reason = "Expected nonnegative integer reclaim cost")
            }

        private fun readBuildRate(): Float = required("core", "buildSpeed").toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
                ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "buildSpeed", reason = "Expected finite positive binary32 build rate")

        private fun readTechLevel(): Int = sections["core"]?.get("techLevel")?.let { text ->
                text.toIntOrNull()?.takeIf { it in 1..3 } ?: invalid(ContentErrorCode.MALFORMED_SYNTAX,
                    "core", "techLevel", reason = "Expected a tech level from one through three")
            } ?: 1

        private fun readSight(): Int = sections["core"]?.get("fogOfWarSightRange")?.let {
                it.toIntOrNull() ?: invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "fogOfWarSightRange", reason = "Expected integer sight range")
            } ?: 15

        private fun readAndValidateCoreMeta(): CoreMeta {
            val price = readPrice()
            val reclaimPrice = readReclaimPrice()
            val buildRate = readBuildRate()
            val techLevel = readTechLevel()
            val identity = required("core", "name")
            if (declared) {
                if (when { hover -> identity != "hoverTank" &&
                    (if (blink != null) !identity.matches(ContentPatterns.UNIT_ID_REGEX)
                    else !loaded.structured || !identity.matches(ContentPatterns.UNIT_ID_REGEX))
                    naval -> identity != "heavyBattleship"; mech -> identity != "mechGun"; heavy -> identity != "mechHeavyMissile"
                        else -> !identity.matches(ContentPatterns.UNIT_ID_REGEX) })
                    invalid(ContentErrorCode.MALFORMED_SYNTAX, "core", "name", identity, "Expected a stable content ID")
                if ("overrideAndReplace" in sections["core"].orEmpty())
                    invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "overrideAndReplace",
                        reason = "Content-pack replacement requires an explicit package target; not supported by a single pack")
            } else {
                only("core", "name", "c_tank")
                only("core", "overrideAndReplace", "tank")
            }
            only("core", "class", "CustomUnitMetadata")
            only("core", "isBio", "false")
            if (number("core", "softCollisionOnAll") != 0.0) {
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "core", "softCollisionOnAll",
                    reason = "Soft unit collision is not supported by the ordinary combat subset")
            }
            val sight = readSight()
            return CoreMeta(identity, price, reclaimPrice, buildRate, techLevel, sight)
        }

        private fun validateAttackAndAliases(weapons: List<String>): AttackFlags {
            only("attack", "canAttack", "true")
            val landRule = sections["attack"]?.get("canAttackLandUnits")
            val onlyWhenLanded = landRule in setOf("notFlying", "if not self.flying")
            if (onlyWhenLanded && !air)
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "attack", "canAttackLandUnits", landRule,
                    "Conditional ground fire requires a compatible AIR definition")
            if (!authorWater) {
                if (!authoredAir) only("attack", "canAttackFlyingUnits", if (helicopter || heavy || naval) "true" else "false")
                if (!onlyWhenLanded) only("attack", "canAttackLandUnits", "true")
                only("attack", "canAttackUnderwaterUnits", naval.toString())
            }
            val landDefault = if (authorWater) optionalBoolean("attack", "canAttackLandUnits", true) else true
            val airDefault = if (authorWater || authoredAir) optionalBoolean("attack", "canAttackFlyingUnits", false)
                else helicopter || heavy || naval
            val underwaterDefault = authorWater && optionalBoolean("attack", "canAttackUnderwaterUnits", false)
            for (weapon in weapons) {
                if ("canShoot" in sections.getValue(weapon) && "canAttack" in sections.getValue(weapon))
                    invalid(ContentErrorCode.MALFORMED_SYNTAX, weapon, "canShoot", reason = "canShoot and canAttack are aliases and cannot both be specified")
                if ("barrelY" in sections.getValue(weapon) && "size" in sections.getValue(weapon))
                    invalid(ContentErrorCode.MALFORMED_SYNTAX, weapon, "barrelY", reason = "barrelY and size are aliases and cannot both be specified")
            }
            return AttackFlags(landDefault, airDefault, underwaterDefault, onlyWhenLanded)
        }

        private fun readAndValidateMovement(): MovementMeta {
            val movement = when {
                heavy -> MovementType.OVER_CLIFF
                stationary || deployedBlink -> MovementType.NONE
                hover -> MovementType.HOVER
                water -> MovementType.WATER
                air -> MovementType.AIR
                else -> MovementType.LAND
            }
            only("movement", "movementType", movement.name)
            val sliding = air || heavy || hover && !deployedBlink
            if (!deployedBlink) {
                only("movement", "moveSlidingMode", sliding.toString())
                only("movement", "moveIgnoringBody", sliding.toString())
            }
            val movementSection = sections.getValue("movement")
            val reverse = if ("reverseSpeedPercentage" in movementSection) {
                number("movement", "reverseSpeedPercentage")
            } else if (mech || helicopter || naval) {
                number("movement", "reverseSpeedPercentage")
            } else 0.0
            val validReverse = when {
                stationary || deployedBlink -> reverse == 0.0
                helicopter -> reverse == .1
                else -> reverse in 0.0..1.0
            }
            if (!validReverse) invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "movement", "reverseSpeedPercentage",
                reason = "Unsupported reverse speed for this movement profile")
            val canTurnInPlace = optionalBoolean("movement", "canTurnInPlace", true)
            if ((stationary || deployedBlink || sliding) && !canTurnInPlace)
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "movement", "canTurnInPlace",
                    reason = "canTurnInPlace=false requires a mobile non-sliding chassis")
            val linearThrottle = if ("linearThrottle" in movementSection) optionalBoolean("movement", "linearThrottle", false) else null
            if ((stationary || deployedBlink) && linearThrottle == true)
                invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "movement", "linearThrottle",
                    reason = "Stationary combat does not support linearThrottle")
            if (stationary) for (field in listOf("moveSpeed", "moveAccelerationSpeed", "moveDecelerationSpeed", "maxTurnSpeed", "turnAcceleration")) {
                if (number("movement", field) != 0.0)
                    invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "movement", field, reason = "Stationary combat requires zero body movement")
            }
            return MovementMeta(movement, sliding, reverse, canTurnInPlace, linearThrottle)
        }

        private fun readProjectileProfiles(projectiles: List<String>): Map<String, ProjectileProfile> {
            val rawProjectileProfiles = projectiles.associateWith { projectile ->
                val flame = if (authoredAir || stationary) FlameWeaponContent.read(path, loaded, projectile) else null
                if (flame != null) return@associateWith flame
                val ballistic = if (!water && optionalBoolean(projectile, "ballistic", false)) {
                    val delay = number(projectile, "ballistic_delaymove_height").toFloat()
                    val apex = number(projectile, "ballistic_height").toFloat()
                    if (!delay.isFinite() || !apex.isFinite() || apex < delay)
                        invalid(ContentErrorCode.MALFORMED_SYNTAX, projectile, "ballistic_height", reason = "Expected finite apex at or above the movement gate")
                    CustomBallisticProfile(delay, apex)
                } else null
                if (!water && ballistic == null && sections.getValue(projectile).keys.any { it in setOf("ballistic_delaymove_height", "ballistic_height") })
                    invalid(ContentErrorCode.MALFORMED_SYNTAX, projectile, "ballistic", reason = "Height fields require an enabled arc")
                val base = if (water) NavalContentFields.projectile(path, loaded, projectile) else ProjectileProfile(integer(projectile, "directDamage").toDouble(),
                    number(projectile, "life"), number(projectile, "speed"),
                    acceleration = if ((hover || mech || heavy) && ("targetSpeed" in sections.getValue(projectile) ||
                        (hover || mech) && sections.getValue(projectile)["instant"] != "true"))
                        LinearProjectileAcceleration(number(projectile, "targetSpeed"),
                            if (heavy && "targetSpeedAcceleration" !in sections.getValue(projectile)) .1
                            else number(projectile, "targetSpeedAcceleration")) else null,
                    splash = if (heavy && "areaDamage" in sections.getValue(projectile))
                        OrdinarySplashProfile(number(projectile, "areaDamage").toFloat(), number(projectile, "areaRadius").toFloat()) else null,
                    retargetOnDeath = optionalBoolean(projectile, "autoTargetingOnDeadTarget", false), ballistic = ballistic)
                InstantWeaponContent.apply(path, loaded, projectile, base, validatePath)
            }
            return if (!water) rawProjectileProfiles else rawProjectileProfiles.mapValues { (section, profile) ->
                val next = sections.getValue(section)["spawnProjectilesOnEndOfLife"]
                if (profile.steering != null && !profile.supportsExpirySteering())
                    invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, "turnSpeed",
                        reason = "Projectile steering requires the ordinary direct projectile")
                if (next == null || next == "NONE") profile else {
                    val target = "projectile_$next"
                    val resolved = rawProjectileProfiles[target]
                    if (target == section || resolved == null ||
                        sections.getValue(target)["spawnProjectilesOnEndOfLife"]?.let { it != "NONE" } == true ||
                        !profile.supportsExpirySteering() || !resolved.isTerminalExpiryPayload())
                        invalid(ContentErrorCode.BAD_REFERENCE, section, "spawnProjectilesOnEndOfLife", next,
                            "Expected one terminal ordinary projectile in the same unit")
                    profile.copy(endOfLife = resolved)
                }
            }
        }

        private fun readWeaponMount(
            weapon: String,
            projectileProfiles: Map<String, ProjectileProfile>,
            turretImage: Path?,
            turretScale: Double,
            attackFlags: AttackFlags,
        ): NamedWeaponDefinition {
            val weaponSection = sections.getValue(weapon)
            val projectileName = required(weapon, "projectile")
            val idleDirectionReversing = if (water) {
                if ("idleDirReversing" in weaponSection) signedNumber(weapon, "idleDirReversing")
                else if (weaponSection["attachedTo"] != null) 0.0
                else (if ("idleDir" in weaponSection) signedNumber(weapon, "idleDir") else 0.0) + 180.0
            } else if ("idleDirReversing" in weaponSection) {
                signedNumber(weapon, "idleDirReversing")
            } else null
            val condition = when (val rawCondition = weaponSection["canAttackCondition"]) {
                null -> null
                "notFlying", "if not self.flying" -> WeaponCondition.NOT_FLYING
                "overWater", "if self.overWater()", "if self.overwater" -> WeaponCondition.OVER_WATER
                "flagZeroClear", "if not self.hasFlag(id=0)" -> WeaponCondition.SOURCE_FLAG_ZERO_CLEAR
                else -> invalid(ContentErrorCode.UNSUPPORTED_FEATURE, weapon, "canAttackCondition", rawCondition,
                    "Expected a supported source condition")
            }
            return NamedWeaponDefinition(weapon.removePrefix("turret_"), projectileName,
                projectileProfiles.getValue("projectile_$projectileName"),
                TurretMount(signedNumber(weapon, "x"), signedNumber(weapon, "y")),
                if ("delay" in weaponSection) number(weapon, "delay")
                    else if ("linkDelayWithTurret" in weaponSection) 9000.0 else number("attack", "shootDelay"),
                when {
                    "barrelY" in weaponSection -> number(weapon, "barrelY")
                    "size" in weaponSection -> number(weapon, "size")
                    else -> number("attack", "turretSize")
                },
                if ("turnSpeed" in weaponSection) number(weapon, "turnSpeed") else number("attack", "turretTurnSpeed"),
                if ((heavy || water) && "turnSpeedAcceleration" !in weaponSection) 0.0
                    else if ((heavy || water) && signedNumber(weapon, "turnSpeedAcceleration") == -1.0) 0.0
                    else number(weapon, "turnSpeedAcceleration"),
                if ((heavy || water) && "image" in weaponSection) {
                    resolveReference(path, required(weapon, "image"), weapon, "image").also(validatePath)
                } else turretImage, turretScale,
                // Keep the existing ordinary adapter's omitted-field default; explicit values are per weapon.
                recoil = WeaponRecoil(if ("recoilOffset" in weaponSection) signedNumber(weapon, "recoilOffset") else if (heavy || water) 0.0 else -2.0,
                    if ("recoilOutTime" in weaponSection) number(weapon, "recoilOutTime") else 4.0,
                    if ("recoilReturnTime" in weaponSection) number(weapon, "recoilReturnTime") else 7.0),
                fireSound = if (hover) FireSoundProfile.HOVER else if (water) NavalContentFields.sound(path, weaponSection, weapon) else if (mech || air || stationary || heavy) null else FireSoundProfile.TANK,
                minimumRange = if ("limitingMinRange" in weaponSection) number(weapon, "limitingMinRange") else 0.0,
                maximumRange = if ("limitingRange" in weaponSection) number(weapon, "limitingRange") else null,
                canAttackLandUnits = optionalBoolean(weapon, "canAttackLandUnits", attackFlags.landDefault),
                canAttackFlyingUnits = optionalBoolean(weapon, "canAttackFlyingUnits", attackFlags.airDefault),
                canAttackUnderwaterUnits = optionalBoolean(weapon, "canAttackUnderwaterUnits", attackFlags.underwaterDefault),
                warmup = if ("warmup" in weaponSection) number(weapon, "warmup") else 0.0,
                warmupCallDownRate = if ("warmupCallDownRate" in weaponSection) number(weapon, "warmupCallDownRate") else 4.0,
                warmupNoReset = optionalBoolean(weapon, "warmupNoReset", false),
                warmupShootDelayTransfer = if ("warmupShootDelayTransfer" in weaponSection) number(weapon, "warmupShootDelayTransfer") else 0.0,
                canShoot = optionalBoolean(weapon, "canShoot", optionalBoolean(weapon, "canAttack", true)),
                aimMaxAngle = if ("canAttackMaxAngle" in weaponSection) number(weapon, "canAttackMaxAngle") else 5.0,
                attachedTo = weaponSection["attachedTo"], slave = optionalBoolean(weapon, "slave", false),
                linkDelayWithTurret = weaponSection["linkDelayWithTurret"],
                limitingAngle = weaponSection["limitingAngle"]?.let {
                    val value = signedNumber(weapon, "limitingAngle")
                    when {
                        value == -1.0 -> null
                        value < 0.0 -> invalid(ContentErrorCode.MALFORMED_SYNTAX, weapon, "limitingAngle",
                            reason = "Expected a nonnegative local arc or -1 to disable it")
                        else -> value
                    }
                },
                idleDirection = if ("idleDir" in weaponSection) signedNumber(weapon, "idleDir") else 0.0,
                barrelX = if ("barrelX" in weaponSection) signedNumber(weapon, "barrelX") else null,
                oddShotOffset = if ("barrelOffsetX_onOddShots" in weaponSection) signedNumber(weapon, "barrelOffsetX_onOddShots") else null,
                invisible = (heavy || water) && optionalBoolean(weapon, "invisible", false),
                imageOffsetX = if (heavy && "image_drawOffsetX" in weaponSection) signedNumber(weapon, "image_drawOffsetX") else 0.0,
                imageOffsetY = if (heavy && "image_drawOffsetY" in weaponSection) signedNumber(weapon, "image_drawOffsetY") else 0.0,
                idleDirectionReversing = idleDirectionReversing,
                condition = condition,
                landCondition = WeaponCondition.NOT_FLYING.takeIf { attackFlags.onlyWhenLanded })
        }
    }
}
