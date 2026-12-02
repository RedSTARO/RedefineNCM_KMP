package com.leejlredstar.redefinencm.kmp.player

import com.leejlredstar.redefinencm.kmp.data.api.dto.SongUrlV1Data
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderRegistry
import com.leejlredstar.redefinencm.kmp.util.SoundQuality

/**
 * Resolves one media period's stream. Media3 opens a period's source again for every retry and
 * every seek, in the middle of the song. Each open gets a fresh link, since links expire, but
 * to the same file: the quality and the choice of local copy or stream made at the first open.
 * Otherwise a song started on Wi-Fi went on in another encoding after a switch to mobile data,
 * or from a download finished meanwhile, at the byte offset of the first.
 *
 * A failure is reported once per period rather than once per retry, so the screen does not
 * show it four times; a retry that then succeeds withdraws it. Its failures count only while
 * its player is the active one: the other player prepares the next track before anyone hears it.
 */
internal data class PeriodRepresentation(val actualLevel: String, val byteSize: Long, val md5: String)
internal data class PeriodRemoteStream(val uri: String, val representation: PeriodRepresentation?)

internal fun SongUrlV1Data.toPeriodRemoteStream(): PeriodRemoteStream? {
    if (url.isBlank()) return null
    val hash = md5?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{32}")) }
    val representation = if (hash != null && level.isNotBlank() && size > 0) {
        PeriodRepresentation(level.lowercase(), size, hash)
    } else null
    return PeriodRemoteStream(url, representation)
}

internal class PeriodStreamResolver(
    private val providers: MusicProviderRegistry,
    private val currentQuality: () -> SoundQuality,
    private val localAudioUri: suspend (mediaId: String, neteaseId: Long) -> String?,
    private val onlineStream: suspend (neteaseId: Long, quality: SoundQuality) -> PeriodRemoteStream?,
    private val isActive: () -> Boolean,
) : StreamUrlResolver {
    private var quality: SoundQuality? = null
    private var pinnedLocalUri: String? = null
    private var remoteSelected = false
    private var remoteRepresentation: PeriodRepresentation? = null
    private var lastRemoteUri: String? = null
    private var failureReported = false

    override suspend fun resolve(mediaId: String): String? {
        val chosen = quality ?: currentQuality().also { quality = it }
        val reporting = isActive()
        var answeredLocally: String? = null
        var answeredRemotely: PeriodRepresentation? = null
        val url = resolveStreamUrl(
            mediaId = mediaId,
            providers = providers,
            localAudioUri = { id ->
                if (remoteSelected) null else localAudioUri(mediaId, id)
                    ?.takeIf { pinnedLocalUri == null || it == pinnedLocalUri }
                    ?.also { answeredLocally = it }
            },
            onlineUrl = online@{ id, requested ->
                // A Media3 reopen carries the extractor's byte offset. An unavailable local
                // file cannot be replaced in-place by any network encoding, even at offset zero.
                if (pinnedLocalUri != null) return@online null
                val answer = onlineStream(id, requested) ?: return@online null
                val identity = answer.representation
                if (lastRemoteUri != null) {
                    val pinned = remoteRepresentation
                    if (pinned != null && identity != null && pinned != identity) return@online null
                    if (lastRemoteUri != answer.uri && (identity == null || pinned != identity)) return@online null
                }
                answeredRemotely = identity
                answer.uri
            },
            quality = { chosen },
            recordFailures = reporting && !failureReported,
            pinForeignQuality = true,
        )?.takeIf { candidate ->
            // Foreign providers don't expose a representation ID or size here. Do not feed a
            // refreshed but unidentifiable resource to the existing extractor.
            !remoteSelected || answeredRemotely != null || candidate == lastRemoteUri
        }
        if (url == null) {
            if (reporting) failureReported = true
        } else {
            if (answeredLocally != null) {
                pinnedLocalUri = answeredLocally
            } else {
                remoteSelected = true
                remoteRepresentation = answeredRemotely
                lastRemoteUri = url
            }
            if (failureReported) {
                providers.clearStreamFailure(mediaId)
                failureReported = false
            }
        }
        return url
    }
}
