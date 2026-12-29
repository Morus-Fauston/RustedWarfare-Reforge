package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.OwnedUnitWorldLocator
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SelectAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.WorldHandle
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*

/**
 * Narrow internal host seam allowing [SelectionController] to manage all selection, hit-testing,
 * control groups, and primary-focus transitions without exposing [SandboxSession] internals (`ENG-P024-006`).
 */
internal interface SelectionSessionHost {
    val isOpen: Boolean
    val canDeploy: Boolean
    val isPostMatchFullMapReplay: Boolean
    val isAllAiSpectator: Boolean get() = false
    val spectatorViewPlayerId: String? get() = null
    val activeWorldId: String get() = scenario.defaultWorldId
    val isMultiWorld: Boolean get() = scenario.isMultiWorld
    val localPlayerId: String
    val scenario: Scenario
    val renderResources: SandboxRenderResources
    val world: WorldHandle
    val frame: SandboxFrame
    val observation: PlayerObservation
    val evidence: ClientEvidence
    fun ownUnitsAcrossSubWorlds(): Map<String, OwnedUnitWorldLocator>? = null
    fun resolveRemoteGroupChase(memberIds: Collection<String>): RemoteGroupChaseTarget? = null
    fun switchActiveWorldForGroupChase(targetWorldId: String, focusPosition: Position): Boolean = false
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
    private var idleBuilderCursorId: String? = null
    private var selectedBlueprint: String? = null
    private var blueprintRevision: Long = 0L

    val selectedId: String? get() = selection.primaryId
    val selectedIds: Set<String> get() = selection.selectedIds
    val selectedBlueprintId: String? get() = selectedBlueprint
    val selectionRevision: Long get() = selection.revision + blueprintRevision
    val groupCountsRevision: Long get() = selection.groupCountsRevision

    fun clearBlueprintSelection() {
        if (selectedBlueprint != null) {
            selectedBlueprint = null
            blueprintRevision++
        }
    }

    /** Selects an own pending blueprint (mutually exclusive with unit selection, `ENG-P024-008`). */
    fun selectBlueprint(blueprintId: String?): Boolean {
        if (!host.isOpen) return false
        if (blueprintId == null) {
            val had = selectedBlueprint != null
            clearBlueprintSelection()
            return had
        }
        val exists = host.observation.constructionBlueprints.any {
            it.blueprintId == blueprintId && it.ownerPlayerId == host.localPlayerId
        }
        if (!exists) return false
        selection.select(emptyList())
        if (selectedBlueprint != blueprintId) {
            selectedBlueprint = blueprintId
            blueprintRevision++
        }
        host.updateFeedback("Selected blueprint $blueprintId", rejected = false)
        return true
    }

    fun clearSelection() {
        selection.select(emptyList())
        clearBlueprintSelection()
    }

    fun clearAll() {
        idleBuilderCursorId = null
        selectedBlueprint = null
        blueprintRevision = 0L
        selection.clear()
    }

    fun reconcile(
        observation: PlayerObservation,
        unitsById: Map<String, UnitObservation>,
        ownUnitsAcrossWorlds: Map<String, OwnedUnitWorldLocator>? = null,
    ): Boolean {
        val hadSelection = selectedIds.isNotEmpty()
        selection.reconcile(observation, unitsById, ownUnitsAcrossWorlds)
        val curBp = selectedBlueprint
        if (curBp != null && observation.constructionBlueprints.none { it.blueprintId == curBp && it.ownerPlayerId == host.localPlayerId }) {
            selectedBlueprint = null
            blueprintRevision++
        }
        return hadSelection && selectedIds.isEmpty()
    }

    internal fun snapshotGroups() = selection.snapshotGroups()

    internal fun restoreGroups(groups: List<List<String>>) {
        selection.restoreGroups(groups, host.localPlayerId, host.frame.unitsById)
    }

    fun saveGroup(index: Int) {
        if (!host.isOpen) return
        selection.saveGroup(index, host.frame.unitsById, host.ownUnitsAcrossSubWorlds())
        host.evidence.record("group-save") { mapOf("group" to index, "count" to groupCount(index)) }
    }

    fun appendGroup(index: Int) {
        if (!host.isOpen) return
        selection.appendGroup(index, host.frame.unitsById, host.ownUnitsAcrossSubWorlds())
        host.evidence.record("group-append") { mapOf("group" to index, "count" to groupCount(index)) }
    }

