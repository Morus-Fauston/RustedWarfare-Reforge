package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.session.LoadedSandbox
import com.rustedwarfare.reforge.client.diagnostics.DiagnosticWriter
import com.rustedwarfare.reforge.client.diagnostics.FixedDiagnosticRecord
import com.rustedwarfare.reforge.client.diagnostics.JsonlDiagnosticSink
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

/** Window diagnostics, deliberately separate from the test line's formal trajectory schema. */
class JsonlEvidence internal constructor(private val directory: Path, private val runId: String, inputs: Path,
                                        classpath: String = System.getProperty("java.class.path"),
                                        cwd: Path = Path.of("").toAbsolutePath(),
                                        createWriter: (Path) -> java.io.BufferedWriter) : ClientEvidence, AutoCloseable {
    constructor(directory: Path, runId: String, inputs: Path) : this(directory, runId, inputs,
        createWriter = { Files.newBufferedWriter(it, StandardOpenOption.CREATE_NEW) })
    private val writer: java.io.BufferedWriter
    private val sink: JsonlDiagnosticSink

    init {
        Files.createDirectories(directory.parent)
        Files.createDirectory(directory)
        Files.createDirectories(directory.resolve("reforge"))
        Files.createDirectories(directory.resolve("logs"))
        Files.createDirectories(directory.resolve("review"))
        writer = createWriter(directory.resolve("reforge/client-diagnostic.jsonl"))
        try {
            val runtime = captureRuntimeIdentity(classpath, cwd).map { path ->
                if (Files.isRegularFile(path)) identity(path) else mapOf("path" to path.toString(), "exists" to false)
            }
            Files.writeString(directory.resolve("manifest.json"), json(mapOf(
                "format" to "p001.windows-diagnostic.v1", "runId" to runId,
                "startedAt" to Instant.now().toString(), "inputs" to inputs.toString(),
                "javaVersion" to System.getProperty("java.version"), "javaHome" to System.getProperty("java.home"),
                "osName" to System.getProperty("os.name"), "osVersion" to System.getProperty("os.version"),
                "osArch" to System.getProperty("os.arch"), "workingDirectory" to cwd.normalize().toString(),
                "runtimeJars" to runtime,
                "originalGameExecuted" to false, "compatibilityVerdict" to "not-evaluated",
            )), StandardOpenOption.CREATE_NEW)
        } catch (failure: Throwable) {
            preserveFailure(failure) { writer.close() }
            throw failure
        }
        sink = JsonlDiagnosticSink(
            writer = BoundedDiagnosticWriter(diagnosticOutput(runId, writer)),
            defaultCaptureFlush = { kind, fixed -> kind != "observation" || fixed.values["phase"] != "step" },
            defaultObservationFlush = { phase -> phase != "step" },
            observationMetadata = { mapOf("wallTime" to Instant.now().toString()) },
            captureMetadata = { mapOf("runId" to runId, "wallTime" to Instant.now().toString()) },
        )
    }

    override fun recordObservation(phase: String, observation: PlayerObservation, generation: Long?) {
        sink.recordObservation(phase, observation, generation)
    }

    override fun acceptRecord(kind: String, values: Map<String, Any?>) {
        sink.acceptRecord(kind, values)
    }

    override fun prepareLoadReady(generation: Long, loaded: LoadedSandbox): () -> Unit {
        val ready = super<ClientEvidence>.prepareLoadReady(generation, loaded)
        val contentRoot = requireNotNull(loaded.inputRoot) { "Loaded input root is required for identity evidence" }
        val scenario = loaded.scenario
        val contentPack = loaded.contentPack
        val parsedSources = loaded.contentSources.associateBy { it.path }
        val files = linkedSetOf<Path>()
        files.addAll(loaded.inputs.files)
        files.addAll(parsedSources.keys)
        if (loaded.inputs.useScenarioImages) {
            files += scenario.map.tileSets.map { it.imagePath }
            files += scenario.unitDefinitions.values.map { it.imagePath }
            files += scenario.unitDefinitions.values.mapNotNull { it.combat?.turretImagePath }
            files += scenario.unitDefinitions.values.mapNotNull { it.combat?.deadImagePath }
            files += scenario.unitDefinitions.values.mapNotNull { it.durability?.deadImagePath }
            files += scenario.unitDefinitions.values.mapNotNull { it.building?.backImagePath }
        }
        loaded.inputs.manifest?.let(files::add)
        val identities = files.map { it.toAbsolutePath().normalize() }.distinct().associateWith { file ->
            val parsed = parsedSources[file]
            if (parsed == null) identity(file) else mapOf("path" to parsed.path.toString(), "bytes" to parsed.bytes, "sha256" to parsed.sha256)
        }
        val manifest = loaded.inputs.manifest?.let { identities.getValue(it.toAbsolutePath().normalize()) }
            ?: loaded.inputs.absentManifest?.let { mapOf("path" to it.toAbsolutePath().normalize().toString(), "exists" to false) }
        val packageManifest = contentPack?.let { selected ->
            val source = parsedSources.getValue(selected.pack.manifest)
            mapOf("path" to source.path.toString(), "bytes" to source.bytes, "sha256" to source.sha256)
        }
        val contentSet = contentPack?.content?.let { content ->
            val packages = content.packages.associateBy { it.id }
            fun loadedIdentity(path: Path): Map<String, Any?> {
                val source = parsedSources.getValue(path)
                return mapOf("path" to source.path.toString(), "bytes" to source.bytes, "sha256" to source.sha256)
            }
            mapOf("packages" to content.packages.map { pack -> mapOf("id" to pack.id, "name" to pack.name,
                "root" to pack.root.toString(), "manifest" to loadedIdentity(pack.manifest), "dependencies" to pack.dependencies) },
                "units" to content.provenance.mapValues { (_, origin) -> mapOf("packageId" to origin.packageId,
                    "manifest" to loadedIdentity(packages.getValue(origin.packageId).manifest),
                    "entryPath" to origin.entryPath.toString(), "replacedPackageIds" to origin.replacedPackageIds) })
        }
        val frozen = FixedDiagnosticRecord.capture("input-identities",
            mapOf("generation" to generation,
                "root" to contentRoot.toString(), "scenarioId" to scenario.scenarioId,
                "sandboxManifest" to (packageManifest ?: manifest),
                "files" to identities.values.toList()) + (contentPack?.let { selected -> mapOf("contentPack" to mapOf(
                    "id" to selected.pack.id, "name" to selected.pack.name, "unitId" to selected.unitId,
                    "root" to selected.pack.root.toString(), "manifest" to packageManifest), "contentSet" to contentSet) } ?: emptyMap())
        )
        return {
            ready()
            acceptRecord(frozen.kind, frozen.values)
        }
    }

    override fun close() { sink.close() }

    private fun identity(path: Path): Map<String, Any?> {
        val absolute = path.toAbsolutePath().normalize()
        require(Files.isRegularFile(absolute)) { "Missing evidence source: $absolute" }
        return mapOf("path" to absolute.toString(), "bytes" to Files.size(absolute),
            "sha256" to evidenceSha256(absolute))
    }

    private fun json(value: Any?): String = JsonlDiagnosticSink.encodeJson(value)
}

