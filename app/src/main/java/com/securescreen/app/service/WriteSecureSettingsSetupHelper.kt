package com.securescreen.app.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.os.BundleCompat
import com.securescreen.app.data.PermissionUtils
import moe.shizuku.api.BinderContainer
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

enum class WriteSecureSettingsState {
    GRANTED,
    NOT_GRANTED_SHIZUKU_AVAILABLE,
    NOT_GRANTED_SHIZUKU_INSTALLED_NOT_RUNNING,
    NOT_GRANTED_NO_SHIZUKU
}

sealed class ShizukuGrantResult {
    object Success : ShizukuGrantResult()
    object PermissionDenied : ShizukuGrantResult()
    object BinderDead : ShizukuGrantResult()
    data class CommandFailed(val exitCode: Int?, val stderr: String?) : ShizukuGrantResult()
}

object WriteSecureSettingsSetupHelper {

    private const val TAG = "WriteSecureSetupHelper"
    const val SHIZUKU_PACKAGE_NAME = "moe.shizuku.privileged.api"
    const val SHEVERY_PACKAGE_NAME = "com.hamondev.shevery"
    internal val SHIZUKU_MANAGER_PACKAGES = listOf(
        SHIZUKU_PACKAGE_NAME,
        SHEVERY_PACKAGE_NAME
    )
    private val BINDER_PROVIDER_QUERIES = listOf(
        "moe.shizuku.privileged.api.connector" to "requestBinder",
        "com.hamondev.shevery.connector" to "requestBinder",
        "moe.shizuku.privileged.api.shizuku" to "getBinder",
        "com.hamondev.shevery.shizuku" to "getBinder"
    )
    private const val EXTRA_BINDER_SHIZUKU = "moe.shizuku.privileged.api.intent.extra.BINDER"
    private const val EXTRA_BINDER_SHEVERY = "com.hamondev.shevery.intent.extra.BINDER"
    const val SHIZUKU_RELEASES_URL = "https://github.com/RikkaApps/Shizuku/releases"
    const val SHIZUKU_PLAY_STORE_URL = "https://play.google.com/store/apps/details?id=$SHIZUKU_PACKAGE_NAME"
    const val WRITE_SECURE_SETTINGS_PERMISSION = Manifest.permission.WRITE_SECURE_SETTINGS

    fun detectState(
        permissionGranted: Boolean,
        shizukuInstalled: Boolean,
        shizukuBinderRunning: Boolean
    ): WriteSecureSettingsState {
        return when {
            permissionGranted -> WriteSecureSettingsState.GRANTED
            shizukuBinderRunning -> WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_AVAILABLE
            shizukuInstalled -> WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_INSTALLED_NOT_RUNNING
            else -> WriteSecureSettingsState.NOT_GRANTED_NO_SHIZUKU
        }
    }

    fun detectState(context: Context): WriteSecureSettingsState {
        val granted = PermissionUtils.hasWriteSecureSettingsPermission(context)
        if (granted) return WriteSecureSettingsState.GRANTED

        val installed = isShizukuInstalled(context)
        val binderRunning = tryEnsureShizukuBinder(context)
        return detectState(
            permissionGranted = false,
            shizukuInstalled = installed,
            shizukuBinderRunning = binderRunning
        )
    }

    /**
     * If Shizuku / Shevery was started *after* SecureScreen's persistent process began,
     * BinderSender's process-start hook won't have pushed a binder yet. Pull the live
     * binder on-demand from the manager's connector/provider endpoints.
     */
    fun tryEnsureShizukuBinder(context: Context): Boolean {
        if (isShizukuBinderRunning()) return true

        val appContext = context.applicationContext
        val extras = Bundle().apply {
            putString("packageName", appContext.packageName)
        }
        for ((authority, method) in BINDER_PROVIDER_QUERIES) {
            val pulledBinder = runCatching {
                val uri = Uri.parse("content://$authority")
                val reply = appContext.contentResolver.call(uri, method, null, extras)
                extractBinderFromBundle(reply)
            }.getOrNull()

            if (pulledBinder != null && runCatching { pulledBinder.pingBinder() }.getOrDefault(false)) {
                runCatching {
                    Shizuku.onBinderReceived(pulledBinder, appContext.packageName)
                }
                if (isShizukuBinderRunning()) {
                    Log.i(TAG, "Pulled Shizuku binder on-demand from $authority#$method")
                    return true
                }
            }
        }
        return isShizukuBinderRunning()
    }

