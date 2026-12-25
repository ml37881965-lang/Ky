package com.dls.autopilot.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.dls.autopilot.config.BotConfig
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

enum class ScreenState {
    IN_MATCH,
    HALF_TIME,
    TEAM_MANAGEMENT,
    REWARD_OR_MENU,
    REPLAY_OR_AD,
    AD_OR_NETWORK_POPUP
}

enum class SetPieceType {
    NONE,
    CORNER,
    FREE_KICK,
    PENALTY,
    GOAL_KICK
}

enum class PossessionSide {
    HOME,
    AWAY,
    CONTESTED,
    UNKNOWN
}

data class PlayerStaminaReading(
    val activePlayerStamina: Float = 1.0f,
    val teamAvgStamina: Float = 1.0f,
    val fatiguedPlayerCount: Int = 0,
    val criticalRedCount: Int = 0,
    val hasInjuryRisk: Boolean = false
)

data class PitchFrameState(
    val screenState: ScreenState,
    val classification: ScreenClassification,
    val setPieceType: SetPieceType,
    val matchMinute: Int,
    val matchSeconds: Int,
    val homeGoals: Int,
    val awayGoals: Int,
    val ballX: Float,
    val ballY: Float,
    val ballVelocityX: Float,
    val ballDetected: Boolean,
    val ballTrack: BallTrackState,
    val playerSummary: PlayerDetectionResult,
    val playerX: Float,
    val playerY: Float,
    val hasBall: Boolean,
    val possessionSide: PossessionSide,
    val stamina: PlayerStaminaReading,
    val nearestOpponentDist: Float,
    val oppCarrierX: Float,
    val oppCarrierY: Float,
    val oppThreatForwardX: Float,
    val oppThreatForwardY: Float,
    val oppAttackPressure: Int,
    val offsideLineX: Float,
    val openTeammateX: Float,
    val openTeammateY: Float,
    val hasOpenTeammate: Boolean,
    val staminaFatigueCount: Int,
    val injuryDetected: Boolean,
    val ocrTapX: Float,
    val ocrTapY: Float,
    val yoloActive: Boolean
)

class VisionAnalyzer(context: Context) {

    private val yoloDetector = YoloObjectDetector(context)
    private val ballTracker = BallKalmanTracker()
    private val playerTracker = MultiPlayerTracker()
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val ocrBusy = AtomicBoolean(false)

    private var prevBallX = 0.5f
    private var lastOcrMs = 0L
    private var smoothedActiveStamina = 1.0f
    private var smoothedTeamStamina = 1.0f

    // Cached OCR results updated asynchronously without stalling frame rate
    @Volatile private var ocrMatchMinute = 0
    @Volatile private var ocrMatchSeconds = 0
    @Volatile private var ocrHomeGoals = 0
    @Volatile private var ocrAwayGoals = 0
    @Volatile private var ocrSetPiece = SetPieceType.NONE
    @Volatile private var ocrPopupDetected = false
    @Volatile private var ocrHalfTimeOrSubScreen = false
    @Volatile private var ocrMenuButtonDetected = false
    @Volatile private var ocrInMatchHudDetected = false
    @Volatile private var ocrTapX = -1f
    @Volatile private var ocrTapY = -1f

    @Volatile private var cachedOcrLines: List<OcrTextLine> = emptyList()
    @Volatile private var cachedOcrFullText: String = ""
    @Volatile private var cachedHasClock: Boolean = false
    @Volatile private var cachedHasScore: Boolean = false

    @Volatile
    var latestClassification: ScreenClassification = ScreenClassification.EMPTY
        private set

    private val gridCols = 28
    private val gridRows = 16

