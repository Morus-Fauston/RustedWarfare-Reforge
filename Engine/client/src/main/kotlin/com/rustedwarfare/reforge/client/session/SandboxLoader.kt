package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.client.outgame.SeatPersonality
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.content.ContentSourceIdentity
import com.rustedwarfare.reforge.core.content.ContentResult
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Executors
import java.util.concurrent.Future
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*

internal fun validateSandboxPack(root: Path, choice: ContentPackChoice): TestScenarioChoice {
    val scene = contentPackScenario(root, choice.revalidate())
    when (val result = SimulationContext.initialize(scene)) {
        is InitResult.Accepted -> result.context.close()
        is InitResult.Rejected -> error("${result.error.code}: ${result.error.message}")
    }
    choice.revalidate()
    return TestScenarioChoice.fromPack(root, choice, scene)
}

// The preset loader resolves exactly one map from its root. Record its actual choice without
// reimplementing its unit rules or probing the filesystem for other possible maps.
private fun preparePreset(root: Path, choice: ContentPackChoice): PreparedControlledScenario {
    val selected = mutableListOf<Path>()
    val sourceRoot = object : Path by root {
        override fun resolve(other: String): Path = root.resolve(other).also(selected::add)
    }
    val scene = contentPackScenario(sourceRoot, choice)
    val inputs = if (choice.content.openingPack == null) {
        ScenarioInputs(listOf(selected.single()), useScenarioImages = true)
    } else ScenarioInputs()
    return PreparedControlledScenario(scene, emptyList(), inputs)
}

private fun pairedInputs(choice: TestScenarioChoice): List<Path> {
    // Only evidence capture needs the paired files outside the package. Revalidate before use.
    choice.verifyStable()
    val document = com.badlogic.gdx.utils.JsonReader().parse(readUtf8Text(choice.seed))
    return listOf(choice.seed) + document.get("testScene").get("files").map { entry ->
        choice.root.resolve(entry.name).normalize().also { require(it.startsWith(choice.root)) }
    }
}

internal data class SandboxPreparationTiming(val startedNanos: Long, val scenarioPreparedNanos: Long,
    val visualsPreparedNanos: Long, val completedNanos: Long)

/** Explicit paths selected by the loader in addition to the already verified content sources. */
internal class ScenarioInputs(
    files: List<Path> = emptyList(),
    override val manifest: Path? = null,
    override val absentManifest: Path? = null,
    override val useScenarioImages: Boolean = manifest != null || absentManifest != null,
    seed: TestScenarioChoice? = null,
) : LoadedSandbox.Inputs {
    override val files: List<Path> by lazy { seed?.let(::pairedInputs) ?: files }
}

@ConsistentCopyVisibility
data class LoadedSandbox internal constructor(val scenario: Scenario, val visuals: PreparedVisualAssets?, val renderResources: SandboxRenderResources,
                         val contentSources: List<ContentSourceIdentity> = emptyList(), val inputRoot: Path? = null,
                         val contentPack: ContentPackChoice? = null, internal val preparationTiming: SandboxPreparationTiming? = null,
                         val startupNotices: List<String> = emptyList(),
                         val resolvedLocalPlayerId: String? = null,
                         val playerColorOverrides: Map<String, Int> = emptyMap(),
                         val seatDisplayNames: Map<String, String> = emptyMap(),
                         internal val seatAiDifficulties: Map<String, SkirmishAiDifficulty> = emptyMap(),
                         internal val seatAiPersonalities: Map<String, SeatPersonality> = emptyMap(),
                         internal val unitLocalizedTexts: Map<String, LocalizedUnitText> = LocalizedMetadata.readUnitTexts(contentSources, inputRoot),
                         val catalogEntry: com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry? = null,
    val inputs: Inputs = ScenarioInputs(),
    internal val mapSounds: Map<String, com.rustedwarfare.reforge.core.content.MapPackageBinaryAsset> = emptyMap(),
) {
    /** Only the input provenance needed by platform evidence writers. */
    interface Inputs {
        val files: List<Path>
        val manifest: Path?
        val absentManifest: Path?
        val useScenarioImages: Boolean
    }

    internal fun effectiveOptions(baseOpts: SandboxOptions) = baseOpts.copy(
        localPlayerId = this.resolvedLocalPlayerId ?: baseOpts.localPlayerId,
        playerColorOverrides = if (this.playerColorOverrides.isNotEmpty()) this.playerColorOverrides else baseOpts.playerColorOverrides,
        seatDisplayNames = if (this.seatDisplayNames.isNotEmpty()) this.seatDisplayNames else baseOpts.seatDisplayNames,
        seatAiDifficulties = if (this.seatAiDifficulties.isNotEmpty()) this.seatAiDifficulties else baseOpts.seatAiDifficulties,
        seatAiPersonalities = if (this.seatAiDifficulties.isNotEmpty()) this.seatAiPersonalities else baseOpts.seatAiPersonalities,
        matchRulesContract = scenario.matchRulesContract ?: baseOpts.matchRulesContract,
        unitLocalizedTexts = if (this.unitLocalizedTexts.isNotEmpty()) this.unitLocalizedTexts else baseOpts.unitLocalizedTexts,
    )

    constructor(
        scenario: Scenario,
        visuals: PreparedVisualAssets?,
        renderResources: SandboxRenderResources,
    ) : this(
        scenario = scenario,
        visuals = visuals,
        renderResources = renderResources,
        contentSources = emptyList(),
    )
}

