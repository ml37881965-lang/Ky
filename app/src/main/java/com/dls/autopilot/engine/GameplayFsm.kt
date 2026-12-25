package com.dls.autopilot.engine

import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.vision.PitchFrameState
import com.dls.autopilot.vision.PossessionSide
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Finite State Machine states for autonomous DLS gameplay.
 */
enum class FsmState(val shortCode: String, val displayName: String) {
    ATTACK("ATK", "ATTACK"),
    DEFEND("DEF", "DEFEND"),
    PASS("PAS", "PASS"),
    SHOOT("SHT", "SHOOT"),
    PRESS("PRS", "PRESS"),
    COUNTER_ATTACK("CTR", "COUNTER")
}

data class FsmTransition(
    val fromState: FsmState,
    val toState: FsmState,
    val reason: String,
    val confidence: Float,
    val ballSpeed: Float,
    val frameIndex: Long,
    val timestampMs: Long
)

data class FsmDecisionSnapshot(
    val state: FsmState = FsmState.DEFEND,
    val previousState: FsmState = FsmState.DEFEND,
    val reason: String = "INIT",
    val confidence: Float = 1f,
    val action: BotAction = BotAction.Idle,
    val framesInState: Int = 0,
    val transitionCount: Int = 0,
    val ballSpeed: Float = 0f,
    val lastTransition: FsmTransition? = null
)

/**
 * Dynamic Decision Making Tree Finite State Machine (FSM).
 * Evaluates all player positions, active ball velocity vector (vx, vy),
 * aerial predictions, and MatchContextState every single frame to transition
 * smoothly between ATTACK, DEFEND, PASS, SHOOT, PRESS, and COUNTER_ATTACK
 * and emit the optimal BotAction.
 */
class GameplayFsm {

    companion object {
        private const val COUNTER_WINDOW_MS = 4500L
        private const val FAST_FORWARD_BALL_VX = 0.045f
        private const val FAST_BACKWARD_BALL_VX = -0.050f
        private const val HEAVY_TOUCH_SPEED = 0.060f
        private const val MAX_TRANSITION_HISTORY = 16
    }

    private var currentState = FsmState.DEFEND
    private var previousState = FsmState.DEFEND
    private var framesInState = 0
    private var transitionCount = 0
    private var frameIndex = 0L
    private var lastPossession = PossessionSide.UNKNOWN
    private var counterWindowUntilMs = 0L
    private var lastCutDirSign = 1f
    private var lastCutFlipMs = 0L
    private var lastTransition: FsmTransition? = null
    private val transitionHistory = ArrayDeque<FsmTransition>(MAX_TRANSITION_HISTORY)

    @Volatile
    var latestSnapshot: FsmDecisionSnapshot = FsmDecisionSnapshot()
        private set

    fun getRecentTransitions(): List<FsmTransition> = transitionHistory.toList()

