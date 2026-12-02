package com.leejlredstar.redefinencm.kmp.data.auth

import com.leejlredstar.redefinencm.kmp.data.api.QQMusicApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Renews only the signed-in account and gateway that initiated the operation. */
class QQCredentialRenewer(
    private val api: () -> QQMusicApi,
    private val slot: ProviderCredentialSlot,
    private val budgetMillis: Long = DefaultBudgetMillis,
) {
    private val lock = Mutex()
    private var checked: QQGatewaySession? = null
    private var refused: QQGatewaySession? = null

    suspend fun ensureFresh() {
        withTimeoutOrNull(budgetMillis) {
            lock.withLock {
                val initial = api().session() ?: return@withLock
                if (checked?.matches(initial) == true || refused?.matches(initial) == true ||
                    QQCredential.parse(initial.credential)?.canRefresh != true) return@withLock
                when (api().credentialExpired(initial)) {
                    false -> checked = initial
                    true -> renew(initial)
                    null -> Unit // No definitive answer; a later call can try again.
                }
                Unit
            }
        }
    }

    internal suspend fun renewAfterRejection(initial: QQGatewaySession): QQGatewaySession? =
        withTimeoutOrNull(budgetMillis) {
            lock.withLock {
                val current = api().session()?.takeIf { it.sameContext(initial) } ?: return@withLock null
                val previous = QQCredential.parse(initial.credential) ?: return@withLock null
                val account = QQCredential.parse(current.credential) ?: return@withLock null
                if (account.musicId != previous.musicId) return@withLock null
                if (!current.matches(initial)) return@withLock current // Another renewal won.
                if (refused?.matches(initial) == true || !account.canRefresh) return@withLock null
                renew(initial)
            }
        }

    private suspend fun renew(expected: QQGatewaySession): QQGatewaySession? {
        val previous = QQCredential.parse(expected.credential) ?: return null
        val response = api().refresh(expected)
        val account = response.credential?.let(QQCredential::fromGateway)
        if (response.refused || (account != null && (!account.isSignedIn || account.musicId != previous.musicId))) {
            refused = expected
            return null
        }
        val renewed = account?.let { it.copy(encryptUin = it.encryptUin.ifBlank { previous.encryptUin }) }
            ?.toCookieHeader() ?: return null
        if (renewed == expected.credential) {
            refused = expected
            return null
        }
        if (api().session()?.matches(expected) != true) return null
        val written = if (slot is QQCredentialSlot) slot.replaceGatewayCredential(expected, renewed)
            else slot.replace(expected.credential, renewed)
        if (!written.getOrDefault(false)) return null
        return QQGatewaySession(expected.root, renewed, expected.generation).also { checked = it }
    }

    companion object {
        const val DefaultBudgetMillis = 8_000L
    }
}
