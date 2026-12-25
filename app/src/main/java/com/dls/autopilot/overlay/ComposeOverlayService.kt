package com.dls.autopilot.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.dls.autopilot.engine.ActionOverlayPlan
import com.dls.autopilot.engine.ActionVector
import com.dls.autopilot.engine.ActionVectorType
import com.dls.autopilot.engine.GameButton
import com.dls.autopilot.lifecycle.ManagedService
import com.dls.autopilot.lifecycle.ServiceLifecycleCoordinator
import com.dls.autopilot.vision.PlayerBoundingBox
import com.dls.autopilot.vision.PlayerTeam
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

class ComposeOverlayService :
    Service(),
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner {

    companion object {
        const val ACTION_SHOW = "com.dls.autopilot.overlay.ACTION_SHOW"
        const val ACTION_HIDE = "com.dls.autopilot.overlay.ACTION_HIDE"
        const val ACTION_UNLOCK_TOUCH = "com.dls.autopilot.overlay.ACTION_UNLOCK_TOUCH"

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private var intentionalStop = false

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private lateinit var windowManager: WindowManager
    private var composeView: ComposeView? = null
    private var boxesOverlayView: ComposeView? = null
    private var windowParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            intentionalStop = true
            ServiceLifecycleCoordinator.markOverlayDesired(this, false)
            stopSelf()
            return
        }

        isRunning = true
        attachPlayerBoxesOverlay()
        attachOverlayView()
        observePassThroughFlag()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                intentionalStop = true
                ServiceLifecycleCoordinator.markOverlayDesired(this, false)
                ServiceLifecycleCoordinator.cancelScheduledRestart(this, ManagedService.OVERLAY)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UNLOCK_TOUCH -> {
                HudTelemetryState.setTouchPassThrough(false)
            }
            else -> {
                intentionalStop = false
                ServiceLifecycleCoordinator.markOverlayDesired(this, true)
                ServiceLifecycleCoordinator.recordServiceHeartbeat(this, "OVERLAY_STARTED")
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!intentionalStop && ServiceLifecycleCoordinator.isOverlayDesired(this)) {
            ServiceLifecycleCoordinator.scheduleServiceRestart(this, ManagedService.OVERLAY, 1200L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!intentionalStop && ServiceLifecycleCoordinator.isOverlayDesired(this)) {
            ServiceLifecycleCoordinator.recordServiceHeartbeat(this, "OVERLAY_TRIM_$level")
        }
    }

    private fun attachPlayerBoxesOverlay() {
        val flags =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        )

        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@ComposeOverlayService)
            setViewTreeViewModelStoreOwner(this@ComposeOverlayService)
            setViewTreeSavedStateRegistryOwner(this@ComposeOverlayService)
            setContent {
                val uiState by HudTelemetryState.state.collectAsState()
                Box(modifier = Modifier.fillMaxSize()) {
                    if (uiState.showPlayerBoxes && uiState.detectedPlayers.isNotEmpty()) {
                        PlayerBoundingBoxOverlay(players = uiState.detectedPlayers)
                    }
                    val plan = uiState.actionPlan
                    if (uiState.showActionOverlay && plan != null) {
                        ActionVectorOverlay(plan = plan, active = uiState.isBotActive)
                    }
                }
            }
        }
        boxesOverlayView = view
        windowManager.addView(view, params)
    }

    private fun attachOverlayView() {
        val baseFlags =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 120
        }
        windowParams = params

        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@ComposeOverlayService)
            setViewTreeViewModelStoreOwner(this@ComposeOverlayService)
            setViewTreeSavedStateRegistryOwner(this@ComposeOverlayService)
            setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    val uiState by HudTelemetryState.state.collectAsState()
                    DlsFloatingHud(
                        state = uiState,
                        onDrag = { dx, dy -> updateOverlayPosition(dx, dy) },
                        onToggleExpanded = { HudTelemetryState.toggleExpanded() },
                        onToggleBotActive = { HudTelemetryState.toggleBotActive() },
                        onToggleAutoSub = { HudTelemetryState.toggleAutoSub() },
                        onToggleSetPiece = { HudTelemetryState.toggleSetPiece() },
                        onToggleSafeDefense = { HudTelemetryState.toggleSafeDefense() },
                        onTogglePlayerBoxes = { HudTelemetryState.togglePlayerBoxes() },
                        onToggleActionOverlay = { HudTelemetryState.toggleActionOverlay() },
                        onEnableGhostMode = { HudTelemetryState.setTouchPassThrough(true) }
                    )
                }
            }
        }

        composeView = view
        windowManager.addView(view, params)
    }

    private fun observePassThroughFlag() {
        serviceScope.launch {
            HudTelemetryState.state
                .map { it.isTouchPassThrough }
                .distinctUntilChanged()
                .collect { passThrough ->
                    val view = composeView ?: return@collect
                    val params = windowParams ?: return@collect
                    params.flags = if (passThrough) {
                        params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    } else {
                        params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    }
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: IllegalArgumentException) {
                        // Safe ignore if view was detached during teardown
                    }
                }
        }
    }

    private fun updateOverlayPosition(dx: Float, dy: Float) {
        val view = composeView ?: return
        val params = windowParams ?: return
        params.x += dx.roundToInt()
        params.y = (params.y + dy.roundToInt()).coerceAtLeast(16)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: IllegalArgumentException) {
            // Safe ignore if view was detached
        }
    }

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        boxesOverlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
                // Safe ignore
            }
        }
        boxesOverlayView = null
        composeView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
                // Safe ignore
            }
        }
        composeView = null
        store.clear()
        if (!intentionalStop && ServiceLifecycleCoordinator.isOverlayDesired(this)) {
            ServiceLifecycleCoordinator.scheduleServiceRestart(this, ManagedService.OVERLAY, 1500L)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

private val HudGlassBg = Color(0xB30B0F14)
private val HudGhostBg = Color(0x5A0B0F14)
private val HudCyan = Color(0xFF06D6F2)
private val HudEmerald = Color(0xFF10B981)
private val HudAmber = Color(0xFFF59E0B)
private val HudRose = Color(0xFFEF4444)
private val HudBorder = Color(0x66334155)

@Composable
private fun DlsFloatingHud(
    state: HudUiState,
    onDrag: (Float, Float) -> Unit,
    onToggleExpanded: () -> Unit,
    onToggleBotActive: () -> Unit,
    onToggleAutoSub: () -> Unit,
    onToggleSetPiece: () -> Unit,
    onToggleSafeDefense: () -> Unit,
    onTogglePlayerBoxes: () -> Unit,
    onToggleActionOverlay: () -> Unit,
    onEnableGhostMode: () -> Unit
) {
    val bgColor = if (state.isTouchPassThrough) HudGhostBg else HudGlassBg
    val accent = if (state.isBotActive) HudEmerald else HudAmber
    val stanceColor = when (state.stanceLabel) {
        "DEF" -> HudCyan
        "ATK" -> HudRose
        else -> HudAmber
    }

    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bgColor)
            .border(1.dp, if (state.isBotActive) accent.copy(alpha = 0.55f) else HudBorder, RoundedCornerShape(14.dp))
    ) {
        // Compact draggable pill header (always non-blocking)
        Row(
            modifier = Modifier
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        onDrag(dragAmount.x, dragAmount.y)
                    }
                }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(accent)
            )
            Text(
                text = "${state.scoreText} · ${state.matchMinute}'",
                color = Color.White,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = state.formationCode,
                color = HudCyan,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = state.stanceLabel,
                color = stanceColor,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
            val fsmColor = when (state.fsmStateCode) {
                "SHT" -> HudRose
                "CTR" -> Color(0xFFC084FC)
                "PRS" -> HudAmber
                "ATK" -> HudEmerald
                "PAS" -> HudCyan
                else -> Color(0xFF94A3B8)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(fsmColor.copy(alpha = 0.22f))
                    .padding(horizontal = 4.dp, vertical = 1.dp)
            ) {
                Text(
                    text = state.fsmStateCode,
                    color = fsmColor,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
            if (state.activeButton != "-") {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(HudCyan.copy(alpha = 0.22f))
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = state.activeButton,
                        color = HudCyan,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Text(
                text = "${state.fps}f",
                color = Color(0xFF94A3B8),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace
            )
            if (!state.isTouchPassThrough) {
                Text(
                    text = if (state.isBotActive) "II" else "▶",
                    color = accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onToggleBotActive() }
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                )
                Text(
                    text = if (state.isHudExpanded) "▲" else "▼",
                    color = Color(0xFFCBD5E1),
                    fontSize = 10.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onToggleExpanded() }
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
        }

        // Expandable translucent telemetry & live toggle drawer
        AnimatedVisibility(visible = state.isHudExpanded && !state.isTouchPassThrough) {
            Column(
                modifier = Modifier
                    .width(214.dp)
                    .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                HorizontalDivider(color = HudBorder, thickness = 0.8.dp)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        TelemetryLine("STATE", state.screenStateLabel, HudCyan)
                        TelemetryLine("ACTION", state.lastActionLabel, Color.White)
                        TelemetryLine(
                            "TEMP",
                            "${"%.1f".format(state.batteryTempC)}°C · WD ${state.watchdogSecRemaining}s",
                            if (state.batteryTempC > 40f) HudRose else Color(0xFFCBD5E1)
                        )
                        TelemetryLine(
                            "VISION",
                            if (state.yoloActive) "YOLO + OCR" else "RADAR + OCR",
                            if (state.hasBall) HudEmerald else Color(0xFF94A3B8)
                        )
                        TelemetryLine(
                            "PLAYERS",
                            "T:${state.teammateCount} / O:${state.opponentCount}",
                            HudCyan
                        )
                        TelemetryLine(
                            "VECTOR",
                            state.actionPlan?.primaryVector?.label ?: "NONE",
                            if (state.showActionOverlay) HudEmerald else Color(0xFF94A3B8)
                        )
                        TelemetryLine(
                            "CTX",
                            "${state.formationCode} · ${state.contextReason}",
                            stanceColor
                        )
                        val fsmLineColor = when (state.fsmStateCode) {
                            "SHT" -> HudRose
                            "CTR" -> Color(0xFFC084FC)
                            "PRS" -> HudAmber
                            "ATK" -> HudEmerald
                            "PAS" -> HudCyan
                            else -> Color(0xFFCBD5E1)
                        }
                        TelemetryLine(
                            "FSM",
                            "${state.fsmStateName} ${state.fsmConfidencePct}% · ${state.fsmReason}",
                            fsmLineColor
                        )
                        TelemetryLine(
                            "BALL",
                            "v${"%.2f".format(state.fsmBallSpeed)} · sw:${state.fsmTransitions}",
                            Color(0xFF94A3B8)
                        )
                        TelemetryLine(
                            "POSS",
                            "${state.possessionPct}% ${state.possessionLabel}",
                            when (state.possessionLabel) {
                                "HOME" -> HudEmerald
                                "AWAY" -> HudRose
                                else -> HudAmber
                            }
                        )
                        TelemetryLine(
                            "STAM",
                            "A:${state.activeStaminaPct}% T:${state.teamStaminaPct}% (F:${state.fatiguedCount})",
                            when {
                                state.activeStaminaPct < 35 -> HudRose
                                state.activeStaminaPct < 60 -> HudAmber
                                else -> HudEmerald
                            }
                        )
                    }
                    JoystickVectorPad(dx = state.joystickDx, dy = state.joystickDy, active = state.isBotActive)
                }

                // Live Aggressiveness & Stamina meters
                HudMeterBar("AGG", state.aggressivenessPct, stanceColor)
                HudMeterBar(
                    "STM",
                    state.activeStaminaPct,
                    when {
                        state.activeStaminaPct < 35 -> HudRose
                        state.activeStaminaPct < 60 -> HudAmber
                        else -> HudEmerald
                    }
                )

                HorizontalDivider(color = HudBorder, thickness = 0.8.dp)

                HudToggleRow("Bot Active", state.isBotActive, HudEmerald) { onToggleBotActive() }
                HudToggleRow("Action Arrows & Map", state.showActionOverlay, HudEmerald) { onToggleActionOverlay() }
                HudToggleRow("Player Boxes (22)", state.showPlayerBoxes, HudCyan) { onTogglePlayerBoxes() }
                HudToggleRow("Auto-Sub", state.autoSubEnabled, HudCyan) { onToggleAutoSub() }
                HudToggleRow("Set-Pieces", state.setPieceEnabled, HudCyan) { onToggleSetPiece() }
                HudToggleRow("Lock Defense", state.safeDefenseMode, HudAmber) { onToggleSafeDefense() }

                Spacer(modifier = Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0x331E293B))
                        .border(0.8.dp, HudBorder, RoundedCornerShape(8.dp))
                        .clickable { onEnableGhostMode() }
                        .padding(vertical = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Ghost Mode (Touch Pass-Through)",
                        color = Color(0xFFCBD5E1),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun TelemetryLine(label: String, value: String, valueColor: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            color = Color(0xFF64748B),
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = value,
            color = valueColor,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1
        )
    }
}

@Composable
private fun HudMeterBar(label: String, pct: Int, color: Color) {
    val fraction = (pct.coerceIn(0, 100)) / 100f
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = label,
            color = Color(0xFF64748B),
            fontSize = 8.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.width(24.dp)
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color(0xFF1E293B))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(5.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(color)
            )
        }
        Text(
            text = "$pct%",
            color = color,
            fontSize = 8.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.width(28.dp)
        )
    }
}

