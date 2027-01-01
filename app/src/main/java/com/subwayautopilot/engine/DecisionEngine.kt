package com.subwayautopilot.engine

import com.subwayautopilot.vision.HazardType
import com.subwayautopilot.vision.LaneHazard
import com.subwayautopilot.vision.Playfield
import com.subwayautopilot.vision.SceneAnalysis
import com.subwayautopilot.vision.SwipeAction

/**
 * Pure decision logic for the autopilot. It has no Android dependencies and
 * can be unit-tested with synthetic scenes.
 *
 * Priority:
 *  1. Do not collide: jump low barriers, slide under high barriers, change
 *     lane for trains.
 *  2. Do not change lanes for no reason or into a blocked lane.
 *  3. Change lane for coins / power-ups only when both lanes are clear.
 *
 * The engine keeps an internal lane and vertical state. It updates that state
 * optimistically when it returns an action. If the gesture could not be sent,
 * the service calls [onActionFailed] to roll the state back.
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

    /** Smoothed downward speed of hazards, in normalised screen heights/second. */
    var speed: Float = DEFAULT_SPEED
        private set

    private var vertical = Vertical.GROUND
    private var verticalUntilMs = 0L
    private var lastJumpAtMs = NEG
    private var lastSlideAtMs = NEG
    private var lastLaneChangeAtMs = NEG
    private var lastCoinChangeAtMs = NEG
    private var lastStepMs = 0L
    private var lastSpeedObservationMs = NEG

    private var validStreak = 0
    private var wasValid = false
    private var hadValidSession = false
    private var invalidSinceMs = 0L
    private var runStartMs = 0L

    private val prevHazardY = FloatArray(Playfield.LANE_COUNT) { Float.NaN }
    private val prevHazardType = arrayOfNulls<HazardType>(Playfield.LANE_COUNT)

    private var visualCandidateLane = -1
    private var visualCandidateFrames = 0

    private var pickupArmed = true
    private var lastPickupAtMs = NEG
    private var lastCountedCoinY = -1f

    /** Call when autopilot starts or fully restarts. */
    fun reset(nowMs: Long, startLane: Int = Playfield.CENTRE_LANE) {
        lane = startLane.coerceIn(0, Playfield.LANE_COUNT - 1)
        estimatedCoins = 0
        latestDecision = Decision(SwipeAction.NONE)
        latestDecisionAtMs = NEG
        speed = DEFAULT_SPEED
        lastSpeedObservationMs = NEG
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
        runStartMs = nowMs
        prevHazardY.fill(Float.NaN)
        prevHazardType.fill(null)
        visualCandidateLane = -1
        visualCandidateFrames = 0
        pickupArmed = true
        lastPickupAtMs = NEG
        lastCountedCoinY = -1f
    }

    /** Call when the user pauses. Lane and coin estimate are kept. */
    fun onPaused(nowMs: Long) {
        vertical = Vertical.GROUND
        verticalUntilMs = 0L
        validStreak = 0
        wasValid = false
        visualCandidateLane = -1
        visualCandidateFrames = 0
        lastLaneChangeAtMs = nowMs - LANE_COOLDOWN_MS - 1L
        lastStepMs = nowMs
        pickupArmed = true
        prevHazardY.fill(Float.NaN)
        prevHazardType.fill(null)
    }

    /** Call when the user resumes after a pause. */
    fun onResumed(nowMs: Long) {
        vertical = Vertical.GROUND
        verticalUntilMs = 0L
        validStreak = 0
        wasValid = false
        visualCandidateLane = -1
        visualCandidateFrames = 0
        lastLaneChangeAtMs = nowMs - LANE_COOLDOWN_MS - 1L
        lastJumpAtMs = NEG
        lastSlideAtMs = NEG
        lastStepMs = nowMs
        lastSpeedObservationMs = NEG
        pickupArmed = true
        prevHazardY.fill(Float.NaN)
        prevHazardType.fill(null)
    }

    /** Call when a queued gesture was rejected or cancelled by Android. */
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

    /**
     * One control step. Call it for every analysed frame while running.
     * [dtMs] is the time since the previous call.
     */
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
            visualCandidateLane = -1
            visualCandidateFrames = 0
            pickupArmed = true
            prevHazardY.fill(Float.NaN)
            prevHazardType.fill(null)

            // A long loss of gameplay means game over, pause menu or an ad.
            // Start the next run cleanly.
            if (hadValidSession && nowMs - invalidSinceMs > 2500L) {
                hadValidSession = false
                lane = Playfield.CENTRE_LANE
                estimatedCoins = 0
                speed = DEFAULT_SPEED
                lastSpeedObservationMs = NEG
                runStartMs = nowMs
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
            onSceneEntered(scene, nowMs)
            wasValid = true
        }
        validStreak++
        if (!hadValidSession) {
            hadValidSession = true
            runStartMs = nowMs
            estimatedCoins = 0
        }

        updateSpeed(scene, nowMs, dt)
        resyncLaneFromVision(scene, nowMs)
        estimatePickups(scene, nowMs)

        if (validStreak < WARMUP_FRAMES) {
            return Decision(SwipeAction.NONE)
        }

        val current = lane
        val currentHazard = scene.hazards[current]
        val currentTti = ttiOf(currentHazard)

        // 1. Survival: react to the nearest hazard in the player's lane.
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
                        // Already jumping, or jump is cooling down.
                        return Decision(SwipeAction.NONE)
                    }
                }

                HazardType.HIGH_BARRIER -> {
                    if (currentTti <= JUMP_HORIZON_S) {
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
                        val target = chooseHazardLane(scene, current, currentTti, collectCoins) ?: return Decision(SwipeAction.NONE)
                        if (nowMs - lastLaneChangeAtMs < LANE_COOLDOWN_MS) {
                            return Decision(SwipeAction.NONE)
                        }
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

        // 2. Coins / power-ups: only when both the current and target lanes
        //    are clear of close hazards.
        if (collectCoins && currentTti >= COIN_SAFE_HORIZON_S) {
            return maybeSeekTreasure(scene, current, nowMs)
        }

        return Decision(SwipeAction.NONE)
    }

    private fun onSceneEntered(scene: SceneAnalysis, nowMs: Long) {
        validStreak = 0
        vertical = Vertical.GROUND
        verticalUntilMs = 0L
        visualCandidateLane = -1
        visualCandidateFrames = 0
        pickupArmed = true
        lastCountedCoinY = -1f
        prevHazardY.fill(Float.NaN)
        prevHazardType.fill(null)

        lastLaneChangeAtMs = nowMs - LANE_COOLDOWN_MS - 1L
        lastJumpAtMs = nowMs - 10_000L
        lastSlideAtMs = nowMs - 10_000L
        lastSpeedObservationMs = NEG

        if (!hadValidSession) {
            lane = Playfield.CENTRE_LANE
        }
        val visual = scene.playerLane
        if (!hadValidSession && visual != null && visual in 0 until Playfield.LANE_COUNT &&
            scene.playerConfidence >= ENTER_CONFIDENCE
        ) {
            lane = visual
        }
    }

    private fun updateSpeed(scene: SceneAnalysis, nowMs: Long, dt: Float) {
        var sum = 0f
        var samples = 0
        for (i in 0 until Playfield.LANE_COUNT) {
            val hazard = scene.hazards[i]
            val previousY = prevHazardY[i]
            val previousType = prevHazardType[i]
            if (hazard != null && !previousY.isNaN()) {
                val delta = hazard.yBottom - previousY
                // Barriers may be reclassified as they get closer, but do not
                // mix a train's motion with a barrier's motion.
                val sameFamily = previousType == null || previousType == hazard.type ||
                    (previousType != HazardType.TRAIN && previousType != HazardType.UNKNOWN &&
                        hazard.type != HazardType.TRAIN && hazard.type != HazardType.UNKNOWN)
                // Ignore a switch to a different object and impossible jumps.
                if (sameFamily && delta > 0.003f && delta < 0.22f) {
                    val instantaneous = delta / dt
                    if (instantaneous in MIN_OBSERVED_SPEED..MAX_OBSERVED_SPEED) {
                        sum += instantaneous
                        samples++
                    }
                }
            }
            prevHazardY[i] = hazard?.yBottom ?: Float.NaN
            prevHazardType[i] = hazard?.type
        }

        if (samples > 0) {
            val observed = sum / samples
            speed = (speed * (1f - SPEED_OBSERVATION_ALPHA) + observed * SPEED_OBSERVATION_ALPHA)
                .coerceIn(MIN_SPEED, MAX_SPEED)
            lastSpeedObservationMs = nowMs
        } else {
            val elapsedMinutes = (nowMs - runStartMs).coerceAtLeast(0L) / 60_000f
            val prior = (0.36f + 0.065f * elapsedMinutes.coerceAtMost(9f)).coerceAtMost(0.98f)
            val blend = if (nowMs - lastSpeedObservationMs > 900L) 0.03f else 0.005f
            speed = (speed * (1f - blend) + prior * blend).coerceIn(MIN_SPEED, MAX_SPEED)
        }
    }

    private fun resyncLaneFromVision(scene: SceneAnalysis, nowMs: Long) {
        val visual = scene.playerLane
        val valid = visual != null && visual in 0 until Playfield.LANE_COUNT &&
            scene.playerConfidence >= RESYNC_CONFIDENCE &&
            nowMs - lastLaneChangeAtMs >= RESYNC_HOLDOFF_MS
        if (!valid) {
            visualCandidateLane = -1
            visualCandidateFrames = 0
            return
        }
        if (visual == lane) {
            visualCandidateLane = -1
            visualCandidateFrames = 0
            return
        }
        if (visual == visualCandidateLane) {
            visualCandidateFrames++
        } else {
            visualCandidateLane = visual!!
            visualCandidateFrames = 1
        }
        if (visualCandidateFrames >= RESYNC_FRAMES) {
            lane = visual!!
            visualCandidateLane = -1
            visualCandidateFrames = 0
            pickupArmed = true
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
            val clearEnough = targetTti > LANE_CHANGE_HORIZON_S + 0.08f &&
                (targetTti.isInfinite() || targetTti > currentTti + 0.12f)
            val muchSafer = targetTti >= 0.32f &&
                (targetTti.isInfinite() || targetTti > currentTti + 0.25f)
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
            // Keep more escape routes: prefer the centre lane on a full tie.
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
                visualCandidateLane = -1
                visualCandidateFrames = 0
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
        val yBottom = if (hazard.bottomClampedByMask) {
            // The hazard's real bottom is below the masked region, so it is at
            // least as low as the mask top in pixel space. Start from the mask
            // top so the runner's own body does not block a needed action.
            val maskedBottom = Playfield.PLAYER_MASK_TOP_SAFE
            max(Playfield.PLAYER_Y, maskedBottom)
        } else {
            hazard.yBottom
        }
        return (Playfield.COLLISION_Y - yBottom) / speed
    }

    companion object {
        private const val NEG = Long.MIN_VALUE / 4
        private const val RETRY_DELAY_MS = 40L

        const val DEFAULT_SPEED = 0.42f
        const val MIN_SPEED = 0.22f
        const val MAX_SPEED = 1.35f
        private const val MIN_OBSERVED_SPEED = 0.10f
        private const val MAX_OBSERVED_SPEED = 2.2f
        private const val SPEED_OBSERVATION_ALPHA = 0.22f

        const val LANE_CHANGE_HORIZON_S = 0.46f
        const val JUMP_HORIZON_S = 0.36f
        const val COIN_SAFE_HORIZON_S = 0.70f

        const val JUMP_STATE_MS = 650L
        const val SLIDE_STATE_MS = 540L
        const val LANE_COOLDOWN_MS = 150L
        const val JUMP_RETRY_MS = 160L
        const val SLIDE_RETRY_MS = 140L
        const val COIN_LANE_COOLDOWN_MS = 1100L
        private const val COIN_LANE_HOLDOFF_MS = 450L

        private const val WARMUP_FRAMES = 4
        // The vision lane hint is weak: in real frames nearby trains and
        // coins often score higher than the runner. Only an extremely clear
        // signal may override the lane tracked from issued gestures.
        private const val ENTER_CONFIDENCE = 0.85f
        private const val RESYNC_CONFIDENCE = 0.85f
        private const val RESYNC_HOLDOFF_MS = 480L
        private const val RESYNC_FRAMES = 4

        private const val PICKUP_START_Y = 0.72f
        private const val PICKUP_END_Y = 0.84f
        private const val PICKUP_COOLDOWN_MS = 280L

        private const val COIN_TARGET_MIN_Y = 0.48f
        private const val COIN_TARGET_MAX_Y = 0.72f
        private const val TREASURE_IMPROVEMENT = 0.045f
        private const val POWER_SCORE_BONUS = 0.04f
    }
}
