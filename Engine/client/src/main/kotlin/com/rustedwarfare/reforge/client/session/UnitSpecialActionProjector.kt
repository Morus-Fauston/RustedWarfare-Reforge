package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.sim.AttachmentOverview
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.ceil
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*

/**
 * Pure, zero-GL projector for common tactical commands, attachment slots, target-type utility keys
 * (rally/reclaim/repair), submarine/flight/transport toggles, and custom unit actions (`ENG-P024-006`).
 */
internal object UnitSpecialActionProjector {

    fun projectCommonCommands(
        session: MatchViewSnapshot,
        touchControls: Boolean,
        language: UiLanguage,
        attackMoveMode: Boolean,
        patrolMode: Boolean,
        guardMode: Boolean,
        formationMoveMode: Boolean = false,
        formationDeployMode: Boolean = false,
        rallyWaitMode: Boolean = false,
        keyBindings: KeyBindings = KeyBindings.DEFAULT,
    ): List<HudCommonCommandModel> {
        if (!session.canPatrol) return emptyList()
        fun hotkeyBadge(action: KeyBindAction): String {
            if (touchControls) return ""
            val chord = keyBindings.chordOf(action)
            return if (chord.isUnbound) "" else chord.shortBadgeLabel(language)
        }
        return buildList {
            add(
                HudCommonCommandModel(
                    id = "stop",
                    iconName = "rw-stop",
                    label = UiStrings.get("stop", language),
                    hotkey = hotkeyBadge(KeyBindAction.STOP),
                    active = false,
                    enabled = true,
                ),
            )
            if (session.canAttackMove) {
                add(
                    HudCommonCommandModel(
                        id = "choose-attack-move",
                        iconName = "rw-attack-move",
                        label = UiStrings.get("attackMove", language),
                        hotkey = hotkeyBadge(KeyBindAction.ATTACK_MOVE),
                        active = attackMoveMode,
                        enabled = true,
                    ),
                )
            }
            if (touchControls && session.canFormationMove) {
                add(
                    HudCommonCommandModel(
                        id = "choose-formation-move",
                        iconName = "rw-move",
                        label = UiStrings.get("formationMove", language),
                        hotkey = "",
                        active = formationMoveMode,
                        enabled = true,
                    ),
                )
            }
            if (session.canCohortCommand || session.canFormationMove) {
                add(
                    HudCommonCommandModel(
                        id = "choose-formation-deploy",
                        iconName = "rw-rally",
                        label = UiStrings.get("hud.formation.deploy", language),
                        hotkey = hotkeyBadge(KeyBindAction.FORMATION_DEPLOY),
                        active = formationDeployMode,
                        enabled = true,
                    ),
                )
                add(
                    HudCommonCommandModel(
                        id = "choose-rally-wait",
                        iconName = "rw-move",
                        label = UiStrings.get("hud.formation.rally", language),
                        hotkey = hotkeyBadge(KeyBindAction.RALLY_WAIT),
                        active = rallyWaitMode,
                        enabled = true,
                    ),
                )
            }
            if (session.pendingFullRallyMissionId != null) {
                add(
                    HudCommonCommandModel(
                        id = "release-rally",
                        iconName = "rw-move",
                        label = UiStrings.get("hud.formation.releaseRally", language),
                        hotkey = "",
                        active = false,
                        enabled = true,
                    ),
                )
            }
            add(
                HudCommonCommandModel(
                    id = "choose-patrol",
                    iconName = "rw-patrol",
                    label = UiStrings.get("patrol", language),
                    hotkey = hotkeyBadge(KeyBindAction.PATROL),
                    active = patrolMode,
                    enabled = true,
                ),
            )
            if (session.canGuard) {
                add(
                    HudCommonCommandModel(
                        id = "choose-guard",
                        iconName = "rw-guard",
                        label = UiStrings.get("guard", language),
                        hotkey = hotkeyBadge(KeyBindAction.GUARD),
                        active = guardMode,
                        enabled = true,
                    ),
                )
            }
            if (session.canHoldPosition) {
                add(
                    HudCommonCommandModel(
                        id = "hold-position",
                        iconName = "rw-hold",
                        label = UiStrings.get("holdPosition", language),
                        hotkey = hotkeyBadge(KeyBindAction.HOLD_POSITION),
                        active = session.isHoldPositionActive,
                        enabled = true,
                    ),
                )
            }
        }
    }

