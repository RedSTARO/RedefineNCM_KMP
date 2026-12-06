package com.leejlredstar.redefinencm.kmp.transition

import kotlinx.serialization.Serializable

/** How a measured section got its beat and downbeat timestamps; metadata is never a source. */
@Serializable
enum class BeatGridSource { MODEL, LOCAL_RHYTHM }

/** A section's measured loudness, optional beat grid and key. */
@Serializable
data class SectionAnalysis(
    val startMs: Long,
    val endMs: Long,
    val energy: EnergyProfile,
    val grid: BeatGrid?,
    val key: MusicalKey?,
    val gridSource: BeatGridSource? = if (grid != null) BeatGridSource.MODEL else null,
)

/**
 * A track's head and tail, analysed for handing over into it and out of it.
 *
 * Only the two ends are decoded: the planner never places a transition in the middle of a
 * song, and the ends are all a transition touches. [beatAccelerator] records which processor
 * ran the neural model, or null when it did not run. A section may still have a reliable grid
 * from its locally measured rhythm; [SectionAnalysis.gridSource] identifies the actual method.
 */
@Serializable
data class TrackAnalysis(
    val mediaId: String,
    val durationMs: Long,
    val head: SectionAnalysis?,
    val tail: SectionAnalysis?,
    val beatAccelerator: InferenceAccelerator?,
    val version: Int = VERSION,
) {
    companion object {
        /** Bumped whenever a change here would make a cached analysis mean something else. */
        const val VERSION: Int = 2

        /** How much of each end is decoded. Long enough for an eight-bar blend at 60 BPM. */
        const val SECTION_MS: Long = 45_000L
    }
}

/** Mono samples at [BeatModelFeatures.SAMPLE_RATE_HZ] for one stretch of a track. */
class AnalysisWindow(val startMs: Long, val samples: FloatArray) {
    val lengthMs: Long get() = samples.size * 1000L / BeatModelFeatures.SAMPLE_RATE_HZ
}

/** A track's decoded ends, and its duration as the decoder measured it (-1 when unknown). */
class DecodedTrackEnds(val durationMs: Long, val head: AnalysisWindow?, val tail: AnalysisWindow?)

/**
 * Decodes the ends of one track for analysis. Each platform implements it over its own decoder:
 * FFmpeg on the desktop, MediaExtractor and MediaCodec on Android, and `decodeAudioData` in
 * the browser.
 *
 * [url] is whatever the platform player would play: a CDN URL or a local file or content URI.
 * Implementations resample to [BeatModelFeatures.SAMPLE_RATE_HZ] mono themselves, because every
 * platform has a better resampler at hand than one written here.
 */
fun interface TrackEndsDecoder {
    suspend fun decode(url: String, sectionMs: Long, knownDurationMs: Long): DecodedTrackEnds?
}

/** Separate capability: read a bounded intro from a local file without a seek or network stream. */
internal fun interface LocalTrackIntroDecoder {
    suspend fun decodeLocalIntro(uri: String, lengthMs: Long): AnalysisWindow?
}
