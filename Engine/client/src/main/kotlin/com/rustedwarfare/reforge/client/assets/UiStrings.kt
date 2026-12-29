package com.rustedwarfare.reforge.client.assets
import java.util.Locale
import com.rustedwarfare.reforge.client.*

enum class UiLanguage(val code: String) {
    ZH("zh"),
    EN("en"),
    ;

    companion object {
        /** First-launch default is Simplified Chinese regardless of OS locale (UI Supplement §8.1). */
        val DEFAULT: UiLanguage = ZH

        fun fromCodeOrNull(raw: String?): UiLanguage? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "zh", "zh-cn", "zh_cn", "zh-hans" -> ZH
            "en", "en-us", "en_us" -> EN
            else -> null
        }

        fun fromLocale(locale: Locale = Locale.getDefault()): UiLanguage =
            if (locale.language.equals("zh", ignoreCase = true)) ZH else EN
    }
}

/**
 * Unified bilingual (zh / en) UI string table for fixed out-game screens and in-game HUD chrome
 * (HUD Spec §11 & Phase VIII UI Supplement §8).
 *
 * Rules:
 * - Default language is Simplified Chinese (`UiLanguage.ZH`), never OS locale.
 * - `tableZh` and `tableEn` maintain 100% key parity (verified by headless unit test).
 * - Missing keys in production return generic localized fallback copy instead of raw key names.
 * - Raw rejection / unsupported codes are exposed ONLY in development mode or when F3 debug overlay is active.
 */
internal object UiStrings {
    private data class Selection(val base: UiLanguage, val pack: ExternalLanguagePack?)
    @Volatile private var selection = Selection(UiLanguage.DEFAULT, null)
    var currentLanguage: UiLanguage
        get() = selection.base
        set(value) { selection = Selection(value, null) }
    val activePack: ExternalLanguagePack? get() = selection.pack

    fun activate(pack: ExternalLanguagePack) {
        selection = Selection(pack.base, pack)
    }

    private val tableZh: Map<String, String> get() = uiStringTableZh
    private val tableEn: Map<String, String> get() = uiStringTableEn

    fun getOrNull(key: String, language: UiLanguage = currentLanguage): String? {
        val table = if (language == UiLanguage.ZH) tableZh else tableEn
        return activePack?.takeIf { it.base == language }?.translations?.get(key) ?: table[key]
    }

    /**
     * Translates a fixed UI key in [language].
     * Missing keys return localized generic fallback copy rather than exposing raw key identifiers (UI Supplement §8.3).
     */
    fun get(key: String, language: UiLanguage = currentLanguage): String {
        val table = if (language == UiLanguage.ZH) tableZh else tableEn
        return getOrNull(key, language) ?: table.getValue("fallback.unknown")
    }

    /** Formats a fixed UI template with placeholder replacements (e.g. `"N" to 3`, `"NAME" to contentName`). */
    fun format(key: String, vararg args: Pair<String, Any?>, language: UiLanguage = currentLanguage): String {
        var result = get(key, language)
        for ((name, value) in args) {
            result = result.replace("{$name}", value?.toString() ?: "")
        }
        return result
    }

    /**
     * Maps core command rejection / denial reason codes to localized user-facing copy (UI Supplement §8.3).
     * Raw unmapped codes are shown ONLY when [showRawCode] is true (`development` mode or F3 debug layer active);
     * in standard release play, unmapped codes fall back to localized generic copy (`未知原因` / `Unknown reason`).
     */
    fun rejectionReason(
        code: String,
        language: UiLanguage = currentLanguage,
        showRawCode: Boolean = false,
    ): String {
        val norm = code.trim().replace('-', '_').uppercase(Locale.ROOT)
        val key = when (norm) {
            "INSUFFICIENT_FUNDS", "NOT_ENOUGH_CREDITS", "NO_FUNDS" -> "noFunds"
            "BLOCKED", "TARGET_BLOCKED", "UNREACHABLE", "PATH_BLOCKED",
            "ACTION_TARGET_IMPASSABLE", "TARGET_IMPASSABLE", "CANNOT_PLACE" -> "blocked"
            "STOCK_FULL", "AMMO_FULL", "QUEUE_FULL", "AMMO_QUEUE_LIMIT" -> "stockFull"
            "BRANCH_TAKEN", "UPGRADE_BRANCH_LOCKED" -> "branchFull"
            "ENERGY_LOCKED", "RECHARGING", "UNIT_ACTION_LOCKED" -> "charging"
            "GUARD_UNSUPPORTED" -> "unsupported.guard"
            "SETTINGS_UNSUPPORTED" -> "unsupported.settings"
            else -> null
        }
        if (key != null) {
            val localized = get(key, language)
            return if (showRawCode) "$localized [$code]" else localized
        }
        return if (showRawCode) code else get("fallback.unknownReason", language)
    }

    /**
     * Returns all fixed characters present in both translation tables plus digits & UI/HUD symbols
     * for pre-warming FreeType glyph atlases during loading (HUD Spec §2.6 & UI Supplement §8.3).
     */
    fun preloadCharacters(extraContentStrings: Iterable<String> = emptyList()): String {
        val chars = LinkedHashSet<Char>(1024)
        for (c in 32..126) chars.add(c.toChar())
        for (c in "≡×✓−·▲▼◀▶←©◆●○—…“”‘’：，。！？（）【】《》＋－＄％°、；") chars.add(c)
        for (v in tableZh.values) for (c in v) if (!c.isISOControl()) chars.add(c)
        for (v in tableEn.values) for (c in v) if (!c.isISOControl()) chars.add(c)
        activePack?.let { pack ->
            chars.addAll(pack.name.toList())
            for (text in pack.translations.values) for (c in text) if (!c.isISOControl()) chars.add(c)
        }
        for (extra in extraContentStrings) for (c in extra) if (!c.isISOControl()) chars.add(c)
        return String(chars.toCharArray())
    }

    /** Exposes all registered keys for parity and glyph-coverage verification in tests. */
    internal fun keysZh(): Set<String> = tableZh.keys
    internal fun keysEn(): Set<String> = tableEn.keys
    internal fun valuesZh(): Collection<String> = tableZh.values
    internal fun valuesEn(): Collection<String> = tableEn.values
}
