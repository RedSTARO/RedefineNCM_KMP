package com.leejlredstar.redefinencm.kmp.viewmodel

import com.leejlredstar.redefinencm.kmp.i18n.UiText
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.i18n.uiText
import com.leejlredstar.redefinencm.kmp.util.getStringAsync
import com.leejlredstar.redefinencm.kmp.util.getBooleanAsync
import com.leejlredstar.redefinencm.kmp.data.Repository
import com.leejlredstar.redefinencm.kmp.data.NcmAccountRequest
import com.leejlredstar.redefinencm.kmp.data.SongWikiSummary
import com.leejlredstar.redefinencm.kmp.data.api.dto.CommentMusic
import com.leejlredstar.redefinencm.kmp.data.api.dto.CommentMusicComments
import com.leejlredstar.redefinencm.kmp.data.local.LocalAccount
import com.leejlredstar.redefinencm.kmp.data.local.LocalLibraryStore
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderId
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderArtist
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderItemId
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderTrack
import com.leejlredstar.redefinencm.kmp.data.provider.isSameSongAs
import com.leejlredstar.redefinencm.kmp.data.toPlayerMediaInfo
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderRegistry
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderCapability
import com.leejlredstar.redefinencm.kmp.data.provider.StreamFailure
import com.leejlredstar.redefinencm.kmp.data.provider.providerIdOrLegacy
import com.leejlredstar.redefinencm.kmp.data.provider.toProviderItemIdOrNull
import com.leejlredstar.redefinencm.kmp.download.LocalMediaAssets
import com.leejlredstar.redefinencm.kmp.lyric.LyricCapabilityLevel
import com.leejlredstar.redefinencm.kmp.lyric.LyricQuery
import com.leejlredstar.redefinencm.kmp.lyric.LyricResolution
import com.leejlredstar.redefinencm.kmp.lyric.LyricResolver
import com.leejlredstar.redefinencm.kmp.lyric.LyricSource
import com.leejlredstar.redefinencm.kmp.lyric.LyricSourceMode
import com.leejlredstar.redefinencm.kmp.lyric.LyricSourceModeGate
import com.leejlredstar.redefinencm.kmp.lyric.supportsDynamicNowPlayingCover
import com.leejlredstar.redefinencm.kmp.notification.lyricSurface
import com.leejlredstar.redefinencm.kmp.player.*
import com.leejlredstar.redefinencm.kmp.smtc.osMediaControls
import com.leejlredstar.amll.compose.lyric.LyricParser
import com.leejlredstar.redefinencm.kmp.util.DownloadScanResult
import com.leejlredstar.redefinencm.kmp.util.DownloadedSongsCache
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class LyricPlaybackClock(
    val mediaId: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val advancing: Boolean = false,
    val seekGeneration: Long = 0L,
)

sealed interface LyricUiState {
    data object Idle : LyricUiState
    data object Loading : LyricUiState
    data class Empty(
        val capabilityLevel: LyricCapabilityLevel? = null,
    ) : LyricUiState
    data class Content(
        val lineCount: Int,
        val capabilityLevel: LyricCapabilityLevel,
    ) : LyricUiState
    data class Error(val message: UiText) : LyricUiState

    /** The track's provider offers no lyrics through the app; [message] says so. */
    data class Unsupported(val message: UiText) : LyricUiState
}

val LyricUiState.lyricCapabilityLevel: LyricCapabilityLevel?
    get() = when (this) {
        is LyricUiState.Content -> capabilityLevel
        is LyricUiState.Empty -> capabilityLevel
        is LyricUiState.Idle,
        is LyricUiState.Loading,
        is LyricUiState.Error,
        is LyricUiState.Unsupported,
        -> null
    }

sealed interface SongWikiUiState {
    data object Idle : SongWikiUiState
    data class Loading(val mediaId: String) : SongWikiUiState
    data class Content(val mediaId: String, val summary: SongWikiSummary) : SongWikiUiState
    data class Empty(val mediaId: String) : SongWikiUiState
    data class Error(val mediaId: String, val message: UiText) : SongWikiUiState

    /** The track's provider has no song details. */
    data class Unsupported(val mediaId: String) : SongWikiUiState
}

/**
 * The first name of a queue item's artist line, which each list joins its own way: "A, B" from
 * NetEase's lists, "A / B" from the provider-neutral ones.
 */
internal fun firstArtistOf(artistLine: String): String =
    artistLine.split(*ArtistJoiners).first().trim()

private val ArtistJoiners = arrayOf(", ", " / ", "/", "、")

private val ArtistJoiner = Regex(ArtistJoiners.joinToString("|") { Regex.escape(it) })

/**
 * Every reading of an artist line's first artist: each prefix that ends at a joiner, then the whole
 * line. A queue item keeps only the joined line, so "AC/DC" cannot be told from "AC" and "DC";
 * offering each cut lets a match find the one the other provider spells out. Cuts are taken only at
 * joiners, so "Bey" is never offered for "Beyond".
 */
internal fun artistLineHeads(artistLine: String): List<String> {
    val heads = ArtistJoiner.findAll(artistLine).map { artistLine.substring(0, it.range.first) } + artistLine
    return heads.map(String::trim).filter(String::isNotEmpty).distinct().toList()
}

/**
 * The first of [candidates] that is the same song as a queue item, whichever reading of the item's
 * artist line matches. The match itself is the strict one the merged search rows use.
 */
internal fun sameSongIn(
    id: ProviderItemId,
    title: String,
    artistLine: String,
    durationMillis: Long,
    candidates: List<ProviderTrack>,
): ProviderTrack? {
    val originals = artistLineHeads(artistLine).ifEmpty { listOf(artistLine) }.map { artist ->
        ProviderTrack(
            id = id,
            title = title,
            artists = listOf(ProviderArtist(id = null, name = artist)),
            durationMillis = durationMillis,
        )
    }
    return candidates.firstOrNull { candidate -> originals.any { it.isSameSongAs(candidate) } }
}

/** How many hits of each other provider a source switch looks through for the same song. */
private const val SourceSwitchSearchLimit = 10

/**
 * What a heart tapped without a signed-in account says: nothing while the account is still being
 * looked up, a plain failure when the server could not be reached, otherwise a pointer to sign-in.
 */
internal fun favoriteNotSignedInMessage(
    accountLoading: Boolean,
    accountUnreachable: Boolean,
    provider: String,
    title: String,
): String? = when {
    accountLoading -> null
    accountUnreachable -> strings.likeFailed(title)
    else -> strings.likeNeedsSignIn(provider)
}

data class FavoriteUiState(
    val mediaId: String? = null,
    val isLiked: Boolean = false,
    /** Kept in the local account's favourites rather than the provider account's likes. */
    val local: Boolean = false,
)

