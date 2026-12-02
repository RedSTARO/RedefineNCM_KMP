package com.leejlredstar.redefinencm.kmp.data

import com.leejlredstar.redefinencm.kmp.data.provider.toProviderItemIdOrNull
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.transition.PlaylistHintLookup
import com.leejlredstar.redefinencm.kmp.transition.PlaylistMixHint
import com.leejlredstar.redefinencm.kmp.transition.SmartPlaylistService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** Optional song-level tempo from the existing music wiki; never creates a beat grid. */
internal class NeteasePlaylistHints(private val summary: suspend (Long) -> SongWikiSummary?) : PlaylistHintLookup {
    override suspend fun hintsFor(tracks: List<MediaInfo>): Map<String, PlaylistMixHint> = coroutineScope {
        val byId = tracks.mapNotNull { track ->
            track.id.toProviderItemIdOrNull()?.neteaseIdOrNull?.takeIf { it > 0 }?.let { it to track.id }
        }.groupBy({ it.first }, { it.second })
        buildMap {
            for (ids in byId.keys.take(SmartPlaylistService.MAX_CATALOG_TRACKS).chunked(2)) {
                ids.map { id -> async {
                    id to try {
                        withTimeoutOrNull(3_000) { summary(id)?.playlistBpm() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                } }.awaitAll().forEach { (id, bpm) ->
                    if (bpm != null) byId.getValue(id).forEach { put(it, PlaylistMixHint(bpm)) }
                }
            }
        }
    }
}

private const val BPM_TITLE = "BPM"
private val bpmValue = Regex("([0-9]{2,3}(?:\\.[0-9]{1,3})?)(?:\\s*BPM)?", RegexOption.IGNORE_CASE)

internal fun SongWikiSummary.playlistBpm(): Double? {
    val sections = sections.filter { it.title.trim().equals(BPM_TITLE, ignoreCase = true) }
    val values = sections.flatMap { section -> section.values + listOfNotNull(section.description) }
        .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (values.isEmpty()) return null
    val parsed = values.map { bpmValue.matchEntire(it)?.groupValues?.get(1)?.toDoubleOrNull()
        ?.takeIf { bpm -> bpm.isFinite() && bpm in 45.0..250.0 } ?: return null
    }
    return parsed.distinct().singleOrNull()
}
