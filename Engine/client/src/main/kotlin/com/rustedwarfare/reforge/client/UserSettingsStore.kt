package com.rustedwarfare.reforge.client
import com.rustedwarfare.reforge.core.content.CoreModCatalog

import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.Stringify
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.UUID
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.KeyBindings

/**
 * Built-in UI style themes shipped in Phase VIII pt1 (UI-P004-001, ADR-014 & UI Supplement §0, §2, §7).
 *
 * Consolidated as the `theme` option choices on `reforge:base` (`暗黑工业 / 极昼纯白 / 骨白构成主义`).
 * Note: The NASA-Punk (`nasa`) concept theme is intentionally excluded per maintainer directive.
 */
enum class BuiltInUiThemeId(
    val code: String,
    val themeId: String,
    val classpathResource: String,
) {
    DARK("dark", "reforge:constructivist-default", "ui/theme.json"),
    WHITE("white", "reforge:polar-white", "ui/themes/white.json"),
    BONE("bone", "reforge:constructivist-bone", "ui/themes/bone.json"),
    ;

    companion object {
        fun fromCodeOrDefault(raw: String?, default: BuiltInUiThemeId = DARK): BuiltInUiThemeId {
            val normalized = raw?.trim()?.lowercase() ?: return default
            return entries.firstOrNull {
                it.code == normalized || it.themeId.lowercase() == normalized
            } ?: default
        }
    }
}

/**
 * Runtime input control preference (`ENG-P024-009` / `ADR-020`):
 * - [AUTO]: desktop always uses keyboard/mouse; Android uses touch unless an external mouse/keyboard is attached.
 * - [FORCE_TOUCH]: always show touch controls regardless of attached devices.
 * - [FORCE_DESKTOP]: hide all mobile touch UI and restore full desktop keyboard/mouse layout.
 */
enum class InputControlMode(val code: String, val labelKey: String) {
    AUTO("auto", "settings.inputControlMode.auto"),
    FORCE_TOUCH("touch", "settings.inputControlMode.touch"),
    FORCE_DESKTOP("desktop", "settings.inputControlMode.desktop"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    fun resolveTouchControls(isAndroidPlatform: Boolean, hasExternalPointerOrKeyboard: Boolean): Boolean = when (this) {
        FORCE_TOUCH -> true
        FORCE_DESKTOP -> false
        AUTO -> isAndroidPlatform && !hasExternalPointerOrKeyboard
    }

    companion object {
        fun fromCodeOrDefault(raw: String?, default: InputControlMode = AUTO): InputControlMode {
            val norm = raw?.trim()?.lowercase() ?: return default
            return entries.firstOrNull { it.code == norm } ?: default
        }
    }
}

/** Battlefield health-bar visibility preference (`ENG-P024-009`). */
internal enum class HealthBarDisplayMode(val code: String, val labelKey: String) {
    ON_DEMAND("on_demand", "settings.healthBarMode.onDemand"),
    ALWAYS("always", "settings.healthBarMode.always"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    companion object {
        fun fromCodeOrDefault(raw: String?, default: HealthBarDisplayMode = ON_DEMAND): HealthBarDisplayMode {
            val norm = raw?.trim()?.lowercase() ?: return default
            return entries.firstOrNull { it.code == norm } ?: default
        }
    }
}

/**
 * Orthogonal touch gesture preset active only when `effectiveTouchControls == true` (`ADR-023` / `UI-P006-001`):
 * - [MODERN]: pinch-to-zoom + dual-finger pan, single-finger pan (customizable), long-press/button box-select,
 *   zoom slider off by default.
 * - [CLASSIC]: original Rusted Warfare Android habits — single-finger pan, dual-finger diagonal box-select,
 *   left-edge classic vertical zoom slider on by default, dual-finger line placement.
 */
internal enum class TouchControlPreset(val code: String, val labelKey: String) {
    MODERN("modern", "settings.touchPreset.modern"),
    CLASSIC("classic", "settings.touchPreset.classic"),
    ;