@Composable
private fun HudToggleRow(label: String, checked: Boolean, activeColor: Color, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, color = Color(0xFFE2E8F0), fontSize = 10.5.sp)
        Switch(
            checked = checked,
            onCheckedChange = { onToggle() },
            modifier = Modifier.height(22.dp),
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = activeColor.copy(alpha = 0.85f),
                uncheckedThumbColor = Color(0xFF94A3B8),
                uncheckedTrackColor = Color(0xFF1E293B)
            )
        )
    }
}

@Composable
private fun JoystickVectorPad(dx: Float, dy: Float, active: Boolean) {
    Box(modifier = Modifier.size(38.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f - 2f
            val center = Offset(size.width / 2f, size.height / 2f)
            drawCircle(color = Color(0x331E293B), radius = r, center = center)
            drawCircle(color = HudBorder, radius = r, center = center, style = Stroke(width = 1.5f))
            val tip = Offset(
                center.x + dx.coerceIn(-1f, 1f) * (r * 0.78f),
                center.y + dy.coerceIn(-1f, 1f) * (r * 0.78f)
            )
            drawLine(
                color = if (active) HudCyan else HudAmber,
                start = center,
                end = tip,
                strokeWidth = 2.5f
            )
            drawCircle(color = if (active) HudEmerald else HudAmber, radius = 4f, center = tip)
        }
    }
}

