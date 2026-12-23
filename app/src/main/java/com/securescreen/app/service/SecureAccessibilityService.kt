package com.securescreen.app.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.securescreen.app.data.AppRepository
import com.securescreen.app.data.LocaleHelper
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.data.log.SecurityLogger

class SecureAccessibilityService : AccessibilityService() {

    private var secureOverlayManager: SecureOverlayManager? = null
    private var watermarkOverlayManager: WatermarkOverlayManager? = null
    private var repository: AppRepository? = null
    private var receiverRegistered = false

    // Self-sufficient fallback enforcement state used when ForegroundService is killed/frozen
    // while the OS keeps this AccessibilityService bound.
    private val fallbackHandler = Handler(Looper.getMainLooper())
    private var fallbackDetector: ForegroundAppDetector? = null
    private var fallbackKeyguardManager: KeyguardManager? = null
    private var fallbackPowerManager: PowerManager? = null
    private var fallbackDisplayManager: DisplayManager? = null
    private var fallbackInputMethodManager: InputMethodManager? = null
    private var screenReceiverRegistered = false
    private var fallbackProtectedSessionActive = false
    private var fallbackExitCandidateSinceElapsedMs = 0L
    private var fallbackForceRecentsMaskUntilElapsedMs = 0L
    private var fallbackRecentsOverrideActive = false
    private var fallbackLastRecentsActiveElapsedMs = 0L
    private var fallbackCurrentSecureMode: SecureOverlayManager.Mode? = null
    private var fallbackFollowUpScheduled = false
    private var settingsObserver: ContentObserver? = null

    private val fallbackFollowUpRunnable = Runnable {
        fallbackFollowUpScheduled = false
        if (!ForegroundService.isRunning() &&
            isReadyForOverlay() &&
            repository?.isProtectionEnabled() == true &&
            repository?.isUserStoppedService() != true
        ) {
            evaluateFallbackProtection("FALLBACK_FOLLOW_UP")
        }
    }

