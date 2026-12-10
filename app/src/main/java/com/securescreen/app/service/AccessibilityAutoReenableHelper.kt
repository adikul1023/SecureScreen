package com.securescreen.app.service

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.data.log.SecurityEvent
import com.securescreen.app.data.log.SecurityEventSeverity
import com.securescreen.app.data.log.SecurityEventType
import com.securescreen.app.data.log.SecurityLogger

enum class AutoReenableResult {
    FEATURE_DISABLED,
    NOT_EXPECTED,
    SUPPRESSED,
    MISSING_PERMISSION,
    ALREADY_ENABLED,
    COOLDOWN_ACTIVE,
    REENABLED,
    WRITE_FAILED
}

object AccessibilityAutoReenableHelper {

    private const val TAG = "A11yAutoReenable"
    private const val MIN_RETRY_INTERVAL_MS = 10_000L

    @Volatile
    private var lastAttemptElapsedMs = 0L

    fun tryAutoReenable(
        context: Context,
        expectedByProtection: Boolean,
        userEnabledFeature: Boolean,
        suppressedByAppToggle: Boolean,
        nowElapsedMs: Long = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
    ): AutoReenableResult {
        if (!userEnabledFeature) return AutoReenableResult.FEATURE_DISABLED
        if (!expectedByProtection) return AutoReenableResult.NOT_EXPECTED
        if (suppressedByAppToggle) return AutoReenableResult.SUPPRESSED
        if (!PermissionUtils.hasWriteSecureSettingsPermission(context)) {
            return AutoReenableResult.MISSING_PERMISSION
        }

        val targetPackage = context.packageName
        val targetClass = SecureAccessibilityService::class.java.name
        val currentSetting = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull()

        if (PermissionUtils.isComponentEnabledInSetting(currentSetting, targetPackage, targetClass)) {
            return AutoReenableResult.ALREADY_ENABLED
        }

        if (lastAttemptElapsedMs > 0L && (nowElapsedMs - lastAttemptElapsedMs) in 0 until MIN_RETRY_INTERVAL_MS) {
            return AutoReenableResult.COOLDOWN_ACTIVE
        }
        lastAttemptElapsedMs = nowElapsedMs

        val updatedSetting = appendComponentIfMissing(currentSetting, targetPackage, targetClass)
        val writeSucceeded = runCatching {
            val wroteList = Settings.Secure.putString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                updatedSetting
            )
            val wroteEnabled = Settings.Secure.putInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1
            )
            wroteList && wroteEnabled
        }.getOrElse { throwable ->
            Log.e(TAG, "Failed to write ENABLED_ACCESSIBILITY_SERVICES", throwable)
            false
        }

        return if (writeSucceeded) {
            Log.i(TAG, "Auto re-enabled Accessibility service via WRITE_SECURE_SETTINGS")
            SecurityLogger.log(
                context,
                SecurityEvent(
                    eventType = SecurityEventType.PERMISSION_RESTORED,
                    severity = SecurityEventSeverity.INFO,
                    title = "Accessibility Auto Re-enabled",
                    details = "Restored SecureAccessibilityService in ENABLED_ACCESSIBILITY_SERVICES using WRITE_SECURE_SETTINGS"
                )
            )
            AutoReenableResult.REENABLED
        } else {
            SecurityLogger.log(
                context,
                SecurityEvent(
                    eventType = SecurityEventType.PROTECTION_UNAVAILABLE,
                    severity = SecurityEventSeverity.WARNING,
                    title = "Auto Re-enable Failed",
                    details = "Unable to write ENABLED_ACCESSIBILITY_SERVICES despite WRITE_SECURE_SETTINGS grant"
                )
            )
            AutoReenableResult.WRITE_FAILED
        }
    }

    internal fun appendComponentIfMissing(
        existingSetting: String?,
        targetPackage: String,
        targetClass: String
    ): String {
        if (PermissionUtils.isComponentEnabledInSetting(existingSetting, targetPackage, targetClass)) {
            return existingSetting.orEmpty()
        }
        val entries = existingSetting
            .orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        entries.add("$targetPackage/$targetClass")
        return entries.joinToString(":")
    }
}
