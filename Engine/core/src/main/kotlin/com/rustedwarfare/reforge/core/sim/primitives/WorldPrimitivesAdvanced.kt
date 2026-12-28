package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.OfflineCameraCue
import com.rustedwarfare.reforge.core.sim.OfflineCameraMotion
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.economy.MatchRuleOutcomeHelper
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import com.rustedwarfare.reforge.core.sim.tactics.AuthoritativeOrderBridge

/**
 * Execution handlers for `ENG-P040-002` extended WorldPrimitives (`order`, `ally`, `rule`,
 * `tile set`, `camera`, `msg`, `objective`, `outcome`), keeping [WorldPrimitives] compact.
 */
internal object WorldPrimitivesAdvanced {
    fun executeTeamTag(
        context: SimulationContext, command: WorldPrimitiveCommand.TeamTag, stepIndex: Long,
    ): WorldPrimitiveReceipt {
        if (context.rootScenario?.players?.none { it.playerId == command.playerId } != false) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-owner")
        }
        val state = context.currentStepState
        val bus = state.modBus ?: com.rustedwarfare.reforge.core.sim.runtime.ModEventActionBus().also { state.modBus = it }
        val tags = bus.teamTags.getOrPut(command.playerId) { sortedSetOf() }
        if (command.add) tags.add(command.tag) else tags.remove(command.tag)
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeOrder(
        context: SimulationContext,
        command: WorldPrimitiveCommand.Order,
        stepIndex: Long,
        defaultSubWorldId: String?,
    ): WorldPrimitiveReceipt =
        AuthoritativeOrderBridge.executeOrder(context, command, defaultSubWorldId, stepIndex)

    internal fun reconcileTeams(
        s: StepState,
        root: com.rustedwarfare.reforge.core.sim.Scenario,
        rules: DynamicMatchRulesState,
        teamByPlayer: Map<String, String> = rules.resolveEffectivePlayers(root.players).associate {
            it.playerId to (it.teamId ?: it.playerId)
        },
    ) {
        s.spatialIndex.teamByPlayerId = teamByPlayer
        for (u in s.units.values) {
            u.ownerTeamResolved = false
            u.ownerTeamId = null
            u.attackCommand?.targetUnitId?.let { tid ->
                val target = s.units[tid]
                if (target != null && rules.areAllies(root, u.ownerPlayerId, target.ownerPlayerId)) {
                    u.attackCommand = null
                }
            }
            u.tacticalCombatTargetId?.let { tid ->
                val target = s.units[tid]
                if (target != null && rules.areAllies(root, u.ownerPlayerId, target.ownerPlayerId)) {
                    u.tacticalCombatTargetId = null
                }
            }
            u.primaryCombatTargetId?.let { tid ->
                val target = s.units[tid]
                if (target != null && rules.areAllies(root, u.ownerPlayerId, target.ownerPlayerId)) {
                    u.primaryCombatTargetId = null
                }
            }
        }
        // Keep both the authorized views and their sources for a potentially sleeping
        // stage. The vision pass compares effective players before reusing old coverage.
    }