internal data class DynamicCoverUiState(
    private val artwork: LocalArtworkResolutionState? = null,
    private val url: String? = null,
) {
    fun urlFor(media: MediaInfo?, occurrence: Long, currentArtwork: LocalArtworkResolutionState): String? =
        url?.takeIf { artwork == currentArtwork && localArtworkAllowsDynamicCover(media, currentArtwork, occurrence) }
}

/** [media] is the original player metadata, never the copy with a local artwork URI. */
internal data class LocalArtworkResolutionState(
    val media: MediaInfo? = null,
    val occurrence: Long = 0L,
    val pending: Boolean = false,
    val localUri: String? = null,
    val revision: Long = 0L,
) {
    fun localUriFor(media: MediaInfo?, occurrence: Long): String? =
        localUri?.takeIf { !pending && media != null && media == this.media && occurrence == this.occurrence }
}

internal fun localArtworkAllowsDynamicCover(
    media: MediaInfo?,
    state: LocalArtworkResolutionState,
    occurrence: Long,
): Boolean =
    media != null && media == state.media && occurrence == state.occurrence &&
        !state.pending && state.localUri == null

internal fun completeLocalArtworkResolutionState(
    state: LocalArtworkResolutionState,
    request: LocalArtworkResolutionState,
    localUri: String?,
): LocalArtworkResolutionState =
    if (state == request && state.pending) state.copy(pending = false, localUri = localUri) else state

internal suspend fun withTemporaryLocalArtworkUri(
    dispatcher: CoroutineDispatcher,
    resolve: suspend () -> String?,
    release: (String) -> Unit,
    use: suspend (String?) -> Unit,
) {
    var uri: String? = null
    try {
        withContext(dispatcher) {
            // Own the result before switching back: prompt cancellation can discard the
            // withContext result after the resolver has already created an object URL.
            uri = resolve()?.takeIf(String::isNotBlank)
        }
        currentCoroutineContext().ensureActive()
        use(uri)
    } finally {
        uri?.let(release)
    }
}

/**
 * Ported from the original Android NowPlayingViewModel.
 *
 * Invariant kept from the original: the visible queue and current highlight MUST always be
 * rebuilt together from the current Player state via rebuildPlaylistFromTimeline(). Never update
 * them independently; doing so brings back the shuffle highlight misalignment bug.
 */
