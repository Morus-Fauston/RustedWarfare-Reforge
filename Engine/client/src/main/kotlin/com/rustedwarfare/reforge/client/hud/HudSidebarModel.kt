package com.rustedwarfare.reforge.client.hud
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.*

internal enum class HudStatStyle {
    NORMAL,
    PROGRESS_RUST,
    WARNING_AMBER,
}

internal data class HudStatBar(
    val labelKey: String,
    val currentText: String,
    val maxText: String,
    val ratio: Float,
    val style: HudStatStyle = HudStatStyle.NORMAL,
)

internal data class HudTypeChipModel(
    val typeId: String,
    val count: Int,
    val isPrimary: Boolean,
    val displayName: String,
)

internal data class HudTypeChipsSection(
    val chips: List<HudTypeChipModel>,
    val overflowCount: Int = 0,
)

internal data class HudCargoChipModel(
    val typeId: String,
    val count: Int,
    val displayName: String,
)

internal data class HudCargoSection(
    val items: List<HudCargoChipModel>,
    val occupiedSlots: Int,
    val capacity: Int,
)

internal data class HudStockpileSection(
    val current: Int,
    val capacity: Int,
)

internal enum class HudQueueKind {
    PRODUCTION,
    UPGRADE,
    BUILD,
}

internal data class HudQueueSlot(
    val typeId: String?,
    val progress: Float?,
    val count: Int = 0,
    val overflowCount: Int = 0,
    val upgradeActionKey: String? = null,
)

internal data class HudQueueSection(
    val labelKey: String,
    val slots: List<HudQueueSlot>,
    val progressPercent: Int?,
    val kind: HudQueueKind = HudQueueKind.PRODUCTION,
)

internal data class HudSelectionCardModel(
    val unitId: String,
    val typeId: String,
    val displayName: String,
    val countText: String,
    val subtitleText: String?,
    val subtitleIsWarning: Boolean,
    val subtitleIsIncome: Boolean,
    val isEnemyOrNeutral: Boolean,
    val ownerStripeRgb: Int?,
    val statBars: List<HudStatBar>,
    val modified: HudActionTooltipModel? = null,
)

internal data class HudSpectatorSeatRow(
    val slotNumber: Int,
    val playerId: String,
    val displayName: String,
    val teamLabel: String?,
    val colorRgb: Int,
    val creditsText: String,
    val incomeText: String,
    val forcesText: String,
    val eliminated: Boolean,
    val activePerspective: Boolean,
)

internal data class HudSnapshot(
    val creditsText: String,
    val incomePerSecond: Double? = null,
    val incomeText: String? = null,
    val typeChips: HudTypeChipsSection? = null,
    val selectionCard: HudSelectionCardModel?,
    val cargoSection: HudCargoSection? = null,
    val stockpileSection: HudStockpileSection? = null,
    val queueSection: HudQueueSection?,
    val showActionsSection: Boolean,
    val menuOpen: Boolean,
    val simPaused: Boolean,
    val activeRate: OfflineRate,
    val language: UiLanguage,
    val canSurrender: Boolean = false,
    val idleBuilderCount: Int = 0,
    val showIdleBuilderBadge: Boolean = false,
    val hasAliveBuilder: Boolean = false,
    val globalBuildPanelOpen: Boolean = false,
    val selectedBlueprintId: String? = null,
    val isAllAiSpectator: Boolean = false,
    val spectatorViewPlayerId: String? = null,
    val spectatorSeats: List<HudSpectatorSeatRow> = emptyList(),
    val resources: List<com.rustedwarfare.reforge.core.sim.CustomResourceObservation> = emptyList(),
)

internal object HudSidebarProjection {
    private const val MAX_QUEUE_SLOTS = 5
    const val MAX_TYPE_CHIPS = 6

    /** Computes right-rail minimap height in reference units per Spec §6: clamped to [0.5, 1.0] * sidebarWidth. */
    fun minimapHeightRef(worldWidth: Double, worldHeight: Double, sidebarWidth: Float = UiTokens.SIDEBAR_WIDTH): Float {
        if (worldWidth <= 0.0 || worldHeight <= 0.0) return sidebarWidth * 0.65f
        val aspect = (worldHeight / worldWidth).toFloat()
        return (sidebarWidth * aspect).coerceIn(sidebarWidth * 0.5f, sidebarWidth)
    }

    /** Formats credits with thousands separator (e.g. "$1,450"). */
    fun formatCredits(amount: Long): String = HudFormatters.formatPrice(amount)

    /** Formats net per-second credits income (`+24/s`, `+0/s`, `-5/s`; compact omits `/s`). */
    fun formatIncomePerSecond(incomePerSecond: Double, compact: Boolean = false): String {
        val rounded = if (incomePerSecond.isFinite()) incomePerSecond.roundToInt() else 0
        val core = if (rounded >= 0) "+$rounded" else "$rounded"
        return if (compact) core else "$core/s"
    }

