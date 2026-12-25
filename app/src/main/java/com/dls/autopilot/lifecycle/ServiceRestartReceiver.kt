package com.dls.autopilot.lifecycle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dls.autopilot.overlay.ComposeOverlayService
import com.dls.autopilot.service.ScreenCaptureService

class ServiceRestartReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_RESTART_OVERLAY = "com.dls.autopilot.ACTION_RESTART_OVERLAY"
        const val ACTION_RESTART_CAPTURE = "com.dls.autopilot.ACTION_RESTART_CAPTURE"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_RESTART_OVERLAY -> {
                if (ServiceLifecycleCoordinator.isOverlayDesired(context) &&
                    !ComposeOverlayService.isRunning &&
                    PermissionFlowManager.isOverlayGranted(context)
                ) {
                    ServiceLifecycleCoordinator.tryStartOverlayService(context)
                }
            }
            ACTION_RESTART_CAPTURE -> {
                if (ServiceLifecycleCoordinator.isCaptureDesired(context) &&
                    !ScreenCaptureService.isCapturing
                ) {
                    ServiceLifecycleCoordinator.postRecoveryNotification(
                        context,
                        "ব্যাকগ্রাউন্ড ক্যাপচার থেমে গেছে — ৬০ FPS স্ক্রিন ক্যাপচার পুনরায় চালু করতে ট্যাপ করুন"
                    )
                }
            }
        }
    }
}
