package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.sim.UnitObservation

enum class HudActionKeyState {
    /** Ready bone-white keycap (#DBD5C6, ink text) */
    READY,
    /** Currently active target/placement mode (#F2EDE0, 2px rust inset outline) */
    ACTIVE_MODE,
    /** Insufficient funds (#353B3F dark cell, amber ▲ $price) */
    SHORT_FUNDS,
    /** Unavailable for non-fund reason (#353B3F dark cell, dim reason text <=4 chars) */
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
 * Facade coordinating domain projectors ([ProductionBuildActionProjector], [UnitSpecialActionProjector],
 * [TargetModeCardProjector], [HudActionTooltipBuilder]) into the HUD action list and target-mode card
 * (`ENG-P024-006`, HUD Spec §7, §8, §8A).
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
        val selectedUnits = ArrayList<UnitObservation>(selectedIds.size)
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
        val commonCommands = UnitSpecialActionProjector.projectCommonCommands(
            session = session,
            touchControls = touchControls,
            language = language,
            attackMoveMode = attackMoveMode,
            patrolMode = patrolMode,
            guardMode = guardMode,
        )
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
        val keys = ArrayList<HudActionKeyModel>(16)

        if (primary.constructionProgress < 1f && session.isBuilding(primary.typeId)) {
            ProductionBuildActionProjector.projectUnderConstructionSiteKeys(session, primary.typeId, reclaimMode, language, keys)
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

        val attachmentOverview = primary.attachmentOverview
        val attachmentSlots = UnitSpecialActionProjector.projectAttachmentSlots(session, attachmentOverview, language)
        val slotPageActive = attachmentOverview?.selectedSlot != null

        UnitSpecialActionProjector.appendPrimaryTargetUtilityKeys(
            menu, slotPageActive, activeGroundActionName, reclaimMode, repairMode, language, keys,
        )
        ProductionBuildActionProjector.appendProductionKeys(session, menu, balance, language, keys)
        ProductionBuildActionProjector.appendConstructionKeys(session, menu, balance, activeConstructionTypeId, touchControls, language, keys)
        ProductionBuildActionProjector.appendUpgradeKeys(session, menu, balance, touchControls, language, keys)
        UnitSpecialActionProjector.appendMobilityAndTransportKeys(session, primary, menu, activeGroundActionName, language, keys)
        UnitSpecialActionProjector.appendCustomUnitActionKeys(
            session, primary, menu, unitsById, attachmentOverview, attachmentSlots, balance, activeGroundActionName, language, keys,
        )

        val ownerSubtitle = if (hasDistinctTypes && (keys.isNotEmpty() || attachmentSlots.isNotEmpty())) {
            UiStrings.format("owner", "NAME" to primaryName, language = language)
        } else null

        return HudActionListSnapshot(
            showCommonBar = showCommon,
            commonCommands = commonCommands,
            ownerSubtitle = ownerSubtitle,
            attachmentSlots = attachmentSlots,
            exclusiveKeys = keys,
        )
    }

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
    ): HudTargetModeCardModel? = TargetModeCardProjector.project(
        session = session,
        constructionTypeId = constructionTypeId,
        constructionPreview = constructionPreview,
        reclaimMode = reclaimMode,
        repairMode = repairMode,
        patrolMode = patrolMode,
        patrolPointCount = patrolPointCount,
        groundActionName = groundActionName,
        groundActionPreview = groundActionPreview,
        sandboxPick = sandboxPick,
        touchControls = touchControls,
        language = language,
        attackMoveMode = attackMoveMode,
        guardMode = guardMode,
    )
}
