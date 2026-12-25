package com.dls.autopilot.vision

import com.dls.autopilot.config.BotConfig
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class PlayerTeam {
    TEAMMATE,
    OPPONENT,
    GOALKEEPER_ALLY,
    GOALKEEPER_OPP,
    UNKNOWN
}

data class PlayerBoundingBox(
    val trackingId: Int, // Unique ID: 1..11 home/teammates, 12..22 away/opponents
    val team: PlayerTeam,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val centerX: Float,
    val centerY: Float,
    val velocityX: Float,
    val velocityY: Float,
    val jerseyHue: Float,
    val jerseySaturation: Float,
    val jerseyDarkRatio: Float,
    val confidence: Float,
    val isActiveControlled: Boolean,
    val source: String
)

data class PlayerDetectionResult(
    val players: List<PlayerBoundingBox>,
    val teammateCount: Int,
    val opponentCount: Int,
    val activePlayerId: Int
) {
    companion object {
        val EMPTY = PlayerDetectionResult(emptyList(), 0, 0, -1)
    }
}

data class RadarPlayerDot(
    val pitchNormX: Float,
    val pitchNormY: Float,
    val isAlly: Boolean
)

data class RawPlayerObservation(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val centerX: Float,
    val centerY: Float,
    val jerseyHue: Float,
    val jerseySat: Float,
    val jerseyVal: Float,
    val darkRatio: Float,
    val teamHint: PlayerTeam?,
    val confidence: Float,
    val source: String
)

/**
 * Adaptive HSV jersey classifier separating teammates from opponents (including GKs).
 * Learns the opponent kit hue online using circular hue averaging while rejecting
 * grass tones and high-contrast referee anomalies.
 */
class JerseyColorMatcher {
    private var oppHueSinSum = 0f
    private var oppHueCosSum = 0f
    private var oppSamples = 0
    private var learnedOppHue = -1f
    private var learnedOppIsLight = false
    private var lightVotes = 0
    private var darkVotes = 0

    private val allyCenterHue: Float
        get() = (BotConfig.ALLY_CYAN_HUE_MIN + BotConfig.ALLY_CYAN_HUE_MAX) * 0.5f

    fun reset() {
        oppHueSinSum = 0f
        oppHueCosSum = 0f
        oppSamples = 0
        learnedOppHue = -1f
        lightVotes = 0
        darkVotes = 0
        learnedOppIsLight = false
    }

    private fun circularHueDist(h1: Float, h2: Float): Float {
        val d = abs(h1 - h2) % 360f
        return if (d > 180f) 360f - d else d
    }

    fun observeOpponentSample(hue: Float, sat: Float, valB: Float) {
        if (sat >= 0.25f) {
            val rad = hue * (PI / 180.0)
            oppHueSinSum += sin(rad).toFloat()
            oppHueCosSum += cos(rad).toFloat()
            oppSamples++
            if (oppSamples >= 3) {
                var avg = (atan2(oppHueSinSum, oppHueCosSum) * (180.0 / PI)).toFloat()
                if (avg < 0f) avg += 360f
                learnedOppHue = avg
            }
        }
        if (valB >= 0.72f) lightVotes++ else darkVotes++
        learnedOppIsLight = lightVotes > darkVotes
    }

