package com.dls.autopilot

import android.app.Application
import android.content.ComponentCallbacks2
import androidx.lifecycle.ProcessLifecycleOwner
import com.dls.autopilot.lifecycle.ManagedService
import com.dls.autopilot.lifecycle.ServiceLifecycleCoordinator
import com.dls.autopilot.overlay.ComposeOverlayService
import com.dls.autopilot.service.ScreenCaptureService

class DlsAutopilotApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Register app-level lifecycle listener to detect foreground recovery after OS kills
        ProcessLifecycleOwner.get().lifecycle.addObserver(ServiceLifecycleCoordinator(applicationContext))
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            ServiceLifecycleCoordinator.recordServiceHeartbeat(this, "APP_TRIM_$level")
            if (ServiceLifecycleCoordinator.isOverlayDesired(this) && !ComposeOverlayService.isRunning) {
                ServiceLifecycleCoordinator.scheduleServiceRestart(this, ManagedService.OVERLAY, 2000L)
            }
            if (ServiceLifecycleCoordinator.isCaptureDesired(this) && !ScreenCaptureService.isCapturing) {
                ServiceLifecycleCoordinator.scheduleServiceRestart(this, ManagedService.CAPTURE_RECOVERY, 2200L)
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        ServiceLifecycleCoordinator.recordServiceHeartbeat(this, "APP_LOW_MEMORY")
        if (ServiceLifecycleCoordinator.isOverlayDesired(this) && !ComposeOverlayService.isRunning) {
            ServiceLifecycleCoordinator.scheduleServiceRestart(this, ManagedService.OVERLAY, 1800L)
        }
        if (ServiceLifecycleCoordinator.isCaptureDesired(this) && !ScreenCaptureService.isCapturing) {
            ServiceLifecycleCoordinator.scheduleServiceRestart(this, ManagedService.CAPTURE_RECOVERY, 2000L)
        }
    }
}