    private val fallbackScreenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (ForegroundService.isRunning()) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    hideSecureOverlay()
                    hideWatermark()
                    resetFallbackState()
                }

                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> {
                    evaluateFallbackProtection("FALLBACK_${intent.action}")
                }
            }
        }
    }

    private val overlayCommandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_SHOW_SECURE_OVERLAY -> {
                    val modeName = intent.getStringExtra(EXTRA_SECURE_MODE)
                    val mode = runCatching { SecureOverlayManager.Mode.valueOf(modeName.orEmpty()) }
                        .getOrDefault(SecureOverlayManager.Mode.TRANSPARENT)
                    showSecureOverlay(mode)
                }

                ACTION_HIDE_SECURE_OVERLAY -> {
                    hideSecureOverlay()
                }

                ACTION_SHOW_WATERMARK -> {
                    val opacity = intent.getIntExtra(EXTRA_WATERMARK_OPACITY, 45)
                    val sessionId = intent.getStringExtra(EXTRA_WATERMARK_SESSION_ID).orEmpty()
                    showWatermark(opacity, sessionId)
                }

                ACTION_HIDE_WATERMARK -> {
                    hideWatermark()
                }

                ACTION_HIDE_ALL -> {
                    cleanupOverlays()
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connectionGeneration += 1L
        connectedElapsedMs = SystemClock.elapsedRealtime()
        isConnected = true
        isInitializedHealthy = false
        lastInitError = null

        val initResult = runCatching {
            val repo = AppRepository(applicationContext)
            repository = repo
            fallbackDetector = ForegroundAppDetector(applicationContext)
            fallbackKeyguardManager = getSystemService(KeyguardManager::class.java)
            fallbackPowerManager = getSystemService(PowerManager::class.java)
            fallbackDisplayManager = getSystemService(DisplayManager::class.java)
            fallbackInputMethodManager = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            resetFallbackState()

            // Always tear down any prior WindowManager overlays and rebuild with this service instance.
            secureOverlayManager?.cleanup()
            watermarkOverlayManager?.cleanup()
            secureOverlayManager = SecureOverlayManager(
                this,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            )
            watermarkOverlayManager = WatermarkOverlayManager(
                this,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            )
            registerOverlayReceiver()
            registerFallbackScreenReceiver()
            registerSettingsObserver()
        }

        if (initResult.isSuccess) {
            isInitializedHealthy = true
            lastInitError = null
            notifyConnectedAndEnsureService()
        } else {
            val error = initResult.exceptionOrNull()
            val reason = error?.message ?: error?.javaClass?.simpleName ?: "Unknown initialization error"
            Log.e(TAG, "Failed to initialize SecureAccessibilityService", error)
            isInitializedHealthy = false
            lastInitError = reason
            secureOverlayManager?.cleanup()
            watermarkOverlayManager?.cleanup()
            secureOverlayManager = null
            watermarkOverlayManager = null
            ForegroundService.onAccessibilityInitFailed(reason)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownOnDisconnect("onUnbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownOnDisconnect("onDestroy")
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString()
                val cls = event.className?.toString()
                if (pkg.isNullOrBlank()) return

                if (ForegroundService.isRunning()) {
                    resetFallbackState()
                    ForegroundService.onAccessibilityWindowChanged(pkg, cls)
                } else {
                    handleFallbackWindowChanged(pkg, cls)
                }
            }

            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastWindowsChangedDispatchElapsedMs < WINDOWS_CHANGED_DEBOUNCE_MS) {
                    return
                }
                lastWindowsChangedDispatchElapsedMs = now

                if (ForegroundService.isRunning()) {
                    ForegroundService.onAccessibilityWindowsChanged()
                } else if (repository?.isProtectionEnabled() == true &&
                    repository?.isUserStoppedService() != true
                ) {
                    evaluateFallbackProtection("FALLBACK_WINDOWS_CHANGED")
                }
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted")
        ForegroundService.onAccessibilityInterrupted()
    }

    fun isReadyForOverlay(): Boolean {
        return isConnected &&
            isInitializedHealthy &&
            secureOverlayManager != null &&
            watermarkOverlayManager != null
    }

    data class MultiWindowInfo(
        val applicationWindowCount: Int,
        val hasSplitDivider: Boolean,
        val hasPipWindow: Boolean
    ) {
        val isMultiWindowOrPip: Boolean
            get() = applicationWindowCount >= 2 || hasSplitDivider || hasPipWindow
    }

    fun getMultiWindowInfo(): MultiWindowInfo {
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        var appCount = 0
        var splitDivider = false
        var pip = false
        for (window in windowList) {
            if (window.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER) {
                splitDivider = true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && window.isInPictureInPictureMode) {
                pip = true
            }
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                appCount += 1
            }
        }
        return MultiWindowInfo(
            applicationWindowCount = appCount,
            hasSplitDivider = splitDivider,
            hasPipWindow = pip
        )
    }

    fun isOverlayHealthy(expectedMode: SecureOverlayManager.Mode? = null): Boolean {
        if (!isReadyForOverlay()) return false
        return secureOverlayManager?.isOverlayHealthy(expectedMode) == true
    }

    fun showSecureOverlay(mode: SecureOverlayManager.Mode): Boolean {
        if (!isReadyForOverlay()) return false
        return secureOverlayManager?.show(mode) == true
    }

    fun hideSecureOverlay() {
        secureOverlayManager?.hide()
    }

    fun showWatermark(opacityPercent: Int, sessionId: String): Boolean {
        if (!isReadyForOverlay()) return false
        return watermarkOverlayManager?.showOrUpdate(opacityPercent, sessionId) == true
    }

    fun hideWatermark() {
        watermarkOverlayManager?.hide()
    }

    fun cleanupOverlays() {
        secureOverlayManager?.cleanup()
        watermarkOverlayManager?.cleanup()
    }

    private fun handleFallbackWindowChanged(pkg: String, cls: String?) {
        val repo = repository ?: return
        if (!repo.isProtectionEnabled() || repo.isUserStoppedService()) {
            cleanupOverlays()
            resetFallbackState()
            return
        }
        if (pkg == packageName || isImePackageFallback(pkg)) return

        val detector = fallbackDetector ?: return
        detector.updateFromAccessibility(pkg, cls)
        if (detector.isRecentsVisible(pkg, cls) && repo.getProtectedPackages().isNotEmpty()) {
            fallbackForceRecentsMaskUntilElapsedMs =
                SystemClock.elapsedRealtime() + 1_500L
        }
        evaluateFallbackProtection("FALLBACK_WINDOW_STATE")
        tryRestartForegroundServiceBestEffort()
    }

    private fun evaluateFallbackProtection(source: String) {
        val repo = repository ?: return
        if (!repo.isProtectionEnabled() || repo.isUserStoppedService() || !isReadyForOverlay()) {
            cleanupOverlays()
            resetFallbackState()
            return
        }

        if (!PermissionUtils.hasUsageStatsPermission(this)) {
            cleanupOverlays()
            resetFallbackState()
            return
        }

        val systemWideEnabled = repo.isAggressiveModeEnabled()
        val displayState = fallbackDisplayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.state
        val isInteractiveAwake = ProtectionSessionEvaluator.isScreenInteractiveAwake(
            isInteractive = fallbackPowerManager?.isInteractive == true,
            displayState = displayState
        )
        val isKeyguardLocked = fallbackKeyguardManager?.isKeyguardLocked == true
        if (ProtectionSessionEvaluator.shouldTearDownForScreenOrLockState(
                fullSystemProtectionEnabled = systemWideEnabled,
                isInteractiveAwake = isInteractiveAwake,
                isKeyguardLocked = isKeyguardLocked
            )
        ) {
            hideSecureOverlay()
            hideWatermark()
            resetFallbackState()
            return
        }

        val detector = fallbackDetector ?: ForegroundAppDetector(applicationContext).also {
            fallbackDetector = it
        }
        val now = SystemClock.elapsedRealtime()
        val snapshot = detector.getForegroundSnapshot()
        val currentForeground = snapshot.packageName
        val currentClass = snapshot.className

        val evaluation = ProtectionSessionEvaluator.evaluate(
            nowElapsedMs = now,
            currentForeground = currentForeground,
            protectedPackages = repo.getProtectedPackages(),
            servicePackageName = packageName,
            fullSystemProtectionEnabled = systemWideEnabled,
            shouldBypassSystemWideProtection = ProtectionSessionEvaluator.shouldBypassSystemWideProtection(
                fullSystemProtectionEnabled = systemWideEnabled,
                isInteractiveAwake = isInteractiveAwake
            ),
            isImeForeground = isImePackageFallback(currentForeground),
            isRecentsDetected = detector.isRecentsVisible(currentForeground, currentClass),
            isLauncherPackage = detector.isLauncherPackage(currentForeground),
            isLauncherHomeWorkspace = detector.isLauncherHomeWorkspace(currentForeground, currentClass),
            isSystemUiPackage = detector.isSystemUiPackage(currentForeground),
            currentState = ProtectionSessionEvaluator.EvaluationState(
                protectedSessionActive = fallbackProtectedSessionActive,
                sessionExitCandidateSinceElapsedMs = fallbackExitCandidateSinceElapsedMs,
                forceRecentsMaskUntilElapsedMs = fallbackForceRecentsMaskUntilElapsedMs,
                isRecentsOverrideActive = fallbackRecentsOverrideActive,
                lastRecentsActiveElapsedMs = fallbackLastRecentsActiveElapsedMs
            ),
            currentSecureMode = fallbackCurrentSecureMode,
            sessionExitConfirmMs = 1_500L
        )

        fallbackProtectedSessionActive = evaluation.updatedState.protectedSessionActive
        fallbackExitCandidateSinceElapsedMs = evaluation.updatedState.sessionExitCandidateSinceElapsedMs
        fallbackForceRecentsMaskUntilElapsedMs = evaluation.updatedState.forceRecentsMaskUntilElapsedMs
        fallbackRecentsOverrideActive = evaluation.updatedState.isRecentsOverrideActive
        fallbackLastRecentsActiveElapsedMs = evaluation.updatedState.lastRecentsActiveElapsedMs

        val mwInfo = getMultiWindowInfo()
        val multiWindowProtected = mwInfo.isMultiWindowOrPip &&
            detector.isProtectedPackageVisibleInMultiWindow(repo.getProtectedPackages())

        val targetMode = if (evaluation.targetMode != null) {
            evaluation.targetMode
        } else if (multiWindowProtected) {
            SecureOverlayManager.Mode.TRANSPARENT
        } else {
            null
        }
        if (targetMode != null) {
            if (showSecureOverlay(targetMode)) {
                fallbackCurrentSecureMode = targetMode
            }
        } else if (fallbackCurrentSecureMode != null && evaluation.shouldTeardownImmediately) {
            hideSecureOverlay()
            fallbackCurrentSecureMode = null
        }

        if (repo.isWatermarkEnabled()) {
            showWatermark(repo.getWatermarkOpacityPercent(), repo.getSessionId())
        } else {
            hideWatermark()
        }

        val needsFollowUp = multiWindowProtected ||
            fallbackRecentsOverrideActive ||
            fallbackExitCandidateSinceElapsedMs > 0L ||
            (fallbackCurrentSecureMode != null && targetMode == null)
        if (needsFollowUp && !fallbackFollowUpScheduled) {
            fallbackFollowUpScheduled = true
            fallbackHandler.postDelayed(fallbackFollowUpRunnable, if (multiWindowProtected) 400L else 200L)
        } else if (!needsFollowUp && fallbackFollowUpScheduled) {
            fallbackHandler.removeCallbacks(fallbackFollowUpRunnable)
            fallbackFollowUpScheduled = false
        }

        Log.d(TAG, "Fallback evaluation [$source]: pkg=$currentForeground target=$targetMode")
    }

    private fun isImePackageFallback(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val enabled = runCatching {
            fallbackInputMethodManager?.enabledInputMethodList?.map { it.packageName }
        }.getOrNull().orEmpty()
        return pkg in enabled
    }

    private fun resetFallbackState() {
        fallbackHandler.removeCallbacks(fallbackFollowUpRunnable)
        fallbackFollowUpScheduled = false
        fallbackProtectedSessionActive = false
        fallbackExitCandidateSinceElapsedMs = 0L
        fallbackForceRecentsMaskUntilElapsedMs = 0L
        fallbackRecentsOverrideActive = false
        fallbackLastRecentsActiveElapsedMs = 0L
        fallbackCurrentSecureMode = null
    }

    private fun teardownOnDisconnect(source: String) {
        Log.i(TAG, "Tearing down accessibility service ($source)")
        unregisterSettingsObserver()
        unregisterFallbackScreenReceiver()
        resetFallbackState()
        runCatching { secureOverlayManager?.cleanup() }
        runCatching { watermarkOverlayManager?.cleanup() }
        secureOverlayManager = null
        watermarkOverlayManager = null
        unregisterOverlayReceiver()

        val wasActiveInstance = instance === this
        if (wasActiveInstance) {
            instance = null
            isConnected = false
            isInitializedHealthy = false
            connectedElapsedMs = 0L
            lastInitError = null
            ForegroundService.onAccessibilityDisconnected()
        }

        val repo = repository ?: AppRepository(applicationContext)
        if (repo.isProtectionEnabled() && !repo.isUserStoppedService()) {
            if (repo.isAutoReenableAccessibilityEnabled()) {
                AccessibilityAutoReenableHelper.tryAutoReenable(
                    context = applicationContext,
                    expectedByProtection = true,
                    userEnabledFeature = true,
                    suppressedByAppToggle = false
                )
            }
            if (!ForegroundService.isRunning()) {
                val localizedContext = LocaleHelper.localizedContext(applicationContext)
                ProtectionAlertManager.scheduleDebouncedInterruptionAlert(
                    context = applicationContext,
                    title = localizedContext.getString(com.securescreen.app.R.string.alert_accessibility_disconnected_title),
                    details = localizedContext.getString(com.securescreen.app.R.string.alert_accessibility_disconnected_details),
                    includeAccessibilityAction = true
                )
            }
            runCatching { ForegroundService.scheduleWatchdog(this) }
        }
    }

    private fun registerOverlayReceiver() {
        if (receiverRegistered) return

        val filter = IntentFilter().apply {
            addAction(ACTION_SHOW_SECURE_OVERLAY)
            addAction(ACTION_HIDE_SECURE_OVERLAY)
            addAction(ACTION_SHOW_WATERMARK)
            addAction(ACTION_HIDE_WATERMARK)
            addAction(ACTION_HIDE_ALL)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(overlayCommandReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(overlayCommandReceiver, filter)
        }

        receiverRegistered = true
    }

    private fun unregisterOverlayReceiver() {
        if (!receiverRegistered) return
        runCatching { unregisterReceiver(overlayCommandReceiver) }
        receiverRegistered = false
    }

    private fun registerFallbackScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(fallbackScreenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(fallbackScreenReceiver, filter)
        }
        screenReceiverRegistered = true
    }

    private fun unregisterFallbackScreenReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { unregisterReceiver(fallbackScreenReceiver) }
        screenReceiverRegistered = false
    }

    private fun registerSettingsObserver() {
        if (settingsObserver != null) return
        val observer = object : ContentObserver(fallbackHandler) {
            override fun onChange(selfChange: Boolean) {
                val repo = repository ?: return
                if (!repo.isProtectionEnabled() || repo.isUserStoppedService()) return
                val enabled = PermissionUtils.isAccessibilityServiceEnabled(
                    applicationContext,
                    SecureAccessibilityService::class.java
                )
                if (!enabled) {
                    if (repo.isAutoReenableAccessibilityEnabled()) {
                        AccessibilityAutoReenableHelper.tryAutoReenable(
                            context = applicationContext,
                            expectedByProtection = true,
                            userEnabledFeature = true,
                            suppressedByAppToggle = false
                        )
                    }
                    if (ForegroundService.isRunning()) {
                        ForegroundService.onAccessibilitySettingsObserved()
                    } else {
                        val localizedContext = LocaleHelper.localizedContext(applicationContext)
                        ProtectionAlertManager.scheduleDebouncedInterruptionAlert(
                            context = applicationContext,
                            title = localizedContext.getString(com.securescreen.app.R.string.alert_accessibility_disabled_title),
                            details = localizedContext.getString(com.securescreen.app.R.string.alert_accessibility_disabled_details),
                            includeAccessibilityAction = true
                        )
                    }
                }
            }
        }
        val uri = Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        runCatching {
            contentResolver.registerContentObserver(uri, false, observer)
            settingsObserver = observer
        }
    }

    private fun unregisterSettingsObserver() {
        val observer = settingsObserver ?: return
        runCatching { contentResolver.unregisterContentObserver(observer) }
        settingsObserver = null
    }

    private fun notifyConnectedAndEnsureService() {
        ForegroundService.onAccessibilityConnected()

        val repo = repository ?: return
        if (!repo.isProtectionEnabled() || repo.isUserStoppedService()) return

        if (!ForegroundService.isRunning()) {
            evaluateFallbackProtection("A11Y_CONNECTED_FALLBACK")
            tryRestartForegroundServiceBestEffort()
        }
        runCatching { ForegroundService.scheduleWatchdog(this) }
    }

    private fun tryRestartForegroundServiceBestEffort() {
        if (ForegroundService.isRunning()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastServiceRestartAttemptElapsedMs < 15_000L) return
        lastServiceRestartAttemptElapsedMs = now

        runCatching {
            ForegroundService.start(this)
            ForegroundService.setProtectionEnabled(this, true)
        }.onFailure { throwable ->
            Log.w(TAG, "Unable to restart ForegroundService directly from AccessibilityService", throwable)
            SecurityLogger.logServiceRestarted(
                applicationContext,
                "AccessibilityService enforcing fallback directly (ForegroundService start blocked)"
            )
        }
    }

    companion object {
        private const val TAG = "SecureAccessibilitySvc"
        private const val WINDOWS_CHANGED_DEBOUNCE_MS = 60L

        const val ACTION_SHOW_SECURE_OVERLAY = "com.securescreen.app.action.SHOW_SECURE_OVERLAY"
        const val ACTION_HIDE_SECURE_OVERLAY = "com.securescreen.app.action.HIDE_SECURE_OVERLAY"
        const val ACTION_SHOW_WATERMARK = "com.securescreen.app.action.SHOW_WATERMARK"
        const val ACTION_HIDE_WATERMARK = "com.securescreen.app.action.HIDE_WATERMARK"
        const val ACTION_HIDE_ALL = "com.securescreen.app.action.HIDE_ALL_OVERLAYS"

        const val EXTRA_SECURE_MODE = "extra_secure_mode"
        const val EXTRA_WATERMARK_OPACITY = "extra_watermark_opacity"
        const val EXTRA_WATERMARK_SESSION_ID = "extra_watermark_session_id"

        const val ACTION_WINDOW_STATE_CHANGED = "com.securescreen.app.action.WINDOW_STATE_CHANGED"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_CLASS_NAME = "extra_class_name"

        @Volatile
        var instance: SecureAccessibilityService? = null
            private set

        @Volatile
        var connectionGeneration: Long = 0L
            private set

        @Volatile
        var connectedElapsedMs: Long = 0L
            private set

        @Volatile
        private var isConnected: Boolean = false

        @Volatile
        private var isInitializedHealthy: Boolean = false

        @Volatile
        var lastInitError: String? = null
            private set

        @Volatile
        private var lastWindowsChangedDispatchElapsedMs = 0L

        @Volatile
        private var lastServiceRestartAttemptElapsedMs = 0L

        fun isServiceConnected(): Boolean = isConnected && instance != null

        fun isServiceHealthy(): Boolean = isConnected && isInitializedHealthy && instance != null

        fun hideAllOverlays() {
            instance?.cleanupOverlays()
        }
    }
}
