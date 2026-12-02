package com.leejlredstar.redefinencm.kmp.data.api

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.config
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.assertFailsWith
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerCheckPrivacyTest {
    @Test
    fun qqRejectsRedirectsAndBoundsChunkedSuccessBodies() = runBlocking {
        val seen = mutableListOf<String>()
        val engine = MockEngine { request ->
            seen += request.url.host
            when (request.url.encodedPath) {
                "/api/openapi.json" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://other.invalid/"))
                "/api/search/search_by_type" -> respond(" ".repeat(QQMusicApi.MaxResponseBytes + 1) + """{"code":0,"data":{}}""")
                else -> error("Unexpected endpoint")
            }
        }
        HttpClient(engine).use { client ->
            val api = QQMusicApi(client, baseUrl = { "http://192.168.1.2:8080/api" }, cookie = { "musicid=1; musickey=fake" })
            assertFalse(api.ping("http://192.168.1.2:8080/api"))
            assertNull(api.search("fake", 10))
            assertEquals(listOf("192.168.1.2", "192.168.1.2"), seen)
        }
    }

    @Test
    fun webNcmRefusesCrossOriginRequestsAndRedirectsAndStaleBase() = runBlocking {
        var configured = "https://source.invalid/api/"
        val urls = mutableListOf<String>()
        val factory = MockEngine.config {
            addHandler { request ->
                urls += request.url.toString()
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://other.invalid/"))
            }
        }
        val client = HttpClientFactory.create(configured, "127.0.0.1", { "MUSIC_U=fake" }, factory,
            cookieTransport = HttpClientFactory.CookieTransport.QUERY_PARAMETER,
            currentBaseUrl = { configured },
        )
        client.use {
            assertEquals(HttpStatusCode.Found, it.get("user/account").status)
            assertFailsWith<IllegalStateException> { it.get("https://other.invalid/user/account") }
            configured = "https://other.invalid/"
            assertFailsWith<IllegalStateException> { it.get("user/account") }
            assertEquals(1, urls.size)
            assertTrue(urls.single().startsWith("https://source.invalid/api/user/account?"))
        }
    }

    @Test
    fun candidateServerChecksNeverSendTheStoredCredential() = runBlocking {
        for (transport in HttpClientFactory.CookieTransport.entries) {
            val received = CopyOnWriteArrayList<Pair<String?, String>>()
            val candidate = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { request ->
                    received += request.requestHeaders.getFirst("Cookie") to request.requestURI.toString()
                    val body = """{"code":200,"data":{"version":"test"}}""".encodeToByteArray()
                    request.responseHeaders.set("Content-Type", "application/json")
                    request.sendResponseHeaders(200, body.size.toLong())
                    request.responseBody.use { it.write(body) }
                }
                start()
            }
            val client = HttpClientFactory.create(
                baseUrl = "http://127.0.0.1:${candidate.address.port}/",
                realIP = "127.0.0.1",
                cookieProvider = { "MUSIC_U=stored-session" },
                engineFactory = OkHttp,
                cookieTransport = transport,
            )
            try {
                assertEquals(200, NCMApi(client).innerVersion("http://127.0.0.1:${candidate.address.port}/inner/version/").code)
                val check = received.single()
                assertNull(check.first)
                assertFalse("cookie=" in check.second)
                assertFalse("stored-session" in check.second)

                // The anonymous check must not clear the credential for the next account call.
                client.get("/user/account").bodyAsText()
                val account = received.last()
                when (transport) {
                    HttpClientFactory.CookieTransport.HEADER -> assertEquals("MUSIC_U=stored-session", account.first)
                    HttpClientFactory.CookieTransport.QUERY_PARAMETER -> assertTrue("stored-session" in account.second)
                }
            } finally {
                client.close()
                candidate.stop(0)
            }
        }
    }
}
