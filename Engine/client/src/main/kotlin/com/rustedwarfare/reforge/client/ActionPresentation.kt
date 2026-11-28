package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.BlinkWork
import com.rustedwarfare.reforge.core.content.SingleSelectionButton
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.UpgradeActionProfile
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.sim.*
import java.util.Collections
import java.util.Locale

/** One fixed catalogue per match. Short panel labels and full feedback labels keep their existing roles. */
internal class ActionCatalogue(private val definitions: Map<String, UnitDefinition>, private val nukesEnabled: Boolean = true,
    singleSelectionButtons: Map<String, SingleSelectionButton> = emptyMap()) {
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
        "extractorT1" to Names("Extractor T1", "Extractor"), "extractorT2" to Names("Extractor T2", "Unit"),
        "extractorT3" to Names("Extractor T3", "Unit"), "fabricatorT1" to Names("Fabricator T1", "Fabricator"),
        "fabricatorT2" to Names("Fabricator T2", "Unit"), "fabricatorT3" to Names("Fabricator T3", "Unit"),
        "c_turret_t1" to Names("Turret"), "c_turret_t2_gun" to Names("Gun T2", "Unit"),
        "c_turret_t1_artillery" to Names("Artillery", "Unit"), "laserDefence" to Names("Laser Shield"))
    fun title(type: String, panel: Boolean = false): String = names[type]?.let { if (panel) it.panel else it.full }
        ?: type

    private fun attachmentAction(action: UnitActionObservation, overview: AttachmentOverview,
                                 state: UnitActionsObservation): CustomUnitActionView {
        val slot = overview.slots.firstOrNull { action.name == "selectSlot${it.number}" }
        if (slot != null) {
            val label = "Slot ${slot.number}"
            val status = if (slot.progress < 1f) " · ${(slot.progress * 100f).toInt()}%" else ""
            return CustomUnitActionView(action.name, label, "$label · ${title(slot.typeId)}$status",
                false, 0, action.available, false)
        }
        if (action.name == "selectSlotBuild")
            return CustomUnitActionView(action.name, "Build", "Return to chassis actions", false, 0, action.available, false)
        if (action.name == "blinkQueued")
            return CustomUnitActionView(action.name, "Charging", "Chassis is charging Blink", true, 0,
                false, false, action.progress)

        val selected = overview.slots.single { it.number == overview.selectedSlot }
        val module = checkNotNull(definitions.getValue(selected.typeId).attachmentModule)
        if (action.name == "blink")
            return CustomUnitActionView(action.name, "Blink", "Select a HOVER-passable point within 700 of this slot.",
                action.queueIndex != null, action.cooldownRemaining, action.available, action.queueIndex != null,
                action.progress, groundTargeted = true, iconTypeId = selected.typeId,
                attachmentContext = selected.unitId to selected.typeId)
        if (module.interception != null && action.name in setOf("buildAntiNuke", "isEnabled", "isDisabled")) {
            val ammo = checkNotNull(state.stockpile)
            val online = checkNotNull(state.interceptorOnline)
            val building = action.name == "buildAntiNuke"
            val queued = action.queueIndex != null
            val title = if (building) "Ammo $ammo" else if (online) "Disable" else "Enable"
            val details = if (building) "\nCost 3000 / 23.8s\nRight-click to cancel one queued round" else ""
            return CustomUnitActionView(action.name, title,
                "Anti-nuke module · Slot ${selected.number}\n${if (online) "Online" else "Offline"}\nAmmo $ammo" +
                    " / Queued ${state.queue.count { it.name == "buildAntiNuke" }}$details",
                queued, 0, action.available, building && queued, action.progress,
                iconTypeId = selected.typeId, attachmentContext = selected.unitId to selected.typeId)
        }
        val install = module.installs.singleOrNull { it.action == action.name }
        val upgrade = module.upgrades.singleOrNull { it.action == action.name }
        val name = when {
            install != null -> "Add ${title(install.targetTypeId, panel = true)}"
            upgrade != null -> title(upgrade.targetTypeId, panel = true)
            action.name == "cancel" -> "Cancel"
            else -> "Reclaim"
        }
        val details = when {
            action.cooldownRemaining > 0 -> String.format(Locale.ROOT, "Cooling %.1fs", action.cooldownRemaining / 1000f)
            install != null -> "Cost ${install.cost}"
            upgrade != null -> "Cost ${upgrade.cost} / ${(upgrade.ticks / 60f).toInt()}s"
            action.name == "cancel" -> "Refund ${module.cancel?.refund}"
            else -> "Refund ${module.reclaim?.refund}"
        }
        val queued = action.queueIndex != null
        val label = if (upgrade == null) name else "Upgrade to ${title(upgrade.targetTypeId)}"
        val progress = if (queued) {
            val status = if (upgrade != null && selected.progress < 1f) "Waiting for construction"
                else "Queued ${((action.progress ?: 0f) * 100f).toInt()}%"
            "\n$status\nRight-click to cancel"
        } else ""
        return CustomUnitActionView(action.name, name, "$label\nSlot ${selected.number}\n$details$progress",
            queued, action.cooldownRemaining, action.available, queued,
            action.progress, iconTypeId = install?.targetTypeId ?: upgrade?.targetTypeId ?: selected.typeId,
            attachmentContext = selected.unitId to selected.typeId)
    }
    fun nominalIncome(type: String): Float? = definitions[type]?.income?.let { it.credits * 40f / it.period }
    private val nominalSeconds = mapOf("extractorT1" to "27.7", "extractorT2" to "55.5",
        "fabricatorT1" to "65.6", "fabricatorT2" to "93.3")
    private val construction = definitions.mapValues { (_, d) -> d.siteConstruction?.let { build ->
        ConstructionActionView(d.id, title(d.id), d.imagePath, build.price, checkNotNull(d.maximumHealth), build.rate,
            when (d.id) {
                "c_turret_t1" -> "X ${title(d.id, panel = true)}"
                "laserDefence" -> "J ${title(d.id, panel = true)}"
                else -> title(d.id, panel = true)
            }, "${title(d.id)} (\$${build.price})\n" +
                String.format(Locale.ROOT, "%.1fs\nHP %d\n", 1.0 / build.rate / 60.0, checkNotNull(d.maximumHealth).toInt()) +
                (nominalIncome(d.id)?.let { "Income +\$${it.toInt()}\n" } ?: "") + "Left: choose site\nEsc / right: cancel")
    } }
    private val production = definitions.mapValues { (_, definition) -> definition.build?.let { build ->
        val engineer = definition.maintenance == com.rustedwarfare.reforge.core.content.MaintenanceProfile.MECH_ENGINEER
        ProductionActionView(definition.id, title(definition.id),
            if (engineer) checkNotNull(definition.combat?.turretImagePath) else definition.imagePath,
            if (engineer) 1 else definition.totalFrames,
            build.price, build.rate, definition.maximumHealth, definition.movement.moveSpeed, 0, null, false)
    } }

    private fun production(view: PlayerObservation, queue: FactoryQueueObservation?): List<ProductionActionView> {
        val factory = view.units.singleOrNull { it.unitId == queue?.factoryId } ?: return emptyList()
        val definition = definitions.getValue(factory.typeId)
        if (factory.constructionProgress < 1f && definition.productionRequiresCompletedConstruction) return emptyList()
        return immutable(definitions.getValue(factory.typeId).production?.unitTypeIds.orEmpty().map { type ->
            val base = checkNotNull(production[type])
            val action = base.copy(rate = base.rate * checkNotNull(definition.production).speedMultiplier)
            val items = checkNotNull(queue).items
            val affordable = affordable(view, action.price)
            action.copy(count = items.count { it.typeId == type },
                progress = items.firstOrNull()?.takeIf { it.typeId == type }?.progress,
                affordable = affordable, tooltip = "${action.title} (\$${action.price})\n" +
                    String.format(Locale.ROOT, "%.1fs\nHP %d\nSpeed %.2f\n", 1.0 / action.rate / 60.0,
                        action.maximumHealth?.toInt() ?: 0, action.moveSpeed) +
                    (if (affordable) "Left: produce" else "Insufficient funds") + "\nRight: cancel one")
        })
    }

    private fun affordable(view: PlayerObservation, price: Long): Boolean = view.credits?.let { it >= price.toDouble() }
        ?: (view.balance?.let { it >= price } == true)

    private fun selectionButton(action: CustomUnitActionView, button: SingleSelectionButton?, single: Boolean): CustomUnitActionView? {
        if (button == null) return action
        if (single && action.available && !action.groundTargeted) return action.copy(title = button.label)
        return action.takeIf { it.cancellable }?.copy(available = false)
    }

    fun menu(view: PlayerObservation, ids: Set<String>, primary: String?, localControl: Boolean,
             maintenance: Boolean): ActionMenuView {
        val selected = view.units.singleOrNull { it.unitId == primary }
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
            val point = factory?.rally
            val hint = if (point == null) "Left: choose rally point" else "Left: change point\nRight: clear point"
            CustomUnitActionView("setRally", "Rally point", hint, false, 0, true, point != null, groundTargeted = true)
        }
        val unitActions = immutable(actionOwners.mapNotNull { (action, actionUnit) ->
            val button = singleSelectionButtons[actionUnit.typeId]?.takeIf { it.action == action.name }
            val single = ownSingle?.unitId == actionUnit.unitId
            val unitDefinition = definitions.getValue(actionUnit.typeId)
            actionUnit.attachmentOverview?.let {
                unitDefinition.attachmentLayout?.offsetActions?.get(action.name)?.let { offset ->
                    if (!single) return@mapNotNull null
                    val hint = "Slot ${offset.slot} · X ${offset.x}, Y ${offset.y}"
                    return@mapNotNull CustomUnitActionView(action.name, action.name, hint, false, 0, action.available, false)
                }
                val viewAction = attachmentAction(action, it, checkNotNull(actionUnit.unitActions))
                return@mapNotNull selectionButton(viewAction, button, single)
            }
            val definition = unitDefinition?.customActions?.actions?.singleOrNull { it.name == action.name }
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
            val status = if (action.queueIndex != null) "Queued ${(action.progress!! * 100f).toInt()}%" else if (action.cooldownRemaining > 0)
                String.format(Locale.ROOT, "Cooling %.1fs", action.cooldownRemaining / 1000f) else "Ready"
            val motion = when {
                unitDefinition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.AUTHORED_MOBILE &&
                    definition?.targetTypeId != null -> buildString {
                        if (definition.cannotMove) append("Movement locked while converting\n")
                        append(if (definition.canPlayerCancel) "Right on card: cancel" else "Cannot cancel")
                    }
                else -> when (action.name) { "deploy" -> "Movement locked while deploying\nCannot cancel"
                "undeploy" -> "Fixed until undeployed\nCannot cancel"
                "surface", "dive" -> "Movement locked while converting\nRight: cancel"; else -> "Movement orders continue" }
            }
            val targetedBlink = blinkWork is BlinkWork.Teleport
            val tooltip = if (blinkWork != null && blink != null) {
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
                    stockpile + ammoQueued >= navalAmmo.queueLimit -> "Stockpile limit reached"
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
            val viewAction = CustomUnitActionView(action.name, title, tooltip,
                action.queueIndex != null, action.cooldownRemaining, action.available && affordable,
                cancelAction?.queueIndex != null && cancelUnit?.let { selected ->
                    nuclear || definitions.getValue(selected.typeId).customActions?.actions?.singleOrNull { it.name == action.name }
                        ?.canPlayerCancel == true
                } == true, action.progress, groundTargeted = launch != null || targetedBlink || action.name == "launchNuke",
                iconTypeId = launch?.payloadUnitTypeId)
            selectionButton(viewAction, button, single)
        } + listOfNotNull(rally))
        val profiles = ownPrimary?.takeUnless { it.constructionProgress < 1f &&
            definitions.getValue(it.typeId).className == "AuthoredBuilding" }
            ?.let { definitions.getValue(it.typeId).upgrades?.actions }.orEmpty()
        val upgradeQueue = if (profiles.isEmpty()) null else view.upgradeQueues.firstOrNull { it.unitId == primary }
        val upgrades = immutable(profiles.map { profile ->
            val item = upgradeQueue?.items?.firstOrNull { it.actionKey == profile.actionKey }
            val seconds = nominalSeconds[selected?.typeId]
            val source = selected?.let { definitions.getValue(it.typeId) }
            val authoredEconomy = source?.className == "AuthoredEconomicBuilding"
            val kind = if (source?.production != null) UpgradePresentationKind.FACTORY
                else if (authoredEconomy) UpgradePresentationKind.ECONOMIC_BRANCH
                else if (seconds != null) UpgradePresentationKind.ECONOMIC else UpgradePresentationKind.DEFENSE
            val title = when (kind) {
                UpgradePresentationKind.ECONOMIC -> "Upgrade - T${profile.targetTypeId.last()}"
                UpgradePresentationKind.ECONOMIC_BRANCH -> profile.actionKey.replace('_', ' ').replaceFirstChar { it.titlecase() }
                else -> title(profile.targetTypeId, panel = true)
            }
            val affordable = affordable(view, profile.price)
            val cardText = if (kind == UpgradePresentationKind.ECONOMIC)
                "U $title${if (item != null) " (1)" else ""}\n" +
                    (item?.let { "${(it.progress * 100f).toInt()}%" } ?: "\$${profile.price}")
                else title + (item?.let { "\n(1) ${(it.progress * 100f).toInt()}%" } ?:
                    if (profile.completionCredits == 0L) "\n\$${profile.price}" else "\n+\$${profile.completionCredits}")
            val tooltip = "$title (\$${profile.price})\n" + if (kind == UpgradePresentationKind.ECONOMIC)
                "${seconds}s\nIncome +\$${nominalIncome(checkNotNull(selected).typeId)?.toInt() ?: 0} -> +\$${nominalIncome(profile.targetTypeId)?.toInt() ?: 0}\n" +
                    (if (affordable) "Left: upgrade" else "Insufficient funds") + "\nRight: cancel one"
                else if (kind == UpgradePresentationKind.ECONOMIC_BRANCH)
                    String.format(Locale.ROOT, "%.1fs\n", 1.0 / profile.rate / 60.0) +
                        (if (profile.completionCredits > 0L) "Refund +\$${profile.completionCredits} on completion\n"
                        else "Income +\$${source?.income?.credits?.toInt()} -> +\$${definitions[profile.targetTypeId]?.income?.credits?.toInt()}\n") +
                        (if (affordable) "Left: queue" else "Insufficient funds") + "\nRight: cancel one"
                else (if (kind == UpgradePresentationKind.FACTORY)
                    String.format(Locale.ROOT, "%.1fs\n", 1.0 / profile.rate / 60.0) else "") +
                    (item?.let { "Queue 1\n${(it.progress * 100f).toInt()}%\n" } ?: "") +
                    "Left: upgrade\n" + (if (kind == UpgradePresentationKind.FACTORY) "Right: cancel one" else "Cancel: cancel one")
            UpgradeActionView(profile, kind, title, cardText, tooltip, item?.progress, affordable)
        })
        val primaryWorkers = if (ownPrimary == null) emptyList() else view.units.filter {
            it.unitId in ids && controllable(it) && it.typeId == ownPrimary.typeId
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
        val workerText = if (buildings.isEmpty() && !nativeMaintenance || primaryWorkers.isEmpty()) null else workerText(primaryWorkers.sortedBy { it.unitId }, view)
        val info = if (ids.isEmpty()) null else if (ids.size > 1) workerText else selected?.let { unit ->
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
                    if (it.exhausted) " LOCKED" else "") } ?: "") + (workerText?.let { "\n$it" } ?: "")
        }
        return ActionMenuView(view.credits, production(view, factory), buildings, upgrades, factory, upgradeQueue,
            ownPrimary != null && definitions.getValue(ownPrimary.typeId).let { definition ->
                definition.maintenance != null && definition.authoredMaintenance?.canReclaim != false ||
                    maintenance && ownPrimary.typeId == "builder" && definition.builder != null
            },
            workerText, info, selected?.let { title(it.typeId, panel = true) },
            view.units.filter { it.alive && it.ownerPlayerId == view.playerId && it.constructionProgress >= 1f }
                .sumOf { nominalIncome(it.typeId)?.toDouble() ?: 0.0 }.toFloat(),
            upgradeQueue?.items?.joinToString("") { item ->
                val action = upgrades.firstOrNull { it.actionKey == item.actionKey }
                val name = when (action?.kind) {
                    UpgradePresentationKind.FACTORY, UpgradePresentationKind.ECONOMIC_BRANCH -> action.title
                    else -> if (item.actionKey == "upgrade_gun") "Gun" else "Art"
                }
                "  $name ${(item.progress * 100f).toInt()}%"
            }.orEmpty(), view.balance, depthAction, flightAction, transportAction, unitActions, nativeMaintenance,
            if (nativeMaintenance && primaryWorkers.isNotEmpty()) primaryWorkers.minOf { definitions.getValue(it.typeId).builder?.range?.toDouble() ?: 230.0 } else null)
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
data class UpgradeActionView(val profile: UpgradeActionProfile, val kind: UpgradePresentationKind,
    val title: String, val cardText: String, val tooltip: String, val progress: Float?, val affordable: Boolean) {
    val actionKey: String get() = profile.actionKey
    val targetTypeId: String get() = profile.targetTypeId
    val price: Long get() = profile.price
}
data class ActionMenuView(val credits: Double? = null, val production: List<ProductionActionView> = emptyList(),
    val construction: List<ConstructionActionView> = emptyList(), val upgrades: List<UpgradeActionView> = emptyList(),
    val factoryQueue: FactoryQueueObservation? = null, val upgradeQueue: UpgradeQueueObservation? = null,
    val canMaintain: Boolean = false, val workerQueueText: String? = null, val selectedUnitInfo: String? = null,
    val selectedTitle: String? = null, val totalNominalIncome: Float = 0f, val upgradeQueueText: String = "",
    val balance: Long? = null, val depthAction: SubmarineDepthActionView? = null,
    val flightAction: AmphibiousFlightActionView? = null, val transportAction: TransportUnloadActionView? = null,
    val unitActions: List<CustomUnitActionView> = emptyList(), val canRepair: Boolean = false,
    val repairRange: Double? = null) {
    val reclaimTooltip: String get() = if (canMaintain)
        "Reclaim own ${if (canRepair) "unit" else "building"}\nCredits returned on completion\nLeft: choose target\nEsc / right: cancel" else ""
    val repairTooltip: String get() = if (canRepair)
        "Repair unit\nNo credit cost\nRange ${(repairRange ?: 230.0).toInt()}\nLeft: choose target\nEsc / right: cancel" else ""
}

data class SubmarineDepthActionView(val surface: Boolean, val title: String, val tooltip: String)
data class AmphibiousFlightActionView(val flying: Boolean, val title: String, val tooltip: String, val available: Boolean)

data class TransportUnloadActionView(val unloading: Boolean, val title: String, val available: Boolean,
                                     val occupiedSlots: Int, val capacity: Int, val passengerCount: Int)
data class CustomUnitActionView(val name: String, val title: String, val tooltip: String,
    val queued: Boolean, val cooldownRemaining: Int, val available: Boolean, val cancellable: Boolean,
    val progress: Float? = null, val groundTargeted: Boolean = false, val iconTypeId: String? = null,
    val attachmentContext: Pair<String, String>? = null)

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
        entry.affordable && entry.progress == null, "cancel-upgrade:${entry.actionKey}", entry.progress != null, hint = entry.tooltip,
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
