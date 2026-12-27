package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.assets.UiThemeColors
import com.rustedwarfare.reforge.client.assets.UiThemeOutGameColors
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchOutcomeObservation
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.PlayerMatchStats
import java.util.Locale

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

internal enum class SettlementReportTab {
    SUMMARY,
    TIMELINE,
}

internal class SettlementModalButtonActor(private val onClick: () -> Unit) : Actor() {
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

internal object SettlementReportFormatting {
    const val REDACTED_STAT_MASK: String = "—"

    fun formatMatchDurationMmSs(
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
    ): String {
        val steps = (outcome.finishedAtStep ?: session.observation.stepIndex).coerceAtLeast(0L)
        val durationSec = steps / com.rustedwarfare.reforge.client.replay.ReplayPlaybackController.TICKS_PER_SECOND
        return HudFormatters.formatClockMmSs(durationSec)
    }

    fun shouldMaskMidMatchStats(
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
    ): Boolean = !outcome.isFinished &&
        !session.isAllAiSpectator &&
        (session.observation.vision != null || session.observation.knowledge != null || session.scenario.automaticVision != null)

    fun shouldMaskMidMatchSeatRow(
        session: SandboxSession,
        outcome: MatchOutcomeObservation,
        rowPlayerId: String,
    ): Boolean = shouldMaskMidMatchStats(session, outcome) && rowPlayerId != session.localPlayerId

    fun resolveTone(session: SandboxSession, outcome: MatchOutcomeObservation): SettlementBannerTone {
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

    fun bannerTitle(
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

    fun reportSheetTitle(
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

    fun formatSpectatorEndTitle(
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

    fun formatTeamLabel(st: PlayerMatchStats, lang: UiLanguage): String {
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
        return stripped.uppercase(Locale.ROOT)
    }

    fun formatPlayerStatus(
        session: SandboxSession,
        st: PlayerMatchStats,
        lang: UiLanguage,
        colors: UiThemeColors,
        outGame: UiThemeOutGameColors,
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

    fun audioCueForBannerTone(tone: SettlementBannerTone): ClientUiSoundCue = when (tone) {
        SettlementBannerTone.VICTORY -> ClientUiSoundCue.UI_MATCH_VICTORY
        SettlementBannerTone.DEFEAT, SettlementBannerTone.ELIMINATED -> ClientUiSoundCue.UI_MATCH_DEFEAT
        SettlementBannerTone.SPECTATOR_END, SettlementBannerTone.DRAW -> ClientUiSoundCue.UI_MODAL_OPEN
    }
}
