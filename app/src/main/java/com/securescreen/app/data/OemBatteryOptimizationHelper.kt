package com.securescreen.app.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.util.Locale

data class OemBatteryGuidance(
    val oemGroupKey: String,
    val title: String,
    val instructions: String,
    val requiresExtraOemSteps: Boolean
)

object OemBatteryOptimizationHelper {

    private data class OemComponentTarget(
        val packageName: String,
        val activityClass: String
    )

    private val OEM_GUIDANCE_TABLE: Map<String, OemBatteryGuidance> = mapOf(
        "samsung" to OemBatteryGuidance(
            oemGroupKey = "samsung",
            title = "Keep SecureScreen Active on Samsung",
            instructions = "Samsung Battery Management can freeze or disable background accessibility services.\n\n" +
                "1. Set App Battery usage to Unrestricted.\n" +
                "2. In Device Care -> Battery -> Background usage limits -> Never sleeping apps, add SecureScreen.\n" +
                "3. Disable 'Manage app if unused' in App Info -> Permissions.",
            requiresExtraOemSteps = true
        ),
        "xiaomi" to OemBatteryGuidance(
            oemGroupKey = "xiaomi",
            title = "Keep SecureScreen Active on Xiaomi / MIUI / HyperOS",
            instructions = "Xiaomi aggressively terminates background services unless exempted.\n\n" +
                "1. Enable Autostart for SecureScreen in Security -> Manage Apps -> Permissions -> Autostart.\n" +
                "2. Set Battery saver to 'No restrictions' in App Info -> Battery saver.\n" +
                "3. Lock SecureScreen in Recents so swiping does not kill it.",
            requiresExtraOemSteps = true
        ),
        "huawei" to OemBatteryGuidance(
            oemGroupKey = "huawei",
            title = "Keep SecureScreen Active on Huawei / Honor",
            instructions = "Huawei / Honor devices disable background apps managed automatically.\n\n" +
                "1. Open Settings -> Battery -> App launch -> SecureScreen.\n" +
                "2. Switch from 'Manage automatically' to 'Manage manually'.\n" +
                "3. Enable Auto-launch, Secondary launch, and Run in background.",
            requiresExtraOemSteps = true
        ),
        "oplus" to OemBatteryGuidance(
            oemGroupKey = "oplus",
            title = "Keep SecureScreen Active on Oppo / Realme / OnePlus / Vivo",
            instructions = "This device restricts background accessibility services by default.\n\n" +
                "1. Enable Auto-launch / Allow background activity in App Info -> Battery usage.\n" +
                "2. Disable battery optimization / deep optimization.\n" +
                "3. Lock SecureScreen in Recents so swiping does not close it.",
            requiresExtraOemSteps = true
        ),
        "stock" to OemBatteryGuidance(
            oemGroupKey = "stock",
            title = "Disable Battery Optimization",
            instructions = "Allow SecureScreen to ignore battery optimizations so Android keeps protection active reliably while protected apps are open.",
            requiresExtraOemSteps = false
        )
    )

    private val OEM_CANDIDATE_TARGETS: Map<String, List<OemComponentTarget>> = mapOf(
        "samsung" to listOf(
            OemComponentTarget("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            OemComponentTarget("com.samsung.android.sm", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            OemComponentTarget("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
        ),
        "xiaomi" to listOf(
            OemComponentTarget("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            OemComponentTarget("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
        ),
        "huawei" to listOf(
            OemComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            OemComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            OemComponentTarget("com.hihonor.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        ),
        "oplus" to listOf(
            OemComponentTarget("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            OemComponentTarget("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            OemComponentTarget("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            OemComponentTarget("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            OemComponentTarget("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")
        )
    )

    fun normalizeManufacturerGroup(manufacturer: String?): String {
        val normalized = manufacturer?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            normalized.contains("samsung") -> "samsung"
            normalized.contains("xiaomi") || normalized.contains("redmi") || normalized.contains("poco") -> "xiaomi"
            normalized.contains("huawei") || normalized.contains("honor") -> "huawei"
            normalized.contains("oppo") ||
                normalized.contains("realme") ||
                normalized.contains("oneplus") ||
                normalized.contains("vivo") ||
                normalized.contains("iqoo") -> "oplus"
            else -> "stock"
        }
    }

    fun getGuidance(manufacturer: String? = Build.MANUFACTURER): OemBatteryGuidance {
        val groupKey = normalizeManufacturerGroup(manufacturer)
        return OEM_GUIDANCE_TABLE[groupKey] ?: OEM_GUIDANCE_TABLE.getValue("stock")
    }

    fun buildCandidateIntents(
        context: Context,
        manufacturer: String? = Build.MANUFACTURER
    ): List<Intent> {
        val groupKey = normalizeManufacturerGroup(manufacturer)
        val intents = mutableListOf<Intent>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !PermissionUtils.isIgnoringBatteryOptimizations(context)
        ) {
            intents += Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            )
        }

        OEM_CANDIDATE_TARGETS[groupKey].orEmpty().forEach { target ->
            intents += Intent().setComponent(ComponentName(target.packageName, target.activityClass))
        }

        intents += Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        intents += Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
        intents += Intent(Settings.ACTION_SETTINGS)
        return intents
    }

    fun openSettingsBestEffort(
        context: Context,
        manufacturer: String? = Build.MANUFACTURER
    ): Boolean {
        val candidates = buildCandidateIntents(context, manufacturer)
        for (intent in candidates) {
            if (intent.resolveActivity(context.packageManager) != null) {
                val started = runCatching {
                    context.startActivity(intent)
                }.isSuccess
                if (started) return true
            }
        }
        return false
    }
}
