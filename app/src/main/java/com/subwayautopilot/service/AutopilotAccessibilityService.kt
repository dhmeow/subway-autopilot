package com.subwayautopilot.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.subwayautopilot.vision.SwipeAction
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Minimal accessibility service. The only capability it uses is
 * dispatchGesture(). It does not read window text or screen content.
 */
class AutopilotAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility gesture service connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    /**
     * Queues one swipe. [callback] runs on the main thread exactly once.
     * Returns false only when Android rejects the gesture synchronously.
     */
    fun performSwipe(action: SwipeAction, durationMs: Long, callback: (Boolean) -> Unit): Boolean {
        if (action == SwipeAction.NONE) {
            callback(true)
            return true
        }

        val size = realDisplaySize()
        val w = size.x.toFloat()
        val h = size.y.toFloat()
        if (w <= 0f || h <= 0f) {
            callback(false)
            return false
        }

        // Start low enough to be clear of the default top panel position,
        // but high enough to stay above the navigation bar.
        val startX = w * 0.5f
        val startY = h * 0.70f
        val dx = w * 0.22f
        val dy = w * 0.25f
        var endX = startX
        var endY = startY
        when (action) {
            SwipeAction.LEFT -> endX = startX - dx
            SwipeAction.RIGHT -> endX = startX + dx
            SwipeAction.UP -> endY = startY - dy
            SwipeAction.DOWN -> endY = startY + dy
            SwipeAction.NONE -> Unit
        }
        endX = endX.coerceIn(w * 0.03f, w * 0.97f)
        endY = endY.coerceIn(h * 0.06f, h * 0.93f)

        val path = Path()
        path.moveTo(startX, startY)
        path.lineTo(endX, endY)

        val duration = durationMs.coerceIn(MIN_SWIPE_MS, MAX_SWIPE_MS)
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val finished = AtomicBoolean(false)
        fun finish(ok: Boolean) {
            if (finished.compareAndSet(false, true)) callback(ok)
        }

        val result = try {
            dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        finish(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        finish(false)
                    }
                },
                mainHandler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "dispatchGesture failed", t)
            false
        }

        if (!result) finish(false)
        return result
    }

    private fun realDisplaySize(): Point {
        val wm = getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Point(dm.widthPixels, dm.heightPixels)
        }
    }

    companion object {
        private const val TAG = "SubwayAutopilotAcc"
        private const val MIN_SWIPE_MS = 40L
        private const val MAX_SWIPE_MS = 400L

        @Volatile
        var instance: AutopilotAccessibilityService? = null
            private set

        /**
         * Reads the system accessibility list. This works even before the
         * service is bound in this process.
         */
        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, AutopilotAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                val component = ComponentName.unflattenFromString(splitter.next())
                if (component != null &&
                    component.packageName == expected.packageName &&
                    component.className == expected.className
                ) {
                    return true
                }
            }
            return false
        }

        /** True when enabled in settings and actually bound for gestures. */
        fun isReady(context: Context): Boolean = isEnabled(context) && instance != null

        @Suppress("unused")
        private fun clamp(value: Float, low: Float, high: Float): Float = max(low, value.coerceAtMost(high))
    }
}