    fun evaluate(
        frame: PitchFrameState,
        ctx: MatchContextState,
        nowMs: Long
    ): FsmDecisionSnapshot {
        frameIndex++

        // 1. Track turnover events (AWAY/CONTESTED -> HOME) to open a COUNTER_ATTACK window
        if (frame.possessionSide == PossessionSide.HOME &&
            (lastPossession == PossessionSide.AWAY || lastPossession == PossessionSide.CONTESTED) &&
            frame.ballX < 0.65f
        ) {
            counterWindowUntilMs = nowMs + COUNTER_WINDOW_MS
        } else if (frame.possessionSide == PossessionSide.AWAY) {
            counterWindowUntilMs = 0L
        }
        if (frame.possessionSide != PossessionSide.UNKNOWN) {
            lastPossession = frame.possessionSide
        }

        // 2. Compute live ball velocity (prefer Kalman vx/vy, fallback to frame delta)
        val ballVx = if (frame.ballTrack.detected) frame.ballTrack.vx else frame.ballVelocityX * 30f
        val ballVy = if (frame.ballTrack.detected) frame.ballTrack.vy else 0f
        val ballSpeed = if (frame.ballTrack.detected) frame.ballTrack.speed else abs(ballVx)

        val targetBallX = if (frame.ballTrack.isAerial && frame.ballTrack.timeToLandingSec in 0.08f..1.25f) {
            frame.ballTrack.predictedLandingX
        } else {
            frame.ballX
        }
        val targetBallY = if (frame.ballTrack.isAerial && frame.ballTrack.timeToLandingSec in 0.08f..1.25f) {
            frame.ballTrack.predictedLandingY
        } else {
            frame.ballY
        }

        val distToBall = hypot(targetBallX - frame.playerX, targetBallY - frame.playerY)
        val goalDist = hypot(0.92f - frame.playerX, 0.50f - frame.playerY)
        val passDist = hypot(frame.openTeammateX - frame.playerX, frame.openTeammateY - frame.playerY)
        val teammateOnside = frame.openTeammateX <= frame.offsideLineX + 0.02f
        val isLateGame = ctx.matchPhase == MatchPhase.LATE_GAME || ctx.matchPhase == MatchPhase.STOPPAGE_OR_EXTRA
        val isLeadingLate = isLateGame && ctx.goalDiff > 0
        val isTrailingOrTiedLate = isLateGame && ctx.goalDiff <= 0
        val inCounterWindow = nowMs <= counterWindowUntilMs

        // 3. Evaluate Dynamic Decision Tree branches every frame
        val decision = if (frame.hasBall) {
            evaluateInPossessionTree(
                frame = frame,
                ctx = ctx,
                ballVx = ballVx,
                ballVy = ballVy,
                ballSpeed = ballSpeed,
                goalDist = goalDist,
                passDist = passDist,
                teammateOnside = teammateOnside,
                isLeadingLate = isLeadingLate,
                inCounterWindow = inCounterWindow,
                nowMs = nowMs
            )
        } else {
            evaluateOutOfPossessionTree(
                frame = frame,
                ctx = ctx,
                targetBallX = targetBallX,
                targetBallY = targetBallY,
                distToBall = distToBall,
                ballVx = ballVx,
                ballSpeed = ballSpeed,
                inCounterWindow = inCounterWindow,
                isTrailingOrTiedLate = isTrailingOrTiedLate
            )
        }

        // 4. Commit FSM transition & maintain transition history
        val nextState = decision.state
        if (nextState != currentState) {
            val tr = FsmTransition(
                fromState = currentState,
                toState = nextState,
                reason = decision.reason,
                confidence = decision.confidence,
                ballSpeed = ballSpeed,
                frameIndex = frameIndex,
                timestampMs = nowMs
            )
            previousState = currentState
            currentState = nextState
            framesInState = 1
            transitionCount++
            lastTransition = tr
            if (transitionHistory.size >= MAX_TRANSITION_HISTORY) transitionHistory.removeFirst()
            transitionHistory.addLast(tr)
        } else {
            framesInState++
        }

        val snapshot = FsmDecisionSnapshot(
            state = currentState,
            previousState = previousState,
            reason = decision.reason,
            confidence = decision.confidence,
            action = decision.action,
            framesInState = framesInState,
            transitionCount = transitionCount,
            ballSpeed = ballSpeed,
            lastTransition = lastTransition
        )
        latestSnapshot = snapshot
        return snapshot
    }

    private data class BranchResult(
        val state: FsmState,
        val reason: String,
        val confidence: Float,
        val action: BotAction
    )

