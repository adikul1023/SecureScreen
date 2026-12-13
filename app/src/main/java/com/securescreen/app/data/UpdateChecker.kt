package com.securescreen.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionName: String,
    val versionCode: Long,
    val sourceUrl: String,
    val apkDownloadUrl: String? = null
)

object UpdateChecker {

    private const val FDROID_PACKAGE_URL = "https://f-droid.org/packages/com.securescreen.app/"
    private const val FDROID_API_URL = "https://f-droid.org/api/v1/packages/com.securescreen.app"
    private const val GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/adikul1023/SecureScreen/releases/latest"

    fun check(context: Context): UpdateInfo? {
        val currentVersion = currentVersion(context)
        return fetchFromFdroid(currentVersion) ?: fetchFromGitHub(currentVersion)
    }

    private fun fetchFromFdroid(currentVersion: AppVersion): UpdateInfo? {
        val json = getJson(FDROID_API_URL) ?: return null
        return parseFdroidResponse(json, currentVersion.versionCode)
    }

    private fun fetchFromGitHub(currentVersion: AppVersion): UpdateInfo? {
        val json = getJson(GITHUB_LATEST_RELEASE_API) ?: return null
        return parseGitHubRelease(json, currentVersion.versionName)
    }

    internal fun parseFdroidResponse(json: JSONObject, currentVersionCode: Long): UpdateInfo? {
        return buildFdroidUpdateInfo(
            suggestedVersionCode = json.optLong("suggestedVersionCode", 0L),
            suggestedVersionName = json.optString("suggestedVersionName"),
            currentVersionCode = currentVersionCode
        )
    }

    internal fun buildFdroidUpdateInfo(
        suggestedVersionCode: Long,
        suggestedVersionName: String,
        currentVersionCode: Long
    ): UpdateInfo? {
        if (suggestedVersionCode <= currentVersionCode || suggestedVersionName.isBlank()) return null
        return UpdateInfo(
            versionName = suggestedVersionName,
            versionCode = suggestedVersionCode,
            sourceUrl = FDROID_PACKAGE_URL,
            apkDownloadUrl = buildFdroidApkUrl(suggestedVersionCode)
        )
    }

    internal fun parseGitHubRelease(json: JSONObject, currentVersionName: String): UpdateInfo? {
        val assetsArray = json.optJSONArray("assets")
        val assets = buildList {
            if (assetsArray != null) {
                for (i in 0 until assetsArray.length()) {
                    val asset = assetsArray.optJSONObject(i) ?: continue
                    add(asset.optString("name") to asset.optString("browser_download_url"))
                }
            }
        }
        return buildGitHubUpdateInfo(
            tagName = json.optString("tag_name"),
            htmlUrl = json.optString("html_url"),
            assets = assets,
            currentVersionName = currentVersionName
        )
    }

    internal fun buildGitHubUpdateInfo(
        tagName: String,
        htmlUrl: String,
        assets: List<Pair<String, String>>,
        currentVersionName: String
    ): UpdateInfo? {
        val versionName = tagName.removePrefix("v")
        if (versionName.isBlank() || !isNewerVersion(versionName, currentVersionName)) return null
        val versionCode = versionName.split('.').fold(0L) { result, part ->
            result * 1000 + (part.toLongOrNull() ?: 0L)
        }
        return UpdateInfo(
            versionName = versionName,
            versionCode = versionCode,
            sourceUrl = htmlUrl,
            apkDownloadUrl = selectGitHubApkAssetUrl(assets)
        )
    }

    internal fun buildFdroidApkUrl(versionCode: Long): String {
        return "https://f-droid.org/repo/com.securescreen.app_$versionCode.apk"
    }

    internal fun selectGitHubApkAssetUrl(json: JSONObject): String? {
        val assetsArray = json.optJSONArray("assets") ?: return null
        val assets = buildList {
            for (i in 0 until assetsArray.length()) {
                val asset = assetsArray.optJSONObject(i) ?: continue
                add(asset.optString("name") to asset.optString("browser_download_url"))
            }
        }
        return selectGitHubApkAssetUrl(assets)
    }

    internal fun selectGitHubApkAssetUrl(assets: List<Pair<String, String>>): String? {
        var firstApkUrl: String? = null
        for ((name, url) in assets) {
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (!url.startsWith("https://", ignoreCase = true)) continue
            if (name.equals("app-release.apk", ignoreCase = true)) return url
            if (firstApkUrl == null) firstApkUrl = url
        }
        return firstApkUrl
    }

    private fun getJson(url: String): JSONObject? {
        return runCatching {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "SecureScreen")
            }
            if (connection.responseCode !in 200..299) {
                connection.disconnect()
                return@runCatching null
            }
            val result = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            connection.disconnect()
            result
        }.getOrNull()
    }

    private fun currentVersion(context: Context): AppVersion {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode.toLong()
        }
        return AppVersion(packageInfo.versionName.orEmpty(), versionCode)
    }

    private fun isNewerVersion(candidate: String, current: String): Boolean {
        val candidateParts = candidate.split('.').map { it.toIntOrNull() ?: 0 }
        val currentParts = current.split('.').map { it.toIntOrNull() ?: 0 }
        val size = maxOf(candidateParts.size, currentParts.size)
        return (0 until size).firstNotNullOfOrNull { index ->
            val candidatePart = candidateParts.getOrElse(index) { 0 }
            val currentPart = currentParts.getOrElse(index) { 0 }
            (candidatePart - currentPart).takeIf { it != 0 }
        }?.let { it > 0 } == true
    }

    private data class AppVersion(val versionName: String, val versionCode: Long)
}