package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import kotlin.math.abs

data class PlaylistMixHint(val bpm: Double)

data class SmartPlaylistOrder(
    val occurrenceIndices: List<Int>,
    val confirmedPairs: Int,
    val estimatedPairs: Int,
    val totalPairs: Int,
    val originalConfirmedPairs: Int,
)

/** Scores directed tail → head edges with the same planner that the player will use. */
object SmartPlaylistArranger {
    fun arrange(
        tracks: List<MediaInfo>,
        analyses: Map<String, TrackAnalysis>,
        hints: Map<String, PlaylistMixHint> = emptyMap(),
    ): SmartPlaylistOrder {
        val original = tracks.indices.toList()
        val scored = HashMap<Long, Int>()
        val features = tracks.map { track ->
            val analysis = analyses[track.id]
            val duration = if (track.duration > 0) track.duration else analysis?.durationMs ?: 0L
            val bpm = hints[track.id]?.bpm?.takeIf { it.isFinite() && it in 45.0..250.0 }
            TrackEvidence(duration, analysis, bpm)
        }
        // A confirmed match always outweighs all estimates even in a long playlist.
        val confirmed = tracks.size.toLong() + 1
        fun kind(a: Int, b: Int): Int {
            if (a < 0 || b < 0 || tracks[a].id == tracks[b].id) return 0
            val out = tracks[a]
            val inc = tracks[b]
            val oe = features[a]
            val ie = features[b]
            if (oe.duration < TransitionPlanner.MIN_TRACK_MS || ie.duration < TransitionPlanner.MIN_TRACK_MS) return 0
            val haveGrids = oe.analysis?.tail?.grid != null && ie.analysis?.head?.grid != null
            if (!haveGrids) {
                // Whole-song BPM neither establishes bar phase nor supersedes contrary audio evidence.
                if (out.albumTitle.isNotBlank() && out.albumTitle == inc.albumTitle) return 0
                val bpmOut = oe.analysis?.tail?.grid?.bpm ?: oe.bpm ?: return 0
                val bpmIn = ie.analysis?.head?.grid?.bpm ?: ie.bpm ?: return 0
                return if (abs(bpmIn / bpmOut - 1.0) <= TransitionPlanner.MAX_TEMPO_CHANGE) 1 else 0
            }
            val key = (a.toLong() shl 32) or b.toLong()
            return scored.getOrPut(key) {
                when (TransitionPlanner.plan(out.id, out.albumTitle, oe.duration, oe.analysis,
                    inc.id, inc.albumTitle, ie.duration, ie.analysis, SongTransitionMode.SMART,
                    DEFAULT_CROSSFADE_SECONDS, TransitionCapability.TEMPO_MATCHED).plan?.kind) {
                    TransitionKind.BEAT_MATCHED -> 2
                    else -> 0
                }
            }
        }
        fun score(a: Int, b: Int) = when (kind(a, b)) { 2 -> confirmed; 1 -> 1L; else -> 0L }
        fun scoreOrder(order: List<Int>): Long = order.zipWithNext().sumOf { (a, b) -> score(a, b) }
        val origConfirmed = original.zipWithNext().count { (a, b) -> kind(a, b) == 2 }
        val candidates = features.indices.filter { i -> features[i].let { it.duration >= TransitionPlanner.MIN_TRACK_MS &&
            (it.bpm != null || it.analysis?.head?.grid != null || it.analysis?.tail?.grid != null) } }.take(MAX_CANDIDATES)
        // A single move can break B→C while introducing A→B. Seed with whole compatible runs
        // too: this gives A→B→C a chance even when no single move improves the starting order.
        val unused = candidates.toMutableSet()
        val seed = ArrayList<Int>(tracks.size)
        val movedIntoSeed = BooleanArray(tracks.size)
        for (start in original) {
            if (movedIntoSeed[start]) continue
            seed += start
            unused.remove(start)
            var previous = start
            while (unused.isNotEmpty()) {
                val next = unused.maxBy { score(previous, it) }
                if (score(previous, next) == 0L) break
                seed += next
                unused.remove(next)
                movedIntoSeed[next] = true
                previous = next
            }
        }
        val order = if (scoreOrder(seed) > scoreOrder(original)) seed else original.toMutableList()
        // Locally move candidates next to another measured/estimated song. A move changes at
        // most three directed edges. Accept strict gains only, never exchange equal scores.
        repeat(2) {
            for (id in candidates) {
                val from = order.indexOf(id)
                if (from <= 0) continue
                val before = order[from - 1]
                val after = order.getOrElse(from + 1) { -1 }
                val removeGain = score(before, after) - score(before, id) - score(id, after)
                var bestGain = 0L
                var bestAfter = -1
                for (neighbor in candidates) {
                    if (neighbor == id || neighbor == before) continue
                    val at = order.indexOf(neighbor)
                    val second = order.getOrElse(at + 1) { -1 }
                    val gain = removeGain + score(neighbor, id) + score(id, second) - score(neighbor, second)
                    if (gain > bestGain) { bestGain = gain; bestAfter = at }
                }
                if (bestAfter >= 0) {
                    order.removeAt(from)
                    order.add(bestAfter + if (from < bestAfter) 0 else 1, id)
                }
            }
        }
        val edges = order.zipWithNext().map { (a, b) -> kind(a, b) }
        return SmartPlaylistOrder(order.toList(), edges.count { it == 2 }, edges.count { it == 1 }, edges.size, origConfirmed)
    }

    private const val MAX_CANDIDATES = 80
    private data class TrackEvidence(val duration: Long, val analysis: TrackAnalysis?, val bpm: Double?)
}