    /** Formats a player display title for non-local units (e.g. "玩家 2 · 敌方" / "AI 2 · 盟友" / "Player 2 · Enemy"). */
    fun formatForeignOwnerSubtitle(
        ownerPlayerId: String,
        localPlayerId: String,
        language: UiLanguage,
        seatDisplayNames: Map<String, String> = emptyMap(),
        isAlly: Boolean = false,
    ): String {
        val isNeutral = ownerPlayerId.equals("neutral", ignoreCase = true) || ownerPlayerId.equals("none", ignoreCase = true)
        if (isNeutral) return UiStrings.get("neutral", language)
        val customName = seatDisplayNames[ownerPlayerId]?.takeIf(String::isNotBlank)
        val num = ownerPlayerId.removePrefix("p").removePrefix("P").toIntOrNull()
        val playerLabel = customName ?: if (num != null) UiStrings.format("playerSlot", "N" to num, language = language) else ownerPlayerId
        val relationKey = if (isAlly && ownerPlayerId != localPlayerId) "ally" else "foe"
        return "$playerLabel · ${UiStrings.get(relationKey, language)}"
    }

    /** Builds a pure immutable HUD snapshot from the current authorized [MatchViewSnapshot] / [SandboxSession] state. */
    fun project(
        session: MatchViewSnapshot,
        menuOpen: Boolean,
        simPaused: Boolean,
        activeRate: OfflineRate,
        language: UiLanguage = UiStrings.currentLanguage,
        globalBuildPanelOpen: Boolean = false,
        showIdleBuilderBadge: Boolean = false,
    ): HudSnapshot {
        val obs = session.observation
        val isSpectator = session.isAllAiSpectator
        val spectatorViewId = session.spectatorViewPlayerId
        val spectatorRows = if (isSpectator) {
            buildSpectatorSeatRows(session, language)
        } else {
            emptyList()
        }
        val idleBuilders = if (isSpectator) 0 else session.idleBuilderCount
        val hasBuilder = !isSpectator && session.hasAliveBuilder
        val selectedIds = session.selectedIds
        val primaryId = session.selectedId
        val selBp = if (isSpectator) null else session.selectedBlueprint
        if (selectedIds.isEmpty() && primaryId == null) {
            val balance = if (isSpectator && spectatorViewId != null) {
                session.spectatorScoreboard.firstOrNull { it.playerId == spectatorViewId }?.credits
                    ?: obs.balance ?: obs.credits?.toLong() ?: 0L
            } else {
                obs.balance ?: obs.credits?.toLong() ?: 0L
            }
            val creditsLabel = if (isSpectator && spectatorViewId == null) {
                UiStrings.get("spectator.badge", language)
            } else {
                formatCredits(balance)
            }
            val incomeRate = if (isSpectator) {
                spectatorViewId?.let { vid -> session.spectatorScoreboard.firstOrNull { it.playerId == vid }?.incomePerSecond }
            } else {
                session.localIncomePerSecond
            }
            val incomeLabel = incomeRate?.let { formatIncomePerSecond(it) }
            val bpCard = if (!isSpectator && selBp != null && !globalBuildPanelOpen) {
                val upgraded = selBp.desiredTypeId != selBp.rootTypeId
                HudSelectionCardModel(
                    unitId = selBp.blueprintId,
                    typeId = selBp.desiredTypeId,
                    displayName = session.localizedUnitTitle(selBp.desiredTypeId, language, panel = false),
                    countText = "",
                    subtitleText = UiStrings.get(if (upgraded) "bp.upgradedTargetSubtitle" else "bp.pendingSubtitle", language),
                    subtitleIsWarning = false,
                    subtitleIsIncome = false,
                    isEnemyOrNeutral = false,
                    ownerStripeRgb = null,
                    statBars = emptyList(),
                )
            } else null
            return HudSnapshot(
                creditsText = creditsLabel,
                resources = obs.customResources,
                incomePerSecond = incomeRate,
                incomeText = incomeLabel,
                typeChips = null,
                selectionCard = bpCard,
                cargoSection = null,
                queueSection = null,
                showActionsSection = !isSpectator && (globalBuildPanelOpen || selBp != null),
                menuOpen = menuOpen,
                simPaused = simPaused,
                activeRate = activeRate,
                language = language,
                canSurrender = session.canSurrender,
                idleBuilderCount = idleBuilders,
                showIdleBuilderBadge = !isSpectator && showIdleBuilderBadge,
                hasAliveBuilder = hasBuilder,
                globalBuildPanelOpen = !isSpectator && globalBuildPanelOpen,
                selectedBlueprintId = selBp?.blueprintId,
                isAllAiSpectator = isSpectator,
                spectatorViewPlayerId = spectatorViewId,
                spectatorSeats = spectatorRows,
            )
        }

        val unitsById = session.unitsById
        val selectedUnits = ArrayList<UnitObservation>(selectedIds.size)
        for (id in selectedIds) {
            val u = unitsById[id]
            if (u != null && u.alive) selectedUnits.add(u)
        }
        val primary = (primaryId?.let { unitsById[it]?.takeIf { u -> u.alive } }) ?: selectedUnits.firstOrNull()
        val menu = session.actionMenu
        val inspectedOwnerId = if (isSpectator) {
            primary?.ownerPlayerId ?: spectatorViewId
        } else {
            null
        }
        val balance = if (isSpectator && inspectedOwnerId != null) {
            session.spectatorScoreboard.firstOrNull { it.playerId == inspectedOwnerId }?.credits
                ?: menu.balance ?: menu.credits?.toLong() ?: obs.balance ?: obs.credits?.toLong() ?: 0L
        } else {
            menu.balance ?: menu.credits?.toLong() ?: obs.balance ?: obs.credits?.toLong() ?: 0L
        }
        val creditsLabel = if (isSpectator && inspectedOwnerId == null) {
            UiStrings.get("spectator.badge", language)
        } else {
            formatCredits(balance)
        }
        val incomeRate = if (isSpectator) {
            inspectedOwnerId?.let { oid -> session.spectatorScoreboard.firstOrNull { it.playerId == oid }?.incomePerSecond }
        } else {
            session.localIncomePerSecond
        }
        val incomeLabel = incomeRate?.let { formatIncomePerSecond(it) }

        if (primary == null) {
            return HudSnapshot(
                creditsText = creditsLabel,
                resources = obs.customResources,
                incomePerSecond = incomeRate,
                incomeText = incomeLabel,
                typeChips = null,
                selectionCard = null,
                cargoSection = null,
                queueSection = null,
                showActionsSection = !isSpectator && globalBuildPanelOpen,
                menuOpen = menuOpen,
                simPaused = simPaused,
                activeRate = activeRate,
                language = language,
                canSurrender = session.canSurrender,
                idleBuilderCount = if (isSpectator) 0 else idleBuilders,
                showIdleBuilderBadge = !isSpectator && showIdleBuilderBadge,
                hasAliveBuilder = !isSpectator && hasBuilder,
                globalBuildPanelOpen = !isSpectator && globalBuildPanelOpen,
                selectedBlueprintId = null,
                isAllAiSpectator = isSpectator,
                spectatorViewPlayerId = spectatorViewId,
                spectatorSeats = spectatorRows,
            )
        }

        val isOwn = !isSpectator && primary.ownerPlayerId == obs.playerId
        val canInspectDetails = isOwn || isSpectator
        val typeChips = buildTypeChips(selectedUnits, primary.typeId) { typeId ->
            session.localizedUnitTitle(typeId, language, panel = true)
        }
        val hasMultipleTypes = typeChips != null
        val countText = when {
            selectedUnits.size <= 1 -> "×1"
            hasMultipleTypes -> UiStrings.format("selected", "N" to selectedUnits.size, language = language)
            else -> "×${selectedUnits.size}"
        }
        val displayName = primary.customDisplayName ?: session.localizedUnitTitle(primary.typeId, language, panel = false)

        // Resolve attached shield/energy states generically when chassis mounts modules (zero unit-ID hardcoding)
        val attachedUnits = primary.attachmentOverview?.slots?.mapNotNull { slot ->
            unitsById[slot.unitId]?.takeIf { it.alive }
        }.orEmpty()
        val effectiveShield = resolveEffectiveShield(primary.shield, attachedUnits)
        val effectiveEnergy = primary.energy ?: attachedUnits.firstOrNull { it.energy != null }?.energy
        val effectivePointDefense = primary.pointDefense ?: attachedUnits.firstOrNull { it.pointDefense != null }?.pointDefense

        // Subtitle priority: foreign owner -> energy recharging warning -> unit state -> nominal income
        var subtitle: String? = null
        var subWarn = false
        var subIncome = false
        if (isSpectator) {
            val seatTitle = session.seatDisplayNames[primary.ownerPlayerId] ?: primary.ownerPlayerId.uppercase()
            val ownerSummary = session.spectatorScoreboard.firstOrNull { it.playerId == primary.ownerPlayerId }
            subtitle = if (ownerSummary != null) {
                "$seatTitle · ${formatCredits(ownerSummary.credits)}"
            } else {
                seatTitle
            }
        } else if (!isOwn) {
            subtitle = formatForeignOwnerSubtitle(
                ownerPlayerId = primary.ownerPlayerId,
                localPlayerId = obs.playerId,
                language = language,
                seatDisplayNames = session.seatDisplayNames,
                isAlly = session.isAlliedPlayer(primary.ownerPlayerId),
            )
        } else if (effectiveEnergy?.recharging == true || effectivePointDefense?.exhausted == true) {
            subtitle = "▲ ${UiStrings.get("charging", language)}"
            subWarn = true
        } else {
            val isBuilding = session.isBuilding(primary.typeId)
            val cohortStatus = if (isBuilding) null else resolveCohortMissionSubtitle(session, language)
            if (cohortStatus != null) {
                subtitle = cohortStatus.first
                subWarn = cohortStatus.second
            } else {
                val stateLabel = resolveUnitStateSubtitle(primary, session, language)
                if (stateLabel != null) {
                    subtitle = stateLabel
                } else {
                    val ownIncome = session.nominalIncome(primary.typeId) ?: 0f
                    if (ownIncome > 0.01f) {
                        subtitle = "+$${ownIncome.roundToInt()}"
                        subIncome = true
                    }
                }
            }
        }

        val bars = selectionBars(primary, effectiveShield, effectiveEnergy, effectivePointDefense)

        val card = HudSelectionCardModel(
            unitId = primary.unitId,
            typeId = primary.typeId,
            displayName = displayName,
            modified = HudActionTooltipBuilder.instancePanel(primary, displayName, language),
            countText = countText,
            subtitleText = subtitle,
            subtitleIsWarning = subWarn,
            subtitleIsIncome = subIncome,
            isEnemyOrNeutral = !isOwn,
            ownerStripeRgb = if (!isOwn) session.playerColorRgb(primary.ownerPlayerId) else null,
            statBars = bars,
        )

        val cargoSection = if (canInspectDetails) {
            buildCargoSection(primary) { typeId -> session.localizedUnitTitle(typeId, language, panel = true) }
        } else null
        val stockpileSection = if (canInspectDetails && primary.constructionProgress >= 1f) {
            buildStockpileSection(primary, session)
        } else null
        val queueSection = if (canInspectDetails && primary.constructionProgress >= 1f) {
            buildQueueSection(menu, primary, unitsById, observation = obs, isSpectator = isSpectator)
        } else null
        val hasActions = isOwn && !isSpectator && (
            session.canPatrol ||
                session.canCancelConstruction() ||
                primary.attachmentOverview != null ||
                menu.production.isNotEmpty() ||
                menu.construction.isNotEmpty() ||
                menu.upgrades.isNotEmpty() ||
                menu.unitActions.isNotEmpty() ||
                menu.canMaintain ||
                menu.canRepair ||
                menu.depthAction != null ||
                menu.flightAction != null ||
                menu.transportAction != null
            )

        return HudSnapshot(
            creditsText = creditsLabel,
            resources = obs.customResources,
            incomePerSecond = incomeRate,
            incomeText = incomeLabel,
            typeChips = typeChips,
            selectionCard = card,
            cargoSection = cargoSection,
            stockpileSection = stockpileSection,
            queueSection = queueSection,
            showActionsSection = hasActions,
            menuOpen = menuOpen,
            simPaused = simPaused,
            activeRate = activeRate,
            language = language,
            canSurrender = session.canSurrender,
            idleBuilderCount = if (isSpectator) 0 else idleBuilders,
            showIdleBuilderBadge = !isSpectator && showIdleBuilderBadge,
            hasAliveBuilder = !isSpectator && hasBuilder,
            globalBuildPanelOpen = false,
            selectedBlueprintId = null,
            isAllAiSpectator = isSpectator,
            spectatorViewPlayerId = spectatorViewId,
            spectatorSeats = spectatorRows,
        )
    }

