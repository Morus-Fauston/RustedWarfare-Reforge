package com.rustedwarfare.reforge.client.hud

import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*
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
        formationMoveMode: Boolean = false,
        globalBlueprintDesiredTypeId: String? = null,
        blueprintForceBaseTier: Boolean = false,
        blueprintCopyMode: Boolean = false,
        blueprintStampPreview: BlueprintStampPreview? = null,
        blueprintRebuildMode: Boolean = false,
        blueprintCancelAreaMode: Boolean = false,
        linePlacementPreview: TouchLinePlacementPreview? = null,
        lineModeActive: Boolean = false,
    ): HudTargetModeCardModel? {
        if (constructionTypeId == null &&
            globalBlueprintDesiredTypeId == null &&
            !blueprintCopyMode &&
            blueprintStampPreview == null &&
            !blueprintRebuildMode &&
            !blueprintCancelAreaMode &&
            !reclaimMode &&
            !repairMode &&
            !attackMoveMode &&
            !guardMode &&
            !formationMoveMode &&
            !patrolMode &&
            groundActionName == null &&
            sandboxPick == null
        ) {
            return null
        }
        val cancelHint = UiStrings.get(if (touchControls) "touch.cancelHint" else "cancelHint", language)
        val areaBarCancelHint = UiStrings.get(if (touchControls) "touch.cancelHintBar" else "cancelHint", language)
        val buildHint = if (touchControls) {
            UiStrings.get(if (lineModeActive) "touch.placeHintLine" else "touch.placeHintBuild", language)
        } else {
            UiStrings.get("placeKey", language)
        }
        val skillHint = if (touchControls) UiStrings.get("touch.placeHintSkill", language) else cancelHint
        val pickActionHint = UiStrings.get(if (touchControls) "pickTargetTouch" else "pickTarget", language)
        val tierHint = if (touchControls) {
            UiStrings.get(if (blueprintForceBaseTier) "touch.bp.tierBaseOnly" else "touch.bp.tierUpgraded", language)
        } else {
            UiStrings.get(if (blueprintForceBaseTier) "bp.tierBaseOnly" else "bp.tierUpgraded", language)
        }

        if (globalBlueprintDesiredTypeId != null) {
            val shownType = constructionPreview?.typeId ?: if (blueprintForceBaseTier) {
                session.resolveBaseTierTypeId(globalBlueprintDesiredTypeId)
            } else {
                globalBlueprintDesiredTypeId
            }
            val title = session.localizedUnitTitle(shownType, language, panel = false)
            val priceText = session.siteConstructionPrice(shownType)?.let { HudFormatters.formatPrice(it) }
            val hasUpgradedChoice = session.isUpgradedBlueprintTarget(globalBlueprintDesiredTypeId)
            val desc = if (hasUpgradedChoice && !touchControls) tierHint else session.localizedUnitDescription(shownType, language)
            val line = linePlacementPreview?.takeIf { it.totalCount > 1 }
            val (status, warn, rightVal) = if (line != null) {
                Triple(
                    UiStrings.format(
                        "touch.linePlaceStats",
                        "TOTAL" to line.totalCount,
                        "VALID" to line.validCount,
                        "COST" to HudFormatters.formatPrice(line.totalEstimatedCost),
                        language = language,
                    ),
                    line.validCount == 0,
                    "${line.validCount}/${line.totalCount}",
                )
            } else {
                val (s, w) = when (constructionPreview?.state) {
                    PlacementState.CLEAR -> UiStrings.get("placeOk", language) to false
                    PlacementState.BLOCKED -> "▲ " + UiStrings.get("placeBlocked", language) to true
                    PlacementState.UNEXPLORED -> UiStrings.get("placeOk", language) to false
                    null -> pickActionHint to false
                }
                Triple(s, w, priceText)
            }
            return HudTargetModeCardModel(
                title = title,
                rightValue = rightVal,
                description = desc,
                statusText = status,
                statusIsWarning = warn,
                cancelHint = buildHint,
                blueprintTierActionLabel = if (touchControls) tierHint else null,
                blueprintForceBaseTier = blueprintForceBaseTier,
            )
        }

        if (blueprintStampPreview != null) {
            val desc = UiStrings.format(
                if (touchControls) "touch.bp.stampPasteDesc" else "bp.stampPasteDesc",
                "OK" to blueprintStampPreview.validCount,
                "SKIP" to blueprintStampPreview.blockedCount,
                language = language,
            )
            return HudTargetModeCardModel(
                title = UiStrings.get("bp.stampPasteTitle", language),
                rightValue = "×${blueprintStampPreview.items.size}",
                description = desc,
                statusText = tierHint,
                statusIsWarning = blueprintStampPreview.validCount == 0,
                cancelHint = buildHint,
                blueprintTierActionLabel = if (touchControls) tierHint else null,
                blueprintForceBaseTier = blueprintForceBaseTier,
            )
        }

        if (blueprintCopyMode) {
            return HudTargetModeCardModel(
                title = UiStrings.get("bp.copyAreaTitle", language),
                rightValue = null,
                description = UiStrings.get(if (touchControls) "touch.bp.copyAreaDesc" else "bp.copyAreaDesc", language),
                statusText = tierHint,
                statusIsWarning = false,
                cancelHint = areaBarCancelHint,
                blueprintTierActionLabel = if (touchControls) tierHint else null,
                blueprintForceBaseTier = blueprintForceBaseTier,
            )
        }

        if (blueprintRebuildMode) {
            val ruinCount = session.observation.destroyedBuildings.size
            return HudTargetModeCardModel(
                title = UiStrings.get("bp.rebuildModeTitle", language),
                rightValue = if (ruinCount > 0) "×$ruinCount" else null,
                description = UiStrings.get(if (touchControls) "touch.bp.rebuildModeDesc" else "bp.rebuildModeDesc", language),
                statusText = tierHint,
                statusIsWarning = ruinCount == 0,
                cancelHint = areaBarCancelHint,
                blueprintTierActionLabel = if (touchControls) tierHint else null,
                blueprintForceBaseTier = blueprintForceBaseTier,
                showRebuildViewportAction = touchControls,
                rebuildViewportLabel = if (touchControls) UiStrings.get("touch.bp.rebuildViewportBtn", language) else null,
                rebuildViewportEnabled = ruinCount > 0,
            )
        }

        if (blueprintCancelAreaMode) {
            val bpCount = session.observation.constructionBlueprints.size
            return HudTargetModeCardModel(
                title = UiStrings.get("bp.cancelAreaTitle", language),
                rightValue = if (bpCount > 0) "×$bpCount" else null,
                description = UiStrings.get(if (touchControls) "touch.bp.cancelAreaDesc" else "bp.cancelAreaDesc", language),
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = areaBarCancelHint,
            )
        }

        if (constructionTypeId != null) {
            val action = session.actionMenu.construction.firstOrNull { it.typeId == constructionTypeId }
            val title = session.localizedUnitTitle(constructionTypeId, language, panel = false)
            val priceText = action?.let { HudFormatters.formatPrice(it.price) }
            val desc = session.localizedUnitDescription(constructionTypeId, language)
            val line = linePlacementPreview?.takeIf { it.totalCount > 1 }
            val (status, warn, rightVal) = if (line != null) {
                Triple(
                    UiStrings.format(
                        "touch.linePlaceStats",
                        "TOTAL" to line.totalCount,
                        "VALID" to line.validCount,
                        "COST" to HudFormatters.formatPrice(line.totalEstimatedCost),
                        language = language,
                    ),
                    line.validCount == 0,
                    "${line.validCount}/${line.totalCount}",
                )
            } else {
                val (s, w) = when (constructionPreview?.state) {
                    PlacementState.CLEAR -> UiStrings.get("placeOk", language) to false
                    PlacementState.BLOCKED -> "▲ " + UiStrings.get("placeBlocked", language) to true
                    PlacementState.UNEXPLORED -> "▲ " + UiStrings.get("unexploredArea", language) to true
                    null -> pickActionHint to false
                }
                Triple(s, w, priceText)
            }
            return HudTargetModeCardModel(
                title = title,
                rightValue = rightVal,
                description = desc,
                statusText = status,
                statusIsWarning = warn,
                cancelHint = buildHint,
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
                description = UiStrings.get(if (touchControls) "touch.guardDesc" else "guardDesc", language),
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = cancelHint,
            )
        }

        if (formationMoveMode) {
            return HudTargetModeCardModel(
                title = UiStrings.get("formationMove", language),
                rightValue = null,
                description = UiStrings.get("formationMoveDesc", language),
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
                description = UiStrings.get(if (touchControls) "touch.patrolDesc" else "patrolDesc", language),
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
                cancelHint = skillHint,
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
                "launchNuke" -> UiStrings.get(if (touchControls) "touch.launchNukeDesc" else "launchNukeDesc", language)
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
                cancelHint = skillHint,
            )
        }

        if (sandboxPick != null) {
            val (title, desc) = when (sandboxPick) {
                is SandboxPick.Spawn -> {
                    val unitName = session.localizedUnitTitle(sandboxPick.setup.typeId, language, panel = false)
                    UiStrings.get("pick.spawn", language) to "$unitName (${sandboxPick.setup.ownerPlayerId})"
                }
                SandboxPick.Destroy -> UiStrings.get("pick.destroy", language) to UiStrings.get(if (touchControls) "touch.pickDestroyDesc" else "pickDestroyDesc", language)
                is SandboxPick.Health -> UiStrings.get("pick.health", language) to "${if (sandboxPick.amount >= 0) "+" else ""}${sandboxPick.amount}"
            }
            return HudTargetModeCardModel(
                title = title,
                rightValue = null,
                description = desc,
                statusText = pickActionHint,
                statusIsWarning = false,
                cancelHint = if (touchControls) areaBarCancelHint else cancelHint,
            )
        }

        return null
    }
}
