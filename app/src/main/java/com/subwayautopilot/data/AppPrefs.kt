package com.subwayautopilot.data

import android.content.Context
import android.content.SharedPreferences

/** Small offline settings store. All values have safe defaults. */
class AppPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var sensitivityPercent: Int
        get() = prefs.getInt(KEY_SENSITIVITY, DEFAULT_SENSITIVITY).coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
        set(value) = prefs.edit().putInt(KEY_SENSITIVITY, value.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)).apply()

    var targetFps: Int
        get() = prefs.getInt(KEY_TARGET_FPS, DEFAULT_TARGET_FPS).coerceIn(MIN_TARGET_FPS, MAX_TARGET_FPS)
        set(value) = prefs.edit().putInt(KEY_TARGET_FPS, value.coerceIn(MIN_TARGET_FPS, MAX_TARGET_FPS)).apply()

    var swipeDurationMs: Int
        get() = prefs.getInt(KEY_SWIPE_MS, DEFAULT_SWIPE_MS).coerceIn(MIN_SWIPE_MS, MAX_SWIPE_MS)
        set(value) = prefs.edit().putInt(KEY_SWIPE_MS, value.coerceIn(MIN_SWIPE_MS, MAX_SWIPE_MS)).apply()

    var collectCoins: Boolean
        get() = prefs.getBoolean(KEY_COLLECT_COINS, false)
        set(value) = prefs.edit().putBoolean(KEY_COLLECT_COINS, value).apply()

    var detailedReadout: Boolean
        get() = prefs.getBoolean(KEY_DETAILED, false)
        set(value) = prefs.edit().putBoolean(KEY_DETAILED, value).apply()

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    fun resetToDefaults() {
        prefs.edit().clear().apply()
    }

    companion object {
        const val PREFS_NAME = "autopilot_settings"
        const val KEY_SENSITIVITY = "sensitivity_percent"
        const val KEY_TARGET_FPS = "target_fps"
        const val KEY_SWIPE_MS = "swipe_duration_ms"
        const val KEY_COLLECT_COINS = "collect_coins"
        const val KEY_DETAILED = "detailed_readout"

        const val MIN_SENSITIVITY = 50
        const val MAX_SENSITIVITY = 150
        const val DEFAULT_SENSITIVITY = 100

        const val MIN_TARGET_FPS = 6
        const val MAX_TARGET_FPS = 20
        const val DEFAULT_TARGET_FPS = 20

        const val MIN_SWIPE_MS = 60
        const val MAX_SWIPE_MS = 250
        const val DEFAULT_SWIPE_MS = 110
    }
}
