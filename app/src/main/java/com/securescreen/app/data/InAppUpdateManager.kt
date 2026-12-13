package com.securescreen.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.securescreen.app.service.WriteSecureSettingsSetupHelper
import moe.shizuku.server.IShizukuService
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class InstallMethod {
    SHIZUKU,
    ANDROID_INSTALLER
}

sealed class DownloadUpdateResult {
    data class Success(val apkFile: File) : DownloadUpdateResult()
    data class Failed(val reason: String) : DownloadUpdateResult()
}

sealed class UpdateInstallResult {
    object InstalledViaShizuku : UpdateInstallResult()
    object LaunchedAndroidInstaller : UpdateInstallResult()
    object NeedsUnknownSourcesPermission : UpdateInstallResult()
    data class Failed(val method: InstallMethod, val reason: String) : UpdateInstallResult()
}

object InAppUpdateManager {

    private const val TAG = "InAppUpdateManager"
    private const val UPDATES_CACHE_DIR = "updates"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val USER_AGENT = "SecureScreen"

    internal fun chooseInstallMethod(
        shizukuBinderRunning: Boolean,
        shizukuPermissionGranted: Boolean
    ): InstallMethod {
        return if (shizukuBinderRunning && shizukuPermissionGranted) {
            InstallMethod.SHIZUKU
        } else {
            InstallMethod.ANDROID_INSTALLER
        }
    }

    /**
     * Uses Shizuku/Shevery only when the binder is active AND the user has already
     * granted Shizuku access; otherwise falls back to the standard Android installer.
     */
    fun selectInstallMethod(context: Context): InstallMethod {
        val binderRunning = WriteSecureSettingsSetupHelper.tryEnsureShizukuBinder(context)
        val granted = binderRunning && WriteSecureSettingsSetupHelper.hasShizukuPermission()
        return chooseInstallMethod(
            shizukuBinderRunning = binderRunning,
            shizukuPermissionGranted = granted
        )
    }

    internal fun buildApkFileName(versionName: String): String {
        val sanitized = versionName.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .replace(Regex("\\.{2,}"), "_")
        val safeVersion = sanitized.ifBlank { "latest" }
        return "SecureScreen-$safeVersion.apk"
    }

    internal fun isValidZipMagic(headerBytes: ByteArray, length: Int): Boolean {
        return length >= 4 &&
            headerBytes[0] == 0x50.toByte() &&
            headerBytes[1] == 0x4B.toByte() &&
            headerBytes[2] == 0x03.toByte() &&
            headerBytes[3] == 0x04.toByte()
    }

    internal fun isRedirectStatus(statusCode: Int): Boolean {
        return statusCode == HttpURLConnection.HTTP_MOVED_PERM ||
            statusCode == HttpURLConnection.HTTP_MOVED_TEMP ||
            statusCode == HttpURLConnection.HTTP_SEE_OTHER ||
            statusCode == 307 ||
            statusCode == 308
    }

    internal fun buildShizukuInstallArgs(apkSizeBytes: Long): Array<String> {
        return arrayOf("pm", "install", "-r", "-S", apkSizeBytes.toString())
    }

    internal fun parseShizukuInstallFailure(
        exitCode: Int?,
        stdout: String?,
        stderr: String?
    ): String {
        val detail = listOfNotNull(
            stderr?.trim()?.takeIf { it.isNotBlank() },
            stdout?.trim()?.takeIf { it.isNotBlank() }
        ).joinToString(" / ")
        return when {
            detail.isNotBlank() && exitCode != null -> "$detail (exit $exitCode)"
            detail.isNotBlank() -> detail
            exitCode != null -> "pm install failed with exit code $exitCode"
            else -> "pm install failed"
        }
    }

    fun getUpdatesCacheDir(context: Context): File {
        return File(context.cacheDir, UPDATES_CACHE_DIR).apply { mkdirs() }
    }

    fun getCachedValidApk(context: Context, versionName: String): File? {
        val candidate = File(getUpdatesCacheDir(context), buildApkFileName(versionName))
        if (!candidate.exists() || candidate.length() <= 0L) return null
        val validationError = validateDownloadedApk(context, candidate)
        return if (validationError == null) candidate else null
    }

