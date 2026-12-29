package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.ContentPackReader
import com.rustedwarfare.reforge.core.content.internal.UnitSourceReader.Origin
import java.io.IOException
import java.nio.file.Path
import java.util.Collections

/** A checked local declaration, never executable code or a live-world mutation. */
class LoadedContentPack internal constructor(
    val root: Path, val manifest: Path, val id: String, val name: String,
    units: Map<String, UnitDefinition>, sources: List<ContentSourceIdentity>,
    dependencies: List<String> = emptyList(), replacements: Map<String, ContentReplacement> = emptyMap(),
    unitFiles: Map<String, Path> = emptyMap(),
    unitFieldOrigins: Map<String, Map<Pair<String, String>, Origin>> = emptyMap(),
    val opening: ContentPackOpening? = null,
    val singleSelectionButton: SingleSelectionButton? = null,
    val modInfo: ModInfo? = null,
    degraded: Collection<PackIssue> = emptyList(),
    internal val reverseBuilds: List<com.rustedwarfare.reforge.core.content.internal.ReverseBuild> = emptyList(),
    internal val entryPoints: Set<String> = emptySet(),
) {
    val degradation: List<PackIssue> = Collections.unmodifiableList(ArrayList(degraded))
    val units: Map<String, UnitDefinition> = Collections.unmodifiableMap(LinkedHashMap(units))
    val sources: List<ContentSourceIdentity> = Collections.unmodifiableList(ArrayList(sources))
    val dependencies: List<String> = Collections.unmodifiableList(ArrayList(dependencies))
    val replacements: Map<String, ContentReplacement> = Collections.unmodifiableMap(LinkedHashMap(replacements))
    val unitFiles: Map<String, Path> = Collections.unmodifiableMap(LinkedHashMap(unitFiles))
    internal val unitFieldOrigins: Map<String, Map<Pair<String, String>, Origin>> =
        Collections.unmodifiableMap(LinkedHashMap(unitFieldOrigins))

    internal fun including(additions: Map<String, UnitDefinition>, warnings: List<PackIssue>) = LoadedContentPack(
        root, manifest, id, name, units + additions, sources, dependencies, replacements, unitFiles,
        unitFieldOrigins, opening, singleSelectionButton, modInfo, degradation + warnings, reverseBuilds, entryPoints,
    )

    internal fun excluding(skipped: Set<String>, warnings: List<PackIssue>) = LoadedContentPack(
        root, manifest, id, name, units - skipped, sources, dependencies, replacements, unitFiles - skipped,
        unitFieldOrigins - skipped, opening, singleSelectionButton, modInfo, degradation + warnings,
        reverseBuilds.filterNot { it.product in skipped }, entryPoints,
    )

    fun verifyStable(): ContentResult<Unit> {
        val verifiedDirs = HashSet<Path>()
        for (source in sources) {
            try { ContentPackReader.requireOrdinary(root, source.path, verifiedDirs) }
            catch (failure: ContentReadException) { return ContentResult.Failure(failure.error) }
            catch (failure: IOException) { return inaccessible(source.path, failure.message) }
            catch (failure: SecurityException) { return inaccessible(source.path, failure.message) }
            when (val result = source.verifyStable()) {
                is ContentResult.Failure -> return result
                is ContentResult.Success -> Unit
            }
        }
        return ContentResult.Success(Unit)
    }

    private fun inaccessible(path: Path, reason: String?) = ContentResult.Failure(
        ContentError(ContentErrorCode.BAD_REFERENCE, path.toString(), reason = reason ?: "Cannot verify package source"))
}

class ModInfo internal constructor(
    val description: String?, val thumbnail: Path?, val minVersion: String?,
    val maps: List<Path>, val tracks: List<Path>, val exclusiveMusic: Boolean, val addToNormalPlaylist: Boolean = true,
)

data class ContentReplacement(val targetPackId: String, val targetContentId: String)

data class SingleSelectionButton(val unitType: String, val action: String, val label: String)
