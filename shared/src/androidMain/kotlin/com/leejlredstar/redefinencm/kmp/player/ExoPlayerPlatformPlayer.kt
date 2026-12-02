package com.leejlredstar.redefinencm.kmp.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.leejlredstar.redefinencm.kmp.data.Repository
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderRegistry
import com.leejlredstar.redefinencm.kmp.download.LocalMediaAssets
import com.leejlredstar.redefinencm.kmp.transition.TransitionCapability
import com.leejlredstar.redefinencm.kmp.transition.TransitionKind
import com.leejlredstar.redefinencm.kmp.transition.TransitionPlan
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.findDownloadedSongUri
import com.leejlredstar.redefinencm.kmp.util.onlinePlaybackQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Android PlatformPlayer backed by ExoPlayer + Media3.
 *
 * Lifecycle: created as a Koin singleton in [AndroidPlatformModule]; must be constructed on the
 * main thread (ExoPlayer requirement). PlaybackService wraps [sessionPlayer] in a MediaSession
 * for OS media controls and background playback.
 *
 * URL resolution: placeholder URIs (`redefinencm://playbackPlaceHolder?id=xxx`) are intercepted
 * by [RedirectingDataSourceFactory] which calls [Repository.getSongUrl] synchronously (via
 * runBlocking) on ExoPlayer's IO thread at play time. Stream URLs are never persisted.
 *
 * There are two ExoPlayers, and one of them is active: it holds the queue, and every flow and the
 * MediaSession follow it. The other exists for song transitions. It is loaded with the same
 * playlist and play order, starts the next track under the current one, and becomes the active
 * player at the plan's swap point; the old one fades out unheard by anything else and is
 * emptied. Without transitions the second player is never built.
 */
