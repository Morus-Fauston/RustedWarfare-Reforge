package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.rustedwarfare.reforge.client.BootstrapScreen.StartupPage
import java.nio.file.Path
import com.badlogic.gdx.Gdx
import com.rustedwarfare.reforge.client.hud.HudActionTooltipModel
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * [ClientHostPort] adapter and startup/out-game route synchronization helper extracted from
 * [BootstrapScreen].
 */
internal class BootstrapHostPortAdapter(
    private val screen: BootstrapScreen,
    private val effectiveAudioVolumeProvider: () -> Float,
    private val onOpenInMatchSettings: () -> Unit,
) : ClientHostPort {
    override val touchControls: Boolean get() = screen.effectiveTouchControls
    override val deviceFormFactor: DeviceFormFactor get() = screen.effectiveDeviceFormFactor
    override val isAndroidPlatform: Boolean get() = screen.isAndroidPlatform
    override fun shareDiagnostics(path: Path) {
        if (screen.isAndroidPlatform) requireNotNull(screen.shareDiagnostics).invoke(path)
        else Gdx.app.clipboard.contents = path.toAbsolutePath().toString()
    }
    override fun shareReplay(path: Path) {
        if (screen.isAndroidPlatform) requireNotNull(screen.shareReplay).invoke(path)
        else Gdx.app?.clipboard?.contents = path.toAbsolutePath().toString()
    }
    override fun shareCamSidecar(path: Path) {
        if (screen.isAndroidPlatform) {
            val handler = screen.shareCamSidecar ?: error("Director camera sidecar share unavailable")
            handler.invoke(path)
        } else {
            Gdx.app?.clipboard?.contents = path.toAbsolutePath().toString()
        }
    }
    override fun chooseExternalFile() = screen.chooseExternalFile()
    override val development: Boolean get() = screen.developmentFlag
    override val evidence: ClientEvidence get() = screen.clientEvidence
    override val soundFactory: PlaybackSoundFactory get() = screen.soundFactoryForHost
    override val uiAudio: ClientUiAudioRouter get() = screen.uiAudio
    override val hotspotProfiler: LiveHotspotProfiler get() = screen.hotspotProfiler
    override val environment get() = screen.environment
    override val diagnosticsDirectory: Path? get() = screen.diagnosticsDirectory
    override val hotspotSummaryPath: Path? get() = screen.hotspotSummaryPathForHost
    override val isHostPaused: Boolean get() = screen.paused
    override val isHostLoading: Boolean get() = screen.launchCoordinator.loading
    override val activeGeneration: Long get() = screen.launchCoordinator.generation

    override fun currentUiTheme(): UiTheme = screen.themeController.activeUiTheme
    override fun currentFonts(): UiFontSet? = screen.themeController.fontSet
    override fun fallbackFont(): BitmapFont = screen.themeController.fallbackFont ?: screen.skin.getFont("default")
    override fun commandIcon(name: String): TextureRegion? = screen.themeController.commandIcons?.icon(name)
    override fun effectiveAudioVolume(): Float = effectiveAudioVolumeProvider()
    override fun currentUserSettings(): UserSettings = screen.benchmark.userSettings()
    override fun updateUserSettings(transform: (UserSettings) -> UserSettings) {
        screen.effectiveSettingsStore.update(transform)
    }
    override fun currentSafeInsets(): DisplaySafeInsets = screen.displaySafeInsets
    override fun isTouchCameraJoystickEnabled(activeSession: SandboxSession?): Boolean =
        screen.effectiveTouchControls && (
            if (screen.hasExternalSettingsStore()) {
                screen.effectiveSettingsStore.effective.touchCameraJoystick
            } else {
                activeSession?.options?.cameraJoystickEnabled == true
            }
        )
    override fun inMatchSettingsActor(): Actor? =
        if (screen.outGameShell.screensInitialized) screen.outGameShell.settingsScreen.parent else null
    override fun requestRestartMatch() = screen.launchCoordinator.requestLoad()
    override fun requestLeaveMatch() = screen.launchCoordinator.leaveMatch()
    override fun openInMatchSettings() = onOpenInMatchSettings()
    override fun closeInMatchSettings() = screen.closeInMatchSettings()
    override fun handleInMatchSettingsKeyDown(keycode: Int): Boolean =
        screen.outGameShell.screensInitialized && screen.settingsScreen.isVisible &&
            screen.settingsScreen.handleKeyDown(keycode)
    override fun closeOutGameDropdowns(): Boolean =
        screen.isStageInitialized() && UnifiedDropdown.closeAllOpenDropdowns(screen.stage)
    override fun hasActiveShellModal(): Boolean = screen.appShell.hasActiveModal
    override fun closeShellModal() {
        screen.appShell.closeModal()
    }
    override fun notifyHudStateMutated() {
        screen.outGameShell.invalidate()
        if (screen.presentationReady) screen.updateHud()
    }
}

