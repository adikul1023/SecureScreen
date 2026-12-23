package com.securescreen.app.service

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.inputmethod.InputMethodManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.securescreen.app.R
import com.securescreen.app.data.AppRepository
import com.securescreen.app.data.LocaleHelper
import com.securescreen.app.data.PermissionUtils
import com.securescreen.app.data.UpdateNotificationManager
import com.securescreen.app.data.log.ProcessDiagnosticsTracker
import com.securescreen.app.data.log.SecurityEvent
import com.securescreen.app.data.log.SecurityEventSeverity
import com.securescreen.app.data.log.SecurityEventType
import com.securescreen.app.data.log.SecurityLogger
import com.securescreen.app.receiver.NotificationDismissedReceiver
import com.securescreen.app.receiver.WatchdogReceiver
import com.securescreen.app.ui.main.MainActivity

class ForegroundService : Service() {

    private lateinit var repository: AppRepository
    private lateinit var detector: ForegroundAppDetector
    private lateinit var inputMethodManager: InputMethodManager
    private lateinit var keyguardManager: KeyguardManager
    private lateinit var powerManager: PowerManager
    private var displayManager: DisplayManager? = null
    private var modePrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var secureActive = false
    private var currentSecureMode: SecureOverlayManager.Mode? = null
    private var lastForegroundPackage: String? = null
    private var transientEvalUntilElapsedMs = 0L
    private var teardownScheduled = false
    private var forceRecentsMaskUntilElapsedMs = 0L
    private var isRecentsOverrideActive = false
    private var lastRecentsActiveElapsedMs = 0L
    private var protectedSessionActive = false
    private var sessionExitCandidateSinceElapsedMs = 0L
    private var enabledImePackages: Set<String> = emptySet()
    private var imePackageRefreshElapsedMs = 0L

    private var protectionEnabled = false
    private var runtimeState: ProtectionRuntimeState = ProtectionRuntimeState.INACTIVE
    private var accessibilityStatus: AccessibilityStatus = AccessibilityStatus.DISABLED_IN_SETTINGS
    private var recoveryInProgress = false
    private var recoveryErrorReason: String? = null
    private var lastRecoveredConnectionGeneration = 0L
    private var accessibilitySettingsObserver: ContentObserver? = null
    private var appInitiatedAccessibilityToggle = false
    private var overlaySelfHealAttempts = 0
    private var multiWindowSlowTickActive = false
    private var screenOffOrLocked = false
    private var lastNotificationBuildElapsedMs = 0L

    private var currentlyActiveProtectedPackage: String? = null
    private var lastUsageGranted: Boolean? = null
    private var lastAccessibilitySettingsEnabled: Boolean? = null
    private var lastAccessibilityConnected: Boolean? = null

    private val secureTeardownRunnable = Runnable {
        hideSecureOverlay()
        secureActive = false
        currentSecureMode = null
        teardownScheduled = false
        protectedSessionActive = false
        isRecentsOverrideActive = false
        lastRecentsActiveElapsedMs = 0L
        sessionExitCandidateSinceElapsedMs = 0L
    }

