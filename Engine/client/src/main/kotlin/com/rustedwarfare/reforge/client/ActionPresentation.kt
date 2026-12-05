package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.BlinkWork
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MaintenanceProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.SingleSelectionButton
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.UpgradeActionProfile
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.sim.*
import java.util.Collections
import java.util.Locale
import kotlin.math.floor

/** One fixed catalogue per match. Short panel labels and full feedback labels keep their existing roles. */
internal class ActionCatalogue(
    private val definitions: Map<String, UnitDefinition>,
    private val nukesEnabled: Boolean = true,
    singleSelectionButtons: Map<String, SingleSelectionButton> = emptyMap(),
    private val incomeMultiplier: Float = 1f,
    private val unitLocalizedTexts: Map<String, LocalizedUnitText> = emptyMap(),
) {
    private val singleSelectionButtons = singleSelectionButtons.toMap()
    private data class Names(val panel: String, val full: String = panel)
    private val names = mapOf(
        "commandCenter" to Names("Command", "Command center"), "builder" to Names("Builder"),
        "c_tank" to Names("Tank"), "landFactory" to Names("Factory", "Land factory"), "repairbay" to Names("Repair bay"),
        "hoverTank" to Names("Hover tank"), "hovercraft" to Names("Landing craft"), "dropship" to Names("Transport", "Air transport"),
        "mechFactory" to Names("Mech factory"), "mechGun" to Names("Gun mech"), "mechEngineer" to Names("Engineer mech"),
        "mechFactoryT2" to Names("Mech factory T2"), "mechHeavyMissile" to Names("Heavy missile mech"),
        "mechBunker" to Names("Mobile turret"), "mechBunkerDeployed" to Names("Deployed turret"),
        "airFactory" to Names("Air factory"), "airFactoryT2" to Names("Air factory T2"),
        "helicopter" to Names("Helicopter"), "amphibiousJet" to Names("Amphibious jet"), "aaBeamGunship" to Names("AA beam gunship"),
        "aaBeamGunship_afterburn" to Names("AA beam (Afterburn)", "AA beam gunship (Afterburn)"),
        "bomber" to Names("Bomber"), "mechFlame" to Names("Flame mech"),
        "modularSpider" to Names("Modular Spider"), "modularSpider_emptySlot" to Names("Empty"),
        "modularSpider_gunturret" to Names("Gun T1"), "modularSpider_gunturretT2" to Names("Gun T2"),
        "modularSpider_smallgunturret" to Names("Laser", "Small Laser T1"),
        "modularSpider_smallgunturretT2" to Names("Laser T2", "Small Laser T2"),
        "modularSpider_antiair" to Names("AA", "Anti-air T1"),
        "modularSpider_antiairT2" to Names("AA T2", "Anti-air T2"),
        "modularSpider_antiairFlak" to Names("Flak"),
        "modularSpider_lightning" to Names("Lightning"),
        "modularSpider_artillery" to Names("Artillery"),
        "modularSpider_fabricator" to Names("Fabricator", "Fabricator T1"),
        "modularSpider_fabricatorT2" to Names("Fab T2", "Fabricator T2"),
        "modularSpider_shieldGen" to Names("Shield", "Shield generator"),
        "modularSpider_speedIncomplete" to Names("Speed", "Speed module"),
        "modularSpider_speed" to Names("Speed", "Speed module"),
        "modularSpider_laserdefense" to Names("Laser guard", "Laser defense"),
        "modularSpider_antinuke" to Names("Anti-nuke", "Anti-nuke module"),
        "modularSpider_blink" to Names("Blink", "Blink module"),
        "seaFactory" to Names("Sea factory"), "seaFactoryT2" to Names("Sea factory T2"),
        "experimentalLandFactory" to Names("Experimental", "Experimental factory"),
        "gunboat" to Names("Gunboat"), "heavyBattleship" to Names("Heavy battleship"), "attackSubmarine" to Names("Submarine"),
        "nautilusSubmarine" to Names("Nautilus"), "nukeLauncherC" to Names("Nuclear silo"),
        "antiNukeLauncherC" to Names("Anti-nuke silo"),
        "nautilusSubmarineSurface" to Names("Nautilus (Surface)"),
        "nautilusSubmarineLand" to Names("Nautilus (Land)"),
        "robotCrab" to Names("Scout bot"), "robotCrabWater" to Names("Scout bot"),
        "extractorT1" to Names("Extractor T1", "Extractor"), "extractorT2" to Names("Extractor T2", "Extractor T2"),
        "extractorT3" to Names("Extractor T3", "Extractor T3"), "fabricatorT1" to Names("Fabricator T1", "Fabricator"),
        "fabricatorT2" to Names("Fabricator T2", "Fabricator T2"), "fabricatorT3" to Names("Fabricator T3", "Fabricator T3"),
        "c_turret_t1" to Names("Turret"), "c_turret_t2_gun" to Names("Gun T2", "Gun turret T2"),
        "c_turret_t1_artillery" to Names("Artillery", "Artillery turret"), "laserDefence" to Names("Laser Shield"))
    fun title(type: String, panel: Boolean = false): String = names[type]?.let { if (panel) it.panel else it.full }
        ?: type

    private fun validDisplayText(raw: String?): String? {
        val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("i:", ignoreCase = true) } ?: return null
        return cleaned.takeIf { it != "Unit" }
    }

    private fun definitionTitle(def: UnitDefinition?, language: UiLanguage): String? {
        if (def == null) return null
        return when (language) {
            UiLanguage.ZH -> validDisplayText(def.displayTextZh)
            UiLanguage.EN -> validDisplayText(def.displayText)
        }
    }

    private fun definitionFallbackTitle(def: UnitDefinition?): String? =
        validDisplayText(def?.displayText) ?: validDisplayText(def?.displayTextZh)

    private fun definitionDescription(def: UnitDefinition?, language: UiLanguage): String? {
        if (def == null) return null
        val raw = when (language) {
            UiLanguage.ZH -> validDisplayText(def.displayDescriptionZh)
            UiLanguage.EN -> validDisplayText(def.displayDescription)
        } ?: return null
        return LocalizedMetadata.cleanUnitDescription(raw).takeIf(String::isNotBlank)
    }

    private fun definitionFallbackDescription(def: UnitDefinition?): String? {
        val raw = validDisplayText(def?.displayDescription) ?: validDisplayText(def?.displayDescriptionZh) ?: return null
        return LocalizedMetadata.cleanUnitDescription(raw).takeIf(String::isNotBlank)
    }

    fun localizedTitle(type: String, language: UiLanguage = UiStrings.currentLanguage, panel: Boolean = false): String {
        val packEntry = unitLocalizedTexts[type]
        packEntry?.titleFor(language)?.let { return it }
        val def = definitions[type]
        definitionTitle(def, language)?.let { return it }
        if (panel) {
            UiStrings.getOrNull("unitPanel.$type", language)?.let { return it }
        }
        UiStrings.getOrNull("unit.$type", language)?.let { return it }
        packEntry?.fallbackTitle()?.let { return it }
        definitionFallbackTitle(def)?.let { return it }
        return title(type, panel)
    }

    fun localizedDescription(type: String, language: UiLanguage = UiStrings.currentLanguage): String {
        val packEntry = unitLocalizedTexts[type]
        packEntry?.descriptionFor(language)?.let { return it }
        val def = definitions[type]
        definitionDescription(def, language)?.let { return it }
        UiStrings.getOrNull("unitDesc.$type", language)?.let { return it }
        // UI Supplement §8.4: when a pack unit only provides original description (no _zh), fall back to original copy
        packEntry?.fallbackDescription()?.let { return it }
        definitionFallbackDescription(def)?.let { return it }
        val resolved = def ?: return localizedTitle(type, language)
        val roleKey = when {
            resolved.building?.requiresResourcePool == true -> "role.extractor"
            resolved.income != null && resolved.building != null && resolved.production == null -> "role.fabricator"
            resolved.production != null && resolved.building != null -> "role.factory"
            resolved.building != null && (resolved.combat != null || resolved.pointDefense != null) -> "role.defense"
            resolved.building != null -> "role.supportBuilding"
            resolved.builder != null || resolved.maintenance != null -> "role.builder"
            resolved.transport != null && resolved.combat == null -> "role.transport"
            resolved.movement.type == MovementType.AIR -> "role.combatAir"
            resolved.movement.type == MovementType.WATER || resolved.effectiveSubmersible != null -> "role.combatNaval"
            else -> "role.combatGround"
        }
        return UiStrings.get(roleKey, language)
    }

    private fun sustainedDps(def: UnitDefinition?): Double? =
        def?.aiIntrospection()?.theoreticalSustainedDps?.takeIf { it.isFinite() && it > 0.05 }

    private fun effectiveEnergyMax(def: UnitDefinition?): Float? =
        def?.energy?.maximum ?: if (def?.pointDefense != null) 1f else null

    private fun maxAttackRange(def: UnitDefinition?): Double? {
        if (def == null) return null
        val pdRange = def.pointDefense?.range ?: 0.0
        val combat = def.combat ?: return pdRange.takeIf { it > 0.0 }
        val own = combat.attackRange
        val namedMax = combat.namedWeapons?.ordered?.mapNotNull { it.maximumRange ?: own }?.maxOrNull() ?: own
        return maxOf(own, namedMax, pdRange).takeIf { it > 0.0 }
    }

    private fun attachmentAction(action: UnitActionObservation, overview: AttachmentOverview,
                                 state: UnitActionsObservation): CustomUnitActionView {
        val slot = overview.slots.firstOrNull { action.name == "selectSlot${it.number}" }
        if (slot != null) {
            val label = "Slot ${slot.number}"
            return CustomUnitActionView(action.name, label,
                false, 0, action.available, false, slotNumber = slot.number, targetTypeId = slot.typeId)
                .withLazyTooltip {
                    val status = if (slot.progress < 1f) " · ${(slot.progress * 100f).toInt()}%" else ""
                    "$label · ${title(slot.typeId)}$status"
                }
        }
        if (action.name == "selectSlotBuild")
            return CustomUnitActionView(action.name, "Build", false, 0, action.available, false)
                .withLazyTooltip { "Return to chassis actions" }
        if (action.name == "blinkQueued")
            return CustomUnitActionView(action.name, "Charging", true, 0,
                false, false, action.progress, requiresEnergy = true, chargingBlocked = true)
                .withLazyTooltip { "Chassis is charging Blink" }

        val selected = overview.slots.single { it.number == overview.selectedSlot }
        val moduleDef = definitions.getValue(selected.typeId)
        val module = checkNotNull(moduleDef.attachmentModule)
        if (action.name == "blink") {
            val blinkRange = (module.parentBlink ?: moduleDef.blink)?.range ?: 700.0
            return CustomUnitActionView(action.name, "Blink",
                action.queueIndex != null, action.cooldownRemaining, action.available, action.queueIndex != null,
                action.progress, groundTargeted = true, iconTypeId = selected.typeId,
                attachmentContext = selected.unitId to selected.typeId,
                slotNumber = selected.number, range = blinkRange, requiresEnergy = true)
                .withLazyTooltip { "Select a HOVER-passable point within ${blinkRange.toInt()} of this slot." }
        }
        if (module.interception != null && action.name in setOf("buildAntiNuke", "isEnabled", "isDisabled")) {
            val ammo = checkNotNull(state.stockpile)
            val online = checkNotNull(state.interceptorOnline)
            val building = action.name == "buildAntiNuke"
            val queuedCount = state.queue.count { it.name == "buildAntiNuke" }
            val queued = action.queueIndex != null
            val title = if (building) "Ammo $ammo" else if (online) "Disable" else "Enable"
            val cap = 12
            return CustomUnitActionView(action.name, title,
                queued, 0, action.available, building && queued, action.progress,
                iconTypeId = selected.typeId, attachmentContext = selected.unitId to selected.typeId,
                price = if (building) 3000L else null,
                durationSeconds = if (building) 23.8 else null,
                stockpileCount = ammo,
                stockpileLimit = cap,
                queuedCount = if (building) queuedCount else 0,
                stockpileFull = building && (ammo + queuedCount >= cap),
                slotNumber = selected.number,
                isInterceptorToggle = !building,
                interceptorOnline = online)
                .withLazyTooltip {
                    val details = if (building) "\nCost 3000 / 23.8s\nRight-click to cancel one queued round" else ""
                    "Anti-nuke module · Slot ${selected.number}\n${if (online) "Online" else "Offline"}\nAmmo $ammo / Queued $queuedCount$details"
                }
        }
        val install = module.installs.singleOrNull { it.action == action.name }
        val upgrade = module.upgrades.singleOrNull { it.action == action.name }
        val isCancel = action.name == "cancel"
        val isReclaim = install == null && upgrade == null && !isCancel
        val name = when {
            install != null -> "Add ${title(install.targetTypeId, panel = true)}"
            upgrade != null -> title(upgrade.targetTypeId, panel = true)
            isCancel -> "Cancel"
            else -> "Reclaim"
        }
        val refundVal = when {
            isCancel -> module.cancel?.refund
            isReclaim -> module.reclaim?.refund
            else -> null
        }
        val targetModuleId = install?.targetTypeId ?: upgrade?.targetTypeId
        val targetModuleDef = targetModuleId?.let(definitions::get)
        val queued = action.queueIndex != null
        return CustomUnitActionView(action.name, name,
            queued, action.cooldownRemaining, action.available, queued,
            action.progress, iconTypeId = targetModuleId ?: selected.typeId,
            attachmentContext = selected.unitId to selected.typeId,
            price = install?.cost ?: upgrade?.cost,
            durationSeconds = upgrade?.let { it.ticks / 60.0 },
            refundCredits = refundVal,
            slotNumber = selected.number,
            targetTypeId = targetModuleId,
            installTargetTypeId = install?.targetTypeId,
            upgradeTargetTypeId = upgrade?.targetTypeId,
            isModuleCancel = isCancel,
            isModuleReclaim = isReclaim,
            shieldMax = targetModuleDef?.shield?.maximum,
            shieldDirectional = targetModuleDef?.shield?.directional == true,
            energyMax = effectiveEnergyMax(targetModuleDef),
            attackRange = maxAttackRange(targetModuleDef),
            dps = sustainedDps(targetModuleDef))
            .withLazyTooltip {
                val details = when {
                    action.cooldownRemaining > 0 -> String.format(Locale.ROOT, "Cooling %.1fs", action.cooldownRemaining / 1000f)
                    install != null -> "Cost ${install.cost}"
                    upgrade != null -> "Cost ${upgrade.cost} / ${(upgrade.ticks / 60f).toInt()}s"
                    isCancel -> "Refund ${module.cancel?.refund}"
                    else -> "Refund ${module.reclaim?.refund}"
                }
                val label = if (upgrade == null) name else "Upgrade to ${title(upgrade.targetTypeId)}"
                val progress = if (queued) {
                    val status = if (upgrade != null && selected.progress < 1f) "Waiting for construction"
                    else "Queued ${((action.progress ?: 0f) * 100f).toInt()}%"
                    "\n$status\nRight-click to cancel"
                } else ""
                "$label\nSlot ${selected.number}\n$details$progress"
            }
    }

    fun nominalIncome(type: String): Float? =
        definitions[type]?.income?.let { it.credits * 40f / it.period * incomeMultiplier }

    private fun truncatedRateSeconds(rate: Float): Double =
        floor((1.0 / (rate.toDouble() * 60.0) + 1e-4) * 10.0) / 10.0

    private val construction = definitions.mapValues { (_, d) -> d.siteConstruction?.takeIf { d.maximumHealth != null }?.let { build ->
        val maxHp = checkNotNull(d.maximumHealth)
        val durSec = 1.0 / build.rate / 60.0
        val inc = nominalIncome(d.id)
        ConstructionActionView(
            typeId = d.id,
            title = title(d.id),
            imagePath = d.imagePath,
            price = build.price,
            maximumHealth = maxHp,
            rate = build.rate,
            panelTitle = when (d.id) {
                "c_turret_t1" -> "X ${title(d.id, panel = true)}"
                "laserDefence" -> "J ${title(d.id, panel = true)}"
                else -> title(d.id, panel = true)
            },
            durationSeconds = durSec,
            nominalIncome = inc,
            shieldMax = d.shield?.maximum,
            shieldDirectional = d.shield?.directional == true,
            energyMax = effectiveEnergyMax(d),
            attackRange = maxAttackRange(d),
            dps = sustainedDps(d),
        ).withLazyTooltip {
            "${title(d.id)} (\$${build.price})\n" +
                String.format(Locale.ROOT, "%.1fs\nHP %d\n", durSec, maxHp.toInt()) +
                (inc?.let { "Income +\$${it.toInt()}\n" } ?: "") + "Left: choose site\nEsc / right: cancel"
        }
    } }
    private val production = definitions.mapValues { (_, definition) -> definition.build?.let { build ->
        val engineer = definition.maintenance == MaintenanceProfile.MECH_ENGINEER
        ProductionActionView(
            typeId = definition.id,
            title = title(definition.id),
            imagePath = if (engineer) checkNotNull(definition.combat?.turretImagePath) else definition.imagePath,
            totalFrames = if (engineer) 1 else definition.totalFrames,
            price = build.price,
            rate = build.rate,
            maximumHealth = definition.maximumHealth,
            moveSpeed = definition.movement.moveSpeed,
            count = 0,
            progress = null,
            affordable = false,
            shieldMax = definition.shield?.maximum,
            shieldDirectional = definition.shield?.directional == true,
            energyMax = effectiveEnergyMax(definition),
            attackRange = maxAttackRange(definition),
            dps = sustainedDps(definition),
        )
    } }

    private fun production(
        view: PlayerObservation,
        queue: FactoryQueueObservation?,
        factory: UnitObservation?,
        selectedIds: Set<String> = emptySet(),
        unitsById: Map<String, UnitObservation>? = null,
        localControl: Boolean = true,
    ): List<ProductionActionView> {
        if (factory == null || queue == null) return emptyList()
        val definition = definitions.getValue(factory.typeId)
        if (factory.constructionProgress < 1f && definition.productionRequiresCompletedConstruction) return emptyList()
        val unitTypeIds = definition.production?.unitTypeIds.orEmpty()
        if (unitTypeIds.isEmpty()) return emptyList()
        val speedMul = checkNotNull(definition.production).speedMultiplier
        val items = queue.items
        val headItem = items.firstOrNull()

        // ENG-P024-007: When multiple compatible factories are selected, action-key badges show the
        // aggregated queued count across all selected compatible factories while the queue strip keeps
        // showing the primary factory's progress.
        val multiQueues: List<Pair<Set<String>, List<ProductionQueueItem>>>? = if (localControl && selectedIds.size > 1) {
            val queuesByFactoryId = if (view.factoryQueues.size > 1) {
                view.factoryQueues.associateBy { it.factoryId }
            } else {
                emptyMap()
            }
            val list = ArrayList<Pair<Set<String>, List<ProductionQueueItem>>>(selectedIds.size)
            for (sid in selectedIds) {
                val u = if (unitsById != null) unitsById[sid] else view.units.firstOrNull { it.unitId == sid }
                if (u == null || !u.alive || u.attachment != null || u.ownerPlayerId != view.playerId) continue
                val uDef = definitions[u.typeId] ?: continue
                if (u.constructionProgress < 1f && uDef.productionRequiresCompletedConstruction) continue
                val prodSet = uDef.production?.unitTypeIds ?: continue
                if (prodSet.isEmpty()) continue
                val fQueue = if (sid == factory.unitId) queue else queuesByFactoryId[sid] ?: view.factoryQueues.firstOrNull { it.factoryId == sid }
                if (fQueue != null) {
                    list += prodSet.toSet() to fQueue.items
                }
            }
            list.takeIf { it.size > 1 }
        } else null

        val out = ArrayList<ProductionActionView>(unitTypeIds.size)
        for (type in unitTypeIds) {
            val base = checkNotNull(production[type])
            val effRate = base.rate * speedMul
            val durSec = 1.0 / effRate / 60.0
            val affordable = affordable(view, base.price)
            var queuedCount = 0
            if (multiQueues != null) {
                for (qIdx in multiQueues.indices) {
                    val (capable, qItems) = multiQueues[qIdx]
                    if (type in capable) {
                        for (i in qItems.indices) {
                            if (qItems[i].typeId == type) queuedCount++
                        }
                    }
                }
            } else {
                for (i in items.indices) {
                    if (items[i].typeId == type) queuedCount++
                }
            }
            val headProgress = if (headItem != null && headItem.typeId == type) headItem.progress else null
            out += base.copy(
                rate = effRate,
                durationSeconds = durSec,
                count = queuedCount,
                progress = headProgress,
                affordable = affordable,
            ).withLazyTooltip {
                "${base.title} (\$${base.price})\n" +
                    String.format(Locale.ROOT, "%.1fs\nHP %d\nSpeed %.2f\n", durSec,
                        base.maximumHealth?.toInt() ?: 0, base.moveSpeed) +
                    (if (affordable) "Left: produce" else "Insufficient funds") + "\nRight: cancel one"
            }
        }
        return immutable(out)
    }

    private fun affordable(view: PlayerObservation, price: Long): Boolean = view.credits?.let { it >= price.toDouble() }
        ?: (view.balance?.let { it >= price } == true)

    private fun selectionButton(action: CustomUnitActionView, button: SingleSelectionButton?, single: Boolean): CustomUnitActionView? {
        if (button == null) return action
        if (single && action.available && !action.groundTargeted) return action.copyPreservingTooltip(title = button.label)
        return action.takeIf { it.cancellable }?.copyPreservingTooltip(available = false)
    }

    fun menu(
        view: PlayerObservation,
        ids: Set<String>,
        primary: String?,
        localControl: Boolean,
        maintenance: Boolean,
        unitsById: Map<String, UnitObservation>? = null,
    ): ActionMenuView {
        if (ids.isEmpty() && primary == null) {
            return ActionMenuView(
                credits = view.credits,
                balance = view.balance,
            ).withLazySummaries(
                totalNominalIncomeBuilder = { computeTotalNominalIncome(view) },
            )
        }
        val selected = if (primary != null) {
            if (unitsById != null) unitsById[primary] else view.units.singleOrNull { it.unitId == primary }
        } else null
        fun controllable(unit: UnitObservation) = localControl && unit.alive && unit.ownerPlayerId == view.playerId
        val ownPrimary = selected?.takeIf(::controllable)
        val ownSingle = ownPrimary?.takeIf { ids.size == 1 }
        val depthAction = ownPrimary?.takeIf { it.constructionProgress >= 1f }?.submarine?.surfaceIntent?.let { intent ->
            val surface = !intent
            SubmarineDepthActionView(surface, if (surface) "Surface" else "Dive",
                if (surface) "Rise to the surface\nMovement orders continue" else "Dive underwater\nMovement orders continue")
        }
        val flightAction = ownPrimary?.takeIf { it.constructionProgress >= 1f }?.amphibiousJet?.let { state ->
            state.flyingIntent?.let { intent ->
                val flying = !intent
                val available = flying || state.canDive == true
                AmphibiousFlightActionView(flying, if (flying) "Fly" else "Dive",
                    if (flying) "Return to flight\nMovement orders continue"
                    else if (available) "Dive underwater\nMovement orders continue"
                    else "Dive requires water below the aircraft", available)
            }
        }
        val factory = ownPrimary?.let { unit -> view.factoryQueues.firstOrNull { it.factoryId == unit.unitId } }
        val transportAction = ownPrimary?.takeIf { it.constructionProgress >= 1f &&
            (definitions.getValue(it.typeId).transport != com.rustedwarfare.reforge.core.content.TransportProfile.NAUTILUS_SUBMERGED ||
                it.typeId == "nautilusSubmarineSurface") }?.transport?.let {
            TransportUnloadActionView(!it.unloading, if (it.unloading) "Cancel unload" else "Unload", it.unloading || it.canUnload,
                it.occupiedSlots, it.capacity, it.passengerCount)
        }
        val groupedLauncher = if (localControl && ids.size > 1) nuclearLaunchMember(view, ids) else null
        val actionOwners = ownPrimary?.unitActions?.actions.orEmpty()
            .filter { groupedLauncher == null || it.name != "launchNuke" }
            .map { it to checkNotNull(ownPrimary) } + groupedLauncher?.unitActions?.actions.orEmpty()
            .filter { it.name == "launchNuke" }.map { it to checkNotNull(groupedLauncher) }
        val rally = ownPrimary?.takeIf { it.constructionProgress >= 1f &&
            definitions.getValue(it.typeId).production?.rallyEnabled == true }?.let {
            val hasAnyRally = factory?.rally != null || (ids.size > 1 && ids.any { sid ->
                val u = if (unitsById != null) unitsById[sid] else view.units.firstOrNull { it.unitId == sid }
                u != null && controllable(u) && u.constructionProgress >= 1f &&
                    definitions[u.typeId]?.production?.rallyEnabled == true &&
                    view.factoryQueues.any { fq -> fq.factoryId == sid && fq.rally != null }
            })
            CustomUnitActionView("setRally", "Rally point", false, 0, true, hasAnyRally, groundTargeted = true,
                hasExistingRally = hasAnyRally)
                .withLazyTooltip {
                    if (!hasAnyRally) "Left: choose rally point" else "Left: change point\nRight: clear point"
                }
        }
        val unitActions = immutable(actionOwners.mapNotNull { (action, actionUnit) ->
            val button = singleSelectionButtons[actionUnit.typeId]?.takeIf { it.action == action.name }
            val single = ownSingle?.unitId == actionUnit.unitId
            val unitDefinition = definitions.getValue(actionUnit.typeId)
            actionUnit.attachmentOverview?.let {
                unitDefinition.attachmentLayout?.offsetActions?.get(action.name)?.let { offset ->
                    if (!single) return@mapNotNull null
                    return@mapNotNull CustomUnitActionView(action.name, action.name, false, 0, action.available, false,
                        offsetSlot = offset.slot, offsetX = offset.x.toFloat(), offsetY = offset.y.toFloat())
                        .withLazyTooltip { "Slot ${offset.slot} · X ${offset.x}, Y ${offset.y}" }
                }
                val viewAction = attachmentAction(action, it, checkNotNull(actionUnit.unitActions))
                return@mapNotNull selectionButton(viewAction, button, single)
            }
            val definition = unitDefinition.customActions?.actions?.singleOrNull { it.name == action.name }
            val launch = definition?.groundLaunch
            val blink = unitDefinition.blink
            val blinkWork = definition?.blinkWork
            val navalAmmo = definition?.ammoProduction
            val ammoPrice = navalAmmo?.price ?: when (action.name) {
                "buildNuke" -> 11000L
                "buildAntiNuke" -> 4000L
                else -> null
            }
            val nuclear = ammoPrice != null || action.name == "launchNuke"
            val price = launch?.price ?: ammoPrice ?:
                (blinkWork as? BlinkWork.Unlock)?.credits
            val affordable = price == null || affordable(view, price)
            val stockpile = actionUnit.unitActions?.stockpile ?: 0
            val ammoQueued = actionUnit.unitActions?.queue.orEmpty().count { it.name == action.name }
            val stockCap = navalAmmo?.queueLimit ?: unitDefinition.nuclearSilo?.kind?.let { kind ->
                when (kind) {
                    com.rustedwarfare.reforge.core.content.NuclearSiloKind.LAUNCHER -> 4
                    com.rustedwarfare.reforge.core.content.NuclearSiloKind.INTERCEPTOR -> 12
                }
            }
            val stockFull = (navalAmmo != null || action.name == "buildNuke" || action.name == "buildAntiNuke") &&
                stockCap != null && (stockpile + ammoQueued >= stockCap)
            val nukesBlocked = !nukesEnabled && (navalAmmo != null || action.name == "buildNuke" || action.name == "launchNuke")
            val cancelUnit = if (groupedLauncher != null && action.name == "launchNuke")
                nuclearLaunchMember(view, ids, cancelling = true) else actionUnit
            val cancelAction = cancelUnit?.unitActions?.actions?.singleOrNull { it.name == action.name }
            val title = when (action.name) { "afterBurn" -> "Afterburn"; "cancelBurn" -> "Cancel burn"
                "deploy" -> "Deploy"; "undeploy" -> "Undeploy"; "surface" -> "Surface"; "dive" -> "Dive"
                "buildNuke" -> "Build nuke"; "launchNuke" -> "Launch nuke"
                "launchScoutBot" -> "Scout bot"
                "addBlink" -> "Add blink"
                "blink" -> "Blink"
                "buildAntiNuke" -> "Build interceptor"; else -> action.name }
            val authoredMobileConvert = unitDefinition.production?.exitProfile == FactoryExitProfile.AUTHORED_MOBILE &&
                definition?.targetTypeId != null
            val cannotMoveConv = when {
                authoredMobileConvert -> definition.cannotMove
                action.name in setOf("deploy", "undeploy", "surface", "dive") || launch != null -> true
                else -> false
            }
            val cannotCancelConv = when {
                authoredMobileConvert -> !definition.canPlayerCancel
                action.name in setOf("deploy", "undeploy") -> true
                else -> false
            }
            val targetedBlink = blinkWork is BlinkWork.Teleport
            val requiresEnergy = targetedBlink ||
                (unitDefinition.afterburn != null && action.name == "afterBurn") ||
                (definition?.energySet != null && unitDefinition.energy != null && action.name != "cancelBurn") ||
                (definition?.automatic == com.rustedwarfare.reforge.core.content.AutomaticActionCondition.ENERGY_EMPTY)
            val energyBlocked = requiresEnergy && (actionUnit.energy?.recharging == true || actionUnit.pointDefense?.exhausted == true)
            val actionDurSec: Double? = when {
                navalAmmo != null && definition.rate > 0f -> 1.0 / (definition.rate * (unitDefinition.production?.speedMultiplier ?: 1f) * 60.0)
                action.name == "buildNuke" -> 55.6
                action.name == "buildAntiNuke" -> 23.8
                action.name == "launchNuke" -> 3.5
                definition != null && definition.rate > 0f && !targetedBlink && price == null -> 1.0 / (definition.rate * 60.0)
                else -> null
            }
            val actionRange: Double? = when {
                targetedBlink && blink != null -> blink.range
                launch != null -> launch.range
                action.name == "launchNuke" -> 9999.0
                else -> null
            }
            val viewAction = CustomUnitActionView(
                name = action.name,
                title = title,
                queued = action.queueIndex != null,
                cooldownRemaining = action.cooldownRemaining,
                available = action.available && affordable,
                cancellable = cancelAction?.queueIndex != null && (
                    nuclear || definitions.getValue(cancelUnit.typeId).customActions?.actions?.singleOrNull { it.name == action.name }
                        ?.canPlayerCancel == true
                    ),
                progress = action.progress,
                groundTargeted = launch != null || targetedBlink || action.name == "launchNuke",
                iconTypeId = launch?.payloadUnitTypeId,
                price = price,
                durationSeconds = actionDurSec,
                range = actionRange,
                minRange = if (action.name == "launchNuke") 260.0 else null,
                blastRadius = if (action.name == "launchNuke") 250.0 else null,
                stockpileCount = actionUnit.unitActions?.stockpile,
                stockpileLimit = stockCap,
                queuedCount = ammoQueued,
                requiresEnergy = requiresEnergy,
                chargingBlocked = energyBlocked,
                stockpileFull = stockFull,
                nukesDisabled = nukesBlocked,
                lockedMustUndeploy = targetedBlink && blink?.locked == true,
                targetTypeId = launch?.payloadUnitTypeId ?: definition?.targetTypeId,
                isNavalAmmo = navalAmmo != null,
                cannotMoveWhileConverting = cannotMoveConv,
                cannotCancel = cannotCancelConv,
            ).withLazyTooltip {
                val status = if (action.queueIndex != null) "Queued ${(action.progress!! * 100f).toInt()}%" else if (action.cooldownRemaining > 0)
                    String.format(Locale.ROOT, "Cooling %.1fs", action.cooldownRemaining / 1000f) else "Ready"
                val motion = when {
                    authoredMobileConvert -> buildString {
                        if (definition.cannotMove) append("Movement locked while converting\n")
                        append(if (definition.canPlayerCancel) "Right on card: cancel" else "Cannot cancel")
                    }
                    else -> when (action.name) { "deploy" -> "Movement locked while deploying\nCannot cancel"
                    "undeploy" -> "Fixed until undeployed\nCannot cancel"
                    "surface", "dive" -> "Movement locked while converting\nRight: cancel"; else -> "Movement orders continue" }
                }
                if (blinkWork != null && blink != null) {
                    if (targetedBlink && blink.locked) "$title\nMust be undeployed"
                    else if (targetedBlink) "$title\n$status\nRange ${blink.range.toInt()}\nLeft: choose ground point\nRight on card: cancel charge"
                    else "$title\n$status\n\$$price\n" + if (affordable) "Left: unlock Blink" else "Insufficient funds"
                } else if (launch != null)
                    "Launch scout bot\n$status\n\$${launch.price} / Range ${launch.range.toInt()}\n" +
                        (if (affordable) "Left: choose ground point\nEsc / right: cancel selection" else "Insufficient funds") +
                        "\nMovement locked while building\nRight on card: cancel one queued"
                else if (navalAmmo != null) {
                    val speed = unitDefinition.production?.speedMultiplier ?: 1f
                    val duration = String.format(Locale.ROOT, "%.1fs", 1.0 / (definition.rate * speed * 60.0))
                    val admission = when {
                        !nukesEnabled -> "Nukes disabled"
                        stockFull -> "Stockpile limit reached"
                        !affordable -> "Insufficient funds"
                        else -> "Left: produce"
                    }
                    "$title\nAmmo $stockpile / Queued $ammoQueued\n$status\n\$${navalAmmo.price} / $duration\n$admission\nRight on card: cancel one queued"
                } else if (!nuclear) "$title\n$status\n$motion" else
                    "$title\nAmmo $stockpile\n$status\n" +
                        (if (!nukesEnabled && (action.name == "buildNuke" || action.name == "launchNuke")) "Nukes disabled"
                        else if (ammoPrice != null) "\$$ammoPrice / ${if (action.name == "buildNuke") "55.6" else "23.8"}s\n" +
                            (if (affordable) "Left: produce" else "Insufficient funds")
                        else "3.5s\nRange 260 - 9999 / blast 250\nLeft: choose ground point\nEsc / right: cancel selection") +
                        "\nRight on card: cancel one queued"
            }
            selectionButton(viewAction, button, single)
        } + listOfNotNull(rally))
        val primaryDefForUpgrade = ownPrimary?.let { definitions.getValue(it.typeId) }
        val sameTypeUpgradeable = if (ownPrimary == null || primaryDefForUpgrade == null) emptyList() else {
            val requiresCompletedBeforeUpgrade = primaryDefForUpgrade.className == "AuthoredBuilding" ||
                primaryDefForUpgrade.production != null
            ids.mapNotNull { id ->
                val u = if (unitsById != null) unitsById[id] else view.units.firstOrNull { it.unitId == id }
                u?.takeIf {
                    controllable(it) && it.typeId == ownPrimary.typeId &&
                        !(requiresCompletedBeforeUpgrade && it.constructionProgress < 1f)
                }
            }
        }
        val profiles = if (sameTypeUpgradeable.isEmpty()) emptyList() else primaryDefForUpgrade?.upgrades?.actions.orEmpty()
        val upgradeQueuesByUnitId = if (profiles.isEmpty()) emptyMap() else view.upgradeQueues.associateBy { it.unitId }
        val upgradeQueue = if (profiles.isEmpty()) null else upgradeQueuesByUnitId[primary]
        val upgrades = immutable(profiles.map { profile ->
            val primaryItem = upgradeQueue?.items?.firstOrNull { it.actionKey == profile.actionKey }
            val queuedItems = sameTypeUpgradeable.mapNotNull { u ->
                upgradeQueuesByUnitId[u.unitId]?.items?.firstOrNull { it.actionKey == profile.actionKey }
            }
            val item = primaryItem ?: queuedItems.firstOrNull()
            val queuedCount = queuedItems.size
            val canTriggerAny = sameTypeUpgradeable.any { u -> upgradeQueuesByUnitId[u.unitId]?.items.isNullOrEmpty() }
            val canCancelAny = queuedCount > 0
            val source = selected?.let { definitions.getValue(it.typeId) }
            val targetDef = definitions[profile.targetTypeId]
            val authoredEconomy = source?.className == "AuthoredEconomicBuilding"
            val isOrdinaryEconomic = source?.income != null && source.production == null && !authoredEconomy
            val kind = when {
                source?.production != null -> UpgradePresentationKind.FACTORY
                authoredEconomy -> UpgradePresentationKind.ECONOMIC_BRANCH
                isOrdinaryEconomic -> UpgradePresentationKind.ECONOMIC
                else -> UpgradePresentationKind.DEFENSE
            }
            val durSec = if (kind == UpgradePresentationKind.ECONOMIC) {
                truncatedRateSeconds(profile.rate)
            } else {
                1.0 / profile.rate / 60.0
            }
            val incBefore = when (kind) {
                UpgradePresentationKind.ECONOMIC -> selected?.let { nominalIncome(it.typeId) }
                UpgradePresentationKind.ECONOMIC_BRANCH -> if (profile.completionCredits == 0L) source?.income?.credits?.times(incomeMultiplier) else null
                else -> null
            }
            val incAfter = when (kind) {
                UpgradePresentationKind.ECONOMIC -> nominalIncome(profile.targetTypeId)
                UpgradePresentationKind.ECONOMIC_BRANCH -> if (profile.completionCredits == 0L) targetDef?.income?.credits?.times(incomeMultiplier) else null
                else -> null
            }
            val title = when (kind) {
                UpgradePresentationKind.ECONOMIC -> "Upgrade - T${profile.targetTypeId.last()}"
                UpgradePresentationKind.ECONOMIC_BRANCH -> profile.actionKey.replace('_', ' ').replaceFirstChar { it.titlecase() }
                else -> title(profile.targetTypeId, panel = true)
            }
            val affordable = affordable(view, profile.price)
            val cardText = if (kind == UpgradePresentationKind.ECONOMIC)
                "U $title${if (item != null) " ($queuedCount)" else ""}\n" +
                    (item?.let { "${(it.progress * 100f).toInt()}%" } ?: "\$${profile.price}")
                else title + (item?.let { "\n($queuedCount) ${(it.progress * 100f).toInt()}%" } ?:
                    if (profile.completionCredits == 0L) "\n\$${profile.price}" else "\n+\$${profile.completionCredits}")
            UpgradeActionView(
                profile = profile,
                kind = kind,
                title = title,
                cardText = cardText,
                progress = item?.progress,
                affordable = affordable,
                durationSeconds = durSec,
                incomeBefore = incBefore,
                incomeAfter = incAfter,
                shieldMax = targetDef?.shield?.maximum,
                shieldDirectional = targetDef?.shield?.directional == true,
                energyMax = effectiveEnergyMax(targetDef),
                attackRange = maxAttackRange(targetDef),
                dps = sustainedDps(targetDef),
                canTriggerAny = canTriggerAny,
                canCancelAny = canCancelAny,
                queuedCount = queuedCount,
            ).withLazyTooltip {
                val secondsStr = String.format(Locale.ROOT, "%.1f", durSec)
                "$title (\$${profile.price})\n" + if (kind == UpgradePresentationKind.ECONOMIC)
                    "${secondsStr}s\nIncome +\$${incBefore?.toInt() ?: 0} -> +\$${incAfter?.toInt() ?: 0}\n" +
                        (if (affordable) "Left: upgrade" else "Insufficient funds") + "\nRight: cancel one"
                else if (kind == UpgradePresentationKind.ECONOMIC_BRANCH)
                    "${secondsStr}s\n" +
                        (if (profile.completionCredits > 0L) "Refund +\$${profile.completionCredits} on completion\n"
                        else "Income +\$${incBefore?.toInt()} -> +\$${incAfter?.toInt()}\n") +
                        (if (affordable) "Left: queue" else "Insufficient funds") + "\nRight: cancel one"
                else (if (kind == UpgradePresentationKind.FACTORY)
                    "${secondsStr}s\n" else "") +
                    (item?.let { "Queue $queuedCount\n${(it.progress * 100f).toInt()}%\n" } ?: "") +
                    "Left: upgrade\n" + (if (kind == UpgradePresentationKind.FACTORY) "Right: cancel one" else "Cancel: cancel one")
            }
        })
        val primaryWorkers = if (ownPrimary == null) emptyList() else ids.mapNotNull { id ->
            val u = if (unitsById != null) unitsById[id] else view.units.firstOrNull { it.unitId == id }
            u?.takeIf { controllable(it) && it.typeId == ownPrimary.typeId }
        }
        val slotPage = ownPrimary?.attachmentOverview?.selectedSlot != null
        val buildings = if (ownPrimary == null || slotPage) emptyList()
            else immutable(definitions.getValue(ownPrimary.typeId).builder?.buildingTypeIds.orEmpty()
                .filter { nukesEnabled || definitions.getValue(it).nuclearSilo == null }
                .map { checkNotNull(construction[it]) })
        val nativeMaintenance = ownPrimary != null && ownPrimary.constructionProgress >= 1f && ownPrimary.carriedBy == null &&
            definitions.getValue(ownPrimary.typeId).let { definition ->
                definition.maintenance != null && definition.authoredMaintenance?.let { it.canRepairUnits || it.canRepairBuildings } != false
            }
        val canMaintainFlag = ownPrimary != null && definitions.getValue(ownPrimary.typeId).let { definition ->
            definition.maintenance != null && definition.authoredMaintenance?.canReclaim != false ||
                maintenance && ownPrimary.typeId == "builder" && definition.builder != null
        }
        val repairRangeVal = if (nativeMaintenance && primaryWorkers.isNotEmpty()) {
            primaryWorkers.minOf { definitions.getValue(it.typeId).builder?.range?.toDouble() ?: 230.0 }
        } else null

        val lazyWorkerText = {
            if ((buildings.isEmpty() && !nativeMaintenance) || primaryWorkers.isEmpty()) null
            else workerText(primaryWorkers.sortedBy { it.unitId }, view)
        }
        val lazySelectedUnitInfo = {
            if (ids.isEmpty()) null else if (ids.size > 1) lazyWorkerText() else selected?.let { unit ->
                val wText = lazyWorkerText()
                "${unit.health?.toInt() ?: 0} / ${unit.maxHealth?.toInt() ?: 0}" +
                    (unit.unitActions?.let { state -> state.stockpile?.let { "\nAmmo $it\nQueue ${state.queue.size}" } } ?: "") +
                    (unit.transport?.let { "\nCargo ${it.occupiedSlots} / ${it.capacity}\nPassengers ${it.passengerCount}" } ?: "") +
                    (if (definitions.getValue(unit.typeId).transport == com.rustedwarfare.reforge.core.content.TransportProfile.NAUTILUS_SUBMERGED &&
                        unit.transport?.let { it.occupiedSlots > it.capacity } == true && factory?.items?.firstOrNull()?.progress == 1f)
                        "\nProduction waiting: cargo full" else "") +
                    (if (unit.transport != null && unit.flightPose != null) String.format(Locale.ROOT, "\nHeight %.2f", unit.height) else "") +
                    (unit.shield?.let { "\nShield ${it.current.toInt()} / ${it.maximum.toInt()}" } ?: "") +
                    (unit.energy?.let { String.format(Locale.ROOT, "\nEnergy %.3f / %.3f%s", it.current, it.maximum,
                        if (it.recharging) " LOCKED" else "") } ?: "") +
                    (if (definitions.getValue(unit.typeId).afterburn?.boostedForm == unit.typeId)
                        "\nAfterburn / weapons disabled" else "") +
                    (unit.submarine?.let { String.format(Locale.ROOT, "\n%s\nDepth %.2f\nSpeed %.2f\nRange %.0f",
                        if (it.underwater) "Underwater" else "Surface", unit.height, it.maximumSpeed, it.attackRange) } ?: "") +
                    (unit.amphibiousJet?.let { String.format(Locale.ROOT, "\n%s / %s\nHeight %.2f\nSpeed %.2f\nRange %.0f",
                        if (it.underwater) "Underwater" else "Above water", it.movementType.name,
                        unit.height, it.maximumSpeed, it.attackRange) } ?: "") +
                    (nominalIncome(unit.typeId)?.let { "\n+\$${it.toInt()}" } ?: "") +
                    (if (unit.constructionProgress < 1f) "\nBuilding ${(unit.constructionProgress * 100f).toInt()}%"
                        else if (unit.typeId.startsWith("extractorT") || unit.typeId.startsWith("fabricatorT")) "\nActive" else "") +
                    (unit.pointDefense?.let { String.format(Locale.ROOT, "\nEnergy %.3f%s", it.energy,
                        if (it.exhausted) " LOCKED" else "") } ?: "") + (wText?.let { "\n$it" } ?: "")
            }
        }
        val lazyUpgradeQueueText = {
            upgradeQueue?.items?.joinToString("") { item ->
                val action = upgrades.firstOrNull { it.actionKey == item.actionKey }
                val name = when (action?.kind) {
                    UpgradePresentationKind.FACTORY, UpgradePresentationKind.ECONOMIC_BRANCH -> action.title
                    else -> if (item.actionKey == "upgrade_gun") "Gun" else "Art"
                }
                "  $name ${(item.progress * 100f).toInt()}%"
            }.orEmpty()
        }

        return ActionMenuView(
            credits = view.credits,
            production = production(view, factory, ownPrimary, ids, unitsById, localControl),
            construction = buildings,
            upgrades = upgrades,
            factoryQueue = factory,
            upgradeQueue = upgradeQueue,
            canMaintain = canMaintainFlag,
            selectedTitle = selected?.let { title(it.typeId, panel = true) },
            balance = view.balance,
            depthAction = depthAction,
            flightAction = flightAction,
            transportAction = transportAction,
            unitActions = unitActions,
            canRepair = nativeMaintenance,
            repairRange = repairRangeVal,
        ).withLazySummaries(
            workerQueueTextBuilder = lazyWorkerText,
            selectedUnitInfoBuilder = lazySelectedUnitInfo,
            totalNominalIncomeBuilder = { computeTotalNominalIncome(view) },
            upgradeQueueTextBuilder = lazyUpgradeQueueText,
        )
    }

    private fun computeTotalNominalIncome(view: PlayerObservation): Float {
        var total = 0.0
        val units = view.units
        for (i in 0 until units.size) {
            val u = units[i]
            if (u.alive && u.ownerPlayerId == view.playerId && u.constructionProgress >= 1f) {
                nominalIncome(u.typeId)?.let { total += it.toDouble() }
            }
        }
        return total.toFloat()
    }

    private fun workerText(workers: List<UnitObservation>, view: PlayerObservation): String {
        if (workers.size == 1) {
            val tasks = workers.single().tasks; val head = tasks.firstOrNull()
            val type = head?.buildingTypeId ?: head?.targetUnitId?.let { id -> view.units.firstOrNull { it.unitId == id }?.typeId }
            return "Tasks ${tasks.size}\n" + taskLabel(head, view) +
                (type?.let { " ${title(it)}" } ?: "")
        }
        val low = workers.minOf { it.tasks.size }; val high = workers.maxOf { it.tasks.size }
        val range = if (low == high) "$low" else "$low-$high"
        val kinds = workers.groupingBy { it.tasks.firstOrNull().let { task -> task?.kind to taskLabel(task, view) } }
            .eachCount().entries.sortedBy { it.key.first?.ordinal ?: -1 }.joinToString("\n") { (kind, count) ->
                "${kind.second} x$count"
            }
        return "Tasks $range each\n$kinds"
    }
}

