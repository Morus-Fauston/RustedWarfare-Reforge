package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.Scenario

/** Insertion order is part of the checkpoint. Updates replace the whole value at commit. */
internal data class StageAccess(val labels: Map<String, String?>, val redirects: Map<String, String> = emptyMap())

internal fun StepState.grantsFor(root: Scenario, player: String): StageAccess =
    stageAccess[player] ?: StageAccess(root.effectiveSubWorlds().filter { it.initiallySelectable }
        .associate { it.worldId to it.displayName })

internal fun StepState.accessFor(root: Scenario, player: String): StageAccess {
    val grants = grantsFor(root, player)
    val slots = subWorlds ?: return grants
    val visible = grants.labels.filterKeys { id ->
        val slot = slots.getValue(id)
        !slot.destroyed && !slot.hideTab
    }
    return StageAccess(visible, grants.redirects)
}