/** The render thread alone consumes results. Cancelled jobs never publish a world or own GL resources. */
class SandboxLoader internal constructor(private val load: ((Path) -> Scenario)?) : AutoCloseable {
    constructor() : this(null)
    private val executor = Executors.newSingleThreadExecutor { job -> Thread(job, "p001-content").apply { isDaemon = true } }
    private var pending: Future<Result<LoadedSandbox>>? = null

    fun request(root: Path, prepareVisuals: (() -> PreparedVisualAssets)? = null) {
        begin(root, null, prepareVisuals)
    }

    fun requestPack(root: Path, contentPack: ContentPackChoice, prepareVisuals: (() -> PreparedVisualAssets)? = null) {
        begin(root, contentPack, prepareVisuals)
    }

    fun requestTestScenario(choice: TestScenarioChoice, prepareVisuals: (() -> PreparedVisualAssets)? = null) {
        begin(choice.root, choice.content, prepareVisuals, choice)
    }

    internal fun requestCatalogScenario(
        entry: com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry,
        root: Path,
        contentPack: ContentPackChoice?,
        prepareVisuals: (() -> PreparedVisualAssets)? = null,
        config: SkirmishLaunchConfig? = null,
    ) {
        cancel()
        pending = executor.submit<Result<LoadedSandbox>> { runCatching {
            val startedNanos = System.nanoTime()
            val checked = contentPack?.revalidate()
            val autoPack = if (checked == null && java.nio.file.Files.isRegularFile(root.resolve("pack.json"))) {
                when (val loadedPack = com.rustedwarfare.reforge.core.content.ContentLoader.loadContentPack(root)) {
                    is ContentResult.Success -> ContentPackChoice(loadedPack.value, loadedPack.value.units.keys.first())
                    is ContentResult.Failure -> null
                }
            } else null
            val effectivePack = checked ?: autoPack ?: fallbackCatalogPack(root)
            val baseDefs = effectivePack?.content?.units
                ?: ControlledScenario.prepare(root).scenario.unitDefinitions
            val launch = catalogLaunch(entry, baseDefs, config)
            val scene = launch.scenario
            val scenarioPreparedNanos = System.nanoTime()
            val visuals = prepareVisuals?.invoke()?.let { before -> effectivePack?.let { contentPackVisuals(before, it) } ?: before }
            val visualsPreparedNanos = System.nanoTime()
            val resources = SandboxRenderResources.from(scene).withPlayerColorOverrides(launch.colors, launch.local)
            val catalogVisualAliases = mapOf(
                "c_tank" to listOf("c_tank", "tank"),
                "fast_scout" to listOf("c_tank", "tank"),
                "slow_heavy" to listOf("heavyTank", "c_mammothTank", "megaTank", "mammothTank", "c_tank", "tank"),
                "helicopter" to listOf("helicopter", "c_helicopter"),
            )
            val renderResources = visuals?.let {
                resources.bindVisuals(it, useScenarioTerrain = false, unitVisualAliases = catalogVisualAliases)
            } ?: resources
            checked?.content?.verifyStable()?.let { stable ->
                if (stable is ContentResult.Failure) error(stable.error.describe())
            }
            visuals?.verifyForPublication()
            val notices = listOfNotNull(entry.knownLimitation)
            LoadedSandbox(
                scenario = scene,
                visuals = visuals,
                renderResources = renderResources,
                contentSources = effectivePack?.content?.sources ?: emptyList(),
                inputRoot = root.toAbsolutePath().normalize(),
                contentPack = effectivePack,
                preparationTiming = SandboxPreparationTiming(startedNanos, scenarioPreparedNanos, visualsPreparedNanos, System.nanoTime()),
                startupNotices = notices,
                catalogEntry = entry,
                resolvedLocalPlayerId = launch.local,
                playerColorOverrides = launch.colors,
                seatDisplayNames = launch.names,
                seatAiDifficulties = launch.difficulties,
                seatAiPersonalities = launch.personalities,
            )
        } }
    }

