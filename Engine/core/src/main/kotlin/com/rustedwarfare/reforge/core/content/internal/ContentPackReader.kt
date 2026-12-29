package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.CancellationException
import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.ParseException

/** Explicit entry discovery around the shared unit coordinator; no second unit parser. */
internal object ContentPackReader {
    private val manifestNames = listOf("pack.json", "pack.hjson", "mod-info.txt")
    private val supportedPackFormats = setOf("rw-reforge.content-pack.v1", "rw-reforge.content-pack.v2")
    private val supportedUnitExtensions = setOf("ini", "json", "hjson")

    private fun factoryProfileReader(expectedProfile: FactoryExitProfile): (Path, (Path) -> Unit) -> LoadedUnitContent =
        { input, validate ->
            FactoryContentReader.readWithSources(input, validate).also {
                if (it.definition.production?.exitProfile != expectedProfile) {
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, input, field = "format",
                        reason = "Expected the finite factory profile $expectedProfile")
                }
            }
        }

    private val capabilityReaders: Map<String, (Path, (Path) -> Unit) -> LoadedUnitContent> = mapOf(
        "unit" to CoreUnitContentReader::readWithSources,
        "v2" to CoreUnitContentReader::readWithSources,
        "modular-spider" to ModularSpiderContentReader::readWithSources,
        "nuclear-silo" to NuclearSiloContentReader::readWithSources,
        "nautilus" to NautilusContentReader::readWithSources,
        "scout-bot" to ScoutBotContentReader::readWithSources,
        "mech-engineer" to MechEngineerContentReader::readWithSources,
        "repair-bay" to RepairBayContentReader::readWithSources,
        "mech-bunker" to BunkerContentReader::readWithSources,
        "bomber" to BomberContentReader::readWithSources,
        "aa-beam-gunship" to AaBeamContentReader::readWithSources,
        "hovercraft" to HovercraftContentReader::readWithSources,
        "dropship" to DropshipContentReader::readWithSources,
        "amphibious-jet" to AmphibiousJetContentReader::readWithSources,
        "submarine" to SubmarineContentReader::readWithSources,
        "hover-tank" to CombatContentReader::readHoverTankWithSources,
        "command-center" to CommandCenterContentReader::readWithSources,
        "land-factory" to factoryProfileReader(FactoryExitProfile.NATIVE_LAND),
        "underwater-target" to UnderwaterTargetContentReader::readWithSources,
        "battleship" to CombatContentReader::readBattleshipWithSources,
        "water-combat" to CombatContentReader::readAuthorWaterWithSources,
        "sea-factory" to factoryProfileReader(FactoryExitProfile.NATIVE_SEA),
        "air-combat" to CombatContentReader::readAirWithSources,
        "static-combat" to CombatContentReader::readStaticWithSources,
        "helicopter" to CombatContentReader::readHelicopterWithSources,
        "air-factory" to factoryProfileReader(FactoryExitProfile.NATIVE_AIR),
        "mech" to CombatContentReader::readMechWithSources,
        "mech-flame" to MechFlameContentReader::readWithSources,
        "mech-heavy" to CombatContentReader::readHeavyMechWithSources,
        "mech-factory" to factoryProfileReader(FactoryExitProfile.CUSTOM_MECH),
        "experimental-factory" to ExperimentalFactoryContentReader::readWithSources,
        "builder" to BuilderContentReader::readWithSources,
        "economic-building" to { input, validate -> EconomyContentReader.readWithSources(input, enableUpgrades = true, validatePath = validate) },
        "author-economic-building" to AuthorEconomicContentReader::readWithSources,
        "authored-role" to AuthoredRoleContentReader::readWithSources,
        "ground-turret" to { input, validate -> TurretContentReader.readWithSources(input, enableUpgrades = true, enableConstruction = true, validatePath = validate) },
        "point-defense" to { input, validate -> PointDefenseContentReader.readWithSources(input, enableConstruction = true, validatePath = validate) },
        "constructor" to AuthorConstructionContentReader::readConstructorWithSources,
        "factory" to AuthorConstructionContentReader::readBuildingWithSources,
        "tank" to CombatContentReader::readDeclaredWithSources,
    )

    // Read explicit author manifests before native references, keeping the caller's merge order.
    fun authored(path: Path): Boolean = manifestNames.take(2).any {
        path.fileName?.toString() == it || Files.isRegularFile(path.resolve(it), NOFOLLOW_LINKS)
    }

    private fun discoverManifest(path: Path): Pair<Path, Boolean> {
        val directory = Files.isDirectory(path, NOFOLLOW_LINKS)
        val manifest = if (directory) {
            val found = manifestNames.map(path::resolve).filter { Files.exists(it, NOFOLLOW_LINKS) }
            if (found.size > 1) reject(ContentErrorCode.IDENTITY_CONFLICT,
                path, field = "pack", reason = "Expected exactly one package manifest; found ${found.size}")
            found.singleOrNull() ?: path.resolve("mod-info.txt")
        } else path
        if (manifest.fileName?.toString() !in manifestNames)
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifest, field = "pack", reason = "Expected pack.json, pack.hjson or mod-info.txt")
        return manifest to (directory && Files.notExists(manifest, NOFOLLOW_LINKS))
    }

    fun read(
        path: Path,
        verifyFinalStability: Boolean = true,
        inspection: PackInspection? = null,
        enabledCore: Map<String,UnitDefinition> = emptyMap(),
        composing: Boolean = false,
        onSessionStats: ((pngDecodes: Int, realPathCalls: Int) -> Unit)? = null,
    ): LoadedContentPack {
        val (manifest, implicit) = discoverManifest(path)
        val root = manifest.parent
        inspection?.manifest = manifest
        val session = ContentPackReadSession(root, inspection,enabledCore)
        if (!implicit) session.requireOrdinary(manifest)
        val sources = linkedMapOf<Path, ContentSourceIdentity>()
        fun recordIdentity(identity: ContentSourceIdentity) {
            val previous = sources.putIfAbsent(identity.path, identity)
            if (previous != null && previous != identity)
                reject(ContentErrorCode.BAD_REFERENCE, identity.path, reason = "Package source changed during validation")
        }
        fun capture(file: Path, bytes: ByteArray) {
            recordIdentity(contentSourceIdentity(file, bytes))
        }
        val text = if (implicit) "" else session.readUtf8(manifest).also { recordIdentity(it.identity) }.text
        val native = if (manifest.fileName.toString() == "mod-info.txt") ModInfoReader(session) else null
        val parsed = native?.read(text.takeUnless { implicit }, ::recordIdentity) ?: try {
            if (manifest.fileName.toString().endsWith(".hjson")) JsonValue.readHjson(text) else JsonValue.readJSON(text)
        } catch (failure: ParseException) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, manifest,
                reason = "Invalid package metadata at ${failure.line}:${failure.column}: ${failure.message}")
        }
        if (native == null) inspection?.locateFields(manifest, parsed)
        if (inspection != null && parsed.isObject) {
            inspection.declaredId = parsed.asObject().singleOrNull { it.name == "id" }?.value
                ?.takeIf { it.isString }?.asString()?.takeIf(ContentPatterns.PACKAGE_ID_REGEX::matches)
        }
        val metadata = objectFields(parsed, setOf("format", "id", "name", "units", "dependencies", "replacements", "opening",
            "singleSelectionButton"), manifest, inspection = inspection)
        fun string(value: JsonValue?, field: String): String {
            if (value == null) reject(ContentErrorCode.MISSING_REQUIRED_FIELD, manifest, field = field, reason = "Required package field")
            if (!value.isString || value.asString().isBlank() || value.asString().any(Char::isISOControl))
                reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, field = field, reason = "Expected nonblank text without control characters")
            return value.asString()
        }
        // Independent metadata branches can fail together. Never use missing values to build a package.
        fun <T : Any> inspect(read: () -> T): T? = try {
            read()
        } catch (failure: ContentReadException) {
            inspection?.record(failure.error) ?: throw failure
            null
        }
        val format = inspect {
            string(metadata.get("format"), "format").also {
                if (it !in supportedPackFormats)
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifest, field = "format", reason = "Expected rw-reforge.content-pack.v1 or v2")
            }
        }
        val isV2Pack = format == "rw-reforge.content-pack.v2"
        val id = inspect {
            string(metadata.get("id"), "id").also {
                if (!ContentPatterns.PACKAGE_ID_REGEX.matches(it))
                    reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, field = "id", reason = "Expected a stable lowercase package ID")
            }
        }
        session.packId = id.orEmpty()
        val name = inspect { string(metadata.get("name"), "name") }
        inspection?.title = name
        fun packageReferenceId(value: JsonValue?, field: String): String {
            val result = string(value, field)
            if (!ContentPatterns.PACKAGE_ID_REGEX.matches(result))
                reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, field = field, ref = result, reason = "Expected a stable lowercase ID")
            return result
        }
        fun unitReferenceId(value: JsonValue?, field: String): String {
            val result = string(value, field)
            if (!ContentPatterns.UNIT_ID_REGEX.matches(result))
                reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, field = field, ref = result, reason = "Expected a stable unit ID")
            return result
        }
        fun packagePath(reference: String, field: String): Path {
            val pieces = reference.split('/')
            if (reference.any { it == '\\' || it == ':' } || pieces.any { it.isEmpty() || it == "." || it == ".." })
                reject(ContentErrorCode.BAD_REFERENCE, manifest, field = field, ref = reference,
                    reason = "Expected a package-relative forward-slash path")
            val input = try { root.resolve(reference).normalize() }
            catch (failure: InvalidPathException) {
                reject(ContentErrorCode.BAD_REFERENCE, manifest, field = field, ref = reference, reason = "Invalid package path")
            }
            session.requireOrdinary(input)
            return input
        }

        fun optionalArray(field: String): List<JsonValue> {
            val value = metadata.get(field) ?: return emptyList()
            if (!value.isArray) reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, field = field, reason = "Expected an array")
            return value.asArray().toList()
        }
        val dependencies = mutableListOf<String>()
        val dependencyEntries = inspect { optionalArray("dependencies") }
        for ((index, value) in dependencyEntries.orEmpty().withIndex()) {
            try {
                val dependency = packageReferenceId(value, "dependencies[$index]")
                if (dependency in dependencies) reject(ContentErrorCode.IDENTITY_CONFLICT, manifest, field = "dependencies[$index]",
                    ref = dependency, reason = "Duplicate dependency")
                dependencies += dependency
            } catch (failure: ContentReadException) {
                if (inspection == null) throw failure
                inspection.record(failure.error)
            }
        }
        inspection?.dependencies = dependencies
        val replacements = linkedMapOf<String, ContentReplacement>()
        for ((index, value) in inspect { optionalArray("replacements") }.orEmpty().withIndex()) {
            try {
                val field = "replacements[$index]"
                val entry = objectFields(value, setOf("contentId", "targetPackId", "targetContentId"), manifest, field, inspection)
                val contentId = inspect { unitReferenceId(entry.get("contentId"), "$field.contentId") }
                val targetPack = inspect {
                    packageReferenceId(entry.get("targetPackId"), "$field.targetPackId").also {
                        if (it == id || (dependencyEntries != null && it !in dependencies))
                            reject(ContentErrorCode.BAD_REFERENCE, manifest, field = "$field.targetPackId", ref = it,
                                reason = "A replacement target must be a declared direct dependency other than this package")
                    }
                }
                val targetContent = inspect {
                    unitReferenceId(entry.get("targetContentId"), "$field.targetContentId").also {
                        if (contentId != null && it != contentId)
                            reject(ContentErrorCode.BAD_REFERENCE, manifest, field = "$field.targetContentId", ref = it,
                                reason = "Replacement must retain the runtime content ID")
                    }
                }
                if (contentId == null || targetPack == null || targetContent == null) continue
                if (replacements.putIfAbsent(contentId, ContentReplacement(targetPack, targetContent)) != null)
                    reject(ContentErrorCode.IDENTITY_CONFLICT, manifest, field = "$field.contentId", ref = contentId,
                        reason = "Duplicate replacement declaration")
                inspection?.replacementRows?.put(contentId, index)
            } catch (failure: ContentReadException) {
                if (inspection == null) throw failure
                inspection.record(failure.error)
            }
        }
        val entries = unitEntries(metadata, manifest, format != null, isV2Pack)
        val files = mutableSetOf<Path>()
        val units = linkedMapOf<String, UnitDefinition>()
        val unitFiles = linkedMapOf<String, Path>()
        val unitFieldOrigins = linkedMapOf<String, Map<Pair<String, String>, UnitSourceReader.Origin>>()
        // The default entry capability depends on the format version.
        if (format == null) throw ContentReadException(checkNotNull(inspection).errors.first())
        for ((index, entry) in entries.asArray().withIndex()) {
            if (Thread.currentThread().isInterrupted) throw CancellationException("Package validation cancelled")
            var candidate: Path? = null
            try {
                val field = "units[$index]"
                val spec = objectFields(entry, setOf("type", "file"), manifest, field, inspection)
                val reader = inspect {
                    val capability = if (isV2Pack && spec.get("type") == null) "unit" else string(spec.get("type"), "$field.type")
                    capabilityReaders[capability]
                        ?: reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifest, field = "$field.type",
                            reason = "Expected an implemented unit capability")
                }
                val reference = string(spec.get("file"), "$field.file")
                val input = packagePath(reference, "$field.file")
                if (input.fileName.toString().substringAfterLast('.').lowercase() !in supportedUnitExtensions)
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifest, field = "$field.file", ref = reference, reason = "Expected INI, JSON or Hjson unit content")
                if (!files.add(input)) reject(ContentErrorCode.IDENTITY_CONFLICT, manifest, field = "$field.file", ref = reference,
                    reason = "Duplicate package entry")
                if (reader == null) continue
                candidate = input
                session.currentDeclaration = input
                val loaded = ContentPackReadSession.withSession(session) { reader(input, session) }
                val definition = loaded.definition
                for (source in loaded.sources) session.requireOrdinary(source.path)
                if (units.putIfAbsent(definition.id, definition) != null)
                    reject(ContentErrorCode.IDENTITY_CONFLICT, input, "core", "name", definition.id, "Duplicate logical content ID inside package $id")
                unitFiles[definition.id] = input
                if (loaded.fieldOrigins.isNotEmpty()) unitFieldOrigins[definition.id] = loaded.fieldOrigins
                for (source in loaded.sources) {
                    val previous = sources.putIfAbsent(source.path, source)
                    if (previous != null && previous != source)
                        reject(ContentErrorCode.BAD_REFERENCE, source.path, reason = "Package source changed between entries")
                }
                validateUnitImages(definition, session, ::recordIdentity)
            } catch (failure: ContentReadException) {
                if (candidate != null && native?.reachability?.isolate(candidate, failure.error) == true) continue
                if (inspection == null) throw failure
                if (failure.error !in inspection.errors) inspection.record(failure.error)
            } catch (failure: java.io.IOException) {
                if (inspection == null) throw failure
                val file = (failure as? java.nio.file.FileSystemException)?.file ?: manifest.toString()
                inspection.record(ContentError(ContentErrorCode.BAD_REFERENCE, file,
                    field = "units[$index].file", reason = failure.message ?: "Cannot read unit"))
            }
        }
        native?.finish(units, unitFiles, ::recordIdentity)
        // Record independent declaration failures even if opening/button parsing later aborts the pack.
        try { globalResources(units.values) } catch (bad: IllegalArgumentException) {
            reject(ContentErrorCode.IDENTITY_CONFLICT, manifest, field = "units", reason = bad.message.orEmpty())
        }
        if (inspection != null && units.size == entries.asArray().size()) {
            for ((unit, target) in replacements) if (unit !in units) {
                inspection.orphanTargets[unit] = target.targetPackId
            }
        }
        inspection?.errors?.firstOrNull()?.let { throw ContentReadException(it) }
        for (pngIdentity in session.capturedPngIdentities()) {
            recordIdentity(pngIdentity)
        }
        if (inspection == null) for (contentId in replacements.keys) if (contentId !in units)
            reject(ContentErrorCode.BAD_REFERENCE, manifest, field = "replacements", ref = contentId,
                reason = "Replacement content is not declared by this package")
        // Native selections must resolve aliases, dependencies and unreachable graphs before mount checks.
        // The composer validates every surviving mount against the actual final set.
        if (dependencies.isEmpty() && (native == null || !composing)) for ((id, unit) in units) {
            ModularSpiderRules.missingReference(unit, units)?.let { reference ->
                rejectMissingAttachmentReference(unitFiles.getValue(id), unitFieldOrigins[id].orEmpty(), reference,
                    "Expected the referenced qualified attachment form in the content package")
            }
        }
        val opening = metadata.get("opening")?.let { declaration ->
            readOpening(declaration, manifest, dependencies, units, session, ::string, ::unitReferenceId, ::packagePath, ::capture)
        }
        val button = metadata.get("singleSelectionButton")?.let { declaration ->
            readSingleSelectionButton(declaration, manifest, units, ::string)
        }
        val loaded = LoadedContentPack(root, if (implicit) root else manifest, checkNotNull(id), checkNotNull(name), units, sources.values.toList(), dependencies, replacements,
            unitFiles, unitFieldOrigins, opening, button, native?.info, session.degraded, session.externalBuilds.toList(),
            native?.reachability?.entryPoints().orEmpty())
        native?.orderDiagnostics()
        onSessionStats?.invoke(session.pngDecodeCount, session.pathRealPathCalls)
        if (verifyFinalStability) {
            when (val stable = loaded.verifyStable()) {
                is ContentResult.Failure -> throw ContentReadException(stable.error)
                is ContentResult.Success -> Unit
            }
        }
        return loaded
    }

    private fun unitEntries(metadata: JsonObject, manifest: Path, known: Boolean, isV2Pack: Boolean): JsonValue {
        val entries = metadata.get("units")
            ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, manifest, field = "units", reason = "Required package entries")
        if (!entries.isArray || (known && !isV2Pack && entries.asArray().isEmpty))
            reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, field = "units", reason = "Expected a nonempty entry array")
        return entries
    }

    private fun validateUnitImages(
        definition: UnitDefinition,
        session: ContentPackReadSession,
        recordIdentity: (ContentSourceIdentity) -> Unit,
    ) {
        val combat = definition.combat
        val images = listOf("image" to definition.imagePath, "image_turret" to combat?.turretImagePath,
            "image_wreak" to (definition.durability?.deadImagePath ?: combat?.deadImagePath),
            "image_back" to definition.building?.backImagePath,
            "image_end" to definition.rotor?.imagePath, "image_shadow" to definition.shadowImagePath,
            "image_shield" to definition.shieldImagePath,
            "image_wing_left" to definition.amphibiousJet?.leftWingImagePath,
            "image_wing_right" to definition.amphibiousJet?.rightWingImagePath,
            "beam_image" to combat?.projectile?.beam?.image,
            "beam_image_start" to combat?.projectile?.beam?.startImage,
            "beam_image_end" to combat?.projectile?.beam?.endImage,
            "afterburn_trail_image" to definition.afterburnTrailImagePath,
            "image_arm1" to (definition.nuclearSilo?.arm1ImagePath ?: definition.arm1ImagePath),
            "image_arm2" to (definition.nuclearSilo?.arm2ImagePath ?: definition.arm2ImagePath),
            "image_slotUi" to definition.attachmentLayout?.slotImagePath,
            "projectile.image" to combat?.projectile?.appearance?.imagePath) +
            (definition.customSchema.local.values + definition.customSchema.global.values).mapNotNull { resource ->
                resource.icon?.let { "resource_${resource.name}.iconImage" to it }
            } +
            definition.arms.mapNotNull { arm -> arm.imagePath?.let { "arm_${arm.name}.image_end" to it } } +
            definition.mech?.legs.orEmpty().flatMap {
                listOf("image_leg" to it.legImage, "image_foot" to it.footImage) } +
            combat?.namedWeapons?.ordered.orEmpty().flatMap {
                listOfNotNull(
                    it.imagePath?.let { img -> "turret_${it.name}.image" to img },
                    it.chargeEffectImagePath?.let { img -> "turret_${it.name}.chargeEffectImage" to img },
                    it.projectile.appearance?.imagePath?.let { img -> "turret_${it.name}.projectile.image" to img },
                )
            }
        fun checkFrames(width: Int) {
            val count = definition.totalFrames
            if (width % count == 0) return
            val source = checkNotNull(session.currentDeclaration)
            if (!definition.nativeIni || count > 2048)
                reject(ContentErrorCode.UNSUPPORTED_FEATURE,source,"graphics","total_frames",
                    reason = "Body frame count must divide the image width")
            session.noteTranslation("graphics","total_frames",
                if (width < count) "Missing body columns repeat the last pixel column" else "Body frames omit trailing columns")
        }
        for ((slot, image) in images) {
            if (image == null) continue
            if (image is SharedProceduralSprites) {
                if (slot == "image") checkFrames(image.size)
                continue
            }
            val cachedPng = try {
                session.readPng(image, allowIndexed = true, allowGrayAlpha = true)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: ContentReadException) {
                throw failure
            } catch (failure: Exception) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, image, "graphics", slot, reason = "Invalid package image: ${failure.message}")
            }
            recordIdentity(cachedPng.identity)
            if (slot == "image") checkFrames(cachedPng.decoded.width)
        }
    }

    private fun readOpening(
        declaration: JsonValue,
        manifest: Path,
        dependencies: List<String>,
        units: Map<String, UnitDefinition>,
        session: ContentPackReadSession,
        string: (JsonValue?, String) -> String,
        unitReferenceId: (JsonValue?, String) -> String,
        packagePath: (String, String) -> Path,
        capture: (Path, ByteArray) -> Unit,
    ): ContentPackOpening {
        if (dependencies.isNotEmpty())
            reject(ContentErrorCode.BAD_REFERENCE, manifest, field = "opening", reason = "An opening must be declared by a base package")
        val entry = objectFields(declaration, setOf("map", "credits", "opponentCredits", "units"), manifest, "opening")
        fun fieldError(field: String, reason: String): Nothing =
            reject(ContentErrorCode.MALFORMED_SYNTAX, manifest, field = field, reason = reason)
        fun credits(field: String): Long {
            val amount = entry.get(field)
            return amount?.takeIf { it.isNumber }?.toString()?.toLongOrNull()?.takeIf { it >= 0 }
                ?: fieldError("opening.$field", "Expected a nonnegative integer credit amount")
        }
        val mapReference = string(entry.get("map"), "opening.map")
        if (!mapReference.endsWith(".tmx"))
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifest, field = "opening.map", ref = mapReference,
                reason = "Expected a TMX map")
        val mapPath = packagePath(mapReference, "opening.map")
        val map = TmxReader.readPackage(mapPath) { source ->
            session.requireOrdinary(source)
            val limit = 16 * 1024 * 1024
            val bytes = Files.newInputStream(source).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > limit)
                        reject(ContentErrorCode.MALFORMED_SYNTAX, source, field = "opening.map", reason = "Opening source exceeds 16 MiB")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            capture(source, bytes)
            bytes
        }
        val spawns = entry.get("units")
        if (spawns == null || !spawns.isArray || spawns.asArray().isEmpty)
            fieldError("opening.units", "Expected a nonempty spawn array")
        val seen = mutableSetOf<String>()
        val roster = spawns.asArray().mapIndexed { index, value ->
            val field = "opening.units[$index]"
            val spawn = objectFields(value, setOf("id", "owner", "type", "x", "y", "heading"), manifest, field)
            val spawnId = unitReferenceId(spawn.get("id"), "$field.id")
            if (!seen.add(spawnId))
                reject(ContentErrorCode.IDENTITY_CONFLICT, manifest, field = "$field.id", ref = spawnId, reason = "Duplicate spawn ID")
            val owner = string(spawn.get("owner"), "$field.owner")
            if (owner.removePrefix("p").toIntOrNull()?.let { it in 1..10 && owner == "p$it" } != true) fieldError("$field.owner", "Expected p1..p10")
            val type = string(spawn.get("type"), "$field.type")
            if (type !in units)
                reject(ContentErrorCode.BAD_REFERENCE, manifest, field = "$field.type", ref = type,
                    reason = "The base package must declare each starting unit")
            fun number(name: String): Double = spawn.get(name)?.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() }
                ?: fieldError("$field.$name", "Expected a finite number")
            val x = number("x")
            val y = number("y")
            if (x < 0.0 || x >= map.widthTiles.toDouble() * map.tileWidth)
                fieldError("$field.x", "Spawn is outside the map")
            if (y < 0.0 || y >= map.heightTiles.toDouble() * map.tileHeight)
                fieldError("$field.y", "Spawn is outside the map")
            val heading = number("heading")
            if (heading < 0.0 || heading >= 360.0) fieldError("$field.heading", "Expected degrees in [0, 360)")
            UnitSpawn(spawnId, owner, type, Position(x, y), heading)
        }
        if (roster.isEmpty()) fieldError("opening.units", "Expected at least one starting unit")
        return ContentPackOpening(map, credits("credits"), credits("opponentCredits"), roster)
    }

    private fun readSingleSelectionButton(
        declaration: JsonValue,
        manifest: Path,
        units: Map<String, UnitDefinition>,
        string: (JsonValue?, String) -> String,
    ): SingleSelectionButton {
        val field = "singleSelectionButton"
        val entry = objectFields(declaration, setOf("unitType", "action", "label"), manifest, field)
        val unit = string(entry.get("unitType"), "$field.unitType")
        val action = string(entry.get("action"), "$field.action")
        val label = string(entry.get("label"), "$field.label")
        val definition = units[unit] ?: reject(ContentErrorCode.BAD_REFERENCE, manifest, field = "$field.unitType",
            ref = unit, reason = "The package must declare the button's unit")
        val command = definition.customActions?.actions?.singleOrNull { it.name == action }
            ?: reject(ContentErrorCode.BAD_REFERENCE, manifest, field = "$field.action",
                ref = action, reason = "Expected an existing unit action")
        if (!command.visible || command.automatic != null || command.groundLaunch != null || command.blinkWork is BlinkWork.Teleport)
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifest, field = "$field.action", ref = action,
                reason = "Expected a visible manual action that needs no battlefield target")
        return SingleSelectionButton(unit, action, label)
    }

    internal fun rejectMissingAttachmentReference(
        entry: Path, origins: Map<Pair<String, String>, UnitSourceReader.Origin>,
        reference: ModularSpiderRules.Reference, reason: String,
    ): Nothing {
        val (section, field, target) = reference
        val error = ContentError(ContentErrorCode.BAD_REFERENCE, entry.toString(), section, field, target, reason)
        throw ContentReadException(origins[section to field]?.locate(error, "[$section].$field") ?: error)
    }

    private fun objectFields(value: JsonValue, allowed: Set<String>, file: Path, field: String? = null,
        inspection: PackInspection? = null): JsonObject {
        if (!value.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, file, field = field, reason = "Expected a metadata object")
        val result = value.asObject()
        val seen = mutableSetOf<String>()
        for (member in result) {
            val key = listOfNotNull(field, member.name).joinToString(".")
            try {
                if (!seen.add(member.name)) reject(ContentErrorCode.IDENTITY_CONFLICT, file, field = key, reason = "Duplicate metadata member")
                if (member.name !in allowed) reject(ContentErrorCode.UNSUPPORTED_FIELD, file, field = key, reason = "Unsupported package metadata member")
            } catch (failure: ContentReadException) {
                inspection?.record(failure.error) ?: throw failure
            }
        }
        return result
    }

    internal fun requireOrdinary(root: Path, file: Path, verifiedDirs: MutableSet<Path>? = null) {
        val normalized = file.toAbsolutePath().normalize()
        if (!normalized.startsWith(root))
            reject(ContentErrorCode.BAD_REFERENCE, file, reason = "Package path escapes an ordinary package root: $root")
        if (verifiedDirs == null || root !in verifiedDirs) {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS) || Files.isSymbolicLink(root) || root.toRealPath() != root)
                reject(ContentErrorCode.BAD_REFERENCE, file, reason = "Package path escapes an ordinary package root: $root")
            verifiedDirs?.add(root)
        }
        val relative = root.relativize(normalized)
        val count = relative.nameCount
        var segment = root
        for (i in 0 until count) {
            segment = segment.resolve(relative.getName(i))
            val isFinal = i == count - 1
            if (!isFinal && verifiedDirs != null && segment in verifiedDirs) continue
            if (Files.isSymbolicLink(segment) || segment.toRealPath() != segment)
                reject(ContentErrorCode.BAD_REFERENCE, file, reason = "Package path contains a link or redirected directory: $segment")
            if (!isFinal) verifiedDirs?.add(segment)
        }
        if (!Files.isRegularFile(normalized, NOFOLLOW_LINKS) || !Files.isReadable(normalized))
            reject(ContentErrorCode.BAD_REFERENCE, file, reason = "Expected a readable ordinary package file")
    }
}
