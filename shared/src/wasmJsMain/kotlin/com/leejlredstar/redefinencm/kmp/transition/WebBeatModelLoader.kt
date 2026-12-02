@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.withContext
import org.khronos.webgl.Float32Array
import org.khronos.webgl.get
import org.khronos.webgl.set
import kotlin.js.JsAny
import kotlin.js.JsException
import kotlin.js.Promise
import kotlin.js.thrownValue
import kotlin.js.unsafeCast

/**
 * The beat model in the browser, through ONNX Runtime Web, on an NPU or a GPU and never the CPU.
 *
 * WebNN reaches a neural accelerator where the browser exposes one and falls back to the GPU on
 * request; WebGPU reaches the GPU everywhere it is enabled. Each is tried with ONNX Runtime's CPU
 * fallback disabled, so a session that would run part of the model in WebAssembly on the CPU is
 * refused instead of created. ONNX Runtime Web is imported dynamically, so its JavaScript and its
 * WebAssembly are fetched only when smart transitions first need the model.
 */
internal class WebBeatModelLoader : BeatModelLoader {
    override suspend fun load(): BeatModelAvailability {
        if (!hasWebNn() && !hasWebGpu()) {
            return BeatModelAvailability.Unavailable(strings.browserNoWebNnOrWebGpu)
        }
        if (browserIsOffline()) {
            return BeatModelAvailability.Unavailable(strings.beatModelDownloadFailed(strings.networkError), retryable = true)
        }
        val ort = try {
            importOnnxRuntimeWeb().await<JsAny>()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return BeatModelAvailability.Unavailable(strings.onnxWebLoadFailed(failure.jsMessage()), retryable = true)
        }
        val download = fetchModel(MODEL_URL)
        val model = try {
            download.result.await()
        } catch (cancelled: CancellationException) {
            download.cancel()
            throw cancelled
        } catch (failure: Throwable) {
            return BeatModelAvailability.Unavailable(strings.beatModelDownloadFailed(failure.jsMessage()), retryable = true)
        }
        val failures = mutableListOf<String>()
        val attempts = buildList {
            if (hasWebNn()) {
                add(Attempt("webnn", "npu", InferenceAccelerator.NPU, "WebNN"))
                add(Attempt("webnn", "gpu", InferenceAccelerator.GPU, "WebNN"))
            }
            if (hasWebGpu()) add(Attempt("webgpu", "", InferenceAccelerator.GPU, "WebGPU"))
        }
        if (attempts.isEmpty()) {
            return BeatModelAvailability.Unavailable(strings.browserNoWebNnOrWebGpu)
        }
        for (attempt in attempts) {
            val creating = createSession(ort, model, attempt.provider, attempt.deviceType)
            val session = try {
                creating.await<JsAny>()
            } catch (cancelled: CancellationException) {
                // Session creation cannot be aborted: release any session it eventually creates.
                withContext(NonCancellable) {
                    // Keep the shared load slot until the native allocation is settled, too.
                    runCatching { creating.await<JsAny>() }.getOrNull()?.let(::releaseSession)
                }
                throw cancelled
            } catch (failure: Throwable) {
                failures += strings.labelValue(attempt.label, failure.jsMessage())
                continue
            }
            val beatModel = WebBeatActivationModel(ort, session, attempt.accelerator, attempt.label)
            try {
                // A session that compiles can still fail its first run; find out now.
                beatModel.infer(FloatArray(BEAT_MODEL_CHUNK_FRAMES * BeatModelFeatures.MEL_BINS))
            } catch (cancelled: CancellationException) {
                beatModel.close()
                throw cancelled
            } catch (failure: Throwable) {
                failures += strings.labelValue(attempt.label, failure.jsMessage())
                beatModel.close()
                continue
            }
            return BeatModelAvailability.Ready(beatModel)
        }
        return BeatModelAvailability.Unavailable(
            strings.browserBeatModelDevicesFailed(failures.joinToString(strings.clauseSeparator)),
        )
    }

    private class Attempt(
        val provider: String,
        val deviceType: String,
        val accelerator: InferenceAccelerator,
        val label: String,
    )

    private companion object {
        const val MODEL_URL = "automix/beat_this_small0_t750.onnx"
    }
}

