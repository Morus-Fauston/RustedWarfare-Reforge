package com.rustedwarfare.reforge.core.sim.checkpoint

import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.IdentityHashMap

private const val MAX_ENTRIES = 1_000_000
private const val MAX_STRING_BYTES = 1 shl 20

/** Integers are big-endian. Callers supply lists and maps in deterministic order. */
class CheckpointWriter internal constructor(
    private val out: DataOutputStream,
    private val buffer: SaveEnvelope.PayloadBuffer? = null,
) {
    internal fun block(bytes: ByteArray, length: Int) = out.write(bytes, 0, length)
    fun int(value: Int) = if (buffer == null) out.writeInt(value) else buffer.putInt(value)
    fun long(value: Long) = if (buffer == null) out.writeLong(value) else buffer.putLong(value)
    fun double(value: Double) = long(value.toRawBits())
    fun float(value: Float) = int(value.toRawBits())
    fun boolean(value: Boolean) = if (buffer == null) out.writeBoolean(value) else buffer.write(if (value) 1 else 0)
    fun string(value: String) {
        require(value.length <= MAX_STRING_BYTES)
        if (buffer?.tryAscii(value) == true) return
        val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size <= MAX_STRING_BYTES)
        int(bytes.size)
        out.write(bytes)
    }

    fun <T> list(values: Collection<T>, write: CheckpointWriter.(T) -> Unit) {
        require(values.size <= MAX_ENTRIES)
        int(values.size)
        for (item in values) write(item)
    }

    fun <K, V> map(values: Map<K, V>, write: CheckpointWriter.(K, V) -> Unit) =
        list(values.entries) { write(it.key, it.value) }

    fun <T : Any> references() = References<T>()

    /** A table is scoped to one object family. Non-negative ids are back references. */
    inner class References<T : Any> internal constructor() {
        private val ids = IdentityHashMap<T, Int>()
        fun write(value: T, encode: CheckpointWriter.(T) -> Unit) {
            val known = ids[value]
            if (known != null) return int(known)
            require(ids.size < MAX_ENTRIES)
            int(-1)
            encode(value)
            ids[value] = ids.size
        }
    }
}

class CheckpointReader internal constructor(private val input: DataInputStream) {
    internal fun block(bytes: ByteArray, length: Int) = input.readFully(bytes, 0, length)
    // Only for length-delimited replay sections backed by an in-memory input stream.
    internal fun boundedBytes(limit: Int): ByteArray {
        val size = int()
        require(size in 1..minOf(limit, input.available()) || size == 0) { "Invalid replay section length" }
        return ByteArray(size).also(input::readFully)
    }
    fun int() = input.readInt()
    internal fun <T : Enum<T>> ordinal(entries: List<T>): T {
        val index = int()
        require(index in entries.indices) { "Invalid enum ordinal: $index" }
        return entries[index]
    }
    fun long() = input.readLong()
    fun double() = Double.fromBits(long())
    fun float() = Float.fromBits(int())
    fun boolean() = input.readUnsignedByte().also { require(it <= 1) } == 1
    fun string(): String {
        val size = int().also { require(it in 0..MAX_STRING_BYTES) }
        return ByteArray(size).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
    }

    private fun count() = int().also { require(it in 0..MAX_ENTRIES) }

    fun <T> list(read: CheckpointReader.() -> T): List<T> {
        val values = ArrayList<T>()
        repeat(count()) { values.add(read()) }
        return values
    }

    fun <K, V> map(read: CheckpointReader.() -> Pair<K, V>): LinkedHashMap<K, V> {
        val values = LinkedHashMap<K, V>()
        repeat(count()) {
            val (key, value) = read()
            require(!values.containsKey(key))
            values[key] = value
        }
        return values
    }

    fun <T : Any> references() = References<T>()

    inner class References<T : Any> internal constructor() {
        private val values = ArrayList<T>()
        fun read(decode: CheckpointReader.() -> T): T {
            val id = int()
            if (id != -1) {
                require(id in values.indices) { "Invalid checkpoint reference: $id" }
                return values[id]
            }
            require(values.size < MAX_ENTRIES)
            return decode().also(values::add)
        }
    }
}
