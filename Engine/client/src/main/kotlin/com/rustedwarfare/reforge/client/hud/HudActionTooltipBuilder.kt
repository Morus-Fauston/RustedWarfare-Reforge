package com.rustedwarfare.reforge.client.hud
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Pure, zero-GL deep module consolidating all HUD action tooltip formatting and stat-row construction,
 * eliminating duplicated combat/shield/energy/short-funds row builders across action categories (`ENG-P024-006`).
 */
internal object HudActionTooltipBuilder {

    fun instancePanel(unit: com.rustedwarfare.reforge.core.sim.UnitObservation, title: String,
                      language: UiLanguage): HudActionTooltipModel? {
        val stats = unit.modifiedStats ?: return null
        val zh = language == UiLanguage.ZH
        fun num(n: Double) = if (n == n.toLong().toDouble()) n.toLong().toString() else String.format(Locale.ROOT, "%.3g", n)
        val rows = buildList {
            unit.maxHealth?.let { add(HudTooltipRow(UiStrings.get("hp",language), "${num(unit.health ?: 0.0)} / ${num(it)}")) }
            unit.shield?.let { add(HudTooltipRow(UiStrings.get("shield",language),
                "${num(it.current.toDouble())} / ${num(it.maximum.toDouble())}")) }
            add(HudTooltipRow(if (zh) "护甲" else "Armor", num(stats.armor)))
            add(HudTooltipRow(if (zh) "承伤" else "Taken", "×${num(stats.incomingFactor)}"))
            add(HudTooltipRow(if (zh) "伤害" else "Damage", "×${num(stats.damageFactor)}"))
            stats.reloadTicks?.let { add(HudTooltipRow(if (zh) "装填" else "Reload", "${num(it / 60)} s")) }
            stats.range?.let { add(HudTooltipRow(UiStrings.get("range",language), num(it))) }
            add(HudTooltipRow(UiStrings.get("speed",language), num(stats.speed)))
            add(HudTooltipRow(if (zh) "视野" else "Sight", stats.sight.toString()))
        }
        return HudActionTooltipModel(title, null, "", rows, "")
    }

    fun formatSeconds(seconds: Double, language: UiLanguage): String {
        val formatted = String.format(Locale.ROOT, "%.1f", seconds)
        return UiStrings.format("secUnit", "S" to formatted, language = language)
    }

    fun formatOffsetNum(value: Float?): String {
        if (value == null) return "0"
        val iv = value.roundToInt()
        return if (abs(value - iv) < 0.005f) iv.toString() else String.format(Locale.ROOT, "%.1f", value)
    }

    fun formatStatCap(value: Float): String =
        if (value <= 2.0f) (value * 100f).roundToInt().toString() else value.roundToInt().toString()

    fun appendCombatAndProtectionRows(
        out: MutableList<HudTooltipRow>,
        language: UiLanguage,
        shieldMax: Float? = null,
        shieldDirectional: Boolean = false,
        energyMax: Float? = null,
        dps: Double? = null,
        moveSpeed: Double? = null,
        attackRange: Double? = null,
    ) {
        shieldMax?.let { sh ->
            out.add(
                HudTooltipRow(
                    UiStrings.get(if (shieldDirectional) "directionalShield" else "shield", language),
                    formatStatCap(sh),
                ),
            )
        }
        energyMax?.let { en ->
            out.add(HudTooltipRow(UiStrings.get("energy", language), formatStatCap(en)))
        }
        dps?.let { v ->
            out.add(HudTooltipRow(UiStrings.get("dps", language), v.roundToInt().toString()))
        }
        if (moveSpeed != null && moveSpeed > 0.0) {
            out.add(HudTooltipRow(UiStrings.get("speed", language), String.format(Locale.ROOT, "%.2f", moveSpeed)))
        }
        attackRange?.let { rng ->
            out.add(HudTooltipRow(UiStrings.get("range", language), rng.roundToInt().toString()))
        }
    }

    fun appendShortFundsRow(
        out: MutableList<HudTooltipRow>,
        shortFunds: Boolean,
        lack: Long,
        language: UiLanguage,
    ) {
        if (shortFunds) {
            out.add(
                HudTooltipRow(
                    UiStrings.get("noFunds", language),
                    UiStrings.format("short", "N" to lack, language = language),
                    isWarning = true,
                ),
            )
        }
    }

    fun buildProductionTooltip(
        session: MatchViewSnapshot,
        prod: ProductionActionView,
        formattedPrice: String,
        shortFunds: Boolean,
        lack: Long,
        language: UiLanguage,
    ): HudActionTooltipModel {
        val fullTitle = session.localizedUnitTitle(prod.typeId, language, panel = false)
        val desc = session.localizedUnitDescription(prod.typeId, language)
        val durSec = prod.durationSeconds ?: (1.0 / prod.rate / 60.0)
        val rows = buildList {
            add(HudTooltipRow(UiStrings.get("cost", language), formattedPrice))
            add(HudTooltipRow(UiStrings.get("time", language), formatSeconds(durSec, language)))
            prod.maximumHealth?.let { hp ->
                add(HudTooltipRow(UiStrings.get("hp", language), hp.roundToInt().toString()))
            }
            appendCombatAndProtectionRows(
                out = this,
                language = language,
                shieldMax = prod.shieldMax,
                shieldDirectional = prod.shieldDirectional,
                energyMax = prod.energyMax,
                dps = prod.dps,
                moveSpeed = prod.moveSpeed,
                attackRange = prod.attackRange,
            )
            add(HudTooltipRow(UiStrings.get("queued", language), prod.count.toString()))
            prod.gate?.let { gate ->
                for ((resource, value) in gate.resources) add(HudTooltipRow(resource, value.toString(), !gate.funded))
            }
            appendShortFundsRow(this, shortFunds, lack, language)
        }
        return HudActionTooltipModel(
            title = fullTitle,
            priceText = formattedPrice,
            description = desc,
            rows = rows,
            footnote = prod.gate?.lockedZh?.takeIf { language == UiLanguage.ZH } ?: prod.gate?.locked ?: UiStrings.get("leftQueue", language),
        )
    }

