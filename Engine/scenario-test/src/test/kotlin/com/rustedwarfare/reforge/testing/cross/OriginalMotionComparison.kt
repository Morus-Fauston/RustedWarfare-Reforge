package com.rustedwarfare.reforge.testing.cross

import com.rustedwarfare.reforge.testing.*
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.*
import kotlin.math.*

internal data class MotionPoint(val index: Int,val q: Double,val phase: Long,val input: Long,
    val x: Double,val y: Double,val heading: Double,val target: JsonElement,val raw: JsonObject) {
    fun difference(field: String, expected: JsonElement, actual: JsonElement) = obj("field" to s(field),
        "q" to n(q),"sampleIndex" to n(index),"expected" to expected,"actual" to actual,"raw" to raw)
}
internal data class MotionTrace(val role: String,val points: List<MotionPoint>,val document: JsonObject)
internal class MotionFailure(val code: Int,val category: String,message: String): RuntimeException(message)
