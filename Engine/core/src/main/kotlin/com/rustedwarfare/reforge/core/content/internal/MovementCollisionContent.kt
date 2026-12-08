package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.ContentErrorCode
import com.rustedwarfare.reforge.core.content.HardCoreShapeMode
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.reject
import java.nio.file.Path

internal object MovementCollisionContent {
    const val shapeField = "collisionShape"
    const val hardCoreScaleField = "hardCoreScale"
    const val strictExteriorWallField = "strictExteriorWall"
    const val hardCoreShapeField = "hardCoreShape"
    private const val radiusField = "collisionRadius"
    private const val lengthField = "collisionLength"
    private const val widthField = "collisionWidth"
    val dimensions = setOf(radiusField, lengthField, widthField)
    val fields = dimensions + shapeField
    val softContactNumericFields = setOf(hardCoreScaleField)
    val softContactBooleanFields = setOf(strictExteriorWallField)
    val softContactTextFields = setOf(hardCoreShapeField)
    val softContactFields = softContactNumericFields + softContactBooleanFields + softContactTextFields

    fun readHardCoreScale(path: Path, source: UnitSourceReader.EffectiveSections): Double? {
        val raw = source.values["movement"]?.get(hardCoreScaleField) ?: return null
        val parsed = raw.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 && it <= 1.0 }
            ?: reject(
                ContentErrorCode.MALFORMED_SYNTAX, path, "movement", hardCoreScaleField, raw,
                reason = "Expected hardCoreScale in (0.0, 1.0]",
            )
        return parsed
    }

    fun readStrictExteriorWall(path: Path, source: UnitSourceReader.EffectiveSections): Boolean {
        val raw = source.values["movement"]?.get(strictExteriorWallField) ?: return false
        return when (raw) {
            "true" -> true
            "false" -> false
            else -> reject(
                ContentErrorCode.MALFORMED_SYNTAX, path, "movement", strictExteriorWallField, raw,
                reason = "Expected boolean",
            )
        }
    }

    fun readHardCoreShape(path: Path, source: UnitSourceReader.EffectiveSections): HardCoreShapeMode? {
        val raw = source.values["movement"]?.get(hardCoreShapeField) ?: return null
        return when (raw) {
            "circle" -> HardCoreShapeMode.CIRCLE
            "capsule" -> HardCoreShapeMode.CAPSULE
            else -> reject(
                ContentErrorCode.MALFORMED_SYNTAX, path, "movement", hardCoreShapeField, raw,
                reason = "Expected circle or capsule",
            )
        }
    }

    fun read(path: Path, source: UnitSourceReader.EffectiveSections, defaultRadius: Double): MovementCollisionShape =
        readDeclared(path, source) ?: MovementCollisionShape.Circle(defaultRadius)

    fun readDeclared(path: Path, source: UnitSourceReader.EffectiveSections): MovementCollisionShape? {
        val section = "movement"
        val values = source.values[section].orEmpty()
        fun invalid(field: String, reason: String): Nothing =
            reject(ContentErrorCode.MALFORMED_SYNTAX, path, section, field, reason = reason)
        fun dimension(field: String): Double {
            val value = values[field] ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, path, section, field,
                reason = "Required movement collision dimension")
            return value.toDoubleOrNull()?.takeIf { it.isFinite() && it / 2.0 > 0.0 }
                ?: invalid(field, "Expected a positive finite dimension in map coordinates")
        }
        fun forbid(vararg names: String) {
            names.firstOrNull { it in values }?.let { invalid(it, "Dimension does not apply to the movement collision shape") }
        }
        return when (values[shapeField]) {
            null -> {
                forbid(radiusField, lengthField, widthField)
                null
            }
            "circle" -> {
                forbid(lengthField, widthField)
                MovementCollisionShape.Circle(dimension(radiusField))
            }
            "capsule", "rectangle" -> {
                forbid(radiusField)
                MovementCollisionShape.Capsule(dimension(lengthField), dimension(widthField))
            }
            else -> invalid(shapeField, "Expected circle, capsule, or rectangle")
        }
    }
}