@Composable
private fun PlayerBoundingBoxOverlay(players: List<PlayerBoundingBox>) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val labelPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 24f
            typeface = android.graphics.Typeface.MONOSPACE
            isFakeBoldText = true
            color = android.graphics.Color.WHITE
        }
        val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
        }

        for (p in players) {
            val isAlly = p.team == PlayerTeam.TEAMMATE || p.team == PlayerTeam.GOALKEEPER_ALLY
            val boxColor = when {
                p.isActiveControlled -> HudEmerald
                isAlly -> HudCyan
                p.team == PlayerTeam.OPPONENT || p.team == PlayerTeam.GOALKEEPER_OPP -> HudRose
                else -> HudAmber
            }
            val prefix = when (p.team) {
                PlayerTeam.TEAMMATE -> "T"
                PlayerTeam.GOALKEEPER_ALLY -> "GK"
                PlayerTeam.OPPONENT -> "O"
                PlayerTeam.GOALKEEPER_OPP -> "OGK"
                PlayerTeam.UNKNOWN -> "P"
            }
            val left = p.left * w
            val top = p.top * h
            val boxW = ((p.right - p.left) * w).coerceAtLeast(18f)
            val boxH = ((p.bottom - p.top) * h).coerceAtLeast(24f)

            drawRect(
                color = boxColor.copy(alpha = if (p.isActiveControlled) 0.95f else 0.78f),
                topLeft = Offset(left, top),
                size = Size(boxW, boxH),
                style = Stroke(width = if (p.isActiveControlled) 4f else 2.2f)
            )

            val tag = "$prefix#${p.trackingId}"
            val textW = labelPaint.measureText(tag)
            val tagY = (top - 6f).coerceAtLeast(26f)
            bgPaint.color = when {
                p.isActiveControlled -> 0xCC10B981.toInt()
                isAlly -> 0xB806D6F2.toInt()
                else -> 0xB8EF4444.toInt()
            }
            drawContext.canvas.nativeCanvas.drawRoundRect(
                left,
                tagY - 22f,
                left + textW + 10f,
                tagY + 4f,
                6f,
                6f,
                bgPaint
            )
            drawContext.canvas.nativeCanvas.drawText(tag, left + 5f, tagY - 2f, labelPaint)
        }
    }
}

