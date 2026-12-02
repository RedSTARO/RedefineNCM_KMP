package com.leejlredstar.redefinencm.kmp.data.auth

import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderId
import com.leejlredstar.redefinencm.kmp.data.NcmCatalogRequest
import com.leejlredstar.redefinencm.kmp.data.ncmCredentialKey
import com.leejlredstar.redefinencm.kmp.di.DEFAULT_NCM_SERVER
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Where one provider's signed-in credential lives, and what has to happen when it changes.
 *
 * Login methods produce credentials; slots persist them. The split matters because persistence is
 * provider-specific in ways a login method should not know: NetEase's cookie change has to drop
 * the cached account identity and restart account work, QQ's does not. Every login method for a
 * provider writes through its one slot, so those rules are applied once whatever the method.
 */
interface ProviderCredentialSlot {
    val provider: MusicProviderId

    suspend fun read(): String

    /**
     * Persists [credential] durably and applies the provider's change rules.
     *
     * On failure the previous value is restored before the failure is returned, so a half-written
     * credential never survives to the next request.
     */
    suspend fun write(credential: String): Result<Unit>

    /**
     * Writes [credential] only while the stored value is still [expected], atomically with respect
     * to every other write through this slot.
     *
     * Background writers use this: a key renewal that raced a sign-out or an account switch must
     * not bring the old account back. `Result.success(false)` means the stored value had moved on
     * and nothing was written.
     */
    suspend fun replace(expected: String, credential: String): Result<Boolean>

    /** Check the condition at the point a durable write can begin, not before waiting in a queue. */
    suspend fun writeIf(credential: String, allowed: () -> Boolean): Result<Boolean> =
        if (allowed()) write(credential).map { true } else Result.success(false)

    suspend fun clear(): Result<Unit> = write("")

    /**
     * The stored credential now, then after every write through this slot: a sign-in on the
     * login page, a sign-out on the accounts page, a renewal in the background. Pages follow this
     * instead of keeping their own copy.
     */
    fun credentialUpdates(): Flow<String>

    /**
     * Whether [credential] is a signed-in account for this provider. The one definition the
     * accounts page, the settings summary, the login page and the startup check all use.
     */
    fun isSignedIn(credential: String): Boolean = credential.isNotBlank()
}

/**
 * A slot persisted under one settings key.
 *
 * Writes are serialized, so the comparison in [replace] and the write that follows it cannot
 * interleave with a sign-out running on another thread.
 */
abstract class SettingsCredentialSlot(
    protected val settings: PlatformSettings,
    private val key: String,
) : ProviderCredentialSlot {
    private val writes = Mutex()

    /** Null until the stored value has been read once. */
    private val current = MutableStateFlow<String?>(null)
    internal val enabledChanges = MutableStateFlow(0L)

    @kotlin.concurrent.Volatile
    private var generation = 0L

    internal suspend fun captureLoginGuard(setting: ProviderServerSetting?, enabled: ProviderEnabledSetting?): (() -> Boolean)? =
        readWith { _, version ->
            fun active() = enabled == null || settings.getBoolean(enabled.key, enabled.default)
            if (!active()) return@readWith null
            val address = setting?.let { settings.getString(it.key, it.default) }
            val guard: () -> Boolean = {
                generation == version && active() && (setting == null || settings.getString(setting.key, setting.default) == address)
            }
            guard
        }

    // The observable value and the locked read both exclude provisional settings-cache writes.
    override suspend fun read(): String = readWith { credential, _ -> credential }

    internal suspend fun <T> readWith(block: (String, Long) -> T): T = writes.withLock {
        settings.awaitLoaded()
        block(trustedCredential(settings.getString(key, "")), generation)
    }

    /** Applies transport binding without mutating the durable preference. */
    protected open fun trustedCredential(stored: String): String = stored

    override suspend fun write(credential: String): Result<Unit> = writeIf(credential) { true }.map { Unit }

    override suspend fun writeIf(credential: String, allowed: () -> Boolean): Result<Boolean> = writes.withLock {
        settings.awaitLoaded()
        currentCoroutineContext().ensureActive()
        if (!allowed()) return@withLock Result.success(false)
        withContext(NonCancellable) { persistAndPublish(credential, newIntent = true).map { true } }
    }

    override suspend fun replace(expected: String, credential: String): Result<Boolean> =
        replaceIf(expected, credential) { true }

    internal suspend fun replaceIf(expected: String, credential: String, allowed: (Long) -> Boolean): Result<Boolean> =
        writes.withLock {
            settings.awaitLoaded()
            currentCoroutineContext().ensureActive()
            if (settings.getString(key, "") != expected || !allowed(generation)) return@withLock Result.success(false)
            withContext(NonCancellable) { persistAndPublish(credential, newIntent = false).map { true } }
        }

    private suspend fun persistAndPublish(credential: String, newIntent: Boolean): Result<Unit> =
        persist(credential).onSuccess {
            if (newIntent) generation++
            current.value = credential
        }

    /** Clear and flush the old credential *before* publishing an address with a different origin.
     * If writing the address fails, leave the old credential cleared rather than reviving it. */
    internal suspend fun saveServer(serverKey: String, default: String, address: String): Result<Unit> = writes.withLock {
        settings.awaitLoaded()
        currentCoroutineContext().ensureActive()
        val previous = settings.getString(serverKey, default)
        withContext(NonCancellable) {
            runCatching {
                if (serverOrigin(previous) != serverOrigin(address)) {
                    persistAndPublish("", newIntent = true).getOrThrow()
                }
                try {
                    settings.setString(serverKey, address)
                    settings.flush()
                } catch (failure: Exception) {
                    runCatching { settings.setString(serverKey, previous); settings.flush() }
                    throw failure
                }
                if (previous != address) generation++
            }
        }
    }

    internal suspend fun setEnabled(key: String, default: Boolean, enabled: Boolean): Result<Unit> = writes.withLock {
        settings.awaitLoaded()
        currentCoroutineContext().ensureActive()
        val previous = settings.getBoolean(key, default)
        if (previous == enabled) return@withLock Result.success(Unit)
        withContext(NonCancellable) {
            runCatching {
                try {
                    settings.setBoolean(key, enabled)
                    settings.flush()
                } catch (failure: Exception) {
                    runCatching { settings.setBoolean(key, previous); settings.flush() }
                    throw failure
                }
                generation++
                enabledChanges.value++
                Unit
            }
        }
    }

    override fun credentialUpdates(): Flow<String> = flow {
        if (current.value == null) {
            // A write that landed while this read was in flight is newer; it wins.
            current.compareAndSet(null, read())
        }
        emitAll(current.filterNotNull())
    }

    internal fun isSnapshotCurrent(credential: String, version: Long): Boolean =
        generation == version && trustedCredential(settings.getString(key, "")) == credential

    protected suspend fun compareAndRun(expected: String, version: Long, action: suspend () -> Unit): Boolean = writes.withLock {
        settings.awaitLoaded()
        currentCoroutineContext().ensureActive()
        if (!isSnapshotCurrent(expected, version)) return@withLock false
        action()
        true
    }

    /** Stores [credential] and applies the provider's change rules; runs under the write lock. */
    protected abstract suspend fun persist(credential: String): Result<Unit>
}

