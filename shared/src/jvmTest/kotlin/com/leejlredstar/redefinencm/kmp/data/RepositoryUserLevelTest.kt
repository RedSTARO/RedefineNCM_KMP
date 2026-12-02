package com.leejlredstar.redefinencm.kmp.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.leejlredstar.redefinencm.kmp.data.api.NCMApi
import com.leejlredstar.redefinencm.kmp.data.api.ApiJson
import com.leejlredstar.redefinencm.kmp.data.db.AppDatabase
import com.leejlredstar.redefinencm.kmp.test.testHttpClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RepositoryUserLevelTest {
    private val account = NcmAccountRequest(NcmAccountBinding(42, "MUSIC_U=mock")) { true }
    private fun bound(payload: String) = ApiJson.encodeToString(BoundAccountCache(42, account.credentialKey, payload))
    private fun payload(row: String) = ApiJson.decodeFromString<BoundAccountCache>(row).payload
    @Test
    fun cachedLevelIsEmittedBeforeValidatedNetworkLevelAndCacheIsReplaced() = runBlocking {
        val requestCount = AtomicInteger()
        val server = responseServer(
            response = levelResponse(userId = 42, progress = 0.75, nowPlayCount = 75),
            requestCount = requestCount,
        )
        val client = testHttpClient(server.address.port)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        AppDatabase.Schema.create(driver)
        val database = AppDatabase(driver)
        database.cachedUserLevelQueries.upsert(
            42,
            bound(levelResponse(userId = 42, progress = 0.25, nowPlayCount = 25)),
        )
        val repository = Repository(NCMApi(client), database)

        try {
            val emissions = repository.getUserLevel(account).toList()

            assertEquals(2, emissions.size)
            assertEquals(CacheThenNetworkSource.CACHE, emissions[0].source)
            assertEquals(0.25, emissions[0].value.data?.progress)
            assertEquals(CacheThenNetworkSource.NETWORK, emissions[1].source)
            assertEquals(0.75, emissions[1].value.data?.progress)
            assertEquals(1, requestCount.get())
            assertTrue(
                payload(database.cachedUserLevelQueries.selectByUid(42).executeAsOne())
                    .contains("\"progress\":0.75"),
            )
        } finally {
            driver.close()
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun mismatchedCachedAndNetworkAccountsAreRejectedWithoutOverwritingCache() = runBlocking {
        val requestCount = AtomicInteger()
        val server = responseServer(
            response = levelResponse(userId = 99, progress = 0.9, nowPlayCount = 90),
            requestCount = requestCount,
        )
        val client = testHttpClient(server.address.port)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        AppDatabase.Schema.create(driver)
        val database = AppDatabase(driver)
        val invalidCached = bound(levelResponse(userId = 99, progress = 0.1, nowPlayCount = 10))
        database.cachedUserLevelQueries.upsert(42, invalidCached)
        val repository = Repository(NCMApi(client), database)

        try {
            assertEquals(emptyList(), repository.getUserLevel(account).toList())
            assertEquals(1, requestCount.get())
            assertEquals(
                invalidCached,
                database.cachedUserLevelQueries.selectByUid(42).executeAsOne(),
            )
        } finally {
            driver.close()
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun nonSuccessfulNetworkResponseIsNotEmittedOrCached() = runBlocking {
        val requestCount = AtomicInteger()
        val server = responseServer(
            response = """{"code":301,"message":null,"msg":"需要登录"}""",
            requestCount = requestCount,
        )
        val client = testHttpClient(server.address.port)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        AppDatabase.Schema.create(driver)
        val database = AppDatabase(driver)
        val repository = Repository(NCMApi(client), database)

        try {
            assertEquals(emptyList(), repository.getUserLevel(account).toList())
            assertEquals(1, requestCount.get())
            assertNull(database.cachedUserLevelQueries.selectByUid(42).executeAsOneOrNull())
        } finally {
            driver.close()
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun olderLevelResponseCannotOverwriteANewerCommittedRefresh() = runBlocking {
        val requestCount = AtomicInteger()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = executor
            createContext("/") { exchange ->
                val requestNumber = requestCount.incrementAndGet()
                if (requestNumber == 1) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
                val nowPlayCount = if (requestNumber == 1) 10 else 20
                val body = levelResponse(
                    userId = 42,
                    progress = nowPlayCount / 100.0,
                    nowPlayCount = nowPlayCount.toLong(),
                ).encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        val client = testHttpClient(server.address.port)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        AppDatabase.Schema.create(driver)
        val database = AppDatabase(driver)
        val repository = Repository(NCMApi(client), database)

        try {
            val older = async(Dispatchers.Default) { repository.getUserLevel(account).toList() }
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

            val newer = withTimeout(5_000L) { repository.refreshUserLevel(account) }
            assertEquals(20L, newer?.data?.nowPlayCount)
            releaseFirst.countDown()

            val olderEmissions = withTimeout(5_000L) { older.await() }
            assertEquals(1, olderEmissions.size)
            assertEquals(CacheThenNetworkSource.NETWORK, olderEmissions.single().source)
            assertEquals(20L, olderEmissions.single().value.data?.nowPlayCount)
            assertTrue(
                payload(database.cachedUserLevelQueries.selectByUid(42).executeAsOne())
                    .contains("\"nowPlayCount\":20"),
            )
        } finally {
            releaseFirst.countDown()
            driver.close()
            client.close()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun invalidUidFailsBeforeAnyNetworkRequest() = runBlocking {
        val requestCount = AtomicInteger()
        val server = responseServer(
            response = """{"code":301,"msg":"需要登录"}""",
            requestCount = requestCount,
        )
        val client = testHttpClient(server.address.port)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        AppDatabase.Schema.create(driver)
        val repository = Repository(NCMApi(client), AppDatabase(driver))

        try {
            assertFailsWith<IllegalArgumentException> { NcmAccountBinding(0, "MUSIC_U=mock") }
            assertFailsWith<IllegalArgumentException> { NcmAccountBinding(-1, "MUSIC_U=mock") }
            assertEquals(0, requestCount.get())
        } finally {
            driver.close()
            client.close()
            server.stop(0)
        }
    }

    private fun responseServer(response: String, requestCount: AtomicInteger): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                requestCount.incrementAndGet()
                val body = response.encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

    private fun levelResponse(userId: Long, progress: Double, nowPlayCount: Long): String =
        """
        {"code":200,"full":false,"data":{"userId":$userId,"info":"","progress":$progress,"nextPlayCount":100,"nextLoginCount":20,"nowPlayCount":$nowPlayCount,"nowLoginCount":10,"level":3}}
        """.trimIndent()
}
