package com.subwayautopilot.engine

import com.subwayautopilot.vision.HazardType
import com.subwayautopilot.vision.LaneHazard
import com.subwayautopilot.vision.Playfield
import com.subwayautopilot.vision.SceneAnalysis
import com.subwayautopilot.vision.SwipeAction
import kotlin.math.max
import kotlin.math.min
import kotlin.math.abs

/**
 * Pure decision logic for the autopilot.
 *
 * Time-to-impact uses the perspective of the runner view: screen depth is
 * 1 / (y - horizon), so the time to reach the runner is proportional to the
 * rise of that value. [rate] is learned from the motion of visible hazards.
 *
 * The old brain only looked at one hazard per lane. This version keeps that
 * behaviour for the old unit tests and adds a second layer: a simulated,
 * richer scene model can carry more than one obstacle per lane plus a small
 * look-ahead horizon. That richer model is only used when the scene carries
 * [SceneAnalysis.richHazards]; otherwise the old single-hazard path is kept
 * exactly as before for backward compatibility.
 */
class DecisionEngine {

    enum class ReasonCode {
        NONE,
        JUMP_LOW,
        SLIDE_HIGH,
        TRAIN_LEFT,
        TRAIN_RIGHT,
        HAZARD_LEFT,
        HAZARD_RIGHT,
        COIN_LEFT,
        COIN_RIGHT,
        POWER_LEFT,
        POWER_RIGHT
    }

    data class Decision(
        val action: SwipeAction,
        val reason: ReasonCode = ReasonCode.NONE,
        val previousLane: Int = -1,
        val newLane: Int = -1
    ) {
        val isLaneChange: Boolean
            get() = action == SwipeAction.LEFT || action == SwipeAction.RIGHT
    }

    private enum class Vertical { GROUND, JUMPING, SLIDING }

    var lane: Int = Playfield.CENTRE_LANE
        private set

    var estimatedCoins: Int = 0
        private set

    var latestDecision: Decision = Decision(SwipeAction.NONE)
        private set

    var latestDecisionAtMs: Long = NEG
        private set

    /** Depth rate: rise of 1 / (y - horizon) per second. Learned from screen motion. */
    var rate: Float = DEFAULT_RATE
        private set

    private var vertical = Vertical.GROUND
    private var verticalUntilMs = 0L
    private var lastJumpAtMs = NEG
    private var lastSlideAtMs = NEG
    private var lastLaneChangeAtMs = NEG
    private var lastCoinChangeAtMs = NEG
    private var lastStepMs = 0L

    private var validStreak = 0
    private var wasValid = false
    private var hadValidSession = false
    private var invalidSinceMs = 0L

    private val prevHazardY = FloatArray(Playfield.LANE_COUNT) { Float.NaN }
    private val prevHazardType = arrayOfNulls<HazardType>(Playfield.LANE_COUNT)

    private var pickupArmed = true
    private var lastPickupAtMs = NEG
    private var lastCountedCoinY = -1f

    /** Richer scene model, used by the simulator and the debug overlay.
     * Only present when the scene carries [SceneAnalysis.richHazards]. Otherwise
     * the old single-hazard [hazards] map is used, exactly as before.
     */
    var richScene: Map<Int, List<LaneHazard>>? = null
        private set

    fun reset(nowMs: Long, startLane: Int = Playfield.CENTRE_LANE) {
        lane = startLane.coerceIn(0, Playfield.LANE_COUNT - 1)
        estimatedCoins = 0
        latestDecision = Decision(SwipeAction.NONE)
        latestDecisionAtMs = NEG
        rate = DEFAULT_RATE
        vertical = Vertical.GROUND
        verticalUntilMs = 0L
        lastJumpAtMs = NEG
        lastSlideAtMs = NEG
        lastLaneChangeAtMs = NEG
        lastCoinChangeAtMs = NEG
        lastStepMs = nowMs
        validStreak = 0
        wasValid = false
        hadValidSession = false
        invalidSinceMs = nowMs
        prevHazardY.fill(Float.NaN)
        prevHazardType.fill(null)
        pickupArmed = true
        lastPickupAtMs = NEG
        lastCountedCoinY = -1f
    }

    fun onPaused(nowMs: Long) {
        vertical = Vertical.GROUND
        verticalUntilMs = 0L
        validStreak = 0
        wasValid = false
        lastLaneChangeAtMs = nowMs - LANE_COOLDOWN_MS - 1L
        lastStepMs = nowMs
        pickupArmed = true
        prevHazardY.fill(Float.NaN)
        prevHazardType.fill(null)
    }

