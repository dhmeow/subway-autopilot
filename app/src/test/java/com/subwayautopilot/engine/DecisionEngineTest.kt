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
        valid: Boolean = true,
        playerLane: Int? = null,
        confidence: Float = 0f
    ) = SceneAnalysis(
        validGame = valid,
        playerLane = playerLane,
        playerConfidence = confidence,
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
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.66f)))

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
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.66f)))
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
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.HIGH_BARRIER, 0.66f)))
        run(engine, 3, 0L) { frame }
        val decision = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.DOWN, decision.action)
        assertEquals(DecisionEngine.ReasonCode.SLIDE_HIGH, decision.reason)
    }

    @Test
    fun highBarrier_alreadySliding_doesNotSpam() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.HIGH_BARRIER, 0.66f)))
        run(engine, 3, 0L) { frame }
        val slide = engine.step(frame, 4 * frameMs, frameMs, true)
        assertEquals(SwipeAction.DOWN, slide.action)
        val second = engine.step(frame, 5 * frameMs, frameMs, true)
        assertEquals(SwipeAction.NONE, second.action)
    }

    @Test
    fun trainInCentre_movesToASafeSideLane() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.TRAIN, 0.68f)))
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
                1 to hazard(HazardType.TRAIN, 0.68f),
                0 to hazard(HazardType.TRAIN, 0.70f)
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
                1 to hazard(HazardType.TRAIN, 0.68f),
                0 to hazard(HazardType.TRAIN, 0.70f),
                2 to hazard(HazardType.TRAIN, 0.70f)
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
        // TTI = (0.765 - 0.55) / 0.42 = 0.51 s, above the 0.46 s lane-change horizon.
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.TRAIN, 0.55f)))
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
                1 to hazard(HazardType.TRAIN, 0.68f),
                0 to hazard(HazardType.TRAIN, 0.70f)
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
        // Four warm-up frames, plus the 450 ms settling delay after gameplay
        // is first detected, so the fifth frame is the first eligible one.
        run(engine, 4, 0L) { frame }
        val decision = engine.step(frame, 5 * frameMs, frameMs, true)
        assertEquals(SwipeAction.RIGHT, decision.action)
        assertEquals(2, decision.newLane)
        assertEquals(DecisionEngine.ReasonCode.COIN_RIGHT, decision.reason)
    }

    @Test
    fun coinsNeverOverrideNearHazard() {
        val engine = DecisionEngine()
        engine.reset(0L)
        // A low barrier not yet close enough to jump (TTI 0.39 s > 0.36 s),
        // but close enough to forbid changing lanes for coins.
        val frame = scene(
            hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.60f)),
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
    fun fasterHazard_triggersJumpEarlier() {
        val engine = DecisionEngine()
        engine.reset(0L)

        // Warm up on a clear road.
        run(engine, 4, 0L) { scene() }
        assertTrue(engine.speed < 0.45f)

        // A train in the right lane approaches at 0.08 / 0.08 s = 1.0 units/s.
        // It teaches the speed estimator without blocking the centre lane.
        var now = 4 * frameMs
        val ys = floatArrayOf(0.46f, 0.54f, 0.62f, 0.70f)
        for (y in ys) {
            now += frameMs
            engine.step(
                scene(hazards = mapOf(2 to hazard(HazardType.TRAIN, y))),
                now, frameMs, true
            )
        }
        assertTrue("Speed should adapt upward, was ${engine.speed}", engine.speed > 0.60f)

        // At y = 0.60 s a low barrier has TTI 0.39 s at default speed (too far),
        // but with the learned speed TTI is about 0.24 s, so it must jump.
        now += frameMs
        val decision = engine.step(
            scene(hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.60f))),
            now, frameMs, true
        )
        assertEquals(SwipeAction.UP, decision.action)
    }

    @Test
    fun pickups_areCountedOnce() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(coins = mapOf(1 to LaneTarget(yBottom = 0.74f, count = 3)))
        var now = 0L
        engine.step(frame, now + frameMs, frameMs, true)
        now += frameMs
        engine.step(frame, now + frameMs, frameMs, true)
        assertEquals(3, engine.estimatedCoins)
    }

    @Test
    fun pauseAndResume_needWarmupAgain() {
        val engine = DecisionEngine()
        engine.reset(0L)
        val frame = scene(hazards = mapOf(1 to hazard(HazardType.LOW_BARRIER, 0.66f)))
        run(engine, 4, 0L) { frame }
        engine.onPaused(4 * frameMs)
        engine.onResumed(10 * frameMs)
        val first = engine.step(frame, 11 * frameMs, frameMs, true)
        assertEquals(SwipeAction.NONE, first.action)
        val fourth = run(engine, 2, 12 * frameMs) { frame }
        assertEquals(SwipeAction.NONE, fourth.action)
        val fifth = engine.step(frame, 15 * frameMs, frameMs, true)
        assertEquals(SwipeAction.UP, fifth.action)
    }
}