/** The shared construction task also repairs completed units; show the player's current operation. */
internal fun taskLabel(task: UnitTask?, view: PlayerObservation): String =
    if (task?.kind == UnitTaskKind.CONSTRUCT && view.units.any {
        it.unitId == task.targetUnitId && it.constructionProgress >= 1f
    }) "Repair" else task?.kind?.name?.lowercase()?.replaceFirstChar { it.uppercase() } ?: "Idle"

private fun <T> immutable(items: List<T>): List<T> = Collections.unmodifiableList(ArrayList(items))

/** Published values never retain a mutable work list from a later refresh. */
enum class UpgradePresentationKind { ECONOMIC, ECONOMIC_BRANCH, DEFENSE, FACTORY }
data class UpgradeActionView(
    val profile: UpgradeActionProfile,
    val kind: UpgradePresentationKind,
    val title: String,
    val cardText: String,
    val progress: Float?,
    val affordable: Boolean,
    val durationSeconds: Double? = null,
    val incomeBefore: Float? = null,
    val incomeAfter: Float? = null,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
    val canTriggerAny: Boolean = (progress == null),
    val canCancelAny: Boolean = (progress != null),
    val queuedCount: Int = if (progress != null) 1 else 0,
) {
    private var tooltipBuilder: (() -> String)? = null
    private var cachedTooltip: String? = null

    constructor(
        profile: UpgradeActionProfile,
        kind: UpgradePresentationKind,
        title: String,
        cardText: String,
        tooltip: String,
        progress: Float?,
        affordable: Boolean,
        durationSeconds: Double? = null,
        incomeBefore: Float? = null,
        incomeAfter: Float? = null,
        shieldMax: Float? = null,
        shieldDirectional: Boolean = false,
        energyMax: Float? = null,
        attackRange: Double? = null,
        dps: Double? = null,
    ) : this(
        profile = profile,
        kind = kind,
        title = title,
        cardText = cardText,
        progress = progress,
        affordable = affordable,
        durationSeconds = durationSeconds,
        incomeBefore = incomeBefore,
        incomeAfter = incomeAfter,
        shieldMax = shieldMax,
        shieldDirectional = shieldDirectional,
        energyMax = energyMax,
        attackRange = attackRange,
        dps = dps,
    ) {
        cachedTooltip = tooltip
    }

    internal fun withLazyTooltip(builder: () -> String): UpgradeActionView = apply {
        tooltipBuilder = builder
        cachedTooltip = null
    }

    val tooltip: String
        get() = cachedTooltip ?: (tooltipBuilder?.invoke() ?: "").also { cachedTooltip = it }

    val actionKey: String get() = profile.actionKey
    val targetTypeId: String get() = profile.targetTypeId
    val price: Long get() = profile.price
    val completionCredits: Long get() = profile.completionCredits
}