    fun onResumed(nowMs: Long) {
        vertical = Vertical.GROUND
        verticalUntilMs = 0L
        validStreak = 0
        wasValid = false
        lastLaneChangeAtMs = nowMs - LANE_COOLDOWN_MS - 1L
        lastJumpAtMs = NEG
        lastSlideAtMs = NEG
        lastStepMs = nowMs
        pickupArmed = true
        prevHazardY.fill(Float.NaN)
        prevHazardType.fill(null)
    }

    fun onActionFailed(decision: Decision, nowMs: Long) {
        if (decision.action == SwipeAction.NONE) return
        if (decision.isLaneChange && lane == decision.newLane) {
            lane = decision.previousLane.coerceIn(0, Playfield.LANE_COUNT - 1)
            lastLaneChangeAtMs = nowMs - LANE_COOLDOWN_MS + RETRY_DELAY_MS
        }
        when (decision.action) {
            SwipeAction.UP -> {
                if (vertical == Vertical.JUMPING) {
                    vertical = Vertical.GROUND
                    verticalUntilMs = 0L
                    lastJumpAtMs = nowMs - JUMP_RETRY_MS
                }
            }
            SwipeAction.DOWN -> {
                if (vertical == Vertical.SLIDING) {
                    vertical = Vertical.GROUND
                    verticalUntilMs = 0L
                    lastSlideAtMs = nowMs - SLIDE_RETRY_MS
                }
            }
            else -> Unit
        }
    }

    fun isLatestDecisionFresh(nowMs: Long, windowMs: Long = 1100L): Boolean {
        return latestDecision.action != SwipeAction.NONE && nowMs - latestDecisionAtMs in 0..windowMs
    }

    fun step(
        scene: SceneAnalysis,
        nowMs: Long,
        dtMs: Long,
        collectCoins: Boolean
    ): Decision {
        val measuredDt = if (dtMs > 0L) dtMs else nowMs - lastStepMs
        val dt = (measuredDt.coerceIn(5L, 600L)) / 1000f
        lastStepMs = nowMs

        if (vertical != Vertical.GROUND && nowMs >= verticalUntilMs) {
            vertical = Vertical.GROUND
            verticalUntilMs = 0L
        }

        if (!scene.validGame) {
            validStreak = 0
            if (wasValid) {
                invalidSinceMs = nowMs
                wasValid = false
            }
            pickupArmed = true
            prevHazardY.fill(Float.NaN)
            prevHazardType.fill(null)

            if (hadValidSession && nowMs - invalidSinceMs > 2500L) {
                hadValidSession = false
                lane = Playfield.CENTRE_LANE
                estimatedCoins = 0
                rate = DEFAULT_RATE
                vertical = Vertical.GROUND
                verticalUntilMs = 0L
                lastJumpAtMs = NEG
                lastSlideAtMs = NEG
                lastLaneChangeAtMs = NEG
                lastCoinChangeAtMs = NEG
            }
            return Decision(SwipeAction.NONE)
        }

        if (!wasValid) {
            onSceneEntered(nowMs)
            wasValid = true
        }
        validStreak++
        if (!hadValidSession) {
            hadValidSession = true
            estimatedCoins = 0
        }

        updateRate(scene, dt)
        estimatePickups(scene, nowMs)

        if (validStreak < WARMUP_FRAMES) {
            return Decision(SwipeAction.NONE)
        }

        val current = lane
        val currentHazard = scene.hazards[current]
        val currentTti = ttiOf(currentHazard)

        // The camera pans for a moment after a lane change, so the next
        // frames still show the old layout. Wait until it settles.
        if (nowMs - lastLaneChangeAtMs < LANE_SETTLE_MS) {
            return Decision(SwipeAction.NONE)
        }

        if (currentHazard != null) {
            when (currentHazard.type) {
                HazardType.LOW_BARRIER -> {
                    if (currentTti <= JUMP_HORIZON_S) {
                        if (vertical != Vertical.JUMPING && nowMs - lastJumpAtMs >= JUMP_RETRY_MS) {
                            return issue(
                                Decision(SwipeAction.UP, ReasonCode.JUMP_LOW, current, current),
                                nowMs
                            )
                        }
                        return Decision(SwipeAction.NONE)
                    }
                }

                HazardType.HIGH_BARRIER -> {
                    if (currentTti <= SLIDE_HORIZON_S) {
                        if (vertical != Vertical.SLIDING && nowMs - lastSlideAtMs >= SLIDE_RETRY_MS) {
                            return issue(
                                Decision(SwipeAction.DOWN, ReasonCode.SLIDE_HIGH, current, current),
                                nowMs
                            )
                        }
                        return Decision(SwipeAction.NONE)
                    }
                }

                HazardType.TRAIN, HazardType.UNKNOWN -> {
                    if (currentTti <= LANE_CHANGE_HORIZON_S) {
                        val target = chooseHazardLane(scene, current, currentTti, collectCoins)
                            ?: return Decision(SwipeAction.NONE)
                        val left = target < current
                        val reason = if (currentHazard.type == HazardType.UNKNOWN) {
                            if (left) ReasonCode.HAZARD_LEFT else ReasonCode.HAZARD_RIGHT
                        } else {
                            if (left) ReasonCode.TRAIN_LEFT else ReasonCode.TRAIN_RIGHT
                        }
                        return issue(
                            Decision(
                                if (left) SwipeAction.LEFT else SwipeAction.RIGHT,
                                reason, current, target
                            ),
                            nowMs
                        )
                    }
                }
            }
        }

        if (collectCoins && currentTti >= COIN_SAFE_HORIZON_S) {
            return maybeSeekTreasure(scene, current, nowMs)
        }

        // Richer scene model: when the scene carries per-lane multiple hazards,
        // use a richer lane choice with look-ahead. The old single-hazard path
        // above is still used when richHazards is null, so existing tests are
        // untouched.
        if (scene.richHazards != null) {
            richScene = scene.richHazards
            val richer = stepRich(scene, current, nowMs, collectCoins)
            if (richer.action != SwipeAction.NONE || richer.reason != ReasonCode.NONE) {
                return richer
            }
        } else {
            richScene = null
        }

        return Decision(SwipeAction.NONE)
    }