    fun defaultZoomSliderEnabled(): Boolean = this == CLASSIC

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    companion object {
        fun fromCodeOrDefault(raw: String?, default: TouchControlPreset = MODERN): TouchControlPreset {
            val norm = raw?.trim()?.lowercase() ?: return default
            return entries.firstOrNull { it.code == norm } ?: default
        }
    }
}

/** Single-finger idle battlefield drag behavior under touch controls (`ADR-023` §4.3). */
internal enum class TouchSingleDragMode(val code: String, val labelKey: String) {
    PAN("pan", "settings.touchDragMode.pan"),
    BOX_SELECT("box_select", "settings.touchDragMode.boxSelect"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    companion object {
        fun fromCodeOrDefault(raw: String?, default: TouchSingleDragMode = PAN): TouchSingleDragMode {
            val norm = raw?.trim()?.lowercase() ?: return default
            return entries.firstOrNull { it.code == norm } ?: default
        }
    }
}

/**
 * In-match HUD information density (`ADR-023` §6 / Touch Spec §13.2):
 * - [STANDARD]: desktop default preserving full spacing, labels, and standalone stat rows.
 * - [COMPACT]: mobile default trading chrome padding for denser unit cards, single-row queue, and shorter action keys.
 */
internal enum class HudLayoutDensity(val code: String, val labelKey: String) {
    STANDARD("standard", "settings.hudDensity.standard"),
    COMPACT("compact", "settings.hudDensity.compact"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    companion object {
        fun fromCodeOrNull(raw: String?): HudLayoutDensity? {
            val norm = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.code == norm }
        }
    }
}

/**
 * In-match minimap dock position relative to the right command sidebar (`ADR-023` §6 / Touch Spec §13.2):
 * - [SIDEBAR_TOP]: desktop default stacked above credits & command rail.
 * - [SIDEBAR_LEFT]: mobile default docked immediately left of the sidebar top edge so the full right rail is dedicated to commands.
 */
internal enum class MinimapDockPosition(val code: String, val labelKey: String) {
    SIDEBAR_TOP("sidebar_top", "settings.minimapDock.sidebarTop"),
    SIDEBAR_LEFT("sidebar_left", "settings.minimapDock.sidebarLeft"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    companion object {
        fun fromCodeOrNull(raw: String?): MinimapDockPosition? {
            val norm = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.code == norm }
        }
    }
}

/** Battlefield war-fog visual rendering mode (`DYNAMIC_MIST` default on PC & Android; `SMOOTH` fallback). */
internal enum class FogEffectMode(val code: String, val labelKey: String) {
    DYNAMIC_MIST("dynamic_mist", "settings.fogEffect.dynamicMist"),
    SMOOTH("smooth", "settings.fogEffect.smooth"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    companion object {
        fun fromCodeOrDefault(raw: String?, default: FogEffectMode = DYNAMIC_MIST): FogEffectMode {
            val norm = raw?.trim()?.lowercase() ?: return default
            return entries.firstOrNull { it.code == norm } ?: default
        }
    }
}

/** Minimap unit/building color presentation mode (`FACTION` default; `FRIEND_FOE` 3-color tactical toggle). */
internal enum class MinimapColorMode(val code: String, val labelKey: String) {
    FACTION("faction", "minimap.colorMode.faction"),
    FRIEND_FOE("friend_foe", "minimap.colorMode.friendFoe"),
    ;

    fun toggled(): MinimapColorMode = when (this) {
        FACTION -> FRIEND_FOE
        FRIEND_FOE -> FACTION
    }

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)