/** The worker owns the output and immutable run identity, never its host or GL objects. */
private fun diagnosticOutput(runId: String, writer: java.io.BufferedWriter): DiagnosticWriter.Output =
    JsonlDiagnosticSink.lineOutput(writer) { sequence, record ->
        mapOf(
            "format" to "p001.windows-diagnostic.v1",
            "runId" to runId,
            "sequence" to sequence,
            "wallTime" to record.metadata["wallTime"],
            "kind" to record.kind,
        ) + record.values
    }

/** A failed diagnostic output must fail the capture job without interrupting the active simulation. */
internal class WindowEvidence(
    private val sink: ClientEvidence,
    private val report: (java.io.IOException) -> Unit,
) : ClientEvidence {
    private var failure: java.io.IOException? = null
    override val capturesObservations get() = failure == null && sink.capturesObservations

    private inline fun output(write: () -> Unit) {
        if (failure != null) return
        try {
            write()
        } catch (error: java.io.IOException) {
            failure = error
            report(error)
        }
    }

    override fun acceptRecord(kind: String, values: Map<String, Any?>) = output { sink.acceptRecord(kind, values) }

    override fun recordObservation(phase: String, observation: PlayerObservation, generation: Long?) =
        output { sink.recordObservation(phase, observation, generation) }

    override fun prepareLoadReady(generation: Long, loaded: LoadedSandbox): () -> Unit {
        checkFailure()
        // Identity reads are preparation failures. Only a subsequent output failure detaches the writer.
        val publish = sink.prepareLoadReady(generation, loaded)
        return {
            output(publish)
            checkFailure()
        }
    }

    fun checkFailure() {
        failure?.let { throw it }
    }
}
