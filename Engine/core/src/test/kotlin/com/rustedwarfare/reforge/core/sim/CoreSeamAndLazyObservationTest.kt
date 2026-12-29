package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentErrorCode
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.navigation.PathSearchRollback
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*

class CoreSeamAndLazyObservationTest {
    @Test
    fun ordinary_combat_units_keep_all_specialized_component_slots_null_across_fork() {
        val instanceFieldCount = MutableUnit::class.java.declaredFields.count { !Modifier.isStatic(it.modifiers) }
        assertTrue(
            instanceFieldCount <= 35,
            "MutableUnit should stay slim via component slots, actual instance fields=$instanceFieldCount",
        )

        val base = CombatTestContent.scenario()
        val spawns = (0 until 200).map { idx ->
            val owner = if (idx % 2 == 0) "p1" else "p2"
            val col = idx % 20
            val row = idx / 20
            UnitSpawn(
                unitId = "u_%03d".format(idx),
                ownerPlayerId = owner,
                typeId = "c_tank",
                position = Position(60.0 + col * 24.0, 60.0 + row * 24.0),
                heading = 90.0,
            )
        }
        val objectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap()
        val scene = base.copy(
            units = spawns,
            combatContract = CombatContract(12345, -1, objectIds, 250L),
        )
        val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            assertEquals(200, context.units.size)
            for (unit in context.units.values) {
                assertNull(unit.submersibleRuntime, "Ordinary tank should not allocate SubmersibleRuntime")
                assertNull(unit.flightRuntime, "Ordinary tank should not allocate FlightRuntime")
                assertNull(unit.builderRuntime, "Ordinary tank should not allocate BuilderRuntime")
                assertNull(unit.attachmentRuntime, "Ordinary tank should not allocate AttachmentRuntime")
                assertNull(unit.specialRuntime, "Ordinary tank should not allocate SpecialSystemsRuntime")
            }
            assertEquals(0, context.currentStepState.slots.overlayCount())
            val forked = context.currentStepState.fork(PathSearchRollback())
            assertEquals(0, forked.slots.overlayCount())
            assertEquals(200, forked.units.size)
            for ((id, clone) in forked.units) {
                val orig = context.units.getValue(id)
                assertTrue(clone !== orig)
                assertNull(clone.submersibleRuntime)
                assertNull(clone.flightRuntime)
                assertNull(clone.builderRuntime)
                assertNull(clone.attachmentRuntime)
                assertNull(clone.specialRuntime)
            }
        } finally {
            context.close()
        }
    }

    @Test
    fun candidate_step_failure_rolls_back_component_slots_and_world_state_cleanly() {
        val base = BuildingTestContent.scenario()
        val scene = base.copy(
            units = listOf(
                UnitSpawn("a", "p1", "c_tank", Position(110.0, 210.0), 90.0),
                UnitSpawn("b", "p2", "c_tank", Position(220.0, 210.0), 270.0),
                UnitSpawn("f", "p1", "landFactory", Position(360.0, 210.0), 0.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("a" to 8L, "b" to 9L, "f" to 10L), 11L),
        )
        val rollbackCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        val controlCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val nonce = "0123456789abcdef0123456789abcdef"
            for (ctx in listOf(rollbackCtx, controlCtx)) {
                assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-0", "p1", "a", "b", ctx.world)))
                assertIs<ActionResult.Accepted>(
                    ctx.submit(ProduceAction("prod-0", "p1", "f", "c_tank", nonce, ctx.world)),
                )
                assertIs<ActionResult.Accepted>(
                    ctx.submit(SelectAction("sel-0", "p1", "f", ctx.world)),
                )
                ctx.advance(Step(0, 1.0, "sim-tick"))
            }

            // Exercise all 5 component slots (including nested MutablePointDefense) on unit 'a' prior to a failed
            // candidate step, then mutate them inside a candidate step that aborts at publication, proving forkCopy()
            // isolates every slot reference.
            for (ctx in listOf(rollbackCtx, controlCtx)) {
                val u = ctx.units.getValue("a")
                u.submarineSurfaceIntent = true
                u.heightPhase = 1.25
                u.constructionElapsed = 3.5f
                u.blinkCooldownUntil = 12.0
                u.shield = 40f
                u.pointDefense = MutablePointDefense(0.75f, exhausted = false)
                ctx.units.getValue("f").factoryRally = Position(360.0, 300.0)
                assertNotNull(u.submersibleRuntime)
                assertNotNull(u.flightRuntime)
                assertNotNull(u.builderRuntime)
                assertNotNull(u.attachmentRuntime)
                assertNotNull(u.specialRuntime)
            }

            val before = rollbackCtx.currentStepState
            before.slots.edit(rollbackCtx.units.getValue("a")).apply {
                tags.add("stable")
                resources["ore"] = 9.0
            }
            before.customBalances["p1"] = linkedMapOf("ore" to 10.0)
            val beforeObs = rollbackCtx.observe()
            val beforeFactoryRally = rollbackCtx.units.getValue("f").factoryRally
            assertEquals(Position(360.0, 300.0), beforeFactoryRally)

            assertFailsWith<IllegalStateException> {
                rollbackCtx.advanceInternal(
                    step = Step(1, 1.0, "sim-tick"),
                    materializeObservation = true,
                    injectFailureAfterUpdate = true,
                ) {
                    val candidateUnit = rollbackCtx.units.getValue("a")
                    val state = rollbackCtx.currentStepState
                    state.slots.edit(candidateUnit).apply {
                        tags.clear()
                        resources["ore"] = 7.0
                    }
                    state.customBalances.getValue("p1")["ore"] = 8.0
                    candidateUnit.submarineSurfaceIntent = false
                    candidateUnit.heightPhase = 99.0
                    candidateUnit.constructionElapsed = 88f
                    candidateUnit.blinkCooldownUntil = 999.0
                    candidateUnit.shield = 1f
                    checkNotNull(candidateUnit.pointDefense).apply {
                        energy = 0.1f
                        exhausted = true
                    }
                    rollbackCtx.units.getValue("f").factoryRally = Position(100.0, 100.0)
                }
            }

            val restoredUnit = rollbackCtx.units.getValue("a")
            val restored = rollbackCtx.currentStepState
            assertEquals(10.0, restored.customBalances.getValue("p1")["ore"])
            assertEquals(9.0, restored.slots.overlay(restoredUnit)?.resources?.get("ore"))
            assertEquals(setOf("stable"), restored.slots.overlay(restoredUnit)?.tags?.toSet())
            assertEquals(true, restoredUnit.submarineSurfaceIntent)
            assertEquals(1.25, restoredUnit.heightPhase)
            assertEquals(3.5f, restoredUnit.constructionElapsed)
            assertEquals(12.0, restoredUnit.blinkCooldownUntil)
            assertEquals(40f, restoredUnit.shield)
            assertEquals(0.75f, checkNotNull(restoredUnit.pointDefense).energy)
            assertEquals(false, checkNotNull(restoredUnit.pointDefense).exhausted)
            assertEquals(Position(360.0, 300.0), rollbackCtx.units.getValue("f").factoryRally)
            assertSame(beforeObs, rollbackCtx.observe())
            rollbackCtx.units.getValue("a").pointDefense = null
            controlCtx.units.getValue("a").pointDefense = null

            val actual = rollbackCtx.advance(Step(1, 1.0, "sim-tick"))
            val expected = controlCtx.advance(Step(1, 1.0, "sim-tick"))
            assertEquals(expected.units, actual.units)
            assertEquals(expected.projectiles, actual.projectiles)
            assertEquals(expected.combat, actual.combat)
            assertEquals(expected.economy?.balances, actual.economy?.balances)
            assertEquals(expected.production?.units, actual.production?.units)
        } finally {
            rollbackCtx.close()
            controlCtx.close()
        }
    }

    @Test
    fun headless_multi_step_advance_stays_lazy_and_preserves_snapshot_isolation_and_deferred_window_events() {
        val base = BuildingTestContent.scenario()
        val scene = base.copy(
            players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
            units = listOf(
                UnitSpawn("a", "p1", "c_tank", Position(110.0, 210.0), 90.0),
                UnitSpawn("b", "p2", "c_tank", Position(220.0, 210.0), 270.0),
                UnitSpawn("f", "p1", "landFactory", Position(360.0, 210.0), 0.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("a" to 8L, "b" to 9L, "f" to 10L), 11L),
        )
        val lazyCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        val eagerCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val nonce = "fedcba9876543210fedcba9876543210"
            for (ctx in listOf(lazyCtx, eagerCtx)) {
                assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-a", "p1", "a", "b", ctx.world)))
                assertIs<ActionResult.Accepted>(
                    ctx.submit(ProduceAction("prod-a", "p1", "f", "c_tank", nonce, ctx.world)),
                )
            }
            // Clear initial immediate action results into step 0
            var savedLazyStep5: Observation? = null
            var savedEagerStep5: Observation? = null
            var eagerFinalObs: Observation? = null
            var eagerFinalPlayer: PlayerObservation? = null

            for (step in 0L until 20L) {
                val lazyObs = lazyCtx.advance(Step(step, 1.0, "sim-tick"))
                val eagerObs = eagerCtx.advance(Step(step, 1.0, "sim-tick"))
                // Force eager materialization every step on eagerCtx
                eagerObs.units
                eagerFinalObs = eagerObs
                eagerFinalPlayer = eagerCtx.observePlayer(eagerCtx.world, "p1")
                if (step == 5L) {
                    savedLazyStep5 = lazyObs
                    savedEagerStep5 = eagerObs
                }
                assertFalse(lazyObs.isMaterialized, "Headless advance at step $step must not materialize payload")
            }

            assertEquals(0L, lazyCtx.materializedObservationCount)

            // Submit an immediate action after step 19 to ensure pre-mutation snapshot isolation holds
            for (ctx in listOf(lazyCtx, eagerCtx)) {
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("move-after", "p1", "a", Position(180.0, 260.0), ctx.world)),
                )
            }

            // Inspecting step 5 snapshot later must still reflect step 5 state, not step 19 or post-submit state
            val lazy5 = checkNotNull(savedLazyStep5)
            val eager5 = checkNotNull(savedEagerStep5)
            assertEquals(eager5.units, lazy5.units)
            assertEquals(eager5.projectiles, lazy5.projectiles)
            assertEquals(eager5.combat, lazy5.combat)
            assertEquals(eager5.economy?.balances, lazy5.economy?.balances)

            val lazyFinalObs = lazyCtx.observe()
            val expectedAfterSubmit = eagerCtx.observe()
            assertEquals(expectedAfterSubmit.units, lazyFinalObs.units)
            assertEquals(expectedAfterSubmit.combat, lazyFinalObs.combat)
            assertEquals(expectedAfterSubmit.events, lazyFinalObs.events)
            assertEquals(expectedAfterSubmit.actionResults, lazyFinalObs.actionResults)

            val lazyPlayer = lazyCtx.observePlayer(lazyCtx.world, "p1")
            val eagerPlayer = eagerCtx.observePlayer(eagerCtx.world, "p1")
            assertEquals(eagerPlayer.units, lazyPlayer.units)
            assertEquals(eagerPlayer.events, lazyPlayer.events)
            assertEquals(eagerPlayer.factoryQueues, lazyPlayer.factoryQueues)
            assertNotNull(eagerFinalObs)
            assertNotNull(eagerFinalPlayer)
        } finally {
            lazyCtx.close()
            eagerCtx.close()
        }

        // Verify multi-step deferred catchup window (materializeObservation = false on intermediate steps)
        // preserves intermediate events, projectile events, and sound triggers without loss or duplication.
        val deferredCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        val stepByStepCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        val listener = SoundListener(Position(165.0, 210.0), 400f)
        try {
            for (ctx in listOf(deferredCtx, stepByStepCtx)) {
                assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-w", "p1", "a", "b", ctx.world)))
            }
            val collectedStepEvents = mutableListOf<Event>()
            val collectedStepSounds = mutableListOf<String>()
            for (step in 0L..4L) {
                val isWindowEnd = step == 4L
                deferredCtx.advanceInternal(Step(step, 1.0, "sim-tick"), materializeObservation = isWindowEnd) {}
                val single = stepByStepCtx.advance(Step(step, 1.0, "sim-tick"))
                collectedStepEvents += single.events
                collectedStepSounds += stepByStepCtx.consumeSounds(stepByStepCtx.world, "p1", listener).sounds.map { it.eventId }
            }
            val windowObs = deferredCtx.observe()
            val windowSounds = deferredCtx.consumeSounds(deferredCtx.world, "p1", listener).sounds.map { it.eventId }
            assertEquals(collectedStepEvents, windowObs.events)
            assertEquals(collectedStepSounds, windowSounds)
            assertTrue(collectedStepSounds.isNotEmpty(), "Expected tank fire sound triggers in steps 0..4")
            // Consuming again on the same step must not replay already consumed sounds
            assertTrue(deferredCtx.consumeSounds(deferredCtx.world, "p1", listener).sounds.isEmpty())
        } finally {
            deferredCtx.close()
            stepByStepCtx.close()
        }
    }

    @Test
    fun between_step_reject_deferred_window_interleaved_submits_and_post_close_lazy_materialization_stay_isolated() {
        val base = BuildingTestContent.scenario()
        val scene = base.copy(
            players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
            units = listOf(
                UnitSpawn("a", "p1", "c_tank", Position(110.0, 210.0), 90.0),
                UnitSpawn("b", "p2", "c_tank", Position(220.0, 210.0), 270.0),
                UnitSpawn("f", "p1", "landFactory", Position(360.0, 210.0), 0.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("a" to 8L, "b" to 9L, "f" to 10L), 11L),
        )

        // 1. observe() unmaterialized -> rejected action (clears latestObservation) -> valid immediate action
        //    mutating unit state in place -> delayed read of earlier Observation.units preserves pre-mutation snapshot.
        val rejectIsoCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            rejectIsoCtx.advance(Step(0, 1.0, "sim-tick"))
            assertIs<ActionResult.Accepted>(
                rejectIsoCtx.submit(SelectAction("sel-pre", "p1", "a", rejectIsoCtx.world)),
            )
            val snapBeforeReject = rejectIsoCtx.observe()
            assertFalse(snapBeforeReject.isMaterialized)

            // Front-door rejection wipes latestObservation = null without mutating units
            assertIs<ActionResult.Rejected>(
                rejectIsoCtx.submit(MoveAction("bad-unit", "p1", "missing-unit", Position(150.0, 210.0), rejectIsoCtx.world)),
            )
            // Subsequent valid immediate order mutates 'a' taskQueue & economy in place
            assertIs<ActionResult.Accepted>(
                rejectIsoCtx.submit(MoveAction("good-move", "p1", "a", Position(180.0, 250.0), rejectIsoCtx.world)),
            )
            assertIs<ActionResult.Accepted>(
                rejectIsoCtx.submit(
                    ProduceAction("good-prod", "p1", "f", "c_tank", "11112222333344445555666677778888", rejectIsoCtx.world),
                ),
            )

            // Delayed materialization of snapBeforeReject must still show empty taskQueue and pre-production balance
            val preUnitA = snapBeforeReject.units.single { it.unitId == "a" }
            assertTrue(preUnitA.tasks.isEmpty(), "Snapshot before reject+move must keep empty taskQueue")
            assertEquals(1750L, checkNotNull(snapBeforeReject.economy).balances.getValue("p1"))

            val postObs = rejectIsoCtx.observe()
            assertEquals(listOf(UnitTaskKind.MOVE), postObs.units.single { it.unitId == "a" }.tasks.map { it.kind })
            assertTrue(checkNotNull(postObs.economy).balances.getValue("p1") < 1750L)
        } finally {
            rejectIsoCtx.close()
        }

        // 2. materializeObservation = false step -> immediate submit(A1) -> observePlayer -> immediate submit(A2)
        //    -> observePlayer must match normal mode without duplicating A1 or deferred window events.
        val defInterleave = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        val normInterleave = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            for (ctx in listOf(defInterleave, normInterleave)) {
                assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-init", "p1", "a", "b", ctx.world)))
                ctx.advance(Step(0L, 1.0, "sim-tick"))
            }
            for (step in 1L..3L) {
                defInterleave.advanceInternal(Step(step, 1.0, "sim-tick"), materializeObservation = false) {}
                normInterleave.advance(Step(step, 1.0, "sim-tick"))
            }
            for (ctx in listOf(defInterleave, normInterleave)) {
                assertIs<ActionResult.Accepted>(ctx.submit(SelectAction("imm-a1", "p1", "a", ctx.world)))
            }
            val defP1AfterA1 = defInterleave.observePlayer(defInterleave.world, "p1")
            val normP1AfterA1 = normInterleave.observePlayer(normInterleave.world, "p1")
            assertEquals(listOf("imm-a1"), defP1AfterA1.actionResults.map { it.actionId })
            assertEquals(normP1AfterA1.actionResults, defP1AfterA1.actionResults)

            for (ctx in listOf(defInterleave, normInterleave)) {
                assertIs<ActionResult.Accepted>(ctx.submit(SelectAction("imm-a2", "p1", "f", ctx.world)))
            }
            val defP1AfterA2 = defInterleave.observePlayer(defInterleave.world, "p1")
            val normP1AfterA2 = normInterleave.observePlayer(normInterleave.world, "p1")
            assertEquals(listOf("imm-a1", "imm-a2"), defP1AfterA2.actionResults.map { it.actionId })
            assertEquals(normP1AfterA2.actionResults, defP1AfterA2.actionResults)
            assertEquals(
                defP1AfterA1.events.count { it.kind == "projectile-fired" },
                defP1AfterA2.events.count { it.kind == "projectile-fired" },
                "Deferred window combat events must not duplicate across interleaved between-step observePlayer calls",
            )
        } finally {
            defInterleave.close()
            normInterleave.close()
        }

        // 3. Unmaterialized Observation materialized for the very first time AFTER ctx.close() preserves full snapshot.
        val postCloseLazyCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        val postCloseRefCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        val unmaterializedStep0: Observation
        val unmaterializedStep3: Observation
        val refStep0: Observation
        val refStep3: Observation
        try {
            val nonce = "aaaa1111bbbb2222cccc3333dddd4444"
            for (ctx in listOf(postCloseLazyCtx, postCloseRefCtx)) {
                assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-pc", "p1", "a", "b", ctx.world)))
                assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("prod-pc", "p1", "f", "c_tank", nonce, ctx.world)))
            }
            unmaterializedStep0 = postCloseLazyCtx.advance(Step(0, 1.0, "sim-tick"))
            refStep0 = postCloseRefCtx.advance(Step(0, 1.0, "sim-tick")).also { it.units }
            for (s in 1L..2L) {
                postCloseLazyCtx.advance(Step(s, 1.0, "sim-tick"))
                postCloseRefCtx.advance(Step(s, 1.0, "sim-tick")).also { it.units }
            }
            unmaterializedStep3 = postCloseLazyCtx.advance(Step(3, 1.0, "sim-tick"))
            refStep3 = postCloseRefCtx.advance(Step(3, 1.0, "sim-tick")).also { it.units }
            assertFalse(unmaterializedStep0.isMaterialized)
            assertFalse(unmaterializedStep3.isMaterialized)
            assertEquals(0L, postCloseLazyCtx.materializedObservationCount)
        } finally {
            assertEquals(CloseResult.Closed, postCloseLazyCtx.close())
            assertEquals(CloseResult.Closed, postCloseRefCtx.close())
        }
        // Materialize AFTER close()
        assertEquals(refStep0.units, unmaterializedStep0.units)
        assertEquals(refStep0.combat, unmaterializedStep0.combat)
        assertEquals(refStep0.economy?.balances, unmaterializedStep0.economy?.balances)
        assertEquals(refStep3.units, unmaterializedStep3.units)
        assertEquals(refStep3.projectiles, unmaterializedStep3.projectiles)
        assertEquals(refStep3.combat, unmaterializedStep3.combat)
        assertEquals(refStep3.economy?.queuedProduction, unmaterializedStep3.economy?.queuedProduction)
        assertEquals(refStep3.production?.units, unmaterializedStep3.production?.units)
    }

    @Test
    fun content_pack_opening_accepts_p1_through_p10_and_rejects_invalid_seat_ids() {
        val root = Files.createTempDirectory("p018-001-ten-seat-pack-").toRealPath()
        try {
            val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of)
                ?: Path.of("../../SimulationTest/public/inputs")
            val unitsDir = root.resolve("units")
            val mapsDir = root.resolve("maps")
            val assetsDir = root.resolve("assets")
            Files.createDirectories(unitsDir)
            Files.createDirectories(mapsDir)
            Files.createDirectories(assetsDir)

            val tankSource = fixtures.resolve("three-format-tanks/ini/units")
            for (img in listOf("tank.png", "tank_dead.png", "tank_turret.png")) {
                Files.copy(tankSource.resolve(img), unitsDir.resolve(img))
            }
            val tankIni = Files.readString(tankSource.resolve("tank.ini"))
                .replace("name: c_tank", "name: seat_tank")
                .replace("overrideAndReplace: tank", "")
            Files.writeString(unitsDir.resolve("tank.ini"), tankIni)

            val combatFixture = fixtures.resolve("production-combat/combat")
            Files.copy(combatFixture.resolve("assets/terrain.png"), assetsDir.resolve("terrain.png"))
            val mapSource = combatFixture.resolve("maps")
            Files.walk(mapSource, 1).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { file ->
                    Files.copy(file, mapsDir.resolve(file.fileName))
                }
            }

            val tenSpawnsJson = (1..10).joinToString(",") { seat ->
                val x = 40 + seat * 30
                """{"id":"u$seat","owner":"p$seat","type":"seat_tank","x":$x,"y":120,"heading":90}"""
            }
            val manifest = root.resolve("pack.json")
            fun writeManifestWithSpawns(spawnsJson: String) {
                Files.writeString(
                    manifest,
                    """
                    {
                      "format": "rw-reforge.content-pack.v1",
                      "id": "ten.seat.test",
                      "name": "Ten Seat Test",
                      "units": [{"type": "tank", "file": "units/tank.ini"}],
                      "opening": {
                        "map": "maps/p001-controlled.tmx",
                        "credits": 4000,
                        "opponentCredits": 4000,
                        "units": [$spawnsJson]
                      }
                    }
                    """.trimIndent(),
                )
            }

            writeManifestWithSpawns(tenSpawnsJson)
            val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root)).value
            val opening = assertNotNull(loaded.opening)
            assertEquals((1..10).map { "p$it" }, opening.units.map { it.ownerPlayerId })

            for (invalidOwner in listOf("p0", "p11", "p01", "P1", "player1")) {
                writeManifestWithSpawns(
                    """{"id":"bad","owner":"$invalidOwner","type":"seat_tank","x":80,"y":120,"heading":0}""",
                )
                val err = assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(root)).error
                assertEquals(ContentErrorCode.MALFORMED_SYNTAX, err.code, "Owner=$invalidOwner")
                assertEquals("opening.units[0].owner", err.field, "Owner=$invalidOwner")
            }
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { owned ->
                    require(owned.toAbsolutePath().normalize().startsWith(root))
                    Files.deleteIfExists(owned)
                }
            }
        }
    }

    @Test
    fun building_work_validate_envelope_accepts_32_lowercase_hex_and_rejects_invalid_nonces() {
        val dummyWorld = WorldHandle("test:1")
        fun build(nonce: String, pos: Position = Position(100.0, 100.0)) =
            BuildAction("act-1", "p1", "builder-1", "landFactory", pos, nonce, dummyWorld)

        assertNull(BuildingWork.validateEnvelope(build("0123456789abcdef0123456789abcdef")))
        for (badNonce in listOf(
            "",
            "0123456789abcdef0123456789abcde",
            "0123456789abcdef0123456789abcdef0",
            "0123456789ABCDEF0123456789abcdef",
            "0123456789abcdef0123456789abcdeg",
            "01234567-89ab-cdef-0123-456789abcdef",
        )) {
            val err = assertNotNull(BuildingWork.validateEnvelope(build(badNonce)), "Expected error for $badNonce")
            assertEquals("invalid-building-nonce", err.code)
        }
        val nanErr = assertNotNull(BuildingWork.validateEnvelope(build("0123456789abcdef0123456789abcdef", Position(Double.NaN, 10.0))))
        assertEquals("invalid-target", nanErr.code)
    }
}