    private fun selectionBars(
        primary: UnitObservation,
        effectiveShield: com.rustedwarfare.reforge.core.sim.ShieldObservation?,
        effectiveEnergy: com.rustedwarfare.reforge.core.sim.EnergyObservation?,
        effectivePointDefense: com.rustedwarfare.reforge.core.sim.PointDefenseObservation?,
    ): List<HudStatBar> {
        return buildList {
            val hp = primary.health
            val maxHp = primary.maxHealth
            if (hp != null && maxHp != null && maxHp > 0.0) {
                add(HudStatBar(
                    labelKey = "hp",
                    currentText = hp.roundToInt().toString(),
                    maxText = "/${maxHp.roundToInt()}",
                    ratio = (hp / maxHp).toFloat().coerceIn(0f, 1f),
                    style = HudStatStyle.NORMAL,
                ))
            }
            if (primary.constructionProgress < 1f) {
                val pct = (primary.constructionProgress * 100f).roundToInt().coerceIn(0, 100)
                add(HudStatBar(
                    labelKey = "build",
                    currentText = "$pct%",
                    maxText = "",
                    ratio = primary.constructionProgress.coerceIn(0f, 1f),
                    style = HudStatStyle.PROGRESS_RUST,
                ))
            }
            effectiveShield?.let { sh ->
                if (sh.maximum > 0.0) {
                    add(HudStatBar(
                        labelKey = "shield",
                        currentText = sh.current.roundToInt().toString(),
                        maxText = "/${sh.maximum.roundToInt()}",
                        ratio = (sh.current / sh.maximum).coerceIn(0f, 1f),
                        style = HudStatStyle.NORMAL,
                    ))
                }
            }
            effectiveEnergy?.let { en ->
                if (en.maximum > 0.0) {
                    val normalizedPool = en.maximum <= 2.0f
                    val curStr = if (normalizedPool) {
                        ((en.current / en.maximum).coerceIn(0f, 1f) * 100f).roundToInt().toString()
                    } else {
                        en.current.roundToInt().toString()
                    }
                    val maxStr = if (normalizedPool) "/100" else "/${en.maximum.roundToInt()}"
                    add(HudStatBar(
                        labelKey = "energy",
                        currentText = curStr,
                        maxText = maxStr,
                        ratio = (en.current / en.maximum).coerceIn(0f, 1f),
                        style = if (en.recharging) HudStatStyle.WARNING_AMBER else HudStatStyle.NORMAL,
                    ))
                }
            } ?: effectivePointDefense?.let { pd ->
                val maxE = 1.0f
                val pct = (pd.energy.coerceIn(0f, maxE) * 100f).roundToInt()
                add(HudStatBar(
                    labelKey = "energy",
                    currentText = "$pct",
                    maxText = "/100",
                    ratio = (pd.energy / maxE).coerceIn(0f, 1f),
                    style = if (pd.exhausted) HudStatStyle.WARNING_AMBER else HudStatStyle.NORMAL,
                ))
            }
        }
    }