    fun downloadApk(
        context: Context,
        update: UpdateInfo,
        onProgress: (percent: Int?) -> Unit
    ): DownloadUpdateResult {
        getCachedValidApk(context, update.versionName)?.let { cached ->
            onProgress(100)
            return DownloadUpdateResult.Success(cached)
        }

        val primaryUrl = update.apkDownloadUrl?.takeIf { it.startsWith("https://", ignoreCase = true) }
        val candidateUrls = buildList {
            if (primaryUrl != null) add(primaryUrl)
            if (primaryUrl == null || primaryUrl.startsWith("https://f-droid.org/", ignoreCase = true)) {
                fetchGitHubTagApkUrl(update.versionName)?.let { add(it) }
            }
        }.distinct()

        if (candidateUrls.isEmpty()) {
            return DownloadUpdateResult.Failed("No direct APK download URL is available for this release.")
        }

        val cacheDir = getUpdatesCacheDir(context)
        cleanupOldFiles(cacheDir)

        val targetFile = File(cacheDir, buildApkFileName(update.versionName))
        val tempFile = File(cacheDir, "${targetFile.name}.tmp")
        var lastError = "Failed to download update APK."

        for (downloadUrl in candidateUrls) {
            tempFile.delete()
            val error = downloadFileWithRedirects(downloadUrl, tempFile, onProgress)
            if (error != null) {
                lastError = error
                tempFile.delete()
                continue
            }

            val validationError = validateDownloadedApk(context, tempFile)
            if (validationError != null) {
                lastError = validationError
                tempFile.delete()
                continue
            }

            if (targetFile.exists()) targetFile.delete()
            val moved = tempFile.renameTo(targetFile)
            if (!moved) {
                runCatching {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }.onFailure { throwable ->
                    tempFile.delete()
                    return DownloadUpdateResult.Failed(throwable.message ?: "Failed saving update APK.")
                }
            }
            return DownloadUpdateResult.Success(targetFile)
        }

        return DownloadUpdateResult.Failed(lastError)
    }

    fun installApk(context: Context, apkFile: File): UpdateInstallResult {
        return when (selectInstallMethod(context)) {
            InstallMethod.SHIZUKU -> installViaShizukuBlocking(apkFile)
            InstallMethod.ANDROID_INSTALLER -> launchAndroidInstaller(context, apkFile)
        }
    }