    private fun onSceneEntered(nowMs: Long) {
        validStreak = 0
        vertical = Vertical.GROUND
        verticalUntilMs = 0L
        pickupArmed = true
        lastCountedCoinY = -1f
        prevHazardY.fill(Float.NaN)
        prevHazardType.fill(null)
        lastLaneChangeAtMs = nowMs - LANE_COOLDOWN_MS - 1L
        lastCoinChangeAtMs = nowMs - COIN_LANE_COOLDOWN_MS - 1L

        // Every run starts in the middle lane. The camera follows the runner,
        // so the screen cannot tell which world lane the runner is in.
        if (!hadValidSession) {
            lane = Playfield.CENTRE_LANE
        }
    }

    private fun updateRate(scene: SceneAnalysis, dt: Float) {
        var sum = 0f
        var samples = 0
        for (i in 0 until Playfield.LANE_COUNT) {
            val hazard = scene.hazards[i]
            val previousY = prevHazardY[i]
            val previousType = prevHazardType[i]
            if (hazard != null && !previousY.isNaN() && !hazard.bottomClampedByMask) {
                val delta = hazard.yBottom - previousY
                val sameFamily = previousType == null || previousType == hazard.type ||
                    (previousType != HazardType.TRAIN && previousType != HazardType.UNKNOWN &&
                        hazard.type != HazardType.TRAIN && hazard.type != HazardType.UNKNOWN)
                if (sameFamily && delta > 0.002f && hazard.yBottom < Playfield.COLLISION_Y + 0.15f) {
                    val observed = (Playfield.depth(previousY) - Playfield.depth(hazard.yBottom)) / dt
                    if (observed in MIN_OBSERVED_RATE..MAX_OBSERVED_RATE) {
                        sum += observed
                        samples++
                    }
                }
            }
            prevHazardY[i] = hazard?.yBottom ?: Float.NaN
            prevHazardType[i] = hazard?.type
        }

        if (samples > 0) {
            val observed = sum / samples
            rate = (rate * (1f - RATE_ALPHA) + observed * RATE_ALPHA)
                .coerceIn(MIN_RATE, MAX_RATE)
        }
    }