internal object BootstrapStartupRouter {
    fun syncStartupPageFromShell(screen: BootstrapScreen, route: OutGameRoute) {
        if (route != OutGameRoute.MAP_PICKER && screen.outGameShell.screensInitialized) {
            screen.mapPickerScreen.clearPendingSelectionCallback()
        }
        if (screen.syncingShellRoute) return
        val mapped = when (route) {
            OutGameRoute.MAIN_MENU -> StartupPage.HOME
            OutGameRoute.SKIRMISH_LOBBY -> StartupPage.SETUP
            OutGameRoute.TEST_AND_SANDBOX -> StartupPage.DEVELOPMENT
            OutGameRoute.SETTINGS -> screen.activeSettingsPage
            OutGameRoute.MAP_PICKER -> StartupPage.MAPS
            OutGameRoute.LOADING -> screen.startupPage
        }
        screen.startupPage = mapped
        if (mapped == StartupPage.HOME || mapped == StartupPage.SETUP || mapped == StartupPage.DEVELOPMENT) {
            screen.settingsBack = mapped
        }
        if (screen.presentationReady && screen.isStageInitialized()) {
            UnifiedDropdown.closeAllOpenDropdowns(screen.stage)
            if (screen.outGameShell.bridgeControlsInitialized) screen.outGameShell.modeBox.hideList()
            screen.outGameShell.packPanel?.closeLists()
            if (mapped == StartupPage.SETUP && screen.outGameShell.screensInitialized) {
                screen.skirmishLobbyScreen.syncControlsFromState()
            } else if (mapped == StartupPage.DEVELOPMENT && screen.outGameShell.screensInitialized) {
                screen.testAndSandboxScreen.syncControlsFromState()
            } else if ((mapped == StartupPage.RESOURCES || mapped == StartupPage.CONTENT) && screen.outGameShell.screensInitialized) {
                screen.settingsScreen.inMatchMode = false
                screen.settingsScreen.syncControlsFromStore()
            }
            screen.stage.cancelTouchFocus()
            screen.stage.unfocusAll()
            screen.outGameShell.invalidate()
            screen.updateHud()
        }
    }

    fun showStartupPage(screen: BootstrapScreen, value: StartupPage) {
        if (screen.launchCoordinator.loading || screen.inGameScreen.hasSession) return
        if (screen.outGameShell.bridgeControlsInitialized) screen.outGameShell.modeBox.hideList()
        screen.outGameShell.packPanel?.closeLists()
        if (value == StartupPage.CONTENT || value == StartupPage.RESOURCES) {
            screen.activeSettingsPage = value
        }
        val targetRoute = when (value) {
            StartupPage.HOME -> OutGameRoute.MAIN_MENU
            StartupPage.SETUP -> OutGameRoute.SKIRMISH_LOBBY
            StartupPage.DEVELOPMENT -> OutGameRoute.TEST_AND_SANDBOX
            StartupPage.MAPS -> OutGameRoute.MAP_PICKER
            StartupPage.CONTENT, StartupPage.RESOURCES -> OutGameRoute.SETTINGS
        }
        val isLeafSubpage = targetRoute == OutGameRoute.SETTINGS || targetRoute == OutGameRoute.MAP_PICKER
        val currentIsLeafSubpage = screen.appShell.currentRoute == OutGameRoute.SETTINGS || screen.appShell.currentRoute == OutGameRoute.MAP_PICKER
        if (value != StartupPage.MAPS && screen.outGameShell.screensInitialized) {
            screen.mapPickerScreen.clearPendingSelectionCallback()
        }
        screen.startupPage = value
        screen.syncingShellRoute = true
        try {
            when {
                targetRoute == OutGameRoute.MAIN_MENU -> screen.appShell.resetTo(OutGameRoute.MAIN_MENU)
                isLeafSubpage && currentIsLeafSubpage -> screen.appShell.replace(targetRoute)
                else -> screen.appShell.popToOrPush(targetRoute)
            }
        } finally {
            screen.syncingShellRoute = false
        }
        if (screen.presentationReady && screen.isStageInitialized()) {
            screen.stage.cancelTouchFocus()
            screen.stage.unfocusAll()
            screen.outGameShell.invalidate()
            screen.updateHud()
        }
    }
}

internal fun BootstrapScreen.collectHudPerfCounters(): Map<String, Long> = mapOf(
    "hudLayoutRecomputes" to (if (inGameScreen.hasSession) inGameScreen.hudOverlay.layoutRecomputeCountForTest else 0L),
    "actionLayoutRecomputes" to (if (inGameScreen.hasSession) inGameScreen.hudActionPanel.layoutRecomputeCountForTest else 0L),
    "tooltipConstructions" to HudActionTooltipModel.constructedCountForTest,
    "toFrontCalls" to inGameScreen.toFrontCallCountForTest,
    "outGameSyncs" to outGameShell.syncRecomputeCountForTest,
)