    fun classifyJersey(
        hue: Float,
        sat: Float,
        valB: Float,
        darkRatio: Float,
        centerX: Float,
        hint: PlayerTeam? = null
    ): PlayerTeam {
        if (hint == PlayerTeam.TEAMMATE) {
            return if (centerX < 0.14f) PlayerTeam.GOALKEEPER_ALLY else PlayerTeam.TEAMMATE
        }
        if (hint == PlayerTeam.OPPONENT) {
            return if (centerX > 0.86f) PlayerTeam.GOALKEEPER_OPP else PlayerTeam.OPPONENT
        }
        if (hint == PlayerTeam.GOALKEEPER_ALLY || hint == PlayerTeam.GOALKEEPER_OPP) {
            return hint
        }

        val matchesAllyHue = hue in BotConfig.ALLY_CYAN_HUE_MIN..BotConfig.ALLY_CYAN_HUE_MAX &&
            sat >= (BotConfig.ALLY_CYAN_SAT_MIN * 0.78f) &&
            valB >= (BotConfig.ALLY_CYAN_VAL_MIN * 0.78f)
        val allyHueDist = circularHueDist(hue, allyCenterHue)

        if (matchesAllyHue || (allyHueDist <= 22f && sat >= 0.30f && darkRatio >= 0.12f)) {
            return if (centerX < 0.14f) PlayerTeam.GOALKEEPER_ALLY else PlayerTeam.TEAMMATE
        }

        // Exclude grass / referee neon-yellow false positives if no strong jersey match
        val isGrassHue = hue in 62f..142f && sat >= 0.24f && valB < 0.72f
        if (isGrassHue && darkRatio < 0.2f) return PlayerTeam.UNKNOWN

        val oppMatch = if (learnedOppHue >= 0f && sat >= 0.22f) {
            circularHueDist(hue, learnedOppHue) <= 36f
        } else {
            (sat >= 0.26f && allyHueDist > 32f) || (valB >= 0.78f && sat <= 0.25f)
        }

        if (oppMatch || (learnedOppIsLight && valB >= 0.72f && sat <= 0.28f)) {
            observeOpponentSample(hue, sat, valB)
            return if (centerX > 0.86f) PlayerTeam.GOALKEEPER_OPP else PlayerTeam.OPPONENT
        }

        return PlayerTeam.UNKNOWN
    }
}

/**
 * Tracks all 22 players on the pitch (max 11 home/teammates with IDs 1..11,
 * max 11 away/opponents with IDs 12..22) by fusing:
 * - TFLite YOLOv8-nano detections (when bundled)
 * - Connected-component HSV jersey blobs on the main pitch view
 * - Bottom-center Mini-Pitch Radar dots (for off-screen players to maintain full 22-player roster)
 */
class MultiPlayerTracker {

    companion object {
        const val MAX_PLAYERS = 22
        const val MAX_PER_TEAM = 11
        private const val MAX_MISSED_FRAMES = 8
        private const val MAX_MATCH_DIST = 0.135f
        private const val DEFAULT_BOX_W = 0.036f
        private const val DEFAULT_BOX_H = 0.088f
    }

    private data class TrackRecord(
        val id: Int,
        var team: PlayerTeam,
        var left: Float,
        var top: Float,
        var right: Float,
        var bottom: Float,
        var cx: Float,
        var cy: Float,
        var vx: Float,
        var vy: Float,
        var jerseyHue: Float,
        var jerseySat: Float,
        var darkRatio: Float,
        var confidence: Float,
        var source: String,
        var missedFrames: Int = 0
    )

    private val jerseyMatcher = JerseyColorMatcher()
    private val tracks = mutableListOf<TrackRecord>()
    private var lastUpdateMs = 0L

    fun reset() {
        tracks.clear()
        jerseyMatcher.reset()
        lastUpdateMs = 0L
    }

