package dev.onecontroll.phone.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Optional in-process AccessibilityService for sub-5ms remote tap, swipe, and nav-key injection
 * over the already-open WebSocket connection (bypasses ADB `app_process` startup delay).
 */
class OneControllAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: OneControllAccessibilityService? = null
            private set

        private val _enabled = MutableStateFlow(false)
        val enabled = _enabled.asStateFlow()

        fun openSettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _enabled.value = true
        OneControllSession.clientOrNull()?.sendPhoneMirrorCaps(true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        _enabled.value = false
        OneControllSession.clientOrNull()?.sendPhoneMirrorCaps(false)
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    private fun screenSizePx(): Pair<Float, Float> {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            return b.width().toFloat().coerceAtLeast(1f) to b.height().toFloat().coerceAtLeast(1f)
        }
        val pt = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(pt)
        return pt.x.toFloat().coerceAtLeast(1f) to pt.y.toFloat().coerceAtLeast(1f)
    }

    fun tapNormalized(nx: Float, ny: Float) {
        val (w, h) = screenSizePx()
        val x = (nx.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
        val y = (ny.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 18L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    fun swipeNormalized(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 160L) {
        val (w, h) = screenSizePx()
        val px1 = (x1.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
        val py1 = (y1.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
        val px2 = (x2.coerceIn(0f, 1f) * w).coerceIn(1f, w - 1f)
        val py2 = (y2.coerceIn(0f, 1f) * h).coerceIn(1f, h - 1f)
        val path = Path().apply {
            moveTo(px1, py1)
            lineTo(px2, py2)
        }
        val dur = durationMs.coerceIn(40L, 1200L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    fun performKey(keycode: Int): Boolean {
        return when (keycode) {
            4 -> performGlobalAction(GLOBAL_ACTION_BACK)
            3 -> performGlobalAction(GLOBAL_ACTION_HOME)
            187 -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            26 -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            } else {
                false
            }
            else -> false
        }
    }
}
