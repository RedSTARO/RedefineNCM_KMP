package com.leejlredstar.redefinencm.kmp.data.api

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.util.AttributeKey
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import com.leejlredstar.redefinencm.kmp.util.redactUrlUserInfo
import com.leejlredstar.redefinencm.kmp.data.auth.LoginRequestGuard
import com.leejlredstar.redefinencm.kmp.data.auth.normalizeGatewayRoot
import com.leejlredstar.redefinencm.kmp.data.auth.serverOrigin

private val sensitiveQueryParameterPattern =
    Regex("(?i)([?&](?:audioFP|cookie|key|qrkey|token|access_token|refresh_token|password|captcha|musickey|refresh_key)=)[^&\\s]*")

internal val NcmCredentialCookieAttribute = AttributeKey<String>("NcmCredentialCookie")
internal val NcmCandidateAddressCheck = AttributeKey<Unit>("NcmCandidateAddressCheck")

internal fun redactSensitiveQueryParameters(message: String): String =
    sensitiveQueryParameterPattern.replace(redactUrlUserInfo(message)) { match ->
        "${match.groupValues[1]}<redacted>"
    }

private class SensitiveQueryRedactingLogger(private val sink: Logger) : Logger {
    override fun log(message: String) {
        sink.log(redactSensitiveQueryParameters(message))
    }
}

/**
 * Headers that carry the account. A login answer sets the session in `Set-Cookie`, so the
 * response side is as much a credential as the request's `Cookie`.
 */
internal fun isCredentialHeader(name: String): Boolean =
    name.equals(HttpHeaders.Cookie, ignoreCase = true) ||
        name.equals(HttpHeaders.SetCookie, ignoreCase = true) ||
        name.equals(HttpHeaders.Authorization, ignoreCase = true) ||
        name.equals(HttpHeaders.ProxyAuthorization, ignoreCase = true)

/**
 * Creates and configures a Ktor HttpClient for the NCM API. The engine is provided by each
 * platform (OkHttp / Darwin / CIO / Js) via [engineFactory].
 *
 * Ported from the original OkHttp interceptor logic in RetrofitInstance:
 * - sets the configurable base URL (without it, `NCMApi`'s relative paths can't resolve),
 * - injects the `realIP` query parameter on every request,
 * - injects a `timestamp` query parameter on every request (cache-buster),
 * - attaches the cleaned auth cookie as a header when present (or as the browser API's `cookie`
 *   query parameter on Web, where Fetch forbids setting the Cookie header).
 *
 * Deviation from the original: the original skipped the cookie for login paths. This client keeps
 * the existing port behavior and attaches it whenever non-empty; before login it is empty.
 *
 * The base URL is fixed at creation time (changing the server still needs a client rebuild /
 * relaunch). Normal requests read the cookie **fresh per request** via [cookieProvider]. A request
 * carrying [NcmCredentialCookieAttribute] instead uses that cleaned snapshot; playback reporting
 * uses it to prevent an account switch from changing credentials after an action was created.
 */
object HttpClientFactory {

    enum class CookieTransport {
        HEADER,
        QUERY_PARAMETER,
    }