/** The registered slots, one per provider. */
class CredentialStore(slots: List<ProviderCredentialSlot>) {
    private val byProvider: Map<MusicProviderId, ProviderCredentialSlot> =
        slots.associateBy { it.provider }

    init {
        require(byProvider.size == slots.size) { "more than one credential slot for a provider" }
    }

    operator fun get(provider: MusicProviderId): ProviderCredentialSlot? = byProvider[provider]

    fun require(provider: MusicProviderId): ProviderCredentialSlot =
        byProvider[provider] ?: error("no credential slot registered for ${provider.key}")
}

/**
 * NetEase's cookie.
 *
 * The identity binding (UID and the cookie fingerprint it was resolved for) is cleared before the
 * credential changes, so a process dying between the individual writes can never start up
 * trusting the old UID for the new cookie. [onChanged] runs after a durable write; the DI module
 * points it at the main view model's account refresh.
 */
class NeteaseCredentialSlot(
    settings: PlatformSettings,
    internal val webStartupServer: String? = null,
    private val onChanged: () -> Unit,
) : SettingsCredentialSlot(settings, SettingKeys.COOKIE) {
    override val provider: MusicProviderId = MusicProviderId.NETEASE

    private fun webCredentialMarker(cookie: String): String? {
        val origin = webStartupServer?.let(::serverOrigin) ?: return null
        return "${origin.scheme}|${origin.host}|${origin.port}|${ncmCredentialKey(cookie)}"
    }

    private fun isWebStartupOriginCurrent(): Boolean = webStartupServer?.let(::serverOrigin)?.let { startup ->
        startup == serverOrigin(settings.getString(SettingKeys.SERVER, DEFAULT_NCM_SERVER))
    } == true

    private fun isTrustedForWeb(cookie: String): Boolean {
        if (webStartupServer == null || cookie.isBlank()) return true
        if (!isWebStartupOriginCurrent()) return false
        val marker = settings.getString(SettingKeys.WEB_NCM_COOKIE_ORIGIN, "")
        // Legacy installs have no marker until their first successful credential/target write.
        // Afterward an interrupted write or a write from a different Web tab fails closed.
        return marker.isEmpty() || marker == webCredentialMarker(cookie)
    }

    override fun trustedCredential(stored: String): String = stored.takeIf(::isTrustedForWeb).orEmpty()

    internal suspend fun catalogRequest(): NcmCatalogRequest = readWith { stored, version ->
        val uid = settings.getLong(SettingKeys.UID, 0)
        val key = ncmCredentialKey(stored)
        fun boundUid(): Long = settings.getLong(SettingKeys.UID, 0).takeIf {
            it > 0 && key.isNotEmpty() && settings.getString(SettingKeys.UID_CREDENTIAL_KEY, "") == key
        } ?: 0
        val bound = boundUid()
        NcmCatalogRequest(bound, stored.takeIf { bound > 0 }.orEmpty()) {
            isSnapshotCurrent(stored, version) && settings.getLong(SettingKeys.UID, 0) == uid && boundUid() == bound
        }
    }

    internal suspend fun updateUidBinding(expectedCookie: String, version: Long, uid: Long, credentialKey: String): Boolean =
        compareAndRun(expectedCookie, version) {
            // Publish UID last. A partial write cannot pair a new credential with an old UID.
            settings.setLong(SettingKeys.UID, 0L)
            settings.setLong(SettingKeys.UID_COOKIE_FINGERPRINT, 0L)
            settings.setString(SettingKeys.UID_CREDENTIAL_KEY, credentialKey)
            settings.setLong(SettingKeys.UID, uid)
            settings.flush()
        }

    override suspend fun persist(credential: String): Result<Unit> {
        val previousCookie = settings.getString(SettingKeys.COOKIE, "")
        val previousUid = settings.getLong(SettingKeys.UID, 0L)
        val previousFingerprint = settings.getLong(SettingKeys.UID_COOKIE_FINGERPRINT, 0L)
        val previousCredentialKey = settings.getString(SettingKeys.UID_CREDENTIAL_KEY, "")
        val previousWebMarker = if (webStartupServer != null) settings.getString(SettingKeys.WEB_NCM_COOKIE_ORIGIN, "") else ""
        if (credential.isNotEmpty() && webStartupServer != null && !isWebStartupOriginCurrent()) {
            return Result.failure(IllegalStateException("NetEase API server origin changed"))
        }
        return withContext(NonCancellable) {
            try {
                settings.setLong(SettingKeys.UID, 0L)
                settings.setLong(SettingKeys.UID_COOKIE_FINGERPRINT, 0L)
                settings.setString(SettingKeys.UID_CREDENTIAL_KEY, "")
                if (webStartupServer != null) {
                    check(credential.isEmpty() || isWebStartupOriginCurrent()) { "NetEase API server origin changed" }
                    settings.setString(SettingKeys.WEB_NCM_COOKIE_ORIGIN, webCredentialMarker(credential) ?: "invalid")
                }
                settings.setString(SettingKeys.COOKIE, credential)
                settings.flush()
                onChanged()
                Result.success(Unit)
            } catch (failure: Exception) {
                // Setters update the process cache synchronously. Roll all three back so a failed
                // commit cannot leave requests using an unpersisted credential.
                settings.setLong(SettingKeys.UID, previousUid)
                settings.setLong(SettingKeys.UID_COOKIE_FINGERPRINT, previousFingerprint)
                settings.setString(SettingKeys.UID_CREDENTIAL_KEY, previousCredentialKey)
                if (webStartupServer != null) settings.setString(SettingKeys.WEB_NCM_COOKIE_ORIGIN, previousWebMarker)
                settings.setString(SettingKeys.COOKIE, previousCookie)
                runCatching { settings.flush() }
                Result.failure(failure)
            }
        }
    }
}

