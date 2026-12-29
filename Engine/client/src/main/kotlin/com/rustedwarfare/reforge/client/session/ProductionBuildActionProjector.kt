package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
/**
 * Pure, zero-GL projector for under-construction site controls, factory production keys,
 * builder construction keys, and ordinary upgrade keys (`ENG-P024-006`).
 */
internal object ProductionBuildActionProjector {

    fun projectUnderConstructionSiteKeys(
        session: MatchViewSnapshot,
        primaryTypeId: String,
        reclaimMode: Boolean,
        language: UiLanguage,
        out: MutableList<HudActionKeyModel>,
    ) {
        val cancelTitle = UiStrings.get("cancelBuild", language)
        out += HudActionKeyModel(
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
            val refundPrice = session.unitsById[session.selectedId]?.sitePaidCredits ?: session.siteConstructionPrice(primaryTypeId)
            val refundRows = if (refundPrice != null && refundPrice > 0L) {
                listOf(HudTooltipRow(UiStrings.get("refund", language), HudFormatters.formatPrice(refundPrice)))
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
        out += HudActionKeyModel(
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
    }

    fun appendProductionKeys(
        session: MatchViewSnapshot,
        menu: ActionMenuView,
        balance: Long,
        language: UiLanguage,
        out: MutableList<HudActionKeyModel>,
    ) {
        for (prod in menu.production) {
            val lack = (prod.price - balance).coerceAtLeast(0L)
            val shortFunds = prod.gate?.locked == null && !prod.affordable && lack > 0L
            val state = when {
                shortFunds -> HudActionKeyState.SHORT_FUNDS
                prod.affordable -> HudActionKeyState.READY
                else -> HudActionKeyState.DISABLED
            }
            val keyTitle = session.localizedUnitTitle(prod.typeId, language, panel = true)
            val formattedPrice = HudFormatters.formatPrice(prod.price)
            out += HudActionKeyModel(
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
                supportsTouchStepper = true,
            ).withLazyTooltip {
                HudActionTooltipBuilder.buildProductionTooltip(session, prod, formattedPrice, shortFunds, lack, language)
            }
        }
    }

    fun appendConstructionKeys(
        session: MatchViewSnapshot,
        menu: ActionMenuView,
        balance: Long,
        activeConstructionTypeId: String?,
        touchControls: Boolean,
        language: UiLanguage,
        out: MutableList<HudActionKeyModel>,
        keyBindings: KeyBindings = KeyBindings.DEFAULT,
    ) {
        fun badgeOrNull(action: KeyBindAction): String? {
            if (touchControls) return null
            val chord = keyBindings.chordOf(action)
            return if (chord.isUnbound) null else chord.shortBadgeLabel(language)
        }
        for (build in menu.construction) {
            val active = activeConstructionTypeId == build.typeId
            val lack = (build.price - balance).coerceAtLeast(0L)
            val disabled = build.gate?.locked != null || build.gate?.funded == false
            val shortFunds = lack > 0L && !active
            val state = when {
                disabled -> HudActionKeyState.DISABLED
                active -> HudActionKeyState.ACTIVE_MODE
                shortFunds -> HudActionKeyState.SHORT_FUNDS
                else -> HudActionKeyState.READY
            }
            val hotkey = when (build.typeId) {
                "c_turret_t1" -> badgeOrNull(KeyBindAction.BUILD_TURRET_T1)
                "laserDefence" -> badgeOrNull(KeyBindAction.BUILD_LASER_DEFENCE)
                else -> null
            }
            val keyTitle = session.localizedUnitTitle(build.typeId, language, panel = true)
            val formattedPrice = HudFormatters.formatPrice(build.price)
            out += HudActionKeyModel(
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
                enabled = !shortFunds && !disabled,
                cancelEnabled = false,
                isTargetAction = true,
                attachmentContext = null,
            ).withLazyTooltip {
                HudActionTooltipBuilder.buildConstructionTooltip(session, build, formattedPrice, shortFunds, lack, language)
            }
        }
    }

    fun appendUpgradeKeys(
        session: MatchViewSnapshot,
        menu: ActionMenuView,
        balance: Long,
        touchControls: Boolean,
        language: UiLanguage,
        out: MutableList<HudActionKeyModel>,
        keyBindings: KeyBindings = KeyBindings.DEFAULT,
    ) {
        val hasMultiBranchUpgrade = menu.upgrades.size > 1
        val upgradeBadge = if (touchControls) null else {
            val chord = keyBindings.chordOf(KeyBindAction.UPGRADE)
            if (chord.isUnbound) null else chord.shortBadgeLabel(language)
        }
        for (upg in menu.upgrades) {
            val lack = (upg.price - balance).coerceAtLeast(0L)
            val queued = upg.canCancelAny
            val branchLocked = hasMultiBranchUpgrade && !upg.canTriggerAny && !queued
            val shortFunds = !branchLocked && upg.canTriggerAny && !upg.affordable && lack > 0L
            val state = when {
                branchLocked -> HudActionKeyState.DISABLED
                !upg.canTriggerAny && queued -> HudActionKeyState.READY
                shortFunds -> HudActionKeyState.SHORT_FUNDS
                upg.canTriggerAny && upg.affordable -> HudActionKeyState.READY
                else -> HudActionKeyState.DISABLED
            }
            val hotkey = if (upg.kind == UpgradePresentationKind.ECONOMIC) upgradeBadge else null
            val targetPanelName = session.localizedUnitTitle(upg.targetTypeId, language, panel = true)
            val localizedKeyTitle = when (upg.kind) {
                UpgradePresentationKind.ECONOMIC -> UiStrings.format("upgradeTierFormat", "N" to upg.targetTypeId.last(), language = language)
                UpgradePresentationKind.ECONOMIC_BRANCH -> targetPanelName
                else -> targetPanelName
            }
            val formattedPrice = HudFormatters.formatPrice(upg.price)
            val useTargetUnitIcon = upg.kind == UpgradePresentationKind.DEFENSE
            out += HudActionKeyModel(
                id = "upgrade:${upg.actionKey}",
                cancelId = "cancel-upgrade:${upg.actionKey}",
                title = localizedKeyTitle,
                unitIconTypeId = if (useTargetUnitIcon) upg.targetTypeId else null,
                commandIconName = if (useTargetUnitIcon) null else "rw-upgrade",
                priceText = if (branchLocked) null else formattedPrice,
                noteText = if (branchLocked) UiStrings.get("branchTaken", language) else null,
                hotkeyLabel = hotkey,
                queueBadgeCount = if (upg.queuedCount > 1) upg.queuedCount else 0,
                progress = upg.progress,
                state = state,
                enabled = !branchLocked && upg.canTriggerAny && upg.affordable,
                cancelEnabled = queued,
                isTargetAction = false,
                attachmentContext = null,
            ).withLazyTooltip {
                HudActionTooltipBuilder.buildUpgradeTooltip(
                    session = session,
                    upg = upg,
                    localizedKeyTitle = localizedKeyTitle,
                    formattedPrice = formattedPrice,
                    branchLocked = branchLocked,
                    shortFunds = shortFunds,
                    lack = lack,
                    language = language,
                )
            }
        }
    }
}
