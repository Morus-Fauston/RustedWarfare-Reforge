package com.rustedwarfare.reforge.core.content

import java.nio.file.Path
import java.util.Collections

data class AttachmentSlotDefinition(val number: Int, val x: Double, val y: Double, val idleHeading: Double,
    val initialTypeId: String, val policy: MountPolicy? = null)

data class MountPolicy(
    val keep: Boolean = false, val attackable: Boolean = false, val redirect: Boolean = false,
    val shieldOnly: Boolean = false, val lock: Boolean = false, val rotate: Boolean = true,
    val reset: Boolean = false, val prioritize: Boolean = false, val transported: Boolean = false,
    val bottom: Boolean = false, val top: Boolean = false, val lockLegs: Boolean = false,
    val detach: Boolean = false, val incomplete: Boolean = false, val show: String? = null,
    val always: Boolean = false, val only: Boolean = false, val keepTeam: Boolean = false,
    val unselectable: Boolean = true, val untargetable: Boolean = false, val canAttack: Boolean = true,
    val name: String = "", val visible: Boolean = true, val height: Double = 0.0, val unloadHere: Boolean = false,
    val keepMovement: Boolean = false, val fillVacancy: Boolean = false,
    val hostile: Boolean = false, val grants: Map<String,Double> = emptyMap(),
)

data class AttachmentOffsetAction(val slot: Int, val x: Double, val y: Double)

class AttachmentLayout(slots: List<AttachmentSlotDefinition>, val slotImagePath: Path?,
                       offsetActions: Map<String, AttachmentOffsetAction> = emptyMap()) {
    val generic = slots.any { it.policy != null }
    val slots: List<AttachmentSlotDefinition> = Collections.unmodifiableList(ArrayList(slots))
    val offsetActions: Map<String, AttachmentOffsetAction> = Collections.unmodifiableMap(LinkedHashMap(offsetActions))
}

data class AttachmentInstall(val action: String, val targetTypeId: String, val cost: Long)

data class AttachmentUpgrade(val action: String, val targetTypeId: String, val cost: Long, val ticks: Float)

data class AttachmentRemoval(val targetTypeId: String, val refund: Long, val ticks: Float)

sealed interface AttachmentAutomaticAction {
    data class RestoreParentShield(val amount: Float) : AttachmentAutomaticAction
    data class ConvertWhenBuilt(val targetTypeId: String) : AttachmentAutomaticAction
}

/** Replacement speed contributions are selected by priority, then by attachment slot. */
data class AttachmentSpeed(val maximum: Double, val priority: Int, val readyOnly: Boolean) {
    internal fun isValid(): Boolean = maximum.isFinite() && maximum > 0.0 && priority > 0
}

class AttachmentModuleProfile(
    val empty: Boolean,
    val selfBuildRate: Float = 0f,
    installs: List<AttachmentInstall> = emptyList(),
    val cancel: AttachmentRemoval? = null,
    val reclaim: AttachmentRemoval? = null,
    upgrades: List<AttachmentUpgrade> = emptyList(),
    val automaticAction: AttachmentAutomaticAction? = null,
    val parentSpeed: AttachmentSpeed? = null,
    val parentBlink: BlinkProfile? = null,
    val interception: ProjectileInterceptionProfile? = null,
) {
    val installs: List<AttachmentInstall> = Collections.unmodifiableList(ArrayList(installs))
    val upgrades: List<AttachmentUpgrade> = Collections.unmodifiableList(ArrayList(upgrades))
}

internal object ModularSpiderRules {
    const val ID = "modularSpider"
    const val EMPTY = "modularSpider_emptySlot"
    const val MOUNTED_RADIUS = 15.0
    const val GUN = "modularSpider_gunturret"
    const val LASER = "modularSpider_smallgunturret"
    const val ANTI_AIR = "modularSpider_antiair"
    const val LIGHTNING = "modularSpider_lightning"
    const val ARTILLERY = "modularSpider_artillery"
    const val FABRICATOR = "modularSpider_fabricator"
    const val FABRICATOR_T2 = "modularSpider_fabricatorT2"
    const val SHIELD = "modularSpider_shieldGen"
    const val SPEED_INCOMPLETE = "modularSpider_speedIncomplete"
    const val SPEED = "modularSpider_speed"
    const val LASER_DEFENSE = "modularSpider_laserdefense"
    const val ANTI_NUKE = "modularSpider_antinuke"
    const val BLINK = "modularSpider_blink"
    val installs = listOf(
        AttachmentInstall("buildGun", GUN, 2000L),
        AttachmentInstall("buildSmallLaser", LASER, 700L),
        AttachmentInstall("buildAntiair", ANTI_AIR, 2000L),
        AttachmentInstall("buildLightning", LIGHTNING, 6000L),
        AttachmentInstall("buildArtillery", ARTILLERY, 5000L),
        AttachmentInstall("buildFabricator", FABRICATOR, 3000L),
        AttachmentInstall("buildShieldGen", SHIELD, 6000L),
        AttachmentInstall("buildSpeed", SPEED_INCOMPLETE, 6000L),
        AttachmentInstall("buildLaserdefense", LASER_DEFENSE, 3000L),
        AttachmentInstall("buildAntinuke", ANTI_NUKE, 7000L),
        AttachmentInstall("buildBlink", BLINK, 15000L),
    )

