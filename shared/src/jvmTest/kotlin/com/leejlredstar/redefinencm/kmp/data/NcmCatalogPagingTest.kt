package com.leejlredstar.redefinencm.kmp.data

import com.leejlredstar.redefinencm.kmp.data.api.dto.AlbumSummary
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderRegistry
import com.leejlredstar.redefinencm.kmp.data.provider.NeteaseProvider
import com.leejlredstar.redefinencm.kmp.ui.screen.ArtistAlbumPaging
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import kotlinx.coroutines.test.runTest
import java.util.prefs.AbstractPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NcmCatalogPagingTest {
    @Test
    fun neteaseUsesRawCursorBeforeFilteringDuplicatesAndInvalidRows() = runTest {
        withMockNcmRepository({ ncmJson("""{"code":200,"result":{"songCount":120,"songs":[{"id":9},{"id":0},{"id":9},{"id":2}]}}""") }) { repo, _ ->
            val settings = PlatformSettings(CatalogPreferences())
            val registry = MusicProviderRegistry(listOf(NeteaseProvider(repo, settings)), settings)
            val page = registry.searchAll("fake", limit = 30, offset = 5).single()
            assertEquals(9, page.nextOffset)
            assertEquals(listOf("9", "2"), page.tracks.map { it.id.rawId })
        }
    }

    @Test
    fun artistFailuresAreIndependentAndAlbumsRetryTheSameRawOffset() = runTest {
        val offsets = mutableListOf<Int>()
        var failAlbums = true
        var failSongs = true
        withMockNcmRepository({ request ->
            when (request.url.encodedPath) {
                "/artist/detail" -> ncmJson("""{"code":200,"data":{"artist":{"id":42}}}""")
                "/artist/top/song" -> ncmJson(if (failSongs) """{"code":500}""" else """{"code":200,"songs":[{"id":9}]}""")
                "/artist/album" -> {
                    val offset = request.url.parameters["offset"]!!.toInt()
                    offsets += offset
                    when {
                        offset == 0 -> ncmJson("""{"code":200,"more":true,"hotAlbums":[{"id":1},{"id":1},{"id":2}]}""")
                        failAlbums -> ncmJson("""{"code":500}""")
                        else -> ncmJson("""{"code":200,"more":false,"hotAlbums":[{"id":2},{"id":3}]}""")
                    }
                }
                else -> error("unexpected artist endpoint")
            }
        }) { repo, _ ->
            assertEquals(42L, repo.getArtistProfile(42)?.id)
            assertNull(repo.getArtistTopSongs(42))
            var state = ArtistAlbumPaging().append(assertNotNull(repo.getArtistAlbums(42, 0)))
            assertEquals(listOf(1L, 2L), state.albums.map(AlbumSummary::id))
            assertNull(repo.getArtistAlbums(42, state.nextOffset))
            failAlbums = false
            state = state.append(assertNotNull(repo.getArtistAlbums(42, state.nextOffset)))
            assertEquals(listOf(0, 3, 3), offsets)
            assertEquals(listOf(1L, 2L, 3L), state.albums.map(AlbumSummary::id))
            failSongs = false
            assertEquals(9L, repo.getArtistTopSongs(42)?.single()?.id)
        }
    }
}

/** Never touch the installed app's real preference node in catalog fixtures. */
internal class CatalogPreferences : AbstractPreferences(null, "") {
    private val values = mutableMapOf<String, String>()
    override fun putSpi(key: String, value: String) { values[key] = value }
    override fun getSpi(key: String): String? = values[key]
    override fun removeSpi(key: String) { values.remove(key) }
    override fun removeNodeSpi() { values.clear() }
    override fun keysSpi(): Array<String> = values.keys.toTypedArray()
    override fun childrenNamesSpi(): Array<String> = emptyArray()
    override fun childSpi(name: String): AbstractPreferences = error("unused")
    override fun syncSpi() = Unit
    override fun flushSpi() = Unit
}
