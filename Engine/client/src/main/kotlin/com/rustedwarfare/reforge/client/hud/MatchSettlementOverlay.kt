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
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.sim.MatchOutcomeObservation
import com.rustedwarfare.reforge.core.sim.PlayerMatchStats
import kotlin.math.roundToLong

/**
 * Highest-modal-layer match end banner (~2.0s), 8-column settlement report sheet (with optional
 * direct "Watch Replay" button for recorded matches), collapsed top-left spectate pill, and
 * surrender confirmation dialog (`ENG-P018-007` / `ENG-P041-001`).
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
    var activeTab: SettlementReportTab = SettlementReportTab.SUMMARY
        private set
    var bannerElapsedSec: Float = 0f
        private set
    var surrenderConfirmOpen: Boolean = false
        private set

    val currentBannerTone: SettlementBannerTone?
        get() {
            if (phase != SettlementOverlayPhase.BANNER && phase != SettlementOverlayPhase.EXPANDED) return null
            val s = activeSession ?: return null
            val outcome = s.matchOutcome ?: return null
            return resolveTone(s, outcome)
        }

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
        timelineChartPanel.cancelActivePresses()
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

    private val btnSpectate = SettlementModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_MODAL_CLOSE)
        collapseToSpectate()
    }
    var onWatchReplay: (() -> Unit)? = null
    private val btnWatchReplay = SettlementModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_CLICK)
        onWatchReplay?.invoke()
    }
    var exportRecording: (() -> Boolean)? = null
    private var exportKey = "replay.export"
    private val btnExport = SettlementModalButtonActor {
        exportKey = if (exportRecording?.invoke() == true) "replay.done" else "replay.failed"
    }
    private val btnRestart = SettlementModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_CLICK)
        onRestartMatch()
    }
    private val btnBackToLobby = SettlementModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_CLICK)
        onReturnToLobby()
    }
    private val btnReopenReport = SettlementModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_MODAL_OPEN)
        reopenExpanded()
    }
    private val btnCancelSurrender = SettlementModalButtonActor {
        emitUiSound(ClientUiSoundCue.UI_MODAL_CLOSE)
        closeSurrenderConfirm()
    }
    private val btnConfirmSurrender = SettlementModalButtonActor {
        surrenderConfirmOpen = false
        syncHitActors()
        onConfirmSurrender()
    }
    private val btnTabSummary = SettlementModalButtonActor {
        if (activeTab != SettlementReportTab.SUMMARY) {
            emitUiSound(ClientUiSoundCue.UI_TAB_SWITCH)
            selectReportTab(SettlementReportTab.SUMMARY)
        }
    }
    private val btnTabTimeline = SettlementModalButtonActor {
        if (activeTab != SettlementReportTab.TIMELINE && hasTimelineSamples()) {
            emitUiSound(ClientUiSoundCue.UI_TAB_SWITCH)
            selectReportTab(SettlementReportTab.TIMELINE)
        }
    }
    internal val timelineChartPanel = MatchTimelineChartPanel(
        skin = skin,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        themeProvider = themeProvider,
        embedded = true,
    )

    init {
        isTransform = false
        touchable = Touchable.childrenOnly
        addActor(modalBlocker)
        addActor(btnTabSummary)
        addActor(btnTabTimeline)
        addActor(timelineChartPanel)
        addActor(btnSpectate)
        addActor(btnWatchReplay)
        addActor(btnExport)
        addActor(btnRestart)
        addActor(btnBackToLobby)
        addActor(btnReopenReport)
        addActor(btnCancelSurrender)
        addActor(btnConfirmSurrender)
    }

    private fun hasTimelineSamples(): Boolean =
        activeSession?.hasMatchTimelineSamples() == true

    fun selectReportTab(tab: SettlementReportTab) {
        activeTab = if (tab == SettlementReportTab.TIMELINE && !hasTimelineSamples()) {
            SettlementReportTab.SUMMARY
        } else {
            tab
        }
        syncHitActors()
    }

    val blocksBattlefieldInput: Boolean
        get() = surrenderConfirmOpen || phase == SettlementOverlayPhase.BANNER || phase == SettlementOverlayPhase.EXPANDED

    private fun canShowWatchReplayButton(): Boolean {
        val cur = activeSession ?: return false
        return onWatchReplay != null && !cur.isReplaySession && cur.matchOutcome?.isFinished == true
    }

    fun reset() {
        exportKey = "replay.export"
        cancelActivePresses()
        phase = SettlementOverlayPhase.HIDDEN
        activeTab = SettlementReportTab.SUMMARY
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
        if (session == null || !session.isOpen || session.isReplaySession) {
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
        isVisible = session != null && !session.isReplaySession && (surrenderConfirmOpen || phase != SettlementOverlayPhase.HIDDEN)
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
        val list = ArrayList<DrawnAction>(7)
        if (surrenderConfirmOpen) {
            list += DrawnAction("cancel-surrender", btnCancelSurrender, UiStrings.get("surrender.cancel", language), enabled = true)
            list += DrawnAction("confirm-surrender", btnConfirmSurrender, UiStrings.get("surrender.confirm", language), enabled = true)
        } else if (phase == SettlementOverlayPhase.EXPANDED) {
            if (hasTimelineSamples()) {
                list += DrawnAction("settlement-tab-summary", btnTabSummary, UiStrings.get("settlement.tab.summary", language), enabled = true)
                list += DrawnAction("settlement-tab-timeline", btnTabTimeline, UiStrings.get("settlement.tab.timeline", language), enabled = true)
            }
            if (activeTab == SettlementReportTab.TIMELINE) {
                list += timelineChartPanel.drawnActions()
            }
            list += DrawnAction("settlement-spectate", btnSpectate, UiStrings.get("settlement.spectate", language), enabled = true)
            if (canShowWatchReplayButton()) {
                list += DrawnAction("settlement-watch-replay", btnWatchReplay, UiStrings.get("settlement.watchReplay", language), enabled = true)
            }
            if (exportRecording != null) list += DrawnAction("settlement-export", btnExport, UiStrings.get(exportKey, language), enabled = true)
            list += DrawnAction("settlement-restart", btnRestart, UiStrings.get("settlement.restart", language), enabled = true)
            list += DrawnAction("settlement-lobby", btnBackToLobby, UiStrings.get("settlement.backToLobby", language), enabled = true)
        } else if (phase == SettlementOverlayPhase.COLLAPSED) {
            list += DrawnAction("settlement-reopen", btnReopenReport, UiStrings.get("settlement.reopen", language), enabled = true)
        }
        return list
    }

    private fun syncHitActors() {
        isVisible = activeSession != null && activeSession?.isReplaySession != true &&
            (surrenderConfirmOpen || phase != SettlementOverlayPhase.HIDDEN)
        btnSpectate.disable()
        btnWatchReplay.disable()
        btnExport.disable()
        btnRestart.disable()
        btnBackToLobby.disable()
        btnReopenReport.disable()
        btnCancelSurrender.disable()
        btnConfirmSurrender.disable()
        btnTabSummary.disable()
        btnTabTimeline.disable()
        val keepTimelineVisible = !surrenderConfirmOpen &&
            phase == SettlementOverlayPhase.EXPANDED &&
            activeTab == SettlementReportTab.TIMELINE &&
            hasTimelineSamples()
        if (!keepTimelineVisible) {
            timelineChartPanel.updateEmbedded(false, Rectangle(), null, language)
        }

        if (activeSession == null || activeSession?.isReplaySession == true) {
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
                val hasTimeline = hasTimelineSamples()
                if (!hasTimeline && activeTab == SettlementReportTab.TIMELINE) {
                    activeTab = SettlementReportTab.SUMMARY
                }
                val sheet = computeReportSheetRect()
                if (hasTimeline) {
                    val headY = sheet.y + sheet.height - HEAD_H
                    val tabW = 92f
                    val tabH = 26f
                    val tabY = headY + (HEAD_H - tabH) * 0.5f
                    val rightLimit = sheet.x + sheet.width - 94f
                    btnTabTimeline.setActiveBounds(rightLimit - tabW, tabY, tabW, tabH)
                    btnTabSummary.setActiveBounds(rightLimit - tabW * 2f - 6f, tabY, tabW, tabH)
                }
                if (activeTab == SettlementReportTab.TIMELINE && hasTimeline) {
                    val padX = 16f
                    val bodyTop = sheet.y + sheet.height - HEAD_H - 6f
                    val bodyBottom = sheet.y + FOOT_H + 6f
                    val chartBounds = Rectangle(sheet.x + padX, bodyBottom, sheet.width - padX * 2f, (bodyTop - bodyBottom).coerceAtLeast(180f))
                    timelineChartPanel.updateEmbedded(true, chartBounds, activeSession, language)
                }
                val footY = sheet.y + (FOOT_H - FOOT_BTN_H) * 0.5f
                val showWatch = canShowWatchReplayButton()
                val showExport = exportRecording != null
                val leftButtons = ArrayList<SettlementModalButtonActor>(3).apply {
                    add(btnSpectate)
                    if (showWatch) add(btnWatchReplay)
                    if (showExport) add(btnExport)
                }
                val totalButtons = leftButtons.size + 2
                val padX = 20f
                val gap = 10f
                val availW = (sheet.width - padX * 2f - gap * (totalButtons - 1) - 16f).coerceAtLeast(320f)
                val cell = (availW / totalButtons.toFloat()).coerceIn(96f, 132f)
                var lx = sheet.x + padX
                for (btn in leftButtons) {
                    btn.setActiveBounds(lx, footY, cell, FOOT_BTN_H)
                    lx += cell + gap
                }
                val rightEdge = sheet.x + sheet.width - padX
                btnBackToLobby.setActiveBounds(rightEdge - cell, footY, cell, FOOT_BTN_H)
                btnRestart.setActiveBounds(rightEdge - cell * 2f - gap, footY, cell, FOOT_BTN_H)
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
        if (session.isReplaySession) return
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

        fillRect(batch, white, 0f, bandY, stageW, bandH, colors.solid, alpha)
        val topBorderColor = when (tone) {
            SettlementBannerTone.VICTORY -> colors.bone
            SettlementBannerTone.DEFEAT -> colors.foe
            SettlementBannerTone.DRAW, SettlementBannerTone.SPECTATOR_END -> colors.line
            SettlementBannerTone.ELIMINATED -> colors.amber
        }
        fillRect(batch, white, 0f, bandY + bandH - 3f, stageW, 3f, topBorderColor, alpha)
        fillRect(batch, white, 0f, bandY, stageW, 1f, colors.line, alpha)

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
        if (btnTabSummary.isVisible && btnTabTimeline.isVisible) {
            drawTabButton(batch, white, btnTabSummary, UiStrings.get("settlement.tab.summary", language), activeTab == SettlementReportTab.SUMMARY, alpha)
            drawTabButton(batch, white, btnTabTimeline, UiStrings.get("settlement.tab.timeline", language), activeTab == SettlementReportTab.TIMELINE, alpha)
        }

        if (activeTab == SettlementReportTab.TIMELINE && timelineChartPanel.isVisible) {
            timelineChartPanel.draw(batch, alpha)
        } else {
            val padX = 20f
            val tableLeft = sheet.x + padX
            val tableW = sheet.width - padX * 2f
            val cols = computeColumnStops(tableLeft, tableW)

            val cy = headY - 6f - TH_H * 0.5f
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

                val swatchCol = session.renderResources.playerColor(st.playerId)
                val swSz = 10f
                val swX = cols[0].first + 8f
                val swY = rowCy - swSz * 0.5f
                fillRect(batch, white, swX, swY, swSz, swSz, swatchCol, alpha)
                strokeRect(batch, white, swX, swY, swSz, swSz, colors.line, alpha * 0.7f)
                val pName = ellipsize(bodyFont(), session.playerDisplayName(st.playerId, language), (cols[0].second - swX - swSz - 10f).coerceAtLeast(36f))
                drawTextLeft(batch, bodyFont(), pName, swX + swSz + 7f, rowCy, outGame.textStrong, alpha)

                drawTextLeft(batch, bodyFont(), formatTeamLabel(st, language), cols[1].first + 4f, rowCy, colors.text, alpha)
                val (statusText, statusCol) = formatPlayerStatus(session, st, language)
                drawTextLeft(batch, bodyFont(), statusText, cols[2].first + 4f, rowCy, statusCol, alpha)

                val mFont = monoFont()
                if (SettlementReportFormatting.shouldMaskMidMatchSeatRow(session, outcome, st.playerId)) {
                    val mask = SettlementReportFormatting.REDACTED_STAT_MASK
                    for (colIdx in 3..7) {
                        drawTextRight(batch, mFont, mask, cols[colIdx].second - 4f, rowCy, colors.dim, alpha)
                    }
                } else {
                    drawTextRight(batch, mFont, formatInt(st.unitsProduced), cols[3].second - 4f, rowCy, colors.text, alpha)
                    drawTextRight(batch, mFont, formatInt(st.buildingsConstructed), cols[4].second - 4f, rowCy, colors.text, alpha)
                    drawTextRight(batch, mFont, formatInt(st.unitsKilled), cols[5].second - 4f, rowCy, colors.text, alpha)
                    drawTextRight(batch, mFont, formatInt(st.unitsLost), cols[6].second - 4f, rowCy, colors.text, alpha)
                    val rowRoundedIncome = roundedIncomeByPlayer[st.playerId] ?: st.totalIncomeCredits.roundToLong()
                    drawTextRight(batch, mFont, "$${formatLong(rowRoundedIncome)}", cols[7].second - 4f, rowCy, colors.text, alpha)
                }

                rowTop = rowBottom
            }

            val sumBottom = rowTop - SUM_ROW_H
            val sumCy = sumBottom + SUM_ROW_H * 0.5f
            drawTextLeft(batch, smallFont(), UiStrings.get("settlement.total", language), cols[0].first + 8f, sumCy, colors.dim, alpha)
            val mFont = monoFont()
            if (SettlementReportFormatting.shouldMaskMidMatchStats(session, outcome) &&
                stats.any { it.playerId != session.localPlayerId }
            ) {
                val mask = SettlementReportFormatting.REDACTED_STAT_MASK
                for (colIdx in 3..7) {
                    drawTextRight(batch, mFont, mask, cols[colIdx].second - 4f, sumCy, colors.dim, alpha)
                }
            } else {
                drawTextRight(batch, mFont, formatInt(stats.sumOf { it.unitsProduced }), cols[3].second - 4f, sumCy, colors.dim, alpha)
                drawTextRight(batch, mFont, formatInt(stats.sumOf { it.buildingsConstructed }), cols[4].second - 4f, sumCy, colors.dim, alpha)
                drawTextRight(batch, mFont, formatInt(stats.sumOf { it.unitsKilled }), cols[5].second - 4f, sumCy, colors.dim, alpha)
                drawTextRight(batch, mFont, formatInt(stats.sumOf { it.unitsLost }), cols[6].second - 4f, sumCy, colors.dim, alpha)
                drawTextRight(batch, mFont, "$${formatLong(roundedIncomeByPlayer.values.sum())}", cols[7].second - 4f, sumCy, colors.dim, alpha)
            }
        }

        fillRect(batch, white, sheet.x + 1f, sheet.y + 1f, sheet.width - 2f, FOOT_H - 1f, outGame.railSolid, alpha)
        fillRect(batch, white, sheet.x + 1f, sheet.y + FOOT_H, sheet.width - 2f, 1f, colors.line, alpha)
        drawStandardButton(batch, white, btnSpectate, UiStrings.get("settlement.spectate", language), primary = false, danger = false, alpha = alpha)
        if (canShowWatchReplayButton()) {
            drawStandardButton(batch, white, btnWatchReplay, UiStrings.get("settlement.watchReplay", language), primary = false, danger = false, alpha = alpha)
        }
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
        actor: SettlementModalButtonActor,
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
        val display = ellipsize(commandFont(), label, (actor.width - 10f).coerceAtLeast(24f))
        drawTextCenter(batch, commandFont(), display, actor.x + actor.width * 0.5f, actor.y + actor.height * 0.5f, fg, alpha)
    }

    private fun drawTabButton(
        batch: Batch,
        white: TextureRegion,
        actor: SettlementModalButtonActor,
        label: String,
        selected: Boolean,
        alpha: Float,
    ) {
        val bg = when {
            selected -> colors.value
            actor.hovered -> colors.cellHover
            else -> colors.cell
        }
        val fg = if (selected) colors.well else colors.text
        val border = if (selected) colors.rust else colors.line
        fillRect(batch, white, actor.x, actor.y, actor.width, actor.height, bg, alpha)
        strokeRect(batch, white, actor.x, actor.y, actor.width, actor.height, border, alpha)
        drawTextCenter(batch, smallFont(), ellipsize(smallFont(), label, (actor.width - 8f).coerceAtLeast(20f)), actor.x + actor.width * 0.5f, actor.y + actor.height * 0.5f, fg, alpha)
    }

    private fun computeReportSheetRect(): Rectangle {
        val statsCount = (activeSession?.matchOutcome?.playerStats?.size ?: 2).coerceIn(1, MAX_VISIBLE_SEAT_ROWS)
        val w = 900f.coerceAtMost((stageW - 36f).coerceAtLeast(480f))
        val tableH = HEAD_H + 6f + TH_H + statsCount * ROW_H + SUM_ROW_H + 8f + FOOT_H
        val h = if (activeTab == SettlementReportTab.TIMELINE) {
            maxOf(tableH, 412f).coerceAtMost((stageH - 28f).coerceAtLeast(320f))
        } else tableH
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

    internal fun resolveTone(session: SandboxSession, outcome: MatchOutcomeObservation): SettlementBannerTone =
        SettlementReportFormatting.resolveTone(session, outcome)

    internal fun bannerTitle(session: SandboxSession, outcome: MatchOutcomeObservation, tone: SettlementBannerTone, lang: UiLanguage): String =
        SettlementReportFormatting.bannerTitle(session, outcome, tone, lang)

    internal fun reportSheetTitle(session: SandboxSession, outcome: MatchOutcomeObservation, tone: SettlementBannerTone, lang: UiLanguage): String =
        SettlementReportFormatting.reportSheetTitle(session, outcome, tone, lang)

    internal fun formatSpectatorEndTitle(session: SandboxSession, outcome: MatchOutcomeObservation, lang: UiLanguage): String =
        SettlementReportFormatting.formatSpectatorEndTitle(session, outcome, lang)

    internal fun formatTeamLabel(st: PlayerMatchStats, lang: UiLanguage): String =
        SettlementReportFormatting.formatTeamLabel(st, lang)

    internal fun formatPlayerStatus(session: SandboxSession, st: PlayerMatchStats, lang: UiLanguage): Pair<String, Color> =
        SettlementReportFormatting.formatPlayerStatus(session, st, lang, colors, outGame)

    private fun formatInt(v: Int): String = HudFormatters.formatGroupedInt(v)
    private fun formatLong(v: Long): String = HudFormatters.formatGroupedLong(v)

    private fun heroFont(): BitmapFont = fontsProvider()?.title ?: fallbackFontProvider()
    private fun headerFont(): BitmapFont = fontsProvider()?.title ?: fallbackFontProvider()
    private fun commandFont(): BitmapFont = fontsProvider()?.command ?: fallbackFontProvider()
    private fun bodyFont(): BitmapFont = fontsProvider()?.body ?: fallbackFontProvider()
    private fun smallFont(): BitmapFont = fontsProvider()?.small ?: fallbackFontProvider()
    private fun monoFont(): BitmapFont = fontsProvider()?.countMono ?: fallbackFontProvider()
    private fun creditsFont(): BitmapFont = fontsProvider()?.creditsMono ?: fallbackFontProvider()

    private fun ellipsize(font: BitmapFont, text: String, maxW: Float): String = drawPrimitives.ellipsize(font, text, maxW)
    private fun fillRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, col: Color, alpha: Float) =
        drawPrimitives.fillRect(batch, white, x, y, w, h, col, alpha)
    private fun strokeRect(batch: Batch, white: TextureRegion, x: Float, y: Float, w: Float, h: Float, col: Color, alpha: Float) =
        drawPrimitives.strokeRect(batch, white, x, y, w, h, col, alpha)
    private fun drawTextLeft(batch: Batch, font: BitmapFont, text: String, x: Float, centerY: Float, col: Color, alpha: Float) =
        drawPrimitives.drawTextLeft(batch, font, text, x, centerY, col, alpha)
    private fun drawTextRight(batch: Batch, font: BitmapFont, text: String, rightX: Float, centerY: Float, col: Color, alpha: Float) =
        drawPrimitives.drawTextRight(batch, font, text, rightX, centerY, col, alpha)
    private fun drawTextCenter(batch: Batch, font: BitmapFont, text: String, centerX: Float, centerY: Float, col: Color, alpha: Float) =
        drawPrimitives.drawTextCenter(batch, font, text, centerX, centerY, col, alpha)

    companion object {
        const val BANNER_DURATION_SEC: Float = 2.0f
        const val MAX_VISIBLE_SEAT_ROWS: Int = 6
        private const val HEAD_H: Float = 54f
        private const val TH_H: Float = 28f
        private const val ROW_H: Float = 38f
        private const val SUM_ROW_H: Float = 32f
        private const val FOOT_H: Float = 52f
        private const val FOOT_BTN_H: Float = 34f

        fun audioCueForBannerTone(tone: SettlementBannerTone): ClientUiSoundCue =
            SettlementReportFormatting.audioCueForBannerTone(tone)
    }
}
