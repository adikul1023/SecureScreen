package com.securescreen.app.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InAppUpdateManagerTest {

    @Test
    fun `chooseInstallMethod uses Shizuku only when binder is running and permission granted`() {
        assertEquals(
            InstallMethod.SHIZUKU,
            InAppUpdateManager.chooseInstallMethod(
                shizukuBinderRunning = true,
                shizukuPermissionGranted = true
            )
        )
        assertEquals(
            InstallMethod.ANDROID_INSTALLER,
            InAppUpdateManager.chooseInstallMethod(
                shizukuBinderRunning = true,
                shizukuPermissionGranted = false
            )
        )
        assertEquals(
            InstallMethod.ANDROID_INSTALLER,
            InAppUpdateManager.chooseInstallMethod(
                shizukuBinderRunning = false,
                shizukuPermissionGranted = true
            )
        )
        assertEquals(
            InstallMethod.ANDROID_INSTALLER,
            InAppUpdateManager.chooseInstallMethod(
                shizukuBinderRunning = false,
                shizukuPermissionGranted = false
            )
        )
    }

    @Test
    fun `buildApkFileName sanitizes version strings safely`() {
        assertEquals("SecureScreen-1.3.3.apk", InAppUpdateManager.buildApkFileName("1.3.3"))
        assertEquals("SecureScreen-1.3.3__.apk", InAppUpdateManager.buildApkFileName("1.3.3/.."))
        assertEquals("SecureScreen-latest.apk", InAppUpdateManager.buildApkFileName("   "))
    }

    @Test
    fun `isValidZipMagic verifies APK header bytes`() {
        assertTrue(InAppUpdateManager.isValidZipMagic(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14), 5))
        assertFalse(InAppUpdateManager.isValidZipMagic(byteArrayOf(0x3C, 0x68, 0x74, 0x6D), 4))
        assertFalse(InAppUpdateManager.isValidZipMagic(byteArrayOf(0x50, 0x4B, 0x03), 3))
    }

    @Test
    fun `isRedirectStatus handles standard HTTP redirect status codes`() {
        assertTrue(InAppUpdateManager.isRedirectStatus(301))
        assertTrue(InAppUpdateManager.isRedirectStatus(302))
        assertTrue(InAppUpdateManager.isRedirectStatus(303))
        assertTrue(InAppUpdateManager.isRedirectStatus(307))
        assertTrue(InAppUpdateManager.isRedirectStatus(308))
        assertFalse(InAppUpdateManager.isRedirectStatus(200))
        assertFalse(InAppUpdateManager.isRedirectStatus(404))
    }

    @Test
    fun `buildShizukuInstallArgs builds streaming pm install command`() {
        assertArrayEquals(
            arrayOf("pm", "install", "-r", "-S", "2099018"),
            InAppUpdateManager.buildShizukuInstallArgs(2099018L)
        )
    }

    @Test
    fun `parseShizukuInstallFailure combines stdout stderr and exit code cleanly`() {
        assertEquals(
            "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE] (exit 1)",
            InAppUpdateManager.parseShizukuInstallFailure(
                exitCode = 1,
                stdout = "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]",
                stderr = ""
            )
        )
        assertEquals(
            "Permission denied (exit 255)",
            InAppUpdateManager.parseShizukuInstallFailure(
                exitCode = 255,
                stdout = null,
                stderr = "Permission denied"
            )
        )
        assertEquals(
            "pm install failed with exit code 4",
            InAppUpdateManager.parseShizukuInstallFailure(
                exitCode = 4,
                stdout = "",
                stderr = null
            )
        )
    }
}