    fun update(
        yoloBoxes: List<YoloDetection>,
        gridCols: Int,
        gridRows: Int,
        cyanGrid: IntArray,
        darkGrid: IntArray,
        oppGrid: IntArray,
        hueSinGrid: FloatArray,
        hueCosGrid: FloatArray,
        satGrid: FloatArray,
        valGrid: FloatArray,
        sampleCountGrid: IntArray,
        radarDots: List<RadarPlayerDot>,
        activePlayerX: Float,
        activePlayerY: Float,
        hasActivePin: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): PlayerDetectionResult {
        val dtSec = if (lastUpdateMs > 0L) {
            ((nowMs - lastUpdateMs) / 1000f).coerceIn(0.016f, 0.25f)
        } else 0.05f
        lastUpdateMs = nowMs

        // Predict existing tracks forward smoothly
        for (t in tracks) {
            t.cx = (t.cx + t.vx * dtSec).coerceIn(0.02f, 0.98f)
            t.cy = (t.cy + t.vy * dtSec).coerceIn(0.10f, 0.94f)
            val hw = (t.right - t.left) * 0.5f
            val hh = (t.bottom - t.top) * 0.5f
            t.left = (t.cx - hw).coerceIn(0f, 1f)
            t.right = (t.cx + hw).coerceIn(0f, 1f)
            t.top = (t.cy - hh).coerceIn(0f, 1f)
            t.bottom = (t.cy + hh).coerceIn(0f, 1f)
            t.vx *= 0.85f
            t.vy *= 0.85f
        }

        val observations = mutableListOf<RawPlayerObservation>()

        // 1. TFLite YOLOv8-nano player boxes (classId: 1=ally, 2=opponent, 3=gk)
        for (det in yoloBoxes) {
            if (det.classId !in 1..3) continue
            val col = (det.centerX * gridCols).toInt().coerceIn(0, gridCols - 1)
            val row = (det.centerY * gridRows).toInt().coerceIn(0, gridRows - 1)
            val idx = row * gridCols + col
            val n = sampleCountGrid[idx].coerceAtLeast(1)
            val avgHue = computeHueDeg(hueSinGrid[idx], hueCosGrid[idx])
            val avgSat = (satGrid[idx] / n).coerceIn(0f, 1f)
            val avgVal = (valGrid[idx] / n).coerceIn(0f, 1f)
            val darkR = (darkGrid[idx].toFloat() / n).coerceIn(0f, 1f)
            val hint = when (det.classId) {
                1 -> PlayerTeam.TEAMMATE
                2 -> PlayerTeam.OPPONENT
                3 -> if (det.centerX < 0.5f) PlayerTeam.GOALKEEPER_ALLY else PlayerTeam.GOALKEEPER_OPP
                else -> null
            }
            val resolvedTeam = jerseyMatcher.classifyJersey(avgHue, avgSat, avgVal, darkR, det.centerX, hint)
            observations.add(
                RawPlayerObservation(
                    left = (det.centerX - det.width * 0.5f).coerceIn(0f, 1f),
                    top = (det.centerY - det.height * 0.5f).coerceIn(0f, 1f),
                    right = (det.centerX + det.width * 0.5f).coerceIn(0f, 1f),
                    bottom = (det.centerY + det.height * 0.5f).coerceIn(0f, 1f),
                    centerX = det.centerX,
                    centerY = det.centerY,
                    jerseyHue = avgHue,
                    jerseySat = avgSat,
                    jerseyVal = avgVal,
                    darkRatio = darkR,
                    teamHint = resolvedTeam,
                    confidence = det.confidence,
                    source = "YOLO"
                )
            )
        }

        // 2. Connected-component player blobs from 28x16 HSV pitch grid
        val visited = BooleanArray(gridCols * gridRows)
        for (row in 0 until gridRows) {
            for (col in 0 until gridCols) {
                val startIdx = row * gridCols + col
                if (visited[startIdx]) continue
                val startTeam = classifyCell(startIdx, cyanGrid, darkGrid, oppGrid)
                if (startTeam == PlayerTeam.UNKNOWN) continue

                var minC = col
                var maxC = col
                var minR = row
                var maxR = row
                var sumSin = 0f
                var sumCos = 0f
                var sumSat = 0f
                var sumVal = 0f
                var sumDark = 0
                var totalSamples = 0
                var cellCount = 0

                val queue = ArrayDeque<Int>()
                queue.add(startIdx)
                visited[startIdx] = true

                while (queue.isNotEmpty() && cellCount < 6) {
                    val cur = queue.removeFirst()
                    val cr = cur / gridCols
                    val cc = cur % gridCols
                    cellCount++
                    minC = min(minC, cc)
                    maxC = max(maxC, cc)
                    minR = min(minR, cr)
                    maxR = max(maxR, cr)

                    sumSin += hueSinGrid[cur]
                    sumCos += hueCosGrid[cur]
                    sumSat += satGrid[cur]
                    sumVal += valGrid[cur]
                    sumDark += darkGrid[cur]
                    totalSamples += sampleCountGrid[cur]

                    val neighbors = arrayOf(
                        (cr - 1) to cc,
                        (cr + 1) to cc,
                        cr to (cc - 1),
                        cr to (cc + 1)
                    )
                    for ((nr, nc) in neighbors) {
                        if (nr in 0 until gridRows && nc in 0 until gridCols) {
                            val nIdx = nr * gridCols + nc
                            if (!visited[nIdx] && classifyCell(nIdx, cyanGrid, darkGrid, oppGrid) == startTeam) {
                                visited[nIdx] = true
                                queue.add(nIdx)
                            }
                        }
                    }
                }

                val cx = ((minC + maxC + 1) * 0.5f) / gridCols
                val cy = ((minR + maxR + 1) * 0.5f) / gridRows
                // Skip HUD corners and scoreboard strip
                if (cy < 0.13f || cy > 0.90f) continue
                if ((cx < 0.24f && cy > 0.53f) || (cx > 0.73f && cy > 0.51f)) continue

                val rawW = (((maxC - minC + 1).toFloat() / gridCols) * 0.95f).coerceIn(DEFAULT_BOX_W * 0.78f, 0.068f)
                val rawH = (((maxR - minR + 1).toFloat() / gridRows) * 1.15f).coerceIn(DEFAULT_BOX_H * 0.75f, 0.145f)
                val left = (cx - rawW * 0.5f).coerceIn(0f, 1f)
                val right = (cx + rawW * 0.5f).coerceIn(0f, 1f)
                val top = (cy - rawH * 0.5f).coerceIn(0f, 1f)
                val bottom = (cy + rawH * 0.5f).coerceIn(0f, 1f)

                val denom = totalSamples.coerceAtLeast(1)
                val avgHue = computeHueDeg(sumSin, sumCos)
                val avgSat = (sumSat / denom).coerceIn(0f, 1f)
                val avgVal = (sumVal / denom).coerceIn(0f, 1f)
                val darkRatio = (sumDark.toFloat() / denom).coerceIn(0f, 1f)
                val resolvedTeam = jerseyMatcher.classifyJersey(avgHue, avgSat, avgVal, darkRatio, cx, startTeam)
                if (resolvedTeam == PlayerTeam.UNKNOWN) continue

                // Deduplicate against higher-priority YOLO boxes
                val overlapsYolo = observations.any { o -> o.source == "YOLO" && hypot(o.centerX - cx, o.centerY - cy) < 0.055f }
                if (!overlapsYolo) {
                    observations.add(
                        RawPlayerObservation(
                            left = left,
                            top = top,
                            right = right,
                            bottom = bottom,
                            centerX = cx,
                            centerY = cy,
                            jerseyHue = avgHue,
                            jerseySat = avgSat,
                            jerseyVal = avgVal,
                            darkRatio = darkRatio,
                            teamHint = resolvedTeam,
                            confidence = (0.48f + cellCount * 0.07f).coerceAtMost(0.86f),
                            source = "HSV+RADAR"
                        )
                    )
                }
            }
        }

        // 3. Fuse Mini-Pitch Radar dots to cover off-screen players up to full 22-player roster
        for (dot in radarDots) {
            val mappedX = (0.06f + dot.pitchNormX * 0.88f).coerceIn(0.05f, 0.95f)
            val mappedY = (0.17f + dot.pitchNormY * 0.68f).coerceIn(0.16f, 0.86f)
            val team = if (dot.isAlly) {
                if (dot.pitchNormX < 0.14f) PlayerTeam.GOALKEEPER_ALLY else PlayerTeam.TEAMMATE
            } else {
                if (dot.pitchNormX > 0.86f) PlayerTeam.GOALKEEPER_OPP else PlayerTeam.OPPONENT
            }
            val alreadyOnScreen = observations.any { hypot(it.centerX - mappedX, it.centerY - mappedY) < 0.09f && isSameSide(it.teamHint ?: PlayerTeam.UNKNOWN, team) }
            if (!alreadyOnScreen) {
                val hw = DEFAULT_BOX_W * 0.42f
                val hh = DEFAULT_BOX_H * 0.42f
                observations.add(
                    RawPlayerObservation(
                        left = (mappedX - hw).coerceIn(0f, 1f),
                        top = (mappedY - hh).coerceIn(0f, 1f),
                        right = (mappedX + hw).coerceIn(0f, 1f),
                        bottom = (mappedY + hh).coerceIn(0f, 1f),
                        centerX = mappedX,
                        centerY = mappedY,
                        jerseyHue = if (dot.isAlly) 190f else 0f,
                        jerseySat = if (dot.isAlly) 0.7f else 0.1f,
                        jerseyVal = 0.85f,
                        darkRatio = if (dot.isAlly) 0.25f else 0.05f,
                        teamHint = team,
                        confidence = 0.42f,
                        source = "MINI_RADAR"
                    )
                )
            }
        }

        // 4. Cap to max 11 teammates + max 11 opponents (22 total) prioritized by confidence
        val allyObs = observations
            .filter { isHomeSide(it.teamHint ?: PlayerTeam.UNKNOWN) }
            .sortedByDescending { it.confidence }
            .take(MAX_PER_TEAM)
        val oppObs = observations
            .filter { isAwaySide(it.teamHint ?: PlayerTeam.UNKNOWN) }
            .sortedByDescending { it.confidence }
            .take(MAX_PER_TEAM)
        val cappedObs = allyObs + oppObs

        // 5. Minimum-cost ID association (greedy sorted cost pairs)
        val matchedTrackIndices = mutableSetOf<Int>()
        val matchedObsIndices = mutableSetOf<Int>()
        val pairs = mutableListOf<Triple<Int, Int, Float>>()

        for (ti in tracks.indices) {
            val t = tracks[ti]
            for (oi in cappedObs.indices) {
                val o = cappedObs[oi]
                val dist = hypot(t.cx - o.centerX, t.cy - o.centerY)
                if (dist > MAX_MATCH_DIST) continue
                val teamPenalty = if (isSameSide(t.team, o.teamHint ?: PlayerTeam.UNKNOWN)) 0f else 0.085f
                val iouPenalty = (1f - boxIou(t.left, t.top, t.right, t.bottom, o.left, o.top, o.right, o.bottom)) * 0.04f
                pairs.add(Triple(ti, oi, dist + teamPenalty + iouPenalty))
            }
        }
        pairs.sortBy { it.third }

        for ((ti, oi, _) in pairs) {
            if (ti in matchedTrackIndices || oi in matchedObsIndices) continue
            matchedTrackIndices.add(ti)
            matchedObsIndices.add(oi)
            val t = tracks[ti]
            val o = cappedObs[oi]
            t.vx = ((o.centerX - t.cx) / dtSec).coerceIn(-1.5f, 1.5f)
            t.vy = ((o.centerY - t.cy) / dtSec).coerceIn(-1.5f, 1.5f)
            t.cx = o.centerX
            t.cy = o.centerY
            t.left = o.left
            t.top = o.top
            t.right = o.right
            t.bottom = o.bottom
            t.team = o.teamHint ?: t.team
            t.jerseyHue = o.jerseyHue
            t.jerseySat = o.jerseySat
            t.darkRatio = o.darkRatio
            t.confidence = o.confidence
            t.source = o.source
            t.missedFrames = 0
        }

        // Age unmatched tracks & drop stale ones
        for (ti in tracks.indices) {
            if (ti !in matchedTrackIndices) {
                tracks[ti].missedFrames++
            }
        }
        tracks.removeAll { it.missedFrames > MAX_MISSED_FRAMES }

        // Spawn new tracks with unique slot IDs: 1..11 (home/teammates), 12..22 (away/opponents)
        for (oi in cappedObs.indices) {
            if (oi in matchedObsIndices) continue
            if (tracks.size >= MAX_PLAYERS) break
            val o = cappedObs[oi]
            val team = o.teamHint ?: PlayerTeam.UNKNOWN
            val nextId = allocateUniqueId(team) ?: continue
            tracks.add(
                TrackRecord(
                    id = nextId,
                    team = team,
                    left = o.left,
                    top = o.top,
                    right = o.right,
                    bottom = o.bottom,
                    cx = o.centerX,
                    cy = o.centerY,
                    vx = 0f,
                    vy = 0f,
                    jerseyHue = o.jerseyHue,
                    jerseySat = o.jerseySat,
                    darkRatio = o.darkRatio,
                    confidence = o.confidence,
                    source = o.source
                )
            )
        }

        // Tag the active controlled teammate under the green pin
        var activeId = -1
        var bestPinDist = 0.085f
        if (hasActivePin) {
            for (t in tracks) {
                if (isHomeSide(t.team)) {
                    val d = hypot(t.cx - activePlayerX, t.cy - activePlayerY)
                    if (d < bestPinDist) {
                        bestPinDist = d
                        activeId = t.id
                    }
                }
            }
        }

        val boxes = tracks
            .sortedBy { it.id }
            .take(MAX_PLAYERS)
            .map { t ->
                PlayerBoundingBox(
                    trackingId = t.id,
                    team = t.team,
                    left = t.left,
                    top = t.top,
                    right = t.right,
                    bottom = t.bottom,
                    centerX = t.cx,
                    centerY = t.cy,
                    velocityX = t.vx,
                    velocityY = t.vy,
                    jerseyHue = t.jerseyHue,
                    jerseySaturation = t.jerseySat,
                    jerseyDarkRatio = t.darkRatio,
                    confidence = t.confidence,
                    isActiveControlled = t.id == activeId,
                    source = t.source
                )
            }

        return PlayerDetectionResult(
            players = boxes,
            teammateCount = boxes.count { isHomeSide(it.team) },
            opponentCount = boxes.count { isAwaySide(it.team) },
            activePlayerId = activeId
        )
    }

