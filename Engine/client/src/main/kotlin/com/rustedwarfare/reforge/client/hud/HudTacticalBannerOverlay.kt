package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.assets.UiTokens
import com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation
import com.rustedwarfare.reforge.core.sim.MatchMessageChannel
import com.rustedwarfare.reforge.core.sim.ObjectiveEntry
import com.rustedwarfare.reforge.core.sim.ObjectiveStatus

/**
 * Zero-FBO constructivist transient tactical banner (`msg channel=banner`) plus minimal plain-text
 * `top_left` objective preview (`ENG-P040-002`).
 *
 * // FRONTIER-STUB: replaced by ENG-P040-003 (bracket rich-text `StyledTextSpan` & unified `top_left` Text Display stack).
 */
internal class HudTacticalBannerOverlay {
    internal data class ActiveBanner(
        val messageId: Long,
        val text: String,
        val totalDurationSec: Float,
        var elapsedSec: Float = 0f,
    ) {
        val alpha: Float
            get() {
                if (elapsedSec >= totalDurationSec) return 0f
                val fadeIn = (elapsedSec / FADE_IN_SEC).coerceIn(0f, 1f)
                val remaining = (totalDurationSec - elapsedSec).coerceAtLeast(0f)
                val fadeOut = (remaining / FADE_OUT_SEC).coerceIn(0f, 1f)
                return minOf(fadeIn, fadeOut)
            }
    }

    private var lastSessionIdentity: Int = 0
    private var lastIngestedMessageId: Long = 0L
    private var activeBanner: ActiveBanner? = null
    private var currentObjectives: List<ObjectiveEntry> = emptyList()
    private val layoutScratch = GlyphLayout()
    private val colorScratch = Color()

    val currentBannerForTest: ActiveBanner? get() = activeBanner
    val currentObjectivesForTest: List<ObjectiveEntry> get() = currentObjectives

    fun reset() {
        lastSessionIdentity = 0
        lastIngestedMessageId = 0L
        activeBanner = null
        currentObjectives = emptyList()
    }

    /**
     * Ingests authoritative messages monotonically (deduplicating across frames and 8x multi-step
     * windows), routes `FEED` to [messageStreamState], routes `BANNER` to this overlay, and syncs
     * current [objectives]. Automatically resets when [sessionIdentity] changes (match switch/restart).
     */
    fun sync(
        deltaSeconds: Float,
        messages: List<AuthoritativeMessageObservation>,
        objectives: List<ObjectiveEntry>,
        messageStreamState: MatchMessageStreamState? = null,
        sessionIdentity: Int = 0,
    ) {
        if (sessionIdentity != 0 && sessionIdentity != lastSessionIdentity) {
            reset()
            lastSessionIdentity = sessionIdentity
        }
        val dt = deltaSeconds.takeIf { it.isFinite() && it > 0f } ?: 0f
        activeBanner?.let { banner ->
            banner.elapsedSec += dt
            if (banner.elapsedSec >= banner.totalDurationSec) {
                activeBanner = null
            }
        }
        for (msg in messages) {
            if (msg.messageId <= lastIngestedMessageId) continue
            lastIngestedMessageId = msg.messageId
            when (msg.channel) {
                MatchMessageChannel.FEED -> {
                    messageStreamState?.pushEntry(
                        stepIndex = msg.stepIndex,
                        bodyText = msg.text,
                        category = MatchFeedCategory.SEAT_STATUS,
                        isAlert = false,
                    )
                }
                MatchMessageChannel.BANNER -> {
                    val durSec = (msg.durationTicks / 60f).coerceIn(0.5f, 30f)
                    activeBanner = ActiveBanner(
                        messageId = msg.messageId,
                        text = msg.text,
                        totalDurationSec = durSec,
                        elapsedSec = 0f,
                    )
                }
            }
        }
        currentObjectives = objectives
    }