    fun authoredModuleId(id: String): Boolean = id.matches(com.rustedwarfare.reforge.core.content.internal.ContentPatterns.LOWER_ID_REGEX) && !isModuleId(id) && id != ID

    val slots = listOf(
        AttachmentSlotDefinition(1, -11.0, 32.0, 0.0, EMPTY),
        AttachmentSlotDefinition(2, 11.0, 32.0, 0.0, EMPTY),
        AttachmentSlotDefinition(3, -11.0, 6.0, -90.0, EMPTY),
        AttachmentSlotDefinition(4, 11.0, 6.0, 90.0, EMPTY),
        AttachmentSlotDefinition(5, -10.0, -20.0, 180.0, EMPTY),
        AttachmentSlotDefinition(6, 11.0, -20.0, 180.0, EMPTY),
    )
    val movement = MovementProfile(MovementType.OVER_CLIFF_WATER, .6, .015, .015, .4, .1, false, false, 1.0)
    val slotMovement = MovementProfile(MovementType.OVER_CLIFF_WATER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false, 0.0)
    val build = BuildProfile(90000L, .0002f)
    val deathExplosion = DeathExplosionProfile(4400f, 200f, 75f, nuclear = true)
    val constructionTypes = listOf("builder", "hovercraft", "c_turret_t1", "c_turret_t1_artillery",
        "extractorT1", "fabricatorT1", "landFactory", "mechFactory", "airFactory", "seaFactory",
        "laserDefence", "repairbay", "bomber")

    fun mobileConstruction(unit: UnitDefinition): ConstructionProfile? {
        val build = unit.build ?: return null
        if (unit.building != null || unit.movement.type == MovementType.NONE) return null
        if (build.price < 0L || !build.rate.isFinite() || build.rate <= 0f) return null
        val qualified = unit.builder != null || unit.transport != null || BomberRules.supports(unit)
        return if (qualified) ConstructionProfile(build.price, build.rate) else null
    }

    fun builder(types: List<String>) = BuilderProfile(types, range = 220f, preparation = 30f,
        decay = 4f, repairRate = .4f, buildSpeedMultiplier = 8f, mainNanoTurret = "nanoTurret")

    fun supportsWork(unit: UnitDefinition): Boolean {
        val work = unit.builder ?: return false
        if (!supportsChassis(unit) || unit.maintenance != MaintenanceProfile.MODULAR_SPIDER || unit.transport != null) return false
        val nano = work.mainNanoTurret
        val validNano = nano == null || unit.combat?.namedWeapons?.byName?.get(nano)?.let { !it.canShoot && it.warmup >= 0.0 && it.warmup.isFinite() } == true
        return work.buildingTypeIds.isNotEmpty() && work.buildingTypeIds.distinct().size == work.buildingTypeIds.size &&
            work.range.isFinite() && work.range > 0f &&
            work.preparation.isFinite() && work.preparation >= 0f &&
            work.decay.isFinite() && work.decay >= 0f &&
            work.repairRate.isFinite() && work.repairRate >= 0f &&
            work.buildSpeedMultiplier.isFinite() && work.buildSpeedMultiplier > 0f &&
            validNano
    }

