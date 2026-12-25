package com.dls.autopilot.engine

import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.vision.PitchFrameState
import com.dls.autopilot.vision.PlayerTeam
import com.dls.autopilot.vision.ScreenState
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

enum class ActionVectorType {
    MOVE_ARROW,
    DRIBBLE_ARROW,
    PASS_TARGET,
    LOB_PASS_TARGET,
    SHOT_PATH,
    CLEARANCE_PATH,
    INTERCEPT_ARROW,
    TACKLE_ARROW,
    PRESS_TARGET,
    SET_PIECE_SWIPE,
    MENU_TAP,
    AERIAL_LANDING
}

data class NormalizedPoint(val x: Float, val y: Float)

data class ActionVector(
    val type: ActionVectorType,
    val fromX: Float,
    val fromY: Float,
    val toX: Float,
    val toY: Float,
    val ctrlX: Float? = null,
    val ctrlY: Float? = null,
    val label: String,
    val confidence: Float = 1f,
    val isPrimary: Boolean = true,
    val targetPlayerId: Int? = null,
    val button: GameButton = GameButton.NONE
)

data class MappedTouchExecution(
    val joystickCenterX: Float,
    val joystickCenterY: Float,
    val joystickTargetX: Float,
    val joystickTargetY: Float,
    val joystickDx: Float,
    val joystickDy: Float,
    val joystickRadiusRatio: Float,
    val activeButton: GameButton,
    val buttonX: Float,
    val buttonY: Float,
    val releaseJoystickForPress: Boolean,
    val holdDurationMs: Long,
    val swipeStart: NormalizedPoint? = null,
    val swipeCtrl: NormalizedPoint? = null,
    val swipeEnd: NormalizedPoint? = null,
    val menuTap: NormalizedPoint? = null
)

data class ActionOverlayPlan(
    val ballX: Float,
    val ballY: Float,
    val activePlayerX: Float,
    val activePlayerY: Float,
    val activePlayerId: Int?,
    val primaryVector: ActionVector?,
    val secondaryVectors: List<ActionVector>,
    val aerialTrajectory: List<Pair<Float, Float>>,
    val touchMapping: MappedTouchExecution,
    val timestampMs: Long
)

/**
 * Single source of truth that converts (PitchFrameState, BotAction) into visual
 * on-screen vectors (directional arrows, pass targets, shot paths, aerial landing)
 * AND exact normalized AccessibilityService touch coordinates.
 */
object ActionVectorMapper {

