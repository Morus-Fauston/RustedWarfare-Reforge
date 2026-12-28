package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.*
import java.io.IOException
import java.net.URI
import java.nio.file.FileSystemAlreadyExistsException
import java.nio.file.FileSystemNotFoundException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/**
 * Narrow content-loading facade (ADR-007 / ADR-017 / ENG-P021-001).
 *
 * Production callers load packs via [loadBuiltInCorePack], [loadBuiltInCoreContentSet],
 * [loadContentPack], [loadContentPacks], [composeContentPacks], single v2 units via
 * [loadCoreUnit] / [loadCoreUnitWithSources], weaponless variants via [loadUnitVariant] /
 * [loadUnitVariantWithSources], and maps via [loadMap].
 *
 * [loadLegacyUnit] / [loadLegacyUnitWithSources] remain solely as the unified internal-forwarding
 * entrypoint for frozen historical `phase-five`..`phase-seven` fixtures.
 */
object ContentLoader {
    private val builtInCoreCacheLock = Any()

    @Volatile
    private var cachedBuiltInCorePack: LoadedContentPack? = null

    @Volatile
    private var cachedBuiltInCoreSet: LoadedContentSet? = null

    @Volatile
    private var stagedCorePackDir: Path? = null
    private var stagedShutdownHookRegistered: Boolean = false

    /** Loads and process-caches the deeply immutable built-in `reforge:core` pack. */
    fun loadBuiltInCorePack(): ContentResult<LoadedContentPack> {
        cachedBuiltInCorePack?.let { return ContentResult.Success(it) }
        val url = ContentLoader::class.java.classLoader.getResource(CoreModCatalog.CORE_PACK_RESOURCE_PATH)
            ?: return ContentResult.Failure(
                ContentError(
                    ContentErrorCode.BAD_REFERENCE,
                    CoreModCatalog.CORE_PACK_RESOURCE_PATH,
                    reason = "Missing built-in reforge:core pack resource",
                ),
            )
        return loadBuiltInCorePackFromUri(url.toURI())
    }

