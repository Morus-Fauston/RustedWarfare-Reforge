package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Adversarial zero-leak & parent-world isolation contract tests for
 * [SimulationContext.forkForForwardSearch] (`ADR-024 §2.4` / `ENG-P027-008`).
 */
class EngP027008FogSafeSearchForkTest {

    private val corePack: Pair<Map<String, UnitDefinition>, MaintenanceContract> by lazy {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> fail("Failed to load built-in reforge:core: ${loaded.error}")
        }
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val prices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        pack.units to MaintenanceContract(prices)
    }

    private fun buildCoastalSkirmishMap(): MapDefinition {
        val w = 80
        val h = 60
        val cellCount = w * h
        // Bottom strip (rows 42..58) is deep water so submerged submarines operate cleanly in both vision edge & deep fog.
        val waterFlags = BooleanArray(cellCount) { idx -> (idx / w) in 42..58 }
        val landBlocked = BooleanArray(cellCount) { idx -> waterFlags[idx] }
        val waterBlocked = BooleanArray(cellCount) { idx -> !waterFlags[idx] }
        val hoverBlocked = BooleanArray(cellCount) { false }
        val overCliffBlocked = BooleanArray(cellCount) { idx -> waterFlags[idx] }
        val overCliffWaterBlocked = BooleanArray(cellCount) { false }
        val poolFlags = BooleanArray(cellCount) { false }
        val bldBlocked = BooleanArray(cellCount) { false }
        val cliffFlags = BooleanArray(cellCount) { false }
        val dummyTileSet = TileSetDefinition(
            firstGid = 1,
            name = "test",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("dummy.png"),
            blockedTileIds = setOf(2),
            tileCount = 8,
            columns = 8,
            resourcePoolTileIds = setOf(3),
            waterTileIds = setOf(1),
            hoverBlockedTileIds = setOf(2),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = emptySet(),
        )
        val gids = IntArray(cellCount) { idx -> if (waterFlags[idx]) 2 else 1 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(w, h, overCliffBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, overCliffWaterBlocked),
            resourcePoolsOverride = poolFlags,
            buildingBlockedOverride = bldBlocked,
            waterCellsOverride = waterFlags,
            nativeLiquidCellsOverride = waterFlags,
            cliffCellsOverride = cliffFlags,
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    private fun buildAdversarialWorld(
        scenarioId: String,
        includeHiddenEnemyArmyAndEconomy: Boolean,
        worldSeed: Int,
    ): SimulationContext {
        val (defs, maintenance) = corePack
        val map = buildCoastalSkirmishMap()
        // Shared visible sector for p1 (top-left quadrant x in 100..420, y in 100..420)
        val sharedSpawns = mutableListOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 200.0), heading = 0.0),
            UnitSpawn("p1-lf", "p1", "landFactory", Position(260.0, 260.0), heading = 0.0),
            UnitSpawn("p1-builder", "p1", "builder", Position(160.0, 300.0), heading = 0.0),
            UnitSpawn("p1-tank-1", "p1", "c_tank", Position(320.0, 200.0), heading = 0.0),
            UnitSpawn("p1-tank-2", "p1", "c_tank", Position(320.0, 260.0), heading = 0.0),
            // One enemy scout tank right inside p1's vision radius so both worlds share a visible enemy.
            UnitSpawn("p2-visible-scout", "p2", "c_tank", Position(390.0, 220.0), heading = 180.0),
        )

        if (includeHiddenEnemyArmyAndEconomy) {
            // 1. Hidden enemy sub-bases & factories deep in fog (including a lexicographically earlier ID
            // that shifts p1's parent objectIds!)
            sharedSpawns += UnitSpawn("a0-p2-hidden-cc", "p2", "commandCenter", Position(1360.0, 220.0), heading = 180.0)
            sharedSpawns += UnitSpawn("p2-hidden-lf-1", "p2", "landFactory", Position(1240.0, 220.0), heading = 180.0)
            sharedSpawns += UnitSpawn("p2-hidden-lf-2", "p2", "landFactory", Position(1240.0, 340.0), heading = 180.0)
            sharedSpawns += UnitSpawn("p2-hidden-builder", "p2", "builder", Position(1180.0, 380.0), heading = 180.0)
            // 2. Hidden marching convoy deep in fog
            for (k in 0 until 6) {
                sharedSpawns += UnitSpawn(
                    "p2-hidden-convoy-$k",
                    "p2",
                    "c_tank",
                    Position(1120.0 + (k % 3) * 32.0, 520.0 + (k / 3) * 32.0),
                    heading = 180.0,
                )
            }
            // 3. Unrevealed submerged enemy submarines: one deep in fog + one near coastal edge without anti-sub
            sharedSpawns += UnitSpawn(
                "p2-hidden-sub-deep",
                "p2",
                "attackSubmarine",
                Position(1300.0, 960.0),
                heading = 180.0,
                initialSubmarineSurfaced = false,
            )
            sharedSpawns += UnitSpawn(
                "p2-hidden-sub-coastal",
                "p2",
                "attackSubmarine",
                Position(260.0, 920.0),
                heading = 180.0,
                initialSubmarineSurfaced = false,
            )
        } else {
            // World B has only one distant hidden command center (different position/count) and minimal credits.
            sharedSpawns += UnitSpawn("p2-alt-cc", "p2", "commandCenter", Position(1440.0, 620.0), heading = 180.0)
        }

        val objectIds = LinkedHashMap<String, Long>()
        sharedSpawns.sortedBy { it.unitId }.forEachIndexed { idx, spawn ->
            objectIds[spawn.unitId] = (idx + 1).toLong()
        }
        val enemyInitialCredits = if (includeHiddenEnemyArmyAndEconomy) 9_500L else 250L
        val scenario = Scenario(
            scenarioId = scenarioId,
            map = map,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.LOCAL, "t2"),
            ),
            units = sharedSpawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = worldSeed,
                initialFrameCounter = -1,
                unitObjectIds = objectIds,
                nextObjectId = (objectIds.size + 1).toLong(),
            ),
            economyContract = EconomyContract(
                initialBalances = mapOf("p1" to 2_500L, "p2" to enemyInitialCredits),
            ),
            maintenanceContract = maintenance,
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                initialTerrainKnown = false,
                shareAlliedVision = true,
            ),
            matchRulesContract = MatchRulesContract(
                winMode = MatchWinMode.SANDBOX,
                incomeMultiplier = 1.0f,
            ),
        )

        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted, "Init failed for $scenarioId: $init")
        val ctx = init.context
        val world = ctx.world

        // Give p1 identical visible orders in both worlds (production queue + construction blueprint).
        assertTrue(
            ctx.submit(
                ProduceAction(
                    actionId = "p1-prod-1",
                    actorPlayerId = "p1",
                    unitId = "p1-lf",
                    productionTypeId = "c_tank",
                    unitNonce = "11111111111111111111111111111111",
                    world = world,
                    atStep = 0L,
                ),
            ) is ActionResult.Accepted,
        )
        assertTrue(
            ctx.submit(
                PlaceBlueprintAction(
                    actionId = "p1-bp-1",
                    actorPlayerId = "p1",
                    placements = listOf(BlueprintPlacementRequest("c_turret_t1", Position(220.0, 360.0))),
                    world = world,
                    atStep = 0L,
                ),
            ) is ActionResult.Accepted,
        )

        // In World A ONLY, drive heavy hidden enemy economy/production/movement/blueprints in fog so every
        // runtime counter (nextObjectId, lastBirthSerial, actionClock, revision, spatial buckets, nonces) diverges!
        if (includeHiddenEnemyArmyAndEconomy) {
            assertTrue(
                ctx.submit(
                    ProduceAction(
                        actionId = "p2-hidden-prod-1",
                        actorPlayerId = "p2",
                        unitId = "p2-hidden-lf-1",
                        productionTypeId = "c_tank",
                        unitNonce = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        world = world,
                        atStep = 0L,
                    ),
                ) is ActionResult.Accepted,
            )
            assertTrue(
                ctx.submit(
                    ProduceAction(
                        actionId = "p2-hidden-prod-2",
                        actorPlayerId = "p2",
                        unitId = "p2-hidden-lf-2",
                        productionTypeId = "c_tank",
                        unitNonce = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                        world = world,
                        atStep = 0L,
                    ),
                ) is ActionResult.Accepted,
            )
            assertTrue(
                ctx.submit(
                    PlaceBlueprintAction(
                        actionId = "p2-hidden-bp-1",
                        actorPlayerId = "p2",
                        placements = listOf(BlueprintPlacementRequest("c_turret_t1", Position(1140.0, 420.0))),
                        world = world,
                        atStep = 0L,
                    ),
                ) is ActionResult.Accepted,
            )
            for (k in 0 until 6) {
                ctx.submit(
                    MoveAction(
                        actionId = "p2-convoy-march-$k",
                        actorPlayerId = "p2",
                        unitId = "p2-hidden-convoy-$k",
                        target = Position(980.0, 560.0 + k * 20.0),
                        world = world,
                        atStep = 0L,
                    ),
                )
            }
            // Give the visible enemy scout a hidden future move order in World A only, verifying order scrubbing!
            ctx.submit(
                MoveAction(
                    actionId = "p2-scout-secret-order",
                    actorPlayerId = "p2",
                    unitId = "p2-visible-scout",
                    target = Position(420.0, 320.0),
                    world = world,
                    atStep = 15L,
                ),
            )
        }

        // Advance both worlds 10 steps (0..9) before step 15 so visible scout stays identical in vision, while hidden convoy,
        // hidden production, hidden blueprints, and internal counters diverge sharply in World A vs World B.
        for (stepNo in 0L until 10L) {
            ctx.advance(Step(stepNo, 1.0, "sim-tick"))
        }
        return ctx
    }

    private fun deepCanonicalStateSha256(ctx: SimulationContext, perspectivePlayerId: String): String {
        val state = ctx.currentStepState
        val obs = ctx.observe()
        val pObs = ctx.observePlayer(ctx.world, perspectivePlayerId)
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        fun feedLong(v: Long) {
            buf.clear()
            buf.putLong(v)
            md.update(buf.array(), 0, 8)
        }
        fun feedDouble(v: Double) = feedLong(v.toRawBits())
        fun feedStr(s: String?) {
            if (s == null) {
                feedLong(-1L)
            } else {
                val b = s.toByteArray(Charsets.UTF_8)
                feedLong(b.size.toLong())
                md.update(b)
            }
        }

        // Authoritative internal counters & state
        feedLong(state.stepIndex)
        feedDouble(state.simulationTime)
        feedLong(state.nextObjectId)
        feedLong(state.lastBirthSerial)
        feedLong(state.actionClock.toLong())
        feedLong(state.combatFrame.toLong())
        feedLong(state.revision)
        feedLong(state.inFlightNuclearCount.toLong())
        feedLong(state.blueprintPool.revision)
        feedLong(state.blueprintPool.nextSequence)
        feedLong(state.destroyedBuildingLog.revision)
        feedLong(state.destroyedBuildingLog.nextSequence)

        // Match runtime participant stats
        val runtime = state.matchRuntime
        if (runtime != null) {
            for (stats in runtime.participants.values.sortedBy { it.playerId }) {
                feedStr(stats.playerId)
                feedLong(stats.unitsProduced.toLong())
                feedLong(stats.buildingsConstructed.toLong())
                feedLong(stats.unitsKilled.toLong())
                feedLong(stats.unitsLost.toLong())
                feedDouble(stats.totalIncomeCredits)
            }
        }

        // All units in the clone (including hidden runtime internals!)
        val sortedUnits = state.units.values.sortedBy { it.unitId }
        feedLong(sortedUnits.size.toLong())
        for (u in sortedUnits) {
            feedStr(u.unitId)
            feedStr(u.ownerPlayerId)
            feedStr(u.typeId)
            feedStr(u.updateKey)
            feedLong(u.objectId ?: -1L)
            feedLong(if (u.alive) 1L else 0L)
            feedDouble(u.position.x)
            feedDouble(u.position.y)
            feedDouble(u.heading)
            feedDouble(u.speed)
            feedDouble(u.height)
            feedDouble(u.health ?: Double.NaN)
            feedLong(u.tasks.size.toLong())
            for (t in u.tasks) {
                feedStr(t.kind.name)
                feedStr(t.targetUnitId)
                feedStr(t.blueprintId)
            }
            feedStr(u.attackCommand?.targetUnitId)
            feedStr(u.sharedWeaponTargetId)
            feedStr(u.productionOrigin?.producerId)
            feedStr(u.productionOrigin?.factoryTypeId)
            feedLong(u.ordnance.ammo.toLong())
            feedLong(u.ordnance.queue.size.toLong())
            feedLong(u.customActionState.queue.size.toLong())
            feedLong(u.customActionState.cooldownEnds.size.toLong())
            feedLong(if (u.submarineSurfaceIntent) 1L else 0L)
            feedDouble(u.submarineVerticalSpeed.toDouble())
            feedLong(if (u.productionSide) 1L else 0L)
            feedDouble(u.incomeElapsed.toDouble())
            feedLong(if (u.holdPosition) 1L else 0L)
            feedLong(u.combat?.randomCounter?.toLong() ?: -1L)
            feedDouble(u.combat?.cooldown ?: -1.0)
            feedLong(if (u.combat?.oddShot == true) 1L else 0L)
        }

        // All projectiles
        feedLong(state.projectiles.size.toLong())
        for (p in state.projectiles) {
            feedLong(p.objectId)
            feedStr(p.sourceUnitId)
            feedStr(p.targetUnitId)
            feedDouble(p.position.x)
            feedDouble(p.position.y)
            feedDouble(p.height)
            feedDouble(p.heading)
            feedDouble(p.remainingLife)
        }

        // Economy balances & queues across ALL players in the clone
        val balances = obs.economy?.balances.orEmpty().entries.sortedBy { it.key }
        feedLong(balances.size.toLong())
        for ((pid, bal) in balances) {
            feedStr(pid)
            feedLong(bal)
        }
        val credits = obs.economy?.preciseBalances.orEmpty().entries.sortedBy { it.key }
        feedLong(credits.size.toLong())
        for ((pid, cr) in credits) {
            feedStr(pid)
            feedDouble(cr)
        }
        val fq = obs.economy?.queuedProduction.orEmpty().entries.sortedBy { it.key }
        feedLong(fq.size.toLong())
        for ((fid, q) in fq) {
            feedStr(fid)
            feedLong(q.size.toLong())
            for (item in q) {
                feedStr(item.typeId)
                feedDouble(item.progress.toDouble())
            }
        }
        val bps = state.blueprintPool.allBlueprints().sortedBy { it.blueprintId }
        feedLong(bps.size.toLong())
        for (bp in bps) {
            feedStr(bp.blueprintId)
            feedStr(bp.ownerPlayerId)
            feedStr(bp.desiredTypeId)
            feedDouble(bp.position.x)
            feedDouble(bp.position.y)
        }

        // Perspective player's knowledge & vision cells
        val ks = pObs.knowledge
        if (ks != null) {
            feedLong(ks.cells.size.toLong())
            for (c in ks.cells) {
                feedLong(if (c.visible) 1L else 0L)
                feedLong(
                    when (c.lastKnownBlocked) {
                        null -> -1L
                        false -> 0L
                        true -> 1L
                    },
                )
            }
        }
        val bCells = state.buildingTerrain?.cells.orEmpty().sortedWith(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
        feedLong(bCells.size.toLong())
        for ((col, row) in bCells) {
            feedLong(col.toLong())
            feedLong(row.toLong())
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun describeDiff(a: SimulationContext, b: SimulationContext): String = buildString {
        val sa = a.currentStepState
        val sb = b.currentStepState
        if (sa.nextObjectId != sb.nextObjectId) append("nextObjectId:${sa.nextObjectId}!=${sb.nextObjectId}; ")
        if (sa.lastBirthSerial != sb.lastBirthSerial) append("birthSerial:${sa.lastBirthSerial}!=${sb.lastBirthSerial}; ")
        if (sa.actionClock != sb.actionClock) append("actionClock:${sa.actionClock}!=${sb.actionClock}; ")
        if (sa.revision != sb.revision) append("revision:${sa.revision}!=${sb.revision}; ")
        if (sa.combatFrame != sb.combatFrame) append("combatFrame:${sa.combatFrame}!=${sb.combatFrame}; ")
        if (sa.blueprintPool.revision != sb.blueprintPool.revision) append("bpRev:${sa.blueprintPool.revision}!=${sb.blueprintPool.revision}; ")
        if (sa.destroyedBuildingLog.revision != sb.destroyedBuildingLog.revision) append("wreckRev:${sa.destroyedBuildingLog.revision}!=${sb.destroyedBuildingLog.revision}; ")
        val ua = sa.units.values.sortedBy { it.unitId }
        val ub = sb.units.values.sortedBy { it.unitId }
        if (ua.size != ub.size) append("unitCount:${ua.size}!=${ub.size}; ")
        for (i in 0 until minOf(ua.size, ub.size)) {
            val x = ua[i]
            val y = ub[i]
            if (x.unitId != y.unitId || x.updateKey != y.updateKey || x.objectId != y.objectId ||
                x.position != y.position || x.heading != y.heading || x.health != y.health ||
                x.speed != y.speed || x.height != y.height || x.tasks.size != y.tasks.size ||
                x.attackCommand?.targetUnitId != y.attackCommand?.targetUnitId ||
                x.sharedWeaponTargetId != y.sharedWeaponTargetId ||
                x.combat?.randomCounter != y.combat?.randomCounter
            ) {
                append("unit(${x.unitId}/${y.unitId}): key=${x.updateKey}/${y.updateKey} oid=${x.objectId}/${y.objectId} pos=${x.position}/${y.position} hdg=${x.heading}/${y.heading} hp=${x.health}/${y.health} tasks=${x.tasks.size}/${y.tasks.size} atk=${x.attackCommand?.targetUnitId}/${y.attackCommand?.targetUnitId} swt=${x.sharedWeaponTargetId}/${y.sharedWeaponTargetId} rc=${x.combat?.randomCounter}/${y.combat?.randomCounter}; ")
            }
        }
        val ea = a.observe().economy?.preciseBalances
        val eb = b.observe().economy?.preciseBalances
        if (ea != eb) append("credits:$ea!=$eb; ")
        val qa = a.observe().economy?.queuedProduction
        val qb = b.observe().economy?.queuedProduction
        if (qa != qb) append("queue:$qa!=$qb; ")
        if (sa.projectiles.size != sb.projectiles.size) {
            append("projCount:${sa.projectiles.size}!=${sb.projectiles.size}; ")
        } else {
            for (i in 0 until sa.projectiles.size) {
                val px = sa.projectiles[i]
                val py = sb.projectiles[i]
                if (px.objectId != py.objectId || px.position != py.position || px.heading != py.heading || px.remainingLife != py.remainingLife) {
                    append("proj[$i]: oid=${px.objectId}/${py.objectId} pos=${px.position}/${py.position} hdg=${px.heading}/${py.heading} life=${px.remainingLife}/${py.remainingLife}; ")
                }
            }
        }
        val bpa = sa.blueprintPool.allBlueprints().sortedBy { it.blueprintId }
        val bpb = sb.blueprintPool.allBlueprints().sortedBy { it.blueprintId }
        if (bpa != bpb) append("bps:$bpa!=$bpb; ")
        if (sa.buildingTerrain?.cells != sb.buildingTerrain?.cells) append("bldCells:${sa.buildingTerrain?.cells?.size}!=${sb.buildingTerrain?.cells?.size}; ")
        val ka = a.observePlayer(a.world, "p1").knowledge?.cells
        val kb = b.observePlayer(b.world, "p1").knowledge?.cells
        if (ka != kb) append("knowledgeDiff; ")
    }

    @Test
    fun adversarialFogZeroLeakBitIdenticalAcross120StepRollout() {
        // World A has hidden enemy bases, marching convoy, unrevealed submerged submarines, 9500 credits,
        // active production queues, enemy blueprints, and a different parent worldSeed; World B does not.
        val worldA = buildAdversarialWorld("adv-world-a", includeHiddenEnemyArmyAndEconomy = true, worldSeed = 11111)
        val worldB = buildAdversarialWorld("adv-world-b", includeHiddenEnemyArmyAndEconomy = false, worldSeed = 99999)
        try {
            // Confirm parent worlds genuinely diverged in internal state & hidden counters before forking.
            assertNotEquals(
                worldA.currentStepState.nextObjectId,
                worldB.currentStepState.nextObjectId,
                "Parent worlds must have distinct internal object-ID counters to test counter scrubbing",
            )
            assertNotEquals(
                worldA.observe().economy?.balances?.get("p2"),
                worldB.observe().economy?.balances?.get("p2"),
                "Parent worlds must have distinct hidden enemy balances",
            )

            // Crucially, both worlds have different public initialBalances for p2 in this test (9500 vs 250),
            // so pass a shared neutral determinized hypothesis (or use equal public initialBalances) — WAIT:
            // let's also verify without determinizationHook when initialBalances match!
            val forkA = worldA.forkForForwardSearch("p1", searchSeed = 202708) { det ->
                det.setHypothesizedPlayerBalance("p2", 1_000L)
            }
            val forkB = worldB.forkForForwardSearch("p1", searchSeed = 202708) { det ->
                det.setHypothesizedPlayerBalance("p2", 1_000L)
            }
            try {
                // 1. Physically verify zero hidden enemy entities, submerged subs, queues, or blueprints leaked.
                for ((label, fork) in listOf("forkA" to forkA, "forkB" to forkB)) {
                    val unitIds = fork.observe().units.map { it.unitId }.toSet()
                    assertFalse("a0-p2-hidden-cc" in unitIds, "$label leaked hidden enemy command center")
                    assertFalse("p2-hidden-lf-1" in unitIds, "$label leaked hidden enemy factory")
                    assertFalse("p2-hidden-convoy-0" in unitIds, "$label leaked hidden enemy convoy")
                    assertFalse("p2-hidden-sub-deep" in unitIds, "$label leaked deep fog submarine")
                    assertFalse("p2-hidden-sub-coastal" in unitIds, "$label leaked unrevealed submerged submarine")
                    assertFalse("p2-alt-cc" in unitIds, "$label leaked World B hidden base")
                    assertTrue("p2-visible-scout" in unitIds, "$label must preserve visible enemy scout")
                    assertTrue(
                        fork.currentStepState.blueprintPool.forOwner("p2").isEmpty(),
                        "$label leaked hidden enemy construction blueprints",
                    )
                    assertTrue(
                        fork.observe().economy?.queuedProduction.orEmpty().keys.none { it.startsWith("p2-") },
                        "$label leaked hidden enemy production queues",
                    )
                }

                // 2. Initial forked states must be 100% bit-identical (including internal counters & knowledge!).
                assertEquals(
                    deepCanonicalStateSha256(forkA, "p1"),
                    deepCanonicalStateSha256(forkB, "p1"),
                    "Initial fog-safe search clones must be 100% bit-identical between World A and World B",
                )

                // 3. Submit identical tactical commands on both clones and advance 120 steps; assert bit-exact parity every step.
                val nextStep = forkA.observe().stepIndex + 1L
                for (fork in listOf(forkA, forkB)) {
                    assertTrue(
                        fork.submit(
                            MoveAction(
                                actionId = "search-move-1",
                                actorPlayerId = "p1",
                                unitId = "p1-tank-1",
                                target = Position(460.0, 240.0),
                                world = fork.world,
                                atStep = nextStep,
                            ),
                        ) is ActionResult.Accepted,
                    )
                    assertTrue(
                        fork.submit(
                            AttackMoveAction(
                                actionId = "search-amove-2",
                                actorPlayerId = "p1",
                                unitId = "p1-tank-2",
                                target = Position(500.0, 260.0),
                                world = fork.world,
                                atStep = nextStep,
                            ),
                        ) is ActionResult.Accepted,
                    )
                }

                for (offset in 0L until 120L) {
                    val step = Step(nextStep + offset, 1.0, "sim-tick")
                    forkA.advance(step)
                    forkB.advance(step)
                    val hA = deepCanonicalStateSha256(forkA, "p1")
                    val hB = deepCanonicalStateSha256(forkB, "p1")
                    if (hA != hB) {
                        val diff = describeDiff(forkA, forkB)
                        assertEquals(hA, hB, "Fog-safe clones diverged at rollout offset=$offset ($diff)")
                    }
                }
            } finally {
                forkA.close()
                forkB.close()
            }
        } finally {
            worldA.close()
            worldB.close()
        }
    }

    @Test
    fun adversarialZeroLeakWithoutDeterminizationHookWhenRuntimeBalancesDiverge() {
        // Equal public initialBalances (2000), then World A's hidden enemy spends heavily on production
        // so runtime balances diverge in fog; default forkForForwardSearch (no hook!) must scrub it to bit-identical!
        val (defs, maintenance) = corePack
        val map = buildCoastalSkirmishMap()
        fun makeWorld(id: String, spendInFog: Boolean, seed: Int): SimulationContext {
            val spawns = mutableListOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 200.0), heading = 0.0),
                UnitSpawn("p1-tank", "p1", "c_tank", Position(300.0, 200.0), heading = 0.0),
                UnitSpawn("p2-hidden-cc", "p2", "commandCenter", Position(1360.0, 220.0), heading = 180.0),
                UnitSpawn("p2-hidden-lf", "p2", "landFactory", Position(1240.0, 220.0), heading = 180.0),
            )
            if (spendInFog) {
                spawns += UnitSpawn("p2-hidden-sub", "p2", "attackSubmarine", Position(260.0, 920.0), heading = 180.0, initialSubmarineSurfaced = false)
            }
            val objIds = spawns.sortedBy { it.unitId }.withIndex().associate { (i, s) -> s.unitId to (i + 1).toLong() }
            val sc = Scenario(
                scenarioId = id,
                map = map,
                unitDefinitions = defs,
                players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
                units = spawns,
                coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                movementContract = MovementContract(16.0, 4.0),
                combatContract = CombatContract(seed, -1, objIds, (objIds.size + 1).toLong()),
                economyContract = EconomyContract(mapOf("p1" to 2_000L, "p2" to 2_000L)),
                maintenanceContract = maintenance,
                automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, true),
                matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
            )
            val init = SimulationContext.initialize(sc)
            assertTrue(init is InitResult.Accepted)
            val ctx = init.context
            if (spendInFog) {
                ctx.submit(
                    ProduceAction(
                        actionId = "p2-spend",
                        actorPlayerId = "p2",
                        unitId = "p2-hidden-lf",
                        productionTypeId = "c_tank",
                        unitNonce = "cccccccccccccccccccccccccccccccc",
                        world = ctx.world,
                        atStep = 0L,
                    ),
                )
            }
            for (s in 0L until 10L) ctx.advance(Step(s, 1.0, "sim-tick"))
            return ctx
        }

        val wA = makeWorld("no-hook-a", spendInFog = true, seed = 101)
        val wB = makeWorld("no-hook-b", spendInFog = false, seed = 202)
        try {
            assertNotEquals(wA.observe().economy?.balances?.get("p2"), wB.observe().economy?.balances?.get("p2"))
            val fA = wA.forkForForwardSearch("p1", searchSeed = 303)
            val fB = wB.forkForForwardSearch("p1", searchSeed = 303)
            try {
                assertEquals(deepCanonicalStateSha256(fA, "p1"), deepCanonicalStateSha256(fB, "p1"))
                val nextStep = fA.observe().stepIndex + 1L
                for (offset in 0L until 120L) {
                    fA.advance(Step(nextStep + offset, 1.0, "sim-tick"))
                    fB.advance(Step(nextStep + offset, 1.0, "sim-tick"))
                    assertEquals(deepCanonicalStateSha256(fA, "p1"), deepCanonicalStateSha256(fB, "p1"))
                }
            } finally {
                fA.close()
                fB.close()
            }
        } finally {
            wA.close()
            wB.close()
        }
    }

    @Test
    fun frequentForksWithChaoticMutationsNeverPolluteParentWorld() {
        val control = buildAdversarialWorld("parent-ctrl", includeHiddenEnemyArmyAndEconomy = true, worldSeed = 424242)
        val probed = buildAdversarialWorld("parent-probe", includeHiddenEnemyArmyAndEconomy = true, worldSeed = 424242)
        try {
            val nextStep = control.observe().stepIndex + 1L
            for (offset in 0L until 150L) {
                val stepNo = nextStep + offset
                if (offset % 25L == 0L) {
                    val clone = probed.forkForForwardSearch("p1", searchSeed = (7000 + offset).toInt()) { det ->
                        det.setHypothesizedPlayerBalance("p2", 4_000L)
                        det.addHypothesizedUnit(
                            SearchForkDeterminizationUnit(
                                unitId = "hyp-p2-tank-$offset",
                                ownerPlayerId = "p2",
                                typeId = "c_tank",
                                position = Position(620.0, 240.0),
                                heading = 180.0,
                            ),
                        )
                        det.addHypothesizedUnit(
                            SearchForkDeterminizationUnit(
                                unitId = "hyp-p2-base-$offset",
                                ownerPlayerId = "p2",
                                typeId = "landFactory",
                                position = Position(900.0, 300.0),
                                heading = 180.0,
                            ),
                        )
                    }
                    try {
                        clone.submit(
                            MoveAction(
                                actionId = "chaos-move-$offset",
                                actorPlayerId = "p1",
                                unitId = "p1-tank-1",
                                target = Position(620.0, 240.0),
                                world = clone.world,
                                atStep = stepNo,
                            ),
                        )
                        clone.submit(
                            AttackMoveAction(
                                actionId = "chaos-enemy-$offset",
                                actorPlayerId = "p2",
                                unitId = "hyp-p2-tank-$offset",
                                target = Position(260.0, 240.0),
                                world = clone.world,
                                atStep = stepNo,
                            ),
                        )
                        for (c in 0L until 60L) {
                            clone.advance(Step(stepNo + c, 1.0, "sim-tick"))
                        }
                    } finally {
                        clone.close()
                    }
                }

                control.advance(Step(stepNo, 1.0, "sim-tick"))
                probed.advance(Step(stepNo, 1.0, "sim-tick"))

                assertEquals(
                    deepCanonicalStateSha256(control, "p1"),
                    deepCanonicalStateSha256(probed, "p1"),
                    "Parent world diverged from un-forked control at step=$stepNo",
                )
            }
        } finally {
            control.close()
            probed.close()
        }
    }

    @Test
    fun determinizationHookInjectsLegalHypothesizedUnitsAndUsesIndependentSearchSeed() {
        val parent = buildAdversarialWorld("det-world", includeHiddenEnemyArmyAndEconomy = true, worldSeed = 555)
        try {
            var sawVisibleCell = false
            var sawFoggedCell = false
            val clone = parent.forkForForwardSearch("p1", searchSeed = 88888) { det ->
                sawVisibleCell = det.isCellCurrentlyVisible(9, 10)
                sawFoggedCell = !det.isCellCurrentlyVisible(65, 10)
                det.setHypothesizedPlayerBalance("p2", 3_333L)
                det.addHypothesizedUnit(
                    SearchForkDeterminizationUnit(
                        unitId = "hyp-enemy-raider",
                        ownerPlayerId = "p2",
                        typeId = "c_tank",
                        position = Position(700.0, 240.0),
                        heading = 180.0,
                    ),
                )
            }
            try {
                assertTrue(sawVisibleCell, "Determinization builder must report p1 base cell as visible")
                assertTrue(sawFoggedCell, "Determinization builder must report deep fog cell as hidden")
                assertEquals(88888, clone.currentScenario?.combatContract?.worldSeed)
                assertEquals(3_333L, clone.observe().economy?.balances?.get("p2"))
                assertTrue(clone.observe().units.any { it.unitId == "hyp-enemy-raider" })

                val nextStep = clone.observe().stepIndex + 1L
                for (i in 0L until 30L) {
                    clone.advance(Step(nextStep + i, 1.0, "sim-tick"))
                }
                assertEquals(nextStep + 29L, clone.observe().stepIndex)
            } finally {
                clone.close()
            }
        } finally {
            parent.close()
        }
    }

    @Test
    fun reverseOrderBlueprintsAndVisibleEnemyPrivateInternalsAreCompletelyScrubbed() {
        // Blocking-1 & Blocking-2 adversarial proof:
        // World A: p2 places hidden blueprints BEFORE p1 places its blueprint, AND visible enemy units have
        // hidden productionOrigin, ordnance ammo/queue, submarineSurfaceIntent, cooldown, oddShot,
        // productionSide, incomeElapsed, holdPosition, customActionState, and destroyed-building records.
        // World B: p2 places zero hidden blueprints and visible enemies have clean defaults.
        val (defs, maintenance) = corePack
        val map = buildCoastalSkirmishMap()

        fun buildPair(id: String, injectEnemySecrets: Boolean): SimulationContext {
            val spawns = mutableListOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 200.0), heading = 0.0),
                UnitSpawn("p1-builder", "p1", "builder", Position(160.0, 300.0), heading = 0.0),
                UnitSpawn("p1-tank", "p1", "c_tank", Position(300.0, 200.0), heading = 0.0),
                UnitSpawn("p2-vis-tank", "p2", "c_tank", Position(360.0, 200.0), heading = 180.0),
                UnitSpawn("p2-vis-factory", "p2", "landFactory", Position(340.0, 300.0), heading = 180.0),
                UnitSpawn("p2-vis-sub", "p2", "attackSubmarine", Position(260.0, 920.0), heading = 180.0, initialSubmarineSurfaced = true),
                UnitSpawn("p1-coast-scout", "p1", "c_tank", Position(260.0, 820.0), heading = 90.0),
                UnitSpawn("p2-hidden-cc", "p2", "commandCenter", Position(1360.0, 220.0), heading = 180.0),
            )
            val objIds = spawns.sortedBy { it.unitId }.withIndex().associate { (i, s) -> s.unitId to (i + 1).toLong() }
            val sc = Scenario(
                scenarioId = id,
                map = map,
                unitDefinitions = defs,
                players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
                units = spawns,
                coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                movementContract = MovementContract(16.0, 4.0),
                combatContract = CombatContract(if (injectEnemySecrets) 777 else 888, -1, objIds, (objIds.size + 1).toLong()),
                economyContract = EconomyContract(mapOf("p1" to 2_500L, "p2" to 2_500L)),
                maintenanceContract = maintenance,
                automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, true),
                matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
            )
            val init = SimulationContext.initialize(sc)
            assertTrue(init is InitResult.Accepted)
            val ctx = init.context
            if (injectEnemySecrets) {
                // Enemy places TWO blueprints BEFORE p1 places its blueprint, shifting p1's parent sequence to 3!
                assertTrue(
                    ctx.submit(
                        PlaceBlueprintAction(
                            actionId = "p2-bp-early-1",
                            actorPlayerId = "p2",
                            placements = listOf(
                                BlueprintPlacementRequest("c_turret_t1", Position(1180.0, 260.0)),
                                BlueprintPlacementRequest("c_turret_t1", Position(1180.0, 320.0)),
                            ),
                            world = ctx.world,
                            atStep = 0L,
                        ),
                    ) is ActionResult.Accepted,
                )
            }
            assertTrue(
                ctx.submit(
                    PlaceBlueprintAction(
                        actionId = "p1-bp-later",
                        actorPlayerId = "p1",
                        placements = listOf(BlueprintPlacementRequest("c_turret_t1", Position(200.0, 360.0))),
                        world = ctx.world,
                        atStep = 0L,
                    ),
                ) is ActionResult.Accepted,
            )
            // Advance 2 steps so p1-builder claims the blueprint task referencing its parent blueprintId.
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            ctx.advance(Step(1L, 1.0, "sim-tick"))

            if (injectEnemySecrets) {
                // Directly inject hidden enemy private runtime internals on visible enemies & enemy wreck records.
                val st = ctx.currentStepState
                val visTank = st.units.getValue("p2-vis-tank")
                visTank.specialRuntime = (visTank.specialRuntime?.forkCopy() ?: SpecialSystemsRuntime()).also {
                    it.ownerEpoch = visTank.copyEpoch
                    it.productionOrigin = ProducedOrigin("p2-secret-factory-99", "landFactory", "c_tank")
                }
                visTank.holdPosition = true
                visTank.combat?.let {
                    it.cooldown = 42.0
                    it.oddShot = true
                    it.warmup = 9.0
                    it.angularVelocity = 5.0
                }
                val visFac = st.units.getValue("p2-vis-factory")
                visFac.productionSide = true
                visFac.incomeElapsed = 37.5f
                visFac.ordnance = OrdnanceState(ammo = 3, queue = listOf(PendingOrdnance(OrdnanceAction.BUILD_NUKE, 0.5f, Position(180.0, 200.0))))
                visFac.customActionState = CustomActionState(cooldownEnds = mapOf("secret" to 999))
                val visSub = st.units.getValue("p2-vis-sub")
                visSub.submarineSurfaceIntent = false
                visSub.submarineVerticalSpeed = 0.25f
                st.destroyedBuildingLog = st.destroyedBuildingLog
                    .recordDestroyed("p2", Position(1200.0, 300.0), "c_turret_t1", 1L)
                    .recordDestroyed("p1", Position(220.0, 220.0), "c_turret_t1", 1L)
            } else {
                val st = ctx.currentStepState
                st.destroyedBuildingLog = st.destroyedBuildingLog
                    .recordDestroyed("p1", Position(220.0, 220.0), "c_turret_t1", 1L)
            }
            return ctx
        }

        val wA = buildPair("rev-a", injectEnemySecrets = true)
        val wB = buildPair("rev-b", injectEnemySecrets = false)
        try {
            assertNotEquals(
                wA.currentStepState.blueprintPool.forOwner("p1").single().blueprintId,
                wB.currentStepState.blueprintPool.forOwner("p1").single().blueprintId,
                "Parent worlds must have shifted p1 blueprintIds before forking",
            )
            val fA = wA.forkForForwardSearch("p1", searchSeed = 4040)
            val fB = wB.forkForForwardSearch("p1", searchSeed = 4040)
            try {
                assertEquals("bp:p1:1", fA.currentStepState.blueprintPool.forOwner("p1").single().blueprintId)
                assertEquals("bp:p1:1", fB.currentStepState.blueprintPool.forOwner("p1").single().blueprintId)
                assertEquals(1L, fA.currentStepState.blueprintPool.nextSequence)
                assertEquals(1L, fB.currentStepState.blueprintPool.nextSequence)
                assertEquals("wreck:p1:1", fA.currentStepState.destroyedBuildingLog.forOwner("p1").single().recordId)
                assertEquals("wreck:p1:1", fB.currentStepState.destroyedBuildingLog.forOwner("p1").single().recordId)
                assertEquals(deepCanonicalStateSha256(fA, "p1"), deepCanonicalStateSha256(fB, "p1"))

                val start = fA.observe().stepIndex + 1L
                for (i in 0L until 60L) {
                    fA.advance(Step(start + i, 1.0, "sim-tick"))
                    fB.advance(Step(start + i, 1.0, "sim-tick"))
                    assertEquals(
                        deepCanonicalStateSha256(fA, "p1"),
                        deepCanonicalStateSha256(fB, "p1"),
                        "Visible-enemy internals or blueprint sequence leaked at offset=$i",
                    )
                }
            } finally {
                fA.close()
                fB.close()
            }
        } finally {
            wA.close()
            wB.close()
        }
    }

    @Test
    fun incrementalVisionCloneClearsStaleVisibleCellsWhenUnitLeaves() {
        // Blocking-3 proof: parent advances on O(Δ) incremental vision fast path (visibleIndices == null),
        // then clone moves unit away and previously visible cells MUST turn visible == false (no ghost vision).
        val (defs, maintenance) = corePack
        val map = buildCoastalSkirmishMap()
        val spawns = listOf(
            UnitSpawn("p1-scout", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(1360.0, 200.0), heading = 180.0),
        )
        val objIds = spawns.sortedBy { it.unitId }.withIndex().associate { (i, s) -> s.unitId to (i + 1).toLong() }
        val sc = Scenario(
            scenarioId = "inc-vision-clone",
            map = map,
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(123, -1, objIds, (objIds.size + 1).toLong()),
            economyContract = EconomyContract(mapOf("p1" to 1_000L, "p2" to 1_000L)),
            maintenanceContract = maintenance,
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, true),
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )
        val ctx = (SimulationContext.initialize(sc) as InitResult.Accepted).context
        try {
            // Move scout slightly in parent to trigger O(Δ) incremental updateFromVisionArea fast path.
            ctx.submit(MoveAction("m1", "p1", "p1-scout", Position(280.0, 200.0), ctx.world, atStep = 0L))
            for (s in 0L until 30L) ctx.advance(Step(s, 1.0, "sim-tick"))

            val fork = ctx.forkForForwardSearch("p1", searchSeed = 999)
            try {
                val originCol = 10
                val originRow = 10
                assertTrue(
                    fork.observePlayer(fork.world, "p1").knowledge!!.cell(originCol, originRow).visible,
                    "Origin cell should initially be visible in clone",
                )
                val next = fork.observe().stepIndex + 1L
                // Move scout far away so origin cell exits sight range.
                fork.submit(MoveAction("m2", "p1", "p1-scout", Position(1100.0, 200.0), fork.world, atStep = next))
                for (i in 0L until 300L) fork.advance(Step(next + i, 1.0, "sim-tick"))
                assertFalse(
                    fork.observePlayer(fork.world, "p1").knowledge!!.cell(originCol, originRow).visible,
                    "Origin cell MUST turn visible=false once unit leaves sight in clone (no ghost vision)",
                )
            } finally {
                fork.close()
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun antiNukeInterceptorSurvivesCrossLexicographicForkAndActionClockPreservesCooldowns() {
        // Blocking-5 & Blocking-6 proof:
        // 1) "p1-antinuke" < "p2-silo", yet interceptor targeting nuke MUST NOT be dropped on fork.
        // 2) Parent actionClock advances with time; authorized cooldownEnds MUST remain preserved accurately.
        val parent = buildAdversarialWorld("nuke-fork", includeHiddenEnemyArmyAndEconomy = false, worldSeed = 1234)
        try {
            val st = parent.currentStepState
            val nukeObjId = parent.allocateObjectId()
            val interceptorObjId = parent.allocateObjectId()
            st.projectiles.add(
                MutableProjectile(
                    objectId = nukeObjId,
                    sourceUnitId = "p2-silo",
                    targetUnitId = null,
                    position = Position(900.0, 200.0),
                    heading = 180.0,
                    remainingLife = 600.0,
                    offset = Position(0.0, 0.0),
                    scatter = 0f,
                    speed = 3.0,
                    damage = 5000.0,
                    height = 80.0,
                    nuclearTarget = Position(180.0, 200.0),
                    ballistic = com.rustedwarfare.reforge.core.content.CustomBallisticProfile(80f, 110f),
                    alwaysVisibleInFog = true,
                    sourceOwnerId = "p2",
                    countedAsInFlightNuke = true,
                ),
            )
            st.inFlightNuclearCount += 1
            st.projectiles.add(
                MutableProjectile(
                    objectId = interceptorObjId,
                    sourceUnitId = "p1-antinuke",
                    targetUnitId = null,
                    position = Position(240.0, 200.0),
                    heading = 0.0,
                    remainingLife = 600.0,
                    offset = Position(0.0, 0.0),
                    scatter = 0f,
                    speed = 6.0,
                    damage = 0.0,
                    height = 50.0,
                    ballistic = com.rustedwarfare.reforge.core.content.CustomBallisticProfile(80f, 110f),
                    interception = InterceptionCourse(
                        targetId = nukeObjId,
                        position = Position(900.0, 200.0),
                        height = 80f,
                        launchTarget = Position(180.0, 200.0),
                    ),
                    sourceOwnerId = "p1",
                ),
            )
            val parentClock = st.actionClock
            assertTrue(parentClock > 0, "Parent actionClock must have advanced during initial 10 steps")

            val fork = parent.forkForForwardSearch("p1", searchSeed = 7777)
            try {
                assertEquals(parentClock, fork.currentStepState.actionClock, "actionClock must preserve elapsed clock")
                val retainedProj = fork.currentStepState.projectiles
                assertEquals(1, retainedProj.count { it.nuclearTarget != null }, "alwaysVisibleInFog nuke must survive fork")
                assertEquals(1, retainedProj.count { it.interception != null }, "p1 interceptor must survive cross-lexicographic fork")
                val nuke = retainedProj.single { it.nuclearTarget != null }
                val interceptor = retainedProj.single { it.interception != null }
                assertEquals(nuke.objectId, interceptor.interception!!.targetId)
                assertTrue(nuke.objectId < interceptor.objectId, "Nuke objectId must be < interceptor objectId")
                assertEquals("", nuke.sourceUnitId, "Hidden nuke launcher ID must be scrubbed")

                // Step fork cleanly to verify strict candidate validation passes with remapped interceptor & monotonic actionClock.
                val next = fork.observe().stepIndex + 1L
                for (i in 0L until 5L) {
                    fork.advance(Step(next + i, 1.0, "sim-tick"))
                }
                assertTrue(fork.currentStepState.actionClock > parentClock, "Fork actionClock must continue advancing monotonically")
            } finally {
                fork.close()
            }
        } finally {
            parent.close()
        }
    }

    @Test
    fun determinizationHookRejectsOverlappingBuildingInvalidHealthAndModularChassis() {
        // Blocking-7 proof: invalid determinization injections fail fast with IllegalArgumentException.
        val parent = buildAdversarialWorld("det-validate", includeHiddenEnemyArmyAndEconomy = false, worldSeed = 555)
        try {
            // 1. Overlapping building on top of p1-cc (180, 200) must be rejected.
            var overlapFailed = false
            try {
                parent.forkForForwardSearch("p1", searchSeed = 1) { det ->
                    det.addHypothesizedUnit(
                        SearchForkDeterminizationUnit("bad-overlap", "p2", "landFactory", Position(180.0, 200.0)),
                    )
                }
            } catch (_: IllegalArgumentException) {
                overlapFailed = true
            }
            assertTrue(overlapFailed, "Overlapping hypothesized building must fail fast with IllegalArgumentException")

            // 2. Non-finite or out-of-range health must be rejected.
            var badHealthFailed = false
            try {
                parent.forkForForwardSearch("p1", searchSeed = 2) { det ->
                    det.addHypothesizedUnit(
                        SearchForkDeterminizationUnit("bad-hp", "p2", "c_tank", Position(700.0, 200.0), health = -5.0),
                    )
                }
            } catch (_: IllegalArgumentException) {
                badHealthFailed = true
            }
            assertTrue(badHealthFailed, "Negative hypothesized health must fail fast with IllegalArgumentException")

            // 3. Modular attachment chassis (if present in pack) must be rejected cleanly.
            val modularType = parent.currentScenario!!.unitDefinitions.values.firstOrNull {
                it.attachmentLayout != null || it.attachmentModule != null
            }?.id
            if (modularType != null) {
                var modularFailed = false
                try {
                    parent.forkForForwardSearch("p1", searchSeed = 3) { det ->
                        det.addHypothesizedUnit(
                            SearchForkDeterminizationUnit("bad-mod", "p2", modularType, Position(700.0, 260.0)),
                        )
                    }
                } catch (_: IllegalArgumentException) {
                    modularFailed = true
                }
                assertTrue(modularFailed, "Modular attachment unit injection must be rejected cleanly")
            }
        } finally {
            parent.close()
        }
    }

    @Test
    fun marchingAuthorizedUnitResetsNavRevisionsAndReplansAroundHypothesizedBuilding() {
        // Blocking-4 proof: parent unit marches with elevated knowledge/building revision (> 0); after fork
        // its nav revisions reset to 0 and parent-world landing/passage handles are cleared so a hypothesized
        // enemy building placed along its path is cleanly detected and replanned around.
        val (defs, maintenance) = corePack
        val map = buildCoastalSkirmishMap()
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(140.0, 200.0), heading = 0.0),
            UnitSpawn("p1-marcher", "p1", "c_tank", Position(260.0, 200.0), heading = 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(1400.0, 200.0), heading = 180.0),
        )
        val objIds = spawns.sortedBy { it.unitId }.withIndex().associate { (i, s) -> s.unitId to (i + 1).toLong() }
        val sc = Scenario(
            scenarioId = "nav-replan-clone",
            map = map,
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(321, -1, objIds, (objIds.size + 1).toLong()),
            economyContract = EconomyContract(mapOf("p1" to 1_000L, "p2" to 1_000L)),
            maintenanceContract = maintenance,
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, true),
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )
        val parent = (SimulationContext.initialize(sc) as InitResult.Accepted).context
        try {
            parent.submit(MoveAction("march", "p1", "p1-marcher", Position(900.0, 200.0), parent.world, atStep = 0L))
            for (s in 0L until 20L) parent.advance(Step(s, 1.0, "sim-tick"))

            val fork = parent.forkForForwardSearch("p1", searchSeed = 5150) { det ->
                det.addHypothesizedUnit(
                    SearchForkDeterminizationUnit("hyp-roadblock", "p2", "landFactory", Position(580.0, 200.0)),
                )
            }
            try {
                val marcher = fork.currentStepState.units.getValue("p1-marcher")
                assertTrue(marcher.nav.lastPlannedKnowledgeRevision <= 0L, "Nav knowledge revision must be reset")
                assertTrue(marcher.nav.lastPlannedBuildingRevision <= 0L, "Nav building revision must be reset")
                assertEquals(null, marcher.nav.landingMember, "Parent landingMember handle must be cleared")
                assertEquals(null, marcher.nav.indexedLandingBody, "Parent indexedLandingBody handle must be cleared")
                assertEquals(null, marcher.nav.passageEntry, "Parent passageEntry handle must be cleared")

                val start = fork.observe().stepIndex + 1L
                for (i in 0L until 260L) {
                    fork.advance(Step(start + i, 1.0, "sim-tick"))
                }
                val finalPos = fork.observe().units.single { it.unitId == "p1-marcher" }.position
                assertTrue(
                    finalPos.x > 640.0 || kotlin.math.abs(finalPos.y - 200.0) > 25.0,
                    "Marching unit should detect and route around hypothesized building, pos=$finalPos",
                )
            } finally {
                fork.close()
            }
        } finally {
            parent.close()
        }
    }
}