    private fun evaluateInPossessionTree(
        frame: PitchFrameState,
        ctx: MatchContextState,
        ballVx: Float,
        ballVy: Float,
        ballSpeed: Float,
        goalDist: Float,
        passDist: Float,
        teammateOnside: Boolean,
        isLeadingLate: Boolean,
        inCounterWindow: Boolean,
        nowMs: Long
    ): BranchResult {
        // Branch A: DEFEND — emergency clearance inside own danger box
        val clearTriggerX = if (ctx.formation == FormationShape.LOW_BLOCK_541) 0.40f else 0.34f
        if (frame.playerX < clearTriggerX && frame.nearestOpponentDist < 0.115f) {
            val safeClearAngle = atan2(frame.openTeammateY - frame.playerY, 0.85f - frame.playerX)
            val clearBtn = if (frame.playerX < 0.25f || ctx.formation == FormationShape.LOW_BLOCK_541) {
                GameButton.C_LOB
            } else {
                GameButton.B_PASS
            }
            val clearHold = if (clearBtn == GameButton.C_LOB) 128L else BotConfig.PASS_HOLD_MS
            return BranchResult(
                state = FsmState.DEFEND,
                reason = "BOX CLEAR",
                confidence = 0.94f,
                action = BotAction.MatchControl(
                    cos(safeClearAngle),
                    sin(safeClearAngle),
                    clearBtn,
                    holdDurationOverrideMs = clearHold
                )
            )
        }

        // Branch B: SHOOT — dynamic scoring window scaled by aggressiveness & goal distance
        val minShootX = if (ctx.aggressiveness >= 0.72f) 0.54f else 0.58f
        if (goalDist < ctx.shootDistanceThreshold && frame.playerX > minShootX) {
            // Aim diagonally across the keeper; compensate slightly for lateral ball velocity
            val aimCornerY = if (frame.playerY < 0.5f) 0.565f else 0.435f
            val velBiasY = (ballVy * 0.08f).coerceIn(-0.025f, 0.025f)
            val angle = atan2((aimCornerY - velBiasY) - frame.playerY, 0.94f - frame.playerX)
            val scaledShotHold = when {
                goalDist < 0.16f -> (BotConfig.SHOT_HOLD_MS * 0.78f).toLong().coerceAtLeast(82L)
                goalDist > 0.27f -> (BotConfig.SHOT_HOLD_MS * (1.08f + ctx.aggressiveness * 0.10f)).toLong().coerceAtMost(220L)
                else -> BotConfig.SHOT_HOLD_MS
            }
            val conf = (0.72f + (ctx.shootDistanceThreshold - goalDist) * 1.4f).coerceIn(0.65f, 0.98f)
            return BranchResult(
                state = FsmState.SHOOT,
                reason = if (goalDist < 0.18f) "1V1 FINISH" else "FAR CORNER",
                confidence = conf,
                action = BotAction.MatchControl(
                    cos(angle),
                    sin(angle),
                    GameButton.A_SHOOT,
                    holdDurationOverrideMs = scaledShotHold
                )
            )
        }

        // Branch C: COUNTER_ATTACK — fast turnover break exploiting forward space & vertical ball momentum
        val hasOpenForwardRun =
            frame.hasOpenTeammate &&
            teammateOnside &&
            frame.openTeammateX > frame.playerX + 0.15f &&
            passDist in 0.16f..0.46f
        val isFastBreak = (inCounterWindow || ballVx >= FAST_FORWARD_BALL_VX) &&
            frame.playerX in 0.24f..0.76f &&
            frame.oppAttackPressure <= 2 &&
            !isLeadingLate

        if (isFastBreak) {
            if (hasOpenForwardRun && (frame.nearestOpponentDist < 0.16f || ballVx >= FAST_FORWARD_BALL_VX)) {
                val leadX = (frame.openTeammateX + 0.07f).coerceAtMost(0.92f)
                val angle = atan2(frame.openTeammateY - frame.playerY, leadX - frame.playerX)
                val useLob = passDist >= 0.22f
                return BranchResult(
                    state = FsmState.COUNTER_ATTACK,
                    reason = if (useLob) "LOFT BREAK" else "FAST BREAK",
                    confidence = 0.89f,
                    action = BotAction.MatchControl(
                        cos(angle),
                        sin(angle),
                        if (useLob) GameButton.C_LOB else GameButton.B_PASS,
                        holdDurationOverrideMs = if (useLob) 108L else 88L
                    )
                )
            }
            if (frame.nearestOpponentDist >= 0.14f) {
                val sprintAngle = atan2(0.50f - frame.playerY, 0.90f - frame.playerX)
                return BranchResult(
                    state = FsmState.COUNTER_ATTACK,
                    reason = "SPRINT CTR",
                    confidence = 0.82f,
                    action = BotAction.MatchControl(cos(sprintAngle), sin(sprintAngle), GameButton.NONE)
                )
            }
        }

        // Branch D: PASS — safe retention late, pressure escape, or ball-speed-aware distribution
        val passTriggerDist = if (ctx.passSafetyBias >= 0.62f) 0.155f else 0.125f
        val wantsSafeRetention =
            (isLeadingLate || ctx.passSafetyBias >= 0.72f) &&
            frame.hasOpenTeammate &&
            frame.playerX < 0.74f &&
            frame.nearestOpponentDist < 0.19f
        val wantsPressurePass = frame.nearestOpponentDist < passTriggerDist && frame.hasOpenTeammate && teammateOnside

        if (wantsSafeRetention || wantsPressurePass) {
            val canLoftedThrough =
                teammateOnside &&
                !wantsSafeRetention &&
                frame.openTeammateX > frame.playerX + 0.15f &&
                passDist in 0.18f..0.44f &&
                (ctx.aggressiveness >= 0.64f ||
                    ctx.formation == FormationShape.HIGH_PRESS_424 ||
                    ctx.formation == FormationShape.ALL_OUT_343 ||
                    BotConfig.ACTIVE_PLAYSTYLE == PlaystyleMode.COUNTER_ATTACK ||
                    frame.playerX in 0.35f..0.70f)

            val leadX = (frame.openTeammateX + if (canLoftedThrough) 0.06f else 0.025f).coerceAtMost(0.92f)
            val angle = atan2(frame.openTeammateY - frame.playerY, leadX - frame.playerX)
            val btn = if (canLoftedThrough) GameButton.C_LOB else GameButton.B_PASS
            val passHold = when {
                wantsSafeRetention -> 60L
                canLoftedThrough -> 105L
                passDist > 0.20f -> 92L
                else -> 62L
            }
            return BranchResult(
                state = FsmState.PASS,
                reason = when {
                    wantsSafeRetention -> "SAFE PASS"
                    canLoftedThrough -> "LOB THROUGH"
                    ballSpeed > 0.08f -> "ONE-TOUCH"
                    else -> "LEAD PASS"
                },
                confidence = if (wantsSafeRetention) 0.88f else 0.84f,
                action = BotAction.MatchControl(
                    cos(angle),
                    sin(angle),
                    btn,
                    holdDurationOverrideMs = passHold
                )
            )
        }

        // Branch E: ATTACK — sharp cut-back, close-control evade, or progressive carry toward goal
        if (frame.nearestOpponentDist < passTriggerDist && frame.hasOpenTeammate && !teammateOnside) {
            if (nowMs - lastCutFlipMs > 900L) {
                lastCutDirSign = if (frame.playerY > 0.50f) -1f else 1f
                lastCutFlipMs = nowMs
            }
            val cutAngle = atan2(lastCutDirSign * 0.85f, -0.35f)
            return BranchResult(
                state = FsmState.ATTACK,
                reason = "CUT-BACK",
                confidence = 0.78f,
                action = BotAction.MatchControl(cos(cutAngle), sin(cutAngle), GameButton.NONE)
            )
        }

        if (frame.nearestOpponentDist < 0.15f && frame.oppCarrierX > frame.playerX - 0.02f) {
            val dodgeSign = if (frame.oppCarrierY >= frame.playerY) -1f else 1f
            val evadeAngle = atan2(dodgeSign * 0.78f, 0.58f)
            return BranchResult(
                state = FsmState.ATTACK,
                reason = "EVADE 1V1",
                confidence = 0.80f,
                action = BotAction.MatchControl(cos(evadeAngle), sin(evadeAngle), GameButton.NONE)
            )
        }

        val dribbleAngle = atan2(0.50f - frame.playerY, 0.88f - frame.playerX)
        return BranchResult(
            state = FsmState.ATTACK,
            reason = "PROGRESS",
            confidence = 0.76f,
            action = BotAction.MatchControl(cos(dribbleAngle), sin(dribbleAngle), GameButton.NONE)
        )
    }