    private val offsetActionName = Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}")

    fun isOffsetActionName(name: String): Boolean =
        offsetActionName.matches(name) && !name.startsWith("selectSlot") && name !in
            setOf("blink", "blinkQueued", "cancel", "reclaim", "buildAntiNuke", "isEnabled", "isDisabled")

    fun supportsChassis(unit: UnitDefinition): Boolean {
        val layout = unit.attachmentLayout ?: return false
        if (unit.attachmentModule != null || unit.building != null && !layout.generic) return false
        if (!unit.radius.isFinite() || unit.radius < 0.0 || unit.radius == 0.0 && !(unit.nativeIni && layout.generic)) return false
        val maxHp = unit.maximumHealth
        if (maxHp == null || !maxHp.isFinite() || maxHp <= 0.0) return false
        if (layout.slots.isEmpty() || layout.slots.map { it.number }.distinct().size != layout.slots.size) return false
        if (layout.slots.any { it.number <= 0 || !it.x.isFinite() || !it.y.isFinite() || !it.idleHeading.isFinite() || it.initialTypeId.isBlank() }) return false
        if (layout.offsetActions.any { (name, action) ->
                !isOffsetActionName(name) || layout.slots.none { it.number == action.slot } || !action.x.isFinite() || !action.y.isFinite()
            }) return false
        if (unit.shield?.isValid(unit.nativeIni) == false || unit.mech?.isValid(unit.nativeIni) == false) return false
        return true
    }

    fun supportsModule(unit: UnitDefinition): Boolean {
        val module = unit.attachmentModule ?: return false
        if (unit.attachmentLayout != null || unit.transport != null || unit.building != null) return false
        if (!unit.radius.isFinite() || unit.radius <= 0.0) return false
        val maxHp = unit.maximumHealth
        if (maxHp == null || !maxHp.isFinite() || maxHp <= 0.0) return false
        if (unit.movement.moveSpeed != 0.0 || unit.movement.maxTurnSpeed != 0.0) return false
        if (module.interception?.isValid() == false || module.parentBlink?.isValid() == false || module.parentSpeed?.isValid() == false) return false
        if (!module.selfBuildRate.isFinite() || module.selfBuildRate < 0f) return false
        if (module.cancel?.let { it.refund < 0L || !it.ticks.isFinite() || it.ticks < 0f || it.targetTypeId.isBlank() } == true) return false
        if (module.reclaim?.let { it.refund < 0L || !it.ticks.isFinite() || it.ticks <= 0f || it.targetTypeId.isBlank() } == true) return false
        if (module.installs.any { it.action.isBlank() || it.targetTypeId.isBlank() || it.cost < 0L } ||
            module.installs.map { it.action }.distinct().size != module.installs.size) return false
        if (module.upgrades.any { it.action.isBlank() || it.targetTypeId.isBlank() || it.cost < 0L || !it.ticks.isFinite() || it.ticks <= 0f } ||
            module.upgrades.map { it.action }.distinct().size != module.upgrades.size) return false
        (module.automaticAction as? AttachmentAutomaticAction.RestoreParentShield)?.let {
            if (!it.amount.isFinite() || it.amount <= 0f) return false
        }
        (module.automaticAction as? AttachmentAutomaticAction.ConvertWhenBuilt)?.let {
            if (it.targetTypeId.isBlank()) return false
        }
        return if (module.empty) {
            unit.combat == null && unit.income == null && unit.pointDefense == null && module.automaticAction == null &&
                module.upgrades.isEmpty() && module.selfBuildRate == 0f && module.cancel == null && module.reclaim == null &&
                module.parentSpeed == null && module.parentBlink == null && module.interception == null
        } else {
            module.installs.isEmpty()
        }
    }

    fun isModuleId(id: String): Boolean = id == EMPTY || id in ModularSpiderWeaponForms.byId ||
        id in ModularSpiderUtilityForms.byId

    /** Check after all declarations are available, including cross-package replacements. */
    data class Reference(val section: String, val field: String, val target: String)

    private fun validMount(id: String, units: Map<String, UnitDefinition>, ancestors: Set<String>, budget: IntArray): Boolean {
        if (id in ancestors || ancestors.size > (if (units[id]?.nativeIni == true) 64 else 10) || --budget[0] < 0) return false
        val unit = units[id] ?: return false
        if (unit.maximumHealth == null || unit.attachmentModule != null || unit.building != null && !unit.nativeIni) return false
        return unit.attachmentLayout?.slots.orEmpty().all {
            it.policy?.transported == true || it.initialTypeId.equals("NONE", true) || validMount(it.initialTypeId, units, ancestors + id, budget)
        }
    }

    fun spawnSize(type: String, units: Map<String,UnitDefinition>): Int? {
        val remaining = intArrayOf(256)
        return if (validMount(type,units,emptySet(),remaining)) 256 - remaining[0] else null
    }

    fun missingReference(unit: UnitDefinition, units: Map<String, UnitDefinition>): Reference? {
        fun available(id: String, empty: Boolean): Boolean = units[id]?.let {
            supportsModule(it) && it.attachmentModule?.empty == empty
        } == true
        val budget = intArrayOf(256)
        val spawn = unit.attachmentLayout?.slots?.firstOrNull { slot ->
            if (slot.policy == null) !available(slot.initialTypeId, empty = true)
            else !slot.policy.transported && !slot.initialTypeId.equals("NONE", true) && !validMount(slot.initialTypeId, units, setOf(unit.id), budget)
        }
        if (spawn != null) return Reference("attachment_slot${spawn.number}", "onCreateSpawnUnitOf", spawn.initialTypeId)
        if (unit.attachmentLayout != null && unit.maintenance == MaintenanceProfile.MODULAR_SPIDER) {
            unit.builder?.buildingTypeIds?.firstOrNull {
                units[it]?.let { target -> target.construction ?: mobileConstruction(target) } == null
            }?.let {
                return Reference("canBuild_chassis", "constructionTypes", it)
            }
        }
        val module = unit.attachmentModule ?: return null
        val conversions = module.installs.map { Reference("action_${it.action}", "convertTo", it.targetTypeId) } +
            module.upgrades.map { Reference("action_${it.action}", "convertTo", it.targetTypeId) } +
            listOfNotNull((module.automaticAction as? AttachmentAutomaticAction.ConvertWhenBuilt)?.let {
                Reference("hiddenAction_speedFinished", "convertTo", it.targetTypeId)
            })
        return conversions.firstOrNull { reference -> !available(reference.target, empty = false) }
            ?: listOf("cancel" to module.cancel, "reclaim" to module.reclaim).firstNotNullOfOrNull { (action, removal) ->
                removal?.takeUnless { available(it.targetTypeId, empty = true) }
                    ?.let { Reference("action_$action", "convertTo", it.targetTypeId) }
            }
    }
}
