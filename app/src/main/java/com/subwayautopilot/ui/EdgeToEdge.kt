package com.subwayautopilot.ui

import android.os.Build
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/** Helper to opt in to edge-to-edge and handle system insets for a window. */
object EdgeToEdge {
    fun install(activity: android.app.Activity) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
    }

    fun applyInsets(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Insets.Type.systemBars())
            v.updatePadding(
                top = systemBars.top,
                bottom = systemBars.bottom,
                left = systemBars.left,
                right = systemBars.right
            )
            insets
        }
    }

    fun applyImeInsets(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Insets.Type.ime())
            v.updatePadding(bottom = ime.bottom)
            insets
        }
    }
}