    /** Loads and process-caches the composed single-pack [LoadedContentSet] for built-in `reforge:core`. */
    fun loadBuiltInCoreContentSet(): ContentResult<LoadedContentSet> {
        cachedBuiltInCoreSet?.let { return ContentResult.Success(it) }
        val pack = when (val result = loadBuiltInCorePack()) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> return result
        }
        return composeContentPacks(listOf(pack))
    }

    internal fun resetBuiltInCoreCacheForTest() {
        synchronized(builtInCoreCacheLock) {
            cachedBuiltInCorePack = null
            cachedBuiltInCoreSet = null
            stagedCorePackDir?.toFile()?.deleteRecursively()
            stagedCorePackDir = null
        }
    }

    internal fun loadBuiltInCorePackFromUriForTest(manifestUri: URI): ContentResult<LoadedContentPack> =
        loadBuiltInCorePackFromUri(manifestUri)

    private fun loadBuiltInCorePackFromUri(manifestUri: URI): ContentResult<LoadedContentPack> {
        cachedBuiltInCorePack?.let { return ContentResult.Success(it) }
        synchronized(builtInCoreCacheLock) {
            cachedBuiltInCorePack?.let { return ContentResult.Success(it) }
            val loaded = if (manifestUri.scheme.equals("file", ignoreCase = true)) {
                loadContentPack(Paths.get(manifestUri))
            } else {
                loadFromJarResourceLocked(manifestUri)
            }
            if (loaded is ContentResult.Success) {
                cachedBuiltInCorePack = loaded.value
            }
            return loaded
        }
    }

    private fun loadFromJarResourceLocked(manifestUri: URI): ContentResult<LoadedContentPack> {
        val raw = manifestUri.toString()
        val sep = raw.indexOf("!/")
        if (sep < 0) {
            return ContentResult.Failure(
                ContentError(ContentErrorCode.BAD_REFERENCE, raw, reason = "Unsupported resource URI scheme: ${manifestUri.scheme}"),
            )
        }
        val jarUri = URI(raw.substring(0, sep + 2))
        val tempDir = Files.createTempDirectory("reforge-core-pack-").normalize()
        var createdFs: java.nio.file.FileSystem? = null
        var published = false
        return try {
            val fs = try {
                FileSystems.getFileSystem(jarUri)
            } catch (_: FileSystemNotFoundException) {
                try {
                    FileSystems.newFileSystem(jarUri, emptyMap<String, Any>()).also { createdFs = it }
                } catch (_: FileSystemAlreadyExistsException) {
                    FileSystems.getFileSystem(jarUri)
                }
            }
            val packDir = CoreModCatalog.CORE_PACK_RESOURCE_PATH.substringBeforeLast('/')
            val resourceRoot = fs.getPath("/$packDir")
            Files.walk(resourceRoot).use { stream ->
                stream.forEach { source ->
                    val rel = resourceRoot.relativize(source).toString().trimStart('/')
                    if (rel.isEmpty()) return@forEach
                    val target = tempDir.resolve(rel).normalize()
                    require(target.startsWith(tempDir)) { "Refusing path traversal outside staged pack directory: $rel" }
                    if (Files.isDirectory(source)) {
                        Files.createDirectories(target)
                    } else {
                        target.parent?.let { Files.createDirectories(it) }
                        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
            val loaded = loadContentPack(tempDir.resolve(CoreModCatalog.CORE_PACK_RESOURCE_PATH.substringAfterLast('/')))
            if (loaded is ContentResult.Success) {
                val previous = stagedCorePackDir
                stagedCorePackDir = tempDir
                published = true
                if (previous != null && previous != tempDir) {
                    previous.toFile().deleteRecursively()
                }
                if (!stagedShutdownHookRegistered) {
                    stagedShutdownHookRegistered = true
                    Runtime.getRuntime().addShutdownHook(Thread({
                        synchronized(builtInCoreCacheLock) {
                            stagedCorePackDir?.toFile()?.deleteRecursively()
                            stagedCorePackDir = null
                        }
                    }, "reforge-core-pack-cleanup"))
                }
            }
            loaded
        } catch (failure: Exception) {
            ContentResult.Failure(
                ContentError(
                    ContentErrorCode.BAD_REFERENCE,
                    CoreModCatalog.CORE_PACK_RESOURCE_PATH,
                    reason = failure.message ?: "Cannot stage built-in reforge:core pack",
                ),
            )
        } finally {
            runCatching { createdFs?.close() }
            if (!published) {
                runCatching { tempDir.toFile().deleteRecursively() }
            }
        }
    }

    /** Composes checked immutable declarations without touching the filesystem or renderer. */
    fun composeContentPacks(packs: List<LoadedContentPack>): ContentResult<LoadedContentSet> {
        val cachedPack = cachedBuiltInCorePack
        if (cachedPack != null && packs.size == 1 && packs[0] === cachedPack) {
            cachedBuiltInCoreSet?.let { return ContentResult.Success(it) }
            synchronized(builtInCoreCacheLock) {
                if (cachedBuiltInCorePack === packs[0]) {
                    cachedBuiltInCoreSet?.let { return ContentResult.Success(it) }
                }
                val composed = load(cachedPack.manifest) { errorPath ->
                    ContentPackComposer.compose(packs, errorPath)
                }
                if (composed is ContentResult.Success && cachedBuiltInCorePack === packs[0]) {
                    cachedBuiltInCoreSet = composed.value
                }
                return composed
            }
        }
        return load(packs.firstOrNull()?.manifest ?: Paths.get(".")) { errorPath ->
            ContentPackComposer.compose(packs, errorPath)
        }
    }

    /** One fresh scan, with no reuse of the built-in or a previous selection's parsed definitions. */
    fun diagnoseContentPacks(paths: List<Path>): PackReport = PackAudit(paths).run()

    internal fun inspectPack(scan: PackInspection, enabledCore: Map<String,UnitDefinition> = emptyMap()): ContentResult<LoadedContentPack> =
        load(scan.input) { ContentPackReader.read(it, verifyFinalStability = false, inspection = scan, enabledCore = enabledCore, composing = true) }

    fun loadContentPacks(paths: List<Path>): ContentResult<LoadedContentSet> =
        load(paths.firstOrNull() ?: Paths.get(".")) { errorPath ->
            var core: Map<String,UnitDefinition> = emptyMap()
            val inputs = paths.map { it.toAbsolutePath().normalize() }
            val selected = inputs.indices.sortedByDescending { ContentPackReader.authored(inputs[it]) }.associateWith {
                val pack = ContentPackReader.read(inputs[it], verifyFinalStability = false, enabledCore = core, composing = true)
                if (pack.id == CoreModCatalog.CORE_PACK_ID) core = pack.units
                pack
            }
            val packs = inputs.indices.map(selected::getValue)
            val combined = ContentPackComposer.compose(packs, errorPath)
            when (val stable = combined.verifyStable()) {
                is ContentResult.Failure -> throw ContentReadException(stable.error)
                is ContentResult.Success -> Unit
            }
            combined
        }

    fun loadContentPack(path: Path): ContentResult<LoadedContentPack> =
        load(path) { ContentPackReader.read(it, verifyFinalStability = true) }

    fun loadCoreUnit(path: Path): ContentResult<UnitDefinition> =
        load(path) { CoreUnitContentReader.readWithSources(it).definition }

    fun loadCoreUnitWithSources(path: Path): ContentResult<LoadedUnitContent> =
        load(path, CoreUnitContentReader::readWithSources)

    fun loadUnitVariant(iniPath: Path): ContentResult<UnitDefinition> =
        load(iniPath) { IniReader.readWithSources(it).definition }

    fun loadUnitVariantWithSources(path: Path): ContentResult<LoadedUnitContent> =
        load(path, IniReader::readWithSources)

    private fun inMemory(source: Path, map: MapDefinition, roots: List<Path>): LoadedMapPackage = try {
        MapPackageTranspiler.inMemory(source, map, roots)
    } catch (e: IllegalArgumentException) {
        reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, "map", reason = e.message ?: "Unsupported map")
    }

    fun loadMapPackage(path: Path, roots: List<Path> = emptyList()): ContentResult<LoadedMapPackage> =
        load(path) {
            if (it.fileName.toString().endsWith(".tmx", true)) inMemory(it, TmxReader.read(it, roots), roots)
            else MapPackageReader.read(it)
        }

    fun loadMap(mapPath: Path): ContentResult<MapDefinition> = loadMap(mapPath, emptyList())

    fun loadMap(mapPath: Path, tilesetFallbackRoots: List<Path>): ContentResult<MapDefinition> =
        load(mapPath) { absolute ->
            when {
                MapPackageReader.isMapPackagePath(absolute) ->
                    MapPackageReader.read(absolute).defaultSubWorld.map
                absolute.fileName?.toString()?.endsWith(".tmj", ignoreCase = true) == true ->
                    TmjReader.read(absolute, tilesetFallbackRoots)
                else -> {
                    val raw = TmxReader.read(absolute, tilesetFallbackRoots)
                    if (raw.mapObjects.isEmpty() && raw.scriptSources.isEmpty()) raw
                    else inMemory(absolute, raw, tilesetFallbackRoots).defaultSubWorld.map
                }
            }
        }

    /**
     * Unified legacy compatibility entrypoint for frozen pre-`v2` single-file test fixtures.
     * New content must use [loadContentPack] / [loadCoreUnit].
     */
    fun loadLegacyUnit(capability: String, path: Path): ContentResult<UnitDefinition> =
        when (val result = loadLegacyUnitWithSources(capability, path)) {
            is ContentResult.Success -> ContentResult.Success(result.value.definition)
            is ContentResult.Failure -> result
        }

    /**
     * Unified legacy compatibility entrypoint returning provenance sources for frozen pre-`v2`
     * single-file fixtures (`ScenarioReader`, `ControlledScenario`, and legacy unit tests).
     */
    fun loadLegacyUnitWithSources(capability: String, path: Path): ContentResult<LoadedUnitContent> =
        load(path) { absolute ->
            when (capability) {
                "unit", "v2" -> CoreUnitContentReader.readWithSources(absolute)
                "combat" -> CombatContentReader.readWithSources(absolute)
                "declared-tank", "tank" -> CombatContentReader.readDeclaredWithSources(absolute)
                "mech" -> CombatContentReader.readMechWithSources(absolute)
                "mech-heavy" -> CombatContentReader.readHeavyMechWithSources(absolute)
                "helicopter" -> CombatContentReader.readHelicopterWithSources(absolute)
                "hover-tank" -> CombatContentReader.readHoverTankWithSources(absolute)
                "battleship" -> CombatContentReader.readBattleshipWithSources(absolute)
                "water-combat" -> CombatContentReader.readAuthorWaterWithSources(absolute)
                "submarine" -> SubmarineContentReader.readWithSources(absolute) {}
                "amphibious-jet" -> AmphibiousJetContentReader.readWithSources(absolute) {}
                "hovercraft" -> HovercraftContentReader.readWithSources(absolute) {}
                "dropship" -> DropshipContentReader.readWithSources(absolute) {}
                "bomber" -> BomberContentReader.readWithSources(absolute) {}
                "aa-beam-gunship" -> AaBeamContentReader.readWithSources(absolute) {}
                "mech-bunker" -> BunkerContentReader.readWithSources(absolute) {}
                "mech-engineer" -> MechEngineerContentReader.readWithSources(absolute) {}
                "nautilus" -> NautilusContentReader.readWithSources(absolute) {}
                "scout-bot" -> ScoutBotContentReader.readWithSources(absolute) {}
                "nuclear-silo" -> NuclearSiloContentReader.readWithSources(absolute)
                "constructor" -> AuthorConstructionContentReader.readConstructorWithSources(absolute)
                "author-factory", "author-producer", "author-upgrading-producer", "author-building" ->
                    AuthorConstructionContentReader.readBuildingWithSources(absolute)
                "underwater-target" -> UnderwaterTargetContentReader.readWithSources(absolute) {}
                "factory" -> FactoryContentReader.readWithSources(absolute)
                "builder" -> BuilderContentReader.readWithSources(absolute)
                "repair-bay" -> RepairBayContentReader.readWithSources(absolute)
                "command-center" -> CommandCenterContentReader.readWithSources(absolute)
                "turret" -> TurretContentReader.readWithSources(absolute, enableUpgrades = false, enableConstruction = false)
                "turret-upgrades" -> TurretContentReader.readWithSources(absolute, enableUpgrades = true, enableConstruction = false)
                "turret-construction-only" -> TurretContentReader.readWithSources(absolute, enableUpgrades = false, enableConstruction = true)
                "turret-construction" -> TurretContentReader.readWithSources(absolute, enableUpgrades = true, enableConstruction = true)
                "point-defense" -> PointDefenseContentReader.readWithSources(absolute, enableConstruction = false)
                "point-defense-construction" -> PointDefenseContentReader.readWithSources(absolute, enableConstruction = true)
                "economy" -> EconomyContentReader.readWithSources(absolute, enableUpgrades = false)
                "economy-upgrades" -> EconomyContentReader.readWithSources(absolute, enableUpgrades = true)
                else -> IniReader.readWithSources(absolute)
            }
        }

    private fun <T> load(path: Path, read: (Path) -> T): ContentResult<T> {
        val absolute = path.toAbsolutePath().normalize()
        return try {
            ContentResult.Success(read(absolute))
        } catch (failure: ContentReadException) {
            ContentResult.Failure(failure.error)
        } catch (failure: IOException) {
            ContentResult.Failure(ContentError(ContentErrorCode.BAD_REFERENCE, absolute.toString(), reason = failure.message ?: "Cannot read input"))
        } catch (failure: SecurityException) {
            ContentResult.Failure(ContentError(ContentErrorCode.BAD_REFERENCE, absolute.toString(), reason = failure.message ?: "Input access denied"))
        }
    }
}
