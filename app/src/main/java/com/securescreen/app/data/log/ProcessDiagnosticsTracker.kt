package com.securescreen.app.data.log

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class PersistedHeartbeatState(
    val lastHeartbeatWallTimeMs: Long,
    val protectionWasEnabled: Boolean,
    val lastRuntimeState: String,
    val lastAlertedHeartbeatMs: Long
)

data class ExitReasonClassification(
    val code: Int,
    val label: String,
    val severity: SecurityEventSeverity,
    val likelyDeactivationCause: Boolean
)

object ProcessDiagnosticsTracker {

    private const val PREFS_NAME = "process_diagnostics_prefs"
    private const val KEY_LAST_HEARTBEAT_WALL_MS = "last_heartbeat_wall_ms"
    private const val KEY_PROTECTION_WAS_ENABLED = "protection_was_enabled"
    private const val KEY_LAST_RUNTIME_STATE = "last_runtime_state"
    private const val KEY_LAST_ALERTED_HEARTBEAT_MS = "last_alerted_heartbeat_ms"
    private const val KEY_LAST_RECORDED_EXIT_TS_MS = "last_recorded_exit_ts_ms"
    private const val KEY_RECENT_EXITS_SUMMARY = "recent_exits_summary"
    private const val KEY_CLEAN_SHUTDOWN = "clean_shutdown"

    private const val REASON_FREEZER_CODE = 14 // ApplicationExitInfo.REASON_FREEZER (API 33+)
    private const val REASON_PACKAGE_STATE_CHANGE_CODE = 15
    private const val REASON_PACKAGE_UPDATED_CODE = 16
    private const val HEARTBEAT_PERSIST_MIN_INTERVAL_MS = 15_000L

    @Volatile
    private var lastPersistedWriteWallMs = 0L

    fun recordHeartbeat(
        context: Context,
        protectionEnabled: Boolean,
        runtimeStateName: String,
        wallTimeMs: Long = System.currentTimeMillis(),
        forceImmediate: Boolean = false
    ) {
        if (!forceImmediate && (wallTimeMs - lastPersistedWriteWallMs) < HEARTBEAT_PERSIST_MIN_INTERVAL_MS) {
            return
        }
        lastPersistedWriteWallMs = wallTimeMs
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
            .putLong(KEY_LAST_HEARTBEAT_WALL_MS, wallTimeMs)
            .putBoolean(KEY_PROTECTION_WAS_ENABLED, protectionEnabled)
            .putString(KEY_LAST_RUNTIME_STATE, runtimeStateName)
            .putBoolean(KEY_CLEAN_SHUTDOWN, !protectionEnabled)
        if (forceImmediate) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    fun markCleanShutdown(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_CLEAN_SHUTDOWN, true)
            .putBoolean(KEY_PROTECTION_WAS_ENABLED, false)
            .commit()
    }

