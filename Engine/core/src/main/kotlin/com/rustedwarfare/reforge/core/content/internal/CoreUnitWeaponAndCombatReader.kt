package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

/**
 * Projectile, turret/combat, point-defense, energy, income, and special combat ability readers extracted from
 * [CoreUnitContentReader].
 */
internal object CoreUnitWeaponAndCombatReader {
    private fun spriteKey(type: String, slot: String): String {
        val source = "${type.length}:$type$slot".toByteArray(Charsets.UTF_8)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(source)
        return "shot:" + digest.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    fun readProjectiles(reader: CoreUnitSectionReader): Map<String, ProjectileProfile> {
        val sections = reader.sections
        val interceptorProjectileNames = sections.entries
            .filter { (sec, vals) ->
                sec.startsWith("turret_") &&
                    (vals.containsKey("interceptProjectiles_withTags") || vals.containsKey("interceptProjectiles_andUnderDistance"))
            }
            .mapNotNull { (_, vals) -> vals["projectile"] }
            .toSet()

        val rawProjectiles = sections.keys.filter { it.startsWith("projectile_") }.associateWith { section ->
            readSingleProjectile(reader, section, interceptorProjectileNames)
        }
        if (reader.native && rawProjectiles.isEmpty() && sections.keys.any { it.startsWith("turret_") })
            return mapOf("projectile_1" to ProjectileProfile(10.0,0.0,5.0))
        return rawProjectiles.mapValues { (section, profile) ->
            val projKey = section.removePrefix("projectile_")
            val next = sections[section]?.get("spawnProjectilesOnEndOfLife")
            val isPayloadStage = !reader.native && reader.resolveSpawnPayloadUnit(projKey) != null
            if (!reader.native && !isPayloadStage && profile.steering != null && !profile.supportsExpirySteering()) {
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, "turnSpeed", reason = "Projectile steering requires an ordinary direct projectile")
            }
            if (profile.damageModifiers.effects != null || isPayloadStage || next == null || next.equals("NONE", ignoreCase = true)) profile else {
                val target = "projectile_$next"
                val resolved = rawProjectiles[target]
                if (target == section || resolved == null ||
                    sections[target]?.get("spawnProjectilesOnEndOfLife")?.let { !it.equals("NONE", ignoreCase = true) } == true ||
                    !profile.supportsExpirySteering() || !resolved.isTerminalExpiryPayload()
                ) {
                    reader.invalid(ContentErrorCode.BAD_REFERENCE, section, "spawnProjectilesOnEndOfLife", next, "Expected a terminal payload projectile in the same unit")
                }
                profile.copy(endOfLife = resolved)
            }
        }
    }

