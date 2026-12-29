package com.rustedwarfare.reforge.core.content

import java.nio.file.Path
import java.util.Collections

class ContentProvenance internal constructor(val packageId: String, val entryPath: Path, replacedPackageIds: List<String>) {
    val replacedPackageIds: List<String> = Collections.unmodifiableList(ArrayList(replacedPackageIds))
}

/** A unique final gameplay table; presentation ordering cannot select a winner. */
class LoadedContentSet internal constructor(
    packages: List<LoadedContentPack>,
    units: Map<String, UnitDefinition>,
    provenance: Map<String, ContentProvenance>,
    sources: List<ContentSourceIdentity>,
    unitAliases: Map<String, String> = emptyMap(),
) {
    val packages: List<LoadedContentPack> = Collections.unmodifiableList(ArrayList(packages))
    val units: Map<String, UnitDefinition> =
        if (units is ContentSetValidator.SealedUnitDefinitionMap) units else Collections.unmodifiableMap(LinkedHashMap(units))
    val provenance: Map<String, ContentProvenance> = Collections.unmodifiableMap(LinkedHashMap(provenance))
    val sources: List<ContentSourceIdentity> = Collections.unmodifiableList(ArrayList(sources))
    val unitAliases: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(unitAliases))
    val openingPack: LoadedContentPack? = this.packages.singleOrNull { it.opening != null }

    /** Effective order plus the closure of checked bytes, independent of absolute install location. */
    val fingerprint: String by lazy {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            digest.update(value.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
        }
        for (pack in this.packages) {
            add(pack.id)
            for (source in pack.sources.sortedBy { pack.root.relativize(it.path).joinToString("/") }) {
                add(pack.root.relativize(source.path).joinToString("/"))
                add(source.sha256)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun resolveUnitId(rawId: String): String? {
        val target = unitAliases[rawId] ?: unitAliases[rawId.lowercase()]
        if (target != null && provenance[rawId]?.packageId == CoreModCatalog.CORE_PACK_ID &&
            provenance[target]?.replacedPackageIds?.contains(CoreModCatalog.CORE_PACK_ID) == true) return target
        return CoreModCatalog.resolveUnitId(rawId, units, unitAliases)
    }

    fun resolveUnit(rawId: String): UnitDefinition? =
        resolveUnitId(rawId)?.let { units[it] }

    fun verifyStable(): ContentResult<Unit> {
        for (pack in packages) when (val result = pack.verifyStable()) {
            is ContentResult.Failure -> return result
            is ContentResult.Success -> Unit
        }
        return ContentResult.Success(Unit)
    }
}