    fun isLastShutdownUnclean(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_PROTECTION_WAS_ENABLED, false) &&
            !prefs.getBoolean(KEY_CLEAN_SHUTDOWN, true)
    }

    fun readPersistedHeartbeat(context: Context): PersistedHeartbeatState? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ts = prefs.getLong(KEY_LAST_HEARTBEAT_WALL_MS, 0L)
        if (ts <= 0L) return null
        return PersistedHeartbeatState(
            lastHeartbeatWallTimeMs = ts,
            protectionWasEnabled = prefs.getBoolean(KEY_PROTECTION_WAS_ENABLED, false),
            lastRuntimeState = prefs.getString(KEY_LAST_RUNTIME_STATE, "UNKNOWN") ?: "UNKNOWN",
            lastAlertedHeartbeatMs = prefs.getLong(KEY_LAST_ALERTED_HEARTBEAT_MS, 0L)
        )
    }

    fun markHeartbeatAlerted(context: Context, heartbeatWallTimeMs: Long) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_ALERTED_HEARTBEAT_MS, heartbeatWallTimeMs).apply()
    }

    fun getRecentExitsSummary(context: Context): List<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECENT_EXITS_SUMMARY, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lines().filter { it.isNotBlank() }
    }

    fun collectAndLogHistoricalProcessExits(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()

        val appContext = context.applicationContext
        val activityManager =
            appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()

        val reasons = runCatching {
            activityManager.getHistoricalProcessExitReasons(appContext.packageName, 0, 10)
        }.getOrDefault(emptyList())

        if (reasons.isEmpty()) return emptyList()

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastRecordedTs = prefs.getLong(KEY_LAST_RECORDED_EXIT_TS_MS, 0L)
        var maxSeenTs = lastRecordedTs
        val summaries = mutableListOf<String>()

        for (info in reasons.take(5)) {
            val summary = formatExitInfoSummary(info)
            summaries.add(summary)
        }

        // Log newly observed exits in chronological order so the security timeline reads cleanly.
        reasons
            .filter { it.timestamp > lastRecordedTs }
            .sortedBy { it.timestamp }
            .forEach { info ->
                if (info.timestamp > maxSeenTs) {
                    maxSeenTs = info.timestamp
                }
                val classification = classifyExitReason(info.reason)
                val formatted = formatExitInfoSummary(info)
                SecurityLogger.log(
                    appContext,
                    SecurityEvent(
                        timestamp = info.timestamp,
                        eventType = if (classification.likelyDeactivationCause) {
                            SecurityEventType.PROTECTION_UNAVAILABLE
                        } else {
                            SecurityEventType.SERVICE_RESTARTED
                        },
                        severity = classification.severity,
                        title = "Process Exit: ${classification.label}",
                        details = formatted
                    )
                )
            }

        prefs.edit()
            .putLong(KEY_LAST_RECORDED_EXIT_TS_MS, maxSeenTs)
            .putString(KEY_RECENT_EXITS_SUMMARY, summaries.joinToString("\n"))
            .apply()

        return summaries
    }

    private fun formatExitInfoSummary(info: ApplicationExitInfo): String {
        val classification = classifyExitReason(info.reason)
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
        val ts = timeFmt.format(Date(info.timestamp))
        val importance = importanceToLabel(info.importance)
        val desc = info.description?.takeIf { it.isNotBlank() } ?: "no description"
        return "$ts | ${classification.label} (code=${info.reason}, status=${info.status}, importance=$importance, rss=${info.rss}KB): $desc"
    }

    internal fun classifyExitReason(reasonCode: Int): ExitReasonClassification {
        return when (reasonCode) {
            ApplicationExitInfo.REASON_EXIT_SELF -> ExitReasonClassification(
                code = reasonCode,
                label = "EXIT_SELF",
                severity = SecurityEventSeverity.INFO,
                likelyDeactivationCause = false
            )
            ApplicationExitInfo.REASON_SIGNALED -> ExitReasonClassification(
                code = reasonCode,
                label = "SIGNALED",
                severity = SecurityEventSeverity.WARNING,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_LOW_MEMORY -> ExitReasonClassification(
                code = reasonCode,
                label = "LOW_MEMORY",
                severity = SecurityEventSeverity.ERROR,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_CRASH -> ExitReasonClassification(
                code = reasonCode,
                label = "CRASH",
                severity = SecurityEventSeverity.ERROR,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_CRASH_NATIVE -> ExitReasonClassification(
                code = reasonCode,
                label = "CRASH_NATIVE",
                severity = SecurityEventSeverity.ERROR,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_ANR -> ExitReasonClassification(
                code = reasonCode,
                label = "ANR",
                severity = SecurityEventSeverity.ERROR,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> ExitReasonClassification(
                code = reasonCode,
                label = "INITIALIZATION_FAILURE",
                severity = SecurityEventSeverity.ERROR,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> ExitReasonClassification(
                code = reasonCode,
                label = "PERMISSION_CHANGE",
                severity = SecurityEventSeverity.WARNING,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> ExitReasonClassification(
                code = reasonCode,
                label = "EXCESSIVE_RESOURCE_USAGE",
                severity = SecurityEventSeverity.ERROR,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_USER_REQUESTED -> ExitReasonClassification(
                code = reasonCode,
                label = "USER_REQUESTED",
                severity = SecurityEventSeverity.WARNING,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_USER_STOPPED -> ExitReasonClassification(
                code = reasonCode,
                label = "USER_STOPPED",
                severity = SecurityEventSeverity.WARNING,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> ExitReasonClassification(
                code = reasonCode,
                label = "DEPENDENCY_DIED",
                severity = SecurityEventSeverity.WARNING,
                likelyDeactivationCause = true
            )
            ApplicationExitInfo.REASON_OTHER -> ExitReasonClassification(
                code = reasonCode,
                label = "OTHER_SYSTEM_KILL",
                severity = SecurityEventSeverity.ERROR,
                likelyDeactivationCause = true
            )
            REASON_FREEZER_CODE -> ExitReasonClassification(
                code = reasonCode,
                label = "APP_FREEZER",
                severity = SecurityEventSeverity.ERROR,
                likelyDeactivationCause = true
            )
            REASON_PACKAGE_STATE_CHANGE_CODE -> ExitReasonClassification(
                code = reasonCode,
                label = "PACKAGE_STATE_CHANGE",
                severity = SecurityEventSeverity.WARNING,
                likelyDeactivationCause = true
            )
            REASON_PACKAGE_UPDATED_CODE -> ExitReasonClassification(
                code = reasonCode,
                label = "PACKAGE_UPDATED",
                severity = SecurityEventSeverity.INFO,
                likelyDeactivationCause = false
            )
            else -> ExitReasonClassification(
                code = reasonCode,
                label = "UNKNOWN_$reasonCode",
                severity = SecurityEventSeverity.WARNING,
                likelyDeactivationCause = true
            )
        }
    }

    private fun importanceToLabel(importance: Int): String {
        return when (importance) {
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "FOREGROUND"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "FOREGROUND_SERVICE"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "VISIBLE"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "SERVICE"
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "CACHED"
            else -> importance.toString()
        }
    }
}