    companion object {
        fun fromCodeOrDefault(raw: String?, default: MinimapColorMode = FACTION): MinimapColorMode {
            val norm = raw?.trim()?.lowercase() ?: return default
            return entries.firstOrNull { it.code == norm } ?: default
        }
    }
}

/**
 * Immutable cross-platform user preferences persisted to platform-private `settings.json`
 * (Phase VIII Spec §7.2, ADR-014 & UI Supplement §7–§8).
 */
data class UserSettings internal constructor(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    /** First-launch default is Simplified Chinese, never system locale (UI Supplement §8.1). */
    val language: UiLanguage = UiLanguage.ZH,
    val externalLanguageCode: String? = null,
    val masterVolume: Float = 1.0f,
    val sfxVolume: Float = 1.0f,
    val bgmVolume: Float = DEFAULT_BGM_VOLUME,
    val muted: Boolean = false,
    /** Manual UI scale multiplier layered on top of [UiScale] nonlinear baseline (`0.75..1.50`). */
    val uiScaleMultiplier: Float = 1.0f,
    /** New-install default is `false` per ADR-023 §4.3; legacy configs explicitly specifying `true` are preserved on load. */
    val touchCameraJoystick: Boolean = false,
    val inputControlMode: InputControlMode = InputControlMode.AUTO,
    internal val touchControlPreset: TouchControlPreset = TouchControlPreset.MODERN,
    val touchPresetChosen: Boolean = false,
    internal val touchSingleFingerDragMode: TouchSingleDragMode = TouchSingleDragMode.PAN,
    val touchZoomSliderEnabled: Boolean = touchControlPreset.defaultZoomSliderEnabled(),
    internal val healthBarDisplayMode: HealthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
    internal val fogEffectMode: FogEffectMode = FogEffectMode.DYNAMIC_MIST,
    internal val minimapColorMode: MinimapColorMode = MinimapColorMode.FACTION,
    val showIdleBuilderBadge: Boolean = false,
    /** High-contrast 10-seat colorblind-safe faction palette. */
    val colorblindPalette: Boolean = false,
    /** Explicit HUD density override; `null` resolves to `COMPACT` on `PHONE` and `STANDARD` on `TABLET`/`DESKTOP` (`ADR-023` §6). */
    internal val hudLayoutDensity: HudLayoutDensity? = null,
    /** Explicit minimap dock override; `null` resolves to `SIDEBAR_TOP` on all platforms (`PHONE`/`TABLET`/`DESKTOP`) (`ADR-023` §6). */
    internal val minimapDockPosition: MinimapDockPosition? = null,
    val displaySafeAreaAvoidance: Boolean = true,
    val displayMode: DisplayMode = DisplayMode.WINDOWED,
    val lastFullscreenMode: DisplayMode = DisplayMode.BORDERLESS,
    val frameRateLimit: FrameRateLimit = FrameRateLimit.FPS_60,
    val cameraPanSensitivity: Float = 1.0f,
    val cameraZoomSensitivity: Float = 1.0f,
    val windowEdgeScroll: Boolean = true,
    val themeId: BuiltInUiThemeId = BuiltInUiThemeId.DARK,
    /** High-to-low resource pack IDs; `reforge:base` is always pinned at the bottom. */
    val enabledResourcePacks: List<String> = listOf(BASE_RESOURCE_PACK_ID),
    /** Known external resource pack manifest paths keyed by pack ID. */
    val knownResourcePackPaths: Map<String, String> = emptyMap(),
    /**
     * Per-pack declarative presentation variant option values (`packId -> (optionId -> choiceValue)`).
     * Retained even when a pack is moved to `未启用` so re-enabling restores user choices (Q7).
     */
    val resourcePackOptions: Map<String, Map<String, String>> = emptyMap(),
    /** High-to-low content pack IDs; base content pack is pinned at the bottom when configured. */
    val enabledContentPacks: List<String> = listOf(DEFAULT_BASE_CONTENT_PACK_ID),
    /** Known external content pack directory/manifest paths keyed by pack ID. */
    val knownContentPackPaths: Map<String, String> = emptyMap(),
    /** Persisted dual-scope (`IN_MATCH` & `REPLAY`) keyboard bindings. */
    internal val keyBindings: KeyBindings = KeyBindings.DEFAULT,
) {
    enum class DisplayMode { WINDOWED, BORDERLESS, EXCLUSIVE }

    internal fun withDisplayMode(mode: DisplayMode) = copy(
        displayMode = mode,
        lastFullscreenMode = if (mode == DisplayMode.WINDOWED) lastFullscreenMode else mode,
    )

    internal fun toggleDisplay() = withDisplayMode(
        if (displayMode == DisplayMode.WINDOWED) lastFullscreenMode else DisplayMode.WINDOWED,
    )

    enum class FrameRateLimit(val fps: Int) {
        FPS_30(30), FPS_60(60), FPS_120(120), NATIVE(0)
    }

    fun optionsForPack(packId: String): Map<String, String> {
        val stored = resourcePackOptions[packId].orEmpty()
        return if (packId == BASE_RESOURCE_PACK_ID) {
            LinkedHashMap(stored).apply { put(BASE_THEME_OPTION_ID, themeId.code) }
        } else {
            stored
        }
    }

    fun allEffectivePackOptions(): Map<String, Map<String, String>> {
        val out = LinkedHashMap<String, Map<String, String>>()
        for ((k, v) in resourcePackOptions) {
            if (v.isNotEmpty()) out[k] = v
        }
        val baseMap = LinkedHashMap(out[BASE_RESOURCE_PACK_ID].orEmpty())
        baseMap[BASE_THEME_OPTION_ID] = themeId.code
        out[BASE_RESOURCE_PACK_ID] = java.util.Collections.unmodifiableMap(baseMap)
        return java.util.Collections.unmodifiableMap(out)
    }

    fun withPackOption(packId: String, optionId: String, value: String): UserSettings {
        val cleanPack = packId.trim()
        val cleanOpt = optionId.trim()
        val cleanVal = value.trim()
        if (cleanPack.isEmpty() || cleanOpt.isEmpty() || cleanVal.isEmpty()) return this
        val nextOuter = LinkedHashMap(resourcePackOptions)
        val nextInner = LinkedHashMap(nextOuter[cleanPack].orEmpty())
        nextInner[cleanOpt] = cleanVal
        nextOuter[cleanPack] = nextInner
        val nextTheme = if (cleanPack == BASE_RESOURCE_PACK_ID && cleanOpt == BASE_THEME_OPTION_ID) {
            BuiltInUiThemeId.fromCodeOrDefault(cleanVal, themeId)
        } else {
            themeId
        }
        return copy(themeId = nextTheme, resourcePackOptions = nextOuter).normalized()
    }

    fun resetPackOptions(packId: String): UserSettings {
        val cleanPack = packId.trim()
        val nextOuter = LinkedHashMap(resourcePackOptions).apply { remove(cleanPack) }
        val nextTheme = if (cleanPack == BASE_RESOURCE_PACK_ID) BuiltInUiThemeId.DARK else themeId
        return copy(themeId = nextTheme, resourcePackOptions = nextOuter).normalized()
    }

    internal fun effectiveHudLayoutDensity(formFactor: DeviceFormFactor): HudLayoutDensity =
        hudLayoutDensity ?: HudLayoutDensity.STANDARD

    internal fun effectiveHudLayoutDensity(touchControls: Boolean): HudLayoutDensity =
        effectiveHudLayoutDensity(if (touchControls) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP)

    internal fun effectiveMinimapDockPosition(formFactor: DeviceFormFactor): MinimapDockPosition =
        minimapDockPosition ?: MinimapDockPosition.SIDEBAR_TOP

    internal fun effectiveMinimapDockPosition(touchControls: Boolean): MinimapDockPosition =
        effectiveMinimapDockPosition(if (touchControls) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP)

    /** Applies a [TouchControlPreset] together with its linked default gesture parameters (`ADR-023` §4.2–§4.4). */
    internal fun withTouchPreset(preset: TouchControlPreset, markChosen: Boolean = true): UserSettings = copy(
        touchControlPreset = preset,
        touchPresetChosen = touchPresetChosen || markChosen,
        touchSingleFingerDragMode = TouchSingleDragMode.PAN,
        touchZoomSliderEnabled = preset.defaultZoomSliderEnabled(),
    ).normalized()

    fun normalized(): UserSettings {
        val cleanRes = normalizePackStack(
            enabledResourcePacks.filterNot { it.trim().startsWith("ui-theme:") },
            BASE_RESOURCE_PACK_ID,
        )
        val cleanMod = normalizePackStack(enabledContentPacks, DEFAULT_BASE_CONTENT_PACK_ID)
        val cleanPackOpts = LinkedHashMap<String, Map<String, String>>()
        for ((packId, opts) in resourcePackOptions) {
            val pid = packId.trim()
            if (pid.isEmpty() || pid.startsWith("ui-theme:")) continue
            val inner = LinkedHashMap<String, String>()
            for ((optId, rawVal) in opts) {
                val oid = optId.trim()
                val v = rawVal.trim()
                if (oid.isEmpty() || v.isEmpty()) continue
                if (pid == BASE_RESOURCE_PACK_ID && oid == BASE_THEME_OPTION_ID) {
                    inner[oid] = themeId.code
                } else {
                    inner[oid] = v
                }
            }
            if (pid == BASE_RESOURCE_PACK_ID) {
                inner[BASE_THEME_OPTION_ID] = themeId.code
            }
            if (inner.isNotEmpty()) {
                cleanPackOpts[pid] = java.util.Collections.unmodifiableMap(inner)
            }
        }
        if (BASE_RESOURCE_PACK_ID !in cleanPackOpts) {
            cleanPackOpts[BASE_RESOURCE_PACK_ID] = mapOf(BASE_THEME_OPTION_ID to themeId.code)
        }
        return copy(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            masterVolume = masterVolume.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 1.0f,
            sfxVolume = sfxVolume.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 1.0f,
            bgmVolume = bgmVolume.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: DEFAULT_BGM_VOLUME,
            uiScaleMultiplier = uiScaleMultiplier.takeIf(Float::isFinite)?.coerceIn(MIN_UI_SCALE_MULTIPLIER, MAX_UI_SCALE_MULTIPLIER) ?: 1.0f,
            cameraPanSensitivity = cameraPanSensitivity.takeIf(Float::isFinite)?.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY) ?: 1.0f,
            cameraZoomSensitivity = cameraZoomSensitivity.takeIf(Float::isFinite)?.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY) ?: 1.0f,
            enabledResourcePacks = java.util.Collections.unmodifiableList(cleanRes),
            knownResourcePackPaths = java.util.Collections.unmodifiableMap(knownResourcePackPaths.filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }),
            resourcePackOptions = java.util.Collections.unmodifiableMap(cleanPackOpts),
            enabledContentPacks = java.util.Collections.unmodifiableList(cleanMod),
            knownContentPackPaths = java.util.Collections.unmodifiableMap(knownContentPackPaths.filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }),
        )
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
        const val DEFAULT_BGM_VOLUME: Float = 0.70f
        const val BASE_RESOURCE_PACK_ID: String = CoreModCatalog.BASE_RESOURCE_PACK_ID
        const val BASE_THEME_OPTION_ID: String = "theme"
        const val DEFAULT_BASE_CONTENT_PACK_ID: String = DefaultBaseContentPack.ID
        const val MIN_UI_SCALE_MULTIPLIER: Float = 0.65f
        const val MAX_UI_SCALE_MULTIPLIER: Float = 1.50f
        const val MIN_SENSITIVITY: Float = 0.25f
        const val MAX_SENSITIVITY: Float = 3.00f
        val STANDARD_UI_SCALE_PRESETS: List<Float> = listOf(0.70f, 0.85f, 1.00f, 1.10f, 1.25f)

