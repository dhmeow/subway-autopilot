package com.subwayautopilot.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Shared perspective model of the Subway Surfers playfield.
 *
 * The screen is portrait. The three tracks converge at a horizon point above
 * the centre of the screen. A lane is a trapezoid in that perspective. All
 * values are normalised, so they do not depend on the capture resolution.
 *
 * Depth ([progress]) is linear in screen Y and drives reaction timing.
 * Lateral spread ([lateralProgress]) uses a lower exponent because the side
 * lanes fan out quickly above the runner; screenshots show side-lane
 * obstacles already far from the centre by mid-screen.
 */
object Playfield {
    const val LANE_COUNT = 3
    const val LEFT_LANE = 0
    const val CENTRE_LANE = 1
    const val RIGHT_LANE = 2

    /** Vanishing point height. */
    const val HORIZON_Y = 0.345f

    /** Height of the player's feet / lane reference line. */
    const val PLAYER_Y = 0.82f

    /** Vision only looks at rows from here down. */
    const val ROI_TOP = 0.44f

    /**
     * Vision stops here, above the runner's feet. Anything that first appears
     * lower is already too close to react to, and the lower area belongs to
     * the runner's own body.
     */
    const val ROI_BOTTOM = 0.75f

    /** Side-lane centre offset and half lane width at the player line. */
    const val LANE_OFFSET_NEAR = 0.30f
    const val LANE_HALF_WIDTH_NEAR = 0.126f

    /** How fast the lanes fan out laterally. Lower means wider earlier. */
    private const val LATERAL_FAN = 0.35f

    /**
     * A hazard whose bottom edge reaches this height is treated as a
     * collision. It is slightly above the player's feet so the engine keeps
     * a safety margin.
     */
    const val COLLISION_Y = 0.765f

    /**
     * Height of the playfield region that is occluded by the runner's own
     * silhouette in the current lane. A hazard whose visible bottom stops here
     * is still approaching; its true time-to-impact uses at least the screen
     * distance from this line to the collision line.
     */
    const val PLAYER_MASK_TOP_SAFE = 0.62f


    fun progress(y: Float): Float {
        val value = (y - HORIZON_Y) / (PLAYER_Y - HORIZON_Y)
        return value.coerceIn(0f, 1.3f)
    }

    /** Lateral fan-out factor: 0 at the horizon, 1 at the player line. */
    fun lateralProgress(y: Float): Float {
        return progress(y).coerceIn(0f, 1f).pow(LATERAL_FAN)
    }

    fun laneCenterX(lane: Int, y: Float): Float {
        return 0.5f + (lane - CENTRE_LANE) * LANE_OFFSET_NEAR * lateralProgress(y)
    }

    fun laneHalfWidth(y: Float): Float {
        return max(0.004f, LANE_HALF_WIDTH_NEAR * lateralProgress(y))
    }

    /**
     * Nearest lane to a screen point. Never null: coins and power-ups far to
     * the side still belong to the nearest track.
     */
    fun nearestLane(x: Float, y: Float): Int {
        val t = lateralProgress(y)
        if (t < 0.06f) return CENTRE_LANE
        val u = (x - 0.5f) / (LANE_OFFSET_NEAR * t)
        return u.roundToInt().coerceIn(-1, 1) + 1
    }

    /**
     * Converts a screen point to a lane, or null when it is between lanes.
     */
    fun laneAt(x: Float, y: Float): Int? {
        val t = lateralProgress(y)
        if (t < 0.06f) return null
        val u = (x - 0.5f) / (LANE_OFFSET_NEAR * t)
        val rounded = u.roundToInt()
        if (rounded !in -1..1) return null
        if (abs(u - rounded) > 0.45f) return null
        return rounded + 1
    }

    /** Returns true when (x, y) is inside the trapezoid of [lane]. */
    fun isInLane(lane: Int, x: Float, y: Float, widthFactor: Float = 1f): Boolean {
        val t = lateralProgress(y)
        if (t < 0.06f) return false
        return abs(x - laneCenterX(lane, y)) <= laneHalfWidth(y) * widthFactor
    }
}
