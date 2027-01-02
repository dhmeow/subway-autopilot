package com.subwayautopilot.sim

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.subwayautopilot.vision.HazardType
import com.subwayautopilot.vision.LaneHazard
import com.subwayautopilot.vision.LaneTarget
import com.subwayautopilot.vision.Playfield
import com.subwayautopilot.vision.SceneAnalysis
import com.subwayautopilot.vision.SwipeAction
import com.subwayautopilot.vision.SimDebug
import com.subwayautopilot.vision.SimDebugHazard
import com.subwayautopilot.vision.LaneCell
import kotlin.math.roundToInt
import kotlin.math.max

/** One synthetic frame for the offline simulator.

 * It builds a fake Subway Surfers runner view: a brown track, three lanes,
 * a player in one lane, and a list of fake obstacles per lane. The bitmap is
 * real ARGB_8888, so the real [com.subwayautopilot.vision.VisionAnalyzer] can
 * consume it, but the geometry is controlled by this class so we can set up
 * specific scenarios and read them back.
 *
 * The frame is 886 x 1920 because that is the size of the gameplay frames in
 * /tmp/game2/full, and Playfield was measured from those frames.
 */
data class SimFrame(
    val frameIndex: Int,
    val elapsedMs: Long,
    val playerLane: Int,
    /** Lane index 0..2. Only used when the scene is valid. */
    val sceneValid: Boolean = true,
    /** Per-lane fake hazards. One entry per obstacle in that lane, front to back. */
    val hazards: List<SimHazard> = emptyList(),
    /** Per-lane fake coins as a single target. */
    val coins: Map<Int, LaneTarget> = emptyMap(),
    /** Per-lane fake power-ups as a single target. */
    val powerUps: Map<Int, LaneTarget> = emptyMap(),
    /** When true, the vision pass sees a "blind" overlay over the track. */
    val overlayOverTrack: Boolean = false
) {
    fun toAnalysis(playerLaneHint: Int): SceneAnalysis {
        if (!sceneValid) {
            return SceneAnalysis(validGame = false)
        }
        // Single-hazard map: keep the nearest hazard per lane (largest yBottom),
        // matching the real VisionAnalyzer behaviour.
        val hazards = HashMap<Int, LaneHazard>()
        val rich = HashMap<Int, MutableList<LaneHazard>>()
        for (h in hazardsList()) {
            val lh = h.toLaneHazard()
            rich.getOrPut(h.lane) { mutableListOf() }.add(lh)
            val existing = hazards[h.lane]
            if (existing == null || lh.yBottom > existing.yBottom) {
                hazards[h.lane] = lh
            }
        }
        return SceneAnalysis(
            validGame = true,
            playerLane = playerLane.takeIf { it in 0 until Playfield.LANE_COUNT },
            playerConfidence = 1f,
            hazards = hazards,
            coins = coins,
            powerUps = powerUps,
            coinCount = coins.values.sumOf { it.count },
            powerUpCount = powerUps.values.sumOf { it.count },
            overlayOverTrack = overlayOverTrack,
            richHazards = rich.ifEmpty { null }
        )
    }

    private fun hazardsList(): List<SimHazard> {
        return hazards.sortedWith(compareBy({ it.lane }, { -it.yBottom }))
    }

    /** Build a debug packet for the overlay and the trace.
     * Uses the given rate to estimate TTI for each hazard.
     */
    fun toDebug(rate: Float, playerX: Float): SimDebug {
        val cells = (0 until Playfield.LANE_COUNT).map { lane ->
            val y = Playfield.PLAYER_Y
            val half = Playfield.laneHalfWidth(y)
            val cx = Playfield.laneCenterX(lane, y, playerLane)
            LaneCell(
                lane = lane,
                left = (cx - half).coerceIn(0f, 1f),
                right = (cx + half).coerceIn(0f, 1f),
                top = Playfield.ROI_TOP,
                bottom = Playfield.ROI_BOTTOM
            )
        }
        val hazards = this.hazards.map { h ->
            val x = Playfield.laneCenterX(h.lane, h.yBottom, playerLane)
            val half = Playfield.laneHalfWidth(h.yBottom)
            val tti = if (h.bottomClampedByMask) {
                ttiAt(Playfield.PLAYER_MASK_TOP, rate)
            } else {
                ttiAt(h.yBottom, rate)
            }
            SimDebugHazard(
                lane = h.lane,
                type = h.type,
                left = (x - half).coerceIn(0f, 1f),
                right = (x + half).coerceIn(0f, 1f),
                top = h.yTop.coerceIn(0f, 1f),
                bottom = h.yBottom.coerceIn(0f, 1f),
                tti = tti,
                primary = h.primaryInLane
            )
        }
        return SimDebug(
            laneCells = cells,
            hazards = hazards,
            playerLane = playerLane,
            playerX = playerX,
            horizonX = Playfield.HORIZON_X,
            horizonY = Playfield.HORIZON_Y,
            ttiPerLane = (0 until Playfield.LANE_COUNT).associate { lane ->
                lane to ttiOfNearest(lane, rate)
            },
            chosenLane = -1,
            decisionReason = "",
            source = "sim"
        )
    }

    private fun ttiAt(y: Float, rate: Float): Float {
        val tti = (Playfield.depth(y) - Playfield.depth(Playfield.COLLISION_Y)) / rate
        return kotlin.math.max(0f, tti)
    }

    private fun ttiOfNearest(lane: Int, rate: Float): Float {
        val nearest = hazards.filter { it.lane == lane }.minByOrNull { it.yBottom }
        return if (nearest == null) Float.POSITIVE_INFINITY else ttiAt(nearest.yBottom, rate)
    }
}

