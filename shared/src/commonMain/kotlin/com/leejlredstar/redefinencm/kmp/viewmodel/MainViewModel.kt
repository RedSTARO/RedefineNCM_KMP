package com.leejlredstar.redefinencm.kmp.viewmodel

import com.leejlredstar.redefinencm.kmp.i18n.UiText
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.i18n.uiText
import com.leejlredstar.redefinencm.kmp.util.getStringAsync
import com.leejlredstar.redefinencm.kmp.util.getBooleanAsync
import com.leejlredstar.redefinencm.kmp.data.PlayerStatus
import com.leejlredstar.redefinencm.kmp.data.toPlayerStatus
import com.leejlredstar.redefinencm.kmp.data.Repository
import com.leejlredstar.redefinencm.kmp.data.CacheThenNetworkData
import com.leejlredstar.redefinencm.kmp.data.NcmAccountBinding
import com.leejlredstar.redefinencm.kmp.data.NcmAccountRequest
import com.leejlredstar.redefinencm.kmp.data.ncmCredentialKey
import com.leejlredstar.redefinencm.kmp.data.auth.NeteaseCredentialSlot
import com.leejlredstar.redefinencm.kmp.data.auth.QQCredentialSlot
import com.leejlredstar.redefinencm.kmp.data.api.HttpClientFactory
import com.leejlredstar.redefinencm.kmp.data.api.dto.*
import com.leejlredstar.redefinencm.kmp.data.provider.LibraryAggregationMode
import com.leejlredstar.redefinencm.kmp.data.provider.MergedSearchEntry
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProvider
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderId
import com.leejlredstar.redefinencm.kmp.data.provider.mergeSameSongs
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderRegistry
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderSearchResults
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderTrack
import com.leejlredstar.redefinencm.kmp.data.provider.interleaved
import com.leejlredstar.redefinencm.kmp.download.SongDownloadManager
import com.leejlredstar.redefinencm.kmp.player.PlaybackAccountVerificationEvent
import com.leejlredstar.redefinencm.kmp.player.PlaybackReportingCoordinator
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.PlayerStatusRestorer
import com.leejlredstar.redefinencm.kmp.player.PlayerStatusRestoreState
import com.leejlredstar.redefinencm.kmp.player.playbackCredentialKey
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import com.leejlredstar.redefinencm.kmp.util.currentReleaseVersion
import com.leejlredstar.redefinencm.kmp.util.fetchLatestReleaseTag
import com.leejlredstar.redefinencm.kmp.util.isNewerReleaseVersion
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun isCachedAccountIdentityValid(cookie: String, uid: Long, credentialKey: String): Boolean =
    uid > 0 && credentialKey.isNotEmpty() && credentialKey == ncmCredentialKey(cookie)

/** What asking the service "who is signed in" came back with. */
internal sealed interface AccountLookup {
    data class SignedIn(val uid: Long) : AccountLookup

    /** No credential is stored: nobody is signed in. */
    data object SignedOut : AccountLookup

    /** A credential is stored and the service answered that it belongs to nobody any more. */
    data object Expired : AccountLookup

    /** A credential is stored and the service could not be asked. */
    data object Unreachable : AccountLookup
}

/**
 * [response] is null when the request failed. An answer with no account, or the service's "needs
 * sign-in" code, means the credential is not accepted any more; any other code is the service
 * failing or refusing the request itself, which says nothing about the account. Before these were
 * told apart one failed request showed a signed-in user the sign-in prompt, with nothing to retry.
 */
internal fun classifyAccountLookup(cookie: String, response: UserAccount?): AccountLookup {
    val uid = response?.takeIf { it.code == ACCOUNT_LOOKUP_OK }?.account?.id ?: 0L
    return when {
        cookie.isBlank() -> AccountLookup.SignedOut
        uid > 0L -> AccountLookup.SignedIn(uid)
        uid < 0L -> AccountLookup.Unreachable
        response == null -> AccountLookup.Unreachable
        response.code == ACCOUNT_LOOKUP_OK || response.code == ACCOUNT_LOOKUP_NEEDS_SIGN_IN -> AccountLookup.Expired
        else -> AccountLookup.Unreachable
    }
}

/**
 * Whether the answer about a UID stored at sign-in ends that session. Only the service saying the
 * credential belongs to nobody does: offline, or with the service failing, the stored account
 * stays usable.
 */
internal fun endsStoredSession(lookup: AccountLookup): Boolean = lookup == AccountLookup.Expired

private const val ACCOUNT_LOOKUP_OK = 200

/** NeteaseCloudMusicApi's answer for a request that needs an account it was not given. */
private const val ACCOUNT_LOOKUP_NEEDS_SIGN_IN = 301

/** The account service did not answer; the account pages offer to ask again. */
internal class AccountLookupUnreachableException : IllegalStateException()

internal fun shouldApplyPlaybackVerification(
    currentUid: Long,
    currentCredentialKey: Long?,
    lastAppliedGeneration: Long?,
    event: PlaybackAccountVerificationEvent,
): Boolean = currentUid == event.uid &&
    currentCredentialKey == event.credentialKey &&
    (lastAppliedGeneration ?: Long.MIN_VALUE) < event.reportingGeneration