    fun analyze(bitmap: Bitmap): PitchFrameState {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val now = System.currentTimeMillis()
        if (now - lastOcrMs >= BotConfig.OCR_INTERVAL_MS && ocrBusy.compareAndSet(false, true)) {
            lastOcrMs = now
            runAsyncMlKitOcr(bitmap)
        }

        // Optional TFLite YOLOv8-nano pass when bundled
        val yoloBoxes = if (yoloDetector.isReady) yoloDetector.detect(bitmap) else emptyList()

        val cyanGrid = IntArray(gridCols * gridRows)
        val darkGrid = IntArray(gridCols * gridRows)
        val whiteGrid = IntArray(gridCols * gridRows)
        val greenGrid = IntArray(gridCols * gridRows)
        val oppGrid = IntArray(gridCols * gridRows)
        val hueSinGrid = FloatArray(gridCols * gridRows)
        val hueCosGrid = FloatArray(gridCols * gridRows)
        val satGrid = FloatArray(gridCols * gridRows)
        val valGrid = FloatArray(gridCols * gridRows)
        val sampleCountGrid = IntArray(gridCols * gridRows)
        val radarDots = mutableListOf<RadarPlayerDot>()

        var greenPixels = 0
        var sampledPixels = 0
        var tileSaturatedPixels = 0
        var centerKitColorPixels = 0
        var centerSampledPixels = 0
        var hudBrightPixels = 0
        var hudSampledPixels = 0
        var pinSumX = 0f
        var pinSumY = 0f
        var pinCount = 0

        // Mini-Pitch Radar tracking (nx in 0.42..0.58, ny in 0.65..0.92)
        var radarDeepestOppX = 0.85f
        var radarOpenAllyX = 0.68f
        var radarOpenAllyY = 0.50f
        var radarHasOpenAlly = false

        // Stamina bar fatigue / injury scanner (Squad screen + in-match active bar)
        var fatigueHits = 0
        var criticalRedHits = 0
        var injuryHits = 0
        var squadGreenHits = 0
        var squadYellowHits = 0
        var squadRedHits = 0

        val hsv = FloatArray(3)
        val step = 3

        for (y in (h * 0.08).toInt() until (h * 0.94).toInt() step step) {
            val ny = y.toFloat() / h
            for (x in (w * 0.04).toInt() until (w * 0.96).toInt() step step) {
                val nx = x.toFloat() / w
                val pixel = pixels[y * w + x]
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                Color.RGBToHSV(r, g, b, hsv)
                val hue = hsv[0]
                val sat = hsv[1]
                val valB = hsv[2]

                // A. Mini-Pitch Radar Parser (bottom-center vertical pitch)
                if (nx in 0.42f..0.58f && ny in 0.65f..0.92f) {
                    val pitchNormY = (nx - 0.42f) / 0.16f
                    val pitchNormX = 1f - ((ny - 0.65f) / 0.27f)
                    if (hue in BotConfig.ALLY_CYAN_HUE_MIN..BotConfig.ALLY_CYAN_HUE_MAX && sat >= 0.45f) {
                        if (radarDots.size < 44 && radarDots.none { abs(it.pitchNormX - pitchNormX) < 0.04f && abs(it.pitchNormY - pitchNormY) < 0.04f }) {
                            radarDots.add(RadarPlayerDot(pitchNormX, pitchNormY, isAlly = true))
                        }
                        if (pitchNormX > radarOpenAllyX && pitchNormX < 0.88f) {
                            radarOpenAllyX = pitchNormX
                            radarOpenAllyY = pitchNormY
                            radarHasOpenAlly = true
                        }
                    } else if (valB >= 0.85f && sat <= 0.22f && pitchNormX > 0.35f) {
                        if (radarDots.size < 44 && radarDots.none { abs(it.pitchNormX - pitchNormX) < 0.04f && abs(it.pitchNormY - pitchNormY) < 0.04f }) {
                            radarDots.add(RadarPlayerDot(pitchNormX, pitchNormY, isAlly = false))
                        }
                        if (pitchNormX > radarDeepestOppX) radarDeepestOppX = pitchNormX
                    }
                    continue
                }

                // Track bottom-right A/B/C HUD contrast & skip corner virtual touch controls
                if ((nx < 0.25f && ny > 0.52f) || (nx > 0.72f && ny > 0.50f)) {
                    if (nx > 0.72f && ny > 0.52f) {
                        hudSampledPixels++
                        if (valB >= 0.78f && sat <= 0.24f) hudBrightPixels++
                    }
                    continue
                }

                // Sample center kit-preview zone & menu tile saturation for ScreenStateClassifier
                if (nx in 0.30f..0.70f && ny in 0.20f..0.78f) {
                    centerSampledPixels++
                    if (sat >= 0.45f && valB >= 0.35f) centerKitColorPixels++
                }
                if (sat >= 0.52f && valB >= 0.45f) tileSaturatedPixels++

                // B. Scan green/yellow/red stamina bars on Half-Time / Squad screens
                if (ocrHalfTimeOrSubScreen && ny in 0.25f..0.80f) {
                    if ((hue <= 18f || hue >= 342f) && sat >= 0.62f && valB >= 0.55f) {
                        fatigueHits++
                        squadRedHits++
                        criticalRedHits++
                        if (nx > 0.62f) injuryHits++
                    } else if (hue in 32f..62f && sat >= 0.60f && valB >= 0.60f) {
                        fatigueHits++
                        squadYellowHits++
                    } else if (hue in 82f..145f && sat >= 0.52f && valB >= 0.48f) {
                        squadGreenHits++
                    }
                }

                sampledPixels++
                val col = (nx * gridCols).toInt().coerceIn(0, gridCols - 1)
                val row = (ny * gridRows).toInt().coerceIn(0, gridRows - 1)
                val cellIdx = row * gridCols + col
                val rad = hue * (kotlin.math.PI / 180.0)
                hueSinGrid[cellIdx] += kotlin.math.sin(rad).toFloat()
                hueCosGrid[cellIdx] += kotlin.math.cos(rad).toFloat()
                satGrid[cellIdx] += sat
                valGrid[cellIdx] += valB
                sampleCountGrid[cellIdx]++

                when {
                    hue in BotConfig.ACTIVE_PIN_HUE_MIN..BotConfig.ACTIVE_PIN_HUE_MAX &&
                        sat >= 0.60f && valB >= 0.78f && ny in 0.14f..0.85f -> {
                        pinSumX += nx
                        pinSumY += ny + 0.045f
                        pinCount++
                    }
                    hue in 62f..142f && sat >= 0.24f && valB in 0.16f..0.78f -> {
                        greenPixels++
                        greenGrid[cellIdx]++
                    }
                    hue in BotConfig.ALLY_CYAN_HUE_MIN..BotConfig.ALLY_CYAN_HUE_MAX &&
                        sat >= BotConfig.ALLY_CYAN_SAT_MIN && valB >= BotConfig.ALLY_CYAN_VAL_MIN -> {
                        cyanGrid[cellIdx]++
                    }
                    max(r, max(g, b)) <= BotConfig.ALLY_DARK_STRIPE_MAX_RGB -> {
                        darkGrid[cellIdx]++
                    }
                    valB >= BotConfig.BALL_MIN_VAL && sat <= BotConfig.BALL_MAX_SAT -> {
                        whiteGrid[cellIdx]++
                    }
                    sat >= 0.28f && valB >= 0.22f -> {
                        oppGrid[cellIdx]++
                    }
                }
            }
        }

        val grassRatio = if (sampledPixels > 0) greenPixels.toFloat() / sampledPixels else 0f
        val menuTileSatRatio = if (sampledPixels > 0) tileSaturatedPixels.toFloat() / sampledPixels else 0f
        val centerKitRatio = if (centerSampledPixels > 0) centerKitColorPixels.toFloat() / centerSampledPixels else 0f
        val hudContrastRatio = if (hudSampledPixels > 0) hudBrightPixels.toFloat() / hudSampledPixels else 0f

        val visionFeatures = ScreenVisionFeatures(
            grassRatio = grassRatio,
            menuTileSaturationRatio = menuTileSatRatio,
            centerKitColorRatio = centerKitRatio,
            hudButtonContrastRatio = hudContrastRatio,
            hasClockPattern = cachedHasClock,
            hasScorePattern = cachedHasScore
        )
        val classification = ScreenStateClassifier.classify(
            lines = cachedOcrLines,
            fullTextUpper = cachedOcrFullText,
            vision = visionFeatures,
            nowMs = now
        )
        latestClassification = classification

        val state = when {
            ocrPopupDetected || classification.activeScreen == DetectedScreenType.POPUP_OR_AD -> ScreenState.AD_OR_NETWORK_POPUP
            ocrHalfTimeOrSubScreen && grassRatio < 0.28f -> ScreenState.HALF_TIME
            classification.activeScreen == DetectedScreenType.MATCH_HUD -> ScreenState.IN_MATCH
            classification.activeScreen == DetectedScreenType.LINEUP_SCREEN ||
                classification.activeScreen == DetectedScreenType.HOME_MENU ||
                classification.activeScreen == DetectedScreenType.JERSEY_CUSTOMIZATION -> ScreenState.REWARD_OR_MENU
            ocrMenuButtonDetected && !ocrInMatchHudDetected -> ScreenState.REWARD_OR_MENU
            ocrInMatchHudDetected || grassRatio > 0.26f -> ScreenState.IN_MATCH
            grassRatio > 0.12f -> ScreenState.REPLAY_OR_AD
            else -> classification.toLegacyScreenState()
        }

        var allySumX = 0f
        var allySumY = 0f
        var allyCells = 0
        var bestTeammateX = if (radarHasOpenAlly) radarOpenAllyX else 0.65f
        var bestTeammateY = if (radarHasOpenAlly) radarOpenAllyY else 0.50f

        var oppMinDist = 1.0f
        var oppThreatForwardX = 0.5f
        var oppThreatForwardY = 0.5f
        var oppCarrierX = 0.5f
        var oppCarrierY = 0.5f
        var oppAttackCells = 0

        val ballCandidates = mutableListOf<BallCandidate>()

        val refPx = if (pinCount > 2) pinSumX / pinCount else 0.45f
        val refPy = if (pinCount > 2) pinSumY / pinCount else 0.50f

        for (row in 0 until gridRows) {
            for (col in 0 until gridCols) {
                val idx = row * gridCols + col
                val cx = (col + 0.5f) / gridCols
                val cy = (row + 0.5f) / gridRows

                val cHits = cyanGrid[idx]
                val dHits = darkGrid[idx]
                val isHomeKitCell = (cHits >= 2 && (cHits + dHits) >= 4) || cHits >= 4

                if (isHomeKitCell) {
                    allySumX += cx
                    allySumY += cy
                    allyCells++
                    if (cx > refPx + 0.08f && cx < radarDeepestOppX) {
                        bestTeammateX = cx
                        bestTeammateY = cy
                    }
                } else if (oppGrid[idx] >= 4) {
                    if (cx < oppThreatForwardX) {
                        oppThreatForwardX = cx
                        oppThreatForwardY = cy
                    }
                    if (cx < 0.48f) oppAttackCells++
                    val dist = abs(cx - refPx) + abs(cy - refPy)
                    if (dist < oppMinDist) {
                        oppMinDist = dist
                        oppCarrierX = cx
                        oppCarrierY = cy
                    }
                }

                // False-positive rejection: exclude pitch lines, goal nets, crowd, & ad boards
                val wHits = whiteGrid[idx]
                if (wHits in 2..16 && cy in 0.14f..0.90f) {
                    val leftW = if (col > 0 && whiteGrid[idx - 1] > 2) 1 else 0
                    val rightW = if (col < gridCols - 1 && whiteGrid[idx + 1] > 2) 1 else 0
                    val upW = if (row > 0 && whiteGrid[idx - gridCols] > 2) 1 else 0
                    val downW = if (row < gridRows - 1 && whiteGrid[idx + gridCols] > 2) 1 else 0
                    val horizRun = leftW + rightW
                    val vertRun = upW + downW
                    val whiteNeighbors = horizRun + vertRun

                    // Reject linear white markings (touchline, halfway line, penalty box)
                    if (whiteNeighbors <= 2 && horizRun < 2 && vertRun < 2) {
                        var greenRing = 0
                        var ringCells = 0
                        for (dr in -1..1) {
                            for (dc in -1..1) {
                                val nr = row + dr
                                val nc = col + dc
                                if (nr in 0 until gridRows && nc in 0 until gridCols) {
                                    ringCells++
                                    if (greenGrid[nr * gridCols + nc] >= 3) greenRing++
                                }
                            }
                        }
                        val grassRingRatio = if (ringCells > 0) greenRing.toFloat() / ringCells else 0f
                        if (grassRingRatio >= 0.30f) {
                            val conf = ((wHits / 10f) * 0.65f + grassRingRatio * 0.35f).coerceIn(0.20f, 0.85f)
                            ballCandidates.add(
                                BallCandidate(
                                    x = cx,
                                    y = cy,
                                    confidence = conf,
                                    source = BallTrackSource.HSV_PITCH_FILTERED,
                                    grassRingRatio = grassRingRatio
                                )
                            )
                        }
                    }
                }
            }
        }

        // Fuse TFLite YOLOv8-nano ball detections (already shape/crowd-validated) into Kalman tracker
        for (det in yoloBoxes) {
            if (det.classId == 0) {
                val gc = (det.centerX * gridCols).toInt().coerceIn(0, gridCols - 1)
                val gr = (det.centerY * gridRows).toInt().coerceIn(0, gridRows - 1)
                val localGrass = (greenGrid[gr * gridCols + gc] / 12f).coerceIn(0f, 1f)
                ballCandidates.add(
                    BallCandidate(
                        x = det.centerX,
                        y = det.centerY,
                        confidence = det.confidence,
                        source = BallTrackSource.YOLO_TFLITE,
                        boxHeight = det.height,
                        grassRingRatio = localGrass
                    )
                )
            }
        }

        val ballTrack = if (state == ScreenState.IN_MATCH) {
            ballTracker.update(ballCandidates, now)
        } else {
            ballTracker.reset()
            BallTrackState.EMPTY
        }

        val ballDetected = ballTrack.detected
        val bx = ballTrack.x
        val by = ballTrack.y
        val ballVelX = bx - prevBallX
        prevBallX = bx

        val px = when {
            pinCount > 2 -> pinSumX / pinCount
            allyCells > 0 -> allySumX / allyCells
            else -> 0.45f
        }
        val py = when {
            pinCount > 2 -> pinSumY / pinCount
            allyCells > 0 -> allySumY / allyCells
            else -> 0.5f
        }
        val hasBall = ballDetected && !ballTrack.isAerial && abs(bx - px) < 0.07f && abs(by - py) < 0.09f

        val playerSummary = if (state == ScreenState.IN_MATCH) {
            playerTracker.update(
                yoloBoxes = yoloBoxes,
                gridCols = gridCols,
                gridRows = gridRows,
                cyanGrid = cyanGrid,
                darkGrid = darkGrid,
                oppGrid = oppGrid,
                hueSinGrid = hueSinGrid,
                hueCosGrid = hueCosGrid,
                satGrid = satGrid,
                valGrid = valGrid,
                sampleCountGrid = sampleCountGrid,
                radarDots = radarDots,
                activePlayerX = px,
                activePlayerY = py,
                hasActivePin = pinCount > 2,
                nowMs = now
            )
        } else {
            playerTracker.reset()
            PlayerDetectionResult.EMPTY
        }

        // C. In-match active player stamina bar sampling (directly beneath active player pin)
        val staminaReading = if (state == ScreenState.IN_MATCH && pinCount > 2) {
            var barGreen = 0
            var barYellow = 0
            var barRed = 0
            var barTotal = 0
            val sx0 = ((px - 0.040f) * w).toInt().coerceIn(0, w - 1)
            val sx1 = ((px + 0.040f) * w).toInt().coerceIn(0, w - 1)
            val sy0 = ((py + 0.032f) * h).toInt().coerceIn(0, h - 1)
            val sy1 = ((py + 0.095f) * h).toInt().coerceIn(0, h - 1)
            val barHsv = FloatArray(3)
            for (sy in sy0..sy1 step 2) {
                for (sx in sx0..sx1 step 2) {
                    val p = pixels[sy * w + sx]
                    Color.RGBToHSV(Color.red(p), Color.green(p), Color.blue(p), barHsv)
                    val bh = barHsv[0]
                    val bs = barHsv[1]
                    val bv = barHsv[2]
                    if (bs >= 0.55f && bv >= 0.52f) {
                        when {
                            bh <= 20f || bh >= 340f -> { barRed++; barTotal++ }
                            bh in 32f..62f -> { barYellow++; barTotal++ }
                            bh in 82f..145f -> { barGreen++; barTotal++ }
                        }
                    }
                }
            }
            val minuteDecayPrior = (1f - (ocrMatchMinute / 115f) * 0.52f).coerceIn(0.35f, 1.0f)
            val sampledActive = if (barTotal >= 6) {
                ((barGreen * 1.0f + barYellow * 0.52f + barRed * 0.18f) / barTotal).coerceIn(0.10f, 1.0f)
            } else {
                minuteDecayPrior
            }
            smoothedActiveStamina = smoothedActiveStamina * 0.82f + sampledActive * 0.18f
            val teamPrior = (minuteDecayPrior * 0.6f + smoothedActiveStamina * 0.4f).coerceIn(0.18f, 1.0f)
            smoothedTeamStamina = smoothedTeamStamina * 0.90f + teamPrior * 0.10f
            val inMatchFatigued = (if (smoothedActiveStamina < 0.42f) 1 else 0) +
                (if (smoothedTeamStamina < 0.46f) 2 else 0)
            PlayerStaminaReading(
                activePlayerStamina = smoothedActiveStamina,
                teamAvgStamina = smoothedTeamStamina,
                fatiguedPlayerCount = inMatchFatigued,
                criticalRedCount = if (smoothedActiveStamina < 0.28f || barRed > barGreen + barYellow) 1 else 0,
                hasInjuryRisk = injuryHits > 24
            )
        } else if (ocrHalfTimeOrSubScreen) {
            val totalSquad = (squadGreenHits + squadYellowHits + squadRedHits).coerceAtLeast(1)
            val teamRatio = ((squadGreenHits * 1.0f + squadYellowHits * 0.50f + squadRedHits * 0.15f) / totalSquad).coerceIn(0.10f, 1.0f)
            smoothedTeamStamina = smoothedTeamStamina * 0.70f + teamRatio * 0.30f
            PlayerStaminaReading(
                activePlayerStamina = smoothedActiveStamina,
                teamAvgStamina = smoothedTeamStamina,
                fatiguedPlayerCount = (fatigueHits / 18).coerceAtMost(11),
                criticalRedCount = (criticalRedHits / 18).coerceAtMost(11),
                hasInjuryRisk = injuryHits > 24
            )
        } else {
            val minuteDecay = (1f - (ocrMatchMinute / 115f) * 0.48f).coerceIn(0.40f, 1.0f)
            PlayerStaminaReading(
                activePlayerStamina = smoothedActiveStamina.coerceAtMost(minuteDecay + 0.15f),
                teamAvgStamina = minuteDecay,
                fatiguedPlayerCount = 0,
                criticalRedCount = 0,
                hasInjuryRisk = false
            )
        }

        // D. Live ball possession classifier fusing active pin + closest tracked teammate vs opponent
        val possessionSide = if (state != ScreenState.IN_MATCH || !ballDetected) {
            PossessionSide.UNKNOWN
        } else if (hasBall) {
            PossessionSide.HOME
        } else {
            var nearestAllyDist = Float.MAX_VALUE
            var nearestOppDist = Float.MAX_VALUE
            for (p in playerSummary.players) {
                val d = kotlin.math.hypot(p.centerX - bx, p.centerY - by)
                when (p.team) {
                    PlayerTeam.TEAMMATE, PlayerTeam.GOALKEEPER_ALLY -> if (d < nearestAllyDist) nearestAllyDist = d
                    PlayerTeam.OPPONENT, PlayerTeam.GOALKEEPER_OPP -> if (d < nearestOppDist) nearestOppDist = d
                    else -> Unit
                }
            }
            when {
                nearestAllyDist < 0.085f && nearestAllyDist + 0.025f < nearestOppDist -> PossessionSide.HOME
                nearestOppDist < 0.085f && nearestOppDist + 0.025f < nearestAllyDist -> PossessionSide.AWAY
                nearestAllyDist < 0.10f && nearestOppDist < 0.10f -> PossessionSide.CONTESTED
                nearestAllyDist + 0.05f < nearestOppDist -> PossessionSide.HOME
                nearestOppDist + 0.05f < nearestAllyDist -> PossessionSide.AWAY
                else -> PossessionSide.CONTESTED
            }
        }

        return PitchFrameState(
            screenState = state,
            classification = classification,
            setPieceType = if (state == ScreenState.IN_MATCH) ocrSetPiece else SetPieceType.NONE,
            matchMinute = ocrMatchMinute,
            matchSeconds = ocrMatchSeconds,
            homeGoals = ocrHomeGoals,
            awayGoals = ocrAwayGoals,
            ballX = bx,
            ballY = by,
            ballVelocityX = ballVelX,
            ballDetected = ballDetected,
            ballTrack = ballTrack,
            playerSummary = playerSummary,
            playerX = px,
            playerY = py,
            hasBall = hasBall,
            possessionSide = possessionSide,
            stamina = staminaReading,
            nearestOpponentDist = oppMinDist,
            oppCarrierX = oppCarrierX,
            oppCarrierY = oppCarrierY,
            oppThreatForwardX = oppThreatForwardX,
            oppThreatForwardY = oppThreatForwardY,
            oppAttackPressure = oppAttackCells.coerceAtMost(5),
            offsideLineX = radarDeepestOppX,
            openTeammateX = bestTeammateX.coerceIn(0.18f, 0.88f),
            openTeammateY = bestTeammateY.coerceIn(0.18f, 0.82f),
            hasOpenTeammate = allyCells >= 2 || radarHasOpenAlly,
            staminaFatigueCount = staminaReading.fatiguedPlayerCount,
            injuryDetected = staminaReading.hasInjuryRisk,
            ocrTapX = ocrTapX,
            ocrTapY = ocrTapY,
            yoloActive = yoloDetector.isReady
        )
    }