data class ActionMenuView(
    val credits: Double? = null,
    val production: List<ProductionActionView> = emptyList(),
    val construction: List<ConstructionActionView> = emptyList(),
    val upgrades: List<UpgradeActionView> = emptyList(),
    val factoryQueue: FactoryQueueObservation? = null,
    val upgradeQueue: UpgradeQueueObservation? = null,
    val canMaintain: Boolean = false,
    val selectedTitle: String? = null,
    val balance: Long? = null,
    val depthAction: SubmarineDepthActionView? = null,
    val flightAction: AmphibiousFlightActionView? = null,
    val transportAction: TransportUnloadActionView? = null,
    val unitActions: List<CustomUnitActionView> = emptyList(),
    val canRepair: Boolean = false,
    val repairRange: Double? = null,
) {
    private var workerQueueTextBuilder: (() -> String?)? = null
    private var workerQueueTextComputed = false
    private var cachedWorkerQueueText: String? = null

    private var selectedUnitInfoBuilder: (() -> String?)? = null
    private var selectedUnitInfoComputed = false
    private var cachedSelectedUnitInfo: String? = null

    private var totalNominalIncomeBuilder: (() -> Float)? = null
    private var totalNominalIncomeComputed = false
    private var cachedTotalNominalIncome: Float = 0f

    private var upgradeQueueTextBuilder: (() -> String)? = null
    private var cachedUpgradeQueueText: String? = null

    internal fun withLazySummaries(
        workerQueueTextBuilder: (() -> String?)? = null,
        selectedUnitInfoBuilder: (() -> String?)? = null,
        totalNominalIncomeBuilder: (() -> Float)? = null,
        upgradeQueueTextBuilder: (() -> String)? = null,
    ): ActionMenuView = apply {
        this.workerQueueTextBuilder = workerQueueTextBuilder
        this.selectedUnitInfoBuilder = selectedUnitInfoBuilder
        this.totalNominalIncomeBuilder = totalNominalIncomeBuilder
        this.upgradeQueueTextBuilder = upgradeQueueTextBuilder
    }

    val workerQueueText: String?
        get() {
            if (!workerQueueTextComputed) {
                cachedWorkerQueueText = workerQueueTextBuilder?.invoke()
                workerQueueTextComputed = true
            }
            return cachedWorkerQueueText
        }

    val selectedUnitInfo: String?
        get() {
            if (!selectedUnitInfoComputed) {
                cachedSelectedUnitInfo = selectedUnitInfoBuilder?.invoke()
                selectedUnitInfoComputed = true
            }
            return cachedSelectedUnitInfo
        }

    val totalNominalIncome: Float
        get() {
            if (!totalNominalIncomeComputed) {
                cachedTotalNominalIncome = totalNominalIncomeBuilder?.invoke() ?: 0f
                totalNominalIncomeComputed = true
            }
            return cachedTotalNominalIncome
        }

    val upgradeQueueText: String
        get() = cachedUpgradeQueueText ?: (upgradeQueueTextBuilder?.invoke() ?: "").also { cachedUpgradeQueueText = it }

    val reclaimTooltip: String get() = if (canMaintain)
        "Reclaim own ${if (canRepair) "unit" else "building"}\nCredits returned on completion\nLeft: choose target\nEsc / right: cancel" else ""
    val repairTooltip: String get() = if (canRepair)
        "Repair unit\nNo credit cost\nRange ${(repairRange ?: 230.0).toInt()}\nLeft: choose target\nEsc / right: cancel" else ""
}

