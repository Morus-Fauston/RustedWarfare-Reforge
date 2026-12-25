package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Collections

/**
 * Deterministic UTF-8 collector for `scripts/**/*.rwcmd` and `scripts/**/*.rwh` sources inside
 * `.map` packages (`ENG-P040-003`), shared by load-time CJK font prewarming and `.rwcmd` compiling.
 */
internal object MapPackageScriptScanner {
    private const val MAX_SCRIPT_FILES: Int = 64
    private const val MAX_SCRIPT_FILE_BYTES: Long = 1024L * 1024L

    fun collectScripts(root: Path, manifestPath: Path): Map<String, String> {
        val scriptsDir = root.resolve("scripts")
        if (!Files.exists(scriptsDir, NOFOLLOW_LINKS)) return emptyMap()
        if (Files.isSymbolicLink(scriptsDir) || !Files.isDirectory(scriptsDir, NOFOLLOW_LINKS)) {
            fail(ContentErrorCode.BAD_REFERENCE, manifestPath, "scripts", "scripts entry must be a regular directory")
        }
        val realRoot = root.toRealPath()
        val collected = ArrayList<Pair<String, Path>>()
        try {
            Files.walk(scriptsDir).use { stream ->
                val it = stream.iterator()
                while (it.hasNext()) {
                    val p = it.next()
                    if (p == scriptsDir) continue
                    if (Files.isSymbolicLink(p)) {
                        fail(ContentErrorCode.BAD_REFERENCE, p, "scripts", "Symbolic links are forbidden under scripts/")
                    }
                    if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) continue
                    val fileName = p.fileName?.toString() ?: continue
                    val lower = fileName.lowercase()
                    if (!lower.endsWith(".rwcmd") && !lower.endsWith(".rwh")) continue
                    val realFile = p.toRealPath()
                    if (!realFile.startsWith(realRoot)) {
                        fail(ContentErrorCode.BAD_REFERENCE, p, "scripts", "Script file escapes map package root")
                    }
                    val rel = realRoot.relativize(realFile).toString().replace('\\', '/')
                    collected.add(rel to realFile)
                    if (collected.size > MAX_SCRIPT_FILES) {
                        fail(ContentErrorCode.MALFORMED_SYNTAX, p, "scripts", "Too many script files (limit $MAX_SCRIPT_FILES)")
                    }
                }
            }
        } catch (ex: ContentReadException) {
            throw ex
        } catch (ex: IOException) {
            fail(ContentErrorCode.MALFORMED_SYNTAX, scriptsDir, "scripts", ex.message ?: "Failed scanning scripts/")
        }

        if (collected.isEmpty()) return emptyMap()
        collected.sortBy { it.first }
        val result = LinkedHashMap<String, String>(collected.size * 2)
        for ((rel, realFile) in collected) {
            val size = try {
                Files.size(realFile)
            } catch (ex: IOException) {
                fail(ContentErrorCode.MALFORMED_SYNTAX, realFile, rel, ex.message ?: "Cannot stat script file")
            }
            if (size > MAX_SCRIPT_FILE_BYTES) {
                fail(ContentErrorCode.MALFORMED_SYNTAX, realFile, rel, "Script file exceeds $MAX_SCRIPT_FILE_BYTES byte limit")
            }
            val bytes = try {
                Files.readAllBytes(realFile)
            } catch (ex: IOException) {
                fail(ContentErrorCode.MALFORMED_SYNTAX, realFile, rel, ex.message ?: "Cannot read script file")
            }
            val text = decodeUtf8(bytes, realFile, rel)
            result[rel] = text
        }
        return Collections.unmodifiableMap(result)
    }

    private fun decodeUtf8(bytes: ByteArray, source: Path, section: String): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (ex: CharacterCodingException) {
            fail(ContentErrorCode.MALFORMED_SYNTAX, source, section, "Script file must be valid UTF-8: ${ex.message}")
        }
    }

    private fun fail(code: ContentErrorCode, source: Path, section: String, reason: String): Nothing {
        throw ContentReadException(ContentError(code, source.toString(), section, null, null, reason))
    }
}