private class WebBeatActivationModel(
    private val ort: JsAny,
    private val session: JsAny,
    override val accelerator: InferenceAccelerator,
    override val deviceLabel: String,
) : BeatActivationModel {
    override suspend fun infer(spectrogram: FloatArray): FloatArray {
        val input = Float32Array(spectrogram.size)
        for (i in spectrogram.indices) input[i] = spectrogram[i]
        val inference = runSession(ort, session, input)
        val output = try {
            inference.await<Float32Array>()
        } catch (cancelled: CancellationException) {
            // Native inference cannot be aborted. Keep the model lock until the GPU work settles.
            withContext(NonCancellable) { runCatching { inference.await<Float32Array>() } }
            throw cancelled
        }
        return FloatArray(output.length) { output[it] }.also(::validateBeatLogits)
    }

    override fun close() {
        releaseSession(session)
    }
}

private fun Throwable.jsMessage(): String =
    ((this as? JsException)?.thrownValue?.unsafeCast<JsError>()?.message)
        ?: message
        ?: this::class.simpleName.orEmpty()

private external interface JsError : JsAny {
    val message: String?
}

@JsFun("() => import('onnxruntime-web')")
private external fun importOnnxRuntimeWeb(): Promise<JsAny>

@JsFun(
    """(url) => {
        const controller = new AbortController();
        const limit = 16 * 1024 * 1024;
        const result = (async () => {
            const response = await fetch(url, {signal: controller.signal, credentials: 'omit'});
            if (!response.ok) throw new Error('HTTP ' + response.status);
            if (Number(response.headers.get('content-length')) > limit || !response.body) throw new Error('Model size');
            const reader = response.body.getReader();
            const chunks = [];
            let size = 0;
            try {
                while (true) {
                    const {done, value} = await reader.read();
                    if (done) break;
                    size += value.byteLength;
                    if (size > limit) throw new Error('Model size');
                    chunks.push(value);
                }
            } finally { reader.releaseLock(); }
            if (!size) throw new Error('Empty model');
            const buffer = new Uint8Array(size);
            let offset = 0;
            for (const chunk of chunks) { buffer.set(chunk, offset); offset += chunk.byteLength; }
            return buffer;
        })().finally(() => controller.abort());
        return {result, cancel: () => controller.abort()};
    }""",
)
private external fun fetchModel(url: String): WebModelDownload

private external interface WebModelDownload : JsAny {
    val result: Promise<JsAny>
    fun cancel()
}

@JsFun("() => typeof navigator !== 'undefined' && navigator.onLine === false")
private external fun browserIsOffline(): Boolean

@JsFun("() => typeof navigator !== 'undefined' && 'ml' in navigator")
private external fun hasWebNn(): Boolean

@JsFun("() => typeof navigator !== 'undefined' && 'gpu' in navigator")
private external fun hasWebGpu(): Boolean

@JsFun(
    """(ort, model, provider, deviceType) => ort.InferenceSession.create(model, {
        executionProviders: [deviceType ? { name: provider, deviceType: deviceType } : provider],
        graphOptimizationLevel: 'all',
        extra: { session: { disable_cpu_ep_fallback: '1' } },
    })""",
)
private external fun createSession(ort: JsAny, model: JsAny, provider: String, deviceType: String): Promise<JsAny>

@JsFun(
    """async (ort, session, input) => {
        const spectrogram = new ort.Tensor('float32', input, [1, 750, 128]);
        let result;
        try {
            result = await session.run({spectrogram});
            const logits = result.logits;
            const dims = logits?.dims;
            if (logits?.type !== 'float32' || dims?.length !== 3 || dims[0] !== 1 || dims[1] !== 750 || dims[2] !== 2) {
                throw new Error('Invalid beat model output type/shape');
            }
            return new Float32Array(logits.data);
        } finally {
            spectrogram.dispose?.();
            if (result) for (const tensor of Object.values(result)) tensor.dispose?.();
        }
    }""",
)
private external fun runSession(ort: JsAny, session: JsAny, input: Float32Array): Promise<Float32Array>

@JsFun("(session) => { try { session.release(); } catch (_) {} }")
private external fun releaseSession(session: JsAny)
