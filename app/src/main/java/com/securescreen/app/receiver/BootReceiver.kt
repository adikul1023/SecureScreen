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
import com.securescreen.app.service.WatchdogRecoveryManager

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val shouldHandle = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!shouldHandle) return

        ProcessDiagnosticsTracker.collectAndLogHistoricalProcessExits(context)

        val repository = AppRepository(context)
        if (!PermissionUtils.hasNotificationPermission(context)) return

        if (repository.isProtectionEnabled() && !repository.isUserStoppedService()) {
            val heartbeat = ProcessDiagnosticsTracker.readPersistedHeartbeat(context)
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED &&
                ProcessDiagnosticsTracker.isLastShutdownUnclean(context) &&
                heartbeat != null &&
                heartbeat.lastAlertedHeartbeatMs != heartbeat.lastHeartbeatWallTimeMs
            ) {
                val localizedContext = LocaleHelper.localizedContext(context)
                val timeStr = ProtectionHealthWorker.formatInterruptionTime(heartbeat.lastHeartbeatWallTimeMs)
                ProcessDiagnosticsTracker.markHeartbeatAlerted(context, heartbeat.lastHeartbeatWallTimeMs)
                ProtectionAlertManager.showImmediateInterruptionAlert(
                    context = context,
                    title = localizedContext.getString(R.string.alert_protection_interrupted_title),
                    details = localizedContext.getString(R.string.alert_protection_interrupted_time_details, timeStr)
                )
            }

            if (repository.isAutoStartOnBootEnabled()) {
                WatchdogRecoveryManager.resetBackoff(context)
                WatchdogRecoveryManager.recordRecoveryAttempt(
                    context,
                    if (action == Intent.ACTION_BOOT_COMPLETED) "Device boot completed" else "App package updated"
                )
                ForegroundService.start(context)
                ForegroundService.setProtectionEnabled(context, true)
                ForegroundService.scheduleWatchdog(context)
                ProtectionHealthWorker.schedule(context)
            }
        }
    }
}
