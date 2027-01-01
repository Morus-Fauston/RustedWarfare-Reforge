package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * Single-pack read-scoped deduplication session (ENG-P021-001).
 *
 * Memoizes ordinary-path checks, PNG decode/pixel verification, and UTF-8 source identities
 * strictly within a single package load. Security invariants remain intact:
 * - Every directory segment and regular file under [root] is checked against symlinks and
 *   canonical path redirection before admission.
 * - Top-level exit still performs one fresh, uncached [LoadedContentPack.verifyStable] /
 *   [LoadedContentSet.verifyStable] TOCTOU pass over all captured sources.
 */
internal class ContentPackReadSession(val root: Path, val inspection: PackInspection? = null,
    val enabledCore: Map<String, UnitDefinition> = emptyMap(),
) : (Path) -> Unit {
    var nativeMod = false
    var structuredGlobals: Lazy<Map<String, CustomResourceDefinition>>? = null
    val buildingTypes = mutableSetOf<String>()
    var currentDeclaration: Path? = null

    fun noteGuardedStat(section: String, protection: Boolean = false) =
        noteTranslation(section,"setUnitStats",if (protection)
            "Conditional 0/0 health, shield, limits and armour combination makes this instance invulnerable when triggered."
        else "Conditional stat assignment can evaluate 0/0. Executing it will abort the match.")

    fun noteTranslation(section: String, key: String, message: String) {
        val source = checkNotNull(currentDeclaration)
        val origin = effective[source]?.origins?.get(section to key)
        val path = origin?.path ?: source
        val group = origin?.section ?: section
        val field = origin?.field ?: key
        degrade(path,group,field,nativeIni.lineOf(path,group,field),message)
    }

    fun noteBoundedDivision(source: String) {
        val path = currentDeclaration ?: return
        val rows = effective[path] ?: return
        for ((section, row) in rows.values) for ((key, value) in row) {
            if (source !in value) continue
            val at = rows.origins[section to key] ?: UnitSourceReader.Origin(path, section, key)
            degrade(at.path, at.section ?: section, at.field, 1, SATURATION_NOTE)
            return
        }
    }

    val sounds by lazy { NativeSounds(this) }
    val nativeParents = mutableSetOf<Path>()
    val nativeIni by lazy { LegacyRwModCompatibilityDelegate.preprocessor(this) }
    val productionCosts = mutableMapOf<String, Map<String, Double>>()
    val externalBuilds = mutableListOf<ReverseBuild>()
    val effective = mutableMapOf<Path, UnitSourceReader.EffectiveSections>()
    fun capturedTextIdentities() = utf8Cache.values.map { it.identity }
    var packId = ""
    val degraded = linkedSetOf<PackIssue>()
    fun degrade(path: Path, section: String, key: String, line: Int, reason: String) {
        val issue = PackIssue(PackSeverity.WARNING, null, packId, root.relativize(path).joinToString("/"),
            section, key, line, null, null, null, reason, if (nativeMod) "Check this declaration and the compatibility note." else "Remove optional decoration for full compatibility.")
        degraded += issue
        inspection?.issues?.add(issue)
    }

    data class CachedPng(
        val identity: ContentSourceIdentity,
        val decoded: DecodedPngMetadata,
    )

    data class CachedUtf8(
        val identity: ContentSourceIdentity,
        val text: String,
    )

    private val verifiedDirs = HashSet<Path>()
    private val verifiedFiles = HashSet<Path>()
    private val pngCache = HashMap<Path, CachedPng>()
    private val utf8Cache = HashMap<Path, CachedUtf8>()

    var pngDecodeCount: Int = 0
        private set
    var pathRealPathCalls: Int = 0
        private set

    init {
        val normalizedRoot = root.toAbsolutePath().normalize()
        if (normalizedRoot != root || !Files.isDirectory(root, NOFOLLOW_LINKS) || Files.isSymbolicLink(root) || root.toRealPath() != root) {
            reject(ContentErrorCode.BAD_REFERENCE, root, reason = "Package path escapes an ordinary package root: $root")
        }
        pathRealPathCalls++
        verifiedDirs.add(root)
    }

    override fun invoke(file: Path) {
        requireOrdinary(file)
    }

    fun requireOrdinary(file: Path): Path {
        val normalized = file.toAbsolutePath().normalize()
        if (normalized in verifiedFiles) return normalized
        if (!normalized.startsWith(root)) {
            reject(ContentErrorCode.BAD_REFERENCE, file, reason = "Package path escapes an ordinary package root: $root")
        }
        val relative = root.relativize(normalized)
        val count = relative.nameCount
        var segment = root
        for (i in 0 until count) {
            segment = segment.resolve(relative.getName(i))
            val isFinal = i == count - 1
            if (!isFinal && segment in verifiedDirs) continue
            if (Files.isSymbolicLink(segment)) {
                reject(ContentErrorCode.BAD_REFERENCE, file, reason = "Package path contains a link or redirected directory: $segment")
            }
            pathRealPathCalls++
            if (segment.toRealPath() != segment) {
                reject(ContentErrorCode.BAD_REFERENCE, file, reason = "Package path contains a link or redirected directory: $segment")
            }
            if (!isFinal) {
                verifiedDirs.add(segment)
            }
        }
        if (!Files.isRegularFile(normalized, NOFOLLOW_LINKS) || !Files.isReadable(normalized)) {
            reject(ContentErrorCode.BAD_REFERENCE, file, reason = "Expected a readable ordinary package file")
        }
        verifiedFiles.add(normalized)
        return normalized
    }

    fun resolveNativeRoot(source: Path, name: String, section: String, key: String): Path? {
        if (!nativeMod || !name.startsWith("ROOT:")) return null
        val canonical = if (name.startsWith("ROOT://") && !name.startsWith("ROOT:///")) {
            degrade(source, section, key, 1, "Normalized repeated package-root separator")
            "ROOT:/" + name.removePrefix("ROOT://")
        } else name
        val relative = canonical.removePrefix("ROOT:").replace('\\', '/').removePrefix("/")
        val target = try {
            val parts = relative.split('/')
            require(parts.size <= 24)
            parts.forEach(ManagedArchive::checkName)
            root.resolve(relative)
        } catch (_: IllegalArgumentException) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, key, name, "Invalid package-relative path")
        }
        return try {
            requireOrdinary(target)
        } catch (_: java.io.IOException) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, key, name, "Missing package-relative file")
        }
    }

    fun readPng(
        file: Path,
        allowIndexed: Boolean = true,
        allowGrayAlpha: Boolean = true,
        allowRgb: Boolean = false,
    ): CachedPng {
        val normalized = requireOrdinary(file)
        pngCache[normalized]?.let { cached ->
            cached.decoded.requireColorSupport(allowIndexed, allowGrayAlpha, allowRgb || nativeMod)
            return cached
        }
        val limit = if (nativeMod) NATIVE_IMAGE_LIMIT else 16 * 1024 * 1024
        val bytes = Files.newInputStream(normalized).use { it.readUpToBytes(limit + 1) }
        require(bytes.size <= limit) { "PNG read bound" }
        val identity = contentSourceIdentity(normalized, bytes)
        val decoded = readDecodedPngMetadata(bytes, allowIndexed = true, allowGrayAlpha = true, allowRgb = true, headerOnly = nativeMod)
        val extension = normalized.fileName.toString().substringAfterLast('.').lowercase()
        // Native mods may use a PNG suffix for a JPEG. The runtime decodes by signature.
        if (decoded.trailer > 0) degrade(normalized, "graphics", "image", 1, "Ignored ${decoded.trailer} bytes after ${if (decoded.jpegChannels > 0) "JPEG EOI" else "PNG IEND"}")
        require(nativeMod || (decoded.jpegChannels > 0) == (extension == "jpg" || extension == "jpeg")) {
            "Image type mismatch"
        }
        pngDecodeCount++
        val cached = CachedPng(identity, decoded)
        pngCache[normalized] = cached
        decoded.requireColorSupport(allowIndexed, allowGrayAlpha, allowRgb || nativeMod)
        return cached
    }

    fun readUtf8(file: Path): CachedUtf8 {
        val normalized = requireOrdinary(file)
        utf8Cache[normalized]?.let { return it }
        val bytes = Files.readAllBytes(normalized)
        val identity = contentSourceIdentity(normalized, bytes)
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            reject(ContentErrorCode.UNSUPPORTED_ENCODING, normalized, reason = "Expected UTF-8 content")
        }
        val cached = CachedUtf8(identity, text)
        inspection?.sources?.put(normalized, text)
        utf8Cache[normalized] = cached
        return cached
    }

    fun capturedPngIdentities(): Collection<ContentSourceIdentity> =
        pngCache.values.map { it.identity }

    companion object {
        private val activeSession = ThreadLocal<ContentPackReadSession?>()

        fun current(): ContentPackReadSession? = activeSession.get()

        inline fun <T> withSession(session: ContentPackReadSession, block: () -> T): T {
            val previous = activeSession.get()
            activeSession.set(session)
            return try {
                block()
            } finally {
                if (previous == null) activeSession.remove() else activeSession.set(previous)
            }
        }
    }
}

internal fun readPngMetadataInSession(
    path: Path,
    validatePath: (Path) -> Unit,
    allowIndexed: Boolean = false,
    allowGrayAlpha: Boolean = false,
    allowRgb: Boolean = false,
): PngMetadata {
    if (path is SharedProceduralSprites) return PngMetadata(path.size, path.size)
    val session = (validatePath as? ContentPackReadSession) ?: ContentPackReadSession.current()
    return if (session != null) {
        session.readPng(path, allowIndexed = allowIndexed, allowGrayAlpha = allowGrayAlpha, allowRgb = allowRgb)
            .decoded.toMetadata()
    } else {
        validatePath(path)
        readPngMetadata(path, allowIndexed = allowIndexed, allowGrayAlpha = allowGrayAlpha)
    }
}
