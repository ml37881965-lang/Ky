package com.dls.autopilot.vision

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

enum class BallTrackSource {
    YOLO_TFLITE,
    HSV_PITCH_FILTERED,
    KALMAN_COAST,
    NONE
}

data class BallCandidate(
    val x: Float,
    val y: Float,
    val confidence: Float,
    val source: BallTrackSource,
    val boxHeight: Float = 0f,
    val grassRingRatio: Float = 1f
)

data class BallTrackState(
    val x: Float,
    val y: Float,
    val rawX: Float,
    val rawY: Float,
    val vx: Float,
    val vy: Float,
    val speed: Float,
    val confidence: Float,
    val detected: Boolean,
    val isCoasting: Boolean,
    val source: BallTrackSource,
    val isAerial: Boolean,
    val aerialConfidence: Float,
    val predictedLandingX: Float,
    val predictedLandingY: Float,
    val timeToLandingSec: Float,
    val rejectedFalsePositives: Int,
    val trajectoryPoints: List<Pair<Float, Float>>
) {
    companion object {
        val EMPTY = BallTrackState(
            x = 0.5f,
            y = 0.5f,
            rawX = 0.5f,
            rawY = 0.5f,
            vx = 0f,
            vy = 0f,
            speed = 0f,
            confidence = 0f,
            detected = false,
            isCoasting = false,
            source = BallTrackSource.NONE,
            isAerial = false,
            aerialConfidence = 0f,
            predictedLandingX = 0.5f,
            predictedLandingY = 0.5f,
            timeToLandingSec = 0f,
            rejectedFalsePositives = 0,
            trajectoryPoints = emptyList()
        )
    }
}

/**
 * 2D Constant-Velocity Linear Kalman Filter with:
 * - Mahalanobis/distance innovation gating to reject crowd, sponsor-board, and pitch-line spikes
 * - Occlusion coasting (up to MAX_COAST_FRAMES) when hidden behind players or goal nets
 * - Parabolic aerial trajectory & landing-spot predictor using screen-space gravity estimator
 */
class BallKalmanTracker {

    companion object {
        private const val GRAVITY_SCREEN_Y = 0.85f // Effective downward screen-space arc acceleration
        private const val MAX_COAST_FRAMES = 10
        private const val MAX_JUMP_PER_SEC = 2.6f
        private const val BASE_GATE_RADIUS = 0.14f
        private const val PROCESS_NOISE_POS = 0.0025f
        private const val PROCESS_NOISE_VEL = 0.045f
        private const val MEAS_NOISE_YOLO = 0.0012f
        private const val MEAS_NOISE_HSV = 0.0045f
    }

    // State vector: [x, y, vx, vy]
    private var x = 0.5f
    private var y = 0.5f
    private var vx = 0f
    private var vy = 0f

    // Simplified decoupled diagonal covariance for X and Y axes: (posVar, velVar, crossCov)
    private var pXX = 0.05f
    private var pVxVx = 0.25f
    private var pXVx = 0f
    private var pYY = 0.05f
    private var pVyVy = 0.25f
    private var pYVy = 0f

    private var initialized = false
    private var lastUpdateMs = 0L
    private var missedFrames = 0
    private var prevVy = 0f
    private var emaBoxHeight = 0.025f
    private var smoothAerialConf = 0f

    fun reset() {
        initialized = false
        missedFrames = 0
        vx = 0f
        vy = 0f
        prevVy = 0f
        smoothAerialConf = 0f
    }

