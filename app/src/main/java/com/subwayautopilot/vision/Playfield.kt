package com.subwayautopilot.vision

import kotlin.math.roundToInt

/**
 * Screen geometry of the 3-lane runner view, measured from gameplay frames:
 *
 * - the tracks meet at the horizon row [HORIZON_Y];
 * - every track is [LANE_WIDTH_SLOPE] wide per unit of (y - HORIZON_Y);
 * - the camera follows the runner, so the runner's own track sits at
 *   [LANE_CENTER_X] + [LANE_CAMERA_SHIFT] per lane away from the centre, and
 *   the neighbouring tracks fan out from there.
 */
object Playfield {
    const val LANE_COUNT = 3
    const val LEFT_LANE = 0
    const val CENTRE_LANE = 1
    const val RIGHT_LANE = 2

    const val HORIZON_Y = 0.22f
    const val PLAYER_Y = 0.82f
    const val ROI_TOP = 0.40f
    const val ROI_BOTTOM = 0.80f
    const val COLLISION_Y = 0.70f
    const val LANE_CENTER_X = 0.488f
    const val LANE_WIDTH_SLOPE = 0.57f
    const val LANE_CAMERA_SHIFT = 0.19f
    const val PLAYER_MASK_TOP = 0.55f
    const val PLAYER_MASK_HALF = 0.19f

    fun progress(y: Float): Float {
        val value = (y - HORIZON_Y) / (PLAYER_Y - HORIZON_Y)
        return value.coerceIn(0f, 1.3f)
    }

    /** Inverse screen depth. Grows as an object gets closer. */
    fun depth(y: Float): Float = 1f / maxOf(0.02f, y - HORIZON_Y)

    fun laneHalfWidth(y: Float): Float = maxOf(0.015f, 0.5f * LANE_WIDTH_SLOPE * (y - HORIZON_Y))

    fun laneCenterX(lane: Int, y: Float, playerLane: Int = CENTRE_LANE): Float {
        val hint = playerLane.coerceIn(0, LANE_COUNT - 1)
        return LANE_CENTER_X +
            LANE_CAMERA_SHIFT * (hint - CENTRE_LANE) +
            (lane - hint) * LANE_WIDTH_SLOPE * (y - HORIZON_Y)
    }

    fun nearestLane(x: Float, y: Float, playerLane: Int = CENTRE_LANE): Int {
        val hint = playerLane.coerceIn(0, LANE_COUNT - 1)
        val span = LANE_WIDTH_SLOPE * (y - HORIZON_Y)
        if (span < 0.01f) return hint
        val base = LANE_CENTER_X + LANE_CAMERA_SHIFT * (hint - CENTRE_LANE)
        return (hint + ((x - base) / span).roundToInt()).coerceIn(0, LANE_COUNT - 1)
    }
}
