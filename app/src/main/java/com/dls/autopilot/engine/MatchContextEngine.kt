package com.dls.autopilot.engine

import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.vision.PitchFrameState
import com.dls.autopilot.vision.PlayerStaminaReading
import com.dls.autopilot.vision.PossessionSide
import com.dls.autopilot.vision.ScreenState
import kotlin.math.abs

enum class FormationShape(val code: String, val label: String) {
    LOW_BLOCK_541("5-4-1", "Low Block"),
    COMPACT_442("4-4-2", "Compact"),
    BALANCED_433("4-3-3", "Balanced"),
    HIGH_PRESS_424("4-2-4", "High Press"),
    ALL_OUT_343("3-4-3", "All-Out")
}

enum class MatchPhase {
    EARLY_FIRST_HALF,
    LATE_FIRST_HALF,
    EARLY_SECOND_HALF,
    LATE_GAME,
    STOPPAGE_OR_EXTRA
}

data class MatchContextState(
    val matchMinute: Int = 0,
    val matchSeconds: Int = 0,
    val matchPhase: MatchPhase = MatchPhase.EARLY_FIRST_HALF,
    val homeGoals: Int = 0,
    val awayGoals: Int = 0,
    val goalDiff: Int = 0,
    val possessionSide: PossessionSide = PossessionSide.UNKNOWN,
    val homePossessionPct: Int = 50,
    val stamina: PlayerStaminaReading = PlayerStaminaReading(),
    val aggressiveness: Float = 0.52f,
    val targetStance: TacticalStance = TacticalStance.BALANCED,
    val formation: FormationShape = FormationShape.BALANCED_433,
    val pressingLineX: Float = 0.52f,
    val shootDistanceThreshold: Float = 0.31f,
    val tackleRangeMax: Float = 0.115f,
    val passSafetyBias: Float = 0.45f,
    val recommendedSubUrgency: Float = 0f,
    val summaryReason: String = "BALANCED"
) {
    companion object {
        val DEFAULT = MatchContextState()
    }
}

/**
 * Match Context & State Awareness Engine.
 * Reads live match timer, scoreline, rolling ball possession share, and player
 * stamina bars from VisionAnalyzer to dynamically adapt aggressiveness,
 * tactical stance, and formation shape without rapid oscillation.
 */
class MatchContextEngine {

    private var homePossFrames = 0L
    private var awayPossFrames = 0L
    private var lastObservedMinute = 0
    private var smoothedAgg = 0.52f
    private var lastFormationSwitchMs = 0L
    private var currentFormation = FormationShape.BALANCED_433
    private var currentStance = TacticalStance.BALANCED

    @Volatile
    var latestState: MatchContextState = MatchContextState.DEFAULT
        private set

