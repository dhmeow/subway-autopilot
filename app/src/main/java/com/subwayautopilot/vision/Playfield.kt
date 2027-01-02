package com.subwayautopilot.vision

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Screen geometry of the 3-lane runner view, measured from Subway Surfers
 * gameplay frames (886 x 1920, 30 fps):
 *
 * - all track rails meet at the vanishing point ([HORIZON_X], [HORIZON_Y]);
 * - the camera follows the runner, so the runner's own lane is drawn near the
 *   screen centre and the neighbouring lanes fan out by [LANE_SPREAD_SLOPE]
 *   per unit of (y - HORIZON_Y);
 * - a lane cell is half a lane spread wide on each side; the rails of a track
 *   span [TRACK_HALF_SLOPE] per unit of (y - HORIZON_Y);
 * - the runner's head starts at [PLAYER_MASK_TOP], the wide coat below
 *   [PLAYER_BODY_TOP].
 */
object Playfield {
    const val LANE_COUNT = 3
    const val LEFT_LANE = 0
    const val CENTRE_LANE = 1
    const val RIGHT_LANE = 2

    const val HORIZON_X = 0.446f
    const val HORIZON_Y = 0.236f
    const val PLAYER_Y = 0.80f
    const val ROI_TOP = 0.31f
    const val ROI_BOTTOM = 0.82f
    const val COLLISION_Y = 0.70f
    const val CENTRE_SLOPE = 0.099f
    const val LANE_SPREAD_SLOPE = 1.268f
    const val TRACK_HALF_SLOPE = 0.29f
    const val PLAYER_MASK_TOP = 0.56f
    const val PLAYER_MASK_HALF = 0.13f
    const val PLAYER_BODY_TOP = 0.63f
    const val PLAYER_BODY_HALF = 0.30f

    fun progress(y: Float): Float {
        val value = (y - HORIZON_Y) / (PLAYER_Y - HORIZON_Y)
        return value.coerceIn(0f, 1.3f)
    }

    /** Inverse screen depth. Grows as an object gets closer. */
    fun depth(y: Float): Float = 1f / max(0.02f, y - HORIZON_Y)

    /** Half width of a lane cell (cells touch each other). */
    fun laneHalfWidth(y: Float): Float =
        max(0.015f, 0.5f * LANE_SPREAD_SLOPE * (y - HORIZON_Y))

    /** Half width of the rails of one track. */
    fun trackHalfWidth(y: Float): Float =
        max(0.0f, TRACK_HALF_SLOPE * (y - HORIZON_Y))

    fun laneCenterX(lane: Int, y: Float, playerLane: Int = CENTRE_LANE): Float {
        val hint = playerLane.coerceIn(0, LANE_COUNT - 1)
        return HORIZON_X + (CENTRE_SLOPE + LANE_SPREAD_SLOPE * (lane - hint)) * (y - HORIZON_Y)
    }

    fun nearestLane(x: Float, y: Float, playerLane: Int = CENTRE_LANE): Int {
        val hint = playerLane.coerceIn(0, LANE_COUNT - 1)
        val base = laneCenterX(hint, y, hint)
        val span = LANE_SPREAD_SLOPE * (y - HORIZON_Y)
        if (span < 0.01f) return hint
        return (hint + ((x - base) / span).roundToInt()).coerceIn(0, LANE_COUNT - 1)
    }
}
