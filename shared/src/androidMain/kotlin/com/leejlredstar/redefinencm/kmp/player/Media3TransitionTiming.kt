package com.leejlredstar.redefinencm.kmp.player

import com.leejlredstar.redefinencm.kmp.transition.TransitionKind
import com.leejlredstar.redefinencm.kmp.transition.TransitionPlan
import kotlin.math.ln

/** Media3 window UIDs, not song IDs or numeric indices: a queue can contain a song twice. */
internal data class Media3TransitionWindows(val outgoing: Any, val incoming: Any)

internal data class Media3TransitionRequest(val windows: Media3TransitionWindows, val plan: TransitionPlan)

/** The next hand-over of the published queue. The blend still fading out owns its own plan. */
internal class Media3TransitionRequests {
    var pending: Media3TransitionRequest? = null
        private set
    var preparedWindows: Media3TransitionWindows? = null
    val hasPreparedTrack: Boolean get() = preparedWindows != null && preparedWindows == pending?.windows

    fun offer(candidate: Media3TransitionRequest, positionMs: Long, beforeSwap: Boolean): Boolean {
        // Before the swap this would replace a blend already sounding. After it, this is the
        // *following* pair; the coordinator may never send it again when the old fade finishes.
        if (beforeSwap) return false
        val old = pending
        if (old != null && old.windows == candidate.windows && !old.plan.missedStartAt(positionMs) &&
            candidate.plan.missedStartAt(positionMs)
        ) return false // Late analysis must not cancel a still-playable fallback.
        pending = candidate
        return true
    }

    fun clear() { pending = null }
}

/** Wall time to silently start the incoming track at zero so it reaches its entry at startMs. */
internal fun TransitionPlan.wallMsUntilPreroll(positionMs: Long): Double {
    val wallToEntry = when {
        positionMs >= startMs -> (startMs - positionMs) / outgoingRate
        !changesTempo || rampStartMs == startMs -> (startMs - positionMs).toDouble()
        else -> {
            // The ramp is linear in *media* time. Integrate dp / rate(p), including any part
            // still at 1x. Using just the current rate can miss by >100 ms on a 4-second ramp.
            val beforeRamp = (rampStartMs - positionMs).coerceAtLeast(0L)
            beforeRamp + (startMs - rampStartMs) * ln(outgoingRate / outgoingRateAt(positionMs)) / (outgoingRate - 1.0)
        }
    }
    return wallToEntry - incomingEntryMs
}

private val TransitionPlan.lateToleranceMs: Long get() = if (kind == TransitionKind.BEAT_MATCHED) 40L else 1_000L
private fun TransitionPlan.missedStartAt(positionMs: Long): Boolean = wallMsUntilPreroll(positionMs) < -lateToleranceMs

internal enum class Media3BlendStart { WAIT, START, EXPIRED }

/** Re-evaluated on every wake with live media time, play state and decoder readiness, never a stored timer result. */
internal fun TransitionPlan.startDecision(untilPrerollMs: Double, playing: Boolean, incomingReady: Boolean): Media3BlendStart = when {
    !playing -> Media3BlendStart.WAIT
    untilPrerollMs < -lateToleranceMs -> Media3BlendStart.EXPIRED
    untilPrerollMs <= 0.0 && incomingReady -> Media3BlendStart.START
    else -> Media3BlendStart.WAIT
}

/** Losing either clock must not freeze a fade or promote a failed, buffering or paused deck. */
internal enum class Media3BlendStep { MIX, KEEP_CURRENT, SWAP, FINISH }

internal fun TransitionPlan.blendStep(
    elapsedMs: Long,
    swapped: Boolean,
    incomingPlaying: Boolean,
    outgoingPlaying: Boolean,
    outgoingEnded: Boolean,
    beforeEntry: Boolean = false,
): Media3BlendStep = when {
    !incomingPlaying || (!outgoingPlaying && !outgoingEnded) || (outgoingEnded && beforeEntry) ->
        Media3BlendStep.KEEP_CURRENT
    outgoingEnded || elapsedMs >= overlapMs -> Media3BlendStep.FINISH
    !swapped && elapsedMs >= swapAfterMs -> Media3BlendStep.SWAP
    else -> Media3BlendStep.MIX
}
