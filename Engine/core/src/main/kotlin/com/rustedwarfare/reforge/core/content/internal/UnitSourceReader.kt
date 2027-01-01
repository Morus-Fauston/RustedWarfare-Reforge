package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.InvalidPathException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.ParseException

/** Input schema only; unit semantics remain in the finite definition consumers. */
internal data class UnitContentSchema(
    val fields: Map<String, Set<String>>,
    val numericFields: Set<String>,
    val booleanFields: Set<String>,
    val textFields: Set<String>,
    val nativeFormats: Set<String> = emptySet(),
    val dynamicWeapons: Boolean = true,
    val timeFields: Set<String> = emptySet(),
    val timeFieldLocations: Set<Pair<String, String>> = emptySet(),
    val trimSectionName: Boolean = true,
    val requiredInlineProjectileFields: Set<String> = emptySet(),
    val movementTemplates: Map<String, Map<String, String>> = emptyMap(),
    val structuredAbilities: Boolean = false,
    val blinkAbility: Boolean = false,
    val transportAbility: Boolean = false,
    val pointDefenseAbility: Boolean = false,
    val navalInterceptionAbility: Boolean = false,
    val deathExplosionAbility: Boolean = false,
    val nuclearSiloAbility: Boolean = false,
    val repairBayAbility: Boolean = false,
    val landAttackCondition: Boolean = false,
    val dynamicActions: Boolean = false,
    val weaponlessIni: Boolean = false,
    val dynamicLegs: Boolean = false,
    val dynamicAttachments: Boolean = false,
    val allowIniCollisionShape: Boolean = false,
) {
    companion object {
        fun native(fields: Set<String>, formats: Set<String>): UnitContentSchema {
            val numbers = fields.intersect(setOf("maxHp", "radius", "fogOfWarSightRange", "price", "buildSpeed", "incomePeriod", "incomeCredits"))
            return UnitContentSchema(mapOf("core" to fields), numbers, setOf("dont_load"), fields - numbers,
                nativeFormats = formats)
        }
    }
}

