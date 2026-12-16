package com.rustedwarfare.reforge.client.hud
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Pure HUD command dispatcher translating common bar, exclusive key, and attachment slot clicks
 * into [SandboxSession] / [SandboxInput] orders and UI audio feedback (`ENG-P024-006`).
 */
internal object HudCommandDispatcher {

    fun dispatchCommonCommand(
        session: SandboxSession,
        mapInput: SandboxInput?,
        @Suppress("UNUSED_PARAMETER") hudEvents: HudEventStream?,
        cmdId: String,
        uiAudio: ClientUiAudioRouter? = null,
    ) {
        uiAudio?.play(ClientUiSoundCue.UI_CLICK)
        when (cmdId) {
            "stop" -> {
                mapInput?.cancel()
                session.stop()
            }
            "choose-attack-move" -> if (mapInput?.attackMoveMode == true) mapInput.cancelAttackMove() else mapInput?.beginAttackMove()
            "choose-formation-move" -> if (mapInput?.formationMoveMode == true) mapInput.cancelFormationMove() else mapInput?.beginFormationMove()
            "choose-formation-deploy" -> if (mapInput?.formationDeployMode == true) mapInput.formationInput.cancelFormationDeploy() else mapInput?.formationInput?.beginFormationDeploy()
            "choose-rally-wait" -> if (mapInput?.rallyWaitMode == true) mapInput.formationInput.cancelRallyWait() else mapInput?.formationInput?.beginRallyWait()
            "release-rally" -> mapInput?.formationInput?.releasePendingFullRally()
            "choose-patrol" -> if (mapInput?.patrolMode == true) mapInput.cancelPatrol() else mapInput?.beginPatrol()
            "choose-guard" -> if (mapInput?.guardMode == true) mapInput.cancelGuard() else mapInput?.beginGuard()
            "hold-position" -> {
                mapInput?.cancel()
                session.holdPosition()
            }
            "blueprint-copy-area" -> {
                if (mapInput?.blueprintCopyMode == true) mapInput.cancel() else mapInput?.beginBlueprintCopyArea()
            }
            "blueprint-rebuild" -> {
                if (mapInput?.blueprintRebuildMode == true) mapInput.cancel() else mapInput?.beginBlueprintRebuild()
            }
            "blueprint-cancel-area" -> {
                if (mapInput?.blueprintCancelAreaMode == true) mapInput.cancel() else mapInput?.beginBlueprintCancelArea()
            }
        }
    }

    fun dispatchExclusiveAction(
        session: SandboxSession,
        mapInput: SandboxInput?,
        hudEvents: HudEventStream?,
        key: HudActionKeyModel,
        cancel: Boolean,
        uiAudio: ClientUiAudioRouter? = null,
    ) {
        val arg = key.id.substringAfter(':')
        when (key.id.substringBefore(':')) {
            "produce" -> {
                val res = if (cancel) session.cancelProduction(arg) else session.produce(arg)
                if (res is ActionResult.Accepted) {
                    uiAudio?.play(if (cancel) ClientUiSoundCue.UI_QUEUE_REMOVE else ClientUiSoundCue.UI_QUEUE_ADD)
                    if (!cancel && session.lastProductionPartialShortFunds) {
                        hudEvents?.pushWarning(UiStrings.get("noFunds"))
                    }
                } else {
                    uiAudio?.play(ClientUiSoundCue.UI_ERROR)
                }
            }
            "upgrade" -> {
                val res = if (cancel) session.cancelUpgrade(arg) else session.upgrade(arg)
                if (res is ActionResult.Accepted) {
                    uiAudio?.play(if (cancel) ClientUiSoundCue.UI_QUEUE_REMOVE else ClientUiSoundCue.UI_QUEUE_ADD)
                    if (!cancel && session.lastUpgradePartialShortFunds) {
                        hudEvents?.pushWarning(UiStrings.get("noFunds"))
                    }
                } else {
                    uiAudio?.play(ClientUiSoundCue.UI_ERROR)
                }
            }
            "choose-construction" -> {
                if (mapInput?.beginConstruction(arg) == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "global-blueprint" -> {
                if (mapInput?.beginGlobalBlueprintPlacement(arg) == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "blueprint-pipette" -> {
                if (mapInput?.beginPipette(explicitTypeId = arg) == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "cancel-selected-blueprint" -> {
                val res = session.cancelBlueprints(blueprintIds = setOf(arg))
                if (res is ActionResult.Accepted) uiAudio?.play(ClientUiSoundCue.UI_QUEUE_REMOVE)
            }
            "blueprint-copy-area" -> {
                if (mapInput?.beginBlueprintCopyArea() == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "blueprint-rebuild" -> {
                if (mapInput?.beginBlueprintRebuild() == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "blueprint-cancel-area" -> {
                if (mapInput?.beginBlueprintCancelArea() == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "unit-action" -> {
                if (key.isTargetAction && !cancel) {
                    if (mapInput?.beginGroundAction(arg) == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
                } else {
                    val res = session.unitAction(arg, cancelQueued = cancel)
                    if (res is ActionResult.Accepted) {
                        uiAudio?.play(if (cancel) ClientUiSoundCue.UI_QUEUE_REMOVE else ClientUiSoundCue.UI_CLICK)
                    } else {
                        uiAudio?.play(ClientUiSoundCue.UI_ERROR)
                    }
                }
            }
            "submarine-surface", "submarine-dive" -> {
                session.submarineDepth(key.id == "submarine-surface")
                uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "amphibious-fly", "amphibious-dive" -> {
                session.amphibiousFlight(key.id == "amphibious-fly")
                uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "transport-unload-target" -> {
                if (mapInput?.beginGroundAction("transport-unload-target") == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "transport-unload", "transport-cancel-unload" -> {
                session.unload(key.id == "transport-unload")
                uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            }
            "cancel-construction" -> {
                mapInput?.cancel()
                val res = session.cancelConstruction()
                if (res is ActionResult.Accepted) uiAudio?.play(ClientUiSoundCue.UI_QUEUE_REMOVE)
            }
            "choose-reclaim" -> if (mapInput?.beginReclaim() == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            "choose-repair" -> if (mapInput?.beginRepair() == true) uiAudio?.play(ClientUiSoundCue.UI_CLICK)
            else -> {
                uiAudio?.play(ClientUiSoundCue.UI_ERROR)
                hudEvents?.pushWarning(UiStrings.get("unsupported.generic"))
            }
        }
    }

    fun dispatchSelectSlot(
        session: SandboxSession,
        mapInput: SandboxInput?,
        slotNum: Int,
    ) {
        mapInput?.cancel()
        val currentSlot = session.unitById(session.selectedId)?.attachmentOverview?.selectedSlot
        if (currentSlot == slotNum) {
            session.unitAction("selectSlotBuild")
        } else {
            session.unitAction("selectSlot$slotNum")
        }
    }
}
