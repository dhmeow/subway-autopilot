package com.subwayautopilot.vision

/** Gesture that the autopilot can send to the game. */
enum class SwipeAction {
    NONE, LEFT, RIGHT, UP, DOWN
}

/** What kind of object blocks a lane. */
enum class HazardType {
    /** Low barrier: jump (swipe up). */
    LOW_BARRIER,
    /** Overhead barrier: slide / roll (swipe down). */
    HIGH_BARRIER,
    /** Train or other full-height blocker: change lane. */
    TRAIN,
    /** Tall object whose type is unclear: treat as a full blocker. */
    UNKNOWN
}

/**
 * A hazard in one lane. Coordinates are normalised (0..1) against the frame.
 * [yBottom] is the closest (lowest on screen) edge of the hazard.
 */
data class LaneHazard(
    val type: HazardType,
    val yBottom: Float,
    val yTop: Float = 0f,
    /**
     * True when the hazard's bottom was clipped by the playfield ROI or the
     * player silhouette mask. A clipped bottom means the real object continues
     * lower than we can see; treat the reported yBottom as a ceiling, not a
     * finish line. The decision engine uses [PLAYER_MASK_TOP_SAFE] for such
     * hazards so a needed survival action does not wait for a bottom that the
     * runner is hiding.
     */
    val bottomClampedByMask: Boolean = false
)

/** Coins or power-ups in one lane. [yBottom] is the nearest one. */
data class LaneTarget(
    val yBottom: Float,
    val count: Int = 1
)

/**
 * Result of one local vision pass. This object has no Android dependencies.
 * The lanes are numbered 0 (left), 1 (centre), 2 (right).
 */
data class SceneAnalysis(
    val validGame: Boolean = false,
    val playerLane: Int? = null,
    val playerConfidence: Float = 0f,
    val hazards: Map<Int, LaneHazard> = emptyMap(),
    val coins: Map<Int, LaneTarget> = emptyMap(),
    val powerUps: Map<Int, LaneTarget> = emptyMap(),
    /** Number of coin-like blobs found in the whole playfield (not collected). */
    val coinCount: Int = 0,
    val powerUpCount: Int = 0,
    val overlayOverTrack: Boolean = false,
    val occludedFraction: Float = 0f,
    val nearEdgeDensity: Float = 0f
)
