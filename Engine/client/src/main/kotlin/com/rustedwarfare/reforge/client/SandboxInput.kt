package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus

/** Screen adapter; Scene2D is the first processor in the actual multiplexer. */
class SandboxInput(
    private val session: () -> SandboxSession?,
    private val projection: () -> MapProjection?,
    private val uiPoint: (Int, Int) -> Position?,
    private val active: () -> Boolean,
    private val editing: () -> Boolean,
    private val pressed: (Int) -> Boolean,
    private val changed: () -> Unit = {},
    private val evidence: ClientEvidence = ClientEvidence.NONE,
    private val touchControls: Boolean = false,
    private val insideViewport: (Int, Int) -> Boolean = { _, _ -> true },
    private val battlefieldAt: (Int, Int) -> Boolean = { _, _ -> true },
    private val cameraTakeover: (String) -> Unit = {},
    private val cameraFollowsUnit: () -> Boolean = { false },
    private val onGuardUnsupported: () -> Unit = {},
) : InputAdapter() {
    private var gesture: MapGesture? = null
    private var ownerButton: Int? = null
    private var pointerPosition: Position? = null
    private data class PatrolPress(val members: Set<String>, val append: Boolean, val cohortEscort: Boolean = false)
    private var patrolPress: PatrolPress? = null
    private data class TacticalTargetPress(
        val session: SandboxSession,
        val revision: Long,
        val members: Set<String>,
        val modeRevision: Long,
        val append: Boolean,
        val cohortEscort: Boolean,
        val isGuard: Boolean,
        val wardIdAtPress: String?,
    )
    private var tacticalPress: TacticalTargetPress? = null
    private data class CommandPress(val session: SandboxSession, val revision: Long, val members: Set<String>,
        val modeRevision: Long, val targetId: String?, val append: Boolean, val cohortEscort: Boolean = false)
    private var commandPress: CommandPress? = null
    private var pHeld = false
    private var aHeld = false
    private var gHeld = false
    private var upgradeHeld = false
    private val constructionHeld = mutableSetOf<Int>()
    var modeRevision: Long = 0L
        private set
    var constructionTypeId: String? = null
        private set
    private data class ConstructionOwner(val session: SandboxSession, val revision: Long, val members: Set<String>)
    private data class ConstructionPress(val owner: ConstructionOwner, val append: Boolean)
    private var constructionOwner: ConstructionOwner? = null
    private var constructionPress: ConstructionPress? = null
    private data class GroundActionOwner(val session: SandboxSession, val revision: Long, val members: Set<String>,
        val name: String, val attachment: Pair<String, String>?)
    private var groundActionOwner: GroundActionOwner? = null
    private var groundActionPress: GroundActionOwner? = null
    private fun ownsGroundAction(current: SandboxSession?): Boolean = groundActionOwner?.let { owner ->
        active() && current === owner.session && current.isOpen && current.selectionRevision == owner.revision &&
            current.selectedIds == owner.members && (
                if (owner.name == "transport-unload-target") current.canTargetUnload()
                else current.actionMenu.unitActions.any { it.name == owner.name && it.available && it.attachmentContext == owner.attachment }
            )
    } == true
    val groundActionName: String? get() {
        if (groundActionOwner != null && !ownsGroundAction(session())) endGroundAction()
        return groundActionOwner?.name
    }
    val groundActionPreview: GroundActionPreview? get() {
        val name = groundActionName ?: return null
        val ui = pointerPosition ?: return null
        val map = projection() ?: return null
        val world = (if (name == "blink") map.groundPoint(ui.x, ui.y) else map.toWorld(ui.x, ui.y)) ?: return null
        return session()?.previewGroundAction(name, world)
    }
    private fun ownsConstruction(current: SandboxSession?): Boolean {
        val owner = constructionOwner ?: return false
        return current === owner.session && current.isOpen && current.selectionRevision == owner.revision &&
            current.selectedIds == owner.members
    }
    private data class ReclaimOwner(val session: SandboxSession, val worker: String, val revision: Long, val repair: Boolean)
    private data class ReclaimPress(val owner: ReclaimOwner, val targetId: String?, val append: Boolean)
    private var reclaimOwner: ReclaimOwner? = null
    private var reclaimPress: ReclaimPress? = null
    private val maintenanceMode: Boolean
        get() {
            val owner = reclaimOwner ?: return false
            val current = session()
            if (!active() || current !== owner.session || !current.isOpen ||
                (if (owner.repair) !current.canRepair else (!current.canMaintain && !current.hasMaintainerInSelection())) ||
                current.selectedId != owner.worker || current.selectionRevision != owner.revision) endReclaim()
            return reclaimOwner != null
        }
    val reclaimMode: Boolean get() = maintenanceMode && reclaimOwner?.repair == false
    val repairMode: Boolean get() = maintenanceMode && reclaimOwner?.repair == true
    private fun maintenanceTargetAt(current: SandboxSession, world: Position): String? =
        if (reclaimOwner?.repair == true) current.repairTargetAt(world) else current.reclaimTargetAt(world)
    private fun submitMaintenance(current: SandboxSession, target: String, append: Boolean) =
        if (reclaimOwner?.repair == true) current.repair(target, append) else current.reclaim(target, append)
    val constructionPreview: ConstructionPreview?
        get() {
            val type = constructionTypeId ?: return null
            val current = session()
            if (!active() || !ownsConstruction(current)) { endConstruction(); return null }
            val ui = pointerPosition ?: return null
            val world = projection()?.toWorld(ui.x, ui.y) ?: return null
            return checkNotNull(current).previewConstruction(type, world)
        }
    var patrolMode = false
        private set
    var patrolPointCount = 0
        private set
    var attackMoveMode = false
        private set
        get() {
            if (field && (session()?.canAttackMove != true || !active())) endAttackMove()
            return field
        }
    var guardMode = false
        private set
        get() {
            if (field && (session()?.canGuard != true || !active())) endGuard()
            return field
        }
    internal val guardMoveModeForSync: Boolean get() = guardMode
    val box: Pair<Position, Position>? get() = gesture?.box.takeIf { sandboxPress == null }
    private class SandboxPickOwner(val session: SandboxSession, val mode: SandboxPick) {
        var submitted: SandboxCommandReceipt? = null
        val receipt: SandboxCommandReceipt? get() = submitted?.let { session.sandboxReceipt(it.sequence) ?: it }
    }
    private data class SandboxPress(val owner: SandboxPickOwner, val targetId: String?)
    private var sandboxPickOwner: SandboxPickOwner? = null
    private var sandboxPress: SandboxPress? = null
    internal val sandboxPick: SandboxPick? get() = currentSandboxPick()?.mode
    internal val sandboxPickFeedback: String? get() = currentSandboxPick()?.let { owner ->
        owner.receipt?.takeIf { it.sequence == owner.session.lastSandboxReceipt?.sequence }
            ?.let { owner.session.sandboxCommandFeedback }
    }
    internal val sandboxPickPreview: SandboxPickPreview? get() {
        val owner = currentSandboxPick() ?: return null
        val ui = pointerPosition ?: return null
        val world = projection()?.toWorld(ui.x, ui.y) ?: return null
        return SandboxPickPreview(ui, sandboxTarget(owner, world), owner.mode)
    }

    internal fun beginSandboxPick(mode: SandboxPick): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || touchControls || !current.canDeploy) return false
        cancel()
        sandboxPickOwner = SandboxPickOwner(current, mode)
        modeRevision++
        evidence.record("sandbox-pick-mode", mapOf("active" to true, "operation" to mode.action,
            "repeat" to ((mode as? SandboxPick.Spawn)?.repeat == true)))
        changed()
        return true
    }

    internal fun cancelSandboxPick(): Boolean {
        if (currentSandboxPick() == null) return false
        endSandboxPick()
        changed()
        return true
    }

    private fun currentSandboxPick(): SandboxPickOwner? {
        val owner = sandboxPickOwner ?: return null
        if (!active() || editing() || session() !== owner.session || !owner.session.canDeploy) {
            endSandboxPick()
            return null
        }
        if (owner.receipt?.status == SandboxCommandStatus.APPLIED && (owner.mode as? SandboxPick.Spawn)?.repeat != true) {
            endSandboxPick()
            return null
        }
        return owner
    }

    private fun endSandboxPick() {
        val owner = sandboxPickOwner ?: return
        sandboxPickOwner = null
        modeRevision++
        cancelGesture()
        evidence.record("sandbox-pick-mode", mapOf("active" to false, "operation" to owner.mode.action))
    }

    private fun sandboxTarget(owner: SandboxPickOwner, point: Position): String? =
        if (owner.mode is SandboxPick.Spawn) null
        else owner.session.sandboxPickTargetAt(point, requiresHealth = owner.mode is SandboxPick.Health)
    private val heldModifiers = mutableSetOf<Int>()
    private fun control() = pressed(Input.Keys.CONTROL_LEFT) || pressed(Input.Keys.CONTROL_RIGHT) ||
        Input.Keys.CONTROL_LEFT in heldModifiers || Input.Keys.CONTROL_RIGHT in heldModifiers
    private fun shift() = pressed(Input.Keys.SHIFT_LEFT) || pressed(Input.Keys.SHIFT_RIGHT) ||
        Input.Keys.SHIFT_LEFT in heldModifiers || Input.Keys.SHIFT_RIGHT in heldModifiers
    internal fun alt() = pressed(Input.Keys.ALT_LEFT) || pressed(Input.Keys.ALT_RIGHT) ||
        Input.Keys.ALT_LEFT in heldModifiers || Input.Keys.ALT_RIGHT in heldModifiers
    private fun mode() = when { control() -> SelectionMode.TOGGLE; shift() -> SelectionMode.ADD; else -> SelectionMode.REPLACE }
    private fun canTargetAt(x: Int, y: Int) = insideViewport(x, y) && battlefieldAt(x, y)

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!active() || pointer != 0 || !insideViewport(screenX, screenY)) return false
        if (button == Input.Buttons.RIGHT && cancelSandboxPick()) return true
        val pick = currentSandboxPick()
        val reclaimActive = maintenanceMode
        val groundActive = groundActionName != null
        if (ownerButton != null) return false
        val current = session() ?: return false
        val attackMoveActive = attackMoveMode
        val guardActive = guardMode
        if (reclaimActive && button == Input.Buttons.RIGHT) { endReclaim(); changed(); return true }
        if (constructionTypeId != null && button == Input.Buttons.RIGHT) { endConstruction(); changed(); return true }
        if (attackMoveActive && button == Input.Buttons.RIGHT) { endAttackMove(); changed(); return true }
        if (guardActive && button == Input.Buttons.RIGHT) { endGuard(); changed(); return true }
        if (patrolMode && button == Input.Buttons.RIGHT) { endPatrol(); changed(); return true }
        if (groundActive && button == Input.Buttons.RIGHT) { endGroundAction(); changed(); return true }
        val map = projection() ?: return false
        val ui = uiPoint(screenX, screenY) ?: return false
        if (groundActionName == "blink" && button == Input.Buttons.LEFT && map.groundPoint(ui.x, ui.y) != null) {
            pointerPosition = ui
            groundActionPress = groundActionOwner
            ownerButton = button
            changed()
            return true
        }
        val world = map.toWorld(ui.x, ui.y) ?: return false
        if (pick != null && button == Input.Buttons.LEFT) {
            if (!canTargetAt(screenX, screenY)) return false
            if (pick.receipt?.status == SandboxCommandStatus.QUEUED) return true
            val target = sandboxTarget(pick, world)
            sandboxPress = SandboxPress(pick, target)
            ownerButton = button
            pointerPosition = ui
            gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
            evidence.recordWhenEnabled("sandbox-pick-press") { mapOf("operation" to pick.mode.action,
                "point" to world.fields(), "targetUnitId" to target) }
            changed()
            return true
        }
        val kind = when (button) {
            Input.Buttons.LEFT -> MapButton.SELECT
            Input.Buttons.RIGHT -> MapButton.COMMAND
            Input.Buttons.MIDDLE -> if (!editing() && !touchControls) MapButton.PAN else return false
            else -> return false
        }
        pointerPosition = ui
        if (groundActive && button == Input.Buttons.LEFT) {
            groundActionPress = groundActionOwner
            ownerButton = button
            changed(); return true
        }
        val append = shift()
        evidence.recordWhenEnabled("pointer") { mapOf("screenX" to screenX, "screenY" to screenY,
            "uiX" to ui.x, "uiY" to ui.y, "world" to world.fields(), "button" to button,
            "selectionRevision" to current.selectionRevision, "selectionAtPress" to current.selectedIds.sorted(),
            "append" to append, "mode" to when {
                reclaimActive -> if (reclaimOwner?.repair == true) "repair" else "reclaim"
                constructionTypeId != null -> "construction"
                attackMoveActive -> "attack-move"
                guardActive -> "guard"
                patrolMode -> "patrol"
                kind == MapButton.COMMAND -> "command"
                kind == MapButton.PAN -> "pan"
                else -> "select"
            }, "typeId" to constructionTypeId, "targetUnitId" to current.commandTargetAt(world)) }
        if (reclaimActive && button == Input.Buttons.LEFT) {
            reclaimPress = ReclaimPress(checkNotNull(reclaimOwner), maintenanceTargetAt(current, world), append)
            ownerButton = button
            changed(); return true
        }
        if (constructionTypeId != null && button == Input.Buttons.LEFT) {
            if (!ownsConstruction(current)) { endConstruction(); changed(); return true }
            constructionPress = ConstructionPress(checkNotNull(constructionOwner), append)
            ownerButton = button
            changed(); return true
        }
        if (attackMoveActive && button == Input.Buttons.LEFT) {
            tacticalPress = TacticalTargetPress(
                session = current,
                revision = current.selectionRevision,
                members = current.selectedIds.toSet(),
                modeRevision = modeRevision,
                append = append,
                cohortEscort = alt(),
                isGuard = false,
                wardIdAtPress = null,
            )
            gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
            ownerButton = button
            changed(); return true
        }
        if (guardActive && button == Input.Buttons.LEFT) {
            tacticalPress = TacticalTargetPress(
                session = current,
                revision = current.selectionRevision,
                members = current.selectedIds.toSet(),
                modeRevision = modeRevision,
                append = append,
                cohortEscort = alt(),
                isGuard = true,
                wardIdAtPress = current.friendlyGuardTargetAt(world),
            )
            gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, MapButton.SELECT, SelectionMode.REPLACE, emptySet())) }
            ownerButton = button
            changed(); return true
        }
        if (patrolMode && button == Input.Buttons.LEFT) {
            patrolPress = PatrolPress(current.selectedIds.toSet(), patrolPointCount > 0 || append, cohortEscort = alt())
            ownerButton = button
            changed(); return true
        }
        if (touchControls) {
            if (button == Input.Buttons.LEFT) current.tap(world) else current.command(world)
            changed(); return true
        }
        if (kind == MapButton.COMMAND) commandPress = CommandPress(current, current.selectionRevision,
            current.selectedIds.toSet(), modeRevision, current.commandTargetAt(world), append, cohortEscort = alt())
        gesture = MapGesture(map).also { check(it.begin(ui.x, ui.y, kind, mode(), current.selectedIds)) }
        ownerButton = button
        changed()
        return true
    }
    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int): Boolean {
        if (pointer != 0 || ownerButton == null) return false
        if (!active() || (ownerButton == Input.Buttons.MIDDLE && editing())) { cancel(); return true }
        val ownsPoint = constructionPress != null || reclaimPress != null || commandPress != null ||
            groundActionPress != null || sandboxPress != null || tacticalPress != null || patrolPress != null
        if (ownsPoint && !canTargetAt(screenX, screenY)) { cancelGesture(); changed(); return true }
        val ui = uiPoint(screenX, screenY) ?: run {
            if (ownsPoint) cancelGesture()
            return true
        }
        if (ownsPoint && projection()?.toWorld(ui.x, ui.y) == null) {
            cancelGesture(); changed(); return true
        }
        val panning = ownerButton == Input.Buttons.MIDDLE && ui != pointerPosition
        if (panning) cameraTakeover("pan")
        pointerPosition = ui
        gesture?.drag(ui.x, ui.y)
        if (ownerButton == Input.Buttons.MIDDLE) recordCamera("pan")
        return true
    }
    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (reclaimOwner != null && !maintenanceMode) return false
        if (pointer != 0 || ownerButton != button) return false
        val current = session()
        val ui = uiPoint(screenX, screenY)
        if (!active() || current == null || ui == null) { cancel(); return true }
        sandboxPress?.let { press ->
            val click = gesture?.release(ui.x, ui.y) as? MapIntent.Click
            val activePick = currentSandboxPick()
            val point = click?.position?.takeIf { canTargetAt(screenX, screenY) && activePick === press.owner }
            val target = point?.let { sandboxTarget(press.owner, it) }
            val text = point?.takeIf { target == press.targetId }?.let { press.owner.mode.command(it, target) }
            val receipt = text?.let(current::submitSandboxCommand)
            if (receipt != null) press.owner.submitted = receipt
            evidence.recordWhenEnabled("sandbox-pick-release") { mapOf("operation" to press.owner.mode.action,
                "point" to point?.fields(), "targetAtPress" to press.targetId, "targetUnitId" to target,
                "requestSequence" to receipt?.sequence, "status" to receipt?.status?.name) }
            cancelGesture(); changed()
            return true
        }
        groundActionPress?.let { press ->
            val point = if (canTargetAt(screenX, screenY)) projection()?.let { map ->
                if (press.name == "blink") map.groundPoint(ui.x, ui.y) else map.toWorld(ui.x, ui.y)
            } else null
            if (point != null && groundActionOwner == press && ownsGroundAction(current)) {
                pointerPosition = ui
                val preview = current.previewGroundAction(press.name, point)
                if (preview?.valid == true) {
                    val result = if (press.name == "transport-unload-target") current.unloadAt(point)
                        else current.unitAction(press.name, target = point)
                    if (result is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted) endGroundAction()
                } else preview?.rejection?.let { reason ->
                    current.groundTargetRejected(reason)
                    evidence.record("ground-action-rejected", mapOf("actionName" to press.name,
                        "position" to point.fields(), "reason" to reason))
                }
            }
            cancelGesture(); changed(); return true
        }
        reclaimPress?.let { press ->
            val world = if (canTargetAt(screenX, screenY)) projection()?.toWorld(ui.x, ui.y) else null
            if (world != null && reclaimOwner == press.owner && current === press.owner.session &&
                (if (press.owner.repair) current.canRepair else current.canMaintain) &&
                current.selectedId == press.owner.worker && current.selectionRevision == press.owner.revision) {
                if (press.targetId == null) submitMaintenance(current, "", press.append)
                else if (maintenanceTargetAt(current, world) == press.targetId) {
                    submitMaintenance(current, press.targetId, press.append)
                    if ((current.lastCommandBatch?.added ?: 0) > 0) endReclaim()
                } else if (current.observation.units.none { it.unitId == press.targetId }) submitMaintenance(current, press.targetId, press.append)
            }
            cancelGesture(); changed(); return true
        }
        constructionPress?.let { press ->
            val world = if (canTargetAt(screenX, screenY)) projection()?.toWorld(ui.x, ui.y) else null
            val type = constructionTypeId
            pointerPosition = ui
            if (!ownsConstruction(current) || constructionOwner != press.owner) {
                endConstruction(); changed(); return true
            }
            if (world != null && type != null) {
                val members = press.owner.members
                current.build(type, world, press.append)
                val batch = current.lastCommandBatch
                val accepted = batch?.accepted ?: 0
                val added = batch?.added ?: 0
                evidence.recordWhenEnabled("construction-point") { mapOf("typeId" to type, "point" to world.fields(),
                    "append" to press.append, "members" to members.sorted(),
                    "selectionRevision" to press.owner.revision, "selectionAtPress" to members.sorted(), "accepted" to accepted,
                    "added" to added, "queueFull" to (batch?.queueFull ?: 0)) }
                if (added > 0 && !press.append) endConstruction()
                else { constructionPress = null; ownerButton = null }
            } else {
                constructionPress = null; ownerButton = null
            }
            changed(); return true
        }
        tacticalPress?.let { press ->
            val click = gesture?.release(ui.x, ui.y) as? MapIntent.Click
            val point = click?.position?.takeIf {
                canTargetAt(screenX, screenY) &&
                    current === press.session &&
                    current.isOpen &&
                    current.selectionRevision == press.revision &&
                    current.selectedIds == press.members &&
                    modeRevision == press.modeRevision &&
                    (if (press.isGuard) guardMode && current.canGuard else attackMoveMode && current.canAttackMove)
            }
            if (point != null) {
                if (press.isGuard) {
                    val wardNow = current.friendlyGuardTargetAt(point)
                    if (wardNow == press.wardIdAtPress) {
                        val res = if (wardNow != null) {
                            current.guard(targetUnitId = wardNow, append = press.append, cohortEscort = press.cohortEscort, members = press.members)
                        } else {
                            current.guard(targetPosition = point, append = press.append, cohortEscort = press.cohortEscort, members = press.members)
                        }
                        val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted) 1 else 0
                        if (acceptedCount > 0 && !press.append) endGuard()
                    }
                } else {
                    val res = current.attackMove(point, append = press.append, cohortEscort = press.cohortEscort, members = press.members)
                    val acceptedCount = current.lastCommandBatch?.accepted ?: if (res is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted) 1 else 0
                    if (acceptedCount > 0 && !press.append) endAttackMove()
                }
            }
            cancelGesture(); changed(); return true
        }
        patrolPress?.let { press ->
            val point = if (canTargetAt(screenX, screenY)) projection()?.toWorld(ui.x, ui.y) else null
            if (point != null && current.patrol(point, press.append, press.members, cohortEscort = press.cohortEscort) != null) {
                patrolPointCount++
                evidence.record("patrol-point", mapOf("point" to point.fields(), "append" to press.append,
                    "members" to press.members.sorted(), "pointCount" to patrolPointCount))
            }
            cancelGesture(); changed(); return true
        }
        val resumedPan = ownerButton == Input.Buttons.MIDDLE && ui != pointerPosition
        if (resumedPan) cameraTakeover("pan")
        val intent = gesture?.release(ui.x, ui.y)
        if (resumedPan) recordCamera("pan")
        when (intent) {
            is MapIntent.Click -> if (battlefieldAt(screenX, screenY)) current.select(intent.position, intent.mode) else Unit
            is MapIntent.Box -> current.selectBox(intent.start, intent.end, intent.mode, intent.selectionAtStart)
            is MapIntent.Command -> commandPress?.let { press ->
                if (canTargetAt(screenX, screenY) && current === press.session && current.isOpen &&
                    current.selectionRevision == press.revision && current.selectedIds == press.members &&
                    modeRevision == press.modeRevision && current.commandTargetAt(intent.position) == press.targetId)
                    current.command(intent.position, press.append, press.cohortEscort)
            }
            null -> Unit
        }
        evidence.record("map-release", mapOf("button" to button, "intent" to intent?.javaClass?.simpleName,
            "selectedIds" to current.selectedIds.toList()))
        cancelGesture(); changed(); return true
    }
    override fun mouseMoved(screenX: Int, screenY: Int): Boolean {
        pointerPosition = if (canTargetAt(screenX, screenY)) uiPoint(screenX, screenY) else null
        if (sandboxPickOwner != null) evidence.recordWhenEnabled("sandbox-pick-hover") {
            val preview = sandboxPickPreview
            mapOf("operation" to preview?.mode?.action, "cursor" to preview?.cursor?.fields(),
                "targetUnitId" to preview?.targetId)
        }
        return false
    }
    override fun scrolled(amountX: Float, amountY: Float): Boolean {
        if (!active() || editing() || touchControls || ownerButton != null) return false
        val map = projection() ?: return false
        val ui = pointerPosition ?: return false
        if (map.toWorld(ui.x, ui.y) == null) return false
        map.zoomAt(ui.x, ui.y, amountY.toDouble(), keepCenter = cameraFollowsUnit())
        recordCamera("zoom"); return true
    }
    override fun keyDown(keycode: Int): Boolean {
        if (keycode == Input.Keys.CONTROL_LEFT || keycode == Input.Keys.CONTROL_RIGHT ||
            keycode == Input.Keys.SHIFT_LEFT || keycode == Input.Keys.SHIFT_RIGHT ||
            keycode == Input.Keys.ALT_LEFT || keycode == Input.Keys.ALT_RIGHT
        ) {
            heldModifiers.add(keycode)
            return false
        }
        if (!active() || editing() || touchControls) return false
        val current = session() ?: return false
        if (keycode == Input.Keys.ESCAPE && cancelSandboxPick()) return true
        if (keycode == Input.Keys.ESCAPE && groundActionName != null) { endGroundAction(); changed(); return true }
        val buildType = when (keycode) {
            Input.Keys.X -> "c_turret_t1"
            Input.Keys.J -> "laserDefence"
            else -> null
        }
        if (buildType != null) {
            if (!constructionHeld.add(keycode)) return true
            if (control() || shift() || alt()) return false
            val action = current.constructionActions.firstOrNull { it.typeId == buildType } ?: return false
            return beginConstruction(action.typeId)
        }
        if (keycode == Input.Keys.U) {
            if (upgradeHeld) return true
            upgradeHeld = true
            if (control() || shift() || alt()) return false
            val action = current.actionMenu.upgrades.singleOrNull()
                ?.takeIf { it.kind == UpgradePresentationKind.ECONOMIC } ?: return false
            cancel()
            upgradeHeld = true
            current.upgrade(action.actionKey)
            changed()
            return true
        }
        if (keycode == Input.Keys.ESCAPE && maintenanceMode) { endReclaim(); changed(); return true }
        if (keycode == Input.Keys.ESCAPE && constructionTypeId != null) { endConstruction(); changed(); return true }
        if (keycode == Input.Keys.ESCAPE && attackMoveMode) { endAttackMove(); changed(); return true }
        if (keycode == Input.Keys.ESCAPE && guardMode) { endGuard(); changed(); return true }
        if (keycode == Input.Keys.A && !control() && current.canAttackMove) {
            if (aHeld) return true
            aHeld = true
            return beginAttackMove()
        }
        if (keycode == Input.Keys.P) {
            if (pHeld) return true
            pHeld = true
            return beginPatrol()
        }
        if (keycode == Input.Keys.ESCAPE && patrolMode) { endPatrol(); changed(); return true }
        val group = when (keycode) {
            Input.Keys.NUM_0 -> 0; Input.Keys.NUM_1 -> 1; Input.Keys.NUM_2 -> 2; Input.Keys.NUM_3 -> 3
            Input.Keys.NUM_4 -> 4; Input.Keys.NUM_5 -> 5; Input.Keys.NUM_6 -> 6; Input.Keys.NUM_7 -> 7
            Input.Keys.NUM_8 -> 8; Input.Keys.NUM_9 -> 9; else -> null
        }
        if (group != null) { group(group); return true }
        if (keycode == Input.Keys.S) { cancel(); current.stop(); changed(); return true }
        if (keycode == Input.Keys.G && !control() && current.canGuard) {
            if (gHeld) return true
            gHeld = true
            return beginGuard()
        }
        return false
    }
    override fun keyUp(keycode: Int): Boolean {
        if (keycode == Input.Keys.CONTROL_LEFT || keycode == Input.Keys.CONTROL_RIGHT ||
            keycode == Input.Keys.SHIFT_LEFT || keycode == Input.Keys.SHIFT_RIGHT ||
            keycode == Input.Keys.ALT_LEFT || keycode == Input.Keys.ALT_RIGHT
        ) {
            heldModifiers.remove(keycode)
            return false
        }
        if (keycode == Input.Keys.X || keycode == Input.Keys.J) return constructionHeld.remove(keycode)
        if (keycode == Input.Keys.U) {
            val held = upgradeHeld; upgradeHeld = false; return held
        }
        if (keycode == Input.Keys.A) {
            val held = aHeld; aHeld = false; return held
        }
        if (keycode == Input.Keys.G) {
            val held = gHeld; gHeld = false; return held
        }
        if (keycode != Input.Keys.P) return false
        val held = pHeld; pHeld = false; return held
    }
    fun beginAttackMove(): Boolean {
        if (!active() || editing() || session()?.canAttackMove != true) return false
        endSandboxPick()
        endReclaim()
        endGroundAction()
        endConstruction()
        endPatrol()
        endGuard()
        cancelGesture()
        attackMoveMode = true
        modeRevision++
        evidence.record("attack-move-mode", mapOf("active" to true))
        changed(); return true
    }
    fun beginGuard(): Boolean {
        if (!active() || editing() || session()?.canGuard != true) return false
        endSandboxPick()
        endReclaim()
        endGroundAction()
        endConstruction()
        endPatrol()
        endAttackMove()
        cancelGesture()
        guardMode = true
        modeRevision++
        evidence.record("guard-mode", mapOf("active" to true))
        changed(); return true
    }
    fun beginPatrol(): Boolean {
        if (!active() || editing() || session()?.canPatrol != true) return false
        endSandboxPick()
        endReclaim()
        endGroundAction()
        endConstruction()
        endAttackMove()
        endGuard()
        cancelGesture(); patrolMode = true; patrolPointCount = 0
        modeRevision++
        evidence.record("patrol-mode", mapOf("active" to true, "pointCount" to 0))
        changed(); return true
    }
    fun beginConstruction(typeId: String): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || current.constructionActions.none { it.typeId == typeId }) return false
        endSandboxPick()
        endReclaim()
        endGroundAction()
        endPatrol()
        endAttackMove()
        endGuard()
        constructionTypeId = typeId
        modeRevision++
        constructionOwner = ConstructionOwner(current, current.selectionRevision, current.selectedIds.toSet())
        evidence.recordWhenEnabled("construction-mode") { mapOf("active" to true, "typeId" to typeId,
            "members" to current.selectedIds.sorted(), "selectionRevision" to current.selectionRevision,
            "selectionAtPress" to current.selectedIds.sorted()) }
        changed(); return true
    }
    fun beginReclaim(): Boolean = beginMaintenance(false)
    fun beginRepair(): Boolean = beginMaintenance(true)
    private fun beginMaintenance(repair: Boolean): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen ||
            (if (repair) !current.canRepair else (!current.canMaintain && !current.hasMaintainerInSelection()))) return false
        endSandboxPick()
        endReclaim(); endConstruction(); endPatrol(); endAttackMove(); endGuard(); endGroundAction(); cancelGesture()
        reclaimOwner = ReclaimOwner(current, checkNotNull(current.selectedId), current.selectionRevision, repair)
        modeRevision++
        evidence.record(if (repair) "repair-mode" else "reclaim-mode", mapOf("active" to true))
        changed(); return true
    }
    private fun endReclaim() {
        if (reclaimOwner != null) modeRevision++
        if (reclaimOwner != null) evidence.record(if (reclaimOwner?.repair == true) "repair-mode" else "reclaim-mode", mapOf("active" to false))
        reclaimOwner = null
        cancelGesture()
    }
    fun beginGroundAction(name: String): Boolean {
        val current = session() ?: return false
        if (!active() || editing() || !current.isOpen) return false
        val attachmentContext: Pair<String, String>? = if (name == "transport-unload-target") {
            if (!current.canTargetUnload()) return false
            null
        } else {
            val action = current.actionMenu.unitActions.singleOrNull {
                it.name == name && it.available && it.groundTargeted
            } ?: return false
            action.attachmentContext
        }
        cancel()
        groundActionOwner = GroundActionOwner(current, current.selectionRevision, current.selectedIds.toSet(), name,
            attachmentContext)
        modeRevision++
        evidence.record("ground-action-mode", mapOf("active" to true, "actionName" to name))
        changed(); return true
    }
    private fun endGroundAction() {
        if (groundActionOwner != null) {
            modeRevision++
            evidence.record("ground-action-mode", mapOf("active" to false, "actionName" to groundActionOwner?.name))
        }
        groundActionOwner = null
        cancelGesture()
    }
    private fun endConstruction() {
        if (constructionTypeId != null) modeRevision++
        if (constructionTypeId != null) evidence.recordWhenEnabled("construction-mode") { mapOf("active" to false) }
        cancelGesture()
        constructionTypeId = null; constructionOwner = null
    }
    fun cancelAttackMove() {
        if (!attackMoveMode) return
        endAttackMove()
        changed()
    }
    fun cancelGuard() {
        if (!guardMode) return
        endGuard()
        changed()
    }
    fun cancelPatrol() {
        if (!patrolMode) return
        endPatrol()
        changed()
    }
    private fun endAttackMove() {
        if (attackMoveMode) {
            modeRevision++
            evidence.record("attack-move-mode", mapOf("active" to false))
        }
        cancelGesture()
        attackMoveMode = false
    }
    private fun endGuard() {
        if (guardMode) {
            modeRevision++
            evidence.record("guard-mode", mapOf("active" to false))
        }
        cancelGesture()
        guardMode = false
    }
    private fun endPatrol() {
        if (patrolMode) modeRevision++
        cancelGesture()
        if (patrolMode) evidence.record("patrol-mode", mapOf("active" to false, "pointCount" to patrolPointCount))
        patrolMode = false; patrolPointCount = 0
    }
    fun group(index: Int) {
        if (!active() || editing()) return
        val current = session() ?: return
        val previousSelection = current.selectedIds.toSet()
        if (control()) current.saveGroup(index) else current.recallGroup(index, shift())?.let {
            projection()?.let { map ->
                cameraTakeover("group")
                map.centerOn(it)
                recordCamera("group")
            }
        }
        if (current.selectedIds != previousSelection) { endConstruction(); endReclaim(); endAttackMove(); endGuard(); endGroundAction() }
        changed()
    }
    private fun recordCamera(reason: String) {
        val map = projection() ?: return
        evidence.record("camera", mapOf("reason" to reason, "center" to map.camera.center.fields(), "zoom" to map.camera.zoom))
    }
    private fun cancelGesture() {
        gesture?.cancel(); gesture = null; patrolPress = null; tacticalPress = null; commandPress = null; constructionPress = null; reclaimPress = null; groundActionPress = null; sandboxPress = null; ownerButton = null; pointerPosition = null
    }
    fun cancel() { endConstruction(); endAttackMove(); endGuard(); endPatrol(); endReclaim(); endGroundAction(); endSandboxPick(); pHeld = false; aHeld = false; gHeld = false; upgradeHeld = false; constructionHeld.clear(); heldModifiers.clear() }
}
