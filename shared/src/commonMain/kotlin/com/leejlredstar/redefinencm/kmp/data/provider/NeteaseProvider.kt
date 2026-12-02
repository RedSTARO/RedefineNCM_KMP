package com.leejlredstar.redefinencm.kmp.data.provider

import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.data.Repository
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongAlbum
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongArtist
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongDetailSongs
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.onlinePlaybackQualityAsync
import kotlinx.coroutines.flow.firstOrNull

/**
 * The existing NetEase stack, presented as a [MusicProvider].
 *
 * This is an adapter: [Repository] keeps its NetEase-shaped API and every existing caller keeps
 * using it directly. Only the four cross-provider capabilities are routed through here, so
 * nothing NetEase-only (playback reporting, liked songs, daily recommendations) is pulled into
 * the provider abstraction, where it would have to be made conditional.
 */
class NeteaseProvider(
    private val repository: Repository,
    private val settings: PlatformSettings,
) : MusicProvider {
    override val id: MusicProviderId = MusicProviderId.NETEASE

    /** Every feature was built for NetEase, so it has them all. */
    override val capabilities: Set<ProviderCapability> = ProviderCapability.entries.toSet()

    /**
     * Always available.
     *
     * NetEase search runs whether or not a server address is configured. Excluding the provider
     * when no address is set would turn an unconfigured backend into "没有找到结果" instead of
     * the search failure it is; letting the call run and fail keeps the message accurate.
     */
    override suspend fun isAvailable(): Boolean = true

    override suspend fun search(keyword: String, limit: Int, offset: Int): List<ProviderTrack> =
        searchPage(keyword, limit, offset).tracks

    override suspend fun searchPage(keyword: String, limit: Int, offset: Int): ProviderSearchPage {
        if (keyword.isBlank()) return ProviderSearchPage(emptyList(), null)
        // A search that matched nothing answers with code 200 and an empty song list; null means
        // the call itself failed. Flattening that to an empty list would report a dead backend as
        // "no results".
        val response = repository.search(keyword, limit = limit, offset = offset)
            ?: throw ProviderUnavailableException(id, strings.neteaseSearchFailed)
        val rows = response.result?.songs.orEmpty()
        val total = response.result?.songCount ?: 0
        val next = offset + rows.size
        val hasMore = rows.isNotEmpty() && (if (total > 0) next < total else rows.size >= limit)
        return ProviderSearchPage(rows.filter { it.id > 0 }.map { it.toProviderTrack() }, next.takeIf { hasMore })
    }

    override suspend fun playlistDetail(id: ProviderItemId): ProviderPlaylist? {
        val numericId = id.neteaseIdOrNull ?: return null
        val (detail, complete) = repository.getCompletePlaylist(numericId) ?: return null
        val tracks = complete.songs.map { it.toProviderTrack() }
        return ProviderPlaylist(
            id = id,
            name = detail.name,
            coverUrl = detail.coverImgUrl,
            description = detail.description,
            trackCount = tracks.size,
            tracks = tracks,
        )
    }

    override suspend fun lyric(id: ProviderItemId): ProviderLyric? {
        val numericId = id.neteaseIdOrNull ?: return null
        val lyric = repository.getLyric(numericId).firstOrNull() ?: return null
        return ProviderLyric(
            plain = lyric.lrc?.lyric?.takeIf(String::isNotBlank),
            translation = lyric.tlyric?.lyric?.takeIf(String::isNotBlank),
            wordByWord = lyric.yrc?.lyric?.takeIf(String::isNotBlank),
            romanization = lyric.romalrc?.lyric?.takeIf(String::isNotBlank),
        ).takeIf { !it.isEmpty }
    }

    override suspend fun resolveStream(
        id: ProviderItemId,
        quality: SoundQualityPreference,
    ): StreamResolution {
        val numericId = id.neteaseIdOrNull
            ?: return StreamResolution.Failed(StreamFailureReason.NO_SOURCE)
        // The stored setting is the full NetEase ladder, which the backend accepts verbatim.
        // Round-tripping it through SoundQualityPreference would collapse the spatial tiers.
        // Reading it here also keeps the NetEase path aligned with the current transport even
        // when the caller supplied only a provider-neutral preference.
        val storedQuality = settings.onlinePlaybackQualityAsync().name.lowercase()
        // The repository answers null both when the backend is down and when it has no URL for
        // the track; "returned no address" is true of both.
        return repository.getSongUrl(numericId, storedQuality)
            ?.let(StreamResolution::Playable)
            ?: StreamResolution.Failed(StreamFailureReason.NO_SOURCE)
    }

    override fun shareUrl(id: ProviderItemId): String? =
        id.neteaseIdOrNull?.let(::neteaseSongPageUrl)
}

/** The public web page of a NetEase song. */
internal fun neteaseSongPageUrl(songId: Long): String = "https://music.163.com/song?id=$songId"

internal fun SongDetailSongs.toProviderTrack(): ProviderTrack = ProviderTrack(
    id = ProviderItemId.netease(id),
    title = name,
    artists = ar.map { it.toProviderArtist() },
    album = al.toProviderAlbum(),
    durationMillis = dt,
    // NetEase's search rows carry no quality list.
    tags = neteaseFeeTag(fee)?.let { setOf(it) }.orEmpty(),
)

internal fun neteaseFeeTag(fee: Int): TrackTag? = when (fee) {
    1 -> TrackTag.VIP
    4 -> TrackTag.PAID
    else -> null
}

private fun SongArtist.toProviderArtist(): ProviderArtist = ProviderArtist(
    id = if (id > 0) ProviderItemId.netease(id) else null,
    name = name,
)

private fun SongAlbum.toProviderAlbum(): ProviderAlbum = ProviderAlbum(
    id = if (id > 0) ProviderItemId.netease(id) else null,
    name = name,
    artworkUrl = picUrl,
)