data class SubmarineDepthActionView(val surface: Boolean, val title: String, val tooltip: String)
data class AmphibiousFlightActionView(val flying: Boolean, val title: String, val tooltip: String, val available: Boolean)

data class TransportUnloadActionView(val unloading: Boolean, val title: String, val available: Boolean,
                                     val occupiedSlots: Int, val capacity: Int, val passengerCount: Int)
data class CustomUnitActionView(
    val name: String,
    val title: String,
    val queued: Boolean,
    val cooldownRemaining: Int,
    val available: Boolean,
    val cancellable: Boolean,
    val progress: Float? = null,
    val groundTargeted: Boolean = false,
    val iconTypeId: String? = null,
    val attachmentContext: Pair<String, String>? = null,
    val price: Long? = null,
    val durationSeconds: Double? = null,
    val refundCredits: Long? = null,
    val range: Double? = null,
    val minRange: Double? = null,
    val blastRadius: Double? = null,
    val stockpileCount: Int? = null,
    val stockpileLimit: Int? = null,
    val queuedCount: Int = 0,
    val requiresEnergy: Boolean = false,
    val chargingBlocked: Boolean = false,
    val stockpileFull: Boolean = false,
    val nukesDisabled: Boolean = false,
    val lockedMustUndeploy: Boolean = false,
    val slotNumber: Int? = null,
    val targetTypeId: String? = null,
    val installTargetTypeId: String? = null,
    val upgradeTargetTypeId: String? = null,
    val isModuleCancel: Boolean = false,
    val isModuleReclaim: Boolean = false,
    val isInterceptorToggle: Boolean = false,
    val interceptorOnline: Boolean? = null,
    val isNavalAmmo: Boolean = false,
    val cannotMoveWhileConverting: Boolean = false,
    val cannotCancel: Boolean = false,
    val offsetSlot: Int? = null,
    val offsetX: Float? = null,
    val offsetY: Float? = null,
    val hasExistingRally: Boolean = false,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
) {
    private var tooltipBuilder: (() -> String)? = null
    private var cachedTooltip: String? = null

    internal fun withLazyTooltip(builder: () -> String): CustomUnitActionView = apply {
        tooltipBuilder = builder
        cachedTooltip = null
    }

    internal fun copyPreservingTooltip(
        title: String = this.title,
        available: Boolean = this.available,
    ): CustomUnitActionView = copy(title = title, available = available).also { copyInstance ->
        copyInstance.tooltipBuilder = this.tooltipBuilder
        copyInstance.cachedTooltip = this.cachedTooltip
    }

    val tooltip: String
        get() = cachedTooltip ?: (tooltipBuilder?.invoke() ?: "").also { cachedTooltip = it }
}