    private fun buildSpectatorSeatRows(
        session: MatchViewSnapshot,
        language: UiLanguage,
    ): List<HudSpectatorSeatRow> {
        val board = session.spectatorScoreboard
        if (board.isEmpty()) return emptyList()
        val activeView = session.spectatorViewPlayerId
        val out = ArrayList<HudSpectatorSeatRow>(board.size)
        board.forEachIndexed { idx, row ->
            val rawName = session.seatDisplayNames[row.playerId]?.takeIf { it.isNotBlank() }
                ?: row.playerId.uppercase()
            val teamSuffix = row.teamId?.removePrefix("team-")?.takeIf { it.isNotBlank() }
            val incRounded = row.incomePerSecond.roundToInt()
            val incText = if (incRounded > 0) "+$incRounded/s" else "+0/s"
            val forcesText = if (row.eliminated) {
                UiStrings.get("spectator.eliminated", language)
            } else {
                UiStrings.format(
                    "spectator.unitStatFormat",
                    "MOB" to row.mobileUnitCount,
                    "BLD" to row.buildingCount,
                    language = language,
                )
            }
            out += HudSpectatorSeatRow(
                slotNumber = idx + 1,
                playerId = row.playerId,
                displayName = rawName,
                teamLabel = teamSuffix,
                colorRgb = session.playerColorRgb(row.playerId),
                creditsText = formatCredits(row.credits),
                incomeText = incText,
                forcesText = forcesText,
                eliminated = row.eliminated,
                activePerspective = activeView == row.playerId,
            )
        }
        return out
    }

