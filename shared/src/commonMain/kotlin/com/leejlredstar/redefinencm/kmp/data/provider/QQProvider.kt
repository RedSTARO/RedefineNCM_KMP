package com.leejlredstar.redefinencm.kmp.data.provider

import com.leejlredstar.redefinencm.kmp.data.api.QQMusicApi
import com.leejlredstar.redefinencm.kmp.data.api.QQSong
import com.leejlredstar.redefinencm.kmp.data.api.QQSonglistDetail
import com.leejlredstar.redefinencm.kmp.data.api.qqAlbumArtworkUrl
import com.leejlredstar.redefinencm.kmp.data.auth.QQCredentialRenewer
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import com.leejlredstar.redefinencm.kmp.util.getBooleanAsync
import com.leejlredstar.redefinencm.kmp.util.getStringAsync
import kotlinx.coroutines.withTimeoutOrNull

/**
 * QQ Music, reached through a self-hosted `L-1124/QQMusicApi` web gateway.
 *
 * Nothing here is cached. The cache tables are keyed by a numeric NetEase song id, and giving them
 * a provider column is the one step in this plan that can destroy a year of real user data, so it
 * is left for its own change. QQ results cost a round trip every time until then.
 */
class QQProvider(
    private val api: QQMusicApi,
    private val settings: PlatformSettings,
    /** Keeps the signed-in account's key alive; null disables renewal. */
    private val renewer: QQCredentialRenewer? = null,
) : MusicProvider {
    override val id: MusicProviderId = MusicProviderId.QQ

    /**
     * Lyrics, read through the lyric pipeline as this provider's own backend source, and a link.
     * Likes, comments, details, downloads and reporting are NetEase features with no QQ
     * counterpart wired.
     */
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.LYRIC, ProviderCapability.SHARE_LINK)

    override suspend fun isAvailable(): Boolean =
        settings.getBooleanAsync(SettingKeys.QQ_ENABLED, false) &&
            settings.getStringAsync(SettingKeys.QQ_SERVER, SettingKeys.QQ_SERVER_DEFAULT).isNotBlank()

    override suspend fun search(keyword: String, limit: Int, offset: Int): List<ProviderTrack> =
        searchPage(keyword, limit, offset).tracks

    override suspend fun searchPage(keyword: String, limit: Int, offset: Int): ProviderSearchPage {
        if (keyword.isBlank() || !isAvailable()) return ProviderSearchPage(emptyList(), null)
        renewCredentialOnce()
        // Null is a transport failure, not an empty result set (see NeteaseProvider.search).
        // This backend pages by page number rather than by offset.
        val page = offset / limit.coerceAtLeast(1) + 1
        val response = api.search(keyword, limit, page = page)
            ?: throw ProviderUnavailableException(id, strings.qqServerNoResponse)
        val tracks = response.song.filter { it.mid.isNotBlank() }.map { it.toProviderTrack() }
        val nextPage = when {
            response.song.isEmpty() -> null
            response.nextpage > page -> response.nextpage
            response.nextpage != 0 -> null
            response.totalNum > offset + response.song.size || response.song.size >= limit -> page + 1
            else -> null
        }
        return ProviderSearchPage(tracks, nextPage?.let { (it - 1L) * limit }?.takeIf { it in 1..Int.MAX_VALUE }?.toInt())
    }

    override suspend fun playlistDetail(id: ProviderItemId): ProviderPlaylist? {
        if (id.provider != MusicProviderId.QQ || !isAvailable()) return null
        val listId = id.rawId.toLongOrNull() ?: return null
        renewCredentialOnce()
        val pages = withTimeoutOrNull(90_000) {
            collectQQPlaylistPages(MaxPlaylistPages) { page ->
                if (isAvailable()) api.playlistDetail(listId, PlaylistPageSize, page) else null
            }
        } ?: return null
        val first = pages.first()
        if (first.info?.id?.let { it > 0 && it != listId } == true) return null
        val tracks = pages.flatMap { page -> page.songs.map { it.toProviderTrack() } }
        val info = first.info
        return ProviderPlaylist(
            id = id,
            name = info?.title.orEmpty(),
            coverUrl = info?.picurl.orEmpty(),
            description = info?.desc.orEmpty(),
            trackCount = tracks.size,
            tracks = tracks,
        )
    }

    /**
     * The track's lyrics: QQ's word timing (QRC) converted to the YRC the pipeline parses, a line
     * lyric derived from the same lines, and the translation and romanization beside them.
     *
     * @throws ProviderUnavailableException when the gateway did not answer, so the lyric page can
     *   offer a retry instead of saying the song has no lyrics.
     */
    override suspend fun lyric(id: ProviderItemId): ProviderLyric? {
        if (id.provider != MusicProviderId.QQ || !isAvailable()) return null
        renewCredentialOnce()
        val lyric = api.lyric(id.rawId)
            ?: throw ProviderUnavailableException(this.id, strings.qqLyricsRequestFailed)
        val qrc = QrcLyric.contentOrNull(lyric.lyric)
        return ProviderLyric(
            plain = (qrc?.let(QrcLyric::toLrc) ?: lyric.lyric).takeIf(String::isNotBlank),
            translation = lyric.trans.asLineLyric().takeIf(String::isNotBlank),
            wordByWord = qrc?.let(QrcLyric::toYrc)?.takeIf(String::isNotBlank),
            romanization = lyric.roma.asLineLyric().takeIf(String::isNotBlank),
        ).takeIf { !it.isEmpty }
    }

    /** A supplement asked for alongside QRC may come back as QRC too; the pipeline wants LRC. */
    private fun String.asLineLyric(): String = QrcLyric.contentOrNull(this)?.let(QrcLyric::toLrc) ?: this

    /**
     * Walks down from the requested tier until one answers.
     *
     * QQ gates quality on account entitlement server-side, so a signed-out or non-VIP account gets
     * an empty URL for the tiers it may not fetch. Asking once at the user's configured quality
     * would make an entire provider look broken whenever that quality is set to lossless, which is
     * the app's default-ish case rather than a corner.
     *
     * The walk is time-bounded because of where it runs: Android resolves stream URLs under
     * `runBlocking` on ExoPlayer's IO thread, and the shared external client allows 30s per
     * request. A track that answers empty at every rung would otherwise hold playback for two
     * minutes before admitting defeat. The per-attempt bound keeps one slow rung from eating the
     * whole budget; the overall bound caps the walk however many rungs remain.
     */
    override suspend fun resolveStream(
        id: ProviderItemId,
        quality: SoundQualityPreference,
    ): StreamResolution {
        if (id.provider != MusicProviderId.QQ) {
            return StreamResolution.Failed(StreamFailureReason.NO_SOURCE)
        }
        if (!isAvailable()) return StreamResolution.Failed(StreamFailureReason.PROVIDER_DISABLED)
        renewCredentialOnce()
        var answered = false
        val url = withTimeoutOrNull(StreamResolveBudgetMillis) {
            quality.qqFileTypeLadder().firstNotNullOfOrNull { fileType ->
                withTimeoutOrNull(StreamResolveAttemptMillis) { api.songUrlAnswer(id.rawId, fileType) }
                    ?.also { answered = true }
                    ?.url
            }
        }
        return when {
            url != null -> StreamResolution.Playable(url)
            answered -> StreamResolution.Failed(StreamFailureReason.NO_SOURCE)
            else -> StreamResolution.Failed(StreamFailureReason.UNREACHABLE)
        }
    }

    override fun shareUrl(id: ProviderItemId): String? =
        id.takeIf { it.provider == MusicProviderId.QQ }?.let { "https://y.qq.com/n/ryqq/songDetail/${it.rawId}" }

    /** See [QQCredentialRenewer.ensureFresh]: asks once per stored credential, not once per call. */
    private suspend fun renewCredentialOnce() {
        renewer?.ensureFresh()
    }

    private companion object {
        const val StreamResolveAttemptMillis = 6_000L
        const val StreamResolveBudgetMillis = 15_000L

        /** The gateway pages playlists; 200 a page keeps a typical list to one or two calls. */
        const val PlaylistPageSize = 200
        const val MaxPlaylistPages = 500
    }
}