    private val windowStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != SecureAccessibilityService.ACTION_WINDOW_STATE_CHANGED) return
            val pkg = intent.getStringExtra(SecureAccessibilityService.EXTRA_PACKAGE_NAME)
            val cls = intent.getStringExtra(SecureAccessibilityService.EXTRA_CLASS_NAME)
            handleWindowStateTransition(pkg, cls, "ACCESSIBILITY_WINDOW_STATE")
        }
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffOrLocked = true
                    mainHandler.removeCallbacks(transitionEvalRunnable)
                    hideAllOverlaysAndResetSession()
                }

                Intent.ACTION_SCREEN_ON -> {
                    val isLocked = keyguardManager.isKeyguardLocked
                    val systemWide = protectionEnabled && repository.isAggressiveModeEnabled()
                    screenOffOrLocked = isLocked && !systemWide
                    if (screenOffOrLocked) {
                        mainHandler.removeCallbacks(transitionEvalRunnable)
                        hideAllOverlaysAndResetSession()
                    } else {
                        checkHealthAndPermissions("SCREEN_STATE_ON")
                        if (protectionEnabled && runtimeState == ProtectionRuntimeState.ACTIVE) {
                            transientEvalUntilElapsedMs =
                                SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS
                            scheduleEventDrivenEvaluation(
                                if (isLocked) "SCREEN_ON_LOCKED_SYSTEMWIDE" else "SCREEN_ON_UNLOCKED",
                                immediate = true
                            )
                        }
                    }
                }

                Intent.ACTION_USER_PRESENT -> {
                    screenOffOrLocked = false
                    checkHealthAndPermissions("SCREEN_STATE_USER_PRESENT")
                    if (protectionEnabled && runtimeState == ProtectionRuntimeState.ACTIVE) {
                        transientEvalUntilElapsedMs =
                            SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS
                        scheduleEventDrivenEvaluation("USER_PRESENT", immediate = true)
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private val systemDialogsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_CLOSE_SYSTEM_DIALOGS) return

            val reason = intent.getStringExtra(SYSTEM_DIALOG_REASON).orEmpty().lowercase()
            val isRecentsTrigger = reason.contains(REASON_RECENT_APPS) ||
                reason.contains(REASON_OVERVIEW)
            val isHomeTrigger = reason.contains("homekey") || reason.contains("home")

            if (isRecentsTrigger) {
                if (protectionEnabled &&
                    runtimeState == ProtectionRuntimeState.ACTIVE &&
                    repository.getProtectedPackages().isNotEmpty()
                ) {
                    forceRecentsMaskUntilElapsedMs =
                        SystemClock.elapsedRealtime() + RECENTS_SIGNAL_GRACE_MS
                    transientEvalUntilElapsedMs =
                        SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS
                    scheduleEventDrivenEvaluation("RECENTS_DIALOG", immediate = true)
                }
            } else if (isHomeTrigger) {
                forceRecentsMaskUntilElapsedMs = 0L
                transientEvalUntilElapsedMs =
                    SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS
                scheduleEventDrivenEvaluation("HOME_DIALOG", immediate = true)
            }
        }
    }

    // Runs only during active transient switch/recents/exit-confirm windows;
    // stops completely once foreground state settles (no 80ms continuous idle polling).
    private val transitionEvalRunnable: Runnable = object : Runnable {
        override fun run() {
            WatchdogRecoveryManager.markHeartbeat()
            val continueFollowUp = runCatching { evaluateProtectionNow("EVENT_FOLLOW_UP") }
                .getOrElse { throwable ->
                    Log.e(TAG, "Recoverable error in transition evaluation", throwable)
                    SecurityLogger.log(
                        this@ForegroundService,
                        SecurityEvent(
                            eventType = SecurityEventType.PROTECTION_UNAVAILABLE,
                            severity = SecurityEventSeverity.WARNING,
                            title = "Transition Evaluation Recovered",
                            details = "Recovered from ${throwable.javaClass.simpleName}: ${throwable.message ?: "Internal error"}"
                        )
                    )
                    runCatching { detector = ForegroundAppDetector(applicationContext) }
                    false
                }

            if (continueFollowUp && protectionEnabled && runtimeState == ProtectionRuntimeState.ACTIVE && !screenOffOrLocked) {
                val delayMs = if (multiWindowSlowTickActive &&
                    !teardownScheduled &&
                    !isRecentsOverrideActive &&
                    sessionExitCandidateSinceElapsedMs == 0L &&
                    !isTransientEvalWindowActive()
                ) {
                    MULTI_WINDOW_SLOW_TICK_INTERVAL_MS
                } else {
                    TRANSITION_FOLLOW_UP_INTERVAL_MS
                }
                mainHandler.postDelayed(this, delayMs)
            }
        }
    }

    // Light 60s maintenance check (active only while protectionEnabled == true).
    private val periodicHealthCheckRunnable = object : Runnable {
        override fun run() {
            if (protectionEnabled) {
                WatchdogRecoveryManager.markHeartbeat()
                checkHealthAndPermissions("PERIODIC_HEALTH_CHECK")
                ProcessDiagnosticsTracker.recordHeartbeat(
                    context = applicationContext,
                    protectionEnabled = true,
                    runtimeStateName = runtimeState.name
                )
                if (runtimeState == ProtectionRuntimeState.ACTIVE) {
                    WatchdogRecoveryManager.checkAndRecordStableRun(this@ForegroundService)
                    if (secureActive) {
                        evaluateProtectionNow("PERIODIC_INTEGRITY_CHECK")
                    }
                }
                mainHandler.postDelayed(this, HEALTH_CHECK_INTERVAL_MS)
            }
        }
    }

    private val updateCheckRunnable = object : Runnable {
        override fun run() {
            UpdateNotificationManager.check(this@ForegroundService)
            mainHandler.postDelayed(this, UPDATE_CHECK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        repository = AppRepository(applicationContext)

        SecureAccessibilityService.hideAllOverlays()
        resetRuntimeOverlaySessionState()
        lastUsageGranted = null
        lastAccessibilitySettingsEnabled = null
        lastAccessibilityConnected = null

        val previousHeartbeat = ProcessDiagnosticsTracker.readPersistedHeartbeat(this)
        val wasUnclean = ProcessDiagnosticsTracker.isLastShutdownUnclean(this)
        ProcessDiagnosticsTracker.collectAndLogHistoricalProcessExits(this)

        WatchdogRecoveryManager.markServiceStarted()
        val wasServiceMarkedEnabled = repository.isServiceEnabled()
        if (wasServiceMarkedEnabled && repository.isProtectionEnabled() && !repository.isUserStoppedService()) {
            WatchdogRecoveryManager.recordRecoveryAttempt(
                this,
                "Service recreated by Android runtime (START_STICKY recovery)"
            )
            if (wasUnclean &&
                previousHeartbeat != null &&
                previousHeartbeat.lastAlertedHeartbeatMs != previousHeartbeat.lastHeartbeatWallTimeMs
            ) {
                val timeStr = ProtectionHealthWorker.formatInterruptionTime(
                    previousHeartbeat.lastHeartbeatWallTimeMs
                )
                ProcessDiagnosticsTracker.markHeartbeatAlerted(
                    this,
                    previousHeartbeat.lastHeartbeatWallTimeMs
                )
                val localizedContext = LocaleHelper.localizedContext(this)
                ProtectionAlertManager.showImmediateInterruptionAlert(
                    context = this,
                    title = localizedContext.getString(R.string.alert_protection_interrupted_title),
                    details = localizedContext.getString(R.string.alert_protection_interrupted_time_details, timeStr),
                    includeAccessibilityAction = !PermissionUtils.isAccessibilityServiceRunningInSystem(
                        this,
                        SecureAccessibilityService::class.java
                    )
                )
            }
        } else {
            SecurityLogger.logServiceRestarted(
                this,
                "Foreground service initialized",
                SecurityEventSeverity.INFO
            )
        }

        detector = ForegroundAppDetector(applicationContext)
        inputMethodManager = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        keyguardManager = getSystemService(KeyguardManager::class.java)
        powerManager = getSystemService(PowerManager::class.java)
        displayManager = getSystemService(DisplayManager::class.java)
        screenOffOrLocked = isScreenOffOrLockedForMode(repository.isAggressiveModeEnabled())
        protectionEnabled = repository.isProtectionEnabled()

        val modeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == AppRepository.KEY_AGGRESSIVE_MODE) {
                mainHandler.post {
                    val systemWide = repository.isAggressiveModeEnabled()
                    screenOffOrLocked = isScreenOffOrLockedForMode(systemWide)
                    if (protectionEnabled && runtimeState == ProtectionRuntimeState.ACTIVE) {
                        transientEvalUntilElapsedMs =
                            SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS
                        scheduleEventDrivenEvaluation("MODE_PREF_CHANGED", immediate = true)
                    } else {
                        hideAllOverlaysAndResetSession()
                    }
                }
            }
        }
        modePrefsListener = modeListener
        repository.registerModeChangeListener(modeListener)

        runCatching { refreshEnabledImePackages() }
            .onFailure { Log.w(TAG, "Unable to refresh IME package list on create", it) }
        runCatching { registerSystemDialogsReceiver() }
            .onFailure { Log.w(TAG, "Unable to register system dialogs receiver", it) }
        runCatching { registerScreenStateReceiver() }
            .onFailure { Log.w(TAG, "Unable to register screen state receiver", it) }
        runCatching { registerWindowStateReceiver() }
            .onFailure { Log.w(TAG, "Unable to register window state receiver", it) }
        runCatching { registerAccessibilitySettingsObserver() }
            .onFailure { Log.w(TAG, "Unable to register accessibility settings observer", it) }
        runCatching { createNotificationChannel() }
            .onFailure { Log.w(TAG, "Unable to create notification channel", it) }

        evaluateAndApplyHealthState("SERVICE_CREATE", notifyChange = false, notifyForeground = false)
        ProcessDiagnosticsTracker.recordHeartbeat(
            context = applicationContext,
            protectionEnabled = protectionEnabled,
            runtimeStateName = runtimeState.name,
            forceImmediate = true
        )

        UpdateNotificationManager.check(this)
        mainHandler.postDelayed(updateCheckRunnable, UPDATE_CHECK_INTERVAL_MS)
        if (protectionEnabled) {
            schedulePeriodicHealthCheck()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            repository.setUserStoppedService(true)
            setProtectionEnabledInternal(false, forceCleanShutdown = true)
            ProtectionAlertManager.cancelAllAlerts(this)
            ProtectionHealthWorker.cancel(this)
            cancelWatchdog(this)
            stopSelf()
            return START_NOT_STICKY
        }

        val startResult = runCatching {
            when (intent?.action) {
                ACTION_REPOST_NOTIFICATION -> {
                    protectionEnabled = repository.isProtectionEnabled()
                    evaluateAndApplyHealthState("REPOST_NOTIFICATION", notifyChange = false, notifyForeground = false)
                    updateForegroundNotification()
                    repository.setServiceEnabled(true)
                    return@runCatching START_STICKY
                }

                ACTION_TOGGLE_PROTECTION -> {
                    repository.setUserStoppedService(false)
                    setProtectionEnabledInternal(!repository.isProtectionEnabled())
                }

                ACTION_SET_PROTECTION -> {
                    repository.setUserStoppedService(false)
                    val enabled = intent.getBooleanExtra(EXTRA_PROTECTION_ENABLED, true)
                    setProtectionEnabledInternal(enabled)
                }

                ACTION_RECOVER_SERVICE -> {
                    repository.setUserStoppedService(false)
                    val reason = intent.getStringExtra(EXTRA_RECOVERY_REASON) ?: "Watchdog self-recovery"
                    Log.i(TAG, "Recovering service: $reason")
                    WatchdogRecoveryManager.markHeartbeat()
                    recoveryErrorReason = null
                    setProtectionEnabledInternal(true)
                }

                else -> {
                    protectionEnabled = repository.isProtectionEnabled()
                }
            }

            val currentState = evaluateAndApplyHealthState(
                "START_COMMAND",
                notifyChange = true,
                notifyForeground = false
            )
            if (protectionEnabled &&
                currentState != ProtectionRuntimeState.ACTIVE &&
                SecureAccessibilityService.isServiceConnected() &&
                !recoveryInProgress
            ) {
                recoverAfterAccessibilityReconnect("START_COMMAND_RECOVERY")
            }

            updateForegroundNotification()
            repository.setServiceEnabled(true)

            if (protectionEnabled) {
                scheduleWatchdog(this)
                ProtectionHealthWorker.schedule(this)
                schedulePeriodicHealthCheck()
                transientEvalUntilElapsedMs =
                    SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS
                scheduleEventDrivenEvaluation("START_COMMAND", immediate = true)
            } else {
                cancelWatchdog(this)
                ProtectionHealthWorker.cancel(this)
                cancelPeriodicHealthCheck()
            }

            START_STICKY
        }.getOrElse { throwable ->
            Log.e(TAG, "onStartCommand failed", throwable)
            repository.setServiceEnabled(false)
            stopSelf()
            START_NOT_STICKY
        }

        return startResult
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.e(TAG, "Foreground service timeout triggered by OS (fgsType=$fgsType)")
        SecurityLogger.logProtectionUnavailable(
            this,
            "Android system foreground service timeout (fgsType=$fgsType)"
        )
        ProcessDiagnosticsTracker.recordHeartbeat(
            context = applicationContext,
            protectionEnabled = repository.isProtectionEnabled(),
            runtimeStateName = "FGS_TIMEOUT",
            forceImmediate = true
        )
        val localizedContext = LocaleHelper.localizedContext(this)
        ProtectionAlertManager.showImmediateInterruptionAlert(
            context = this,
            title = localizedContext.getString(R.string.alert_protection_interrupted_title),
            details = localizedContext.getString(R.string.alert_fgs_timeout_details),
            includeAccessibilityAction = false
        )
        hideAllOverlaysAndResetSession()
        stopSelf(startId)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (PermissionUtils.hasNotificationPermission(this)) {
            updateForegroundNotification()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activeInstance === this) {
            activeInstance = null
        }

        mainHandler.removeCallbacks(transitionEvalRunnable)
        mainHandler.removeCallbacks(secureTeardownRunnable)
        mainHandler.removeCallbacks(periodicHealthCheckRunnable)
        mainHandler.removeCallbacks(updateCheckRunnable)
        runCatching { unregisterReceiver(systemDialogsReceiver) }
        runCatching { unregisterReceiver(screenStateReceiver) }
        runCatching { unregisterReceiver(windowStateReceiver) }
        runCatching { unregisterAccessibilitySettingsObserver() }
        modePrefsListener?.let { listener ->
            runCatching { repository.unregisterModeChangeListener(listener) }
        }
        modePrefsListener = null

        hideAllOverlaysAndResetSession()

        if (repository.isProtectionEnabled() && !repository.isUserStoppedService()) {
            ProcessDiagnosticsTracker.recordHeartbeat(
                context = applicationContext,
                protectionEnabled = true,
                runtimeStateName = runtimeState.name,
                forceImmediate = true
            )
            scheduleWatchdog(this)
        } else {
            cancelWatchdog(this)
            ProcessDiagnosticsTracker.markCleanShutdown(this)
        }
        repository.setServiceEnabled(false)
        currentRuntimeState = ProtectionRuntimeState.INACTIVE
        currentAccessibilityStatus = AccessibilityStatus.DISABLED_IN_SETTINGS
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (repository.isProtectionEnabled() && !repository.isUserStoppedService()) {
            ProcessDiagnosticsTracker.recordHeartbeat(
                context = applicationContext,
                protectionEnabled = true,
                runtimeStateName = runtimeState.name,
                forceImmediate = true
            )
            scheduleWatchdog(this)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleWindowStateTransition(pkg: String?, cls: String?, source: String) {
        if (pkg.isNullOrBlank()) return
        if (pkg == packageName || isImeForegroundPackage(pkg)) {
            return
        }

        detector.updateFromAccessibility(pkg, cls)

        if (runtimeState != ProtectionRuntimeState.ACTIVE) return

        if (detector.isRecentsVisible(pkg, cls) &&
            protectionEnabled &&
            repository.getProtectedPackages().isNotEmpty()
        ) {
            forceRecentsMaskUntilElapsedMs =
                SystemClock.elapsedRealtime() + RECENTS_SIGNAL_GRACE_MS
        }
        transientEvalUntilElapsedMs =
            SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS

        Log.d(TAG, "Window transition from $source: pkg=$pkg, cls=$cls")
        scheduleEventDrivenEvaluation(source, immediate = true)
    }

    private fun handleWindowsChangedSignal() {
        if (!protectionEnabled || runtimeState != ProtectionRuntimeState.ACTIVE) return
        transientEvalUntilElapsedMs =
            SystemClock.elapsedRealtime() + WINDOWS_CHANGED_FOLLOW_UP_WINDOW_MS
        scheduleEventDrivenEvaluation("WINDOWS_CHANGED", immediate = true)
    }

    private fun scheduleEventDrivenEvaluation(source: String, immediate: Boolean) {
        Log.v(TAG, "Scheduling event-driven evaluation [$source] immediate=$immediate")
        mainHandler.removeCallbacks(transitionEvalRunnable)
        if (immediate) {
            mainHandler.post(transitionEvalRunnable)
        } else {
            mainHandler.postDelayed(transitionEvalRunnable, TRANSITION_FOLLOW_UP_INTERVAL_MS)
        }
    }

    private fun schedulePeriodicHealthCheck() {
        mainHandler.removeCallbacks(periodicHealthCheckRunnable)
        mainHandler.postDelayed(periodicHealthCheckRunnable, HEALTH_CHECK_INTERVAL_MS)
    }

    private fun cancelPeriodicHealthCheck() {
        mainHandler.removeCallbacks(periodicHealthCheckRunnable)
    }

    private fun evaluateProtectionNow(eventSource: String = "EVENT"): Boolean {
        protectionEnabled = repository.isProtectionEnabled()

        if (!protectionEnabled) {
            if (runtimeState != ProtectionRuntimeState.INACTIVE) {
                evaluateAndApplyHealthState(eventSource)
            } else {
                hideAllOverlaysAndResetSession()
            }
            return false
        }

        if (!SecureAccessibilityService.isServiceHealthy()) {
            evaluateAndApplyHealthState(eventSource)
            hideAllOverlaysAndResetSession()
            return false
        }

        val healthSnapshot = buildCurrentHealthSnapshot()
        if (ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = healthSnapshot,
                currentRuntimeState = runtimeState,
                currentConnectionGeneration = SecureAccessibilityService.connectionGeneration,
                lastRecoveredGeneration = lastRecoveredConnectionGeneration
            )
        ) {
            recoverAfterAccessibilityReconnect("EVENT_DETECTED_RECONNECT")
            return false
        }

        if (runtimeState != ProtectionRuntimeState.ACTIVE) {
            hideAllOverlaysAndResetSession()
            return false
        }

        val fullSystemProtectionEnabled = repository.isAggressiveModeEnabled()
        if (isScreenOffOrLockedForMode(fullSystemProtectionEnabled)) {
            screenOffOrLocked = true
            multiWindowSlowTickActive = false
            cancelDelayedTeardown()
            hideSecureOverlay()
            hideWatermark()
            resetRuntimeOverlaySessionState()
            return false
        }
        screenOffOrLocked = false

        val nowElapsedMs = SystemClock.elapsedRealtime()
        val snapshot = detector.getForegroundSnapshot()
        val currentForeground = snapshot.packageName
        val currentClass = snapshot.className
        val protectedPackages = repository.getProtectedPackages()

        val isProtectedAppForeground = !currentForeground.isNullOrBlank() &&
            currentForeground in protectedPackages &&
            currentForeground != packageName

        if (currentForeground != lastForegroundPackage) {
            Log.d(
                TAG,
                "Foreground app changed: $lastForegroundPackage -> $currentForeground " +
                    "(class=$currentClass, protected=$protectedPackages, enabled=$protectionEnabled)"
            )
            transientEvalUntilElapsedMs = nowElapsedMs + TRANSITION_WINDOW_MS

            if (currentlyActiveProtectedPackage != null && currentForeground != currentlyActiveProtectedPackage) {
                val isIme = isImeForegroundPackage(currentForeground)
                val isRecents = detector.isRecentsVisible(currentForeground, currentClass)
                val isSystemUi = detector.isSystemUiPackage(currentForeground)
                if (!isIme && !isRecents && !isSystemUi) {
                    SecurityLogger.logAppExited(this, currentlyActiveProtectedPackage!!)
                    currentlyActiveProtectedPackage = null
                }
            }

            if (isProtectedAppForeground) {
                SecurityLogger.logAppEntered(this, currentForeground!!)
                currentlyActiveProtectedPackage = currentForeground
            }

            lastForegroundPackage = currentForeground
        }

        val shouldBypassSystemWideProtection = fullSystemProtectionEnabled &&
            shouldBypassSystemWideProtection()

        val evaluation = ProtectionSessionEvaluator.evaluate(
            nowElapsedMs = nowElapsedMs,
            currentForeground = currentForeground,
            protectedPackages = protectedPackages,
            servicePackageName = packageName,
            fullSystemProtectionEnabled = fullSystemProtectionEnabled,
            shouldBypassSystemWideProtection = shouldBypassSystemWideProtection,
            isImeForeground = isImeForegroundPackage(currentForeground),
            isRecentsDetected = detector.isRecentsVisible(currentForeground, currentClass),
            isLauncherPackage = detector.isLauncherPackage(currentForeground),
            isLauncherHomeWorkspace = detector.isLauncherHomeWorkspace(currentForeground, currentClass),
            isSystemUiPackage = detector.isSystemUiPackage(currentForeground),
            currentState = ProtectionSessionEvaluator.EvaluationState(
                protectedSessionActive = protectedSessionActive,
                sessionExitCandidateSinceElapsedMs = sessionExitCandidateSinceElapsedMs,
                forceRecentsMaskUntilElapsedMs = forceRecentsMaskUntilElapsedMs,
                isRecentsOverrideActive = isRecentsOverrideActive,
                lastRecentsActiveElapsedMs = lastRecentsActiveElapsedMs
            ),
            currentSecureMode = currentSecureMode,
            sessionExitConfirmMs = SESSION_EXIT_CONFIRM_MS
        )

        Log.d(
            TAG,
            "TRANSITION_EVAL: src=$eventSource, pkg=$currentForeground, cls=$currentClass, " +
                "override=[$isRecentsOverrideActive -> ${evaluation.updatedState.isRecentsOverrideActive}], " +
                "session=[$protectedSessionActive -> ${evaluation.updatedState.protectedSessionActive}], " +
                "targetMode=${evaluation.targetMode}, teardown=${evaluation.shouldTeardownImmediately}, " +
                "secureActive=$secureActive"
        )

        protectedSessionActive = evaluation.updatedState.protectedSessionActive
        sessionExitCandidateSinceElapsedMs = evaluation.updatedState.sessionExitCandidateSinceElapsedMs
        forceRecentsMaskUntilElapsedMs = evaluation.updatedState.forceRecentsMaskUntilElapsedMs
        isRecentsOverrideActive = evaluation.updatedState.isRecentsOverrideActive
        lastRecentsActiveElapsedMs = evaluation.updatedState.lastRecentsActiveElapsedMs

        val service = SecureAccessibilityService.instance
        val accessibilityReady = service?.isReadyForOverlay() == true
        val multiWindowInfo = service?.getMultiWindowInfo()
        val multiWindowProtected = evaluation.targetMode == null &&
            accessibilityReady &&
            multiWindowInfo?.isMultiWindowOrPip == true &&
            detector.isProtectedPackageVisibleInMultiWindow(protectedPackages)
        multiWindowSlowTickActive = multiWindowProtected

        val targetMode = if (evaluation.targetMode != null) {
            evaluation.targetMode
        } else if (multiWindowProtected) {
            SecureOverlayManager.Mode.TRANSPARENT
        } else {
            null
        }

        if (accessibilityReady && targetMode != null) {
            cancelDelayedTeardown()
            if (secureActive && service != null && !service.isOverlayHealthy(targetMode)) {
                Log.w(TAG, "Secure overlay failed runtime integrity check; rebuilding overlay")
                SecurityLogger.log(
                    this,
                    SecurityEvent(
                        eventType = SecurityEventType.PROTECTION_UNAVAILABLE,
                        severity = SecurityEventSeverity.WARNING,
                        title = "Overlay Integrity Self-Heal",
                        details = "Detected detached or degraded secure window; rebuilding overlay automatically"
                    )
                )
                service.cleanupOverlays()
            }
            val shown = showSecureOverlay(targetMode)
            if (shown) {
                secureActive = true
                overlaySelfHealAttempts = 0
            } else {
                overlaySelfHealAttempts += 1
                if (overlaySelfHealAttempts >= MAX_OVERLAY_SELF_HEAL_ATTEMPTS) {
                    handleOverlayAttachFailure("Failed to attach trusted accessibility overlay after retries")
                } else {
                    service?.cleanupOverlays()
                    val retryShown = showSecureOverlay(targetMode)
                    if (retryShown) {
                        secureActive = true
                        overlaySelfHealAttempts = 0
                    } else {
                        handleOverlayAttachFailure("Failed to attach trusted accessibility overlay")
                    }
                }
                return false
            }
        } else if (!accessibilityReady || shouldBypassSystemWideProtection) {
            cancelDelayedTeardown()
            hideSecureOverlay()
            secureActive = false
            currentSecureMode = null
            protectedSessionActive = false
            isRecentsOverrideActive = false
            lastRecentsActiveElapsedMs = 0L
            sessionExitCandidateSinceElapsedMs = 0L
        } else if (secureActive) {
            if (evaluation.shouldTeardownImmediately) {
                cancelDelayedTeardown()
                hideSecureOverlay()
                secureActive = false
                currentSecureMode = null
            } else {
                scheduleDelayedTeardown()
            }
        }

        handleWatermarkIfNeeded()

        // Only continue follow-up ticks during active transitions OR slower 400ms tick
        // exclusively while a protected app is visible inside multi-window/PiP.
        return multiWindowProtected ||
            teardownScheduled ||
            isRecentsOverrideActive ||
            sessionExitCandidateSinceElapsedMs > 0L ||
            isTransientEvalWindowActive()
    }

    private fun setProtectionEnabledInternal(
        enabled: Boolean,
        forceCleanShutdown: Boolean = false
    ) {
        val prevEnabled = protectionEnabled
        protectionEnabled = enabled
        repository.setProtectionEnabled(enabled)

        if (enabled) {
            repository.setUserStoppedService(false)
            recoveryErrorReason = null
            overlaySelfHealAttempts = 0
            ProtectionAlertManager.cancelAllAlerts(this)
            if (!prevEnabled) {
                SecurityLogger.logProtectionEnabled(this, "Protection activated")
            }
            val newState = evaluateAndApplyHealthState(
                "USER_ENABLED",
                notifyChange = true,
                notifyForeground = false
            )
            if (newState != ProtectionRuntimeState.ACTIVE &&
                ProtectionHealthStateMachine.shouldTriggerRecovery(
                    snapshot = buildCurrentHealthSnapshot(),
                    currentRuntimeState = newState,
                    currentConnectionGeneration = SecureAccessibilityService.connectionGeneration,
                    lastRecoveredGeneration = lastRecoveredConnectionGeneration
                )
            ) {
                recoverAfterAccessibilityReconnect("USER_ENABLED_RECOVERY")
            }
            ProtectionHealthWorker.schedule(this)
            scheduleWatchdog(this)
            schedulePeriodicHealthCheck()
            ProcessDiagnosticsTracker.recordHeartbeat(
                context = applicationContext,
                protectionEnabled = true,
                runtimeStateName = runtimeState.name,
                forceImmediate = true
            )
            transientEvalUntilElapsedMs =
                SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS
            scheduleEventDrivenEvaluation("USER_ENABLED", immediate = true)
        } else {
            recoveryInProgress = false
            recoveryErrorReason = null
            lastRecoveredConnectionGeneration = 0L
            overlaySelfHealAttempts = 0
            ProtectionAlertManager.cancelAllAlerts(this)
            ProtectionHealthWorker.cancel(this)
            cancelWatchdog(this)
            cancelPeriodicHealthCheck()
            mainHandler.removeCallbacks(transitionEvalRunnable)
            if (prevEnabled) {
                SecurityLogger.logProtectionDisabled(
                    this,
                    if (forceCleanShutdown) "Service stopped by user" else "Protection paused / deactivated"
                )
            }
            hideAllOverlaysAndResetSession()
            ProcessDiagnosticsTracker.markCleanShutdown(this)
            evaluateAndApplyHealthState(
                if (forceCleanShutdown) "USER_STOPPED_SERVICE" else "USER_DISABLED",
                notifyChange = true,
                notifyForeground = false
            )
        }

        updateForegroundNotification()
        notifyProtectionStateChanged(enabled)
    }

    private fun handleAccessibilityConnectedEvent() {
        Log.i(TAG, "Accessibility service connected callback received (gen=${SecureAccessibilityService.connectionGeneration})")
        if (runtimeState == ProtectionRuntimeState.ACTIVE &&
            lastRecoveredConnectionGeneration == SecureAccessibilityService.connectionGeneration &&
            SecureAccessibilityService.isServiceHealthy()
        ) {
            return
        }

        recoveryErrorReason = null
        overlaySelfHealAttempts = 0
        val snapshot = buildCurrentHealthSnapshot()
        if (!snapshot.protectionEnabled) {
            hideAllOverlaysAndResetSession()
            evaluateAndApplyHealthState("ACCESSIBILITY_CONNECTED_INACTIVE")
            return
        }

        if (ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = snapshot,
                currentRuntimeState = runtimeState,
                currentConnectionGeneration = SecureAccessibilityService.connectionGeneration,
                lastRecoveredGeneration = lastRecoveredConnectionGeneration
            )
        ) {
            recoverAfterAccessibilityReconnect("ACCESSIBILITY_SERVICE_CONNECTED")
        } else {
            evaluateAndApplyHealthState("ACCESSIBILITY_CONNECTED_AWAITING_READY")
        }
    }

    private fun handleAccessibilityDisconnectedEvent() {
        if (SecureAccessibilityService.isServiceConnected()) {
            Log.d(TAG, "Ignoring stale disconnect callback while newer instance is connected")
            return
        }
        Log.i(TAG, "Accessibility service disconnected callback received")
        recoveryInProgress = false
        recoveryErrorReason = null
        lastRecoveredConnectionGeneration = 0L
        hideAllOverlaysAndResetSession()
        val updatedState = evaluateAndApplyHealthState("ACCESSIBILITY_DISCONNECTED")
        if (protectionEnabled && updatedState != ProtectionRuntimeState.ACTIVE) {
            val localizedContext = LocaleHelper.localizedContext(this)
            tryAutoReenableAndScheduleAlert(
                title = localizedContext.getString(R.string.alert_accessibility_disconnected_title),
                details = localizedContext.getString(R.string.alert_accessibility_disconnected_details)
            )
        }
    }

    private fun handleAccessibilityInterruptedEvent() {
        Log.w(TAG, "Accessibility interrupt callback received; re-verifying health")
        checkHealthAndPermissions("ACCESSIBILITY_INTERRUPTED")
        if (protectionEnabled && runtimeState == ProtectionRuntimeState.ACTIVE) {
            scheduleEventDrivenEvaluation("ACCESSIBILITY_INTERRUPTED", immediate = true)
        }
    }

    private fun handleAccessibilitySettingsChanged() {
        val snapshot = buildCurrentHealthSnapshot()
        val currentGen = SecureAccessibilityService.connectionGeneration

        if (runtimeState == ProtectionRuntimeState.ACTIVE &&
            snapshot.protectionEnabled &&
            snapshot.accessibilityEnabledInSettings &&
            snapshot.accessibilityConnected &&
            snapshot.accessibilityRunningInSystem &&
            snapshot.accessibilityInitializedHealthy &&
            lastRecoveredConnectionGeneration == currentGen
        ) {
            return
        }

        if (snapshot.protectionEnabled && !snapshot.accessibilityEnabledInSettings) {
            val localizedContext = LocaleHelper.localizedContext(this)
            tryAutoReenableAndScheduleAlert(
                title = localizedContext.getString(R.string.alert_accessibility_disabled_title),
                details = localizedContext.getString(R.string.alert_accessibility_disabled_details)
            )
        }

        val updatedState = evaluateAndApplyHealthState("SETTINGS_OBSERVER")
        if (ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = snapshot,
                currentRuntimeState = updatedState,
                currentConnectionGeneration = currentGen,
                lastRecoveredGeneration = lastRecoveredConnectionGeneration
            )
        ) {
            recoverAfterAccessibilityReconnect("SETTINGS_OBSERVER_RECOVER")
        }
    }

    private fun tryAutoReenableAndScheduleAlert(title: String, details: String) {
        if (!protectionEnabled || repository.isUserStoppedService()) return

        if (repository.isAutoReenableAccessibilityEnabled()) {
            val result = AccessibilityAutoReenableHelper.tryAutoReenable(
                context = applicationContext,
                expectedByProtection = true,
                userEnabledFeature = true,
                suppressedByAppToggle = appInitiatedAccessibilityToggle
            )
            if (result == AutoReenableResult.REENABLED) {
                return
            }
        }

        ProtectionAlertManager.scheduleDebouncedInterruptionAlert(
            context = applicationContext,
            title = title,
            details = details,
            userInitiatedChange = appInitiatedAccessibilityToggle,
            includeAccessibilityAction = true
        )
    }

    private fun handleAccessibilityInitFailedEvent(reason: String) {
        Log.e(TAG, "Accessibility service initialization failed: $reason")
        recoveryInProgress = false
        recoveryErrorReason = reason
        hideAllOverlaysAndResetSession()
        evaluateAndApplyHealthState("ACCESSIBILITY_INIT_FAILED")
        val localizedContext = LocaleHelper.localizedContext(this)
        ProtectionAlertManager.scheduleDebouncedInterruptionAlert(
            context = applicationContext,
            title = localizedContext.getString(R.string.alert_protection_interrupted_title),
            details = reason,
            includeAccessibilityAction = true
        )
    }

    private fun handleOverlayAttachFailure(reason: String) {
        Log.e(TAG, reason)
        recoveryInProgress = false
        recoveryErrorReason = reason
        hideAllOverlaysAndResetSession()
        evaluateAndApplyHealthState("OVERLAY_ATTACH_FAILED")
        val localizedContext = LocaleHelper.localizedContext(this)
        ProtectionAlertManager.showImmediateInterruptionAlert(
            context = applicationContext,
            title = localizedContext.getString(R.string.alert_protection_interrupted_title),
            details = reason,
            includeAccessibilityAction = true
        )
    }

    private fun recoverAfterAccessibilityReconnect(trigger: String) {
        if (recoveryInProgress) return

        val initialSnapshot = buildCurrentHealthSnapshot()
        val targetGeneration = SecureAccessibilityService.connectionGeneration
        if (!ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = initialSnapshot,
                currentRuntimeState = runtimeState,
                currentConnectionGeneration = targetGeneration,
                lastRecoveredGeneration = lastRecoveredConnectionGeneration
            )
        ) {
            evaluateAndApplyHealthState("RECOVERY_SKIPPED:$trigger")
            return
        }

        recoveryInProgress = true
        recoveryErrorReason = null
        evaluateAndApplyHealthState("RECOVERY_START:$trigger")

        val result = runCatching {
            val service = SecureAccessibilityService.instance
            check(service != null && SecureAccessibilityService.isServiceConnected()) {
                "Accessibility service is not connected"
            }
            check(service.isReadyForOverlay()) {
                SecureAccessibilityService.lastInitError ?: "Accessibility overlay managers are not ready"
            }

            hideAllOverlaysAndResetSession()
            service.cleanupOverlays()
            detector.resetLastConfirmedSnapshot()

            protectionEnabled = repository.isProtectionEnabled()
            check(protectionEnabled) { "Protection disabled during recovery" }
            check(PermissionUtils.isAccessibilityServiceEnabled(this, SecureAccessibilityService::class.java)) {
                "Accessibility setting is disabled"
            }
            runCatching { refreshEnabledImePackages() }
            runCatching { detector.updateLauncherPackages() }

            recoveryInProgress = false
            val evaluatedState = evaluateAndApplyHealthState("RECOVERY_VERIFIED")
            if (evaluatedState == ProtectionRuntimeState.ACTIVE) {
                lastRecoveredConnectionGeneration = SecureAccessibilityService.connectionGeneration
                overlaySelfHealAttempts = 0
                ProtectionAlertManager.cancelAllAlerts(this)
                transientEvalUntilElapsedMs =
                    SystemClock.elapsedRealtime() + TRANSITION_WINDOW_MS
                evaluateProtectionNow("ACCESSIBILITY_RECOVERED")
                scheduleEventDrivenEvaluation("ACCESSIBILITY_RECOVERED", immediate = false)
            }
        }

        result.onFailure { throwable ->
            val reason = throwable.message ?: throwable.javaClass.simpleName
            Log.e(TAG, "Recovery sequence failed ($trigger): $reason", throwable)
            recoveryInProgress = false
            recoveryErrorReason = reason
            hideAllOverlaysAndResetSession()
            evaluateAndApplyHealthState("RECOVERY_FAILED")
        }
    }

    private fun checkHealthAndPermissions(trigger: String) {
        val newState = evaluateAndApplyHealthState(trigger)

        if (ProtectionHealthStateMachine.shouldTriggerRecovery(
                snapshot = buildCurrentHealthSnapshot(),
                currentRuntimeState = newState,
                currentConnectionGeneration = SecureAccessibilityService.connectionGeneration,
                lastRecoveredGeneration = lastRecoveredConnectionGeneration
            )
        ) {
            recoverAfterAccessibilityReconnect("HEALTH_CHECK_RECOVER")
        }
    }

    private fun buildCurrentHealthSnapshot(): ProtectionHealthSnapshot {
        protectionEnabled = repository.isProtectionEnabled()
        val usageGranted = PermissionUtils.hasUsageStatsPermission(this)
        val a11yEnabledInSettings = PermissionUtils.isAccessibilityServiceEnabled(
            this,
            SecureAccessibilityService::class.java
        )
        val a11yConnected = SecureAccessibilityService.isServiceConnected()
        val a11yHealthy = SecureAccessibilityService.isServiceHealthy()
        val pastConnectGrace = a11yConnected &&
            (SystemClock.elapsedRealtime() - SecureAccessibilityService.connectedElapsedMs) > A11Y_MANAGER_GRACE_MS
        val a11yRunningInSystem = if (pastConnectGrace) {
            PermissionUtils.isAccessibilityServiceRunningInSystem(
                this,
                SecureAccessibilityService::class.java
            )
        } else {
            true
        }
        val effectiveError = recoveryErrorReason ?: SecureAccessibilityService.lastInitError
        return ProtectionHealthSnapshot(
            protectionEnabled = protectionEnabled,
            usageAccessGranted = usageGranted,
            accessibilityEnabledInSettings = a11yEnabledInSettings,
            accessibilityConnected = a11yConnected,
            accessibilityInitializedHealthy = a11yHealthy,
            recoveryInProgress = recoveryInProgress,
            recoveryErrorReason = effectiveError,
            accessibilityRunningInSystem = a11yRunningInSystem
        )
    }

    private fun evaluateAndApplyHealthState(
        trigger: String,
        notifyChange: Boolean = true,
        notifyForeground: Boolean = true
    ): ProtectionRuntimeState {
        val snapshot = buildCurrentHealthSnapshot()

        if (snapshot.protectionEnabled) {
            logPermissionDeltas(
                snapshot.usageAccessGranted,
                snapshot.accessibilityEnabledInSettings,
                snapshot.accessibilityConnected && snapshot.accessibilityRunningInSystem
            )
        }

        val evaluation = ProtectionHealthStateMachine.evaluate(snapshot)

        val previousState = runtimeState
        val previousA11yStatus = accessibilityStatus
        runtimeState = evaluation.runtimeState
        accessibilityStatus = evaluation.accessibilityStatus
        currentRuntimeState = runtimeState
        currentAccessibilityStatus = accessibilityStatus

        if (evaluation.shouldTearDownAllOverlays) {
            hideAllOverlaysAndResetSession()
        }

        if (runtimeState == ProtectionRuntimeState.ACTIVE) {
            ProtectionAlertManager.cancelAllAlerts(this)
        }

        if (previousState != runtimeState || previousA11yStatus != accessibilityStatus) {
            Log.i(
                TAG,
                "State transition [$trigger]: runtime=$previousState -> $runtimeState, " +
                    "a11y=$previousA11yStatus -> $accessibilityStatus, protectionEnabled=$protectionEnabled"
            )
            logRuntimeStateTransition(
                previousState,
                runtimeState,
                snapshot.recoveryErrorReason,
                snapshot.usageAccessGranted
            )
            ProcessDiagnosticsTracker.recordHeartbeat(
                context = applicationContext,
                protectionEnabled = protectionEnabled,
                runtimeStateName = runtimeState.name,
                forceImmediate = true
            )
            if (notifyForeground) {
                updateForegroundNotification()
            }
            if (notifyChange) {
                notifyProtectionStateChanged(protectionEnabled)
            }
        }

        return runtimeState
    }

    private fun registerAccessibilitySettingsObserver() {
        if (accessibilitySettingsObserver != null) return
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                handleAccessibilitySettingsChanged()
            }
        }
        val uri = Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        contentResolver.registerContentObserver(uri, false, observer)
        accessibilitySettingsObserver = observer
    }

    private fun unregisterAccessibilitySettingsObserver() {
        val observer = accessibilitySettingsObserver ?: return
        contentResolver.unregisterContentObserver(observer)
        accessibilitySettingsObserver = null
    }

    private fun logPermissionDeltas(
        usageGranted: Boolean,
        a11yEnabledInSettings: Boolean,
        a11yConnected: Boolean
    ) {
        if (lastUsageGranted == true && !usageGranted) {
            SecurityLogger.logPermissionRevoked(this, "Usage Access", "Usage access permission was revoked")
        } else if (lastUsageGranted == false && usageGranted) {
            SecurityLogger.logPermissionRestored(this, "Usage Access")
        }
        lastUsageGranted = usageGranted

        val a11yActiveNow = a11yEnabledInSettings && a11yConnected
        val prevA11yActive = if (lastAccessibilitySettingsEnabled != null && lastAccessibilityConnected != null) {
            lastAccessibilitySettingsEnabled == true && lastAccessibilityConnected == true
        } else {
            null
        }

        if (prevA11yActive == true && !a11yActiveNow) {
            val detail = if (!a11yEnabledInSettings) {
                "SecureScreen accessibility service was turned off"
            } else {
                "SecureScreen accessibility service disconnected or unbound by OS"
            }
            SecurityLogger.logPermissionRevoked(this, "Accessibility Service", detail)
        } else if (prevA11yActive == false && a11yActiveNow) {
            SecurityLogger.logPermissionRestored(this, "Accessibility Service")
        }

        lastAccessibilitySettingsEnabled = a11yEnabledInSettings
        lastAccessibilityConnected = a11yConnected
    }

    private fun logRuntimeStateTransition(
        previous: ProtectionRuntimeState,
        current: ProtectionRuntimeState,
        errorReason: String?,
        usageGranted: Boolean
    ) {
        if (previous == current) return

        when (current) {
            ProtectionRuntimeState.PAUSED_ACCESSIBILITY -> {
                SecurityLogger.logProtectionUnavailable(
                    this,
                    "Protection paused: Accessibility service disconnected. Configuration preserved."
                )
            }

            ProtectionRuntimeState.PAUSED_PERMISSIONS -> {
                val missing = if (!usageGranted) "Usage Access" else "Required permissions"
                SecurityLogger.logProtectionUnavailable(
                    this,
                    "Protection paused due to missing permission(s): $missing"
                )
            }

            ProtectionRuntimeState.ERROR -> {
                SecurityLogger.logProtectionUnavailable(
                    this,
                    "Protection error: ${errorReason ?: "Accessibility recovery failed"}"
                )
            }

            ProtectionRuntimeState.ACTIVE -> {
                if (previous == ProtectionRuntimeState.PAUSED_ACCESSIBILITY ||
                    previous == ProtectionRuntimeState.PAUSED_PERMISSIONS ||
                    previous == ProtectionRuntimeState.RECOVERING ||
                    previous == ProtectionRuntimeState.ERROR
                ) {
                    SecurityLogger.logProtectionRestored(
                        this,
                        "Accessibility connected and verified. Protection resumed."
                    )
                }
            }

            else -> Unit
        }
    }

    private fun notifyProtectionStateChanged(enabled: Boolean) {
        val intent = Intent(ACTION_PROTECTION_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_PROTECTION_ENABLED, enabled)
            putExtra(EXTRA_RUNTIME_STATE, runtimeState.name)
            putExtra(EXTRA_ACCESSIBILITY_STATUS, accessibilityStatus.name)
        }
        sendBroadcast(intent)
    }

    private fun scheduleDelayedTeardown() {
        if (teardownScheduled) return

        teardownScheduled = true
        mainHandler.postDelayed(secureTeardownRunnable, SECURE_TEARDOWN_DELAY_MS)
    }

    private fun cancelDelayedTeardown() {
        if (!teardownScheduled) return

        mainHandler.removeCallbacks(secureTeardownRunnable)
        teardownScheduled = false
    }

    private fun isTransientEvalWindowActive(): Boolean {
        return SystemClock.elapsedRealtime() < transientEvalUntilElapsedMs
    }

    @Suppress("DEPRECATION")
    private fun registerSystemDialogsReceiver() {
        val filter = IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemDialogsReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(systemDialogsReceiver, filter)
        }
    }

    private fun registerScreenStateReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenStateReceiver, filter)
        }
    }

    private fun registerWindowStateReceiver() {
        val filter = IntentFilter(SecureAccessibilityService.ACTION_WINDOW_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(windowStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(windowStateReceiver, filter)
        }
    }

    private fun isImeForegroundPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false

        val now = SystemClock.elapsedRealtime()
        if (enabledImePackages.isEmpty() ||
            now - imePackageRefreshElapsedMs > IME_PACKAGE_REFRESH_INTERVAL_MS
        ) {
            refreshEnabledImePackages()
        }

        return packageName in enabledImePackages
    }

    private fun refreshEnabledImePackages() {
        val enabledPackages = runCatching {
            inputMethodManager.enabledInputMethodList
                .map { it.packageName }
        }.getOrDefault(emptyList())

        val defaultImePackage = runCatching {
            val value = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            ).orEmpty()
            value.substringBefore('/')
        }.getOrDefault("")

        enabledImePackages = (enabledPackages + defaultImePackage)
            .filter { it.isNotBlank() }
            .toSet()

        imePackageRefreshElapsedMs = SystemClock.elapsedRealtime()
    }

    private fun handleWatermarkIfNeeded() {
        val watermarkEnabled = repository.isWatermarkEnabled()
        val service = SecureAccessibilityService.instance

        if (runtimeState == ProtectionRuntimeState.ACTIVE &&
            watermarkEnabled &&
            service?.isReadyForOverlay() == true
        ) {
            val shown = service.showWatermark(
                opacityPercent = repository.getWatermarkOpacityPercent(),
                sessionId = repository.getSessionId()
            )
            if (!shown) {
                Log.w(TAG, "Watermark overlay could not attach")
            }
        } else {
            hideWatermark()
        }
    }

    private fun isDeviceInteractiveAwake(): Boolean {
        val displayState = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.state
        return ProtectionSessionEvaluator.isScreenInteractiveAwake(
            isInteractive = powerManager.isInteractive,
            displayState = displayState
        )
    }

    private fun isScreenOffOrLockedForMode(fullSystemProtectionEnabled: Boolean): Boolean {
        return ProtectionSessionEvaluator.shouldTearDownForScreenOrLockState(
            fullSystemProtectionEnabled = fullSystemProtectionEnabled,
            isInteractiveAwake = isDeviceInteractiveAwake(),
            isKeyguardLocked = keyguardManager.isKeyguardLocked
        )
    }

    private fun shouldBypassSystemWideProtection(): Boolean {
        return ProtectionSessionEvaluator.shouldBypassSystemWideProtection(
            fullSystemProtectionEnabled = repository.isAggressiveModeEnabled(),
            isInteractiveAwake = isDeviceInteractiveAwake()
        )
    }

    private fun showSecureOverlay(mode: SecureOverlayManager.Mode): Boolean {
        val service = SecureAccessibilityService.instance
        if (service == null || !service.isReadyForOverlay()) {
            return false
        }
        val shown = service.showSecureOverlay(mode)
        if (shown && currentSecureMode != mode) {
            Log.d(TAG, "Overlay mode transition: $currentSecureMode -> $mode")
            currentSecureMode = mode
        }
        return shown
    }

    private fun hideSecureOverlay() {
        if (currentSecureMode != null) {
            Log.d(TAG, "Overlay mode transition: $currentSecureMode -> null")
            currentSecureMode = null
        }
        SecureAccessibilityService.instance?.hideSecureOverlay()
    }

    private fun hideWatermark() {
        SecureAccessibilityService.instance?.hideWatermark()
    }

    private fun hideAllOverlaysAndResetSession() {
        cancelDelayedTeardown()
        hideSecureOverlay()
        hideWatermark()
        SecureAccessibilityService.hideAllOverlays()
        resetRuntimeOverlaySessionState()
    }

    private fun resetRuntimeOverlaySessionState() {
        secureActive = false
        currentSecureMode = null
        teardownScheduled = false
        multiWindowSlowTickActive = false
        protectedSessionActive = false
        isRecentsOverrideActive = false
        lastRecentsActiveElapsedMs = 0L
        sessionExitCandidateSinceElapsedMs = 0L
    }

    private fun updateForegroundNotification() {
        createNotificationChannel()
        lastNotificationBuildElapsedMs = SystemClock.elapsedRealtime()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val mainIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            100,
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = Intent(this, ForegroundService::class.java).apply {
            action = ACTION_TOGGLE_PROTECTION
        }
        val togglePendingIntent = PendingIntent.getService(
            this,
            102,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val deleteIntent = PendingIntent.getBroadcast(
            this,
            103,
            Intent(this, NotificationDismissedReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val localizedContext = LocaleHelper.localizedContext(this)
        val contentText = when (runtimeState) {
            ProtectionRuntimeState.ACTIVE -> localizedContext.getString(R.string.notification_text_active)
            ProtectionRuntimeState.PAUSED_ACCESSIBILITY ->
                localizedContext.getString(R.string.notification_text_paused_accessibility)
            ProtectionRuntimeState.RECOVERING -> localizedContext.getString(R.string.notification_text_recovering)
            ProtectionRuntimeState.ERROR -> localizedContext.getString(R.string.notification_text_error)
            ProtectionRuntimeState.PAUSED_PERMISSIONS -> localizedContext.getString(R.string.notification_text_interrupted)
            ProtectionRuntimeState.INACTIVE -> localizedContext.getString(R.string.notification_text_paused)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_security)
            .setContentTitle(localizedContext.getString(R.string.notification_title))
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setOngoing(true)
            .setDeleteIntent(deleteIntent)
            .setContentIntent(pendingIntent)
            .addAction(
                R.drawable.ic_security,
                localizedContext.getString(
                    if (protectionEnabled) R.string.notification_action_disable else R.string.notification_action_enable
                ),
                togglePendingIntent
            )
            .addAction(
                R.drawable.ic_security,
                localizedContext.getString(R.string.notification_action_stop_service),
                stopPendingIntent
            )

        if (runtimeState == ProtectionRuntimeState.PAUSED_ACCESSIBILITY ||
            runtimeState == ProtectionRuntimeState.ERROR
        ) {
            val a11yPendingIntent = PendingIntent.getActivity(
                this,
                104,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                R.drawable.ic_security,
                localizedContext.getString(R.string.notification_action_accessibility),
                a11yPendingIntent
            )
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val localizedContext = LocaleHelper.localizedContext(this)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            localizedContext.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "ForegroundService"
        private const val CHANNEL_ID = "secure_screen_service_channel"
        private const val NOTIFICATION_ID = 4511
        private const val WATCHDOG_REQUEST_CODE = 4512
        private const val HEALTH_CHECK_INTERVAL_MS = 60_000L
        private const val TRANSITION_FOLLOW_UP_INTERVAL_MS = 150L
        private const val MULTI_WINDOW_SLOW_TICK_INTERVAL_MS = 400L
        private const val TRANSITION_WINDOW_MS = 1_200L
        private const val WINDOWS_CHANGED_FOLLOW_UP_WINDOW_MS = 400L
        private const val SECURE_TEARDOWN_DELAY_MS = 500L
        private const val RECENTS_SIGNAL_GRACE_MS = 1_500L
        private const val IME_PACKAGE_REFRESH_INTERVAL_MS = 10_000L
        private const val SESSION_EXIT_CONFIRM_MS = 1_500L
        private const val A11Y_MANAGER_GRACE_MS = 2_000L
        private const val MAX_OVERLAY_SELF_HEAL_ATTEMPTS = 2
        private const val UPDATE_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

        private const val SYSTEM_DIALOG_REASON = "reason"
        private const val REASON_RECENT_APPS = "recent"
        private const val REASON_OVERVIEW = "overview"

        private const val ACTION_STOP = "com.securescreen.app.action.STOP_SERVICE"
        private const val ACTION_TOGGLE_PROTECTION =
            "com.securescreen.app.action.TOGGLE_PROTECTION"
        private const val ACTION_SET_PROTECTION =
            "com.securescreen.app.action.SET_PROTECTION"
        private const val ACTION_REPOST_NOTIFICATION =
            "com.securescreen.app.action.REPOST_NOTIFICATION"
        const val ACTION_RECOVER_SERVICE = "com.securescreen.app.action.RECOVER_SERVICE"
        private const val ACTION_WATCHDOG = "com.securescreen.app.action.WATCHDOG"
        const val ACTION_PROTECTION_STATE_CHANGED =
            "com.securescreen.app.action.PROTECTION_STATE_CHANGED"
        private const val EXTRA_PROTECTION_ENABLED = "extra_protection_enabled"
        const val EXTRA_RUNTIME_STATE = "extra_runtime_state"
        const val EXTRA_ACCESSIBILITY_STATUS = "extra_accessibility_status"
        const val EXTRA_RECOVERY_REASON = "extra_recovery_reason"

        @Volatile
        private var activeInstance: ForegroundService? = null

        @Volatile
        var currentRuntimeState: ProtectionRuntimeState = ProtectionRuntimeState.INACTIVE
            private set

        @Volatile
        var currentAccessibilityStatus: AccessibilityStatus = AccessibilityStatus.DISABLED_IN_SETTINGS
            private set

        fun isRunning(): Boolean = activeInstance != null

        fun onAccessibilityConnected() {
            val service = activeInstance ?: return
            service.mainHandler.post {
                service.handleAccessibilityConnectedEvent()
            }
        }

        fun onAccessibilityDisconnected() {
            val service = activeInstance ?: return
            service.mainHandler.post {
                service.handleAccessibilityDisconnectedEvent()
            }
        }

        fun onAccessibilityInitFailed(reason: String) {
            val service = activeInstance ?: return
            service.mainHandler.post {
                service.handleAccessibilityInitFailedEvent(reason)
            }
        }

        fun onAccessibilityInterrupted() {
            val service = activeInstance ?: return
            service.mainHandler.post {
                service.handleAccessibilityInterruptedEvent()
            }
        }

        fun onAccessibilitySettingsObserved() {
            val service = activeInstance ?: return
            service.mainHandler.post {
                service.handleAccessibilitySettingsChanged()
            }
        }

        fun onAccessibilityWindowChanged(pkg: String, cls: String?) {
            val service = activeInstance ?: return
            service.mainHandler.post {
                service.handleWindowStateTransition(pkg, cls, "ACCESSIBILITY_WINDOW_DIRECT")
            }
        }

        fun onAccessibilityWindowsChanged() {
            val service = activeInstance ?: return
            service.mainHandler.post {
                service.handleWindowsChangedSignal()
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, ForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun repostNotification(context: Context) {
            val service = activeInstance
            if (service != null) {
                service.mainHandler.post {
                    service.protectionEnabled = service.repository.isProtectionEnabled()
                    service.evaluateAndApplyHealthState(
                        "REPOST_NOTIFICATION_INPROC",
                        notifyChange = false,
                        notifyForeground = false
                    )
                    service.updateForegroundNotification()
                }
                return
            }
            val intent = Intent(context, ForegroundService::class.java).apply {
                action = ACTION_REPOST_NOTIFICATION
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun recover(context: Context, reason: String) {
            val intent = Intent(context, ForegroundService::class.java).apply {
                action = ACTION_RECOVER_SERVICE
                putExtra(EXTRA_RECOVERY_REASON, reason)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun setProtectionEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, ForegroundService::class.java).apply {
                action = ACTION_SET_PROTECTION
                putExtra(EXTRA_PROTECTION_ENABLED, enabled)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ForegroundService::class.java)
            intent.action = ACTION_STOP
            context.startService(intent)
        }

        /**
         * Modest background wakeup using inexact alarms (avoids battery-heavy 60s exact alarms
         * and Android 14+ exact alarm restrictions).
         */
        fun scheduleWatchdog(context: Context) {
            val alarmManager =
                context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, WatchdogReceiver::class.java).apply {
                action = ACTION_WATCHDOG
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                WATCHDOG_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val intervalMs = WatchdogRecoveryManager.getNextWatchdogInterval(context)
            val triggerAtMs = SystemClock.elapsedRealtime() + intervalMs

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtMs,
                    pendingIntent
                )
            } else {
                alarmManager.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtMs,
                    pendingIntent
                )
            }
        }

        fun cancelWatchdog(context: Context) {
            val alarmManager =
                context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, WatchdogReceiver::class.java).apply {
                action = ACTION_WATCHDOG
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                WATCHDOG_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.cancel(pendingIntent)
        }
    }
}