    /**
     * Builds the multi-type selection chip row (HUD Spec §5.2):
     * - Shown only when 2+ distinct unit types are selected
     * - Max 6 type chips; excess types summarized in [HudTypeChipsSection.overflowCount] (+k)
     * - Primary unit's type is guaranteed to be included and highlighted
     */
    internal fun resolveEffectiveShield(
        primaryShield: com.rustedwarfare.reforge.core.sim.ShieldObservation?,
        attachedUnits: List<UnitObservation>,
    ): com.rustedwarfare.reforge.core.sim.ShieldObservation? {
        if (primaryShield != null) return primaryShield
        val attachedShields = attachedUnits.mapNotNull { it.shield }.filter { it.maximum > 0f }
        if (attachedShields.isEmpty()) return null
        return com.rustedwarfare.reforge.core.sim.ShieldObservation(
            current = attachedShields.sumOf { it.current.toDouble() }.toFloat(),
            maximum = attachedShields.sumOf { it.maximum.toDouble() }.toFloat(),
        )
    }

    internal fun resolveCohortMissionSubtitle(
        session: MatchViewSnapshot,
        language: UiLanguage,
    ): Pair<String, Boolean>? {
        val summary = session.activeCohortMissionSummary
        if (summary != null) {
            val eff = summary.effectiveMemberCount
            return when (summary.kind) {
                com.rustedwarfare.reforge.core.sim.CohortMissionKind.RALLY_WAIT -> {
                    val tierShort = when (summary.rallyTier) {
                        com.rustedwarfare.reforge.core.sim.RallyThresholdTier.FAST_60 -> UiStrings.get("hud.rally.tierShort.fast60", language)
                        com.rustedwarfare.reforge.core.sim.RallyThresholdTier.FULL_100 -> UiStrings.get("hud.rally.tierShort.full100", language)
                        else -> UiStrings.get("hud.rally.tierShort.standard85", language)
                    }
                    val hasShortfall = summary.missingShortfallCount > 0 || summary.unreachableCount > 0
                    val text = if (hasShortfall) {
                        val miss = maxOf(summary.missingShortfallCount, summary.unreachableCount)
                        "▲ " + UiStrings.format(
                            "hud.cohort.status.rallyShortfall",
                            "TIER" to tierShort,
                            "ARR" to summary.arrivedCount,
                            "EFF" to summary.activeMemberCount,
                            "MISS" to miss,
                            language = language,
                        )
                    } else {
                        UiStrings.format(
                            "hud.cohort.status.rally",
                            "TIER" to tierShort,
                            "ARR" to summary.arrivedCount,
                            "EFF" to eff,
                            language = language,
                        )
                    }
                    text to hasShortfall
                }
                com.rustedwarfare.reforge.core.sim.CohortMissionKind.PATROL -> {
                    UiStrings.format(
                        "hud.cohort.status.patrol",
                        "LEG" to (summary.currentLegIndex + 1),
                        "LAP" to (summary.lapIndex + 1),
                        "ARR" to summary.arrivedCount,
                        "EFF" to eff,
                        language = language,
                    ) to (summary.unreachableCount > 0)
                }
                else -> {
                    if (summary.isFormationDeployment) {
                        UiStrings.format(
                            "hud.cohort.status.formation",
                            "ARR" to summary.arrivedCount,
                            "EFF" to eff,
                            language = language,
                        ) to (summary.unreachableCount > 0)
                    } else {
                        UiStrings.format(
                            "hud.cohort.status.groupMove",
                            "EFF" to eff,
                            language = language,
                        ) to false
                    }
                }
            }
        }
        val ev = session.latestCohortMissionEvent ?: return null
        val text = formatCohortMissionEvent(ev, language) ?: return null
        return text to (ev.missingShortfallCount > 0 && ev.releaseReason == com.rustedwarfare.reforge.core.sim.RallyReleaseReason.WAITING)
    }

