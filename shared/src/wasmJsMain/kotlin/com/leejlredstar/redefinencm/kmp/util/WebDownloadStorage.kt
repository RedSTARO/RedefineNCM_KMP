@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.leejlredstar.redefinencm.kmp.util

import com.leejlredstar.redefinencm.kmp.data.api.secureNeteaseCdnUrl
import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val WEB_DOWNLOAD_URI_PREFIX = "opfs://RedefineNCM/"
private val webDownloadJson = Json { ignoreUnknownKeys = true }
private val webAudioExtensions = managedAudioExtensions.joinToString("|")

@Serializable
private data class WebStoredDownload(
    val id: String,
    val fileName: String,
    val uri: String,
    val sizeBytes: String,
    val lastModifiedEpochMillis: String,
)

internal object WebDownloadStorage {
    suspend fun download(
        item: DownloadRequestItem,
        fileName: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onReadyToPublish: () -> Boolean = { true },
    ): DownloadedSongFile = suspendCancellableCoroutine { continuation ->
        require(item.id > 0 && fileName.substringBefore('.') == item.id.toString() &&
            fileName.substringAfter('.') in managedAudioExtensions)
        val token = newWebDownloadToken()
        startWebDownload(
            token = token,
            songId = item.id.toString(),
            url = secureNeteaseCdnUrl(item.url),
            fileName = fileName,
            expectedBytes = item.expectedBytes?.toString(),
            onReadyToPublish = { continuation.isActive && onReadyToPublish() },
            onProgress = progress@{ downloaded, total ->
                if (!continuation.isActive) return@progress
                val downloadedBytes = downloaded.toLongOrNull() ?: return@progress
                onProgress(downloadedBytes, total?.toLongOrNull())
            },
            onComplete = complete@{ storedFileName, uri ->
                if (!continuation.isActive) return@complete
                continuation.resume(DownloadedSongFile(fileName = storedFileName, uri = uri))
            },
            onError = failure@{ message ->
                if (!continuation.isActive) return@failure
                continuation.resumeWithException(IllegalStateException(webStorageMessage(message)))
            },
        )
        // Register after JS installs the controller: an already cancelled caller aborts it too.
        continuation.invokeOnCancellation { cancelWebDownload(token) }
    }

    suspend fun scan(): DownloadScanResult = suspendCancellableCoroutine { continuation ->
        scanWebDownloads(
            extensions = webAudioExtensions,
            onSuccess = success@{ payload ->
                if (!continuation.isActive) return@success
                val result = runCatching {
                    webDownloadJson.decodeFromString<List<WebStoredDownload>>(payload).map { stored ->
                        DownloadedSongSnapshot(
                            id = stored.id.toLong(),
                            fileName = stored.fileName,
                            uri = stored.uri,
                            sizeBytes = stored.sizeBytes.toLongOrNull(),
                            lastModifiedEpochMillis = stored.lastModifiedEpochMillis.toLongOrNull(),
                        )
                    }
                }.fold(
                    onSuccess = { DownloadScanResult.Success(it) },
                    onFailure = { DownloadScanResult.Failure(strings.browserDownloadsUnreadable, it) },
                )
                continuation.resume(result)
            },
            onError = failure@{ message ->
                if (!continuation.isActive) return@failure
                continuation.resume(DownloadScanResult.Failure(webStorageMessage(message)))
            },
        )
    }

    suspend fun delete(songId: Long): Boolean = suspendCancellableCoroutine { continuation ->
        deleteWebDownloads(
            songId = songId.toString(),
            extensions = webAudioExtensions,
            onSuccess = success@{ deleted ->
                if (continuation.isActive) continuation.resume(deleted)
            },
            onError = failure@{ message ->
                if (continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException(webStorageMessage(message)))
                }
            },
        )
    }

    suspend fun localAudioUri(songId: Long): String? {
        DownloadedSongsCache.ensureInitialized()
        return DownloadedSongsCache.snapshot()[songId]?.uri?.takeIf { it.startsWith(WEB_DOWNLOAD_URI_PREFIX) }
    }

    /** Resolve a persisted OPFS URI into a temporary URL consumable by HTMLAudioElement. */
    suspend fun createObjectUrl(uri: String): String? {
        if (!uri.startsWith(WEB_DOWNLOAD_URI_PREFIX)) return null
        return suspendCancellableCoroutine { continuation ->
            createWebDownloadObjectUrl(
                uri = uri,
                onSuccess = success@{ objectUrl ->
                    if (!continuation.isActive) {
                        objectUrl?.let(::revokeObjectUrl)
                        return@success
                    }
                    continuation.resume(objectUrl, onCancellation = { _, url, _ ->
                        url?.let(::revokeObjectUrl)
                    })
                },
                onError = failure@{ message ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException(webStorageMessage(message)))
                    }
                },
            )
        }
    }

    fun revokeObjectUrl(url: String) {
        revokeWebObjectUrl(url)
    }

    /** Hands a stored song to the browser as a file download, which lands in its Downloads folder. */
    suspend fun export(fileName: String, downloadName: String): Unit =
        suspendCancellableCoroutine { continuation ->
            exportWebDownload(
                fileName = fileName,
                downloadName = downloadName,
                onSuccess = success@{
                    if (continuation.isActive) continuation.resume(Unit)
                },
                onError = failure@{ message ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException(webStorageMessage(message)))
                    }
                },
            )
        }
}

