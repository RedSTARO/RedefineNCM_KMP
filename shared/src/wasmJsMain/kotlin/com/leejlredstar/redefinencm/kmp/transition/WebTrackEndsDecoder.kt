@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.data.api.secureNeteaseCdnUrl
import com.leejlredstar.redefinencm.kmp.util.WEB_DOWNLOAD_URI_PREFIX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.withContext
import org.khronos.webgl.Float32Array
import org.khronos.webgl.get
import kotlin.js.Promise
import kotlin.js.JsAny

/** Browser decoding is whole-file, so reject unaffordable inputs before calling decodeAudioData. */
internal class WebTrackEndsDecoder : TrackEndsDecoder {
    override suspend fun decode(url: String, sectionMs: Long, knownDurationMs: Long): DecodedTrackEnds? {
        if (knownDurationMs > MAX_DURATION_MS || sectionMs <= 0L) return null
        val rate = BeatModelFeatures.SAMPLE_RATE_HZ
        val operation = fetchAndDecodeEnds(
            secureNeteaseCdnUrl(url), WEB_DOWNLOAD_URI_PREFIX, rate,
            (minOf(sectionMs, TrackAnalysis.SECTION_MS) * rate / 1_000L).toInt(), MAX_DURATION_MS.toInt(),
        )
        val decoded = try {
            operation.result.await()
        } catch (cancelled: CancellationException) {
            operation.cancel()
            // Fetch can be aborted; decodeAudioData cannot. Keep the analysis slot until its
            // native work settles, so repeated skips cannot exceed the shared concurrency cap.
            withContext(NonCancellable) {
                try { operation.result.await() } catch (_: Throwable) { }
            }
            throw cancelled
        } catch (_: Throwable) {
            println("WebTrackEndsDecoder: audio unavailable within the browser analysis budget")
            return null
        }
        if (decoded.head.length == 0) return null
        val head = AnalysisWindow(0L, FloatArray(decoded.head.length) { decoded.head[it] })
        val tail = if (decoded.tailStartMs <= 0) {
            head
        } else {
            AnalysisWindow(decoded.tailStartMs.toLong(), FloatArray(decoded.tail.length) { decoded.tail[it] })
        }
        return DecodedTrackEnds(decoded.durationMs.toLong(), head, tail)
    }
}

private const val MAX_DURATION_MS = 480_000L

@JsFun(
    """(url, opfsPrefix, rate, sectionFrames, maxDurationMs) => {
      const controller = new AbortController();
      const signal = controller.signal;
      const byteLimit = 24 * 1024 * 1024;
      const checkCancelled = () => signal.throwIfAborted();
      const budgetError = () => new Error('Audio exceeds the browser analysis budget');
      const readBlob = async () => {
        if (url.startsWith(opfsPrefix)) {
          const name = decodeURIComponent(url.slice(opfsPrefix.length));
          if (!/^[1-9][0-9]*\.[a-z0-9]{1,12}$/i.test(name)) throw new Error('Invalid OPFS audio name');
          const root = await navigator.storage.getDirectory();
          const dir = await root.getDirectoryHandle('RedefineNCM');
          const file = await (await dir.getFileHandle(name)).getFile();
          if (!file.size || file.size > byteLimit) throw budgetError();
          return file;
        }
        const response = await fetch(url, {signal, credentials: 'omit'});
        if (!response.ok) throw new Error('HTTP ' + response.status);
        // Bound the actual received bytes as well as the optional (possibly compressed) header.
        if (Number(response.headers.get('content-length')) > byteLimit || !response.body) throw budgetError();
        const reader = response.body.getReader();
        const chunks = [];
        let size = 0;
        try {
          while (true) {
            checkCancelled();
            const {value, done} = await reader.read();
            if (done) break;
            size += value.byteLength;
            if (size > byteLimit) throw budgetError();
            chunks.push(value);
          }
        } finally {
          reader.releaseLock();
        }
        if (!size) throw budgetError();
        return new Blob(chunks, {type: response.headers.get('content-type') || ''});
      };
      // Do not trust queue duration alone: inspect the actual container before decoding PCM.
      const checkDuration = blob => new Promise((resolve, reject) => {
        const probe = document.createElement('audio');
        const probeUrl = URL.createObjectURL(blob);
        const finish = error => {
          clearTimeout(timer);
          signal.removeEventListener('abort', abort);
          probe.onloadedmetadata = probe.onerror = null;
          probe.removeAttribute('src');
          probe.load();
          URL.revokeObjectURL(probeUrl);
          if (error) reject(error); else resolve();
        };
        const abort = () => finish(signal.reason);
        const timer = setTimeout(() => finish(new Error('Audio metadata timeout')), 8000);
        signal.addEventListener('abort', abort, {once:true});
        probe.onloadedmetadata = () => finish(
          Number.isFinite(probe.duration) && probe.duration > 0 && probe.duration * 1000 <= maxDurationMs
            ? null : budgetError());
        probe.onerror = () => finish(new Error('Audio metadata unavailable'));
        probe.preload = 'metadata';
        probe.src = probeUrl;
        probe.load();
      });
      const result = (async () => {
        const blob = await readBlob();
        checkCancelled();
        await checkDuration(blob);
        const buffer = await blob.arrayBuffer();
        checkCancelled();
        return new OfflineAudioContext(1, 1, rate).decodeAudioData(buffer);
      })().then(audio => {
        checkCancelled();
        const length = audio.length;
        const channels = audio.numberOfChannels;
        if (length <= 0 || length * 1000 / rate > maxDurationMs || channels < 1 || channels > 2) throw budgetError();
        const count = Math.min(length, Math.max(0, sectionFrames));
        const tailStart = length - count;
        // Only retain the two ends. A whole-track mono copy would duplicate a large AudioBuffer.
        const head = new Float32Array(count);
        const tail = tailStart === 0 ? head : new Float32Array(count);
        for (let c = 0; c < channels; c++) {
            const data = audio.getChannelData(c);
            for (let i = 0; i < count; i++) {
                head[i] += data[i] / channels;
                if (tail !== head) tail[i] += data[tailStart + i] / channels;
            }
        }
        return {head, tail, durationMs: length * 1000 / rate, tailStartMs: tailStart * 1000 / rate};
      }).finally(() => controller.abort());
      return { result, cancel: () => controller.abort() };
    }""",
)
private external fun fetchAndDecodeEnds(
    url: String, opfsPrefix: String, rate: Int, sectionFrames: Int, maxDurationMs: Int,
): WebAudioDecodeOperation

private external interface WebAudioDecodeOperation : JsAny {
    val result: Promise<WebDecodedEnds>
    fun cancel()
}

private external interface WebDecodedEnds : JsAny {
    val head: Float32Array
    val tail: Float32Array
    val durationMs: Double
    val tailStartMs: Double
}
