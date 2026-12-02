package com.rustedwarfare.reforge.client

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

enum class HudActionKeyState {
    /** Ready bone-white keycap (#DBD5C6, ink text) */
    READY,
    /** Currently active target/placement mode (#F2EDE0, 2px rust inset outline) */
    ACTIVE_MODE,
    /** Insufficient funds (#353B3F dark cell, amber ▲ $price) */
    SHORT_FUNDS,
    /** Unavailable for non-fund reason (#353B3F dark cell, dim reason text ≤4 chars) */
    DISABLED,
}

data class HudTooltipRow(
    val label: String,
    val value: String,
    val isWarning: Boolean = false,
)

data class HudActionTooltipModel(
    val title: String,
    val priceText: String?,
    val description: String,
    val rows: List<HudTooltipRow>,
    val footnote: String,
) {
    init {
        constructedCountForTest++
    }

    companion object {
        internal var constructedCountForTest: Long = 0L
            private set

        internal fun resetConstructedCountForTest() {
            constructedCountForTest = 0L
        }
    }
}

data class HudActionKeyModel(
    val id: String,
    val cancelId: String?,
    val title: String,
    val unitIconTypeId: String?,
    val commandIconName: String?,
    val priceText: String?,
    val noteText: String?,
    val hotkeyLabel: String?,
    val queueBadgeCount: Int,
    val progress: Float?,
    val state: HudActionKeyState,
    val enabled: Boolean,
    val cancelEnabled: Boolean,
    val isTargetAction: Boolean,
    val attachmentContext: Pair<String, String>?,
) {
    private var tooltipSupplier: (() -> HudActionTooltipModel)? = null
    private var cachedTooltipModel: HudActionTooltipModel? = null

    constructor(
        id: String,
        cancelId: String?,
        title: String,
        unitIconTypeId: String?,
        commandIconName: String?,
        priceText: String?,
        noteText: String?,
        hotkeyLabel: String?,
        queueBadgeCount: Int,
        progress: Float?,
        state: HudActionKeyState,
        enabled: Boolean,
        cancelEnabled: Boolean,
        isTargetAction: Boolean,
        attachmentContext: Pair<String, String>?,
        tooltip: HudActionTooltipModel,
    ) : this(
        id = id,
        cancelId = cancelId,
        title = title,
        unitIconTypeId = unitIconTypeId,
        commandIconName = commandIconName,
        priceText = priceText,
        noteText = noteText,
        hotkeyLabel = hotkeyLabel,
        queueBadgeCount = queueBadgeCount,
        progress = progress,
        state = state,
        enabled = enabled,
        cancelEnabled = cancelEnabled,
        isTargetAction = isTargetAction,
        attachmentContext = attachmentContext,
    ) {
        cachedTooltipModel = tooltip
    }

    internal fun withLazyTooltip(supplier: () -> HudActionTooltipModel): HudActionKeyModel = apply {
        tooltipSupplier = supplier
        cachedTooltipModel = null
    }

    internal fun resolveTooltipModel(): HudActionTooltipModel =
        cachedTooltipModel
            ?: (tooltipSupplier?.invoke() ?: HudActionTooltipModel(title, priceText, "", emptyList(), ""))
                .also { cachedTooltipModel = it }

    val tooltip: HudActionTooltipModel
        get() = resolveTooltipModel()
}

data class HudCommonCommandModel(
    val id: String,
    val iconName: String,
    val label: String,
    val hotkey: String,
    val active: Boolean,
    val enabled: Boolean,
)

data class HudAttachmentSlotModel(
    val slotNumber: Int,
    val unitId: String,
    val typeId: String,
    val empty: Boolean,
    val selected: Boolean,
    val progress: Float,
    val title: String,
) {
    private var tooltipSupplier: (() -> HudActionTooltipModel)? = null
    private var cachedTooltipModel: HudActionTooltipModel? = null

    constructor(
        slotNumber: Int,
        unitId: String,
        typeId: String,
        empty: Boolean,
        selected: Boolean,
        progress: Float,
        title: String,
        eagerTooltip: HudActionTooltipModel,
    ) : this(
        slotNumber = slotNumber,
        unitId = unitId,
        typeId = typeId,
        empty = empty,
        selected = selected,
        progress = progress,
        title = title,
    ) {
        cachedTooltipModel = eagerTooltip
    }

    internal fun withLazyTooltip(supplier: () -> HudActionTooltipModel): HudAttachmentSlotModel = apply {
        tooltipSupplier = supplier
        cachedTooltipModel = null
    }

    internal fun resolveTooltipModel(): HudActionTooltipModel =
        cachedTooltipModel
            ?: (tooltipSupplier?.invoke() ?: HudActionTooltipModel(title, null, "", emptyList(), ""))
                .also { cachedTooltipModel = it }

    val tooltip: HudActionTooltipModel
        get() = resolveTooltipModel()
}

