package com.rustedwarfare.reforge.client.assets

import com.rustedwarfare.reforge.client.readUtf8Text
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** The platform backend owns extraction. No probe, including an explicit saved path, runs while disabled. */
internal interface OriginalGameAssetBridge {
    val enabled: Boolean
    fun allows(packId: String) = enabled || packId != id
    fun normalize(value: VisualAssetSelection): VisualAssetSelection =
        if (enabled) value else value.copy(source = VisualAssetSource.PLACEHOLDER, originalDirectory = null)

    fun directory(explicit: Path?, discover: Boolean, probe: () -> Path? = { discoveredSteamOriginalDir }): Path? {
        if (!enabled) return null
        if (explicit != null && Files.isDirectory(explicit)) return explicit
        return if (discover) probe() ?: explicit else explicit
    }

    fun extract(backend: VisualAssetSettings, path: Path, withSounds: Boolean): PreparedImagePack {
        check(enabled)
        return if (withSounds) backend.extractAndCheckOriginalResources(path) else backend.extractOriginalImagePack(path)
    }

    companion object {
        val source = VisualAssetSource.ORIGINAL
        val id get() = source.resourcePackId
        val DEFAULT: OriginalGameAssetBridge = object : OriginalGameAssetBridge { override val enabled = true }
        val DISABLED: OriginalGameAssetBridge = object : OriginalGameAssetBridge { override val enabled = false }

        fun forBackend(backend: VisualAssetSettings?) = if (backend?.originalGameAssetsEnabled == false) DISABLED else DEFAULT

        fun usesPcRotation(provider: String?, profile: String): Boolean =
            provider?.startsWith("reforge:pc-original-resources-") == true || provider == id && profile.startsWith("rw.pc.")

        private val discoveredSteamOriginalDir: Path? by lazy {
            discoverLocalSteamRustedWarfareDir()
        }

        internal fun discoverLocalSteamRustedWarfareDir(): Path? {
            System.getProperty("reforge.original.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { prop ->
                val p = runCatching { Paths.get(prop).toAbsolutePath().normalize() }.getOrNull()
                if (p != null && Files.isDirectory(p.resolve("assets/maps/skirmish"))) return p
            }
            val candidateRoots = LinkedHashSet<Path>()
            for (envName in listOf("ProgramFiles(x86)", "ProgramFiles")) {
                System.getenv(envName)?.let { base ->
                    runCatching { Paths.get(base, "Steam") }.getOrNull()?.let { candidateRoots.add(it) }
                }
            }
            for (drive in java.io.File.listRoots().orEmpty()) {
                val dPath = runCatching { drive.toPath() }.getOrNull() ?: continue
                for (sub in listOf("SteamLibrary", "Steam", "Program Files/Steam", "Program Files (x86)/Steam", "Games/Steam")) {
                    runCatching { dPath.resolve(sub) }.getOrNull()?.let { candidateRoots.add(it) }
                }
            }
            val libraryDirs = LinkedHashSet<Path>()
            val vdfPathRegex = Regex(""""path"\s+"([^"]+)"""")
            for (steamRoot in candidateRoots) {
                libraryDirs.add(steamRoot)
                val vdf = steamRoot.resolve("steamapps/libraryfolders.vdf")
                if (Files.isRegularFile(vdf)) {
                    val text = runCatching { readUtf8Text(vdf) }.getOrNull().orEmpty()
                    for (m in vdfPathRegex.findAll(text)) {
                        val rawLib = m.groupValues[1].replace("\\\\", "\\")
                        runCatching { Paths.get(rawLib).toAbsolutePath().normalize() }.getOrNull()?.let { libraryDirs.add(it) }
                    }
                }
            }
            for (lib in libraryDirs) {
                val rw = lib.resolve("steamapps/common/Rusted Warfare")
                if (Files.isDirectory(rw.resolve("assets/maps/skirmish"))) {
                    return rw
                }
            }
            return null
        }
    }
}