    fun buildPlan(frame: PitchFrameState, action: BotAction): ActionOverlayPlan {
        val now = System.currentTimeMillis()
        val activeBox = frame.playerSummary.players.firstOrNull { it.isActiveControlled }
        val playerX = activeBox?.centerX ?: frame.playerX
        val playerY = activeBox?.centerY ?: frame.playerY
        val ballX = frame.ballX.coerceIn(0.02f, 0.98f)
        val ballY = frame.ballY.coerceIn(0.02f, 0.98f)

        val secondary = mutableListOf<ActionVector>()

        // Candidate open teammate pass targets from tracked 22-player detections
        if (frame.screenState == ScreenState.IN_MATCH && frame.hasBall) {
            val allies = frame.playerSummary.players
                .filter {
                    (it.team == PlayerTeam.TEAMMATE || it.team == PlayerTeam.GOALKEEPER_ALLY) &&
                        !it.isActiveControlled &&
                        it.centerX <= frame.offsideLineX + 0.03f
                }
                .sortedBy { hypot(it.centerX - playerX, it.centerY - playerY) }
                .filter { hypot(it.centerX - playerX, it.centerY - playerY) in 0.09f..0.48f }
                .take(3)

            for (ally in allies) {
                secondary.add(
                    ActionVector(
                        type = ActionVectorType.PASS_TARGET,
                        fromX = ballX,
                        fromY = ballY,
                        toX = ally.centerX.coerceIn(0.03f, 0.97f),
                        toY = ally.centerY.coerceIn(0.05f, 0.95f),
                        label = "T#${ally.trackingId}",
                        confidence = ally.confidence,
                        isPrimary = false,
                        targetPlayerId = ally.trackingId,
                        button = GameButton.B_PASS
                    )
                )
            }
        }

        // Aerial landing spot indicator when ball is airborne
        val aerialTrajectory = if (frame.screenState == ScreenState.IN_MATCH && frame.ballTrack.isAerial) {
            secondary.add(
                ActionVector(
                    type = ActionVectorType.AERIAL_LANDING,
                    fromX = ballX,
                    fromY = ballY,
                    toX = frame.ballTrack.predictedLandingX.coerceIn(0.03f, 0.97f),
                    toY = frame.ballTrack.predictedLandingY.coerceIn(0.05f, 0.95f),
                    label = "DROP ${"%.1f".format(frame.ballTrack.timeToLandingSec)}s",
                    isPrimary = false
                )
            )
            frame.ballTrack.trajectoryPoints
        } else {
            emptyList()
        }

        val (primary, mapping) = when (action) {
            is BotAction.MenuTap -> {
                val pt = NormalizedPoint(action.normX.coerceIn(0.02f, 0.98f), action.normY.coerceIn(0.02f, 0.98f))
                ActionVector(
                    type = ActionVectorType.MENU_TAP,
                    fromX = pt.x,
                    fromY = pt.y,
                    toX = pt.x,
                    toY = pt.y,
                    label = "TAP"
                ) to MappedTouchExecution(
                    joystickCenterX = BotConfig.JOYSTICK_X,
                    joystickCenterY = BotConfig.JOYSTICK_Y,
                    joystickTargetX = BotConfig.JOYSTICK_X,
                    joystickTargetY = BotConfig.JOYSTICK_Y,
                    joystickDx = 0f,
                    joystickDy = 0f,
                    joystickRadiusRatio = BotConfig.JOYSTICK_RADIUS_RATIO,
                    activeButton = GameButton.NONE,
                    buttonX = 0f,
                    buttonY = 0f,
                    releaseJoystickForPress = false,
                    holdDurationMs = 75L,
                    menuTap = pt
                )
            }
            is BotAction.TacticToggle -> {
                val pt = NormalizedPoint(action.normX.coerceIn(0.02f, 0.98f), action.normY.coerceIn(0.02f, 0.98f))
                ActionVector(
                    type = ActionVectorType.MENU_TAP,
                    fromX = pt.x,
                    fromY = pt.y,
                    toX = pt.x,
                    toY = pt.y,
                    label = "STANCE"
                ) to MappedTouchExecution(
                    joystickCenterX = BotConfig.JOYSTICK_X,
                    joystickCenterY = BotConfig.JOYSTICK_Y,
                    joystickTargetX = BotConfig.JOYSTICK_X,
                    joystickTargetY = BotConfig.JOYSTICK_Y,
                    joystickDx = 0f,
                    joystickDy = 0f,
                    joystickRadiusRatio = BotConfig.JOYSTICK_RADIUS_RATIO,
                    activeButton = GameButton.NONE,
                    buttonX = 0f,
                    buttonY = 0f,
                    releaseJoystickForPress = false,
                    holdDurationMs = 65L,
                    menuTap = pt
                )
            }
            is BotAction.WatchdogReset -> {
                val pt = NormalizedPoint(action.normX.coerceIn(0.02f, 0.98f), action.normY.coerceIn(0.02f, 0.98f))
                ActionVector(
                    type = ActionVectorType.MENU_TAP,
                    fromX = pt.x,
                    fromY = pt.y,
                    toX = pt.x,
                    toY = pt.y,
                    label = if (action.useBackFallback) "BACK" else "DISMISS"
                ) to MappedTouchExecution(
                    joystickCenterX = BotConfig.JOYSTICK_X,
                    joystickCenterY = BotConfig.JOYSTICK_Y,
                    joystickTargetX = BotConfig.JOYSTICK_X,
                    joystickTargetY = BotConfig.JOYSTICK_Y,
                    joystickDx = 0f,
                    joystickDy = 0f,
                    joystickRadiusRatio = BotConfig.JOYSTICK_RADIUS_RATIO,
                    activeButton = GameButton.NONE,
                    buttonX = 0f,
                    buttonY = 0f,
                    releaseJoystickForPress = false,
                    holdDurationMs = 75L,
                    menuTap = if (action.useBackFallback) null else pt
                )
            }
            is BotAction.CurvedSwipe -> {
                val s = NormalizedPoint(action.startX, action.startY)
                val c = NormalizedPoint(action.ctrlX, action.ctrlY)
                val e = NormalizedPoint(action.endX, action.endY)
                ActionVector(
                    type = ActionVectorType.SET_PIECE_SWIPE,
                    fromX = s.x,
                    fromY = s.y,
                    toX = e.x,
                    toY = e.y,
                    ctrlX = c.x,
                    ctrlY = c.y,
                    label = "SWIPE ${action.durationMs}ms"
                ) to MappedTouchExecution(
                    joystickCenterX = BotConfig.JOYSTICK_X,
                    joystickCenterY = BotConfig.JOYSTICK_Y,
                    joystickTargetX = BotConfig.JOYSTICK_X,
                    joystickTargetY = BotConfig.JOYSTICK_Y,
                    joystickDx = 0f,
                    joystickDy = 0f,
                    joystickRadiusRatio = BotConfig.JOYSTICK_RADIUS_RATIO,
                    activeButton = GameButton.NONE,
                    buttonX = 0f,
                    buttonY = 0f,
                    releaseJoystickForPress = false,
                    holdDurationMs = action.durationMs,
                    swipeStart = s,
                    swipeCtrl = c,
                    swipeEnd = e
                )
            }
            is BotAction.MatchControl -> mapMatchControl(frame, ballX, ballY, playerX, playerY, action)
            BotAction.Idle -> null to MappedTouchExecution(
                joystickCenterX = BotConfig.JOYSTICK_X,
                joystickCenterY = BotConfig.JOYSTICK_Y,
                joystickTargetX = BotConfig.JOYSTICK_X,
                joystickTargetY = BotConfig.JOYSTICK_Y,
                joystickDx = 0f,
                joystickDy = 0f,
                joystickRadiusRatio = BotConfig.JOYSTICK_RADIUS_RATIO,
                activeButton = GameButton.NONE,
                buttonX = 0f,
                buttonY = 0f,
                releaseJoystickForPress = false,
                holdDurationMs = 0L
            )
        }

        return ActionOverlayPlan(
            ballX = ballX,
            ballY = ballY,
            activePlayerX = playerX,
            activePlayerY = playerY,
            activePlayerId = activeBox?.trackingId,
            primaryVector = primary,
            secondaryVectors = secondary,
            aerialTrajectory = aerialTrajectory,
            touchMapping = mapping,
            timestampMs = now
        )
    }

