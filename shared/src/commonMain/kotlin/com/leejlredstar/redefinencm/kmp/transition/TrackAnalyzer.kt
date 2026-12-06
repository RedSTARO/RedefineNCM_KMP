package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

private val RETRY_AFTER = 5.minutes

/** How much of each end's music the beat grid is fitted to. */
internal const val GRID_FOCUS_MS = 30_000L

/** Where the beat model stands, for the Settings row that explains what smart transitions use. */
sealed interface BeatAcceleratorState {
    /** Not asked for yet: smart transitions have not needed it this session. */
    data object NotLoaded : BeatAcceleratorState

    data object Loading : BeatAcceleratorState

    data class Ready(val accelerator: InferenceAccelerator, val deviceLabel: String) : BeatAcceleratorState

    /** [retryable]: see [BeatModelAvailability.Unavailable]. */
    data class Unavailable(val reason: String, val retryable: Boolean = false) : BeatAcceleratorState
}

/**
 * Resolves where to read a track for analysis, without touching playback state.
 *
 * It must never go through the players' resolver: that one records a failure in the provider
 * registry's stream-failure channel, and a failed analysis of the *next* track would raise the
 * "this track cannot play" snackbar for a song nobody is playing.
 */
fun interface AnalysisUrlResolver {
    suspend fun resolve(media: MediaInfo): String?
}

/** Only a failed URL lookup is [noSource]; a decoder failure is not a playback-source diagnosis. */
internal data class AnalysisOutcome(val analysis: TrackAnalysis?, val noSource: Boolean = false)

/**
 * Analyses the two ends of a track once and remembers the answer.
 *
 * Results are cached in memory by media id, never by URL, because stream URLs expire and are
 * never stored. Concurrent requests for the same track share one decode. The beat model is
 * loaded on first use and kept. Without it, a steady, accented rhythm can still yield a grid
 * from the spectrum; neither flat audio nor tempo metadata alone can establish a downbeat.
 */
