package com.leejlredstar.redefinencm.kmp.data

import com.leejlredstar.redefinencm.kmp.data.api.HttpClientFactory
import com.leejlredstar.redefinencm.kmp.data.api.NCMApi
import com.leejlredstar.redefinencm.kmp.data.api.NcmHttpResponse
import com.leejlredstar.redefinencm.kmp.data.api.NcmResponseBodyKind
import com.leejlredstar.redefinencm.kmp.data.api.dto.*
import com.leejlredstar.redefinencm.kmp.data.api.safeApiCall
import com.leejlredstar.redefinencm.kmp.data.db.AppDatabase
import com.leejlredstar.redefinencm.kmp.data.auth.NeteaseCredentialSlot
import com.leejlredstar.redefinencm.kmp.download.PersistedDownloadQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

enum class LyricCacheStatus {
    Saved,
    NoLyric,
    Failed,
}

@Serializable
internal data class CachedExternalTtml(
    val content: String,
    val providerItemId: String,
    val endpoint: String,
    val fetchedAtEpochMillis: Long = 0L,
)

@Serializable
private data class CachedLyricBundle(
    /** Required so legacy raw Lyric JSON cannot be mistaken for a bundle. */
    val version: Int,
    val backend: Lyric? = null,
    val amllTtml: CachedExternalTtml? = null,
)

enum class CacheThenNetworkSource {
    CACHE,
    NETWORK,
}

data class CacheThenNetworkData<out T>(
    val value: T,
    val source: CacheThenNetworkSource,
) {
    val isFromCache: Boolean
        get() = source == CacheThenNetworkSource.CACHE
}

internal fun <T> cacheThenNetworkFlow(
    readCache: () -> T?,
    fetchNetwork: suspend () -> T?,
    writeCache: suspend (T) -> Unit,
    onCacheHit: suspend () -> Unit = {},
): Flow<CacheThenNetworkData<T>> = flow {
    readCache()?.let { cached ->
        emit(CacheThenNetworkData(cached, CacheThenNetworkSource.CACHE))
        writeCacheBestEffort { onCacheHit() }
    }
    fetchNetwork()?.let { network ->
        writeCacheBestEffort { writeCache(network) }
        emit(CacheThenNetworkData(network, CacheThenNetworkSource.NETWORK))
    }
}

private inline fun writeCacheBestEffort(write: () -> Unit) {
    try {
        write()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        println("Cache write failed: ${failure::class.simpleName}")
    }
}