/** The native onlyOneUnitAtATime launch flag selects one eligible member per command. */
internal fun nuclearLaunchMember(view: PlayerObservation, ids: Set<String>, cancelling: Boolean = false): UnitObservation? =
    view.units.filter { it.unitId in ids && it.alive && it.ownerPlayerId == view.playerId &&
        it.unitActions?.actions?.any { action -> action.name == "launchNuke" } == true &&
        it.constructionProgress >= 1f && it.carriedBy == null }
        .sortedBy { it.unitId }.let { members ->
            members.firstOrNull { unit -> unit.unitActions?.actions?.any {
                it.name == "launchNuke" && if (cancelling) it.queueIndex != null else it.available
            } == true } ?: members.firstOrNull()
        }

internal data class BattleActionRow(
    val id: String,
    val title: String,
    val enabled: Boolean,
    val cancelId: String? = null,
    val cancelEnabled: Boolean = false,
    val target: Boolean = false,
    val attachment: Pair<String, String>? = null,
    val hint: String = "",
    val iconType: String? = null,
    val progress: Float? = null,
)

internal fun ActionMenuView.battleActions(): List<BattleActionRow> = buildList {
    for (entry in production) add(BattleActionRow("produce:${entry.typeId}",
        "${entry.title}\n$${entry.price}" + if (entry.count > 0) " · ${entry.count}" else "",
        entry.affordable, "cancel-production:${entry.typeId}", entry.count > 0, hint = entry.tooltip,
        iconType = entry.typeId, progress = entry.progress))
    for (entry in upgrades) add(BattleActionRow("upgrade:${entry.actionKey}", entry.cardText.replace('\n', ' '),
        entry.affordable && entry.canTriggerAny, "cancel-upgrade:${entry.actionKey}", entry.canCancelAny, hint = entry.tooltip,
        iconType = entry.targetTypeId, progress = entry.progress))
    for (entry in unitActions) {
        val status = entry.progress?.let { " · ${(it * 100).toInt()}%" }.orEmpty()
        add(BattleActionRow("unit-action:${entry.name}", entry.title + status, entry.available,
            "cancel-unit-action:${entry.name}".takeIf { entry.cancellable }, entry.cancellable,
            target = entry.groundTargeted, attachment = entry.attachmentContext, hint = entry.tooltip,
            iconType = entry.iconTypeId, progress = entry.progress))
    }
    for (entry in construction) add(BattleActionRow("choose-construction:${entry.typeId}",
        "${entry.panelTitle}\n$${entry.price}", true, target = true, hint = entry.tooltip, iconType = entry.typeId))
    depthAction?.let { add(BattleActionRow(if (it.surface) "submarine-surface" else "submarine-dive", it.title, true, hint = it.tooltip)) }
    flightAction?.let { add(BattleActionRow(if (it.flying) "amphibious-fly" else "amphibious-dive", it.title, it.available, hint = it.tooltip)) }
    transportAction?.let { add(BattleActionRow(if (it.unloading) "transport-unload" else "transport-cancel-unload",
        "${it.title}\n${it.occupiedSlots}/${it.capacity} · ${it.passengerCount}", it.available,
        hint = "${it.title}\nCargo ${it.occupiedSlots} / ${it.capacity}\nPassengers ${it.passengerCount}")) }
    if (canMaintain) add(BattleActionRow("choose-reclaim", "Reclaim", true, target = true, hint = reclaimTooltip))
    if (canRepair) add(BattleActionRow("choose-repair", "Repair", true, target = true, hint = repairTooltip))
}

internal fun desktopPrimaryHeading(
    menu: ActionMenuView,
    unit: UnitObservation?,
    selectedIds: Set<String>,
): String? = menu.selectedTitle?.let { title ->
    val hp = unit?.health
    val maximum = unit?.maxHealth
    val owner = if (selectedIds.size > 1 && unit != null) {
        val number = selectedIds.sorted().indexOf(unit.unitId) + 1
        "$title · Primary #$number"
    } else title
    val health = if (hp != null && maximum != null) "\n${hp.toInt()} / ${maximum.toInt()} HP" else ""
    val cargo = unit?.transport?.let { "\nCargo ${it.occupiedSlots}/${it.capacity} · ${it.passengerCount}" }.orEmpty()
    owner + health + cargo
}
