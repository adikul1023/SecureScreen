package com.securescreen.app.service

import android.view.View
import android.view.WindowManager
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayLifecycleIdempotencyTest {

    private class FakeOverlayBackend : OverlayWindowBackend {
        var mainThread = true
        var addCount = 0
        var removeCount = 0
        var addResult = true
        var throwOnRemove = false
        var autoAttachOnAdd = true
        var healthyForDisplay = true
        val attachedViews = mutableSetOf<View>()
        val appliedModes = mutableListOf<SecureOverlayManager.Mode>()
        val postedActions = mutableListOf<() -> Unit>()
        val detachCallbacks = mutableMapOf<View, () -> Unit>()
        var lastAddedParams: WindowManager.LayoutParams? = null

        override fun isMainThread(): Boolean = mainThread

        override fun postToMain(action: () -> Unit) {
            postedActions.add(action)
        }

        override fun addView(
            view: View,
            params: WindowManager.LayoutParams,
            onDetached: () -> Unit
        ): Boolean {
            lastAddedParams = params
            if (!addResult) return false
            addCount++
            detachCallbacks[view] = onDetached
            if (autoAttachOnAdd) {
                attachedViews.add(view)
            }
            return true
        }

        override fun removeView(view: View) {
            removeCount++
            attachedViews.remove(view)
            detachCallbacks.remove(view)
            if (throwOnRemove) {
                throw IllegalArgumentException("View not attached to window manager")
            }
        }

        fun simulateExternalDetach(view: View) {
            attachedViews.remove(view)
            detachCallbacks.remove(view)?.invoke()
        }

        override fun isViewAttached(view: View): Boolean = view in attachedViews

        override fun isViewHealthyForDisplay(view: View, requireSecureFlag: Boolean): Boolean {
            return isViewAttached(view) && healthyForDisplay
        }

        override fun createView(): View = View(null)

        override fun applyMode(view: View, mode: SecureOverlayManager.Mode) {
            appliedModes.add(mode)
        }
    }

    private class FakeWatermarkBackend : WatermarkWindowBackend {
        var mainThread = true
        var addCount = 0
        var removeCount = 0
        var addResult = true
        var throwOnRemove = false
        var autoAttachOnAdd = true
        val attachedViews = mutableSetOf<TextView>()
        val detachCallbacks = mutableMapOf<TextView, () -> Unit>()
        var lastAlpha = 0f
        var lastText = ""

        override fun isMainThread(): Boolean = mainThread

        override fun postToMain(action: () -> Unit) {
            action()
        }

        override fun addView(
            view: TextView,
            params: WindowManager.LayoutParams,
            onDetached: () -> Unit
        ): Boolean {
            if (!addResult) return false
            addCount++
            detachCallbacks[view] = onDetached
            if (autoAttachOnAdd) {
                attachedViews.add(view)
            }
            return true
        }

        override fun removeView(view: TextView) {
            removeCount++
            attachedViews.remove(view)
            detachCallbacks.remove(view)
            if (throwOnRemove) {
                throw IllegalArgumentException("View not attached")
            }
        }

        override fun isViewAttached(view: TextView): Boolean = view in attachedViews

        override fun createTextView(): TextView = TextView(null)

        override fun updateTextView(view: TextView, alpha: Float, text: String) {
            lastAlpha = alpha
            lastText = text
        }
    }

    @Test
    fun `secure overlay show twice does not create duplicate views`() {
        val backend = FakeOverlayBackend()
        val manager = SecureOverlayManager(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, backend)

        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertEquals(1, backend.addCount)
        assertEquals(1, backend.appliedModes.size)
        assertTrue(manager.isShowing())

        assertTrue(manager.show(SecureOverlayManager.Mode.OPAQUE_MASK))
        assertEquals(1, backend.addCount)
        assertEquals(SecureOverlayManager.Mode.OPAQUE_MASK, manager.getCurrentMode())
    }

    @Test
    fun `secure overlay repeated show during pending attach does not add duplicate window`() {
        val backend = FakeOverlayBackend().apply { autoAttachOnAdd = false }
        val manager = SecureOverlayManager(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, backend)

        // First show adds view, before Choreographer attaches it (isViewAttached is still false)
        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertTrue(manager.isShowing())

        // Second show during pending attach must NOT remove or re-add
        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertEquals(1, backend.addCount)
        assertEquals(0, backend.removeCount)

        // Simulate external detachment via listener -> allows clean re-add on next show()
        val firstView = backend.detachCallbacks.keys.first()
        backend.simulateExternalDetach(firstView)
        assertFalse(manager.isShowing())

        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertEquals(2, backend.addCount)
    }

    @Test
    fun `secure overlay flags exclude FLAG_ALT_FOCUSABLE_IM and FLAG_NOT_TOUCH_MODAL`() {
        val flags = SecureOverlayManager.SECURE_OVERLAY_WINDOW_FLAGS

        assertTrue((flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)
        assertTrue((flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
        assertTrue((flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        @Suppress("DEPRECATION")
        assertEquals(0, flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        assertEquals(0, flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
    }

    @Test
    fun `secure overlay hide and cleanup are idempotent and survive detached views`() {
        val backend = FakeOverlayBackend()
        val manager = SecureOverlayManager(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, backend)

        // Hide when already hidden is safe no-op
        manager.hide()
        manager.cleanup()
        assertEquals(0, backend.removeCount)
        assertFalse(manager.isShowing())

        // Show, then simulate external detachment via callback + removeView throwing
        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        val addedView = backend.detachCallbacks.keys.first()
        backend.simulateExternalDetach(addedView)
        backend.throwOnRemove = true

        // Calling show again cleans stale reference and re-adds
        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertEquals(2, backend.addCount)
        assertTrue(manager.isShowing())

        // Hide twice safely
        manager.hide()
        manager.hide()
        manager.cleanup()
        assertFalse(manager.isShowing())
        assertNull(manager.getCurrentMode())
        assertEquals(1, backend.removeCount)
    }

    @Test
    fun `secure overlay show returns false when addView fails`() {
        val backend = FakeOverlayBackend().apply { addResult = false }
        val manager = SecureOverlayManager(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, backend)

        assertFalse(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertFalse(manager.isShowing())
        assertNull(manager.getCurrentMode())
    }

    @Test
    fun `secure overlay off main thread dispatches without crashing`() {
        val backend = FakeOverlayBackend().apply { mainThread = false }
        val manager = SecureOverlayManager(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, backend)

        assertFalse(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertEquals(1, backend.postedActions.size)
        manager.hide()
        assertEquals(2, backend.postedActions.size)
        manager.cleanup()
        assertEquals(3, backend.postedActions.size)
    }

    @Test
    fun `watermark overlay showOrUpdate is idempotent and handles pending attach`() {
        val backend = FakeWatermarkBackend().apply { autoAttachOnAdd = false }
        val manager = WatermarkOverlayManager(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, backend)

        assertTrue(manager.showOrUpdate(45, "sess1"))
        assertTrue(manager.showOrUpdate(75, "sess2"))
        assertEquals(1, backend.addCount)
        assertEquals(0, backend.removeCount)
        assertEquals(0.75f, backend.lastAlpha, 0.001f)
        assertTrue(backend.lastText.contains("sess2"))
        assertTrue(manager.isShowing())

        manager.hide()
        manager.hide()
        manager.cleanup()
        assertFalse(manager.isShowing())
    }

    @Test
    fun `secure overlay pending attach times out and rebuilds stale view`() {
        var fakeClockMs = 1_000L
        val backend = FakeOverlayBackend().apply { autoAttachOnAdd = false }
        val manager = SecureOverlayManager(
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            backend,
            elapsedRealtimeProvider = { fakeClockMs }
        )

        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertTrue(manager.isShowing())
        assertTrue(manager.isOverlayHealthy(SecureOverlayManager.Mode.TRANSPARENT))

        // Before timeout -> still pending, no duplicate addView
        fakeClockMs += SecureOverlayManager.PENDING_ATTACH_TIMEOUT_MS - 100L
        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertEquals(1, backend.addCount)

        // Past timeout without attaching -> stale view cleaned up and rebuilt
        fakeClockMs += 200L
        assertFalse(manager.isShowing())
        assertFalse(manager.isOverlayHealthy(SecureOverlayManager.Mode.TRANSPARENT))
        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertEquals(1, backend.removeCount)
        assertEquals(2, backend.addCount)
    }

    @Test
    fun `secure overlay detects degraded window integrity and rebuilds on show`() {
        val backend = FakeOverlayBackend()
        val manager = SecureOverlayManager(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, backend)

        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertTrue(manager.isOverlayHealthy(SecureOverlayManager.Mode.TRANSPARENT))

        backend.healthyForDisplay = false
        assertFalse(manager.isOverlayHealthy(SecureOverlayManager.Mode.TRANSPARENT))

        backend.healthyForDisplay = true
        backend.throwOnRemove = false
        // Simulate failure during check before healthy toggles back:
        backend.healthyForDisplay = false
        assertTrue(manager.show(SecureOverlayManager.Mode.TRANSPARENT))
        assertEquals(1, backend.removeCount)
        assertEquals(2, backend.addCount)
    }
}
