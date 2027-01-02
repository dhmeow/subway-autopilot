package com.subwayautopilot.engine

import com.subwayautopilot.vision.HazardType
import com.subwayautopilot.vision.LaneHazard
import com.subwayautopilot.vision.LaneTarget
import com.subwayautopilot.vision.Playfield
import com.subwayautopilot.vision.SceneAnalysis
import com.subwayautopilot.vision.SwipeAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionEngineTest {

    private val frameMs = 80L

    private fun scene(
        hazards: Map<Int, LaneHazard> = emptyMap(),
        coins: Map<Int, LaneTarget> = emptyMap(),
        powerUps: Map<Int, LaneTarget> = emptyMap(),
        valid: Boolean = true
    ) = SceneAnalysis(
        validGame = valid,
        hazards = hazards,
        coins = coins,
        powerUps = powerUps
    )

    private fun hazard(type: HazardType, y: Float) = LaneHazard(type, yBottom = y, yTop = y - 0.05f)

    /** Runs valid frames and returns the last decision. */
    private fun run(
        engine: DecisionEngine,
        frames: Int,
        startMs: Long,
        collectCoins: Boolean = true,
        sceneProvider: (Int) -> SceneAnalysis
    ): DecisionEngine.Decision {
        var decision = DecisionEngine.Decision(SwipeAction.NONE)
        var now = startMs
        for (i in 0 until frames) {
            now += frameMs
            decision = engine.step(sceneProvider(i), now, frameMs, collectCoins)
        }
        return decision
    }

    @Test
    fun clearRoad_doesNothing() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val decision = run(engine, 10, 0L) { scene() }
        assertEquals(SwipeAction.NONE, decision.action)
        assertEquals(Playfield.CENTRE_LANE, engine.lane)
    }

    @Test
    fun lowBarrier_jumpsOnlyAfterWarmup() {
        val engine = DecisionEngine()
        engine.reset(0L)
        // TTI = (1/0.33 - 1/0.48) / 3.2 = 0.30 s, inside the 0.35 s jump horizon.
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.55f)))

        val beforeWarmup = run(engine, 3, 0L) { frame }
        assertEquals(SwipeAction.NONE, beforeWarmup.action)

        val decision = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.UP, decision.action)
        assertEquals(DecisionEngine.ReasonCode.JUMP_LOW, decision.reason)
    }

    @Test
    fun lowBarrier_alreadyJumping_doesNotSpam() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.55f)))
        run(engine, 3, 0L) { frame }
        val jump = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.UP, jump.action)
        val second = engine.step(frame, 5 * frameMs, frameMs, true)
        assertEquals(SwipeAction.NONE, second.action)
    }

    @Test
    fun highBarrier_slides() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.HIGH_BARRIER, 0.55f)))
        run(engine, 3, 0L) { frame }
        val decision = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.DOWN, decision.action)
        assertEquals(DecisionEngine.ReasonCode.SLIDE_HIGH, decision.reason)
    }

    @Test
    fun highBarrier_alreadySliding_doesNotSpam() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.HIGH_BARRIER, 0.55f)))
        run(engine, 3, 0L) { frame }
        val slide = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.DOWN, slide.action)
        val second = engine.step(frame, 5 * frameMs, frameMs, true)
        assertEquals(SwipeAction.NONE, second.action)
    }

    @Test
    fun clampedLowBarrier_inPlayersLane_jumpsAtOnce() {
        val engine = DecisionEngine()
        engine.reset(0L)
        // The runner's body hides everything below PLAYER_MASK_TOP, so the
        // vision pass reports the masked bottom and marks the hazard clamped.
        // TTI at the mask row: (1/0.33 - 1/0.48) / 3.2 = 0.30 s.
        val frame = scene(
            hazards = mapOf(
                1 to LaneHazard(
                    HazardType.LOW_BARRIER,
                    yBottom = Playfield.PLAYER_MASK_TOP,
                    yTop = 0.58f,
                    bottomClampedByMask = true
                )
            )
        )
        run(engine, 3, 0L) { frame }
        val decision = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.UP, decision.action)
    }

    @Test
    fun trainInCentre_movesToASafeSideLane() {
        val engine = DecisionEngine()
        engine.reset(0L)
        // TTI = (1/0.23 - 1/0.48) / 3.2 = 0.71 s, inside the 0.85 s lane horizon.
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.TRAIN, 0.45f)))
        run(engine, 3, 0L) { frame }
        val decision = engine.step(frame, 4 * frameMs, frameMs, true)
        assertTrue(decision.action == SwipeAction.LEFT || decision.action == SwipeAction.RIGHT)
        assertTrue(decision.newLane == 0 || decision.newLane == 2)
        assertEquals(decision.newLane, engine.lane)
        assertNotEquals(Playfield.CENTRE_LANE, engine.lane)
    }

    @Test
    fun trainInCentreAndLeft_goesRight() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(
            hazards = mapOf(
                1 to hazard(HazardType.TRAIN, 0.45f),
                0 to hazard(HazardType.TRAIN, 0.50f)
            )
        )
        run(engine, 3, 0L) { frame }
        val decision = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.RIGHT, decision.action)
        assertEquals(2, decision.newLane)
    }

    @Test
    fun trainWithBothSideLanesBlocked_doesNotChangeLane() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(
            hazards = mapOf(
                1 to hazard(HazardType.TRAIN, 0.45f),
                0 to hazard(HazardType.TRAIN, 0.50f),
                2 to hazard(HazardType.TRAIN, 0.50f)
            )
        )
        val decision = run(engine, 6, 0L) { frame }
        assertEquals(SwipeAction.NONE, decision.action)
        assertEquals(Playfield.CENTRE_LANE, engine.lane)
    }

    @Test
    fun trainFarAway_waitsBeforeChangingLane() {
        val engine = DecisionEngine()
        engine.reset(0L)
        // TTI = (1/0.18 - 1/0.48) / 3.2 = 1.08 s, above the 0.85 s lane horizon.
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.TRAIN, 0.40f)))
        val decision = run(engine, 6, 0L) { frame }
        assertEquals(SwipeAction.NONE, decision.action)
        assertEquals(Playfield.CENTRE_LANE, engine.lane)
    }

    @Test
    fun failedLaneChange_rollsBackLane() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(
            hazards = mapOf(
                1 to hazard(HazardType.TRAIN, 0.45f),
                0 to hazard(HazardType.TRAIN, 0.50f)
            )
        )
        run(engine, 3, 0L) { frame }
        val decision = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.RIGHT, decision.action)
        assertEquals(2, engine.lane)
        engine.onActionFailed(decision, 4 * frameMs)
        assertEquals(Playfield.CENTRE_LANE, engine.lane)
    }

    @Test
    fun laneChangeSettlesBeforeNextAction() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val train = scene(
            hazards = mapOf(
                1 to hazard(HazardType.TRAIN, 0.45f),
                0 to hazard(HazardType.TRAIN, 0.50f)
            )
        )
        run(engine, 3, 0L) { train }
        val move = engine.step(train, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.RIGHT, move.action)

        // Right after the swipe the camera still shows the old layout, so the
        // engine must not act on the next frames until it settles (260 ms).
        val barrier = scene(hazards = mapOf(2 to hazard(HazardType.LOW_BARRIER, 0.55f)))
        val duringSettle = engine.step(barrier, 5 * frameMs, frameMs, true)
        assertEquals(SwipeAction.NONE, duringSettle.action)
        run(engine, 2, 5 * frameMs) { barrier }
        val afterSettle = engine.step(barrier, 8 * frameMs, frameMs, true)
        assertEquals(SwipeAction.UP, afterSettle.action)
    }

    @Test
    fun invalidScene_neverActs() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(
            hazards = mapOf(1 to hazard(HazardType.TRAIN, 0.80f)),
            valid = false
        )
        val decision = run(engine, 12, 0L) { frame }
        assertEquals(SwipeAction.NONE, decision.action)
    }

    @Test
    fun coinsInSideLane_clearRoad_movesForThem() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(coins = mapOf(2 to LaneTarget(yBottom = 0.58f, count = 4)))
        // Three warm-up frames are skipped, then the coin lane is chosen.
        val decision = run(engine, 4, 0L) { frame }
        assertEquals(SwipeAction.RIGHT, decision.action)
        assertEquals(2, decision.newLane)
        assertEquals(DecisionEngine.ReasonCode.COIN_RIGHT, decision.reason)
    }

    @Test
    fun coinsNeverOverrideNearHazard() {
        val engine = DecisionEngine()
        engine.reset(0L)
        // A low barrier not yet close enough to jump (TTI 0.47 s > 0.35 s),
        // but close enough to forbid changing lanes for coins.
        val frame = scene(
            hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.50f)),
            coins = mapOf(2 to LaneTarget(yBottom = 0.58f, count = 4))
        )
        val decision = run(engine, 5, 0L) { frame }
        assertEquals(SwipeAction.NONE, decision.action)
        assertEquals(Playfield.CENTRE_LANE, engine.lane)
    }

    @Test
    fun coinSeekingDisabled_bySetting() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(coins = mapOf(2 to LaneTarget(yBottom = 0.58f, count = 4)))
        val decision = run(engine, 6, 0L, collectCoins = false) { frame }
        assertEquals(SwipeAction.NONE, decision.action)
    }

    @Test
    fun fastApproach_teachesRateAndJumpsEarlier() {
        val engine = DecisionEngine()
        engine.reset(0L)

        // Warm up on a clear road.
        run(engine, 3, 0L) { scene() }
        assertEquals(DecisionEngine.DEFAULT_RATE, engine.rate, 0.001f)

        // A train in the right lane closes fast: 1/depth rises ~9-11 per second.
        var now = 3 * frameMs
        val ys = floatArrayOf(0.40f, 0.43f, 0.48f, 0.54f, 0.62f)
        for (y in ys) {
            now += frameMs
            engine.step(
                scene(hazards = mapOf(2 to hazard(HazardType.TRAIN, y))),
                now, frameMs, true
            )
        }
        assertTrue("Rate should adapt upward, was ${engine.rate}", engine.rate > 5.0f)

        // At y = 0.50 the default rate gives TTI 0.47 s (too far to jump),
        // but with the learned rate it is about 0.19 s, so it must jump.
        now += frameMs
        val decision = engine.step(
            scene(hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.50f))),
            now, frameMs, true
        )
        assertEquals(SwipeAction.UP, decision.action)
    }

    @Test
    fun pickups_areCountedOnce() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(coins = mapOf(1 to LaneTarget(yBottom = 0.74f, count = 3)))
        engine.step(frame, frameMs, frameMs, true)
        engine.step(frame, 2 * frameMs, frameMs, true)
        assertEquals(3, engine.estimatedCoins)
    }

    @Test
    fun pauseAndResume_needWarmupAgain() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.55f)))
        run(engine, 3, 0L) { frame }
        val jump = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.UP, jump.action)

        engine.onPaused(4 * frameMs)
        engine.onResumed(10 * frameMs)
        val first = engine.step(frame, 11 * frameMs, frameMs, true)
        assertEquals(SwipeAction.NONE, first.action)
        val second = engine.step(frame, 12 * frameMs, frameMs, true)
        assertEquals(SwipeAction.NONE, second.action)
        val third = engine.step(frame, 13 * frameMs, frameMs, true)
        assertEquals(SwipeAction.NONE, third.action)
        val fourth = engine.step(frame, 14 * frameMs, frameMs, true)
        assertEquals(SwipeAction.UP, fourth.action)
    }
}