    private fun estimatePickups(scene: SceneAnalysis, nowMs: Long) {
        val coin = scene.coins[lane]
        if (coin == null) {
            pickupArmed = true
            return
        }
        if (coin.yBottom < 0.68f ||
            (lastCountedCoinY > 0f && coin.yBottom < lastCountedCoinY - 0.035f && coin.yBottom < 0.79f)
        ) {
            pickupArmed = true
        }
        if (!pickupArmed) return
        if (coin.yBottom < PICKUP_START_Y || coin.yBottom > PICKUP_END_Y) return
        if (nowMs - lastPickupAtMs < PICKUP_COOLDOWN_MS) return
        val hazard = scene.hazards[lane]
        if (hazard != null && hazard.yBottom > 0.69f) return

        estimatedCoins += coin.count.coerceIn(1, 8)
        lastPickupAtMs = nowMs
        lastCountedCoinY = coin.yBottom
        pickupArmed = false
    }

    private fun chooseHazardLane(
        scene: SceneAnalysis,
        current: Int,
        currentTti: Float,
        collectCoins: Boolean
    ): Int? {
        val candidates = intArrayOf(current - 1, current + 1)
            .filter { it in 0 until Playfield.LANE_COUNT }
        if (candidates.isEmpty()) return null

        val allowed = ArrayList<Int>(2)
        for (target in candidates) {
            val targetTti = ttiOf(scene.hazards[target])
            val clearEnough = targetTti > LANE_CHANGE_HORIZON_S + 0.15f
            val muchSafer = targetTti >= 0.55f &&
                (targetTti.isInfinite() || targetTti > currentTti + 0.30f)
            if (clearEnough || muchSafer) {
                allowed.add(target)
            }
        }
        if (allowed.isEmpty()) return null

        val bestTti = allowed.maxOf { ttiOf(scene.hazards[it]) }
        val nearBest = allowed.filter { target ->
            val tti = ttiOf(scene.hazards[target])
            if (bestTti.isInfinite()) {
                tti.isInfinite()
            } else {
                !tti.isInfinite() && bestTti - tti < 0.05f
            }
        }

        val currentCoinY = scene.coins[current]?.yBottom ?: -1f
        val currentPowerY = scene.powerUps[current]?.yBottom ?: -1f

        var chosen = nearBest.first()
        var bestBonus = -1f
        for (target in nearBest) {
            var bonus = 0f
            val power = scene.powerUps[target]
            if (power != null && power.yBottom > 0.46f) bonus += 2f
            if (collectCoins) {
                val coin = scene.coins[target]
                if (coin != null && coin.yBottom > 0.46f &&
                    coin.yBottom > currentCoinY + 0.03f && coin.yBottom > currentPowerY + 0.03f
                ) {
                    bonus += 1f
                }
            }
            if (target == Playfield.CENTRE_LANE) bonus += 0.25f
            if (bonus > bestBonus) {
                bestBonus = bonus
                chosen = target
            }
        }
        return chosen
    }

    private fun maybeSeekTreasure(scene: SceneAnalysis, current: Int, nowMs: Long): Decision {
        if (nowMs - lastCoinChangeAtMs < COIN_LANE_COOLDOWN_MS) return Decision(SwipeAction.NONE)
        if (nowMs - lastLaneChangeAtMs < COIN_LANE_HOLDOFF_MS) return Decision(SwipeAction.NONE)
        if (vertical != Vertical.GROUND) return Decision(SwipeAction.NONE)

        val currentCoin = scene.coins[current]
        val currentPower = scene.powerUps[current]
        val currentScore = maxOf(
            currentCoin?.let { it.yBottom } ?: -1f,
            currentPower?.let { it.yBottom + POWER_SCORE_BONUS } ?: -1f
        )

        var bestLane = -1
        var bestScore = currentScore + TREASURE_IMPROVEMENT
        var bestIsPower = false

        for (target in intArrayOf(current - 1, current + 1)) {
            if (target !in 0 until Playfield.LANE_COUNT) continue
            if (ttiOf(scene.hazards[target]) < COIN_SAFE_HORIZON_S) continue

            val coin = scene.coins[target]
            val power = scene.powerUps[target]
            val coinScore = coin?.let { if (it.yBottom in COIN_TARGET_MIN_Y..COIN_TARGET_MAX_Y) it.yBottom else -1f } ?: -1f
            val powerScore = power?.let {
                if (it.yBottom in COIN_TARGET_MIN_Y..COIN_TARGET_MAX_Y) it.yBottom + POWER_SCORE_BONUS else -1f
            } ?: -1f
            val score = maxOf(coinScore, powerScore)
            if (score > bestScore) {
                bestScore = score
                bestLane = target
                bestIsPower = powerScore >= coinScore && powerScore > 0f
            }
        }

        if (bestLane < 0) return Decision(SwipeAction.NONE)
        val left = bestLane < current
        val reason = when {
            bestIsPower && left -> ReasonCode.POWER_LEFT
            bestIsPower -> ReasonCode.POWER_RIGHT
            left -> ReasonCode.COIN_LEFT
            else -> ReasonCode.COIN_RIGHT
        }
        return issue(
            Decision(
                if (left) SwipeAction.LEFT else SwipeAction.RIGHT,
                reason, current, bestLane
            ),
            nowMs,
            treasureChange = true
        )
    }

