package com.rustedwarfare.reforge.core.sim.runtime

/** BuildingTerrain is immutable and retained by identity until its live footprint changes. */
internal class SpectatorBuildingSnapshot {
    private var terrain: BuildingTerrain? = null
    private var knowledge: BuildingKnowledge? = null
    var revision = 0L
        private set

    fun resolve(current: BuildingTerrain?): BuildingKnowledge? {
        if (current !== terrain) {
            val next = if (current == null || current.cells.isEmpty()) null else BuildingKnowledge.projected(knowledge, current.cells)
            if (next !== knowledge) revision++
            knowledge = next
            terrain = current
        }
        return knowledge
    }
}
