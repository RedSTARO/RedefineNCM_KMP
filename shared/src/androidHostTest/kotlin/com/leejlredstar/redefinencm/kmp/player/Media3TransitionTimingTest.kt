package com.leejlredstar.redefinencm.kmp.player

import com.leejlredstar.redefinencm.kmp.transition.TransitionKind
import com.leejlredstar.redefinencm.kmp.transition.TransitionPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Exercises the Android player's decision path without creating an ExoPlayer, a looper or any audio devices. */
class Media3TransitionTimingTest {
    private val fallback = TransitionPlan(
        "same", "same", TransitionKind.CROSSFADE, rampStartMs = 54_000, startMs = 54_000,
        incomingEntryMs = 0, overlapMs = 6_000, outgoingRate = 1.0, swapAfterMs = 3_000,
    )
    private val beat = fallback.copy(
        kind = TransitionKind.BEAT_MATCHED, rampStartMs = 40_000, startMs = 44_000,
        incomingEntryMs = 2_000, overlapMs = 16_000, swapAfterMs = 8_000,
    )
    private val ab = Media3TransitionWindows("A:0", "A:1")
    private val bc = Media3TransitionWindows("B:1", "B:2") // The new active player has its own UIDs.

    @Test
    fun acceptsTheNextPairAtTheSwapEvenWhenAllSongIdsAreIdentical() {
        val requests = Media3TransitionRequests()
        val first = Media3TransitionRequest(ab, fallback)
        val next = Media3TransitionRequest(bc, fallback)
        assertTrue(requests.offer(first, 0, beforeSwap = false))
        requests.clear() // A→B consumes its pending request and owns its plan from here on.
        assertFalse(requests.offer(first, 55_000, beforeSwap = true))
        assertNull(requests.pending)
        assertTrue(requests.offer(next, 3_000, beforeSwap = false)) // B revealed, A still fading.
        assertEquals(next, requests.pending)
        requests.clear() // Turning transitions off during the tail cancels the *next* request.
        assertNull(requests.pending)
    }

    @Test
    fun tooLateAnalysisKeepsTheStillPossibleFallbackAndBufferedTrack() {
        val requests = Media3TransitionRequests()
        val safe = Media3TransitionRequest(ab, fallback)
        requests.offer(safe, 42_000, beforeSwap = false)
        requests.preparedWindows = ab
        // Safe blend in 6 s; the new plan would have needed to start at 42 s, 6 s ago.
        assertFalse(requests.offer(Media3TransitionRequest(ab, beat), 48_000, beforeSwap = false))
        assertEquals(safe, requests.pending)
        assertTrue(requests.hasPreparedTrack)
        assertEquals(Media3BlendStart.START, safe.plan.decisionAt(54_000))
    }

    @Test
    fun onTimeAnalysisRefinesTimingButPreparesTheSameQueueOccurrenceOnlyOnce() {
        val requests = Media3TransitionRequests()
        requests.offer(Media3TransitionRequest(ab, fallback), 42_000, beforeSwap = false)
        requests.preparedWindows = ab
        val upgrade = Media3TransitionRequest(ab, beat.copy(startMs = 46_000))
        assertTrue(requests.offer(upgrade, 43_000, beforeSwap = false))
        assertTrue(requests.hasPreparedTrack) // Same seek origin (zero), even for a different entry.
        assertEquals(Media3BlendStart.START, requests.pending!!.plan.decisionAt(44_000))
        // The same media IDs in different queue slots aren't this prepared occurrence.
        assertTrue(requests.offer(Media3TransitionRequest(bc, fallback), 0, beforeSwap = false))
        assertFalse(requests.hasPreparedTrack)
    }

    @Test
    fun aTimerCannotStartTheStandbyUsingTheOldPlayStateOrClock() {
        assertEquals(Media3BlendStart.WAIT, beat.decisionAt(41_990)) // Wake scheduled 10 ms ahead.
        assertEquals(Media3BlendStart.WAIT, beat.decisionAt(42_000, playing = false)) // Paused/buffering.
        assertEquals(Media3BlendStart.WAIT, beat.decisionAt(6_000)) // Seeked back while suspended.
        assertEquals(Media3BlendStart.EXPIRED, beat.decisionAt(42_041)) // Or dispatched too late.
        assertEquals(Media3BlendStart.START, beat.decisionAt(42_000))
    }

    @Test
    fun waitsForReadyOnlyWithinThePlansLatenessBudget() {
        assertEquals(Media3BlendStart.WAIT, beat.decisionAt(42_000, ready = false))
        assertEquals(Media3BlendStart.START, beat.decisionAt(42_040))
        assertEquals(Media3BlendStart.EXPIRED, beat.decisionAt(42_041, ready = false))
        assertEquals(Media3BlendStart.WAIT, fallback.decisionAt(54_500, ready = false))
        assertEquals(Media3BlendStart.START, fallback.decisionAt(54_500))
        assertEquals(Media3BlendStart.EXPIRED, fallback.decisionAt(55_001))
    }

    @Test
    fun preRollSpanningARateRampUsesWallTimeNotTheRateAtOneEndpoint() {
        val fast = beat.copy(incomingEntryMs = 4_000, outgoingRate = 1.06)
        // The 4,000 ms media ramp occupies ~3,885 ms in wall time. Start the 4 s pre-roll
        // ~115 ms BEFORE the ramp; the old endpoint-rate estimate started it at ramp start.
        assertEquals(Media3BlendStart.WAIT, fast.decisionAt(39_884))
        assertEquals(Media3BlendStart.START, fast.decisionAt(39_885))
        assertEquals(Media3BlendStart.EXPIRED, fast.decisionAt(40_000))
        val slow = fast.copy(outgoingRate = 0.94)
        assertEquals(Media3BlendStart.WAIT, slow.decisionAt(40_000))
        assertEquals(Media3BlendStart.START, slow.decisionAt(40_130))
    }

    @Test
    fun aStoppedOrFailedClockIsNeverPromotedOrLeftInAnEndlessFade() {
        for (swapped in listOf(false, true)) {
            assertEquals(Media3BlendStep.KEEP_CURRENT, fallback.blendStep(3_000, swapped, false, true, false))
            assertEquals(Media3BlendStep.KEEP_CURRENT, fallback.blendStep(3_000, swapped, true, false, false))
            // Even an outgoing end cannot force the incoming player into the session when it failed.
            assertEquals(Media3BlendStep.KEEP_CURRENT, fallback.blendStep(6_000, swapped, false, false, true))
        }
        assertEquals(Media3BlendStep.MIX, fallback.blendStep(2_999, false, true, true, false))
        assertEquals(Media3BlendStep.SWAP, fallback.blendStep(3_000, false, true, true, false))
        assertEquals(Media3BlendStep.MIX, fallback.blendStep(3_000, true, true, true, false))
        assertEquals(Media3BlendStep.FINISH, fallback.blendStep(6_000, true, true, true, false))
        assertEquals(Media3BlendStep.FINISH, fallback.blendStep(500, false, true, false, true))
    }

    @Test
    fun outgoingEofDoesNotPromoteAnIncomingDeckStillInMutedPreroll() {
        assertEquals(Media3BlendStep.KEEP_CURRENT,
            beat.blendStep(0, false, true, false, true, beforeEntry = true))
        assertEquals(Media3BlendStep.FINISH,
            beat.blendStep(0, false, true, false, true, beforeEntry = false))
    }

    private fun TransitionPlan.decisionAt(positionMs: Long, playing: Boolean = true, ready: Boolean = true) =
        startDecision(wallMsUntilPreroll(positionMs), playing, ready)
}
