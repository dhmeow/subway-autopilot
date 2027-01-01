package com.subwayautopilot.ui

import android.graphics.Color
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Draws the gradient behind the system bars and adds their insets to the
 * scroll content. Required for Android 15+ edge-to-edge enforcement and safe
 * with display cutouts on HyperOS.
 */
fun setUpEdgeToEdge(activity: AppCompatActivity, root: View) {
    WindowCompat.setDecorFitsSystemWindows(activity.window, false)
    @Suppress("DEPRECATION")
    activity.window.statusBarColor = Color.TRANSPARENT
    @Suppress("DEPRECATION")
    activity.window.navigationBarColor = Color.TRANSPARENT

    val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
    controller.isAppearanceLightStatusBars = false
    controller.isAppearanceLightNavigationBars = false

    val baseLeft = root.paddingLeft
    val baseTop = root.paddingTop
    val baseRight = root.paddingRight
    val baseBottom = root.paddingBottom

    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        view.setPadding(
            baseLeft + bars.left,
            baseTop + bars.top,
            baseRight + bars.right,
            baseBottom + bars.bottom
        )
        insets
    }
    ViewCompat.requestApplyInsets(root)
}