    fun buildConstructionTooltip(
        session: MatchViewSnapshot,
        build: ConstructionActionView,
        formattedPrice: String,
        shortFunds: Boolean,
        lack: Long,
        language: UiLanguage,
    ): HudActionTooltipModel {
        val fullTitle = session.localizedUnitTitle(build.typeId, language, panel = false)
        val desc = session.localizedUnitDescription(build.typeId, language)
        val durSec = build.durationSeconds ?: (1.0 / build.rate / 60.0)
        val rows = buildList {
            add(HudTooltipRow(UiStrings.get("cost", language), formattedPrice))
            add(HudTooltipRow(UiStrings.get("time", language), formatSeconds(durSec, language)))
            add(HudTooltipRow(UiStrings.get("hp", language), build.maximumHealth.roundToInt().toString()))
            appendCombatAndProtectionRows(
                out = this,
                language = language,
                shieldMax = build.shieldMax,
                shieldDirectional = build.shieldDirectional,
                energyMax = build.energyMax,
                dps = build.dps,
                attackRange = build.attackRange,
            )
            build.nominalIncome?.takeIf { it > 0.01f }?.let { inc ->
                add(
                    HudTooltipRow(
                        UiStrings.get("income", language),
                        UiStrings.format("incomePlusFormat", "N" to inc.roundToInt(), language = language),
                    ),
                )
            }
            build.gate?.let { gate ->
                for ((resource, value) in gate.resources) add(HudTooltipRow(resource, value.toString(), !gate.funded))
            }
            appendShortFundsRow(this, shortFunds, lack, language)
        }
        return HudActionTooltipModel(
            title = fullTitle,
            priceText = formattedPrice,
            description = desc,
            rows = rows,
            footnote = build.gate?.lockedZh?.takeIf { language == UiLanguage.ZH } ?: build.gate?.locked ?: UiStrings.get("leftTarget", language),
        )
    }

    fun buildUpgradeTooltip(
        session: MatchViewSnapshot,
        upg: UpgradeActionView,
        localizedKeyTitle: String,
        formattedPrice: String,
        branchLocked: Boolean,
        shortFunds: Boolean,
        lack: Long,
        language: UiLanguage,
    ): HudActionTooltipModel {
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
                add(
                    HudTooltipRow(
                        UiStrings.get("refund", language),
                        UiStrings.format("refundBonusFormat", "N" to upg.completionCredits, language = language),
                    ),
                )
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
            appendCombatAndProtectionRows(
                out = this,
                language = language,
                shieldMax = upg.shieldMax,
                shieldDirectional = upg.shieldDirectional,
                energyMax = upg.energyMax,
                dps = upg.dps,
                attackRange = upg.attackRange,
            )
            appendShortFundsRow(this, shortFunds, lack, language)
        }
        return HudActionTooltipModel(
            title = localizedTipTitle,
            priceText = formattedPrice,
            description = upgDesc,
            rows = rows,
            footnote = if (branchLocked) UiStrings.get("branchFull", language) else UiStrings.get("leftQueue", language),
        )
    }

    fun buildUnitActionTooltip(
        session: MatchViewSnapshot,
        act: CustomUnitActionView,
        localizedTitle: String,
        formattedCost: String?,
        isStockBuild: Boolean,
        isLaunchNuke: Boolean,
        effStockCur: Int?,
        effStockCap: Int?,
        queuedCount: Int,
        shortFunds: Boolean,
        lack: Long,
        blockedByEnergy: Boolean,
        isStockFull: Boolean,
        language: UiLanguage,
    ): HudActionTooltipModel {
        val installId = act.installTargetTypeId
        val upgradeId = act.upgradeTargetTypeId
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
                add(HudTooltipRow(UiStrings.get("refund", language), HudFormatters.formatPrice(ref)))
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
            appendCombatAndProtectionRows(
                out = this,
                language = language,
                shieldMax = act.shieldMax,
                shieldDirectional = act.shieldDirectional,
                energyMax = act.energyMax,
                dps = act.dps,
            )
            if ((isStockBuild || isLaunchNuke) && effStockCur != null && effStockCap != null) {
                add(HudTooltipRow(UiStrings.get("stock", language), "$effStockCur / $effStockCap"))
            }
            if (isStockBuild && queuedCount > 0) {
                add(HudTooltipRow(UiStrings.get("queued", language), queuedCount.toString()))
            }
            appendShortFundsRow(this, shortFunds, lack, language)
            if (blockedByEnergy) {
                add(HudTooltipRow(UiStrings.get("energy", language), UiStrings.get("charging", language), isWarning = true))
            }
            if (isStockFull) {
                add(HudTooltipRow(UiStrings.get("stock", language), UiStrings.get("stockFull", language), isWarning = true))
            }
            if (act.nukesDisabled) {
                add(HudTooltipRow(UiStrings.get("lobby.noNukes", language), UiStrings.get("nukesDisabled", language), isWarning = true))
            }
        }
        return HudActionTooltipModel(
            title = localizedTipTitle,
            priceText = formattedCost,
            description = structuredDesc,
            rows = rows,
            footnote = UiStrings.get(if (act.groundTargeted) "leftTarget" else if (act.cancellable) "leftQueue" else "leftUse", language),
        )
    }
}