    private fun readSingleProjectile(
        reader: CoreUnitSectionReader,
        section: String,
        interceptorProjectileNames: Set<String>,
    ): ProjectileProfile {
        val sections = reader.sections
        val projKey = section.removePrefix("projectile_")
        val isInterceptorProj = projKey in interceptorProjectileNames
        val targetGround = reader.optionalBoolean(section, "targetGround", false)
        val isFlame = reader.optionalBoolean(section, "flameWeapon", false)
        val areaDamage = sections[section]?.get("areaDamage")?.let { reader.number(section, "areaDamage",signed=reader.native).toFloat() }
        val areaRadius = sections[section]?.get("areaRadius")?.let { reader.number(section, "areaRadius", positive = !reader.native).toFloat() }
        val hasPayloadSpawnChain = !reader.native && reader.resolveSpawnPayloadUnit(projKey) != null
        val ground = if (targetGround && !isInterceptorProj && !hasPayloadSpawnChain && areaDamage != null && areaRadius != null) {
            GroundProjectileProfile(
                areaDamage = areaDamage,
                areaRadius = areaRadius,
                spread = reader.number(section, "targetGroundSpread", 0.0).toFloat(),
                initialVerticalSpeed = reader.number(section, "initialUnguidedSpeedHeight", 0.0, signed = reader.native).toFloat(),
                gravity = reader.number(section, "gravity", 0.0).toFloat(),
                trueGravity = reader.number(section, "trueGravity", 0.0).toFloat(),
                speedSpread = reader.number(section, "speedSpread", 0.0).toFloat(),
                resolveAtSnapshot = isFlame,
            )
        } else null
        val splash = if (!targetGround && areaDamage != null && areaRadius != null) {
            OrdinarySplashProfile(areaDamage, areaRadius)
        } else null
        val accel = sections[section]?.get("targetSpeed")?.let {
            LinearProjectileAcceleration(
                reader.number(section, "targetSpeed", positive = !reader.native, signed = reader.native),
                reader.number(section, "targetSpeedAcceleration", 0.1, positive = !reader.native, signed = reader.native),
            )
        }
        val ballistic = if (reader.optionalBoolean(section, "ballistic", false)) {
            CustomBallisticProfile(
                reader.number(section, "ballistic_delaymove_height", 0.0, signed = reader.native).toFloat(),
                reader.number(section, "ballistic_height", 0.0, signed = true).toFloat(),
            ).takeUnless { arc ->
                val flat = reader.native && arc.apex == 0f && arc.delayMoveHeight == 0f &&
                    reader.optionalBoolean(section,"instant",false)
                if (flat) reader.visualFallback(section,"ballistic","Zero-height instant shot has no flight interval")
                flat
            }
        } else null
        val beam = if (listOf("beamImage", "beamStartImage", "beamEndImage").any { sections[section]?.containsKey(it) == true }) {
            val shaft = checkNotNull(reader.resolveImage(section,"beamImage"))
            fun cap(key: String) = reader.resolveImage(section,key,optional=reader.native)
                ?: checkNotNull(SharedProceduralSprites.resolve("SHARED:blank.png"))
            BeamProfile(shaft,cap("beamStartImage"),cap("beamEndImage"))
        } else null
        fun multiplier(vararg keys: String): Double {
            val chosen = keys.firstOrNull { sections[section]?.containsKey(it) == true } ?: return 1.0
            return reader.number(section, chosen, signed = reader.native && chosen.startsWith("shieldDef"))
        }
        val shieldMul = multiplier("shieldDamageMultiplier", "shieldDamage")
        val shieldDeflMul = multiplier("shieldDefection", "shieldDefectionMultiplier", "shieldDeflectionMultiplier")
        val buildingMul = multiplier("buildingDamageMultiplier", "buildingDamage")
        val hitSound = reader.resolveSound(section, "hit_sound", "hit_sound_event", "hit_sound_vol")
        val projImagePath = reader.resolveImage(section, "image", optional = true)
        val projDrawType = sections[section]?.get("drawType")?.toIntOrNull()
        val projDrawSize = sections[section]?.get("drawSize")?.toFloatOrNull()
        val projColor = sections[section]?.get("color")
        val projFrame = sections[section]?.get("frame")?.toIntOrNull()
        val projLargeHit = reader.optionalBoolean(section, "largeHitEffect", false)
        val visual = if (projImagePath != null || projDrawType != null || projDrawSize != null ||
            projColor != null || projFrame != null || projLargeHit
        ) {
            ProjectileVisualDescriptor(
                key = projKey,
                imagePath = projImagePath,
                imageKey = projImagePath?.let { spriteKey(reader.required("core", "name"), projKey) },
                drawType = projDrawType,
                drawSize = projDrawSize,
                color = projColor,
                frame = projFrame,
                largeHitEffect = projLargeHit,
            )
        } else null
        val dpRaw = sections[section]?.get("deflectionPower")?.let {
            reader.number(section, "deflectionPower", signed = true)
        }
        val nonDeflectable = dpRaw != null && dpRaw < 0.0
        val deflectionHealth = if (dpRaw != null && dpRaw > 0.0) dpRaw.toFloat() else 1f
        val turnRate = sections[section]?.get("turnSpeed")?.let {
            reader.number(section, "turnSpeed").also { v ->
                if (!reader.native && v > 360.0) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, section, "turnSpeed", v.toString(), "Expected turn rate in 0..360")
            }
        }
        val nearTurnRate = sections[section]?.get("turnSpeedWhenNear")?.let {
            reader.number(section, "turnSpeedWhenNear").also { v ->
                if (!reader.native && v > 360.0) reader.invalid(ContentErrorCode.MALFORMED_SYNTAX, section, "turnSpeedWhenNear", v.toString(), "Expected turn rate in 0..360")
            }
        }
        val steering = if (turnRate == null && nearTurnRate == null) null else ProjectileSteering(turnRate ?: -1.0, nearTurnRate)
        val projLife = if (reader.native && sections[section]?.get("life")?.endsWith('s') == true)
            reader.parseTimeTicks(section,"life") else reader.number(section, "life", 60.0, positive = !reader.native && !hasPayloadSpawnChain)
        return ProjectileProfile(
            directDamage = reader.number(section, "directDamage", 0.0, signed = reader.native),
            life = projLife,
            speed = reader.number(section, "speed", if (hasPayloadSpawnChain) 5.0 else 1.0, signed = reader.native),
            instant = reader.optionalBoolean(section, "instant", false),
            nonDeflectable = nonDeflectable,
            deflectionHealth = deflectionHealth,
            ground = ground,
            acceleration = accel,
            splash = splash,
            retargetOnDeath = reader.optionalBoolean(section, "autoTargetingOnDeadTarget", false),
            ballistic = ballistic,
            lightning = reader.optionalBoolean(section, "lightingEffect", false),
            damageModifiers = ProjectileDamageModifiers(
                shieldDamage = shieldMul,
                shieldDeflection = shieldDeflMul,
                building = buildingMul,
                piercing = ModCombatReader.aliased(reader, section, "armourIgnoreAmount", 0.0),
                effects = ModCombatReader.impact(reader, section, hasPayloadSpawnChain),
            ),
            beam = beam,
            flame = reader.optionalBoolean(section, "flameWeapon", false),
            hitSound = hitSound,
            appearance = visual,
            laserEffect = reader.optionalBoolean(section, "laserEffect", false),
            instantReuseLast = reader.optionalBoolean(section, "instantReuseLast", false),
            steering = if (hasPayloadSpawnChain) null else steering,
        )
    }

    fun readCombatProfile(
        reader: CoreUnitSectionReader,
        weaponSections: List<String>,
        projectiles: Map<String, ProjectileProfile>,
        maxHp: Double,
        turretImage: Path?,
        deadImage: Path?,
        turretScale: Double,
        isAttachmentModule: Boolean,
        isNautilusTransport: Boolean,
    ): CombatProfile? {
        val sections = reader.sections
        val isModuleOnlyUtilityWeapons = isAttachmentModule && weaponSections.isNotEmpty() && weaponSections.all { w ->
            val sec = sections[w] ?: emptyMap()
            sec.containsKey("interceptProjectiles_withTags") ||
                sec.containsKey("interceptProjectiles_andUnderDistance") ||
                sec.containsKey("laserDefenceEnergyUse") ||
                sec["canShoot"] == "false"
        }
        val canAttack = reader.optionalBoolean("attack", "canAttack", weaponSections.isNotEmpty())
        val nanoOnly = reader.native && !canAttack && weaponSections.any {
            reader.optionalBoolean(it,"isMainNanoTurret",false) ||
                sections["core"]?.get("mainNanoTurret") == it.removePrefix("turret_")
        }
        val intercept = reader.native && weaponSections.any { "interceptProjectiles_withTags" in sections.getValue(it) }
        val scripted = reader.native && (reader.sections["core"]?.containsKey("fireTurretXAtSelfOnDeath") == true ||
            reader.scriptedFire)
        if ((!canAttack && !nanoOnly || isModuleOnlyUtilityWeapons) && !intercept && !scripted || weaponSections.isEmpty()) return null

        val (attackDefaultLand, attackDefaultLandCondition) = parseLandAttack(reader, "attack", true, null)
        val attackDefaultAir = OrdnanceReader.category(reader,"attack", "canAttackFlyingUnits", false)
        val attackDefaultSub = OrdnanceReader.category(reader,"attack", "canAttackUnderwaterUnits", false)
        val defaultTurretSize = reader.number("attack", "turretSize", 0.0, signed = reader.native)
        val defaultTurnSpeed = reader.number("attack", "turretTurnSpeed", 5.0)
        val defaultRange = reader.number("attack", "maxAttackRange", 140.0, positive = !reader.native)
        val defaultDelay = reader.parseTimeTicks("attack", "shootDelay", 60.0)

        val main = sections["attack"]?.get("setMainTurretAs")
        if (main != null && "turret_$main" !in weaponSections)
            reader.invalid(ContentErrorCode.BAD_REFERENCE, "attack", "setMainTurretAs", main, "Unknown main turret")
        val ordered = if (main == null) weaponSections else weaponSections.sortedBy { it != "turret_$main" }
        val mounts = ordered.mapIndexed { index, w ->
            readNamedWeapon(
                reader = reader,
                w = w,
                index = index,
                projectiles = projectiles,
                turretImage = turretImage,
                turretScale = turretScale,
                isAttachmentModule = isAttachmentModule,
                attackDefaultLand = attackDefaultLand,
                attackDefaultLandCondition = attackDefaultLandCondition,
                attackDefaultAir = attackDefaultAir,
                attackDefaultSub = attackDefaultSub,
                defaultTurretSize = defaultTurretSize,
                defaultTurnSpeed = defaultTurnSpeed,
                defaultDelay = defaultDelay,
            )
        }
        val mountByName = mounts.associateBy { it.name }
        when (val issue = ContentSetValidator.validateWeaponDelayLinks(mounts, mountByName, reader.native)) {
            is WeaponDelayLinkIssue.UnknownTarget ->
                reader.invalid(ContentErrorCode.BAD_REFERENCE, "turret_${issue.weaponName}", "linkDelayWithTurret", issue.targetName, "Unknown linked weapon '${issue.targetName}'")
            is WeaponDelayLinkIssue.CyclicLink ->
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, "turret_${issue.weaponName}", "linkDelayWithTurret", issue.firstLink, "Cyclic linkDelayWithTurret reference")
            null -> Unit
        }
        val primary = mounts.first()
        val primaryActive = if (!primary.canShoot) mounts.firstOrNull { it.canShoot } ?: primary else primary
        val useAttackDefaults = isAttachmentModule || (!primary.canShoot && mounts.size > 1 && sections["attack"]?.containsKey("turretSize") == true)
        return CombatProfile(
            maxHp = maxHp,
            attackRange = defaultRange,
            shootDelay = if (useAttackDefaults) defaultDelay else primary.shootDelay,
            turretSize = if (useAttackDefaults) defaultTurretSize else primary.turretSize,
            turretTurnSpeed = if (useAttackDefaults) defaultTurnSpeed else primary.turnSpeed,
            turretTurnAcceleration = primary.turnAcceleration,
            projectile = if (isNautilusTransport) primaryActive.projectile else primary.projectile,
            turretImagePath = turretImage,
            deadImagePath = deadImage,
            turretImageScale = turretScale,
            mount = if (isAttachmentModule || isNautilusTransport || (!primary.canShoot && mounts.size == 1)) TurretMount() else primary.mount,
            recoil = if (isAttachmentModule || isNautilusTransport) primary.recoil else if (!primary.canShoot && mounts.size > 1) primaryActive.recoil else primary.recoil,
            idleSweep = primary.idleSweep,
            fireSound = if (isAttachmentModule) null else primary.fireSound,
            namedWeapons = WeaponCatalog(mounts),
            multiTargeting = reader.optionalBoolean("attack", "turretMultiTargeting", false),
            rotateWithBody = reader.optionalBoolean("attack", "turretRotateWithBody", true),
            energyUsage = primary.energyUsage,
        )
    }

    private fun parseLandAttack(
        reader: CoreUnitSectionReader,
        section: String,
        defaultFlag: Boolean,
        defaultCond: WeaponCondition?,
    ): Pair<Boolean, WeaponCondition?> {
        val raw = reader.sections[section]?.get("canAttackLandUnits")?.trim() ?: return defaultFlag to defaultCond
        return when (raw) {
            "true" -> true to null
            "false" -> false to null
            "NOT_FLYING", "if not self.flying", "not self.flying" -> true to WeaponCondition.NOT_FLYING
            else -> if (reader.native) OrdnanceReader.category(reader,section,"canAttackLandUnits",defaultFlag) to null
            else reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, section, "canAttackLandUnits", raw, "Expected boolean or flying condition")
        }
    }

    private fun readNamedWeapon(
        reader: CoreUnitSectionReader,
        w: String,
        index: Int,
        projectiles: Map<String, ProjectileProfile>,
        turretImage: Path?,
        turretScale: Double,
        isAttachmentModule: Boolean,
        attackDefaultLand: Boolean,
        attackDefaultLandCondition: WeaponCondition?,
        attackDefaultAir: Boolean,
        attackDefaultSub: Boolean,
        defaultTurretSize: Double,
        defaultTurnSpeed: Double,
        defaultDelay: Double,
    ): NamedWeaponDefinition {
        val sections = reader.sections
        val isNanoTurret = reader.optionalBoolean(w, "isMainNanoTurret", false) ||
            reader.native && sections["core"]?.get("mainNanoTurret") == w.removePrefix("turret_")
        val declaredProjName = sections[w]?.get("projectile")?.let { name ->
            if (!reader.native || "projectile_$name" in projectiles) name else
                projectiles.keys.singleOrNull { it.equals("projectile_$name",true) }?.substringAfter('_') ?: name
        }
        val projName: String
        val proj: ProjectileProfile
        if (declaredProjName == null && (isNanoTurret || reader.native && projectiles.isEmpty() &&
                !reader.optionalBoolean(w,"canShoot",reader.optionalBoolean(w,"canAttack","laserDefenceEnergyUse" !in sections.getValue(w))))) {
            projName = "inert"
            proj = ProjectileProfile(0.0, 1.0, 1.0)
        } else {
            projName = declaredProjName ?: projectiles.keys.firstOrNull()?.removePrefix("projectile_")
                ?: reader.invalid(ContentErrorCode.MISSING_REQUIRED_FIELD, w, "projectile", reason = "Weapon missing projectile")
            proj = projectiles["projectile_$projName"]
                ?: reader.invalid(ContentErrorCode.BAD_REFERENCE, w, "projectile", projName, "Unknown projectile '$projName'")
        }
        val delay = when {
            sections[w]?.containsKey("delay") == true -> reader.parseTimeTicks(w, "delay")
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
                else -> if (reader.native) null else reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "canAttackCondition", rawCond, "Unsupported weapon condition")
            }
        }
        val interception = if (sections[w]?.containsKey("interceptProjectiles_withTags") == true ||
            sections[w]?.containsKey("interceptProjectiles_andUnderDistance") == true
        ) {
            val tag = sections[w]?.get("interceptProjectiles_withTags")?.trim()
            if (!reader.native && tag != null && tag != "nuke") {
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "interceptProjectiles_withTags", tag, "Unsupported interception tag '$tag'")
            }
            val tags = if (reader.native) (tag ?: "nuke").lowercase().split(',').map(String::trim).toSet() else emptySet()
            val profile = ProjectileInterceptionProfile(
                landingRange = reader.number(w,"interceptProjectiles_andTargetingGroundUnderDistance",
                    if (reader.native) 1e9 else 500.0,positive=true).toFloat(),
                trackingRange = reader.number(w,"interceptProjectiles_andUnderDistance",1100.0,positive=!reader.native).toFloat(),
                minimumHeight = reader.number(w,"interceptProjectiles_andOverHeight",if (reader.native) -1e9 else 50.0,signed=reader.native).toFloat(),
                tags = tags)
            if ("" in tags || !profile.isValid())
                reader.invalid(ContentErrorCode.BAD_REFERENCE,w,"interceptProjectiles_withTags",tag,"Invalid interception settings")
            profile
        } else null
        val fireSound = if (interception != null && sections[w]?.get("shoot_sound_event") == null && sections[w]?.get("canShoot") == "false") {
            null
        } else {
            reader.resolveSound(w, "shoot_sound", "shoot_sound_event", "shoot_sound_vol", "shoot_sound_pitch_min", "shoot_sound_pitch_max")
        }
        val hasLaserPd = sections[w]?.containsKey("laserDefenceEnergyUse") == true
        val (weaponLandAttack, landCondition) = if (isNanoTurret && sections[w]?.containsKey("canAttackLandUnits") != true) {
            false to null
        } else {
            parseLandAttack(reader, w, attackDefaultLand, attackDefaultLandCondition)
        }
        val rawImage = sections[w]?.get("image")
        val weaponImage = when {
            rawImage != null && rawImage.equals("NONE", ignoreCase = true) -> null
            rawImage != null -> reader.resolveImage(w, "image", optional = true)
            isAttachmentModule && index > 0 -> null
            else -> turretImage
        }
        return NamedWeaponDefinition(
            name = w.removePrefix("turret_"),
            projectileName = projName,
            projectile = proj,
            mount = TurretMount(reader.number(w, "x", 0.0, signed = true), reader.number(w, "y", 0.0, signed = true)),
            shootDelay = delay,
            turretSize = reader.number(w, "size", reader.number(w, "barrelY", defaultTurretSize, signed = reader.native), signed = reader.native),
            turnSpeed = reader.number(w, "turnSpeed", defaultTurnSpeed),
            turnAcceleration = reader.number(w, "turnSpeedAcceleration", 0.0),
            imagePath = weaponImage,
            imageScale = turretScale,
            recoil = WeaponRecoil(
                reader.number(w, "recoilOffset", -2.0, signed = true),
                if (reader.native) reader.parseTimeTicks(w,"recoilOutTime",4.0) else reader.number(w, "recoilOutTime", 4.0, positive = true),
                if (reader.native) reader.parseTimeTicks(w,"recoilReturnTime",7.0) else reader.number(w, "recoilReturnTime", 7.0, positive = true),
            ),
            fireSound = fireSound,
            minimumRange = reader.number(w, "limitingMinRange", 0.0),
            maximumRange = if (sections[w]?.get("canShoot") == "false" && sections[w]?.containsKey("limitingRange") == true &&
                sections.values.any { it["fireTurretXAtGround"] == w.removePrefix("turret_") }
            ) null else sections[w]?.get("limitingRange")?.let { reader.number(w, "limitingRange", positive = !reader.native) },
            canAttackLandUnits = weaponLandAttack,
            canAttackFlyingUnits = OrdnanceReader.category(reader,w, "canAttackFlyingUnits", if (isNanoTurret) false else attackDefaultAir),
            canAttackUnderwaterUnits = OrdnanceReader.category(reader,w, "canAttackUnderwaterUnits", if (isNanoTurret) false else attackDefaultSub),
            warmup = if (reader.native) reader.parseTimeTicks(w,"warmup",0.0) else reader.number(w, "warmup", 0.0),
            warmupCallDownRate = reader.number(w, "warmupCallDownRate", 4.0, signed = reader.native),
            warmupNoReset = reader.optionalBoolean(w, "warmupNoReset", false),
            warmupShootDelayTransfer = reader.number(w, "warmupShootDelayTransfer", 0.0, signed = reader.native),
            canShoot = (!reader.native || reader.optionalBoolean("attack","canAttack",true)) && reader.optionalBoolean(w, "canShoot", reader.optionalBoolean(w, "canAttack", !isNanoTurret && interception == null && !hasLaserPd)),
            resetTurret = reader.optionalBoolean(w, "shouldResetTurret", true),
            aimMaxAngle = reader.number(w, "canAttackMaxAngle", 5.0),
            attachedTo = sections[w]?.get("attachedTo"),
            slave = reader.optionalBoolean(w, "slave", false),
            linkDelayWithTurret = sections[w]?.get("linkDelayWithTurret"),
            limitingAngle = sections[w]?.get("limitingAngle")?.let { reader.number(w, "limitingAngle", signed = true).takeIf { v -> v >= 0.0 } },
            idleDirection = reader.number(w, "idleDir", 0.0, signed = true),
            barrelX = sections[w]?.get("barrelX")?.let { reader.number(w, "barrelX", signed = true) }
                ?: if (isAttachmentModule) 0.0 else null,
            oddShotOffset = sections[w]?.get("barrelOffsetX_onOddShots")?.let { reader.number(w, "barrelOffsetX_onOddShots", signed = true) },
            invisible = if (reader.native && sections[w]?.get("invisible")?.startsWith("if ",true) == true) {
                ContentPackReadSession.current()?.noteTranslation(w,"invisible","Dynamic turret visibility is unavailable. Showing the turret.")
                false
            } else reader.optionalBoolean(w, "invisible", false),
            imageOffsetX = reader.number(w, "image_drawOffsetX", 0.0, signed = true),
            imageOffsetY = reader.number(w, "image_drawOffsetY", 0.0, signed = true),
            idleDirectionReversing = sections[w]?.get("idleDirReversing")?.let { reader.number(w, "idleDirReversing", signed = true) },
            energyUsage = reader.number(w, "energyUsage", 0.0).toFloat(),
            idleSweep = sections[w]?.get("idleSweepAngle")?.takeUnless { reader.native && it.toDoubleOrNull() == 0.0 }?.let {
                IdleSweepProfile(
                    angle = reader.number(w, "idleSweepAngle", 0.0),
                    delay = reader.number(w, "idleSweepDelay", 0.0).toFloat(),
                    speedFactor = reader.number(w, "idleSweepSpeed", 0.0).toFloat(),
                    randomAngle = reader.number(w, "idleSweepAddRandomAngle", 0.0),
                    randomDelayExclusive = reader.integer(w, "idleSweepAddRandomDelay", 1),
                    onlyWhenStationary = sections[w]?.get("idleSweepCondition")?.trim() == "if not self.isMoving()",
                )
            },
            interception = interception,
            condition = condition,
            landCondition = landCondition,
            firing = OrdnanceReader.firing(reader, w, if (condition == null) OrdnanceReader.condition(reader,w,"canAttackCondition") else null),
            chargeEffectImagePath = reader.resolveImage(w, "chargeEffectImage", optional = true),
        )
    }

    fun readDeathExplosion(reader: CoreUnitSectionReader): DeathExplosionProfile? =
        DeathExplosionContent.read(reader.path, reader.loaded) ?: if (reader.optionalBoolean("core", "nukeOnDeath", false)) {
            DeathExplosionProfile(
                damage = reader.number("core", "nukeOnDeathDamage", if (reader.native) 5400.0 else null, positive = !reader.native).toFloat(),
                radius = reader.number("core", "nukeOnDeathRange", if (reader.native) 250.0 else null, positive = !reader.native).toFloat(),
                expandTime = 75f,
                nuclear = true,
            )
        } else null

    fun readIsRepairBayAbility(reader: CoreUnitSectionReader): Boolean {
        val repairBayAbility = reader.sections.entries.filter { (sec, vals) -> sec.startsWith("ability_") && vals["type"] == "repairBay" }
        if (repairBayAbility.size > 1) {
            reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, repairBayAbility.last().key, "type", "repairBay", "Expected at most one repairBay ability")
        }
        return repairBayAbility.singleOrNull()?.let { (sec, vals) ->
            val extra = vals.keys - setOf("type")
            if (extra.isNotEmpty()) reader.invalid(ContentErrorCode.UNSUPPORTED_FIELD, sec, extra.first(), vals[extra.first()], "Unsupported repairBay parameter")
            true
        } ?: false
    }

    fun readNuclearSiloKind(reader: CoreUnitSectionReader): NuclearSiloKind? {
        val siloAbilities = reader.sections.entries.filter { (sec, vals) -> sec.startsWith("ability_") && vals["type"] == "nuclearSilo" }
        if (siloAbilities.size > 1) {
            reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, siloAbilities.last().key, "type", "nuclearSilo", "Expected at most one nuclearSilo ability")
        }
        return siloAbilities.singleOrNull()?.let { (sec, vals) ->
            val extra = vals.keys - setOf("type", "ordnanceRole")
            if (extra.isNotEmpty()) reader.invalid(ContentErrorCode.UNSUPPORTED_FIELD, sec, extra.first(), vals[extra.first()], "Unsupported nuclearSilo parameter")
            val rawRole = vals["ordnanceRole"]?.trim()
            NuclearSiloKind.entries.firstOrNull { it.name.equals(rawRole, ignoreCase = true) }
                ?: reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, sec, "ordnanceRole", rawRole, "Expected nuclearSilo ordnanceRole launcher or interceptor")
        }
    }

    fun readEnergyProfile(reader: CoreUnitSectionReader): EnergyProfile? =
        reader.sections["core"]?.takeIf { core ->
            "energyMax" in core || reader.native && reader.sections.any { (key,row) ->
                key.startsWith("turret_") && (row["energyUsage"]?.toDoubleOrNull() ?: 0.0) > 0
            }
        }?.let {
            val regen = reader.number("core", "energyRegen", 0.0, signed = true)
            val needsFull = reader.optionalBoolean("core", "energyNeedsToRechargeToFull", false)
            val rechargeRegen = if (reader.sections["core"]?.containsKey("energyRegenWhenRecharging") == true) {
                reader.number("core", "energyRegenWhenRecharging", 0.0, signed = !needsFull)
            } else if (needsFull) {
                maxOf(0.0, regen)
            } else {
                regen
            }
            EnergyProfile(
                maximum = reader.number("core", "energyMax", 0.0, positive = !reader.native).toFloat(),
                regeneration = regen.toFloat(),
                rechargingRegeneration = rechargeRegen.toFloat(),
                needsFullRecharge = needsFull,
                dieOnZero = reader.optionalBoolean("core", "dieOnZeroEnergy", false),
            )
        }

    fun readIncomeProfile(reader: CoreUnitSectionReader): IncomeProfile? =
        reader.sections["core"]?.get("generation_credits")?.let {
            IncomeProfile(
                period = reader.number("core", "generation_delay", 40.0, positive = true).toFloat(),
                credits = reader.number("core", "generation_credits", 0.0).toFloat(),
            )
        } ?: reader.sections["core"]?.get("generation_resources")?.removePrefix("credits=")?.toFloatOrNull()?.let { credits ->
            IncomeProfile(40f, credits)
        }

    fun readPointDefense(
        reader: CoreUnitSectionReader,
        weaponSections: List<String>,
        energy: EnergyProfile?,
        isAttachmentModule: Boolean,
    ): PointDefenseProfile? {
        val sections = reader.sections
        val defenseEnergySec = sections["defenseEnergy"]
        val turretLaserPd = weaponSections.mapNotNull { w ->
            val sec = sections[w] ?: return@mapNotNull null
            if (!sec.containsKey("laserDefenceEnergyUse")) return@mapNotNull null
            if (!reader.native && sec.containsKey("canAttackCondition")) {
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "canAttackCondition", sec["canAttackCondition"], "Point defense turret does not support canAttackCondition")
            }
            val pdEnergyUsage = reader.number(w, "energyUsage", 0.0).toFloat()
            if (pdEnergyUsage > 0f && energy == null) {
                reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, w, "energyUsage", sec["energyUsage"], "Point defense turret with energyUsage requires unit energy storage")
            }
            val defaultRange = sections["attack"]?.get("maxAttackRange")?.let { reader.number("attack", "maxAttackRange", positive = !reader.native) } ?: 140.0
            val recharge = if (defenseEnergySec != null) reader.number("defenseEnergy", "energyRegen", 0.01, positive = true).toFloat() else 0.01f
            val initialEnergy = if (defenseEnergySec != null) reader.number("defenseEnergy", "energyMax", 1.0, positive = true).toFloat() else 1f
            val isAttachedModulePd = isAttachmentModule && defenseEnergySec != null
            val cost = reader.number(w, "laserDefenceEnergyUse", 0.05).toFloat()
            val range = reader.number(w, "limitingRange", defaultRange, positive = !reader.native)
            if (!cost.isFinite() || !(range * range).isFinite() || !pdEnergyUsage.isFinite())
                reader.invalid(ContentErrorCode.BAD_REFERENCE, w, "laserDefenceEnergyUse", reason = "Defense parameters out of bounds")
            PointDefenseProfile(
                range = range,
                muzzleOffsetX = reader.number(w, "x", 0.0, signed = true),
                muzzleOffsetY = reader.number(w, "y", 0.0, signed = true),
                recharge = recharge,
                cost = cost,
                initialEnergy = initialEnergy,
                attachedBarrel = if (isAttachedModulePd) 1.0 else null,
                authored = !isAttachedModulePd,
                fireSound = reader.resolveSound(w, "shoot_sound", "shoot_sound_event", "shoot_sound_vol"),
                energyUsage = if (reader.native && energy != null) cost else pdEnergyUsage,
            ) to OrdnanceReader.condition(reader,w,"canAttackCondition")
        }
        val abilityPointDefense = PointDefenseContent.read(reader.path, reader.loaded)
        if (abilityPointDefense != null && turretLaserPd.isNotEmpty()) {
            reader.invalid(ContentErrorCode.IDENTITY_CONFLICT, weaponSections.first(), "laserDefenceEnergyUse", reason = "Declare point defense either via abilities or a laserDefenceEnergyUse turret")
        }
        if (reader.native && turretLaserPd.isNotEmpty()) {
            return turretLaserPd.first().first.copy(battery = DefenseBattery(turretLaserPd))
        }
        if (turretLaserPd.size > 1) {
            reader.invalid(ContentErrorCode.UNSUPPORTED_FEATURE, weaponSections.last(), "laserDefenceEnergyUse", reason = "At most one built-in point defense turret is supported")
        }
        return abilityPointDefense ?: turretLaserPd.singleOrNull()?.first
    }
}
