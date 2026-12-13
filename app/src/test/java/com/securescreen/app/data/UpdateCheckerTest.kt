package com.securescreen.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun `buildFdroidUpdateInfo includes direct repo apk url only when versionCode is newer`() {
        assertNull(UpdateChecker.buildFdroidUpdateInfo(12L, "1.3.2.1", 12L))
        assertNull(UpdateChecker.buildFdroidUpdateInfo(11L, "1.3.2", 12L))
        assertNull(UpdateChecker.buildFdroidUpdateInfo(13L, "", 12L))

        val info = UpdateChecker.buildFdroidUpdateInfo(13L, "1.3.3", 12L)
        assertEquals("1.3.3", info?.versionName)
        assertEquals(13L, info?.versionCode)
        assertEquals("https://f-droid.org/packages/com.securescreen.app/", info?.sourceUrl)
        assertEquals(
            "https://f-droid.org/repo/com.securescreen.app_13.apk",
            info?.apkDownloadUrl
        )
    }

    @Test
    fun `selectGitHubApkAssetUrl prefers app-release apk and rejects non-https or non-apk`() {
        val assets = listOf(
            "checksums.sha256" to "https://github.com/adikul1023/SecureScreen/releases/download/v1.3.3/checksums.sha256",
            "insecure.apk" to "http://example.com/insecure.apk",
            "SecureScreen-1.3.3.apk" to "https://github.com/adikul1023/SecureScreen/releases/download/v1.3.3/SecureScreen-1.3.3.apk",
            "app-release.apk" to "https://github.com/adikul1023/SecureScreen/releases/download/v1.3.3/app-release.apk"
        )
        assertEquals(
            "https://github.com/adikul1023/SecureScreen/releases/download/v1.3.3/app-release.apk",
            UpdateChecker.selectGitHubApkAssetUrl(assets)
        )

        val fallbackAssets = listOf(
            "SecureScreen-1.3.3.apk" to "https://github.com/adikul1023/SecureScreen/releases/download/v1.3.3/SecureScreen-1.3.3.apk"
        )
        assertEquals(
            "https://github.com/adikul1023/SecureScreen/releases/download/v1.3.3/SecureScreen-1.3.3.apk",
            UpdateChecker.selectGitHubApkAssetUrl(fallbackAssets)
        )

        assertNull(
            UpdateChecker.selectGitHubApkAssetUrl(
                listOf("source.zip" to "https://example.com/source.zip")
            )
        )
    }

    @Test
    fun `buildGitHubUpdateInfo validates newer tag and extracts apk asset url`() {
        val assets = listOf(
            "app-release.apk" to "https://github.com/adikul1023/SecureScreen/releases/download/v1.3.3/app-release.apk"
        )

        assertNull(
            UpdateChecker.buildGitHubUpdateInfo(
                tagName = "v1.3.2.1",
                htmlUrl = "https://github.com/adikul1023/SecureScreen/releases/tag/v1.3.2.1",
                assets = assets,
                currentVersionName = "1.3.2.1"
            )
        )

        val update = UpdateChecker.buildGitHubUpdateInfo(
            tagName = "v1.3.3",
            htmlUrl = "https://github.com/adikul1023/SecureScreen/releases/tag/v1.3.3",
            assets = assets,
            currentVersionName = "1.3.2.1"
        )
        assertEquals("1.3.3", update?.versionName)
        assertEquals(
            "https://github.com/adikul1023/SecureScreen/releases/download/v1.3.3/app-release.apk",
            update?.apkDownloadUrl
        )
    }
}
