package com.subwayautopilot

import android.os.Bundle
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.subwayautopilot.data.AppPrefs
import com.subwayautopilot.databinding.ActivitySettingsBinding
import com.subwayautopilot.ui.setUpEdgeToEdge

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPrefs

    private var updating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setUpEdgeToEdge(this, binding.root)
        prefs = AppPrefs(this)

        binding.btnBack.setOnClickListener { finish() }

        loadValues()
        setupListeners()
    }

    private fun loadValues() {
        updating = true

        val sensitivity = prefs.sensitivityPercent
        binding.sbSensitivity.progress = sensitivity - AppPrefs.MIN_SENSITIVITY
        binding.tvSensitivityValue.text = getString(R.string.percent_format, sensitivity)

        val fps = prefs.targetFps
        binding.sbFps.progress = fps - AppPrefs.MIN_TARGET_FPS
        binding.tvFpsValue.text = getString(R.string.fps_format, fps)

        val swipe = prefs.swipeDurationMs
        binding.sbSwipe.progress = ((swipe - AppPrefs.MIN_SWIPE_MS) / SWIPE_STEP_MS)
            .coerceIn(0, AppPrefs.MAX_SWIPE_MS - AppPrefs.MIN_SWIPE_MS)
        binding.tvSwipeValue.text = getString(R.string.ms_format, swipe)

        binding.switchCoins.isChecked = prefs.collectCoins
        binding.switchDetails.isChecked = prefs.detailedReadout

        updating = false
    }

    private fun setupListeners() {
        binding.sbSensitivity.setOnSeekBarChangeListener(
            object : SimpleSeekListener() {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || updating) return
                    val value = progress + AppPrefs.MIN_SENSITIVITY
                    prefs.sensitivityPercent = value
                    binding.tvSensitivityValue.text = getString(R.string.percent_format, value)
                }
            }
        )

        binding.sbFps.setOnSeekBarChangeListener(
            object : SimpleSeekListener() {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || updating) return
                    val value = progress + AppPrefs.MIN_TARGET_FPS
                    prefs.targetFps = value
                    binding.tvFpsValue.text = getString(R.string.fps_format, value)
                }
            }
        )

        binding.sbSwipe.setOnSeekBarChangeListener(
            object : SimpleSeekListener() {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || updating) return
                    val value = (AppPrefs.MIN_SWIPE_MS + progress * SWIPE_STEP_MS)
                        .coerceIn(AppPrefs.MIN_SWIPE_MS, AppPrefs.MAX_SWIPE_MS)
                    prefs.swipeDurationMs = value
                    binding.tvSwipeValue.text = getString(R.string.ms_format, value)
                }
            }
        )

        binding.switchCoins.setOnCheckedChangeListener { _, isChecked ->
            if (!updating) prefs.collectCoins = isChecked
        }
        binding.switchDetails.setOnCheckedChangeListener { _, isChecked ->
            if (!updating) prefs.detailedReadout = isChecked
        }

        binding.btnReset.setOnClickListener {
            prefs.resetToDefaults()
            loadValues()
            Toast.makeText(this, R.string.settings_reset_done, Toast.LENGTH_SHORT).show()
        }
    }

    private open class SimpleSeekListener : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    }

    companion object {
        private const val SWIPE_STEP_MS = 10
    }
}