    fun executeAlly(
        context: SimulationContext,
        command: WorldPrimitiveCommand.Ally,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "closed")
        val state = context.currentStepState
        val rules = state.ensureMutableDynamicRules()
        if (!rules.setAlliance(root.players, command.targetA, command.targetB, command.allied)) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-alliance-target")
        }
        // Synchronize sub-world Scenario views with updated effective player teams, refresh
        // WorldSpatialIndex team map, invalidate MutableUnit cached ownerTeamResolved, and clear
        // weapon target locks against newly allied units.
        context.subWorldCoordinator.syncViewsWithCurrentState()
        val effectivePlayers = rules.resolveEffectivePlayers(root.players)
        val teamByPlayer = effectivePlayers.associate { it.playerId to (it.teamId ?: it.playerId) }
        val updatedTeamMap = effectivePlayers.associate { it.playerId to it.teamId }

        val swMap = state.subWorlds
        if (swMap == null) {
            reconcileTeams(state, root, rules, teamByPlayer)
        } else {
            SubWorldStateMount.syncMounted(state)
            for (slot in swMap.values) {
                if (!slot.sharedDormant && !slot.frozen) {
                    reconcileTeams(slot.state, root, rules, teamByPlayer)
                }
            }
            SubWorldStateMount.mountInto(state, checkNotNull(swMap[state.activeSubWorldId]))
        }
        // Refresh participant team keys inside MatchRuntimeState if present.
        state.matchRuntime?.participants?.forEach { (pid, stats) ->
            val nextTeam = updatedTeamMap[pid]
            val p = effectivePlayers.firstOrNull { it.playerId == pid }
            if (p != null && stats.teamId != nextTeam) {
                // Keep stats record updated via replacement to reflect dynamic alliance.
                val updated = stats.copy()
                state.matchRuntime?.participants?.set(
                    pid,
                    com.rustedwarfare.reforge.core.sim.economy.MutablePlayerMatchStats(
                        playerId = pid,
                        teamId = nextTeam,
                        normalizedTeamKey = com.rustedwarfare.reforge.core.sim.economy.MatchRuleEngine.normalizedTeamKey(p),
                        status = updated.status,
                        eliminationReason = updated.eliminationReason,
                        eliminatedAtStep = updated.eliminatedAtStep,
                        unitsProduced = updated.unitsProduced,
                        buildingsConstructed = updated.buildingsConstructed,
                        unitsKilled = updated.unitsKilled,
                        unitsLost = updated.unitsLost,
                        totalIncomeCredits = updated.totalIncomeCredits,
                    ),
                )
            }
        }
        state.pendingEvents += Event("diplomacy-changed", "${command.targetA}:${command.targetB}:${if (command.allied) "allied" else "hostile"}")
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeRuleDisableAi(
        context: SimulationContext,
        command: WorldPrimitiveCommand.RuleDisableAi,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "closed")
        if (command.playerOrAll != "*" && !command.playerOrAll.equals("all", ignoreCase = true) &&
            root.players.none { it.playerId == command.playerOrAll }
        ) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-owner")
        }
        context.currentStepState.ensureMutableDynamicRules().setDisableAi(command.playerOrAll, command.disabled)
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeRuleForbidBuild(
        context: SimulationContext,
        command: WorldPrimitiveCommand.RuleForbidBuild,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "closed")
        if (command.scopePlayerId != null && command.scopePlayerId != "*" &&
            root.players.none { it.playerId == command.scopePlayerId }
        ) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-owner")
        }
        if (command.operation != ForbidBuildOperation.CLEAR &&
            command.typeId != null && command.typeId !in root.unitDefinitions
        ) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-type")
        }
        context.currentStepState.ensureMutableDynamicRules()
            .setForbidBuild(command.operation, command.scopePlayerId, command.typeId)
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeTileSet(
        context: SimulationContext,
        command: WorldPrimitiveCommand.TileSet,
        stepIndex: Long,
        defaultSubWorldId: String?,
    ): WorldPrimitiveReceipt {
        val res = TileDeltaRuntime.resolveCommand(context, command, defaultSubWorldId)
        val pending = res.pending
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = res.errorCode ?: "invalid-tile-spec")
        if (context.currentStepState.subWorlds?.get(pending.worldId)?.frozen == true) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "inactive-sub-world")
        }
        val conflictErr = TileDeltaRuntime.canApplyWithoutConflict(context, pending)
        if (conflictErr != null) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = conflictErr)
        }
        context.currentStepState.pendingTileMutations.add(pending)
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeCamera(
        context: SimulationContext,
        command: WorldPrimitiveCommand.Camera,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "closed")
        val fallbackWid = defaultSubWorldId ?: root.defaultWorldId

        val motion: OfflineCameraMotion = when (command.kind) {
            CameraCommandKind.ACTIVATE -> {
                val ref = (command.target as? CameraTargetSpec.AnchorObject)?.ref
                    ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-camera-target")
                val resolved = when (val r = WorldTargetSelector.resolveMapObject(root, ref, fallbackWid)) {
                    is MapObjectResolveResult.Error ->
                        return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = r.code)
                    is MapObjectResolveResult.Found -> r.resolved
                }
                if (resolved.definition.kind != MapObjectKind.CAMERA) {
                    return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "not-a-camera-object")
                }
                val c = resolved.definition.shape.center()
                val center = Position(c.x, c.y)
                val props = resolved.definition.props
                fun propAsDouble(v: com.rustedwarfare.reforge.core.content.MapObjectPropValue?): Double? = when (v) {
                    is com.rustedwarfare.reforge.core.content.MapObjectPropValue.NumberValue -> v.value.takeIf { it.isFinite() }
                    is com.rustedwarfare.reforge.core.content.MapObjectPropValue.StringValue -> v.value.toDoubleOrNull()?.takeIf { it.isFinite() }
                    else -> null
                }
                val propZoom = command.zoom ?: propAsDouble(props["zoom"])?.takeIf { it > 0.0 }
                val propTicks = (propAsDouble(props["transitionTicks"])
                    ?: propAsDouble(props["durationTicks"])
                    ?: propAsDouble(props["transition_ticks"]))?.toInt() ?: 0
                if (propTicks > 0) {
                    OfflineCameraMotion.Pan(center = center, durationTicks = propTicks, worldId = resolved.worldId, zoom = propZoom)
                } else {
                    OfflineCameraMotion.Locate(center = center, worldId = resolved.worldId, zoom = propZoom)
                }
            }
            CameraCommandKind.FOLLOW -> {
                val unitSpec = (command.target as? CameraTargetSpec.UnitTarget)?.target
                    ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-camera-target")
                val resolved = when (val r = WorldTargetSelector.resolveTargetSpec(
                    state = context.currentStepState,
                    rootScenario = root,
                    spec = unitSpec,
                    defaultWorldId = fallbackWid,
                    randomSource = randomSource,
                )) {
                    is SelectorResolveResult.Error ->
                        return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = r.code)
                    is SelectorResolveResult.Matched -> r.entities
                }
                val picked = resolved.firstOrNull { it.unit.alive }
                    ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-target-unit")
                OfflineCameraMotion.Follow(unitId = picked.unit.unitId, worldId = picked.worldId, zoom = command.zoom)
            }
            CameraCommandKind.LOCATE, CameraCommandKind.PAN -> {
                val (wid, pt) = when (val t = command.target) {
                    is CameraTargetSpec.Coordinates -> {
                        val w = t.worldId ?: fallbackWid
                        val sub = root.subWorld(w)
                            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-sub-world")
                        val mw = sub.map.widthTiles.toDouble() * sub.map.tileWidth
                        val mh = sub.map.heightTiles.toDouble() * sub.map.tileHeight
                        if (!MapBounds.contains(mw, mh, t.position, 0.0)) {
                            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "camera-out-of-bounds")
                        }
                        w to t.position
                    }
                    is CameraTargetSpec.AnchorObject -> {
                        when (val r = WorldTargetSelector.resolveMapObject(root, t.ref, fallbackWid)) {
                            is MapObjectResolveResult.Error ->
                                return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = r.code)
                            is MapObjectResolveResult.Found -> {
                                val c = r.resolved.definition.shape.center()
                                r.resolved.worldId to Position(c.x, c.y)
                            }
                        }
                    }
                    is CameraTargetSpec.UnitTarget ->
                        return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-camera-target")
                }
                if (command.kind == CameraCommandKind.LOCATE) {
                    OfflineCameraMotion.Locate(center = pt, worldId = wid, zoom = command.zoom)
                } else {
                    OfflineCameraMotion.Pan(center = pt, durationTicks = command.durationTicks.coerceAtLeast(1), worldId = wid, zoom = command.zoom)
                }
            }
        }

        val state = context.currentStepState
        val rules = state.dynamicRules
        val recipients = root.players.filter { p ->
            !NeutralSeats.isAnyNeutral(p.playerId) && rules.matchesAudience(root, command.audience, p.playerId)
        }
        val target = when (motion) {
            is OfflineCameraMotion.Follow -> motion.worldId
            is OfflineCameraMotion.Locate -> motion.worldId
            is OfflineCameraMotion.Pan -> motion.worldId
            OfflineCameraMotion.TargetUnavailable -> null
        }
        if (target != null && root.isMultiWorld) {
            if (state.subWorlds?.get(target)?.frozen == true) {
                return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "inactive-sub-world")
            }
            val grant = WorldPrimitiveCommand.WorldControl("allow", listOf(target), command.audience)
            val result = SubWorldLifecycleManager.execute(context, grant, stepIndex)
            if (result.status != SandboxCommandStatus.APPLIED) return result.copy(command = command)
        }
        for (p in recipients) {
            state.appendRuntimeCameraCue(OfflineCameraCue(stepIndex, p.playerId, motion))
        }
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeMessage(
        context: SimulationContext,
        command: WorldPrimitiveCommand.Message,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val state = context.currentStepState
        val msg = state.ensureMutableDynamicRules().allocateMessage(
            stepIndex = stepIndex,
            channel = command.channel,
            text = command.text,
            durationTicks = command.durationTicks,
            audience = command.audience,
            preParsedSpans = command.preParsedSpans,
        )
        state.appendAuthoritativeMessage(msg)
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeObjective(
        context: SimulationContext,
        command: WorldPrimitiveCommand.Objective,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val rules = context.currentStepState.ensureMutableDynamicRules()
        if (command.clear) {
            rules.clearObjective(command.id)
        } else {
            val status = command.status
                ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-objective-status")
            val text = command.text
                ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "missing-argument")
            rules.setObjective(command.id, status, text, command.preParsedSpans)
        }
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeOutcome(
        context: SimulationContext,
        command: WorldPrimitiveCommand.Outcome,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "closed")
        val ok = MatchRuleOutcomeHelper.forceOutcome(
            state = context.currentStepState,
            scenario = root,
            kind = command.kind,
            targetSpec = command.target,
            stepIndex = stepIndex,
            simTime = context.currentStepState.simulationTime,
        )
        return if (ok) {
            WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
        } else {
            WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-outcome-target")
        }
    }

    fun executeWorldTextSet(
        context: SimulationContext,
        command: WorldPrimitiveCommand.WorldTextSet,
        stepIndex: Long,
        defaultSubWorldId: String?,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "closed")
        val fallbackWid = defaultSubWorldId ?: root.defaultWorldId
        val (worldId, position) = when (val t = command.target) {
            is WorldTextTargetSpec.AnchorObject -> {
                when (val r = WorldTargetSelector.resolveMapObject(root, t.ref, fallbackWid)) {
                    is MapObjectResolveResult.Error ->
                        return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = r.code)
                    is MapObjectResolveResult.Found -> {
                        val c = r.resolved.definition.shape.center()
                        r.resolved.worldId to Position(c.x, c.y)
                    }
                }
            }
            is WorldTextTargetSpec.Coordinates -> {
                val wid = t.worldId ?: fallbackWid
                val sw = root.subWorld(wid)
                    ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-sub-world")
                val mw = sw.map.widthTiles.toDouble() * sw.map.tileWidth
                val mh = sw.map.heightTiles.toDouble() * sw.map.tileHeight
                if (!MapBounds.contains(mw, mh, t.position, 0.0)) {
                    return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "text-out-of-bounds")
                }
                wid to t.position
            }
        }
        val colorRgb = command.colorSpec?.let { spec ->
            com.rustedwarfare.reforge.core.sim.text.RichTextParser.parseColorSpec(spec)
                ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-text-color")
        }
        if (!command.scale.isFinite() || command.scale <= 0.0) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-text-scale")
        }
        if (!command.offsetY.isFinite()) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-number")
        }
        val clampedScale = command.scale.coerceIn(
            com.rustedwarfare.reforge.core.sim.text.TextDisplayLimits.MIN_WORLD_SCALE,
            com.rustedwarfare.reforge.core.sim.text.TextDisplayLimits.MAX_WORLD_SCALE,
        )
        val entry = com.rustedwarfare.reforge.core.sim.text.WorldTextEntry(
            id = command.id,
            position = position,
            rawText = command.text,
            spans = command.preParsedSpans ?: com.rustedwarfare.reforge.core.sim.text.RichTextParser.parseLenient(command.text),
            visibility = command.visibility,
            colorRgb = colorRgb,
            scale = clampedScale,
            offsetY = command.offsetY,
        )
        val map = context.subWorldCoordinator.scenarioViewFor(worldId).map
        val state = context.currentStepState
        if (state.subWorlds?.get(worldId)?.frozen == true) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "inactive-sub-world")
        }
        com.rustedwarfare.reforge.core.sim.runtime.MarkerDisplayState.prune(state, stepIndex)
        val existing = state.dynamicRules.worldTextTableFor(worldId).effectiveEntries(map)
        if (existing.none { it.id == entry.id } &&
            existing.size + state.displays.count { it.world == worldId && it.text } >= 256) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "world-text-limit")
        }
        val err = state.ensureMutableDynamicRules().putWorldText(worldId, entry, map)
        return if (err != null) {
            WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = err)
        } else {
            WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
        }
    }

    fun executeWorldTextClear(
        context: SimulationContext,
        command: WorldPrimitiveCommand.WorldTextClear,
        stepIndex: Long,
        defaultSubWorldId: String?,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "closed")
        val wid = command.worldId ?: defaultSubWorldId ?: root.defaultWorldId
        if (root.subWorld(wid) == null) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "unknown-sub-world")
        }
        val map = context.subWorldCoordinator.scenarioViewFor(wid).map
        context.currentStepState.ensureMutableDynamicRules().clearWorldText(wid, command.idOrWildcard, map)
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }

    fun executeScreenTextSet(
        context: SimulationContext,
        command: WorldPrimitiveCommand.ScreenTextSet,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val colorRgb = command.colorSpec?.let { spec ->
            com.rustedwarfare.reforge.core.sim.text.RichTextParser.parseColorSpec(spec)
                ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-text-color")
        }
        val entry = com.rustedwarfare.reforge.core.sim.text.ScreenTextEntry(
            id = command.id,
            anchor = command.anchor,
            rawText = command.text,
            spans = command.preParsedSpans ?: com.rustedwarfare.reforge.core.sim.text.RichTextParser.parseLenient(command.text),
            audience = command.audience,
            colorRgb = colorRgb,
            priority = command.priority,
        )
        val err = context.currentStepState.ensureMutableDynamicRules().putScreenText(entry)
        return if (err != null) {
            WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = err)
        } else {
            WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
        }
    }

    fun executeScreenTextClear(
        context: SimulationContext,
        command: WorldPrimitiveCommand.ScreenTextClear,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        context.currentStepState.ensureMutableDynamicRules().clearScreenText(command.idOrWildcard)
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command, stepIndex)
    }
}
