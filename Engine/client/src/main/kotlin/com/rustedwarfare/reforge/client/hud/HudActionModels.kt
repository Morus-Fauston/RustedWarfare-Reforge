package com.rustedwarfare.reforge.client.hud
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

internal enum class HudActionKeyState {
    /** Ready bone-white keycap (#DBD5C6, ink text) */
    READY,
    /** Currently active target/placement mode (#F2EDE0, 2px rust inset outline) */
    ACTIVE_MODE,
    /** Insufficient funds (#353B3F dark cell, amber ▲ $price) */
    SHORT_FUNDS,
    /** Unavailable for non-fund reason (#353B3F dark cell, dim reason text <=4 chars) */
    DISABLED,
}

internal data class HudTooltipRow(
    val label: String,
    val value: String,
    val isWarning: Boolean = false,
)

internal data class HudActionTooltipModel(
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

internal data class HudActionKeyModel(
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
    val supportsTouchStepper: Boolean = false,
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

internal data class HudCommonCommandModel(
    val id: String,
    val iconName: String,
    val label: String,
    val hotkey: String,
    val active: Boolean,
    val enabled: Boolean,
)

internal data class HudAttachmentSlotModel(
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

internal data class HudActionListSnapshot(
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

internal data class HudTargetModeCardModel(
    val title: String,
    val rightValue: String?,
    val description: String,
    val statusText: String,
    val statusIsWarning: Boolean,
    val cancelHint: String,
    val blueprintTierActionLabel: String? = null,
    val blueprintForceBaseTier: Boolean = false,
    val showRebuildViewportAction: Boolean = false,
    val rebuildViewportLabel: String? = null,
    val rebuildViewportEnabled: Boolean = false,
) {
    val hasInteractiveTouchRow: Boolean
        get() = blueprintTierActionLabel != null || showRebuildViewportAction
}

/**
 * Facade coordinating domain projectors ([ProductionBuildActionProjector], [UnitSpecialActionProjector],
 * [TargetModeCardProjector], [HudActionTooltipBuilder]) into the HUD action list and target-mode card
 * (`ENG-P024-006`, HUD Spec §7, §8, §8A).
 */
internal object HudActionProjection {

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
        formationMoveMode: Boolean = false,
        formationDeployMode: Boolean = false,
        rallyWaitMode: Boolean = false,
        globalBuildPanelOpen: Boolean = false,
        blueprintCopyMode: Boolean = false,
        blueprintRebuildMode: Boolean = false,
        blueprintCancelAreaMode: Boolean = false,
        keyBindings: KeyBindings = KeyBindings.DEFAULT,
    ): HudActionListSnapshot {
        fun badgeOrNull(action: KeyBindAction): String? {
            if (touchControls) return null
            val chord = keyBindings.chordOf(action)
            return if (chord.isUnbound) null else chord.shortBadgeLabel(language)
        }
        val obs = session.observation
        val balance = session.actionMenu.balance ?: session.actionMenu.credits?.toLong() ?: obs.balance ?: obs.credits?.toLong() ?: 0L

        // 1. Explicit global build panel (`B`, ENG-P024-008 / UI-P006-004): dynamic union of alive builders + MDT tools
        if (globalBuildPanelOpen) {
            val catalog = session.globalConstructionActions
            if (catalog.isEmpty()) return EMPTY_SNAPSHOT
            val keys = ArrayList<HudActionKeyModel>(catalog.size + 3)
            val touchTools = if (touchControls) {
                listOf(
                    HudCommonCommandModel(
                        id = "blueprint-copy-area",
                        iconName = "rw-build",
                        label = UiStrings.get("bp.copyAreaBtn", language),
                        hotkey = "",
                        active = blueprintCopyMode,
                        enabled = true,
                    ),
                    HudCommonCommandModel(
                        id = "blueprint-rebuild",
                        iconName = "rw-repair",
                        label = UiStrings.get("bp.rebuildBtn", language),
                        hotkey = "",
                        active = blueprintRebuildMode,
                        enabled = true,
                    ),
                    HudCommonCommandModel(
                        id = "blueprint-cancel-area",
                        iconName = "rw-cancel",
                        label = UiStrings.get("bp.cancelAreaBtn", language),
                        hotkey = "",
                        active = blueprintCancelAreaMode,
                        enabled = true,
                    ),
                )
            } else {
                val rebuildTitle = UiStrings.get("bp.rebuildBtn", language)
                keys += HudActionKeyModel(
                    id = "blueprint-rebuild",
                    cancelId = null,
                    title = rebuildTitle,
                    unitIconTypeId = null,
                    commandIconName = "rw-repair",
                    priceText = null,
                    noteText = null,
                    hotkeyLabel = badgeOrNull(KeyBindAction.BLUEPRINT_REBUILD_MODE),
                    queueBadgeCount = obs.destroyedBuildings.size,
                    progress = null,
                    state = if (blueprintRebuildMode) HudActionKeyState.ACTIVE_MODE else HudActionKeyState.READY,
                    enabled = true,
                    cancelEnabled = false,
                    isTargetAction = true,
                    attachmentContext = null,
                ).withLazyTooltip {
                    HudActionTooltipModel(
                        title = rebuildTitle,
                        priceText = null,
                        description = UiStrings.get("bp.rebuildBtnDesc", language),
                        rows = emptyList(),
                        footnote = UiStrings.get("leftTarget", language),
                    )
                }
                val eraseTitle = UiStrings.get("bp.cancelAreaBtn", language)
                keys += HudActionKeyModel(
                    id = "blueprint-cancel-area",
                    cancelId = null,
                    title = eraseTitle,
                    unitIconTypeId = null,
                    commandIconName = "rw-cancel",
                    priceText = null,
                    noteText = null,
                    hotkeyLabel = null,
                    queueBadgeCount = obs.constructionBlueprints.size,
                    progress = null,
                    state = if (blueprintCancelAreaMode) HudActionKeyState.ACTIVE_MODE else HudActionKeyState.READY,
                    enabled = true,
                    cancelEnabled = false,
                    isTargetAction = true,
                    attachmentContext = null,
                ).withLazyTooltip {
                    HudActionTooltipModel(
                        title = eraseTitle,
                        priceText = null,
                        description = UiStrings.get("bp.cancelAreaBtnDesc", language),
                        rows = emptyList(),
                        footnote = UiStrings.get("leftTarget", language),
                    )
                }
                emptyList()
            }
            for (build in catalog) {
                val active = activeConstructionTypeId == build.typeId
                val lack = (build.price - balance).coerceAtLeast(0L)
                val shortFunds = lack > 0L && !active
                val keyTitle = session.localizedUnitTitle(build.typeId, language, panel = true)
                val formattedPrice = HudFormatters.formatPrice(build.price)
                // Blueprint planning never deducts credits upfront -> always clickable even when balance < price
                keys += HudActionKeyModel(
                    id = "global-blueprint:${build.typeId}",
                    cancelId = null,
                    title = keyTitle,
                    unitIconTypeId = build.typeId,
                    commandIconName = null,
                    priceText = formattedPrice,
                    noteText = null,
                    hotkeyLabel = null,
                    queueBadgeCount = 0,
                    progress = null,
                    state = if (build.gate?.locked != null) HudActionKeyState.DISABLED
                        else if (active) HudActionKeyState.ACTIVE_MODE else HudActionKeyState.READY,
                    enabled = build.gate?.locked == null,
                    cancelEnabled = false,
                    isTargetAction = true,
                    attachmentContext = null,
                ).withLazyTooltip {
                    HudActionTooltipBuilder.buildConstructionTooltip(session, build, formattedPrice, shortFunds, lack, language)
                }
            }
            return HudActionListSnapshot(
                showCommonBar = touchTools.isNotEmpty(),
                commonCommands = touchTools,
                ownerSubtitle = UiStrings.get("bp.globalBuildTitle", language),
                attachmentSlots = emptyList(),
                exclusiveKeys = keys,
            )
        }

        // 2. Selected own pending blueprint card actions (`Cancel plan` + `Copy/Pipette`, ENG-P024-008)
        val selBp = session.selectedBlueprint
        if (selBp != null && session.selectedIds.isEmpty()) {
            val keys = ArrayList<HudActionKeyModel>(2)
            val cancelTitle = UiStrings.get("bp.cancelBlueprint", language)
            keys += HudActionKeyModel(
                id = "cancel-selected-blueprint:${selBp.blueprintId}",
                cancelId = null,
                title = cancelTitle,
                unitIconTypeId = null,
                commandIconName = "rw-cancel",
                priceText = null,
                noteText = null,
                hotkeyLabel = badgeOrNull(KeyBindAction.DELETE_SELECTED),
                queueBadgeCount = 0,
                progress = null,
                state = HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = false,
                isTargetAction = false,
                attachmentContext = null,
            ).withLazyTooltip {
                HudActionTooltipModel(
                    title = cancelTitle,
                    priceText = null,
                    description = UiStrings.get("bp.cancelBlueprintDesc", language),
                    rows = emptyList(),
                    footnote = UiStrings.get("leftUse", language),
                )
            }
            val copyTitle = UiStrings.get("bp.pipetteCopy", language)
            keys += HudActionKeyModel(
                id = "blueprint-pipette:${selBp.desiredTypeId}",
                cancelId = null,
                title = copyTitle,
                unitIconTypeId = selBp.desiredTypeId,
                commandIconName = null,
                priceText = null,
                noteText = null,
                hotkeyLabel = badgeOrNull(KeyBindAction.BLUEPRINT_PIPETTE),
                queueBadgeCount = 0,
                progress = null,
                state = if (activeConstructionTypeId == selBp.desiredTypeId) HudActionKeyState.ACTIVE_MODE else HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = false,
                isTargetAction = true,
                attachmentContext = null,
            ).withLazyTooltip {
                HudActionTooltipModel(
                    title = copyTitle,
                    priceText = null,
                    description = UiStrings.get("bp.pipetteCopyDesc", language),
                    rows = emptyList(),
                    footnote = UiStrings.get("leftTarget", language),
                )
            }
            return HudActionListSnapshot(
                showCommonBar = false,
                commonCommands = emptyList(),
                ownerSubtitle = null,
                attachmentSlots = emptyList(),
                exclusiveKeys = keys,
            )
        }

        if (session.isAllAiSpectator) {
            return EMPTY_SNAPSHOT
        }
        val selectedIds = session.selectedIds
        val primaryId = session.selectedId
        if (selectedIds.isEmpty() && primaryId == null) return EMPTY_SNAPSHOT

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
        val commonCommands = UnitSpecialActionProjector.projectCommonCommands(
            session = session,
            touchControls = touchControls,
            language = language,
            attackMoveMode = attackMoveMode,
            patrolMode = patrolMode,
            guardMode = guardMode,
            formationMoveMode = formationMoveMode,
            formationDeployMode = formationDeployMode,
            rallyWaitMode = rallyWaitMode,
            keyBindings = keyBindings,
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
        ProductionBuildActionProjector.appendConstructionKeys(session, menu, balance, activeConstructionTypeId, touchControls, language, keys, keyBindings)
        ProductionBuildActionProjector.appendUpgradeKeys(session, menu, balance, touchControls, language, keys, keyBindings)
        UnitSpecialActionProjector.appendMobilityAndTransportKeys(session, primary, menu, activeGroundActionName, language, keys)
        UnitSpecialActionProjector.appendCustomUnitActionKeys(
            session, primary, menu, unitsById, attachmentOverview, attachmentSlots, balance, activeGroundActionName, language, keys,
        )
        if (!slotPageActive && primary.constructionProgress >= 1f && session.isBuilding(primary.typeId) &&
            session.hasAliveBuilder && session.globalConstructionActions.isNotEmpty() &&
            session.isBlueprintPlaceableType(primary.typeId)
        ) {
            val copyTitle = UiStrings.get("bp.pipetteCopy", language)
            keys += HudActionKeyModel(
                id = "blueprint-pipette:${primary.typeId}",
                cancelId = null,
                title = copyTitle,
                unitIconTypeId = null,
                commandIconName = "rw-build",
                priceText = null,
                noteText = null,
                hotkeyLabel = badgeOrNull(KeyBindAction.BLUEPRINT_PIPETTE),
                queueBadgeCount = 0,
                progress = null,
                state = if (activeConstructionTypeId == primary.typeId) HudActionKeyState.ACTIVE_MODE else HudActionKeyState.READY,
                enabled = true,
                cancelEnabled = false,
                isTargetAction = true,
                attachmentContext = null,
            ).withLazyTooltip {
                HudActionTooltipModel(
                    title = copyTitle,
                    priceText = null,
                    description = UiStrings.get("bp.pipetteCopyDesc", language),
                    rows = emptyList(),
                    footnote = UiStrings.get("leftTarget", language),
                )
            }
        }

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
        formationMoveMode: Boolean = false,
        globalBlueprintDesiredTypeId: String? = null,
        blueprintForceBaseTier: Boolean = false,
        blueprintCopyMode: Boolean = false,
        blueprintStampPreview: BlueprintStampPreview? = null,
        blueprintRebuildMode: Boolean = false,
        blueprintCancelAreaMode: Boolean = false,
        linePlacementPreview: TouchLinePlacementPreview? = null,
        lineModeActive: Boolean = false,
        formationDeployState: TargetSelectionState.FormationDeploy? = null,
        rallyWaitState: TargetSelectionState.RallyWait? = null,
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
        formationMoveMode = formationMoveMode,
        globalBlueprintDesiredTypeId = globalBlueprintDesiredTypeId,
        blueprintForceBaseTier = blueprintForceBaseTier,
        blueprintCopyMode = blueprintCopyMode,
        blueprintStampPreview = blueprintStampPreview,
        blueprintRebuildMode = blueprintRebuildMode,
        blueprintCancelAreaMode = blueprintCancelAreaMode,
        linePlacementPreview = linePlacementPreview,
        lineModeActive = lineModeActive,
        formationDeployState = formationDeployState,
        rallyWaitState = rallyWaitState,
    )?.let { card ->
        constructionPreview?.message?.let { card.copy(statusText = it, statusIsWarning = true) } ?: card
    }
}