/**
 * Where one provider's search results continue.
 *
 * Each provider pages on its own. One that failed is asked for the page it missed, since
 * skipping it would lose its first results for good, and one that has run out is not asked
 * again.
 */
internal data class SearchSuggestions(val query: String, val items: List<String>)

internal data class SearchCursor(
    val nextOffset: Int,
    val exhausted: Boolean,
    val failed: Boolean,
) {
    val hasMore: Boolean get() = !exhausted

    companion object {
        fun after(requestedOffset: Int, results: ProviderSearchResults): SearchCursor =
            if (results.failed) {
                SearchCursor(nextOffset = requestedOffset, exhausted = false, failed = true)
            } else {
                SearchCursor(
                    nextOffset = results.nextOffset ?: requestedOffset,
                    exhausted = results.nextOffset == null || results.nextOffset <= requestedOffset,
                    failed = false,
                )
            }
    }
}

/**
 * Ported from the original Android MainViewModel.
 * KMP-compatible: uses PlatformPlayer instead of MediaController,
 * PlatformSettings instead of DataStoreManager, kotlinx.serialization instead of Gson.
 */
class MainViewModel(
    private val repo: Repository,
    private val settings: PlatformSettings,
    private val player: PlatformPlayer,
    private val downloadManager: SongDownloadManager,
    private val playbackReportingCoordinator: PlaybackReportingCoordinator,
    private val playerStatusRestorer: PlayerStatusRestorer,
    private val providers: MusicProviderRegistry,
    private val credentialSlot: NeteaseCredentialSlot,
    private val qqCredentialSlot: QQCredentialSlot,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val accountCredentialKey = MutableStateFlow<Long?>(null)
    private val lastAppliedPlaybackVerification = mutableMapOf<Long, Long>()
    private var lastSavedPlayerStatus: PlayerStatus? = null
    private val playerStatusSaveMutex = Mutex()
    val playerStatusSaveError = MutableStateFlow<UiText?>(null)
    val playerStatusLoadError = MutableStateFlow<UiText?>(null)
    val playerStatusRestoreState: StateFlow<PlayerStatusRestoreState> = playerStatusRestorer.state

    // ── User ──
    private val _uid = MutableStateFlow(0L)
    val uid: StateFlow<Long> = _uid.asStateFlow()
    private val _accountBinding = MutableStateFlow<NcmAccountBinding?>(null)
    internal val accountBinding = _accountBinding.asStateFlow()

    internal fun isAccountCurrent(binding: NcmAccountBinding): Boolean =
        _accountBinding.value === binding && credentialSlot.isSnapshotCurrent(binding.cookie, binding.credentialVersion)

    val userDetail = MutableStateFlow<UserDetail?>(null)
    val userLevel = MutableStateFlow<UserLevelResponse?>(null)
    val userPlaylists = MutableStateFlow<List<UserPlaylistEach>>(emptyList())
    val userPlaylistsLoaded = MutableStateFlow(false)
    val accountLoading = MutableStateFlow(false)
    val accountLoadError = MutableStateFlow<UiText?>(null)
    /** A credential is stored but the service no longer accepts it: the prompt says sign in again. */
    val sessionExpired = MutableStateFlow(false)
    val userDetailLoadError = MutableStateFlow<UiText?>(null)
    val userLevelLoadError = MutableStateFlow<UiText?>(null)
    val userPlaylistsLoadError = MutableStateFlow<UiText?>(null)
    val userDetailFromCache = MutableStateFlow(false)
    val userLevelFromCache = MutableStateFlow(false)
    val userPlaylistsFromCache = MutableStateFlow(false)
    private val accountGeneration = MutableStateFlow(0L)
    private var accountJob: Job? = null
    private var startupVipGrowthClaimAttempted = false
    private var startupVipGrowthClaimJob: Job? = null

    // ── Intelligence playback ──
    val intelligenceLoadingPlaylistId = MutableStateFlow<Long?>(null)
    val intelligenceError = MutableStateFlow<UiText?>(null)
    private val intelligenceGeneration = MutableStateFlow(0L)
    private var intelligenceJob: Job? = null

    // ── Playlist ──
    val playlistDetail = MutableStateFlow<PlaylistDetail?>(null)
    val playlistSongs = MutableStateFlow<PlaylistTrackAll?>(null)
    val playlistLoading = MutableStateFlow(false)
    val playlistLoadError = MutableStateFlow<UiText?>(null)
    val playlistDetailLoadError = MutableStateFlow<UiText?>(null)
    val playlistDetailFromCache = MutableStateFlow(false)
    val playlistSongsFromCache = MutableStateFlow(false)
    private val playlistGeneration = MutableStateFlow(0L)
    private val activePlaylistId = MutableStateFlow<Long?>(null)
    private var playlistJob: Job? = null

    // ── Recommend ──
    val recommendResource = MutableStateFlow<RecommendResource?>(null)
    val recommendSongs = MutableStateFlow<RecommendSongs?>(null)
    val recommendResourceLoadError = MutableStateFlow<UiText?>(null)
    val recommendSongsLoadError = MutableStateFlow<UiText?>(null)
    val recommendResourceFromCache = MutableStateFlow(false)
    val recommendSongsFromCache = MutableStateFlow(false)

    // ── Search ──
    /** Every provider's hits, grouped, for the per-provider view. */
    val searchGroups = MutableStateFlow<List<ProviderSearchResults>>(emptyList())
    /** The same hits interleaved, for the merged view. */
    val searchResults = MutableStateFlow<List<ProviderTrack>>(emptyList())
    val searchAggregationMode = MutableStateFlow(LibraryAggregationMode.Default)
    /** Whether the merged view folds the same song from several providers into one row. */
    val searchMergeSameSongs = MutableStateFlow(SettingKeys.MERGE_SAME_SONGS_DEFAULT)
    /** The merged view's rows: [searchResults], with the same song folded when that is on. */
    val searchEntries: StateFlow<List<MergedSearchEntry>>
    /** Providers whose last page failed; the page offers to ask them again. */
    val searchFailedProviders = MutableStateFlow<List<MusicProviderId>>(emptyList())
    internal val searchSuggestions = MutableStateFlow<SearchSuggestions?>(null)
    private var suggestionQuery: String? = null
    private var searchGeneration = 0L
    /** Whether a provider may have results after the pages shown. */
    val searchHasMore = MutableStateFlow(false)
    val searchLoadingMore = MutableStateFlow(false)
    val searchMoreError = MutableStateFlow<UiText?>(null)
    val searchHistory = MutableStateFlow<List<String>>(emptyList())
    val hotSearches = MutableStateFlow<List<SearchHotItem>>(emptyList())
    private val historyMutex = Mutex()
    /** Where each provider's next page starts, and whether it has one. */
    private var searchCursors: Map<MusicProviderId, SearchCursor> = emptyMap()
    private var searchMoreJob: Job? = null
    private var hotSearchJob: Job? = null
    val searchLoading = MutableStateFlow(false)
    val searchSubmittedQuery = MutableStateFlow<String?>(null)
    val searchError = MutableStateFlow<UiText?>(null)
    private var searchJob: Job? = null
    private var suggestionJob: Job? = null

    // ── Update check（原版 SplashActivity.checkAppUpdate）──
    val updateMessage = MutableStateFlow<String?>(null)

    init {
        searchEntries = combine(searchResults, searchAggregationMode, searchMergeSameSongs) {
                results, mode, merge ->
            if (mode == LibraryAggregationMode.MERGED && merge) {
                results.mergeSameSongs()
            } else {
                results.map { MergedSearchEntry(it) }
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())
        scope.launch(Dispatchers.Default) {
            historyMutex.withLock { searchHistory.value = storedSearchHistory() }
        }
        loadAccount(
            credentialChanged = false,
            claimVipGrowthPointsOnSuccess = true,
        )
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            qqCredentialSlot.enabledChanges.drop(1).collect {
                searchSubmittedQuery.value?.let { query -> startSearch(query, recordHistory = false) }
            }
        }
        observePlayerStatusRestoration()
        downloadManager.syncWithLocalLibrary()
        initPlayerStatusAutosave()
        observePlaybackVerification()
        checkAppUpdate()
    }

    private fun observePlaybackVerification() {
        scope.launch {
            playbackReportingCoordinator.verificationEvents.collect { event ->
                if (
                    !shouldApplyPlaybackVerification(
                        currentUid = _accountBinding.value?.takeIf(::isAccountCurrent)?.uid ?: 0L,
                        currentCredentialKey = accountCredentialKey.value,
                        lastAppliedGeneration = lastAppliedPlaybackVerification[event.credentialKey],
                        event = event,
                    )
                ) {
                    return@collect
                }
                lastAppliedPlaybackVerification[event.credentialKey] = event.reportingGeneration
                event.userLevel?.let { refreshedLevel ->
                    userLevel.value = refreshedLevel
                    userLevelFromCache.value = false
                    userLevelLoadError.value = null
                }
            }
        }
    }

    /** checkUpdate 设置开启时，比较 GitHub 最新 release tag 与本地版本，不同则提示。 */
    private fun checkAppUpdate() {
        scope.launch(Dispatchers.Default) {
            settings.awaitLoaded()
            if (!settings.getBooleanAsync(SettingKeys.CHECK_UPDATE, false)) return@launch
            // 完整构建版本带提交 hash（v0.0.1.412ae548）；更新检查只比较发布基线 tag。
            val current = currentReleaseVersion()
            val latest = fetchLatestReleaseTag() ?: return@launch
            if (isNewerReleaseVersion(latest, current)) {
                updateMessage.value = strings.updateAvailable(latest)
            }
        }
    }

    /** Checks for a newer release now and always reports the outcome, whatever the setting. */
    fun checkForUpdatesNow() {
        scope.launch(Dispatchers.Default) {
            val current = currentReleaseVersion()
            val latest = fetchLatestReleaseTag()
            updateMessage.value = when {
                latest == null -> strings.updateCheckFailed
                isNewerReleaseVersion(latest, current) -> strings.updateAvailable(latest)
                else -> strings.alreadyLatestVersion(current)
            }
        }
    }

    fun consumeUpdateMessage() {
        updateMessage.value = null
    }

    // ── 播放状态持久化（原版 savePlayerStatus / restorePlayerStatus）──

    fun savePlayerStatus() {
        scope.launch { saveCurrentPlayerStatus() }
    }

    private suspend fun saveCurrentPlayerStatus() {
        playerStatusSaveMutex.withLock {
            val restored = playerStatusRestorer.state.value as? PlayerStatusRestoreState.Restored
                ?: return
            // Sample after entering the write lane, on the player dispatcher. An older request
            // waiting for storage must not overwrite a newer queue with its captured snapshot.
            val status = player.queueSnapshot.value.toPlayerStatus(
                position = player.position.value,
                isPlaying = player.isPlaying.value,
            )
            if (status == lastSavedPlayerStatus || (lastSavedPlayerStatus == null && status == restored.status)) return
            withContext(Dispatchers.Default) { repo.savePlayerStatus(status) }
                .onSuccess {
                    lastSavedPlayerStatus = status
                    playerStatusSaveError.value = null
                }
                .onFailure { failure ->
                    playerStatusSaveError.value = failure.message?.let(::uiText) ?: UiText { it.playerStatusSaveFailed }
                }
        }
    }

    private fun initPlayerStatusAutosave() {
        scope.launch {
            combine(player.queueSnapshot, player.isPlaying, playerStatusRestorer.state) { _, _, _ -> Unit }
                .collect { saveCurrentPlayerStatus() }
        }
        scope.launch {
            while (isActive) {
                delay(PLAYER_POSITION_CHECKPOINT_MS)
                saveCurrentPlayerStatus()
            }
        }
    }

    private fun observePlayerStatusRestoration() {
        scope.launch {
            playerStatusRestorer.state.collect { state ->
                when (state) {
                    PlayerStatusRestoreState.Loading -> Unit
                    is PlayerStatusRestoreState.Restored -> {
                        playerStatusLoadError.value = null
                    }
                    is PlayerStatusRestoreState.Failed -> {
                        playerStatusLoadError.value = state.message?.let(::uiText)
                    }
                }
            }
        }
    }

    private fun clearAccountContent() {
        if (_accountBinding.value != null) invalidatePlaylistView()
        _accountBinding.value = null
        accountCredentialKey.value = null
        _uid.value = 0L
        userDetail.value = null
        userLevel.value = null
        userPlaylists.value = emptyList()
        userPlaylistsLoaded.value = false
        recommendResource.value = null
        recommendSongs.value = null
        userDetailFromCache.value = false
        userLevelFromCache.value = false
        userPlaylistsFromCache.value = false
        recommendResourceFromCache.value = false
        recommendSongsFromCache.value = false
        userDetailLoadError.value = null
        userLevelLoadError.value = null
        userPlaylistsLoadError.value = null
        recommendResourceLoadError.value = null
        recommendSongsLoadError.value = null
    }

    /** A durable credential change invalidates old state immediately; retry preserves bound cache. */
    private fun loadAccount(
        credentialChanged: Boolean,
        claimVipGrowthPointsOnSuccess: Boolean = false,
    ) {
        cancelIntelligenceRequest()
        val generation = accountGeneration.updateAndGet { it + 1 }
        accountJob?.cancel()
        if (credentialChanged) {
            startupVipGrowthClaimJob?.cancel()
            clearAccountContent()
        }
        accountLoading.value = true
        accountLoadError.value = null
        // Do not show signed-out/expiry prompts while resolving a new credential.
        sessionExpired.value = false
        accountJob = scope.launch {
            try {
                val (cookie, credentialVersion, storedBinding) = credentialSlot.readWith { credential, version ->
                    Triple(credential, version, settings.getLong(SettingKeys.UID, 0) to settings.getString(SettingKeys.UID_CREDENTIAL_KEY, ""))
                }
                val (storedUid, storedKey) = storedBinding
                val cleanedCookie = HttpClientFactory.cleanCookie(cookie)
                val isCurrent = {
                    accountGeneration.value == generation && credentialSlot.isSnapshotCurrent(cookie, credentialVersion)
                }
                if (!isCurrent()) return@launch
                if (credentialChanged) repo.clearAccountScopedCaches()
                if (!isCurrent()) return@launch
                if (cleanedCookie.isBlank()) {
                    clearAccountContent()
                    return@launch
                }
                if (_accountBinding.value?.let { !isAccountCurrent(it) } == true) clearAccountContent()
                val cachedUid = storedUid.takeIf { !credentialChanged && isCachedAccountIdentityValid(cookie, it, storedKey) }
                if (cachedUid == null) {
                    when (val lookup = classifyAccountLookup(cleanedCookie, repo.getUserAccount(cleanedCookie, isCurrent))) {
                        is AccountLookup.SignedIn -> {
                            if (!isCurrent() || !credentialSlot.updateUidBinding(cookie, credentialVersion, lookup.uid, ncmCredentialKey(cookie)) || !isCurrent()) return@launch
                            val account = bindAccount(cookie, credentialVersion, lookup.uid, isCurrent)
                            if (claimVipGrowthPointsOnSuccess) scheduleStartupVipGrowthClaim(account)
                            collectPrivateAccount(account)
                        }
                        AccountLookup.Expired -> expireAccount(cookie, credentialVersion, isCurrent)
                        AccountLookup.Unreachable -> if (isCurrent()) accountLoadError.value = UiText { it.accountDataLoadFailed }
                        AccountLookup.SignedOut -> Unit
                    }
                } else {
                    // Show only a previously verified credential's cache while checking the session.
                    val verified = CompletableDeferred<Boolean>()
                    val account = bindAccount(cookie, credentialVersion, cachedUid, isCurrent) { verified.await() }
                    coroutineScope {
                        val privateData = launch { collectPrivateAccount(account) }
                        val lookup = classifyAccountLookup(cleanedCookie, repo.getUserAccount(cleanedCookie, isCurrent))
                        verified.complete(lookup is AccountLookup.SignedIn && lookup.uid == cachedUid)
                        if (!account.isCurrent()) return@coroutineScope
                        when (lookup) {
                            AccountLookup.Expired -> {
                                clearAccountContent()
                                privateData.cancelAndJoin()
                                expireAccount(cookie, credentialVersion, isCurrent)
                            }
                            is AccountLookup.SignedIn -> if (lookup.uid != cachedUid) {
                                clearAccountContent()
                                privateData.cancelAndJoin()
                                repo.clearAccountScopedCaches()
                                if (!isCurrent() || !credentialSlot.updateUidBinding(cookie, credentialVersion, lookup.uid, ncmCredentialKey(cookie)) || !isCurrent()) return@coroutineScope
                                val replacement = bindAccount(cookie, credentialVersion, lookup.uid, isCurrent)
                                if (claimVipGrowthPointsOnSuccess) scheduleStartupVipGrowthClaim(replacement)
                                collectPrivateAccount(replacement)
                            } else if (claimVipGrowthPointsOnSuccess) scheduleStartupVipGrowthClaim(account)
                            AccountLookup.Unreachable -> accountLoadError.value = UiText { it.accountDataLoadFailed }
                            AccountLookup.SignedOut -> Unit
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (accountGeneration.value == generation) accountLoadError.value = UiText { it.accountDataLoadFailed }
            } finally {
                if (accountGeneration.value == generation) accountLoading.value = false
            }
        }
    }

    private fun bindAccount(
        cookie: String, credentialVersion: Long, uid: Long, isCurrent: () -> Boolean, networkAllowed: suspend () -> Boolean = { true },
    ): NcmAccountRequest {
        val binding = _accountBinding.value?.takeIf { it.cookie == cookie && it.credentialVersion == credentialVersion && it.uid == uid }
            ?: NcmAccountBinding(uid, cookie, credentialVersion)
        if (_accountBinding.value !== binding) invalidatePlaylistView()
        _accountBinding.value = binding
        accountCredentialKey.value = playbackCredentialKey(HttpClientFactory.cleanCookie(cookie))
        _uid.value = uid
        return NcmAccountRequest(binding, networkAllowed) { isCurrent() && isAccountCurrent(binding) }
    }

    private suspend fun expireAccount(cookie: String, credentialVersion: Long, isCurrent: () -> Boolean) {
        if (!isCurrent()) return
        clearAccountContent()
        sessionExpired.value = true
        startupVipGrowthClaimJob?.cancel()
        // A late 301 must never clear a different credential's durable UID binding.
        try {
            credentialSlot.updateUidBinding(cookie, credentialVersion, 0, "")
        } finally {
            if (isCurrent()) repo.clearAccountScopedCaches()
        }
    }

    private suspend fun collectPrivateAccount(account: NcmAccountRequest) = coroutineScope {
        suspend fun <T> collectSection(source: Flow<CacheThenNetworkData<T>>, onError: () -> Unit, accept: (T, Boolean) -> Unit) {
            var emitted = false
            source.collect { result ->
                if (account.isCurrent()) {
                    emitted = true
                    accept(result.value, result.isFromCache)
                }
            }
            if (!emitted && account.isCurrent()) onError()
        }
        launch {
            collectSection(repo.getUserDetail(account), { userDetailLoadError.value = UiText { it.userDetailLoadFailed } }) { value, cached ->
                userDetail.value = value
                userDetailFromCache.value = cached
                userDetailLoadError.value = null
            }
        }
        launch {
            collectSection(repo.getUserLevel(account), { userLevelLoadError.value = UiText { it.userLevelLoadFailed } }) { value, cached ->
                userLevel.value = value
                userLevelFromCache.value = cached
                userLevelLoadError.value = null
            }
        }
        launch {
            collectSection(repo.getUserPlaylist(account), { userPlaylistsLoadError.value = UiText { it.userPlaylistsLoadFailedRetry } }) { value, cached ->
                userPlaylists.value = value.playlist
                userPlaylistsLoaded.value = true
                userPlaylistsFromCache.value = cached
                userPlaylistsLoadError.value = null
            }
        }
        launch {
            collectSection(repo.getRecommendResource(account), { recommendResourceLoadError.value = UiText { it.recommendedPlaylistsLoadFailed } }) { value, cached ->
                recommendResource.value = value
                recommendResourceFromCache.value = cached
                recommendResourceLoadError.value = null
            }
        }
        launch {
            collectSection(repo.getRecommendSongs(account), { recommendSongsLoadError.value = UiText { it.dailyPicksLoadFailedRetry } }) { value, cached ->
                recommendSongs.value = value
                recommendSongsFromCache.value = cached
                recommendSongsLoadError.value = null
            }
        }
    }

    private fun scheduleStartupVipGrowthClaim(account: NcmAccountRequest) {
        if (startupVipGrowthClaimAttempted || !account.isCurrent()) return
        startupVipGrowthClaimAttempted = true
        startupVipGrowthClaimJob = scope.launch { repo.claimAllVipGrowthPoints(account.cookie, account.isCurrent) }
    }

    /** Login/account changes may come from a background credential commit. */
    fun refreshAccount() {
        scope.launch { loadAccount(credentialChanged = true) }
    }

    /** Retry without revoking the current credential's offline data. */
    fun retryAccountData() {
        loadAccount(credentialChanged = false)
    }

    fun startIntelligenceMode(playlistId: Long) {
        val generation = intelligenceGeneration.updateAndGet { it + 1L }
        intelligenceJob?.cancel()
        intelligenceJob = null
        intelligenceLoadingPlaylistId.value = null
        intelligenceError.value = null

        val requestUid = _uid.value
        if (playlistId <= 0L) {
            intelligenceError.value = UiText { it.likedPlaylistIdInvalid }
            return
        }
        if (requestUid <= 0L) {
            intelligenceError.value = UiText { it.heartbeatModeSignInRequired }
            return
        }

        intelligenceLoadingPlaylistId.value = playlistId
        intelligenceJob = scope.launch(Dispatchers.Default) {
            try {
                val seed = selectIntelligenceSeed(repo.getLikedSongIds(requestUid))
                    ?: error(strings.likedSongsFetchFailed)
                ensureActive()
                if (!isCurrentIntelligenceRequest(generation, requestUid)) return@launch

                val response = repo.getIntelligenceList(
                    id = seed,
                    pid = playlistId,
                ) ?: error(strings.heartbeatModeListFetchFailed)
                val queue = buildIntelligenceQueue(
                    songInfos = response.data.orEmpty().map { it.songInfo },
                    playlistId = playlistId,
                )
                if (queue.isEmpty()) error(strings.heartbeatModeEmpty)
                ensureActive()
                if (!isCurrentIntelligenceRequest(generation, requestUid)) return@launch

                withContext(Dispatchers.Main) {
                    if (isCurrentIntelligenceRequest(generation, requestUid)) {
                        replaceQueueWithIntelligenceList(player, queue)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isCurrentIntelligenceRequest(generation, requestUid)) {
                    intelligenceError.value = failure.message?.let(::uiText) ?: UiText { it.heartbeatModeStartFailed }
                }
            } finally {
                if (isCurrentIntelligenceRequest(generation, requestUid)) {
                    intelligenceLoadingPlaylistId.value = null
                    if (currentCoroutineContext()[Job] == intelligenceJob) {
                        intelligenceJob = null
                    }
                }
            }
        }
    }

    private fun isCurrentIntelligenceRequest(
        generation: Long,
        uid: Long,
    ): Boolean = intelligenceGeneration.value == generation && _uid.value == uid

    private fun cancelIntelligenceRequest() {
        intelligenceGeneration.updateAndGet { it + 1L }
        intelligenceJob?.cancel()
        intelligenceJob = null
        intelligenceLoadingPlaylistId.value = null
        intelligenceError.value = null
    }

    /**
     * Shows [songlistID]'s page, loading it unless this playlist is already held or loading. A
     * page returned to (from the player, an artist page, a configuration change) keeps its rows
     * and so its scroll position, where loading again emptied the list and opened it at the top.
     */
    fun openPlaylist(songlistID: Long) {
        val held = activePlaylistId.value == songlistID &&
            (playlistLoading.value || (playlistDetail.value != null && playlistSongs.value != null))
        if (!held) fetchPlaylistDetail(songlistID)
    }

    private fun invalidatePlaylistView() {
        playlistGeneration.update { it + 1 }
        playlistJob?.cancel()
        activePlaylistId.value = null
        playlistDetail.value = null
        playlistSongs.value = null
        playlistDetailFromCache.value = false
        playlistSongsFromCache.value = false
        playlistDetailLoadError.value = null
        playlistLoadError.value = null
        playlistLoading.value = false
    }

    fun fetchPlaylistDetail(songlistID: Long) {
        val generation = playlistGeneration.updateAndGet { it + 1L }
        val binding = _accountBinding.value
        val isCurrent = {
            playlistGeneration.value == generation && activePlaylistId.value == songlistID &&
                (binding?.let(::isAccountCurrent) ?: (_accountBinding.value == null))
        }
        playlistJob?.cancel()
        activePlaylistId.value = songlistID
        playlistDetail.value = null
        playlistSongs.value = null
        playlistLoading.value = true
        playlistLoadError.value = null
        playlistDetailLoadError.value = null
        playlistDetailFromCache.value = false
        playlistSongsFromCache.value = false
        playlistJob = scope.launch {
            var detailEmitted = false
            var tracksEmitted = false
            try {
                coroutineScope {
                    launch {
                        repo.getPlaylistDetail(songlistID).collect { emission ->
                            if (isCurrent()) {
                                detailEmitted = true
                                playlistDetail.value = emission.value
                                playlistDetailFromCache.value = emission.isFromCache
                            }
                        }
                    }
                    launch {
                        repo.getPlaylistTrackAll(songlistID).collect { emission ->
                            if (isCurrent()) {
                                tracksEmitted = true
                                playlistSongs.value = emission.value
                                playlistSongsFromCache.value = emission.isFromCache
                            }
                        }
                    }
                }
                if (!detailEmitted && isCurrent()) {
                    playlistDetailLoadError.value = UiText { it.playlistDetailLoadFailed }
                }
                if (!tracksEmitted && isCurrent()) {
                    playlistLoadError.value = UiText { it.playlistTracksLoadFailed }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                if (playlistGeneration.value == generation) {
                    playlistLoadError.value = failure.message?.let(::uiText) ?: UiText { it.playlistLoadFailed }
                }
            } finally {
                if (playlistGeneration.value == generation) {
                    playlistLoading.value = false
                }
            }
        }
    }

    // ── Download（应用内下载队列；不使用系统 DownloadManager）──

    fun onDownloadPlaylistClick(songlistID: Long) {
        val currentSongs = if (activePlaylistId.value == songlistID) {
            playlistSongs.value?.songs.orEmpty()
        } else {
            emptyList()
        }
        if (currentSongs.isNotEmpty()) {
            downloadManager.enqueueSongs(currentSongs, songlistID)
        } else {
            downloadManager.enqueuePlaylist(songlistID)
        }
    }

    /** 上报歌单播放次数（原版播放歌单时调用）。 */
    fun updatePlaylistPlaycount(songlistID: Long) {
        scope.launch(Dispatchers.Default) { repo.updatePlaylistPlaycount(songlistID) }
    }

    // ── Search ──

    fun search(keyword: String) = startSearch(keyword.trim(), recordHistory = true)

    /** Same-process recreation keeps the current results, cursor, and any request in flight. */
    fun restoreSearch(query: String) {
        if (searchSubmittedQuery.value != query) startSearch(query, recordHistory = false)
    }

    private fun startSearch(query: String, recordHistory: Boolean) {
        if (query.isEmpty()) {
            clearSearch()
            return
        }
        val generation = ++searchGeneration
        searchJob?.cancel()
        clearSearchSuggestions()
        resetSearchPaging()
        searchLoading.value = true
        searchGroups.value = emptyList()
        searchResults.value = emptyList()
        searchSubmittedQuery.value = query
        searchError.value = null
        if (recordHistory) rememberSearch(query)
        // Publish on the main scope: a cancelled request must not update a new search, even when
        // the same query was explicitly retried. Network/provider work remains off the UI thread.
        searchJob = scope.launch {
            try {
                val groups = withContext(Dispatchers.Default) {
                    providers.searchAll(query, SearchPageSize)
                }
                ensureActive()
                if (generation != searchGeneration) return@launch
                searchAggregationMode.value = providers.aggregationMode()
                searchMergeSameSongs.value = settings.getBooleanAsync(
                    SettingKeys.MERGE_SAME_SONGS,
                    SettingKeys.MERGE_SAME_SONGS_DEFAULT,
                )
                ensureActive()
                if (generation != searchGeneration) return@launch
                searchCursors = groups.associate { group ->
                    group.provider to SearchCursor.after(requestedOffset = 0, group)
                }
                searchGroups.value = groups.filter { it.tracks.isNotEmpty() }
                searchResults.value = groups.interleaved()
                searchHasMore.value = searchCursors.values.any { it.hasMore }

                // "Nothing matched" and "the backend is down" are different answers, and with two
                // providers configured a partial failure must not be reported as either.
                val failed = groups.filter { it.failed }
                searchFailedProviders.value = failed.map { it.provider }
                searchError.value = when {
                    failed.isEmpty() -> null
                    failed.size == groups.size -> UiText { it.searchFailedRetry }
                    else -> failed.map { it.provider }.let { providers ->
                        UiText { s ->
                            s.searchPartiallyFailed(providers.joinToString(s.listSeparator) { p -> p.displayName })
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (generation == searchGeneration) searchError.value = UiText { it.searchFailedRetry }
            } finally {
                if (generation == searchGeneration) searchLoading.value = false
            }
        }
    }

    /**
     * Appends the next page of every provider that may have one, each from its own cursor: one
     * that failed is asked for the page it missed, and one that ran out is not asked at all.
     * Results already on screen keep their places; the new page is interleaved on its own and
     * added after them.
     */
    fun loadMoreSearchResults() {
        if (!searchHasMore.value) return
        loadSearchPages { it.hasMore }
    }

    /** Asks the providers whose last page failed for that page again. */
    fun retryFailedSearchProviders() {
        loadSearchPages { it.failed }
    }

    private fun loadSearchPages(which: (SearchCursor) -> Boolean) {
        val query = searchSubmittedQuery.value ?: return
        if (searchLoadingMore.value || searchLoading.value) return
        val offsets = searchCursors.filterValues(which).mapValues { (_, cursor) -> cursor.nextOffset }
        if (offsets.isEmpty()) return
        searchLoadingMore.value = true
        searchMoreError.value = null
        val generation = searchGeneration
        searchMoreJob = scope.launch {
            try {
                val groups = withContext(Dispatchers.Default) {
                    providers.searchPages(query, offsets, SearchPageSize)
                }
                ensureActive()
                if (generation != searchGeneration) return@launch
                val shownIds = searchResults.value.mapTo(mutableSetOf()) { it.id }
                val fresh = groups.map { group ->
                    group.copy(tracks = group.tracks.filter { shownIds.add(it.id) })
                }
                searchCursors = searchCursors + groups.associate { group ->
                    group.provider to SearchCursor.after(offsets.getValue(group.provider), group)
                }
                searchResults.value = searchResults.value + fresh.interleaved()
                searchGroups.value = mergeSearchGroups(searchGroups.value, fresh)
                searchHasMore.value = searchCursors.values.any { it.hasMore }
                val failed = groups.filter { it.failed }
                searchFailedProviders.value = searchCursors.filterValues { it.failed }.keys.toList()
                searchMoreError.value = failed.takeIf { it.isNotEmpty() }
                    ?.map { it.provider }
                    ?.let { providers ->
                        UiText { s ->
                            s.searchMoreFailedFor(providers.joinToString(s.listSeparator) { p -> p.displayName })
                        }
                    }
                // Every failed provider has now answered, so the partial-failure line goes.
                if (searchFailedProviders.value.isEmpty()) searchError.value = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (generation == searchGeneration) searchMoreError.value = UiText { it.searchMoreFailed }
            } finally {
                if (generation == searchGeneration) searchLoadingMore.value = false
            }
        }
    }

    private fun mergeSearchGroups(
        shown: List<ProviderSearchResults>,
        page: List<ProviderSearchResults>,
    ): List<ProviderSearchResults> {
        val merged = shown.associateBy { it.provider }.toMutableMap()
        page.filter { it.tracks.isNotEmpty() }.forEach { group ->
            val existing = merged[group.provider]
            merged[group.provider] = existing?.copy(tracks = existing.tracks + group.tracks) ?: group
        }
        // Registration order, as the first page had it.
        val order = (shown + page).map { it.provider }.distinct()
        return order.mapNotNull { merged[it] }
    }

    private fun resetSearchPaging() {
        searchMoreJob?.cancel()
        searchCursors = emptyMap()
        searchFailedProviders.value = emptyList()
        searchHasMore.value = false
        searchLoadingMore.value = false
        searchMoreError.value = null
    }

    /**
     * Most recent first, without repeats, at most [SearchHistoryLimit]. Read from the stored
     * list rather than the one on screen: on Android the settings load after the view model
     * starts, and adding to a list that had not loaded yet would overwrite the saved history.
     */
    private fun rememberSearch(query: String) {
        val entry = query.replace('\n', ' ').trim()
        if (entry.isEmpty()) return
        searchHistory.value = (listOf(entry) + searchHistory.value.filterNot { it == entry }).take(SearchHistoryLimit)
        scope.launch(Dispatchers.Default) {
            historyMutex.withLock {
                val stored = storedSearchHistory()
                val updated = (listOf(entry) + stored.filterNot { it == entry }).take(SearchHistoryLimit)
                searchHistory.value = updated
                runCatching { settings.setString(SettingKeys.SEARCH_HISTORY, updated.joinToString("\n")) }
            }
        }
    }

    private suspend fun storedSearchHistory(): List<String> =
        settings.getStringAsync(SettingKeys.SEARCH_HISTORY, "").lines().filter(String::isNotBlank)

    fun clearSearchHistory() {
        searchHistory.value = emptyList()
        scope.launch(Dispatchers.Default) {
            historyMutex.withLock {
                runCatching { settings.setString(SettingKeys.SEARCH_HISTORY, "") }
            }
        }
    }

    /** The hot-search chart, fetched once; an empty list when it could not be loaded. */
    fun loadHotSearches() {
        if (hotSearches.value.isNotEmpty() || hotSearchJob?.isActive == true) return
        hotSearchJob = scope.launch(Dispatchers.Default) {
            hotSearches.value = repo.searchHot().orEmpty().filter { it.searchWord.isNotBlank() }
        }
    }

    /** True only when the draft changes, not when the editor is recreated for the same draft. */
    fun requestSearchSuggestions(keyword: String): Boolean {
        val query = keyword.trim()
        if (query.isEmpty() || query == suggestionQuery) return false
        clearSearchSuggestions()
        suggestionQuery = query
        suggestionJob = scope.launch {
            delay(300)
            val response = withContext(Dispatchers.Default) { repo.searchSuggest(query) }
            ensureActive()
            if (suggestionQuery == query) {
                searchSuggestions.value = SearchSuggestions(
                    query,
                    response?.result?.allMatch.orEmpty().map { it.keyword }.distinct(),
                )
            }
        }
        return true
    }

    fun clearSearchSuggestions() {
        suggestionJob?.cancel()
        suggestionQuery = null
        searchSuggestions.value = null
    }

    fun clearSearch() {
        searchGeneration += 1
        searchJob?.cancel()
        clearSearchSuggestions()
        resetSearchPaging()
        searchGroups.value = emptyList()
        searchResults.value = emptyList()
        searchLoading.value = false
        searchSubmittedQuery.value = null
        searchError.value = null
    }

    fun onCleared() {
        scope.cancel()
    }

    private companion object {
        const val PLAYER_POSITION_CHECKPOINT_MS = 30_000L
        const val SearchPageSize = MusicProvider.DefaultSearchLimit
        const val SearchHistoryLimit = 20
    }
}
