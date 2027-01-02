package com.subwayautopilot.state

import com.subwayautopilot.vision.HazardType

/** Current autopilot state snapshot used by the overlay and the service. */
data class AutopilotState(
    val phase: AutopilotPhase = AutopilotPhase.IDLE,
    val running: Boolean = false,
    val paused: Boolean = false,
    val captureReady: Boolean = false,
    val fps: Float = 0f,
    val lane: Int = -1,
    val laneConfidence: Float = 0f,
    val hazards: List<LaneHazardView> = emptyList(),
    val coinsEstimated: Int = 0,
    val powerUpsEstimated: Int = 0,
    val decisionReason: String = "",
    val lastAction: String = "",
    val visionError: String? = null
) {
    companion object {
        fun clear() = AutopilotState()
    }
}

data class LaneHazardView(
    val lane: Int,
    val type: HazardType,
    val yBottom: Float,
    val yTop: Float = 0f
)

enum class AutopilotPhase {
    IDLE,
    STARTING,
    ACTIVE,
    PAUSED,
    WAITING_FOR_GAME,
    ERROR
}