    private fun mapMatchControl(
        frame: PitchFrameState,
        ballX: Float,
        ballY: Float,
        playerX: Float,
        playerY: Float,
        action: BotAction.MatchControl
    ): Pair<ActionVector, MappedTouchExecution> {
        val originX = if (frame.hasBall) ballX else playerX
        val originY = if (frame.hasBall) ballY else playerY
        val mag = hypot(action.joyDx, action.joyDy).coerceAtLeast(0.001f)
        val unitDx = action.joyDx / mag
        val unitDy = action.joyDy / mag

        val (btnX, btnY, defaultHold) = when (action.button) {
            GameButton.A_SHOOT -> Triple(BotConfig.BUTTON_A_X, BotConfig.BUTTON_A_Y, BotConfig.SHOT_HOLD_MS)
            GameButton.B_PASS -> Triple(BotConfig.BUTTON_B_X, BotConfig.BUTTON_B_Y, BotConfig.PASS_HOLD_MS)
            GameButton.C_LOB -> Triple(BotConfig.BUTTON_C_X, BotConfig.BUTTON_C_Y, 108L)
            GameButton.NONE -> Triple(0f, 0f, 0L)
        }
        val holdMs = if (action.holdDurationOverrideMs > 0L) action.holdDurationOverrideMs else defaultHold

        val nearestTargetAlly = frame.playerSummary.players
            .filter { (it.team == PlayerTeam.TEAMMATE || it.team == PlayerTeam.GOALKEEPER_ALLY) && !it.isActiveControlled }
            .minByOrNull { hypot(it.centerX - frame.openTeammateX, it.centerY - frame.openTeammateY) }

        val vector = when {
            frame.hasBall && action.button == GameButton.A_SHOOT -> {
                val goalY = if (playerY < 0.5f) 0.565f else 0.435f
                val tx = 0.94f
                val ty = goalY
                ActionVector(
                    type = ActionVectorType.SHOT_PATH,
                    fromX = originX,
                    fromY = originY,
                    toX = tx,
                    toY = ty,
                    ctrlX = (originX + tx) * 0.5f,
                    ctrlY = ((originY + ty) * 0.5f - if (playerY < 0.5f) 0.045f else -0.045f).coerceIn(0.08f, 0.92f),
                    label = "SHOT A · ${holdMs}ms",
                    button = GameButton.A_SHOOT
                )
            }
            frame.hasBall && action.button == GameButton.C_LOB -> {
                val isClearance = playerX < 0.25f
                val tx = if (isClearance) 0.85f else (frame.openTeammateX + 0.06f).coerceIn(0.10f, 0.94f)
                val ty = frame.openTeammateY.coerceIn(0.08f, 0.92f)
                ActionVector(
                    type = if (isClearance) ActionVectorType.CLEARANCE_PATH else ActionVectorType.LOB_PASS_TARGET,
                    fromX = originX,
                    fromY = originY,
                    toX = tx,
                    toY = ty,
                    ctrlX = (originX + tx) * 0.5f,
                    ctrlY = ((originY + ty) * 0.5f - 0.12f).coerceIn(0.06f, 0.92f),
                    label = if (isClearance) "CLEAR C" else "LOB C ${nearestTargetAlly?.let { "→ T#${it.trackingId}" } ?: ""}",
                    targetPlayerId = if (isClearance) null else nearestTargetAlly?.trackingId,
                    button = GameButton.C_LOB
                )
            }
            frame.hasBall && action.button == GameButton.B_PASS -> {
                val tx = (frame.openTeammateX + 0.02f).coerceIn(0.08f, 0.94f)
                val ty = frame.openTeammateY.coerceIn(0.08f, 0.92f)
                ActionVector(
                    type = ActionVectorType.PASS_TARGET,
                    fromX = originX,
                    fromY = originY,
                    toX = tx,
                    toY = ty,
                    label = "PASS B ${nearestTargetAlly?.let { "→ T#${it.trackingId}" } ?: ""}",
                    targetPlayerId = nearestTargetAlly?.trackingId,
                    button = GameButton.B_PASS
                )
            }
            !frame.hasBall && action.button == GameButton.B_PASS && action.releaseJoystickForPress -> {
                ActionVector(
                    type = ActionVectorType.PRESS_TARGET,
                    fromX = playerX,
                    fromY = playerY,
                    toX = ballX,
                    toY = ballY,
                    label = "NO-JOY B",
                    button = GameButton.B_PASS
                )
            }
            !frame.hasBall && action.button == GameButton.A_SHOOT -> {
                ActionVector(
                    type = ActionVectorType.TACKLE_ARROW,
                    fromX = playerX,
                    fromY = playerY,
                    toX = ballX,
                    toY = ballY,
                    label = "TACKLE A",
                    button = GameButton.A_SHOOT
                )
            }
            !frame.hasBall && frame.ballTrack.isAerial -> {
                ActionVector(
                    type = ActionVectorType.INTERCEPT_ARROW,
                    fromX = playerX,
                    fromY = playerY,
                    toX = frame.ballTrack.predictedLandingX.coerceIn(0.04f, 0.96f),
                    toY = frame.ballTrack.predictedLandingY.coerceIn(0.06f, 0.94f),
                    label = "INTERCEPT",
                    button = action.button
                )
            }
            else -> {
                val len = if (frame.hasBall) 0.16f else 0.14f
                val tx = (originX + unitDx * len).coerceIn(0.04f, 0.96f)
                val ty = (originY + unitDy * len).coerceIn(0.06f, 0.94f)
                ActionVector(
                    type = if (frame.hasBall) ActionVectorType.DRIBBLE_ARROW else ActionVectorType.MOVE_ARROW,
                    fromX = originX,
                    fromY = originY,
                    toX = tx,
                    toY = ty,
                    label = if (frame.hasBall) "DRIBBLE" else "MOVE",
                    button = action.button
                )
            }
        }

        // Direct aspect-aware joystick target matching DlsAccessibilityService.mapJoystickRadius()
        val refW = BotConfig.REF_WIDTH.toFloat().coerceAtLeast(1f)
        val refH = BotConfig.REF_HEIGHT.toFloat().coerceAtLeast(1f)
        val shortEdge = minOf(refW, refH)
        val joyTargetX = (BotConfig.JOYSTICK_X + (unitDx * BotConfig.JOYSTICK_RADIUS_RATIO * shortEdge) / refW).coerceIn(0.02f, 0.98f)
        val joyTargetY = (BotConfig.JOYSTICK_Y + (unitDy * BotConfig.JOYSTICK_RADIUS_RATIO * shortEdge) / refH).coerceIn(0.02f, 0.98f)

        val mapping = MappedTouchExecution(
            joystickCenterX = BotConfig.JOYSTICK_X,
            joystickCenterY = BotConfig.JOYSTICK_Y,
            joystickTargetX = joyTargetX,
            joystickTargetY = joyTargetY,
            joystickDx = unitDx,
            joystickDy = unitDy,
            joystickRadiusRatio = BotConfig.JOYSTICK_RADIUS_RATIO,
            activeButton = action.button,
            buttonX = btnX,
            buttonY = btnY,
            releaseJoystickForPress = action.releaseJoystickForPress,
            holdDurationMs = holdMs
        )

        return vector to mapping
    }
}
