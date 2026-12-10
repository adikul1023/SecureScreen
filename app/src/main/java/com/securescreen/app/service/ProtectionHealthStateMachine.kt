package com.securescreen.app.service

/**
 * Distinguishes the three real-world states of the accessibility service:
 * 1) enabled in Android Settings,
 * 2) actively bound/connected by the OS,
 * 3) initialized and functioning properly.
 */
enum class AccessibilityStatus {
    DISABLED_IN_SETTINGS,
    ENABLED_DISCONNECTED,
    CONNECTED_INITIALIZING,
    CONNECTED_HEALTHY,
    CONNECTED_ERROR
}

/**
 * Explicit runtime states for SecureScreen protection.
 * Note that [protectionEnabled] in user preferences is preserved across interruptions
 * (such as [PAUSED_ACCESSIBILITY], [PAUSED_PERMISSIONS], [RECOVERING], or [ERROR]).
 */
enum class ProtectionRuntimeState {
    INACTIVE,
    ACTIVE,
    PAUSED_ACCESSIBILITY,
    PAUSED_PERMISSIONS,
    RECOVERING,
    ERROR
}

data class ProtectionHealthSnapshot(
    val protectionEnabled: Boolean,
    val usageAccessGranted: Boolean,
    val accessibilityEnabledInSettings: Boolean,
    val accessibilityConnected: Boolean,
    val accessibilityInitializedHealthy: Boolean,
    val recoveryInProgress: Boolean = false,
    val recoveryErrorReason: String? = null,
    val accessibilityRunningInSystem: Boolean = true
)

data class ProtectionHealthEvaluation(
    val runtimeState: ProtectionRuntimeState,
    val accessibilityStatus: AccessibilityStatus,
    val shouldTearDownAllOverlays: Boolean,
    val canEnforceProtection: Boolean
)

object ProtectionHealthStateMachine {

    fun evaluate(snapshot: ProtectionHealthSnapshot): ProtectionHealthEvaluation {
        val accessibilityStatus = evaluateAccessibilityStatus(snapshot)

        val runtimeState = when {
            !snapshot.protectionEnabled -> ProtectionRuntimeState.INACTIVE
            !snapshot.recoveryErrorReason.isNullOrBlank() -> ProtectionRuntimeState.ERROR
            snapshot.recoveryInProgress -> ProtectionRuntimeState.RECOVERING
            accessibilityStatus == AccessibilityStatus.DISABLED_IN_SETTINGS ||
                accessibilityStatus == AccessibilityStatus.ENABLED_DISCONNECTED ->
                ProtectionRuntimeState.PAUSED_ACCESSIBILITY
            accessibilityStatus == AccessibilityStatus.CONNECTED_INITIALIZING ->
                ProtectionRuntimeState.RECOVERING
            accessibilityStatus == AccessibilityStatus.CONNECTED_ERROR ->
                ProtectionRuntimeState.ERROR
            !snapshot.usageAccessGranted -> ProtectionRuntimeState.PAUSED_PERMISSIONS
            else -> ProtectionRuntimeState.ACTIVE
        }

        val isActive = runtimeState == ProtectionRuntimeState.ACTIVE
        return ProtectionHealthEvaluation(
            runtimeState = runtimeState,
            accessibilityStatus = accessibilityStatus,
            shouldTearDownAllOverlays = !isActive,
            canEnforceProtection = isActive
        )
    }

    fun evaluateAccessibilityStatus(snapshot: ProtectionHealthSnapshot): AccessibilityStatus {
        return when {
            !snapshot.accessibilityEnabledInSettings -> AccessibilityStatus.DISABLED_IN_SETTINGS
            !snapshot.accessibilityConnected || !snapshot.accessibilityRunningInSystem ->
                AccessibilityStatus.ENABLED_DISCONNECTED
            !snapshot.recoveryErrorReason.isNullOrBlank() -> AccessibilityStatus.CONNECTED_ERROR
            !snapshot.accessibilityInitializedHealthy -> AccessibilityStatus.CONNECTED_INITIALIZING
            else -> AccessibilityStatus.CONNECTED_HEALTHY
        }
    }

    /**
     * Determines whether a recovery sequence should run.
     * Ensures idempotency across repeated observer notifications, duplicate MacroDroid writes,
     * and out-of-order ContentObserver / onServiceConnected events.
     */
    fun shouldTriggerRecovery(
        snapshot: ProtectionHealthSnapshot,
        currentRuntimeState: ProtectionRuntimeState,
        currentConnectionGeneration: Long,
        lastRecoveredGeneration: Long
    ): Boolean {
        if (!snapshot.protectionEnabled || snapshot.recoveryInProgress) return false
        if (!snapshot.accessibilityEnabledInSettings ||
            !snapshot.accessibilityConnected ||
            !snapshot.accessibilityRunningInSystem ||
            !snapshot.accessibilityInitializedHealthy
        ) {
            return false
        }
        return currentRuntimeState != ProtectionRuntimeState.ACTIVE ||
            lastRecoveredGeneration != currentConnectionGeneration
    }
}