@OptIn(UnstableApi::class)
class ExoPlayerPlatformPlayer(
    context: Context,
    private val repo: Repository,
    private val settings: PlatformSettings,
    private val localMediaAssets: LocalMediaAssets,
    private val providers: MusicProviderRegistry,
) : BasePlatformPlayer(settings.persistedPlayerVolume()) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val primary = buildDeck(ownsAudioFocus = true)
    private var secondary: ExoPlayer? = null

    /** The player that holds the queue. Read by resolvers on ExoPlayer's loading threads. */
    @Volatile private var active: ExoPlayer = primary

    private val _sessionPlayer = MutableStateFlow<Player>(primary)

    /**
     * The player the MediaSession must wrap. It changes when a song transition hands playback to
     * the other player; PlaybackService follows it with `MediaSession.setPlayer`.
     */
    val sessionPlayer: StateFlow<Player> = _sessionPlayer.asStateFlow()

    private var positionJob: Job? = null

    /**
     * Builds one player. Its resolver records a failed track in the provider registry only while
     * this player is the active one: the other player prepares the next track before anyone is
     * listening to it, and that failure is not the "this track cannot play" the screen reports.
     *
     * Only the active player holds audio focus, so a call, another player or a navigation prompt
     * pauses or ducks the music; a second holder would take focus from the first, in this app,
     * mid-blend. Both pause when headphones are unplugged.
     */
    private fun buildDeck(ownsAudioFocus: Boolean): ExoPlayer {
        lateinit var deck: ExoPlayer
        deck = ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    RedirectingDataSourceFactory(DefaultDataSource.Factory(appContext)) {
                        PeriodStreamResolver(
                            providers = providers,
                            currentQuality = { settings.onlinePlaybackQuality() },
                            localAudioUri = { mediaId, id ->
                                findDownloadedSongUri(id)?.also { publishLocalMediaSessionArtwork(mediaId) }
                            },
                            onlineStream = { id, quality ->
                                repo.getSongUrls(listOf(id), quality.name.lowercase())
                                    .firstOrNull { it.id == id }?.toPeriodRemoteStream()
                            },
                            isActive = { deck === active },
                        )
                    },
                ),
            )
            .setAudioAttributes(MusicAudioAttributes, ownsAudioFocus)
            .setHandleAudioBecomingNoisy(true)
            .build()
        // Set before any list, whose length the order must match: an empty list, an empty order.
        deck.setShuffleOrder(CurrentFirstShuffleOrder.startingWith(C.INDEX_UNSET, 0))
        deck.volume = _volume.value
        deck.addListener(DeckListener(deck))
        return deck
    }

    /** Publishes what one player reports, but only while that player is the active one. */
    private inner class DeckListener(private val deck: ExoPlayer) : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            if (deck !== active) return
            _isPlaying.value = playing
            updateStateFromExo()
            if (playing) startPositionSync() else stopPositionSync()
            if (playing && (requests.pending != null || blend != null)) ensureTransitionLoop()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // Another app took audio focus for good, the headphones came out, or the session (the
            // notification, the lock screen, a headset) paused this player directly during a
            // blend: the app pauses, and the blend stops rather than leave its other player
            // sounding.
            if (deck === active && !playWhenReady && pausesWithApp(reason, blendRunning = blend != null)) {
                pause()
                return
            }
            // The outgoing player of a blend reached the end of its track before the plan's end
            // (the container's duration was a little long): the blend is over, and the incoming
            // player takes over before this player's pause could be published as the app's.
            val running = blend ?: return
            if (deck === running.outgoing && !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                if (!running.swapped && running.incoming.currentPosition < running.plan.incomingEntryMs) {
                    abandonTransition() // An early EOF cannot promote the still-muted pre-roll.
                } else {
                    finishBlend(running)
                }
                // pauseAtEndOfMediaItems, not a user pause. If the standby could not take over,
                // let the still-selected outgoing playlist advance normally instead of stalling.
                if (deck === active) deck.play()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (deck !== active) return
            updateStateFromExo()
            val dur = deck.duration
            if (dur != C.TIME_UNSET) _duration.value = dur
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK) return
            if (deck === active) {
                _position.value = newPosition.positionMs.coerceAtLeast(0L)
                markPositionDiscontinuity()
            }
            // MediaSession commands (the notification, the lock screen, a headset) reach the
            // players directly, not through seekTo(); a seek on either player of a blend ends it
            // the same way, and one on the active player ends a tempo ramp.
            val running = blend
            if (running != null && (deck === running.incoming || deck === running.outgoing)) {
                abandonTransition()
            } else if (deck === active && requests.pending != null) {
                abandonTransition()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // A short/bad incoming stream can roll into its following item before the blend
            // ends (even another copy of the same song). It no longer owns this hand-over.
            blend?.let { running ->
                if (deck === running.incoming && deck.occurrenceWindowUid() != running.incomingWindow) {
                    abandonTransition()
                }
            }
            if (deck !== active) return
            // A track change no blend made, from a session command or a track that ended before
            // its plan could start: the plan was for another pair, and a ramp must not carry on.
            revalidateTransition()
            val isNewOccurrence = if (mediaItem != null) {
                val currentWindowUid = deck.occurrenceWindowUid()
                val shouldAdvance = shouldAdvanceMedia3PlaybackOccurrence(
                    reason = reason,
                    currentWindowUid = currentWindowUid,
                    previousWindowUid = lastOccurrenceWindowUid,
                    explicitSelection = explicitSelectionInProgress,
                )
                lastOccurrenceWindowUid = currentWindowUid
                shouldAdvance
            } else {
                lastOccurrenceWindowUid = null
                false
            }
            // 每次切歌都完整重建列表与高亮：随机模式下 ExoPlayer 可能在不触发
            // onTimelineChanged 的情况下重排内部顺序，缓存索引会失效（原版修过的回归 bug）
            rebuildQueue()
            // occurrence 最后发布：观察方收到它时，currentMedia 已属于新播放项。
            if (isNewOccurrence) _playbackOccurrence.advancePlaybackOccurrence()
        }

        override fun onPlayerError(error: PlaybackException) {
            // Before the swap an incoming failure is speculative: keep the outgoing track at
            // full volume with natural advance. A failure of the fading tail *after* the swap
            // must not withdraw the next pair; an active failure remains the user's current error.
            if (blend != null || requests.preparedWindows != null || (deck === active && requests.pending != null)) {
                abandonTransition(dropPlan = deck === active || requests.preparedWindows != null)
            }
            if (deck !== active) return
            // A stream that could not be resolved stops the player idle; the app shows ERROR
            // until play, next, previous or a queue row prepares it again.
            stopPositionSync()
            updateStateFromExo()
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            // A call or a navigation prompt holds focus for a while; the active player waits for
            // it, and the other player of a blend, which has no focus to lose, must not play on.
            if (deck === active && blend != null &&
                playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            ) {
                abandonTransition()
            }
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            if (deck !== active) return
            // 切换随机模式改变播放顺序，必须整体重建列表与高亮
            rebuildQueue()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (deck !== active) return
            rebuildQueue()
        }
    }

    private fun updateStateFromExo() {
        val player = active
        _state.value = when {
            player.isPlaying -> PlayerState.PLAYING
            player.playbackState == Player.STATE_BUFFERING -> PlayerState.BUFFERING
            player.playbackState == Player.STATE_ENDED -> PlayerState.ENDED
            player.playbackState == Player.STATE_READY -> PlayerState.PAUSED
            player.playerError != null -> PlayerState.ERROR
            else -> PlayerState.IDLE
        }
    }

    private fun publishLocalMediaSessionArtwork(mediaId: String) {
        val songId = mediaId.toLongOrNull() ?: return
        scope.launch {
            val localArtworkUri = kotlinx.coroutines.withContext(Dispatchers.Default) {
                runCatching { localMediaAssets.resolveArtworkUri(songId) }.getOrNull()
            }?.takeIf(String::isNotBlank) ?: return@launch
            val player = active
            if (player.currentMediaItem?.mediaId != mediaId) return@launch
            val index = player.currentMediaItemIndex
            if (index == C.INDEX_UNSET) return@launch
            val current = player.getMediaItemAt(index)
            if (current.mediaMetadata.artworkUri?.toString() == localArtworkUri) return@launch
            val metadata = current.mediaMetadata
                .buildUpon()
                .setArtworkUri(Uri.parse(localArtworkUri))
                .build()
            val wasExplicit = explicitSelectionInProgress
            explicitSelectionInProgress = true
            try {
                player.replaceMediaItem(index, current.buildUpon().setMediaMetadata(metadata).build())
                lastOccurrenceWindowUid = player.occurrenceWindowUid()
            } finally {
                explicitSelectionInProgress = wasExplicit
            }
        }
    }

    /** 播放顺序 → ExoPlayer 窗口索引的映射，与 _queue/_currentIndex 同源重建。 */
    private var playOrderWindowIndices: List<Int> = emptyList()
    private var lastOccurrenceWindowUid: Any? = null
    private var explicitSelectionInProgress = false

    private fun ExoPlayer.occurrenceWindowUid(index: Int = currentMediaItemIndex): Any? {
        val timeline = currentTimeline
        return if (index in 0 until timeline.windowCount) timeline.getWindow(index, Timeline.Window()).uid else null
    }

    /**
     * 依据当前 timeline（按播放顺序，含随机模式）重建可见队列、窗口顺序索引与当前高亮。
     * 三者必须来自同一次重建（从原版继承的随机模式不变量），不要拆开更新。
     */
    private fun rebuildQueue() {
        val player = active
        val timeline = player.currentTimeline
        if (timeline.isEmpty) {
            playOrderWindowIndices = emptyList()
            publishQueueSnapshot(PlayerQueueSnapshot())
            _position.value = 0L
            _duration.value = -1L
            return
        }

        val shuffle = player.shuffleModeEnabled
        val items = mutableListOf<MediaInfo>()
        val indices = mutableListOf<Int>()
        var idx = timeline.getFirstWindowIndex(shuffle)
        while (idx != C.INDEX_UNSET) {
            items += player.getMediaItemAt(idx).info()
            indices += idx
            idx = timeline.getNextWindowIndex(idx, Player.REPEAT_MODE_OFF, shuffle)
        }

        playOrderWindowIndices = indices
        // 高亮位置直接由本次重建出的 indices 计算，绝不读取旧缓存
        val currentIndex = indices.indexOf(player.currentMediaItemIndex)
        publishQueueSnapshot(
            PlayerQueueSnapshot(
                items = items,
                currentIndex = currentIndex,
                currentMedia = items.getOrNull(currentIndex),
                shuffleEnabled = shuffle,
                originalItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).info() },
                playOrder = indices,
            ),
        )
        publishCurrentPositionAndDuration()
    }

    private fun publishCurrentPositionAndDuration() {
        val player = active
        _position.value = player.currentPosition.coerceAtLeast(0L)
        val duration = player.duration
        _duration.value = when {
            duration != C.TIME_UNSET -> duration
            else -> _queue.value.getOrNull(_currentIndex.value)?.duration?.takeIf { it > 0 } ?: -1L
        }
    }

    private fun startPositionSync() {
        positionJob?.cancel()
        positionJob = scope.launch {
            while (true) {
                _position.value = active.currentPosition
                delay(100)
            }
        }
    }

    private fun stopPositionSync() {
        positionJob?.cancel()
        positionJob = null
    }

    // ── PlatformPlayer controls ──

    override fun play() {
        val player = active
        if (player.playbackState == Player.STATE_ENDED && player.currentMediaItem != null) {
            lastOccurrenceWindowUid = player.occurrenceWindowUid()
            player.seekToDefaultPosition()
            _position.value = 0L
            _playbackOccurrence.advancePlaybackOccurrence()
        }
        // As the session's play button does: a player an error stopped is loaded again.
        player.prepareIfIdle()
        player.play()
    }

    override fun pause() {
        abandonTransition()
        active.pause()
    }

    override fun togglePlayPause() = if (active.isPlaying) pause() else play()

    override fun seekTo(positionMs: Long) {
        abandonTransition()
        active.seekTo(positionMs)
    }

    override fun seekToPrevious() {
        abandonTransition(dropPlan = true)
        active.seekToPreviousMediaItem()
        active.prepareIfIdle()
    }

    override fun seekToNext() {
        abandonTransition(dropPlan = true)
        active.seekToNextMediaItem()
        active.prepareIfIdle()
    }

    override fun skipToIndex(index: Int) {
        abandonTransition(dropPlan = true)
        // index 是播放顺序位置，需映射回 ExoPlayer 窗口索引（随机模式下二者不同）
        val windowIndex = playOrderWindowIndices.getOrNull(index) ?: index
        active.seekToDefaultPosition(windowIndex)
        active.prepareIfIdle()
    }

    override fun removeFromQueue(position: Int) {
        // Same mapping as skipToIndex. The timeline callback then rebuilds the visible queue,
        // the window map and the highlight together; nothing is patched here by hand.
        val windowIndex = playOrderWindowIndices.getOrNull(position) ?: return
        if (windowIndex == active.currentMediaItemIndex) {
            abandonTransition(dropPlan = true)
            active.removeMediaItem(windowIndex)
            return
        }
        active.removeMediaItem(windowIndex)
        mirrorToIncoming { it.removeMediaItem(windowIndex) }
        revalidateTransition()
    }

    override fun moveInQueue(from: Int, to: Int) {
        // PlayQueue's rule: no reordering under shuffle, where a window move would not change
        // the order anything plays in.
        if (active.shuffleModeEnabled) return
        val fromWindow = playOrderWindowIndices.getOrNull(from) ?: return
        val toWindow = playOrderWindowIndices.getOrNull(to) ?: return
        active.moveMediaItem(fromWindow, toWindow)
        mirrorToIncoming { it.moveMediaItem(fromWindow, toWindow) }
        revalidateTransition()
    }

    override fun setShuffleEnabled(enabled: Boolean) {
        // The two players would each draw their own random order; the plan is made again for
        // whatever comes next under the new order.
        abandonTransition(dropPlan = true)
        val player = active
        if (enabled && !player.shuffleModeEnabled) {
            // The song playing stays where it is and the rest are shuffled after it, as PlayQueue
            // does; Media3 keeps whatever order the list was given.
            player.setShuffleOrder(
                CurrentFirstShuffleOrder.startingWith(player.currentMediaItemIndex, player.mediaItemCount),
            )
        }
        player.shuffleModeEnabled = enabled
    }

    override fun setVolume(volume: Float) {
        applyVolume(volume, settings) { safeVolume ->
            // During a blend the transition loop scales both players by this on its next step.
            if (blend == null) active.volume = safeVolume
        }
    }

    override fun setQueue(items: List<MediaInfo>, startIndex: Int) {
        abandonTransition(dropPlan = true)
        if (items.isEmpty()) {
            clearQueue()
            return
        }
        val player = active
        val safeIndex = startIndex.coerceIn(0, items.lastIndex)
        publishImmediateQueue(items, safeIndex, 0L)
        explicitSelectionInProgress = true
        try {
            player.setMediaItems(items.map { it.toExoMediaItem() }, safeIndex, 0L)
            lastOccurrenceWindowUid = player.occurrenceWindowUid()
            rebuildQueue()
        } finally {
            explicitSelectionInProgress = false
        }
        _playbackOccurrence.advancePlaybackOccurrence()
        player.prepare()
        player.play()
    }

    override fun restoreQueue(items: List<MediaInfo>, startIndex: Int, positionMs: Long, shuffle: Boolean, playOrder: List<Int>?) {
        abandonTransition(dropPlan = true)
        if (items.isEmpty()) {
            clearQueue()
            setShuffleEnabled(shuffle)
            return
        }
        val player = active
        val safeIndex = startIndex.coerceIn(0, items.lastIndex)
        val safePosition = positionMs.coerceAtLeast(0L)
        val restored = PlayQueue.restore(items, safeIndex, shuffle, playOrder)
        player.playWhenReady = false
        stopPositionSync()
        _isPlaying.value = false
        _state.value = PlayerState.PAUSED
        publishImmediateQueue(items, safeIndex, safePosition)
        explicitSelectionInProgress = true
        try {
            player.setMediaItems(items.map { it.toExoMediaItem() }, safeIndex, safePosition)
            player.setShuffleOrder(CurrentFirstShuffleOrder.of(restored.playOrder))
            player.shuffleModeEnabled = shuffle
            lastOccurrenceWindowUid = player.occurrenceWindowUid()
            rebuildQueue()
        } finally {
            explicitSelectionInProgress = false
        }
        _playbackOccurrence.advancePlaybackOccurrence()
        player.prepare() // 只装载不播放（原版恢复时注释掉了 play()）
    }

    private fun publishImmediateQueue(items: List<MediaInfo>, startIndex: Int, positionMs: Long) {
        val safeIndex = if (items.isEmpty()) -1 else startIndex.coerceIn(0, items.lastIndex)
        playOrderWindowIndices = items.indices.toList()
        publishQueueSnapshot(
            PlayerQueueSnapshot(
                items = items,
                currentIndex = safeIndex,
                currentMedia = items.getOrNull(safeIndex),
                shuffleEnabled = _shuffleEnabled.value,
            ),
        )
        _position.value = positionMs.coerceAtLeast(0L)
        _duration.value = items.getOrNull(safeIndex)?.duration?.takeIf { it > 0 } ?: -1L
    }

    override fun addToQueue(item: MediaInfo) {
        val mediaItem = item.toExoMediaItem()
        active.addMediaItem(mediaItem)
        mirrorToIncoming { it.addMediaItem(mediaItem) }
        _queue.value = _queue.value + item
        revalidateTransition()
    }

    override fun clearQueue() {
        abandonTransition(dropPlan = true)
        stopPositionSync()
        active.clearMediaItems()
        playOrderWindowIndices = emptyList()
        lastOccurrenceWindowUid = null
        publishQueueSnapshot(PlayerQueueSnapshot(shuffleEnabled = active.shuffleModeEnabled))
        _position.value = 0L
        _duration.value = -1L
        _isPlaying.value = false
        _state.value = PlayerState.IDLE
    }

    override fun release() {
        scope.cancel()
        primary.release()
        secondary?.release()
    }

    // ── Song transitions ──

    override val transitionCapability: TransitionCapability = TransitionCapability.TEMPO_MATCHED

    private val requests = Media3TransitionRequests()
    private var blend: AndroidBlend? = null
    private var transitionJob: Job? = null

    /**
     * A blend under way. [incoming] plays its track from the beginning, silent until the plan's
     * entry, and was started early enough to reach the entry when [outgoing] reaches the plan's
     * start: a seek into an MP3 lands up to a frame away from the entry analysis found, which is
     * heard as a flam, while a player that plays from the start agrees with the analysis.
     */
    private class AndroidBlend(
        val plan: TransitionPlan,
        val windows: Media3TransitionWindows,
        val incomingWindow: Any,
        val incoming: ExoPlayer,
        val outgoing: ExoPlayer,
        val incomingInfo: MediaInfo?,
        val outgoingInfo: MediaInfo?,
    ) {
        var swapped = false
        var lastRateChangeAt = 0L
        var outgoingRate = 1f
    }

    override fun armTransition(plan: TransitionPlan) {
        val player = active
        val windows = player.transitionWindows(plan) ?: return
        val candidate = Media3TransitionRequest(windows, plan)
        if (!requests.offer(candidate, player.currentPosition, beforeSwap = blend?.swapped == false)) return
        // Analysis can revise entry, tempo and gains, but the standby always prepares at zero.
        if (!requests.hasPreparedTrack) discardPrepared()
        ensureTransitionLoop()
    }

    override fun disarmTransition() {
        requests.clear()
        discardPrepared()
        if (blend == null) setSpeed(active, 1f)
    }

    private fun ensureTransitionLoop() {
        if (transitionJob?.isActive == true) return
        transitionJob = scope.launch {
            while (isActive && transitionLoopShouldRun(requests.pending != null, blend != null, active.isPlaying)) {
                // The timeout is only an alarm. Pause, seek, rebuffer, queue edits and a busy
                // main looper can all invalidate the old clock reading while this suspends.
                delay(tickTransition())
            }
        }
    }

    private fun nextWindowIndex(player: ExoPlayer): Int {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return C.INDEX_UNSET
        return timeline.getNextWindowIndex(
            player.currentMediaItemIndex,
            Player.REPEAT_MODE_OFF,
            player.shuffleModeEnabled,
        )
    }

    private fun ExoPlayer.transitionWindows(plan: TransitionPlan): Media3TransitionWindows? {
        val next = nextWindowIndex(this)
        if (currentMediaItem?.mediaId != plan.outgoingMediaId || next == C.INDEX_UNSET ||
            getMediaItemAt(next).mediaId != plan.incomingMediaId
        ) return null
        return Media3TransitionWindows(occurrenceWindowUid() ?: return null, occurrenceWindowUid(next) ?: return null)
    }

    private fun tickTransition(): Long {
        blend?.let { running ->
            tickBlend(running)
            return TRANSITION_TICK_MS
        }
        val request = requests.pending ?: return TRANSITION_TICK_MS
        val player = active
        val plan = request.plan
        val position = player.currentPosition
        val untilStart = plan.wallMsUntilPreroll(position)
        val other = inactiveDeck()?.takeIf { requests.hasPreparedTrack }
        val incomingReady = other != null && other.playbackState == Player.STATE_READY && other.playerError == null
        when (plan.startDecision(untilStart, player.isPlaying, incomingReady)) {
            Media3BlendStart.EXPIRED -> disarmTransition()
            Media3BlendStart.START -> {
                if (other != null && player.transitionWindows(plan) == request.windows &&
                    other.currentMediaItemIndex == nextWindowIndex(player) &&
                    other.currentMediaItem?.mediaId == plan.incomingMediaId
                ) {
                    startBlend(request, other)
                } else {
                    disarmTransition()
                }
            }
            Media3BlendStart.WAIT -> if (player.isPlaying) {
                if (other == null && untilStart <= PREPARE_LEAD_MS) {
                    if (player.transitionWindows(plan) != request.windows) disarmTransition() else prepareIncoming(request)
                    // Constructing a deck and copying its playlist can cross the deadline too.
                    return 1L
                }
                setSpeed(player, if (plan.changesTempo) quantizeRate(plan.outgoingRateAt(position)) else 1f)
                if (untilStart > 0.0 && untilStart < TRANSITION_TICK_MS) return ceil(untilStart).toLong()
            }
        }
        return TRANSITION_TICK_MS
    }

    /** Loads the other player with the same playlist and play order, at the next track's start. */
    private fun prepareIncoming(request: Media3TransitionRequest) {
        discardPrepared()
        val player = active
        val next = nextWindowIndex(player)
        val other = if (player === primary) {
            secondary ?: buildDeck(ownsAudioFocus = false).also { secondary = it }
        } else {
            primary
        }
        val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        other.volume = 0f
        other.playWhenReady = false
        setSpeed(other, 1f)
        other.setMediaItems(items, next, 0L)
        other.shuffleModeEnabled = player.shuffleModeEnabled
        if (player.shuffleModeEnabled && playOrderWindowIndices.size == items.size) {
            other.setShuffleOrder(CurrentFirstShuffleOrder.of(playOrderWindowIndices))
        }
        requests.preparedWindows = request.windows
        other.prepare()
    }

    private fun inactiveDeck(): ExoPlayer? = if (active === primary) secondary else primary

    private fun startBlend(request: Media3TransitionRequest, other: ExoPlayer) {
        val incomingWindow = other.occurrenceWindowUid() ?: return disarmTransition()
        val outgoing = active
        requests.clear()
        requests.preparedWindows = null // The running blend, not the next request, now owns this deck.
        // Install ownership before play(): any synchronous Media3 callback must see the blend.
        blend = AndroidBlend(
            plan = request.plan,
            windows = request.windows,
            incomingWindow = incomingWindow,
            incoming = other,
            outgoing = outgoing,
            incomingInfo = other.currentMediaItem?.info(),
            outgoingInfo = outgoing.currentMediaItem?.info(),
        ).also { it.outgoingRate = outgoing.playbackParameters.speed }
        outgoing.pauseAtEndOfMediaItems = true
        other.volume = 0f
        other.play()
    }

    private fun tickBlend(blend: AndroidBlend) {
        val plan = blend.plan
        val incomingPosition = blend.incoming.currentPosition
        // The incoming player's own clock drives the blend: it reaches the entry after its silent
        // pre-roll, and before that nothing of it sounds.
        val beforeEntry = incomingPosition < plan.incomingEntryMs
        val elapsedMs = (incomingPosition - plan.incomingEntryMs).coerceAtLeast(0L)
        val step = plan.blendStep(
            elapsedMs, blend.swapped,
            incomingPlaying = blend.incoming.isPlaying && blend.incoming.playerError == null,
            outgoingPlaying = blend.outgoing.isPlaying,
            outgoingEnded = blend.outgoing.playbackState == Player.STATE_ENDED,
            beforeEntry = beforeEntry,
        )
        if (step == Media3BlendStep.KEEP_CURRENT) {
            abandonTransition()
            return
        }
        if (step == Media3BlendStep.FINISH) {
            finishBlend(blend)
            return
        }
        val gains = plan.gainsAt(elapsedMs)
        val userVolume = _volume.value
        blend.outgoing.volume = userVolume * gains.outgoing
        blend.incoming.volume = if (beforeEntry) 0f else userVolume * gains.incoming
        val outgoingInfo = blend.outgoingInfo
        val incomingInfo = blend.incomingInfo
        _transitionBlend.value = if (beforeEntry || outgoingInfo == null || incomingInfo == null) {
            null
        } else {
            TransitionBlend(outgoingInfo, incomingInfo, plan, elapsedMs.coerceAtMost(plan.overlapMs))
        }
        if (beforeEntry) {
            // A long entry can start the pre-roll before the outgoing tempo ramp; keep ramping.
            val position = blend.outgoing.currentPosition
            if (plan.changesTempo && position >= plan.rampStartMs) {
                blend.outgoingRate = quantizeRate(plan.outgoingRateAt(position))
                setSpeed(blend.outgoing, blend.outgoingRate)
            }
        } else if (plan.kind == TransitionKind.BEAT_MATCHED) {
            keepBeatsTogether(blend, elapsedMs)
        }
        if (step == Media3BlendStep.SWAP) swapToIncoming(blend)
    }

    /**
     * Keeps the outgoing beat on the incoming one. Both players report positions that account for
     * their output latency, so their difference is the phase error; the outgoing player's speed is
     * nudged by up to 4 %, at most every 250 ms, because each change restarts ExoPlayer's
     * time-stretcher, and the outgoing track is the one fading away.
     */
    private fun keepBeatsTogether(blend: AndroidBlend, elapsedMs: Long) {
        val plan = blend.plan
        val now = SystemClock.elapsedRealtime()
        if (now - blend.lastRateChangeAt < RATE_CHANGE_INTERVAL_MS) return
        val expected = plan.startMs + elapsedMs * plan.outgoingRate
        val errorMs = (blend.outgoing.currentPosition - expected) / plan.outgoingRate
        val target = if (abs(errorMs) < PHASE_DEADBAND_MS) {
            plan.outgoingRate
        } else {
            plan.outgoingRate * (1.0 - (errorMs / 1_000.0).coerceIn(-MAX_NUDGE, MAX_NUDGE))
        }
        val quantized = quantizeRate(target)
        if (quantized != blend.outgoingRate) {
            blend.outgoingRate = quantized
            blend.lastRateChangeAt = now
            setSpeed(blend.outgoing, quantized)
        }
    }

    /** The incoming player becomes the active one, and everything that follows the queue with it. */
    private fun swapToIncoming(blend: AndroidBlend) {
        val incoming = blend.incoming
        if (!incoming.isPlaying || incoming.playerError != null ||
            incoming.occurrenceWindowUid() != blend.incomingWindow || blend.outgoing.transitionWindows(blend.plan) != blend.windows
        ) {
            abandonTransition()
            return
        }
        blend.swapped = true
        // Focus moves with the queue. The fading player gives it up first: asked the other way
        // round, the system would take it from the fading player, which would stop mid-fade.
        blend.outgoing.setAudioAttributes(MusicAudioAttributes, false)
        incoming.setAudioAttributes(MusicAudioAttributes, true)
        active = incoming
        lastOccurrenceWindowUid = incoming.occurrenceWindowUid()
        rebuildQueue()
        _isPlaying.value = incoming.isPlaying
        updateStateFromExo()
        incoming.duration.takeIf { it != C.TIME_UNSET }?.let { _duration.value = it }
        if (incoming.isPlaying) startPositionSync() else stopPositionSync()
        _sessionPlayer.value = incoming
        publishLocalMediaSessionArtwork(blend.plan.incomingMediaId)
        // Last, so observers reading currentMedia on this change already see the new track.
        _playbackOccurrence.advancePlaybackOccurrence()
    }

    private fun finishBlend(blend: AndroidBlend) {
        if (!blend.swapped) swapToIncoming(blend)
        if (this.blend !== blend) return
        this.blend = null
        _transitionBlend.value = null
        emptyDeck(blend.outgoing)
        active.volume = _volume.value
        setSpeed(active, 1f)
    }

    /**
     * Ends a blend or a ramp under way, keeping the track the queue calls current at its own tempo
     * and volume. [dropPlan] also forgets a plan that has not started, for actions that replace the
     * current track.
     */
    private fun abandonTransition(dropPlan: Boolean = false) {
        val running = blend
        if (running != null) {
            blend = null
            _transitionBlend.value = null
            if (running.swapped) emptyDeck(running.outgoing) else emptyDeck(running.incoming)
            active.volume = _volume.value
        }
        active.pauseAtEndOfMediaItems = false
        setSpeed(active, 1f)
        if (dropPlan) disarmTransition()
    }

    /** After a queue change: compare actual occurrences (including adjacent equal media IDs). */
    private fun revalidateTransition() {
        val running = blend
        if (running != null && !running.swapped && active.transitionWindows(running.plan) != running.windows) {
            abandonTransition()
        }
        val request = requests.pending ?: return
        if (active.transitionWindows(request.plan) != request.windows) disarmTransition()
    }

    /** Applies a queue edit to the other player too while it holds a copy of the playlist. */
    private fun mirrorToIncoming(edit: (ExoPlayer) -> Unit) {
        val running = blend
        val other = when {
            running != null -> running.incoming.takeIf { !running.swapped }
            requests.preparedWindows != null -> inactiveDeck()
            else -> null
        } ?: return
        if (other.mediaItemCount > 0) edit(other)
    }

    private fun discardPrepared() {
        if (requests.preparedWindows == null) return
        requests.preparedWindows = null
        inactiveDeck()?.let(::emptyDeck)
    }

    private fun emptyDeck(deck: ExoPlayer) {
        if (deck === active) return
        deck.pauseAtEndOfMediaItems = false
        deck.pause()
        deck.stop()
        deck.clearMediaItems()
        deck.volume = _volume.value
        setSpeed(deck, 1f)
    }

    private fun setSpeed(player: ExoPlayer, speed: Float) {
        if (player.playbackParameters.speed != speed) player.setPlaybackSpeed(speed)
    }

    /** Rates change in steps of 0.25 %: finer steps are inaudible and each one restarts Sonic. */
    private fun quantizeRate(rate: Double): Float = ((rate * 400.0).roundToInt() / 400.0).toFloat()

    private fun MediaInfo.toExoMediaItem(): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setUri(Uri.parse(placeholderUri))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                .setAlbumTitle(albumTitle)
                .setArtworkUri(artworkUri.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) })
                .build()
        )
        .setTag(this)
        .build()

    private fun MediaItem.info(): MediaInfo = (localConfiguration?.tag as? MediaInfo) ?: toMediaInfo()

    private fun MediaItem.toMediaInfo(): MediaInfo {
        val meta = mediaMetadata
        return MediaInfo(
            id = mediaId,
            title = meta.title?.toString() ?: "",
            artist = meta.artist?.toString() ?: "",
            albumTitle = meta.albumTitle?.toString() ?: "",
            artworkUri = meta.artworkUri?.toString() ?: "",
            placeholderUri = localConfiguration?.uri?.toString() ?: "",
        )
    }

    private companion object {
        const val TRANSITION_TICK_MS = 20L
        const val RATE_CHANGE_INTERVAL_MS = 250L
        const val PHASE_DEADBAND_MS = 8.0
        const val MAX_NUDGE = 0.04

        /** How long before a blend its incoming track is loaded: a CDN round trip plus buffering. */
        const val PREPARE_LEAD_MS = 12_000L
    }
}

