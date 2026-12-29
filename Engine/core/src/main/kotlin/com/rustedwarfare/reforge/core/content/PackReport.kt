package com.rustedwarfare.reforge.core.content

import java.util.Collections

enum class PackCompatibility { PERFECT, PLAYABLE_DEGRADED, BLOCKED_ERROR }

enum class PackSeverity { ERROR, WARNING, UNSUPPORTED, SKIPPED_DOWNSTREAM }

data class PackIssue(
    val severity: PackSeverity,
    val code: ContentErrorCode?,
    val packId: String,
    val file: String,
    val section: String?,
    val field: String?,
    val line: Int?,
    val reference: String?,
    val otherPackId: String?,
    val winningSourcePackId: String?,
    val reason: String,
    val suggestion: String,
)

/** Only a fully sealed and byte-verified result can expose content or winners. */
class PackReport internal constructor(
    selected: List<String>,
    val content: LoadedContentSet?,
    diagnostics: Collection<PackIssue>,
    titles: Map<String, String> = emptyMap(),
) {
    val names: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(titles))
    val compatibility = when {
        content == null -> PackCompatibility.BLOCKED_ERROR
        content.packages.any { it.degradation.isNotEmpty() } || diagnostics.any { it.severity == PackSeverity.WARNING &&
            content.packages.any { pack -> pack.id == it.packId && pack.modInfo != null } } -> PackCompatibility.PLAYABLE_DEGRADED
        else -> PackCompatibility.PERFECT
    }
    val selectedOrder: List<String> = Collections.unmodifiableList(ArrayList(selected))
    val effectiveOrder: List<String> = Collections.unmodifiableList(content?.packages.orEmpty().map { it.id })
    val winningSourcePackId: Map<String, String> =
        Collections.unmodifiableMap(content?.provenance.orEmpty().mapValues { it.value.packageId })
    val issues: List<PackIssue> = Collections.unmodifiableList(ArrayList(diagnostics))
}