@Composable
private fun ActionVectorOverlay(plan: ActionOverlayPlan, active: Boolean) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val shortEdge = minOf(w, h)
        val dashEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 9f), 0f)
        val fineDashEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 7f), 0f)

        val labelPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 23f
            typeface = android.graphics.Typeface.MONOSPACE
            isFakeBoldText = true
            color = android.graphics.Color.WHITE
        }
        val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
        }

        fun colorForType(type: ActionVectorType): Color = when (type) {
            ActionVectorType.SHOT_PATH -> HudRose
            ActionVectorType.PASS_TARGET -> HudCyan
            ActionVectorType.LOB_PASS_TARGET -> HudAmber
            ActionVectorType.CLEARANCE_PATH -> HudAmber
            ActionVectorType.DRIBBLE_ARROW -> HudEmerald
            ActionVectorType.MOVE_ARROW -> HudEmerald
            ActionVectorType.INTERCEPT_ARROW -> HudAmber
            ActionVectorType.TACKLE_ARROW -> HudRose
            ActionVectorType.PRESS_TARGET -> HudCyan
            ActionVectorType.SET_PIECE_SWIPE -> HudAmber
            ActionVectorType.MENU_TAP -> HudCyan
            ActionVectorType.AERIAL_LANDING -> HudAmber
        }

        fun badgeArgb(type: ActionVectorType): Int = when (type) {
            ActionVectorType.SHOT_PATH, ActionVectorType.TACKLE_ARROW -> 0xD4EF4444.toInt()
            ActionVectorType.LOB_PASS_TARGET, ActionVectorType.CLEARANCE_PATH,
            ActionVectorType.INTERCEPT_ARROW, ActionVectorType.SET_PIECE_SWIPE,
            ActionVectorType.AERIAL_LANDING -> 0xD4D97706.toInt()
            ActionVectorType.DRIBBLE_ARROW, ActionVectorType.MOVE_ARROW -> 0xD410B981.toInt()
            else -> 0xD406D6F2.toInt()
        }

        fun drawTag(text: String, x: Float, y: Float, argb: Int) {
            val tw = labelPaint.measureText(text)
            val tx = x.coerceIn(8f, (w - tw - 18f).coerceAtLeast(8f))
            val ty = y.coerceIn(30f, (h - 14f).coerceAtLeast(30f))
            bgPaint.color = argb
            drawContext.canvas.nativeCanvas.drawRoundRect(
                tx,
                ty - 22f,
                tx + tw + 12f,
                ty + 5f,
                7f,
                7f,
                bgPaint
            )
            drawContext.canvas.nativeCanvas.drawText(text, tx + 6f, ty - 2f, labelPaint)
        }

        fun drawArrowHead(from: Offset, to: Offset, color: Color, headLen: Float) {
            val angle = atan2(to.y - from.y, to.x - from.x)
            val left = Offset(
                to.x - headLen * cos(angle - 0.48f),
                to.y - headLen * sin(angle - 0.48f)
            )
            val right = Offset(
                to.x - headLen * cos(angle + 0.48f),
                to.y - headLen * sin(angle + 0.48f)
            )
            val head = Path().apply {
                moveTo(to.x, to.y)
                lineTo(left.x, left.y)
                lineTo(right.x, right.y)
                close()
            }
            drawPath(path = head, color = color)
        }

        fun drawActionVector(vec: ActionVector, alphaScale: Float) {
            val color = colorForType(vec.type).copy(alpha = (if (active) 0.95f else 0.45f) * alphaScale)
            val s = Offset(vec.fromX * w, vec.fromY * h)
            val e = Offset(vec.toX * w, vec.toY * h)

            if (vec.type == ActionVectorType.MENU_TAP) {
                drawCircle(color = color, radius = 26f, center = e, style = Stroke(width = 3.5f))
                drawCircle(color = color.copy(alpha = 0.25f * alphaScale), radius = 14f, center = e)
                drawTag(vec.label, e.x - 28f, e.y - 32f, badgeArgb(vec.type))
                return
            }

            val strokeW = if (vec.isPrimary) 5.0f else 2.2f
            val effect = when {
                !vec.isPrimary -> fineDashEffect
                vec.type == ActionVectorType.PASS_TARGET -> null
                vec.type == ActionVectorType.LOB_PASS_TARGET || vec.type == ActionVectorType.AERIAL_LANDING -> dashEffect
                else -> null
            }

            val cx = vec.ctrlX
            val cy = vec.ctrlY
            val tangentStart = if (cx != null && cy != null) {
                val c = Offset(cx * w, cy * h)
                val path = Path().apply {
                    moveTo(s.x, s.y)
                    quadraticBezierTo(c.x, c.y, e.x, e.y)
                }
                drawPath(
                    path = path,
                    color = color,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round, pathEffect = effect)
                )
                c
            } else {
                drawLine(
                    color = color,
                    start = s,
                    end = e,
                    strokeWidth = strokeW,
                    cap = StrokeCap.Round,
                    pathEffect = effect
                )
                s
            }

            if (vec.isPrimary) {
                drawArrowHead(tangentStart, e, color, if (vec.type == ActionVectorType.SHOT_PATH) 22f else 17f)
                // Target reticle ring for passes, shots, interceptions & aerial landings
                val reticleR = when (vec.type) {
                    ActionVectorType.SHOT_PATH -> 20f
                    ActionVectorType.PASS_TARGET, ActionVectorType.LOB_PASS_TARGET -> 18f
                    ActionVectorType.AERIAL_LANDING -> 22f
                    else -> 12f
                }
                drawCircle(color = color, radius = reticleR, center = e, style = Stroke(width = 2.6f))
                drawCircle(color = color.copy(alpha = 0.22f), radius = reticleR * 0.55f, center = e)
                val labelX = (s.x + e.x) * 0.5f - 28f
                val labelY = (s.y + e.y) * 0.5f - 14f
                drawTag(vec.label, labelX, labelY, badgeArgb(vec.type))
            } else {
                drawCircle(color = color, radius = 8f, center = e, style = Stroke(width = 2f))
                if (vec.targetPlayerId != null) {
                    drawTag(vec.label, e.x + 10f, e.y - 8f, 0x990F172A.toInt())
                }
            }
        }

        // 1. Aerial ball parabolic trajectory arc (from BallKalmanTracker)
        if (plan.aerialTrajectory.size >= 2) {
            val trajPath = Path().apply {
                moveTo(plan.aerialTrajectory[0].first * w, plan.aerialTrajectory[0].second * h)
                for (i in 1 until plan.aerialTrajectory.size) {
                    lineTo(plan.aerialTrajectory[i].first * w, plan.aerialTrajectory[i].second * h)
                }
            }
            drawPath(
                path = trajPath,
                color = HudAmber.copy(alpha = 0.72f),
                style = Stroke(width = 3f, pathEffect = dashEffect, cap = StrokeCap.Round)
            )
        }

        // 2. Live ball marker ring
        val ballPt = Offset(plan.ballX * w, plan.ballY * h)
        drawCircle(color = Color.White.copy(alpha = 0.85f), radius = 11f, center = ballPt, style = Stroke(width = 2.2f))

        // 3. Secondary candidate pass / aerial vectors
        for (sec in plan.secondaryVectors) {
            drawActionVector(sec, alphaScale = 0.58f)
        }

        // 4. Primary active action vector (shot path / pass target / directional arrow)
        val primary = plan.primaryVector
        if (primary != null) {
            drawActionVector(primary, alphaScale = 1.0f)
        }

        // 5. Mapped AccessibilityService Touch-Point Overlay (exact joystick + A/B/C execution points)
        val map = plan.touchMapping
        val joyCenter = Offset(map.joystickCenterX * w, map.joystickCenterY * h)
        val joyRadiusPx = (map.joystickRadiusRatio * shortEdge).coerceAtLeast(36f)
        val joyMag = hypot(map.joystickDx, map.joystickDy)
        val joyTip = if (joyMag > 0.05f && !map.releaseJoystickForPress) {
            Offset(
                (joyCenter.x + (map.joystickDx / joyMag) * joyRadiusPx).coerceIn(1f, w - 2f),
                (joyCenter.y + (map.joystickDy / joyMag) * joyRadiusPx).coerceIn(1f, h - 2f)
            )
        } else {
            joyCenter
        }

        // Bridge dashed line linking pitch origin to mapped joystick control
        if (primary != null && primary.type != ActionVectorType.MENU_TAP && primary.type != ActionVectorType.SET_PIECE_SWIPE) {
            val origin = Offset(primary.fromX * w, primary.fromY * h)
            if (joyMag > 0.05f && !map.releaseJoystickForPress) {
                drawLine(
                    color = HudEmerald.copy(alpha = 0.24f),
                    start = origin,
                    end = joyTip,
                    strokeWidth = 1.6f,
                    pathEffect = fineDashEffect
                )
            }
        }

        // Joystick virtual pad circle + live mapped drag arrow
        drawCircle(
            color = HudCyan.copy(alpha = if (active) 0.42f else 0.20f),
            radius = joyRadiusPx,
            center = joyCenter,
            style = Stroke(width = 2.2f, pathEffect = fineDashEffect)
        )
        if (joyMag > 0.05f && !map.releaseJoystickForPress) {
            drawLine(
                color = HudEmerald.copy(alpha = 0.92f),
                start = joyCenter,
                end = joyTip,
                strokeWidth = 4.2f,
                cap = StrokeCap.Round
            )
            drawArrowHead(joyCenter, joyTip, HudEmerald.copy(alpha = 0.92f), 14f)
            drawCircle(color = HudEmerald, radius = 9f, center = joyTip)
        } else if (map.releaseJoystickForPress) {
            drawTag("NO-JOY", joyCenter.x - 36f, joyCenter.y + 8f, 0xCC0F172A.toInt())
        }

        // Mapped button execution ring (A / B / C)
        if (map.activeButton != GameButton.NONE) {
            val btnPt = Offset(map.buttonX * w, map.buttonY * h)
            val btnColor = when (map.activeButton) {
                GameButton.A_SHOOT -> HudRose
                GameButton.B_PASS -> HudCyan
                GameButton.C_LOB -> HudAmber
                GameButton.NONE -> Color.White
            }
            val btnCode = when (map.activeButton) {
                GameButton.A_SHOOT -> "A"
                GameButton.B_PASS -> "B"
                GameButton.C_LOB -> "C"
                GameButton.NONE -> ""
            }
            drawCircle(color = btnColor.copy(alpha = 0.22f), radius = 44f, center = btnPt)
            drawCircle(color = btnColor.copy(alpha = 0.96f), radius = 44f, center = btnPt, style = Stroke(width = 4.2f))
            val btnArgb = when (map.activeButton) {
                GameButton.A_SHOOT -> 0xD4EF4444.toInt()
                GameButton.B_PASS -> 0xD406D6F2.toInt()
                GameButton.C_LOB -> 0xD4D97706.toInt()
                GameButton.NONE -> 0xCC0F172A.toInt()
            }
            val durText = if (map.holdDurationMs > 0L) "$btnCode ${map.holdDurationMs}ms" else btnCode
            drawTag(durText, btnPt.x - 42f, btnPt.y - 52f, btnArgb)

            if (primary != null && primary.type != ActionVectorType.MENU_TAP) {
                val targetPt = Offset(primary.toX * w, primary.toY * h)
                drawLine(
                    color = btnColor.copy(alpha = 0.26f),
                    start = targetPt,
                    end = btnPt,
                    strokeWidth = 1.6f,
                    pathEffect = fineDashEffect
                )
            }
        }
    }
}
