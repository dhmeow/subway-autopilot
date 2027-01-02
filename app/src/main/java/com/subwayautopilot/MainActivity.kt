package com.subwayautopilot

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.subwayautopilot.databinding.ActivityMainBinding
import com.subwayautopilot.service.AutopilotAccessibilityService
import com.subwayautopilot.service.AutopilotService
import com.subwayautopilot.state.AutopilotPhase
import com.subwayautopilot.state.AutopilotSnapshot
import com.subwayautopilot.state.AutopilotState
import com.subwayautopilot.ui.setUpEdgeToEdge
import com.subwayautopilot.vision.OpenCvRuntime
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var latestSnapshot = AutopilotSnapshot()

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            try {
                AutopilotService.start(this, result.resultCode, data)
                Toast.makeText(this, R.string.toast_service_started, Toast.LENGTH_SHORT).show()
                // Let the floating panel sit over the home screen or game.
                moveTaskToBack(true)
            } catch (t: Throwable) {
                showError(getString(R.string.status_capture_failed), t)
            }
        } else {
            Toast.makeText(this, R.string.toast_capture_denied, Toast.LENGTH_SHORT).show()
            refreshSystemStatus()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* The foreground service still runs if notifications are denied. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setUpEdgeToEdge(this, binding.root)

        OpenCvRuntime.ensureLoaded()
        askForNotificationPermission()
        setClickListeners()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AutopilotState.snapshot.collect { snapshot ->
                    latestSnapshot = snapshot
                    renderAutopilot(snapshot)
                    renderCapturePill(snapshot)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemStatus()
        renderCapturePill(AutopilotState.snapshot.value)
    }

    private fun askForNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setClickListeners() {
        binding.btnStart.setOnClickListener { onStartClicked() }
        binding.btnStop.setOnClickListener {
            AutopilotService.sendAction(this, AutopilotService.ACTION_STOP)
        }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.rowOverlay.setOnClickListener { openOverlaySettings() }
        binding.rowAccessibility.setOnClickListener { openAccessibilitySettings() }
        binding.rowCapture.setOnClickListener {
            Toast.makeText(this, R.string.toast_capture_note, Toast.LENGTH_LONG).show()
        }
        binding.rowBattery.setOnClickListener { requestBatteryUnrestricted() }
    }

    // ---------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------

    private fun renderAutopilot(snapshot: AutopilotSnapshot) {
        val headline: String
        val detail: String

        when {
            !snapshot.running -> {
                headline = getString(R.string.status_idle_title)
                detail = getString(R.string.status_idle_detail)
            }
            snapshot.paused || snapshot.phase == AutopilotPhase.PAUSED -> {
                headline = getString(R.string.status_paused_title)
                detail = getString(R.string.status_paused_detail)
            }
            snapshot.phase == AutopilotPhase.STARTING || !snapshot.captureReady -> {
                headline = getString(R.string.status_starting)
                detail = getString(R.string.status_starting_detail)
            }
            snapshot.phase == AutopilotPhase.ERROR -> {
                headline = snapshot.statusLine.ifBlank { getString(R.string.status_vision_error) }
                detail = snapshot.detailLine
            }
            snapshot.phase == AutopilotPhase.WAITING_FOR_GAME -> {
                headline = getString(R.string.status_waiting)
                detail = snapshot.detailLine.ifBlank { getString(R.string.status_waiting_detail) }
            }
            else -> {
                headline = getString(R.string.status_active_line)
                val parts = ArrayList<String>(3)
                if (snapshot.detailLine.isNotBlank()) parts.add(snapshot.detailLine)
                if (snapshot.fps > 0f) {
                    parts.add(String.format(Locale.US, "%.1f FPS", snapshot.fps))
                }
                if (snapshot.coinsEstimated > 0) {
                    parts.add(getString(R.string.overlay_coins_label) + " " + snapshot.coinsEstimated)
                }
                detail = parts.joinToString(" · ")
            }
        }

        binding.tvHeadline.text = headline
        binding.tvDetail.text = detail

        val paused = snapshot.paused || snapshot.phase == AutopilotPhase.PAUSED
        binding.btnStop.isEnabled = snapshot.running
        when {
            snapshot.running && paused -> {
                binding.btnStart.isEnabled = true
                binding.btnStart.text = getString(R.string.btn_resume)
            }
            snapshot.running -> {
                binding.btnStart.isEnabled = false
                binding.btnStart.text = getString(R.string.btn_started)
            }
            else -> {
                binding.btnStart.isEnabled = true
                binding.btnStart.text = getString(R.string.btn_start)
            }
        }
    }

    private fun refreshSystemStatus() {
        // Display over other apps.
        val overlayAllowed = Settings.canDrawOverlays(this)
        stylePill(
            binding.tvOverlayStatus,
            getString(if (overlayAllowed) R.string.status_allowed else R.string.status_not_allowed),
            if (overlayAllowed) PillStyle.OK else PillStyle.WARN
        )

        // Accessibility gesture service.
        val accessibilityEnabled = AutopilotAccessibilityService.isEnabled(this)
        val accessibilityReady = accessibilityEnabled &&
            AutopilotAccessibilityService.instance != null
        when {
            accessibilityReady -> stylePill(
                binding.tvAccessibilityStatus,
                getString(R.string.status_on),
                PillStyle.OK
            )
            accessibilityEnabled -> stylePill(
                binding.tvAccessibilityStatus,
                getString(R.string.status_reconnect_short),
                PillStyle.WARN
            )
            else -> stylePill(
                binding.tvAccessibilityStatus,
                getString(R.string.status_off),
                PillStyle.WARN
            )
        }

        // Battery optimization.
        val powerManager = getSystemService(PowerManager::class.java)
        val unrestricted = powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        stylePill(
            binding.tvBatteryStatus,
            getString(if (unrestricted) R.string.status_unrestricted else R.string.status_limited),
            if (unrestricted) PillStyle.OK else PillStyle.IDLE
        )
    }

    private fun renderCapturePill(snapshot: AutopilotSnapshot) {
        when {
            snapshot.running && snapshot.captureReady -> stylePill(
                binding.tvCaptureStatus,
                getString(R.string.status_active),
                PillStyle.OK
            )
            snapshot.running -> stylePill(
                binding.tvCaptureStatus,
                getString(R.string.status_capture_starting),
                PillStyle.WARN
            )
            else -> stylePill(
                binding.tvCaptureStatus,
                getString(R.string.status_ready_on_start),
                PillStyle.IDLE
            )
        }
    }

    private fun stylePill(view: TextView, text: String, style: PillStyle) {
        view.text = text
        when (style) {
            PillStyle.OK -> {
                view.setBackgroundResource(R.drawable.bg_pill_ok)
                view.setTextColor(getColor(R.color.accent_mint))
            }
            PillStyle.WARN -> {
                view.setBackgroundResource(R.drawable.bg_pill_warn)
                view.setTextColor(getColor(R.color.accent_amber))
            }
            PillStyle.BAD -> {
                view.setBackgroundResource(R.drawable.bg_pill_bad)
                view.setTextColor(getColor(R.color.accent_red))
            }
            PillStyle.IDLE -> {
                view.setBackgroundResource(R.drawable.bg_pill_idle)
                view.setTextColor(getColor(R.color.text_secondary))
            }
        }
    }

    private enum class PillStyle { OK, WARN, BAD, IDLE }

    // ---------------------------------------------------------------------
    // Start flow and system settings
    // ---------------------------------------------------------------------

    private fun onStartClicked() {
        val snapshot = AutopilotState.snapshot.value
        if (snapshot.running) {
            if (snapshot.paused || snapshot.phase == AutopilotPhase.PAUSED) {
                AutopilotService.sendAction(this, AutopilotService.ACTION_RESUME)
            } else {
                Toast.makeText(this, R.string.toast_running, Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (!OpenCvRuntime.ensureLoaded()) {
            showDialog(
                R.string.dialog_opencv_title,
                R.string.dialog_opencv_message,
                null,
                null
            )
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            showDialog(
                R.string.dialog_need_overlay_title,
                R.string.dialog_need_overlay_message,
                R.string.dialog_open_settings
            ) { openOverlaySettings() }
            return
        }
        if (!AutopilotAccessibilityService.isEnabled(this)) {
            showDialog(
                R.string.dialog_need_accessibility_title,
                R.string.dialog_need_accessibility_message,
                R.string.dialog_open_settings
            ) { openAccessibilitySettings() }
            return
        }
        if (AutopilotAccessibilityService.instance == null) {
            showDialog(
                R.string.dialog_reconnect_accessibility_title,
                R.string.dialog_reconnect_accessibility_message,
                R.string.dialog_open_settings
            ) { openAccessibilitySettings() }
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_before_start_title)
            .setMessage(R.string.dialog_before_start_message)
            .setPositiveButton(R.string.dialog_continue) { _, _ -> launchCapturePrompt() }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun launchCapturePrompt() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.status_capture_failed, Toast.LENGTH_LONG).show()
            return
        }
        try {
            captureLauncher.launch(manager.createScreenCaptureIntent())
        } catch (t: Throwable) {
            showError(getString(R.string.status_capture_failed), t)
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (t2: Throwable) {
                showError(getString(R.string.dialog_need_overlay_title), t2)
            }
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (t: Throwable) {
            showError(getString(R.string.dialog_need_accessibility_title), t)
        }
    }

    private fun requestBatteryUnrestricted() {
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager?.isIgnoringBatteryOptimizations(packageName) == true) {
            Toast.makeText(this, R.string.toast_battery_ok, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            // Some HyperOS / OEM builds block the direct request. Show steps
            // and open the battery optimisation list instead.
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_battery_title)
                .setMessage(R.string.dialog_battery_message)
                .setPositiveButton(R.string.dialog_open_settings) { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (t2: Throwable) {
                        try {
                            startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        } catch (t3: Throwable) {
                            showError(getString(R.string.dialog_battery_title), t3)
                        }
                    }
                }
                .setNegativeButton(R.string.dialog_close, null)
                .show()
        }
    }

    private fun showDialog(
        titleRes: Int,
        messageRes: Int,
        positiveRes: Int?,
        onPositive: (() -> Unit)?
    ) {
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setMessage(messageRes)
            .setNegativeButton(R.string.dialog_close, null)
        if (positiveRes != null && onPositive != null) {
            builder.setPositiveButton(positiveRes) { _, _ -> onPositive() }
        }
        builder.show()
    }

    private fun showError(title: String, throwable: Throwable) {
        Toast.makeText(this, "$title: ${throwable.message ?: "error"}", Toast.LENGTH_LONG).show()
    }
}