data class HudActionListSnapshot(
    val showCommonBar: Boolean,
    val commonCommands: List<HudCommonCommandModel>,
    val ownerSubtitle: String?,
    val attachmentSlots: List<HudAttachmentSlotModel> = emptyList(),
    val exclusiveKeys: List<HudActionKeyModel>,
) {
    val isEmpty: Boolean get() = !showCommonBar && attachmentSlots.isEmpty() && exclusiveKeys.isEmpty()

    /** Lazily resolves and caches the [HudActionTooltipModel] ONLY for the currently hovered/previewed item. */
    fun resolveTooltip(activeKeyId: String?, allowSlot: Boolean = true): HudActionTooltipModel? {
        if (activeKeyId == null) return null
        if (allowSlot && activeKeyId.startsWith("select-slot:")) {
            val slotNum = activeKeyId.removePrefix("select-slot:").toIntOrNull() ?: return null
            return attachmentSlots.firstOrNull { it.slotNumber == slotNum }?.resolveTooltipModel()
        }
        return exclusiveKeys.firstOrNull { it.id == activeKeyId }?.resolveTooltipModel()
    }
}

data class HudTargetModeCardModel(
    val title: String,
    val rightValue: String?,
    val description: String,
    val statusText: String,
    val statusIsWarning: Boolean,
    val cancelHint: String,
)

/**
 * Unified single deep module projecting authorized [MatchViewSnapshot] / [ActionMenuView] into the
 * HUD action list, on-demand lazy hover tooltip, and top-center target-mode hint card
 * (`ENG-P023-004`, HUD Spec §7, §8, §8A).
 */
object HudActionProjection {

    fun formatPrice(price: Long): String = HudFormatters.formatPrice(price)

    /** Maps custom/built-in action names to localized UI labels (zero English leak in ZH). */
    fun localizeUnitActionTitle(actionName: String, fallback: String, language: UiLanguage): String = when (actionName) {
        "buildNuke" -> UiStrings.get("buildNuke", language)
        "launchNuke" -> UiStrings.get("launchNuke", language)
        "buildAntiNuke" -> UiStrings.get("buildAntiNuke", language)
        "dive" -> UiStrings.get("dive", language)
        "surface" -> UiStrings.get("surface", language)
        "deploy" -> UiStrings.get("deploy", language)
        "undeploy" -> UiStrings.get("undeploy", language)
        "isEnabled" -> UiStrings.get("disable", language)
        "isDisabled" -> UiStrings.get("enable", language)
        "afterBurn" -> UiStrings.get("afterburn", language)
        "cancelBurn" -> UiStrings.get("cancelBurn", language)
        "launchScoutBot" -> UiStrings.get("launchScoutBot", language)
        "addBlink" -> UiStrings.get("addBlink", language)
        "blink" -> UiStrings.get("blink", language)
        "blinkQueued" -> UiStrings.get("blinkQueued", language)
        "selectSlotBuild" -> UiStrings.get("selectSlotBuild", language)
        "cancel" -> UiStrings.get("cancelBtn", language)
        "reclaim" -> UiStrings.get("reclaimModule", language)
        else -> UiStrings.getOrNull("action.$actionName", language) ?: fallback
    }

    private fun formatSeconds(seconds: Double, language: UiLanguage): String {
        val formatted = String.format(Locale.ROOT, "%.1f", seconds)
        return UiStrings.format("secUnit", "S" to formatted, language = language)
    }

    private fun formatOffsetNum(value: Float?): String {
        if (value == null) return "0"
        val iv = value.roundToInt()
        return if (kotlin.math.abs(value - iv) < 0.005f) iv.toString() else String.format(Locale.ROOT, "%.1f", value)
    }

    private fun formatStatCap(value: Float): String =
        if (value <= 2.0f) (value * 100f).roundToInt().toString() else value.roundToInt().toString()

    fun commandIconForAction(actionName: String): String = when (actionName) {
        "setRally" -> "rw-rally"
        "clearRally" -> "rw-rally-clear"
        "reclaim" -> "rw-reclaim"
        "repair" -> "rw-repair"
        "afterBurn", "cancelBurn" -> "rw-afterburn"
        "deploy" -> "rw-deploy"
        "undeploy" -> "rw-undeploy"
        "blink", "blinkQueued", "addBlink" -> "rw-blink"
        "buildNuke" -> "rw-nuke-build"
        "launchNuke" -> "rw-nuke"
        "buildAntiNuke" -> "rw-anti-nuke"
        "launchScoutBot" -> "rw-scout"
        "surface" -> "rw-surface"
        "dive" -> "rw-dive"
        "isEnabled" -> "rw-disable"
        "isDisabled" -> "rw-enable"
        "cancel" -> "rw-cancel"
        "selectSlotBuild" -> "rw-add-module"
        "upgradeT2", "upgradeFlak" -> "rw-upgrade"
        else -> when {
            actionName.startsWith("upgrade") -> "rw-upgrade"
            actionName.startsWith("build") -> "rw-build"
            actionName.startsWith("selectSlot") -> "rw-slot"
            else -> "rw-info"
        }
    }

    private val EMPTY_SNAPSHOT = HudActionListSnapshot(
        showCommonBar = false,
        commonCommands = emptyList(),
        ownerSubtitle = null,
        attachmentSlots = emptyList(),
        exclusiveKeys = emptyList(),
    )

