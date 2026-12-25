package com.dls.autopilot.vision

import kotlin.math.abs

enum class DetectedScreenType(val shortLabel: String) {
    HOME_MENU("HOME"),
    LINEUP_SCREEN("LINEUP"),
    JERSEY_CUSTOMIZATION("KIT"),
    MATCH_HUD("MATCH"),
    HALF_TIME_OR_SUBS("HT/SUB"),
    POPUP_OR_AD("POPUP"),
    REPLAY_OR_TRANSITION("REPLAY"),
    UNKNOWN("WAIT")
}

data class OcrTextLine(
    val textUpper: String,
    val centerX: Float,
    val centerY: Float
)

data class ScreenVisionFeatures(
    val grassRatio: Float,
    val menuTileSaturationRatio: Float,
    val centerKitColorRatio: Float,
    val hudButtonContrastRatio: Float,
    val hasClockPattern: Boolean,
    val hasScorePattern: Boolean
)

/**
 * Structured output describing the currently active DLS screen with calibrated
 * confidence scores [0f..1f] across all supported screen classes.
 */
data class ScreenClassification(
    val activeScreen: DetectedScreenType,
    val confidence: Float,
    val scores: Map<DetectedScreenType, Float>,
    val matchedKeywords: List<String>,
    val grassRatio: Float,
    val ocrAvailable: Boolean,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val isHighConfidence: Boolean
        get() = confidence >= 0.65f

    fun scoreOf(screen: DetectedScreenType): Float = scores[screen] ?: 0f

    fun toLegacyScreenState(): ScreenState {
        return when (activeScreen) {
            DetectedScreenType.MATCH_HUD -> ScreenState.IN_MATCH
            DetectedScreenType.HALF_TIME_OR_SUBS -> ScreenState.HALF_TIME
            DetectedScreenType.POPUP_OR_AD -> ScreenState.AD_OR_NETWORK_POPUP
            DetectedScreenType.REPLAY_OR_TRANSITION -> ScreenState.REPLAY_OR_AD
            DetectedScreenType.HOME_MENU,
            DetectedScreenType.LINEUP_SCREEN,
            DetectedScreenType.JERSEY_CUSTOMIZATION,
            DetectedScreenType.UNKNOWN -> ScreenState.REWARD_OR_MENU
        }
    }

    companion object {
        val EMPTY = ScreenClassification(
            activeScreen = DetectedScreenType.UNKNOWN,
            confidence = 0f,
            scores = DetectedScreenType.values().associateWith { 0f },
            matchedKeywords = emptyList(),
            grassRatio = 0f,
            ocrAvailable = false
        )
    }
}

/**
 * Fuses ML Kit OCR keywords + spatial zones with live HSV vision ratios to classify
 * the Home Menu, Lineup Screen, Jersey Customization, Match HUD, Half-Time/Subs,
 * Popups, and Replays with calibrated confidence scores.
 */
object ScreenStateClassifier {

    private val gameProgressRegex = Regex("""GAME\s+\d+\s+OF\s+\d+""")
    private val tempRegex = Regex("""\d{1,2}\s*°?\s*C\b""")