    fun create(
        baseUrl: String,
        realIP: String,
        cookieProvider: () -> String,
        engineFactory: HttpClientEngineFactory<*>,
        cookieTransport: CookieTransport = CookieTransport.HEADER,
        logSink: Logger = Logger.DEFAULT,
        currentBaseUrl: () -> String = { baseUrl },
        trustedCookieProvider: (suspend () -> String)? = null,
    ): HttpClient {
        val normalizedBase = normalizeGatewayRoot(baseUrl)
        val baseOrigin = normalizedBase?.let(::serverOrigin)
        return HttpClient(engineFactory) {
            followRedirects = false
            install(ContentNegotiation) {
                json(ApiJson)
            }
            install(Logging) {
                // Request URLs can contain the microphone-derived audioFP. Redact it before
                // forwarding Ktor's log line to logcat/console.
                logger = SensitiveQueryRedactingLogger(logSink)
                // Browsers forbid setting Cookie headers, so the Web target sends the cookie as
                // an API query parameter. Disable request logging there or the credential would
                // be printed as part of the URL.
                // Elsewhere one line per request and per answer is enough to diagnose a server;
                // headers add nothing to that and are where the session travels.
                level = if (cookieTransport == CookieTransport.QUERY_PARAMETER) {
                    LogLevel.NONE
                } else {
                    LogLevel.INFO
                }
                // 绝不把会话 Cookie（账号凭证）打进日志：只留占位，避免凭证泄漏到 logcat/控制台。
                // 登录应答用 Set-Cookie 下发会话，所以应答头同样要遮住。这只管得住请求头和应答头：
                // 登录应答的正文里还有一份 cookie 字段，级别调到 BODY 之前必须先把它遮掉。
                sanitizeHeader(predicate = ::isCredentialHeader)
            }
            // 宽松超时：直连（不走系统代理）时 TCP 首次握手实测可达 3s+ 且有丢包重传，
            // CIO 默认 connect 超时太紧会导致零星 ConnectTimeout（如 /lyric 反复失败）。
            install(HttpTimeout) {
                connectTimeoutMillis = 20_000
                requestTimeoutMillis = 60_000
                socketTimeoutMillis = 60_000
            }
            install(createClientPlugin("NcmCookieTransport") {
                onRequest { request, _ ->
                    val requestedOrigin = request.url.build().serverOrigin()
                    val addressCheck = request.attributes.contains(NcmCandidateAddressCheck)
                    val candidateCookie = request.attributes.getOrNull(NcmCredentialCookieAttribute)
                        ?: request.url.parameters["cookie"] ?: request.headers[HttpHeaders.Cookie]
                    request.headers.remove(HttpHeaders.Cookie)
                    request.url.parameters.remove("cookie")
                    if (addressCheck) return@onRequest
                    check(baseOrigin != null && requestedOrigin == baseOrigin && serverOrigin(currentBaseUrl()) == baseOrigin) {
                        "NetEase API server origin changed"
                    }
                    // Wait for in-process credential writes to finish and check the origin again.
                    val trusted = trustedCookieProvider?.invoke() ?: cookieProvider()
                    LoginRequestGuard.checkCurrent()
                    check(serverOrigin(currentBaseUrl()) == baseOrigin) { "NetEase API server origin changed" }
                    check(request.attributes.getOrNull(NcmAccountRequestGuard)?.invoke() != false) {
                        "NetEase account binding changed"
                    }
                    if (trustedCookieProvider != null && !candidateCookie.isNullOrEmpty()) {
                        check(cleanCookie(candidateCookie) == cleanCookie(trusted)) { "NetEase account binding changed" }
                    }
                    val cleanedCookie = cleanCookie(candidateCookie ?: trusted)
                    if (cleanedCookie.isNotEmpty()) {
                        when (cookieTransport) {
                            CookieTransport.HEADER -> request.headers.append(
                                HttpHeaders.Cookie,
                                cleanedCookie,
                            )
                            CookieTransport.QUERY_PARAMETER ->
                                request.url.parameters.append("cookie", cleanedCookie)
                        }
                    }
                }
            })
            defaultRequest {
                url(normalizedBase ?: "https://invalid-ncm-settings.invalid/")
                // Treat the configured path as a directory even in legacy saved addresses
                // without a trailing slash. NCMApi uses relative endpoint paths below it.
                url.encodedPath = url.encodedPath.trimEnd('/') + "/"
                // Query-only GET/POST calls do not carry JSON bodies. A default JSON Content-Type
                // would force a fresh CORS preflight for every timestamped URL. Calls with a
                // JSON body (startplay) set their Content-Type explicitly in NCMApi.
                // defaultRequest's receiver is DefaultRequestBuilder, not HttpRequestBuilder,
                // so default query params are appended via url.parameters (merged into every request).
                url.parameters.append("realIP", realIP)
                url.parameters.append("timestamp", getTimeMillis().toString())
            }
            expectSuccess = false
        }
    }

    /**
     * Normalise a raw cookie to `name=value; name=value`.
     * Persisted login strings can contain Set-Cookie attributes; those are not cookies and must
     * not be replayed as Cookie header pairs.
     */
    internal fun cleanCookie(raw: String): String =
        raw.split(";")
            .asSequence()
            .map { it.trim() }
            .mapNotNull { part ->
                val separator = part.indexOf('=')
                if (separator <= 0) return@mapNotNull null
                val name = part.substring(0, separator).trim()
                val value = part.substring(separator + 1).trim()
                if (name.isEmpty() || name.lowercase() in setCookieAttributeNames) {
                    null
                } else {
                    "$name=$value"
                }
            }
            .joinToString("; ")

    private val setCookieAttributeNames = setOf(
        "path",
        "domain",
        "expires",
        "max-age",
        "secure",
        "httponly",
        "samesite",
        "priority",
        "partitioned",
    )
}

/**
 * Safe API call wrapper: catches exceptions and returns null, so no crash propagates to the UI.
 * Ported from the original Retrofit `safeApiCall`.
 */
suspend fun <T> safeApiCall(apiCall: suspend () -> T): T? {
    return try {
        apiCall()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Exception messages from HTTP clients can contain the complete request URL. Web sends
        // the NCM cookie as a query parameter, so logging the message could expose credentials.
        println("safeApiCall failed: ${e::class.simpleName ?: "Exception"}")
        null
    }
}