    private fun fallbackCatalogPack(root: Path): ContentPackChoice? {
        val builtIn = com.rustedwarfare.reforge.core.content.ContentLoader.loadBuiltInCorePack()
        if (builtIn is ContentResult.Success && builtIn.value.units.isNotEmpty()) {
            return ContentPackChoice(builtIn.value, builtIn.value.units.keys.first())
        }
        val candidates = listOf(
            root.resolve("../reforge-core"),
            Paths.get("test-scenarios/inputs/reforge-core"),
            Paths.get("Engine/core/src/main/resources/content/reforge-core"),
            root.resolve("../phase-seven-sandbox/json/package"),
            Paths.get("test-scenarios/inputs/phase-seven-sandbox/json/package"),
            Paths.get("SimulationTest/public/inputs/phase-seven-sandbox/json/package"),
            root.resolve("package"),
            root.resolve("json/package"),
            root.resolve("../phase-six-a-sandbox/json/package"),
            Paths.get("test-scenarios/inputs/phase-six-a-sandbox/json/package"),
            Paths.get("SimulationTest/public/inputs/phase-six-a-sandbox/json/package"),
        )
        for (candidate in candidates) {
            val normalized = candidate.toAbsolutePath().normalize()
            if (java.nio.file.Files.isRegularFile(normalized.resolve("pack.json"))) {
                val loaded = com.rustedwarfare.reforge.core.content.ContentLoader.loadContentPack(normalized)
                if (loaded is ContentResult.Success && loaded.value.units.isNotEmpty()) {
                    return ContentPackChoice(loaded.value, loaded.value.units.keys.first())
                }
            }
        }
        return null
    }