    fun installViaShizukuBlocking(apkFile: File): UpdateInstallResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return UpdateInstallResult.Failed(InstallMethod.SHIZUKU, "Update APK file is missing.")
        }
        if (!WriteSecureSettingsSetupHelper.isShizukuBinderRunning()) {
            return UpdateInstallResult.Failed(InstallMethod.SHIZUKU, "Shizuku binder is not running.")
        }
        if (!WriteSecureSettingsSetupHelper.hasShizukuPermission()) {
            return UpdateInstallResult.Failed(InstallMethod.SHIZUKU, "Shizuku permission is not granted.")
        }

        val binder = runCatching { Shizuku.getBinder() }.getOrNull()
            ?: return UpdateInstallResult.Failed(InstallMethod.SHIZUKU, "Unable to obtain Shizuku binder.")
        val shizukuService = IShizukuService.Stub.asInterface(binder)
            ?: return UpdateInstallResult.Failed(InstallMethod.SHIZUKU, "Invalid Shizuku service interface.")

        return try {
            val remoteProcess = shizukuService.newProcess(
                buildShizukuInstallArgs(apkFile.length()),
                null,
                null
            ) ?: return UpdateInstallResult.Failed(
                InstallMethod.SHIZUKU,
                "Shizuku returned a null installer process."
            )

            try {
                ParcelFileDescriptor.AutoCloseOutputStream(remoteProcess.outputStream).use { out ->
                    apkFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                    out.flush()
                }

                val stdoutText = runCatching {
                    remoteProcess.inputStream?.let { pfd ->
                        ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText().trim() }
                    }
                }.getOrNull()

                val stderrText = runCatching {
                    remoteProcess.errorStream?.let { pfd ->
                        ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText().trim() }
                    }
                }.getOrNull()

                val exitCode = remoteProcess.waitFor()
                if (exitCode == 0) {
                    UpdateInstallResult.InstalledViaShizuku
                } else {
                    UpdateInstallResult.Failed(
                        InstallMethod.SHIZUKU,
                        parseShizukuInstallFailure(exitCode, stdoutText, stderrText)
                    )
                }
            } finally {
                runCatching { remoteProcess.destroy() }
            }
        } catch (_: DeadObjectException) {
            UpdateInstallResult.Failed(InstallMethod.SHIZUKU, "Shizuku binder died during installation.")
        } catch (t: Throwable) {
            Log.e(TAG, "Shizuku package install failed", t)
            UpdateInstallResult.Failed(InstallMethod.SHIZUKU, t.message ?: t.javaClass.simpleName)
        }
    }

    fun launchAndroidInstaller(context: Context, apkFile: File): UpdateInstallResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return UpdateInstallResult.Failed(InstallMethod.ANDROID_INSTALLER, "Update APK file is missing.")
        }

        if (!context.packageManager.canRequestPackageInstalls()) {
            return UpdateInstallResult.NeedsUnknownSourcesPermission
        }

        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        }.getOrElse { throwable ->
            return UpdateInstallResult.Failed(
                InstallMethod.ANDROID_INSTALLER,
                throwable.message ?: "Unable to expose APK to system installer."
            )
        }

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val launchedView = runCatching {
            context.startActivity(viewIntent)
            true
        }.getOrDefault(false)
        if (launchedView) {
            return UpdateInstallResult.LaunchedAndroidInstaller
        }

        @Suppress("DEPRECATION")
        val legacyInstallIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return runCatching {
            context.startActivity(legacyInstallIntent)
            UpdateInstallResult.LaunchedAndroidInstaller
        }.getOrElse { throwable ->
            UpdateInstallResult.Failed(
                InstallMethod.ANDROID_INSTALLER,
                throwable.message ?: "No Android package installer available."
            )
        }
    }

    fun buildUnknownSourcesIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )
    }

    private fun cleanupOldFiles(dir: File) {
        dir.listFiles()?.forEach { file ->
            if (file.isFile) {
                runCatching { file.delete() }
            }
        }
    }

    private fun fetchGitHubTagApkUrl(versionName: String): String? {
        val tag = if (versionName.startsWith("v")) versionName else "v$versionName"
        val apiUrl = "https://api.github.com/repos/adikul1023/SecureScreen/releases/tags/$tag"
        return runCatching {
            val connection = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                if (connection.responseCode !in 200..299) return@runCatching null
                val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                UpdateChecker.selectGitHubApkAssetUrl(json)
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

    private fun downloadFileWithRedirects(
        startUrl: String,
        destination: File,
        onProgress: (Int?) -> Unit
    ): String? {
        var currentUrl = startUrl
        var redirects = 0

        while (redirects <= MAX_REDIRECTS) {
            if (!currentUrl.startsWith("https://", ignoreCase = true)) {
                return "Refusing non-HTTPS APK download URL."
            }

            val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
            }

            try {
                val status = connection.responseCode
                if (isRedirectStatus(status)) {
                    val location = connection.getHeaderField("Location")
                        ?: return "Redirect missing Location header ($status)."
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }

                if (status !in 200..299) {
                    return "Download failed with HTTP $status."
                }

                val totalBytes = connection.contentLengthLong
                onProgress(if (totalBytes <= 0L) null else 0)

                val streamError = streamResponseToFile(connection, destination, totalBytes, onProgress)
                if (streamError != null) return streamError
                onProgress(100)
                return null
            } catch (t: Throwable) {
                return t.message ?: t.javaClass.simpleName
            } finally {
                connection.disconnect()
            }
        }

        return "Too many redirects while downloading APK."
    }

    private fun streamResponseToFile(
        connection: HttpURLConnection,
        destination: File,
        totalBytes: Long,
        onProgress: (Int?) -> Unit
    ): String? {
        var downloadedBytes = 0L
        var lastReportedPercent = -1
        var checkedMagic = false
        var streamError: String? = null

        connection.inputStream.use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    if (!checkedMagic) {
                        checkedMagic = true
                        if (!isValidZipMagic(buffer, read)) {
                            streamError = "Downloaded file is not a valid APK package."
                            break
                        }
                    }
                    output.write(buffer, 0, read)
                    downloadedBytes += read
                    if (totalBytes > 0L) {
                        val percent = ((downloadedBytes * 100L) / totalBytes)
                            .toInt()
                            .coerceIn(0, 100)
                        if (percent != lastReportedPercent) {
                            lastReportedPercent = percent
                            onProgress(percent)
                        }
                    }
                }
                output.flush()
            }
        }

        if (streamError != null) return streamError
        if (downloadedBytes <= 0L) {
            return "Downloaded APK file is empty."
        }
        return null
    }

    private fun validateDownloadedApk(context: Context, apkFile: File): String? {
        val header = ByteArray(4)
        val headerRead = runCatching {
            apkFile.inputStream().use { it.read(header) }
        }.getOrDefault(-1)
        if (!isValidZipMagic(header, headerRead)) {
            return "Downloaded file is not a valid APK package."
        }

        val pm = context.packageManager
        val archiveInfo = getPackageArchiveInfoCompat(pm, apkFile.absolutePath)
            ?: return "Unable to parse downloaded APK."

        if (archiveInfo.packageName != context.packageName) {
            return "Downloaded APK belongs to unexpected package (${archiveInfo.packageName})."
        }

        val installedInfo = getInstalledPackageInfoCompat(pm, context.packageName)
        if (installedInfo != null) {
            val installedCode = getVersionCodeCompat(installedInfo)
            val archiveCode = getVersionCodeCompat(archiveInfo)
            if (archiveCode <= installedCode) {
                return "Downloaded APK is not newer than the installed version."
            }
            if (!signaturesMatchIfAvailable(installedInfo, archiveInfo)) {
                return "Downloaded APK signing certificate does not match the installed app."
            }
        }

        return null
    }

    private fun getPackageArchiveInfoCompat(pm: PackageManager, path: String): PackageInfo? {
        val flags = signatureFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(path, flags)
        }
    }

    private fun getInstalledPackageInfoCompat(pm: PackageManager, packageName: String): PackageInfo? {
        val flags = signatureFlags()
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, flags)
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun signatureFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
    }

    private fun getVersionCodeCompat(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun signaturesMatchIfAvailable(installed: PackageInfo, archive: PackageInfo): Boolean {
        val installedDigests = extractSignatureDigests(installed)
        val archiveDigests = extractSignatureDigests(archive)
        if (installedDigests.isEmpty() || archiveDigests.isEmpty()) {
            return true
        }
        return installedDigests.any { it in archiveDigests }
    }

    private fun extractSignatureDigests(info: PackageInfo): Set<String> {
        val signers: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        if (signers.isNullOrEmpty()) return emptySet()
        val digest = MessageDigest.getInstance("SHA-256")
        return signers.map { sig ->
            digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
