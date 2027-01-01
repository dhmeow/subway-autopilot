package com.subwayautopilot

import android.app.Application
import com.subwayautopilot.vision.OpenCvRuntime

class AutopilotApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Load the native vision library at process start. It is bundled in the APK.
        OpenCvRuntime.ensureLoaded()
    }
}
