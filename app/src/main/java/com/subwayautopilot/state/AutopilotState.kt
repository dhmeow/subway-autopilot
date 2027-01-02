package com.subwayautopilot.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class AutopilotPhase {
    IDLE,
    STARTING,
    WAITING_FOR_GAME,
    RUNNING,
    PAUSED,
    ERROR
}

data class AutopilotSnapshot(
    val running: Boolean = false,
    val captureReady: Boolean = false,
    val paused: Boolean = false,
    val phase: AutopilotPhase = AutopilotPhase.IDLE,
    val statusLine: String = "",
    val detailLine: String = "",
    val detectionLabel: String = "WAIT",
    val fps: Float = 0f,
    val lane: Int? = null,
    val coinsEstimated: Int = 0,
    val lastAction: String = ""
)

/**
 * Single source of truth shared by the foreground service, the overlay and
 * the activity. Updates come from the capture thread; StateFlow is safe.
 */
object AutopilotState {
    private val _snapshot = MutableStateFlow(AutopilotSnapshot())
    val snapshot: StateFlow<AutopilotSnapshot> = _snapshot.asStateFlow()

    fun update(transform: (AutopilotSnapshot) -> AutopilotSnapshot) {
        _snapshot.update(transform)
    }

    fun reset() {
        _snapshot.value = AutopilotSnapshot()
    }
}
