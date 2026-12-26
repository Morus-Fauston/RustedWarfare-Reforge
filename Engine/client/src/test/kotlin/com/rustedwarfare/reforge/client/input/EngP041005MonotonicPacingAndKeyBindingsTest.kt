package com.rustedwarfare.reforge.client.input

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.utils.Array
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Acceptance suite for `ENG-P041-005` (`v0.11.19`):
 * - Monotonic `System.nanoTime()` frame delta clamping (`<= 100ms` on 500ms hang);
 * - `OfflineStepClock` `<= 1.05x` recovery anti-overshoot across `4x` and `8x` with `discardedSteps` accounting
 *   and continuous step indices;
 * - Dual-scope (`IN_MATCH` vs `REPLAY`) `KeyBindings` cross-scope reuse, same-scope conflict swap,
 *   `settings.json` persistence, reset defaults, HUD action keycap badge synchronization, and zero
 *   `ENG-P041-003` `ReplayDirectorHotkeys` / `FRONTIER-STUB` residue.
 */
class EngP041005MonotonicPacingAndKeyBindingsTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `monotonic frame delta clamps 500ms window hang to at most 100ms and clamps first frame to 1_60s`() {
        var nowNanos = 1_000_000_000L
        val driver = InGameSimulationDriver(
            touchControlsProvider = { false },
            developmentProvider = { false },
            evidence = ClientEvidence.NONE,
            hotspotProfiler = LiveHotspotProfiler(),
            userSettingsProvider = { UserSettings() },
            hudEvents = HudEventStream(),
            messageStreamState = MatchMessageStreamState(),
            uiAudio = ClientUiAudioRouter(PlaybackSoundFactory { throw AssertionError("unused") }, { 0f }),
            nanoTimeProvider = { nowNanos },
        )

        // Frame 0 (initial load/ignore frame) returns 0.0 and establishes the monotonic anchor.
        val initDt = driver.consumeMonotonicFrameDeltaSeconds()
        assertEquals(0.0, initDt, 1e-9)

        // First rendered frame is clamped to 1/60s even after a long load stall.
        nowNanos += 400_000_000L
        val firstDt = driver.consumeMonotonicFrameDeltaSeconds()
        assertEquals(1.0 / 60.0, firstDt, 1e-9)

        // Normal 60Hz frame (~16.67ms).
        nowNanos += 16_666_667L
        val normalDt = driver.consumeMonotonicFrameDeltaSeconds()
        assertEquals(0.016666667, normalDt, 1e-6)

        // 500ms window drag / OS stall MUST be clamped strictly to <= 100ms (0.10s).
        nowNanos += 500_000_000L
        val hungDt = driver.consumeMonotonicFrameDeltaSeconds()
        assertTrue(hungDt <= InGameSimulationDriver.MAX_HOST_FRAME_DELTA_SECONDS + 1e-12, "Expected <= 0.10s, got $hungDt")
        assertEquals(0.10, hungDt, 1e-9)

