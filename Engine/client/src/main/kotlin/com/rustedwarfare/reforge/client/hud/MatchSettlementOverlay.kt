package com.rustedwarfare.reforge.client.hud
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.core.sim.MatchEliminationReason
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchOutcomeObservation
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.PlayerMatchStats
import kotlin.math.roundToLong
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.session.*

internal enum class SettlementBannerTone {
    VICTORY,
    DEFEAT,
    DRAW,
    ELIMINATED,
    SPECTATOR_END,
}

internal enum class SettlementOverlayPhase {
    HIDDEN,
    BANNER,
    EXPANDED,
    COLLAPSED,
}

/**
 * Highest-modal-layer match end banner (~2.0s), 8-column settlement report sheet, collapsed
 * top-left spectate pill, and surrender confirmation dialog (`ENG-P018-007`, UI Supplement §9,
 * Demo §5–§6 & `ADR-015`).
 */
internal class MatchSettlementOverlay(
    private val skin: Skin,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val onSpectateChosen: () -> Unit,
    private val onRestartMatch: () -> Unit,
    private val onReturnToLobby: () -> Unit,
    private val onConfirmSurrender: () -> Unit,
    private val onUiClickSound: () -> Unit = {},
    private val themeProvider: UiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
) : Group() {
    private val theme: UiTheme get() = themeProvider.currentTheme()
    private val colors: UiThemeColors get() = theme.colors
    private val outGame: UiThemeOutGameColors get() = theme.outGame
    private val drawPrimitives = HudDrawPrimitives()

    var phase: SettlementOverlayPhase = SettlementOverlayPhase.HIDDEN
        private set
    var bannerElapsedSec: Float = 0f
        private set
    var surrenderConfirmOpen: Boolean = false
        private set

    private var localEliminationTriggered = false
    private var matchFinishedTriggered = false
    private var rowScrollIndex: Int = 0
    val rowScrollIndexForTest: Int get() = rowScrollIndex
    val defaultScrollActor: Actor get() = modalBlocker

    fun scrollTarget(hit: Actor?): Actor? =
        if (isVisible && phase == SettlementOverlayPhase.EXPANDED && hit != null && (hit === modalBlocker || hit.isDescendantOf(this))) {
            modalBlocker
        } else {
            null
        }

    private var stageW: Float = 960f
    private var stageH: Float = 640f
    private var systemBarBottomY: Float = 604f
    private var mapDisplayName: String = ""
    private var activeSession: SandboxSession? = null
    private var language: UiLanguage = UiLanguage.ZH

    private var modalDragPointer: Int = -1
    private var modalDragLastY: Float = 0f
    private var modalDragAccumY: Float = 0f

    fun cancelActivePresses() {
        modalDragPointer = -1
        modalDragAccumY = 0f
    }

    internal fun modalBlockerActorForTest(): Actor = modalBlocker

    private val modalBlocker = Actor().apply {
        touchable = Touchable.disabled
        addListener(object : InputListener() {
            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (phase == SettlementOverlayPhase.EXPANDED && button == Input.Buttons.LEFT && modalDragPointer == -1) {
                    modalDragPointer = pointer
                    modalDragLastY = y
                    modalDragAccumY = 0f
                }
                return true
            }
            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (phase != SettlementOverlayPhase.EXPANDED || pointer != modalDragPointer) return
                val dy = y - modalDragLastY
                modalDragLastY = y
                modalDragAccumY += dy
                val step = ROW_H.coerceAtLeast(18f)
                val rows = activeSession?.matchOutcome?.playerStats?.size ?: 0
                val maxScroll = (rows - MAX_VISIBLE_SEAT_ROWS).coerceAtLeast(0)
                if (maxScroll <= 0) {
                    modalDragAccumY = 0f
                    return
                }
                while (modalDragAccumY >= step) {
                    rowScrollIndex = (rowScrollIndex + 1).coerceIn(0, maxScroll)
                    modalDragAccumY -= step
                }
                while (modalDragAccumY <= -step) {
                    rowScrollIndex = (rowScrollIndex - 1).coerceIn(0, maxScroll)
                    modalDragAccumY += step
                }
            }
            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer == modalDragPointer) {
                    cancelActivePresses()
                }
            }
            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
                if (phase == SettlementOverlayPhase.EXPANDED) {
                    val rows = activeSession?.matchOutcome?.playerStats?.size ?: 0
                    val maxScroll = (rows - MAX_VISIBLE_SEAT_ROWS).coerceAtLeast(0)
                    val delta = if (amountY > 0f) 1 else if (amountY < 0f) -1 else 0
                    rowScrollIndex = (rowScrollIndex + delta).coerceIn(0, maxScroll)
                }
                return true
            }
        })
    }

    private fun emitUiSound(cue: ClientUiSoundCue) {
        if (soundSink !== UiSoundSink.NONE) {
            soundSink.play(cue)
        } else {
            onUiClickSound()
        }
    }

    private val btnSpectate = ModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_MODAL_CLOSE)
        collapseToSpectate()
    }
    var exportRecording: (() -> Boolean)? = null
    private var exportKey = "replay.export"
    private val btnExport = ModalButtonActor {
        exportKey = if (exportRecording?.invoke() == true) "replay.done" else "replay.failed"
    }
    private val btnRestart = ModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_CLICK)
        onRestartMatch()
    }
    private val btnBackToLobby = ModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_CLICK)
        onReturnToLobby()
    }
    private val btnReopenReport = ModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_MODAL_OPEN)
        reopenExpanded()
    }
    private val btnCancelSurrender = ModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_MODAL_CLOSE)
        closeSurrenderConfirm()
    }
    private val btnConfirmSurrender = ModalButtonActor {
        surrenderConfirmOpen = false
        syncHitActors()
        onConfirmSurrender()
    }

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        addActor(modalBlocker)
        addActor(btnSpectate)
        addActor(btnExport)
        addActor(btnRestart)
        addActor(btnBackToLobby)
        addActor(btnReopenReport)
        addActor(btnCancelSurrender)
        addActor(btnConfirmSurrender)
    }

    val blocksBattlefieldInput: Boolean
        get() = surrenderConfirmOpen || phase == SettlementOverlayPhase.BANNER || phase == SettlementOverlayPhase.EXPANDED

    fun reset() {
        exportKey = "replay.export"
        cancelActivePresses()
        phase = SettlementOverlayPhase.HIDDEN
        bannerElapsedSec = 0f
        surrenderConfirmOpen = false
        localEliminationTriggered = false
        matchFinishedTriggered = false
        rowScrollIndex = 0
        activeSession = null
        syncHitActors()
    }

    fun openSurrenderConfirm() {
        if (activeSession?.canSurrender != true) return
        surrenderConfirmOpen = true
        syncHitActors()
    }

    fun closeSurrenderConfirm(): Boolean {
        if (!surrenderConfirmOpen) return false
        surrenderConfirmOpen = false
        syncHitActors()
        return true
    }

    fun collapseToSpectate(): Boolean {
        if (phase != SettlementOverlayPhase.EXPANDED && phase != SettlementOverlayPhase.BANNER) return false
        cancelActivePresses()
        phase = SettlementOverlayPhase.COLLAPSED
        syncHitActors()
        onSpectateChosen()
        return true
    }

    fun skipBannerToExpanded(): Boolean {
        if (phase != SettlementOverlayPhase.BANNER) return false
        bannerElapsedSec = BANNER_DURATION_SEC
        phase = SettlementOverlayPhase.EXPANDED
        syncHitActors()
        return true
    }

    fun reopenExpanded() {
        if (activeSession?.matchOutcome == null) return
        phase = SettlementOverlayPhase.EXPANDED
        syncHitActors()
    }

    /** Test/capture helper allowing deterministic snapshotting of the 2s banner or report sheet. */
    internal fun forcePhaseForAutomation(targetPhase: SettlementOverlayPhase, bannerProgressSec: Float = 1.24f) {
        if (targetPhase != SettlementOverlayPhase.EXPANDED) cancelActivePresses()
        phase = targetPhase
        bannerElapsedSec = bannerProgressSec.coerceIn(0f, BANNER_DURATION_SEC)
        syncHitActors()
    }

    fun stepAndObserve(
        session: SandboxSession?,
        deltaSeconds: Float,
        onBannerTriggered: (SettlementBannerTone) -> Unit = {},
    ) {
        activeSession = session
        if (session == null || !session.isOpen) {
            if (phase != SettlementOverlayPhase.HIDDEN || surrenderConfirmOpen) reset()
            return
        }
        val outcome = session.matchOutcome
        if (outcome != null) {
            if (outcome.isFinished && !matchFinishedTriggered) {
                matchFinishedTriggered = true
                localEliminationTriggered = true
                surrenderConfirmOpen = false
                phase = SettlementOverlayPhase.BANNER
                bannerElapsedSec = 0f
                rowScrollIndex = 0
                val tone = resolveTone(session, outcome)
                soundSink.play(audioCueForBannerTone(tone))
                onBannerTriggered(tone)
            } else if (!outcome.isFinished && !session.isAllAiSpectator && session.isLocalPlayerEliminated && !localEliminationTriggered) {
                localEliminationTriggered = true
                surrenderConfirmOpen = false
                phase = SettlementOverlayPhase.BANNER
                bannerElapsedSec = 0f
                rowScrollIndex = 0
                soundSink.play(audioCueForBannerTone(SettlementBannerTone.ELIMINATED))
                onBannerTriggered(SettlementBannerTone.ELIMINATED)
            }
        }

        if (phase == SettlementOverlayPhase.BANNER) {
            val dt = deltaSeconds.takeIf { it.isFinite() && it > 0f } ?: 0f
            bannerElapsedSec += dt
            if (bannerElapsedSec >= BANNER_DURATION_SEC) {
                bannerElapsedSec = BANNER_DURATION_SEC
                phase = SettlementOverlayPhase.EXPANDED
            }
        }
        syncHitActors()
    }

    fun updateLayout(
        stageWidth: Float,
        stageHeight: Float,
        sysBarBottomY: Float,
        mapName: String,
        session: SandboxSession?,
        lang: UiLanguage = UiStrings.currentLanguage,
    ) {
        stageW = stageWidth.coerceAtLeast(1f)
        stageH = stageHeight.coerceAtLeast(1f)
        systemBarBottomY = sysBarBottomY
        mapDisplayName = mapName
        activeSession = session
        language = lang
        setBounds(0f, 0f, stageW, stageH)
        isVisible = session != null && (surrenderConfirmOpen || phase != SettlementOverlayPhase.HIDDEN)
        syncHitActors()
    }

    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
        if (!isVisible) return null
        if (blocksBattlefieldInput) return super.hit(x, y, touchable) ?: modalBlocker
        if (phase == SettlementOverlayPhase.COLLAPSED && btnReopenReport.touchable == Touchable.enabled) {
            val barRect = computeCollapsedBarRect()
            if (barRect.contains(x, y)) return btnReopenReport
        }
        return null
    }

    fun drawnActions(): List<DrawnAction> {
        if (!isVisible) return emptyList()
        val list = ArrayList<DrawnAction>(6)
        if (surrenderConfirmOpen) {
            list += DrawnAction("cancel-surrender", btnCancelSurrender, UiStrings.get("surrender.cancel", language), enabled = true)
            list += DrawnAction("confirm-surrender", btnConfirmSurrender, UiStrings.get("surrender.confirm", language), enabled = true)
        } else if (phase == SettlementOverlayPhase.EXPANDED) {
            list += DrawnAction("settlement-spectate", btnSpectate, UiStrings.get("settlement.spectate", language), enabled = true)
            if (exportRecording != null) list += DrawnAction("settlement-export", btnExport, UiStrings.get(exportKey, language), enabled = true)
            list += DrawnAction("settlement-restart", btnRestart, UiStrings.get("settlement.restart", language), enabled = true)
            list += DrawnAction("settlement-lobby", btnBackToLobby, UiStrings.get("settlement.backToLobby", language), enabled = true)
        } else if (phase == SettlementOverlayPhase.COLLAPSED) {
            list += DrawnAction("settlement-reopen", btnReopenReport, UiStrings.get("settlement.reopen", language), enabled = true)
        }
        return list
    }

    private fun syncHitActors() {
        isVisible = activeSession != null && (surrenderConfirmOpen || phase != SettlementOverlayPhase.HIDDEN)
        btnSpectate.disable()
        btnExport.disable()
        btnRestart.disable()
        btnBackToLobby.disable()
        btnReopenReport.disable()
        btnCancelSurrender.disable()
        btnConfirmSurrender.disable()

        if (activeSession == null) {
            modalBlocker.touchable = Touchable.disabled
            return
        }

        if (surrenderConfirmOpen) {
            modalBlocker.setBounds(0f, 0f, stageW, stageH)
            modalBlocker.touchable = Touchable.enabled
            val card = computeSurrenderCardRect()
            val btnW = 112f
            val btnH = 36f
            val by = card.y + 18f
            val rightX = card.x + card.width - 22f
            btnConfirmSurrender.setActiveBounds(rightX - btnW, by, btnW, btnH)
            btnCancelSurrender.setActiveBounds(rightX - btnW * 2f - 10f, by, btnW, btnH)
            return
        }

        when (phase) {
            SettlementOverlayPhase.HIDDEN -> {
                modalBlocker.touchable = Touchable.disabled
            }
            SettlementOverlayPhase.BANNER -> {
                modalBlocker.setBounds(0f, 0f, stageW, stageH)
                modalBlocker.touchable = Touchable.enabled
            }
            SettlementOverlayPhase.EXPANDED -> {
                modalBlocker.setBounds(0f, 0f, stageW, stageH)
                modalBlocker.touchable = Touchable.enabled
                val sheet = computeReportSheetRect()
                val footY = sheet.y + (FOOT_H - FOOT_BTN_H) * 0.5f
                val cell = ((sheet.width - 70f) / 4f).coerceAtMost(132f)
                btnSpectate.setActiveBounds(sheet.x + 20f, footY, cell, FOOT_BTN_H)
                if (exportRecording != null) btnExport.setActiveBounds(sheet.x + 30f + cell, footY, cell, FOOT_BTN_H)
                val lobbyW = cell
                val restartW = cell
                val rightEdge = sheet.x + sheet.width - 20f
                btnBackToLobby.setActiveBounds(rightEdge - lobbyW, footY, lobbyW, FOOT_BTN_H)
                btnRestart.setActiveBounds(rightEdge - lobbyW - 10f - restartW, footY, restartW, FOOT_BTN_H)
            }
            SettlementOverlayPhase.COLLAPSED -> {
                modalBlocker.touchable = Touchable.disabled
                val bar = computeCollapsedBarRect()
                val btnW = 86f
                val btnH = 26f
                btnReopenReport.setActiveBounds(bar.x + bar.width - btnW - 5f, bar.y + (bar.height - btnH) * 0.5f, btnW, btnH)
            }
        }
    }

    /**
     * Draws collapsed pill in normal Stage order; draws full-canvas highest-layer modal scrim,
     * 2s end banner, 8-column report sheet, or surrender confirmation when called from
     * `InGameMatchScreen.renderModalLayerAndEndFrame` ABOVE all HUD sidebars and system bars.
     */
    override fun draw(batch: Batch, parentAlpha: Float) {
        if (!isVisible || phase != SettlementOverlayPhase.COLLAPSED || surrenderConfirmOpen) return
        val session = activeSession ?: return
        val outcome = session.matchOutcome ?: return
        val white = skin.getRegion("white")
        val orig = batch.packedColor
        drawCollapsedBar(batch, white, session, outcome, parentAlpha)
        batch.packedColor = orig
    }

    fun drawHighestModalLayer(batch: Batch, parentAlpha: Float) {
        val session = activeSession ?: return
        if (!surrenderConfirmOpen && phase != SettlementOverlayPhase.BANNER && phase != SettlementOverlayPhase.EXPANDED) return
        val white = skin.getRegion("white")
        val orig = batch.packedColor

        fillRect(batch, white, 0f, 0f, stageW, stageH, outGame.modalScrim, parentAlpha)
        if (surrenderConfirmOpen) {
            drawSurrenderDialog(batch, white, parentAlpha)
        } else {
            val outcome = session.matchOutcome
            if (outcome != null) {
                when (phase) {
                    SettlementOverlayPhase.BANNER -> drawEndBanner(batch, white, session, outcome, parentAlpha)
                    SettlementOverlayPhase.EXPANDED -> drawReportSheet(batch, white, session, outcome, parentAlpha)
                    else -> Unit
                }
            }
        }
        batch.packedColor = orig
    }

    private fun drawSurrenderDialog(batch: Batch, white: TextureRegion, alpha: Float) {
        val card = computeSurrenderCardRect()
        fillRect(batch, white, card.x, card.y, card.width, card.height, colors.solid, alpha)
        strokeRect(batch, white, card.x, card.y, card.width, card.height, outGame.dangerBorder, alpha)
        fillRect(batch, white, card.x, card.y + card.height - 4f, card.width, 4f, colors.foe, alpha)

        drawTextLeft(
            batch, headerFont(), UiStrings.get("surrender.title", language),
            card.x + 22f, card.y + card.height - 34f, outGame.textStrong, alpha,
        )
        drawTextLeft(
            batch, bodyFont(), UiStrings.get("surrender.desc", language),
            card.x + 22f, card.y + card.height * 0.50f, colors.descText, alpha,
        )

        drawStandardButton(batch, white, btnCancelSurrender, UiStrings.get("surrender.cancel", language), primary = false, danger = false, alpha = alpha)
        drawStandardButton(batch, white, btnConfirmSurrender, UiStrings.get("surrender.confirm", language), primary = false, danger = true, alpha = alpha)
    }

    private fun drawEndBanner(
        batch: Batch,
        white: TextureRegion,
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
        alpha: Float,
    ) {
        val tone = resolveTone(session, outcome)
        val title = bannerTitle(session, outcome, tone, language)
        val bandH = 184f
        val bandY = (stageH - bandH) * 0.5f

        // 100% opaque solid banner surface (Demo --bn-bg, UI Supplement §9.1) so underlying HUD/fence never ghosts through
        fillRect(batch, white, 0f, bandY, stageW, bandH, colors.solid, alpha)
        val topBorderColor = when (tone) {
            SettlementBannerTone.VICTORY -> colors.bone
            SettlementBannerTone.DEFEAT -> colors.foe
            SettlementBannerTone.DRAW, SettlementBannerTone.SPECTATOR_END -> colors.line
            SettlementBannerTone.ELIMINATED -> colors.amber
        }
        fillRect(batch, white, 0f, bandY + bandH - 3f, stageW, 3f, topBorderColor, alpha)
        fillRect(batch, white, 0f, bandY, stageW, 1f, colors.line, alpha)

        // Constructivist top & bottom ruler ticks (Demo .bn-band .ruler)
        var rx = 16f
        var idx = 0
        while (rx < stageW - 8f) {
            val major = idx % 5 == 0
            val tickH = if (major) 7f else 4f
            fillRect(batch, white, rx, bandY + bandH - 3f - tickH, 1f, tickH, outGame.rulerMajor, alpha)
            fillRect(batch, white, rx, bandY + 3f, 1f, tickH, outGame.rulerMajor, alpha)
            rx += 16f
            idx++
        }

        // Large hero title (scaled cleanly with hero/display font, clamping long spectator winner labels to stage width)
        val heroF = heroFont()
        val prevScaleX = heroF.data.scaleX
        val prevScaleY = heroF.data.scaleY
        val baseMul = when {
            title.length > 10 -> 1.15f
            title.length > 4 -> 1.55f
            else -> 2.15f
        }
        val rawTitleW = drawPrimitives.measureWidth(heroF, title).coerceAtLeast(1f)
        val maxFitMul = ((stageW - 64f).coerceAtLeast(240f) / rawTitleW).coerceAtLeast(0.7f)
        val mul = minOf(baseMul, maxFitMul)
        heroF.data.setScale(prevScaleX * mul, prevScaleY * mul)
        try {
            drawTextCenter(batch, heroF, title, stageW * 0.5f, bandY + bandH * 0.52f, outGame.textStrong, alpha)
        } finally {
            heroF.data.setScale(prevScaleX, prevScaleY)
        }

        // Bottom 3px rust progress bar
        val progress = (bannerElapsedSec / BANNER_DURATION_SEC).coerceIn(0f, 1f)
        fillRect(batch, white, 0f, bandY, stageW * progress, 3f, colors.rust, alpha)
    }

    private fun drawReportSheet(
        batch: Batch,
        white: TextureRegion,
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
        alpha: Float,
    ) {
        val sheet = computeReportSheetRect()
        fillRect(batch, white, sheet.x, sheet.y, sheet.width, sheet.height, colors.solid, alpha)
        strokeRect(batch, white, sheet.x, sheet.y, sheet.width, sheet.height, colors.line, alpha)

        val tone = resolveTone(session, outcome)
        val title = reportSheetTitle(session, outcome, tone, language)
        val headY = sheet.y + sheet.height - HEAD_H
        fillRect(batch, white, sheet.x + 1f, headY, sheet.width - 2f, HEAD_H - 1f, outGame.railSolid, alpha)
        fillRect(batch, white, sheet.x + 1f, headY, sheet.width - 2f, 1f, colors.line, alpha)

        val headCy = headY + HEAD_H * 0.5f
        val hFont = headerFont()
        val titleW = drawPrimitives.measureWidth(hFont, title)
        val titleColor = when (tone) {
            SettlementBannerTone.VICTORY -> outGame.textStrong
            SettlementBannerTone.DEFEAT -> colors.foe
            SettlementBannerTone.ELIMINATED -> colors.amber
            SettlementBannerTone.DRAW, SettlementBannerTone.SPECTATOR_END -> outGame.textStrong
        }
        drawTextLeft(batch, hFont, title, sheet.x + 22f, headCy, titleColor, alpha)
        if (mapDisplayName.isNotBlank()) {
            drawTextLeft(
                batch, bodyFont(), ellipsize(bodyFont(), mapDisplayName, 260f),
                sheet.x + 22f + titleW + 16f, headCy - 1f, colors.dim, alpha,
            )
        }
        val durationSec = ((outcome.finishedAtTime ?: session.observation.simulationTime).coerceAtLeast(0.0)).toLong()
        val durStr = HudFormatters.formatClockMmSs(durationSec)
        drawTextRight(batch, creditsFont(), durStr, sheet.x + sheet.width - 22f, headCy, colors.text, alpha)

        // 8-column table (Demo table.rtbl)
        val padX = 20f
        val tableLeft = sheet.x + padX
        val tableW = sheet.width - padX * 2f
        val cols = computeColumnStops(tableLeft, tableW)

        var cy = headY - 6f - TH_H * 0.5f
        val sFont = smallFont()
        drawTextLeft(batch, sFont, UiStrings.get("settlement.col.player", language), cols[0].first + 6f, cy, colors.dim, alpha)
        drawTextLeft(batch, sFont, UiStrings.get("settlement.col.team", language), cols[1].first + 4f, cy, colors.dim, alpha)
        drawTextLeft(batch, sFont, UiStrings.get("settlement.col.status", language), cols[2].first + 4f, cy, colors.dim, alpha)
        drawTextRight(batch, sFont, UiStrings.get("settlement.col.produced", language), cols[3].second - 4f, cy, colors.dim, alpha)
        drawTextRight(batch, sFont, UiStrings.get("settlement.col.built", language), cols[4].second - 4f, cy, colors.dim, alpha)
        drawTextRight(batch, sFont, UiStrings.get("settlement.col.killed", language), cols[5].second - 4f, cy, colors.dim, alpha)
        drawTextRight(batch, sFont, UiStrings.get("settlement.col.lost", language), cols[6].second - 4f, cy, colors.dim, alpha)
        drawTextRight(batch, sFont, UiStrings.get("settlement.col.income", language), cols[7].second - 4f, cy, colors.dim, alpha)
        fillRect(batch, white, tableLeft, headY - 6f - TH_H, tableW, 1f, colors.line, alpha)

        val stats = outcome.playerStats
        val roundedIncomeByPlayer = stats.associate { it.playerId to it.totalIncomeCredits.roundToLong() }
        val maxScroll = (stats.size - MAX_VISIBLE_SEAT_ROWS).coerceAtLeast(0)
        val startIdx = rowScrollIndex.coerceIn(0, maxScroll)
        val visibleStats = stats.subList(startIdx, minOf(stats.size, startIdx + MAX_VISIBLE_SEAT_ROWS))

        var rowTop = headY - 6f - TH_H
        for (st in visibleStats) {
            val rowBottom = rowTop - ROW_H
            val rowCy = rowBottom + ROW_H * 0.5f
            val isLocal = !session.isAllAiSpectator && st.playerId == session.localPlayerId
            if (isLocal) {
                fillRect(batch, white, tableLeft, rowBottom, tableW, ROW_H, outGame.selfRowBg, alpha)
                val barAccent = if (colors.solid.r > 0.5f) colors.rust else colors.bone
                fillRect(batch, white, tableLeft, rowBottom, 3f, ROW_H, barAccent, alpha)
            }
            fillRect(batch, white, tableLeft, rowBottom, tableW, 1f, colors.hair, alpha)

            // Col 0: Swatch + Player display name in strong primary text (never tinted with player color)
            val swatchCol = session.renderResources.playerColor(st.playerId)
            val swSz = 10f
            val swX = cols[0].first + 8f
            val swY = rowCy - swSz * 0.5f
            fillRect(batch, white, swX, swY, swSz, swSz, swatchCol, alpha)
            strokeRect(batch, white, swX, swY, swSz, swSz, colors.line, alpha * 0.7f)
            val pName = ellipsize(bodyFont(), session.playerDisplayName(st.playerId, language), (cols[0].second - swX - swSz - 10f).coerceAtLeast(36f))
            drawTextLeft(batch, bodyFont(), pName, swX + swSz + 7f, rowCy, outGame.textStrong, alpha)

            // Col 1: Team
            val teamLabel = formatTeamLabel(st, language)
            drawTextLeft(batch, bodyFont(), teamLabel, cols[1].first + 4f, rowCy, colors.text, alpha)

            // Col 2: Status
            val (statusText, statusCol) = formatPlayerStatus(session, st, language)
            drawTextLeft(batch, bodyFont(), statusText, cols[2].first + 4f, rowCy, statusCol, alpha)

            // Cols 3..7: Numeric stats
            val mFont = monoFont()
            drawTextRight(batch, mFont, formatInt(st.unitsProduced), cols[3].second - 4f, rowCy, colors.text, alpha)
            drawTextRight(batch, mFont, formatInt(st.buildingsConstructed), cols[4].second - 4f, rowCy, colors.text, alpha)
            drawTextRight(batch, mFont, formatInt(st.unitsKilled), cols[5].second - 4f, rowCy, colors.text, alpha)
            drawTextRight(batch, mFont, formatInt(st.unitsLost), cols[6].second - 4f, rowCy, colors.text, alpha)
            val rowRoundedIncome = roundedIncomeByPlayer[st.playerId] ?: st.totalIncomeCredits.roundToLong()
            drawTextRight(batch, mFont, "$${formatLong(rowRoundedIncome)}", cols[7].second - 4f, rowCy, colors.text, alpha)

            rowTop = rowBottom
        }

        // Summary ("合计") row across all participating seats (sums rounded display integers so rows + total match 100%)
        val sumBottom = rowTop - SUM_ROW_H
        val sumCy = sumBottom + SUM_ROW_H * 0.5f
        drawTextLeft(batch, smallFont(), UiStrings.get("settlement.total", language), cols[0].first + 8f, sumCy, colors.dim, alpha)
        val mFont = monoFont()
        drawTextRight(batch, mFont, formatInt(stats.sumOf { it.unitsProduced }), cols[3].second - 4f, sumCy, colors.dim, alpha)
        drawTextRight(batch, mFont, formatInt(stats.sumOf { it.buildingsConstructed }), cols[4].second - 4f, sumCy, colors.dim, alpha)
        drawTextRight(batch, mFont, formatInt(stats.sumOf { it.unitsKilled }), cols[5].second - 4f, sumCy, colors.dim, alpha)
        drawTextRight(batch, mFont, formatInt(stats.sumOf { it.unitsLost }), cols[6].second - 4f, sumCy, colors.dim, alpha)
        drawTextRight(batch, mFont, "$${formatLong(roundedIncomeByPlayer.values.sum())}", cols[7].second - 4f, sumCy, colors.dim, alpha)

        // Footer with 3 exits
        fillRect(batch, white, sheet.x + 1f, sheet.y + 1f, sheet.width - 2f, FOOT_H - 1f, outGame.railSolid, alpha)
        fillRect(batch, white, sheet.x + 1f, sheet.y + FOOT_H, sheet.width - 2f, 1f, colors.line, alpha)
        drawStandardButton(batch, white, btnSpectate, UiStrings.get("settlement.spectate", language), primary = false, danger = false, alpha = alpha)
        if (exportRecording != null) drawStandardButton(batch, white, btnExport, UiStrings.get(exportKey, language), false, false, alpha)
        drawStandardButton(batch, white, btnRestart, UiStrings.get("settlement.restart", language), primary = false, danger = false, alpha = alpha)
        drawStandardButton(batch, white, btnBackToLobby, UiStrings.get("settlement.backToLobby", language), primary = true, danger = false, alpha = alpha)
    }

    private fun drawCollapsedBar(
        batch: Batch,
        white: TextureRegion,
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
        alpha: Float,
    ) {
        val bar = computeCollapsedBarRect()
        fillRect(batch, white, bar.x, bar.y, bar.width, bar.height, colors.rail, alpha)
        strokeRect(batch, white, bar.x, bar.y, bar.width, bar.height, colors.line, alpha)

        val tone = resolveTone(session, outcome)
        val title = reportSheetTitle(session, outcome, tone, language)
        val toneCol = when (tone) {
            SettlementBannerTone.VICTORY -> outGame.ally
            SettlementBannerTone.DEFEAT -> colors.foe
            SettlementBannerTone.ELIMINATED -> colors.amber
            SettlementBannerTone.DRAW, SettlementBannerTone.SPECTATOR_END -> colors.text
        }
        drawTextLeft(batch, commandFont(), title, bar.x + 12f, bar.y + bar.height * 0.5f, toneCol, alpha)
        drawStandardButton(batch, white, btnReopenReport, UiStrings.get("settlement.reopen", language), primary = false, danger = false, alpha = alpha)
    }

    private fun drawStandardButton(
        batch: Batch,
        white: TextureRegion,
        actor: ModalButtonActor,
        label: String,
        primary: Boolean,
        danger: Boolean,
        alpha: Float,
    ) {
        val bg = when {
            danger -> if (actor.hovered) outGame.dangerHoverBg else outGame.dangerBg
            primary -> if (actor.hovered) outGame.primaryBgHover else outGame.primaryBg
            else -> if (actor.hovered) colors.cellHover else colors.cell
        }
        val fg = when {
            danger -> if (actor.hovered) outGame.dangerHoverFg else outGame.dangerFg
            primary -> outGame.primaryFg
            else -> colors.text
        }
        val border = when {
            danger -> outGame.dangerBorder
            primary -> outGame.primaryBg
            else -> colors.line
        }
        fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, bg, alpha)
        strokeRect(batch, white, actor.x, actor.y, actor.width, actor.height, border, alpha)
        drawTextCenter(batch, commandFont(), label, actor.x + actor.width * 0.5f, actor.y + actor.height * 0.5f, fg, alpha)
    }

    private fun computeReportSheetRect(): Rectangle {
        val statsCount = (activeSession?.matchOutcome?.playerStats?.size ?: 2).coerceIn(1, MAX_VISIBLE_SEAT_ROWS)
        val w = 900f.coerceAtMost((stageW - 36f).coerceAtLeast(480f))
        val h = HEAD_H + 6f + TH_H + statsCount * ROW_H + SUM_ROW_H + 8f + FOOT_H
        val x = (stageW - w) * 0.5f
        val y = ((stageH - h) * 0.5f).coerceAtLeast(12f)
        return Rectangle(x, y, w, h)
    }

    private fun computeSurrenderCardRect(): Rectangle {
        val w = 440f.coerceAtMost((stageW - 40f).coerceAtLeast(280f))
        val h = 158f
        return Rectangle((stageW - w) * 0.5f, (stageH - h) * 0.5f, w, h)
    }

    private fun computeCollapsedBarRect(): Rectangle {
        val outcome = activeSession?.matchOutcome
        val title = if (activeSession != null && outcome != null) {
            reportSheetTitle(activeSession!!, outcome, resolveTone(activeSession!!, outcome), language)
        } else ""
        val titleWidth = drawPrimitives.measureWidth(commandFont(), title)
        val w = (12f + titleWidth + 12f + 86f + 6f).coerceAtLeast(156f)
        val h = 34f
        val y = (systemBarBottomY - 6f - h).coerceAtLeast(40f)
        return Rectangle(UiTokens.SCREEN_MARGIN, y, w, h)
    }

    /** Returns bottom Y of the collapsed bar when visible so top-left notices shift cleanly below it. */
    val collapsedBarBottomY: Float?
        get() = if (isVisible && phase == SettlementOverlayPhase.COLLAPSED && !surrenderConfirmOpen) {
            computeCollapsedBarRect().y
        } else null

    private fun computeColumnStops(left: Float, totalW: Float): List<Pair<Float, Float>> {
        val weights = floatArrayOf(0.21f, 0.10f, 0.12f, 0.10f, 0.10f, 0.10f, 0.10f, 0.17f)
        val out = ArrayList<Pair<Float, Float>>(8)
        var cx = left
        for (w in weights) {
            val cw = totalW * w
            out += cx to (cx + cw)
            cx += cw
        }
        return out
    }

    internal fun resolveTone(session: SandboxSession, outcome: MatchOutcomeObservation): SettlementBannerTone {
        if (session.isAllAiSpectator) {
            return when (outcome.kind) {
                MatchOutcomeKind.DRAW -> SettlementBannerTone.DRAW
                MatchOutcomeKind.TEAM_VICTORY -> SettlementBannerTone.SPECTATOR_END
                MatchOutcomeKind.ONGOING -> SettlementBannerTone.SPECTATOR_END
            }
        }
        if (!outcome.isFinished) return SettlementBannerTone.ELIMINATED
        return when (outcome.kind) {
            MatchOutcomeKind.DRAW -> SettlementBannerTone.DRAW
            MatchOutcomeKind.TEAM_VICTORY -> {
                if (session.localPlayerId in outcome.winningPlayerIds) SettlementBannerTone.VICTORY
                else SettlementBannerTone.DEFEAT
            }
            MatchOutcomeKind.ONGOING -> SettlementBannerTone.ELIMINATED
        }
    }

    internal fun bannerTitle(
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
        tone: SettlementBannerTone,
        lang: UiLanguage,
    ): String = when (tone) {
        SettlementBannerTone.VICTORY -> UiStrings.get("settlement.victory", lang)
        SettlementBannerTone.DEFEAT -> UiStrings.get("settlement.defeat", lang)
        SettlementBannerTone.DRAW -> if (session.isAllAiSpectator) {
            UiStrings.get("settlement.spectatorDraw", lang)
        } else {
            UiStrings.get("settlement.draw", lang)
        }
        SettlementBannerTone.ELIMINATED -> UiStrings.get("settlement.eliminatedTitle", lang)
        SettlementBannerTone.SPECTATOR_END -> formatSpectatorEndTitle(session, outcome, lang)
    }

    /**
     * Report sheet & collapsed pill header:
     * - Human match: `胜利 / 失败 / 平局`, and mid-match teammate-still-fighting elimination displays `已淘汰` (never `失败`, `ENG-P025-005`).
     * - All-AI spectator: neutral `对局结束 · 队伍 X 获胜 / 平局` (never `胜利 / 失败`).
     */
    internal fun reportSheetTitle(
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
        tone: SettlementBannerTone,
        lang: UiLanguage,
    ): String = when (tone) {
        SettlementBannerTone.VICTORY -> UiStrings.get("settlement.victory", lang)
        SettlementBannerTone.DEFEAT -> UiStrings.get("settlement.defeat", lang)
        SettlementBannerTone.ELIMINATED -> UiStrings.get("settlement.eliminatedTitle", lang)
        SettlementBannerTone.DRAW -> if (session.isAllAiSpectator) {
            UiStrings.get("settlement.spectatorDraw", lang)
        } else {
            UiStrings.get("settlement.draw", lang)
        }
        SettlementBannerTone.SPECTATOR_END -> formatSpectatorEndTitle(session, outcome, lang)
    }

    internal fun formatSpectatorEndTitle(
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
        lang: UiLanguage,
    ): String {
        if (outcome.kind == MatchOutcomeKind.DRAW) {
            return UiStrings.get("settlement.spectatorDraw", lang)
        }
        val winners = outcome.playerStats.filter { it.playerId in outcome.winningPlayerIds }
        val teamStats = winners.firstOrNull { !it.teamId.isNullOrBlank() }
        if (outcome.winningTeamId != null && teamStats != null) {
            val teamLabel = formatTeamLabel(teamStats, lang)
            return UiStrings.format("settlement.spectatorWinnerTeam", "TEAM" to teamLabel, language = lang)
        }
        val firstWinnerId = outcome.winningPlayerIds.firstOrNull()
        if (firstWinnerId != null) {
            val pName = session.playerDisplayName(firstWinnerId, lang)
            return UiStrings.format("settlement.spectatorWinnerPlayer", "PLAYER" to pName, language = lang)
        }
        return UiStrings.get("settlement.matchEnded", lang)
    }

    internal fun formatTeamLabel(st: PlayerMatchStats, lang: UiLanguage): String {
        val raw = st.teamId?.trim()?.takeIf { it.isNotEmpty() } ?: return UiStrings.get("settlement.ffa", lang)
        val stripped = when {
            raw.startsWith("team-", ignoreCase = true) -> raw.substring(5).trim()
            raw.startsWith("team_", ignoreCase = true) -> raw.substring(5).trim()
            raw.startsWith("team", ignoreCase = true) && raw.length > 4 -> raw.substring(4).trim()
            else -> raw
        }.ifEmpty { raw }
        val digits = stripped.toIntOrNull() ?: raw.filter { it.isDigit() }.toIntOrNull()
        if (digits != null) {
            val letter = ('A'.code + ((digits - 1).coerceIn(0, 25))).toChar()
            return letter.toString()
        }
        return stripped.uppercase(java.util.Locale.ROOT)
    }

    /** UI Supplement §9.3 & `ENG-P025-005`: status column strictly uses `作战中` / `已淘汰`; all-AI spectator uses neutral color. */
    internal fun formatPlayerStatus(
        session: SandboxSession,
        st: PlayerMatchStats,
        lang: UiLanguage,
    ): Pair<String, Color> {
        if (st.status == MatchPlayerStatus.ELIMINATED) {
            return UiStrings.get("settlement.status.eliminated", lang) to colors.dim
        }
        val col = when {
            session.isAllAiSpectator -> colors.text
            session.isAlliedPlayer(st.playerId) -> outGame.ally
            else -> colors.foe
        }
        return UiStrings.get("settlement.status.active", lang) to col
    }

    private fun formatInt(v: Int): String = HudFormatters.formatGroupedInt(v)
    private fun formatLong(v: Long): String = HudFormatters.formatGroupedLong(v)

    private fun heroFont(): BitmapFont = fontsProvider()?.title ?: fallbackFontProvider()
    private fun headerFont(): BitmapFont = fontsProvider()?.title ?: fallbackFontProvider()
    private fun commandFont(): BitmapFont = fontsProvider()?.command ?: fallbackFontProvider()
    private fun bodyFont(): BitmapFont = fontsProvider()?.body ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()
    private fun monoFont(): BitmapFont = fontsProvider()?.countMono ?: fallbackFontProvider()
    private fun creditsFont(): BitmapFont = fontsProvider()?.creditsMono ?: fallbackFontProvider()

    private fun ellipsize(font: BitmapFont, text: String, maxW: Float): String =
        drawPrimitives.ellipsize(font, text, maxW)

    private fun fillRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, col: Color, alpha: Float) =
        drawPrimitives.fillRect(batch, white, x, y, w, h, col, alpha)

    private fun strokeRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, col: Color, alpha: Float) =
        drawPrimitives.strokeRect(batch, white, x, y, w, h, col, alpha)

    private fun drawTextLeft(batch: Batch, font: BitmapFont, text: String, x: Float, centerY: Float, col: Color, alpha: Float) {
        drawPrimitives.drawTextLeft(batch, font, text, x, centerY, col, alpha)
    }

    private fun drawTextRight(batch: Batch, font: BitmapFont, text: String, rightX: Float, centerY: Float, col: Color, alpha: Float) {
        drawPrimitives.drawTextRight(batch, font, text, rightX, centerY, col, alpha)
    }

    private fun drawTextCenter(batch: Batch, font: BitmapFont, text: String, centerX: Float, centerY: Float, col: Color, alpha: Float) {
        drawPrimitives.drawTextCenter(batch, font, text, centerX, centerY, col, alpha)
    }

    private class ModalButtonActor(private val onClick: () -> Unit) : Actor() {
        var hovered: Boolean = false
            private set

        init {
            touchable = Touchable.disabled
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean =
                    pointer == 0 && button == Input.Buttons.LEFT

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer == 0 && button == Input.Buttons.LEFT && x in 0f..width && y in 0f..height && !event.isTouchFocusCancel) {
                        onClick()
                    }
                }

                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }
            })
        }

        fun setActiveBounds(x: Float, y: Float, w: Float, h: Float) {
            isVisible = true
            setBounds(x, y, w, h)
            touchable = Touchable.enabled
        }

        fun disable() {
            hovered = false
            isVisible = false
            touchable = Touchable.disabled
            setBounds(0f, 0f, 0f, 0f)
        }
    }

    companion object {
        const val BANNER_DURATION_SEC: Float = 2.0f
        const val MAX_VISIBLE_SEAT_ROWS: Int = 6
        private const val HEAD_H: Float = 54f
        private const val TH_H: Float = 28f
        private const val ROW_H: Float = 38f
        private const val SUM_ROW_H: Float = 32f
        private const val FOOT_H: Float = 52f
        private const val FOOT_BTN_H: Float = 34f

        /** Maps rising-edge settlement banner tones to `#32/#35/#36` client cues (`UI-P005-001` §3.2). */
        fun audioCueForBannerTone(tone: SettlementBannerTone): ClientUiSoundCue = when (tone) {
            SettlementBannerTone.VICTORY -> ClientUiSoundCue.UI_MATCH_VICTORY
            SettlementBannerTone.DEFEAT, SettlementBannerTone.ELIMINATED -> ClientUiSoundCue.UI_MATCH_DEFEAT
            SettlementBannerTone.SPECTATOR_END, SettlementBannerTone.DRAW -> ClientUiSoundCue.UI_MODAL_OPEN
        }
    }
}