    private fun evaluateOutOfPossessionTree(
        frame: PitchFrameState,
        ctx: MatchContextState,
        targetBallX: Float,
        targetBallY: Float,
        distToBall: Float,
        ballVx: Float,
        ballSpeed: Float,
        inCounterWindow: Boolean,
        isTrailingOrTiedLate: Boolean
    ): BranchResult {
        val isPlayerBehindPlay = frame.playerX > frame.ballX + 0.03f
        val isFrontalOrGoalSide = frame.playerX <= frame.ballX + 0.02f
        val isCounterThreat =
            ballVx < FAST_BACKWARD_BALL_VX && frame.ballX < 0.62f ||
            (frame.oppAttackPressure >= 2 && frame.ballX < BotConfig.DEFENSIVE_RECOVERY_X)
        val angleToBall = atan2(targetBallY - frame.playerY, targetBallX - frame.playerX)

        // Loose-ball rebound volley opportunity right in front of opponent goal
        if (frame.possessionSide == PossessionSide.CONTESTED &&
            targetBallX > 0.70f &&
            distToBall < 0.11f &&
            ballSpeed < 0.14f
        ) {
            val aimCornerY = if (frame.playerY < 0.5f) 0.56f else 0.44f
            val volleyAngle = atan2(aimCornerY - frame.playerY, 0.94f - frame.playerX)
            return BranchResult(
                state = FsmState.SHOOT,
                reason = "REBOUND",
                confidence = 0.79f,
                action = BotAction.MatchControl(cos(volleyAngle), sin(volleyAngle), GameButton.A_SHOOT, holdDurationOverrideMs = 95L)
            )
        }

        // Fast forward loose ball during transition -> COUNTER_ATTACK chase
        if (inCounterWindow && ballVx >= FAST_FORWARD_BALL_VX && targetBallX > frame.playerX && targetBallX > 0.45f) {
            return BranchResult(
                state = FsmState.COUNTER_ATTACK,
                reason = "CHASE LOOSE",
                confidence = 0.81f,
                action = BotAction.MatchControl(cos(angleToBall), sin(angleToBall), GameButton.NONE)
            )
        }

        // DEFEND Branch 1: Smart GK rush on clean 1v1 breakaway
        if (frame.ballX < 0.25f && frame.oppThreatForwardX < 0.27f && frame.oppAttackPressure == 1 && distToBall > 0.16f) {
            return BranchResult(
                state = FsmState.DEFEND,
                reason = "GK RUSH",
                confidence = 0.86f,
                action = BotAction.MatchControl(
                    -0.6f,
                    0f,
                    GameButton.C_LOB,
                    releaseJoystickForPress = true,
                    holdDurationOverrideMs = 135L
                )
            )
        }

        // DEFEND Branch 2: Player caught behind play -> sprint goal-side recovery
        if (isPlayerBehindPlay && frame.ballX < 0.58f) {
            if (distToBall > 0.22f) {
                val recoveryX = (frame.ballX - 0.09f).coerceAtLeast(BotConfig.OUR_GOAL_X + 0.04f)
                val recoveryY = (frame.ballY + BotConfig.OUR_GOAL_Y) * 0.5f
                val recAngle = atan2(recoveryY - frame.playerY, recoveryX - frame.playerX)
                return BranchResult(
                    state = FsmState.DEFEND,
                    reason = "SWITCH BACK",
                    confidence = 0.88f,
                    action = BotAction.MatchControl(cos(recAngle), sin(recAngle), GameButton.C_LOB, holdDurationOverrideMs = 55L)
                )
            }
            val goalSideX = (frame.ballX - 0.065f).coerceAtLeast(BotConfig.OUR_GOAL_X + 0.03f)
            val goalSideY = (frame.ballY * 0.65f) + (BotConfig.OUR_GOAL_Y * 0.35f)
            val recAngle = atan2(goalSideY - frame.playerY, goalSideX - frame.playerX)
            return BranchResult(
                state = FsmState.DEFEND,
                reason = "GOAL-SIDE",
                confidence = 0.85f,
                action = BotAction.MatchControl(cos(recAngle), sin(recAngle), GameButton.NONE)
            )
        }

        // DEFEND Branch 3: Anti-C-Spam passing-lane block against dangerous runner
        val hasDangerousRunner = frame.oppThreatForwardX < frame.ballX - 0.04f
        if (hasDangerousRunner && distToBall > 0.09f && frame.ballX < 0.56f) {
            val laneBlockX = (frame.ballX * 0.40f) + (frame.oppThreatForwardX * 0.60f)
            val laneBlockY = (frame.ballY * 0.45f) + (frame.oppThreatForwardY * 0.55f)
            val blockAngle = atan2(laneBlockY - frame.playerY, laneBlockX - frame.playerX)
            return BranchResult(
                state = FsmState.DEFEND,
                reason = "BLOCK LANE",
                confidence = 0.87f,
                action = BotAction.MatchControl(cos(blockAngle), sin(blockAngle), GameButton.NONE)
            )
        }

        // DEFEND Branch 4: Compact formation hold when ball is beyond our pressing line
        if (targetBallX > ctx.pressingLineX &&
            (ctx.formation == FormationShape.LOW_BLOCK_541 || ctx.formation == FormationShape.COMPACT_442) &&
            distToBall > 0.16f &&
            !isCounterThreat
        ) {
            val anchorX = (ctx.pressingLineX - 0.10f).coerceIn(0.22f, 0.56f)
            val anchorY = (frame.ballY * 0.65f) + (BotConfig.OUR_GOAL_Y * 0.35f)
            val holdAngle = atan2(anchorY - frame.playerY, anchorX - frame.playerX)
            return BranchResult(
                state = FsmState.DEFEND,
                reason = "HOLD ${ctx.formation.code}",
                confidence = 0.84f,
                action = BotAction.MatchControl(cos(holdAngle), sin(holdAngle), GameButton.NONE)
            )
        }

        // PRESS Branch: High-press, aerial landing intercept, NO-JOY B press, or timed frontal A tackle
        val insideOurPenaltyBox = targetBallX < 0.24f
        val opponentHeavyTouch = ballSpeed > HEAVY_TOUCH_SPEED || abs(frame.ballVelocityX) > 0.018f
        val pressUrgency = isTrailingOrTiedLate || isCounterThreat || ctx.aggressiveness >= 0.68f
        val canSlideTackle =
            !insideOurPenaltyBox &&
            isFrontalOrGoalSide &&
            ctx.stamina.activePlayerStamina >= 0.28f &&
            (pressUrgency || opponentHeavyTouch)

        if (distToBall < 0.078f) {
            return BranchResult(
                state = FsmState.PRESS,
                reason = if (insideOurPenaltyBox) "BOX PRESS" else "NO-JOY B",
                confidence = 0.92f,
                action = BotAction.MatchControl(
                    cos(angleToBall),
                    sin(angleToBall),
                    GameButton.B_PASS,
                    releaseJoystickForPress = true,
                    holdDurationOverrideMs = 135L
                )
            )
        }
        if (canSlideTackle && distToBall in 0.078f..ctx.tackleRangeMax) {
            return BranchResult(
                state = FsmState.PRESS,
                reason = if (opponentHeavyTouch) "TACKLE ERR" else "PRESS A",
                confidence = 0.85f,
                action = BotAction.MatchControl(
                    cos(angleToBall),
                    sin(angleToBall),
                    GameButton.A_SHOOT,
                    holdDurationOverrideMs = 95L
                )
            )
        }
        return BranchResult(
            state = FsmState.PRESS,
            reason = when {
                frame.ballTrack.isAerial -> "AIR DROP"
                targetBallX > 0.55f -> "HIGH PRESS"
                else -> "CLOSE DOWN"
            },
            confidence = 0.78f,
            action = BotAction.MatchControl(cos(angleToBall), sin(angleToBall), GameButton.NONE)
        )
    }
}