    fun update(
        candidates: List<BallCandidate>,
        nowMs: Long = System.currentTimeMillis()
    ): BallTrackState {
        val dtSec = if (lastUpdateMs > 0L) {
            ((nowMs - lastUpdateMs) / 1000f).coerceIn(0.016f, 0.25f)
        } else {
            0.05f
        }
        lastUpdateMs = nowMs

        if (initialized) {
            predict(dtSec)
        }

        // Filter out false positives using pitch bounds + Kalman innovation gate
        var rejectedCount = 0
        val gateRadius = (BASE_GATE_RADIUS + hypot(vx, vy) * dtSec * 2.2f + missedFrames * 0.022f)
            .coerceAtMost(0.45f)

        var bestCandidate: BallCandidate? = null
        var bestScore = Float.NEGATIVE_INFINITY

        for (c in candidates) {
            // Hard pitch & crowd/ad-board exclusion
            if (c.y < 0.13f || c.y > 0.91f || c.x < 0.03f || c.x > 0.97f) {
                rejectedCount++
                continue
            }
            // Reject HSV spots with poor grass surround (likely pitch line, sponsor text, or white shirt block)
            if (c.source == BallTrackSource.HSV_PITCH_FILTERED && c.grassRingRatio < 0.25f) {
                rejectedCount++
                continue
            }

            val dist = if (initialized) hypot(c.x - x, c.y - y) else 0f
            if (initialized && dist > gateRadius && c.source != BallTrackSource.YOLO_TFLITE) {
                rejectedCount++
                continue
            }
            if (initialized && c.source == BallTrackSource.YOLO_TFLITE && dist > gateRadius * 1.45f && c.confidence < 0.65f) {
                rejectedCount++
                continue
            }
            // Reject physically impossible teleports
            if (initialized && missedFrames == 0 && dist / dtSec > MAX_JUMP_PER_SEC && c.confidence < 0.72f) {
                rejectedCount++
                continue
            }

            val sourceBonus = if (c.source == BallTrackSource.YOLO_TFLITE) 0.45f else 0f
            val continuityBonus = if (initialized) ((gateRadius - dist) / gateRadius).coerceIn(0f, 1f) * 0.40f else 0f
            val score = c.confidence * 0.65f + sourceBonus + continuityBonus + c.grassRingRatio * 0.20f

            if (score > bestScore) {
                bestScore = score
                bestCandidate = c
            }
        }

        val chosen = bestCandidate
        if (chosen != null) {
            if (!initialized) {
                x = chosen.x
                y = chosen.y
                vx = 0f
                vy = 0f
                pXX = 0.02f
                pYY = 0.02f
                pVxVx = 0.20f
                pVyVy = 0.20f
                pXVx = 0f
                pYVy = 0f
                initialized = true
            } else {
                prevVy = vy
                val rMeas = if (chosen.source == BallTrackSource.YOLO_TFLITE) MEAS_NOISE_YOLO else MEAS_NOISE_HSV
                applyMeasurementUpdate(chosen.x, chosen.y, rMeas)
            }
            if (chosen.boxHeight > 0.004f) {
                emaBoxHeight = emaBoxHeight * 0.85f + chosen.boxHeight * 0.15f
            }
            missedFrames = 0
        } else if (initialized) {
            missedFrames++
            if (missedFrames > MAX_COAST_FRAMES) {
                reset()
                return BallTrackState.EMPTY.copy(rejectedFalsePositives = rejectedCount)
            }
        } else {
            return BallTrackState.EMPTY.copy(rejectedFalsePositives = rejectedCount)
        }

        val speed = hypot(vx, vy)
        val ay = (vy - prevVy) / dtSec
        val boxShrinkHint = if (chosen != null && chosen.boxHeight > 0.004f && emaBoxHeight > 0.008f) {
            ((emaBoxHeight - chosen.boxHeight) / emaBoxHeight).coerceIn(0f, 0.5f)
        } else 0f
        val offGrassHint = if (chosen != null && chosen.grassRingRatio < 0.55f) 0.22f else 0f
        val upwardArcHint = if (vy < -0.26f && speed > 0.38f) 0.38f else 0f
        val gravityCurveHint = if (ay > 0.50f && speed > 0.25f) 0.42f else 0f

        val rawAerial = (upwardArcHint + gravityCurveHint + boxShrinkHint + offGrassHint).coerceIn(0f, 1f)
        smoothAerialConf = smoothAerialConf * 0.65f + rawAerial * 0.35f
        val isAerial = smoothAerialConf >= 0.46f

        // Integrate ballistic landing spot prediction for aerial balls
        val trajectory = mutableListOf<Pair<Float, Float>>()
        var landX = x
        var landY = y
        var landTime = 0f

        if (isAerial) {
            // Solve for time when parabolic vertical motion returns toward pitch level
            val estTime = ((-vy + sqrt((vy * vy + 2f * GRAVITY_SCREEN_Y * 0.10f).coerceAtLeast(0f))) / GRAVITY_SCREEN_Y)
                .coerceIn(0.15f, 1.45f)
            landTime = estTime
            landX = (x + vx * estTime).coerceIn(0.04f, 0.96f)
            landY = (y + vy * estTime + 0.5f * GRAVITY_SCREEN_Y * estTime * estTime).coerceIn(0.14f, 0.90f)
            for (i in 1..5) {
                val t = estTime * (i / 5f)
                val tx = (x + vx * t).coerceIn(0.04f, 0.96f)
                val ty = (y + vy * t + 0.5f * GRAVITY_SCREEN_Y * t * t).coerceIn(0.14f, 0.90f)
                trajectory.add(tx to ty)
            }
        } else if (speed > 0.08f) {
            // Rolling short-horizon prediction (0.25s ahead)
            landTime = 0.25f
            landX = (x + vx * 0.25f).coerceIn(0.04f, 0.96f)
            landY = (y + vy * 0.25f).coerceIn(0.14f, 0.90f)
            trajectory.add(landX to landY)
        }

        val isCoasting = chosen == null && initialized
        val finalSource = chosen?.source ?: BallTrackSource.KALMAN_COAST
        val finalConf = when {
            chosen != null -> chosen.confidence.coerceIn(0f, 1f)
            isCoasting -> (0.70f - missedFrames * 0.06f).coerceAtLeast(0.15f)
            else -> 0f
        }

        return BallTrackState(
            x = x.coerceIn(0f, 1f),
            y = y.coerceIn(0f, 1f),
            rawX = chosen?.x ?: x,
            rawY = chosen?.y ?: y,
            vx = vx,
            vy = vy,
            speed = speed,
            confidence = finalConf,
            detected = initialized,
            isCoasting = isCoasting,
            source = finalSource,
            isAerial = isAerial,
            aerialConfidence = smoothAerialConf,
            predictedLandingX = landX,
            predictedLandingY = landY,
            timeToLandingSec = landTime,
            rejectedFalsePositives = rejectedCount,
            trajectoryPoints = trajectory
        )
    }

