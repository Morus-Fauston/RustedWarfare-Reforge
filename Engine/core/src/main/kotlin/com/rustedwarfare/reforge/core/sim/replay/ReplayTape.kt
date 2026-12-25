package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.io.*
import java.security.MessageDigest
import java.util.zip.CRC32

data class ReplayIdentity(val engineVersion: String, val contentHash: String, val mapId: String) {
    init {
        require(engineVersion.isNotBlank() && mapId.isNotBlank())
        require(contentHash.matches(Regex("[0-9a-f]{64}")))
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

internal fun <T> ByteArray.unpack(read: CheckpointReader.() -> T): T = checkedReplay {
    DataInputStream(inputStream()).use { data ->
        CheckpointReader(data).read().also { require(data.read() == -1) { "Unexpected trailing replay bytes" } }
    }
}

private const val MAGIC = 0x525752455245504CL // RWREREPL
private const val MAX_FRAME = 4 shl 20
internal const val MAX_REPLAY = 128 shl 20
private const val TRAILER = 36

private fun CheckpointWriter.blob(bytes: ByteArray, limit: Int = MAX_REPLAY) {
    require(bytes.size in 0..limit)
    int(bytes.size)
    block(bytes, bytes.size)
}

private fun CheckpointReader.blob(limit: Int = MAX_REPLAY): ByteArray = boundedBytes(limit)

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

    val keySteps get() = anchors.map { it.step }
    val commandCount get() = frames.size
    fun commandSteps(kind: String) = frames.filter { it.kind == kind }.map { it.step }
    fun <T> readLaunch(read: CheckpointReader.() -> T): T? = if (launch.isEmpty()) null else launch.unpack(read)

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

    companion object {
        const val FORMAT = 2

        fun decode(bytes: ByteArray, expected: ReplayIdentity? = null): ReplayTape = checkedReplay {
            require(bytes.size in TRAILER..MAX_REPLAY)
            val end = bytes.size - TRAILER
            val trailer = DataInputStream(ByteArrayInputStream(bytes, end, TRAILER))
            require(CRC32().apply { update(bytes, 0, end) }.value.toInt() == trailer.readInt()) { "Replay CRC mismatch" }
            val digest = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, end) }
            require(digest.digest().contentEquals(bytes.copyOfRange(end + 4, bytes.size))) { "Replay checksum mismatch" }
            bytes.copyOf(end).unpack {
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