    private fun allocateUniqueId(team: PlayerTeam): Int? {
        val used = tracks.map { it.id }.toSet()
        val range = if (isHomeSide(team)) 1..11 else 12..22
        return range.firstOrNull { it !in used } ?: (1..22).firstOrNull { it !in used }
    }

    private fun classifyCell(
        idx: Int,
        cyanGrid: IntArray,
        darkGrid: IntArray,
        oppGrid: IntArray
    ): PlayerTeam {
        val cHits = cyanGrid[idx]
        val dHits = darkGrid[idx]
        return when {
            (cHits >= 2 && (cHits + dHits) >= 4) || cHits >= 4 -> PlayerTeam.TEAMMATE
            oppGrid[idx] >= 4 -> PlayerTeam.OPPONENT
            else -> PlayerTeam.UNKNOWN
        }
    }

    private fun isHomeSide(team: PlayerTeam): Boolean =
        team == PlayerTeam.TEAMMATE || team == PlayerTeam.GOALKEEPER_ALLY

    private fun isAwaySide(team: PlayerTeam): Boolean =
        team == PlayerTeam.OPPONENT || team == PlayerTeam.GOALKEEPER_OPP

    private fun isSameSide(a: PlayerTeam, b: PlayerTeam): Boolean =
        (isHomeSide(a) && isHomeSide(b)) || (isAwaySide(a) && isAwaySide(b))

    private fun computeHueDeg(sinSum: Float, cosSum: Float): Float {
        if (sinSum == 0f && cosSum == 0f) return 0f
        var deg = (atan2(sinSum, cosSum) * (180.0 / PI)).toFloat()
        if (deg < 0f) deg += 360f
        return deg
    }

    private fun boxIou(
        aL: Float, aT: Float, aR: Float, aB: Float,
        bL: Float, bT: Float, bR: Float, bB: Float
    ): Float {
        val iw = max(0f, min(aR, bR) - max(aL, bL))
        val ih = max(0f, min(aB, bB) - max(aT, bT))
        val inter = iw * ih
        val areaA = max(0f, aR - aL) * max(0f, aB - aT)
        val areaB = max(0f, bR - bL) * max(0f, bB - bT)
        val union = areaA + areaB - inter
        return if (union > 0f) inter / union else 0f
    }
}