class NowPlayingViewModel(
    private val repo: Repository,
    private val player: PlatformPlayer,
    private val mainViewModel: MainViewModel,
    private val settings: PlatformSettings,
    private val lyricResolver: LyricResolver,
    private val localMediaAssets: LocalMediaAssets,
    private val providers: MusicProviderRegistry,
    private val localLibrary: LocalLibraryStore,
    private val localAccount: LocalAccount,
    private val lyricSourceModeGate: LyricSourceModeGate,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // ── Provider ──
    /**
     * What the current track's provider offers. Every NetEase-only feature below checks this
     * rather than whether the id parses as a number, and shows "not offered" instead of an error.
     */
    val currentCapabilities: StateFlow<Set<ProviderCapability>> = player.currentMedia
        .map { media -> providers.capabilitiesOf(media?.id) }
        .stateIn(scope, SharingStarted.Eagerly, providers.capabilitiesOf(player.currentMedia.value?.id))

    /**
     * Whether the local account is switched on, and so keeps the hearts of a provider without the
     * account's own likes. False until the stored switch has been read.
     */
    val localFavoritesEnabled: StateFlow<Boolean> = localAccount.enabledUpdates()
        .stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * Why the current track could not be played, while that is still the case. The players only
     * report that nothing resolved; the reason comes from the provider registry.
     */
    val playbackFailure: StateFlow<StreamFailure?> = combine(
        player.currentMedia,
        providers.streamFailures,
    ) { media, failure -> failure?.takeIf { media != null && it.mediaId == media.id } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** The NetEase song id behind [mediaId]; null for any other provider's track. */
    private fun neteaseSongId(mediaId: String?): Long? =
        mediaId?.toProviderItemIdOrNull()?.neteaseIdOrNull?.takeIf { it > 0L }

    /** The outcome of the last 换源, for the app's snackbar; consumed once shown. */
    val sourceSwitchMessage = MutableStateFlow<String?>(null)
    val favoriteMessage = MutableStateFlow<String?>(null)

    fun consumeFavoriteMessage() { favoriteMessage.value = null }

    fun consumeSourceSwitchMessage() {
        sourceSwitchMessage.value = null
    }

    /**
     * Whether a failed track can be offered in another provider's copy. Not under shuffle: the
     * players re-shuffle a queue that is set again, so replacing one item would reorder the rest,
     * and the queue order is the one thing a switch must not change. Not when no other provider
     * is switched on either: the search would have nowhere to look.
     */
    internal suspend fun sourceSwitchAction(failure: StreamFailure): (() -> Unit)? {
        val occurrence = player.currentQueueOccurrence()?.takeIf { it.media.id == failure.mediaId }
            ?: return null
        if (!providers.hasAvailableOtherThan(failure.provider) || !isCurrentSwitch(occurrence, failure)) return null
        return { switchSource(occurrence, failure) }
    }

    private fun isCurrentSwitch(occurrence: QueueOccurrence, failure: StreamFailure): Boolean =
        occurrence.matches(player.queueSnapshot.value, player.playbackOccurrence.value) &&
            providers.streamFailures.value?.sequence == failure.sequence

    private fun switchSource(occurrence: QueueOccurrence, failure: StreamFailure) {
        if (!isCurrentSwitch(occurrence, failure)) return
        val media = occurrence.media
        scope.launch {
            val search = withContext(Dispatchers.Default) {
                findSameSongElsewhere(media, excluding = failure.provider)
            }
            if (!isCurrentSwitch(occurrence, failure)) return@launch
            val alternate = when (search) {
                is SameSongSearch.Found -> search.track
                SameSongSearch.NoOtherProvider -> {
                    sourceSwitchMessage.value = strings.sourceSwitchNoOtherProvider
                    return@launch
                }
                SameSongSearch.SearchFailed -> {
                    sourceSwitchMessage.value = strings.sourceSwitchSearchFailed
                    return@launch
                }
                SameSongSearch.NotFound -> {
                    sourceSwitchMessage.value = strings.sourceSwitchNoAlternate
                    return@launch
                }
            }
            val snapshot = player.queueSnapshot.value
            val index = occurrence.playIndex
            val replacement = alternate.toPlayerMediaInfo(sourceId = media.sourceId)
            player.setQueue(snapshot.items.toMutableList().also { it[index] = replacement }, index)
            sourceSwitchMessage.value = strings.sourceSwitched(alternate.provider.displayName, media.title)
        }
    }

    private suspend fun findSameSongElsewhere(media: MediaInfo, excluding: MusicProviderId): SameSongSearch {
        val id = media.id.toProviderItemIdOrNull() ?: return SameSongSearch.NotFound
        val others = providers.available().filter { it.id != excluding }.associate { it.id to 0 }
        if (others.isEmpty()) return SameSongSearch.NoOtherProvider
        val pages = providers.searchPages(
            "${media.title} ${firstArtistOf(media.artist)}",
            others,
            SourceSwitchSearchLimit,
        )
        val found = sameSongIn(
            id = id,
            title = media.title,
            artistLine = media.artist,
            durationMillis = media.duration,
            candidates = pages.filterNot { it.failed }.flatMap { it.tracks },
        )
        return when {
            found != null -> SameSongSearch.Found(found)
            pages.any { it.failed } -> SameSongSearch.SearchFailed
            else -> SameSongSearch.NotFound
        }
    }

    private sealed interface SameSongSearch {
        data class Found(val track: ProviderTrack) : SameSongSearch
        /** No other provider is switched on, so nothing was searched. */
        data object NoOtherProvider : SameSongSearch
        /** Nothing matched, and at least one provider's search failed rather than came back empty. */
        data object SearchFailed : SameSongSearch
        data object NotFound : SameSongSearch
    }

    private fun supports(mediaId: String?, capability: ProviderCapability): Boolean =
        capability in providers.capabilitiesOf(mediaId)

    private fun providerName(mediaId: String?): String =
        (mediaId?.providerIdOrLegacy() ?: MusicProviderId.Legacy).displayName

    // ── Player state ──
    /** Effective media for existing callers; use the player's original media to scope artwork. */
    val currentMedia = MutableStateFlow(player.currentMedia.value)
    val playerStatusRestoreState: StateFlow<PlayerStatusRestoreState> =
        mainViewModel.playerStatusRestoreState
    val isPlaying = MutableStateFlow(player.isPlaying.value)
    val playerState = MutableStateFlow(player.state.value)
    val currentPosition = MutableStateFlow(player.position.value)
    val songLength = MutableStateFlow(player.duration.value)
    val shuffleStatus = MutableStateFlow(player.shuffleEnabled.value)

    // ── Queue ──
    private val _queueSnapshot = MutableStateFlow(player.queueSnapshot.value)
    val queueSnapshot: StateFlow<PlayerQueueSnapshot> = _queueSnapshot.asStateFlow()

    // ── Lyrics ──
    internal val lyricClock = merge(
        player.currentMedia, player.position, player.duration, player.isPlaying, player.state,
        player.positionDiscontinuity,
    ).conflate().map { readLyricClock() }.distinctUntilChanged()

    internal fun readLyricClock(): LyricPlaybackClock = LyricPlaybackClock(
        mediaId = player.currentMedia.value?.id,
        positionMs = player.position.value,
        durationMs = player.duration.value,
        advancing = player.isPlaying.value && player.state.value == PlayerState.PLAYING,
        seekGeneration = player.positionDiscontinuity.value,
    )

    val lyricIndex = MutableStateFlow(0)
    val lyricMap = MutableStateFlow<LinkedHashMap<Long?, String?>>(linkedMapOf())
    val rawLyric = MutableStateFlow("") // raw LRC text for external lyric renderers
    val rawWordLyric = MutableStateFlow("") // raw YRC text for word-level external lyric renderers
    val rawTtmlLyric = MutableStateFlow("")
    val rawTranslatedLyric = MutableStateFlow("")
    val rawRomanLyric = MutableStateFlow("")
    val wordLyricLines = MutableStateFlow<List<LyricParser.WordLine>>(emptyList())
    val untimedLyricLines = MutableStateFlow<List<String>>(emptyList())
    val activeLyricSource = MutableStateFlow<LyricSource?>(null)
    val activeLyricEndpoint = MutableStateFlow("")
    val lyricSourceMode: StateFlow<LyricSourceMode> = lyricSourceModeGate.mode
    val showTranslatedLyric = MutableStateFlow(false)
    val showRomanLyric = MutableStateFlow(false)
    val lyricMediaId = MutableStateFlow(player.currentMedia.value?.id)
    val lyricUiState = MutableStateFlow<LyricUiState>(
        if (player.currentMedia.value == null) LyricUiState.Idle else LyricUiState.Loading,
    )
    val lyricLoadError = MutableStateFlow<UiText?>(null)

    // ── Comments ──
    val comments = MutableStateFlow<CommentMusic?>(null)
    val commentsLoading = MutableStateFlow(false)
    val commentsLoadError = MutableStateFlow<UiText?>(null)
    val commentsFromCache = MutableStateFlow(false)

    /** Hot or latest: the two orderings the comment sheet switches between. */
    val commentsShowHot = MutableStateFlow(true)
    /** Pages loaded after the first, for the ordering shown now. */
    val moreComments = MutableStateFlow<List<CommentMusicComments>>(emptyList())
    val moreCommentsAvailable = MutableStateFlow(false)
    val moreCommentsLoading = MutableStateFlow(false)
    val moreCommentsError = MutableStateFlow<UiText?>(null)

    // ── Song wiki ──
    val songWikiUiState = MutableStateFlow<SongWikiUiState>(SongWikiUiState.Idle)

    // ── Favorite ──
    val favoriteUiState = MutableStateFlow(FavoriteUiState())

    // ── Artwork ──
    val useDynamicCover = MutableStateFlow(false)
    internal val dynamicCoverUiState = MutableStateFlow(DynamicCoverUiState())
    private val _localArtworkState = MutableStateFlow(player.currentMedia.value.let { media ->
        LocalArtworkResolutionState(
            media = media,
            occurrence = player.playbackOccurrence.value,
            pending = media != null,
        )
    })
    internal val localArtworkState: StateFlow<LocalArtworkResolutionState> = _localArtworkState.asStateFlow()

    init {
        initLyricPreferences()
        initPlayerSync()
        initLocalArtworkSync()
        initLyricSync()
        initFavoriteSync()
        initDynamicCoverPreference()
        initDynamicCoverSync()
    }

    private fun initPlayerSync() {
        scope.launch {
            player.state.collect { state ->
                playerState.value = state
            }
        }
        scope.launch {
            player.isPlaying.collect { playing ->
                isPlaying.value = playing
                osMediaControls.updateMetadata(isPlaying = playing)
            }
        }
        scope.launch {
            player.position.collect { pos ->
                currentPosition.value = pos
                osMediaControls.updateMetadata(position = pos)
            }
        }
        scope.launch {
            player.duration.collect { dur ->
                songLength.value = dur
                osMediaControls.updateMetadata(duration = dur)
            }
        }
        scope.launch {
            player.currentMedia.collectLatest { media ->
                if (player.currentMedia.value != media) return@collectLatest
                // Advance before the first suspension: an A → B → A switch must reject the
                // original A request even if its cancellation is delivered late.
                val lyricGeneration = beginLyricRequest()
                val localUri = localArtworkState.value.localUriFor(media, player.playbackOccurrence.value)
                currentMedia.value = if (localUri != null) media?.copy(artworkUri = localUri) else media
                songWikiFetchJob?.cancel()
                songWikiFetchJob = null
                songWikiRequestGeneration += 1
                songWikiUiState.value = SongWikiUiState.Idle
                commentsFetchJob?.cancel()
                comments.value = null
                commentsLoading.value = false
                commentsLoadError.value = null
                commentsFromCache.value = false
                commentsShowHot.value = !userPrefersLatestComments
                resetMoreComments()
                if (media != null) {
                    preparePendingLyricsForMedia(media)
                    // Only a provider with downloads can have a local copy.
                    val songId = neteaseSongId(media.id)
                        ?.takeIf { supports(media.id, ProviderCapability.DOWNLOAD) }
                    val localAudioAvailable = songId != null && withContext(Dispatchers.Default) {
                        when (DownloadedSongsCache.ensureInitialized()) {
                            is DownloadScanResult.Success ->
                                DownloadedSongsCache.isDownloaded(songId)
                            is DownloadScanResult.Failure -> false
                        }
                    }
                    fetchLyrics(
                        media = media,
                        preferLocal = localAudioAvailable,
                        requestGeneration = lyricGeneration,
                    )
                } else {
                    clearLyrics()
                    lyricSurface.clearFocus()
                }
            }
        }
        // Queue/order/index/current media are published by each player as one immutable snapshot.
        // This is the only input to visible queue state, so shuffle transitions cannot combine a
        // new order with the previous index.
        scope.launch {
            player.queueSnapshot.collect { snapshot ->
                rebuildPlaylistFromTimeline(snapshot)
                scheduleNextLyricPrefetch(snapshot)
            }
        }
    }

    private fun initLocalArtworkSync() {
        scope.launch {
            var artworkRevision = 0L
            combine(player.currentMedia, player.playbackOccurrence) { _, _ ->
                player.currentMedia.value to player.playbackOccurrence.value
            }.distinctUntilChanged().collectLatest { (media, occurrence) ->
                if (!isArtworkSelectionCurrent(media, occurrence)) return@collectLatest
                val pending = LocalArtworkResolutionState(media, occurrence, pending = media != null)
                _localArtworkState.value = pending
                publishArtworkMetadata(media)
                if (media == null) return@collectLatest

                val songId = neteaseSongId(media.id)?.takeIf { supports(media.id, ProviderCapability.DOWNLOAD) }
                if (songId == null) {
                    _localArtworkState.value = pending.copy(pending = false)
                    return@collectLatest
                }
                withContext(Dispatchers.Default) { DownloadedSongsCache.ensureInitialized() }
                if (!isArtworkSelectionCurrent(media, occurrence)) return@collectLatest
                combine(
                    DownloadedSongsCache.observeTrack(songId),
                    localMediaAssets.observeArtworkChanges(songId),
                ) { file, _ -> file }.collectLatest artwork@{ file ->
                    if (!isArtworkSelectionCurrent(media, occurrence)) return@artwork
                    val previous = _localArtworkState.value
                    val request = pending.copy(revision = ++artworkRevision)
                    _localArtworkState.value = request
                    if (previous.localUri != null) publishArtworkMetadata(media)
                    if (file == null) {
                        _localArtworkState.value = request.copy(pending = false)
                        return@artwork
                    }
                    withTemporaryLocalArtworkUri(
                        dispatcher = Dispatchers.Default,
                        resolve = {
                            try {
                                localMediaAssets.resolveArtworkUri(songId)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                null
                            }
                        },
                        release = localMediaAssets::releaseArtworkUri,
                    ) publish@{ uri ->
                        if (!isArtworkSelectionCurrent(media, occurrence) || DownloadedSongsCache.snapshot()[songId] != file) {
                            return@publish
                        }
                        val state = _localArtworkState.value
                        val completed = completeLocalArtworkResolutionState(state, request, uri)
                        if (completed === state) return@publish
                        _localArtworkState.value = completed
                        if (uri != null) {
                            publishArtworkMetadata(media.copy(artworkUri = uri))
                            // In the browser the URI is a leased object URL. This selection and
                            // download own it until either changes or the ViewModel is cleared.
                            awaitCancellation()
                        }
                    }
                }
            }
        }
    }

    private fun isArtworkSelectionCurrent(media: MediaInfo?, occurrence: Long): Boolean =
        player.currentMedia.value == media && player.playbackOccurrence.value == occurrence

    private fun publishArtworkMetadata(media: MediaInfo?) {
        currentMedia.value = media
        if (media == null) {
            osMediaControls.clear()
        } else {
            osMediaControls.updateMetadata(
                title = media.title,
                artist = media.artist,
                album = media.albumTitle,
                artworkUri = media.artworkUri,
                duration = player.duration.value.takeIf { it > 0L } ?: media.duration,
            )
        }
    }

    /**
     * Rebuild the visible playlist, window-order indices, and current highlight
     * from the current Player state. This is the SINGLE rebuild path: all track transitions,
     * shuffle toggles, and timeline changes go through here.
     */
    fun rebuildPlaylistFromTimeline(snapshot: PlayerQueueSnapshot = player.queueSnapshot.value) {
        _queueSnapshot.value = snapshot
        shuffleStatus.value = snapshot.shuffleEnabled
    }

    private fun initLyricSync() {
        scope.launch {
            val playbackProgress = combine(currentPosition, songLength) { position, duration ->
                position to duration
            }
            combine(
                playbackProgress,
                lyricMap,
                currentMedia,
                isPlaying,
                lyricMediaId,
            ) { progress, map, media, playing, loadedLyricMediaId ->
                val (position, duration) = progress
                val lyricsBelongToMedia = media != null && media.id == loadedLyricMediaId
                var index = -1
                var currentLyric: String? = null
                var nextLyric: String? = null
                if (lyricsBelongToMedia) {
                    var candidateIndex = 0
                    val iterator = map.entries.iterator()
                    while (iterator.hasNext()) {
                        val (time, lyric) = iterator.next()
                        if (time != null && position >= time) {
                            index = candidateIndex
                            currentLyric = lyric
                            candidateIndex += 1
                        } else {
                            if (index < 0) {
                                index = 0
                                currentLyric = lyric
                                nextLyric = if (iterator.hasNext()) iterator.next().value else null
                            } else {
                                nextLyric = lyric
                            }
                            break
                        }
                    }
                }
                LyricNotificationPayload(
                    index = index.coerceAtLeast(0),
                    media = media,
                    currentLyric = currentLyric,
                    nextLyric = nextLyric,
                    isPlaying = playing,
                    positionMs = (position.coerceAtLeast(0L) / 1_000L) * 1_000L,
                    durationMs = duration,
                )
            }.distinctUntilChanged().collect { payload ->
                lyricIndex.value = payload.index
                val media = payload.media
                if (media == null) {
                    lyricSurface.clearFocus()
                } else {
                    lyricSurface.updateLyric(
                        trackId = media.id,
                        title = media.title,
                        artist = media.artist,
                        currentLyric = payload.currentLyric,
                        nextLyric = payload.nextLyric,
                        artworkUri = media.artworkUri,
                        isPlaying = payload.isPlaying,
                        positionMs = payload.positionMs,
                        durationMs = payload.durationMs,
                    )
                }
            }
        }
    }

    private fun initFavoriteSync() {
        scope.launch {
            combine(player.currentMedia, mainViewModel.accountBinding) { media, account -> media?.id to account }
                .distinctUntilChanged()
                .collectLatest { (mediaId, account) ->
                    favoriteActionJob?.cancel()
                    val requestGeneration = ++favoriteStatusGeneration
                    // A provider without the account's own likes keeps its heart in the local
                    // account's favourites, which need no sign-in, while that account is switched
                    // on. The switch is followed here rather than beside the track above, so
                    // flipping it never repeats NetEase's like check or cancels a like in flight.
                    if (mediaId != null && !supports(mediaId, ProviderCapability.LIKE)) {
                        localAccount.enabledUpdates().collectLatest { enabled ->
                            if (enabled) {
                                favoriteUiState.value = FavoriteUiState(mediaId = mediaId, local = true)
                                localLibrary.updates().collect { library ->
                                    favoriteUiState.value = FavoriteUiState(
                                        mediaId = mediaId,
                                        isLiked = library.isFavorite(mediaId),
                                        local = true,
                                    )
                                }
                            } else {
                                favoriteUiState.value = FavoriteUiState()
                            }
                        }
                        return@collectLatest
                    }
                    val songId = neteaseSongId(mediaId)
                        ?.takeIf { supports(mediaId, ProviderCapability.LIKE) }
                    if (songId == null || account == null || !mainViewModel.isAccountCurrent(account)) {
                        favoriteUiState.value = FavoriteUiState()
                        return@collectLatest
                    }

                    favoriteUiState.value = FavoriteUiState(mediaId = mediaId)
                    val isLiked = withContext(Dispatchers.Default) {
                        repo.isSongLiked(songId, account.cookie) {
                            mainViewModel.isAccountCurrent(account) && player.currentMedia.value?.id == mediaId
                        }
                    }
                    if (
                        requestGeneration == favoriteStatusGeneration &&
                        player.currentMedia.value?.id == mediaId &&
                        mainViewModel.isAccountCurrent(account)
                    ) {
                        favoriteUiState.value = FavoriteUiState(
                            mediaId = mediaId,
                            isLiked = isLiked == true,
                        )
                    }
                }
        }
    }

    private fun initDynamicCoverPreference() {
        scope.launch {
            try {
                settings.awaitLoaded()
                setUseDynamicCover(
                    settings.getBooleanAsync(SettingKeys.USE_DYNAMIC_COVER, false),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                setUseDynamicCover(false)
            }
        }
    }

    private fun initLyricPreferences() {
        scope.launch {
            try {
                settings.awaitLoaded()
                lyricSourceModeGate.initialize(settings)
                val showTranslation = settings.getBooleanAsync(
                    SettingKeys.SHOW_TRANSLATED_LYRIC,
                    SettingKeys.SHOW_TRANSLATED_LYRIC_DEFAULT,
                )
                val showRoman = settings.getBooleanAsync(
                    SettingKeys.SHOW_ROMAN_LYRIC,
                    false,
                )
                showTranslatedLyric.value = showTranslation
                showRomanLyric.value = showRoman
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                showTranslatedLyric.value = false
                showRomanLyric.value = false
                // The persisted privacy choice is unknown, so do not send a song ID to a
                // third-party source. Backend-only keeps lyrics functional while failing closed.
                lyricSourceModeGate.failInitialLoad()
            }
        }
    }

    private fun initDynamicCoverSync() {
        scope.launch {
            combine(localArtworkState, mainViewModel.uid, useDynamicCover) { artwork, uid, enabled ->
                DynamicCoverRequest(artwork, uid, enabled)
            }.distinctUntilChanged().collectLatest { (artwork, uid, enabled) ->
                val media = artwork.media
                val occurrence = artwork.occurrence
                if (localArtworkState.value != artwork || !isArtworkSelectionCurrent(media, occurrence)) {
                    return@collectLatest
                }
                dynamicCoverUiState.value = DynamicCoverUiState()
                val songId = neteaseSongId(media?.id)?.takeIf { supports(media?.id, ProviderCapability.DYNAMIC_COVER) }
                if (!enabled || uid <= 0 || songId == null || !localArtworkAllowsDynamicCover(media, artwork, occurrence)) {
                    return@collectLatest
                }

                val url = withContext(Dispatchers.Default) { repo.getSongDynamicCoverUrl(songId) }
                currentCoroutineContext().ensureActive()
                if (useDynamicCover.value && mainViewModel.uid.value == uid &&
                    isArtworkSelectionCurrent(media, occurrence) && localArtworkState.value == artwork
                ) {
                    dynamicCoverUiState.value = DynamicCoverUiState(artwork, url)
                }
            }
        }
    }

    fun setUseDynamicCover(enabled: Boolean) {
        useDynamicCover.value = enabled && supportsDynamicNowPlayingCover
    }

    private var lyricFetchJob: Job? = null
    private var lyricPrefetchJob: Job? = null
    private val lyricRequestGeneration = MutableStateFlow(0L)
    private var commentsFetchJob: Job? = null
    private var moreCommentsJob: Job? = null
    /** The ordering the user picked last; a song without hot comments shows latest regardless. */
    private var userPrefersLatestComments = false
    private var songWikiFetchJob: Job? = null
    private var songWikiRequestGeneration = 0L
    private var favoriteActionJob: Job? = null
    private var favoriteStatusGeneration = 0L

    /**
     * The lyric query for [media], or null when its provider offers no lyrics. Any provider with
     * lyrics gets one; the resolver sends a non-NetEase track to that provider's own backend and
     * never to the NetEase-indexed TTML database.
     */
    private fun lyricQueryFor(media: MediaInfo): LyricQuery? {
        if (!supports(media.id, ProviderCapability.LYRIC)) return null
        val itemId = media.id.toProviderItemIdOrNull() ?: return null
        if (itemId.provider == MusicProviderId.NETEASE && neteaseSongId(media.id) == null) return null
        return LyricQuery(
            itemId = itemId,
            title = media.title,
            artist = media.artist,
            album = media.albumTitle,
            durationMs = media.duration,
        )
    }

    /** Only a downloaded NetEase track has local lyric sidecars. */
    private fun preferLocalLyrics(mediaId: String): Boolean =
        neteaseSongId(mediaId)?.let(DownloadedSongsCache::isDownloaded) == true

    private fun preparePendingLyricsForMedia(media: MediaInfo) {
        val mode = lyricSourceModeGate.currentModeOrNull()
        val preferLocal = preferLocalLyrics(media.id)
        val query = lyricQueryFor(media)
        val cachedResolution = if (query != null && mode != null) {
            lyricResolver.cachedResolution(query, mode, preferLocal)
        } else {
            null
        }
        prepareLyricsForMedia(media.id, cachedResolution)
    }

    private fun fetchLyrics(
        media: MediaInfo,
        preferLocal: Boolean = preferLocalLyrics(media.id),
        requestGeneration: Long = beginLyricRequest(),
    ) {
        val mediaId = media.id
        if (
            requestGeneration != lyricRequestGeneration.value ||
            currentMedia.value?.id != mediaId
        ) {
            return
        }
        val query = lyricQueryFor(media)
        val readyMode = lyricSourceModeGate.currentModeOrNull()
        val initialCachedResolution = if (query != null && readyMode != null) {
            lyricResolver.cachedResolution(query, readyMode, preferLocal)
        } else {
            null
        }
        prepareLyricsForMedia(mediaId, initialCachedResolution)
        // 网络必须离开 Main：桌面端 Main=Swing EDT，AMLL 软件渲染期间 EDT 饱和，
        // 运行其上的 Ktor 连接协程会超时（这是 lyric 连环 ConnectTimeout 的根因）。
        lyricFetchJob = scope.launch(Dispatchers.Default) {
            val mode = lyricSourceModeGate.awaitMode()
            if (query == null) {
                applyLyricsForMedia(mediaId, requestGeneration) {
                    if (supports(mediaId, ProviderCapability.LYRIC)) {
                        applyLyricError(UiText { it.songIdInvalid })
                    } else {
                        applyLyricUnsupported(UiText { it.providerLyricsUnsupported(providerName(mediaId)) })
                    }
                }
                return@launch
            }
            // The TTML database only knows NetEase songs, and "TTML only" forbids the other source,
            // so another provider's track has nothing to show and nothing is requested for it.
            if (!query.isNetease && mode == LyricSourceMode.TTML_ONLY) {
                applyLyricsForMedia(mediaId, requestGeneration) {
                    applyLyricUnsupported(UiText { it.lyricsTtmlOnlyForeignProvider(providerName(mediaId)) })
                }
                return@launch
            }
            val resolvedQuery = query
            var displayedResolution = initialCachedResolution
            val cachedAfterModeLoad = lyricResolver.cachedResolution(resolvedQuery, mode, preferLocal)
            if (cachedAfterModeLoad != null && cachedAfterModeLoad != displayedResolution) {
                applyLyricsForMedia(mediaId, requestGeneration) {
                    applyLyricResolution(cachedAfterModeLoad)
                }
                displayedResolution = cachedAfterModeLoad
            }
            try {
                lyricResolver.resolve(resolvedQuery, mode, preferLocal).collect { resolution ->
                    if (resolution != displayedResolution) {
                        applyLyricsForMedia(mediaId, requestGeneration) {
                            applyLyricResolution(resolution)
                        }
                        displayedResolution = resolution
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                applyLyricsForMedia(mediaId, requestGeneration) {
                    applyLyricError(UiText { it.lyricsRequestFailed })
                }
            }
        }
    }
    private fun beginLyricRequest(): Long {
        lyricFetchJob?.cancel()
        return lyricRequestGeneration.updateAndGet { it + 1L }
    }

    private fun prepareLyricsForMedia(
        mediaId: String,
        cachedResolution: LyricResolution?,
    ) {
        lyricMediaId.value = mediaId
        lyricIndex.value = 0
        if (cachedResolution == null) {
            clearLyricPayload()
            lyricLoadError.value = null
            lyricUiState.value = LyricUiState.Loading
        } else {
            applyLyricResolution(cachedResolution)
        }
    }

    private fun applyLyricResolution(resolution: LyricResolution) {
        when (resolution) {
            is LyricResolution.Found -> {
                val document = resolution.document
                val displayLyricMap = LyricParser.toLineLyricMap(document.lines)
                if (displayLyricMap.isEmpty()) {
                    applyLyricError(UiText { it.lyricsParseFailed })
                } else {
                    lyricLoadError.value = null
                    rawTtmlLyric.value = document.rawTtml
                    rawWordLyric.value = document.rawWordLyric
                    wordLyricLines.value = document.lines
                    untimedLyricLines.value = emptyList()
                    rawTranslatedLyric.value = document.rawTranslatedLyric
                    rawRomanLyric.value = document.rawRomanLyric
                    rawLyric.value = document.rawLineLyric
                    activeLyricSource.value = document.source
                    activeLyricEndpoint.value = document.endpoint
                    lyricMap.value = displayLyricMap
                    lyricUiState.value = LyricUiState.Content(
                        lineCount = displayLyricMap.size,
                        capabilityLevel = document.capabilityLevel,
                    )
                }
            }
            is LyricResolution.Untimed -> {
                val document = resolution.document
                clearLyricPayload()
                lyricLoadError.value = null
                rawLyric.value = document.rawLineLyric
                rawWordLyric.value = document.rawWordLyric
                rawTranslatedLyric.value = document.rawTranslatedLyric
                rawRomanLyric.value = document.rawRomanLyric
                untimedLyricLines.value = document.untimedLines
                activeLyricSource.value = document.source
                activeLyricEndpoint.value = document.endpoint
                lyricUiState.value = LyricUiState.Content(
                    lineCount = document.untimedLines.size,
                    capabilityLevel = LyricCapabilityLevel.UNSYNCED,
                )
            }
            LyricResolution.Empty -> {
                clearLyricPayload()
                lyricLoadError.value = null
                lyricUiState.value = LyricUiState.Empty()
            }
            is LyricResolution.Error ->
                applyLyricError(
                    resolution.message.takeIf(String::isNotBlank)?.let(::uiText)
                        ?: UiText { it.lyricsRequestFailed },
                )
        }
    }

    private fun scheduleNextLyricPrefetch(
        snapshot: PlayerQueueSnapshot = player.queueSnapshot.value,
    ) {
        lyricPrefetchJob?.cancel()
        val candidate = nextLyricPrefetchCandidate(snapshot)
        if (candidate == null) {
            lyricPrefetchJob = null
            return
        }
        lyricPrefetchJob = scope.launch(Dispatchers.Default) {
            val mode = lyricSourceModeGate.awaitMode()
            val localLibraryReady =
                DownloadedSongsCache.ensureInitialized() is DownloadScanResult.Success
            val songId = neteaseSongId(candidate.id)
                ?.takeIf { supports(candidate.id, ProviderCapability.LYRIC) }
                ?: return@launch
            val preferLocal = localLibraryReady && DownloadedSongsCache.isDownloaded(songId)
            val query = LyricQuery(
                songId = songId,
                title = candidate.title,
                artist = candidate.artist,
                album = candidate.albumTitle,
                durationMs = candidate.duration,
            )
            if (lyricResolver.cachedResolution(query, mode, preferLocal) != null) return@launch
            try {
                lyricResolver.resolveLatest(
                    query = query,
                    mode = mode,
                    preferLocal = preferLocal,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Prefetch is opportunistic; foreground loading retains its normal error state.
            }
        }
    }

    private fun clearLyrics() {
        lyricMediaId.value = null
        lyricIndex.value = 0
        rawLyric.value = ""
        rawWordLyric.value = ""
        rawTtmlLyric.value = ""
        rawTranslatedLyric.value = ""
        rawRomanLyric.value = ""
        wordLyricLines.value = emptyList()
        untimedLyricLines.value = emptyList()
        activeLyricSource.value = null
        activeLyricEndpoint.value = ""
        lyricLoadError.value = null
        lyricMap.value = linkedMapOf()
        lyricUiState.value = LyricUiState.Idle
    }

    private fun clearLyricPayload() {
        rawLyric.value = ""
        rawWordLyric.value = ""
        rawTtmlLyric.value = ""
        rawTranslatedLyric.value = ""
        rawRomanLyric.value = ""
        wordLyricLines.value = emptyList()
        untimedLyricLines.value = emptyList()
        activeLyricSource.value = null
        activeLyricEndpoint.value = ""
        lyricMap.value = linkedMapOf()
    }

    private fun applyLyricUnsupported(message: UiText) {
        clearLyricPayload()
        lyricLoadError.value = null
        lyricUiState.value = LyricUiState.Unsupported(message)
    }

    private fun applyLyricError(message: UiText) {
        clearLyricPayload()
        lyricLoadError.value = message
        lyricUiState.value = LyricUiState.Error(message)
    }

    /**
     * Applies [block] while [mediaId] is still the current lyric request. The lyric job runs on
     * Default, track changes run on Main, so the check and the writes run together on Main: a result
     * cannot pass the check, then land after a track change has switched the request.
     */
    private suspend inline fun applyLyricsForMedia(
        mediaId: String,
        requestGeneration: Long,
        crossinline block: () -> Unit,
    ) {
        withContext(Dispatchers.Main) {
            if (
                requestGeneration == lyricRequestGeneration.value &&
                lyricMediaId.value == mediaId &&
                currentMedia.value?.id == mediaId
            ) {
                block()
            }
        }
    }

    fun retryLyrics() {
        currentMedia.value?.let(::fetchLyrics)
    }

    fun setLyricSourceMode(mode: LyricSourceMode) {
        if (!lyricSourceModeGate.update(mode)) return
        currentMedia.value?.let(::fetchLyrics)
        scheduleNextLyricPrefetch()
    }

    fun setLyricDisplayOptions(
        showTranslation: Boolean,
        showRomanization: Boolean,
    ) {
        showTranslatedLyric.value = showTranslation
        showRomanLyric.value = showRomanization
    }

    fun getComments() {
        commentsFetchJob?.cancel()
        val mediaId = currentMedia.value?.id ?: return
        // A provider without comments shows that on the sheet; there is nothing to load.
        val id = neteaseSongId(mediaId)?.takeIf { supports(mediaId, ProviderCapability.COMMENTS) }
        if (id == null) {
            comments.value = null
            commentsLoading.value = false
            commentsLoadError.value = null
            return
        }
        commentsLoading.value = true
        commentsLoadError.value = null
        commentsFetchJob = scope.launch(Dispatchers.Default) {
            var emitted = false
            try {
                repo.getCommentMusic(id).collect { emission ->
                    if (currentMedia.value?.id == mediaId) {
                        emitted = true
                        comments.value = emission.value
                        commentsFromCache.value = emission.isFromCache
                        // A song with no hot comments opens on its latest ones.
                        if (emission.value.hotComments.isEmpty()) commentsShowHot.value = false
                        resetMoreComments()
                    }
                }
                if (
                    !emitted &&
                    currentMedia.value?.id == mediaId &&
                    currentCoroutineContext()[Job] == commentsFetchJob
                ) {
                    commentsLoadError.value = UiText { it.commentsLoadFailedRetry }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                if (
                    currentMedia.value?.id == mediaId &&
                    currentCoroutineContext()[Job] == commentsFetchJob
                ) {
                    commentsLoadError.value = failure.message?.let(::uiText) ?: UiText { it.commentsLoadFailed }
                }
            } finally {
                if (
                    currentMedia.value?.id == mediaId &&
                    currentCoroutineContext()[Job] == commentsFetchJob
                ) {
                    commentsLoading.value = false
                }
            }
        }
    }

    /** Switches the comment sheet between hot and latest; later pages start over. */
    fun setCommentsShowHot(hot: Boolean) {
        userPrefersLatestComments = !hot
        if (commentsShowHot.value == hot) return
        commentsShowHot.value = hot
        resetMoreComments()
    }

    /** Appends the next page of the ordering shown now. */
    fun loadMoreComments() {
        if (moreCommentsLoading.value || !moreCommentsAvailable.value) return
        val mediaId = currentMedia.value?.id ?: return
        val id = neteaseSongId(mediaId)?.takeIf { supports(mediaId, ProviderCapability.COMMENTS) } ?: return
        val firstPage = comments.value ?: return
        val hot = commentsShowHot.value
        val shown = (if (hot) firstPage.hotComments else firstPage.comments).size + moreComments.value.size
        moreCommentsLoading.value = true
        moreCommentsError.value = null
        moreCommentsJob = scope.launch(Dispatchers.Default) {
            val page = try {
                repo.getCommentPage(id, hot = hot, offset = shown)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            // A track change or a switch of ordering while this was in flight makes it stale.
            if (currentMedia.value?.id != mediaId || commentsShowHot.value != hot) return@launch
            if (page == null) {
                moreCommentsError.value = UiText { it.moreCommentsLoadFailed }
            } else {
                moreComments.value = moreComments.value + page.comments
                moreCommentsAvailable.value = page.hasMore && page.comments.isNotEmpty()
            }
            moreCommentsLoading.value = false
        }
    }

    private fun resetMoreComments() {
        moreCommentsJob?.cancel()
        moreComments.value = emptyList()
        moreCommentsLoading.value = false
        moreCommentsError.value = null
        val firstPage = comments.value
        moreCommentsAvailable.value = when {
            firstPage == null -> false
            commentsShowHot.value -> firstPage.moreHot
            else -> firstPage.more
        }
    }

    fun getSongWikiSummary() {
        val mediaId = currentMedia.value?.id
        if (mediaId == null) {
            songWikiFetchJob?.cancel()
            songWikiRequestGeneration += 1
            songWikiUiState.value = SongWikiUiState.Error(
                mediaId = "",
                message = UiText { it.nothingPlaying },
            )
            return
        }
        when (val state = songWikiUiState.value) {
            is SongWikiUiState.Loading -> if (state.mediaId == mediaId) return
            is SongWikiUiState.Content -> if (state.mediaId == mediaId) return
            is SongWikiUiState.Empty -> if (state.mediaId == mediaId) return
            is SongWikiUiState.Unsupported -> if (state.mediaId == mediaId) return
            else -> Unit
        }
        songWikiFetchJob?.cancel()
        val requestGeneration = ++songWikiRequestGeneration
        if (!supports(mediaId, ProviderCapability.SONG_WIKI)) {
            songWikiUiState.value = SongWikiUiState.Unsupported(mediaId)
            return
        }
        val id = neteaseSongId(mediaId)
        if (id == null) {
            songWikiUiState.value = SongWikiUiState.Error(
                mediaId = mediaId,
                message = UiText { it.songIdInvalid },
            )
            return
        }

        songWikiUiState.value = SongWikiUiState.Loading(mediaId)
        songWikiFetchJob = scope.launch(Dispatchers.Default) {
            try {
                val summary = repo.getSongWikiSummary(id)
                if (
                    currentMedia.value?.id != mediaId ||
                    requestGeneration != songWikiRequestGeneration
                ) return@launch
                songWikiUiState.value = when {
                    summary == null -> SongWikiUiState.Error(
                        mediaId = mediaId,
                        message = UiText { it.songDetailsLoadFailedLater },
                    )
                    summary.sections.isEmpty() -> SongWikiUiState.Empty(mediaId)
                    else -> SongWikiUiState.Content(mediaId, summary)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                if (
                    currentMedia.value?.id == mediaId &&
                    requestGeneration == songWikiRequestGeneration
                ) {
                    songWikiUiState.value = SongWikiUiState.Error(
                        mediaId = mediaId,
                        message = failure.message?.let(::uiText) ?: UiText { it.songDetailsLoadFailed },
                    )
                }
            }
        }
    }
    // ── Playback actions ──

    fun onFavClick() {
        val media = player.currentMedia.value ?: return
        if (!supports(media.id, ProviderCapability.LIKE)) {
            // The local favourites toggle both ways, unlike NetEase's like below. With the local
            // account switched off there is nowhere to keep the heart; the island calls this
            // without asking whether the heart is enabled, so the check is here.
            if (!localFavoritesEnabled.value) return
            val liked = favoriteUiState.value.let { it.mediaId == media.id && it.isLiked }
            scope.launch {
                localLibrary.setFavorite(media, favorite = !liked).onFailure {
                    favoriteMessage.value = strings.localFavoriteSaveFailed(media.title.ifBlank { strings.thisSong })
                }
            }
            return
        }
        val account = mainViewModel.accountBinding.value
        if (account == null || !mainViewModel.isAccountCurrent(account)) {
            // The heart is enabled for any provider with account likes, signed in or not; say why
            // the tap did nothing. While the startup account lookup runs, uid is 0 for a moment.
            favoriteNotSignedInMessage(
                accountLoading = mainViewModel.accountLoading.value,
                accountUnreachable = mainViewModel.accountLoadError.value != null,
                provider = providerName(media.id),
                title = media.title.ifBlank { strings.thisSong },
            )?.let { favoriteMessage.value = it }
            return
        }
        val mediaId = media.id
        val songId = neteaseSongId(mediaId)?.takeIf { supports(mediaId, ProviderCapability.LIKE) } ?: return
        if (favoriteUiState.value.let { it.mediaId == mediaId && it.isLiked }) return
        if (favoriteActionJob?.isActive == true) return

        favoriteActionJob = scope.launch {
            val request = NcmAccountRequest(account) {
                player.currentMedia.value?.id == mediaId && mainViewModel.isAccountCurrent(account)
            }
            val liked = withContext(Dispatchers.Default) { repo.like(songId, request) } != null
            val stillCurrent = request.isCurrent()
            if (liked && stillCurrent) {
                favoriteStatusGeneration += 1
                favoriteUiState.value = FavoriteUiState(
                    mediaId = mediaId,
                    isLiked = true,
                )
            } else if (!liked && stillCurrent) {
                favoriteMessage.value = strings.likeFailed(media.title.ifBlank { strings.thisSong })
            }
        }
    }

    fun onPervClick() = player.seekToPrevious()
    fun onPauseClick() = player.togglePlayPause()
    fun onNextClick() = player.seekToNext()
    fun onSeekClick(index: Int) = player.skipToIndex(index)

    /** Queue edits from the queue sheet; positions are in play order, as the sheet shows them. */
    fun removeFromQueue(position: Int) = player.removeFromQueue(position)

    fun moveInQueue(from: Int, to: Int) = player.moveInQueue(from, to)

    fun clearQueue() = player.clearQueue()
    fun onPositionSeekClick(newPosition: Long) = player.seekTo(newPosition)

    /**
     * Re-opens the audio pipeline so a just-changed output device takes effect on the track that
     * is loaded now instead of only on the next one.
     *
     * Seeking to the current position is the players' existing re-open path, so this needs no
     * device-specific hook in [PlatformPlayer]: it reuses the same tested resolve-and-play route.
     */
    fun reopenAudioOutput() {
        if (player.currentMedia.value == null) return
        player.seekTo(player.position.value.coerceAtLeast(0L))
    }

    fun onLyricLineClick(mediaId: String?, newPosition: Long) {
        val currentId = currentMedia.value?.id ?: return
        if (mediaId != null && (mediaId != currentId || mediaId != player.currentMedia.value?.id ||
                mediaId != lyricMediaId.value)
        ) return

        val duration = songLength.value
        val safePosition = if (duration > 0) {
            // 切歌时旧歌的点击可能迟到，超出当前歌曲时长的 seek 直接丢弃。
            if (newPosition > duration + 2_000L) return
            newPosition.coerceIn(0L, duration)
        } else {
            newPosition.coerceAtLeast(0L)
        }
        player.seekTo(safePosition)
    }
    fun onPlaylistClick() = rebuildPlaylistFromTimeline()
    fun onShuffleClick(status: Boolean) = player.setShuffleEnabled(status)

    fun onCleared() {
        commentsFetchJob?.cancel()
        songWikiFetchJob?.cancel()
        favoriteActionJob?.cancel()
        scope.cancel()
        _localArtworkState.value = LocalArtworkResolutionState()
        dynamicCoverUiState.value = DynamicCoverUiState()
    }

    private data class LyricNotificationPayload(
        val index: Int,
        val media: MediaInfo?,
        val currentLyric: String?,
        val nextLyric: String?,
        val isPlaying: Boolean,
        val positionMs: Long,
        val durationMs: Long,
    )

    private data class DynamicCoverRequest(
        val artwork: LocalArtworkResolutionState,
        val uid: Long,
        val enabled: Boolean,
    )
}

internal fun nextLyricPrefetchCandidate(snapshot: PlayerQueueSnapshot): MediaInfo? {
    if (snapshot.currentIndex !in snapshot.items.indices) return null
    val candidate = snapshot.items.getOrNull(snapshot.currentIndex + 1) ?: return null
    return candidate.takeUnless { it.id == snapshot.currentMedia?.id }
}