    private fun issue(decision: Decision, nowMs: Long, treasureChange: Boolean = false): Decision {
        when (decision.action) {
            SwipeAction.LEFT, SwipeAction.RIGHT -> {
                lane = decision.newLane
                lastLaneChangeAtMs = nowMs
                lastCoinChangeAtMs = if (treasureChange) nowMs else maxOf(lastCoinChangeAtMs, nowMs)
                pickupArmed = true
            }
            SwipeAction.UP -> {
                vertical = Vertical.JUMPING
                verticalUntilMs = nowMs + JUMP_STATE_MS
                lastJumpAtMs = nowMs
            }
            SwipeAction.DOWN -> {
                vertical = Vertical.SLIDING
                verticalUntilMs = nowMs + SLIDE_STATE_MS
                lastSlideAtMs = nowMs
            }
            SwipeAction.NONE -> return decision
        }
        latestDecision = decision
        latestDecisionAtMs = nowMs
        return decision
    }

    private fun ttiOf(hazard: LaneHazard?): Float {
        if (hazard == null) return Float.POSITIVE_INFINITY
        val yBottom = if (hazard.bottomClampedByMask) Playfield.PLAYER_MASK_TOP else hazard.yBottom
        val tti = (Playfield.depth(yBottom) - Playfield.depth(Playfield.COLLISION_Y)) / rate
        return max(0f, tti)
    }

    /** Richer step path used when [SceneAnalysis.richHazards] is present.
     * It evaluates all hazards per lane and picks a lane with look-ahead.
     * The old path is still used when richHazards is null.
     */
    private fun stepRich(
        scene: SceneAnalysis,
        current: Int,
        nowMs: Long,
        collectCoins: Boolean
    ): Decision {
        if (nowMs - lastLaneChangeAtMs < LANE_SETTLE_MS) {
            return Decision(SwipeAction.NONE)
        }

        val currentHazards = scene.richHazards?.get(current) ?: emptyList()
        val currentNearest = currentHazards.minByOrNull { it.yBottom }
        val currentTti = ttiOfRich(currentNearest)

        // Vertical actions first: low barrier -> jump, high barrier -> slide.
        when (currentNearest?.type) {
            HazardType.LOW_BARRIER -> {
                if (currentTti <= JUMP_HORIZON_S) {
                    if (vertical != Vertical.JUMPING && nowMs - lastJumpAtMs >= JUMP_RETRY_MS) {
                        return issue(
                            Decision(SwipeAction.UP, ReasonCode.JUMP_LOW, current, current),
                            nowMs
                        )
                    }
                    return Decision(SwipeAction.NONE)
                }
            }
            HazardType.HIGH_BARRIER -> {
                if (currentTti <= SLIDE_HORIZON_S) {
                    if (vertical != Vertical.SLIDING && nowMs - lastSlideAtMs >= SLIDE_RETRY_MS) {
                        return issue(
                            Decision(SwipeAction.DOWN, ReasonCode.SLIDE_HIGH, current, current),
                            nowMs
                        )
                    }
                    return Decision(SwipeAction.NONE)
                }
            }
            else -> Unit
        }

        // Lane change for any train/unknown hazard that is close enough.
        if (currentNearest != null &&
            (currentNearest.type == HazardType.TRAIN || currentNearest.type == HazardType.UNKNOWN) &&
            currentTti <= LANE_CHANGE_HORIZON_S
        ) {
            val target = chooseLaneRich(scene, current, nowMs, collectCoins)
                ?: return Decision(SwipeAction.NONE)
            val left = target < current
            val reason = when (currentNearest.type) {
                HazardType.TRAIN -> if (left) ReasonCode.TRAIN_LEFT else ReasonCode.TRAIN_RIGHT
                HazardType.UNKNOWN -> if (left) ReasonCode.HAZARD_LEFT else ReasonCode.HAZARD_RIGHT
                else -> ReasonCode.NONE
            }
            return issue(
                Decision(
                    if (left) SwipeAction.LEFT else SwipeAction.RIGHT,
                    reason, current, target
                ),
                nowMs
            )
        }

        // Coins when safe.
        if (collectCoins && currentTti >= COIN_SAFE_HORIZON_S) {
            return maybeSeekTreasure(scene, current, nowMs)
        }

        return Decision(SwipeAction.NONE)
    }

