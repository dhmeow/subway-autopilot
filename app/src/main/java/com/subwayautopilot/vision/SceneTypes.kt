package com.subwayautopilot.vision

import com.subwayautopilot.vision.Playfield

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
    val nearEdgeDensity: Float = 0f,
    /** Richer scene model: one or more hazards per lane. When null, the old
     * single-hazard map is used.
     */
    val richHazards: Map<Int, List<LaneHazard>>? = null,
    val debug: SimDebug? = null
)

/** Debug info for the overlay and the trace. Only used when the debug
 * overlay is visible.
 */
data class SimDebug(
    val laneCells: List<LaneCell> = emptyList(),
    val hazards: List<SimDebugHazard> = emptyList(),
    val playerLane: Int = Playfield.CENTRE_LANE,
    val playerX: Float = 0f,
    val horizonX: Float = Playfield.HORIZON_X,
    val horizonY: Float = Playfield.HORIZON_Y,
    val ttiPerLane: Map<Int, Float> = emptyMap(),
    val chosenLane: Int = -1,
    val decisionReason: String = "",
    /** Where this debug packet came from. "sim" means the offline simulator;
     * a future vision path can use "vision" or another tag.
     */
    val source: String = "sim"
)

data class LaneCell(
    val lane: Int,
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float
)

data class SimDebugHazard(
    val lane: Int,
    val type: HazardType,
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
    val tti: Float,
    val primary: Boolean
)