    fun projectAttachmentSlots(
        session: MatchViewSnapshot,
        attachmentOverview: AttachmentOverview?,
        language: UiLanguage,
    ): List<HudAttachmentSlotModel> {
        return attachmentOverview?.slots?.map { slot ->
            val isEmpty = session.isEmptyAttachmentModule(slot.typeId)
            val title = if (isEmpty) UiStrings.get("empty", language) else session.localizedUnitTitle(slot.typeId, language, panel = false)
            HudAttachmentSlotModel(
                slotNumber = slot.number,
                unitId = slot.unitId,
                typeId = slot.typeId,
                empty = isEmpty,
                selected = attachmentOverview.selectedSlot == slot.number,
                progress = slot.progress,
                title = title,
            ).withLazyTooltip {
                val statusLine = when {
                    isEmpty -> UiStrings.get("slotEmpty", language)
                    slot.progress < 0.999f -> "${(slot.progress * 100f).roundToInt().coerceIn(0, 100)}%"
                    else -> session.localizedUnitDescription(slot.typeId, language)
                }
                HudActionTooltipModel(
                    title = "${UiStrings.format("slotPrefix", "N" to slot.number, language = language)} · $title",
                    priceText = null,
                    description = statusLine,
                    rows = emptyList(),
                    footnote = UiStrings.get("leftUse", language),
                )
            }
        } ?: emptyList()
    }

    fun appendPrimaryTargetUtilityKeys(
        menu: ActionMenuView,
        slotPageActive: Boolean,
        activeGroundActionName: String?,
        reclaimMode: Boolean,
        repairMode: Boolean,
        language: UiLanguage,
        out: MutableList<HudActionKeyModel>,
    ) {
        val rallyAction = menu.unitActions.firstOrNull { it.name == "setRally" }
        if (rallyAction != null) {
            val active = activeGroundActionName == "setRally"
            val rallyTitle = UiStrings.get("rally", language)
            out += HudActionKeyModel(
                id = "unit-action:setRally",
                cancelId = if (rallyAction.cancellable) "cancel-unit-action:setRally" else null,
                title = rallyTitle,
                unitIconTypeId = null,
                commandIconName = "rw-rally",
                priceText = null,
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = if (active) HudActionKeyState.ACTIVE_MODE else if (rallyAction.available) HudActionKeyState.READY else HudActionKeyState.DISABLED,
                enabled = rallyAction.available,
                cancelEnabled = rallyAction.cancellable,
                isTargetAction = true,
                attachmentContext = rallyAction.attachmentContext,
            ).withLazyTooltip {
                val rallyDesc = UiStrings.get(if (rallyAction.hasExistingRally) "rallyDescSet" else "rallyDescChoose", language)
                HudActionTooltipModel(
                    title = rallyTitle,
                    priceText = null,
                    description = rallyDesc,
                    rows = emptyList(),
                    footnote = UiStrings.get(if (rallyAction.cancellable) "leftQueue" else "leftTarget", language),
                )
            }
        }

        if (menu.canMaintain && !slotPageActive) {
            val reclaimTitle = UiStrings.get("reclaim", language)
            val canRepairFlag = menu.canRepair
            out += HudActionKeyModel(
                id = "choose-reclaim",
                cancelId = null,
                title = reclaimTitle,
                unitIconTypeId = null,
                commandIconName = "rw-reclaim",
                priceText = null,
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = if (reclaimMode) HudActionKeyState.ACTIVE_MODE else HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = false,
                isTargetAction = true,
                attachmentContext = null,
            ).withLazyTooltip {
                val reclaimDesc = UiStrings.get(if (canRepairFlag) "reclaimUnitDesc" else "reclaimBldgDesc", language)
                HudActionTooltipModel(
                    title = reclaimTitle,
                    priceText = null,
                    description = reclaimDesc,
                    rows = emptyList(),
                    footnote = UiStrings.get("leftTarget", language),
                )
            }
        }

        if (menu.canRepair && !slotPageActive) {
            val repairTitle = UiStrings.get("repair", language)
            val repairRangeVal = menu.repairRange ?: 230.0
            out += HudActionKeyModel(
                id = "choose-repair",
                cancelId = null,
                title = repairTitle,
                unitIconTypeId = null,
                commandIconName = "rw-repair",
                priceText = null,
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = if (repairMode) HudActionKeyState.ACTIVE_MODE else HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = false,
                isTargetAction = true,
                attachmentContext = null,
            ).withLazyTooltip {
                val repairRows = listOf(
                    HudTooltipRow(UiStrings.get("range", language), repairRangeVal.roundToInt().toString()),
                )
                HudActionTooltipModel(
                    title = repairTitle,
                    priceText = null,
                    description = UiStrings.get("repairUnitDesc", language),
                    rows = repairRows,
                    footnote = UiStrings.get("leftTarget", language),
                )
            }
        }
    }

