package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.PlayableZoneMask
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AttackAction
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointReader
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointWriter
import com.rustedwarfare.reforge.core.sim.checkpoint.readWorld
import com.rustedwarfare.reforge.core.sim.checkpoint.writeWorld
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CombatTestContent
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandRequest
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioSubWorld
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.executePrimitiveTextFromScript
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EngP040001WorldPrimitivesAndNeutralTest {

    private fun openMap(
        w: Int = 40,
        h: Int = 30,
        objects: List<MapObjectDefinition> = emptyList(),
        playableMask: PlayableZoneMask? = null,
    ): MapDefinition = MapDefinition(
        widthTiles = w,
        heightTiles = h,
        tileWidth = 20,
        tileHeight = 20,
        tileSets = emptyList(),
        groundGids = IntArray(w * h) { 1 },
        blocking = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        mapObjects = objects,
        playableZoneMaskOverride = playableMask,
    )

    private fun multiWorldScenario(): Scenario {
        val base = CombatTestContent.scenario()
        val zoneA = MapObjectDefinition(
            uid = 1,
            name = "zoneA",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(40.0, 40.0, 200.0, 200.0),
        )
        val zoneB = MapObjectDefinition(
            uid = 2,
            name = "zoneB",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(300.0, 40.0, 200.0, 200.0),
        )
        val lockedZone = MapObjectDefinition(
            uid = 3,
            name = "lockedZone",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(560.0, 40.0, 200.0, 200.0),
        )
        val activeOnly = PlayableZoneMask.fromBooleanArray(
            40,
            30,
            PlayableZoneMask.rasterizeShape(MapObjectShape.Rect(0.0, 0.0, 540.0, 600.0), 40, 30, 20, 20),
        )
        val mainMap = openMap(objects = listOf(zoneA, zoneB, lockedZone), playableMask = activeOnly)
        val caveLanding = MapObjectDefinition(
            uid = 10,
            name = "caveLanding",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(100.0, 100.0, 160.0, 160.0),
        )
        val caveMap = openMap(objects = listOf(caveLanding))
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val spawns = listOf(
            UnitSpawn("u1", "p1", "c_tank", Position(100.0, 100.0), 0.0, worldId = "main"),
            UnitSpawn("u2", "p1", "c_tank", Position(180.0, 100.0), 0.0, worldId = "main"),
            UnitSpawn("u3", "p2", "c_tank", Position(140.0, 160.0), 180.0, worldId = "main"),
            UnitSpawn("uDormant", "p2", "c_tank", Position(620.0, 120.0), 180.0, worldId = "main"),
            UnitSpawn("uCave", "p1", "c_tank", Position(140.0, 140.0), 0.0, worldId = "cave"),
        )
        return base.copy(
            map = mainMap,
            players = players,
            units = spawns,
            combatContract = CombatContract(
                worldSeed = 777,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("u1" to 1L, "u2" to 2L, "u3" to 3L, "uDormant" to 4L, "uCave" to 5L),
                nextObjectId = 100L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 1000L)),
            subWorlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("cave", caveMap, wakeOnEnter = false),
            ),
            defaultWorldId = "main",
        )
    }

    @Test
    fun one_core_dual_shell_records_console_commands_and_exempts_script_primitives_from_replay() {
        val scene = multiWorldScenario()
        val hostDisabled = OfflineSandboxHost(scene, deploymentEnabled = false, generation = 1L)
        hostDisabled.use { host ->
            val rejected = host.submit(SandboxCommandRequest(1L, host.context.world, 1L, "/spawn c_tank 120 120 p1"))
            assertEquals(SandboxCommandStatus.REJECTED, rejected.status)
            assertEquals("deployment-disabled", rejected.code)
        }

        val hostEnabled = OfflineSandboxHost(scene, deploymentEnabled = true, generation = 1L)
        hostEnabled.use { host ->
            val recorder = ReplayRecorder(
                host = host,
                identity = ReplayIdentity("v0.11.8", "a".repeat(64), "test-map"),
            )
            // 1. Console shell command -> recorded into ReplayRecorder
            val consoleReceipt = host.submit(SandboxCommandRequest(1L, host.context.world, 1L, "/tag add u1 vip"))
            assertEquals(SandboxCommandStatus.QUEUED, consoleReceipt.status)
            host.advance(Step(0L, 1.0, "sim-tick"))
            val tapeAfterConsole = recorder.snapshot()
            assertEquals(1, tapeAfterConsole.frames.count { it.kind == "sandbox" }, "Console shell must record external sandbox command")

            // 2. Script shell direct WorldPrimitives call -> 0 additional external action frames
            val scriptSpawn = host.context.executePrimitiveTextFromScript(
                "spawn c_tank @zoneA p1 hp_ratio=0.5 tag=alpha,beta",
            )
            assertEquals(SandboxCommandStatus.APPLIED, scriptSpawn.status)
            val spawnedId = assertNotNull(scriptSpawn.unitId)
            val scriptTag = host.context.executePrimitiveTextFromScript("tag add $spawnedId gamma")
            assertEquals(SandboxCommandStatus.APPLIED, scriptTag.status)
            host.advance(Step(1L, 1.0, "sim-tick"))

            val tapeAfterScript = recorder.snapshot()
            assertEquals(
                1,
                tapeAfterScript.frames.count { it.kind == "sandbox" },
                "Script-shell WorldPrimitives execution must emit 0 external replay sandbox frames",
            )
            assertEquals(1, tapeAfterScript.frames.size, "Script-shell must emit 0 extra replay frames")
            assertTrue(host.context.currentStepState.scriptSidecar.hasTag(spawnedId, "alpha"))
            assertTrue(host.context.currentStepState.scriptSidecar.hasTag(spawnedId, "gamma"))

            // 3. Read-only replay mode rejects OfflineSandboxHost.submit with replay-readonly
            host.context.isReplayWorld = true
            val replayRejected = host.submit(SandboxCommandRequest(2L, host.context.world, 1L, "/tag add u1 blocked"))
            assertEquals(SandboxCommandStatus.REJECTED, replayRejected.status)
            assertEquals("replay-readonly", replayRejected.code)
        }
    }

    @Test
    fun deterministic_selector_filtering_sorting_tp_and_dynamic_protect_remove() {
        val scene = multiWorldScenario()
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Sidecar stays EMPTY with zero heap allocation when no tags/groups are added
            assertSame(UnitScriptSidecar.EMPTY, ctx.currentStepState.scriptSidecar)

            // Tag u1 and u2, damage u2 so lowest_hp picks u2 first
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("tag add u1 squad").status)
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("tag add u2 squad").status)
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("damage u2 100").status)

            // Dormant unit uDormant must NEVER be matched by @e[world=main]
            val allMain = WorldTargetSelector.select(
                ctx.currentStepState,
                checkNotNull(ctx.rootScenario),
                EntitySelector(worldId = "main", sort = SelectorSort.BIRTH),
                "main",
            )
            val mainIds = assertIs<SelectorResolveResult.Matched>(allMain).entities.map { it.unit.unitId }
            assertEquals(listOf("u1", "u2", "u3"), mainIds, "Dormant uDormant must be excluded and order must follow birth")

            // Cross-world wildcard selection matches both main and cave active units
            val allWorlds = WorldTargetSelector.select(
                ctx.currentStepState,
                checkNotNull(ctx.rootScenario),
                EntitySelector(worldId = "*", owner = "p1", sort = SelectorSort.BIRTH),
                "main",
            )
            assertEquals(listOf("u1", "u2", "uCave"), assertIs<SelectorResolveResult.Matched>(allWorlds).entities.map { it.unit.unitId })

            // lowest_hp + limit=1 picks damaged u2 deterministically
            val lowest = WorldTargetSelector.select(
                ctx.currentStepState,
                checkNotNull(ctx.rootScenario),
                EntitySelector(worldId = "main", inObject = MapObjectRef(null, "zoneA"), owner = "p1", tags = listOf("squad"), sort = SelectorSort.LOWEST_HP, limit = 1),
                "main",
            )
            assertEquals(listOf("u2"), assertIs<SelectorResolveResult.Matched>(lowest).entities.map { it.unit.unitId })

            // nearest vs furthest relative to explicit reference point (90, 100)
            val nearest = WorldTargetSelector.select(
                ctx.currentStepState,
                checkNotNull(ctx.rootScenario),
                EntitySelector(worldId = "main", inObject = MapObjectRef(null, "zoneA"), owner = "p1", sort = SelectorSort.NEAREST, referencePosition = Position(90.0, 100.0)),
                "main",
            )
            val furthest = WorldTargetSelector.select(
                ctx.currentStepState,
                checkNotNull(ctx.rootScenario),
                EntitySelector(worldId = "main", inObject = MapObjectRef(null, "zoneA"), owner = "p1", sort = SelectorSort.FURTHEST, referencePosition = Position(90.0, 100.0)),
                "main",
            )
            assertEquals(listOf("u1", "u2"), assertIs<SelectorResolveResult.Matched>(nearest).entities.map { it.unit.unitId })
            assertEquals(listOf("u2", "u1"), assertIs<SelectorResolveResult.Matched>(furthest).entities.map { it.unit.unitId })

            // Protect units carrying tag=vip; add vip to u1 only, then remove @e[in=@zoneA, owner=p1]
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("rule protect_remove add tag=vip").status)
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("tag add u1 vip").status)
            val removeReceipt = ctx.executePrimitiveTextFromScript("remove @e[in=@zoneA, owner=p1]")
            assertEquals(SandboxCommandStatus.APPLIED, removeReceipt.status)
            assertEquals(listOf("u2"), removeReceipt.affectedUnitIds, "Unprotected u2 must be removed")
            assertEquals(1, removeReceipt.protectedSkippedCount, "Protected u1 must be skipped")
            assertEquals(listOf("u1"), removeReceipt.protectedSkippedUnitIds)
            assertNull(ctx.units["u2"], "Silent remove must leave zero wreck in units map")
            assertFalse(ctx.currentStepState.scriptSidecar.hasTag("u2", "squad"), "Removed unit metadata must be scrubbed")
            assertNotNull(ctx.units["u1"], "Protected u1 must survive remove")
            assertTrue(ctx.pendingEvents.none { it.kind == "unit-died" && it.unitId == "u2" })

            // Dynamic predicate re-evaluation: removing vip tag makes u1 removable; destroy is never blocked by protect_remove
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("rule protect_remove add owner=p2").status)
            val destroyP2 = ctx.executePrimitiveTextFromScript("destroy u3")
            assertEquals(SandboxCommandStatus.APPLIED, destroyP2.status)
            assertFalse(checkNotNull(ctx.units["u3"]).alive, "destroy must NOT be blocked by protect_remove and must leave wreck")

            // @e[...] batch teleport into cave
            val tpReceipt = ctx.executePrimitiveTextFromScript("tp @e[world=main, owner=p1] @cave:caveLanding")
            assertEquals(SandboxCommandStatus.APPLIED, tpReceipt.status)
            assertEquals(listOf("u1"), tpReceipt.affectedUnitIds)
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            assertEquals("cave", ctx.units["u1"]?.worldId ?: ctx.currentStepState.subWorlds?.get("cave")?.state?.units?.get("u1")?.worldId)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun passive_and_hostile_neutral_provocation_zero_damage_shield_lethal_group_and_match_outcome() {
        val base = CombatTestContent.scenario()
        val baseTank = checkNotNull(base.unitDefinitions["c_tank"])
        val mapMain = openMap()
        val mapSub = openMap()
        val scene = base.copy(
            map = mapMain,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "teamA"),
                Player("p2", PlayerControl.LOCAL, "teamB"),
            ),
            units = listOf(
                UnitSpawn("p1_tank", "p1", "c_tank", Position(140.0, 200.0), 0.0, worldId = "main"),
                UnitSpawn("p2_tank", "p2", "c_tank", Position(680.0, 200.0), 180.0, worldId = "main"),
            ),
            combatContract = CombatContract(
                worldSeed = 42,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("p1_tank" to 1L, "p2_tank" to 2L),
                nextObjectId = 10L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 1000L)),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.ELIMINATION),
            subWorlds = listOf(
                ScenarioSubWorld("main", mapMain, wakeOnEnter = false),
                ScenarioSubWorld("sub", mapSub, wakeOnEnter = false),
            ),
            defaultWorldId = "main",
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Spawn passive neutral units using alias -3 in both worlds, sharing neutral_group=bandits
            val n1 = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank main 210 200 -3 neutral_group=bandits").unitId)
            ctx.units.getValue(n1).shield = 500f
            val n2 = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank main 240 240 -3 neutral_group=bandits").unitId)
            val n3Sub = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank sub 200 200 -3 neutral_group=bandits").unitId)
            val nSolo = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank main 400 200 -3").unitId)
            val nReassigned = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank main 280 280 -3 neutral_group=bandits").unitId)
            val nDead = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank main 300 300 -3 neutral_group=bandits").unitId)

            // Reassign nReassigned to p1 and kill nDead BEFORE provocation: neither may flip later
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("owner $nReassigned p1").status)
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("destroy $nDead").status)

            // Advance 20 ticks: passive neutral n1/n2 right next to p1_tank must NOT attack, and p1_tank must NOT auto-attack them
            for (s in 0L until 20L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            val p1HpAfterPeace = checkNotNull(ctx.units["p1_tank"]?.health)
            assertEquals(baseTank.maximumHealth, p1HpAfterPeace, "Passive neutral must not proactively attack p1_tank")
            assertEquals(NeutralSeats.PASSIVE_ID, ctx.units[n1]?.ownerPlayerId)

            // Unsourced health adjustment does NOT provoke passive neutral
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("health $nSolo -10").status)
            assertEquals(NeutralSeats.PASSIVE_ID, ctx.units[nSolo]?.ownerPlayerId, "Unsourced health delta must not provoke -3")

            // Sourced 0-HP-loss shield-absorbed hit on n1 atomically provokes n1, n2 (main), AND n3Sub (sub) to neutral_hostile (-2)
            val hpBeforeShieldHit = checkNotNull(ctx.units[n1]?.health)
            val dmgZero = ctx.executePrimitiveTextFromScript("damage $n1 10 source=p1")
            assertEquals(SandboxCommandStatus.APPLIED, dmgZero.status)
            assertEquals(hpBeforeShieldHit, ctx.units[n1]?.health, "Shield absorbs all 10 damage -> 0 HP loss")
            assertEquals(NeutralSeats.HOSTILE_ID, ctx.units[n1]?.ownerPlayerId, "0-HP-loss sourced shield hit must provoke n1")
            assertEquals(NeutralSeats.HOSTILE_ID, ctx.units[n2]?.ownerPlayerId, "Same neutral_group alive member n2 must flip atomically")
            val n3Unit = ctx.currentStepState.subWorlds?.get("sub")?.state?.units?.get(n3Sub)
            assertEquals(NeutralSeats.HOSTILE_ID, n3Unit?.ownerPlayerId, "Cross-world neutral_group member n3Sub must flip atomically")
            assertEquals(NeutralSeats.PASSIVE_ID, ctx.units[nSolo]?.ownerPlayerId, "Unrelated solo passive unit stays passive")
            assertEquals("p1", ctx.units[nReassigned]?.ownerPlayerId, "Previously reassigned unit must NOT be affected by old group")
            assertEquals(NeutralSeats.PASSIVE_ID, ctx.units[nDead]?.ownerPlayerId, "Dead old group member must NOT flip")

            // Now advance: newly hostile n1/n2 MUST automatically acquire and damage p1_tank!
            for (s in 20L until 100L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            assertTrue(
                (ctx.units["p1_tank"]?.health ?: 0.0) < p1HpAfterPeace,
                "Provoked neutral_hostile units must automatically acquire and counter-attack p1_tank",
            )

            // Lethal sourced hit on a passive neutral group member still provokes surviving group mate
            val lethalA = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank main 450 400 -3 neutral_group=guards").unitId)
            val lethalB = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank main 480 400 -3 neutral_group=guards").unitId)
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("damage $lethalA 99999 source=p1").status)
            assertFalse(checkNotNull(ctx.units[lethalA]).alive)
            assertEquals(NeutralSeats.HOSTILE_ID, ctx.units[lethalB]?.ownerPlayerId, "Lethal sourced hit must still provoke surviving group mates")

            // Manual AttackAction from p1 against solo passive neutral nSolo fires a real projectile and provokes it on impact
            val p1Attacker = assertNotNull(ctx.executePrimitiveTextFromScript("spawn c_tank main 340 200 p1").unitId)
            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-passive", "p1", p1Attacker, nSolo, ctx.world)))
            for (s in 100L until 135L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                if (ctx.units[nSolo]?.ownerPlayerId == NeutralSeats.HOSTILE_ID) break
            }
            assertEquals(
                NeutralSeats.HOSTILE_ID,
                ctx.units[nSolo]?.ownerPlayerId,
                "Real direct combat projectile hit from p1 must provoke neutral_passive nSolo to neutral_hostile",
            )

            // Neutral units (-3 / -2) must NOT block normal participant victory when p2 is eliminated
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("destroy p2_tank").status)
            val finalObs = ctx.advance(Step(140L, 1.0, "sim-tick"))
            val outcome = assertNotNull(finalObs.matchOutcome)
            assertEquals(MatchOutcomeKind.TEAM_VICTORY, outcome.kind, "Remaining -3/-2 neutral units must not block match victory")
            assertEquals("teamA", outcome.winningTeamId)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun failed_candidate_step_rolls_back_script_sidecar_and_remove_protection_rules_cleanly() {
        val scene = multiWorldScenario()
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("tag add u1 baseline").status)
            assertFailsWith<IllegalStateException> {
                ctx.advanceInternal(Step(0L, 1.0, "sim-tick"), materializeObservation = true, injectFailureAfterUpdate = true) {
                    ctx.executePrimitiveTextFromScript("tag add u1 transient")
                    ctx.executePrimitiveTextFromScript("rule protect_remove add owner=p1")
                }
            }
            assertTrue(ctx.currentStepState.scriptSidecar.hasTag("u1", "baseline"))
            assertFalse(ctx.currentStepState.scriptSidecar.hasTag("u1", "transient"))
            assertTrue(ctx.currentStepState.removeProtectionRules.isEmpty())
        } finally {
            ctx.close()
        }
    }

    @Test
    fun fog_enabled_passive_neutral_provocation_and_queued_primitive_checkpoint_restore_succeed() {
        val base = CombatTestContent.scenario()
        val map = openMap()
        val fogScene = base.copy(
            map = map,
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = true,
            ),
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "teamA"),
                Player("p2", PlayerControl.LOCAL, "teamB"),
            ),
            units = listOf(
                UnitSpawn("p1_tank", "p1", "c_tank", Position(140.0, 200.0), 0.0),
                UnitSpawn("p2_tank", "p2", "c_tank", Position(680.0, 200.0), 180.0),
            ),
            combatContract = CombatContract(
                worldSeed = 99,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("p1_tank" to 1L, "p2_tank" to 2L),
                nextObjectId = 10L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 1000L)),
        )
        OfflineSandboxHost(fogScene, deploymentEnabled = true, generation = 1L).use { host ->
            host.advance(Step(0L, 1.0, "sim-tick"))
            // Queue a new primitive command (command == null, primitiveCommand != null) and round-trip via CheckpointHost
            val queuedTag = host.submit(SandboxCommandRequest(1L, host.context.world, 1L, "/tag add p1_tank queued_ok"))
            assertEquals(SandboxCommandStatus.QUEUED, queuedTag.status)
            assertNull(queuedTag.command)
            val baos = ByteArrayOutputStream()
            DataOutputStream(baos).use { CheckpointWriter(it).writeWorld(host.context, host = host) }
            val restored = DataInputStream(ByteArrayInputStream(baos.toByteArray())).use {
                CheckpointReader(it).readWorld(fogScene.map, fogScene.unitDefinitions)
            }
            val restoredHost = assertNotNull(restored.host)
            try {
                restoredHost.advance(Step(1L, 1.0, "sim-tick"))
                assertTrue(
                    restoredHost.context.currentStepState.scriptSidecar.hasTag("p1_tank", "queued_ok"),
                    "Queued new WorldPrimitiveCommand must survive checkpoint save/restore and execute on next tick",
                )
            } finally {
                restoredHost.close()
            }

            // Spawn passive neutral in fog-enabled match, provoke to neutral_hostile (-2), and verify combat advance succeeds
            val nId = assertNotNull(host.context.executePrimitiveTextFromScript("spawn c_tank 210 200 -3").unitId)
            val p1HpBefore = checkNotNull(host.context.units["p1_tank"]?.health)
            assertEquals(SandboxCommandStatus.APPLIED, host.context.executePrimitiveTextFromScript("damage $nId 5 source=p1").status)
            assertEquals(NeutralSeats.HOSTILE_ID, host.context.units[nId]?.ownerPlayerId)
            for (s in 1L until 80L) {
                host.advance(Step(s, 1.0, "sim-tick"))
            }
            assertTrue(
                (host.context.units["p1_tank"]?.health ?: 0.0) < p1HpBefore,
                "Fog-enabled match must advance neutral_hostile without NoSuchElementException and counter-attack p1_tank",
            )
        }
    }
}