    fun stealGroup(index: Int, appendToTarget: Boolean = false) {
        if (!host.isOpen) return
        selection.stealGroup(index, host.frame.unitsById, appendToTarget = appendToTarget, host.ownUnitsAcrossSubWorlds())
        host.evidence.record("group-steal") {
            mapOf("group" to index, "append" to appendToTarget, "count" to groupCount(index))
        }
    }

    fun groupCount(index: Int): Int {
        if (!host.isOpen) return 0
        return selection.liveGroupCount(index)
    }

    fun groupHasOffWorldMembers(index: Int): Boolean {
        if (!host.isOpen || !host.isMultiWorld) return false
        return selection.hasOffWorldMembers(index, host.activeWorldId, host.ownUnitsAcrossSubWorlds())
    }

    fun recallGroup(index: Int, additive: Boolean = false): Position? {
        if (!host.isOpen) return null
        val members = selection.groupMembers(index)
        val curUnitsById = host.frame.unitsById
        val localCandidates = members.filter { id -> curUnitsById[id]?.alive == true }
        val ownAcross = host.ownUnitsAcrossSubWorlds()
        if (host.isMultiWorld && ownAcross != null && members.isNotEmpty()) {
            val remoteTarget = host.resolveRemoteGroupChase(members)
            if (remoteTarget != null) {
                val shouldChaseRemote = if (localCandidates.isEmpty()) {
                    true
                } else {
                    !additive &&
                        selection.isDoubleTapRecall(index, additive = false, localCandidates) &&
                        remoteTarget.memberCount >= localCandidates.size
                }
                if (shouldChaseRemote && host.switchActiveWorldForGroupChase(remoteTarget.worldId, remoteTarget.focusPosition)) {
                    val targetUnits = host.frame.unitsById
                    val targetCandidates = members.filter { id -> targetUnits[id]?.alive == true }
                    val targetEligible = acceptGroupSelection(targetCandidates)
                    clearBlueprintSelection()
                    selection.recordCrossWorldRecall(index, targetEligible, additive)
                    val focus = remoteTarget.focusPosition
                    host.updateFeedback("Group $index: ${selectedIds.size} selected", rejected = false)
                    host.evidence.record("group-recall") {
                        mapOf(
                            "group" to index,
                            "additive" to additive,
                            "switchedWorldId" to remoteTarget.worldId,
                            "selectedIds" to selectedIds.toList(),
                            "selectionRevision" to selectionRevision,
                            "center" to focus.fields(),
                        )
                    }
                    return focus
                }
            }
        }
        val eligible = acceptGroupSelection(localCandidates)
        clearBlueprintSelection()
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

    private fun acceptGroupSelection(candidates: List<String>): Set<String> {
        val batchRecall = candidates.size > 1 && !host.evidence.capturesObservations
        val eligible = if (host.isPostMatchFullMapReplay) {
            candidates.toSet()
        } else {
            candidates.filter { id ->
                host.submitAction(
                    SelectAction(host.nextActionId(), host.localPlayerId, id, host.world, worldId = host.activeWorldId),
                    deferPublish = batchRecall,
                ) is ActionResult.Accepted
            }.toSet()
        }
        if (!host.isPostMatchFullMapReplay && batchRecall && candidates.isNotEmpty()) {
            host.publishFrameNow()
        }
        return eligible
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

    fun selectUnitById(unitId: String?, mode: SelectionMode = SelectionMode.REPLACE, world: Position? = null) {
        selectAt(unitId, mode)
        host.evidence.record("selection") {
            mapOf(
                "selectedId" to selectedId,
                "selectedIds" to selectedIds.sorted(),
                "selectionRevision" to selectionRevision,
                "world" to world?.fields(),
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

    /** Filters the current selection in-place to retain only alive units of [typeId] (`ENG-P024-007`). */
    fun retainSelectedType(typeId: String): Boolean {
        if (!host.isOpen || selectedIds.isEmpty()) return false
        val unitsById = host.frame.unitsById
        val hasTargetType = selectedIds.any { id -> unitsById[id]?.let { it.alive && it.typeId == typeId } == true }
        if (!hasTargetType) return false
        val changed = selection.filterRetain { id -> unitsById[id]?.let { it.alive && it.typeId == typeId } == true }
        if (changed) {
            host.updateFeedback(selectedId?.let { "Selected ${selectedIds.size}: $it" } ?: "No selection", rejected = false)
            host.evidence.record("selection-filter-retain") {
                mapOf(
                    "typeId" to typeId,
                    "selectedIds" to selectedIds.sorted(),
                    "selectionRevision" to selectionRevision,
                )
            }
        }
        return changed
    }

    /** Removes all units of [typeId] from the current selection (`ENG-P024-007`). */
    fun removeSelectedType(typeId: String): Boolean {
        if (!host.isOpen || selectedIds.isEmpty()) return false
        val unitsById = host.frame.unitsById
        val changed = selection.filterRemove { id -> unitsById[id]?.typeId == typeId }
        if (changed) {
            host.updateFeedback(selectedId?.let { "Selected ${selectedIds.size}: $it" } ?: "No selection", rejected = false)
            host.evidence.record("selection-filter-remove") {
                mapOf(
                    "typeId" to typeId,
                    "selectedIds" to selectedIds.sorted(),
                    "selectionRevision" to selectionRevision,
                )
            }
        }
        return changed
    }

    private fun isIdleBuilder(unit: UnitObservation): Boolean {
        if (!host.isControllable(unit) || !unit.alive || unit.carriedBy != null || unit.attachment?.selectable == false || host.scenario.unitDefinitions[unit.typeId]?.movement?.unselectable == true) return false
        if (unit.constructionProgress < 1f || host.isBuilding(unit.typeId)) return false
        val def = host.scenario.unitDefinitions[unit.typeId] ?: return false
        if (def.builder == null) return false
        return unit.tasks.isEmpty() && unit.moveTarget == null && !unit.holdPosition
    }

    /** Zero-allocation count of own idle mobile builders for HUD badge projection (`ENG-P024-007`). */
    fun idleBuilderCount(): Int {
        if (!host.isOpen) return 0
        val units = host.observation.units
        var count = 0
        for (i in 0 until units.size) {
            if (isIdleBuilder(units[i])) count++
        }
        return count
    }

    /** Deterministic sorted list of own idle mobile builder IDs (`ENG-P024-007`). */
    fun idleBuilderIds(): List<String> {
        if (!host.isOpen) return emptyList()
        return host.observation.units.asSequence()
            .filter(::isIdleBuilder)
            .map { it.unitId }
            .sorted()
            .toList()
    }

    /** Cycles selection to the next idle builder and returns its world position for camera focus (`ENG-P024-007`). */
    fun selectNextIdleBuilder(): Position? {
        if (!host.isOpen) return null
        val idleIds = idleBuilderIds()
        if (idleIds.isEmpty()) {
            idleBuilderCursorId = null
            return null
        }
        val anchorId = idleBuilderCursorId?.takeIf { it in idleIds } ?: selectedId?.takeIf { it in idleIds }
        val nextId = if (anchorId == null) {
            idleIds.first()
        } else {
            val idx = idleIds.indexOf(anchorId)
            idleIds[(idx + 1) % idleIds.size]
        }
        if (host.submitAction(SelectAction(host.nextActionId(), host.localPlayerId, nextId, host.world)) !is ActionResult.Accepted) {
            return null
        }
        clearBlueprintSelection()
        selection.select(listOf(nextId), SelectionMode.REPLACE)
        idleBuilderCursorId = nextId
        val pos = host.frame.unitsById[nextId]?.position
        host.updateFeedback("Selected $nextId", rejected = false)
        host.evidence.record("selection-idle-builder") {
            mapOf(
                "unitId" to nextId,
                "idleCount" to idleIds.size,
                "position" to pos?.fields(),
            )
        }
        return pos
    }

    /**
     * Selects all alive controllable mobile combat units (`F2`, `ENG-P024-007`),
     * excluding builders, buildings, and unarmed support units.
     */
    fun selectAllCombatUnits(): Int {
        if (!host.isOpen) return 0
        val candidates = host.observation.units.filter { u ->
            if (!host.isControllable(u) || !u.alive || u.carriedBy != null || u.attachment != null || u.constructionProgress < 1f) return@filter false
            val def = host.scenario.unitDefinitions[u.typeId] ?: return@filter false
            if (def.building != null || def.movement.type == MovementType.NONE) return@filter false
            if (def.builder != null) return@filter false
            def.combat != null || u.attachmentOverview?.slots?.any { slot ->
                host.scenario.unitDefinitions[slot.typeId]?.combat != null
            } == true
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
        clearBlueprintSelection()
        selection.select(accepted, SelectionMode.REPLACE)
        host.updateFeedback(selectedId?.let { "Selected ${selectedIds.size}: $it" } ?: "No selection", rejected = false)
        host.evidence.record("selection-all-combat") {
            mapOf("count" to accepted.size, "selectedIds" to selectedIds.sorted())
        }
        return accepted.size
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
        val focusOwner = if (host.isAllAiSpectator) host.spectatorViewPlayerId else host.localPlayerId
        val ownAlive = host.observation.units.filter {
            it.alive && (focusOwner == null || it.ownerPlayerId == focusOwner) && it.carriedBy == null && it.attachment?.selectable != false && host.scenario.unitDefinitions[it.typeId]?.movement?.unselectable != true
        }.ifEmpty {
            if (host.isAllAiSpectator) {
                host.observation.units.filter { it.alive && it.carriedBy == null && it.attachment?.selectable != false && host.scenario.unitDefinitions[it.typeId]?.movement?.unselectable != true }
            } else {
                emptyList()
            }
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
        clearBlueprintSelection()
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
            (host.isControllable(it) || host.isAllAiSpectator) && it.alive && it.carriedBy == null &&
                it.canPickMount(true) && host.scenario.unitDefinitions[it.typeId]?.movement?.unselectable != true &&
                it.displayedBodyPosition().let { center -> center.x in left..right && center.y in top..bottom }
        }
        val mobile = candidates.filter {
            host.scenario.unitDefinitions.getValue(it.typeId).movement.type != MovementType.NONE
        }
        val selectedCandidates = (mobile.ifEmpty { candidates }).sortedBy { it.unitId }
        val accepted = if (host.isAllAiSpectator || host.isPostMatchFullMapReplay) {
            selectedCandidates.map { it.unitId }
        } else {
            val batchSelect = selectedCandidates.size > 1 && !host.evidence.capturesObservations
            val res = selectedCandidates.mapNotNull { unit ->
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
            res
        }
        val visible = host.observation.units.filter { it.alive }.map { it.unitId }.toSet()
        clearBlueprintSelection()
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
            it.alive && it.carriedBy == null && it.attachment?.selectable != false && host.scenario.unitDefinitions[it.typeId]?.movement?.unselectable != true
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
        minWorldRadius: Double = 0.0,
    ): String? = host.observation.units.asSequence()
        .filter { unit ->
            unit.alive && (if (selectionOnly) !host.scenario.unitDefinitions.getValue(unit.typeId).movement.unselectable else !host.scenario.unitDefinitions.getValue(unit.typeId).movement.untargetable) && unit.canPickMount(selectionOnly) && host.scenario.unitDefinitions.getValue(unit.typeId).attachmentModule
                ?.let { !selectionOnly && !it.empty } != false && eligible(unit)
        }
        .map { unit ->
            val center = unit.displayedBodyPosition()
            val dx = center.x - position.x
            val dy = center.y - position.y
            unit to (dx * dx + dy * dy)
        }
        .filter { (unit, distance) ->
            val radius = maxOf(host.renderResources.units.getValue(unit.typeId).displayRadius, minWorldRadius)
            distance <= radius * radius
        }
        .sortedWith(compareBy<Pair<UnitObservation, Double>> { it.second }.thenBy { it.first.unitId })
        .firstOrNull()?.first?.unitId

    private fun selectAt(id: String?, mode: SelectionMode) {
        if (id != null) {
            if (host.isPostMatchFullMapReplay || host.isAllAiSpectator) {
                if (host.observation.units.any { it.unitId == id && it.alive }) {
                    clearBlueprintSelection()
                    selection.select(listOf(id), mode)
                }
            } else if (host.submitAction(SelectAction(host.nextActionId(), host.localPlayerId, id, host.world)) is ActionResult.Accepted) {
                clearBlueprintSelection()
                selection.select(listOf(id), mode)
            }
        } else if (mode == SelectionMode.REPLACE) {
            clearBlueprintSelection()
            selection.select(emptyList())
        }
        host.updateFeedback(selectedId?.let { "Selected $it" } ?: "No selection", rejected = false)
    }
}

internal fun UnitObservation.canPickMount(selectionOnly: Boolean) =
    attachment?.let { (if (selectionOnly) it.selectable else it.attackable) && !it.empty } ?: true
