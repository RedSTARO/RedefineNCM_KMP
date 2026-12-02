package com.leejlredstar.redefinencm.kmp.data

import com.leejlredstar.redefinencm.kmp.data.provider.NeteaseProvider
import com.leejlredstar.redefinencm.kmp.data.auth.NeteaseCredentialSlot
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderItemId
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NcmPlaylistCompletenessTest {
    private fun songs(ids: List<Int>) = ids.joinToString { """{"id":$it}""" }

    @Test
    fun overOneThousandNativeStyleIdsAreBatchedAndPutBackInPlaylistOrder() = runBlocking {
        val ids = (1..1001).toList() + 2
        val batches = mutableListOf<Int>()
        withMockNcmRepository({ request ->
            when (request.url.encodedPath) {
                "/playlist/detail" -> ncmJson("""{"code":200,"playlist":{"id":42,"trackCount":${ids.size},"trackIds":[${songs(ids)}]}}""")
                "/song/detail" -> {
                    val batch = request.url.parameters["ids"]!!.split(',').map(String::toInt)
                    batches += batch.size
                    ncmJson("""{"code":200,"songs":[${songs(batch.reversed())}]}""")
                }
                else -> error("unexpected playlist endpoint")
            }
        }) { repo, _ ->
            assertEquals(ids.map(Int::toLong), repo.getPlaylistTrackAll(42).toList().single().value.songs.map { it.id })
            assertEquals(listOf(200, 200, 200, 200, 200, 2), batches)
        }
    }

    @Test
    fun webFallbackUsesRawOffsetsAndIncompleteReplyCannotBeCachedOrImported() = runBlocking {
        val offsets = mutableListOf<Int>()
        var fail = false
        withMockNcmRepository({ request ->
            when (request.url.encodedPath) {
                "/playlist/detail" -> ncmJson("""{"code":200,"playlist":{"id":42,"trackCount":1001}}""")
                "/playlist/track/all" -> {
                    val start = request.url.parameters["offset"]!!.toInt()
                    offsets += start
                    val count = if (fail && start > 150) 0 else minOf(150, 1001 - start)
                    ncmJson("""{"code":200,"songs":[${songs((1..count).map { it + start })}]}""")
                }
                else -> error("unexpected path")
            }
        }) { repo, db ->
            val provider = NeteaseProvider(repo, PlatformSettings(CatalogPreferences()))
            fail = true
            assertTrue(repo.getPlaylistTrackAll(42).toList().isEmpty())
            assertNull(db.cachedPlaylistTrackAllQueries.selectById(42).executeAsOneOrNull())
            assertNull(provider.playlistDetail(ProviderItemId.netease(42)))
            assertEquals(listOf(0, 150, 300, 0, 150, 300), offsets)
            offsets.clear()
            fail = false
            val complete = provider.playlistDetail(ProviderItemId.netease(42))
            assertEquals(1001, complete?.tracks?.size)
            assertEquals(listOf(0, 150, 300, 450, 600, 750, 900), offsets)
        }
    }
    @Test
    fun catalogScopeNeedsUidBindingAndSameCookieRecommitInvalidatesPriorSnapshot() = runBlocking {
        val settings = PlatformSettings(CatalogPreferences())
        val slot = NeteaseCredentialSlot(settings) { }
        val cookie = "MUSIC_U=fake; Path=/"
        assertTrue(slot.write(cookie).isSuccess)
        assertEquals("", slot.catalogRequest().cookie)
        val version = slot.readWith { _, generation -> generation }
        assertTrue(slot.updateUidBinding(cookie, version, 42, ncmCredentialKey(cookie)))
        val first = slot.catalogRequest()
        assertEquals(42L, first.uid)
        assertEquals(cookie, first.cookie)
        assertTrue(first.isCurrent())
        assertTrue(slot.write(cookie).isSuccess)
        assertFalse(first.isCurrent())
        assertEquals(0L, settings.getLong(SettingKeys.UID, 0))
        assertEquals("", slot.catalogRequest().cookie)
        assertFalse(slot.updateUidBinding(cookie, version, 42, ncmCredentialKey(cookie)))
    }
}
