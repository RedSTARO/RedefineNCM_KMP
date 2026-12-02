package com.leejlredstar.redefinencm.kmp.data.auth

import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/**
 * The state machine every QR login shares: issue a code, show it, poll until a terminal answer,
 * persist, tell the host. A [QrLoginMethod] supplies only the provider-specific steps.
 *
 * Compose-free so that tests can drive it and any presenter can draw it. One instance serves one
 * method on one page; [start] may be called again to issue a fresh code.
 */
class QrLoginFlow(
    private val method: QrLoginMethod,
    private val host: LoginHost,
    /** Where the network work runs; the page's own dispatcher is the Swing EDT on desktop. */
    private val networkDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val _imagePng = MutableStateFlow<ByteArray?>(null)
    val imagePng: StateFlow<ByteArray?> = _imagePng.asStateFlow()

    private val _status = MutableStateFlow(IdleStatus)
    val status: StateFlow<String> = _status.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow("")
    val error: StateFlow<String> = _error.asStateFlow()

    private val _success = MutableStateFlow(false)
    val success: StateFlow<Boolean> = _success.asStateFlow()

    // Expired is a state of its own. Changing only the status text would leave the dead code on
    // screen with a "取消" button beneath it.
    private val _expired = MutableStateFlow(false)
    val expired: StateFlow<Boolean> = _expired.asStateFlow()

    val scanHint: String get() = method.scanHint

    private var job: Job? = null

    private var attempt: LoginAttempt? = null

    /** Issues a code and polls it to a terminal answer, replacing any login attempt. */
    fun start() {
        val token = host.attempts.begin { reset() }
        attempt = token
        job = host.scope.launch {
            try {
                if (!token.isCurrent) return@launch
                val guard = host.captureCommitGuard() ?: return@launch
                if (!token.isCurrent || !guard()) return@launch
                _loading.value = true
                _error.value = ""
                _expired.value = false
                _success.value = false
                _status.value = strings.qrGenerating
                _imagePng.value = null

                val session = withContext(networkDispatcher + LoginRequestGuard { token.isCurrent && guard() }) { method.start() }
                currentCoroutineContext().ensureActive()
                if (!token.isCurrent || !guard()) return@launch
                _imagePng.value = session.imagePng
                _status.value = method.scanHint
                _loading.value = false

                // Poll until a terminal answer, bounded by the code's lifetime. Keeping issue and
                // polling in one structured job guarantees that cancel stops both.
                val result = withTimeoutOrNull(method.lifetimeMillis) {
                    // Unanswered polls in a row, for this code only; any answer ends the run.
                    var unanswered = 0
                    while (isActive) {
                        delay(method.pollIntervalMillis)
                        if (!token.isCurrent || !guard()) return@withTimeoutOrNull QrLoginPoll.Expired
                        val poll = withContext(networkDispatcher + LoginRequestGuard { token.isCurrent && guard() }) { method.poll(session) }
                        currentCoroutineContext().ensureActive()
                        if (!token.isCurrent || !guard()) return@withTimeoutOrNull QrLoginPoll.Expired
                        unanswered = if (poll == QrLoginPoll.Unanswered) unanswered + 1 else 0
                        when (poll) {
                            QrLoginPoll.Unanswered -> {
                                if (unanswered >= method.maxUnansweredPolls) {
                                    val message = strings.providerServerNoResponse(method.provider.displayName)
                                    _status.value = message
                                    _error.value = message
                                    _imagePng.value = null
                                    return@withTimeoutOrNull poll
                                }
                                _status.value = strings.waitingForServer
                            }
                            is QrLoginPoll.Waiting -> _status.value = poll.message ?: method.scanHint
                            QrLoginPoll.Scanned -> _status.value = strings.confirmLoginOnPhone
                            is QrLoginPoll.Confirmed -> return@withTimeoutOrNull poll
                            QrLoginPoll.Expired -> {
                                expire()
                                return@withTimeoutOrNull poll
                            }
                            QrLoginPoll.Refused -> {
                                _expired.value = true
                                _imagePng.value = null
                                _status.value = strings.loginCanceledOnPhone
                                return@withTimeoutOrNull poll
                            }
                            is QrLoginPoll.Failed -> {
                                _status.value = poll.message
                                _error.value = poll.message
                                _imagePng.value = null
                                return@withTimeoutOrNull poll
                            }
                        }
                    }
                    QrLoginPoll.Expired
                }
                if (!token.isCurrent) return@launch
                if (result == null || result == QrLoginPoll.Expired) expire()
                if (result is QrLoginPoll.Confirmed) {
                    // The network code's deadline cannot cancel an admitted durable write.
                    _imagePng.value = null
                    _loading.value = true
                    host.persist(result.credential) { token.isCurrent && guard() }
                        .also { currentCoroutineContext().ensureActive() }
                        .onSuccess { committed ->
                            if (committed && token.isCurrent) {
                                _status.value = strings.signInSucceeded
                                _success.value = true
                                host.onSignedIn(token)
                            }
                        }
                        .onFailure {
                            if (token.isCurrent) {
                                _status.value = strings.loginStateSaveFailed
                                _error.value = strings.credentialSaveFailed
                            }
                        }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LoginMethodException) {
                if (token.isCurrent) {
                    _status.value = strings.qrGenerateFailed
                    _error.value = e.message ?: strings.unknownError
                    _imagePng.value = null
                }
            } catch (e: Exception) {
                if (token.isCurrent) {
                    _status.value = strings.networkError
                    // HTTP exceptions may quote the complete Cookie header or QR request URL.
                    _error.value = strings.networkError
                    _imagePng.value = null
                }
            } finally {
                if (token.isCurrent) _loading.value = false
            }
        }
    }

    /** Stops the run in progress and clears the screen state back to idle. */
    fun cancel() {
        attempt?.cancel()
        reset()
    }

    private fun reset() {
        attempt = null
        job?.cancel()
        job = null
        _imagePng.value = null
        _status.value = IdleStatus
        _expired.value = false
        _loading.value = false
        _error.value = ""
        _success.value = false
    }

    private fun expire() {
        _expired.value = true
        _status.value = strings.qrExpired
    }

    private companion object {
        val IdleStatus: String get() = strings.tapToGenerateQr
    }
}
