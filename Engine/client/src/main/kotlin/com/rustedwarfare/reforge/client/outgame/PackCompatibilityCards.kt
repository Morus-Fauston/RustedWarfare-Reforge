package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.graphics.Color
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.core.content.*

internal enum class CompatibilityBadge(val key: String, val ink: Color) {
    PERFECT("mod.perfect", Color.valueOf("52DFAB")),
    DEGRADED("mod.degraded", Color.valueOf("FFBD54")),
    BLOCKED("mod.blocked", Color.valueOf("FF786D")),
    UNCHECKED("mod.unchecked", Color.valueOf("98A9BD")),
}

internal data class CompatibilityCard(val badge: CompatibilityBadge, val issues: List<PackIssue>) {
    fun details(title: String): String = buildString {
        append(UiStrings.get(badge.key)).append("    ").append(title)
        for (issue in issues) {
            append('\n').append(issue.file).append(":[").append(issue.section ?: "-")
                .append("]:").append(issue.field ?: "-")
            issue.line?.let { append("   #").append(it) }
            append("    ").append(issue.packId)
            append('\n').append(when (issue.reason) {
                "Optional display metadata" -> UiStrings.get("mod.cosmetic")
                "Editor comment", "Empty editor comment" -> UiStrings.get("mod.comment")
                else -> PackReloadController.safePackDetail(issue.reason)
            })
        }
    }
}

/** Diagnostics travel with the projected rows, including rejected candidates outside the active stack. */
internal class ContentCards(
    rows: List<DualColumnPackEntry>,
    val diagnostics: Map<String, CompatibilityCard>,
) : List<DualColumnPackEntry> by rows

internal fun contentCards(
    rows: MutableList<DualColumnPackEntry>,
    checked: Map<String, LoadedContentPack>,
    report: PackReport?,
): ContentCards {
    val cards = mutableMapOf<String, CompatibilityCard>()
    val blocked = report?.issues.orEmpty().filter { it.severity == PackSeverity.ERROR || it.severity == PackSeverity.UNSUPPORTED }
        .groupBy { it.packId }
    for ((id, errors) in blocked) {
        cards[id] = CompatibilityCard(CompatibilityBadge.BLOCKED, errors)
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0) {
            rows += DualColumnPackEntry(id, report?.names?.get(id) ?: id, errors.first().file, enabled = false, canEnable = false,
                badgeStyle = PackIconBadgeStyle.CUSTOM_CONTENT)
        } else if (!rows[index].enabled) rows[index] = rows[index].copy(canEnable = false)
    }
    for (row in rows) {
        if (row.id in cards) continue
        val pack = checked[row.id]
        val issues = pack?.degradation.orEmpty()
        val status = when {
            issues.isNotEmpty() -> CompatibilityBadge.DEGRADED
            pack != null || row.lockedBottom -> CompatibilityBadge.PERFECT
            else -> CompatibilityBadge.UNCHECKED
        }
        cards[row.id] = CompatibilityCard(status, issues)
    }
    return ContentCards(rows, cards)
}
