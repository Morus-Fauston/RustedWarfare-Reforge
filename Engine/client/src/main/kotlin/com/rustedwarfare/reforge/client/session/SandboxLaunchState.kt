package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.client.save.*
import java.nio.file.Path
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*

/** A package opening owns its players and spawn points, independently of the map picker. */
internal fun SkirmishLaunchConfig.packSceneOptions(base: SandboxOptions): SandboxOptions =
    applyToSandboxOptions(base, allowSandboxDeployment = true).copy(
        localPlayerId = null, playerColorOverrides = emptyMap(), matchRulesContract = null,
        seatDisplayNames = emptyMap(), seatAiDifficulties = emptyMap(), seatAiPersonalities = emptyMap(), spectatorMode = false,
    )

internal data class SandboxConfiguration(val root: Path, val options: SandboxOptions,
    val visuals: VisualAssetSelection = VisualAssetSelection(), val contentPack: ContentPackChoice? = null,
    val testScenario: TestScenarioChoice? = null,
    val skirmishMapPath: Path? = null,
    val skirmishMapName: String? = null,
    val catalogScenarioId: String? = null,
    val skirmishLaunchConfig: SkirmishLaunchConfig? = null,
    val resumedMap: MapPickerEntry? = null,
    val replay: com.rustedwarfare.reforge.core.sim.replay.ReplayTape? = null,
    val replaySourcePath: Path? = null,
    val embeddedTerrain: com.rustedwarfare.reforge.core.content.MapDefinition? = null,
    val embeddedMapPackage: com.rustedwarfare.reforge.core.content.LoadedMapPackage? = null) {
    constructor(root: Path, options: SandboxOptions) : this(root, options, VisualAssetSelection(), null)
}
internal data class SandboxLoad(val generation: Long, val configuration: SandboxConfiguration, val resume: SavedGame? = null)

/** Owned by the presentation thread; a cancelled generation can never become a match. */
internal class SandboxLaunchState(initial: SandboxConfiguration) {
    private enum class Phase { EDITING, LOADING, RUNNING }
    private var phase = Phase.EDITING
    var generation = 0L
        private set
    var configuration: SandboxConfiguration = initial
        private set
    val canEdit: Boolean get() = phase == Phase.EDITING

    fun configure(value: SandboxConfiguration) {
        check(canEdit) { "Exit the match before changing its configuration" }
        configuration = value
    }

    fun start(): SandboxLoad {
        check(canEdit) { "A match is already loading or running" }
        return beginLoad()
    }

    private var serial = 0L
    private var replacement: SandboxLoad? = null

    fun planReplacement(value: SandboxConfiguration, game: SavedGame? = null): SandboxLoad {
        check(phase == Phase.RUNNING)
        return SandboxLoad(++serial, value, game).also { replacement = it }
    }

    fun cancelReplacement(request: SandboxLoad) {
        if (replacement === request) replacement = null
    }

    fun reopen(): SandboxLoad = planReplacement(configuration)

    private fun beginLoad(): SandboxLoad {
        generation = ++serial
        phase = Phase.LOADING
        return SandboxLoad(generation, configuration)
    }

    fun activate(expectedGeneration: Long?, prepared: PreparedMatch): ActivationResult {
        val request = prepared.request
        val eligible = when (phase) {
            Phase.EDITING -> false
            Phase.LOADING -> generation == request.generation
            Phase.RUNNING -> replacement === request
        }
        if (!eligible || expectedGeneration != request.generation || !prepared.pending) {
            prepared.close()
            return ActivationResult.STALE
        }
        // Single host-thread commit. No callbacks into observers until both owners have switched.
        val active = prepared.transfer()
        phase = Phase.RUNNING
        configuration = request.configuration
        generation = request.generation
        replacement = null
        active.retire()
        active.announce()
        return ActivationResult.ACTIVE
    }

    fun fail(candidate: Long): Boolean {
        if (phase != Phase.LOADING || candidate != generation) return false
        exit()
        return true
    }

    fun exit() {
        replacement = null
        generation = ++serial
        phase = Phase.EDITING
    }
}