private val MusicAudioAttributes: AudioAttributes = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA)
    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
    .build()

/**
 * Whether the transition loop keeps ticking, 50 times a second on the main thread. A blend runs to
 * its end whatever the play state, so a pause that reached only one player cannot freeze both
 * mid-fade. A plan that has not started waits for playback instead: a paused or restored queue
 * kept the main thread waking for nothing, and playing starts the loop again.
 */
internal fun transitionLoopShouldRun(hasPlan: Boolean, blending: Boolean, playing: Boolean): Boolean =
    blending || (hasPlan && playing)

/**
 * Whether the active player stopped in a way the whole app must follow: focus lost for good, the
 * audio route gone, or a pause that reached the player without going through the app while a
 * blend has a second player sounding. The app's own pause ends the blend before it pauses.
 */
internal fun pausesWithApp(reason: Int, blendRunning: Boolean): Boolean = when (reason) {
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> true
    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> blendRunning
    else -> false
}

/**
 * The idle branch of Media3's play-button handling. A track whose stream could not be resolved
 * leaves the player idle with an error, and only prepare() loads anything again.
 */
internal fun needsPrepareBeforePlay(playbackState: Int, mediaItemCount: Int): Boolean =
    playbackState == Player.STATE_IDLE && mediaItemCount > 0

private fun Player.prepareIfIdle() {
    if (needsPrepareBeforePlay(playbackState, mediaItemCount)) prepare()
}

/**
 * Indexes change after removals and moves, but Media3 window identities stay with their items.
 * A removal selecting the successor counts even at the same index; moving or appending without
 * changing the selected item does not. Explicit queue replacement is counted by its caller.
 */
internal fun shouldAdvanceMedia3PlaybackOccurrence(
    reason: Int,
    currentWindowUid: Any?,
    previousWindowUid: Any?,
    explicitSelection: Boolean = false,
): Boolean = if (explicitSelection || currentWindowUid == null) false else when (reason) {
    Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
    Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> true
    else -> currentWindowUid != previousWindowUid
}
