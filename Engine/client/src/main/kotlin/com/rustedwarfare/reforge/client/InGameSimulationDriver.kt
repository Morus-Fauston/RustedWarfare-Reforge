package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Deep module driving single-frame simulation stepping, frame-budget pacing, authorized sound
 * consumption, joystick/keyboard/edge camera steering, settlement progression, and HUD event
 * ingestion (`ENG-P024-006`).
 */
internal class InGameSimulationDriver(
    private val touchControlsProvider: () -> Boolean,
    private val developmentProvider: () -> Boolean,
    private val evidence: ClientEvidence,
    private val hotspotProfiler: LiveHotspotProfiler,
    private val userSettingsProvider: () -> UserSettings,
    private val hudEvents: HudEventStream,
    private val messageStreamState: MatchMessageStreamState,
    private val uiAudio: ClientUiAudioRouter,
    private val nanoTimeProvider: () -> Long = System::nanoTime,
) {
    internal constructor(
        touchControls: Boolean,
        development: Boolean,
        evidence: ClientEvidence,
        hotspotProfiler: LiveHotspotProfiler,
        userSettingsProvider: () -> UserSettings,
        hudEvents: HudEventStream,
        messageStreamState: MatchMessageStreamState,
        uiAudio: ClientUiAudioRouter,
    ) : this(
        touchControlsProvider = { touchControls },
        developmentProvider = { development },
        evidence = evidence,
        hotspotProfiler = hotspotProfiler,
        userSettingsProvider = userSettingsProvider,
        hudEvents = hudEvents,
        messageStreamState = messageStreamState,
        uiAudio = uiAudio,
    )

    private var nativeHz = 60
    private var nextDisplaySample = 0L

    private fun targetFps(now: Long): Int {
        val limit = userSettingsProvider().frameRateLimit.fps
        if (limit > 0) return limit
        if (nextDisplaySample == 0L || now >= nextDisplaySample) {
            nativeHz = Gdx.graphics.displayMode.refreshRate.takeIf { it > 0 } ?: 60
            nextDisplaySample = now + 500_000_000L
        }
        return nativeHz
    }

    internal companion object {
        const val MAX_HOST_FRAME_DELTA_SECONDS: Double = 0.10

        fun advanceFrame(
            clock: OfflineStepClock,
            session: SandboxSession,
            realSeconds: Double,
            canContinueFrame: (Int) -> Boolean,
            drainPublishedSounds: () -> Unit = {},
            tick: (Boolean) -> Unit,
        ): OfflinePacingFrame {
            var published = session.publishedFrameCount
            val frame = clock.advanceWithLastFlag(realSeconds, canContinueFrame) { last ->
                tick(last)
                if (session.publishedFrameCount != published) {
                    published = session.publishedFrameCount
                    drainPublishedSounds()
                }
            }
            // An earlier publish says nothing about the last step if the budget cut the frame short.
            session.flushPendingRenderFrame()
            if (session.publishedFrameCount != published) drainPublishedSounds()
            return frame
        }

        // Reserve the recent draw cost plus input and publication time, even during catch-up.
        fun simulationBudget(renderNanos: Long, fps: Int = 60): Long =
            (1_080_000_000L / fps.coerceAtLeast(1) - renderNanos - 1_000_000L).coerceAtLeast(1_000_000L)

        fun canFitStep(
            completed: Int,
            elapsed: Long,
            budget: Long,
            finished: Boolean = false,
            target: Int = 1,
        ): Boolean {
            val average = elapsed / completed
            // Intermediate steps usually defer observation until the last step.
            // Allow up to half a step (at most 1 ms) for that publication.
            // With fewer than half the target steps there are fewer events to publish.
            val publication = minOf(average / 2, if (completed * 2 < target) 500_000L else 1_000_000L)
            return !finished && elapsed + average + publication < budget
        }
    }

    private val touchControls: Boolean get() = touchControlsProvider()
    private val development: Boolean get() = developmentProvider()
    val stepClock = OfflineStepClock()
    var lastPacingFrame = OfflinePacingFrame(0, 0.0)
        private set
    var ignoreNextHostFrame = true
    private var clampFirstRenderedFrameDelta = true
    private var lastSimFrameNanos: Long = 0L
    private var lastPacingRecordedNanos = 0L

    var lastFrameMs: Float = 0f
        private set
    var maxFrameMsWindow: Float = 0f
        private set
    private var maxFrameMsResetTimer: Float = 0f

    private var lastObservedEventSampleId: String? = null
    private val lastObservedActionResultIds = LinkedHashSet<String>()
    private val knownOwnBlueprintsById = LinkedHashMap<String, com.rustedwarfare.reforge.core.sim.ConstructionBlueprint>()
    private var lastArrivalNoticeKey: String? = null

    fun resetForNewMatch() {
        lastObservedEventSampleId = null
        lastObservedActionResultIds.clear()
        knownOwnBlueprintsById.clear()
        lastArrivalNoticeKey = null
        stepClock.reset()
        lastPacingFrame = OfflinePacingFrame(0, 0.0)
        ignoreNextHostFrame = true
        clampFirstRenderedFrameDelta = true
        lastSimFrameNanos = 0L
        lastPacingRecordedNanos = 0L
    }

    fun onPause() {
        stepClock.discardCatchup()
        ignoreNextHostFrame = true
        clampFirstRenderedFrameDelta = true
        lastSimFrameNanos = 0L
    }

    fun onResumed() {
        stepClock.discardCatchup()
        ignoreNextHostFrame = true
        clampFirstRenderedFrameDelta = true
        lastSimFrameNanos = 0L
    }

    /**
     * Computes true monotonic wall-clock frame delta via [nanoTimeProvider] (default `System.nanoTime()`),
     * avoiding LibGDX's 5-frame smoothed `Gdx.graphics.deltaTime`:
     * - Barrier frame 0 after match load/pause/resume returns `0.0` while anchoring [lastSimFrameNanos];
     * - First active rendered frame clamps measured monotonic delta to `<= 1/60s`;
     * - Subsequent active frames clamp measured monotonic delta to `[0.0, 0.10s]`.
     */
    internal fun consumeMonotonicFrameDeltaSeconds(nowNanos: Long = nanoTimeProvider()): Double {
        val rawDelta = if (lastSimFrameNanos == 0L) {
            1.0 / 60.0
        } else {
            ((nowNanos - lastSimFrameNanos).coerceAtLeast(0L)).toDouble() / 1_000_000_000.0
        }
        lastSimFrameNanos = nowNanos
        return when {
            ignoreNextHostFrame -> {
                ignoreNextHostFrame = false
                0.0
            }
            clampFirstRenderedFrameDelta -> {
                clampFirstRenderedFrameDelta = false
                rawDelta.coerceAtMost(1.0 / 60.0)
            }
            else -> rawDelta.coerceIn(0.0, MAX_HOST_FRAME_DELTA_SECONDS)
        }
    }

    fun recordSimulationControl(action: String, generation: Long, session: SandboxSession?) {
        lastPacingRecordedNanos = 0L
        evidence.record("simulation-control") {
            mapOf(
                "generation" to generation,
                "action" to action,
                "rate" to stepClock.rate.multiplier,
                "paused" to stepClock.isPaused,
                "stepIndex" to session?.observation?.stepIndex,
            )
        }
    }

    fun recordSimulationPacing(generation: Long, session: SandboxSession?) {
        if (evidence === ClientEvidence.NONE) return
        val now = System.nanoTime()
        if (lastPacingRecordedNanos != 0L && now - lastPacingRecordedNanos < 500_000_000L) return
        lastPacingRecordedNanos = now
        evidence.record("simulation-pacing") {
            mapOf(
                "generation" to generation,
                "rate" to stepClock.rate.multiplier,
                "paused" to stepClock.isPaused,
                "actualMultiplier" to stepClock.actualMultiplier,
                "frameSteps" to lastPacingFrame.executedSteps,
                "pendingSteps" to lastPacingFrame.pendingSteps,
                "stepIndex" to session?.observation?.stepIndex,
                "hostNanos" to now,
            )
        }
    }

    fun stepSimulation(
        current: SandboxSession?,
        graphics: SandboxGraphics?,
        sounds: SoundPlayback?,
        scriptedCamera: OfflineCameraController?,
        cameraJoystick: FixedCameraJoystick,
        cameraJoystickActive: Boolean,
        commandConsoleOpen: Boolean,
        hudMenuOpen: Boolean,
        inMatchSettingsOpen: Boolean,
        debugEnabled: Boolean,
        actorsInitialized: Boolean,
        stage: Stage?,
        hudActionPanel: HudActionPanel?,
        settlementOverlay: MatchSettlementOverlay?,
        lastMouseMovedScreenX: Int,
        lastMouseMovedScreenY: Int,
        paused: Boolean,
        loading: Boolean,
        generation: Long,
        computeVisibleWorldRect: (MapProjection?) -> Rectangle?,
        onTakeCameraFromJoystick: () -> Unit,
        onRecordCameraJoystickPanned: (Int?, Long) -> Unit,
        onTakeOverCamera: (String) -> Unit,
        onReleaseSounds: () -> Unit,
        onSettlementBannerOpened: () -> Unit,
        onCameraPanned: () -> Unit = {},
        isPanKeySuppressed: (Int) -> Boolean = { false },
        lockedPanChordForKey: (Int) -> KeyChord? = { null },
        onHudDirty: () -> Unit,
    ): Boolean {
        val profilingMatchFrame = current != null && !paused && !loading && !ignoreNextHostFrame
        if (profilingMatchFrame) {
            hotspotProfiler.beginMatchFrame()
        } else if (current != null) {
            hotspotProfiler.suspendWindow()
            current.simHotspotCollector.reset()
            current.drainPublishFrameNanos()
        }
        var frameMonotonicDeltaSec = 0.0
        if (current != null && !paused) {
            val elapsed = consumeMonotonicFrameDeltaSeconds()
            frameMonotonicDeltaSec = elapsed
            sounds?.beginFrame()
            try {
                val simFrameStartNanos = System.nanoTime()
                if (!current.isMatchFinished) {
                    val frameBudgetNs = simulationBudget(hotspotProfiler.recentRenderNanos, targetFps(simFrameStartNanos))
                    lastPacingFrame = advanceFrame(
                        stepClock, current, elapsed,
                        canContinueFrame = { completed ->
                            val simElapsed = System.nanoTime() - simFrameStartNanos
                            canFitStep(completed, simElapsed, frameBudgetNs, current.isMatchFinished, stepClock.rate.multiplier)
                        },
                        drainPublishedSounds = {
                            sounds?.let { player ->
                                val sndStart = if (profilingMatchFrame) System.nanoTime() else 0L
                                player.consume(current.consumeSounds(checkNotNull(graphics).projection.soundListener()))
                                if (profilingMatchFrame) {
                                    hotspotProfiler.addClientStageNanos(HotspotStage.CLIENT_OBSERVE, System.nanoTime() - sndStart)
                                }
                            }
                        },
                    ) { isLastSubstep ->
                        val publishRender = isLastSubstep || current.requiresPerStepObservation(scriptedCamera != null)
                        current.tick(publishRenderFrame = publishRender)
                        if (publishRender) scriptedCamera?.let(current::updateCamera)
                    }
                    if (profilingMatchFrame) hotspotProfiler.addDiscardedSteps(stepClock.discardedSteps)
                } else {
                    lastPacingFrame = OfflinePacingFrame(0, 0.0)
                }
                if (profilingMatchFrame) {
                    hotspotProfiler.absorbSimCollector(current.simHotspotCollector)
                    hotspotProfiler.addClientStageNanos(HotspotStage.CLIENT_OBSERVE, current.drainPublishFrameNanos())
                }
                if (cameraJoystickActive) {
                    graphics?.projection?.let { map ->
                        if (cameraJoystick.apply(map, elapsed, onTakeCameraFromJoystick)) {
                            onRecordCameraJoystickPanned(cameraJoystick.pointer, generation)
                        }
                    }
                }
                if (!touchControls && !commandConsoleOpen && !hudMenuOpen && !inMatchSettingsOpen &&
                    (!actorsInitialized || settlementOverlay?.blocksBattlefieldInput != true) &&
                    (!actorsInitialized || stage?.keyboardFocus !is TextField)
                ) {
                    graphics?.projection?.let { map ->
                        val us = userSettingsProvider()
                        val (uiDx, uiDy) = InGameHotkeyRegistry.computeCameraPanDeltaUi(
                            deltaSeconds = elapsed.toFloat(),
                            panSensitivity = us.cameraPanSensitivity,
                            isKeyPressed = { Gdx.input.isKeyPressed(it) },
                            windowEdgeScrollEnabled = us.windowEdgeScroll,
                            pointerScreenX = lastMouseMovedScreenX,
                            pointerScreenY = lastMouseMovedScreenY,
                            windowWidth = Gdx.graphics.width,
                            windowHeight = Gdx.graphics.height,
                            allowEdgeScroll = !messageStreamState.historyOpen,
                            keyBindings = us.keyBindings,
                            suppressReplayBoundKeys = current.isReplaySession,
                            isPanKeySuppressed = isPanKeySuppressed,
                            lockedPanChordForKey = lockedPanChordForKey,
                        )
                        if (uiDx != 0.0 || uiDy != 0.0) {
                            onTakeOverCamera("keyboard-or-edge-pan")
                            map.panBy(uiDx, uiDy)
                            onCameraPanned()
                            evidence.record("camera") {
                                mapOf("reason" to "keyboard-or-edge-pan", "center" to map.camera.center.fields(), "zoom" to map.camera.zoom)
                            }
                        }
                    }
                }
                recordSimulationPacing(generation, current)
            } catch (failure: Exception) {
                preserveFailure(failure) { onReleaseSounds() }
                throw failure
            }
            val evtStart = if (profilingMatchFrame) System.nanoTime() else 0L
            val dt = frameMonotonicDeltaSec.toFloat().coerceAtLeast(0f)
            hudEvents.update(dt)
            messageStreamState.update(dt)
            if (actorsInitialized && hudActionPanel != null && settlementOverlay != null && stage != null) {
                hudActionPanel.tickEffects(dt)
                val prevPhase = settlementOverlay.phase
                settlementOverlay.stepAndObserve(current, dt) {
                    onSettlementBannerOpened()
                }
                if (settlementOverlay.phase != prevPhase) {
                    if (settlementOverlay.phase == SettlementOverlayPhase.EXPANDED) {
                        stage.scrollFocus = settlementOverlay.defaultScrollActor
                    } else if (stage.scrollFocus === settlementOverlay.defaultScrollActor) {
                        stage.scrollFocus = null
                    }
                    onHudDirty()
                }
            }
            syncHudEventsFromSession(current, scriptedCamera, graphics?.projection, debugEnabled, computeVisibleWorldRect)
            if (profilingMatchFrame) {
                hotspotProfiler.addClientStageNanos(HotspotStage.CLIENT_OBSERVE, System.nanoTime() - evtStart)
            }
        }
        val frameDt = if (frameMonotonicDeltaSec > 0.0) frameMonotonicDeltaSec.toFloat() else Gdx.graphics.deltaTime.coerceAtLeast(0f)
        lastFrameMs = frameDt * 1000f
        maxFrameMsResetTimer += frameDt
        if (maxFrameMsResetTimer >= 2.0f) {
            maxFrameMsResetTimer = 0f
            maxFrameMsWindow = lastFrameMs
        } else if (lastFrameMs > maxFrameMsWindow) {
            maxFrameMsWindow = lastFrameMs
        }
        return profilingMatchFrame
    }

    internal fun syncHudEventsFromSession(
        current: SandboxSession,
        scriptedCamera: OfflineCameraController?,
        projection: MapProjection?,
        debugEnabled: Boolean,
        computeVisibleWorldRect: (MapProjection?) -> Rectangle?,
    ) {
        val obs = current.observation
        hudEvents.setCameraFollowing(scriptedCamera?.followsUnit == true)
        messageStreamState.ingestSessionObservation(
            session = current,
            viewportWorldBounds = computeVisibleWorldRect(projection),
            audioRouter = uiAudio,
        )
        if (obs.sampleId != lastObservedEventSampleId) {
            lastObservedEventSampleId = obs.sampleId
            for (result in obs.actionResults) {
                if (result is ActionResult.Rejected) {
                    val key = "${result.actionId}:${result.error.code}"
                    if (lastObservedActionResultIds.add(key)) {
                        hudEvents.pushRejectionCode(result.error.code, showRawCode = development || debugEnabled)
                        uiAudio.play(ClientUiSoundCue.UI_ERROR)
                    }
                }
            }
            while (lastObservedActionResultIds.size > 128) {
                val iter = lastObservedActionResultIds.iterator()
                if (iter.hasNext()) {
                    iter.next()
                    iter.remove()
                } else {
                    break
                }
            }
            for (event in obs.events) {
                if (event.kind == "blueprint-invalidated-fog") {
                    val removedBp = event.unitId?.let { knownOwnBlueprintsById.remove(it) }
                    val msg = if (removedBp != null) {
                        val bName = current.localizedUnitTitle(removedBp.desiredTypeId, UiStrings.currentLanguage, panel = false)
                        UiStrings.format("bp.invalidatedFog", "NAME" to bName)
                    } else {
                        UiStrings.get("bp.invalidatedFogGeneric")
                    }
                    hudEvents.pushWarning(msg)
                    messageStreamState.pushEntry(
                        stepIndex = obs.stepIndex,
                        bodyText = msg,
                        category = MatchFeedCategory.SEAT_STATUS,
                        worldJump = removedBp?.position,
                        isAlert = true,
                    )
                    uiAudio.play(ClientUiSoundCue.UI_ERROR)
                }
            }
            for (bp in obs.constructionBlueprints) {
                if (bp.ownerPlayerId == obs.playerId) {
                    knownOwnBlueprintsById[bp.blueprintId] = bp
                }
            }
            if (knownOwnBlueprintsById.size > 256) {
                val activeIds = obs.constructionBlueprints.mapTo(HashSet()) { it.blueprintId }
                knownOwnBlueprintsById.keys.retainAll(activeIds)
            }
            val arrivals = current.selectedMoveArrivals
            if (arrivals.isNotEmpty()) {
                val maxStep = arrivals.maxOf { it.stepIndex }
                val arrivalKey = "$maxStep:" + arrivals.joinToString("|") { m ->
                    "${m.originalTarget.x.toInt()},${m.originalTarget.y.toInt()}:${m.stoppedAt.x.toInt()},${m.stoppedAt.y.toInt()}"
                }
                if (arrivalKey != lastArrivalNoticeKey) {
                    lastArrivalNoticeKey = arrivalKey
                    val msg = if (arrivals.size > 1) {
                        UiStrings.format("arrivalDeviatedMulti", "N" to arrivals.size)
                    } else {
                        UiStrings.get("arrivalDeviated")
                    }
                    hudEvents.pushInfo(msg)
                }
            }
        }
    }
}
