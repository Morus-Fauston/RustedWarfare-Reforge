package com.rustedwarfare.reforge.client.assets

import org.hjson.JsonValue

internal class ThirdPartyLicenseCatalog private constructor(
    val entries: List<Entry>,
    private val texts: Map<String, String>,
) {
    data class Entry(
        val name: String, val version: String, val coordinate: String?,
        val spdx: String, val copyright: String, val summary: String,
    )

    fun text(entry: Entry) = texts.getValue(entry.spdx)
    val selfLicense: String get() = texts.getValue("Apache-2.0")

    fun checkRuntime(actual: Set<String>) {
        val registered = entries.mapNotNull { it.coordinate }.toSet()
        require(registered == actual && actual.isNotEmpty()) {
            "Missing runtime notices ${actual - registered}, stale notices ${registered - actual}"
        }
    }

    companion object {
        private val bundled by lazy {
            val stream = requireNotNull(ThirdPartyLicenseCatalog::class.java.getResourceAsStream("/licenses/THIRD_PARTY_LICENSES.json"))
            val root = stream.bufferedReader(Charsets.UTF_8).use { JsonValue.readJSON(it.readText()).asObject() }
            val texts = root.get("texts").asObject().associate { it.name to it.value.asString() }
            val seen = hashSetOf<String>()
            val entries = root.get("entries").asArray().map { value ->
                val fields = value.asObject()
                fun label(name: String) = fields.get(name).asString().also { require(it.isNotBlank()) }
                val coordinate = fields.get("coordinate")?.asString()
                val version = label("version")
                if (coordinate != null) require(seen.add(coordinate) && coordinate.substringAfterLast(':') == version)
                val spdx = label("spdx")
                require(!texts[spdx].isNullOrBlank())
                Entry(label("name"), version, coordinate, spdx, label("copyright"), label("summary"))
            }
            ThirdPartyLicenseCatalog(entries, texts)
        }

        fun load(): ThirdPartyLicenseCatalog = bundled
    }
}