    private fun runAsyncMlKitOcr(source: Bitmap) {
        val copy = source.copy(Bitmap.Config.ARGB_8888, false)
        val w = copy.width.toFloat()
        val h = copy.height.toFloat()
        val inputImage = InputImage.fromBitmap(copy, 0)

        textRecognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                var foundPopup = false
                var foundHalfTime = false
                var foundMenuBtn = false
                var detectedSetPiece = SetPieceType.NONE
                var bestTapX = -1f
                var bestTapY = -1f

                val fullUpper = visionText.text.uppercase()
                var clockMatchFound = false
                var scoreMatchFound = false
                val clockRegex = Regex("""\b(\d{1,2}):([0-5]\d)\b""")
                val scoreRegex = Regex("""\b(\d{1,2})\s*[-:]\s*(\d{1,2})\b""")

                val hasControlHud =
                    fullUpper.contains("HARD KICK") ||
                    fullUpper.contains("LOW KICK") ||
                    fullUpper.contains("LOFTED KICK") ||
                    fullUpper.contains("ATTACKING") ||
                    fullUpper.contains("DEFENSIVE") ||
                    fullUpper.contains("BALANCED")

                val isLineupWeatherScreen =
                    fullUpper.contains("FORM BOOST") ||
                    fullUpper.contains("RAIN") ||
                    fullUpper.contains("SNOW") ||
                    fullUpper.contains("CLEAR")

                when {
                    fullUpper.contains("CORNER") -> detectedSetPiece = SetPieceType.CORNER
                    fullUpper.contains("FREE KICK") -> detectedSetPiece = SetPieceType.FREE_KICK
                    fullUpper.contains("PENALTY") -> detectedSetPiece = SetPieceType.PENALTY
                    fullUpper.contains("GOAL KICK") -> detectedSetPiece = SetPieceType.GOAL_KICK
                }

                var bestPriority = -1
                val parsedLines = mutableListOf<OcrTextLine>()
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        val txt = line.text.uppercase().trim()
                        val box = line.boundingBox ?: block.boundingBox ?: continue
                        val cx = box.centerX() / w
                        val cy = box.centerY() / h
                        parsedLines.add(OcrTextLine(textUpper = txt, centerX = cx, centerY = cy))

                        // Scoreboard timer & scoreline parser (top-left match HUD strip preferred)
                        if (cy < 0.16f && cx < 0.50f && !isLineupWeatherScreen) {
                            val cm = clockRegex.find(txt)
                            if (cm != null && !clockMatchFound) {
                                val mins = cm.groupValues[1].toIntOrNull()
                                val secs = cm.groupValues[2].toIntOrNull()
                                if (mins != null && secs != null && mins in 0..120) {
                                    // Reject obvious OCR drop glitches mid-match (allow kick-off reset)
                                    val isReset = mins <= 1 && ocrMatchMinute > 80
                                    if (isReset || ocrMatchMinute == 0 || mins >= ocrMatchMinute - 2) {
                                        ocrMatchMinute = mins
                                        ocrMatchSeconds = secs
                                    }
                                    clockMatchFound = true
                                }
                            }
                            if (!scoreMatchFound && !txt.contains(":")) {
                                val sm = scoreRegex.find(txt)
                                if (sm != null) {
                                    val hg = sm.groupValues[1].toIntOrNull()
                                    val ag = sm.groupValues[2].toIntOrNull()
                                    if (hg != null && ag != null && hg in 0..19 && ag in 0..19) {
                                        ocrHomeGoals = hg
                                        ocrAwayGoals = ag
                                        scoreMatchFound = true
                                    }
                                }
                            }
                        }

                        val priority = when {
                            txt.contains("NO THANKS") || txt.contains("CLOSE") || txt.contains("RETRY") || txt.contains("CONNECTION") || txt.contains("DISMISS") -> {
                                foundPopup = true
                                100
                            }
                            txt.contains("HALF TIME") || txt.contains("TEAM MANAGEMENT") || txt.contains("SUBSTITUT") -> {
                                foundHalfTime = true
                                if (txt.contains("SUBSTITUT") || txt.contains("CONTINUE")) 85 else -1
                            }
                            txt.contains("KICK OFF") || txt.contains("NEXT MATCH") || txt.contains("PLAY MATCH") || txt.contains("PLAY NOW") || txt == "PLAY" -> {
                                foundMenuBtn = true
                                95
                            }
                            txt.contains("CAREER") && cy in 0.10f..0.46f && cx < 0.52f -> {
                                foundMenuBtn = true
                                88
                            }
                            txt.contains("TAP TO CONTINUE") || txt.contains("CONTINUE") || txt.contains("CLAIM") || txt.contains("COLLECT") -> {
                                foundMenuBtn = true
                                75
                            }
                            txt == "NEXT" || txt == "OK" || txt.contains("SKIP") -> 65
                            else -> -1
                        }

                        if (priority > bestPriority) {
                            bestPriority = priority
                            bestTapX = cx
                            bestTapY = cy
                        }
                    }
                }

                // Fallback full-text regex only if top-left line boxes were missed
                if (!clockMatchFound && !isLineupWeatherScreen) {
                    val cm = clockRegex.find(fullUpper)
                    if (cm != null) {
                        val mins = cm.groupValues[1].toIntOrNull()?.coerceIn(0, 120)
                        val secs = cm.groupValues[2].toIntOrNull()?.coerceIn(0, 59)
                        if (mins != null && secs != null) {
                            ocrMatchMinute = mins
                            ocrMatchSeconds = secs
                            clockMatchFound = true
                        }
                    }
                }
                if (!scoreMatchFound && hasControlHud) {
                    val sm = Regex("""\b(\d{1,2})\s*-\s*(\d{1,2})\b""").find(fullUpper)
                    if (sm != null) {
                        val hg = sm.groupValues[1].toIntOrNull()
                        val ag = sm.groupValues[2].toIntOrNull()
                        if (hg != null && ag != null && hg in 0..19 && ag in 0..19) {
                            ocrHomeGoals = hg
                            ocrAwayGoals = ag
                            scoreMatchFound = true
                        }
                    }
                }

                val hasMatchHud = hasControlHud || (clockMatchFound && !isLineupWeatherScreen)

                cachedOcrLines = parsedLines
                cachedOcrFullText = fullUpper
                cachedHasClock = clockMatchFound
                cachedHasScore = scoreMatchFound

                ocrSetPiece = detectedSetPiece
                ocrPopupDetected = foundPopup
                ocrHalfTimeOrSubScreen = foundHalfTime
                ocrMenuButtonDetected = foundMenuBtn
                ocrInMatchHudDetected = hasMatchHud
                ocrTapX = bestTapX
                ocrTapY = bestTapY
            }
            .addOnCompleteListener {
                copy.recycle()
                ocrBusy.set(false)
            }
    }

    fun close() {
        yoloDetector.close()
        textRecognizer.close()
    }
}