private fun newWebDownloadToken(): String = js(
    "crypto.randomUUID ? crypto.randomUUID() : 'download-' + Date.now() + '-' + Math.random()",
)

private fun startWebDownload(
    token: String,
    songId: String,
    url: String,
    fileName: String,
    expectedBytes: String?,
    onReadyToPublish: () -> Boolean,
    onProgress: (String, String?) -> Unit,
    onComplete: (String, String) -> Unit,
    onError: (String) -> Unit,
): Unit = js(
    """{
        const controllers = globalThis.__redefineNcmDownloadControllers ??= new Map();
        const controller = new AbortController();
        controllers.set(token, controller);
        (async () => {
            if (!globalThis.isSecureContext || !navigator.storage?.getDirectory) {
                throw new Error("redefinencm:download-needs-opfs");
            }
            navigator.storage.persist?.().catch(() => false);
            const root = await navigator.storage.getDirectory();
            const directory = await root.getDirectoryHandle("RedefineNCM", { create: true });

            // All tabs share this lock, including deletion. Never fall back to an unlocked
            // read/create/rollback transaction: the final name could then belong to another tab.
            const locks = navigator.locks;
            if (!locks?.request) throw new Error("redefinencm:download-needs-opfs");
            const lockName = "RedefineNCM:download:" + songId;
            const withLock = (action) => locks.request(lockName, {signal: controller.signal}, action);
            const ensureActive = () => {
                if (controller.signal.aborted) throw new Error("redefinencm:download-cancelled");
            };
            const claim = () => {
                ensureActive();
                if (!onReadyToPublish()) throw new Error("redefinencm:download-cancelled");
            };
            const expected = expectedBytes && Number(expectedBytes) > 0 ? Number(expectedBytes) : null;
            const publishedUri = "opfs://RedefineNCM/" + encodeURIComponent(fileName);
            const readFinal = async () => {
                try { return await (await directory.getFileHandle(fileName)).getFile(); }
                catch (error) { if (error?.name === "NotFoundError") return null; throw error; }
            };
            const reusable = file => file?.size > 0 && (expected === null || file.size === expected);
            const existing = await withLock(async () => {
                const file = await readFinal();
                if (!reusable(file)) return null;
                claim();
                return file;
            });
            if (existing) {
                onProgress(existing.size.toString(), existing.size.toString());
                onComplete(fileName, publishedUri);
                return;
            }

            ensureActive();
            const partialName = "." + fileName + "." + token + ".part";
            const partialHandle = await directory.getFileHandle(partialName, { create: true });
            let writable = null;
            try {
                ensureActive();
                const response = await fetch(url, { signal: controller.signal, credentials: "omit" });
                if (response.status !== 200) throw new Error("redefinencm:http:" + response.status);
                const headerLength = response.headers.get("content-length");
                const total = headerLength && Number(headerLength) > 0
                    ? headerLength
                    : (expectedBytes || null);
                writable = await partialHandle.createWritable();
                let downloaded = 0;
                onProgress("0", total);
                if (response.body) {
                    const reader = response.body.getReader();
                    while (true) {
                        const { done, value } = await reader.read();
                        if (done) break;
                        ensureActive();
                        await writable.write(value);
                        downloaded += value.byteLength;
                        onProgress(downloaded.toString(), total);
                    }
                } else {
                    const bytes = await response.arrayBuffer();
                    await writable.write(bytes);
                    downloaded = bytes.byteLength;
                    onProgress(downloaded.toString(), total);
                }
                if (downloaded === 0) throw new Error("redefinencm:download-empty");
                // Fetch decodes content encodings; only an identity Content-Length counts
                // the bytes written here. The API size is a progress hint, never proof.
                const encoding = response.headers.get("content-encoding");
                const encodingKnown = response.type !== "cors" || encoding !== null;
                if (encodingKnown && (!encoding || encoding.toLowerCase() === "identity") && headerLength !== null &&
                    Number(headerLength) >= 0 && downloaded !== Number(headerLength)) {
                    throw new Error("redefinencm:download-incomplete:" + downloaded + ":" + headerLength);
                }
                await writable.close();
                writable = null;

                const completedPart = await partialHandle.getFile();
                onProgress(completedPart.size.toString(), completedPart.size.toString());
                const publishedBytes = await withLock(async () => {
                    const current = await readFinal();
                    claim();
                    // A newer tab may have published while this tab fetched. Reuse identical
                    // expected length without replacing it. Otherwise preserve it until close.
                    if (reusable(current)) return current.size;
                    let created = false;
                    let finalWriter = null;
                    try {
                        const finalHandle = await directory.getFileHandle(fileName, { create: true });
                        created = current === null;
                        ensureActive();
                        finalWriter = await finalHandle.createWritable();
                        await finalWriter.write(completedPart);
                        ensureActive();
                        // Once close starts it may commit even if the caller cancels: it is then
                        // published, not rollback material. A later operation gets the lock next.
                        await finalWriter.close();
                    } catch (error) {
                        if (finalWriter) await finalWriter.abort().catch(() => {});
                        if (created) await directory.removeEntry(fileName).catch(() => {});
                        throw error;
                    }
                    return completedPart.size;
                });
                onProgress(publishedBytes.toString(), total || publishedBytes.toString());
                onComplete(fileName, publishedUri);
            } finally {
                controller.abort(); // cancels a still-open response on write/quota failures
                if (writable) await writable.abort().catch(() => {});
                await directory.removeEntry(partialName).catch(() => {});
            }
        })().catch(error => {
            const message = error?.name === "AbortError"
                ? "redefinencm:download-cancelled"
                : ((error instanceof TypeError && /createWritable/.test(error?.message || "")) ? "redefinencm:download-needs-opfs" : error?.name === "QuotaExceededError" ? "redefinencm:storage-full" : (error?.name === "SecurityError" || error?.name === "NotAllowedError") ? "redefinencm:storage-denied" : (error instanceof TypeError && /fetch|network|load failed/i.test(error?.message || "")) ? "redefinencm:network-failed" : (error?.message || String(error)));
            onError(message);
        }).finally(() => controllers.delete(token));
    }""",
)

