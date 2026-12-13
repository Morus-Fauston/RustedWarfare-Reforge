package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** Reproducibility hardware/JVM environment fingerprint captured into [ExperimentManifest]. */
data class HostFingerprint(
    val osName: String,
    val osArch: String,
    val osVersion: String,
    val availableProcessors: Int,
    val jvmVendor: String,
    val jvmVersion: String,
    val maxHeapBytes: Long,
) {
    companion object {
        fun capture(): HostFingerprint = HostFingerprint(
            osName = System.getProperty("os.name") ?: "unknown",
            osArch = System.getProperty("os.arch") ?: "unknown",
            osVersion = System.getProperty("os.version") ?: "unknown",
            availableProcessors = Runtime.getRuntime().availableProcessors(),
            jvmVendor = System.getProperty("java.vendor") ?: "unknown",
            jvmVersion = System.getProperty("java.version") ?: "unknown",
            maxHeapBytes = Runtime.getRuntime().maxMemory(),
        )
    }
}

/**
 * Standardized experiment reproducibility receipt (`ExperimentManifest.json`) emitted by
 * `:Engine:research` runners (`ADR-024 §2.4` / `ENG-P027-007`).
 */
data class ExperimentManifest(
    val schemaVersion: Int = 2,
    val experimentId: String,
    val engineVersion: String = ResearchStateHash.RESEARCH_ENGINE_VERSION,
    val gitSha: String,
    val contentSha256: String,
    val scenarioId: String,
    val scenarioSha256: String,
    val config: KinematicsExperimentConfig,
    val policyName: String,
    val flowModulatorName: String,
    val seeds: List<Int>,
    val stepsPerSeed: Int,
    val createdAtUtc: String = Instant.now().toString(),
    val host: HostFingerprint = HostFingerprint.capture(),
    val matchInputs: List<org.hjson.JsonObject> = emptyList(),
) {
    fun toJson(): String = buildString {
        append("{\n")
        append("  \"schemaVersion\": ").append(schemaVersion).append(",\n")
        append("  \"experimentId\": \"").append(ResearchStateHash.escapeJson(experimentId)).append("\",\n")
        append("  \"engineVersion\": \"").append(ResearchStateHash.escapeJson(engineVersion)).append("\",\n")
        append("  \"gitSha\": \"").append(ResearchStateHash.escapeJson(gitSha)).append("\",\n")
        append("  \"contentSha256\": \"").append(ResearchStateHash.escapeJson(contentSha256)).append("\",\n")
        append("  \"scenarioId\": \"").append(ResearchStateHash.escapeJson(scenarioId)).append("\",\n")
        append("  \"scenarioSha256\": \"").append(ResearchStateHash.escapeJson(scenarioSha256)).append("\",\n")
        append("  \"policyName\": \"").append(ResearchStateHash.escapeJson(policyName)).append("\",\n")
        append("  \"flowModulatorName\": \"").append(ResearchStateHash.escapeJson(flowModulatorName)).append("\",\n")
        append("  \"seeds\": [").append(seeds.joinToString(", ")).append("],\n")
        append("  \"stepsPerSeed\": ").append(stepsPerSeed).append(",\n")
        append("  \"createdAtUtc\": \"").append(ResearchStateHash.escapeJson(createdAtUtc)).append("\",\n")
        append("  \"config\": {\n")
        append("    \"enableOrca\": ").append(config.enableOrca).append(",\n")
        append("    \"orcaMaxNeighbors\": ").append(config.orcaMaxNeighbors).append(",\n")
        append("    \"adaptiveOpenWaterNeighbors\": ").append(config.adaptiveOpenWaterNeighbors).append(",\n")
        append("    \"enableSoftSeparation\": ").append(config.enableSoftSeparation).append(",\n")
        append("    \"envelopeMode\": \"").append(config.envelopeMode.name).append("\",\n")
        append("    \"enableFlowGateCongestion\": ").append(config.enableFlowGateCongestion).append(",\n")
        append("    \"avoidanceThreads\": ").append(config.avoidanceThreads).append("\n")
        append("  },\n")
        append("  \"matchInputs\": ").append(matchInputs.joinToString(",", "[", "]")).append(",\n")
        append("  \"host\": {\n")
        append("    \"osName\": \"").append(ResearchStateHash.escapeJson(host.osName)).append("\",\n")
        append("    \"osArch\": \"").append(ResearchStateHash.escapeJson(host.osArch)).append("\",\n")
        append("    \"osVersion\": \"").append(ResearchStateHash.escapeJson(host.osVersion)).append("\",\n")
        append("    \"availableProcessors\": ").append(host.availableProcessors).append(",\n")
        append("    \"jvmVendor\": \"").append(ResearchStateHash.escapeJson(host.jvmVendor)).append("\",\n")
        append("    \"jvmVersion\": \"").append(ResearchStateHash.escapeJson(host.jvmVersion)).append("\",\n")
        append("    \"maxHeapBytes\": ").append(host.maxHeapBytes).append("\n")
        append("  }\n")
        append("}\n")
    }

    fun writeJson(path: Path) {
        path.parent?.let { Files.createDirectories(it) }
        Files.writeString(path, toJson(), StandardCharsets.UTF_8)
    }

    companion object {
        /**
         * Resolves the current repository HEAD commit SHA best-effort without spawning external
         * processes (handles both normal `.git/HEAD` directories and Git worktree `.git` files).
         */
        fun resolveGitSha(startDir: Path = Path.of("").toAbsolutePath().normalize()): String {
            var dir: Path? = startDir
            while (dir != null) {
                val dotGit = dir.resolve(".git")
                if (Files.exists(dotGit)) {
                    val gitDir = resolveGitDir(dotGit) ?: return "unknown"
                    return readHeadSha(gitDir) ?: "unknown"
                }
                dir = dir.parent
            }
            return "unknown"
        }

        private fun resolveGitDir(dotGit: Path): Path? {
            if (Files.isDirectory(dotGit)) return dotGit
            if (!Files.isRegularFile(dotGit)) return null
            val content = runCatching { Files.readString(dotGit, StandardCharsets.UTF_8).trim() }.getOrNull() ?: return null
            if (!content.startsWith("gitdir:")) return null
            val rawTarget = content.removePrefix("gitdir:").trim()
            return dotGit.parent.resolve(rawTarget).normalize()
        }

        private fun readHeadSha(gitDir: Path): String? {
            val headFile = gitDir.resolve("HEAD")
            if (!Files.isRegularFile(headFile)) return null
            val head = runCatching { Files.readString(headFile, StandardCharsets.UTF_8).trim() }.getOrNull() ?: return null
            if (!head.startsWith("ref:")) return head
            val refPath = head.removePrefix("ref:").trim()
            val directRef = gitDir.resolve(refPath)
            if (Files.isRegularFile(directRef)) {
                return runCatching { Files.readString(directRef, StandardCharsets.UTF_8).trim() }.getOrNull()
            }
            val commonDirFile = gitDir.resolve("commondir")
            val commonDir = if (Files.isRegularFile(commonDirFile)) {
                val rel = runCatching { Files.readString(commonDirFile, StandardCharsets.UTF_8).trim() }.getOrNull()
                if (rel != null) gitDir.resolve(rel).normalize() else gitDir
            } else {
                gitDir
            }
            val commonRef = commonDir.resolve(refPath)
            if (Files.isRegularFile(commonRef)) {
                return runCatching { Files.readString(commonRef, StandardCharsets.UTF_8).trim() }.getOrNull()
            }
            val packedRefs = commonDir.resolve("packed-refs")
            if (Files.isRegularFile(packedRefs)) {
                val lines = runCatching { Files.readAllLines(packedRefs, StandardCharsets.UTF_8) }.getOrNull().orEmpty()
                for (line in lines) {
                    if (line.startsWith("#") || line.startsWith("^") || line.isBlank()) continue
                    val parts = line.split(' ')
                    if (parts.size >= 2 && parts[1] == refPath) return parts[0]
                }
            }
            return null
        }
    }
}
