package com.securescreen.app.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.securescreen.app.R
import com.securescreen.app.ui.settings.SettingsActivity
import java.util.concurrent.atomic.AtomicBoolean

object UpdateNotificationManager {

    private const val CHANNEL_ID = "securescreen_updates"
    private const val NOTIFICATION_ID = 4513
    private val checkInProgress = AtomicBoolean(false)

    @Volatile
    private var lastKnownUpdate: UpdateInfo? = null

    fun check(context: Context) {
        if (!PermissionUtils.hasNotificationPermission(context) ||
            !checkInProgress.compareAndSet(false, true)
        ) {
            return
        }

        val appContext = context.applicationContext
        Thread {
            val update = runCatching { UpdateChecker.check(appContext) }.getOrNull()
            try {
                showOrClearNotification(appContext, update)
            } finally {
                checkInProgress.set(false)
            }
        }.start()
    }

    fun refreshIfShowing(context: Context) {
        val update = lastKnownUpdate ?: return
        if (!PermissionUtils.hasNotificationPermission(context)) return
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val activeNotifications = manager.activeNotifications.any { it.id == NOTIFICATION_ID }
        if (activeNotifications) {
            showOrClearNotification(appContext, update)
        }
    }

    private fun showOrClearNotification(context: Context, update: UpdateInfo?) {
        val localizedContext = LocaleHelper.localizedContext(context)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel(manager, localizedContext)

        lastKnownUpdate = update
        if (update == null) {
            manager.cancel(NOTIFICATION_ID)
            return
        }

        val updateIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, SettingsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(SettingsActivity.EXTRA_START_IN_APP_UPDATE, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val updateText = localizedContext.getString(R.string.update_notification_text, update.versionName)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_security)
            .setContentTitle(localizedContext.getString(R.string.update_notification_title))
            .setContentText(updateText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(updateText))
            .setContentIntent(updateIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun createChannel(manager: NotificationManager, localizedContext: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                localizedContext.getString(R.string.update_notification_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }
}