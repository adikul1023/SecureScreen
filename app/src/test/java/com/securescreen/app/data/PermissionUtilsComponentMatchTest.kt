package com.securescreen.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionUtilsComponentMatchTest {

    private val targetPkg = "com.securescreen.app"
    private val targetCls = "com.securescreen.app.service.SecureAccessibilityService"

    @Test
    fun `matches full component format written by Android Settings`() {
        val setting = "com.other.app/.Svc:$targetPkg/$targetCls:com.another/com.another.Svc"
        assertTrue(PermissionUtils.isComponentEnabledInSetting(setting, targetPkg, targetCls))
    }

    @Test
    fun `matches shorthand component format written by MacroDroid`() {
        val macroDroidSetting =
            ":com.arlosoft.macrodroid/com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean" +
                ":com.securescreen.app/.service.SecureAccessibilityService" +
                ":com.piyush.pie/.overlay.PieAccessibilityService"
        assertTrue(PermissionUtils.isComponentEnabledInSetting(macroDroidSetting, targetPkg, targetCls))
    }

    @Test
    fun `matches with leading and trailing whitespace around entries`() {
        val setting = "  $targetPkg/.service.SecureAccessibilityService  : com.other/.Svc "
        assertTrue(PermissionUtils.isComponentEnabledInSetting(setting, targetPkg, targetCls))
    }

    @Test
    fun `rejects malformed component names`() {
        val malformedEntries = listOf(
            null,
            "",
            "   ",
            ":::",
            targetPkg,
            targetCls,
            "$targetPkg/",
            "$targetPkg/.",
            "/$targetCls",
            "$targetPkg/.service.SecureAccessibilityService/extra",
            "$targetPkg/com.securescreen.app .service.SecureAccessibilityService",
            "$targetPkg/..service.SecureAccessibilityService"
        )

        for (entry in malformedEntries) {
            assertFalse(
                "Malformed entry '$entry' must not match",
                PermissionUtils.isComponentEnabledInSetting(entry, targetPkg, targetCls)
            )
        }
    }

    @Test
    fun `rejects unrelated service names and lookalikes`() {
        val unrelated = listOf(
            "com.securescreen.app.fake/.service.SecureAccessibilityService",
            "com.other.app/$targetCls",
            "$targetPkg/.service.OtherAccessibilityService",
            "$targetPkg/.service.SecureAccessibilityService2",
            "$targetPkg/com.securescreen.app.service.secureaccessibilityservice"
        )

        for (entry in unrelated) {
            assertFalse(
                "Unrelated entry '$entry' must not match",
                PermissionUtils.isComponentEnabledInSetting(entry, targetPkg, targetCls)
            )
        }
    }

    @Test
    fun `overlay permission is only required when watermark is enabled`() {
        assertFalse(PermissionUtils.isOverlayPermissionRequired(watermarkEnabled = false))
        assertTrue(PermissionUtils.isOverlayPermissionRequired(watermarkEnabled = true))
    }
}
