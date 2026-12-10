package com.securescreen.app.data

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import com.securescreen.app.service.AccessibilityStatus
import com.securescreen.app.service.ProtectionHealthSnapshot
import com.securescreen.app.service.ProtectionHealthStateMachine
import com.securescreen.app.service.SecureAccessibilityService

object PermissionUtils {

    private val hasRealAndroidComponentName: Boolean by lazy {
        runCatching {
            ComponentName("com.example", "com.example.Svc").packageName == "com.example"
        }.getOrDefault(false)
    }

    fun hasUsageStatsPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun canDrawOverlays(context: Context): Boolean {
        return Settings.canDrawOverlays(context)
    }

    fun isOverlayPermissionRequired(watermarkEnabled: Boolean): Boolean = watermarkEnabled

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true

        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun hasWriteSecureSettingsPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isAccessibilityServiceEnabled(context: Context, serviceClass: Class<*>): Boolean {
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
        return isComponentEnabledInSetting(
            enabledServicesSetting = enabledServices,
            targetPackage = context.packageName,
            targetClass = serviceClass.name
        )
    }

    internal fun isComponentEnabledInSetting(
        enabledServicesSetting: String?,
        targetPackage: String,
        targetClass: String
    ): Boolean {
        if (enabledServicesSetting.isNullOrBlank()) return false
        return enabledServicesSetting
            .split(':')
            .any { entry -> matchesComponentEntry(entry, targetPackage, targetClass) }
    }

    internal fun matchesComponentEntry(
        rawEntry: String?,
        targetPackage: String,
        targetClass: String
    ): Boolean {
        val trimmed = rawEntry?.trim().orEmpty()
        if (trimmed.isEmpty()) return false

        val parsed = parseComponentPair(trimmed) ?: return false
        return parsed.first == targetPackage && parsed.second == targetClass
    }

    /**
     * Parses a flattened Android component string using AOSP [ComponentName.unflattenFromString]
     * semantics (supporting both `pkg/pkg.Class` and shorthand `pkg/.Class`), while rejecting
     * malformed entries and remaining testable in pure JVM unit tests.
     */
    internal fun parseComponentPair(rawEntry: String): Pair<String, String>? {
        val trimmed = rawEntry.trim()
        if (trimmed.isEmpty()) return null

        if (hasRealAndroidComponentName) {
            val component = runCatching { ComponentName.unflattenFromString(trimmed) }.getOrNull()
                ?: return null
            if (component.packageName.isBlank() || component.className.isBlank()) return null
            if (component.className.any { it.isWhitespace() } || component.packageName.any { it.isWhitespace() }) {
                return null
            }
            return component.packageName to component.className
        }

        // Pure-JVM mirror of android.content.ComponentName.unflattenFromString
        val sep = trimmed.indexOf('/')
        if (sep <= 0 || sep + 1 >= trimmed.length) return null

        val pkg = trimmed.substring(0, sep)
        var cls = trimmed.substring(sep + 1)
        if (pkg.isBlank() || cls.isBlank()) return null
        if (pkg.any { it.isWhitespace() } || cls.any { it.isWhitespace() } || cls.contains('/')) {
            return null
        }
        if (cls.startsWith(".")) {
            if (cls.length == 1) return null
            cls = pkg + cls
        }
        return pkg to cls
    }

    fun isAccessibilityServiceRunningInSystem(context: Context, serviceClass: Class<*>): Boolean {
        val accessibilityManager =
            context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return false
        val targetPackage = context.packageName
        val targetClass = serviceClass.name
        val runningServices = runCatching {
            accessibilityManager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            )
        }.getOrDefault(emptyList())

        return runningServices.any { serviceInfo ->
            val info = serviceInfo.resolveInfo?.serviceInfo
            if (info != null) {
                info.packageName == targetPackage && info.name == targetClass
            } else {
                matchesComponentEntry(serviceInfo.id, targetPackage, targetClass)
            }
        }
    }

    fun getAccessibilityStatus(context: Context): AccessibilityStatus {
        val enabledInSettings = isAccessibilityServiceEnabled(
            context,
            SecureAccessibilityService::class.java
        )
        val connected = SecureAccessibilityService.isServiceConnected()
        return ProtectionHealthStateMachine.evaluateAccessibilityStatus(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = enabledInSettings,
                accessibilityConnected = connected,
                accessibilityInitializedHealthy = SecureAccessibilityService.isServiceHealthy(),
                recoveryErrorReason = SecureAccessibilityService.lastInitError
            )
        )
    }
}