        /** Ensures [pinnedBottomId] is always present exactly once as the last (lowest-priority) element. */
        fun normalizePackStack(rawHighToLow: List<String>, pinnedBottomId: String): List<String> {
            val result = ArrayList<String>(rawHighToLow.size + 1)
            val seen = HashSet<String>()
            for (raw in rawHighToLow) {
                val id = raw.trim()
                if (id.isNotEmpty() && id != pinnedBottomId && seen.add(id)) {
                    result.add(id)
                }
            }
            result.add(pinnedBottomId)
            return result
        }
    }
}

internal typealias UserSettingsCliOverrides = UserSettingsStore.CliOverrides

/**
 * Atomic JSON store for [UserSettings] in platform-private user directories.
 */
class UserSettingsStore(
    val file: Path,
    val cliOverrides: CliOverrides = CliOverrides(),
) {
    /**
     * Ephemeral command-line overrides applied on top of [UserSettings] for the current process only.
     * Never persisted back to `settings.json` (Phase VIII Spec §7.2).
     */
    data class CliOverrides(
        val language: UiLanguage? = null,
        val muted: Boolean? = null,
        val uiScaleMultiplier: Float? = null,
        val touchCameraJoystick: Boolean? = null,
        val windowEdgeScroll: Boolean? = null,
        val themeId: BuiltInUiThemeId? = null,
        val enabledResourcePacks: List<String>? = null,
        val enabledContentPacks: List<String>? = null,
    ) {
        val isEmpty: Boolean
            get() = language == null &&
                muted == null &&
                uiScaleMultiplier == null &&
                touchCameraJoystick == null &&
                windowEdgeScroll == null &&
                themeId == null &&
                enabledResourcePacks == null &&
                enabledContentPacks == null

        fun applyTo(base: UserSettings): UserSettings = base.copy(
            language = language ?: base.language,
            externalLanguageCode = base.externalLanguageCode.takeIf { language == null },
            muted = muted ?: base.muted,
            uiScaleMultiplier = uiScaleMultiplier ?: base.uiScaleMultiplier,
            touchCameraJoystick = touchCameraJoystick ?: base.touchCameraJoystick,
            windowEdgeScroll = windowEdgeScroll ?: base.windowEdgeScroll,
            themeId = themeId ?: base.themeId,
            enabledResourcePacks = enabledResourcePacks ?: base.enabledResourcePacks,
            enabledContentPacks = enabledContentPacks ?: base.enabledContentPacks,
        ).normalized()
    }
    private class Snapshot(val saved: UserSettings, val effective: UserSettings)

    private fun snapshot(value: UserSettings) = Snapshot(value, cliOverrides.applyTo(value))

    @Volatile private var current = snapshot(UserSettings().normalized())
    var saved: UserSettings
        get() = current.saved
        private set(value) { current = snapshot(value) }

    @Volatile
    var lastLoadWarning: String? = null
        private set

    /** Read-only merged view where [cliOverrides] win over persisted [saved] settings. */
    val effective: UserSettings
        get() = current.effective

    internal var languagePacks: Map<String, ExternalLanguagePack> = emptyMap()
        private set

    internal fun activateLanguage() {
        val value = effective
        val pack = value.externalLanguageCode?.let(languagePacks::get)
        if (pack == null) UiStrings.currentLanguage = value.language else UiStrings.activate(pack)
    }

    internal fun chooseLanguage(code: String) {
        val pack = languagePacks[code]
        val base = pack?.base ?: requireNotNull(UiLanguage.fromCodeOrNull(code))
        update { it.copy(language = base, externalLanguageCode = pack?.code) }
        activateLanguage()
    }

    init {
        reload()
    }

    @Synchronized
    fun reload(): UserSettings {
        lastLoadWarning = null
        val target = file.toAbsolutePath().normalize()
        languagePacks = ExternalLanguagePackLoader.discover(target.resolveSibling("lang"))
        if (Files.notExists(target)) {
            saved = UserSettings().normalized()
            return effective
        }
        saved = try {
            val bytes = Files.newInputStream(target).use { it.readUpToBytes(MAX_SETTINGS_BYTES + 1) }
            require(bytes.size <= MAX_SETTINGS_BYTES) { "settings.json exceeds $MAX_SETTINGS_BYTES bytes" }
            val parsed = parseJson(bytes)
            val code = parsed.externalLanguageCode
            val pack = code?.let(languagePacks::get)
            when {
                code == null -> parsed
                pack != null -> parsed.copy(language = pack.base)
                else -> {
                    lastLoadWarning = "LANGUAGE_PACK_UNAVAILABLE: falling back to ${parsed.language.code}"
                    parsed.copy(externalLanguageCode = null)
                }
            }
        } catch (failure: Exception) {
            lastLoadWarning = "SETTINGS_FALLBACK_DEFAULT: $target: ${failure.message ?: failure.javaClass.simpleName}"
            UserSettings().normalized()
        }
        return effective
    }

    @Synchronized
    fun update(transform: (UserSettings) -> UserSettings): UserSettings {
        val currentSaved = saved
        val proposed = transform(effective).normalized()
        val effectiveThemeToPersist = if (cliOverrides.themeId != null) currentSaved.themeId else proposed.themeId
        val nextPackOpts = LinkedHashMap(proposed.resourcePackOptions)
        if (cliOverrides.themeId != null) {
            val baseInner = LinkedHashMap(nextPackOpts[UserSettings.BASE_RESOURCE_PACK_ID].orEmpty())
            baseInner[UserSettings.BASE_THEME_OPTION_ID] = currentSaved.themeId.code
            nextPackOpts[UserSettings.BASE_RESOURCE_PACK_ID] = baseInner
        }
        val toPersist = proposed.copy(
            externalLanguageCode = if (cliOverrides.language != null) currentSaved.externalLanguageCode else proposed.externalLanguageCode,
            language = if (cliOverrides.language != null) currentSaved.language else proposed.language,
            muted = if (cliOverrides.muted != null) currentSaved.muted else proposed.muted,
            uiScaleMultiplier = if (cliOverrides.uiScaleMultiplier != null) currentSaved.uiScaleMultiplier else proposed.uiScaleMultiplier,
            touchCameraJoystick = if (cliOverrides.touchCameraJoystick != null) currentSaved.touchCameraJoystick else proposed.touchCameraJoystick,
            windowEdgeScroll = if (cliOverrides.windowEdgeScroll != null) currentSaved.windowEdgeScroll else proposed.windowEdgeScroll,
            themeId = effectiveThemeToPersist,
            enabledResourcePacks = if (cliOverrides.enabledResourcePacks != null) currentSaved.enabledResourcePacks else proposed.enabledResourcePacks,
            resourcePackOptions = nextPackOpts,
            enabledContentPacks = if (cliOverrides.enabledContentPacks != null) currentSaved.enabledContentPacks else proposed.enabledContentPacks,
        ).normalized()
        writeAtomically(toPersist)
        saved = toPersist
        return effective
    }

    private fun writeAtomically(settings: UserSettings) {
        val target = file.toAbsolutePath().normalize()
        val parent = requireNotNull(target.parent) { "settings.json must have a parent directory: $target" }
        Files.createDirectories(parent)
        val tmp = parent.resolve("settings-${UUID.randomUUID()}.tmp")
        try {
            val json = serializeJson(settings)
            writeUtf8Text(tmp, json)
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (failure: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw IllegalStateException("USER_SETTINGS_WRITE_FAILED: $target: ${failure.message}", failure)
        }
    }

    companion object {
        const val MAX_SETTINGS_BYTES: Int = 256 * 1024
        const val SETTINGS_FILE_NAME: String = "settings.json"

        fun desktopDefaultFile(
            localAppData: String? = System.getenv("LOCALAPPDATA"),
            userHome: String = System.getProperty("user.home"),
        ): Path {
            val base = if (!localAppData.isNullOrBlank()) {
                Paths.get(localAppData)
            } else {
                Paths.get(userHome).resolve("AppData/Local")
            }
            return base.resolve("RustedWarfare-Reforge").resolve(SETTINGS_FILE_NAME).toAbsolutePath().normalize()
        }

        internal fun serializeJson(settings: UserSettings): String {
            val s = settings.normalized()
            val packOptsObj = JsonObject().apply {
                for ((packId, opts) in s.resourcePackOptions) {
                    add(packId, toJsonObject(opts))
                }
            }
            val obj = JsonObject()
                .add("schemaVersion", UserSettings.CURRENT_SCHEMA_VERSION)
                .add("language", s.language.code)
                .apply { s.externalLanguageCode?.let { add("externalLanguageCode", it) } }
                .add("masterVolume", roundFloat(s.masterVolume))
                .add("sfxVolume", roundFloat(s.sfxVolume))
                .add("bgmVolume", roundFloat(s.bgmVolume))
                .add("muted", s.muted)
                .add("uiScaleMultiplier", roundFloat(s.uiScaleMultiplier))
                .add("touchCameraJoystick", s.touchCameraJoystick)
                .add("inputControlMode", s.inputControlMode.code)
                .add("touchControlPreset", s.touchControlPreset.code)
                .add("touchPresetChosen", s.touchPresetChosen)
                .add("touchSingleFingerDragMode", s.touchSingleFingerDragMode.code)
                .add("touchZoomSliderEnabled", s.touchZoomSliderEnabled)
                .add("healthBarDisplayMode", s.healthBarDisplayMode.code)
                .add("fogEffectMode", s.fogEffectMode.code)
                .add("minimapColorMode", s.minimapColorMode.code)
                .add("showIdleBuilderBadge", s.showIdleBuilderBadge)
                .add("colorblindPalette", s.colorblindPalette)
                .apply {
                    s.hudLayoutDensity?.let { add("hudLayoutDensity", it.code) }
                    s.minimapDockPosition?.let { add("minimapDockPosition", it.code) }
                }
                .add("displaySafeAreaAvoidance", s.displaySafeAreaAvoidance)
                .add("displayMode", s.displayMode.name)
                .add("lastFullscreenMode", s.lastFullscreenMode.name)
                .add("frameRateLimit", s.frameRateLimit.name)
                .add("cameraPanSensitivity", roundFloat(s.cameraPanSensitivity))
                .add("cameraZoomSensitivity", roundFloat(s.cameraZoomSensitivity))
                .add("windowEdgeScroll", s.windowEdgeScroll)
                .add("enabledResourcePacks", toJsonArray(s.enabledResourcePacks))
                .add("knownResourcePackPaths", toJsonObject(s.knownResourcePackPaths))
                .add("resourcePackOptions", packOptsObj)
                .add("enabledContentPacks", toJsonArray(s.enabledContentPacks))
                .add("knownContentPackPaths", toJsonObject(s.knownContentPackPaths))
                .apply {
                    val kbWire = s.keyBindings.toWireMap()
                    if (kbWire.isNotEmpty()) {
                        add("keyBindings", toJsonObject(kbWire))
                    }
                }
            return obj.toString(Stringify.FORMATTED) + "\n"
        }

        internal fun parseJson(bytes: ByteArray): UserSettings {
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            } catch (e: CharacterCodingException) {
                throw IllegalArgumentException("Invalid UTF-8 in settings.json", e)
            }
            val parsed = JsonValue.readJSON(text)
            require(parsed.isObject) { "Expected JSON object root" }
            val root = parsed.asObject()
            val verVal = root.get("schemaVersion") ?: throw IllegalArgumentException("Missing schemaVersion")
            require(verVal.isNumber && verVal.asInt() == UserSettings.CURRENT_SCHEMA_VERSION) {
                "Unsupported schemaVersion: $verVal"
            }

            fun optFloat(key: String, default: Float): Float {
                val v = root.get(key) ?: return default
                require(v.isNumber) { "Expected number for '$key'" }
                val f = v.asDouble().toFloat()
                require(f.isFinite()) { "Non-finite number for '$key'" }
                return f
            }

            fun optBoolean(key: String, default: Boolean): Boolean {
                val v = root.get(key) ?: return default
                require(v.isBoolean) { "Expected boolean for '$key'" }
                return v.asBoolean()
            }

            fun optStringList(key: String, default: List<String>): List<String> {
                val v = root.get(key) ?: return default
                require(v.isArray) { "Expected array for '$key'" }
                return v.asArray().map { item ->
                    require(item.isString) { "Expected string element in '$key'" }
                    item.asString()
                }
            }

            fun optStringMap(key: String): Map<String, String> {
                val v = root.get(key) ?: return emptyMap()
                require(v.isObject) { "Expected object for '$key'" }
                val out = LinkedHashMap<String, String>()
                for (member in v.asObject()) {
                    require(member.value.isString) { "Expected string value in '$key.${member.name}'" }
                    out[member.name] = member.value.asString()
                }
                return out
            }

            fun optNestedStringMap(key: String): Map<String, Map<String, String>> {
                val v = root.get(key) ?: return emptyMap()
                require(v.isObject) { "Expected object for '$key'" }
                val out = LinkedHashMap<String, Map<String, String>>()
                for (outer in v.asObject()) {
                    require(outer.value.isObject) { "Expected object for '$key.${outer.name}'" }
                    val inner = LinkedHashMap<String, String>()
                    for (m in outer.value.asObject()) {
                        require(m.value.isString) { "Expected string value in '$key.${outer.name}.${m.name}'" }
                        inner[m.name] = m.value.asString()
                    }
                    out[outer.name] = inner
                }
                return out
            }

            val language = root.get("language")?.let { lv ->
                require(lv.isString) { "Expected string for 'language'" }
                UiLanguage.fromCodeOrNull(lv.asString()) ?: throw IllegalArgumentException("Unknown language '${lv.asString()}'")
            } ?: UiLanguage.ZH

            val packOptions = optNestedStringMap("resourcePackOptions")
            val baseThemeFromPackOpts = packOptions[UserSettings.BASE_RESOURCE_PACK_ID]?.get(UserSettings.BASE_THEME_OPTION_ID)

            require(root.get("themeId") == null) { "Unsupported top-level themeId" }
            val themeId = baseThemeFromPackOpts?.let { raw ->
                val code = raw.trim().lowercase()
                requireNotNull(BuiltInUiThemeId.entries.firstOrNull { it.code == code || it.themeId.lowercase() == code }) {
                    "Unknown base theme '$raw'"
                }
            } ?: BuiltInUiThemeId.DARK

            val touchPreset = root.get("touchControlPreset")?.let { v ->
                require(v.isString) { "Expected string for 'touchControlPreset'" }
                TouchControlPreset.fromCodeOrDefault(v.asString(), TouchControlPreset.MODERN)
            } ?: TouchControlPreset.MODERN

            val touchSingleDragMode = root.get("touchSingleFingerDragMode")?.let { v ->
                require(v.isString) { "Expected string for 'touchSingleFingerDragMode'" }
                TouchSingleDragMode.fromCodeOrDefault(v.asString(), TouchSingleDragMode.PAN)
            } ?: TouchSingleDragMode.PAN

            return UserSettings(
                schemaVersion = UserSettings.CURRENT_SCHEMA_VERSION,
                language = language,
                externalLanguageCode = root.get("externalLanguageCode")?.takeIf { it.isString }?.asString(),
                masterVolume = optFloat("masterVolume", 1.0f),
                sfxVolume = optFloat("sfxVolume", 1.0f),
                bgmVolume = optFloat("bgmVolume", UserSettings.DEFAULT_BGM_VOLUME),
                muted = optBoolean("muted", false),
                uiScaleMultiplier = optFloat("uiScaleMultiplier", 1.0f),
                touchCameraJoystick = optBoolean("touchCameraJoystick", false),
                inputControlMode = root.get("inputControlMode")?.let { v ->
                    require(v.isString) { "Expected string for 'inputControlMode'" }
                    InputControlMode.fromCodeOrDefault(v.asString(), InputControlMode.AUTO)
                } ?: InputControlMode.AUTO,
                touchControlPreset = touchPreset,
                touchPresetChosen = optBoolean("touchPresetChosen", false),
                touchSingleFingerDragMode = touchSingleDragMode,
                touchZoomSliderEnabled = optBoolean("touchZoomSliderEnabled", touchPreset.defaultZoomSliderEnabled()),
                healthBarDisplayMode = root.get("healthBarDisplayMode")?.let { v ->
                    require(v.isString) { "Expected string for 'healthBarDisplayMode'" }
                    HealthBarDisplayMode.fromCodeOrDefault(v.asString(), HealthBarDisplayMode.ON_DEMAND)
                } ?: HealthBarDisplayMode.ON_DEMAND,
                fogEffectMode = root.get("fogEffectMode")?.let { v ->
                    require(v.isString) { "Expected string for 'fogEffectMode'" }
                    FogEffectMode.fromCodeOrDefault(v.asString(), FogEffectMode.DYNAMIC_MIST)
                } ?: FogEffectMode.DYNAMIC_MIST,
                minimapColorMode = root.get("minimapColorMode")?.let { v ->
                    require(v.isString) { "Expected string for 'minimapColorMode'" }
                    MinimapColorMode.fromCodeOrDefault(v.asString(), MinimapColorMode.FACTION)
                } ?: MinimapColorMode.FACTION,
                showIdleBuilderBadge = optBoolean("showIdleBuilderBadge", false),
                colorblindPalette = optBoolean("colorblindPalette", false),
                hudLayoutDensity = root.get("hudLayoutDensity")?.let { v ->
                    require(v.isString) { "Expected string for 'hudLayoutDensity'" }
                    HudLayoutDensity.fromCodeOrNull(v.asString())
                },
                minimapDockPosition = root.get("minimapDockPosition")?.let { v ->
                    require(v.isString) { "Expected string for 'minimapDockPosition'" }
                    MinimapDockPosition.fromCodeOrNull(v.asString())
                },
                displaySafeAreaAvoidance = optBoolean("displaySafeAreaAvoidance", true),
                displayMode = UserSettings.DisplayMode.entries.firstOrNull { it.name == root.getString("displayMode", "") }
                    ?: UserSettings.DisplayMode.WINDOWED,
                lastFullscreenMode = UserSettings.DisplayMode.entries.firstOrNull {
                    it != UserSettings.DisplayMode.WINDOWED && it.name == root.getString("lastFullscreenMode", "")
                } ?: UserSettings.DisplayMode.BORDERLESS,
                frameRateLimit = UserSettings.FrameRateLimit.entries.firstOrNull { it.name == root.getString("frameRateLimit", "") }
                    ?: UserSettings.FrameRateLimit.FPS_60,
                cameraPanSensitivity = optFloat("cameraPanSensitivity", 1.0f),
                cameraZoomSensitivity = optFloat("cameraZoomSensitivity", 1.0f),
                windowEdgeScroll = optBoolean("windowEdgeScroll", true),
                themeId = themeId,
                enabledResourcePacks = optStringList("enabledResourcePacks", listOf(UserSettings.BASE_RESOURCE_PACK_ID)),
                knownResourcePackPaths = optStringMap("knownResourcePackPaths"),
                resourcePackOptions = packOptions,
                enabledContentPacks = optStringList("enabledContentPacks", listOf(UserSettings.DEFAULT_BASE_CONTENT_PACK_ID)),
                knownContentPackPaths = optStringMap("knownContentPackPaths"),
                keyBindings = KeyBindings.fromWireMap(optStringMap("keyBindings")),
            ).normalized()
        }

        private fun roundFloat(v: Float): Double = kotlin.math.round(v.toDouble() * 10000.0) / 10000.0

        private fun toJsonArray(items: List<String>): org.hjson.JsonArray = org.hjson.JsonArray().apply {
            items.forEach(::add)
        }

        private fun toJsonObject(map: Map<String, String>): JsonObject = JsonObject().apply {
            map.forEach { (k, v) -> add(k, v) }
        }
    }
}
