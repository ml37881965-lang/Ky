package com.dls.autopilot.config

import com.dls.autopilot.engine.PlaystyleMode

object BotConfig {
    // Target Dream League Soccer package for 24/7 Watchdog Crash Recovery
    const val DLS_PACKAGE_NAME = "com.firsttouchgames.dls7"

    // Calibrated normalized screen coordinates (0.0f - 1.0f)
    const val REF_WIDTH = 2400
    const val REF_HEIGHT = 1080

    const val JOYSTICK_X = 0.168f
    const val JOYSTICK_Y = 0.695f
    const val JOYSTICK_RADIUS_RATIO = 0.18f

    const val BUTTON_A_X = 0.913f
    const val BUTTON_A_Y = 0.842f

    const val BUTTON_B_X = 0.793f
    const val BUTTON_B_Y = 0.842f

    const val BUTTON_C_X = 0.913f
    const val BUTTON_C_Y = 0.585f

    const val NEXT_MATCH_X = 0.89f
    const val NEXT_MATCH_Y = 0.935f

    const val SKIP_AD_X = 0.94f
    const val SKIP_AD_Y = 0.08f

    // Half-time / Pre-match Substitution & Team Management Coordinates
    const val TEAM_MGMT_SUB_TAB_X = 0.16f
    const val TEAM_MGMT_SUB_TAB_Y = 0.86f
    const val AUTO_SUB_ACTION_X = 0.84f
    const val AUTO_SUB_ACTION_Y = 0.88f

    // Bottom-center DLS Tactical Stance toggle (BALANCED / ATTACKING / DEFENSIVE)
    const val TACTIC_TOGGLE_X = 0.50f
    const val TACTIC_TOGGLE_Y = 0.965f
    const val OUR_GOAL_X = 0.08f
    const val OUR_GOAL_Y = 0.50f
    const val DEFENSIVE_RECOVERY_X = 0.38f
    const val TACTIC_SWITCH_COOLDOWN_MS = 6500L
    const val LATE_GAME_MINUTE = 75

    // DLS 2027 Home Kit HSV/RGB Profile (Electric Cyan + Obsidian Black Stripes)
    const val KIT_NAME = "ALBICELESTE_CYAN_BLACK"
    const val ALLY_CYAN_HUE_MIN = 176f
    const val ALLY_CYAN_HUE_MAX = 206f
    const val ALLY_CYAN_SAT_MIN = 0.50f
    const val ALLY_CYAN_VAL_MIN = 0.52f
    const val ALLY_DARK_STRIPE_MAX_RGB = 54

    // Green Teardrop Active-Player Pin & Ball HSV Thresholds
    const val ACTIVE_PIN_HUE_MIN = 105f
    const val ACTIVE_PIN_HUE_MAX = 148f
    const val BALL_MIN_VAL = 0.84f
    const val BALL_MAX_SAT = 0.38f

    // MediaProjection, Bezier Control & Gesture timings
    const val CAPTURE_SCALE = 0.67f
    const val ANALYSIS_INTERVAL_MS = 50L
    const val OCR_INTERVAL_MS = 850L
    const val SHOT_HOLD_MS = 145L
    const val PASS_HOLD_MS = 65L
    const val HUMANIZED_JITTER_MS = 28L
    const val BEZIER_HUMANIZATION = true

    // Autonomous Career Farm Safety Guard, Set-Pieces & 24/7 Watchdog
    const val MAX_CONTINUOUS_HOURS = 6
    const val THERMAL_GUARD_ENABLED = true
    const val AUTO_CLAIM_REWARDS = true
    const val AUTO_SKIP_REPLAYS = true
    const val AUTO_SUBSTITUTION = true
    const val SET_PIECE_LOGIC_ENABLED = true
    const val WATCHDOG_TIMEOUT_MS = 15000L

    val ACTIVE_PLAYSTYLE = PlaystyleMode.TIKI_TAKA
}
