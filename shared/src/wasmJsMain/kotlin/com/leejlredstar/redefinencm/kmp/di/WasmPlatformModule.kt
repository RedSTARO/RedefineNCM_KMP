package com.leejlredstar.redefinencm.kmp.di

import com.leejlredstar.redefinencm.kmp.data.api.HttpClientFactory
import com.leejlredstar.redefinencm.kmp.data.api.ExternalHttpClientFactory
import com.leejlredstar.redefinencm.kmp.data.db.DatabaseDriverFactory
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.WebPlatformPlayer
import com.leejlredstar.redefinencm.kmp.recognition.MicrophoneRecorder
import com.leejlredstar.redefinencm.kmp.recognition.WasmMicrophoneRecorder
import com.leejlredstar.redefinencm.kmp.transition.AnalysisLocalAudio
import com.leejlredstar.redefinencm.kmp.transition.BeatModelLoader
import com.leejlredstar.redefinencm.kmp.transition.TrackEndsDecoder
import com.leejlredstar.redefinencm.kmp.transition.WebBeatModelLoader
import com.leejlredstar.redefinencm.kmp.transition.WebTrackEndsDecoder
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.WebDownloadStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.config
import io.ktor.client.engine.js.Js
import org.koin.dsl.module

// Ktor's followRedirects flag cannot control redirects which Fetch handles internally.
private val gatewayFetchEngine = Js.config {
    configureRequest {
        redirect = "error".toJsString()
        credentials = "omit".toJsString()
        referrerPolicy = "no-referrer".toJsString()
    }
}

actual fun platformModule() = module {
    // The Fetch API forbids a user-defined Cookie header. NCM API accepts the same cookie value
    // as a query parameter, so Web uses that transport and disables URL logging in the factory.
    single<HttpClient> {
        createNcmHttpClient(
            settings = get(),
            engineFactory = gatewayFetchEngine,
            cookieTransport = HttpClientFactory.CookieTransport.QUERY_PARAMETER,
            credentialSlot = get(),
        )
    }
    single { ExternalHttpClientFactory.create(Js, gatewayFetchEngine) }

    // PlatformSettings backed by localStorage
    single { PlatformSettings() }

    // SQLDelight over the synchronous browser-storage driver.
    single { DatabaseDriverFactory() }

    // Real browser audio output; overrides the common in-memory reference player.
    single<PlatformPlayer> { WebPlatformPlayer(get(), get(), get(), get()) }

    // 浏览器 getUserMedia 输入；只在 HTTPS 或 localhost 安全上下文工作。
    single<MicrophoneRecorder> { WasmMicrophoneRecorder() }

    // Smart song transitions: the beat model through ONNX Runtime Web on WebNN or WebGPU, and the
    // track ends decoded by the browser, preferring audio from OPFS.
    single { AnalysisLocalAudio(WebDownloadStorage::localAudioUri) }
    single<BeatModelLoader> { WebBeatModelLoader() }
    single<TrackEndsDecoder> { WebTrackEndsDecoder() }
}
