package com.dls.autopilot.engine

import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.vision.PitchFrameState
import com.dls.autopilot.vision.ScreenState
import com.dls.autopilot.vision.SetPieceType
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

enum class PlaystyleMode { TIKI_TAKA, COUNTER_ATTACK, HIGH_PRESS, SAFE_FARM }
enum class TacticalStance { DEFENSIVE, BALANCED, ATTACKING }
enum class GameButton { NONE, A_SHOOT, B_PASS, C_LOB }

sealed class BotAction {
    object Idle : BotAction()
    data class MenuTap(val normX: Float, val normY: Float) : BotAction()
    data class TacticToggle(val normX: Float, val normY: Float) : BotAction()
    data class CurvedSwipe(
        val startX: Float,
        val startY: Float,
        val ctrlX: Float,
        val ctrlY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long
    ) : BotAction()
    data class WatchdogReset(
        val normX: Float,
        val normY: Float,
        val useBackFallback: Boolean
    ) : BotAction()
    data class MatchControl(
        val joyDx: Float,
        val joyDy: Float,
        val button: GameButton,
        val releaseJoystickForPress: Boolean = false,
        val holdDurationOverrideMs: Long = 0L
    ) : BotAction()
}

class BotDecisionEngine {

    private val contextEngine = MatchContextEngine()
    private val fsm = GameplayFsm()
    private var currentStance = TacticalStance.BALANCED
    private var lastTacticSwitchMs = 0L
    private var lastSetPieceMs = 0L
    private var lastSubTapMs = 0L
    private var lastMenuTapMs = 0L

    fun currentStanceCode(): String = when (currentStance) {
        TacticalStance.DEFENSIVE -> "DEF"
        TacticalStance.ATTACKING -> "ATK"
        TacticalStance.BALANCED -> "BAL"
    }

    fun latestContext(): MatchContextState = contextEngine.latestState
    fun latestFsm(): FsmDecisionSnapshot = fsm.latestSnapshot

    fun decide(frame: PitchFrameState): BotAction {
        val now = System.currentTimeMillis()
        val hud = com.dls.autopilot.overlay.HudTelemetryState.state.value
        val ctx = contextEngine.update(frame, hud.safeDefenseMode, now)

        // 0. Watchdog Ad / Network Pop-up Dismissal
        if (frame.screenState == ScreenState.AD_OR_NETWORK_POPUP) {
            if (now - lastMenuTapMs < 1400L) return BotAction.Idle
            lastMenuTapMs = now
            val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.SKIP_AD_X
            val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.SKIP_AD_Y
            return BotAction.WatchdogReset(tapX, tapY, useBackFallback = false)
        }

        // 1. Half-Time / Pre-Match Auto-Substitution (Red/Yellow Stamina, Injury & Context Urgency)
        if (frame.screenState == ScreenState.HALF_TIME || frame.screenState == ScreenState.TEAM_MANAGEMENT) {
            if (now - lastMenuTapMs < 1400L) return BotAction.Idle
            if (hud.autoSubEnabled &&
                (ctx.stamina.fatiguedPlayerCount > 0 || ctx.stamina.hasInjuryRisk || ctx.recommendedSubUrgency >= 0.55f) &&
                now - lastSubTapMs > 2800L
            ) {
                lastSubTapMs = now
                lastMenuTapMs = now
                val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.AUTO_SUB_ACTION_X
                val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.AUTO_SUB_ACTION_Y
                return BotAction.MenuTap(tapX, tapY)
            }
            lastMenuTapMs = now
            val resumeX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.NEXT_MATCH_X
            val resumeY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.NEXT_MATCH_Y
            return BotAction.MenuTap(resumeX, resumeY)
        }

        if (frame.screenState == ScreenState.REWARD_OR_MENU && BotConfig.AUTO_CLAIM_REWARDS) {
            if (now - lastMenuTapMs < 1400L) return BotAction.Idle
            lastMenuTapMs = now
            val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.NEXT_MATCH_X
            val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.NEXT_MATCH_Y
            return BotAction.MenuTap(tapX, tapY)
        }

        if (frame.screenState == ScreenState.REPLAY_OR_AD && BotConfig.AUTO_SKIP_REPLAYS) {
            if (now - lastMenuTapMs < 1100L) return BotAction.Idle
            lastMenuTapMs = now
            val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.SKIP_AD_X
            val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.SKIP_AD_Y
            return BotAction.MenuTap(tapX, tapY)
        }

        // 2. Specialized Set-Piece Execution (Corners, Free-Kicks, Penalties, Goal Kicks)
        if (hud.setPieceEnabled &&
            frame.setPieceType != SetPieceType.NONE &&
            now - lastSetPieceMs > 1800L
        ) {
            lastSetPieceMs = now
            return decideSetPieceAction(frame)
        }

        // 3. Dynamic Formation & Tactical Stance Toggle driven by MatchContextEngine
        if (now - lastTacticSwitchMs > BotConfig.TACTIC_SWITCH_COOLDOWN_MS && ctx.targetStance != currentStance) {
            currentStance = ctx.targetStance
            lastTacticSwitchMs = now
            return BotAction.TacticToggle(BotConfig.TACTIC_TOGGLE_X, BotConfig.TACTIC_TOGGLE_Y)
        }

        // 4. Frame-by-frame Dynamic Decision Tree FSM (Attack, Defend, Pass, Shoot, Press, Counter-attack)
        return fsm.evaluate(frame, ctx, now).action
    }

    private fun decideSetPieceAction(frame: PitchFrameState): BotAction {
        return when (frame.setPieceType) {
            SetPieceType.CORNER -> {
                val curlBias = if (frame.ballY < 0.5f) 0.12f else -0.12f
                BotAction.CurvedSwipe(
                    startX = 0.55f,
                    startY = 0.72f,
                    ctrlX = 0.66f,
                    ctrlY = (0.50f + curlBias).coerceIn(0.25f, 0.75f),
                    endX = 0.78f,
                    endY = 0.48f,
                    durationMs = 240L
                )
            }
            SetPieceType.FREE_KICK -> {
                val aimTopCorner = if (Random.nextBoolean()) 0.34f else 0.66f
                BotAction.CurvedSwipe(
                    startX = 0.52f,
                    startY = 0.70f,
                    ctrlX = 0.65f,
                    ctrlY = if (aimTopCorner < 0.5f) 0.58f else 0.42f,
                    endX = 0.79f,
                    endY = aimTopCorner,
                    durationMs = 210L
                )
            }
            SetPieceType.PENALTY -> {
                val cornerY = if (Random.nextBoolean()) 0.40f else 0.60f
                val aimAngle = atan2(cornerY - 0.50f, 0.45f)
                BotAction.MatchControl(cos(aimAngle), sin(aimAngle), GameButton.A_SHOOT)
            }
            SetPieceType.GOAL_KICK -> {
                BotAction.MatchControl(0.85f, if (Random.nextBoolean()) -0.35f else 0.35f, GameButton.C_LOB)
            }
            SetPieceType.NONE -> BotAction.Idle
        }
    }
}