    /**
     * Renders the active top-center transient tactical banner below the top system / multi-world bar
     * and minimal plain-text `top_left` objectives using pure `SpriteBatch` + `BitmapFont` (zero FBO).
     */
    fun draw(
        batch: Batch,
        white: TextureRegion,
        font: BitmapFont,
        theme: UiTheme,
        stageWidth: Float,
        stageHeight: Float,
        safeInsets: DisplaySafeInsets,
        isMultiWorld: Boolean,
        parentAlpha: Float,
    ) {
        val safeTop = safeInsets.top.coerceAtLeast(0f)
        val safeLeft = safeInsets.left.coerceAtLeast(0f)
        val topClearance = safeTop + HudOverlayLayoutEngine.SYSTEM_BAR_HEIGHT +
            (if (isMultiWorld) 44f else 14f)

        // 1. Constructivist top-center transient tactical banner (`msg channel=banner`)
        val banner = activeBanner
        if (banner != null) {
            val a = (banner.alpha * parentAlpha).coerceIn(0f, 1f)
            if (a > 0.01f) {
                val sidebarW = UiTokens.SIDEBAR_WIDTH.coerceAtMost(stageWidth * 0.34f)
                val centerAreaW = (stageWidth - sidebarW - safeLeft).coerceAtLeast(220f)
                val maxBannerW = (centerAreaW - 32f).coerceIn(220f, 540f)
                layoutScratch.setText(font, banner.text)
                val padX = 18f
                val padY = 10f
                val boxW = (layoutScratch.width + padX * 2f + 6f).coerceIn(180f, maxBannerW)
                val boxH = (layoutScratch.height + padY * 2f).coerceAtLeast(34f)
                val boxX = safeLeft + (centerAreaW - boxW) * 0.5f
                val boxY = (stageHeight - topClearance - boxH).coerceAtLeast(16f)

                val origColor = batch.packedColor
                val origFontColor = font.color.cpy()
                // Dark steel card + crisp amber left accent bar + top hairline
                colorScratch.set(0.07f, 0.10f, 0.14f, 0.90f * a)
                batch.color = colorScratch
                batch.draw(white, boxX, boxY, boxW, boxH)
                colorScratch.set(theme.colors.amber.r, theme.colors.amber.g, theme.colors.amber.b, 0.96f * a)
                batch.color = colorScratch
                batch.draw(white, boxX, boxY, 4f, boxH)
                colorScratch.set(0.32f, 0.44f, 0.56f, 0.72f * a)
                batch.color = colorScratch
                batch.draw(white, boxX, boxY + boxH - 1f, boxW, 1f)
                batch.draw(white, boxX, boxY, boxW, 1f)

                font.setColor(0.95f, 0.97f, 0.99f, a)
                val textX = boxX + 4f + (boxW - 4f - layoutScratch.width) * 0.5f
                val textY = boxY + (boxH + layoutScratch.height) * 0.5f
                font.draw(batch, banner.text, textX, textY)
                font.color = origFontColor
                batch.packedColor = origColor
            }
        }

        // 2. Minimal plain-text `top_left` objective preview
        // FRONTIER-STUB: replaced by ENG-P040-003 (unified top_left Text Display stack + rich text)
        if (currentObjectives.isNotEmpty() && parentAlpha > 0.01f) {
            val origColor = batch.packedColor
            val origFontColor = font.color.cpy()
            var cursorY = stageHeight - topClearance - 4f
            val boxX = safeLeft + 14f
            for (entry in currentObjectives) {
                val prefix = when (entry.status) {
                    ObjectiveStatus.ACTIVE -> "[ ] "
                    ObjectiveStatus.COMPLETED -> "[+] "
                    ObjectiveStatus.FAILED -> "[x] "
                }
                val line = "$prefix${entry.text}"
                layoutScratch.setText(font, line)
                val w = (layoutScratch.width + 18f).coerceAtLeast(120f)
                val h = (layoutScratch.height + 10f).coerceAtLeast(22f)
                val rowY = cursorY - h
                colorScratch.set(0.06f, 0.09f, 0.12f, 0.78f * parentAlpha)
                batch.color = colorScratch
                batch.draw(white, boxX, rowY, w, h)
                val accent = when (entry.status) {
                    ObjectiveStatus.ACTIVE -> theme.colors.amber
                    ObjectiveStatus.COMPLETED -> Color(0.35f, 0.85f, 0.52f, 1f)
                    ObjectiveStatus.FAILED -> Color(0.90f, 0.32f, 0.32f, 1f)
                }
                colorScratch.set(accent.r, accent.g, accent.b, 0.95f * parentAlpha)
                batch.color = colorScratch
                batch.draw(white, boxX, rowY, 3f, h)
                font.setColor(0.92f, 0.95f, 0.98f, parentAlpha)
                font.draw(batch, line, boxX + 9f, rowY + (h + layoutScratch.height) * 0.5f)
                cursorY = rowY - 4f
            }
            font.color = origFontColor
            batch.packedColor = origColor
        }
    }

    companion object {
        private const val FADE_IN_SEC: Float = 0.18f
        private const val FADE_OUT_SEC: Float = 0.40f
    }
}
