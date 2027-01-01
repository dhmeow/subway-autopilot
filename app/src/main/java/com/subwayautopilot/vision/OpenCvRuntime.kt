package com.subwayautopilot.vision

import android.util.Log

/** Loads the bundled OpenCV native library once. No network is involved. */
object OpenCvRuntime {
    private const val TAG = "SubwayAutopilot"

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (isLoaded) return true
        isLoaded = try {
            System.loadLibrary("opencv_java4")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "OpenCV native library failed to load", t)
            false
        }
        return isLoaded
    }
}