private fun cancelWebDownload(token: String): Unit = js(
    "globalThis.__redefineNcmDownloadControllers?.get(token)?.abort()",
)

private fun scanWebDownloads(
    extensions: String,
    onSuccess: (String) -> Unit,
    onError: (String) -> Unit,
): Unit = js(
    """{
        (async () => {
            if (!globalThis.isSecureContext || !navigator.storage?.getDirectory) {
                throw new Error("redefinencm:download-needs-opfs");
            }
            const root = await navigator.storage.getDirectory();
            let directory;
            try {
                directory = await root.getDirectoryHandle("RedefineNCM");
            } catch (error) {
                if (error?.name === "NotFoundError") {
                    onSuccess("[]");
                    return;
                }
                throw error;
            }
            const files = [];
            const audioPattern = new RegExp("^([1-9][0-9]{0,18})\\.(?:" + extensions + ")$", "i");
            for await (const [name, handle] of directory.entries()) {
                const match = handle.kind === "file" && audioPattern.exec(name);
                if (!match || BigInt(match[1]) > 9223372036854775807n) continue;
                let file;
                try {
                    file = await handle.getFile();
                } catch (error) {
                    if (error?.name === "NotFoundError") continue;
                    throw error;
                }
                // An empty file is not a song: the final file is created before it is written,
                // so a tab closed in between leaves one, and a later download must replace it.
                if (file.size === 0) continue;
                files.push({
                    id: match[1],
                    fileName: name,
                    uri: "opfs://RedefineNCM/" + encodeURIComponent(name),
                    sizeBytes: file.size.toString(),
                    lastModifiedEpochMillis: file.lastModified.toString(),
                });
            }
            files.sort((left, right) => left.id.length - right.id.length || left.id.localeCompare(right.id) || left.fileName.localeCompare(right.fileName));
            onSuccess(JSON.stringify(files));
        })().catch(error => onError(((error instanceof TypeError && /createWritable/.test(error?.message || "")) ? "redefinencm:download-needs-opfs" : error?.name === "QuotaExceededError" ? "redefinencm:storage-full" : (error?.name === "SecurityError" || error?.name === "NotAllowedError") ? "redefinencm:storage-denied" : (error instanceof TypeError && /fetch|network|load failed/i.test(error?.message || "")) ? "redefinencm:network-failed" : (error?.message || String(error)))));
    }""",
)

