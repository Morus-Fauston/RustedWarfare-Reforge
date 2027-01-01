package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.CRC32

data class ReplayIdentity(val engineVersion: String, val contentHash: String, val mapId: String) {
    init {
        require(engineVersion.isNotBlank() && mapId.isNotBlank())
        require(contentHash.matches(Regex("[0-9a-f]{64}")))
    }
}

/**
 * Read-only lightweight replay header parsed from the leading stream prefix without decoding
 * initial world state, embedded terrain, frame stream, or persistent keyframe anchors.
 */
class ReplayHeader internal constructor(
    val formatVersion: Int,
    val identity: ReplayIdentity,
    val terrainHash: String,
    val seed: Long,
    val lastStep: Long,
    private val launch: ByteArray,
    val hasEmbeddedMap: Boolean = false,
) {
    val simulationSeconds: Double get() = (lastStep + 1L).coerceAtLeast(0L) / 60.0
    val hasLaunch: Boolean get() = launch.isNotEmpty()
    fun <T> readLaunch(read: CheckpointReader.() -> T): T? = if (launch.isEmpty()) null else launch.unpack(read)
    fun matches(map: MapDefinition): Boolean = replayMapHash(map) == terrainHash
    fun matches(pkg: LoadedMapPackage): Boolean = replayMapPackageHash(pkg) == terrainHash
    fun matches(scenario: Scenario): Boolean = replayScenarioMapHash(scenario) == terrainHash

    companion object {
        fun terrainHashOf(map: MapDefinition): String = replayMapHash(map)
        fun terrainHashOf(pkg: LoadedMapPackage): String = replayMapPackageHash(pkg)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReplayHeader) return false
        return formatVersion == other.formatVersion &&
            identity == other.identity &&
            terrainHash == other.terrainHash &&
            seed == other.seed &&
            lastStep == other.lastStep &&
            hasEmbeddedMap == other.hasEmbeddedMap &&
            launch.contentEquals(other.launch)
    }

    override fun hashCode(): Int {
        var result = formatVersion
        result = 31 * result + identity.hashCode()
        result = 31 * result + terrainHash.hashCode()
        result = 31 * result + seed.hashCode()
        result = 31 * result + lastStep.hashCode()
        result = 31 * result + hasEmbeddedMap.hashCode()
        result = 31 * result + launch.contentHashCode()
        return result
    }
}

internal fun packet(write: CheckpointWriter.() -> Unit): ByteArray {
    val output = ByteArrayOutputStream()
    DataOutputStream(output).use { CheckpointWriter(it).write() }
    return output.toByteArray()
}

internal inline fun <T> checkedReplay(read: () -> T): T = try {
    read()
} catch (failure: IllegalArgumentException) {
    throw failure
} catch (failure: Exception) {
    throw IllegalArgumentException("Invalid or truncated replay", failure)
}

internal fun <T> ByteArray.unpack(read: CheckpointReader.() -> T): T = inputStream().unpack(read)

internal fun <T> java.io.InputStream.unpack(read: CheckpointReader.() -> T): T = checkedReplay {
    DataInputStream(this).use { data ->
        CheckpointReader(data).read().also { require(data.read() == -1) { "Unexpected trailing replay bytes" } }
    }
}

private const val MAGIC = 0x525752455245504CL // RWREREPL
private const val MAX_FRAME = 4 shl 20
internal const val MAX_REPLAY = 128 shl 20
private const val TRAILER = 36
private const val MIN_BODY_AFTER_LAUNCH = 16 // initial len + embedded len + frames count + anchors count

private fun CheckpointWriter.blob(bytes: ByteArray, limit: Int = MAX_REPLAY) {
    require(bytes.size in 0..limit)
    int(bytes.size)
    block(bytes, bytes.size)
}

private fun CheckpointReader.blob(limit: Int = MAX_REPLAY): ByteArray = boundedBytes(limit)

private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
    var bytesRead: Long = 0L
        private set

    override fun read(): Int {
        val v = super.read()
        if (v >= 0) bytesRead++
        return v
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) bytesRead += n
        return n
    }
}