    fun appendMobilityAndTransportKeys(
        session: MatchViewSnapshot,
        primary: UnitObservation,
        menu: ActionMenuView,
        activeGroundActionName: String?,
        language: UiLanguage,
        out: MutableList<HudActionKeyModel>,
    ) {
        menu.depthAction?.let { depth ->
            val sub = primary.submarine
            val transitioning = sub != null && sub.surfaceIntent != null && sub.surfaceIntent == sub.underwater
            val transitionProgress = if (transitioning) {
                val h = primary.height.toFloat()
                if (sub.surfaceIntent == true) ((h + 8f) / 9f).coerceIn(0.05f, 0.95f)
                else ((1f - h) / 9f).coerceIn(0.05f, 0.95f)
            } else null
            val showSurface = if (transitioning) (sub.surfaceIntent == true) else depth.surface
            val icon = if (showSurface) "rw-surface" else "rw-dive"
            val label = UiStrings.get(if (showSurface) "surface" else "dive", language)
            out += HudActionKeyModel(
                id = if (depth.surface) "submarine-surface" else "submarine-dive",
                cancelId = null,
                title = label,
                unitIconTypeId = null,
                commandIconName = icon,
                priceText = null,
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = transitionProgress,
                state = if (transitioning) HudActionKeyState.DISABLED else HudActionKeyState.READY,
                enabled = !transitioning,
                cancelEnabled = false,
                isTargetAction = false,
                attachmentContext = null,
            ).withLazyTooltip {
                val desc = UiStrings.get(if (showSurface) "surfaceDesc" else "diveDesc", language)
                HudActionTooltipModel(label, null, desc, emptyList(), UiStrings.get("leftUse", language))
            }
        }

        menu.flightAction?.let { flight ->
            val jet = primary.amphibiousJet
            val transitioning = jet != null && jet.flyingIntent != null && jet.flyingIntent == jet.underwater
            val transitionProgress = if (transitioning) {
                val h = primary.height.toFloat()
                if (jet.flyingIntent == true) ((h + 8f) / 28f).coerceIn(0.05f, 0.95f)
                else ((20f - h) / 28f).coerceIn(0.05f, 0.95f)
            } else null
            val showTakeoff = if (transitioning) (jet.flyingIntent == true) else flight.flying
            val icon = if (showTakeoff) "rw-takeoff" else "rw-land"
            val label = UiStrings.get(if (showTakeoff) "takeoff" else "land", language)
            val canClick = flight.available && !transitioning
            out += HudActionKeyModel(
                id = if (flight.flying) "amphibious-fly" else "amphibious-dive",
                cancelId = null,
                title = label,
                unitIconTypeId = null,
                commandIconName = icon,
                priceText = null,
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = transitionProgress,
                state = if (canClick) HudActionKeyState.READY else HudActionKeyState.DISABLED,
                enabled = canClick,
                cancelEnabled = false,
                isTargetAction = false,
                attachmentContext = null,
            ).withLazyTooltip {
                val desc = when {
                    showTakeoff -> UiStrings.get("takeoffDesc", language)
                    flight.available -> UiStrings.get("landDesc", language)
                    else -> UiStrings.get("landNeedWaterDesc", language)
                }
                HudActionTooltipModel(label, null, desc, emptyList(), UiStrings.get("leftUse", language))
            }
        }

        menu.transportAction?.let { tr ->
            val movingToUnload = session.hasPendingUnload(primary.unitId)
            if (tr.unloading && !movingToUnload) {
                val targetAvailable = session.canTargetUnload()
                val unloadActive = activeGroundActionName == "transport-unload-target"
                val unloadLabel = UiStrings.get("unload", language)
                val unloadState = when {
                    unloadActive -> HudActionKeyState.ACTIVE_MODE
                    targetAvailable -> HudActionKeyState.READY
                    else -> HudActionKeyState.DISABLED
                }
                out += HudActionKeyModel(
                    id = "transport-unload-target",
                    cancelId = null,
                    title = unloadLabel,
                    unitIconTypeId = null,
                    commandIconName = "rw-unload",
                    priceText = null,
                    noteText = if (!targetAvailable && tr.passengerCount == 0) UiStrings.get("empty", language) else null,
                    hotkeyLabel = null,
                    queueBadgeCount = 0,
                    progress = null,
                    state = unloadState,
                    enabled = targetAvailable,
                    cancelEnabled = false,
                    isTargetAction = true,
                    attachmentContext = null,
                ).withLazyTooltip {
                    val rows = listOf(HudTooltipRow(UiStrings.get("cargo", language), "${tr.occupiedSlots}/${tr.capacity}"))
                    HudActionTooltipModel(unloadLabel, null, UiStrings.get("unloadTargetDesc", language), rows, UiStrings.get("leftTarget", language))
                }
                val hereLabel = UiStrings.get("unloadHere", language)
                out += HudActionKeyModel(
                    id = "transport-unload",
                    cancelId = null,
                    title = hereLabel,
                    unitIconTypeId = null,
                    commandIconName = "rw-load",
                    priceText = null,
                    noteText = if (!tr.available && tr.passengerCount == 0) UiStrings.get("empty", language) else null,
                    hotkeyLabel = null,
                    queueBadgeCount = 0,
                    progress = null,
                    state = if (tr.available) HudActionKeyState.READY else HudActionKeyState.DISABLED,
                    enabled = tr.available,
                    cancelEnabled = false,
                    isTargetAction = false,
                    attachmentContext = null,
                ).withLazyTooltip {
                    val rows = listOf(HudTooltipRow(UiStrings.get("cargo", language), "${tr.occupiedSlots}/${tr.capacity}"))
                    HudActionTooltipModel(hereLabel, null, UiStrings.get("unloadHereDesc", language), rows, UiStrings.get("leftUse", language))
                }
            } else {
                val cancelLabel = UiStrings.get("cancelBtn", language)
                val cancelAvailable = movingToUnload || tr.available
                out += HudActionKeyModel(
                    id = "transport-cancel-unload",
                    cancelId = null,
                    title = cancelLabel,
                    unitIconTypeId = null,
                    commandIconName = "rw-cancel",
                    priceText = null,
                    noteText = "${tr.occupiedSlots}/${tr.capacity}",
                    hotkeyLabel = null,
                    queueBadgeCount = 0,
                    progress = null,
                    state = if (cancelAvailable) HudActionKeyState.READY else HudActionKeyState.DISABLED,
                    enabled = cancelAvailable,
                    cancelEnabled = false,
                    isTargetAction = false,
                    attachmentContext = null,
                ).withLazyTooltip {
                    val rows = listOf(HudTooltipRow(UiStrings.get("cargo", language), "${tr.occupiedSlots}/${tr.capacity}"))
                    HudActionTooltipModel(cancelLabel, null, UiStrings.get("cancelUnloadDesc", language), rows, UiStrings.get("leftUse", language))
                }
            }
        }
    }