    private fun ttiOfRich(hazard: LaneHazard?): Float {
        if (hazard == null) return Float.POSITIVE_INFINITY
        val yBottom = if (hazard.bottomClampedByMask) Playfield.PLAYER_MASK_TOP else hazard.yBottom
        val tti = (Playfield.depth(yBottom) - Playfield.depth(Playfield.COLLISION_Y)) / rate
        return max(0f, tti)
    }

    /** Choose a lane from the richer per-lane hazard model.
     * Looks ahead along each target lane using the nearest hazard in that lane.
     */
    private fun chooseLaneRich(
        scene: SceneAnalysis,
        current: Int,
        nowMs: Long,
        collectCoins: Boolean
    ): Int? {
        val rich = scene.richHazards ?: return null
        val candidates = intArrayOf(current - 1, current + 1)
            .filter { it in 0 until Playfield.LANE_COUNT }
        if (candidates.isEmpty()) return null

        val allowed = ArrayList<Int>(2)
        for (target in candidates) {
            val nearest = nearestHazardInLane(rich, target)
            val tti = ttiOfRich(nearest)
            val clearEnough = tti > LANE_CHANGE_HORIZON_S + 0.15f
            val muchSafer = tti >= 0.55f &&
                (tti.isInfinite() || tti > ttiOfRich(nearestHazardInLane(rich, current)) + 0.30f)
            if (clearEnough || muchSafer) {
                allowed.add(target)
            }
        }
        if (allowed.isEmpty()) return null

        // Prefer the lane with the largest TTI, break ties toward centre.
        var bestTti = -1f
        var bestLane = -1
        for (target in allowed) {
            val nearest = nearestHazardInLane(rich, target)
            val tti = ttiOfRich(nearest)
            val key = if (tti.isInfinite()) 1e9f else tti
            if (key > bestTti || (key == bestTti && target == Playfield.CENTRE_LANE && bestLane != Playfield.CENTRE_LANE)) {
                bestTti = key
                bestLane = target
            }
        }
        return bestLane
    }

    private fun nearestHazardInLane(
        rich: Map<Int, List<LaneHazard>>,
        lane: Int
    ): LaneHazard? {
        val list = rich[lane] ?: return null
        return list.minByOrNull { it.yBottom }
    }

    companion object {
        private const val NEG = Long.MIN_VALUE / 4
        private const val RETRY_DELAY_MS = 40L

        const val DEFAULT_RATE = 3.2f
        const val MIN_RATE = 0.6f
        const val MAX_RATE = 12f
        private const val MIN_OBSERVED_RATE = 0.5f
        private const val MAX_OBSERVED_RATE = 14f
        private const val RATE_ALPHA = 0.30f

        const val LANE_CHANGE_HORIZON_S = 0.85f
        const val JUMP_HORIZON_S = 0.35f
        const val SLIDE_HORIZON_S = 0.35f
        const val COIN_SAFE_HORIZON_S = 1.00f

        const val JUMP_STATE_MS = 650L
        const val SLIDE_STATE_MS = 540L
        const val LANE_SETTLE_MS = 260L
        const val LANE_COOLDOWN_MS = 240L
        const val JUMP_RETRY_MS = 180L
        const val SLIDE_RETRY_MS = 160L
        const val COIN_LANE_COOLDOWN_MS = 1100L
        private const val COIN_LANE_HOLDOFF_MS = 450L

        // The first 3 valid frames after start or resume are ignored because
        // the capture pipeline and the rate estimate are not stable yet.
        private const val WARMUP_FRAMES = 4

        private const val PICKUP_START_Y = 0.72f
        private const val PICKUP_END_Y = 0.84f
        private const val PICKUP_COOLDOWN_MS = 280L

        private const val COIN_TARGET_MIN_Y = 0.48f
        private const val COIN_TARGET_MAX_Y = 0.72f
        private const val TREASURE_IMPROVEMENT = 0.045f
        private const val POWER_SCORE_BONUS = 0.04f
    }
}
