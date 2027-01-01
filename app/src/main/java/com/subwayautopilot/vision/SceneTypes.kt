package com.subwayautopilot.vision

enum class SwipeAction { NONE, LEFT, RIGHT, UP, DOWN }

enum class HazardType {
    LOW_BARRIER,
    HIGH_BARRIER,
    TRAIN,
    UNKNOWN
}

data class LaneHazard(
    val type: HazardType,
    val yBottom: Float,
    val yTop: Float = 0f,
    val bottomClampedByMask: Boolean = false
)

data class LaneTarget(
    val yBottom: Float,
    val count: Int = 1
)

data class SceneAnalysis(
    val validGame: Boolean = false,
    val playerLane: Int? = null,
    val playerConfidence: Float = 0f,
    val hazards: Map<Int, LaneHazard> = emptyMap(),
    val coins: Map<Int, LaneTarget> = emptyMap(),
    val powerUps: Map<Int, LaneTarget> = emptyMap(),
    val coinCount: Int = 0,
    val powerUpCount: Int = 0,
    val overlayOverTrack: Boolean = false,
    val occludedFraction: Float = 0f,
    val nearEdgeDensity: Float = 0f
)