private fun deleteWebDownloads(
    songId: String,
    extensions: String,
    onSuccess: (Boolean) -> Unit,
    onError: (String) -> Unit,
): Unit = js(
    """{
        (async () => {
            if (!globalThis.isSecureContext || !navigator.storage?.getDirectory) {
                throw new Error("redefinencm:download-needs-opfs");
            }
            const root = await navigator.storage.getDirectory();
            let directory;
            try {
                directory = await root.getDirectoryHandle("RedefineNCM");
            } catch (error) {
                if (error?.name === "NotFoundError") {
                    onSuccess(false);
                    return;
                }
                throw error;
            }
            const locks = navigator.locks;
            if (!locks?.request) throw new Error("redefinencm:download-needs-opfs");
            const deleted = await locks.request("RedefineNCM:download:" + songId, async () => {
                const audioPattern = new RegExp("^" + songId + "\\.(?:" + extensions + ")$", "i");
                let removed = false;
                for await (const [name, handle] of directory.entries()) {
                    if (handle.kind !== "file" || !audioPattern.test(name)) continue;
                    try { await directory.removeEntry(name); removed = true; }
                    catch (error) { if (error?.name !== "NotFoundError") throw error; }
                }
                return removed;
            });
            onSuccess(deleted);
        })().catch(error => onError(((error instanceof TypeError && /createWritable/.test(error?.message || "")) ? "redefinencm:download-needs-opfs" : error?.name === "QuotaExceededError" ? "redefinencm:storage-full" : (error?.name === "SecurityError" || error?.name === "NotAllowedError") ? "redefinencm:storage-denied" : (error instanceof TypeError && /fetch|network|load failed/i.test(error?.message || "")) ? "redefinencm:network-failed" : (error?.message || String(error)))));
    }""",
)

private fun createWebDownloadObjectUrl(
    uri: String,
    onSuccess: (String?) -> Unit,
    onError: (String) -> Unit,
): Unit = js(
    """{
        (async () => {
            const prefix = "opfs://RedefineNCM/";
            if (!uri.startsWith(prefix)) {
                onSuccess(null);
                return;
            }
            const fileName = decodeURIComponent(uri.slice(prefix.length));
            if (!fileName || fileName.includes("/") || fileName.includes("\\")) {
                throw new Error("redefinencm:invalid-download-uri");
            }
            const root = await navigator.storage.getDirectory();
            const directory = await root.getDirectoryHandle("RedefineNCM");
            const handle = await directory.getFileHandle(fileName);
            const file = await handle.getFile();
            onSuccess(file.size ? URL.createObjectURL(file) : null);
        })().catch(error => error?.name === "NotFoundError" ? onSuccess(null) : onError(((error instanceof TypeError && /createWritable/.test(error?.message || "")) ? "redefinencm:download-needs-opfs" : error?.name === "QuotaExceededError" ? "redefinencm:storage-full" : (error?.name === "SecurityError" || error?.name === "NotAllowedError") ? "redefinencm:storage-denied" : (error instanceof TypeError && /fetch|network|load failed/i.test(error?.message || "")) ? "redefinencm:network-failed" : (error?.message || String(error)))));
    }""",
)

private fun revokeWebObjectUrl(url: String): Unit = js("URL.revokeObjectURL(url)")

private fun exportWebDownload(
    fileName: String,
    downloadName: String,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
): Unit = js(
    """{
        (async () => {
            if (!fileName || fileName.includes("/") || fileName.includes("\\")) {
                throw new Error("redefinencm:invalid-file-name");
            }
            const root = await navigator.storage.getDirectory();
            const directory = await root.getDirectoryHandle("RedefineNCM");
            const file = await (await directory.getFileHandle(fileName)).getFile();
            const url = URL.createObjectURL(file);
            const anchor = document.createElement("a");
            anchor.href = url;
            anchor.download = downloadName;
            anchor.style.display = "none";
            document.body.appendChild(anchor);
            anchor.click();
            anchor.remove();
            // The browser reads the file after the click returns; a song is large enough that
            // releasing the URL at once can cut the save short, so it is kept for a minute.
            setTimeout(() => URL.revokeObjectURL(url), 60000);
            onSuccess();
        })().catch(error => onError(
            error?.name === "NotFoundError"
                ? "redefinencm:file-missing"
                : (error?.message || String(error))
        ));
    }""",
)
