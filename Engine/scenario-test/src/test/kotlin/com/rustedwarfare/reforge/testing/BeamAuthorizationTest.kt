package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*
import kotlin.test.*

class BeamAuthorizationTest {
    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))
    private val pairs = listOf("escort", "patrol")
    private val scenario = obj(
        "content" to obj("unitVariants" to array(pairs.flatMap { normal ->
            listOf(normal, "${normal}_boosted").map { obj("loader" to s("aa-beam-gunship"), "id" to s(it)) }
        })),
        "afterburnPairs" to array(pairs.map { obj("normalForm" to s(it), "boostedForm" to s("${it}_boosted")) }),
    )
    private val line = obj("end" to obj("x" to n(300), "y" to n(150)), "endHeight" to n(35), "textureOffset" to n(2))
    private val beam = line.with("resourceUnitType", s("escort"))
    private val active = obj("appearance" to s("AA_BEAM"), "beam" to beam.with("visibleSourceUnitId", s("aa")))
    private val event = obj("kind" to s("rearmed"), "appearance" to s("AA_BEAM"), "sourceUnitId" to s("aa"),
        "sourceWeaponName" to s("1"), "beam" to beam)

    private fun verify(shot: JsonObject, type: String?) {
        val sample = obj("projectiles" to array(listOf(shot).filter { "kind" !in it }),
            "projectileEvents" to array(listOf(shot).filter { "kind" in it }))
        val units = listOfNotNull(type?.let { obj("unitId" to s("aa"), "typeId" to s(it)) })
        TraceSampleValidators.validateAaBeamProjectiles(sample, scenario, units, player = true)
    }

    @Test fun resourceIsBoundToTheVisibleSourcesNormalForm() {
        for (shot in listOf(active, event)) {
            verify(shot, "escort")
            verify(shot, "escort_boosted")
            assertFailsWith<Incomplete> { verify(shot, null) }
            assertFailsWith<Incomplete> { verify(shot, "builder") }
            for (wrong in listOf(s("patrol"), s("escort_boosted"), JsonNull, array(emptyList()))) {
                assertFailsWith<Incomplete> {
                    verify(shot.with("beam", shot.objectAt("beam").with("resourceUnitType", wrong)), "escort_boosted")
                }
            }
        }
        verify(active.with("beam", line), null)
        assertFailsWith<Incomplete> { verify(active.with("beam", beam), null) }
        assertFailsWith<Incomplete> { verify(active.with("sourceUnitId", s("aa")), "escort") }
        assertFailsWith<Incomplete> { verify(event.with("beam", active.objectAt("beam")), "escort") }
    }

    @Test fun eventNeedsAuthorizedGeometryAndMount() {
        verify(event, "escort_boosted")
        for (bad in listOf(JsonObject(event - "beam"), event.with("beam", beam.with("textureOffset", n(-1))),
            event.with("beam", beam.with("targetUnitId", s("hidden"))), event.with("lightning", line),
            event.with("sourceWeaponName", s("2")))) {
            assertFailsWith<Incomplete>("Unexpectedly admitted $bad") { verify(bad, "escort_boosted") }
        }
    }
}
