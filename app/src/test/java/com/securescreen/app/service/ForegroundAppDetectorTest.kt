package com.securescreen.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ForegroundAppDetectorTest {

    private lateinit var detector: ForegroundAppDetector

    @Before
    fun setUp() {
        detector = ForegroundAppDetector()
    }

    @Test
    fun testSamsungQuickstepRecentsIsDetected() {
        val isRecents = detector.isRecentsVisible(
            "com.sec.android.app.launcher",
            "com.android.quickstep.RecentsActivity"
        )
        assertTrue("Samsung Quickstep RecentsActivity should be detected as Recents", isRecents)
    }

    @Test
    fun testSamsungHomeLauncherIsNotRecents() {
        val isRecents = detector.isRecentsVisible(
            "com.sec.android.app.launcher",
            "com.sec.android.app.launcher.activities.LauncherActivity"
        )
        assertFalse("Samsung Home launcher activity must NOT be detected as Recents", isRecents)
    }

    @Test
    fun testNovaLauncherHomeIsNotRecents() {
        val isRecents = detector.isRecentsVisible(
            "com.teslacoilsw.launcher",
            "com.teslacoilsw.launcher.NovaLauncher"
        )
        assertFalse("Nova Launcher home screen must NOT be detected as Recents", isRecents)
    }

    @Test
    fun testSystemUiRecentsIsDetected() {
        val isRecents = detector.isRecentsVisible(
            "com.android.systemui",
            "com.android.systemui.recents.RecentsActivity"
        )
        assertTrue("SystemUI recents activity should be detected as Recents", isRecents)
    }

    @Test
    fun testSystemUiNotificationShadeIsNotRecents() {
        val isRecents = detector.isRecentsVisible(
            "com.android.systemui",
            "com.android.systemui.statusbar.phone.NotificationShade"
        )
        assertFalse("SystemUI notification shade must NOT be detected as Recents", isRecents)
    }

    @Test
    fun testSystemUiWithNullClassIsNotRecents() {
        val isRecents = detector.isRecentsVisible("com.android.systemui", null)
        assertFalse("SystemUI with null class must NOT be blanket-detected as Recents", isRecents)
    }

    @Test
    fun testPixelLauncherQuickstepIsDetected() {
        val isRecents = detector.isRecentsVisible(
            "com.google.android.apps.nexuslauncher",
            "com.google.android.apps.nexuslauncher.QuickstepLauncher"
        )
        assertTrue("Pixel launcher Quickstep should be detected as Recents", isRecents)
    }

    @Test
    fun testPixelLauncherHomeIsNotRecents() {
        val isRecents = detector.isRecentsVisible(
            "com.google.android.apps.nexuslauncher",
            "com.google.android.apps.nexuslauncher.NexusLauncherActivity"
        )
        assertFalse("Pixel launcher Home must NOT be detected as Recents", isRecents)
    }

    @Test
    fun testProtectedAppIsNotRecents() {
        val isRecents = detector.isRecentsVisible(
            "money.super.payments",
            "com.supermoney.payments.MainActivity"
        )
        assertFalse("Protected user app must NOT be detected as Recents", isRecents)
    }

    @Test
    fun testNullAndBlankPackagesAreNotRecents() {
        assertFalse(detector.isRecentsVisible(null, null))
        assertFalse(detector.isRecentsVisible("", ""))
        assertFalse(detector.isRecentsVisible("   ", "com.android.quickstep.RecentsActivity"))
    }

    @Test
    fun testIsSystemUiPackage() {
        assertTrue(detector.isSystemUiPackage("com.android.systemui"))
        assertFalse(detector.isSystemUiPackage("com.sec.android.app.launcher"))
        assertFalse(detector.isSystemUiPackage("money.super.payments"))
    }

    @Test
    fun testStaleAccessibilitySnapshotExpiresAndUsageEventsTakesOver() {
        // Confirm an app via UsageEvents fallback
        val launcherUsage = ForegroundAppDetector.ForegroundSnapshot(
            packageName = "com.teslacoilsw.launcher",
            className = "com.teslacoilsw.launcher.NovaLauncher",
            timestamp = 10_000L
        )
        assertEquals("com.teslacoilsw.launcher", detector.getForegroundSnapshot(10_500L, launcherUsage).packageName)

        // Fresh SystemUI accessibility event (< 5s) temporarily takes precedence
        detector.updateFromAccessibility("com.android.systemui", "android.widget.FrameLayout", timestampMs = 11_000L)
        assertEquals("com.android.systemui", detector.getForegroundSnapshot(12_000L).packageName)

        // After 5 seconds, accessibility snapshot expires and does NOT stick forever;
        // lastConfirmedSnapshot / UsageEvents cleanly takes over
        val afterExpiry = detector.getForegroundSnapshot(17_000L)
        assertEquals("com.teslacoilsw.launcher", afterExpiry.packageName)
    }

    @Test
    fun testBlankAccessibilityEventsAreIgnored() {
        detector.updateFromAccessibility("com.protected.app", "Main", timestampMs = 1_000L)
        detector.updateFromAccessibility("", "Blank", timestampMs = 2_000L)
        detector.updateFromAccessibility(null, null, timestampMs = 3_000L)

        assertEquals("com.protected.app", detector.getForegroundSnapshot(3_500L).packageName)
    }

    @Test
    fun testMultiWindowVisibleProtectedAppDetection() {
        val protectedSet = setOf("com.brave.browser")

        // Resumed without a subsequent ACTIVITY_STOPPED (23) -> visible in split/freeform/PiP
        val stillVisibleSamples = listOf(
            ForegroundAppDetector.LifecycleSample("com.brave.browser", 1, 10_000L), // ACTIVITY_RESUMED
            ForegroundAppDetector.LifecycleSample("com.brave.browser", 2, 11_000L)  // ACTIVITY_PAUSED (unfocused freeform/PiP)
        )
        assertTrue(detector.hasVisibleProtectedPackage(protectedSet, stillVisibleSamples))

        // Stopped afterwards -> no longer visible on screen
        val stoppedSamples = stillVisibleSamples + ForegroundAppDetector.LifecycleSample(
            "com.brave.browser",
            23, // ACTIVITY_STOPPED
            12_000L
        )
        assertFalse(detector.hasVisibleProtectedPackage(protectedSet, stoppedSamples))

        // Resumed again later -> visible again
        val resumedAgain = stoppedSamples + ForegroundAppDetector.LifecycleSample(
            "com.brave.browser",
            1,
            13_000L
        )
        assertTrue(detector.hasVisibleProtectedPackage(protectedSet, resumedAgain))
    }
}