    fun update(
        frame: PitchFrameState,
        safeDefenseLocked: Boolean,
        nowMs: Long
    ): MatchContextState {
        // Detect new match start and reset rolling possession counters
        if (lastObservedMinute > 15 && frame.matchMinute <= 1 && frame.screenState == ScreenState.IN_MATCH) {
            homePossFrames = 0L
            awayPossFrames = 0L
            smoothedAgg = baseAggForPlaystyle()
            currentFormation = FormationShape.BALANCED_433
            currentStance = TacticalStance.BALANCED
        }
        if (frame.screenState == ScreenState.IN_MATCH && frame.matchMinute >= lastObservedMinute) {
            lastObservedMinute = frame.matchMinute
        }

        // Accumulate rolling possession share from live feed
        if (frame.screenState == ScreenState.IN_MATCH) {
            when (frame.possessionSide) {
                PossessionSide.HOME -> homePossFrames++
                PossessionSide.AWAY -> awayPossFrames++
                else -> Unit
            }
        }
        val totalPoss = homePossFrames + awayPossFrames
        val homePossPct = if (totalPoss >= 15L) {
            ((homePossFrames * 100L) / totalPoss).toInt().coerceIn(5, 95)
        } else {
            50
        }

        val phase = when {
            frame.matchMinute >= 90 -> MatchPhase.STOPPAGE_OR_EXTRA
            frame.matchMinute >= BotConfig.LATE_GAME_MINUTE -> MatchPhase.LATE_GAME
            frame.matchMinute >= 45 -> MatchPhase.EARLY_SECOND_HALF
            frame.matchMinute >= 30 -> MatchPhase.LATE_FIRST_HALF
            else -> MatchPhase.EARLY_FIRST_HALF
        }
        val goalDiff = frame.homeGoals - frame.awayGoals
        val isLate = phase == MatchPhase.LATE_GAME || phase == MatchPhase.STOPPAGE_OR_EXTRA
        val isCounterThreat =
            frame.possessionSide == PossessionSide.AWAY &&
                ((frame.ballVelocityX < -0.025f && frame.ballX < 0.56f) ||
                 (frame.oppAttackPressure >= 2 && frame.ballX < BotConfig.DEFENSIVE_RECOVERY_X))

        // 1. Compute target aggressiveness [0.10..1.00]
        var targetAgg = baseAggForPlaystyle()
        var reason = "BALANCED"

        when {
            goalDiff <= -2 && frame.matchMinute >= 60 -> {
                targetAgg += 0.42f
                reason = "ALL-OUT ${goalDiff}"
            }
            goalDiff == -1 && isLate -> {
                targetAgg += 0.36f
                reason = "CHASE -1"
            }
            goalDiff < 0 -> {
                targetAgg += 0.20f
                reason = "TRAIL ${goalDiff}"
            }
            goalDiff == 0 && isLate -> {
                targetAgg += 0.22f
                reason = "WIN PUSH"
            }
            goalDiff == 1 && isLate -> {
                targetAgg -= 0.34f
                reason = "PROTECT +1"
            }
            goalDiff >= 2 && frame.matchMinute >= 70 -> {
                targetAgg -= 0.24f
                reason = "HOLD +${goalDiff}"
            }
            goalDiff >= 3 -> {
                targetAgg -= 0.16f
                reason = "CRUISE +${goalDiff}"
            }
        }

        // Possession adjustment: raise press if starved of the ball (when not holding a late lead)
        if (totalPoss >= 30L) {
            if (homePossPct < 42 && !(goalDiff > 0 && isLate)) {
                targetAgg += 0.10f
                if (reason == "BALANCED") reason = "REGAIN BALL"
            } else if (homePossPct > 60 && goalDiff > 0) {
                targetAgg -= 0.08f
                if (reason == "BALANCED") reason = "CONTROL"
            }
        }

        // Counter-attack threat pull-back
        if (isCounterThreat && goalDiff >= 0) {
            targetAgg -= 0.20f
            reason = "COUNTER DEF"
        }

        // Stamina conservation (unless desperately chasing in final 10 minutes)
        val actStam = frame.stamina.activePlayerStamina
        val teamStam = frame.stamina.teamAvgStamina
        val desperateChase = goalDiff < 0 && frame.matchMinute >= 80
        if (!desperateChase) {
            when {
                actStam < 0.30f || frame.stamina.criticalRedCount >= 2 -> {
                    targetAgg -= 0.22f
                    reason = "STAM RED"
                }
                actStam < 0.48f || teamStam < 0.48f -> {
                    targetAgg -= 0.12f
                    if (reason == "BALANCED") reason = "CONSERVE"
                }
            }
        }

        // Manual HUD Lock Defense always wins
        if (safeDefenseLocked) {
            targetAgg = targetAgg.coerceAtMost(0.30f)
            reason = "DEF LOCK"
        }

        targetAgg = targetAgg.coerceIn(0.10f, 1.00f)
        smoothedAgg = smoothedAgg * 0.85f + targetAgg * 0.15f

        // 2. Select formation & tactical stance with hysteresis (minimum 7s hold unless locked)
        val desiredFormation = when {
            safeDefenseLocked || (goalDiff == 1 && isLate) || (isCounterThreat && smoothedAgg < 0.36f) -> FormationShape.LOW_BLOCK_541
            smoothedAgg < 0.38f || (goalDiff >= 2 && frame.matchMinute >= 70) -> FormationShape.COMPACT_442
            smoothedAgg >= 0.86f && goalDiff < 0 && isLate -> FormationShape.ALL_OUT_343
            smoothedAgg >= 0.68f -> FormationShape.HIGH_PRESS_424
            else -> FormationShape.BALANCED_433
        }
        val desiredStance = when (desiredFormation) {
            FormationShape.LOW_BLOCK_541, FormationShape.COMPACT_442 -> TacticalStance.DEFENSIVE
            FormationShape.HIGH_PRESS_424, FormationShape.ALL_OUT_343 -> TacticalStance.ATTACKING
            FormationShape.BALANCED_433 -> TacticalStance.BALANCED
        }

        val dwellMs = if (safeDefenseLocked || isCounterThreat) 1500L else 7000L
        if (desiredFormation != currentFormation && (nowMs - lastFormationSwitchMs >= dwellMs || lastFormationSwitchMs == 0L)) {
            currentFormation = desiredFormation
            currentStance = desiredStance
            lastFormationSwitchMs = nowMs
        }

        // 3. Map context into continuous gameplay tuning parameters
        val pressingLineX = when (currentFormation) {
            FormationShape.LOW_BLOCK_541 -> 0.34f
            FormationShape.COMPACT_442 -> 0.44f
            FormationShape.BALANCED_433 -> 0.54f
            FormationShape.HIGH_PRESS_424 -> 0.68f
            FormationShape.ALL_OUT_343 -> 0.78f
        }
        val shootThreshold = (0.23f + smoothedAgg * 0.16f).coerceIn(0.22f, 0.40f)
        val tackleRange = (0.095f + smoothedAgg * 0.036f - if (actStam < 0.28f) 0.020f else 0f).coerceIn(0.082f, 0.132f)
        val passSafetyBias = ((1f - smoothedAgg) * 0.75f + (if (actStam < 0.45f) 0.20f else 0f) + (if (goalDiff > 0 && isLate) 0.18f else 0f)).coerceIn(0.05f, 0.98f)

        val subUrgency = (
            (if (frame.stamina.hasInjuryRisk) 1.0f else 0f) +
            (frame.stamina.criticalRedCount * 0.38f) +
            (frame.stamina.fatiguedPlayerCount * 0.16f) +
            (if (teamStam < 0.45f) 0.35f else 0f) +
            (if (abs(frame.matchMinute - 60) <= 15 && teamStam < 0.58f) 0.20f else 0f)
        ).coerceIn(0f, 1f)

        val state = MatchContextState(
            matchMinute = frame.matchMinute,
            matchSeconds = frame.matchSeconds,
            matchPhase = phase,
            homeGoals = frame.homeGoals,
            awayGoals = frame.awayGoals,
            goalDiff = goalDiff,
            possessionSide = frame.possessionSide,
            homePossessionPct = homePossPct,
            stamina = frame.stamina,
            aggressiveness = smoothedAgg,
            targetStance = currentStance,
            formation = currentFormation,
            pressingLineX = pressingLineX,
            shootDistanceThreshold = shootThreshold,
            tackleRangeMax = tackleRange,
            passSafetyBias = passSafetyBias,
            recommendedSubUrgency = subUrgency,
            summaryReason = reason
        )
        latestState = state
        return state
    }

    private fun baseAggForPlaystyle(): Float = when (BotConfig.ACTIVE_PLAYSTYLE) {
        PlaystyleMode.HIGH_PRESS -> 0.72f
        PlaystyleMode.COUNTER_ATTACK -> 0.48f
        PlaystyleMode.TIKI_TAKA -> 0.56f
        PlaystyleMode.SAFE_FARM -> 0.40f
    }
}
