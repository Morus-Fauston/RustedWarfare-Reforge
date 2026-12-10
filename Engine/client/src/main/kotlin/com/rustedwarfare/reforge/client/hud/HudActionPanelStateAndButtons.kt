package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Input
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.rustedwarfare.reforge.client.*

internal enum class TouchActionTapOutcome {
    PREVIEW,
    EXECUTE,
}

internal class TouchActionPreviewState {
    var previewUnitId: String? = null
        private set
    var previewActionId: String? = null
        private set

    val active: Boolean get() = previewActionId != null

    fun isPreviewing(unitId: String?, actionId: String): Boolean =
        unitId != null && previewUnitId == unitId && previewActionId == actionId

    fun reconcile(currentPrimaryUnitId: String?, availableActionIds: Set<String>) {
        if (previewUnitId == null || previewActionId == null) return
        if (currentPrimaryUnitId == null || previewUnitId != currentPrimaryUnitId || previewActionId !in availableActionIds) {
            clear()
        }
    }

    fun onActionTap(primaryUnitId: String?, key: HudActionKeyModel): TouchActionTapOutcome {
        if (key.isTargetAction) {
            clear()
            return TouchActionTapOutcome.EXECUTE
        }
        if (primaryUnitId != null && previewUnitId == primaryUnitId && previewActionId == key.id) {
            return TouchActionTapOutcome.EXECUTE
        }
        previewUnitId = primaryUnitId
        previewActionId = key.id
        return TouchActionTapOutcome.PREVIEW
    }

    fun clear() {
        previewUnitId = null
        previewActionId = null
    }
}

/** Interactive common command button actor managed in [HudActionPanel]'s button pool. */
internal class HudCommonButtonActor(
    val index: Int,
    private val panel: HudActionPanel,
    private val onClick: (String) -> Unit,
) : Actor() {
    var model: HudCommonCommandModel? = null
    var hovered: Boolean = false
        private set
    private var pressActive = false
    private var capturedPointer = -1
    private var pressOwnerToken: Any? = null

    fun cancelPress() {
        pressActive = false
        capturedPointer = -1
        pressOwnerToken = null
    }

    fun clearHover() {
        hovered = false
    }

    init {
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if ((!panel.isTouchControls && pointer != 0) || capturedPointer != -1 || button != Input.Buttons.LEFT || model == null) return false
                panel.notifySyncBeforeRelease()
                if (!panel.isActiveGuardOpen() || model == null) return false
                capturedPointer = pointer
                pressActive = true
                pressOwnerToken = panel.activeSelectionToken
                return true
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != capturedPointer || button != Input.Buttons.LEFT) return
                val wasPressed = pressActive
                val ownerToken = pressOwnerToken
                cancelPress()
                if (!wasPressed || event.isTouchFocusCancel) return
                if (x !in 0f..width || y !in 0f..height) return
                panel.notifySyncBeforeRelease()
                val m = model ?: return
                if (!panel.isActiveGuardOpen() || panel.activeSelectionToken != ownerToken) return
                onClick(m.id)
            }

            override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                if (pointer == -1) hovered = true
            }

            override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                if (pointer == -1) hovered = false
            }
        })
    }
}
