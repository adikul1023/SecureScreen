package com.securescreen.app.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import java.util.UUID

class AppRepository(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getInstalledLaunchableApps(): List<AppInfo> {
        val packageManager = context.packageManager

        val launchIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        data class Candidate(
            val appInfo: AppInfo,
            val isSystemApp: Boolean
        )

        val launchableActivities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                launchIntent,
                PackageManager.ResolveInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(launchIntent, 0)
        }

        return launchableActivities
            .asSequence()
            .map { it.activityInfo.applicationInfo }
            .filter { it.packageName != context.packageName }
            .mapNotNull { app ->
                runCatching {
                    val appName = packageManager.getApplicationLabel(app).toString()
                    val icon = packageManager.getApplicationIcon(app)
                    val isSystem = (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0

                    Candidate(
                        appInfo = AppInfo(
                            appName = appName,
                            packageName = app.packageName,
                            icon = icon
                        ),
                        isSystemApp = isSystem
                    )
                }.getOrNull()
            }
            .distinctBy { it.appInfo.packageName }
            .sortedWith(
                compareBy<Candidate> { it.isSystemApp }
                    .thenBy { it.appInfo.appName.lowercase() }
            )
            .map { it.appInfo }
            .toList()
    }

    fun getProtectedPackages(): Set<String> {
        return prefs.getStringSet(KEY_PROTECTED_PACKAGES, emptySet()) ?: emptySet()
    }

    fun setPackageProtected(packageName: String, isProtected: Boolean) {
        val updatedSet = getProtectedPackages().toMutableSet()
        if (isProtected) {
            updatedSet.add(packageName)
        } else {
            updatedSet.remove(packageName)
        }
        prefs.edit().putStringSet(KEY_PROTECTED_PACKAGES, updatedSet).apply()
    }

    fun isServiceEnabled(): Boolean = prefs.getBoolean(KEY_SERVICE_ENABLED, false)

    fun setServiceEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SERVICE_ENABLED, enabled).apply()
    }

    fun isProtectionEnabled(): Boolean = prefs.getBoolean(KEY_PROTECTION_ENABLED, false)

    fun setProtectionEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PROTECTION_ENABLED, enabled).apply()
    }

    fun isAutoStartOnBootEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_START_ON_BOOT, true)

    fun setAutoStartOnBootEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_ON_BOOT, enabled).apply()
    }

    fun isWatermarkEnabled(): Boolean = prefs.getBoolean(KEY_WATERMARK_ENABLED, false)

    fun setWatermarkEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WATERMARK_ENABLED, enabled).apply()
    }

    fun getWatermarkOpacityPercent(): Int = prefs.getInt(KEY_WATERMARK_OPACITY, 45)

    fun setWatermarkOpacityPercent(opacityPercent: Int) {
        val sanitized = opacityPercent.coerceIn(10, 100)
        prefs.edit().putInt(KEY_WATERMARK_OPACITY, sanitized).apply()
    }

    fun isAggressiveModeEnabled(): Boolean = prefs.getBoolean(KEY_AGGRESSIVE_MODE, false)

    fun setAggressiveModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AGGRESSIVE_MODE, enabled).apply()
    }

    fun registerModeChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterModeChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    fun isUserStoppedService(): Boolean = prefs.getBoolean(KEY_USER_STOPPED_SERVICE, false)

    fun setUserStoppedService(stopped: Boolean) {
        prefs.edit().putBoolean(KEY_USER_STOPPED_SERVICE, stopped).apply()
    }

    fun isAutoReenableAccessibilityEnabled(): Boolean =
        prefs.getBoolean(KEY_AUTO_REENABLE_ACCESSIBILITY, false)

    fun setAutoReenableAccessibilityEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_REENABLE_ACCESSIBILITY, enabled).apply()
    }

    fun getAlertDebounceSeconds(): Int =
        prefs.getInt(KEY_ALERT_DEBOUNCE_SECONDS, DEFAULT_ALERT_DEBOUNCE_SECONDS).coerceIn(0, 30)

    fun setAlertDebounceSeconds(seconds: Int) {
        prefs.edit().putInt(KEY_ALERT_DEBOUNCE_SECONDS, seconds.coerceIn(0, 30)).apply()
    }

    fun isBatteryPromptDismissed(): Boolean = prefs.getBoolean(KEY_BATTERY_PROMPT_DISMISSED, false)

    fun setBatteryPromptDismissed(dismissed: Boolean) {
        prefs.edit().putBoolean(KEY_BATTERY_PROMPT_DISMISSED, dismissed).apply()
    }

    fun getSessionId(): String {
        val existing = prefs.getString(KEY_SESSION_ID, null)
        if (existing != null) return existing

        val newId = UUID.randomUUID().toString().take(8)
        prefs.edit().putString(KEY_SESSION_ID, newId).apply()
        return newId
    }

    companion object {
        private const val PREFS_NAME = "secure_screen_prefs"
        private const val KEY_PROTECTED_PACKAGES = "protected_packages"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_PROTECTION_ENABLED = "protection_enabled"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
        private const val KEY_WATERMARK_ENABLED = "watermark_enabled"
        private const val KEY_WATERMARK_OPACITY = "watermark_opacity"
        internal const val KEY_AGGRESSIVE_MODE = "aggressive_mode"
        private const val KEY_USER_STOPPED_SERVICE = "user_stopped_service"
        private const val KEY_AUTO_REENABLE_ACCESSIBILITY = "auto_reenable_accessibility"
        private const val KEY_ALERT_DEBOUNCE_SECONDS = "alert_debounce_seconds"
        private const val KEY_BATTERY_PROMPT_DISMISSED = "battery_prompt_dismissed"
        private const val KEY_SESSION_ID = "session_id"
        const val DEFAULT_ALERT_DEBOUNCE_SECONDS = 5
    }
}
