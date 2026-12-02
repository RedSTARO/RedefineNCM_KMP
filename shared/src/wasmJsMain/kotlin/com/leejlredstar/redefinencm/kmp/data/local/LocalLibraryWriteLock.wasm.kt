@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.leejlredstar.redefinencm.kmp.data.local

import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resumeWithException
import kotlin.js.JsAny

internal actual suspend fun <T> withLocalLibraryWriteLock(block: suspend () -> T): T {
    val release = suspendCancellableCoroutine<JsAny> { continuation ->
        val request = requestLocalLibraryLock(
            acquired = { unlock ->
                // The lock request may finish just as the caller is cancelled. Either the
                // coroutine owns the lease or this callback releases it, never neither.
                if (!continuation.isActive) releaseLocalLibraryLock(unlock)
                else continuation.resume(unlock, onCancellation = { _, lease, _ -> releaseLocalLibraryLock(lease) })
            },
            unavailable = {
                if (continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException(strings.localPlaylistsWriteLockUnavailable))
                }
            },
        )
        request?.let { pending -> continuation.invokeOnCancellation { cancelLocalLibraryLockRequest(pending) } }
    }
    try {
        currentCoroutineContext().ensureActive()
        return block()
    } finally {
        releaseLocalLibraryLock(release)
    }
}

private fun releaseLocalLibraryLock(lease: JsAny): Unit = js("lease()")
private fun cancelLocalLibraryLockRequest(request: JsAny): Unit = js("request.abort()")

/** The promise returned to Web Locks stays pending until the Kotlin RMW has completed. */
private fun requestLocalLibraryLock(acquired: (JsAny) -> Unit, unavailable: () -> Unit): JsAny? = js(
    """{
        const locks = globalThis.navigator?.locks;
        if (!locks) { unavailable(); return null; }
        try {
            const request = new AbortController();
            locks.request("redefinencm.db.LocalLibrary:0", { signal: request.signal }, () =>
                new Promise(resolve => acquired(() => resolve()))).catch(() => {
                    if (!request.signal.aborted) unavailable();
                });
            return request;
        } catch (_) { unavailable(); return null; }
    }""",
)