    internal fun formatCohortMissionEvent(
        ev: com.rustedwarfare.reforge.core.sim.CohortMissionEvent,
        language: UiLanguage,
    ): String? = when (ev.kind) {
        com.rustedwarfare.reforge.core.sim.CohortMissionEventKind.RALLY_RELEASED -> when (ev.releaseReason) {
            com.rustedwarfare.reforge.core.sim.RallyReleaseReason.RELEASED_BY_TIMEOUT -> UiStrings.format(
                "hud.cohort.event.releasedTimeout",
                "ARR" to ev.arrivedCount,
                "EFF" to ev.effectiveCount,
                language = language,
            )
            com.rustedwarfare.reforge.core.sim.RallyReleaseReason.RELEASED_MANUALLY -> UiStrings.format(
                "hud.cohort.event.releasedManual",
                "ARR" to ev.arrivedCount,
                "EFF" to ev.effectiveCount,
                language = language,
            )
            else -> UiStrings.format(
                "hud.cohort.event.releasedThreshold",
                "ARR" to ev.arrivedCount,
                "EFF" to ev.effectiveCount,
                language = language,
            )
        }
        com.rustedwarfare.reforge.core.sim.CohortMissionEventKind.RALLY_RELEASE_REQUESTED -> UiStrings.format(
            "hud.cohort.event.releasedManual",
            "ARR" to ev.arrivedCount,
            "EFF" to ev.effectiveCount,
            language = language,
        )
    }

    internal fun resolveUnitStateSubtitle(
        primary: UnitObservation,
        session: MatchViewSnapshot,
        language: UiLanguage,
    ): String? {
        primary.submarine?.let { sub ->
            return UiStrings.get(if (sub.underwater) "submerged" else "surfaced", language)
        }
        primary.amphibiousJet?.let { jet ->
            return UiStrings.get(if (jet.underwater) "submerged" else "flying", language)
        }
        session.bunkerDeployedState(primary.typeId)?.let { deployed ->
            return UiStrings.get(if (deployed) "deployed" else "undeployed", language)
        }
        session.nautilusSurfaceState(primary.typeId)?.let { onSurface ->
            return UiStrings.get(if (onSurface) "surfaced" else "submerged", language)
        }
        if (session.isAfterburnBoosted(primary.typeId)) {
            return UiStrings.get("afterburning", language)
        }
        primary.unitActions?.interceptorOnline?.let { online ->
            return UiStrings.get(if (online) "enabled" else "disabled", language)
        }
        return null
    }

