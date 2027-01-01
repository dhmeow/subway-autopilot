package com.subwayautopilot.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

object Playfield {
    const val LANE_COUNT = 3
    const val LEFT_LANE = 0
    const val CENTRE_LANE = 1
    const val RIGHT_LANE = 2

    const val HORIZON_Y = 0.345f
    const val PLAYER_Y = 0.82f
    const val ROI_TOP = 0.44f
    const val ROI_BOTTOM = 0.75f
    const val LANE_OFFSET_NEAR = 0.30f
    const val LANE_HALF_WIDTH_NEAR = 0.126f
    private const val LATERAL_FAN = 0.35f
    const val COLLISION_Y = 0.765f
    const val PLAYER_MASK_TOP_SAFE = 0.62f

    fun progress(y: Float): Float {
        val value = (y - HORIZON_Y) / (PLAYER_Y - HORIZON_Y)
        return value.coerceIn(0f, 1.3f)
    }

    fun lateralProgress(y: Float): Float {
        return progress(y).coerceIn(0f, 1f).pow(LATERAL_FAN)
    }

    fun laneCenterX(lane: Int, y: Float): Float {
        return 0.5f + (lane - CENTRE_LANE) * LANE_OFFSET_NEAR * lateralProgress(y)
    }

    fun laneHalfWidth(y: Float): Float {
        return max(0.004f, LANE_HALF_WIDTH_NEAR * lateralProgress(y))
    }

    fun nearestLane(x: Float, y: Float): Int {
        val t = lateralProgress(y)
        if (t < 0.06f) return CENTRE_LANE
        val u = (x - 0.5f) / (LANE_OFFSET_NEAR * t)
        return u.roundToInt().coerceIn(-1, 1) + 1
    }

    fun laneAt(x: Float, y: Float): Int? {
        val t = lateralProgress(y)
        if (t < 0.06f) return null
        val u = (x - 0.5f) / (LANE_OFFSET_NEAR * t)
        val rounded = u.roundToInt()
        if (rounded !in -1..1) return null
        if (abs(u - rounded) > 0.45f) return null
        return rounded + 1
    }

    fun isInLane(lane: Int, x: Float, y: Float, widthFactor: Float = 1f): Boolean {
        val t = lateralProgress(y)
        if (t < 0.06f) return false
        return abs(x - laneCenterX(lane, y)) <= laneHalfWidth(y) * widthFactor
    }
}
