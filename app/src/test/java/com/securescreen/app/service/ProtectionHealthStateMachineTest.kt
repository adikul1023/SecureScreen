package com.securescreen.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtectionHealthStateMachineTest {

    @Test
    fun `inactive when protection disabled regardless of accessibility state`() {
        val result = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = false,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = true,
                accessibilityInitializedHealthy = true
            )
        )

        assertEquals(ProtectionRuntimeState.INACTIVE, result.runtimeState)
        assertEquals(AccessibilityStatus.CONNECTED_HEALTHY, result.accessibilityStatus)
        assertTrue(result.shouldTearDownAllOverlays)
        assertFalse(result.canEnforceProtection)
    }

    @Test
    fun `never active when enabled in settings but service disconnected`() {
        val result = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = false,
                accessibilityInitializedHealthy = false
            )
        )

        assertEquals(AccessibilityStatus.ENABLED_DISCONNECTED, result.accessibilityStatus)
        assertEquals(ProtectionRuntimeState.PAUSED_ACCESSIBILITY, result.runtimeState)
        assertTrue(result.shouldTearDownAllOverlays)
        assertFalse(result.canEnforceProtection)
    }

    @Test
    fun `paused accessibility when disabled in settings`() {
        val result = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = false,
                accessibilityConnected = false,
                accessibilityInitializedHealthy = false
            )
        )

        assertEquals(AccessibilityStatus.DISABLED_IN_SETTINGS, result.accessibilityStatus)
        assertEquals(ProtectionRuntimeState.PAUSED_ACCESSIBILITY, result.runtimeState)
        assertTrue(result.shouldTearDownAllOverlays)
        assertFalse(result.canEnforceProtection)
    }

    @Test
    fun `recovering when connected but managers still initializing`() {
        val result = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = true,
                accessibilityInitializedHealthy = false,
                recoveryInProgress = false
            )
        )

        assertEquals(AccessibilityStatus.CONNECTED_INITIALIZING, result.accessibilityStatus)
        assertEquals(ProtectionRuntimeState.RECOVERING, result.runtimeState)
        assertTrue(result.shouldTearDownAllOverlays)
        assertFalse(result.canEnforceProtection)
    }

    @Test
    fun `recovering during explicit recovery sequence even after healthy`() {
        val result = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = true,
                accessibilityInitializedHealthy = true,
                recoveryInProgress = true
            )
        )

        assertEquals(ProtectionRuntimeState.RECOVERING, result.runtimeState)
        assertTrue(result.shouldTearDownAllOverlays)
        assertFalse(result.canEnforceProtection)
    }

    @Test
    fun `error state pauses protection and tears down overlays when recovery fails`() {
        val result = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = true,
                accessibilityInitializedHealthy = false,
                recoveryInProgress = false,
                recoveryErrorReason = "BadTokenException"
            )
        )

        assertEquals(AccessibilityStatus.CONNECTED_ERROR, result.accessibilityStatus)
        assertEquals(ProtectionRuntimeState.ERROR, result.runtimeState)
        assertTrue(result.shouldTearDownAllOverlays)
        assertFalse(result.canEnforceProtection)
    }

    @Test
    fun `paused permissions when accessibility healthy but usage access revoked`() {
        val result = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = false,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = true,
                accessibilityInitializedHealthy = true
            )
        )

        assertEquals(AccessibilityStatus.CONNECTED_HEALTHY, result.accessibilityStatus)
        assertEquals(ProtectionRuntimeState.PAUSED_PERMISSIONS, result.runtimeState)
        assertTrue(result.shouldTearDownAllOverlays)
        assertFalse(result.canEnforceProtection)
    }

    @Test
    fun `full banking toggle cycle transitions cleanly and resumes active`() {
        // 1. Active before banking
        val active = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = true,
                accessibilityInitializedHealthy = true
            )
        )
        assertEquals(ProtectionRuntimeState.ACTIVE, active.runtimeState)
        assertTrue(active.canEnforceProtection)

        // 2. User turns off accessibility for banking app
        val paused = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = false,
                accessibilityConnected = false,
                accessibilityInitializedHealthy = false
            )
        )
        assertEquals(ProtectionRuntimeState.PAUSED_ACCESSIBILITY, paused.runtimeState)
        assertTrue(paused.shouldTearDownAllOverlays)

        // 3. User turns accessibility back on -> recovering while verifying & restoring
        val recovering = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = true,
                accessibilityInitializedHealthy = true,
                recoveryInProgress = true
            )
        )
        assertEquals(ProtectionRuntimeState.RECOVERING, recovering.runtimeState)
        assertTrue(recovering.shouldTearDownAllOverlays)

        // 4. Recovery completes -> active resumed automatically
        val resumed = ProtectionHealthStateMachine.evaluate(
            ProtectionHealthSnapshot(
                protectionEnabled = true,
                usageAccessGranted = true,
                accessibilityEnabledInSettings = true,
                accessibilityConnected = true,
                accessibilityInitializedHealthy = true,
                recoveryInProgress = false
            )
        )
        assertEquals(ProtectionRuntimeState.ACTIVE, resumed.runtimeState)
        assertTrue(resumed.canEnforceProtection)
        assertFalse(resumed.shouldTearDownAllOverlays)
    }

    @Test
    fun `observer notification before onServiceConnected does not activate prematurely`() {
        // ContentObserver fires first while service has not finished binding yet
        val observerBeforeConnect = ProtectionHealthSnapshot(
            protectionEnabled = true,
            usageAccessGranted = true,
            accessibilityEnabledInSettings = true,
            accessibilityConnected = false,
            accessibilityInitializedHealthy = false
        )
        val eval1 = ProtectionHealthStateMachine.evaluate(observerBeforeConnect)
        assertEquals(ProtectionRuntimeState.PAUSED_ACCESSIBILITY, eval1.runtimeState)
        assertFalse(
            ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = observerBeforeConnect,
                currentRuntimeState = eval1.runtimeState,
                currentConnectionGeneration = 0L,
                lastRecoveredGeneration = 0L
            )
        )

        // Then onServiceConnected completes with generation 1 -> recovery triggers
        val afterConnect = observerBeforeConnect.copy(
            accessibilityConnected = true,
            accessibilityInitializedHealthy = true
        )
        assertTrue(
            ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = afterConnect,
                currentRuntimeState = eval1.runtimeState,
                currentConnectionGeneration = 1L,
                lastRecoveredGeneration = 0L
            )
        )
    }

    @Test
    fun `onServiceConnected before observer notification waits until setting visible then recovers`() {
        // onServiceConnected runs while Settings value still appears disabled
        val connectBeforeObserver = ProtectionHealthSnapshot(
            protectionEnabled = true,
            usageAccessGranted = true,
            accessibilityEnabledInSettings = false,
            accessibilityConnected = true,
            accessibilityInitializedHealthy = true
        )
        val eval1 = ProtectionHealthStateMachine.evaluate(connectBeforeObserver)
        assertEquals(ProtectionRuntimeState.PAUSED_ACCESSIBILITY, eval1.runtimeState)
        assertFalse(
            ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = connectBeforeObserver,
                currentRuntimeState = eval1.runtimeState,
                currentConnectionGeneration = 1L,
                lastRecoveredGeneration = 0L
            )
        )

        // Then ContentObserver arrives with setting enabled -> triggers recovery without another toggle
        val afterObserver = connectBeforeObserver.copy(accessibilityEnabledInSettings = true)
        assertTrue(
            ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = afterObserver,
                currentRuntimeState = eval1.runtimeState,
                currentConnectionGeneration = 1L,
                lastRecoveredGeneration = 0L
            )
        )
    }

    @Test
    fun `repeated notifications and reconnect cycles are idempotent`() {
        val healthySnapshot = ProtectionHealthSnapshot(
            protectionEnabled = true,
            usageAccessGranted = true,
            accessibilityEnabledInSettings = true,
            accessibilityConnected = true,
            accessibilityInitializedHealthy = true
        )

        // Already ACTIVE for generation 1 -> duplicate observer / duplicate MacroDroid write is no-op
        assertFalse(
            ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = healthySnapshot,
                currentRuntimeState = ProtectionRuntimeState.ACTIVE,
                currentConnectionGeneration = 1L,
                lastRecoveredGeneration = 1L
            )
        )

        // New reconnect increments connectionGeneration to 2 -> triggers recovery once
        assertTrue(
            ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = healthySnapshot,
                currentRuntimeState = ProtectionRuntimeState.PAUSED_ACCESSIBILITY,
                currentConnectionGeneration = 2L,
                lastRecoveredGeneration = 1L
            )
        )

        // Even if state was still ACTIVE when generation bumped (fast reconnect), new generation recovers once
        assertTrue(
            ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = healthySnapshot,
                currentRuntimeState = ProtectionRuntimeState.ACTIVE,
                currentConnectionGeneration = 2L,
                lastRecoveredGeneration = 1L
            )
        )
    }
}