    fun projectActionList(
        session: MatchViewSnapshot,
        activeConstructionTypeId: String? = null,
        reclaimMode: Boolean = false,
        repairMode: Boolean = false,
        patrolMode: Boolean = false,
        activeGroundActionName: String? = null,
        touchControls: Boolean = false,
        language: UiLanguage = UiStrings.currentLanguage,
        attackMoveMode: Boolean = false,
        guardMode: Boolean = false,
    ): HudActionListSnapshot {
        val selectedIds = session.selectedIds
        val primaryId = session.selectedId
        if (selectedIds.isEmpty() && primaryId == null) return EMPTY_SNAPSHOT

        val obs = session.observation
        val unitsById = session.unitsById
        val selectedUnits = ArrayList<com.rustedwarfare.reforge.core.sim.UnitObservation>(selectedIds.size)
        for (id in selectedIds) {
            val u = unitsById[id]
            if (u != null && u.alive) selectedUnits.add(u)
        }
        val primary = (primaryId?.let { unitsById[it]?.takeIf { u -> u.alive } }) ?: selectedUnits.firstOrNull()
        if (primary == null || primary.ownerPlayerId != obs.playerId) {
            return EMPTY_SNAPSHOT
        }

        val menu = session.actionMenu
        val balance = menu.balance ?: menu.credits?.toLong() ?: obs.balance ?: obs.credits?.toLong() ?: 0L
        val canMoveAny = session.canPatrol
        val canAttackMoveAny = session.canAttackMove
        val commonCommands = if (canMoveAny) {
            buildList {
                add(
                    HudCommonCommandModel(
                        id = "stop",
                        iconName = "rw-stop",
                        label = UiStrings.get("stop", language),
                        hotkey = if (touchControls) "" else "S",
                        active = false,
                        enabled = true,
                    ),
                )
                if (canAttackMoveAny) {
                    add(
                        HudCommonCommandModel(
                            id = "choose-attack-move",
                            iconName = "rw-attack-move",
                            label = UiStrings.get("attackMove", language),
                            hotkey = if (touchControls) "" else "A",
                            active = attackMoveMode,
                            enabled = true,
                        ),
                    )
                }
                add(
                    HudCommonCommandModel(
                        id = "choose-patrol",
                        iconName = "rw-patrol",
                        label = UiStrings.get("patrol", language),
                        hotkey = if (touchControls) "" else "P",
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
                            hotkey = if (touchControls) "" else "G",
                            active = guardMode,
                            enabled = true,
                        ),
                    )
                }
            }
        } else {
            emptyList()
        }
        val showCommon = commonCommands.isNotEmpty()

        var hasDistinctTypes = false
        val firstType = primary.typeId
        for (i in 0 until selectedUnits.size) {
            if (selectedUnits[i].typeId != firstType) {
                hasDistinctTypes = true
                break
            }
        }
        val primaryName = session.localizedUnitTitle(primary.typeId, language, panel = true)