class Repository(
    private val api: NCMApi,
    private val db: AppDatabase,
    private val cache: MetadataCache = MetadataCache(db),
    private val credentials: NeteaseCredentialSlot? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val relayCapability = MutableStateFlow(EndpointCapability.UNKNOWN)
    private val relayCapabilityMutex = Mutex()
    private val userLevelRequestMutex = Mutex()
    private val lyricCacheMutex = Mutex()
    private var nextUserLevelRequestGeneration = 0L
    private val latestAcceptedUserLevel = mutableMapOf<Pair<Long, String>, Pair<Long, UserLevelResponse>>()

    private companion object {
        const val API_SUCCESS_CODE = 200
        const val LYRIC_CACHE_VERSION = 1
    }

    // ── User ──

    /**
     * 网络获取当前登录账号（用于首次解析 UID，原版 fetchUID 的 userAccount 调用）。
     *
     * The answer comes back whatever its code: a refusal says something about the credential,
     * and only a request that failed is null. The caller tells them apart.
     */
    suspend fun getUserAccount(cookie: String, isCurrent: () -> Boolean): UserAccount? =
        if (isCurrent()) safeApiCall { api.userAccount(cookie, isCurrent) } else null

    /** Process-start action: claim every completed VIP task reward once for the logged-in account. */
    suspend fun claimAllVipGrowthPoints(
        credentialCookie: String,
        isCurrent: () -> Boolean = { true },
    ): VipGrowthPointResponse? {
        require(credentialCookie.isNotBlank()) { "credentialCookie must not be blank" }
        return safeApiCall { api.vipGrowthPointGetAll(credentialCookie, isCurrent) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
    }

    private fun <T> accountFlow(
        account: NcmAccountRequest,
        table: MetadataCacheTable,
        id: Long,
        read: () -> String?,
        decode: (String) -> T?,
        fetch: suspend () -> T?,
        encode: (T) -> String,
    ): Flow<CacheThenNetworkData<T>> = flow {
        if (!account.isCurrent()) return@flow
        readBoundAccountCache(account, read, decode)?.let { cached ->
            if (!account.isCurrent()) return@flow
            emit(CacheThenNetworkData(cached, CacheThenNetworkSource.CACHE))
            writeCacheBestEffort { cache.touch(table, id) }
        }
        if (!account.isCurrent() || !account.networkAllowed() || !account.isCurrent()) return@flow
        val network = fetch() ?: return@flow
        if (!account.isCurrent()) return@flow
        writeCacheBestEffort { writeBoundAccountCache(account, table, id, encode(network)) }
        if (account.isCurrent()) emit(CacheThenNetworkData(network, CacheThenNetworkSource.NETWORK))
    }.flowOn(Dispatchers.Default)

    private fun <T> readBoundAccountCache(account: NcmAccountRequest, read: () -> String?, decode: (String) -> T?): T? =
        runCatching {
            read()?.let { json.decodeFromString<BoundAccountCache>(it) }
                ?.takeIf { it.uid == account.uid && it.credentialKey == account.credentialKey }
                ?.let { decode(it.payload) }
        }.getOrNull()

    private suspend fun writeBoundAccountCache(account: NcmAccountRequest, table: MetadataCacheTable, id: Long, payload: String) {
        cache.write(table, id, json.encodeToString(BoundAccountCache(account.uid, account.credentialKey, payload)), account.isCurrent)
    }

    internal fun getUserDetail(account: NcmAccountRequest): Flow<CacheThenNetworkData<UserDetail>> = accountFlow(
        account, MetadataCacheTable.CachedUserDetail, account.uid,
        read = { db.cachedUserDetailQueries.selectByUid(account.uid).executeAsOneOrNull() },
        decode = { json.decodeFromString<UserDetail>(it).takeIf { response -> response.validFor(account.uid) } },
        fetch = { safeApiCall { api.userDetail(account.uid, account.cookie, account.isCurrent) }?.takeIf { it.validFor(account.uid) } },
        encode = { json.encodeToString(it) },
    )

    private fun UserDetail.validFor(uid: Long) = code == API_SUCCESS_CODE && profile.userId == uid

    internal fun getUserLevel(account: NcmAccountRequest): Flow<CacheThenNetworkData<UserLevelResponse>> = flow {
        if (!account.isCurrent()) return@flow
        val cached = userLevelRequestMutex.withLock { readCachedUserLevel(account) }
        if (cached != null && account.isCurrent()) {
            emit(CacheThenNetworkData(cached, CacheThenNetworkSource.CACHE))
            writeCacheBestEffort { cache.touch(MetadataCacheTable.CachedUserLevel, account.uid) }
        }
        if (!account.networkAllowed()) return@flow
        val result = refreshUserLevel(account) ?: return@flow
        if (account.isCurrent()) emit(CacheThenNetworkData(result, CacheThenNetworkSource.NETWORK))
    }

    private fun UserLevelResponse.validFor(uid: Long) = code == API_SUCCESS_CODE && data?.userId == uid

    private fun readCachedUserLevel(account: NcmAccountRequest): UserLevelResponse? = readBoundAccountCache(
        account,
        read = { db.cachedUserLevelQueries.selectByUid(account.uid).executeAsOneOrNull() },
        decode = { json.decodeFromString<UserLevelResponse>(it).takeIf { response -> response.validFor(account.uid) } },
    )

    internal suspend fun refreshUserLevel(account: NcmAccountRequest): UserLevelResponse? {
        if (!account.isCurrent()) return null
        val generation = userLevelRequestMutex.withLock { ++nextUserLevelRequestGeneration }
        val response = safeApiCall { api.userLevel(account.cookie, account.isCurrent) }
            ?.takeIf { it.validFor(account.uid) } ?: return null
        return userLevelRequestMutex.withLock {
            if (!account.isCurrent()) return@withLock null
            val key = account.uid to account.credentialKey
            val committed = latestAcceptedUserLevel[key]
            if (committed != null && generation < committed.first) return@withLock committed.second
            writeCacheBestEffort {
                writeBoundAccountCache(account, MetadataCacheTable.CachedUserLevel, account.uid, json.encodeToString(response))
            }
            if (!account.isCurrent()) return@withLock null
            latestAcceptedUserLevel.remove(key)
            latestAcceptedUserLevel[key] = generation to response
            if (latestAcceptedUserLevel.size > 4) latestAcceptedUserLevel.remove(latestAcceptedUserLevel.keys.first())
            response
        }
    }

    suspend fun getUserRecord(
        uid: Long,
        type: Int = 1,
        credentialCookie: String? = null,
    ): UserRecordResponse? {
        require(uid > 0) { "uid must be positive" }
        require(type == 0 || type == 1) { "type must be 0 or 1" }
        return safeApiCall { api.userRecord(uid, type, credentialCookie) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
    }

    suspend fun getRecentSongs(
        limit: Int = 100,
        credentialCookie: String? = null,
    ): RecentSongsResponse? {
        require(limit > 0) { "limit must be positive" }
        return safeApiCall { api.recentSongs(limit, credentialCookie) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
    }

    suspend fun getPlaybackAccountSnapshot(
        uid: Long,
        recentLimit: Int = 100,
        credentialCookie: String? = null,
        isCurrent: () -> Boolean = { true },
    ): PlaybackAccountSnapshot = coroutineScope {
        require(uid > 0) { "uid must be positive" }
        require(recentLimit > 0) { "recentLimit must be positive" }
        val level = async {
            credentialCookie?.takeIf { ncmCredentialKey(it).isNotEmpty() }?.let {
                refreshUserLevel(NcmAccountRequest(NcmAccountBinding(uid, it), isCurrent = isCurrent))
            }
        }
        val record = async { getUserRecord(uid, type = 1, credentialCookie) }
        val recent = async { getRecentSongs(recentLimit, credentialCookie) }
        PlaybackAccountSnapshot(
            uid = uid,
            userLevel = level.await(),
            weeklyRecord = record.await(),
            recentSongs = recent.await(),
        )
    }

    internal fun getUserPlaylist(account: NcmAccountRequest): Flow<CacheThenNetworkData<UserPlaylist>> = accountFlow(
        account, MetadataCacheTable.CachedUserPlaylist, account.uid,
        read = { db.cachedUserPlaylistQueries.selectByUid(account.uid).executeAsOneOrNull() },
        decode = { json.decodeFromString<UserPlaylist>(it).takeIf { response -> response.code == API_SUCCESS_CODE && !response.more } },
        fetch = { fetchAllUserPlaylists(account) },
        encode = { json.encodeToString(it) },
    )

    private suspend fun fetchAllUserPlaylists(account: NcmAccountRequest): UserPlaylist? = withTimeoutOrNull(60_000) {
        val playlists = linkedMapOf<Long, UserPlaylistEach>()
        var offset = 0
        repeat(250) {
            if (!account.isCurrent()) return@withTimeoutOrNull null
            val page = safeApiCall {
                api.userPlaylist(account.uid, 100, offset, account.cookie, account.isCurrent)
            }?.takeIf { it.code == API_SUCCESS_CODE && it.playlist.all { entry -> entry.id > 0 } }
                ?: return@withTimeoutOrNull null
            val previousSize = playlists.size
            page.playlist.forEach { playlists[it.id] = it }
            if (!page.more) return@withTimeoutOrNull UserPlaylist(API_SUCCESS_CODE, false, playlists.values.toList())
            if (playlists.size == previousSize) return@withTimeoutOrNull null
            offset += page.playlist.size
        }
        null
    }

    // ── Playlist ──

    private suspend fun catalogRequest() = credentials?.catalogRequest() ?: NcmCatalogRequest()

    private fun <T> catalogFlow(
        id: Long, table: MetadataCacheTable, read: () -> String?, decode: (String) -> T?,
        fetch: suspend (NcmCatalogRequest) -> T?, encode: (T) -> String,
    ): Flow<CacheThenNetworkData<T>> = flow {
        val request = catalogRequest()
        if (!request.isCurrent()) return@flow
        val cached = runCatching {
            read()?.let { json.decodeFromString<BoundAccountCache>(it) }
                ?.takeIf { it.uid == request.uid && it.credentialKey == request.credentialKey }
                ?.let { decode(it.payload) }
        }.getOrNull()
        if (cached != null && request.isCurrent()) {
            emit(CacheThenNetworkData(cached, CacheThenNetworkSource.CACHE))
            writeCacheBestEffort { cache.touch(table, id) }
        }
        if (!request.isCurrent()) return@flow
        val network = fetch(request) ?: return@flow
        if (!request.isCurrent()) return@flow
        writeCacheBestEffort {
            cache.write(table, id, json.encodeToString(BoundAccountCache(request.uid, request.credentialKey, encode(network))), request.isCurrent)
        }
        if (request.isCurrent()) emit(CacheThenNetworkData(network, CacheThenNetworkSource.NETWORK))
    }.flowOn(Dispatchers.Default)

    fun getPlaylistDetail(id: Long): Flow<CacheThenNetworkData<PlaylistDetail>> = catalogFlow(
        id, MetadataCacheTable.CachedPlaylistDetail,
        read = { db.cachedPlaylistDetailQueries.selectById(id).executeAsOneOrNull() },
        decode = { json.decodeFromString<PlaylistDetail>(it).takeIf { detail -> detail.code == API_SUCCESS_CODE && detail.playlist?.id == id } },
        fetch = { request -> fetchPlaylistDetail(id, request)?.let { it.copy(playlist = it.playlist?.copy(trackIds = null)) } },
        // The ID inventory belongs to the fresh detail used while loading tracks; don't duplicate
        // the entire inventory in the display metadata cache.
        encode = { json.encodeToString(it) },
    )

    fun getPlaylistTrackAll(id: Long): Flow<CacheThenNetworkData<PlaylistTrackAll>> = catalogFlow(
        id, MetadataCacheTable.CachedPlaylistTrackAll,
        read = { db.cachedPlaylistTrackAllQueries.selectById(id).executeAsOneOrNull() },
        decode = { json.decodeFromString<PlaylistTrackAll>(it).takeIf { page -> page.code == API_SUCCESS_CODE && page.completeTrackCount == page.songs.size } },
        fetch = { getCompletePlaylist(id, it)?.second },
        encode = { json.encodeToString(it) },
    )

    private suspend fun fetchPlaylistDetail(id: Long, request: NcmCatalogRequest): PlaylistDetail? =
        if (!request.isCurrent()) null else safeApiCall { api.playlistDetail(id, request.cookie, request.isCurrent) }
            ?.takeIf { it.code == API_SUCCESS_CODE && it.playlist?.id == id && request.isCurrent() }

    /** A complete, ordered snapshot only. A failed page cannot become a cached full playlist. */
    suspend fun getPlaylistTrackAllOnce(id: Long): PlaylistTrackAll? = getCompletePlaylist(id)?.second

    internal suspend fun getCompletePlaylist(id: Long): Pair<PlaylistDetailPlaylist, PlaylistTrackAll>? =
        getCompletePlaylist(id, catalogRequest())

    private suspend fun getCompletePlaylist(id: Long, request: NcmCatalogRequest): Pair<PlaylistDetailPlaylist, PlaylistTrackAll>? = withTimeoutOrNull(90_000) {
        val detail = fetchPlaylistDetail(id, request)?.playlist ?: return@withTimeoutOrNull null
        if (detail.trackCount !in 0..100_000) return@withTimeoutOrNull null
        val expected = detail.trackCount.toInt()
        val ids = detail.trackIds?.takeIf { it.size == expected }?.map { it.id }
        if (ids?.any { it <= 0 } == true || (expected == 0 && !detail.trackIds.isNullOrEmpty())) return@withTimeoutOrNull null
        val songs = ArrayList<SongDetailSongs>(expected)
        if (ids != null) {
            // The detail route already provides the ordered IDs on native and on the standard Web
            // server. Fetch small song/detail batches instead of re-fetching the playlist per page.
            for (batch in ids.chunked(200)) {
                if (!request.isCurrent()) return@withTimeoutOrNull null
                val page = safeApiCall { api.songDetail(batch.distinct(), request.cookie, request.isCurrent) }
                    ?.takeIf { it.code == API_SUCCESS_CODE } ?: return@withTimeoutOrNull null
                val byId = page.songs.associateBy { it.id }
                if (byId.keys != batch.toSet()) return@withTimeoutOrNull null
                batch.forEach { songs += byId.getValue(it) }
            }
        } else {
            // Compatibility with servers that omit or cap trackIds. Cursor is the raw wire row count.
            val seen = mutableSetOf<Long>()
            while (songs.size < expected) {
                val limit = minOf(200, expected - songs.size)
                if (!request.isCurrent()) return@withTimeoutOrNull null
                val page = safeApiCall { api.playlistTrackAll(id, limit, songs.size, request.cookie, request.isCurrent) }
                    ?.takeIf { it.code == API_SUCCESS_CODE && it.songs.size in 1..limit }
                    ?: return@withTimeoutOrNull null
                if (page.songs.any { it.id <= 0 || !seen.add(it.id) }) return@withTimeoutOrNull null
                songs += page.songs
            }
        }
        if (!request.isCurrent()) return@withTimeoutOrNull null
        detail to PlaylistTrackAll(API_SUCCESS_CODE, songs, completeTrackCount = expected)
    }

    /** 上报歌单播放次数（原版播放歌单时调用）。 */
    suspend fun updatePlaylistPlaycount(id: Long): Boolean =
        safeApiCall { api.playlistUpdatePlaycount(id) }?.code == API_SUCCESS_CODE

    suspend fun getIntelligenceList(
        id: Long,
        pid: Long,
        sid: Long? = null,
    ): IntelligenceListResponse? {
        require(id > 0) { "id must be positive" }
        require(pid > 0) { "pid must be positive" }
        require(sid == null || sid > 0) { "sid must be positive when provided" }
        return safeApiCall { api.intelligenceList(id, pid, sid) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
    }

    // ── Recommend ──

    internal fun getRecommendSongs(account: NcmAccountRequest): Flow<CacheThenNetworkData<RecommendSongs>> = accountFlow(
        account, MetadataCacheTable.CachedRecommendSongs, 0,
        read = { db.cachedRecommendSongsQueries.select().executeAsOneOrNull() },
        decode = { json.decodeFromString<RecommendSongs>(it).takeIf { response -> response.code == API_SUCCESS_CODE } },
        fetch = { safeApiCall { api.recommendSongs(account.cookie, account.isCurrent) }?.takeIf { it.code == API_SUCCESS_CODE } },
        encode = { json.encodeToString(it) },
    )

    internal fun getRecommendResource(account: NcmAccountRequest): Flow<CacheThenNetworkData<RecommendResource>> = accountFlow(
        account, MetadataCacheTable.CachedRecommendResource, 0,
        read = { db.cachedRecommendResourceQueries.select().executeAsOneOrNull() },
        decode = { json.decodeFromString<RecommendResource>(it).takeIf { response -> response.code == API_SUCCESS_CODE } },
        fetch = { safeApiCall { api.recommendResource(account.cookie, account.isCurrent) }?.takeIf { it.code == API_SUCCESS_CODE } },
        encode = { json.encodeToString(it) },
    )

    /** Disposable private data is cleared on sign-out, expiry and account switches. */
    suspend fun clearAccountScopedCaches() {
        userLevelRequestMutex.withLock {
            latestAcceptedUserLevel.clear()
            writeCacheBestEffort { cache.clear(privateAccountTables) }
        }
    }

    // ── Comment ──

    fun getCommentMusic(id: Long): Flow<CacheThenNetworkData<CommentMusic>> = cacheThenNetworkFlow(
        readCache = {
            runCatching {
                db.cachedCommentMusicQueries.selectBySongId(id).executeAsOneOrNull()
                    ?.let { json.decodeFromString<CommentMusic>(it) }
            }.getOrNull()?.takeIf { it.code == API_SUCCESS_CODE }
        },
        fetchNetwork = {
            safeApiCall { api.commentMusic(id) }
                ?.takeIf { it.code == API_SUCCESS_CODE }
        },
        writeCache = { network ->
            cache.write(MetadataCacheTable.CachedCommentMusic, id, json.encodeToString(network))
        },
        onCacheHit = { cache.touch(MetadataCacheTable.CachedCommentMusic, id) },
    )

    /**
     * A page of comments after the first, which [getCommentMusic] loads and caches: [offset] is
     * how many of that ordering are already shown. Null when the request fails.
     */
    suspend fun getCommentPage(id: Long, hot: Boolean, offset: Int): CommentPage? {
        require(offset >= 0) { "offset must not be negative" }
        return if (hot) {
            safeApiCall { api.commentHot(id, CommentPageSize, offset) }
                ?.takeIf { it.code == API_SUCCESS_CODE }
                ?.let { CommentPage(it.hotComments, it.hasMore) }
        } else {
            safeApiCall { api.commentMusicPage(id, CommentPageSize, offset) }
                ?.takeIf { it.code == API_SUCCESS_CODE }
                ?.let { CommentPage(it.comments, it.more) }
        }
    }

    // ── Song wiki ──

    suspend fun getSongWikiSummary(id: Long): SongWikiSummary? {
        require(id > 0) { "id must be positive" }
        return safeApiCall { api.songWikiSummary(id) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?.toSongWikiSummary()
    }

    suspend fun getSongDynamicCoverUrl(id: Long): String? {
        require(id > 0) { "id must be positive" }
        return safeApiCall { api.songDynamicCover(id) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?.resolvedVideoUrl()
    }

    // ── Lyric ──

    fun getLyric(id: Long): Flow<Lyric?> = flow {
        cachedLyric(id)?.let {
            emit(it)
            writeCacheBestEffort { cache.touch(MetadataCacheTable.CachedLyric, id) }
        }
        fetchAndCacheLyric(id)?.let { emit(it) }
    }

    suspend fun cacheLyric(id: Long): LyricCacheStatus {
        return try {
            cachedLyric(id)?.takeIf { it.hasPrimaryLyricText() }
                ?.let { return LyricCacheStatus.Saved }
            val network = fetchAndCacheLyric(id, cacheRequired = true) ?: return LyricCacheStatus.Failed
            if (network.hasPrimaryLyricText()) LyricCacheStatus.Saved else LyricCacheStatus.NoLyric
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Callers receive Failed instead of a false Saved result when SQLDelight rejects the write.
            LyricCacheStatus.Failed
        }
    }

    private fun cachedLyric(id: Long): Lyric? = runCatching {
        cachedLyricBundle(id)?.backend
            ?.takeIf { it.code == API_SUCCESS_CODE }
    }.getOrNull()

    internal suspend fun cachedExternalTtml(id: Long): CachedExternalTtml? =
        runCatching { cachedLyricBundle(id)?.amllTtml }.getOrNull()?.also {
            writeCacheBestEffort { cache.touch(MetadataCacheTable.CachedLyric, id) }
        }

    internal suspend fun cacheExternalTtml(id: Long, ttml: CachedExternalTtml, canAccess: () -> Boolean = { true }) {
        lyricCacheMutex.withLock {
            if (!canAccess()) return@withLock
            val current = cachedLyricBundle(id) ?: CachedLyricBundle(version = LYRIC_CACHE_VERSION)
            cache.write(MetadataCacheTable.CachedLyric, id,
                json.encodeToString(
                    current.copy(
                        version = LYRIC_CACHE_VERSION,
                        amllTtml = ttml,
                    ),
                ),
                isCurrent = canAccess,
            )
        }
    }

    private suspend fun fetchAndCacheLyric(id: Long, cacheRequired: Boolean = false): Lyric? {
        // /lyric/new 返回 yrc (逐字歌词); /lyric 不返回 yrc。优先使用 /lyric/new
        val lyric = safeApiCall { api.lyricNew(id) }
            ?.takeIf { it.code == API_SUCCESS_CODE && it.hasPrimaryLyricText() }
            ?: safeApiCall { api.lyric(id) }?.takeIf { it.code == API_SUCCESS_CODE }
            ?: return null
        if (cacheRequired) cacheBackendLyric(id, lyric)
        else writeCacheBestEffort { cacheBackendLyric(id, lyric) }
        return lyric
    }

    private suspend fun cacheBackendLyric(id: Long, lyric: Lyric) {
        lyricCacheMutex.withLock {
            val current = cachedLyricBundle(id) ?: CachedLyricBundle(version = LYRIC_CACHE_VERSION)
            cache.write(MetadataCacheTable.CachedLyric, id,
                json.encodeToString(
                    current.copy(
                        version = LYRIC_CACHE_VERSION,
                        backend = lyric,
                    ),
                ),
            )
        }
    }

    internal suspend fun clearExternalTtml(id: Long, canAccess: () -> Boolean = { true }) {
        lyricCacheMutex.withLock {
            if (!canAccess()) return@withLock
            val current = cachedLyricBundle(id) ?: return@withLock
            if (current.amllTtml == null) return@withLock
            cache.write(MetadataCacheTable.CachedLyric, id,
                json.encodeToString(
                    current.copy(
                        version = LYRIC_CACHE_VERSION,
                        amllTtml = null,
                    ),
                ),
                isCurrent = canAccess,
            )
        }
    }

    private fun cachedLyricBundle(id: Long): CachedLyricBundle? {
        val raw = db.cachedLyricQueries.selectBySongId(id).executeAsOneOrNull() ?: return null
        val bundle = runCatching { json.decodeFromString<CachedLyricBundle>(raw) }.getOrNull()
        if (bundle?.version == LYRIC_CACHE_VERSION) return bundle

        val legacy = runCatching { json.decodeFromString<Lyric>(raw) }.getOrNull()
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?: return null
        return CachedLyricBundle(
            version = LYRIC_CACHE_VERSION,
            backend = legacy,
        )
    }

    private fun Lyric.hasPrimaryLyricText(): Boolean =
        lrc?.lyric?.isNotBlank() == true ||
            yrc?.lyric?.isNotBlank() == true

    // ── Song URL ──

    suspend fun getSongUrl(songId: Long, quality: String): String? {
        return safeApiCall { api.songUrlV1(listOf(songId), quality.lowercase()) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?.data
            ?.firstOrNull()
            ?.url
            ?.takeIf(String::isNotBlank)
    }

    suspend fun getSongUrls(songIds: List<Long>, quality: String): List<SongUrlV1Data> {
        return safeApiCall { api.songUrlV1(songIds, quality.lowercase()) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?.data
            ?: emptyList()
    }

    suspend fun getSongDetails(songIds: List<Long>): List<SongDetailSongs> {
        if (songIds.isEmpty()) return emptyList()
        return songIds.chunked(200)
            .flatMap { chunk ->
                safeApiCall { api.songDetail(chunk) }
                    ?.takeIf { it.code == API_SUCCESS_CODE }
                    ?.songs
                    ?: emptyList()
            }
    }

    suspend fun audioMatch(durationSeconds: Int, audioFingerprint: String): AudioMatch? =
        safeApiCall { api.audioMatch(durationSeconds, audioFingerprint) }
            ?.takeIf { it.code == API_SUCCESS_CODE }

    // ── Playback reporting ──

    suspend fun submitPlaybackStart(
        id: Long,
        sourceId: String? = null,
        credentialCookie: String? = null,
    ): PlaybackReportResult {
        if (id <= 0L) {
            return PlaybackReportResult.Rejected(
                endpoint = PlaybackReportEndpoint.WEBLOG_STARTPLAY,
                details = PlaybackReportDetails(message = "songId must be positive"),
            )
        }
        val cleanedCredential = HttpClientFactory.cleanCookie(credentialCookie.orEmpty())
        if (cleanedCredential.isEmpty()) {
            return PlaybackReportResult.Rejected(
                endpoint = PlaybackReportEndpoint.WEBLOG_STARTPLAY,
                details = PlaybackReportDetails(message = "credential cookie is required"),
            )
        }
        val resolvedSourceId = sourceId
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?: id
        val response = safeApiCall {
            api.submitPlaybackStart(
                id = id,
                sourceId = resolvedSourceId,
                credentialCookie = weblogCredentialCookie(cleanedCredential),
            )
        } ?: return PlaybackReportResult.TransportFailure(
            endpoint = PlaybackReportEndpoint.WEBLOG_STARTPLAY,
            reason = PlaybackReportFailureReason.REQUEST_FAILED,
        )
        return response.toWeblogStartResult()
    }

    suspend fun scrobbleV1(
        id: Long,
        timeSeconds: Long,
        sourceId: String? = null,
        source: String? = null,
        name: String? = null,
        artist: String? = null,
        bitrate: Int? = null,
        level: String? = null,
        totalSeconds: Long? = null,
        credentialCookie: String? = null,
    ): PlaybackReportResult {
        val response = safeApiCall {
            api.scrobbleV1(
                id = id,
                timeSeconds = timeSeconds,
                sourceId = sourceId,
                source = source,
                name = name,
                artist = artist,
                bitrate = bitrate,
                level = level,
                totalSeconds = totalSeconds,
                credentialCookie = credentialCookie,
            )
        } ?: return PlaybackReportResult.TransportFailure(
            endpoint = PlaybackReportEndpoint.SCROBBLE_V1,
            reason = PlaybackReportFailureReason.REQUEST_FAILED,
        )
        return response.toScrobbleResult()
    }

    suspend fun submitPlayState(
        id: Long,
        sessionId: String,
        progressSeconds: Long,
        playMode: String,
        type: String = "song",
        credentialCookie: String? = null,
    ): PlaybackReportResult {
        if (relayCapability.value == EndpointCapability.UNSUPPORTED) {
            return PlaybackReportResult.Unsupported(PlaybackReportEndpoint.RELAY)
        }
        val requestRelay: suspend () -> PlaybackReportResult = requestRelay@{
            val response = safeApiCall {
                api.submitPlayState(
                    id = id,
                    sessionId = sessionId,
                    progressSeconds = progressSeconds,
                    playMode = playMode,
                    type = type,
                    credentialCookie = credentialCookie,
                )
            } ?: return@requestRelay PlaybackReportResult.TransportFailure(
                endpoint = PlaybackReportEndpoint.RELAY,
                reason = PlaybackReportFailureReason.REQUEST_FAILED,
            )
            if (response.isHtmlNotFound) {
                relayCapability.value = EndpointCapability.UNSUPPORTED
                PlaybackReportResult.Unsupported(
                    endpoint = PlaybackReportEndpoint.RELAY,
                    htmlResponse = response.bodyKind == NcmResponseBodyKind.HTML,
                )
            } else {
                relayCapability.value = EndpointCapability.AVAILABLE
                response.toRelayResult()
            }
        }
        return if (relayCapability.value == EndpointCapability.UNKNOWN) {
            relayCapabilityMutex.withLock {
                if (relayCapability.value == EndpointCapability.UNSUPPORTED) {
                    PlaybackReportResult.Unsupported(PlaybackReportEndpoint.RELAY)
                } else {
                    requestRelay()
                }
            }
        } else {
            requestRelay()
        }
    }

    // ── Search ──

    suspend fun search(keyword: String, limit: Int = 30, offset: Int = 0): SearchResult? {
        return safeApiCall { api.search(keyword, limit, offset) }?.takeIf { it.code == API_SUCCESS_CODE }
    }

    // ── Artist and album ──

    suspend fun getArtistProfile(id: Long): ArtistProfile? =
        safeApiCall { api.artistDetail(id) }?.takeIf { it.code == API_SUCCESS_CODE }
            ?.data?.artist?.takeIf { it.id == id }

    suspend fun getArtistTopSongs(id: Long): List<SongDetailSongs>? =
        safeApiCall { api.artistTopSongs(id) }?.takeIf { it.code == API_SUCCESS_CODE }
            ?.songs?.filter { it.id > 0 }?.distinctBy { it.id }

    suspend fun getArtistAlbums(id: Long, offset: Int): ArtistAlbums? =
        safeApiCall { api.artistAlbums(id, ArtistAlbumPageSize, offset) }
            ?.takeIf { it.code == API_SUCCESS_CODE && (!it.more || it.hotAlbums.isNotEmpty()) }

    suspend fun getAlbum(id: Long): AlbumDetail? =
        safeApiCall { api.album(id) }
            ?.takeIf { it.code == API_SUCCESS_CODE && it.album.id != 0L }

    /** One song's artists and album, for opening their pages from a song the player holds. */
    suspend fun getSongCredits(id: Long): SongDetailSongs? =
        safeApiCall { api.songDetail(listOf(id)) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?.songs
            ?.firstOrNull()

    /** Today's most searched words; null when the request fails. */
    suspend fun searchHot(): List<SearchHotItem>? =
        safeApiCall { api.searchHotDetail() }
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?.data

    suspend fun searchSuggest(keyword: String): SearchSuggest? {
        return safeApiCall { api.searchSuggest(keyword) }?.takeIf { it.code == API_SUCCESS_CODE }
    }

    // ── Like ──

    internal suspend fun like(songId: Long, account: NcmAccountRequest): Like? {
        if (!account.isCurrent()) return null
        val verified = getUserAccount(account.cookie, account.isCurrent)
        if (verified?.code != API_SUCCESS_CODE || verified.account?.id != account.uid || !account.isCurrent()) return null
        return safeApiCall { api.like(songId, account.cookie, account.isCurrent) }
            ?.takeIf { it.code == API_SUCCESS_CODE && account.isCurrent() }
    }

    suspend fun getLikedSongIds(uid: Long): List<Long> {
        require(uid > 0) { "uid must be positive" }
        return safeApiCall { api.likelist(uid) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?.ids
            ?.asSequence()
            ?.filter { it > 0 }
            ?.distinct()
            ?.toList()
            .orEmpty()
    }

    /** Returns null when login is unavailable or the check request is rejected. */
    suspend fun checkLikedSongIds(songIds: List<Long>, cookie: String? = null, isCurrent: (() -> Boolean)? = null): Set<Long>? {
        require(songIds.isNotEmpty()) { "songIds must not be empty" }
        require(songIds.all { it > 0 }) { "songIds must contain only positive values" }
        val requestedIds = songIds.toSet()
        return safeApiCall { api.songLikeCheck(requestedIds.toList(), cookie, isCurrent) }
            ?.takeIf { it.code == API_SUCCESS_CODE }
            ?.ids
            ?.asSequence()
            ?.filter { it in requestedIds }
            ?.toSet()
    }

    suspend fun isSongLiked(songId: Long, cookie: String? = null, isCurrent: (() -> Boolean)? = null): Boolean? {
        require(songId > 0) { "songId must be positive" }
        return checkLikedSongIds(listOf(songId), cookie, isCurrent)?.contains(songId)
    }

    // ── Player status（播放状态持久化，对应原版 Room playerStatus 表）──

    suspend fun getPlayerStatus(): Result<PlayerStatus?> = runCatching {
        db.playerStatusQueries.select().executeAsOneOrNull()
            ?.let { json.decodeFromString<PlayerStatus>(it) }
    }

    suspend fun savePlayerStatus(status: PlayerStatus): Result<Unit> = runCatching {
        db.playerStatusQueries.upsert(json.encodeToString(status))
    }

    // ── Download queue（Android 跨进程恢复；音频半成品由平台下载器保管）──

    internal suspend fun getDownloadQueue(): Result<PersistedDownloadQueue?> = runCatching {
        db.downloadQueueQueries.select().executeAsOneOrNull()
            ?.let { json.decodeFromString<PersistedDownloadQueue>(it) }
    }

    internal suspend fun saveDownloadQueue(queue: PersistedDownloadQueue): Result<Unit> = runCatching {
        db.downloadQueueQueries.upsert(json.encodeToString(queue))
    }
}

private enum class EndpointCapability {
    UNKNOWN,
    AVAILABLE,
    UNSUPPORTED,
}

private const val MAX_REPORT_TEXT_LENGTH = 1_024
private const val MAX_REPORT_DETAILS_LENGTH = 4_096

internal fun weblogCredentialCookie(rawCredential: String): String {
    val cleaned = HttpClientFactory.cleanCookie(rawCredential)
    require(cleaned.isNotEmpty()) { "credential cookie must not be empty" }
    var osWritten = false
    val parts = cleaned.split(';').mapNotNull { rawPart ->
        val part = rawPart.trim()
        val name = part.substringBefore('=', missingDelimiterValue = "").trim()
        if (!name.equals("os", ignoreCase = true)) {
            part.takeIf(String::isNotEmpty)
        } else if (!osWritten) {
            osWritten = true
            "os=osx"
        } else {
            null
        }
    }.toMutableList()
    if (!osWritten) parts += "os=osx"
    return parts.joinToString("; ")
}

private fun NcmHttpResponse<WeblogResponse>.toWeblogStartResult(): PlaybackReportResult {
    if (isHtmlNotFound) {
        return PlaybackReportResult.Unsupported(
            endpoint = PlaybackReportEndpoint.WEBLOG_STARTPLAY,
            htmlResponse = bodyKind == NcmResponseBodyKind.HTML,
        )
    }
    val response = body
    if (response == null) return invalidResponseResult(PlaybackReportEndpoint.WEBLOG_STARTPLAY)
    val details = reportDetails(
        data = response.data,
        message = response.msg ?: response.message,
        details = response.details,
    )
    return if (statusCode in 200..299 && response.code == 200) {
        PlaybackReportResult.Accepted(
            endpoint = PlaybackReportEndpoint.WEBLOG_STARTPLAY,
            httpStatus = statusCode,
            serverCode = response.code,
            details = details,
        )
    } else {
        PlaybackReportResult.Rejected(
            endpoint = PlaybackReportEndpoint.WEBLOG_STARTPLAY,
            httpStatus = statusCode,
            serverCode = response.code,
            details = details,
        )
    }
}

private fun NcmHttpResponse<ScrobbleV1Response>.toScrobbleResult(): PlaybackReportResult {
    if (isHtmlNotFound) {
        return PlaybackReportResult.Unsupported(
            endpoint = PlaybackReportEndpoint.SCROBBLE_V1,
            htmlResponse = bodyKind == NcmResponseBodyKind.HTML,
        )
    }
    val response = body
    if (response == null) return invalidResponseResult(PlaybackReportEndpoint.SCROBBLE_V1)
    val details = reportDetails(response.data, response.msg, response.details)
    return if (statusCode in 200..299 && response.code == 200) {
        PlaybackReportResult.Accepted(
            endpoint = PlaybackReportEndpoint.SCROBBLE_V1,
            httpStatus = statusCode,
            serverCode = response.code,
            details = details,
        )
    } else {
        PlaybackReportResult.Rejected(
            endpoint = PlaybackReportEndpoint.SCROBBLE_V1,
            httpStatus = statusCode,
            serverCode = response.code,
            details = details,
        )
    }
}

private fun NcmHttpResponse<PlayStateSubmitResponse>.toRelayResult(): PlaybackReportResult {
    if (isHtmlNotFound) {
        return PlaybackReportResult.Unsupported(
            endpoint = PlaybackReportEndpoint.RELAY,
            htmlResponse = bodyKind == NcmResponseBodyKind.HTML,
        )
    }
    val response = body
    if (response == null) return invalidResponseResult(PlaybackReportEndpoint.RELAY)
    val details = reportDetails(response.data, response.msg ?: response.message, null)
    return if (statusCode in 200..299 && response.code == 200) {
        PlaybackReportResult.Accepted(
            endpoint = PlaybackReportEndpoint.RELAY,
            httpStatus = statusCode,
            serverCode = response.code,
            details = details,
        )
    } else {
        PlaybackReportResult.Rejected(
            endpoint = PlaybackReportEndpoint.RELAY,
            httpStatus = statusCode,
            serverCode = response.code,
            details = details,
        )
    }
}

private fun NcmHttpResponse<*>.invalidResponseResult(
    endpoint: PlaybackReportEndpoint,
): PlaybackReportResult = if (statusCode in 200..299) {
    PlaybackReportResult.TransportFailure(
        endpoint = endpoint,
        httpStatus = statusCode,
        reason = PlaybackReportFailureReason.INVALID_RESPONSE,
    )
} else {
    PlaybackReportResult.Rejected(
        endpoint = endpoint,
        httpStatus = statusCode,
    )
}

private fun reportDetails(
    data: Any?,
    message: String?,
    details: JsonElement?,
): PlaybackReportDetails = PlaybackReportDetails(
    data = data?.toString()?.take(MAX_REPORT_TEXT_LENGTH),
    message = message?.trim()?.take(MAX_REPORT_TEXT_LENGTH),
    serverDetails = details?.toString()?.take(MAX_REPORT_DETAILS_LENGTH),
)

@Serializable
internal data class BoundAccountCache(val uid: Long, val credentialKey: String, val payload: String)

private val privateAccountTables = setOf(
    MetadataCacheTable.CachedUserDetail, MetadataCacheTable.CachedUserLevel, MetadataCacheTable.CachedUserPlaylist,
    MetadataCacheTable.CachedRecommendSongs, MetadataCacheTable.CachedRecommendResource,
)

/** One page of comments and whether another follows it. */
data class CommentPage(
    val comments: List<CommentMusicComments>,
    val hasMore: Boolean,
)

private const val CommentPageSize = 20

/** Everything an artist's page shows on opening. */


private const val ArtistAlbumPageSize = 30
