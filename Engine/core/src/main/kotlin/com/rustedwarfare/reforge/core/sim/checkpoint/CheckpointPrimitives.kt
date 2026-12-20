package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

// Map-sized arrays can exceed the generic object-list bound. Keep an independent limit
// and stream primitives directly, without allocating a boxed collection per field.
private fun CheckpointReader.gridCount(): Int = int().also { require(it in 0..4_194_304) }
private fun CheckpointWriter.gridCount(size: Int) {
    require(size in 0..4_194_304)
    int(size)
}

internal fun CheckpointWriter.values(items: IntArray) {
    gridCount(items.size)
    for (value in items) int(value)
}

internal fun CheckpointReader.readIntArray() = IntArray(gridCount()) { int() }

internal fun CheckpointWriter.values(items: FloatArray) {
    gridCount(items.size)
    for (value in items) float(value)
}

internal fun CheckpointReader.readFloatArray() = FloatArray(gridCount()) { float() }

internal fun CheckpointWriter.values(items: LongArray) {
    gridCount(items.size)
    for (value in items) long(value)
}

internal fun CheckpointReader.readLongArray() = LongArray(gridCount()) { long() }

internal fun CheckpointWriter.values(items: DoubleArray) {
    gridCount(items.size)
    for (value in items) double(value)
}

internal fun CheckpointReader.readDoubleArray() = DoubleArray(gridCount()) { double() }

private inline fun ShortArray.blocks(transfer: (ByteArray, java.nio.ShortBuffer, Int, Int) -> Unit) {
    if (isEmpty()) return
    val bytes = ByteArray(minOf(size, 4096) * 2)
    val words = java.nio.ByteBuffer.wrap(bytes).asShortBuffer()
    var offset = 0
    while (offset < size) {
        val count = minOf(words.capacity(), size - offset)
        (words as java.nio.Buffer).clear()
        transfer(bytes, words, offset, count)
        offset += count
    }
}

internal fun CheckpointWriter.values(items: ShortArray) {
    gridCount(items.size)
    items.blocks { bytes, words, offset, count ->
        words.put(items, offset, count)
        block(bytes, count * 2)
    }
}

internal fun CheckpointReader.readShortArray() = ShortArray(gridCount()).also { items ->
    items.blocks { bytes, words, offset, count ->
        block(bytes, count * 2)
        words.get(items, offset, count)
    }
}

internal fun CheckpointWriter.values(items: BooleanArray) {
    gridCount(items.size)
    for (value in items) boolean(value)
}

internal fun CheckpointReader.readBooleanArray() = BooleanArray(gridCount()) { boolean() }

internal fun CheckpointWriter.values(items: ByteArray) {
    require(items.size <= 1_000_000)
    gridCount(items.size)
    block(items, items.size)
}

internal fun CheckpointReader.readByteArray() = ByteArray(gridCount().also { require(it <= 1_000_000) }).also { block(it, it.size) }