/**
 * QQ Music's gateway credential, stored as the `Cookie` header value the gateway reads
 * (`musicid=…; musickey=…; …`, see [QQCredential]). Nothing else in the app is keyed by the QQ
 * account yet, so a change has no cache to invalidate.
 */
class QQCredentialSlot(settings: PlatformSettings) :
    SettingsCredentialSlot(settings, SettingKeys.QQ_COOKIE) {
    override val provider: MusicProviderId = MusicProviderId.QQ

    internal suspend fun gatewaySession(authenticated: Boolean): QQGatewaySession? = readWith { credential, generation ->
        val root = normalizeGatewayRoot(settings.getString(SettingKeys.QQ_SERVER, SettingKeys.QQ_SERVER_DEFAULT))
        root?.takeIf { settings.getBoolean(SettingKeys.QQ_ENABLED, false) }?.let {
            val cookie = credential.trim().takeIf { authenticated && isSignedIn(it) }.orEmpty()
            QQGatewaySession(it, cookie, generation)
        }
    }

    internal suspend fun replaceGatewayCredential(expected: QQGatewaySession, credential: String): Result<Boolean> =
        replaceIf(expected.credential, credential) { generation ->
            generation == expected.generation && settings.getBoolean(SettingKeys.QQ_ENABLED, false) &&
                normalizeGatewayRoot(settings.getString(SettingKeys.QQ_SERVER, SettingKeys.QQ_SERVER_DEFAULT)) == expected.root
        }

    /** Only a credential the gateway can use (`musicid` with `musickey`) is an account. */
    override fun isSignedIn(credential: String): Boolean = QQCredential.parse(credential) != null

    override suspend fun persist(credential: String): Result<Unit> {
        val previous = settings.getString(SettingKeys.QQ_COOKIE, "")
        return withContext(NonCancellable) {
            try {
                settings.setString(SettingKeys.QQ_COOKIE, credential)
                settings.flush()
                Result.success(Unit)
            } catch (failure: Exception) {
                settings.setString(SettingKeys.QQ_COOKIE, previous)
                runCatching { settings.flush() }
                Result.failure(failure)
            }
        }
    }
}