class TrackAnalyzer(
    private val decoder: TrackEndsDecoder,
    private val urls: AnalysisUrlResolver,
    private val modelLoader: BeatModelLoader,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val cacheSize: Int = 48,
) {
    init { require(cacheSize > 0) }
    private data class Pending(val job: Deferred<AnalysisOutcome>, var waiters: Int = 0)
    private data class Failure(val noSource: Boolean, val at: TimeSource.Monotonic.ValueTimeMark)
    private val scope = CoroutineScope(SupervisorJob() + computeDispatcher)
    // Current and next track can be decoded together, without a skip burst opening more decoders.
    private val analysisSlots = Semaphore(2)
    private val cacheLock = Mutex()
    private val cache = LinkedHashMap<String, TrackAnalysis>()
    private val cacheRevision = MutableStateFlow(0L)
    private val inFlight = HashMap<String, Pending>()
    // A track that could not be fetched or decoded is not retried on every re-plan: each retry
    // would download it again. It is tried again after RETRY_AFTER.
    private val failures = LinkedHashMap<String, Failure>()
    private val modelLock = Mutex()
    private var model: BeatActivationModel? = null
    private var unavailableSince: TimeSource.Monotonic.ValueTimeMark? = null

    private val _accelerator = MutableStateFlow<BeatAcceleratorState>(BeatAcceleratorState.NotLoaded)
    val accelerator: StateFlow<BeatAcceleratorState> = _accelerator.asStateFlow()

    /** The cached analysis for [mediaId], without starting one. */
    suspend fun cached(mediaId: String): TrackAnalysis? = cacheLock.withLock { cache[mediaId] }

    /** Passive consumers can see an analysis finish or be replaced without starting a decode. */
    internal fun observeCached(mediaId: String): Flow<TrackAnalysis?> =
        cacheRevision.map { cached(mediaId) }.distinctUntilChanged()

    /**
     * The analysis of [media], decoding it if needed. Null when the track cannot be fetched or
     * decoded; cancellation only stops a shared decode after its last waiter leaves.
     */
    suspend fun analyze(media: MediaInfo): TrackAnalysis? = analyzeOutcome(media).analysis

    /** Bulk preview reuses a ready model, but does not wait for a model download or start one. */
    internal suspend fun analyzeForPlaylist(media: MediaInfo): TrackAnalysis? =
        analyzeOutcome(media, waitForModel = false).analysis

    internal suspend fun analyzeOutcome(media: MediaInfo, waitForModel: Boolean = true): AnalysisOutcome {
        val cached = cached(media.id)
        if (waitForModel && cached != null && cached.beatAccelerator == null) {
            // A local grid can arm a plan immediately. Retry the model on this analysis path
            // without withholding that already cached plan from the player.
            loadedModel()
        }
        val pending = cacheLock.withLock {
            cache.remove(media.id)?.let { hit ->
                cache[media.id] = hit // refresh its place in the LRU order
                if (!waitForModel || hit.beatAccelerator != null || _accelerator.value !is BeatAcceleratorState.Ready) {
                    return AnalysisOutcome(hit)
                }
            }
            failures[media.id]?.let { failure ->
                if (failure.at.elapsedNow() < RETRY_AFTER) return AnalysisOutcome(cache[media.id], failure.noSource)
                failures.remove(media.id)
            }
            inFlight.getOrPut(media.id) {
                Pending(scope.async(start = CoroutineStart.LAZY) {
                    analysisSlots.withPermit { runAnalysis(media, waitForModel) }
                })
            }.also { it.waiters++ }
        }
        try {
            val result = try {
                pending.job.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                AnalysisOutcome(null)
            }
            return cacheLock.withLock {
                if (result.analysis != null) {
                    val previous = cache.put(media.id, result.analysis)
                    while (cache.size > cacheSize) cache.remove(cache.keys.first())
                    if (previous !== result.analysis) cacheRevision.value += 1
                    result
                } else {
                    failures[media.id] = Failure(result.noSource, TimeSource.Monotonic.markNow())
                    while (failures.size > cacheSize) failures.remove(failures.keys.first())
                    // Keep the usable energy profile if re-fetching for an upgrade failed.
                    AnalysisOutcome(cache[media.id], result.noSource)
                }
            }
        } finally {
            // A cancelled await must still release its reference and remove the deferred.
            withContext(NonCancellable) {
                cacheLock.withLock {
                    pending.waiters--
                    if (pending.waiters == 0) {
                        if (inFlight[media.id] === pending) inFlight.remove(media.id)
                        pending.job.cancel()
                    }
                }
            }
        }
    }

    /** The model file's download while it runs; see [BeatModelLoader.downloadProgress]. */
    val modelDownload: StateFlow<Float?>? get() = modelLoader.downloadProgress

    /**
     * Loads the model now if it is not loaded, for the Settings row's check and retry action. A
     * retryable failure is tried again at once rather than after the usual wait.
     */
    suspend fun prepareModel(): BeatAcceleratorState {
        loadedModel(retryNow = true)
        return _accelerator.value
    }

    private suspend fun runAnalysis(media: MediaInfo, waitForModel: Boolean): AnalysisOutcome {
        val url = urls.resolve(media) ?: return AnalysisOutcome(null, noSource = true)
        val decoded = decoder.decode(url, TrackAnalysis.SECTION_MS, media.duration) ?: return AnalysisOutcome(null)
        val duration = decoded.durationMs.takeIf { it > 0L } ?: media.duration.takeIf { it > 0L }
            ?: return AnalysisOutcome(null)
        val beatModel = if (waitForModel) loadedModel() else if (accelerator.value is BeatAcceleratorState.Ready) {
            modelLock.withLock { model }
        } else null
        val head = decoded.head?.let { analyzeSection(it, GridEdge.START, beatModel) }
        val tail = decoded.tail?.let { analyzeSection(it, GridEdge.END, beatModel) }
        // A model may have compiled but failed on an actual section. Don't label that analysis
        // complete: it can be upgraded with a recovered model, unlike an actual gridless song.
        val ranOn = beatModel?.let { used -> modelLock.withLock { used.takeIf { it === model }?.accelerator } }
        return AnalysisOutcome(TrackAnalysis(media.id, duration, head, tail, ranOn))
    }

    private suspend fun analyzeSection(
        window: AnalysisWindow,
        edge: GridEdge,
        beatModel: BeatActivationModel?,
    ): SectionAnalysis {
        val energy = EnergyProfile.measure(window.samples, BeatModelFeatures.SAMPLE_RATE_HZ, window.startMs)
        val features = SpectralAnalyzer().analyze(window.samples)
        val sectionEnd = window.startMs + window.lengthMs
        // The grid is fitted where a blend can happen: the first half minute of music at the
        // head, the last half minute of music at the tail.
        val (focusFrom, focusUntil) = when (edge) {
            GridEdge.START -> {
                val from = energy.firstAudibleMs() ?: window.startMs
                from to minOf(from + GRID_FOCUS_MS, sectionEnd)
            }
            GridEdge.END -> {
                val until = energy.lastAudibleEndMs() ?: sectionEnd
                maxOf(until - GRID_FOCUS_MS, window.startMs) to until
            }
        }
        val activations = beatModel?.let { infer(it, features.mel) }
        val modelGrid = activations?.let {
            fitBeatGrid(pickBeatEvents(it), window.startMs, focusFrom, focusUntil, edge)
        }
        // This uses the spectrum already computed for key, not a CPU neural delegate.
        // Keep an existing model grid (including a non-four-beat meter); use local rhythm when
        // inference failed or could not supply a grid at all.
        val localGrid = if (modelGrid == null && energy.firstAudibleMs() != null) {
            estimateOnsetBeatGrid(features.mel, window.startMs, focusFrom, focusUntil, edge)
        } else null
        return SectionAnalysis(
            startMs = window.startMs,
            endMs = sectionEnd,
            energy = energy,
            grid = modelGrid ?: localGrid,
            key = estimateKey(features.chroma),
            gridSource = when {
                modelGrid != null -> BeatGridSource.MODEL
                localGrid != null -> BeatGridSource.LOCAL_RHYTHM
                else -> null
            },
        )
    }

    private suspend fun infer(expected: BeatActivationModel, mel: MelFrames): BeatActivations? = modelLock.withLock {
        // Another analysis may have retired this model while this section computed its spectrum.
        if (model !== expected) return@withLock null
        try {
            runBeatModel(expected, mel)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            model = null
            unavailableSince = TimeSource.Monotonic.markNow()
            _accelerator.value = BeatAcceleratorState.Unavailable(
                strings.beatModelDevicesFailed(failure.message ?: expected.deviceLabel), retryable = true,
            )
            runCatching { expected.close() }
            null // Keep energy and key; a driver failure is not an audio-decode failure.
        }
    }

    private suspend fun loadedModel(retryNow: Boolean = false): BeatActivationModel? = modelLock.withLock {
        model?.let { return@withLock it }
        val unavailable = _accelerator.value as? BeatAcceleratorState.Unavailable
        if (unavailable != null) {
            // A platform that cannot run the model will not start to during this session; a
            // download that failed may succeed later.
            val since = unavailableSince
            val retry = unavailable.retryable && (retryNow || since == null || since.elapsedNow() >= RETRY_AFTER)
            if (!retry) return@withLock null
        }
        _accelerator.value = BeatAcceleratorState.Loading
        val availability = try {
            modelLoader.load()
        } catch (cancelled: CancellationException) {
            _accelerator.value = BeatAcceleratorState.NotLoaded
            throw cancelled
        } catch (failure: Throwable) {
            BeatModelAvailability.Unavailable(failure.message ?: failure::class.simpleName.orEmpty())
        }
        when (availability) {
            is BeatModelAvailability.Ready -> {
                model = availability.model
                _accelerator.value = BeatAcceleratorState.Ready(
                    availability.model.accelerator,
                    availability.model.deviceLabel,
                )
                availability.model
            }
            is BeatModelAvailability.Unavailable -> {
                _accelerator.value = BeatAcceleratorState.Unavailable(availability.reason, availability.retryable)
                unavailableSince = TimeSource.Monotonic.markNow()
                null
            }
        }
    }
}
