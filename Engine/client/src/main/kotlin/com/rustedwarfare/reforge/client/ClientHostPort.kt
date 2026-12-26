package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import java.nio.file.Path
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Narrow seam between the application shell ([BootstrapScreen]) and the in-match gameplay host
 * ([InGameMatchScreen]) (`ENG-P023-004` H-07).
 *
 * Replaces the previous 22-callback constructor and per-method host state lambdas so that:
 * - [InGameMatchScreen] owns its internal two-tier HUD dirty gate and Stage Z-order;
 * - [BootstrapScreen] and [OutGameShellModule] expose only minimal theme/font/audio/lifecycle
 *   reads and match-transition commands.
 */
internal interface ClientHostPort {
    /** Runtime effective touch-controls flag (switches live when Android external keyboard/mouse attaches, `ENG-P024-009`). */
    val touchControls: Boolean
    /** Runtime effective screen form factor (`DESKTOP` / `PHONE` / `TABLET`, `UI-P006-008`). */
    val deviceFormFactor: DeviceFormFactor get() = if (touchControls) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP
    /** Static platform identity for Android system back-key, GL context rebuild, and storage rules. */
    val isAndroidPlatform: Boolean get() = false
    fun shareDiagnostics(path: Path) = Unit
    fun shareReplay(path: Path) = Unit
    fun shareCamSidecar(path: Path) = shareReplay(path)
    fun chooseExternalFile() = Unit
    val development: Boolean
    val evidence: ClientEvidence
    val soundFactory: PlaybackSoundFactory
    val uiAudio: ClientUiAudioRouter? get() = null
    val hotspotProfiler: LiveHotspotProfiler
    val environment: BootstrapScreen.Environment get() = desktopEnvironment()
    val diagnosticsDirectory: Path? get() = null
    val hotspotSummaryPath: Path?

    val isHostPaused: Boolean get() = false
    val isHostLoading: Boolean get() = false
    val activeGeneration: Long get() = 0L

    fun currentUiTheme(): UiTheme
    fun currentFonts(): UiFontSet?
    fun fallbackFont(): BitmapFont
    fun commandIcon(name: String): TextureRegion?
    fun effectiveAudioVolume(): Float
    fun currentUserSettings(): UserSettings = UserSettings()
    fun updateUserSettings(transform: (UserSettings) -> UserSettings) = Unit
    fun currentSafeInsets(): DisplaySafeInsets = DisplaySafeInsets.ZERO
    fun isTouchCameraJoystickEnabled(activeSession: SandboxSession?): Boolean

    /** Optional Stage actor for the in-match settings modal when [InGameMatchScreen.inMatchSettingsOpen] is true. */
    fun inMatchSettingsActor(): Actor? = null

    fun requestRestartMatch()
    fun requestLeaveMatch()
    fun openInMatchSettings()
    fun closeInMatchSettings()
    fun handleInMatchSettingsKeyDown(keycode: Int): Boolean = false
    fun closeOutGameDropdowns(): Boolean = false
    fun hasActiveShellModal(): Boolean = false
    fun closeShellModal() = Unit

    /** Signals to the outer shell that a match/modal state transition occurred that may affect out-game overlays. */
    fun notifyHudStateMutated() = Unit
}