        // Resume resets monotonic anchor: first post-resume frame ignores stall (0.0), next clamps to 1/60s.
        driver.onResumed()
        nowNanos += 10_000_000_000L
        assertEquals(0.0, driver.consumeMonotonicFrameDeltaSeconds(), 1e-9)
        nowNanos += 500_000_000L
        assertEquals(1.0 / 60.0, driver.consumeMonotonicFrameDeltaSeconds(), 1e-9)
    }

    @Test
    fun `OfflineStepClock enforces continuous 0_5s sliding window across 0_5x to 8x and advances real world stepIndex without gaps`() {
        val fixtures = Path.of(
            System.getProperty("p001.inputs.dir")
                ?: Path.of(checkNotNull(System.getProperty("public.fixtures.dir")))
                    .resolve("content-movement-knowledge/P001-移动沙盒输入").toString(),
        )
        val loaded = ControlledScenario.load(fixtures)

        // 1) Cross-bucket counterexample (100ms + 30 * 16.5ms -> (0.095s, 0.595s] window) + erratic jitter across all 5 tiers (0.5x..8x)
        data class TierCase(val label: String, val rate: OfflineRate, val halfSpeed: Boolean, val targetMultiplier: Double)
        val tiers = listOf(
            TierCase("0.5x", OfflineRate.NORMAL, true, 0.5),
            TierCase("1x", OfflineRate.NORMAL, false, 1.0),
            TierCase("2x", OfflineRate.DOUBLE, false, 2.0),
            TierCase("4x", OfflineRate.QUADRUPLE, false, 4.0),
            TierCase("8x", OfflineRate.OCTUPLE, false, 8.0),
        )
        val frameSequenceNanos = buildList {
            add(100_000_000L)
            repeat(30) { add(16_500_000L) }
            repeat(15) {
                add(80_000_000L)
                add(14_000_000L)
                add(16_500_000L)
            }
        }
        for (tier in tiers) {
            val clock = OfflineStepClock().apply { setRate(tier.rate, halfRateSubsteps = tier.halfSpeed) }
            var halfPhase = false
            var independentWallNs = 0L
            var cumulativeScheduled = 0.0
            var cumulativeAccounted = 0.0
            val commitHistory = ArrayList<Pair<Long, Int>>(frameSequenceNanos.size)
            val maxStepsPerHalfSec = kotlin.math.floor(0.5 * 60.0 * tier.targetMultiplier * OfflineStepClock.MAX_RECOVERY_MULTIPLIER + 1e-9).toInt()
            for (dtNs in frameSequenceNanos) {
                independentWallNs += dtNs
                val dtSec = dtNs.toDouble() / 1_000_000_000.0
                cumulativeScheduled += dtSec * 60.0 * tier.rate.multiplier
                var effectiveStepsThisFrame = 0
                val frame = clock.advance(dtSec) {
                    if (tier.halfSpeed) {
                        halfPhase = !halfPhase
                        if (halfPhase) effectiveStepsThisFrame++
                    } else {
                        effectiveStepsThisFrame++
                    }
                }
                cumulativeAccounted += frame.executedSteps + clock.discardedSteps
                assertEquals(
                    cumulativeScheduled,
                    cumulativeAccounted + frame.pendingSteps,
                    1e-7,
                    "Step budget conservation failed for ${tier.label} at t=${independentWallNs}ns",
                )
                commitHistory += independentWallNs to effectiveStepsThisFrame
                val windowSteps = commitHistory
                    .filter { (tsNs, _) -> tsNs > independentWallNs - 500_000_000L }
                    .sumOf { it.second }
                assertTrue(
                    windowSteps <= maxStepsPerHalfSec,
                    "Continuous (T-0.5s, T] window at ${tier.label} t=${independentWallNs}ns executed $windowSteps > $maxStepsPerHalfSec steps",
                )
            }
        }

        // 2) Real simulation world stepIndex continuity (never a local counter!) across 4x & 8x slow-frame recovery
        for (rate in listOf(OfflineRate.QUADRUPLE, OfflineRate.OCTUPLE)) {
            SandboxSession(loaded, ClientEvidence.NONE, SandboxOptions(deploymentEnabled = true)).use { session ->
                val clock = OfflineStepClock().apply { setRate(rate) }
                val committedWorldSteps = mutableListOf<Long>()
                var totalDiscarded = 0.0

                repeat(8) {
                    val frame = clock.advance(0.080) {
                        session.tick(publishRenderFrame = true)
                        committedWorldSteps += session.observation.stepIndex
                    }
                    assertTrue(frame.executedSteps <= rate.multiplier + 1)
                    totalDiscarded += clock.discardedSteps
                }
                assertTrue(totalDiscarded > 0.0)

                val maxAllowedMultiplier = rate.multiplier * OfflineStepClock.MAX_RECOVERY_MULTIPLIER
                val observedWindows = mutableListOf<Double>()
                repeat(120) {
                    val frame = clock.advance(1.0 / 60.0) {
                        session.tick(publishRenderFrame = true)
                        committedWorldSteps += session.observation.stepIndex
                    }
                    assertTrue(frame.executedSteps <= rate.multiplier + 1)
                    clock.actualMultiplier?.let(observedWindows::add)
                }
                assertTrue(observedWindows.isNotEmpty())
                for (measured in observedWindows) {
                    assertTrue(
                        measured <= maxAllowedMultiplier + 1e-6,
                        "Recovery window multiplier $measured exceeded <= $maxAllowedMultiplier cap at $rate",
                    )
                }
                assertTrue(committedWorldSteps.size > 100)
                for (idx in committedWorldSteps.indices) {
                    assertEquals(
                        idx.toLong(),
                        committedWorldSteps[idx],
                        "Authoritative SimulationContext stepIndex must advance 0, 1, ..., N-1 without gaps",
                    )
                }
            }
        }
    }

    @Test
    fun `dual-scope KeyBindings allows cross-scope reuse, swaps same-scope conflicts atomically, persists to settings_json, and resets cleanly`() {
        val settingsFile = tempDir.resolve("keybindings-settings.json")
        val store = UserSettingsStore(settingsFile)

        // 1. Cross-scope reuse: bind IN_MATCH ATTACK_MOVE and REPLAY REPLAY_TOGGLE_TIMELINE_CHART to the same key 'Z' -> ZERO conflict!
        val zChord = KeyChord(Input.Keys.Z)
        val r1 = store.effective.keyBindings.rebind(KeyBindAction.ATTACK_MOVE, zChord, swapOnConflict = false)
        assertTrue(r1 is KeyRebindResult.Applied)
        val r2 = r1.bindings.rebind(KeyBindAction.REPLAY_TOGGLE_TIMELINE_CHART, zChord, swapOnConflict = false)
        assertTrue(r2 is KeyRebindResult.Applied, "Cross-scope binding of identical key must succeed with zero conflict")
        assertEquals(zChord, r2.bindings.chordOf(KeyBindAction.ATTACK_MOVE))
        assertEquals(zChord, r2.bindings.chordOf(KeyBindAction.REPLAY_TOGGLE_TIMELINE_CHART))

        // 2. Same-scope conflict detection: bind IN_MATCH STOP to 'Z' (currently occupied by IN_MATCH ATTACK_MOVE) -> Conflict!
        val conflict = r2.bindings.rebind(KeyBindAction.STOP, zChord, swapOnConflict = false)
        assertTrue(conflict is KeyRebindResult.Conflict)
        assertEquals(KeyBindAction.ATTACK_MOVE, conflict.conflictingAction)
        assertEquals(zChord, conflict.candidate)

        // 3. Atomic swap on conflict: STOP gets 'Z' and ATTACK_MOVE receives STOP's previous chord ('S').
        val swapped = r2.bindings.rebind(KeyBindAction.STOP, zChord, swapOnConflict = true)
        assertTrue(swapped is KeyRebindResult.Applied)
        assertEquals(KeyBindAction.ATTACK_MOVE, swapped.swappedWith)
        assertEquals(zChord, swapped.bindings.chordOf(KeyBindAction.STOP))
        assertEquals(KeyChord(Input.Keys.S), swapped.bindings.chordOf(KeyBindAction.ATTACK_MOVE))

        // 4. Reserved primary keys (Esc, Shift, Ctrl, Alt) must be rejected.
        assertEquals(KeyRebindResult.RejectedReserved, swapped.bindings.rebind(KeyBindAction.PATROL, KeyChord(Input.Keys.ESCAPE)))
        assertEquals(KeyRebindResult.RejectedReserved, swapped.bindings.rebind(KeyBindAction.PATROL, KeyChord(Input.Keys.SHIFT_LEFT)))

        // 5. Modifier chord support + persistence round-trip via settings.json.
        val ctrlF8 = KeyChord(Input.Keys.F8, ctrl = true)
        val withMod = (swapped.bindings.rebind(KeyBindAction.QUICK_SAVE, ctrlF8) as KeyRebindResult.Applied).bindings
        store.update { it.copy(keyBindings = withMod) }
        val reloaded = UserSettingsStore(settingsFile).effective.keyBindings
        assertEquals(withMod, reloaded)
        assertEquals("Z", reloaded.badgeOf(KeyBindAction.STOP))
        assertEquals("S", reloaded.badgeOf(KeyBindAction.ATTACK_MOVE))
        assertEquals("Ctrl+F8", reloaded.badgeOf(KeyBindAction.QUICK_SAVE))
        assertEquals("Z", reloaded.badgeOf(KeyBindAction.REPLAY_TOGGLE_TIMELINE_CHART))

        // 6. Settings panel UI flow: capture -> conflict modal -> confirmConflictSwap -> Reset All.
        val dummyFont = BitmapFont(BitmapFont.BitmapFontData(), Array.with(TextureRegion()), true)
        val skin = Skin()
        val appShell = AppShell(initialRoute = OutGameRoute.SETTINGS)
        val screen = SettingsScreen(
            skin = skin,
            appShell = appShell,
            settingsStore = store,
            themeProvider = UiThemeProvider { UiTheme.builtIn(BuiltInUiThemeId.DARK) },
            fontsProvider = { null },
            fallbackFontProvider = { dummyFont },
            onNavigateBack = {},
        )
        screen.isVisible = true
        screen.selectCategory(SettingsCategory.KEYBINDINGS)
        screen.updateLayout(1280f, 720f)

        val panel = screen.keyBindingsPanel
        panel.beginCapture(KeyBindAction.PATROL)
        assertEquals(KeyBindAction.PATROL, panel.capturingAction)
        // Pressing 'Z' triggers same-scope conflict with STOP (currently bound to 'Z').
        assertTrue(screen.handleKeyDown(Input.Keys.Z))
        assertNotNull(panel.pendingConflict)
        assertEquals(KeyBindAction.STOP, panel.pendingConflict!!.conflictingAction)
        // Confirming swap atomically exchanges PATROL ('P') <-> STOP ('Z').
        panel.confirmConflictSwap()
        assertNull(panel.pendingConflict)
        assertEquals(KeyChord(Input.Keys.Z), store.effective.keyBindings.chordOf(KeyBindAction.PATROL))
        assertEquals(KeyChord(Input.Keys.P), store.effective.keyBindings.chordOf(KeyBindAction.STOP))

        // Reset All restores canonical zero-conflict defaults.
        panel.resetAllButton.triggerClick()
        assertEquals(KeyBindings.DEFAULT, store.effective.keyBindings)
        assertEquals(KeyBindings.DEFAULT, UserSettingsStore(settingsFile).effective.keyBindings)
        screen.close()
    }

    @Test
    fun `dual-scope keybinding dispatch and HUD action card badges reflect live rebinds`() {
        val fixtures = Path.of(
            System.getProperty("p001.inputs.dir")
                ?: Path.of(checkNotNull(System.getProperty("public.fixtures.dir")))
                    .resolve("content-movement-knowledge/P001-移动沙盒输入").toString(),
        )
        val loaded = ControlledScenario.load(fixtures)
        SandboxSession(loaded, ClientEvidence.NONE, SandboxOptions(deploymentEnabled = true)).use { session ->
            val combatType = loaded.unitDefinitions.entries.firstOrNull { (_, def) ->
                def.movement.type == MovementType.LAND && def.combat != null
            }?.key ?: loaded.unitDefinitions.entries.first { (_, def) ->
                def.movement.type != MovementType.NONE
            }.key
            session.submitSandboxBatch(
                SandboxCommand.SpawnBatch(
                    listOf(SandboxCommand.Deployment("u1", SandboxCommand.Spawn(combatType, Position(120.0, 120.0), "p1"))),
                ),
            )
            session.tick()
            val spawned = session.observation.units.last { it.ownerPlayerId == "p1" && it.typeId == combatType }
            session.selectBox(
                Position(spawned.position.x - 16.0, spawned.position.y - 16.0),
                Position(spawned.position.x + 16.0, spawned.position.y + 16.0),
            )
            assertTrue(session.selectedIds.isNotEmpty())
            assertTrue(session.canPatrol, "Expected mobile unit to support common commands")

            // Rebind ATTACK_MOVE -> Z, STOP -> X (swapping with BUILD_TURRET_T1), and PATROL -> K.
            val customBindings = (
                (
                    (KeyBindings.DEFAULT.rebind(KeyBindAction.ATTACK_MOVE, KeyChord(Input.Keys.Z), swapOnConflict = true) as KeyRebindResult.Applied)
                        .bindings.rebind(KeyBindAction.STOP, KeyChord(Input.Keys.X), swapOnConflict = true) as KeyRebindResult.Applied
                    ).bindings.rebind(KeyBindAction.PATROL, KeyChord(Input.Keys.K), swapOnConflict = true) as KeyRebindResult.Applied
                ).bindings

            // Verify HUD action card badges immediately mirror the rebound keycaps.
            val snap = HudActionProjection.projectActionList(
                session = session,
                touchControls = false,
                keyBindings = customBindings,
            )
            val stopCmd = snap.commonCommands.first { it.id == "stop" }
            val patrolCmd = snap.commonCommands.first { it.id == "choose-patrol" }
            assertEquals("X", stopCmd.hotkey)
            assertEquals("K", patrolCmd.hotkey)
            snap.commonCommands.firstOrNull { it.id == "choose-attack-move" }?.let { attackMoveCmd ->
                assertEquals("Z", attackMoveCmd.hotkey)
            }

            // Verify InGameHotkeyRegistry resolves the rebound keys and ignores old unbound 'A' (shared by desktop & Android external keyboard).
            assertFalse(InputControlMode.AUTO.resolveTouchControls(isAndroidPlatform = true, hasExternalPointerOrKeyboard = true))
            assertEquals(InGameHotkeyAction.ATTACK_MOVE, InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.Z, customBindings))
            assertEquals(InGameHotkeyAction.STOP, InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.X, customBindings))
            assertEquals(InGameHotkeyAction.PATROL, InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.K, customBindings))
            assertNull(InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.A, customBindings))

            // Verify camera panning honors rebound camera keys.
            val panBindings = (KeyBindings.DEFAULT.rebind(KeyBindAction.CAMERA_RIGHT, KeyChord(Input.Keys.L), swapOnConflict = true) as KeyRebindResult.Applied).bindings
            val (uiDx, uiDy) = InGameHotkeyRegistry.computeCameraPanDeltaUi(
                deltaSeconds = 1f / 60f,
                panSensitivity = 1f,
                isKeyPressed = { it == Input.Keys.L },
                windowEdgeScrollEnabled = false,
                pointerScreenX = 400,
                pointerScreenY = 300,
                windowWidth = 1280,
                windowHeight = 720,
                allowEdgeScroll = false,
                keyBindings = panBindings,
            )
            assertTrue(uiDx < 0.0, "Rebound CAMERA_RIGHT ('L') should pan camera right (negative uiDx), got $uiDx")
            assertEquals(0.0, uiDy, 1e-9)
        }
    }

    @Test
    fun `zero ReplayDirectorHotkeys or ENG-P041-003 FRONTIER-STUB residue remains in client sources`() {
        val clientMain = listOf(
            Paths.get("src/main/kotlin/com/rustedwarfare/reforge/client"),
            Paths.get("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client"),
        ).first { Files.isDirectory(it) }

        val legacyStubFile = clientMain.resolve("replay/ReplayDirectorHotkeys.kt")
        assertFalse(Files.exists(legacyStubFile), "Legacy ReplayDirectorHotkeys.kt frontier stub must be removed")

        val hits = mutableListOf<String>()
        Files.walk(clientMain).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.forEach { file ->
                val text = Files.readString(file)
                if (text.contains("FRONTIER-STUB") ||
                    (file.fileName.toString() != "KeyBindings.kt" && text.contains("ReplayDirectorHotkeys"))
                ) {
                    hits += file.fileName.toString()
                }
            }
        }
        assertTrue(hits.isEmpty(), "Residual ReplayDirectorHotkeys / FRONTIER-STUB references found in: $hits")
    }

    @Test
    fun `explicit Shift and Alt custom chords take priority over unmodified single-key actions without breaking RTS modifiers`() {
        // Keep ATTACK_MOVE = A (unmodified), bind BUILD_TURRET_T1 = Shift+A and PATROL = Alt+A (zero conflict).
        val r1 = KeyBindings.DEFAULT.rebind(KeyBindAction.BUILD_TURRET_T1, KeyChord(Input.Keys.A, shift = true)) as KeyRebindResult.Applied
        val custom = (r1.bindings.rebind(KeyBindAction.PATROL, KeyChord(Input.Keys.A, alt = true)) as KeyRebindResult.Applied).bindings

        // Explicit Shift+A and Alt+A MUST resolve to BUILD_TURRET_T1 / PATROL, NEVER shadowed by ATTACK_MOVE(A).
        assertEquals(InGameHotkeyAction.BUILD_TURRET_T1, InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.A, custom, shift = true))
        assertEquals(InGameHotkeyAction.PATROL, InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.A, custom, alt = true))
        assertEquals(InGameHotkeyAction.ATTACK_MOVE, InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.A, custom))

        // Meanwhile, an unmodified key WITHOUT an explicit Shift+Key competitor (e.g., GUARD = G) still preserves RTS Shift queue append!
        assertEquals(InGameHotkeyAction.GUARD, InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.G, custom, shift = true))

        // And Alt+F (TOGGLE_MINIMAP_COLOR) owned by non-discrete IN_MATCH action must NOT fall through to FORMATION_DEPLOY(F).
        assertNull(InGameHotkeyRegistry.resolveDiscreteAction(Input.Keys.F, custom, alt = true))
    }

    @Test
    fun `replay scope stays orthogonal from camera pan and IN_MATCH pause and never disrupts director follow`() {
        // 1. Default REPLAY_BACK_10S / REPLAY_FWD_10S use COMMA / PERIOD — zero collision with arrow-key camera pan.
        assertEquals(KeyChord(Input.Keys.COMMA), KeyBindings.DEFAULT.chordOf(KeyBindAction.REPLAY_BACK_10S))
        assertEquals(KeyChord(Input.Keys.PERIOD), KeyBindings.DEFAULT.chordOf(KeyBindAction.REPLAY_FWD_10S))
        val (defaultPanDx, _) = InGameHotkeyRegistry.computeCameraPanDeltaUi(
            deltaSeconds = 1f / 60f,
            panSensitivity = 1f,
            isKeyPressed = { it == Input.Keys.LEFT },
            windowEdgeScrollEnabled = false,
            pointerScreenX = 400,
            pointerScreenY = 300,
            windowWidth = 1280,
            windowHeight = 720,
            allowEdgeScroll = false,
            keyBindings = KeyBindings.DEFAULT,
            suppressReplayBoundKeys = true,
        )
        assertTrue(defaultPanDx > 0.0, "Arrow LEFT pan still works in replay when REPLAY_BACK_10S is COMMA")

        // 2. Even if user manually rebinds REPLAY_BACK_10S to LEFT, replay camera pan suppresses LEFT so director follow is never interrupted.
        val reboundLeft = (KeyBindings.DEFAULT.rebind(KeyBindAction.REPLAY_BACK_10S, KeyChord(Input.Keys.LEFT), swapOnConflict = true) as KeyRebindResult.Applied).bindings
        val (suppressedDx, suppressedDy) = InGameHotkeyRegistry.computeCameraPanDeltaUi(
            deltaSeconds = 1f / 60f,
            panSensitivity = 1f,
            isKeyPressed = { it == Input.Keys.LEFT },
            windowEdgeScrollEnabled = false,
            pointerScreenX = 400,
            pointerScreenY = 300,
            windowWidth = 1280,
            windowHeight = 720,
            allowEdgeScroll = false,
            keyBindings = reboundLeft,
            suppressReplayBoundKeys = true,
        )
        assertEquals(0.0, suppressedDx, 1e-9)
        assertEquals(0.0, suppressedDy, 1e-9)

        // 3. Rebinding REPLAY_TOGGLE_PAUSE to 'P' keeps IN_MATCH TOGGLE_PAUSE = SPACE isolated so pressing SPACE in replay NEVER leaks pause!
        val replayPauseP = (KeyBindings.DEFAULT.rebind(KeyBindAction.REPLAY_TOGGLE_PAUSE, KeyChord(Input.Keys.P), swapOnConflict = true) as KeyRebindResult.Applied).bindings
        assertEquals(KeyChord(Input.Keys.SPACE), replayPauseP.chordOf(KeyBindAction.TOGGLE_PAUSE))
        assertEquals(KeyChord(Input.Keys.P), replayPauseP.chordOf(KeyBindAction.REPLAY_TOGGLE_PAUSE))
        assertFalse(replayPauseP.matches(KeyBindAction.REPLAY_TOGGLE_PAUSE, Input.Keys.SPACE))
        assertTrue(replayPauseP.matches(KeyBindAction.REPLAY_TOGGLE_PAUSE, Input.Keys.P))
    }
}
