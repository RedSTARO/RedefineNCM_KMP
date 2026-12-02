package com.leejlredstar.redefinencm.kmp.smtc

/** WinRT tokens are opaque, including zero. A failed cleanup must not skip later releases. */
internal fun closeSmtcRegistration(
    token: Long,
    remove: (Long) -> Unit,
    disable: () -> Unit,
    releaseHandler: () -> Unit,
    releaseControls: () -> Unit,
    uninitialize: () -> Unit,
) {
    var firstFailure: Throwable? = null
    listOf({ remove(token) }, disable, releaseHandler, releaseControls, uninitialize).forEach { cleanup ->
        runCatching(cleanup).exceptionOrNull()?.let { error ->
            val first = firstFailure
            if (first == null) firstFailure = error else if (error !== first) first.addSuppressed(error)
        }
    }
    firstFailure?.let { throw it }
}