internal class ReplayFrame(val step: Long, val seat: String, val kind: String, val payload: ByteArray)
internal class Anchor(val step: Long, val offset: Int, val save: ByteArray)

/** A frame's step is the last committed index at acceptance. -1 denotes pre-tick input. */
class ReplayTape internal constructor(
    val identity: ReplayIdentity,
    val terrainHash: String,
    val seed: Long,
    val lastStep: Long,
    private val launch: ByteArray,
    internal val initial: ByteArray,
    internal val frames: List<ReplayFrame>,
    internal val anchors: List<Anchor>,
    private val embedded: ByteArray = byteArrayOf(),
) {
    fun matches(map: MapDefinition): Boolean = replayMapHash(map) == terrainHash

    fun matches(pkg: LoadedMapPackage): Boolean = replayMapPackageHash(pkg) == terrainHash

    fun matches(scenario: Scenario): Boolean = replayScenarioMapHash(scenario) == terrainHash

    fun withEmbeddedMap(map: MapDefinition): ReplayTape {
        require(matches(map))
        return ReplayTape(identity, terrainHash, seed, lastStep, launch, initial, frames, anchors, EmbeddedTerrain.encode(map))
    }

    fun withEmbeddedMapPackage(pkg: LoadedMapPackage): ReplayTape {
        require(matches(pkg)) { "Replay mapContentHash mismatch for package '${pkg.id}'" }
        return ReplayTape(identity, terrainHash, seed, lastStep, launch, initial, frames, anchors, EmbeddedTerrain.encodeMapPackage(pkg))
    }

    fun withEmbeddedScenario(scenario: Scenario): ReplayTape {
        require(matches(scenario)) { "Replay mapContentHash mismatch for scenario '${scenario.scenarioId}'" }
        val needsStrippedPackage = scenario.isMultiWorld ||
            scenario.defaultWorldId != Scenario.DEFAULT_SUB_WORLD_ID ||
            scenario.scriptEntry != null ||
            scenario.scriptSources.isNotEmpty() ||
            scenario.compiledScript != null
        val payload = if (needsStrippedPackage) {
            EmbeddedTerrain.encodeScenarioPackage(scenario)
        } else {
            EmbeddedTerrain.encode(scenario.map)
        }
        return ReplayTape(identity, terrainHash, seed, lastStep, launch, initial, frames, anchors, payload)
    }

    fun embeddedMap(): MapDefinition? = if (embedded.isEmpty()) null
        else if (EmbeddedTerrain.isStrippedMapPackage(embedded)) embeddedMapPackage()?.defaultSubWorld?.map
        else EmbeddedTerrain.decode(embedded).also { require(matches(it)) { "Replay map mismatch" } }

    fun embeddedMapPackage(): LoadedMapPackage? =
        if (!EmbeddedTerrain.isStrippedMapPackage(embedded)) null
        else EmbeddedTerrain.decodeMapPackage(embedded).also { require(matches(it)) { "Replay map package mismatch" } }

    internal fun rawEmbeddedStrippedZipForTest(): ByteArray? = EmbeddedTerrain.rawStrippedZipBytes(embedded)

    val header: ReplayHeader get() = ReplayHeader(FORMAT, identity, terrainHash, seed, lastStep, launch.copyOf(), embedded.isNotEmpty())
    val firstSeekStep: Long get() = if (initial.isEmpty()) anchors.first().step else 0L
    val keySteps get() = anchors.map { it.step }
    val commandCount get() = frames.size
    fun commandSteps(kind: String) = frames.filter { it.kind == kind }.map { it.step }
    fun <T> readLaunch(read: CheckpointReader.() -> T): T? = if (launch.isEmpty()) null else launch.unpack(read)

    /**
     * Extracts the authoritative set of sub-world IDs declared by this replay without requiring
     * external map files or full world simulation.
     */
    fun inspectWorldIds(): Set<String> = checkedReplay {
        if (embedded.isNotEmpty() && EmbeddedTerrain.isStrippedMapPackage(embedded)) {
            val pkg = embeddedMapPackage()
            if (pkg != null && pkg.worlds.isNotEmpty()) {
                return@checkedReplay pkg.worlds.mapTo(LinkedHashSet()) { it.id }
            }
        }
        if (initial.isNotEmpty()) {
            DataInputStream(initial.inputStream()).use { data ->
                val reader = CheckpointReader(data)
                reader.int().also { require(it > 0) }
                return@checkedReplay extractScenarioWorldIdsFromStream(reader)
            }
        }
        val firstAnchor = anchors.firstOrNull()
        if (firstAnchor != null) {
            val (_, payload) = SaveEnvelope.verify(
                firstAnchor.save.inputStream(),
                firstAnchor.save.size.toLong(),
                "slot-1",
                true,
            )
            DataInputStream(java.util.zip.GZIPInputStream(requireNotNull(payload).inputStream()).buffered()).use { data ->
                val reader = CheckpointReader(data)
                reader.int().also { require(it > 0) }
                // Skip KinematicsExperimentConfig + trafficSeparationEnabled before writeScenario
                reader.boolean()
                reader.int()
                reader.boolean()
                reader.boolean()
                reader.int()
                reader.boolean()
                reader.int()
                reader.boolean()
                return@checkedReplay extractScenarioWorldIdsFromStream(reader)
            }
        }
        linkedSetOf(Scenario.DEFAULT_SUB_WORLD_ID)
    }

    fun encode(): ByteArray {
        val body = packet {
            long(MAGIC)
            int(FORMAT)
            string(identity.engineVersion)
            string(identity.contentHash)
            string(identity.mapId)
            string(terrainHash)
            long(seed)
            long(lastStep)
            blob(launch, MAX_FRAME)
            blob(initial)
            blob(embedded, 16 shl 20)
            list(frames) {
                long(it.step)
                string(it.seat)
                string(it.kind)
                blob(it.payload, MAX_FRAME)
            }
            list(anchors) {
                long(it.step)
                int(it.offset)
                blob(it.save)
            }
        }
        require(body.size <= MAX_REPLAY - TRAILER)
        return packet {
            block(body, body.size)
            int(CRC32().apply { update(body) }.value.toInt())
            block(MessageDigest.getInstance("SHA-256").digest(body), 32)
        }
    }

    /**
     * Computes the lowercase 64-hex SHA-256 digest of the complete encoded `.rwrereplay` byte stream
     * (covering header, launch metadata, initial state, embedded map, full frame stream, and anchors).
     */
    fun contentDigestSha256(): String =
        MessageDigest.getInstance("SHA-256")
            .digest(encode())
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val FORMAT = 3

        /**
         * Streams [file] read-only (zero mutation) and returns its lowercase 64-hex SHA-256 content digest.
         */
        fun contentDigestSha256(file: Path): String {
            require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Replay file missing: $file" }
            val totalSize = Files.size(file)
            require(totalSize in 1L..MAX_REPLAY.toLong()) { "Replay file size out of range: $totalSize" }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65_536)
            var remaining = totalSize
            Files.newInputStream(file).use { input ->
                while (remaining > 0L) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    require(read > 0) { "Unexpected EOF while hashing replay file" }
                    digest.update(buffer, 0, read)
                    remaining -= read.toLong()
                }
                require(input.read() == -1) { "Replay file grew while hashing" }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun extractScenarioWorldIdsFromStream(r: CheckpointReader): Set<String> {
            r.string() // scenarioId
            r.string() // primary map digest
            r.list { r.string() } // unitDefinitions keys
            r.list {
                r.string()
                r.int()
                if (r.boolean()) r.string()
            }
            r.list {
                r.string(); r.string(); r.string()
                r.double(); r.double()
                r.double(); r.double()
                r.list { r.double(); r.double() }
                if (r.boolean()) r.string()
                if (r.boolean()) r.boolean()
                r.map { r.int() to r.string() }
                repeat(5) { r.boolean() }
                if (r.boolean()) r.string()
            }
            repeat(8) { r.string() } // CoordinateModel
            repeat(4) { r.string() } // TimeModel
            if (r.boolean()) { r.double(); r.double() } // MovementContract
            if (r.boolean()) { r.int(); r.int(); r.boolean(); r.boolean() } // KnowledgeRules
            if (r.boolean()) {
                r.int(); r.int()
                r.map { r.string() to r.long() }
                r.long()
            } // CombatContract
            if (r.boolean()) { r.map { r.string() to r.long() } } // EconomyContract
            if (r.boolean()) { r.map { r.string() to r.long() } } // MaintenanceContract
            r.boolean() // nukesEnabled
            if (r.boolean()) { r.int(); r.float() } // MatchRulesContract
            val defaultWorldId = r.string().also { require(it.isNotBlank()) }
            val subWorldIds = r.list {
                val wid = r.string().also { require(it.isNotBlank()) }
                r.boolean() // wakeOnEnter
                r.boolean() // initiallySelectable
                if (r.boolean()) r.string()
                r.string()
                wid
            }
            return if (subWorldIds.isEmpty()) linkedSetOf(defaultWorldId) else LinkedHashSet(subWorldIds)
        }

        /**
         * Reads ONLY the leading metadata header (`MAGIC`, `FORMAT`, `ReplayIdentity`, `terrainHash`,
         * `seed`, `lastStep`, `launch` summary blob, and whether an embedded map payload is present)
         * from [input], skipping `initial`, `embedded`, frame stream, keyframe anchors, and trailer
         * so replay lists scan in milliseconds.
         */
        fun scanHeader(input: InputStream, totalBytes: Long? = null): ReplayHeader = checkedReplay {
            if (totalBytes != null) {
                require(totalBytes in (TRAILER + MIN_BODY_AFTER_LAUNCH)..MAX_REPLAY.toLong()) {
                    "Replay file size out of range: $totalBytes"
                }
            }
            val counter = CountingInputStream(input)
            val data = DataInputStream(counter)
            val reader = CheckpointReader(data)
            require(reader.long() == MAGIC) { "Unsupported replay magic" }
            val format = reader.int()
            require(format == FORMAT) { "Unsupported replay format: $format" }
            val id = ReplayIdentity(reader.string(), reader.string(), reader.string())
            val terrain = reader.string().also { require(it.matches(Regex("[0-9a-f]{64}"))) }
            val seed = reader.long()
            val last = reader.long().also { require(it in 0 until Long.MAX_VALUE) }
            val launchBytes = reader.blob(MAX_FRAME)
            val initialLen = reader.int()
            require(initialLen in 0..MAX_REPLAY) { "Invalid initial state length: $initialLen" }
            if (totalBytes != null) {
                val minRemainingAfterInitial = (12 + TRAILER).toLong()
                require(totalBytes - counter.bytesRead >= initialLen.toLong() + minRemainingAfterInitial) {
                    "Truncated replay body after header"
                }
            }
            skipExact(data, initialLen.toLong())
            val embeddedLen = reader.int()
            require(embeddedLen in 0..(16 shl 20)) { "Invalid embedded map length: $embeddedLen" }
            if (totalBytes != null) {
                require(totalBytes - counter.bytesRead >= embeddedLen.toLong() + (8 + TRAILER).toLong()) {
                    "Truncated replay body after embedded map length"
                }
            }
            ReplayHeader(format, id, terrain, seed, last, launchBytes, hasEmbeddedMap = embeddedLen > 0)
        }

        private fun skipExact(input: InputStream, count: Long) {
            var remaining = count
            val scratch = if (remaining > 0L) ByteArray(minOf(remaining, 4096L).toInt()) else null
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                } else {
                    val buf = requireNotNull(scratch)
                    val read = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
                    require(read > 0) { "Unexpected EOF while skipping replay prefix" }
                    remaining -= read
                }
            }
        }

        fun scanHeader(path: Path): ReplayHeader = checkedReplay {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Not a regular replay file" }
            val size = Files.size(path)
            java.nio.channels.FileChannel.open(path).use { channel ->
                val raw = java.nio.channels.Channels.newInputStream(channel)
                val counter = CountingInputStream(raw)
                val data = DataInputStream(counter)
                val reader = CheckpointReader(data)
                require(size in (TRAILER + MIN_BODY_AFTER_LAUNCH)..MAX_REPLAY.toLong()) {
                    "Replay file size out of range: $size"
                }
                require(reader.long() == MAGIC) { "Unsupported replay magic" }
                val format = reader.int()
                require(format == FORMAT) { "Unsupported replay format: $format" }
                val id = ReplayIdentity(reader.string(), reader.string(), reader.string())
                val terrain = reader.string().also { require(it.matches(Regex("[0-9a-f]{64}"))) }
                val seed = reader.long()
                val last = reader.long().also { require(it in 0 until Long.MAX_VALUE) }
                val launchBytes = reader.blob(MAX_FRAME)
                val initialLen = reader.int()
                require(initialLen in 0..MAX_REPLAY) { "Invalid initial state length: $initialLen" }
                val embeddedLenOffset = counter.bytesRead + initialLen.toLong()
                require(size - embeddedLenOffset >= (12 + TRAILER).toLong()) {
                    "Truncated replay body after header"
                }
                channel.position(embeddedLenOffset)
                val embeddedLen = DataInputStream(java.nio.channels.Channels.newInputStream(channel)).readInt()
                require(embeddedLen in 0..(16 shl 20)) { "Invalid embedded map length: $embeddedLen" }
                require(size - (embeddedLenOffset + 4L) >= embeddedLen.toLong() + (8 + TRAILER).toLong()) {
                    "Truncated replay body after embedded map length"
                }
                ReplayHeader(format, id, terrain, seed, last, launchBytes, hasEmbeddedMap = embeddedLen > 0)
            }
        }

        fun scanHeader(bytes: ByteArray): ReplayHeader = checkedReplay {
            ByteArrayInputStream(bytes).use { input ->
                scanHeader(input, totalBytes = bytes.size.toLong())
            }
        }

        fun decode(bytes: ByteArray, expected: ReplayIdentity? = null): ReplayTape = checkedReplay {
            require(bytes.size in TRAILER..MAX_REPLAY)
            val end = bytes.size - TRAILER
            val trailer = DataInputStream(ByteArrayInputStream(bytes, end, TRAILER))
            require(CRC32().apply { update(bytes, 0, end) }.value.toInt() == trailer.readInt()) { "Replay CRC mismatch" }
            val digest = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, end) }
            require(digest.digest().contentEquals(bytes.copyOfRange(end + 4, bytes.size))) { "Replay checksum mismatch" }
            ByteArrayInputStream(bytes, 0, end).unpack {
                require(long() == MAGIC && int() == FORMAT) { "Unsupported replay format" }
                val id = ReplayIdentity(string(), string(), string())
                require(expected == null || expected == id) { "Replay engine, content or map mismatch" }
                val terrain = string().also { require(it.matches(Regex("[0-9a-f]{64}"))) }
                val seed = long()
                val last = long().also { require(it in 0 until Long.MAX_VALUE) }
                val config = blob(MAX_FRAME)
                val initial = blob()
                val embedded = blob(16 shl 20)
                var previous = -1L
                val frames = list {
                    val step = long().also { require(it in previous..last) }
                    previous = step
                    val seat = string().also { require(it.isNotBlank()) }
                    val kind = string()
                    val payload = blob(MAX_FRAME)
                    require(supports(kind)) { "Unsupported replay action: $kind" }
                    ReplayFrame(step, seat, kind, payload)
                }
                previous = -1L
                val anchors = list {
                    val step = long().also { require(it > previous && it <= last) }
                    previous = step
                    val offset = int().also { require(it in 0..frames.size) }
                    require(offset == 0 || frames[offset - 1].step <= step)
                    require(offset == frames.size || frames[offset].step >= step)
                    Anchor(step, offset, blob())
                }
                require(initial.isNotEmpty() || anchors.firstOrNull()?.offset == 0)
                ReplayTape(id, terrain, seed, last, config, initial, frames, anchors, embedded)
            }
        }
    }
}
