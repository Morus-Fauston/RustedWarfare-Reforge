package com.rustedwarfare.reforge.client.session

/** Keep the two HUD projections on the internal view contract. Only a live
 * session supplies them here. Hostless snapshots still implement MatchViewSnapshot. */
internal sealed interface LiveSessionView : MatchViewSnapshot {
    fun isGroundTargetedUnitAction(actionName: String?): Boolean? =
        actionMenu.isGroundTargetedUnitAction(actionName)

    override val actionMenu: ActionMenuView
        get() = when (this) {
            is SandboxSession -> currentMenu
        }

    override val globalConstructionActions: List<ConstructionActionView>
        get() = when (this) {
            is SandboxSession -> availableConstruction
        }
}