    internal fun buildStockpileSection(
        primary: UnitObservation,
        session: MatchViewSnapshot,
    ): HudStockpileSection? {
        val current = primary.unitActions?.stockpile ?: return null
        val selectedSlotId = primary.attachmentOverview?.selectedSlot?.let { num ->
            primary.attachmentOverview?.slots?.firstOrNull { it.number == num }?.typeId
        }
        val cap = session.stockpileCapacity(selectedSlotId ?: primary.typeId) ?: return null
        if (cap <= 0) return null
        return HudStockpileSection(current = current.coerceIn(0, cap), capacity = cap)
    }

    internal fun buildTypeChips(
        selectedUnits: List<UnitObservation>,
        primaryTypeId: String,
        titleOf: (String) -> String,
    ): HudTypeChipsSection? {
        if (selectedUnits.size < 2) return null
        val counts = LinkedHashMap<String, Int>()
        for (u in selectedUnits) {
            counts[u.typeId] = (counts[u.typeId] ?: 0) + 1
        }
        if (counts.size < 2) return null

        val allEntries = counts.entries.toList()
        val chosen = if (allEntries.size <= MAX_TYPE_CHIPS) {
            allEntries
        } else {
            val head = allEntries.take(MAX_TYPE_CHIPS).toMutableList()
            if (head.none { it.key == primaryTypeId }) {
                val primaryEntry = allEntries.firstOrNull { it.key == primaryTypeId }
                if (primaryEntry != null) {
                    head[MAX_TYPE_CHIPS - 1] = primaryEntry
                }
            }
            head
        }
        val overflow = (allEntries.size - chosen.size).coerceAtLeast(0)
        return HudTypeChipsSection(
            chips = chosen.map { (typeId, count) ->
                HudTypeChipModel(
                    typeId = typeId,
                    count = count,
                    isPrimary = typeId == primaryTypeId,
                    displayName = titleOf(typeId),
                )
            },
            overflowCount = overflow,
        )
    }

    /**
     * Builds the transport cargo manifest row (HUD Spec §7.2):
     * - Shown for own units with [UnitObservation.transport] != null
     * - Merges passengers by [TransportObservation.passengerTypeIds] preserving order
     */
    internal fun buildCargoSection(
        primary: UnitObservation,
        titleOf: (String) -> String,
    ): HudCargoSection? {
        val tr = primary.transport ?: return null
        val counts = LinkedHashMap<String, Int>()
        for (typeId in tr.passengerTypeIds) {
            counts[typeId] = (counts[typeId] ?: 0) + 1
        }
        val items = counts.entries.map { (typeId, count) ->
            HudCargoChipModel(typeId = typeId, count = count, displayName = titleOf(typeId))
        }
        return HudCargoSection(
            items = items,
            occupiedSlots = tr.occupiedSlots,
            capacity = tr.capacity,
        )
    }

    private val EMPTY_QUEUE_SLOTS: List<HudQueueSlot> =
        java.util.Collections.unmodifiableList(List(MAX_QUEUE_SLOTS) { HudQueueSlot(typeId = null, progress = null, count = 0) })

    internal fun buildQueueSection(
        menu: ActionMenuView,
        primary: UnitObservation?,
        unitsById: Map<String, UnitObservation>,
        observation: com.rustedwarfare.reforge.core.sim.PlayerObservation? = null,
        isSpectator: Boolean = false,
    ): HudQueueSection? = buildQueueSectionInternal(menu, primary, observation, isSpectator) { tid -> unitsById[tid] }

    internal fun buildQueueSection(
        menu: ActionMenuView,
        primary: UnitObservation? = null,
        visibleUnits: List<UnitObservation> = emptyList(),
        observation: com.rustedwarfare.reforge.core.sim.PlayerObservation? = null,
        isSpectator: Boolean = false,
    ): HudQueueSection? = buildQueueSectionInternal(menu, primary, observation, isSpectator) { tid -> visibleUnits.firstOrNull { it.unitId == tid } }

