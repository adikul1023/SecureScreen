package com.securescreen.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.securescreen.app.R
import com.securescreen.app.data.AppRepository
import com.securescreen.app.data.LocaleHelper
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.data.log.ProcessDiagnosticsTracker
import com.securescreen.app.service.ForegroundService
import com.securescreen.app.service.ProtectionAlertManager
import com.securescreen.app.service.ProtectionHealthWorker
import com.securescreen.app.service.SecureAccessibilityService
import com.securescreen.app.service.WatchdogRecoveryManager

class WatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val repository = AppRepository(context)
        if (repository.isUserStoppedService()) {
            ForegroundService.cancelWatchdog(context)
            ProtectionHealthWorker.cancel(context)
            return
        }

        if (!repository.isProtectionEnabled()) {
            ForegroundService.cancelWatchdog(context)
            ProtectionHealthWorker.cancel(context)
            if (!ForegroundService.isRunning() && PermissionUtils.hasNotificationPermission(context)) {
                ForegroundService.repostNotification(context)
            }
            return
        }

        val serviceRunning = ForegroundService.isRunning()
        val a11yRunningInSystem = PermissionUtils.isAccessibilityServiceRunningInSystem(
            context,
            SecureAccessibilityService::class.java
        )
        val heartbeat = ProcessDiagnosticsTracker.readPersistedHeartbeat(context)
        val heartbeatAgeMs = if (heartbeat != null) {
            (System.currentTimeMillis() - heartbeat.lastHeartbeatWallTimeMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }

        if (!serviceRunning || !a11yRunningInSystem || heartbeatAgeMs > STALE_HEARTBEAT_THRESHOLD_MS) {
            val reason = when {
                !serviceRunning -> "ForegroundService terminated unexpectedly"
                !a11yRunningInSystem -> "AccessibilityService unbound or suspended by OS"
                else -> "Persisted heartbeat stale (${heartbeatAgeMs / 1000}s)"
            }
            WatchdogRecoveryManager.recordRecoveryAttempt(context, reason)
            if (!a11yRunningInSystem && repository.isAutoReenableAccessibilityEnabled()) {
                com.securescreen.app.service.AccessibilityAutoReenableHelper.tryAutoReenable(
                    context = context,
                    expectedByProtection = true,
                    userEnabledFeature = true,
                    suppressedByAppToggle = false
                )
            }
            if (!serviceRunning && heartbeat != null && heartbeat.lastAlertedHeartbeatMs != heartbeat.lastHeartbeatWallTimeMs) {
                val localizedContext = LocaleHelper.localizedContext(context)
                val timeStr = ProtectionHealthWorker.formatInterruptionTime(heartbeat.lastHeartbeatWallTimeMs)
                ProcessDiagnosticsTracker.markHeartbeatAlerted(context, heartbeat.lastHeartbeatWallTimeMs)
                ProtectionAlertManager.showImmediateInterruptionAlert(
                    context = context,
                    title = localizedContext.getString(R.string.alert_protection_interrupted_title),
                    details = localizedContext.getString(R.string.alert_protection_interrupted_time_details, timeStr),
                    includeAccessibilityAction = !a11yRunningInSystem
                )
            }
            runCatching {
                ForegroundService.recover(context, reason)
            }
        } else {
            WatchdogRecoveryManager.checkAndRecordStableRun(context)
        }

        ForegroundService.scheduleWatchdog(context)
    }

    companion object {
        private const val STALE_HEARTBEAT_THRESHOLD_MS = 10 * 60 * 1000L
    }
}