    internal fun requestSkirmishMap(
        mapPath: Path,
        root: Path,
        contentPack: ContentPackChoice?,
        originalDirectory: Path? = null,
        displayName: String? = null,
        skirmishLaunchConfig: SkirmishLaunchConfig? = null,
        embeddedTerrain: com.rustedwarfare.reforge.core.content.MapDefinition? = null,
        embeddedMapPackage: com.rustedwarfare.reforge.core.content.LoadedMapPackage? = null,
        prepareVisuals: (() -> PreparedVisualAssets)? = null,
    ) {
        cancel()
        pending = executor.submit<Result<LoadedSandbox>> { runCatching {
            val startedNanos = System.nanoTime()
            val checked = contentPack?.revalidate()
            val preferCoreBuiltin = checked == null &&
                root.toString().replace('\\', '/').endsWith("phase-six-a-sandbox/json")
            val directPackDir = when {
                checked != null || preferCoreBuiltin -> null
                java.nio.file.Files.isRegularFile(root.resolve("pack.json")) -> root
                java.nio.file.Files.isRegularFile(root.resolve("package/pack.json")) -> root.resolve("package")
                else -> null
            }
            val autoPack = when {
                preferCoreBuiltin -> {
                    when (val builtIn = com.rustedwarfare.reforge.core.content.ContentLoader.loadBuiltInCorePack()) {
                        is ContentResult.Success -> ContentPackChoice(builtIn.value, builtIn.value.units.keys.first())
                        is ContentResult.Failure -> null
                    }
                }
                directPackDir != null -> {
                    when (val loadedPack = com.rustedwarfare.reforge.core.content.ContentLoader.loadContentPack(directPackDir)) {
                        is ContentResult.Success -> ContentPackChoice(loadedPack.value, loadedPack.value.units.keys.first())
                        is ContentResult.Failure -> null
                    }
                }
                else -> null
            }
            val controlledDefs = if (checked == null && autoPack == null && java.nio.file.Files.isDirectory(root)) {
                runCatching { ControlledScenario.prepare(root).scenario.unitDefinitions }.getOrNull()
            } else null
            val effectivePack = checked ?: autoPack ?: if (controlledDefs == null) fallbackCatalogPack(root) else null
            val definitions = effectivePack?.content?.units ?: controlledDefs ?: ControlledScenario.prepare(root).scenario.unitDefinitions
            val effectiveEmbeddedMap = embeddedMapPackage?.defaultSubWorld?.map ?: embeddedTerrain
            val built = if (effectiveEmbeddedMap == null) {
                TmxSkirmishScenarioBuilder.build(mapPath, definitions, originalDirectory, displayName, skirmishLaunchConfig)
            } else TmxSkirmishScenarioBuilder.buildFromMap(mapPath, effectiveEmbeddedMap, definitions, displayName, skirmishLaunchConfig)
            val mapName = mapPath.fileName?.toString().orEmpty()
            val isMapPkg = effectiveEmbeddedMap == null && (
                mapName.endsWith(".map", ignoreCase = true) ||
                    mapName.equals("map.json", ignoreCase = true) ||
                    java.nio.file.Files.isDirectory(mapPath)
                )
            val needsExplicitSubWorlds = { pkg: com.rustedwarfare.reforge.core.content.LoadedMapPackage ->
                pkg.worlds.size > 1 ||
                    pkg.defaultWorldId != com.rustedwarfare.reforge.core.sim.Scenario.DEFAULT_SUB_WORLD_ID ||
                    pkg.worlds.any { it.wakeOnEnter }
            }
            var mapSounds = emptyMap<String, com.rustedwarfare.reforge.core.content.MapPackageBinaryAsset>()
            fun attachMapPackage(base: Scenario, pkg: com.rustedwarfare.reforge.core.content.LoadedMapPackage): Scenario {
                mapSounds = pkg.privateAssets.filterKeys { it.startsWith("assets/sounds/") }
                val withWorlds = if (needsExplicitSubWorlds(pkg)) {
                    val subWorlds = pkg.worlds.map { sw ->
                        com.rustedwarfare.reforge.core.sim.ScenarioSubWorld(
                            worldId = sw.id,
                            map = if (sw.id == pkg.defaultWorldId) base.map else sw.map,
                            wakeOnEnter = sw.wakeOnEnter,
                            initiallySelectable = sw.initiallySelectable,
                            displayName = sw.rulesOverride["title"],
                        )
                    }
                    val remappedUnits = if (pkg.defaultWorldId != base.defaultWorldId) {
                        base.units.map { u ->
                            if (u.worldId == null || u.worldId == base.defaultWorldId) u.copy(worldId = pkg.defaultWorldId) else u
                        }
                    } else base.units
                    base.copy(subWorlds = subWorlds, defaultWorldId = pkg.defaultWorldId, units = remappedUnits)
                } else base
                return if (pkg.compiledScript != null || pkg.entryScript != null || pkg.scripts.isNotEmpty()) {
                    withWorlds.copy(
                        compiledScript = pkg.compiledScript,
                        scriptEntry = pkg.entryScript,
                        scriptSources = pkg.scripts,
                    )
                } else withWorlds
            }
            val scene = if (embeddedMapPackage != null) {
                attachMapPackage(built.scenario, embeddedMapPackage)
            } else if (isMapPkg) {
                val pkgRes = com.rustedwarfare.reforge.core.content.ContentLoader.loadMapPackage(mapPath)
                if (pkgRes is ContentResult.Success) attachMapPackage(built.scenario, pkgRes.value) else built.scenario
            } else built.scenario
            val scenarioPreparedNanos = System.nanoTime()
            val visuals = prepareVisuals?.invoke()?.let { before -> effectivePack?.let { contentPackVisuals(before, it) } ?: before }
            val visualsPreparedNanos = System.nanoTime()
            val resources = SandboxRenderResources.from(scene)
                .withPlayerColorOverrides(built.playerColorOverrides, built.localPlayerId)
            val originalTilesetRoot = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(originalDirectory).firstOrNull()
            val renderResources = visuals?.let { resources.bindVisuals(it, useScenarioTerrain = false, originalTilesetRoot = originalTilesetRoot) }
                ?: resources.resolveTileAtlases(null, originalTilesetRoot)
            checked?.content?.verifyStable()?.let { stable ->
                if (stable is ContentResult.Failure) error(stable.error.describe())
            }
            visuals?.verifyForPublication()
            LoadedSandbox(
                scenario = scene,
                visuals = visuals,
                renderResources = renderResources,
                contentSources = effectivePack?.content?.sources ?: emptyList(),
                inputRoot = root.toAbsolutePath().normalize(),
                contentPack = effectivePack,
                preparationTiming = SandboxPreparationTiming(startedNanos, scenarioPreparedNanos, visualsPreparedNanos, System.nanoTime()),
                mapSounds = mapSounds,
                inputs = if (effectiveEmbeddedMap == null) ScenarioInputs(listOf(mapPath)) else ScenarioInputs(),
            startupNotices = built.startupNotices,
                resolvedLocalPlayerId = built.localPlayerId,
                playerColorOverrides = built.playerColorOverrides,
                seatDisplayNames = built.seatDisplayNames,
                seatAiDifficulties = built.seatAiDifficulties,
                seatAiPersonalities = built.seatAiPersonalities,
            )
        } }
    }

