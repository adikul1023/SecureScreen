package com.securescreen.app.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class WriteSecureSettingsSetupHelperTest {

    @Test
    fun `detectState returns GRANTED whenever permission is granted regardless of Shizuku state`() {
        assertEquals(
            WriteSecureSettingsState.GRANTED,
            WriteSecureSettingsSetupHelper.detectState(
                permissionGranted = true,
                shizukuInstalled = false,
                shizukuBinderRunning = false
            )
        )
        assertEquals(
            WriteSecureSettingsState.GRANTED,
            WriteSecureSettingsSetupHelper.detectState(
                permissionGranted = true,
                shizukuInstalled = true,
                shizukuBinderRunning = true
            )
        )
    }

    @Test
    fun `detectState returns NOT_GRANTED_SHIZUKU_AVAILABLE when binder is running`() {
        assertEquals(
            WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_AVAILABLE,
            WriteSecureSettingsSetupHelper.detectState(
                permissionGranted = false,
                shizukuInstalled = true,
                shizukuBinderRunning = true
            )
        )
        // Sui / binder-only mode should still report available if binder responds
        assertEquals(
            WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_AVAILABLE,
            WriteSecureSettingsSetupHelper.detectState(
                permissionGranted = false,
                shizukuInstalled = false,
                shizukuBinderRunning = true
            )
        )
    }

    @Test
    fun `detectState returns NOT_GRANTED_SHIZUKU_INSTALLED_NOT_RUNNING when installed and stopped`() {
        assertEquals(
            WriteSecureSettingsState.NOT_GRANTED_SHIZUKU_INSTALLED_NOT_RUNNING,
            WriteSecureSettingsSetupHelper.detectState(
                permissionGranted = false,
                shizukuInstalled = true,
                shizukuBinderRunning = false
            )
        )
    }

    @Test
    fun `detectState returns NOT_GRANTED_NO_SHIZUKU when neither permission nor Shizuku exists`() {
        assertEquals(
            WriteSecureSettingsState.NOT_GRANTED_NO_SHIZUKU,
            WriteSecureSettingsSetupHelper.detectState(
                permissionGranted = false,
                shizukuInstalled = false,
                shizukuBinderRunning = false
            )
        )
    }

    @Test
    fun `buildAdbGrantCommand uses dynamic applicationId without hardcoding`() {
        assertEquals(
            "adb shell pm grant com.securescreen.app android.permission.WRITE_SECURE_SETTINGS",
            WriteSecureSettingsSetupHelper.buildAdbGrantCommand("com.securescreen.app")
        )
        assertEquals(
            "adb shell pm grant com.example.custom.debug android.permission.WRITE_SECURE_SETTINGS",
            WriteSecureSettingsSetupHelper.buildAdbGrantCommand("  com.example.custom.debug ")
        )
    }

    @Test
    fun `buildShizukuGrantArgs formats pm grant arguments accurately`() {
        assertArrayEquals(
            arrayOf("pm", "grant", "com.securescreen.app", "android.permission.WRITE_SECURE_SETTINGS"),
            WriteSecureSettingsSetupHelper.buildShizukuGrantArgs("com.securescreen.app")
        )
    }

    @Test
    fun `findFirstLaunchIntent falls back to Shevery when stub Shizuku package has no launcher activity`() {
        val candidates = WriteSecureSettingsSetupHelper.SHIZUKU_MANAGER_PACKAGES
        val resolved = WriteSecureSettingsSetupHelper.findFirstLaunchIntent(candidates) { pkg ->
            if (pkg == WriteSecureSettingsSetupHelper.SHEVERY_PACKAGE_NAME) "launch:$pkg" else null
        }
        assertEquals("launch:com.hamondev.shevery", resolved)
    }
}
