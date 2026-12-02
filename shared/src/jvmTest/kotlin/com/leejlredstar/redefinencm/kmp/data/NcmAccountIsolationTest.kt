package com.leejlredstar.redefinencm.kmp.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.leejlredstar.redefinencm.kmp.data.api.ApiJson
import com.leejlredstar.redefinencm.kmp.data.api.NCMApi
import com.leejlredstar.redefinencm.kmp.data.api.NcmAccountRequestGuard
import com.leejlredstar.redefinencm.kmp.data.api.NcmCredentialCookieAttribute
import com.leejlredstar.redefinencm.kmp.data.db.AppDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal suspend fun withMockNcmRepository(
    reply: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    check: suspend (Repository, AppDatabase) -> Unit,
) {
    val client = HttpClient(MockEngine { reply(it) }) {
        install(ContentNegotiation) { json(ApiJson) }
        defaultRequest { url("https://mock-ncm.invalid/") }
    }
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    try {
        AppDatabase.Schema.create(driver)
        val db = AppDatabase(driver)
        check(Repository(NCMApi(client), db), db)
    } finally {
        client.close()
        driver.close()
    }
}

internal fun MockRequestHandleScope.ncmJson(text: String) =
    respond(text, headers = headersOf(HttpHeaders.ContentType, "application/json"))

class NcmAccountIsolationTest {
    private val old = NcmAccountBinding(42, "MUSIC_U=fake-old")
    private val replacement = NcmAccountBinding(42, "MUSIC_U=fake-replacement")
    private val playlist = """{"code":200,"playlist":[{"id":64}]}"""

    @Test
    fun unboundLegacyAndSameUidDifferentCredentialCachesAreInvisible() = runTest {
        withMockNcmRepository({ error("Offline cache must not fetch") }) { repo, db ->
            val offline = NcmAccountRequest(old, networkAllowed = { false }) { true }
            db.cachedUserPlaylistQueries.upsert(42, playlist)
            assertTrue(repo.getUserPlaylist(offline).toList().isEmpty())
            db.cachedUserPlaylistQueries.upsert(42, ApiJson.encodeToString(BoundAccountCache(42, old.credentialKey, playlist)))
            assertEquals(64L, repo.getUserPlaylist(offline).toList().single().value.playlist.single().id)
            assertTrue(repo.getUserPlaylist(NcmAccountRequest(replacement, networkAllowed = { false }) { true }).toList().isEmpty())
            repo.clearAccountScopedCaches()
            assertNull(db.cachedUserPlaylistQueries.selectByUid(42).executeAsOneOrNull())
        }
    }

    @Test
    fun accountSwitchDuringPlaylistFetchDropsTheLateNetworkResultAndWrite() = runTest {
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var active = old
        withMockNcmRepository({ request ->
            assertEquals(old.cookie, request.attributes[NcmCredentialCookieAttribute])
            assertTrue(request.attributes[NcmAccountRequestGuard]())
            requested.complete(Unit)
            release.await()
            ncmJson(playlist)
        }) { repo, db ->
            val loading = async { repo.getUserPlaylist(NcmAccountRequest(old) { active === old }).toList() }
            requested.await()
            active = replacement
            release.complete(Unit)
            assertTrue(loading.await().isEmpty())
            assertNull(db.cachedUserPlaylistQueries.selectByUid(42).executeAsOneOrNull())
        }
    }

    @Test
    fun wrongProfileCannotReplaceMatchingBoundCache() = runTest {
        withMockNcmRepository({ ncmJson("""{"code":200,"profile":{"userId":99}}""") }) { repo, db ->
            val cached = ApiJson.encodeToString(BoundAccountCache(42, old.credentialKey, """{"code":200,"profile":{"userId":42}}"""))
            db.cachedUserDetailQueries.upsert(42, cached)
            val emission = repo.getUserDetail(NcmAccountRequest(old) { true }).toList().single()
            assertTrue(emission.isFromCache)
            assertEquals(cached, db.cachedUserDetailQueries.selectByUid(42).executeAsOne())
        }
    }

    @Test
    fun likeRechecksAfterIdentityLookupAndAlwaysUsesOriginalCredential() = runTest {
        var active = true
        var switchDuringLookup = true
        val routes = mutableListOf<String>()
        withMockNcmRepository({ request ->
            routes += request.url.encodedPath
            assertEquals(old.cookie, request.attributes[NcmCredentialCookieAttribute])
            when (routes.last()) {
                "/user/account" -> {
                    if (switchDuringLookup) active = false
                    ncmJson("""{"code":200,"account":{"id":42}}""")
                }
                "/like" -> {
                    assertTrue(request.attributes[NcmAccountRequestGuard]())
                    // Successful remote write raced an account change; its result must be ignored.
                    active = false
                    ncmJson("""{"code":200}""")
                }
                else -> error("unexpected path")
            }
        }) { repo, _ ->
            val request = NcmAccountRequest(old) { active }
            assertNull(repo.like(1, request))
            assertEquals(listOf("/user/account"), routes)
            active = true
            switchDuringLookup = false
            assertNull(repo.like(1, request))
            assertEquals(listOf("/user/account", "/user/account", "/like"), routes)
            assertFalse(active)
        }
    }
}
