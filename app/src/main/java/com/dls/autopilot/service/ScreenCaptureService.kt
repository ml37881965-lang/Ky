package com.dls.autopilot.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.dls.autopilot.MainActivity
import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.engine.ActionVectorMapper
import com.dls.autopilot.engine.BotAction
import com.dls.autopilot.engine.BotDecisionEngine
import com.dls.autopilot.engine.GameButton
import com.dls.autopilot.lifecycle.ManagedService
import com.dls.autopilot.lifecycle.ServiceLifecycleCoordinator
import com.dls.autopilot.overlay.ComposeOverlayService
import com.dls.autopilot.overlay.HudTelemetryState
import com.dls.autopilot.vision.PitchFrameState
import com.dls.autopilot.vision.ScreenState
import com.dls.autopilot.vision.VisionAnalyzer

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START_CAPTURE"
        const val ACTION_STOP = "com.dls.autopilot.ACTION_STOP_CAPTURE"
        const val ACTION_PROJECTION_ERROR = "com.dls.autopilot.ACTION_PROJECTION_ERROR"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        const val EXTRA_ERROR_MESSAGE = "EXTRA_ERROR_MESSAGE"
        const val EXTRA_RETRY_CAPTURE = "EXTRA_RETRY_CAPTURE"

        // High-frequency 60 FPS continuous screen capture target
        const val TARGET_CAPTURE_FPS = 60
        private const val CAPTURE_INTERVAL_NS = 16_666_666L // ~60 FPS pacing

        private const val CHANNEL_ID = "dls_autopilot_channel"
        private const val NOTIFICATION_ID = 4041
        private const val ERROR_NOTIFICATION_ID = 4042
        private const val MAX_DISPLAY_RETRIES = 3

        @Volatile
        var isCapturing: Boolean = false
            private set
    }

    private var intentionalStop = false

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler
    private lateinit var visionAnalyzer: VisionAnalyzer
    private val decisionEngine = BotDecisionEngine()

    // Reusable bitmaps eliminate 60 FPS allocation / GC churn during long sessions
    private var reusableRowBitmap: Bitmap? = null
    private var reusableCroppedBitmap: Bitmap? = null
    private val srcRect = Rect()
    private val dstRect = Rect()

    private var currentCaptureW = 0
    private var currentCaptureH = 0
    private var lastCaptureFrameNs = 0L
    private var lastFpsWindowNs = 0L
    private var captureFramesInWindow = 0
    private var measuredCaptureFps = 0
    private var lastAnalysisMs = 0L
    private var sessionStartMs = 0L
    private var lastBatteryTempC = 32.0f
    private var displayRetryCount = 0

    // 24/7 Watchdog state for freeze, pop-up & crash recovery
    private var lastFrameSignature = 0L
    private var lastProgressMs = 0L
    private var watchdogAttempts = 0

    // Mandatory MediaProjection.Callback for Android 14 (API 34+) continuous capture & resize handling
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            super.onStop()
            isCapturing = false
            releaseProjectionResources()
            reportProjectionError("স্ক্রিন ক্যাপচার সেশন বন্ধ হয়েছে — পুনরায় অনুমতি দিতে ট্যাপ করুন")
            stopSelf()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            super.onCapturedContentResize(width, height)
            if (::workerHandler.isInitialized && width > 0 && height > 0) {
                workerHandler.post {
                    ensureDisplayMatchesOrientation()
                    syncViewportToAccessibility(currentCaptureW, currentCaptureH)
                }
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            super.onCapturedContentVisibilityChanged(isVisible)
            if (isVisible) {
                lastProgressMs = System.currentTimeMillis()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("DlsCapture60FpsWorker", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        workerHandler = Handler(workerThread.looper)
        sessionStartMs = System.currentTimeMillis()
        lastProgressMs = sessionStartMs
        lastFpsWindowNs = SystemClock.elapsedRealtimeNanos()
        visionAnalyzer = VisionAnalyzer(applicationContext)
        createNotificationChannel()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            intentionalStop = true
            ServiceLifecycleCoordinator.markCaptureDesired(this, false)
            ServiceLifecycleCoordinator.cancelScheduledRestart(this, ManagedService.CAPTURE_RECOVERY)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action != ACTION_START) {
            reportProjectionError("অবৈধ ক্যাপচার কমান্ড পাওয়া গেছে")
            stopSelf()
            return START_NOT_STICKY
        }

        intentionalStop = false

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            reportProjectionError("MediaProjection অনুমতি প্রত্যাখ্যান করা হয়েছে — আবার অনুমতি দিন")
            stopSelf()
            return START_NOT_STICKY
        }

        // Start foreground service BEFORE getMediaProjection (required on Android 14 / API 34+)
        try {
            val notification = buildNotification("60 FPS MediaProjection · Continuous AI Capture সক্রিয়")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: SecurityException) {
            reportProjectionError("ফোরগ্রাউন্ড MediaProjection অনুমতি নেই: ${e.localizedMessage ?: "SecurityException"}")
            stopSelf()
            return START_NOT_STICKY
        } catch (e: IllegalStateException) {
            reportProjectionError("সার্ভিস শুরু করা যায়নি: ${e.localizedMessage ?: "IllegalStateException"}")
            stopSelf()
            return START_NOT_STICKY
        }

        val started = setupProjection(resultCode, resultData)
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        ServiceLifecycleCoordinator.markCaptureDesired(this, true)
        ServiceLifecycleCoordinator.recordServiceHeartbeat(this, "CAPTURE_STARTED")

        // START_REDELIVER_INTENT ensures Android tries to restart with intent after transient memory kills
        return START_REDELIVER_INTENT
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!intentionalStop && ServiceLifecycleCoordinator.isCaptureDesired(this)) {
            ServiceLifecycleCoordinator.scheduleServiceRestart(this, ManagedService.CAPTURE_RECOVERY, 1500L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!intentionalStop && ServiceLifecycleCoordinator.isCaptureDesired(this)) {
            ServiceLifecycleCoordinator.recordServiceHeartbeat(this, "CAPTURE_TRIM_$level")
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DlsAutopilot:MediaProjection60Fps").apply {
                setReferenceCounted(false)
                acquire(BotConfig.MAX_CONTINUOUS_HOURS * 3_600_000L)
            }
        } catch (_: Exception) {
            // Non-fatal if WakeLock cannot be acquired on restricted devices
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::workerHandler.isInitialized && virtualDisplay != null) {
            workerHandler.post { ensureDisplayMatchesOrientation() }
        }
    }

    private fun getRealDisplaySize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun getDisplayRotation(): Int {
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

    private fun syncViewportToAccessibility(captureW: Int, captureH: Int) {
        if (captureW <= 0 || captureH <= 0) return
        val (realW, realH) = getRealDisplaySize()
        DlsAccessibilityService.updateProjectionViewport(
            captureWidth = captureW,
            captureHeight = captureH,
            displayWidth = realW,
            displayHeight = realH,
            captureRotation = getDisplayRotation()
        )
    }

    private fun setupProjection(resultCode: Int, data: Intent): Boolean {
        return try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mgr.getMediaProjection(resultCode, data)
            if (projection == null) {
                reportProjectionError("MediaProjection টোকেন তৈরি ব্যর্থ হয়েছে (null)")
                return false
            }

            projection.registerCallback(projectionCallback, workerHandler)
            mediaProjection = projection

            val (realW, realH) = getRealDisplaySize()
            currentCaptureW = (realW * BotConfig.CAPTURE_SCALE).toInt().coerceAtLeast(270)
            currentCaptureH = (realH * BotConfig.CAPTURE_SCALE).toInt().coerceAtLeast(270)

            createImageReader(currentCaptureW, currentCaptureH)

            virtualDisplay = projection.createVirtualDisplay(
                "DlsAutoCapture60Fps",
                currentCaptureW,
                currentCaptureH,
                resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                workerHandler
            )

            displayRetryCount = 0
            isCapturing = true
            syncViewportToAccessibility(currentCaptureW, currentCaptureH)
            true
        } catch (e: SecurityException) {
            reportProjectionError("MediaProjection অনুমতি বাতিল বা অকার্যকর: ${e.localizedMessage ?: "SecurityException"}")
            releaseProjectionResources()
            false
        } catch (e: IllegalStateException) {
            reportProjectionError("VirtualDisplay তৈরি করা যায়নি: ${e.localizedMessage ?: "IllegalStateException"}")
            releaseProjectionResources()
            false
        } catch (e: Exception) {
            reportProjectionError("স্ক্রিন ক্যাপচার ত্রুটি: ${e.localizedMessage ?: "Unknown"}")
            releaseProjectionResources()
            false
        }
    }

    private fun ensureDisplayMatchesOrientation() {
        val (realW, realH) = getRealDisplaySize()
        val targetW = (realW * BotConfig.CAPTURE_SCALE).toInt().coerceAtLeast(270)
        val targetH = (realH * BotConfig.CAPTURE_SCALE).toInt().coerceAtLeast(270)
        if (targetW == currentCaptureW && targetH == currentCaptureH && imageReader != null) return

        try {
            currentCaptureW = targetW
            currentCaptureH = targetH
            val oldReader = imageReader
            recycleFrameBuffers()
            createImageReader(targetW, targetH)
            virtualDisplay?.resize(targetW, targetH, resources.displayMetrics.densityDpi)
            virtualDisplay?.surface = imageReader?.surface
            oldReader?.close()
            displayRetryCount = 0
            syncViewportToAccessibility(targetW, targetH)
        } catch (e: Exception) {
            if (++displayRetryCount <= MAX_DISPLAY_RETRIES) {
                workerHandler.postDelayed({ ensureDisplayMatchesOrientation() }, 400L)
            } else {
                reportProjectionError("রেজোলিউশন পরিবর্তনের পর VirtualDisplay রিস্টার্ট ব্যর্থ: ${e.localizedMessage ?: "Error"}")
            }
        }
    }

    private fun recycleFrameBuffers() {
        reusableRowBitmap?.recycle()
        reusableRowBitmap = null
        reusableCroppedBitmap?.recycle()
        reusableCroppedBitmap = null
    }

    private fun createImageReader(captureW: Int, captureH: Int) {
        // Triple-buffered ImageReader keeps 60 FPS VirtualDisplay flowing without blocking
        imageReader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 3)
        imageReader?.setOnImageAvailableListener({ reader ->
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val nowMs = System.currentTimeMillis()
            val image = try {
                reader.acquireLatestImage()
            } catch (_: IllegalStateException) {
                null
            } ?: return@setOnImageAvailableListener

            var needsResize = false
            try {
                // Track continuous 60 FPS screen-capture rate independently of AI inference cadence
                if (nowNs - lastCaptureFrameNs < CAPTURE_INTERVAL_NS - 1_500_000L) {
                    return@setOnImageAvailableListener
                }
                lastCaptureFrameNs = nowNs
                captureFramesInWindow++
                if (nowNs - lastFpsWindowNs >= 1_000_000_000L) {
                    measuredCaptureFps = captureFramesInWindow.coerceIn(0, TARGET_CAPTURE_FPS)
                    captureFramesInWindow = 0
                    lastFpsWindowNs = nowNs
                }

                // Reconfigure VirtualDisplay automatically if phone rotated Portrait -> Landscape
                val (realW, realH) = getRealDisplaySize()
                if ((realW > realH) != (captureW > captureH)) {
                    needsResize = true
                    return@setOnImageAvailableListener
                }

                // Decouple AI/OCR cadence from 60 FPS capture to maintain low latency & avoid OOM
                if (nowMs - lastAnalysisMs < BotConfig.ANALYSIS_INTERVAL_MS) return@setOnImageAvailableListener
                if (shouldPauseForSafety(nowMs)) return@setOnImageAvailableListener
                lastAnalysisMs = nowMs

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowWidth = captureW + (rowStride - pixelStride * captureW) / pixelStride

                var rowBmp = reusableRowBitmap
                if (rowBmp == null || rowBmp.width != rowWidth || rowBmp.height != captureH) {
                    rowBmp?.recycle()
                    rowBmp = Bitmap.createBitmap(rowWidth, captureH, Bitmap.Config.ARGB_8888)
                    reusableRowBitmap = rowBmp
                }
                buffer.rewind()
                rowBmp.copyPixelsFromBuffer(buffer)

                val frameBitmap: Bitmap = if (rowWidth == captureW) {
                    rowBmp
                } else {
                    var cropBmp = reusableCroppedBitmap
                    if (cropBmp == null || cropBmp.width != captureW || cropBmp.height != captureH) {
                        cropBmp?.recycle()
                        cropBmp = Bitmap.createBitmap(captureW, captureH, Bitmap.Config.ARGB_8888)
                        reusableCroppedBitmap = cropBmp
                    }
                    srcRect.set(0, 0, captureW, captureH)
                    dstRect.set(0, 0, captureW, captureH)
                    Canvas(cropBmp).drawBitmap(rowBmp, srcRect, dstRect, null)
                    cropBmp
                }

                val frameState = visionAnalyzer.analyze(frameBitmap)
                val wdRemainSec = ((BotConfig.WATCHDOG_TIMEOUT_MS - (nowMs - lastProgressMs)) / 1000L).toInt().coerceAtLeast(0)
                val liveFps = if (measuredCaptureFps > 0) measuredCaptureFps else TARGET_CAPTURE_FPS
                val screenBadge = "${frameState.classification.activeScreen.shortLabel} ${(frameState.classification.confidence * 100f).toInt()}%".take(11)
                HudTelemetryState.updateDetectedPlayers(frameState.playerSummary)

                if (!HudTelemetryState.state.value.isBotActive) {
                    HudTelemetryState.updateActionPlan(null)
                    HudTelemetryState.updateFromFrame(
                        screenStateLabel = screenBadge,
                        stanceLabel = decisionEngine.currentStanceCode(),
                        homeGoals = frameState.homeGoals,
                        awayGoals = frameState.awayGoals,
                        matchMinute = frameState.matchMinute,
                        fps = liveFps,
                        lastActionLabel = "PAUSED",
                        activeButton = "-",
                        joystickDx = 0f,
                        joystickDy = 0f,
                        hasBall = frameState.hasBall,
                        yoloActive = frameState.yoloActive,
                        watchdogSecRemaining = wdRemainSec,
                        batteryTempC = lastBatteryTempC
                    )
                    DlsAccessibilityService.instance?.executeBotAction(BotAction.Idle)
                    return@setOnImageAvailableListener
                }

                if (runWatchdogCheck(nowMs, frameState)) {
                    HudTelemetryState.updateActionPlan(null)
                    HudTelemetryState.updateFromFrame(
                        screenStateLabel = "WATCHDOG",
                        stanceLabel = decisionEngine.currentStanceCode(),
                        homeGoals = frameState.homeGoals,
                        awayGoals = frameState.awayGoals,
                        matchMinute = frameState.matchMinute,
                        fps = liveFps,
                        lastActionLabel = "RESET",
                        activeButton = "-",
                        joystickDx = 0f,
                        joystickDy = 0f,
                        hasBall = frameState.hasBall,
                        yoloActive = frameState.yoloActive,
                        watchdogSecRemaining = wdRemainSec,
                        batteryTempC = lastBatteryTempC
                    )
                    return@setOnImageAvailableListener
                }

                val action = decisionEngine.decide(frameState)
                HudTelemetryState.updateMatchContext(decisionEngine.latestContext())
                HudTelemetryState.updateFsmSnapshot(decisionEngine.latestFsm())
                val actionPlan = ActionVectorMapper.buildPlan(frameState, action)
                HudTelemetryState.updateActionPlan(actionPlan)
                val meta = when (action) {
                    is BotAction.MatchControl -> {
                        val b = when (action.button) {
                            GameButton.A_SHOOT -> "A"
                            GameButton.B_PASS -> "B"
                            GameButton.C_LOB -> "C"
                            GameButton.NONE -> "-"
                        }
                        val lbl = if (action.releaseJoystickForPress && b == "B") "NO-JOY B" else if (b == "-") "DRIBBLE" else "BTN $b"
                        arrayOf<Any>(lbl, b, action.joyDx, action.joyDy)
                    }
                    is BotAction.MenuTap -> arrayOf<Any>("MENU TAP", "-", 0f, 0f)
                    is BotAction.TacticToggle -> arrayOf<Any>("STANCE", "-", 0f, 0f)
                    is BotAction.CurvedSwipe -> arrayOf<Any>("SWIPE", "-", 0f, 0f)
                    is BotAction.WatchdogReset -> arrayOf<Any>("POPUP FIX", "-", 0f, 0f)
                    BotAction.Idle -> arrayOf<Any>("IDLE", "-", 0f, 0f)
                }
                HudTelemetryState.updateFromFrame(
                    screenStateLabel = screenBadge,
                    stanceLabel = decisionEngine.currentStanceCode(),
                    homeGoals = frameState.homeGoals,
                    awayGoals = frameState.awayGoals,
                    matchMinute = frameState.matchMinute,
                    fps = liveFps,
                    lastActionLabel = meta[0] as String,
                    activeButton = meta[1] as String,
                    joystickDx = meta[2] as Float,
                    joystickDy = meta[3] as Float,
                    hasBall = frameState.hasBall,
                    yoloActive = frameState.yoloActive,
                    watchdogSecRemaining = wdRemainSec,
                    batteryTempC = lastBatteryTempC
                )
                DlsAccessibilityService.instance?.executeActionPlan(actionPlan)
            } finally {
                image.close()
                if (needsResize) {
                    workerHandler.post { ensureDisplayMatchesOrientation() }
                }
            }
        }, workerHandler)
    }

    private fun runWatchdogCheck(nowMs: Long, frame: PitchFrameState): Boolean {
        val signature = ((frame.ballX * 100).toInt().toLong() shl 20) or
            ((frame.playerX * 100).toInt().toLong() shl 10) or
            frame.screenState.ordinal.toLong()

        if (frame.screenState == ScreenState.IN_MATCH && signature != lastFrameSignature) {
            lastFrameSignature = signature
            lastProgressMs = nowMs
            watchdogAttempts = 0
            return false
        }

        // Prevent watchdog from backing out of Career menus while valid OCR menu buttons are being navigated
        if (frame.screenState != ScreenState.AD_OR_NETWORK_POPUP && frame.ocrTapX > 0f) {
            lastProgressMs = nowMs
            watchdogAttempts = 0
            return false
        }

        if (frame.screenState == ScreenState.AD_OR_NETWORK_POPUP) {
            val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.SKIP_AD_X
            val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.SKIP_AD_Y
            DlsAccessibilityService.instance?.executeBotAction(BotAction.WatchdogReset(tapX, tapY, useBackFallback = false))
            lastProgressMs = nowMs
            return true
        }

        if (nowMs - lastProgressMs >= BotConfig.WATCHDOG_TIMEOUT_MS) {
            watchdogAttempts++
            lastProgressMs = nowMs
            if (watchdogAttempts >= 3) {
                watchdogAttempts = 0
                relaunchDlsGame()
            } else {
                val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.SKIP_AD_X
                val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.SKIP_AD_Y
                DlsAccessibilityService.instance?.executeBotAction(
                    BotAction.WatchdogReset(tapX, tapY, useBackFallback = watchdogAttempts == 2)
                )
            }
            return true
        }
        return false
    }

    private fun relaunchDlsGame() {
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage(BotConfig.DLS_PACKAGE_NAME)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (launchIntent != null) startActivity(launchIntent)
        } catch (_: Exception) {
            // Safe ignore if DLS is not installed on test device
        }
    }

    private fun shouldPauseForSafety(nowMs: Long): Boolean {
        val elapsedHours = (nowMs - sessionStartMs) / 3_600_000.0
        if (elapsedHours >= BotConfig.MAX_CONTINUOUS_HOURS) {
            intentionalStop = true
            ServiceLifecycleCoordinator.markCaptureDesired(this, false)
            stopSelf()
            return true
        }
        if (BotConfig.THERMAL_GUARD_ENABLED) {
            val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 320) ?: 320
            lastBatteryTempC = tempTenths / 10f
            if (tempTenths > 420) return true // Pause above 42.0 C
        }
        return false
    }

    private fun reportProjectionError(message: String) {
        HudTelemetryState.updateFromFrame(
            screenStateLabel = "CAP ERROR",
            stanceLabel = decisionEngine.currentStanceCode(),
            homeGoals = 0,
            awayGoals = 0,
            matchMinute = 0,
            fps = 0,
            lastActionLabel = "DENIED",
            activeButton = "-",
            joystickDx = 0f,
            joystickDy = 0f,
            hasBall = false,
            yoloActive = false,
            watchdogSecRemaining = 0,
            batteryTempC = lastBatteryTempC
        )

        sendBroadcast(
            Intent(ACTION_PROJECTION_ERROR).apply {
                setPackage(packageName)
                putExtra(EXTRA_ERROR_MESSAGE, message)
            }
        )

        try {
            val retryIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_RETRY_CAPTURE, true)
            }
            val retryPending = PendingIntent.getActivity(
                this,
                202,
                retryIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val errNotification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("DLS Autopilot · Capture বন্ধ হয়েছে")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(retryPending)
                .setAutoCancel(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(ERROR_NOTIFICATION_ID, errNotification)
        } catch (_: Exception) {
            // Safe ignore if notification permission was revoked
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DLS Autopilot 60 FPS Capture",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val unlockIntent = Intent(this, ComposeOverlayService::class.java).apply {
            action = ComposeOverlayService.ACTION_UNLOCK_TOUCH
        }
        val unlockPending = PendingIntent.getService(
            this,
            101,
            unlockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DLS Autopilot · 60 FPS")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(0, "HUD আনলক", unlockPending)
            .setOngoing(true)
            .build()
    }

    private fun releaseProjectionResources() {
        DlsAccessibilityService.instance?.cancelActiveGestures()
        DlsAccessibilityService.clearProjectionViewport()
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        recycleFrameBuffers()
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
    }

    override fun onDestroy() {
        val shouldScheduleRecovery = !intentionalStop && ServiceLifecycleCoordinator.isCaptureDesired(this)
        isCapturing = false
        releaseProjectionResources()
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
        visionAnalyzer.close()
        workerThread.quitSafely()
        if (shouldScheduleRecovery) {
            ServiceLifecycleCoordinator.scheduleServiceRestart(this, ManagedService.CAPTURE_RECOVERY, 1800L)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