        val attachmentOverview = primary.attachmentOverview
        val attachmentSlots = attachmentOverview?.slots?.map { slot ->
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

        val keys = ArrayList<HudActionKeyModel>(16)

        // 0. Under-construction own building: hide production/upgrade keys until complete; show Cancel build -> Reclaim (Spec §7.2 Q1)
        if (primary.constructionProgress < 1f && session.isBuilding(primary.typeId)) {
            val primaryTypeId = primary.typeId
            val cancelTitle = UiStrings.get("cancelBuild", language)
            keys += HudActionKeyModel(
                id = "cancel-construction",
                cancelId = null,
                title = cancelTitle,
                unitIconTypeId = null,
                commandIconName = "rw-cancel",
                priceText = null,
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = false,
                isTargetAction = false,
                attachmentContext = null,
            ).withLazyTooltip {
                val refundPrice = session.siteConstructionPrice(primaryTypeId)
                val refundRows = if (refundPrice != null && refundPrice > 0L) {
                    listOf(HudTooltipRow(UiStrings.get("refund", language), formatPrice(refundPrice)))
                } else emptyList()
                HudActionTooltipModel(
                    title = cancelTitle,
                    priceText = null,
                    description = UiStrings.get("cancelBuildDesc", language),
                    rows = refundRows,
                    footnote = UiStrings.get("leftUse", language),
                )
            }
            val canReclaimSite = session.hasMaintainerInSelection()
            val reclaimState = when {
                reclaimMode -> HudActionKeyState.ACTIVE_MODE
                canReclaimSite -> HudActionKeyState.READY
                else -> HudActionKeyState.DISABLED
            }
            val reclaimTitle = UiStrings.get("reclaim", language)
            keys += HudActionKeyModel(
                id = "choose-reclaim",
                cancelId = null,
                title = reclaimTitle,
                unitIconTypeId = null,
                commandIconName = "rw-reclaim",
                priceText = null,
                noteText = if (canReclaimSite) null else UiStrings.get("reclaimNeedWorker", language),
                hotkeyLabel = null,
                queueBadgeCount = 0,
                progress = null,
                state = reclaimState,
                enabled = canReclaimSite,
                cancelEnabled = false,
                isTargetAction = true,
                attachmentContext = null,
            ).withLazyTooltip {
                HudActionTooltipModel(
                    title = reclaimTitle,
                    priceText = null,
                    description = UiStrings.get("reclaimSiteDesc", language),
                    rows = emptyList(),
                    footnote = UiStrings.get(if (canReclaimSite) "leftTarget" else "reclaimNeedWorkerFull", language),
                )
            }
            val ownerSubtitle = if (hasDistinctTypes) {
                UiStrings.format("owner", "NAME" to primaryName, language = language)
            } else null
            return HudActionListSnapshot(
                showCommonBar = showCommon,
                commonCommands = commonCommands,
                ownerSubtitle = ownerSubtitle,
                attachmentSlots = emptyList(),
                exclusiveKeys = keys,
            )
        }

        // 1. Target-type exclusive actions placed FIRST per Spec §7.1–7.2 (Rally, Reclaim, Repair)
        val rallyAction = menu.unitActions.firstOrNull { it.name == "setRally" }
        if (rallyAction != null) {
            val active = activeGroundActionName == "setRally"
            val rallyTitle = UiStrings.get("rally", language)
            keys += HudActionKeyModel(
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

        val slotPageActive = attachmentOverview?.selectedSlot != null
        if (menu.canMaintain && !slotPageActive) {
            val reclaimTitle = UiStrings.get("reclaim", language)
            val canRepairFlag = menu.canRepair
            keys += HudActionKeyModel(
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
            keys += HudActionKeyModel(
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

        // 2. Production actions (structured fields + localized title/description + generic shield/energy rows, lazy Tooltip)
        for (prod in menu.production) {
            val lack = (prod.price - balance).coerceAtLeast(0L)
            val shortFunds = !prod.affordable && lack > 0L
            val state = when {
                shortFunds -> HudActionKeyState.SHORT_FUNDS
                prod.affordable -> HudActionKeyState.READY
                else -> HudActionKeyState.DISABLED
            }
            val keyTitle = session.localizedUnitTitle(prod.typeId, language, panel = true)
            val formattedPrice = formatPrice(prod.price)
            keys += HudActionKeyModel(
                id = "produce:${prod.typeId}",
                cancelId = "cancel-production:${prod.typeId}",
                title = keyTitle,
                unitIconTypeId = prod.typeId,
                commandIconName = null,
                priceText = formattedPrice,
                noteText = null,
                hotkeyLabel = null,
                queueBadgeCount = prod.count,
                progress = prod.progress,
                state = state,
                enabled = prod.affordable,
                cancelEnabled = prod.count > 0,
                isTargetAction = false,
                attachmentContext = null,
            ).withLazyTooltip {
                val fullTitle = session.localizedUnitTitle(prod.typeId, language, panel = false)
                val desc = session.localizedUnitDescription(prod.typeId, language)
                val durSec = prod.durationSeconds ?: (1.0 / prod.rate / 60.0)
                val rows = buildList {
                    add(HudTooltipRow(UiStrings.get("cost", language), formattedPrice))
                    add(HudTooltipRow(UiStrings.get("time", language), formatSeconds(durSec, language)))
                    prod.maximumHealth?.let { hp ->
                        add(HudTooltipRow(UiStrings.get("hp", language), hp.roundToInt().toString()))
                    }
                    prod.shieldMax?.let { sh ->
                        add(HudTooltipRow(UiStrings.get(if (prod.shieldDirectional) "directionalShield" else "shield", language), formatStatCap(sh)))
                    }
                    prod.energyMax?.let { en ->
                        add(HudTooltipRow(UiStrings.get("energy", language), formatStatCap(en)))
                    }
                    prod.dps?.let { dps ->
                        add(HudTooltipRow(UiStrings.get("dps", language), dps.roundToInt().toString()))
                    }
                    if (prod.moveSpeed > 0.0) {
                        add(HudTooltipRow(UiStrings.get("speed", language), String.format(Locale.ROOT, "%.2f", prod.moveSpeed)))
                    }
                    prod.attackRange?.let { rng ->
                        add(HudTooltipRow(UiStrings.get("range", language), rng.roundToInt().toString()))
                    }
                    add(HudTooltipRow(UiStrings.get("queued", language), prod.count.toString()))
                    if (shortFunds) {
                        add(HudTooltipRow(UiStrings.get("noFunds", language), UiStrings.format("short", "N" to lack, language = language), isWarning = true))
                    }
                }
                HudActionTooltipModel(
                    title = fullTitle,
                    priceText = formattedPrice,
                    description = desc,
                    rows = rows,
                    footnote = UiStrings.get("leftQueue", language),
                )
            }
        }

        // 3. Construction actions (structured fields + localized title/description + generic shield/energy/income rows, lazy Tooltip)
        for (build in menu.construction) {
            val active = activeConstructionTypeId == build.typeId
            val lack = (build.price - balance).coerceAtLeast(0L)
            val shortFunds = lack > 0L && !active
            val state = when {
                active -> HudActionKeyState.ACTIVE_MODE
                shortFunds -> HudActionKeyState.SHORT_FUNDS
                else -> HudActionKeyState.READY
            }
            val hotkey = if (touchControls) null else when (build.typeId) {
                "c_turret_t1" -> "X"
                "laserDefence" -> "J"
                else -> null
            }
            val keyTitle = session.localizedUnitTitle(build.typeId, language, panel = true)
            val formattedPrice = formatPrice(build.price)
            keys += HudActionKeyModel(
                id = "choose-construction:${build.typeId}",
                cancelId = null,
                title = keyTitle,
                unitIconTypeId = build.typeId,
                commandIconName = null,
                priceText = formattedPrice,
                noteText = null,
                hotkeyLabel = hotkey,
                queueBadgeCount = 0,
                progress = null,
                state = state,
                enabled = !shortFunds,
                cancelEnabled = false,
                isTargetAction = true,
                attachmentContext = null,
            ).withLazyTooltip {
                val fullTitle = session.localizedUnitTitle(build.typeId, language, panel = false)
                val desc = session.localizedUnitDescription(build.typeId, language)
                val durSec = build.durationSeconds ?: (1.0 / build.rate / 60.0)
                val rows = buildList {
                    add(HudTooltipRow(UiStrings.get("cost", language), formattedPrice))
                    add(HudTooltipRow(UiStrings.get("time", language), formatSeconds(durSec, language)))
                    add(HudTooltipRow(UiStrings.get("hp", language), build.maximumHealth.roundToInt().toString()))
                    build.shieldMax?.let { sh ->
                        add(HudTooltipRow(UiStrings.get(if (build.shieldDirectional) "directionalShield" else "shield", language), formatStatCap(sh)))
                    }
                    build.energyMax?.let { en ->
                        add(HudTooltipRow(UiStrings.get("energy", language), formatStatCap(en)))
                    }
                    build.dps?.let { dps ->
                        add(HudTooltipRow(UiStrings.get("dps", language), dps.roundToInt().toString()))
                    }
                    build.attackRange?.let { rng ->
                        add(HudTooltipRow(UiStrings.get("range", language), rng.roundToInt().toString()))
                    }
                    build.nominalIncome?.takeIf { it > 0.01f }?.let { inc ->
                        add(HudTooltipRow(UiStrings.get("income", language), UiStrings.format("incomePlusFormat", "N" to inc.roundToInt(), language = language)))
                    }
                    if (shortFunds) {
                        add(HudTooltipRow(UiStrings.get("noFunds", language), UiStrings.format("short", "N" to lack, language = language), isWarning = true))
                    }
                }
                HudActionTooltipModel(
                    title = fullTitle,
                    priceText = formattedPrice,
                    description = desc,
                    rows = rows,
                    footnote = UiStrings.get("leftTarget", language),
                )
            }
        }

        // 4. Upgrades (structured fields + localized title/description, lazy Tooltip)
        val hasActiveUpgradeQueue = menu.upgradeQueue?.items?.isNotEmpty() == true
        val hasMultiBranchUpgrade = menu.upgrades.size > 1
        for (upg in menu.upgrades) {
            val lack = (upg.price - balance).coerceAtLeast(0L)
            val queued = upg.progress != null
            val branchLocked = hasMultiBranchUpgrade && !queued && hasActiveUpgradeQueue
            val shortFunds = !branchLocked && !upg.affordable && !queued && lack > 0L
            val state = when {
                branchLocked -> HudActionKeyState.DISABLED
                queued -> HudActionKeyState.READY
                shortFunds -> HudActionKeyState.SHORT_FUNDS
                upg.affordable -> HudActionKeyState.READY
                else -> HudActionKeyState.DISABLED
            }
            val hotkey = if (!touchControls && upg.kind == UpgradePresentationKind.ECONOMIC) "U" else null
            val targetPanelName = session.localizedUnitTitle(upg.targetTypeId, language, panel = true)
            val localizedKeyTitle = when (upg.kind) {
                UpgradePresentationKind.ECONOMIC -> UiStrings.format("upgradeTierFormat", "N" to upg.targetTypeId.last(), language = language)
                UpgradePresentationKind.ECONOMIC_BRANCH -> targetPanelName
                else -> targetPanelName
            }
            val formattedPrice = formatPrice(upg.price)
            val useTargetUnitIcon = upg.kind == UpgradePresentationKind.DEFENSE
            keys += HudActionKeyModel(
                id = "upgrade:${upg.actionKey}",
                cancelId = "cancel-upgrade:${upg.actionKey}",
                title = localizedKeyTitle,
                unitIconTypeId = if (useTargetUnitIcon) upg.targetTypeId else null,
                commandIconName = if (useTargetUnitIcon) null else "rw-upgrade",
                priceText = if (branchLocked) null else formattedPrice,
                noteText = if (branchLocked) UiStrings.get("branchTaken", language) else null,
                hotkeyLabel = hotkey,
                queueBadgeCount = 0,
                progress = upg.progress,
                state = state,
                enabled = !branchLocked && upg.affordable && !queued,
                cancelEnabled = queued,
                isTargetAction = false,
                attachmentContext = null,
            ).withLazyTooltip {
                val targetFullName = session.localizedUnitTitle(upg.targetTypeId, language, panel = false)
                val localizedTipTitle = when (upg.kind) {
                    UpgradePresentationKind.ECONOMIC -> localizedKeyTitle
                    else -> UiStrings.format("upgradeToFormat", "NAME" to targetFullName, language = language)
                }
                val upgDesc = session.localizedUnitDescription(upg.targetTypeId, language)
                val durSec = upg.durationSeconds ?: (1.0 / upg.profile.rate / 60.0)
                val rows = buildList {
                    add(HudTooltipRow(UiStrings.get("cost", language), formattedPrice))
                    add(HudTooltipRow(UiStrings.get("time", language), formatSeconds(durSec, language)))
                    if (upg.completionCredits > 0L) {
                        add(HudTooltipRow(UiStrings.get("refund", language), UiStrings.format("refundBonusFormat", "N" to upg.completionCredits, language = language)))
                    } else if (upg.incomeBefore != null && upg.incomeAfter != null) {
                        add(
                            HudTooltipRow(
                                UiStrings.get("income", language),
                                UiStrings.format(
                                    "incomeArrowFormat",
                                    "A" to upg.incomeBefore.roundToInt(),
                                    "B" to upg.incomeAfter.roundToInt(),
                                    language = language,
                                ),
                            ),
                        )
                    }
                    upg.shieldMax?.let { sh ->
                        add(HudTooltipRow(UiStrings.get(if (upg.shieldDirectional) "directionalShield" else "shield", language), formatStatCap(sh)))
                    }
                    upg.energyMax?.let { en ->
                        add(HudTooltipRow(UiStrings.get("energy", language), formatStatCap(en)))
                    }
                    upg.dps?.let { dps ->
                        add(HudTooltipRow(UiStrings.get("dps", language), dps.roundToInt().toString()))
                    }
                    upg.attackRange?.let { rng ->
                        add(HudTooltipRow(UiStrings.get("range", language), rng.roundToInt().toString()))
                    }
                    if (shortFunds) {
                        add(HudTooltipRow(UiStrings.get("noFunds", language), UiStrings.format("short", "N" to lack, language = language), isWarning = true))
                    }
                }
                HudActionTooltipModel(
                    title = localizedTipTitle,
                    priceText = formattedPrice,
                    description = upgDesc,
                    rows = rows,
                    footnote = if (branchLocked) UiStrings.get("branchFull", language) else UiStrings.get("leftQueue", language),
                )
            }
        }

        // 5. Depth / Flight / Transport toggles (structured localized copy, lazy Tooltip)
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
            keys += HudActionKeyModel(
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
            keys += HudActionKeyModel(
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
                keys += HudActionKeyModel(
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
                keys += HudActionKeyModel(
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
                keys += HudActionKeyModel(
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

        // 6. Remaining custom unit actions (100% structured fields, lazy Tooltip)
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
                else -> localizeUnitActionTitle(act.name, act.title, language)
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
            val formattedCost = actionCost?.let(::formatPrice)
            val priceText = if (state == HudActionKeyState.DISABLED && note != null) null else formattedCost
            val useCmdIcon = act.iconTypeId == null || act.name in setOf("reclaim", "cancel", "isEnabled", "isDisabled", "blink", "blinkQueued", "buildNuke", "buildAntiNuke", "launchNuke")
            val effectiveProgress = act.progress ?: if (blockedByEnergy) energyRechargeRatio else null
            keys += HudActionKeyModel(
                id = "unit-action:${act.name}",
                cancelId = if (act.cancellable) "cancel-unit-action:${act.name}" else null,
                title = localizedTitle,
                unitIconTypeId = if (useCmdIcon) null else act.iconTypeId,
                commandIconName = if (useCmdIcon) commandIconForAction(act.name) else null,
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
            ).withLazyTooltip {
                val localizedTipTitle = when {
                    upgradeId != null -> UiStrings.format(
                        "upgradeToFormat",
                        "NAME" to session.localizedUnitTitle(upgradeId, language, panel = false),
                        language = language,
                    )
                    else -> localizedTitle
                }
                val structuredDesc = when {
                    act.nukesDisabled -> UiStrings.get("nukesDisabled", language)
                    act.lockedMustUndeploy -> UiStrings.get("blinkLockedDesc", language)
                    installId != null -> UiStrings.format(
                        "installModuleDesc",
                        "N" to (act.slotNumber ?: 1),
                        "NAME" to session.localizedUnitTitle(installId, language, panel = false),
                        language = language,
                    )
                    upgradeId != null -> UiStrings.format(
                        "upgradeModuleDesc",
                        "N" to (act.slotNumber ?: 1),
                        "NAME" to session.localizedUnitTitle(upgradeId, language, panel = false),
                        language = language,
                    )
                    act.isModuleCancel -> UiStrings.format("cancelModuleDesc", "N" to (act.slotNumber ?: 1), language = language)
                    act.isModuleReclaim -> UiStrings.format("reclaimModuleDesc", "N" to (act.slotNumber ?: 1), language = language)
                    act.isInterceptorToggle -> UiStrings.get(
                        if (act.interceptorOnline == true) "antiNukeModuleOnlineDesc" else "antiNukeModuleOfflineDesc",
                        language,
                    )
                    act.offsetSlot != null -> UiStrings.format(
                        "offsetSlotDesc",
                        "N" to act.offsetSlot,
                        "X" to formatOffsetNum(act.offsetX),
                        "Y" to formatOffsetNum(act.offsetY),
                        language = language,
                    )
                    act.name == "selectSlotBuild" -> UiStrings.get("returnChassisDesc", language)
                    act.name == "blinkQueued" -> UiStrings.get("blinkChargingDesc", language)
                    act.name == "blink" -> UiStrings.get("blinkSlotDesc", language)
                    act.name == "addBlink" -> UiStrings.get("unlockBlinkDesc", language)
                    act.name == "launchScoutBot" -> UiStrings.get("scoutBotDesc", language)
                    act.isNavalAmmo -> UiStrings.get("navalAmmoDesc", language)
                    act.name == "buildNuke" -> UiStrings.get("buildNukeDesc", language)
                    act.name == "buildAntiNuke" -> UiStrings.get("buildAntiNukeDesc", language)
                    act.name == "launchNuke" -> UiStrings.get("launchNukeDesc", language)
                    act.name == "deploy" -> UiStrings.get("deployDesc", language)
                    act.name == "undeploy" -> UiStrings.get("undeployDesc", language)
                    act.name == "surface" -> UiStrings.get("surfaceDesc", language)
                    act.name == "dive" -> UiStrings.get("diveDesc", language)
                    act.name == "afterBurn" -> UiStrings.get("afterburnDesc", language)
                    act.name == "cancelBurn" -> UiStrings.get("cancelBurnDesc", language)
                    act.stockpileLimit != null && act.price != null -> UiStrings.get("navalAmmoDesc", language)
                    act.targetTypeId != null -> session.localizedUnitDescription(act.targetTypeId, language)
                    else -> UiStrings.get(if (act.cannotMoveWhileConverting) "convertLockedDesc" else "convertMobileDesc", language)
                }
                val rows = buildList {
                    if (formattedCost != null) add(HudTooltipRow(UiStrings.get("cost", language), formattedCost))
                    act.refundCredits?.let { ref ->
                        add(HudTooltipRow(UiStrings.get("refund", language), formatPrice(ref)))
                    }
                    act.durationSeconds?.let { dur ->
                        add(HudTooltipRow(UiStrings.get("time", language), formatSeconds(dur, language)))
                    }
                    if (act.minRange != null && act.range != null) {
                        add(HudTooltipRow(UiStrings.get("range", language), "${act.minRange.roundToInt()} - ${act.range.roundToInt()}"))
                    } else if (act.range != null) {
                        add(HudTooltipRow(UiStrings.get("range", language), act.range.roundToInt().toString()))
                    } else if (act.attackRange != null) {
                        add(HudTooltipRow(UiStrings.get("range", language), act.attackRange.roundToInt().toString()))
                    }
                    act.blastRadius?.let { blast ->
                        add(HudTooltipRow(UiStrings.get("blastRadius", language), blast.roundToInt().toString()))
                    }
                    act.shieldMax?.let { sh ->
                        add(HudTooltipRow(UiStrings.get(if (act.shieldDirectional) "directionalShield" else "shield", language), formatStatCap(sh)))
                    }
                    act.energyMax?.let { en ->
                        add(HudTooltipRow(UiStrings.get("energy", language), formatStatCap(en)))
                    }
                    act.dps?.let { dps ->
                        add(HudTooltipRow(UiStrings.get("dps", language), dps.roundToInt().toString()))
                    }
                    if ((isStockBuild || isLaunchNuke) && effStockCur != null && effStockCap != null) {
                        add(HudTooltipRow(UiStrings.get("stock", language), "$effStockCur / $effStockCap"))
                    }
                    if (isStockBuild && queuedCount > 0) {
                        add(HudTooltipRow(UiStrings.get("queued", language), queuedCount.toString()))
                    }
                    if (shortFunds) add(HudTooltipRow(UiStrings.get("noFunds", language), UiStrings.format("short", "N" to lack, language = language), isWarning = true))
                    if (blockedByEnergy) add(HudTooltipRow(UiStrings.get("energy", language), UiStrings.get("charging", language), isWarning = true))
                    if (isStockFull) add(HudTooltipRow(UiStrings.get("stock", language), UiStrings.get("stockFull", language), isWarning = true))
                    if (act.nukesDisabled) add(HudTooltipRow(UiStrings.get("lobby.noNukes", language), UiStrings.get("nukesDisabled", language), isWarning = true))
                }
                HudActionTooltipModel(
                    title = localizedTipTitle,
                    priceText = formattedCost,
                    description = structuredDesc,
                    rows = rows,
                    footnote = UiStrings.get(if (act.groundTargeted) "leftTarget" else if (act.cancellable) "leftQueue" else "leftUse", language),
                )
            }
        }

        val ownerSubtitle = if (hasDistinctTypes && (keys.isNotEmpty() || attachmentSlots.isNotEmpty())) {
            UiStrings.format("owner", "NAME" to primaryName, language = language)
        } else {
            null
        }

        return HudActionListSnapshot(
            showCommonBar = showCommon,
            commonCommands = commonCommands,
            ownerSubtitle = ownerSubtitle,
            attachmentSlots = attachmentSlots,
            exclusiveKeys = keys,
        )
    }

    /** Projects the battlefield top-center 300-wide target-mode hint card (HUD Spec §8.2). */
    internal fun projectTargetModeCard(
        session: MatchViewSnapshot,
        constructionTypeId: String?,
        constructionPreview: ConstructionPreview?,
        reclaimMode: Boolean,
        repairMode: Boolean,
        patrolMode: Boolean,
        patrolPointCount: Int,
        groundActionName: String?,
        groundActionPreview: GroundActionPreview?,
        sandboxPick: SandboxPick?,
        touchControls: Boolean,
        language: UiLanguage = UiStrings.currentLanguage,
        attackMoveMode: Boolean = false,
        guardMode: Boolean = false,
    ): HudTargetModeCardModel? {
        if (constructionTypeId == null &&
            !reclaimMode &&
            !repairMode &&
            !attackMoveMode &&
            !guardMode &&
            !patrolMode &&
            groundActionName == null &&
            sandboxPick == null
        ) {
            return null
        }
        val cancelHint = UiStrings.get("cancelHint", language)
        val pickActionHint = UiStrings.get(if (touchControls) "pickTargetTouch" else "pickTarget", language)

        if (constructionTypeId != null) {
            val action = session.actionMenu.construction.firstOrNull { it.typeId == constructionTypeId }
            val title = session.localizedUnitTitle(constructionTypeId, language, panel = false)
            val priceText = action?.let { formatPrice(it.price) }
            val desc = session.localizedUnitDescription(constructionTypeId, language)
            val (status, warn) = when (constructionPreview?.state) {
                PlacementState.CLEAR -> UiStrings.get("placeOk", language) to false
                PlacementState.BLOCKED -> "▲ " + UiStrings.get("placeBlocked", language) to true
                PlacementState.UNEXPLORED -> "▲ " + UiStrings.get("unexploredArea", language) to true
                null -> pickActionHint to false
            }
            return HudTargetModeCardModel(
                title = title,
                rightValue = priceText,
                description = desc,
                statusText = status,
                statusIsWarning = warn,
                cancelHint = UiStrings.get("placeKey", language),
            )
        }

        if (reclaimMode) {
            val desc = UiStrings.get(if (session.actionMenu.canRepair) "reclaimUnitDesc" else "reclaimBldgDesc", language)
            return HudTargetModeCardModel(
                title = UiStrings.get("reclaim", language),
                rightValue = null,
                description = desc,
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = cancelHint,
            )
        }

        if (repairMode) {
            return HudTargetModeCardModel(
                title = UiStrings.get("repair", language),
                rightValue = null,
                description = UiStrings.get("repairUnitDesc", language),
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = cancelHint,
            )
        }

        if (attackMoveMode) {
            return HudTargetModeCardModel(
                title = UiStrings.get("attackMove", language),
                rightValue = null,
                description = UiStrings.get("attackMoveDesc", language),
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = cancelHint,
            )
        }

        if (guardMode) {
            return HudTargetModeCardModel(
                title = UiStrings.get("guard", language),
                rightValue = null,
                description = UiStrings.get("guardDesc", language),
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = cancelHint,
            )
        }

        if (patrolMode) {
            val countText = if (patrolPointCount > 0) {
                UiStrings.format("patrolPts", "N" to patrolPointCount, language = language)
            } else {
                null
            }
            return HudTargetModeCardModel(
                title = UiStrings.get("patrol", language),
                rightValue = countText,
                description = UiStrings.get("patrolDesc", language),
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = cancelHint,
            )
        }

        if (groundActionName == "transport-unload-target") {
            val tr = session.actionMenu.transportAction
            val title = UiStrings.get("unload", language)
            val rightVal = tr?.let { "${it.occupiedSlots}/${it.capacity}" }
            return HudTargetModeCardModel(
                title = title,
                rightValue = rightVal,
                description = UiStrings.get("unloadTargetDesc", language),
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = cancelHint,
            )
        }

        if (groundActionName != null) {
            val action = session.actionMenu.unitActions.firstOrNull { it.name == groundActionName }
            val title = when (groundActionName) {
                "setRally" -> UiStrings.get("rally", language)
                "launchNuke" -> UiStrings.get("launchNuke", language)
                else -> localizeUnitActionTitle(groundActionName, action?.title ?: groundActionName, language)
            }
            val rightVal = if (groundActionName == "launchNuke") {
                val ammo = session.selectedNuclearLauncher()?.unitActions?.stockpile ?: 0
                UiStrings.format("nukeLeft", "N" to ammo, language = language)
            } else {
                null
            }
            val (status, warn) = when {
                groundActionPreview != null && !groundActionPreview.valid -> {
                    val reason = groundActionPreview.rejection?.let { UiStrings.rejectionReason(it, language) }
                        ?: UiStrings.get("blocked", language)
                    "▲ $reason" to true
                }
                else -> pickActionHint to false
            }
            val desc = when (groundActionName) {
                "launchNuke" -> UiStrings.get("launchNukeDesc", language)
                "setRally" -> UiStrings.get(if (action?.hasExistingRally == true) "rallyDescSet" else "rallyDescChoose", language)
                "blink" -> UiStrings.get("blinkSlotDesc", language)
                "launchScoutBot" -> UiStrings.get("scoutBotDesc", language)
                else -> action?.targetTypeId?.let { session.localizedUnitDescription(it, language) } ?: title
            }
            return HudTargetModeCardModel(
                title = title,
                rightValue = rightVal,
                description = desc,
                statusText = status,
                statusIsWarning = warn,
                cancelHint = cancelHint,
            )
        }

        if (sandboxPick != null) {
            val (title, desc) = when (sandboxPick) {
                is SandboxPick.Spawn -> {
                    val unitName = session.localizedUnitTitle(sandboxPick.setup.typeId, language, panel = false)
                    UiStrings.get("pick.spawn", language) to "$unitName (${sandboxPick.setup.ownerPlayerId})"
                }
                SandboxPick.Destroy -> UiStrings.get("pick.destroy", language) to UiStrings.get("pickDestroyDesc", language)
                is SandboxPick.Health -> UiStrings.get("pick.health", language) to "${if (sandboxPick.amount >= 0) "+" else ""}${sandboxPick.amount}"
            }
            return HudTargetModeCardModel(
                title = title,
                rightValue = null,
                description = desc,
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = cancelHint,
            )
        }

        return null
    }
}
