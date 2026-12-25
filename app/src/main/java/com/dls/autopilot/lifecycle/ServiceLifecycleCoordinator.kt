package com.dls.autopilot.lifecycle

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.dls.autopilot.MainActivity
import com.dls.autopilot.overlay.ComposeOverlayService
import com.dls.autopilot.service.ScreenCaptureService

enum class ManagedService(val requestCode: Int, val action: String) {
    OVERLAY(7101, ServiceRestartReceiver.ACTION_RESTART_OVERLAY),
    CAPTURE_RECOVERY(7102, ServiceRestartReceiver.ACTION_RESTART_CAPTURE)
}

/**
 * Coordinates service persistence across OS memory trims, task removals, and process restarts.
 * - Overlay service restarts silently when allowed by Android background execution rules.
 * - MediaProjection uses START_REDELIVER_INTENT for service-only restarts; after a full process
 *   death (where Android invalidates the OS projection token), it posts a one-tap recovery notice.
 */
class ServiceLifecycleCoordinator(private val appContext: Context) : DefaultLifecycleObserver {

    companion object {
        private const val PREFS_NAME = "dls_service_lifecycle"
        private const val KEY_OVERLAY_DESIRED = "overlay_desired"
        private const val KEY_CAPTURE_DESIRED = "capture_desired"
        private const val KEY_RESTART_WINDOW_START = "restart_window_start_ms"
        private const val KEY_RESTART_COUNT = "restart_count"
        private const val KEY_LAST_EVENT = "last_lifecycle_event"

        private const val RESTART_WINDOW_MS = 120_000L
        private const val MAX_RESTARTS_PER_WINDOW = 4
        private const val RECOVERY_CHANNEL_ID = "dls_autopilot_recovery"
        private const val RECOVERY_NOTIFICATION_ID = 4099

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun markOverlayDesired(context: Context, desired: Boolean) {
            prefs(context).edit().putBoolean(KEY_OVERLAY_DESIRED, desired).apply()
        }

        fun markCaptureDesired(context: Context, desired: Boolean) {
            prefs(context).edit().putBoolean(KEY_CAPTURE_DESIRED, desired).apply()
        }

        fun isOverlayDesired(context: Context): Boolean =
            prefs(context).getBoolean(KEY_OVERLAY_DESIRED, false)

        fun isCaptureDesired(context: Context): Boolean =
            prefs(context).getBoolean(KEY_CAPTURE_DESIRED, false)

        fun recordServiceHeartbeat(context: Context, event: String) {
            prefs(context).edit().putString(KEY_LAST_EVENT, event).apply()
        }

        fun lastLifecycleEvent(context: Context): String =
            prefs(context).getString(KEY_LAST_EVENT, "IDLE") ?: "IDLE"

        fun scheduleServiceRestart(context: Context, service: ManagedService, delayMs: Long = 1500L) {
            val appCtx = context.applicationContext
            if (!consumeRestartQuota(appCtx)) {
                recordServiceHeartbeat(appCtx, "RESTART_THROTTLED_${service.name}")
                return
            }

            val intent = Intent(appCtx, ServiceRestartReceiver::class.java).apply {
                action = service.action
            }
            val pending = PendingIntent.getBroadcast(
                appCtx,
                service.requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = appCtx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(800L)
            try {
                // setAndAllowWhileIdle needs no SCHEDULE_EXACT_ALARM special permission
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
                } else {
                    alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
                }
                recordServiceHeartbeat(appCtx, "SCHEDULED_${service.name}")
            } catch (_: Exception) {
                recordServiceHeartbeat(appCtx, "ALARM_FAILED_${service.name}")
            }
        }

        fun cancelScheduledRestart(context: Context, service: ManagedService) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, ServiceRestartReceiver::class.java).apply {
                action = service.action
            }
            val pending = PendingIntent.getBroadcast(
                appCtx,
                service.requestCode,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            ) ?: return
            val alarmManager = appCtx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.cancel(pending)
        }

        fun cancelAllScheduledRestarts(context: Context) {
            cancelScheduledRestart(context, ManagedService.OVERLAY)
            cancelScheduledRestart(context, ManagedService.CAPTURE_RECOVERY)
        }

        fun checkAndRecoverServices(context: Context): Boolean {
            val appCtx = context.applicationContext
            var recoveredAny = false

            if (isOverlayDesired(appCtx) &&
                !ComposeOverlayService.isRunning &&
                PermissionFlowManager.isOverlayGranted(appCtx)
            ) {
                if (tryStartOverlayService(appCtx)) {
                    recoveredAny = true
                }
            }

            if (isCaptureDesired(appCtx) && !ScreenCaptureService.isCapturing) {
                postRecoveryNotification(
                    appCtx,
                    "OS মেমোরি অপ্টিমাইজেশনের কারণে 60 FPS ক্যাপচার বন্ধ হয়েছে — ট্যাপ করে পুনরায় চালু করুন"
                )
            }
            return recoveredAny
        }

        fun tryStartOverlayService(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                return false
            }
            return try {
                context.startService(
                    Intent(context, ComposeOverlayService::class.java).apply {
                        action = ComposeOverlayService.ACTION_SHOW
                    }
                )
                recordServiceHeartbeat(context, "OVERLAY_RECOVERED")
                true
            } catch (_: IllegalStateException) {
                // Blocked by background execution restrictions — notify user for one-tap recovery
                postRecoveryNotification(context, "Floating HUD পুনরায় চালু করতে ট্যাপ করুন")
                false
            } catch (_: SecurityException) {
                false
            }
        }

        fun postRecoveryNotification(context: Context, message: String) {
            try {
                val nm = context.getSystemService(NotificationManager::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val channel = NotificationChannel(
                        RECOVERY_CHANNEL_ID,
                        "DLS Autopilot Service Recovery",
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                    nm.createNotificationChannel(channel)
                }
                val retryIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(ScreenCaptureService.EXTRA_RETRY_CAPTURE, true)
                }
                val pending = PendingIntent.getActivity(
                    context,
                    7199,
                    retryIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notification = NotificationCompat.Builder(context, RECOVERY_CHANNEL_ID)
                    .setContentTitle("DLS Autopilot · সার্ভিস রিকভারি")
                    .setContentText(message)
                    .setSmallIcon(android.R.drawable.ic_popup_sync)
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .build()
                nm.notify(RECOVERY_NOTIFICATION_ID, notification)
            } catch (_: Exception) {
                // Safe ignore if POST_NOTIFICATIONS was revoked
            }
        }

        private fun consumeRestartQuota(context: Context): Boolean {
            val sp = prefs(context)
            val now = System.currentTimeMillis()
            val windowStart = sp.getLong(KEY_RESTART_WINDOW_START, 0L)
            var count = sp.getInt(KEY_RESTART_COUNT, 0)
            if (now - windowStart > RESTART_WINDOW_MS) {
                sp.edit()
                    .putLong(KEY_RESTART_WINDOW_START, now)
                    .putInt(KEY_RESTART_COUNT, 1)
                    .apply()
                return true
            }
            if (count >= MAX_RESTARTS_PER_WINDOW) return false
            count++
            sp.edit().putInt(KEY_RESTART_COUNT, count).apply()
            return true
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        recordServiceHeartbeat(appContext, "PROCESS_ON_START")
        checkAndRecoverServices(appContext)
    }

    override fun onStop(owner: LifecycleOwner) {
        recordServiceHeartbeat(appContext, "PROCESS_ON_STOP")
        if (isOverlayDesired(appContext) && !ComposeOverlayService.isRunning) {
            scheduleServiceRestart(appContext, ManagedService.OVERLAY, 2000L)
        }
    }
}
