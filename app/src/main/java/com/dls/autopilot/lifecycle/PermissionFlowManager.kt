package com.dls.autopilot.lifecycle

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import androidx.core.content.ContextCompat
import com.dls.autopilot.service.DlsAccessibilityService
import com.dls.autopilot.service.ScreenCaptureService

/**
 * Strict sequential setup order:
 * 1) Overlay Permission (SYSTEM_ALERT_WINDOW)
 * 2) Accessibility Service (DlsAccessibilityService)
 * 3) Notifications (Android 13+ foreground service alerts)
 * 4) MediaProjection (60 FPS screen capture consent)
 */
enum class PermissionStep {
    OVERLAY,
    ACCESSIBILITY,
    NOTIFICATIONS,
    MEDIA_PROJECTION,
    COMPLETE
}

data class PermissionStatusSnapshot(
    val overlayGranted: Boolean,
    val accessibilityGranted: Boolean,
    val notificationsGranted: Boolean,
    val mediaProjectionActive: Boolean,
    val nextStep: PermissionStep
)

object PermissionFlowManager {

    fun isOverlayGranted(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    fun isAccessibilityGranted(context: Context): Boolean {
        if (DlsAccessibilityService.isRunning) return true
        return try {
            val enabled = Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            )
            if (enabled != 1) return false
            val expected = ComponentName(context, DlsAccessibilityService::class.java).flattenToString()
            val services = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(services)
            while (splitter.hasNext()) {
                if (splitter.next().equals(expected, ignoreCase = true)) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    fun isNotificationsGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun snapshot(context: Context): PermissionStatusSnapshot {
        val overlay = isOverlayGranted(context)
        val accessibility = isAccessibilityGranted(context)
        val notifications = isNotificationsGranted(context)
        val capture = ScreenCaptureService.isCapturing

        val next = when {
            !overlay -> PermissionStep.OVERLAY
            !accessibility -> PermissionStep.ACCESSIBILITY
            !notifications -> PermissionStep.NOTIFICATIONS
            !capture -> PermissionStep.MEDIA_PROJECTION
            else -> PermissionStep.COMPLETE
        }
        return PermissionStatusSnapshot(
            overlayGranted = overlay,
            accessibilityGranted = accessibility,
            notificationsGranted = notifications,
            mediaProjectionActive = capture,
            nextStep = next
        )
    }

    fun isStepSatisfied(context: Context, step: PermissionStep): Boolean {
        return when (step) {
            PermissionStep.OVERLAY -> isOverlayGranted(context)
            PermissionStep.ACCESSIBILITY -> isAccessibilityGranted(context)
            PermissionStep.NOTIFICATIONS -> isNotificationsGranted(context)
            PermissionStep.MEDIA_PROJECTION -> ScreenCaptureService.isCapturing
            PermissionStep.COMPLETE -> true
        }
    }

    fun stepLabel(step: PermissionStep): String {
        return when (step) {
            PermissionStep.OVERLAY -> "ধাপ ১/৩: Display Over Other Apps (Overlay) অনুমতি দিন"
            PermissionStep.ACCESSIBILITY -> "ধাপ ২/৩: Accessibility Service চালু করুন"
            PermissionStep.NOTIFICATIONS -> "ধাপ ২.৫/৩: নোটিফিকেশন অনুমতি দিন"
            PermissionStep.MEDIA_PROJECTION -> "ধাপ ৩/৩: MediaProjection (60 FPS Capture) অনুমতি দিন"
            PermissionStep.COMPLETE -> "সব অনুমতি সক্রিয় — ৬০ FPS বট ও HUD প্রস্তুত"
        }
    }
}
