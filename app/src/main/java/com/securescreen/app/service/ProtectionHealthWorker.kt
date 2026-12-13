package com.securescreen.app.service

import android.content.Context
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.securescreen.app.R
import com.securescreen.app.data.AppRepository
import com.securescreen.app.data.LocaleHelper
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.data.log.PersistedHeartbeatState
import com.securescreen.app.data.log.ProcessDiagnosticsTracker
import com.securescreen.app.data.log.SecurityLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class ProtectionHealthWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : Worker(appContext, workerParams) {

    override fun doWork(): Result {
        val ctx = applicationContext
        ProcessDiagnosticsTracker.collectAndLogHistoricalProcessExits(ctx)

        val repository = AppRepository(ctx)
        if (!repository.isProtectionEnabled() || repository.isUserStoppedService()) {
            cancel(ctx)
            return Result.success()
        }

        val serviceRunning = ForegroundService.isRunning()
        val a11yHealthy = SecureAccessibilityService.isServiceHealthy() &&
            PermissionUtils.isAccessibilityServiceRunningInSystem(
                ctx,
                SecureAccessibilityService::class.java
            )
        val heartbeat = ProcessDiagnosticsTracker.readPersistedHeartbeat(ctx)

        if (shouldAlertForMissedHeartbeat(
                protectionEnabled = repository.isProtectionEnabled(),
                userStoppedService = repository.isUserStoppedService(),
                serviceRunning = serviceRunning,
                accessibilityHealthy = a11yHealthy,
                heartbeat = heartbeat
            )
        ) {
            val localizedCtx = LocaleHelper.localizedContext(ctx)
            val formattedTime = formatInterruptionTime(heartbeat?.lastHeartbeatWallTimeMs)
            heartbeat?.lastHeartbeatWallTimeMs?.let {
                ProcessDiagnosticsTracker.markHeartbeatAlerted(ctx, it)
            }
            ProtectionAlertManager.showImmediateInterruptionAlert(
                context = ctx,
                title = localizedCtx.getString(R.string.alert_protection_interrupted_title),
                details = localizedCtx.getString(R.string.alert_protection_interrupted_time_details, formattedTime),
                includeAccessibilityAction = !a11yHealthy
            )

            // Best-effort restart if allowed from background (e.g. battery-exempted devices).
            runCatching {
                ForegroundService.recover(ctx, "WorkManager health check recovery")
            }.onFailure { throwable ->
                Log.w(TAG, "Unable to restart ForegroundService from WorkManager: ${throwable.message}")
            }
        } else if (!serviceRunning && a11yHealthy) {
            SecurityLogger.logServiceRestarted(
                ctx,
                "WorkManager detected ForegroundService inactive while Accessibility remained bound"
            )
            runCatching {
                ForegroundService.recover(ctx, "WorkManager service sync")
            }
        }

        return Result.success()
    }

    companion object {
        private const val TAG = "ProtectionHealthWorker"
        private const val UNIQUE_WORK_NAME = "securescreen_protection_health_work"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ProtectionHealthWorker>(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
        }

        internal fun shouldAlertForMissedHeartbeat(
            protectionEnabled: Boolean,
            userStoppedService: Boolean,
            serviceRunning: Boolean,
            accessibilityHealthy: Boolean,
            heartbeat: PersistedHeartbeatState?
        ): Boolean {
            if (!protectionEnabled || userStoppedService) return false
            if (serviceRunning && accessibilityHealthy) return false
            val hb = heartbeat ?: return true
            if (!hb.protectionWasEnabled) return false
            return hb.lastAlertedHeartbeatMs != hb.lastHeartbeatWallTimeMs
        }

        internal fun formatInterruptionTime(wallTimeMs: Long?): String {
            if (wallTimeMs == null || wallTimeMs <= 0L) return "unknown time"
            return SimpleDateFormat("HH:mm (yyyy-MM-dd)", Locale.getDefault()).format(Date(wallTimeMs))
        }
    }
}
