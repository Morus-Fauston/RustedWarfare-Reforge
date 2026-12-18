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
    val resumedMap: MapPickerEntry? = null) {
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

    /** Reserve the exit/start pair without publishing either transition until resources are ready. */
    fun planReplacement(value: SandboxConfiguration, game: SavedGame): SandboxLoad {
        check(phase == Phase.RUNNING)
        return SandboxLoad(generation + 2, value, game)
    }

    fun beginReplacement(candidate: SandboxLoad) {
        check(phase == Phase.RUNNING && candidate.generation == generation + 2)
        exit()
        configure(candidate.configuration)
        start()
    }

    fun reopen(): SandboxLoad {
        check(!canEdit) { "Start a match before reopening it" }
        return beginLoad()
    }

    private fun beginLoad(): SandboxLoad {
        generation++
        phase = Phase.LOADING
        return SandboxLoad(generation, configuration)
    }

    fun complete(candidate: Long): Boolean {
        if (phase != Phase.LOADING || candidate != generation) return false
        phase = Phase.RUNNING
        return true
    }

    fun fail(candidate: Long): Boolean {
        if (phase != Phase.LOADING || candidate != generation) return false
        exit()
        return true
    }

    fun exit() {
        generation++
        phase = Phase.EDITING
    }
}
