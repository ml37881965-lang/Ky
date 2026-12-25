package com.dls.autopilot.overlay

import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.engine.ActionOverlayPlan
import com.dls.autopilot.engine.FsmDecisionSnapshot
import com.dls.autopilot.engine.MatchContextState
import com.dls.autopilot.vision.PlayerBoundingBox
import com.dls.autopilot.vision.PlayerDetectionResult
import com.dls.autopilot.vision.PossessionSide
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class HudUiState(
    val isBotActive: Boolean = true,
    val isHudExpanded: Boolean = false,
    val isTouchPassThrough: Boolean = false,
    val showPlayerBoxes: Boolean = true,
    val showActionOverlay: Boolean = true,
    val screenStateLabel: String = "WAITING",
    val stanceLabel: String = "BAL",
    val formationCode: String = "4-3-3",
    val fsmStateCode: String = "DEF",
    val fsmStateName: String = "DEFEND",
    val fsmReason: String = "READY",
    val fsmConfidencePct: Int = 100,
    val fsmBallSpeed: Float = 0f,
    val fsmTransitions: Int = 0,
    val aggressivenessPct: Int = 50,
    val possessionPct: Int = 50,
    val possessionLabel: String = "--",
    val activeStaminaPct: Int = 100,
    val teamStaminaPct: Int = 100,
    val fatiguedCount: Int = 0,
    val contextReason: String = "BALANCED",
    val scoreText: String = "0 - 0",
    val matchMinute: Int = 0,
    val fps: Int = 0,
    val lastActionLabel: String = "READY",
    val activeButton: String = "-",
    val joystickDx: Float = 0f,
    val joystickDy: Float = 0f,
    val hasBall: Boolean = false,
    val yoloActive: Boolean = false,
    val autoSubEnabled: Boolean = BotConfig.AUTO_SUBSTITUTION,
    val setPieceEnabled: Boolean = BotConfig.SET_PIECE_LOGIC_ENABLED,
    val safeDefenseMode: Boolean = false,
    val watchdogSecRemaining: Int = (BotConfig.WATCHDOG_TIMEOUT_MS / 1000L).toInt(),
    val batteryTempC: Float = 32.0f,
    val detectedPlayers: List<PlayerBoundingBox> = emptyList(),
    val teammateCount: Int = 0,
    val opponentCount: Int = 0,
    val actionPlan: ActionOverlayPlan? = null
)

object HudTelemetryState {
    private val _state = MutableStateFlow(HudUiState())
    val state: StateFlow<HudUiState> = _state.asStateFlow()

    fun updateFromFrame(
        screenStateLabel: String,
        stanceLabel: String,
        homeGoals: Int,
        awayGoals: Int,
        matchMinute: Int,
        fps: Int,
        lastActionLabel: String,
        activeButton: String,
        joystickDx: Float,
        joystickDy: Float,
        hasBall: Boolean,
        yoloActive: Boolean,
        watchdogSecRemaining: Int,
        batteryTempC: Float
    ) {
        _state.update {
            it.copy(
                screenStateLabel = screenStateLabel,
                stanceLabel = stanceLabel,
                scoreText = "$homeGoals - $awayGoals",
                matchMinute = matchMinute,
                fps = fps,
                lastActionLabel = lastActionLabel,
                activeButton = activeButton,
                joystickDx = joystickDx,
                joystickDy = joystickDy,
                hasBall = hasBall,
                yoloActive = yoloActive,
                watchdogSecRemaining = watchdogSecRemaining.coerceAtLeast(0),
                batteryTempC = batteryTempC
            )
        }
    }

    fun updateMatchContext(ctx: MatchContextState) {
        val possLabel = when (ctx.possessionSide) {
            PossessionSide.HOME -> "HOME"
            PossessionSide.AWAY -> "AWAY"
            PossessionSide.CONTESTED -> "50/50"
            PossessionSide.UNKNOWN -> "--"
        }
        _state.update {
            it.copy(
                formationCode = ctx.formation.code,
                aggressivenessPct = (ctx.aggressiveness * 100f).toInt().coerceIn(0, 100),
                possessionPct = ctx.homePossessionPct.coerceIn(0, 100),
                possessionLabel = possLabel,
                activeStaminaPct = (ctx.stamina.activePlayerStamina * 100f).toInt().coerceIn(0, 100),
                teamStaminaPct = (ctx.stamina.teamAvgStamina * 100f).toInt().coerceIn(0, 100),
                fatiguedCount = ctx.stamina.fatiguedPlayerCount,
                contextReason = ctx.summaryReason
            )
        }
    }

    fun updateFsmSnapshot(snapshot: FsmDecisionSnapshot) {
        _state.update {
            it.copy(
                fsmStateCode = snapshot.state.shortCode,
                fsmStateName = snapshot.state.displayName,
                fsmReason = snapshot.reason,
                fsmConfidencePct = (snapshot.confidence * 100f).toInt().coerceIn(0, 100),
                fsmBallSpeed = snapshot.ballSpeed,
                fsmTransitions = snapshot.transitionCount
            )
        }
    }

    fun updateDetectedPlayers(summary: PlayerDetectionResult) {
        _state.update {
            it.copy(
                detectedPlayers = summary.players,
                teammateCount = summary.teammateCount,
                opponentCount = summary.opponentCount
            )
        }
    }

    fun updateActionPlan(plan: ActionOverlayPlan?) {
        _state.update { it.copy(actionPlan = plan) }
    }

    fun toggleBotActive() = _state.update { it.copy(isBotActive = !it.isBotActive) }
    fun toggleExpanded() = _state.update { it.copy(isHudExpanded = !it.isHudExpanded) }
    fun toggleAutoSub() = _state.update { it.copy(autoSubEnabled = !it.autoSubEnabled) }
    fun toggleSetPiece() = _state.update { it.copy(setPieceEnabled = !it.setPieceEnabled) }
    fun toggleSafeDefense() = _state.update { it.copy(safeDefenseMode = !it.safeDefenseMode) }
    fun togglePlayerBoxes() = _state.update { it.copy(showPlayerBoxes = !it.showPlayerBoxes) }
    fun toggleActionOverlay() = _state.update { it.copy(showActionOverlay = !it.showActionOverlay) }

    fun setTouchPassThrough(enabled: Boolean) = _state.update {
        it.copy(isTouchPassThrough = enabled, isHudExpanded = if (enabled) false else it.isHudExpanded)
    }

    fun reset() {
        _state.value = HudUiState()
    }
}