    fun appendCustomUnitActionKeys(
        session: MatchViewSnapshot,
        primary: UnitObservation,
        menu: ActionMenuView,
        unitsById: Map<String, UnitObservation>,
        attachmentOverview: AttachmentOverview?,
        attachmentSlots: List<HudAttachmentSlotModel>,
        balance: Long,
        activeGroundActionName: String?,
        language: UiLanguage,
        out: MutableList<HudActionKeyModel>,
    ) {
        val slotActionNames = if (attachmentSlots.isEmpty()) emptySet() else attachmentSlots.map { "selectSlot${it.slotNumber}" }.toSet()
        val orderedUnitActions = if (menu.unitActions.isEmpty()) emptyList() else menu.unitActions
            .filter { it.name != "setRally" && it.name !in slotActionNames }
            .sortedBy { act ->
                when (act.name) {
                    "buildNuke", "buildAntiNuke" -> 0
                    "launchNuke" -> 1
                    else -> 2
                }
            }
        if (orderedUnitActions.isEmpty()) return

        val selectedSlotEntry = attachmentOverview?.selectedSlot?.let { num ->
            attachmentOverview.slots.firstOrNull { it.number == num }
        }
        val selectedSlotTypeId = selectedSlotEntry?.typeId
        val selectedSlotUnit = selectedSlotEntry?.unitId?.let { uid ->
            unitsById[uid]?.takeIf { it.alive }
        }
        val stockCurrent = (selectedSlotUnit ?: primary).unitActions?.stockpile ?: primary.unitActions?.stockpile
        val stockCap = session.stockpileCapacity(selectedSlotTypeId ?: primary.typeId)
        val unitActionQueue = (selectedSlotUnit ?: primary).unitActions?.queue ?: primary.unitActions?.queue.orEmpty()
        val energyCarrier = selectedSlotUnit ?: primary
        val energyLocked = session.isEnergyLocked(energyCarrier) || session.isEnergyLocked(primary)
        val energyRechargeRatio = energyCarrier.energy?.takeIf { it.recharging && it.maximum > 0f }
            ?.let { (it.current / it.maximum).coerceIn(0f, 1f) }
            ?: energyCarrier.pointDefense?.takeIf { it.exhausted }?.let { it.energy.coerceIn(0f, 1f) }
            ?: primary.energy?.takeIf { it.recharging && it.maximum > 0f }
                ?.let { (it.current / it.maximum).coerceIn(0f, 1f) }
            ?: primary.pointDefense?.takeIf { it.exhausted }?.let { it.energy.coerceIn(0f, 1f) }

        for (act in orderedUnitActions) {
            val active = activeGroundActionName == act.name
            val coolSec = ceil(act.cooldownRemaining / 1000.0).toInt()
            val actionCost = act.price
            val lack = if (actionCost != null) (actionCost - balance).coerceAtLeast(0L) else 0L
            val queuedCount = when {
                act.queuedCount > 0 -> act.queuedCount
                unitActionQueue.isNotEmpty() && unitActionQueue.any { it.name == act.name } -> unitActionQueue.count { it.name == act.name }
                act.queued -> 1
                else -> 0
            }
            val effStockCur = act.stockpileCount ?: stockCurrent
            val effStockCap = act.stockpileLimit ?: stockCap
            val isStockBuild = act.name == "buildNuke" || act.name == "buildAntiNuke" || (act.stockpileLimit != null && act.price != null)
            val isStockFull = act.stockpileFull ||
                (isStockBuild && effStockCur != null && effStockCap != null && (effStockCur + queuedCount >= effStockCap))
            val isLaunchNuke = act.name == "launchNuke"
            val isToggleAction = act.isInterceptorToggle ||
                act.name in setOf("deploy", "undeploy", "surface", "dive", "isEnabled", "isDisabled", "afterBurn", "cancelBurn")
            val blockedByEnergy = act.chargingBlocked || (energyLocked && act.requiresEnergy && !act.queued)
            val blockedByTransition = isToggleAction && act.queued
            val shortFunds = !isStockFull && !blockedByEnergy && !blockedByTransition && !act.nukesDisabled &&
                !act.available && !act.queued && actionCost != null && lack > 0L

            val installId = act.installTargetTypeId
            val upgradeId = act.upgradeTargetTypeId
            val localizedTitle = when {
                installId != null -> UiStrings.format(
                    "addModuleFormat",
                    "NAME" to session.localizedUnitTitle(installId, language, panel = true),
                    language = language,
                )
                upgradeId != null -> session.localizedUnitTitle(upgradeId, language, panel = true)
                act.attachmentContext != null && act.name == "buildAntiNuke" ->
                    UiStrings.format("ammoCountFormat", "N" to (effStockCur ?: 0), language = language)
                act.isInterceptorToggle -> UiStrings.get(if (act.interceptorOnline == true) "disable" else "enable", language)
                act.isModuleCancel -> UiStrings.get("cancelBtn", language)
                act.isModuleReclaim -> UiStrings.get("reclaimModule", language)
                else -> HudActionProjection.localizeUnitActionTitle(act.name, act.title, language)
            }

            val effectiveAvailable = act.available && !isStockFull && !blockedByEnergy && !blockedByTransition && !act.nukesDisabled
            val launchAmmo = if (isLaunchNuke) {
                session.selectedNuclearLauncher()?.unitActions?.stockpile ?: (effStockCur ?: 0)
            } else (effStockCur ?: 0)
            val note = when {
                act.nukesDisabled -> UiStrings.get("disabled", language)
                isLaunchNuke -> UiStrings.format("avail", "N" to launchAmmo, language = language)
                isStockFull -> UiStrings.get("stockFull", language)
                blockedByEnergy -> UiStrings.get("charging", language)
                shortFunds -> null
                coolSec > 0 -> UiStrings.format("cool", "N" to coolSec, language = language)
                else -> null
            }
            val state = when {
                active -> HudActionKeyState.ACTIVE_MODE
                act.nukesDisabled || isStockFull || blockedByEnergy || blockedByTransition -> HudActionKeyState.DISABLED
                shortFunds -> HudActionKeyState.SHORT_FUNDS
                effectiveAvailable -> HudActionKeyState.READY
                else -> HudActionKeyState.DISABLED
            }
            val formattedCost = actionCost?.let(HudFormatters::formatPrice)
            val priceText = if (state == HudActionKeyState.DISABLED && note != null) null else formattedCost
            val useCmdIcon = act.iconTypeId == null ||
                act.name in setOf("reclaim", "cancel", "isEnabled", "isDisabled", "blink", "blinkQueued", "buildNuke", "buildAntiNuke", "launchNuke")
            val effectiveProgress = act.progress ?: if (blockedByEnergy) energyRechargeRatio else null
            val isQueueableStepper = isStockBuild || (
                !isToggleAction && !act.groundTargeted && !act.isModuleCancel && !act.isModuleReclaim &&
                    act.upgradeTargetTypeId == null && act.installTargetTypeId == null &&
                    (act.name == "addBlink" || act.stockpileLimit != null)
                )
            val effectiveCancelId = if (act.cancellable || isQueueableStepper) "cancel-unit-action:${act.name}" else null
            out += HudActionKeyModel(
                id = "unit-action:${act.name}",
                cancelId = effectiveCancelId,
                title = localizedTitle,
                unitIconTypeId = if (useCmdIcon) null else act.iconTypeId,
                commandIconName = if (useCmdIcon) HudActionProjection.commandIconForAction(act.name) else null,
                priceText = priceText,
                noteText = note,
                hotkeyLabel = null,
                queueBadgeCount = if (isToggleAction) 0 else queuedCount,
                progress = effectiveProgress,
                state = state,
                enabled = effectiveAvailable,
                cancelEnabled = act.cancellable,
                isTargetAction = act.groundTargeted,
                attachmentContext = act.attachmentContext,
                supportsTouchStepper = isQueueableStepper,
            ).withLazyTooltip {
                HudActionTooltipBuilder.buildUnitActionTooltip(
                    session = session,
                    act = act,
                    localizedTitle = localizedTitle,
                    formattedCost = formattedCost,
                    isStockBuild = isStockBuild,
                    isLaunchNuke = isLaunchNuke,
                    effStockCur = effStockCur,
                    effStockCap = effStockCap,
                    queuedCount = queuedCount,
                    shortFunds = shortFunds,
                    lack = lack,
                    blockedByEnergy = blockedByEnergy,
                    isStockFull = isStockFull,
                    language = language,
                )
            }
        }
    }
}
