package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SelectAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.WorldHandle

/**
 * Narrow internal host seam allowing [SelectionController] to manage all selection, hit-testing,
 * control groups, and primary-focus transitions without exposing [SandboxSession] internals (`ENG-P024-006`).
 */
internal interface SelectionSessionHost {
    val isOpen: Boolean
    val canDeploy: Boolean
    val isPostMatchFullMapReplay: Boolean
    val localPlayerId: String
    val scenario: Scenario
    val renderResources: SandboxRenderResources
    val world: WorldHandle
    val frame: SandboxFrame
    val observation: PlayerObservation
    val evidence: ClientEvidence
    fun isControllable(unit: UnitObservation): Boolean
    fun isAlliedPlayer(otherPlayerId: String): Boolean
    fun isBuilding(typeId: String): Boolean
    fun nextActionId(): String
    fun submitAction(action: Action, deferPublish: Boolean = false): ActionResult
    fun publishFrameNow()
    fun updateFeedback(message: String, rejected: Boolean = false)
}

/**
 * Deep module owning battlefield selection, box selection, same-type double-click selection,
 * control groups 1-9, primary unit cycling, and hit-testing (`ENG-P024-006`).
 */
internal class SelectionController(
    private val host: SelectionSessionHost,
    clockMillis: () -> Long,
) {
    private val selection = SelectionState(clockMillis)

    val selectedId: String? get() = selection.primaryId
    val selectedIds: Set<String> get() = selection.selectedIds
    val selectionRevision: Long get() = selection.revision
    val groupCountsRevision: Long get() = selection.groupCountsRevision

    fun clearSelection() {
        selection.select(emptyList())
    }

    fun clearAll() {
        selection.clear()
    }

    fun reconcile(observation: PlayerObservation, unitsById: Map<String, UnitObservation>): Boolean {
        val hadSelection = selectedIds.isNotEmpty()
        selection.reconcile(observation, unitsById)
        return hadSelection && selectedIds.isEmpty()
    }

    fun saveGroup(index: Int) {
        if (!host.isOpen) return
        selection.saveGroup(index, host.frame.unitsById)
        host.evidence.record("group-save") { mapOf("group" to index, "count" to groupCount(index)) }
    }

    fun appendGroup(index: Int) {
        if (!host.isOpen) return
        selection.appendGroup(index, host.frame.unitsById)
        host.evidence.record("group-append") { mapOf("group" to index, "count" to groupCount(index)) }
    }

    fun groupCount(index: Int): Int {
        if (!host.isOpen) return 0
        return selection.liveGroupCount(index)
    }

    fun recallGroup(index: Int, additive: Boolean = false): Position? {
        if (!host.isOpen) return null
        val curUnitsById = host.frame.unitsById
        val candidates = selection.groupMembers(index).filter { id -> curUnitsById[id]?.alive == true }
        val batchRecall = candidates.size > 1 && !host.evidence.capturesObservations
        val eligible = if (host.isPostMatchFullMapReplay) {
            candidates.toSet()
        } else {
            candidates.filter { id ->
                host.submitAction(
                    SelectAction(host.nextActionId(), host.localPlayerId, id, host.world),
                    deferPublish = batchRecall,
                ) is ActionResult.Accepted
            }.toSet()
        }
        if (!host.isPostMatchFullMapReplay && batchRecall && candidates.isNotEmpty()) {
            host.publishFrameNow()
        }
        val centerId = selection.recallGroup(index, eligible, additive)
        val center = centerId?.let { host.frame.unitsById[it]?.position }
        host.updateFeedback("Group $index: ${selectedIds.size} selected", rejected = false)
        host.evidence.record("group-recall") {
            mapOf(
                "group" to index,
                "additive" to additive,
                "selectedIds" to selectedIds.toList(),
                "selectionRevision" to selectionRevision,
                "center" to center?.fields(),
            )
        }
        return center
    }

    fun select(position: Position, mode: SelectionMode = SelectionMode.REPLACE) {
        selectAt(unitAt(position, selectionOnly = true), mode)
        host.evidence.record("selection") {
            mapOf(
                "selectedId" to selectedId,
                "selectedIds" to selectedIds.sorted(),
                "selectionRevision" to selectionRevision,
                "world" to position.fields(),
            )
        }
    }

    fun selectPrimary(unitId: String): Boolean {
        if (!host.isOpen || unitId !in selectedIds) return false
        val changed = selection.setPrimary(unitId)
        if (changed) {
            host.evidence.record("primary-selection") {
                mapOf(
                    "primaryId" to selectedId,
                    "selectedIds" to selectedIds.sorted(),
                    "selectionRevision" to selectionRevision,
                )
            }
        }
        return changed
    }

    fun selectPrimaryByType(typeId: String): Boolean {
        if (!host.isOpen) return false
        val candidate = host.observation.units.firstOrNull {
            it.alive && it.unitId in selectedIds && it.typeId == typeId
        } ?: return false
        return selectPrimary(candidate.unitId)
    }

    fun cyclePrimarySelection(): Boolean {
        if (!host.isOpen || selectedIds.size < 2) return false
        val selectedUnits = host.observation.units.filter { it.alive && it.unitId in selectedIds }
        if (selectedUnits.size < 2) return false
        val curPrimaryId = selectedId
        val curPrimary = selectedUnits.firstOrNull { it.unitId == curPrimaryId } ?: selectedUnits.first()
        val distinctTypes = selectedUnits.map { it.typeId }.distinct()
        return if (distinctTypes.size >= 2) {
            val idx = distinctTypes.indexOf(curPrimary.typeId).coerceAtLeast(0)
            val nextType = distinctTypes[(idx + 1) % distinctTypes.size]
            selectPrimaryByType(nextType)
        } else {
            val idx = selectedUnits.indexOfFirst { it.unitId == curPrimary.unitId }.coerceAtLeast(0)
            val nextUnit = selectedUnits[(idx + 1) % selectedUnits.size]
            selectPrimary(nextUnit.unitId)
        }
    }

    fun findHomeFocusPosition(): Position? {
        if (!host.isOpen) return null
        val ownAlive = host.observation.units.filter {
            it.alive && it.ownerPlayerId == host.localPlayerId && it.carriedBy == null && it.attachment == null
        }
        if (ownAlive.isEmpty()) return null
        ownAlive.firstOrNull {
            it.typeId == "commandCenter" || it.typeId.contains("commandCenter", ignoreCase = true)
        }?.let { return it.position }
        ownAlive.firstOrNull {
            host.scenario.unitDefinitions[it.typeId]?.production != null && host.isBuilding(it.typeId)
        }?.let { return it.position }
        ownAlive.firstOrNull {
            host.scenario.unitDefinitions[it.typeId]?.builder != null && !host.isBuilding(it.typeId)
        }?.let { return it.position }
        ownAlive.firstOrNull { host.isBuilding(it.typeId) }?.let { return it.position }
        return ownAlive.first().position
    }

    fun selectVisibleSameTypeInBounds(
        typeId: String,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        mode: SelectionMode = SelectionMode.REPLACE,
    ): Int {
        if (!host.isOpen) return 0
        val left = minOf(minX, maxX)
        val right = maxOf(minX, maxX)
        val top = minOf(minY, maxY)
        val bottom = maxOf(minY, maxY)
        val candidates = host.observation.units.filter { u ->
            host.isControllable(u) && u.typeId == typeId &&
                u.displayedBodyPosition().let { p -> p.x in left..right && p.y in top..bottom }
        }.sortedBy { it.unitId }
        if (candidates.isEmpty()) return 0
        val batchSelect = candidates.size > 1 && !host.evidence.capturesObservations
        val accepted = candidates.mapNotNull { unit ->
            unit.unitId.takeIf {
                host.submitAction(
                    SelectAction(host.nextActionId(), host.localPlayerId, it, host.world),
                    deferPublish = batchSelect,
                ) is ActionResult.Accepted
            }
        }
        if (batchSelect && candidates.isNotEmpty()) {
            host.publishFrameNow()
        }
        selection.select(accepted, mode)
        host.updateFeedback(selectedId?.let { "Selected ${selectedIds.size}: $it" } ?: "No selection", rejected = false)
        host.evidence.record("selection-same-type") {
            mapOf("typeId" to typeId, "selectedIds" to selectedIds.toList(), "mode" to mode.name)
        }
        return accepted.size
    }

    fun selectDeployedUnit(unitId: String): Boolean {
        if (!host.canDeploy || host.observation.units.none { it.unitId == unitId && host.isControllable(it) }) return false
        selectAt(unitId, SelectionMode.REPLACE)
        host.evidence.record("selection") {
            mapOf(
                "selectedId" to selectedId,
                "selectedIds" to selectedIds.sorted(),
                "selectionRevision" to selectionRevision,
                "source" to "deployment-alias",
            )
        }
        return selectedId == unitId
    }

    fun selectBox(
        start: Position,
        end: Position,
        mode: SelectionMode = SelectionMode.REPLACE,
        selectionAtStart: Set<String> = selectedIds,
    ) {
        if (!host.isOpen || listOf(start.x, start.y, end.x, end.y).any { !it.isFinite() }) return
        val left = minOf(start.x, end.x)
        val right = maxOf(start.x, end.x)
        val top = minOf(start.y, end.y)
        val bottom = maxOf(start.y, end.y)
        val candidates = host.observation.units.filter {
            host.isControllable(it) &&
                it.displayedBodyPosition().let { center -> center.x in left..right && center.y in top..bottom }
        }
        val mobile = candidates.filter {
            host.scenario.unitDefinitions.getValue(it.typeId).movement.type != MovementType.NONE
        }
        val selectedCandidates = (mobile.ifEmpty { candidates }).sortedBy { it.unitId }
        val batchSelect = selectedCandidates.size > 1 && !host.evidence.capturesObservations
        val accepted = selectedCandidates.mapNotNull { unit ->
            unit.unitId.takeIf {
                host.submitAction(
                    SelectAction(host.nextActionId(), host.localPlayerId, it, host.world),
                    deferPublish = batchSelect,
                ) is ActionResult.Accepted
            }
        }
        if (batchSelect && selectedCandidates.isNotEmpty()) {
            host.publishFrameNow()
        }
        val visible = host.observation.units.filter { it.alive }.map { it.unitId }.toSet()
        selection.select(selectionAtStart.filter { it in visible })
        selection.select(accepted, mode)
        host.updateFeedback(selectedId?.let { "Selected ${selectedIds.size}: $it" } ?: "No selection", rejected = false)
        host.evidence.record("selection-box") {
            mapOf(
                "selectedIds" to selectedIds.toList(),
                "start" to start.fields(),
                "end" to end.fields(),
                "mode" to mode.name,
            )
        }
    }

    fun friendlyGuardTargetAt(position: Position): String? {
        val hitId = unitAt(position, selectionOnly = true) ?: return null
        val singleSelected = selectedIds.singleOrNull()
        if (singleSelected != null && hitId == singleSelected) return null
        val candidate = host.frame.unitsById[hitId]?.takeIf {
            it.alive && it.carriedBy == null && it.attachment == null
        } ?: return null
        return candidate.unitId.takeIf { host.isAlliedPlayer(candidate.ownerPlayerId) }
    }

    fun sandboxPickTargetAt(position: Position, requiresHealth: Boolean): String? =
        unitAt(position, eligible = { unit ->
            (!requiresHealth || unit.health != null) && host.renderResources.units.getValue(unit.typeId).isDrawn(unit)
        })

    fun unitAt(
        position: Position,
        selectionOnly: Boolean = false,
        eligible: (UnitObservation) -> Boolean = { true },
    ): String? = host.observation.units.asSequence()
        .filter { unit ->
            unit.alive && host.scenario.unitDefinitions.getValue(unit.typeId).attachmentModule
                ?.let { !selectionOnly && !it.empty } != false && eligible(unit)
        }
        .map { unit ->
            val center = unit.displayedBodyPosition()
            val dx = center.x - position.x
            val dy = center.y - position.y
            unit to (dx * dx + dy * dy)
        }
        .filter { (unit, distance) ->
            val radius = host.renderResources.units.getValue(unit.typeId).displayRadius
            distance <= radius * radius
        }
        .sortedWith(compareBy<Pair<UnitObservation, Double>> { it.second }.thenBy { it.first.unitId })
        .firstOrNull()?.first?.unitId

    private fun selectAt(id: String?, mode: SelectionMode) {
        if (id != null) {
            if (host.isPostMatchFullMapReplay) {
                if (host.observation.units.any { it.unitId == id && it.alive }) {
                    selection.select(listOf(id), mode)
                }
            } else if (host.submitAction(SelectAction(host.nextActionId(), host.localPlayerId, id, host.world)) is ActionResult.Accepted) {
                selection.select(listOf(id), mode)
            }
        } else if (mode == SelectionMode.REPLACE) {
            selection.select(emptyList())
        }
        host.updateFeedback(selectedId?.let { "Selected $it" } ?: "No selection", rejected = false)
    }
}