/** Shared syntax, inheritance and actual-byte provenance; no format-specific simulation. */
internal class UnitSourceReader(
    private val schema: UnitContentSchema,
    private val preRead: (Path) -> Unit = {},
    private val inputGuard: (Path, Input, Boolean) -> Unit = { _, _, _ -> },
    private val packageRoot: Path? = (preRead as? ContentPackReadSession)?.root ?: ContentPackReadSession.current()?.root,
) {
    private val readSession: ContentPackReadSession? = (preRead as? ContentPackReadSession) ?: ContentPackReadSession.current()
    private val fields = schema.fields + ("core" to (schema.fields.getValue("core") + "mass"))
    private val numericFields = schema.numericFields + "mass"
    private val booleanFields = schema.booleanFields
    private val textFields = schema.textFields
    private val abilityFields = setOf("type", "maximum", "regeneration", "startAtZero", "directional")

    fun preview(path: Path, session: ContentPackReadSession) = loadSections(path, { session.readUtf8(it).text })

    fun load(
        path: Path,
        retainedFields: Set<String> = emptySet(),
        inspectInvalid: ((EffectiveSections, PackInspection) -> Unit)? = null,
        build: (EffectiveSections) -> UnitDefinition,
    ): LoadedUnitContent {
        val sources = linkedMapOf<Path, ContentSourceIdentity>()
        fun text(source: Path): String {
            if (Thread.currentThread().isInterrupted) throw CancellationException("Content load cancelled")
            val session = readSession
            if (session != null) {
                val cached = session.readUtf8(source)
                val previous = sources.putIfAbsent(cached.identity.path, cached.identity)
                if (previous != null && previous != cached.identity) {
                    reject(ContentErrorCode.BAD_REFERENCE, source, reason = "Content source bytes changed during loading")
                }
                return cached.text
            }
            val bytes = Files.readAllBytes(source)
            val identity = contentSourceIdentity(source, bytes)
            val previous = sources.putIfAbsent(identity.path, identity)
            if (previous != null && previous != identity)
                reject(ContentErrorCode.BAD_REFERENCE, source, reason = "Content source bytes changed during loading")
            return try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
            catch (failure: CharacterCodingException) {
                reject(ContentErrorCode.UNSUPPORTED_ENCODING, source, reason = "Expected UTF-8 content")
            }
        }
        val scan = readSession?.inspection
        val before = scan?.errors?.size ?: 0
        val loaded = readSession?.effective?.get(path) ?: loadSections(path, ::text)
        if (readSession?.nativeMod == true) {
            fun known(section: String) = allowedFields(section) != null && !section.startsWith("ability_")
            readSession.nativeIni.filter(path, loaded, ::known, ::accepts, ::optionalDisplayField)
            loaded.values.keys.removeIf { !known(it) && !it.startsWith("builtFrom_") || it.startsWith("template_") }
            loaded.values["core"]?.remove("dont_load")
        }
        scan?.errors?.getOrNull(before)?.let {
            inspectInvalid?.invoke(loaded, scan)
            throw ContentReadException(it)
        }
        val definition = try { build(loaded) } catch (failure: ContentReadException) {
            val error = failure.error
            val key = error.field
            val section = error.section ?: "core"
            val original = key?.let { loaded.origins[section to it]
                ?: if (schema.nativeFormats.isNotEmpty()) loaded.origins["core" to it] else null }
            if (original == null || error.file !in setOf(path.toString(), original.path.toString())) throw failure
            val consumer = if (schema.nativeFormats.isNotEmpty()) key else "[$section].$key"
            throw ContentReadException(original.locate(error, consumer))
        }
        val origins = if (retainedFields.isEmpty()) emptyMap() else loaded.origins.filterKeys { it.second in retainedFields }
        val result = LoadedUnitContent(definition, sources.values.toList(), origins)
        if (readSession == null) {
            when (val stable = result.verifyStable()) {
                is ContentResult.Failure -> throw ContentReadException(stable.error)
                is ContentResult.Success -> Unit
            }
        }
        return result
    }

    private fun readNative(path: Path, text: String): Input {
        val values = linkedMapOf<String, String>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) return@forEachIndexed
            val separator = line.indexOf('=')
            if (separator <= 0) reject(ContentErrorCode.MALFORMED_SYNTAX, path,
                reason = "Expected native field=value at line ${index + 1}")
            val key = line.substring(0, separator).trim()
            if (key !in fields.getValue("core") && key !in setOf("copyFrom", "dont_load"))
                reject(ContentErrorCode.UNSUPPORTED_FIELD, path, field = key, reason = "Unsupported native field")
            if (values.putIfAbsent(key, line.substring(separator + 1).trim()) != null)
                reject(ContentErrorCode.MALFORMED_SYNTAX, path, field = key, reason = "Duplicate native field")
        }
        val controls = values.keys.intersect(setOf("copyFrom", "dont_load"))
        val parents = values.remove("copyFrom")?.split(',')?.map(String::trim).orEmpty()
        val sections = linkedMapOf("core" to values)
        return Input(sections, parents, templateOnly(path, sections), flat = true, declaredControls = controls)
    }

    private fun sectionKind(section: String): String = when {
        section in fields -> section
        schema.dynamicWeapons && section.startsWith("turret_") -> "turret_1"
        schema.dynamicWeapons && section.startsWith("projectile_") -> "projectile_1"
        schema.dynamicActions && section.startsWith("action_") -> "action_1"
        schema.dynamicActions && section.startsWith("hiddenAction_") && "hiddenAction_1" in fields -> "hiddenAction_1"
        schema.dynamicLegs && section.substringBefore('_') in visualSections && validName(section.substringAfter('_', "")) ->
            section.substringBefore('_') + "_1"
        schema.dynamicLegs && section.startsWith("leg_") -> "leg_1"
        schema.dynamicLegs && section.startsWith("arm_") -> "arm_1"
        schema.dynamicAttachments && section.startsWith("placementRule_") && validName(section.substringAfter('_')) -> "placementRule_1"
        schema.dynamicAttachments && section.startsWith("canBuild_") && section != "canBuild_chassis" &&
            validName(section.substringAfter('_')) -> "canBuild_1"
        schema.dynamicAttachments && section.startsWith("attachment_") -> "attachment_1"
        else -> section
    }

    private fun isTopLevelDynamicObjectSection(section: String): Boolean =
        (schema.dynamicActions && (section.startsWith("resource_") || section.startsWith("global_resource_")) &&
            validName(section.substringAfter("resource_"))) ||
        (schema.dynamicActions && section.startsWith("hiddenAction_") && "hiddenAction_1" in fields && validName(section.substringAfter('_'))) ||
            (schema.dynamicLegs && section.startsWith("leg_") && "leg_1" in fields && validName(section.substringAfter('_'))) ||
            (schema.dynamicLegs && section.startsWith("arm_") && "arm_1" in fields && validName(section.substringAfter('_'))) ||
            (schema.dynamicAttachments && section.startsWith("attachment_") && "attachment_1" in fields && validName(section.substringAfter('_')))

    private fun validName(name: String): Boolean = name.isNotBlank() && name == name.trim() &&
        name.none { it.isISOControl() || it in ",[]" }

    private val visualSections = setOf("animation", "decal", "effect")

    private fun accepts(section: String, key: String): Boolean =
        schema.dynamicWeapons && (section.startsWith("projectile_") || section.startsWith("template_")) &&
            OrdnanceReader.mutator.matches(key) ||
            key in allowedFields(section).orEmpty() || CustomResourceReader.symbol(key) ||
            schema.dynamicLegs && (section.startsWith("animation_") || section.startsWith("template_")) &&
            AnimationDecalEffectReader.track.matches(key) ||
            section == "core" && schema.dynamicActions && key.startsWith("@memory ")

    private fun allowedFields(section: String): Set<String>? =
        when {
            section.startsWith("ability_") -> abilityFields.takeIf { schema.structuredAbilities }?.let {
                val blink = if (schema.blinkAbility)
                    setOf("range", "chargeTicks", "cooldownTicks", "unlockCredits", "unlockTicks", "locked", "queueSpeed") else emptySet()
                val transport = if (schema.transportAbility)
                    setOf("capacity", "passengerMovement", "unloadTerrain", "unloadTicks") else emptySet()
                val defense = if (schema.pointDefenseAbility) PointDefenseContent.fields else emptySet()
                val interception = if (schema.navalInterceptionAbility) NavalInterceptionContent.fields else emptySet()
                val death = if (schema.deathExplosionAbility) DeathExplosionContent.fields else emptySet()
                val silo = if (schema.nuclearSiloAbility) setOf("ordnanceRole") else emptySet()
                it + blink + transport + defense + interception + death + silo
            }
            schema.dynamicActions && (section.startsWith("resource_") || section.startsWith("global_resource_")) -> CustomResourceReader.fields
            section.startsWith("template_") -> fields.values.flatten().toSet() + CustomResourceReader.fields
            else -> fields[sectionKind(section)]
        }

    internal data class Input(
        val sections: Map<String, MutableMap<String, String>>,
        val parents: List<String> = emptyList(),
        val templateOnly: Boolean = false,
        val structured: Boolean = false,
        val flat: Boolean = false,
        val declaredControls: Set<String> = emptySet(),
        val removedWeapons: Set<String> = emptySet(),
        val removedAbilities: Set<String> = emptySet(),
        val inlineProjectileOwners: Map<String, String> = emptyMap(),
        val movementTemplate: String? = null,
    )

    internal data class Origin(val path: Path, val section: String?, val field: String, val chain: List<Path> = listOf(path)) {
        fun locate(error: ContentError, consumer: String): ContentError {
            val context = if ((chain.size > 1 || section != error.section) && "inheritance=" !in error.reason)
                "; inheritance=${chain.joinToString(" -> ")}; consumer=$consumer" else ""
            return error.copy(file = path.toString(), section = section, field = field, reason = error.reason + context)
        }
    }
    private fun origin(path: Path, input: Input, section: String, key: String, chain: List<Path> = listOf(path)): Origin {
        val field = if (input.structured) when (key) {
            "@copyFromSection" -> "copyFromSections"
            "@copyFrom_skipThisSection" -> "skipInheritance"
            else -> key
        } else key
        val weapon = input.inlineProjectileOwners[section]
        return if (weapon != null) Origin(path, weapon, "projectile.$field", chain)
            else Origin(path, section.takeUnless { input.flat && it == "core" }, field, chain)
    }
    internal data class EffectiveSections(
        val values: MutableMap<String, MutableMap<String, String>>,
        val origins: MutableMap<Pair<String, String>, Origin>,
        val structured: Boolean,
        private val originalIni: Boolean,
    ) {
        fun mass(path: Path, movable: Boolean): Double? =
            UnitMassContent.read(path, values["core"]?.get("mass"), movable, originalIni)
    }

    private fun templateOnly(path: Path, sections: Map<String, MutableMap<String, String>>): Boolean {
        val flag = sections["core"]?.remove("dont_load") ?: return false
        return when (flag) {
            "true" -> true
            "false" -> false
            else -> reject(ContentErrorCode.MALFORMED_SYNTAX, path, "core".takeUnless { schema.nativeFormats.isNotEmpty() }, "dont_load", flag, "Expected a boolean template flag")
        }
    }

    // Native display-only switches. Never discard a binding, reference or unrecognized value as decoration.
    private fun optionalDisplayField(section: String, key: String, value: String): Boolean {
        val toggle = value == "true" || value == "false"
        return when {
            section == "core" -> key == "showInEditor" && toggle
            section == "graphics" -> key in setOf("showQueueBar", "showTransportBar", "icon_zoomed_out_neverShow",
                "disableLowHpFire", "disableLowHpSmoke", "teamColorsOnTurret", "animation_idle_pingPong",
                "animation_moving_pingPong") && toggle
            section.startsWith("effect_") && section.length > 7 -> when (key) {
                "atmospheric", "alwayStartDirAtZero" -> toggle
                "priority" -> value in setOf("verylow", "low", "high", "veryhigh", "critical")
                "dirOffsetRandom", "hOffset" -> value.toFloatOrNull()?.isFinite() == true
                else -> false
            }
            section.startsWith("decal_") && section.length > 6 -> when (key) {
                "alwayStartDirAtZero" -> toggle
                "hOffset" -> value.toFloatOrNull()?.isFinite() == true
                else -> false
            }
            else -> false
        }
    }

    private fun readDocument(path: Path, text: (Path) -> String, massTemplate: Boolean): Input {
        preRead(path)
        if (readSession?.nativeMod == true) return readSession.nativeIni.read(path, text(path))
        val sections = linkedMapOf<String, MutableMap<String, String>>()
        val extension = path.fileName.toString().substringAfterLast('.', "")
        if (!massTemplate && !schema.weaponlessIni && (extension.equals("json", true) || extension.equals("hjson", true))) {
            return readStructured(path, extension.equals("hjson", true), text(path))
        } else if (schema.nativeFormats.isNotEmpty() && !massTemplate) {
            return readNative(path, text(path))
        } else {
            val strict = !massTemplate || readSession?.nativeMod == true
            var section: String? = null
            val comments = mutableMapOf<String, Int>()
            val ignored = mutableSetOf<Pair<String, String>>()
            text(path).removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith('#')) return@forEachIndexed
                if (line.startsWith('[')) {
                    if (!line.endsWith(']') || line.count { it == '[' } != 1 || line.count { it == ']' } != 1) {
                        reject(ContentErrorCode.MALFORMED_SYNTAX, path, section, reason = "Invalid section at line ${index + 1}")
                    }
                    val rawName = line.substring(1, line.length - 1)
                    val next = if (schema.trimSectionName) rawName.trim() else rawName
                    if (readSession != null && next.startsWith("comment_") && next.length > 8) {
                        if (comments.put(next, index + 1) != null)
                            reject(ContentErrorCode.MALFORMED_SYNTAX, path, next, reason = "Duplicate section at line ${index + 1}")
                        section = next
                        return@forEachIndexed
                    }
                    if (strict && schema.weaponlessIni && next in setOf("attack", "turret_1", "projectile_1"))
                        reject(ContentErrorCode.WEAPON_SECTION_PRESENT, path, next, reason = "Weapon sections are forbidden")
                    if (strict && (next.startsWith("ability_") || allowedFields(next) == null)) reject(ContentErrorCode.UNSUPPORTED_FIELD, path, next, reason = "Unsupported unit section")
                    if ((next.startsWith("turret_") || next.startsWith("projectile_") || next.startsWith("template_")) && !validName(next.substringAfter('_')))
                        reject(ContentErrorCode.IDENTITY_CONFLICT, path, next, "name", reason = "Invalid stable name")
                    if (sections.putIfAbsent(next, linkedMapOf()) != null) {
                        reject(ContentErrorCode.MALFORMED_SYNTAX, path, next, reason = "Duplicate section at line ${index + 1}")
                    }
                    section = next
                } else {
                    try {
                        val colon = line.indexOf(':')
                        val current = section
                        if (colon <= 0 || current == null) {
                            reject(ContentErrorCode.MALFORMED_SYNTAX, path, section, reason = "Invalid field at line ${index + 1}")
                        }
                        val key = line.substring(0, colon).trim()
                        if (readSession != null && (current in comments ||
                                current == "graphics" && key in setOf("showEnergyBar", "showHealthBar") ||
                                current == "core" && key == "editorDescription" ||
                                readSession.nativeMod && optionalDisplayField(current, key, line.substring(colon + 1).trim()))) {
                            if (!ignored.add(current to key))
                                reject(ContentErrorCode.MALFORMED_SYNTAX, path, current, key, reason = "Duplicate field at line ${index + 1}")
                            readSession.degrade(path, current, key, index + 1,
                                if (current in comments) "Editor comment" else "Optional display metadata")
                            return@forEachIndexed
                        }
                        if (strict && schema.weaponlessIni && key == "overrideAndReplace")
                            reject(ContentErrorCode.IDENTITY_CONFLICT, path, current, key, reason = "Global replacement is forbidden")
                        if (strict && !schema.allowIniCollisionShape && key in MovementCollisionContent.fields && (current == "movement" || current.startsWith("template_")))
                            reject(ContentErrorCode.UNSUPPORTED_FIELD, path, current, key,
                                reason = "Declare movement collision dimensions in structured content")
                        if (strict && !accepts(current, key) && key !in setOf("@copyFromSection", "@copyFrom_skipThisSection") &&
                            !(current == "core" && key in setOf("copyFrom", "dont_load")) && !(current != "core" && key == "copyFrom")) {
                            reject(ContentErrorCode.UNSUPPORTED_FIELD, path, current, key, reason = "Unsupported unit field")
                        }
                        val targetKey = if (current != "core" && key == "copyFrom") "@copyFromSection" else key
                        val value = line.substring(colon + 1).trim()
                        if (key == "@copyFrom_skipThisSection" && value !in setOf("true", "false"))
                            reject(ContentErrorCode.MALFORMED_SYNTAX, path, current, key, value, "Expected a boolean inheritance flag")
                        if (sections.getValue(current).putIfAbsent(targetKey, value) != null) {
                            reject(ContentErrorCode.MALFORMED_SYNTAX, path, current, key, reason = "Duplicate field at line ${index + 1}")
                        }
                    } catch (failure: ContentReadException) {
                        readSession?.inspection?.record(failure.error) ?: throw failure
                    }
                }
            }
            val populated = ignored.mapTo(hashSetOf()) { it.first }
            for ((name, line) in comments) if (name !in populated)
                readSession?.degrade(path, name, "-", line, "Empty editor comment")
        }
        val controls = sections["core"]?.keys.orEmpty().intersect(setOf("copyFrom", "dont_load"))
        val parents = sections["core"]?.remove("copyFrom")?.split(',')?.map(String::trim).orEmpty()
        return Input(sections, parents, templateOnly(path, sections), declaredControls = controls)
    }

    private fun directoryTemplate(path: Path): Path? {
        val boundary = packageRoot ?: path.parent
        var directory = path.parent
        while (directory.startsWith(boundary)) {
            val standard = directory.resolve("all-units.template")
            if (Files.exists(standard, NOFOLLOW_LINKS)) return standard
            val match = Files.list(directory).use { entries ->
                entries.filter { it.fileName.toString().equals("all-units.template", ignoreCase = true) }
                    .findFirst().orElse(null)
            }
            if (match != null) return match
            if (directory == boundary) break
            directory = directory.parent
        }
        return null
    }

    private fun loadSections(path: Path, text: (Path) -> String, massTemplate: Boolean = false): EffectiveSections {
        val root = readDocument(path, text, massTemplate)
        if (!massTemplate) inputGuard(path, root, true)
        if (!massTemplate && root.templateOnly) reject(ContentErrorCode.UNSUPPORTED_FEATURE, path, "core".takeUnless { root.flat }, "dont_load", reason = "Template-only input cannot be loaded as a unit")
        val target = root.sections.mapValuesTo(linkedMapOf()) { (_, values) -> values.toMutableMap() }
        val origins = linkedMapOf<Pair<String, String>, Origin>()
        for ((section, values) in target) for (key in values.keys) origins[section to key] = origin(path, root, section, key)
        var movementTemplate = root.movementTemplate?.let { it to Origin(path, null, "unitType") }
        fun inherit(source: Path, input: Input, depth: Int, active: Set<Path>, chain: List<Path>,
            excluded: Set<String>): Set<String> {
            fun referenceFailure(name: String?, reason: String, code: ContentErrorCode = ContentErrorCode.BAD_REFERENCE): Nothing =
                reject(code, source, if (input.structured || input.flat) null else "core", "copyFrom", name,
                    "$reason; inheritance=${chain.joinToString(" -> ")}")
            if (depth > 10) referenceFailure(null, "Inheritance depth exceeds 10")
            val inheritedItems = mutableSetOf<String>()
            val parentExclusions = excluded + input.removedWeapons + input.removedAbilities
            for (name in input.parents.asReversed()) {
                val rooted = readSession?.resolveNativeRoot(source, name, "core", "copyFrom")
                if (rooted == null && (name.isBlank() || name.contains("..") || name.startsWith("ROOT:") || name.startsWith("CORE:")))
                    referenceFailure(name, "Unsupported parent path", ContentErrorCode.UNSUPPORTED_FEATURE)
                val parent = rooted ?: try { source.parent.resolve(name).toAbsolutePath().normalize() }
                    catch (failure: InvalidPathException) { referenceFailure(name, "Invalid parent path") }
                if (readSession?.nativeMod == true && !parent.startsWith(readSession.root))
                    referenceFailure(name, "Parent outside package")
                val actual = try { parent.toRealPath() }
                    catch (failure: IOException) { referenceFailure(name, "Cannot resolve parent $parent: ${failure.message}") }
                    catch (failure: SecurityException) { referenceFailure(name, "Parent access denied: $parent") }
                if (actual in active) referenceFailure(name, "Cyclic inheritance: ${active.joinToString(" -> ")} -> $actual")
                val document = try {
                    readDocument(parent, text, massTemplate).also { if (!massTemplate) inputGuard(parent, it, false) }
                }
                    catch (failure: IOException) { referenceFailure(name, "Cannot read parent $parent: ${failure.message}") }
                    catch (failure: SecurityException) { referenceFailure(name, "Parent access denied: $parent") }
                    catch (failure: ContentReadException) {
                        val error = failure.error
                        val context = if ("inheritance=" in error.reason) "" else
                            "; inheritance=${(chain + listOf(parent)).joinToString(" -> ")}; consumer=$path"
                        throw ContentReadException(error.copy(reason = error.reason + context))
                    }
                if (readSession?.nativeMod == true) readSession.nativeParents.add(parent)
                val parentChain = chain + listOf(parent)
                if (movementTemplate == null) movementTemplate = document.movementTemplate?.let {
                    it to Origin(parent, null, "unitType", parentChain)
                }
                for ((section, values) in document.sections) {
                    if (section in parentExclusions) continue
                    val effective = target.getOrPut(section) { linkedMapOf() }
                    if (effective["@copyFrom_skipThisSection"] == "true") continue
                    for ((key, value) in values) {
                        val inherited = effective.putIfAbsent(key, value)
                        if (inherited == null) origins[section to key] = origin(parent, document, section, key, parentChain)
                        else if (section.startsWith("ability_") && key == "type" && value != inherited) {
                            val declaration = origins.getValue(section to key)
                            reject(ContentErrorCode.IDENTITY_CONFLICT, declaration.path, section, key, inherited,
                                "Ability type cannot change through inheritance; inheritance=${declaration.chain.joinToString(" -> ")}")
                        }
                    }
                }
                inheritedItems += inherit(parent, document, depth + 1, active + setOf(actual), parentChain, parentExclusions)
            }
            for (section in input.removedWeapons + input.removedAbilities) {
                val weapon = section in input.removedWeapons
                if (section !in inheritedItems)
                    reject(ContentErrorCode.BAD_REFERENCE, source, field = if (weapon) "removeWeapons" else "removeAbilities",
                        reason = "Cannot remove nonexistent inherited ${if (weapon) "weapon" else "ability"} ${section.substringAfter('_')}; " +
                            "inheritance=${chain.joinToString(" -> ")}")
                inheritedItems.remove(section)
            }
            input.sections.keys.filterTo(inheritedItems) { it.startsWith("turret_") || it.startsWith("ability_") }
            return inheritedItems
        }
        inherit(path, root, 0, setOf(path.toRealPath()), listOf(path), emptySet())
        val originalIni = !root.structured && !root.flat
        if (massTemplate) return EffectiveSections(target, origins, root.structured, originalIni)

        // Resolve directory defaults and unit sections in one declaration table.
        val declared = target.mapValuesTo(linkedMapOf()) { (_, values) -> values.toMutableMap() }
        val declaredOrigins = origins.toMutableMap()
        val templateFields = mutableSetOf<Pair<String, String>>()
        val core = target["core"]
        if (originalIni && (readSession?.nativeMod == true || core?.containsKey("mass") != true || core.containsKey("@copyFromSection"))) {
            directoryTemplate(path)?.let { template ->
                val inherited = loadSections(template, text, massTemplate = true)
                for ((section, entries) in inherited.values) {
                    val effective = declared.getOrPut(section) { linkedMapOf() }
                    if (effective["@copyFrom_skipThisSection"] == "true") continue
                    for ((key, value) in entries) if (effective.putIfAbsent(key, value) == null) {
                        val field = section to key
                        val source = inherited.origins.getValue(field)
                        declaredOrigins[field] = source.copy(chain = listOf(path) + source.chain)
                        if (readSession?.nativeMod == true) {
                            target.getOrPut(section) { linkedMapOf() }[key] = value
                            origins[field] = declaredOrigins.getValue(field)
                        } else templateFields += field
                    }
                }
                val mass = "core" to "mass"
                if (mass in templateFields) {
                    target.getOrPut("core") { linkedMapOf() }["mass"] = declared.getValue("core").getValue("mass")
                    origins[mass] = declaredOrigins.getValue(mass)
                }
            }
        }
        if (readSession?.nativeMod == true && declared.values.any { it["@copyFromSection"]?.contains("\${") == true }) {
            IniExpressionEvaluator.expandAll(path,declared,declaredOrigins,parentsOnly = true)
            for ((section,row) in declared) row["@copyFromSection"]?.let { target.getValue(section)["@copyFromSection"] = it }
        }
        fun sectionFailure(section: String, ref: String? = null, reason: String): Nothing {
            val origin = declaredOrigins[section to "@copyFromSection"] ?: Origin(path, section, "@copyFromSection")
            reject(ContentErrorCode.BAD_REFERENCE, origin.path, origin.section, origin.field, ref,
                "$reason; inheritance=${origin.chain.joinToString(" -> ")}; consumer=[$section]")
        }
        fun inheritSection(consumer: String, source: String, depth: Int, active: Set<String>, massOnly: Boolean = false) {
            if (depth > 10) sectionFailure(source, reason = "Section inheritance depth exceeds 10: ${active.joinToString(" -> ")}")
            val parents = declared.getValue(source)["@copyFromSection"]?.takeIf { it.isNotBlank() } ?: return
            val onlyMass = massOnly || (source to "@copyFromSection") in templateFields
            if (onlyMass && consumer != "core") return
            for (rawName in parents.split(',').map(String::trim).asReversed()) {
                val prefix = source.substringBefore('_', "")
                val name = when {
                    rawName.isBlank() -> rawName
                    rawName in declared -> rawName
                    prefix.isNotEmpty() && "${prefix}_$rawName" in declared -> "${prefix}_$rawName"
                    else -> rawName
                }
                val values = declared[name]
                if (name.isBlank() || values.isNullOrEmpty()) sectionFailure(source, rawName, "Unknown or empty source section")
                if (name in active) sectionFailure(source, rawName, "Cyclic section inheritance: ${active.joinToString(" -> ")} -> $name")
                for ((key, value) in values) {
                    if (key in setOf("@copyFromSection", "@copyFrom_skipThisSection")) continue
                    val field = name to key
                    // The directory template supplies only mass to the unit definition.
                    if ((onlyMass || field in templateFields) && !(consumer == "core" && key == "mass")) continue
                    if (target.getValue(consumer).putIfAbsent(key, value) == null)
                        origins[consumer to key] = declaredOrigins.getValue(field)
                }
                inheritSection(consumer, name, depth + 1, active + name, onlyMass)
            }
        }
        for (section in target.keys) inheritSection(section, section, 0, setOf(section))
        movementTemplate?.let { (name, source) ->
            val movement = target.getOrPut("movement") { linkedMapOf() }
            for ((key, value) in schema.movementTemplates.getValue(name)) {
                if (movement.putIfAbsent(key, value) == null) origins["movement" to key] = source
            }
        }
        val activeProjectiles = target.filterKeys { it.startsWith("turret_") }.values
            .mapNotNull { it["projectile"] }.toSet()
        val unusedInline = target.keys.filter { it.startsWith("projectile___inline_") &&
            it.removePrefix("projectile_") !in activeProjectiles }.toSet()
        target.keys.removeAll(unusedInline)
        origins.keys.removeIf { it.first in unusedInline }
        val skippedEmpty = mutableSetOf<String>()
        for ((section, values) in target) {
            if (readSession?.nativeMod != true) values.remove("@copyFromSection")
            val skipped = values.remove("@copyFrom_skipThisSection") == "true"
            if (skipped && values.isEmpty()) {
                skippedEmpty += section
            } else {
                for (key in values.keys) if (readSession?.nativeMod != true && !accepts(section, key)) {
                    val origin = origins.getValue(section to key)
                    reject(ContentErrorCode.UNSUPPORTED_FIELD, origin.path, origin.section, origin.field, reason = "Field is unsupported in consuming section $section")
                }
            }
        }
        if (skippedEmpty.isNotEmpty()) {
            target.keys.removeAll(skippedEmpty)
            origins.keys.removeIf { it.first in skippedEmpty }
        }
        if (readSession?.nativeMod != true) IniExpressionEvaluator.expandAll(path, target, origins)
        if (readSession?.nativeMod != true) for (values in target.values) values.keys.removeIf(CustomResourceReader::symbol)
        return EffectiveSections(target, origins, root.structured, originalIni)
    }

    private fun readStructured(path: Path, hjson: Boolean, text: String): Input {
        fun malformed(section: String? = null, field: String? = null, reason: String): Nothing =
            reject(ContentErrorCode.MALFORMED_SYNTAX, path, section.takeUnless { schema.nativeFormats.isNotEmpty() && it == "core" }, field, reason = reason)
        val parsed = try {
            if (hjson) JsonValue.readHjson(text) else JsonValue.readJSON(text)
        }
        catch (error: ParseException) {
            malformed(reason = "Invalid ${if (hjson) "Hjson" else "JSON"} at ${error.line}:${error.column}: ${error.message}")
        }
        if (!parsed.isObject) malformed(reason = "Expected a unit object")
        readSession?.inspection?.locateFields(path, parsed)
        val root = parsed.asObject()
        val version = root.get("format")
        val versions = schema.nativeFormats.ifEmpty { setOf("rw-reforge.unit.v2") }
        if (version == null || !version.isString || version.asString() !in versions)
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, path, field = "format", reason = "Expected format in $versions")
        val numericLexemes = try { StructuredNumberLexemes.read(text, parsed) }
        catch (failure: IllegalArgumentException) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, path, reason = failure.message ?: "Cannot retain numeric source tokens")
        }
        if (schema.nativeFormats.isNotEmpty()) {
            return readStructuredNative(path, root, numericLexemes)
        }
        val result = linkedMapOf<String, MutableMap<String, String>>()
        val inlineProjectileOwners = mutableMapOf<String, String>()
        var parents = emptyList<String>()
        val seen = mutableSetOf<String>()
        val removedWeapons = linkedSetOf<String>()
        val removedAbilities = linkedSetOf<String>()
        var movementTemplate: String? = null
        val staticSections = fields.keys.filter {
            !it.startsWith("turret_") && !it.startsWith("projectile_") && !it.startsWith("action_") &&
                !(schema.dynamicActions && it == "hiddenAction_1") &&
                !(schema.dynamicLegs && (it == "leg_1" || it == "arm_1")) &&
                !(schema.dynamicAttachments && it == "attachment_1")
        }.toSet()
        for (member in root) {
            val key = member.name
            try {
                if (!seen.add(key)) malformed(field = key, reason = "Duplicate member")
                when (key) {
                    "format" -> Unit
                    "unitType" -> {
                        if (schema.movementTemplates.isEmpty())
                            reject(ContentErrorCode.UNSUPPORTED_FIELD, path, field = key, reason = "No unit types supported by this reader")
                        if (!member.value.isString) malformed(field = key, reason = "Expected a unit type name")
                        val name = member.value.asString()
                        if (name !in schema.movementTemplates)
                            reject(ContentErrorCode.UNSUPPORTED_FEATURE, path, field = key, reason = "Unknown unit type: $name")
                        movementTemplate = name
                    }
                    "copyFrom" -> parents = readParentArray(path, key, member.value)
                    "removeWeapons" -> readRemovalArray(path, key, member.value, "turret_", "weapon", removedWeapons)
                    "removeAbilities" -> {
                        if (!schema.structuredAbilities) reject(ContentErrorCode.UNSUPPORTED_FIELD, path, field = key, reason = "Unsupported unit member")
                        readRemovalArray(path, key, member.value, "ability_", "ability", removedAbilities)
                    }
                    in staticSections -> {
                        if (key in result)
                            reject(ContentErrorCode.IDENTITY_CONFLICT, path, key, "name", key.substringAfter('_'), "Duplicate name")
                        if (!member.value.isObject) malformed(key, reason = "Expected a field object")
                        result[key] = readStructuredFields(path, key, member.value.asObject(), numericLexemes)
                    }
                    "weapons", "projectiles", "actions", "abilities", "legs", "arms", "attachments" ->
                        readStructuredNamedArray(path, key, member.value, numericLexemes, result, inlineProjectileOwners)
                    "templates" -> readStructuredTemplates(path, member.value, numericLexemes, result)
                    else -> if (isTopLevelDynamicObjectSection(key)) {
                        if (key in result)
                            reject(ContentErrorCode.IDENTITY_CONFLICT, path, key, "name", key.substringAfter('_'), "Duplicate name")
                        if (!member.value.isObject) malformed(key, reason = "Expected a field object")
                        result[key] = readStructuredFields(path, key, member.value.asObject(), numericLexemes)
                    } else {
                        reject(ContentErrorCode.UNSUPPORTED_FIELD, path, field = key, reason = "Unsupported unit member")
                    }
                }
            } catch (failure: ContentReadException) {
                readSession?.inspection?.record(failure.error) ?: throw failure
            }
        }
        val controls = result["core"]?.keys.orEmpty().intersect(setOf("copyFrom", "dont_load")) +
            seen.intersect(setOf("copyFrom"))
        if (removedWeapons.any { it in result })
            malformed(field = "removeWeapons", reason = "A weapon cannot be declared and removed in the same unit")
        if (removedAbilities.any { it in result })
            malformed(field = "removeAbilities", reason = "An ability cannot be declared and removed in the same unit")
        return Input(result, parents, templateOnly(path, result), structured = true, declaredControls = controls,
            removedWeapons = removedWeapons, removedAbilities = removedAbilities,
            inlineProjectileOwners = inlineProjectileOwners, movementTemplate = movementTemplate)
    }

    private fun structuredMalformed(path: Path, section: String? = null, field: String? = null, reason: String): Nothing =
        reject(ContentErrorCode.MALFORMED_SYNTAX, path, section.takeUnless { schema.nativeFormats.isNotEmpty() && it == "core" }, field, reason = reason)

    private fun readParentArray(path: Path, key: String, value: JsonValue): List<String> {
        if (!value.isArray) structuredMalformed(path, field = key, reason = "Expected a parent filename array")
        return value.asArray().map { entry ->
            if (!entry.isString || entry.asString().isBlank()) structuredMalformed(path, field = key, reason = "Expected a parent filename")
            entry.asString()
        }
    }

    private fun readRemovalArray(
        path: Path,
        key: String,
        value: JsonValue,
        prefix: String,
        label: String,
        target: MutableSet<String>,
    ) {
        if (!value.isArray) structuredMalformed(path, field = key, reason = "Expected an array of inherited $label names")
        for (entry in value.asArray()) {
            if (!entry.isString || !validName(entry.asString()) || !target.add(prefix + entry.asString()))
                structuredMalformed(path, field = key, reason = "Expected distinct stable $label names")
        }
    }

    private fun readStructuredNative(path: Path, root: JsonObject, numericLexemes: Map<JsonValue, String>): Input {
        val result = linkedMapOf<String, MutableMap<String, String>>()
        var parents = emptyList<String>()
        val flat = JsonObject()
        val nativeSeen = mutableSetOf<String>()
        for (member in root) {
            val key = member.name
            if (!nativeSeen.add(key)) structuredMalformed(path, field = key, reason = "Duplicate member")
            if (key == "copyFrom") {
                parents = readParentArray(path, key, member.value)
            } else {
                if (key !in fields.getValue("core") && key != "dont_load")
                    reject(ContentErrorCode.UNSUPPORTED_FIELD, path, field = key, reason = "Unsupported native field")
                flat.add(key, member.value)
            }
        }
        result["core"] = readStructuredFields(path, "core", flat, numericLexemes)
        return Input(result, parents, templateOnly(path, result), structured = true, flat = true,
            declaredControls = nativeSeen.intersect(setOf("copyFrom", "dont_load")))
    }

    private fun readStructuredFields(
        path: Path,
        section: String,
        objectValue: JsonObject,
        numericLexemes: Map<JsonValue, String>,
        named: Boolean = false,
        inlineWeapon: String? = null,
    ): MutableMap<String, String> {
        val site = inlineWeapon ?: section
        val prefix = if (inlineWeapon == null) "" else "projectile."
        fun malformedField(key: String, reason: String): Nothing = structuredMalformed(path, site, prefix + key, reason)
        if (allowedFields(section) == null)
            reject(ContentErrorCode.UNSUPPORTED_FIELD, path, site, inlineWeapon?.let { "projectile" }, reason = "Unsupported unit section")
        val values = linkedMapOf<String, String>()
        val seen = mutableSetOf<String>()
        for (member in objectValue) {
            val key = member.name
            try {
                if (!seen.add(key)) malformedField(key, "Duplicate field")
                if (named && key == "name") continue
                if (inlineWeapon != null && key in setOf("copyFromSections", "skipInheritance"))
                    malformedField(key, "An inline projectile must be a complete replacement")
                if (section.startsWith("ability_") && key in setOf("copyFromSections", "skipInheritance"))
                    malformedField(key, "Abilities inherit by stable name")
                if (key == "copyFromSections") {
                    if (!member.value.isArray) structuredMalformed(path, section, key, "Expected section name array")
                    values["@copyFromSection"] = member.value.asArray().map { value ->
                        if (!value.isString || !validName(value.asString())) structuredMalformed(path, section, key, "Expected a full section name")
                        value.asString()
                    }.joinToString(",")
                    continue
                }
                if (key == "skipInheritance") {
                    if (!member.value.isBoolean) structuredMalformed(path, section, key, "Expected a boolean inheritance flag")
                    values["@copyFrom_skipThisSection"] = member.value.toString()
                    continue
                }
                if (section == "core" && schema.structuredAbilities && key in setOf("maxShield", "shieldRegen", "startShieldAtZero"))
                    reject(ContentErrorCode.UNSUPPORTED_FIELD, path, site, key, reason = "Declare shield parameters in abilities")
                if (!accepts(section, key) && !(section == "core" && key == "dont_load"))
                    reject(ContentErrorCode.UNSUPPORTED_FIELD, path, site, prefix + key, reason = "Unsupported unit field")
                val value = member.value
                if (!isCorrectStructuredScalarType(section, key, value)) malformedField(key, "Wrong scalar type for $key")
                values[key] = when {
                    value.isString -> value.asString()
                    value.isNumber -> numericLexemes.getValue(value)
                    value.isBoolean -> value.toString()
                    else -> malformedField(key, "Expected a scalar field")
                }
            } catch (failure: ContentReadException) {
                readSession?.inspection?.record(failure.error) ?: throw failure
            }
        }
        if (inlineWeapon != null) for (key in schema.requiredInlineProjectileFields) {
            if (key !in seen) {
                val error = ContentError(ContentErrorCode.MISSING_REQUIRED_FIELD, path.toString(), site, "projectile.$key",
                    reason = "An inline projectile requires a complete declaration")
                readSession?.inspection?.record(error) ?: throw ContentReadException(error)
            }
        }
        return values
    }

    private fun isCorrectStructuredScalarType(section: String, key: String, value: JsonValue): Boolean = when {
        section.startsWith("canBuild_") && key == "price" -> value.isNumber || value.isString
        section.startsWith("canBuild_") && key == "isVisible" -> value.isBoolean || value.isString
        schema.dynamicActions && (section.startsWith("action_") || section.startsWith("hiddenAction_")) &&
            key in ModActionContentReader.fields && key in setOf("autoTrigger", "requireConditional", "alsoTriggerActionCondition",
                "resetUnitStats", "clearAllWaypoints", "clearActiveWaypoint", "deleteSelf", "convertTo_keepCurrentTags",
                "addWaypoint_prepend", "addWaypoint_position_fromAction") -> value.isBoolean || value.isString
        key in schema.timeFields || (sectionKind(section) to key) in schema.timeFieldLocations ->
            value.isNumber || (value.isString && (value.asString().endsWith('s') || value.asString().contains("\${")))
        section.startsWith("ability_") -> when (key) {
            "type", "passengerMovement", "unloadTerrain", "weapon", "effect", "shoot_sound", "shoot_sound_event", "ordnanceRole" -> value.isString
            "startAtZero", "locked", "directional" -> value.isBoolean
            else -> value.isNumber
        }
        key == "friendlyFire" && schema.dynamicWeapons -> value.isBoolean || value.isString
        key == "canAttackLandUnits" && schema.landAttackCondition ->
            value.isBoolean || section == "attack" && value.isString &&
                value.asString() in setOf("notFlying", "if not self.flying")
        key in setOf("transportUnitsCanUnloadUnits", "isActive", "isLocked", "isLockedAlt", "isLockedAlt2") ->
            value.isBoolean || value.isString
        key in numericFields -> value.isNumber || (value.isString && value.asString().contains("\${"))
        key in booleanFields -> value.isBoolean
        key in textFields -> value.isString
        else -> value.isString || value.isNumber || value.isBoolean
    }

    private fun readStructuredNamedArray(
        path: Path,
        key: String,
        arrayValue: JsonValue,
        numericLexemes: Map<JsonValue, String>,
        result: MutableMap<String, MutableMap<String, String>>,
        inlineProjectileOwners: MutableMap<String, String>,
    ) {
        if ((key == "actions" && fields.keys.none { it.startsWith("action_") }) ||
            (key == "abilities" && !schema.structuredAbilities) ||
            ((key == "legs" || key == "arms") && !schema.dynamicLegs) ||
            (key == "attachments" && !schema.dynamicAttachments))
            reject(ContentErrorCode.UNSUPPORTED_FIELD, path, field = key, reason = "Unsupported unit member")
        if (!arrayValue.isArray) structuredMalformed(path, key, reason = "Expected a named array")
        val prefix = when (key) {
            "weapons" -> "turret_"
            "projectiles" -> "projectile_"
            "abilities" -> "ability_"
            "legs" -> "leg_"
            "arms" -> "arm_"
            "attachments" -> "attachment_"
            else -> "action_"
        }
        for ((index, entry) in arrayValue.asArray().withIndex()) {
            try {
                if (!entry.isObject) structuredMalformed(path, key, reason = "Expected a named object")
                val value = entry.asObject()
                val name = value.get("name")
                if (name == null || !name.isString || !validName(name.asString()))
                    structuredMalformed(path, key, "name", "Expected a stable name")
                val section = prefix + name.asString()
                readSession?.inspection?.arraySections?.put(path to section, "$key[$index]")
                if (section in result)
                    reject(ContentErrorCode.IDENTITY_CONFLICT, path, section, "name", name.asString(), "Duplicate name")
                if (key == "projectiles" && name.asString().startsWith("__inline_"))
                    structuredMalformed(path, key, "name", "Reserved projectile name")
                val projectile = value.get("projectile").takeIf { key == "weapons" }
                if (projectile?.isObject == true) {
                    val values = readStructuredFields(path, "projectile_1", projectile.asObject(), numericLexemes, inlineWeapon = section)
                    val identity = values.entries.sortedBy { it.key }.joinToString("") { (k, v) ->
                        "${k.length}:$k${v.length}:$v"
                    }
                    val sourceId = MessageDigest.getInstance("SHA-256")
                        .digest(identity.toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                    val inlineName = "__inline_${sourceId}_${name.asString()}"
                    val inlineSection = "projectile_$inlineName"
                    val weapon = JsonObject()
                    for (field in value) if (field.name != "projectile") weapon.add(field.name, field.value)
                    if (value.count { it.name == "projectile" } != 1)
                        structuredMalformed(path, section, "projectile", "Duplicate field")
                    result[section] = readStructuredFields(path, section, weapon, numericLexemes, named = true).also { it["projectile"] = inlineName }
                    result[inlineSection] = values
                    inlineProjectileOwners[inlineSection] = section
                } else {
                    if (key == "weapons" && projectile?.isString == true && projectile.asString().startsWith("__inline_"))
                        structuredMalformed(path, section, "projectile", "Reserved projectile reference")
                    result[section] = readStructuredFields(path, section, value, numericLexemes, named = true)
                }
            } catch (failure: ContentReadException) {
                readSession?.inspection?.record(failure.error) ?: throw failure
            }
        }
    }

    private fun readStructuredTemplates(
        path: Path,
        templatesValue: JsonValue,
        numericLexemes: Map<JsonValue, String>,
        result: MutableMap<String, MutableMap<String, String>>,
    ) {
        if (!templatesValue.isObject) structuredMalformed(path, "templates", reason = "Expected named template objects")
        for (entry in templatesValue.asObject()) {
            val section = entry.name
            if (!section.startsWith("template_") || !validName(section.removePrefix("template_")))
                structuredMalformed(path, section, reason = "Expected a full template_ section name")
            if (!entry.value.isObject) structuredMalformed(path, section, reason = "Expected a template field object")
            if (section in result)
                reject(ContentErrorCode.IDENTITY_CONFLICT, path, section, reason = "Duplicate template name")
            result[section] = readStructuredFields(path, section, entry.value.asObject(), numericLexemes)
        }
    }
}
