package com.rustedwarfare.reforge.client

/**
 * Pure, zero-GL projector for the battlefield top-center target-mode hint card (`ENG-P024-006`, HUD Spec §8.2).
 */
internal object TargetModeCardProjector {

    fun project(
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
            val priceText = action?.let { HudFormatters.formatPrice(it.price) }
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
                else -> HudActionProjection.localizeUnitActionTitle(groundActionName, action?.title ?: groundActionName, language)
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
