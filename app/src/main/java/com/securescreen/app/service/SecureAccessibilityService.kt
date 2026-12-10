package com.securescreen.app.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.securescreen.app.data.AppRepository

class SecureAccessibilityService : AccessibilityService() {

    private var repository: AppRepository? = null
    private var secureOverlayManager: SecureOverlayManager? = null
    private var watermarkOverlayManager: WatermarkOverlayManager? = null
    private var receiverRegistered = false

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
        isConnected = true
        isInitializedHealthy = false
        lastInitError = null

        val initResult = runCatching {
            repository = AppRepository(applicationContext)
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
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            val cls = event.className?.toString()
            if (!pkg.isNullOrBlank()) {
                if (ForegroundService.isRunning()) {
                    ForegroundService.onAccessibilityWindowChanged(pkg, cls)
                } else {
                    val intent = Intent(ACTION_WINDOW_STATE_CHANGED).apply {
                        setPackage(packageName)
                        putExtra(EXTRA_PACKAGE_NAME, pkg)
                        putExtra(EXTRA_CLASS_NAME, cls)
                    }
                    sendBroadcast(intent)
                }
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted")
    }

    fun isReadyForOverlay(): Boolean {
        return isConnected &&
            isInitializedHealthy &&
            secureOverlayManager != null &&
            watermarkOverlayManager != null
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

    private fun teardownOnDisconnect(source: String) {
        Log.i(TAG, "Tearing down accessibility service ($source)")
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
            lastInitError = null
            ForegroundService.onAccessibilityDisconnected()
        }

        if (repository?.isProtectionEnabled() == true) {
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

    private fun notifyConnectedAndEnsureService() {
        ForegroundService.onAccessibilityConnected()

        if (repository?.isProtectionEnabled() != true) return

        if (!ForegroundService.isRunning()) {
            runCatching {
                ForegroundService.start(this)
                ForegroundService.setProtectionEnabled(this, true)
            }.onFailure { throwable ->
                Log.w(TAG, "Unable to start ForegroundService directly on reconnect", throwable)
            }
        }
        runCatching { ForegroundService.scheduleWatchdog(this) }
    }

    companion object {
        private const val TAG = "SecureAccessibilitySvc"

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
        private var isConnected: Boolean = false

        @Volatile
        private var isInitializedHealthy: Boolean = false

        @Volatile
        var lastInitError: String? = null
            private set

        fun isServiceConnected(): Boolean = isConnected && instance != null

        fun isServiceHealthy(): Boolean = isConnected && isInitializedHealthy && instance != null

        fun hideAllOverlays() {
            instance?.cleanupOverlays()
        }
    }
}