    internal fun extractBinderFromBundle(bundle: Bundle?): IBinder? {
        if (bundle == null) return null
        bundle.classLoader = BinderContainer::class.java.classLoader
        val container = BundleCompat.getParcelable(
            bundle,
            EXTRA_BINDER_SHIZUKU,
            BinderContainer::class.java
        ) ?: BundleCompat.getParcelable(
            bundle,
            EXTRA_BINDER_SHEVERY,
            BinderContainer::class.java
        )
        return container?.binder
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return SHIZUKU_MANAGER_PACKAGES.any { pkg -> isPackageInstalled(context, pkg) }
    }

    private fun isPackageInstalled(context: Context, packageName: String): Boolean {
        return runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)
    }

    fun isShizukuBinderRunning(): Boolean {
        return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }

    fun hasShizukuPermission(): Boolean {
        return runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun buildAdbGrantCommand(packageName: String): String {
        val sanitizedPkg = packageName.trim()
        return "adb shell pm grant $sanitizedPkg $WRITE_SECURE_SETTINGS_PERMISSION"
    }

    internal fun buildShizukuGrantArgs(packageName: String): Array<String> {
        return arrayOf("pm", "grant", packageName.trim(), WRITE_SECURE_SETTINGS_PERMISSION)
    }

    fun grantViaShizukuBlocking(packageName: String): ShizukuGrantResult {
        if (!isShizukuBinderRunning()) {
            return ShizukuGrantResult.BinderDead
        }
        val binder = runCatching { Shizuku.getBinder() }.getOrNull()
            ?: return ShizukuGrantResult.BinderDead
        val shizukuService = IShizukuService.Stub.asInterface(binder)
            ?: return ShizukuGrantResult.BinderDead

        return try {
            val remoteProcess = shizukuService.newProcess(
                buildShizukuGrantArgs(packageName),
                null,
                null
            ) ?: return ShizukuGrantResult.CommandFailed(null, "Null remote process returned")

            try {
                val stderrText = runCatching {
                    remoteProcess.errorStream?.let { pfd ->
                        ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText().trim() }
                    }
                }.getOrNull()
                runCatching {
                    remoteProcess.inputStream?.close()
                }
                runCatching {
                    remoteProcess.outputStream?.close()
                }

                val exitCode = remoteProcess.waitFor()
                if (exitCode == 0) {
                    ShizukuGrantResult.Success
                } else {
                    ShizukuGrantResult.CommandFailed(
                        exitCode = exitCode,
                        stderr = stderrText?.takeIf { it.isNotBlank() }
                    )
                }
            } finally {
                runCatching { remoteProcess.destroy() }
            }
        } catch (_: DeadObjectException) {
            ShizukuGrantResult.BinderDead
        } catch (t: Throwable) {
            Log.e(TAG, "Failed executing pm grant through Shizuku", t)
            ShizukuGrantResult.CommandFailed(null, t.message ?: t.javaClass.simpleName)
        }
    }

    fun getShizukuLaunchIntent(context: Context): Intent? {
        val pm = context.packageManager
        val discoveredPackages = discoverShizukuBinderPackages(context)
        val candidates = (SHIZUKU_MANAGER_PACKAGES + discoveredPackages).distinct()
        return findFirstLaunchIntent(candidates) { pkg ->
            runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()
        }
    }

    internal fun <T> findFirstLaunchIntent(
        candidates: List<String>,
        resolver: (String) -> T?
    ): T? {
        for (pkg in candidates) {
            val intent = resolver(pkg)
            if (intent != null) return intent
        }
        return null
    }

    private fun discoverShizukuBinderPackages(context: Context): List<String> {
        val pm = context.packageManager
        val actionIntent = Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
        val receivers = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryBroadcastReceivers(
                    actionIntent,
                    PackageManager.ResolveInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryBroadcastReceivers(actionIntent, 0)
            }
        }.getOrDefault(emptyList())
        val activities = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    actionIntent,
                    PackageManager.ResolveInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(actionIntent, 0)
            }
        }.getOrDefault(emptyList())
        return (receivers.mapNotNull { it.activityInfo?.packageName } +
            activities.mapNotNull { it.activityInfo?.packageName }).distinct()
    }

    fun buildShizukuDownloadIntents(usePlayStore: Boolean): List<Intent> {
        return if (usePlayStore) {
            listOf(
                Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$SHIZUKU_PACKAGE_NAME")),
                Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_PLAY_STORE_URL))
            )
        } else {
            listOf(Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_RELEASES_URL)))
        }
    }

    fun openUrlWithFallback(context: Context, intents: List<Intent>): Boolean {
        for (intent in intents) {
            val opened = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (opened) return true
        }
        return false
    }
}
