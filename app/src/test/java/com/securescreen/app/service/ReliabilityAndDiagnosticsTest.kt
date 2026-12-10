package com.securescreen.app.service

import android.app.ApplicationExitInfo
import com.securescreen.app.data.OemBatteryOptimizationHelper
import com.securescreen.app.data.log.PersistedHeartbeatState
import com.securescreen.app.data.log.ProcessDiagnosticsTracker
import com.securescreen.app.data.log.SecurityEventSeverity
import com.securescreen.app.receiver.NotificationDismissedReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReliabilityAndDiagnosticsTest {

    @Test
    fun `state machine disconnects when accessibility is absent from AccessibilityManager`() {
        val snapshot = ProtectionHealthSnapshot(
            protectionEnabled = true,
            usageAccessGranted = true,
            accessibilityEnabledInSettings = true,
            accessibilityConnected = true,
            accessibilityInitializedHealthy = true,
            accessibilityRunningInSystem = false
        )

        val evaluation = ProtectionHealthStateMachine.evaluate(snapshot)
        assertEquals(AccessibilityStatus.ENABLED_DISCONNECTED, evaluation.accessibilityStatus)
        assertEquals(ProtectionRuntimeState.PAUSED_ACCESSIBILITY, evaluation.runtimeState)
        assertTrue(evaluation.shouldTearDownAllOverlays)
        assertFalse(
            ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = snapshot,
                currentRuntimeState = evaluation.runtimeState,
                currentConnectionGeneration = 1L,
                lastRecoveredGeneration = 0L
            )
        )
    }

    @Test
    fun `exit reason classifier identifies freezer, oom, crash, and benign exit`() {
        val freezer = ProcessDiagnosticsTracker.classifyExitReason(14)
        assertEquals("APP_FREEZER", freezer.label)
        assertEquals(SecurityEventSeverity.ERROR, freezer.severity)
        assertTrue(freezer.likelyDeactivationCause)

        val lmk = ProcessDiagnosticsTracker.classifyExitReason(ApplicationExitInfo.REASON_LOW_MEMORY)
        assertEquals("LOW_MEMORY", lmk.label)
        assertEquals(SecurityEventSeverity.ERROR, lmk.severity)
        assertTrue(lmk.likelyDeactivationCause)

        val crash = ProcessDiagnosticsTracker.classifyExitReason(ApplicationExitInfo.REASON_CRASH)
        assertEquals("CRASH", crash.label)
        assertEquals(SecurityEventSeverity.ERROR, crash.severity)

        val selfExit = ProcessDiagnosticsTracker.classifyExitReason(ApplicationExitInfo.REASON_EXIT_SELF)
        assertEquals("EXIT_SELF", selfExit.label)
        assertEquals(SecurityEventSeverity.INFO, selfExit.severity)
        assertFalse(selfExit.likelyDeactivationCause)
    }

    @Test
    fun `dismissed notification reposts unless user explicitly stopped service`() {
        assertTrue(
            NotificationDismissedReceiver.shouldRepostNotification(
                userStoppedService = false,
                notificationPermissionGranted = true
            )
        )
        assertFalse(
            NotificationDismissedReceiver.shouldRepostNotification(
                userStoppedService = true,
                notificationPermissionGranted = true
            )
        )
        assertFalse(
            NotificationDismissedReceiver.shouldRepostNotification(
                userStoppedService = false,
                notificationPermissionGranted = false
            )
        )
    }

    @Test
    fun `appendComponentIfMissing preserves other services and avoids duplicates`() {
        val pkg = "com.securescreen.app"
        val cls = "com.securescreen.app.service.SecureAccessibilityService"

        assertEquals(
            "$pkg/$cls",
            AccessibilityAutoReenableHelper.appendComponentIfMissing(null, pkg, cls)
        )
        assertEquals(
            "com.other/.Svc:$pkg/$cls",
            AccessibilityAutoReenableHelper.appendComponentIfMissing("com.other/.Svc", pkg, cls)
        )
        // Idempotent when already present in shorthand form
        val shorthand = "com.other/.Svc:$pkg/.service.SecureAccessibilityService"
        assertEquals(
            shorthand,
            AccessibilityAutoReenableHelper.appendComponentIfMissing(shorthand, pkg, cls)
        )
    }

    @Test
    fun `alert suppression and WorkManager missed heartbeat deduplication`() {
        assertTrue(ProtectionAlertManager.shouldSuppressAlert(userInitiatedChange = true, protectionEnabled = true))
        assertTrue(ProtectionAlertManager.shouldSuppressAlert(userInitiatedChange = false, protectionEnabled = false))
        assertFalse(ProtectionAlertManager.shouldSuppressAlert(userInitiatedChange = false, protectionEnabled = true))

        val hb = PersistedHeartbeatState(
            lastHeartbeatWallTimeMs = 1_700_000_000_000L,
            protectionWasEnabled = true,
            lastRuntimeState = "ACTIVE",
            lastAlertedHeartbeatMs = 0L
        )
        assertTrue(
            ProtectionHealthWorker.shouldAlertForMissedHeartbeat(
                protectionEnabled = true,
                userStoppedService = false,
                serviceRunning = false,
                accessibilityHealthy = true,
                heartbeat = hb
            )
        )
        assertFalse(
            ProtectionHealthWorker.shouldAlertForMissedHeartbeat(
                protectionEnabled = true,
                userStoppedService = false,
                serviceRunning = false,
                accessibilityHealthy = true,
                heartbeat = hb.copy(lastAlertedHeartbeatMs = hb.lastHeartbeatWallTimeMs)
            )
        )
        assertFalse(
            ProtectionHealthWorker.shouldAlertForMissedHeartbeat(
                protectionEnabled = true,
                userStoppedService = false,
                serviceRunning = true,
                accessibilityHealthy = true,
                heartbeat = hb
            )
        )
    }

    @Test
    fun `oem battery guidance covers major manufacturers and stock fallback`() {
        assertEquals("samsung", OemBatteryOptimizationHelper.normalizeManufacturerGroup("samsung"))
        assertTrue(OemBatteryOptimizationHelper.getGuidance("Samsung").requiresExtraOemSteps)

        assertEquals("xiaomi", OemBatteryOptimizationHelper.normalizeManufacturerGroup("Xiaomi"))
        assertEquals("xiaomi", OemBatteryOptimizationHelper.normalizeManufacturerGroup("Redmi"))
        assertEquals("xiaomi", OemBatteryOptimizationHelper.normalizeManufacturerGroup("POCO"))

        assertEquals("huawei", OemBatteryOptimizationHelper.normalizeManufacturerGroup("HUAWEI"))
        assertEquals("huawei", OemBatteryOptimizationHelper.normalizeManufacturerGroup("HONOR"))

        assertEquals("oplus", OemBatteryOptimizationHelper.normalizeManufacturerGroup("OnePlus"))
        assertEquals("oplus", OemBatteryOptimizationHelper.normalizeManufacturerGroup("OPPO"))
        assertEquals("oplus", OemBatteryOptimizationHelper.normalizeManufacturerGroup("realme"))
        assertEquals("oplus", OemBatteryOptimizationHelper.normalizeManufacturerGroup("vivo"))

        assertEquals("stock", OemBatteryOptimizationHelper.normalizeManufacturerGroup("Google"))
        assertFalse(OemBatteryOptimizationHelper.getGuidance("Google").requiresExtraOemSteps)
    }
}
