package com.securescreen.app.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal interface WatermarkWindowBackend {
    fun isMainThread(): Boolean
    fun postToMain(action: () -> Unit)
    fun addView(view: TextView, params: WindowManager.LayoutParams, onDetached: () -> Unit): Boolean
    fun removeView(view: TextView)
    fun isViewAttached(view: TextView): Boolean
    fun createTextView(): TextView
    fun updateTextView(view: TextView, alpha: Float, text: String)
}

class WatermarkOverlayManager internal constructor(
    private val windowTypeOverride: Int?,
    private val backend: WatermarkWindowBackend
) {

    constructor(
        context: Context,
        windowTypeOverride: Int? = null
    ) : this(
        windowTypeOverride = windowTypeOverride,
        backend = AndroidWatermarkWindowBackend(context)
    )

    private var watermarkView: TextView? = null
    private var pendingAttach = false

    fun showOrUpdate(opacityPercent: Int, sessionId: String): Boolean {
        if (!backend.isMainThread()) {
            Log.w(TAG, "showOrUpdate() called off main thread; dispatching to main looper")
            backend.postToMain { showOrUpdate(opacityPercent, sessionId) }
            return false
        }

        val opacityAlpha = opacityPercent.coerceIn(10, 100) / 100f
        val text = buildWatermarkText(sessionId)

        val existingView = watermarkView
        if (existingView != null) {
            if (pendingAttach || backend.isViewAttached(existingView)) {
                backend.updateTextView(existingView, opacityAlpha, text)
                return true
            } else {
                runCatching { backend.removeView(existingView) }
                watermarkView = null
                pendingAttach = false
            }
        }

        val view = backend.createTextView()
        val windowType = windowTypeOverride ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Preserve system bar / display cutout avoidance for the corner watermark badge
        // while excluding IME insets so keyboard appearance never repositions or interacts with it.
        @Suppress("DEPRECATION")
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 64
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = fitInsetsTypes and WindowInsets.Type.ime().inv()
            }
        }

        pendingAttach = true
        val added = backend.addView(view, params) {
            pendingAttach = false
            if (watermarkView === view) {
                watermarkView = null
            }
        }
        if (!added) {
            pendingAttach = false
            watermarkView = null
            return false
        }

        if (backend.isViewAttached(view)) {
            pendingAttach = false
        }
        watermarkView = view
        backend.updateTextView(view, opacityAlpha, text)
        return true
    }

    fun hide() {
        if (!backend.isMainThread()) {
            backend.postToMain { hide() }
            return
        }

        pendingAttach = false
        val view = watermarkView ?: return
        try {
            runCatching { backend.removeView(view) }
        } finally {
            watermarkView = null
            pendingAttach = false
        }
    }

    fun cleanup() {
        if (!backend.isMainThread()) {
            backend.postToMain { cleanup() }
            return
        }
        hide()
    }

    fun isShowing(): Boolean {
        val view = watermarkView ?: return false
        return pendingAttach || backend.isViewAttached(view)
    }

    private fun buildWatermarkText(sessionId: String): String {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            .format(Date())
        return "SecureScreen  $timestamp\nSession: $sessionId"
    }

    private class AndroidWatermarkWindowBackend(
        private val context: Context
    ) : WatermarkWindowBackend {
        private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        private val mainHandler = Handler(Looper.getMainLooper())
        private val attachListeners = mutableMapOf<TextView, View.OnAttachStateChangeListener>()

        override fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

        override fun postToMain(action: () -> Unit) {
            mainHandler.post(action)
        }

        override fun addView(
            view: TextView,
            params: WindowManager.LayoutParams,
            onDetached: () -> Unit
        ): Boolean {
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit

                override fun onViewDetachedFromWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    attachListeners.remove(view)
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
                Log.e(TAG, "Failed to add watermark view", it)
                false
            }
        }

        override fun removeView(view: TextView) {
            attachListeners.remove(view)?.let { view.removeOnAttachStateChangeListener(it) }
            windowManager.removeViewImmediate(view)
        }

        override fun isViewAttached(view: TextView): Boolean = view.isAttachedToWindow

        override fun createTextView(): TextView {
            return TextView(context).apply {
                setTextColor(Color.WHITE)
                textSize = 12f
                setBackgroundColor(Color.parseColor("#55000000"))
                setPadding(24, 16, 24, 16)
            }
        }

        override fun updateTextView(view: TextView, alpha: Float, text: String) {
            view.alpha = alpha
            view.text = text
        }
    }

    companion object {
        private const val TAG = "WatermarkOverlay"
    }
}