    fun classify(
        lines: List<OcrTextLine>,
        fullTextUpper: String,
        vision: ScreenVisionFeatures,
        nowMs: Long = System.currentTimeMillis()
    ): ScreenClassification {
        val raw = mutableMapOf<DetectedScreenType, Float>().apply {
            DetectedScreenType.values().forEach { put(it, 0f) }
        }
        val keywordHits = mutableMapOf<DetectedScreenType, MutableList<String>>().apply {
            DetectedScreenType.values().forEach { put(it, mutableListOf()) }
        }

        fun addEvidence(type: DetectedScreenType, weight: Float, keyword: String? = null) {
            raw[type] = (raw[type] ?: 0f) + weight
            if (keyword != null) {
                val list = keywordHits[type]
                if (list != null && !list.contains(keyword)) list.add(keyword)
            }
        }

        // --- 1. Vision signals (always available even between OCR frames) ---
        when {
            vision.grassRatio >= 0.34f -> addEvidence(DetectedScreenType.MATCH_HUD, 0.38f)
            vision.grassRatio in 0.24f..0.34f -> {
                addEvidence(DetectedScreenType.MATCH_HUD, 0.20f)
                addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.16f)
                addEvidence(DetectedScreenType.REPLAY_OR_TRANSITION, 0.18f)
            }
            vision.grassRatio in 0.12f..0.24f -> {
                addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.22f)
                addEvidence(DetectedScreenType.REPLAY_OR_TRANSITION, 0.26f)
            }
            else -> {
                addEvidence(DetectedScreenType.HOME_MENU, 0.16f)
                addEvidence(DetectedScreenType.JERSEY_CUSTOMIZATION, 0.14f)
            }
        }

        if (vision.hudButtonContrastRatio >= 0.18f && vision.grassRatio >= 0.22f) {
            addEvidence(DetectedScreenType.MATCH_HUD, 0.16f)
        }
        if (vision.menuTileSaturationRatio >= 0.26f && vision.grassRatio < 0.14f) {
            addEvidence(DetectedScreenType.HOME_MENU, 0.18f)
        }
        if (vision.centerKitColorRatio >= 0.18f && vision.grassRatio < 0.16f) {
            addEvidence(DetectedScreenType.JERSEY_CUSTOMIZATION, 0.15f)
        }

        // --- 2. Global OCR text signals ---
        val ocrAvailable = lines.isNotEmpty() || fullTextUpper.isNotBlank()
        val hasLineupWeather = fullTextUpper.contains("FORM BOOST") ||
            fullTextUpper.contains("3X LEGENDARY") ||
            fullTextUpper.contains("RAIN") ||
            fullTextUpper.contains("SNOW") ||
            fullTextUpper.contains("CLEAR") ||
            tempRegex.containsMatchIn(fullTextUpper)

        val hasControlHud = fullTextUpper.contains("HARD KICK") ||
            fullTextUpper.contains("LOW KICK") ||
            fullTextUpper.contains("LOFTED KICK")

        if (fullTextUpper.contains("HARD KICK")) addEvidence(DetectedScreenType.MATCH_HUD, 0.48f, "HARD KICK")
        if (fullTextUpper.contains("LOW KICK")) addEvidence(DetectedScreenType.MATCH_HUD, 0.48f, "LOW KICK")
        if (fullTextUpper.contains("LOFTED KICK")) addEvidence(DetectedScreenType.MATCH_HUD, 0.48f, "LOFTED KICK")
        if (fullTextUpper.contains("ATTACKING")) addEvidence(DetectedScreenType.MATCH_HUD, 0.34f, "ATTACKING")
        if (fullTextUpper.contains("DEFENSIVE")) addEvidence(DetectedScreenType.MATCH_HUD, 0.34f, "DEFENSIVE")
        if (fullTextUpper.contains("BALANCED")) addEvidence(DetectedScreenType.MATCH_HUD, 0.32f, "BALANCED")
        if (vision.hasClockPattern && !hasLineupWeather) addEvidence(DetectedScreenType.MATCH_HUD, 0.32f, "CLOCK")
        if (vision.hasScorePattern && (hasControlHud || vision.grassRatio > 0.25f)) {
            addEvidence(DetectedScreenType.MATCH_HUD, 0.22f, "SCORE")
        }
        if (fullTextUpper.contains("CORNER") || fullTextUpper.contains("FREE KICK") ||
            fullTextUpper.contains("PENALTY") || fullTextUpper.contains("GOAL KICK")
        ) {
            addEvidence(DetectedScreenType.MATCH_HUD, 0.26f, "SET_PIECE")
        }

        // Lineup screen anchors
        if (fullTextUpper.contains("FORM BOOST")) addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.50f, "FORM BOOST")
        if (fullTextUpper.contains("3X LEGENDARY")) addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.30f, "3X LEGENDARY")
        if (fullTextUpper.contains("RAIN") || fullTextUpper.contains("SNOW") || fullTextUpper.contains("CLEAR")) {
            addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.28f, "WEATHER")
        }
        if (tempRegex.containsMatchIn(fullTextUpper)) addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.16f, "TEMP")
        if (fullTextUpper.contains("FORMATION") || fullTextUpper.contains("LINEUP")) {
            addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.42f, "LINEUP")
        }
        if (gameProgressRegex.containsMatchIn(fullTextUpper) && !hasControlHud) {
            addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.22f, "GAME X OF Y")
        }

        // Jersey / Kit customization anchors
        var kitHits = 0
        if (fullTextUpper.contains("CUSTOMISE KIT") || fullTextUpper.contains("CUSTOMIZE KIT") || fullTextUpper.contains("EDIT KIT")) {
            addEvidence(DetectedScreenType.JERSEY_CUSTOMIZATION, 0.65f, "EDIT KIT")
            kitHits += 2
        }
        if (fullTextUpper.contains("CUSTOMISATION") || fullTextUpper.contains("CUSTOMIZATION")) {
            addEvidence(DetectedScreenType.JERSEY_CUSTOMIZATION, 0.42f, "CUSTOMISATION")
            kitHits++
        }
        val kitTerms = listOf(
            "SHIRT" to 0.26f,
            "SHORTS" to 0.26f,
            "SOCKS" to 0.26f,
            "JERSEY" to 0.30f,
            "COLLAR" to 0.24f,
            "PATTERN" to 0.24f,
            "SLEEVE" to 0.24f,
            "COLOUR" to 0.22f,
            "COLOR" to 0.22f,
            "IMPORT" to 0.22f,
            "LOGO" to 0.20f,
            "KIT" to 0.28f,
            "HOME" to 0.16f,
            "AWAY" to 0.16f,
            "THIRD" to 0.16f,
            "GK" to 0.14f
        )
        for ((term, weight) in kitTerms) {
            if (Regex("\\b$term\\b").containsMatchIn(fullTextUpper)) {
                addEvidence(DetectedScreenType.JERSEY_CUSTOMIZATION, weight, term)
                kitHits++
                if (kitHits >= 6) break
            }
        }

        // Home Menu & Career Hub anchors
        val menuTerms = listOf(
            "DREAM LEAGUE LIVE" to 0.46f,
            "CAREER" to 0.40f,
            "SCENARIO" to 0.34f,
            "DAILY BONUS" to 0.30f,
            "DLL EVENT" to 0.30f,
            "PROMO PACK" to 0.24f,
            "CHALLENGES" to 0.22f,
            "TRANSFERS" to 0.24f,
            "MY CLUB" to 0.28f,
            "FREE COINS" to 0.20f,
            "PLAY NOW" to 0.38f,
            "TOP SCORER" to 0.24f,
            "DIVISION" to 0.20f,
            "SILVER CUP" to 0.20f,
            "GC CUP" to 0.20f
        )
        for ((term, weight) in menuTerms) {
            if (fullTextUpper.contains(term)) {
                addEvidence(DetectedScreenType.HOME_MENU, weight, term)
            }
        }

        // Half-time / Team Management
        if (fullTextUpper.contains("HALF TIME")) addEvidence(DetectedScreenType.HALF_TIME_OR_SUBS, 0.68f, "HALF TIME")
        if (fullTextUpper.contains("TEAM MANAGEMENT")) addEvidence(DetectedScreenType.HALF_TIME_OR_SUBS, 0.62f, "TEAM MANAGEMENT")
        if (fullTextUpper.contains("SUBSTITUT")) addEvidence(DetectedScreenType.HALF_TIME_OR_SUBS, 0.48f, "SUBSTITUT")
        if (fullTextUpper.contains("INJURED")) addEvidence(DetectedScreenType.HALF_TIME_OR_SUBS, 0.26f, "INJURED")

        // Popups / Ads
        if (fullTextUpper.contains("NO THANKS")) addEvidence(DetectedScreenType.POPUP_OR_AD, 0.62f, "NO THANKS")
        if (fullTextUpper.contains("RETRY")) addEvidence(DetectedScreenType.POPUP_OR_AD, 0.54f, "RETRY")
        if (fullTextUpper.contains("CONNECTION")) addEvidence(DetectedScreenType.POPUP_OR_AD, 0.48f, "CONNECTION")
        if (fullTextUpper.contains("DISMISS")) addEvidence(DetectedScreenType.POPUP_OR_AD, 0.48f, "DISMISS")
        if (fullTextUpper.contains("CLOSE")) addEvidence(DetectedScreenType.POPUP_OR_AD, 0.42f, "CLOSE")
        if (fullTextUpper.contains("WATCH VIDEO")) addEvidence(DetectedScreenType.POPUP_OR_AD, 0.34f, "WATCH VIDEO")

        // Replay hints
        if (fullTextUpper.contains("REPLAY")) addEvidence(DetectedScreenType.REPLAY_OR_TRANSITION, 0.55f, "REPLAY")

        // --- 3. Spatial zone disambiguation ---
        for (line in lines) {
            val t = line.textUpper
            if (t == "TEAM" && line.centerX < 0.30f && line.centerY > 0.80f) {
                addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.30f, "TEAM(BL)")
            }
            if (t == "PLAY" && line.centerX > 0.72f && line.centerY > 0.80f) {
                addEvidence(DetectedScreenType.LINEUP_SCREEN, 0.34f, "PLAY(BR)")
            }
            if (t.contains("CAREER") && line.centerX < 0.52f && line.centerY in 0.10f..0.46f) {
                addEvidence(DetectedScreenType.HOME_MENU, 0.24f, "CAREER(TL)")
            }
        }

        // Prevent lineup weather/pitch from leaking into MATCH_HUD
        if (hasLineupWeather && !hasControlHud) {
            raw[DetectedScreenType.MATCH_HUD] = ((raw[DetectedScreenType.MATCH_HUD] ?: 0f) - 0.38f).coerceAtLeast(0f)
        }
        // Strong match control HUD suppresses HOME_MENU / LINEUP_SCREEN / JERSEY_CUSTOMIZATION
        if (hasControlHud) {
            raw[DetectedScreenType.HOME_MENU] = (raw[DetectedScreenType.HOME_MENU] ?: 0f) * 0.15f
            raw[DetectedScreenType.LINEUP_SCREEN] = (raw[DetectedScreenType.LINEUP_SCREEN] ?: 0f) * 0.15f
            raw[DetectedScreenType.JERSEY_CUSTOMIZATION] = (raw[DetectedScreenType.JERSEY_CUSTOMIZATION] ?: 0f) * 0.15f
        }

        // --- 4. Calibrate confidence scores into [0f..1f] ---
        val scored = mutableMapOf<DetectedScreenType, Float>()
        var bestScreen = DetectedScreenType.UNKNOWN
        var bestRaw = 0f
        var runnerUpRaw = 0f

        for (type in DetectedScreenType.values()) {
            if (type == DetectedScreenType.UNKNOWN) {
                scored[type] = 0f
                continue
            }
            val r = (raw[type] ?: 0f).coerceAtLeast(0f)
            // Smooth bounded calibration: raw 0.35 -> 0.44, 0.75 -> 0.63, 1.25 -> 0.74, 2.0 -> 0.82 -> boosted cleanly below for winner margin
            val baseConf = if (r > 0f) (r / (r + 0.45f)).coerceIn(0f, 0.99f) else 0f
            scored[type] = baseConf
            if (r > bestRaw) {
                runnerUpRaw = bestRaw
                bestRaw = r
                bestScreen = type
            } else if (r > runnerUpRaw) {
                runnerUpRaw = r
            }
        }

        val winnerConfidence = if (bestRaw < 0.14f) {
            bestScreen = DetectedScreenType.UNKNOWN
            scored[DetectedScreenType.UNKNOWN] = 0.25f
            0.25f
        } else {
            val margin = (bestRaw - runnerUpRaw).coerceAtLeast(0f)
            val dominanceBoost = (margin * 0.22f).coerceAtMost(0.24f)
            val calibrated = ((bestRaw / (bestRaw + 0.35f)) + dominanceBoost).coerceIn(0f, 0.99f)
            scored[bestScreen] = calibrated
            calibrated
        }

        // Suppress tiny residual noise on non-winning classes
        val cleanScores = scored.mapValues { (k, v) ->
            if (k == bestScreen) v else v * (1f - (abs(winnerConfidence - v) * 0.25f)).coerceIn(0.4f, 1f)
        }

        return ScreenClassification(
            activeScreen = bestScreen,
            confidence = winnerConfidence,
            scores = cleanScores,
            matchedKeywords = keywordHits[bestScreen]?.toList() ?: emptyList(),
            grassRatio = vision.grassRatio,
            ocrAvailable = ocrAvailable,
            timestampMs = nowMs
        )
    }
}
