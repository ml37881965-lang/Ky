package com.dls.autopilot

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.dls.autopilot.lifecycle.PermissionFlowManager
import com.dls.autopilot.lifecycle.PermissionStep
import com.dls.autopilot.lifecycle.ServiceLifecycleCoordinator
import com.dls.autopilot.overlay.ComposeOverlayService
import com.dls.autopilot.overlay.HudTelemetryState
import com.dls.autopilot.service.ScreenCaptureService

class MainActivity : AppCompatActivity() {

    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var statusText: TextView

    // Sequential permission flow state: OVERLAY -> ACCESSIBILITY -> NOTIFICATIONS -> MEDIA_PROJECTION
    private var unifiedFlowActive = false
    private var awaitingStep: PermissionStep? = null

    private val projectionErrorReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val message = intent?.getStringExtra(ScreenCaptureService.EXTRA_ERROR_MESSAGE)
                ?: "স্ক্রিন ক্যাপচার অনুমতি বাতিল হয়েছে বা প্রজেকশন বন্ধ হয়ে গেছে"
            unifiedFlowActive = false
            awaitingStep = null
            statusText.text = "ত্রুটি: $message"
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private val overlaySettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        handleReturningFromStep(PermissionStep.OVERLAY)
    }

    private val accessibilitySettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        handleReturningFromStep(PermissionStep.ACCESSIBILITY)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (unifiedFlowActive) {
                advanceUnifiedPermissionFlow()
            } else {
                requestScreenCaptureConsent()
            }
        } else {
            unifiedFlowActive = false
            awaitingStep = null
            val msg = "সার্ভিস নোটিফিকেশন অনুমতি ছাড়া ব্যাকগ্রাউন্ড ক্যাপচার ও রিকভারি অ্যালার্ট চলবে না"
            statusText.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        unifiedFlowActive = false
        awaitingStep = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startAutopilotServices(result.resultCode, result.data!!)
        } else {
            val reason = if (result.resultCode == Activity.RESULT_CANCELED) {
                "স্ক্রিন ক্যাপচার অনুমতি বাতিল করা হয়েছে (আবার চেষ্টা করুন)"
            } else {
                "স্ক্রিন ক্যাপচার টোকেন পাওয়া যায়নি (Code: ${result.resultCode})"
            }
            statusText.text = "অনুমতি ব্যর্থ: $reason"
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        }
    }

    private fun startAutopilotServices(resultCode: Int, data: Intent) {
        try {
            ServiceLifecycleCoordinator.markCaptureDesired(this, true)
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            if (PermissionFlowManager.isOverlayGranted(this)) {
                ServiceLifecycleCoordinator.markOverlayDesired(this, true)
                ServiceLifecycleCoordinator.tryStartOverlayService(this)
            }
            statusText.text = "সব অনুমতি সম্পন্ন · 60 FPS MediaProjection ও Floating HUD চালু"
        } catch (e: SecurityException) {
            ServiceLifecycleCoordinator.markCaptureDesired(this, false)
            val msg = "MediaProjection অনুমতি প্রত্যাখ্যান বা সিস্টেম ব্লক করেছে: ${e.localizedMessage ?: "SecurityException"}"
            statusText.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        } catch (e: IllegalStateException) {
            val msg = "ফোরগ্রাউন্ড সার্ভিস চালু করা যায়নি: ${e.localizedMessage ?: "IllegalStateException"}"
            statusText.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun startUnifiedPermissionFlow() {
        unifiedFlowActive = true
        awaitingStep = null
        advanceUnifiedPermissionFlow()
    }

    private fun handleReturningFromStep(step: PermissionStep) {
        if (!unifiedFlowActive || awaitingStep != step) return
        if (PermissionFlowManager.isStepSatisfied(this, step)) {
            awaitingStep = null
            advanceUnifiedPermissionFlow()
        } else {
            unifiedFlowActive = false
            awaitingStep = null
            val msg = "${PermissionFlowManager.stepLabel(step)} — সম্পন্ন না করায় ফ্লো থামানো হয়েছে"
            statusText.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun advanceUnifiedPermissionFlow() {
        val snap = PermissionFlowManager.snapshot(this)
        statusText.text = PermissionFlowManager.stepLabel(snap.nextStep)

        when (snap.nextStep) {
            PermissionStep.OVERLAY -> {
                awaitingStep = PermissionStep.OVERLAY
                overlaySettingsLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            }
            PermissionStep.ACCESSIBILITY -> {
                // Ensure Floating HUD stays enabled once overlay permission is already granted
                ServiceLifecycleCoordinator.markOverlayDesired(this, true)
                awaitingStep = PermissionStep.ACCESSIBILITY
                accessibilitySettingsLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            PermissionStep.NOTIFICATIONS -> {
                awaitingStep = PermissionStep.NOTIFICATIONS
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    advanceUnifiedPermissionFlow()
                }
            }
            PermissionStep.MEDIA_PROJECTION -> {
                awaitingStep = PermissionStep.MEDIA_PROJECTION
                requestScreenCaptureConsent()
            }
            PermissionStep.COMPLETE -> {
                unifiedFlowActive = false
                awaitingStep = null
                if (PermissionFlowManager.isOverlayGranted(this) && !ComposeOverlayService.isRunning) {
                    ServiceLifecycleCoordinator.markOverlayDesired(this, true)
                    ServiceLifecycleCoordinator.tryStartOverlayService(this)
                }
                refreshStatusSummary()
            }
        }
    }

    private fun requestScreenCaptureConsent() {
        try {
            captureLauncher.launch(projectionManager.createScreenCaptureIntent())
        } catch (e: Exception) {
            unifiedFlowActive = false
            awaitingStep = null
            val msg = "ক্যাপচার ডায়ালগ খোলা যায়নি: ${e.localizedMessage ?: "Unknown error"}"
            statusText.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshStatusSummary() {
        val snap = PermissionFlowManager.snapshot(this)
        val ovl = if (snap.overlayGranted) "সক্রিয়" else "বন্ধ"
        val acc = if (snap.accessibilityGranted) "সক্রিয়" else "বন্ধ"
        val cap = if (snap.mediaProjectionActive) "60 FPS সক্রিয়" else "বন্ধ"
        statusText.text = "Overlay: $ovl · Accessibility: $acc · Capture: $cap"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        statusText = findViewById(R.id.tvStatus)

        ContextCompat.registerReceiver(
            this,
            projectionErrorReceiver,
            IntentFilter(ScreenCaptureService.ACTION_PROJECTION_ERROR),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        findViewById<Button>(R.id.btnUnifiedSetup).setOnClickListener {
            startUnifiedPermissionFlow()
        }

        findViewById<Button>(R.id.btnOverlayPermission).setOnClickListener {
            if (!PermissionFlowManager.isOverlayGranted(this)) {
                overlaySettingsLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            } else {
                HudTelemetryState.setTouchPassThrough(false)
                ServiceLifecycleCoordinator.markOverlayDesired(this, true)
                ServiceLifecycleCoordinator.tryStartOverlayService(this)
                Toast.makeText(this, "Floating Compose HUD সক্রিয় করা হয়েছে", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnEnableAccessibility).setOnClickListener {
            accessibilitySettingsLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnStartBot).setOnClickListener {
            startUnifiedPermissionFlow()
        }

        findViewById<Button>(R.id.btnStopBot).setOnClickListener {
            unifiedFlowActive = false
            awaitingStep = null
            ServiceLifecycleCoordinator.markCaptureDesired(this, false)
            ServiceLifecycleCoordinator.markOverlayDesired(this, false)
            ServiceLifecycleCoordinator.cancelAllScheduledRestarts(this)
            stopService(Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            })
            stopService(Intent(this, ComposeOverlayService::class.java).apply {
                action = ComposeOverlayService.ACTION_HIDE
            })
            HudTelemetryState.reset()
            statusText.text = "বট, Capture ও Floating HUD সম্পূর্ণ বন্ধ করা হয়েছে"
        }

        // Auto-resume sequential flow if opened from a recovery / revoked-projection notification
        if (intent?.getBooleanExtra(ScreenCaptureService.EXTRA_RETRY_CAPTURE, false) == true) {
            startUnifiedPermissionFlow()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(ScreenCaptureService.EXTRA_RETRY_CAPTURE, false)) {
            startUnifiedPermissionFlow()
        }
    }

    override fun onResume() {
        super.onResume()
        ServiceLifecycleCoordinator.checkAndRecoverServices(this)
        if (!unifiedFlowActive) {
            refreshStatusSummary()
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(projectionErrorReceiver)
        } catch (_: IllegalArgumentException) {
            // Safe ignore if already unregistered
        }
        super.onDestroy()
    }
}