    internal fun qualify(root: Path, contentPack: ContentPackChoice?) {
        begin(root, contentPack, null, qualify = true)
    }

    private fun begin(root: Path, contentPack: ContentPackChoice?, prepareVisuals: (() -> PreparedVisualAssets)?,
                      testScenario: TestScenarioChoice? = null, qualify: Boolean = false) {
        cancel()
        pending = executor.submit<Result<LoadedSandbox>> { runCatching {
            val startedNanos = System.nanoTime()
            testScenario?.verifyStable()
            val checked = contentPack?.revalidate()
            val prepared = if (testScenario != null && !testScenario.isPackScene) {
                PreparedControlledScenario(testScenario.scenario, emptyList(), ScenarioInputs(seed = testScenario))
            } else if (checked != null) preparePreset(root, checked)
            else load?.let { PreparedControlledScenario(it(root), emptyList()) } ?: ControlledScenario.prepare(root)
            val scene = prepared.scenario
            if (qualify) when (val initialization = SimulationContext.initialize(scene)) {
                is InitResult.Accepted -> initialization.context.close()
                is InitResult.Rejected -> error("${initialization.error.code}: ${initialization.error.message}")
            }
            val scenarioPreparedNanos = System.nanoTime()
            val visuals = prepareVisuals?.invoke()?.let { before -> checked?.let { contentPackVisuals(before, it) } ?: before }
            val visualsPreparedNanos = System.nanoTime()
            val resources = SandboxRenderResources.from(scene)
            val renderResources = visuals?.let {
                resources.bindVisuals(it, useScenarioTerrain = (testScenario == null || testScenario.isPackScene) && checked?.content?.openingPack != null)
            } ?: resources
            prepared.verifyStable()
            checked?.content?.verifyStable()?.let { stable ->
                if (stable is ContentResult.Failure) error(stable.error.describe())
            }
            testScenario?.verifyStable()
            visuals?.verifyForPublication()
            LoadedSandbox(scene, visuals, renderResources, checked?.content?.sources ?: prepared.sources,
                root.toAbsolutePath().normalize(), checked,
                SandboxPreparationTiming(startedNanos, scenarioPreparedNanos, visualsPreparedNanos, System.nanoTime()),
                inputs = prepared.inputs)
        } }
    }
    fun poll(): Result<Scenario>? = pollPrepared()?.map { it.scenario }
    fun pollPrepared(): Result<LoadedSandbox>? {
        val job = pending ?: return null
        if (!job.isDone) return null
        pending = null
        return job.get()
    }
    fun cancel() { pending?.cancel(true); pending = null }
    override fun close() { cancel(); executor.shutdownNow() }
}
