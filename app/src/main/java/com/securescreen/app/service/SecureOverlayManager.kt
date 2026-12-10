package com.securescreen.app.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

internal interface OverlayWindowBackend {
    fun isMainThread(): Boolean
    fun postToMain(action: () -> Unit)
    fun addView(view: View, params: WindowManager.LayoutParams, onDetached: () -> Unit): Boolean
    fun removeView(view: View)
    fun isViewAttached(view: View): Boolean
    fun isViewHealthyForDisplay(view: View, requireSecureFlag: Boolean): Boolean = isViewAttached(view)
    fun createView(): View
    fun applyMode(view: View, mode: SecureOverlayManager.Mode)
}

class SecureOverlayManager internal constructor(
    private val windowTypeOverride: Int?,
    private val backend: OverlayWindowBackend,
    private val elapsedRealtimeProvider: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
    }
) {

    constructor(
        context: Context,
        windowTypeOverride: Int? = null
    ) : this(
        windowTypeOverride = windowTypeOverride,
        backend = AndroidOverlayWindowBackend(context)
    )

    enum class Mode {
        TRANSPARENT,
        OPAQUE_MASK
    }

    private var secureOverlayView: View? = null
    private var currentMode: Mode? = null
    private var pendingAttach = false
    private var pendingAttachSinceElapsedMs = 0L
    private var cleanedUp = false

    fun show(mode: Mode): Boolean {
        if (!backend.isMainThread()) {
            Log.w(TAG, "show() called off main thread; dispatching to main looper")
            backend.postToMain { show(mode) }
            return false
        }

        cleanedUp = false

        val existingView = secureOverlayView
        if (existingView != null) {
            val attached = backend.isViewAttached(existingView)
            if (attached) {
                pendingAttach = false
            }
            val pendingStillValid = pendingAttach && !hasPendingAttachTimedOut()
            val attachedAndHealthy = attached &&
                backend.isViewHealthyForDisplay(existingView, requireSecureFlag = true)

            if (pendingStillValid || attachedAndHealthy) {
                if (currentMode != mode) {
                    backend.applyMode(existingView, mode)
                    currentMode = mode
                }
                return true
            } else {
                // View was detached externally, pending attach timed out, or window integrity degraded.
                if (pendingAttach && !attached) {
                    Log.w(TAG, "Pending secure overlay attach timed out; rebuilding overlay view")
                } else {
                    Log.w(TAG, "Existing secure overlay view failed integrity check; rebuilding overlay view")
                }
                runCatching { backend.removeView(existingView) }
                secureOverlayView = null
                currentMode = null
                pendingAttach = false
                pendingAttachSinceElapsedMs = 0L
            }
        }

        val view = backend.createView()
        val windowType = windowTypeOverride ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Keep strictly non-focusable and non-touchable without FLAG_ALT_FOCUSABLE_IM or
        // FLAG_NOT_TOUCH_MODAL so this security layer never participates in IME targeting.
        @Suppress("DEPRECATION")
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            SECURE_OVERLAY_WINDOW_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        pendingAttach = true
        pendingAttachSinceElapsedMs = elapsedRealtimeProvider()
        val added = backend.addView(view, params) {
            pendingAttach = false
            pendingAttachSinceElapsedMs = 0L
            if (secureOverlayView === view) {
                secureOverlayView = null
                currentMode = null
            }
        }
        if (!added) {
            pendingAttach = false
            pendingAttachSinceElapsedMs = 0L
            secureOverlayView = null
            currentMode = null
            return false
        }

        if (backend.isViewAttached(view)) {
            pendingAttach = false
            pendingAttachSinceElapsedMs = 0L
        }
        secureOverlayView = view
        backend.applyMode(view, mode)
        currentMode = mode
        return true
    }

    fun hide() {
        if (!backend.isMainThread()) {
            backend.postToMain { hide() }
            return
        }

        pendingAttach = false
        pendingAttachSinceElapsedMs = 0L
        val view = secureOverlayView
        if (view == null) {
            currentMode = null
            return
        }

        try {
            runCatching { backend.removeView(view) }
        } finally {
            secureOverlayView = null
            currentMode = null
            pendingAttach = false
            pendingAttachSinceElapsedMs = 0L
        }
    }

    fun cleanup() {
        if (!backend.isMainThread()) {
            backend.postToMain { cleanup() }
            return
        }
        hide()
        cleanedUp = true
    }

    fun isShowing(): Boolean {
        val view = secureOverlayView ?: return false
        if (backend.isViewAttached(view)) {
            pendingAttach = false
            pendingAttachSinceElapsedMs = 0L
            return true
        }
        return pendingAttach && !hasPendingAttachTimedOut()
    }

    fun isOverlayHealthy(expectedMode: Mode? = currentMode): Boolean {
        val view = secureOverlayView ?: return false
        if (expectedMode != null && currentMode != expectedMode) return false
        if (backend.isViewAttached(view)) {
            pendingAttach = false
            pendingAttachSinceElapsedMs = 0L
            return backend.isViewHealthyForDisplay(view, requireSecureFlag = true)
        }
        return pendingAttach && !hasPendingAttachTimedOut()
    }

    private fun hasPendingAttachTimedOut(): Boolean {
        if (!pendingAttach) return false
        val elapsed = elapsedRealtimeProvider() - pendingAttachSinceElapsedMs
        return elapsed >= PENDING_ATTACH_TIMEOUT_MS
    }

    fun getCurrentMode(): Mode? = currentMode

    private class AndroidOverlayWindowBackend(
        private val context: Context
    ) : OverlayWindowBackend {
        private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        private val mainHandler = Handler(Looper.getMainLooper())
        private val attachListeners = mutableMapOf<View, View.OnAttachStateChangeListener>()

        override fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

        override fun postToMain(action: () -> Unit) {
            mainHandler.post(action)
        }

        override fun addView(
            view: View,
            params: WindowManager.LayoutParams,
            onDetached: () -> Unit
        ): Boolean {
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit

                override fun onViewDetachedFromWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    attachListeners.remove(v)
                    onDetached()
                }
            }
            attachListeners[view] = listener
            view.addOnAttachStateChangeListener(listener)

            return runCatching {
                windowManager.addView(view, params)
                true
            }.getOrElse {
                view.removeOnAttachStateChangeListener(listener)
                attachListeners.remove(view)
                Log.e(TAG, "Failed to add secure overlay view", it)
                false
            }
        }

        override fun removeView(view: View) {
            attachListeners.remove(view)?.let { view.removeOnAttachStateChangeListener(it) }
            windowManager.removeViewImmediate(view)
        }

        override fun isViewAttached(view: View): Boolean = view.isAttachedToWindow

        override fun isViewHealthyForDisplay(view: View, requireSecureFlag: Boolean): Boolean {
            if (!view.isAttachedToWindow) return false
            if (view.visibility != View.VISIBLE || view.windowVisibility != View.VISIBLE) return false
            if (view.isLaidOut && (view.width <= 0 || view.height <= 0)) return false
            if (requireSecureFlag) {
                val flags = (view.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
                if ((flags and WindowManager.LayoutParams.FLAG_SECURE) == 0) return false
            }
            return true
        }

        override fun createView(): View {
            return View(context).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }

        override fun applyMode(view: View, mode: Mode) {
            when (mode) {
                Mode.TRANSPARENT -> {
                    // Keep a tiny alpha so SurfaceFlinger still composes this secure layer.
                    view.setBackgroundColor(Color.argb(1, 0, 0, 0))
                    view.alpha = 0.01f
                }

                Mode.OPAQUE_MASK -> {
                    view.setBackgroundColor(Color.BLACK)
                    view.alpha = 0.98f
                }
            }
        }
    }

    companion object {
        private const val TAG = "SecureOverlayManager"
        internal const val PENDING_ATTACH_TIMEOUT_MS = 1_500L

        @Suppress("DEPRECATION")
        internal const val SECURE_OVERLAY_WINDOW_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SECURE
    }
}
