package com.dls.autopilot.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.engine.ActionOverlayPlan
import com.dls.autopilot.engine.BotAction
import com.dls.autopilot.engine.GameButton
import com.dls.autopilot.engine.MappedTouchExecution
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Coordinate system used by incoming touch points.
 * - NORMALIZED: relative [0f..1f] coordinates inside the MediaProjection frame
 * - FRAME_PIXELS: raw pixel coordinates inside the MediaProjection ImageReader bitmap
 * - SCREEN_PIXELS: physical Android screen pixels (bypass projection mapping)
 */
enum class GestureCoordinateSpace {
    NORMALIZED,
    FRAME_PIXELS,
    SCREEN_PIXELS
}

data class TouchPoint(val x: Float, val y: Float)

data class MultiTouchPointer(
    val points: List<TouchPoint>,
    val startTimeMs: Long = 0L,
    val durationMs: Long = 80L,
    val willContinue: Boolean = false,
    val controlPoint: TouchPoint? = null
)

sealed class TouchGestureCommand {
    data class Click(
        val x: Float,
        val y: Float,
        val holdMs: Long = 70L,
        val space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) : TouchGestureCommand()

    data class LongPress(
        val x: Float,
        val y: Float,
        val holdMs: Long = 480L,
        val space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) : TouchGestureCommand()

    data class Drag(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long = 220L,
        val ctrlX: Float? = null,
        val ctrlY: Float? = null,
        val space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) : TouchGestureCommand()

    data class Pinch(
        val centerX: Float,
        val centerY: Float,
        val startDistance: Float,
        val endDistance: Float,
        val durationMs: Long = 260L,
        val space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) : TouchGestureCommand()

    data class MultiTouch(
        val pointers: List<MultiTouchPointer>,
        val space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) : TouchGestureCommand()
}

/**
 * Snapshot of MediaProjection VirtualDisplay geometry paired with the physical Android display.
 * Ensures relative and frame-pixel coordinates map accurately even under scaling,
 * AUTO_MIRROR letterboxing/pillarboxing, and transient orientation transitions.
 */
data class ProjectionViewport(
    val captureWidth: Int,
    val captureHeight: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val captureRotation: Int = Surface.ROTATION_0
) {
    val isValid: Boolean
        get() = captureWidth > 0 && captureHeight > 0 && displayWidth > 0 && displayHeight > 0
}

class DlsAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: DlsAccessibilityService? = null
            private set

        val isRunning: Boolean
            get() = instance != null

        private val projectionViewport = AtomicReference<ProjectionViewport?>(null)

        fun updateProjectionViewport(
            captureWidth: Int,
            captureHeight: Int,
            displayWidth: Int,
            displayHeight: Int,
            captureRotation: Int
        ) {
            if (captureWidth <= 0 || captureHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) return
            projectionViewport.set(
                ProjectionViewport(
                    captureWidth = captureWidth,
                    captureHeight = captureHeight,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    captureRotation = captureRotation
                )
            )
        }

        fun getProjectionViewport(): ProjectionViewport? = projectionViewport.get()

        fun clearProjectionViewport() {
            projectionViewport.set(null)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureInFlight = AtomicBoolean(false)
    private var gestureStartedMs = 0L
    private var gestureToken = 0L

    private var activeJoystickStroke: GestureDescription.StrokeDescription? = null
    private var pendingMatchControl: BotAction.MatchControl? = null
    private var pendingTouchMapping: MappedTouchExecution? = null
    private var pendingTouchCommand: TouchGestureCommand? = null
    private var lastStickX = 0f
    private var lastStickY = 0f
    private var lastButtonTime = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // VisionAnalyzer reads MediaProjection frames directly rather than scraping view trees
    }

    override fun onInterrupt() {
        resetGestureState()
    }

    override fun onDestroy() {
        instance = null
        resetGestureState()
        super.onDestroy()
    }

    fun cancelActiveGestures() {
        mainHandler.post { resetGestureState() }
    }

    private fun resetGestureState() {
        gestureToken++
        activeJoystickStroke = null
        pendingMatchControl = null
        pendingTouchMapping = null
        pendingTouchCommand = null
        gestureInFlight.set(false)
    }

    // --- Real display & MediaProjection coordinate-space mapping ---

    private fun getRealScreenSize(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().toFloat() to bounds.height().toFloat()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
        }
    }

    private fun getCurrentDisplayRotation(): Int {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                wm.defaultDisplay.rotation
            }
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
    }

    /**
     * Maps a normalized point [0f..1f] from the MediaProjection feed into physical Android
     * screen pixel coordinates, compensating for AUTO_MIRROR letterboxing/pillarboxing
     * and any transient rotation delta between capture time and dispatch time.
     */
    fun mapNormalizedToScreen(normX: Float, normY: Float): PointF {
        val (screenW, screenH) = getRealScreenSize()
        var u = normX.coerceIn(0f, 1f)
        var v = normY.coerceIn(0f, 1f)

        val vp = projectionViewport.get()
        if (vp != null && vp.isValid) {
            val currentRot = getCurrentDisplayRotation()
            val rotDelta = (currentRot - vp.captureRotation + 4) % 4
            if (rotDelta != 0) {
                val rotated = rotateNormalized(u, v, rotDelta)
                u = rotated.x
                v = rotated.y
            }

            // Un-letterbox if VirtualDisplay capture aspect ratio differs from live display aspect ratio
            val capAspect = vp.captureWidth.toFloat() / vp.captureHeight.toFloat()
            val dispAspect = screenW / screenH.coerceAtLeast(1f)
            if (abs(capAspect - dispAspect) > 0.01f && rotDelta == 0) {
                if (capAspect > dispAspect) {
                    // Pillarboxed horizontally inside capture buffer
                    val activeFracW = dispAspect / capAspect
                    val padX = (1f - activeFracW) * 0.5f
                    u = ((u - padX) / activeFracW).coerceIn(0f, 1f)
                } else {
                    // Letterboxed vertically inside capture buffer
                    val activeFracH = capAspect / dispAspect
                    val padY = (1f - activeFracH) * 0.5f
                    v = ((v - padY) / activeFracH).coerceIn(0f, 1f)
                }
            }
        }

        val px = (u * screenW).coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
        val py = (v * screenH).coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
        return PointF(px, py)
    }

    /**
     * Maps raw (x, y) pixel coordinates from the MediaProjection ImageReader bitmap
     * directly into physical Android screen pixel coordinates.
     */
    fun mapFramePixelToScreen(frameX: Float, frameY: Float): PointF {
        val vp = projectionViewport.get()
        return if (vp != null && vp.isValid) {
            mapNormalizedToScreen(
                frameX / vp.captureWidth.toFloat(),
                frameY / vp.captureHeight.toFloat()
            )
        } else {
            val (screenW, screenH) = getRealScreenSize()
            PointF(
                frameX.coerceIn(1f, (screenW - 2f).coerceAtLeast(1f)),
                frameY.coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
            )
        }
    }

    private fun mapPointToScreen(
        x: Float,
        y: Float,
        space: GestureCoordinateSpace,
        screenW: Float,
        screenH: Float
    ): PointF {
        return when (space) {
            GestureCoordinateSpace.NORMALIZED -> mapNormalizedToScreen(x, y)
            GestureCoordinateSpace.FRAME_PIXELS -> mapFramePixelToScreen(x, y)
            GestureCoordinateSpace.SCREEN_PIXELS -> PointF(
                x.coerceIn(1f, (screenW - 2f).coerceAtLeast(1f)),
                y.coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
            )
        }
    }

    private fun rotateNormalized(u: Float, v: Float, rotDeltaCCW: Int): PointF {
        return when (rotDeltaCCW) {
            1 -> PointF(v, 1f - u)         // +90° CCW
            2 -> PointF(1f - u, 1f - v)    // 180°
            3 -> PointF(1f - v, u)         // +270° CCW (90° CW)
            else -> PointF(u, v)
        }
    }

    private fun mapJoystickRadius(screenW: Float, screenH: Float): Float {
        val shortEdge = minOf(screenW, screenH)
        return (BotConfig.JOYSTICK_RADIUS_RATIO * shortEdge).coerceAtLeast(36f)
    }

    // --- Public multi-touch gesture API for MediaProjection consumers ---

    fun executeTouchCommand(command: TouchGestureCommand) {
        mainHandler.post { dispatchTouchCommandOnMain(command) }
    }

    fun dispatchClick(
        x: Float,
        y: Float,
        holdMs: Long = 70L,
        space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) {
        executeTouchCommand(TouchGestureCommand.Click(x, y, holdMs, space))
    }

    fun dispatchLongPress(
        x: Float,
        y: Float,
        holdMs: Long = 480L,
        space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) {
        executeTouchCommand(TouchGestureCommand.LongPress(x, y, holdMs, space))
    }

    fun dispatchDrag(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 220L,
        ctrlX: Float? = null,
        ctrlY: Float? = null,
        space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) {
        executeTouchCommand(
            TouchGestureCommand.Drag(startX, startY, endX, endY, durationMs, ctrlX, ctrlY, space)
        )
    }

    fun dispatchPinch(
        centerX: Float,
        centerY: Float,
        startDistance: Float,
        endDistance: Float,
        durationMs: Long = 260L,
        space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) {
        executeTouchCommand(
            TouchGestureCommand.Pinch(centerX, centerY, startDistance, endDistance, durationMs, space)
        )
    }

    fun dispatchMultiTouch(
        pointers: List<MultiTouchPointer>,
        space: GestureCoordinateSpace = GestureCoordinateSpace.NORMALIZED
    ) {
        if (pointers.isEmpty()) return
        executeTouchCommand(TouchGestureCommand.MultiTouch(pointers, space))
    }

    private fun dispatchTouchCommandOnMain(command: TouchGestureCommand) {
        val now = System.currentTimeMillis()
        if (gestureInFlight.get() && now - gestureStartedMs > 700L) {
            gestureInFlight.set(false)
            activeJoystickStroke = null
        }

        if (gestureInFlight.get()) {
            pendingTouchCommand = command
            return
        }

        val (w, h) = getRealScreenSize()
        activeJoystickStroke = null

        when (command) {
            is TouchGestureCommand.Click -> {
                val p = mapPointToScreen(command.x, command.y, command.space, w, h)
                tapScreenPoint(p.x, p.y, command.holdMs.coerceIn(30L, 260L), w, h)
            }
            is TouchGestureCommand.LongPress -> {
                val p = mapPointToScreen(command.x, command.y, command.space, w, h)
                val maxDur = maxGestureDurationMs()
                tapScreenPoint(p.x, p.y, command.holdMs.coerceIn(300L, maxDur), w, h, jitter = false)
            }
            is TouchGestureCommand.Drag -> {
                val s = mapPointToScreen(command.startX, command.startY, command.space, w, h)
                val e = mapPointToScreen(command.endX, command.endY, command.space, w, h)
                val ctrl = if (command.ctrlX != null && command.ctrlY != null) {
                    mapPointToScreen(command.ctrlX, command.ctrlY, command.space, w, h)
                } else null
                val dur = command.durationMs.coerceIn(60L, maxGestureDurationMs())
                val path = Path().apply {
                    moveTo(s.x, s.y)
                    if (ctrl != null) {
                        quadTo(ctrl.x, ctrl.y, e.x, e.y)
                    } else {
                        lineTo(e.x, e.y)
                    }
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
                runGesture(GestureDescription.Builder().addStroke(stroke).build(), null)
            }
            is TouchGestureCommand.Pinch -> {
                val c = mapPointToScreen(command.centerX, command.centerY, command.space, w, h)
                val baseDim = minOf(w, h)
                val rStart = if (command.space == GestureCoordinateSpace.NORMALIZED) {
                    command.startDistance * baseDim * 0.5f
                } else {
                    command.startDistance * 0.5f
                }
                val rEnd = if (command.space == GestureCoordinateSpace.NORMALIZED) {
                    command.endDistance * baseDim * 0.5f
                } else {
                    command.endDistance * 0.5f
                }
                val dur = command.durationMs.coerceIn(100L, maxGestureDurationMs())
                val pointers = listOf(
                    MultiTouchPointer(
                        points = listOf(
                            TouchPoint(c.x - rStart, c.y),
                            TouchPoint(c.x - rEnd, c.y)
                        ),
                        startTimeMs = 0L,
                        durationMs = dur
                    ),
                    MultiTouchPointer(
                        points = listOf(
                            TouchPoint(c.x + rStart, c.y),
                            TouchPoint(c.x + rEnd, c.y)
                        ),
                        startTimeMs = 0L,
                        durationMs = dur
                    )
                )
                dispatchMultiTouchInternal(pointers, GestureCoordinateSpace.SCREEN_PIXELS, w, h)
            }
            is TouchGestureCommand.MultiTouch -> {
                dispatchMultiTouchInternal(command.pointers, command.space, w, h)
            }
        }
    }

    private fun dispatchMultiTouchInternal(
        pointers: List<MultiTouchPointer>,
        space: GestureCoordinateSpace,
        screenW: Float,
        screenH: Float
    ) {
        val maxStrokes = maxStrokeCount()
        val maxDur = maxGestureDurationMs()
        val builder = GestureDescription.Builder()
        var added = 0

        for (ptr in pointers.take(maxStrokes)) {
            if (ptr.points.isEmpty()) continue
            val mapped = ptr.points.map { mapPointToScreen(it.x, it.y, space, screenW, screenH) }
            val path = Path().apply {
                val first = mapped.first()
                moveTo(first.x, first.y)
                if (mapped.size == 1) {
                    // Android requires a tiny non-zero displacement for stationary taps/holds
                    val nx = (first.x + 1f).coerceAtMost((screenW - 1f).coerceAtLeast(1f))
                    val ny = (first.y + 1f).coerceAtMost((screenH - 1f).coerceAtLeast(1f))
                    lineTo(nx, ny)
                } else if (mapped.size == 2 && ptr.controlPoint != null) {
                    val ctrl = mapPointToScreen(ptr.controlPoint.x, ptr.controlPoint.y, space, screenW, screenH)
                    quadTo(ctrl.x, ctrl.y, mapped[1].x, mapped[1].y)
                } else {
                    for (i in 1 until mapped.size) {
                        lineTo(mapped[i].x, mapped[i].y)
                    }
                }
            }
            val startMs = ptr.startTimeMs.coerceIn(0L, maxDur - 20L)
            val durMs = ptr.durationMs.coerceIn(20L, maxDur - startMs)
            val stroke = GestureDescription.StrokeDescription(path, startMs, durMs, ptr.willContinue)
            builder.addStroke(stroke)
            added++
        }

        if (added > 0) {
            runGesture(builder.build(), null)
        }
    }

    private fun maxStrokeCount(): Int {
        return try {
            GestureDescription.getMaxStrokeCount().coerceAtLeast(2)
        } catch (_: Exception) {
            10
        }
    }

    private fun maxGestureDurationMs(): Long {
        return try {
            GestureDescription.getMaxGestureDuration().coerceAtLeast(1000L)
        } catch (_: Exception) {
            60_000L
        }
    }

    // --- Semantic DLS autopilot action dispatcher ---

    /**
     * Executes the exact touch points rendered by the Action HUD overlay so the
     * visual arrows, pass targets, shot paths, and joystick/button markers stay
     * 1:1 synchronized with the AccessibilityService gestures.
     */
    fun executeActionPlan(plan: ActionOverlayPlan) {
        mainHandler.post { dispatchMappedExecutionOnMain(plan.touchMapping) }
    }

    private fun dispatchMappedExecutionOnMain(mapping: MappedTouchExecution) {
        val now = System.currentTimeMillis()
        if (gestureInFlight.get() && now - gestureStartedMs > 550L) {
            gestureInFlight.set(false)
            activeJoystickStroke = null
            pendingMatchControl = null
            pendingTouchMapping = null
        }

        val (w, h) = getRealScreenSize()

        val menuPt = mapping.menuTap
        if (menuPt != null) {
            pendingMatchControl = null
            pendingTouchMapping = null
            if (gestureInFlight.get()) return
            activeJoystickStroke = null
            val p = mapNormalizedToScreen(menuPt.x, menuPt.y)
            tapScreenPoint(p.x, p.y, humanizedDuration(75L), w, h)
            return
        }

        val swStart = mapping.swipeStart
        val swCtrl = mapping.swipeCtrl
        val swEnd = mapping.swipeEnd
        if (swStart != null && swCtrl != null && swEnd != null) {
            pendingMatchControl = null
            pendingTouchMapping = null
            if (gestureInFlight.get()) return
            activeJoystickStroke = null
            val s = mapNormalizedToScreen(swStart.x, swStart.y)
            val c = mapNormalizedToScreen(swCtrl.x, swCtrl.y)
            val e = mapNormalizedToScreen(swEnd.x, swEnd.y)
            val dur = if (mapping.holdDurationMs > 0L) mapping.holdDurationMs else 220L
            dispatchCurvedSwipe(s.x, s.y, c.x, c.y, e.x, e.y, humanizedDuration(dur))
            return
        }

        val joyMag = hypot(mapping.joystickDx, mapping.joystickDy)
        if (mapping.activeButton == GameButton.NONE && joyMag < 0.05f) {
            pendingMatchControl = null
            pendingTouchMapping = null
            if (!gestureInFlight.get()) releaseJoystick(w, h)
            return
        }

        val minGap = if (mapping.activeButton == GameButton.B_PASS) {
            185L + Random.nextLong(0L, 65L)
        } else {
            220L + Random.nextLong(0L, 80L)
        }
        val shouldPressBtn = mapping.activeButton != GameButton.NONE && now - lastButtonTime > minGap
        if (gestureInFlight.get()) {
            if (shouldPressBtn) pendingTouchMapping = mapping
            return
        }

        if (shouldPressBtn) {
            lastButtonTime = now
            val btnPt = mapNormalizedToScreen(mapping.buttonX, mapping.buttonY)
            val dur = humanizedDuration(
                if (mapping.holdDurationMs > 0L) mapping.holdDurationMs else when (mapping.activeButton) {
                    GameButton.A_SHOOT -> BotConfig.SHOT_HOLD_MS
                    GameButton.B_PASS -> BotConfig.PASS_HOLD_MS
                    GameButton.C_LOB -> 108L
                    GameButton.NONE -> 0L
                }
            )
            if (mapping.releaseJoystickForPress) {
                activeJoystickStroke = null
                tapScreenPoint(btnPt.x, btnPt.y, dur, w, h)
            } else {
                steerAndTapTogether(w, h, mapping.joystickDx, mapping.joystickDy, btnPt.x, btnPt.y, dur)
            }
        } else if (joyMag >= 0.05f) {
            steerJoystickBezier360(w, h, mapping.joystickDx, mapping.joystickDy)
        }
    }

    fun executeBotAction(action: BotAction) {
        mainHandler.post { dispatchOnMain(action) }
    }

    private fun dispatchOnMain(action: BotAction) {
        val now = System.currentTimeMillis()
        if (gestureInFlight.get() && now - gestureStartedMs > 550L) {
            gestureInFlight.set(false)
            activeJoystickStroke = null
            pendingMatchControl = null
        }

        val (w, h) = getRealScreenSize()

        when (action) {
            is BotAction.MenuTap -> {
                pendingMatchControl = null
                if (gestureInFlight.get()) return
                activeJoystickStroke = null
                val p = mapNormalizedToScreen(action.normX, action.normY)
                tapScreenPoint(p.x, p.y, humanizedDuration(75L), w, h)
            }
            is BotAction.TacticToggle -> {
                pendingMatchControl = null
                if (gestureInFlight.get()) return
                activeJoystickStroke = null
                val p = mapNormalizedToScreen(action.normX, action.normY)
                tapScreenPoint(p.x, p.y, humanizedDuration(65L), w, h)
            }
            is BotAction.CurvedSwipe -> {
                pendingMatchControl = null
                if (gestureInFlight.get()) return
                activeJoystickStroke = null
                val s = mapNormalizedToScreen(action.startX, action.startY)
                val c = mapNormalizedToScreen(action.ctrlX, action.ctrlY)
                val e = mapNormalizedToScreen(action.endX, action.endY)
                dispatchCurvedSwipe(s.x, s.y, c.x, c.y, e.x, e.y, humanizedDuration(action.durationMs))
            }
            is BotAction.WatchdogReset -> {
                pendingMatchControl = null
                if (gestureInFlight.get()) return
                activeJoystickStroke = null
                if (action.useBackFallback) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                } else {
                    val p = mapNormalizedToScreen(action.normX, action.normY)
                    tapScreenPoint(p.x, p.y, humanizedDuration(75L), w, h)
                }
            }
            is BotAction.MatchControl -> {
                val minGap = if (action.button == GameButton.B_PASS) {
                    185L + Random.nextLong(0L, 65L)
                } else {
                    220L + Random.nextLong(0L, 80L)
                }
                val shouldPressBtn = action.button != GameButton.NONE && now - lastButtonTime > minGap
                if (gestureInFlight.get()) {
                    // Queue urgent A/B/C press so it fires immediately upon onCompleted() without cancelling active joystick
                    if (shouldPressBtn) pendingMatchControl = action
                    return
                }
                if (shouldPressBtn) {
                    lastButtonTime = now
                    val customHold = action.holdDurationOverrideMs
                    val (btnPt, dur) = when (action.button) {
                        GameButton.A_SHOOT -> mapNormalizedToScreen(BotConfig.BUTTON_A_X, BotConfig.BUTTON_A_Y) to
                            humanizedDuration(if (customHold > 0L) customHold else BotConfig.SHOT_HOLD_MS)
                        GameButton.B_PASS -> mapNormalizedToScreen(BotConfig.BUTTON_B_X, BotConfig.BUTTON_B_Y) to
                            humanizedDuration(if (customHold > 0L) customHold else BotConfig.PASS_HOLD_MS)
                        GameButton.C_LOB -> mapNormalizedToScreen(BotConfig.BUTTON_C_X, BotConfig.BUTTON_C_Y) to
                            humanizedDuration(if (customHold > 0L) customHold else 108L)
                        GameButton.NONE -> PointF(0f, 0f) to 0L
                    }
                    if (action.releaseJoystickForPress) {
                        // Pro "No-Joystick B-Press" technique: release stick so DLS auto-tracks the ball carrier cleanly
                        activeJoystickStroke = null
                        tapScreenPoint(btnPt.x, btnPt.y, dur, w, h)
                    } else {
                        steerAndTapTogether(w, h, action.joyDx, action.joyDy, btnPt.x, btnPt.y, dur)
                    }
                } else {
                    steerJoystickBezier360(w, h, action.joyDx, action.joyDy)
                }
            }
            BotAction.Idle -> {
                pendingMatchControl = null
                if (!gestureInFlight.get()) releaseJoystick(w, h)
            }
        }
    }

    private fun runGesture(
        gesture: GestureDescription,
        nextActiveStroke: GestureDescription.StrokeDescription?,
        onRejected: (() -> Unit)? = null
    ) {
        val token = ++gestureToken
        gestureInFlight.set(true)
        gestureStartedMs = System.currentTimeMillis()
        activeJoystickStroke = nextActiveStroke

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (token == gestureToken) {
                    gestureInFlight.set(false)
                    val queuedTouch = pendingTouchCommand
                    if (queuedTouch != null) {
                        pendingTouchCommand = null
                        dispatchTouchCommandOnMain(queuedTouch)
                        return
                    }
                    val queuedMapping = pendingTouchMapping
                    if (queuedMapping != null) {
                        pendingTouchMapping = null
                        dispatchMappedExecutionOnMain(queuedMapping)
                        return
                    }
                    val queued = pendingMatchControl
                    if (queued != null) {
                        pendingMatchControl = null
                        dispatchOnMain(queued)
                    }
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (token == gestureToken) {
                    gestureInFlight.set(false)
                    activeJoystickStroke = null
                    pendingMatchControl = null
                    pendingTouchMapping = null
                    pendingTouchCommand = null
                }
            }
        }, null)

        if (!dispatched && token == gestureToken) {
            gestureInFlight.set(false)
            activeJoystickStroke = null
            if (onRejected != null) {
                onRejected()
            } else {
                pendingMatchControl = null
            }
        }
    }

    private fun steerAndTapTogether(
        screenW: Float,
        screenH: Float,
        dx: Float,
        dy: Float,
        btnX: Float,
        btnY: Float,
        btnDur: Long
    ) {
        if (btnDur <= 0L) {
            if (!gestureInFlight.get()) steerJoystickBezier360(screenW, screenH, dx, dy)
            return
        }
        val center = mapNormalizedToScreen(BotConfig.JOYSTICK_X, BotConfig.JOYSTICK_Y)
        val radius = mapJoystickRadius(screenW, screenH)
        val mag = hypot(dx, dy).coerceAtLeast(0.001f)
        val targetX = (center.x + (dx / mag) * radius).coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
        val targetY = (center.y + (dy / mag) * radius).coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
        val joyDur = (btnDur + 40L).coerceAtLeast(115L)

        val offsetX = Random.nextInt(-8, 9).toFloat()
        val offsetY = Random.nextInt(-8, 9).toFloat()
        val tx = (btnX + offsetX).coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
        val ty = (btnY + offsetY).coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))

        fun buildCombo(continueFromPrev: Boolean): Pair<GestureDescription, GestureDescription.StrokeDescription> {
            val prev = activeJoystickStroke
            val joyPath = Path()
            val joyStroke = if (continueFromPrev && prev != null && !gestureInFlight.get()) {
                val sx = lastStickX.coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
                val sy = lastStickY.coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
                joyPath.moveTo(sx, sy)
                joyPath.lineTo(targetX, targetY)
                prev.continueStroke(joyPath, 0L, joyDur, true)
            } else {
                joyPath.moveTo(center.x, center.y)
                joyPath.lineTo(targetX, targetY)
                GestureDescription.StrokeDescription(joyPath, 0L, joyDur, true)
            }
            val btnPath = Path().apply {
                moveTo(tx, ty)
                lineTo((tx + 1f).coerceAtMost((screenW - 1f).coerceAtLeast(1f)), (ty + 1f).coerceAtMost((screenH - 1f).coerceAtLeast(1f)))
            }
            val btnStroke = GestureDescription.StrokeDescription(btnPath, 15L, btnDur)
            val gesture = GestureDescription.Builder()
                .addStroke(joyStroke)
                .addStroke(btnStroke)
                .build()
            return gesture to joyStroke
        }

        val usedContinue = activeJoystickStroke != null && !gestureInFlight.get()
        val (gesture, joyStroke) = buildCombo(usedContinue)
        lastStickX = targetX
        lastStickY = targetY

        // Fallback to a fresh dual-finger multi-touch gesture if an OEM ROM rejects continueStroke + new stroke
        runGesture(gesture, joyStroke, onRejected = if (usedContinue) {
            {
                val (freshGesture, freshJoy) = buildCombo(false)
                runGesture(freshGesture, freshJoy)
            }
        } else null)
    }

    private fun humanizedDuration(baseMs: Long): Long {
        val jitter = Random.nextLong(-BotConfig.HUMANIZED_JITTER_MS, BotConfig.HUMANIZED_JITTER_MS + 1)
        return (baseMs + jitter).coerceAtLeast(45L)
    }

    private fun steerJoystickBezier360(screenW: Float, screenH: Float, dx: Float, dy: Float) {
        val center = mapNormalizedToScreen(BotConfig.JOYSTICK_X, BotConfig.JOYSTICK_Y)
        val cx = center.x
        val cy = center.y
        val radius = mapJoystickRadius(screenW, screenH)

        val mag = hypot(dx, dy).coerceAtLeast(0.001f)
        val normDx = dx / mag
        val normDy = dy / mag
        val jitterR = if (BotConfig.BEZIER_HUMANIZATION) Random.nextFloat() * 0.08f - 0.04f else 0f
        val targetX = (cx + normDx * radius * (1f + jitterR)).coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
        val targetY = (cy + normDy * radius * (1f + jitterR)).coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))

        // Detect sharp human-style direction change (cut-back / fake pivot) and snap joystick faster
        val prevDx = lastStickX - cx
        val prevDy = lastStickY - cy
        val prevMag = hypot(prevDx, prevDy).coerceAtLeast(0.001f)
        val dirDot = if (activeJoystickStroke != null) (prevDx / prevMag) * normDx + (prevDy / prevMag) * normDy else 1f
        val isSharpCut = dirDot < 0.35f

        val strokeDur = when {
            isSharpCut -> Random.nextLong(52L, 70L)
            BotConfig.BEZIER_HUMANIZATION -> Random.nextLong(84L, 114L)
            else -> 95L
        }

        fun buildJoyStroke(continueFromPrev: Boolean): GestureDescription.StrokeDescription {
            val prev = activeJoystickStroke
            val path = Path()
            return if (continueFromPrev && prev != null) {
                val sx = lastStickX.coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
                val sy = lastStickY.coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
                path.moveTo(sx, sy)
                if (BotConfig.BEZIER_HUMANIZATION && !isSharpCut) {
                    val segDx = targetX - sx
                    val segDy = targetY - sy
                    val perpBias = (Random.nextFloat() - 0.5f) * 16f
                    val len = hypot(segDx, segDy).coerceAtLeast(1f)
                    val ctrlX = ((sx + targetX) * 0.5f + (-segDy / len) * perpBias).coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
                    val ctrlY = ((sy + targetY) * 0.5f + (segDx / len) * perpBias).coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
                    path.quadTo(ctrlX, ctrlY, targetX, targetY)
                } else {
                    // Crisp straight pivot for instant cut-back turns
                    path.lineTo(targetX, targetY)
                }
                prev.continueStroke(path, 0L, strokeDur, true)
            } else {
                path.moveTo(cx, cy)
                if (BotConfig.BEZIER_HUMANIZATION) {
                    val midX = ((cx + targetX) * 0.5f + (Random.nextFloat() - 0.5f) * 14f).coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
                    val midY = ((cy + targetY) * 0.5f + (Random.nextFloat() - 0.5f) * 14f).coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
                    path.quadTo(midX, midY, targetX, targetY)
                } else {
                    path.lineTo(targetX, targetY)
                }
                GestureDescription.StrokeDescription(path, 0L, strokeDur, true)
            }
        }

        val usedContinue = activeJoystickStroke != null
        val nextStroke = buildJoyStroke(usedContinue)
        lastStickX = targetX
        lastStickY = targetY

        runGesture(
            GestureDescription.Builder().addStroke(nextStroke).build(),
            nextStroke,
            onRejected = if (usedContinue) {
                {
                    val fresh = buildJoyStroke(false)
                    runGesture(GestureDescription.Builder().addStroke(fresh).build(), fresh)
                }
            } else null
        )
    }

    private fun dispatchCurvedSwipe(
        sx: Float,
        sy: Float,
        cx: Float,
        cy: Float,
        ex: Float,
        ey: Float,
        durationMs: Long
    ) {
        val path = Path().apply {
            moveTo(sx, sy)
            quadTo(cx, cy, ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(140L, 420L))
        runGesture(GestureDescription.Builder().addStroke(stroke).build(), null)
    }

    private fun releaseJoystick(screenW: Float, screenH: Float) {
        val prev = activeJoystickStroke ?: return
        val center = mapNormalizedToScreen(BotConfig.JOYSTICK_X, BotConfig.JOYSTICK_Y)
        val path = Path().apply {
            moveTo(
                lastStickX.coerceIn(1f, (screenW - 2f).coerceAtLeast(1f)),
                lastStickY.coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
            )
            lineTo(center.x, center.y)
        }
        val finalStroke = prev.continueStroke(path, 0L, 42L, false)
        runGesture(GestureDescription.Builder().addStroke(finalStroke).build(), null)
    }

    private fun tapScreenPoint(
        x: Float,
        y: Float,
        durationMs: Long,
        screenW: Float,
        screenH: Float,
        jitter: Boolean = true
    ) {
        val offsetX = if (jitter) Random.nextInt(-9, 10).toFloat() else 0f
        val offsetY = if (jitter) Random.nextInt(-9, 10).toFloat() else 0f
        val tx = (x + offsetX).coerceIn(1f, (screenW - 2f).coerceAtLeast(1f))
        val ty = (y + offsetY).coerceIn(1f, (screenH - 2f).coerceAtLeast(1f))
        val path = Path().apply {
            moveTo(tx, ty)
            lineTo((tx + 1f).coerceAtMost((screenW - 1f).coerceAtLeast(1f)), (ty + 1f).coerceAtMost((screenH - 1f).coerceAtLeast(1f)))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        runGesture(GestureDescription.Builder().addStroke(stroke).build(), null)
    }
}