data class SimHazard(
    val lane: Int,
    val type: HazardType,
    val yBottom: Float,
    val yTop: Float = 0f,
    val bottomClampedByMask: Boolean = false,
    /** When true, the vision sees this as "the nearest in the lane". */
    val primaryInLane: Boolean = false
) {
    fun toLaneHazard(): LaneHazard =
        LaneHazard(type, yBottom, yTop, bottomClampedByMask)
}

/** A tiny simulation universe that can run the real vision + decision path on
 * synthetic frames.
 *
 * It owns the fake player, the fake swipe confirmation latency, the fake
 * obstacle motion, and the trace. It does not touch any Android service or
 * accessibility code. That keeps the test desktop-only.
 */
class SimUniverse(
    val width: Int = 886,
    val height: Int = 1920,
    val fps: Float = 30f
) {
    val frameTimeMs = (1000f / fps).roundToInt().toLong()

    var playerLane: Int = Playfield.CENTRE_LANE
    var swipeConfirmedLane: Int = playerLane
    var vertical: VerticalState = VerticalState.GROUND
    var verticalUntilMs: Long = 0L
    var estimatedCoins: Int = 0
    var frameIndex: Int = 0
    var elapsedMs: Long = 0L

    /** Real obstacles the simulator moves forward each frame. */
    var obstacles: List<SimHazard> = emptyList()

    private val frames = mutableListOf<SimFrameRecord>()

    fun reset(startLane: Int = Playfield.CENTRE_LANE) {
        playerLane = startLane.coerceIn(0, Playfield.LANE_COUNT - 1)
        swipeConfirmedLane = playerLane
        vertical = VerticalState.GROUND
        verticalUntilMs = 0L
        estimatedCoins = 0
        frameIndex = 0
        elapsedMs = 0L
        obstacles = emptyList()
        frames.clear()
    }

    /** Advance one frame, apply fake swipe confirmations, move obstacles, and
     * return the analysis that the real brain should see.
     */
    fun advance(decision: SimDecision): SimFrame {
        val startLane = playerLane
        applyDecision(decision, elapsedMs)
        moveObstacles()
        val frame = buildFrame()
        frames.add(SimFrameRecord(frame.frameIndex, frame.elapsedMs, decision, frame.playerLane, playerLane))
        frameIndex++
        elapsedMs += frameTimeMs
        return frame
    }

    private fun applyDecision(decision: SimDecision, nowMs: Long) {
        when (decision.action) {
            SwipeAction.LEFT -> {
                playerLane = (playerLane - 1).coerceIn(0, Playfield.LANE_COUNT - 1)
                swipeConfirmedLane = playerLane
            }
            SwipeAction.RIGHT -> {
                playerLane = (playerLane + 1).coerceIn(0, Playfield.LANE_COUNT - 1)
                swipeConfirmedLane = playerLane
            }
            SwipeAction.UP -> {
                if (vertical == VerticalState.GROUND) {
                    vertical = VerticalState.JUMPING
                    verticalUntilMs = nowMs + 650L
                }
            }
            SwipeAction.DOWN -> {
                if (vertical == VerticalState.GROUND) {
                    vertical = VerticalState.SLIDING
                    verticalUntilMs = nowMs + 540L
                }
            }
            SwipeAction.NONE -> {
                if (nowMs >= verticalUntilMs) {
                    vertical = VerticalState.GROUND
                    verticalUntilMs = 0L
                }
            }
        }
    }

    private fun moveObstacles() {
        val speed = 0.00015f
        obstacles = obstacles.map { h ->
            val newY = h.yBottom + speed
            if (newY > Playfield.PLAYER_Y + 0.05f) h.copy(yBottom = newY, primaryInLane = false)
            else h.copy(yBottom = newY)
        }.filter { it.yBottom < Playfield.PLAYER_Y + 0.2f }
    }

    private fun buildFrame(): SimFrame {
        val hazards = obstacles.groupBy { it.lane }.mapValues { (_, list) ->
            list.sortedWith(compareByDescending { it.yBottom })
        }
        val frameHazards = mutableListOf<SimHazard>()
        for ((lane, list) in hazards) {
            for (h in list) {
                frameHazards.add(h.copy(primaryInLane = list.first() == h))
            }
        }
        return SimFrame(
            frameIndex = frameIndex,
            elapsedMs = elapsedMs,
            playerLane = playerLane,
            sceneValid = true,
            hazards = frameHazards,
            coins = emptyMap(),
            powerUps = emptyMap(),
            overlayOverTrack = false
        )
    }

    fun bitmap(frame: SimFrame): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(40, 30, 20))
        drawTrack(canvas)
        drawPlayer(canvas, frame)
        drawHazards(canvas, frame)
        return bitmap
    }

    private fun drawTrack(canvas: Canvas) {
        val paint = Paint().apply { style = Paint.Style.FILL }
        paint.color = Color.rgb(150, 120, 90)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.color = Color.rgb(120, 95, 70)
        for (lane in 0 until Playfield.LANE_COUNT) {
            val cx = Playfield.laneCenterX(lane, Playfield.PLAYER_Y) * width
            canvas.drawLine(cx, 0f, cx, height.toFloat(), paint)
        }
    }

    private fun drawPlayer(canvas: Canvas, frame: SimFrame) {
        val laneX = Playfield.laneCenterX(frame.playerLane, Playfield.PLAYER_Y) * width
        val paint = Paint().apply { style = Paint.Style.FILL }
        paint.color = Color.rgb(200, 60, 60)
        canvas.drawCircle(laneX, Playfield.PLAYER_Y * height, 20f, paint)
    }

    private fun drawHazards(canvas: Canvas, frame: SimFrame) {
        val paint = Paint().apply { style = Paint.Style.FILL }
        for (h in frame.hazards) {
            val x = Playfield.laneCenterX(h.lane, h.yBottom) * width
            val y = h.yBottom * height
            paint.color = when (h.type) {
                HazardType.LOW_BARRIER -> Color.rgb(220, 200, 60)
                HazardType.HIGH_BARRIER -> Color.rgb(220, 120, 60)
                HazardType.TRAIN -> Color.rgb(80, 80, 80)
                HazardType.UNKNOWN -> Color.rgb(180, 60, 180)
            }
            canvas.drawRect(
                x - 15f, y - 30f,
                x + 15f, y,
                paint
            )
        }
    }

    fun trace(): List<SimFrameRecord> = frames.toList()
}

data class SimFrameRecord(
    val frameIndex: Int,
    val elapsedMs: Long,
    val decision: SimDecision,
    val decisionLaneBefore: Int,
    val playerLane: Int
)

enum class VerticalState {
    GROUND, JUMPING, SLIDING
}

data class SimDecision(
    val action: SwipeAction,
    val reason: com.subwayautopilot.engine.DecisionEngine.ReasonCode = com.subwayautopilot.engine.DecisionEngine.ReasonCode.NONE,
    val previousLane: Int = -1,
    val newLane: Int = -1
)
