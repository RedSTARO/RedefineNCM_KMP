package com.leejlredstar.redefinencm.kmp.data.auth

import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * What the login page offers every login method: a scope that ends when the page does, the
 * provider's persistence, and a way to say the page's job is done.
 *
 * Methods and their presenters never touch settings or navigation themselves. A method that did
 * would have to know which provider's change rules apply on a write, and that is the host's
 * knowledge, held in the provider's [ProviderCredentialSlot].
 */
interface LoginHost {
    val provider: MusicProviderId

    /** Main-dispatched; cancelled when the page is left. Flows launch their work here. */
    val scope: CoroutineScope

    /** The credential stored for [provider] right now, empty when signed out. */
    val storedCredential: StateFlow<String>

    /** Whether [storedCredential] is non-empty. */
    val signedIn: StateFlow<Boolean>

    val attempts: LoginAttempts

    /** Captures address/enablement before a challenge; null means the method cannot start. */
    suspend fun captureCommitGuard(): (() -> Boolean)? = { true }

    /** False means an obsolete attempt did not commit. An empty credential signs out. */
    suspend fun persist(credential: String, allowed: () -> Boolean): Result<Boolean>

    /** A method finished signing in; the page closes shortly after. */
    fun onSignedIn(attempt: LoginAttempt)
}

/** One authority for all QR, SMS and paste operations on the page. Called on its dispatcher. */
class LoginAttempts(private val onNewIntent: () -> Unit = {}) {
    private val current = MutableStateFlow<LoginAttempt?>(null)

    fun begin(onSuperseded: () -> Unit = {}): LoginAttempt {
        val attempt = LoginAttempt(this, onSuperseded)
        onNewIntent()
        current.getAndUpdate { attempt }?.onSuperseded?.invoke()
        return attempt
    }

    fun invalidate() {
        current.getAndUpdate { null }?.onSuperseded?.invoke()
    }

    internal fun isCurrent(attempt: LoginAttempt): Boolean = current.value === attempt

    internal fun cancel(attempt: LoginAttempt) {
        if (current.compareAndSet(attempt, null)) attempt.onSuperseded()
    }
}

/** Prevents a challenge request from leaving after its page or configured account has changed. */
internal class LoginRequestGuard(private val allowed: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LoginRequestGuard> {
        suspend fun checkCurrent() {
            check(currentCoroutineContext()[Key]?.allowed?.invoke() != false) { "Login attempt changed" }
        }
    }
}

class LoginAttempt internal constructor(
    private val owner: LoginAttempts,
    internal val onSuperseded: () -> Unit,
) {
    val isCurrent: Boolean get() = owner.isCurrent(this)
    internal fun cancel() = owner.cancel(this)
}