    private inline fun buildQueueSectionInternal(
        menu: ActionMenuView,
        primary: UnitObservation?,
        observation: com.rustedwarfare.reforge.core.sim.PlayerObservation?,
        isSpectator: Boolean,
        lookupUnit: (String) -> UnitObservation?,
    ): HudQueueSection? {
        val fq = menu.factoryQueue
            ?: if (isSpectator && primary != null) {
                observation?.factoryQueues?.firstOrNull { it.factoryId == primary.unitId }
            } else null
        if (fq != null && fq.items.isNotEmpty()) {
            val activeProgress = fq.items.first().progress.coerceIn(0f, 1f)
            val slots = buildSlots(
                items = fq.items.map { it.typeId },
                activeProgress = activeProgress,
            )
            return HudQueueSection(
                labelKey = "queue",
                slots = slots,
                progressPercent = (activeProgress * 100f).roundToInt().coerceIn(0, 100),
                kind = HudQueueKind.PRODUCTION,
            )
        }
        val uq = menu.upgradeQueue
            ?: if (isSpectator && primary != null) {
                observation?.upgradeQueues?.firstOrNull { it.unitId == primary.unitId }
            } else null
        if (uq != null && uq.items.isNotEmpty()) {
            val activeProgress = uq.items.first().progress.coerceIn(0f, 1f)
            val slots = uq.items.take(MAX_QUEUE_SLOTS).mapIndexed { idx, item ->
                HudQueueSlot(
                    typeId = item.targetTypeId,
                    progress = if (idx == 0) activeProgress else null,
                    count = 1,
                    upgradeActionKey = item.actionKey,
                )
            }
            return HudQueueSection(
                labelKey = "upgradeQ",
                slots = slots,
                progressPercent = (activeProgress * 100f).roundToInt().coerceIn(0, 100),
                kind = HudQueueKind.UPGRADE,
            )
        }
        // Builder construction / build task queue (HUD Spec §5.3: label "施工" / "Build")
        if (primary != null && primary.tasks.isNotEmpty()) {
            val buildTasks = primary.tasks.filter {
                it.kind == com.rustedwarfare.reforge.core.sim.UnitTaskKind.BUILD ||
                    it.kind == com.rustedwarfare.reforge.core.sim.UnitTaskKind.CONSTRUCT
            }
            if (buildTasks.isNotEmpty()) {
                val typeIds = buildTasks.mapNotNull { task ->
                    task.buildingTypeId ?: task.targetUnitId?.let { tid -> lookupUnit(tid)?.typeId }
                }
                if (typeIds.isNotEmpty()) {
                    val headTargetId = buildTasks.first().targetUnitId ?: primary.constructionTargetId
                    val headProgress = headTargetId?.let { tid ->
                        lookupUnit(tid)?.constructionProgress?.coerceIn(0f, 1f)
                    } ?: 0f
                    return HudQueueSection(
                        labelKey = "build",
                        slots = buildSlots(typeIds, headProgress),
                        progressPercent = (headProgress * 100f).roundToInt().coerceIn(0, 100),
                        kind = HudQueueKind.BUILD,
                    )
                }
            }
        }
        // Permanent empty queue row for queue-capable finished own units so repeated clicks never shift action buttons (UI-P003 §3.1)
        return when {
            menu.production.isNotEmpty() || menu.factoryQueue != null -> HudQueueSection(
                labelKey = "queue",
                slots = EMPTY_QUEUE_SLOTS,
                progressPercent = null,
                kind = HudQueueKind.PRODUCTION,
            )
            menu.construction.isNotEmpty() -> HudQueueSection(
                labelKey = "build",
                slots = EMPTY_QUEUE_SLOTS,
                progressPercent = null,
                kind = HudQueueKind.BUILD,
            )
            menu.upgrades.isNotEmpty() -> HudQueueSection(
                labelKey = "upgradeQ",
                slots = EMPTY_QUEUE_SLOTS,
                progressPercent = null,
                kind = HudQueueKind.UPGRADE,
            )
            else -> null
        }
    }

    /**
     * 按 Run-Length 连续段折叠相邻同 `typeId` 排队项（UI-P002 补充规格 §5.2）：
     * - 例如 `[tank, tank, tank, heli, tank]` -> `[tank ×3] [heli ×1] [tank ×1]`。
     * - 第 1 个连续段保留队首当前进度 `activeProgress`。
     * - 最多展示 5 格；若连续段数超过 5，前 4 格显示前 4 段，第 5 格显示被折叠进溢出的**实际排队件数总和** `+N`。
     */
    internal fun buildSlots(items: List<String>, activeProgress: Float): List<HudQueueSlot> {
        val runs = mutableListOf<Pair<String, Int>>()
        for (typeId in items) {
            if (runs.isNotEmpty() && runs.last().first == typeId) {
                val last = runs.last()
                runs[runs.lastIndex] = last.first to (last.second + 1)
            } else {
                runs += typeId to 1
            }
        }
        val runCount = runs.size
        return List(MAX_QUEUE_SLOTS) { idx ->
            when {
                idx < runCount && (idx < MAX_QUEUE_SLOTS - 1 || runCount <= MAX_QUEUE_SLOTS) -> {
                    val (typeId, count) = runs[idx]
                    HudQueueSlot(
                        typeId = typeId,
                        progress = if (idx == 0) activeProgress else null,
                        count = count,
                    )
                }
                idx == MAX_QUEUE_SLOTS - 1 && runCount > MAX_QUEUE_SLOTS -> {
                    val overflowItems = runs.subList(MAX_QUEUE_SLOTS - 1, runCount).sumOf { it.second }
                    HudQueueSlot(
                        typeId = null,
                        progress = null,
                        count = 0,
                        overflowCount = overflowItems,
                    )
                }
                else ->
                    HudQueueSlot(typeId = null, progress = null, count = 0)
            }
        }
    }
}