    private fun predict(dt: Float) {
        x += vx * dt
        y += vy * dt

        // Velocity damping accounts for turf friction on rolling balls
        val damp = if (smoothAerialConf >= 0.46f) 0.99f else 0.96f
        vx *= damp
        vy *= damp

        val qPos = PROCESS_NOISE_POS * dt
        val qVel = PROCESS_NOISE_VEL * dt

        val newPXX = pXX + 2f * dt * pXVx + dt * dt * pVxVx + qPos
        val newPXVx = pXVx + dt * pVxVx
        val newPVxVx = pVxVx + qVel
        pXX = newPXX
        pXVx = newPXVx
        pVxVx = newPVxVx

        val newPYY = pYY + 2f * dt * pYVy + dt * dt * pVyVy + qPos
        val newPYVy = pYVy + dt * pVyVy
        val newPVyVy = pVyVy + qVel
        pYY = newPYY
        pYVy = newPYVy
        pVyVy = newPVyVy
    }

    private fun applyMeasurementUpdate(measX: Float, measY: Float, rMeas: Float) {
        // X-axis Kalman update
        val sX = pXX + rMeas
        val kX = pXX / sX
        val kVx = pXVx / sX
        val innovX = measX - x
        x += kX * innovX
        vx += kVx * innovX
        val prevPXX = pXX
        val prevPXVx = pXVx
        pXX = (1f - kX) * prevPXX
        pXVx = (1f - kX) * prevPXVx
        pVxVx -= kVx * prevPXVx

        // Y-axis Kalman update
        val sY = pYY + rMeas
        val kY = pYY / sY
        val kVy = pYVy / sY
        val innovY = measY - y
        y += kY * innovY
        vy += kVy * innovY
        val prevPYY = pYY
        val prevPYVy = pYVy
        pYY = (1f - kY) * prevPYY
        pYVy = (1f - kY) * prevPYVy
        pVyVy -= kVy * prevPYVy
    }
}
