package com.securescreen.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.securescreen.app.R
import com.securescreen.app.data.AppRepository
import com.securescreen.app.data.LocaleHelper
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.data.log.SecurityLogger
import com.securescreen.app.ui.logs.SecurityLogsActivity
import com.securescreen.app.ui.main.MainActivity

object ProtectionAlertManager {

    const val ALERT_CHANNEL_ID = "secure_screen_alert_channel"
    private const val ALERT_NOTIFICATION_ID = 4519

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingAlertRunnable: Runnable? = null

    internal fun shouldSuppressAlert(
        userInitiatedChange: Boolean,
        protectionEnabled: Boolean
    ): Boolean = userInitiatedChange || !protectionEnabled

    fun scheduleDebouncedInterruptionAlert(
        context: Context,
        title: String,
        details: String,
        userInitiatedChange: Boolean = false,
        includeAccessibilityAction: Boolean = true
    ) {
        val appContext = context.applicationContext
        val repository = AppRepository(appContext)
        if (shouldSuppressAlert(userInitiatedChange, repository.isProtectionEnabled())) {
            cancelPendingAlert()
            return
        }

        val debounceMs = repository.getAlertDebounceSeconds() * 1000L
        cancelPendingAlert()

        if (debounceMs <= 0L) {
            showImmediateInterruptionAlert(
                context = appContext,
                title = title,
                details = details,
                includeAccessibilityAction = includeAccessibilityAction
            )
            return
        }

        val runnable = Runnable {
            pendingAlertRunnable = null
            val latestRepo = AppRepository(appContext)
            if (latestRepo.isProtectionEnabled() &&
                !SecureAccessibilityService.isServiceHealthy()
            ) {
                showImmediateInterruptionAlert(
                    context = appContext,
                    title = title,
                    details = details,
                    includeAccessibilityAction = includeAccessibilityAction
                )
            }
        }
        pendingAlertRunnable = runnable
        mainHandler.postDelayed(runnable, debounceMs)
    }

    fun cancelPendingAlert() {
        pendingAlertRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAlertRunnable = null
    }

    fun cancelAllAlerts(context: Context) {
        cancelPendingAlert()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.cancel(ALERT_NOTIFICATION_ID)
    }

    fun showImmediateInterruptionAlert(
        context: Context,
        title: String,
        details: String,
        includeAccessibilityAction: Boolean = false
    ) {
        val appContext = context.applicationContext
        val localizedContext = LocaleHelper.localizedContext(appContext)
        if (!PermissionUtils.hasNotificationPermission(appContext)) return

        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureAlertChannel(localizedContext, manager)

        val mainPendingIntent = PendingIntent.getActivity(
            appContext,
            4601,
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val logsPendingIntent = PendingIntent.getActivity(
            appContext,
            4602,
            Intent(appContext, SecurityLogsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(appContext, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_security)
            .setContentTitle(title)
            .setContentText(details)
            .setStyle(NotificationCompat.BigTextStyle().bigText(details))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(mainPendingIntent)
            .addAction(
                R.drawable.ic_history_24,
                localizedContext.getString(R.string.alert_action_diagnostics),
                logsPendingIntent
            )

        if (includeAccessibilityAction) {
            val a11yPendingIntent = PendingIntent.getActivity(
                appContext,
                4603,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                R.drawable.ic_security,
                localizedContext.getString(R.string.notification_action_accessibility),
                a11yPendingIntent
            )
        }

        SecurityLogger.logProtectionUnavailable(appContext, "$title: $details")
        manager.notify(ALERT_NOTIFICATION_ID, builder.build())
    }

    private fun ensureAlertChannel(localizedContext: Context, manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            localizedContext.getString(R.string.alert_notification_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = localizedContext.getString(R.string.alert_notification_channel_description)
        }
        manager.createNotificationChannel(channel)
    }
}
