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

internal fun CheckpointWriter.values(items: ShortArray) {
    gridCount(items.size)
    for (value in items) int(value.toInt())
}

internal fun CheckpointReader.readShortArray() = ShortArray(gridCount()) { int().toShort() }

internal fun CheckpointWriter.values(items: BooleanArray) {
    gridCount(items.size)
    for (value in items) boolean(value)
}

internal fun CheckpointReader.readBooleanArray() = BooleanArray(gridCount()) { boolean() }

internal fun CheckpointWriter.values(items: ByteArray) {
    gridCount(items.size)
    for (value in items) int(value.toInt())
}

internal fun CheckpointReader.readByteArray() = ByteArray(gridCount()) { int().toByte() }