/** An unanswered, malformed or non-advancing page never turns a prefix into a full list. */
internal suspend fun collectQQPlaylistPages(
    maxPages: Int,
    fetchPage: suspend (page: Int) -> QQSonglistDetail?,
): List<QQSonglistDetail>? {
    val pages = ArrayList<QQSonglistDetail>()
    val seen = mutableSetOf<String>()
    var expected = 0
    for (number in 1..maxPages) {
        val page = fetchPage(number) ?: return null
        expected = maxOf(expected, page.total, page.info?.songnum ?: 0)
        if (page.songs.any { it.mid.isBlank() || !seen.add(it.mid) }) return null
        pages += page
        if (page.hasmore == 0) return pages.takeIf { expected == 0 || seen.size == expected }
        if (page.songs.isEmpty() || expected > 100_000) return null
    }
    return null
}

/** The rows of the gateway's file-type table this app plays. */
internal object QQFileType {
    const val FLAC = 7
    const val MP3_320 = 12
    const val MP3_128 = 13
    const val AAC_96 = 15
}

/**
 * QQ's tiers, highest first, starting at the rung matching the user's preference.
 *
 * Lossless stops at FLAC: the mastered and spatial rows above it are formats the players here do
 * not all handle, so trying them would only add round trips.
 */
internal fun SoundQualityPreference.qqFileTypeLadder(): List<Int> {
    val ladder = listOf(QQFileType.FLAC, QQFileType.MP3_320, QQFileType.MP3_128, QQFileType.AAC_96)
    val startAt = when (this) {
        SoundQualityPreference.HIRES, SoundQualityPreference.LOSSLESS -> 0
        SoundQualityPreference.HIGH -> 1
        SoundQualityPreference.STANDARD -> 2
    }
    return ladder.drop(startAt)
}

internal fun QQSong.toProviderTrack(): ProviderTrack = ProviderTrack(
    id = ProviderItemId.qq(mid),
    title = name.ifBlank { title },
    artists = singer.map { artist ->
        ProviderArtist(
            id = artist.mid.takeIf(String::isNotBlank)?.let(ProviderItemId::qq),
            name = artist.name,
        )
    },
    album = album?.let {
        ProviderAlbum(
            id = it.mid.takeIf(String::isNotBlank)?.let(ProviderItemId::qq),
            name = it.name,
            artworkUrl = qqAlbumArtworkUrl(it),
        )
    },
    durationMillis = interval * 1000,
    tags = buildSet {
        // Either flag is QQ's members' mark; neither says the track will not play.
        if (pay?.payPlay == 1 || pay?.payMonth == 1) add(TrackTag.VIP)
        if ((file?.sizeFlac ?: 0L) > 0L) add(TrackTag.LOSSLESS)
    },
)
