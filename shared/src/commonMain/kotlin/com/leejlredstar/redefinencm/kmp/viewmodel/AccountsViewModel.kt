package com.leejlredstar.redefinencm.kmp.viewmodel

import com.leejlredstar.redefinencm.kmp.data.auth.AccountIdentity
import com.leejlredstar.redefinencm.kmp.data.auth.CredentialTextLoginMethod
import com.leejlredstar.redefinencm.kmp.data.auth.LoginMethodException
import com.leejlredstar.redefinencm.kmp.data.auth.ProviderLoginDescriptor
import com.leejlredstar.redefinencm.kmp.data.auth.ServerCheckResult
import com.leejlredstar.redefinencm.kmp.data.local.LocalAccount
import com.leejlredstar.redefinencm.kmp.data.provider.LibraryAggregationMode
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderId
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderRegistration
import com.leejlredstar.redefinencm.kmp.data.provider.ProviderRegistrations
import com.leejlredstar.redefinencm.kmp.i18n.I18n
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.settingsCommits
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import com.leejlredstar.redefinencm.kmp.util.getBooleanAsync
import com.leejlredstar.redefinencm.kmp.util.getStringAsync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import com.leejlredstar.redefinencm.kmp.data.auth.SettingsCredentialSlot
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Every account the app holds and every provider's configuration, for the accounts page and the
 * settings page's summary of it.
 *
 * Nothing here names a provider: the page is built from [ProviderRegistrations], each provider's
 * signed-in state comes from its credential slot, and its name from its identity source. A
 * credential written anywhere (the login page, a background key renewal) reaches this through
 * the slot, so no page keeps a copy that can go stale.
 */
class AccountsViewModel(
    private val registrations: ProviderRegistrations,
    private val settings: PlatformSettings,
    private val localAccount: LocalAccount,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
) {

    /** One provider's account and configuration, as the accounts page shows it. */
    data class ProviderAccount(
        val registration: ProviderRegistration,
        /** Always true for a provider without a switch. */
        val enabled: Boolean,
        /** The stored backend address; null for a provider without one. */
        val server: String?,
        /** The stored credential, for the pasted-credential field. */
        val credential: String,
        val signedIn: Boolean,
        val identity: AccountIdentity?,
        /** The last check of the backend address, until the address changes. */
        val serverCheck: ServerCheckResult?,
        val checkingServer: Boolean,
    ) {
        val provider: MusicProviderId get() = registration.id
        val descriptor: ProviderLoginDescriptor get() = registration.descriptor

        /** The pasted-credential method, where this platform can sign in at all. */
        val textMethod: CredentialTextLoginMethod?
            get() = registration.loginMethods
                .filterIsInstance<CredentialTextLoginMethod>()
                .firstOrNull()
                ?.takeIf { registration.canSignIn }
    }

    private data class Config(val enabled: Boolean, val server: String?)

    private val configs = MutableStateFlow<Map<MusicProviderId, Config>>(emptyMap())
    private val checks = MutableStateFlow<Map<MusicProviderId, ServerCheckResult>>(emptyMap())
    private val checking = MutableStateFlow<Set<MusicProviderId>>(emptySet())
    private val serverCheckJobs = mutableMapOf<MusicProviderId, kotlinx.coroutines.Job>()

    private fun cancelServerCheck(provider: MusicProviderId) {
        serverCheckJobs.remove(provider)?.cancel()
        checks.update { it - provider }
        checking.update { it - provider }
    }

    // Kept as stored (blank while the account keeps the default), so the default name follows a
    // language switch instead of staying in the language it was first read in.
    private val storedLocalName = MutableStateFlow("")
    val localName: StateFlow<String> = combine(storedLocalName, I18n.languageFlow) { stored, _ ->
        stored.ifBlank { LocalAccount.DefaultName }
    }.stateIn(scope, SharingStarted.Eagerly, LocalAccount.DefaultName)

    /** Whether the local account is switched on. */
    val localEnabled: StateFlow<Boolean> = localAccount.enabledUpdates()
        .stateIn(scope, SharingStarted.Eagerly, SettingKeys.LOCAL_ACCOUNT_ENABLED_DEFAULT)

    private val _aggregationMode = MutableStateFlow(LibraryAggregationMode.Default)
    val aggregationMode: StateFlow<LibraryAggregationMode> = _aggregationMode.asStateFlow()

    private val _mergeSameSongs = MutableStateFlow(SettingKeys.MERGE_SAME_SONGS_DEFAULT)
    val mergeSameSongs: StateFlow<Boolean> = _mergeSameSongs.asStateFlow()

    /** The outcome of the last action, for the page's snackbar; consumed once shown. */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    val accounts: StateFlow<List<ProviderAccount>>

    /** The settings page's line under "账号与平台". */
    val summary: StateFlow<String>

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeSignIns(): List<Flow<Triple<Config?, String, AccountIdentity?>>> = registrations.all.map { registration ->
        combine(registration.credentialSlot.credentialUpdates(), configs.map { it[registration.id] }.distinctUntilChanged()) { stored, config ->
            config to stored
        }.flatMapLatest { (config, stored) ->
            val identities = if (config?.enabled == true && registration.holdsAccount(stored)) {
                registration.identity.identities(flowOf(stored)).onStart { emit(null) }
            } else flowOf(null)
            identities.map { Triple(config, stored, it) }
        }
    }

    init {
        val signIns = observeSignIns()
        accounts = combine(
            combine(signIns) { it.toList() },
            configs,
            checks,
            checking,
        ) { credentials, configs, checks, checking ->
            registrations.all.mapIndexed { index, registration ->
                val (identityConfig, credential, identity) = credentials[index]
                val config = configs[registration.id]
                val signedIn = registration.holdsAccount(credential)
                ProviderAccount(
                    registration = registration,
                    enabled = config?.enabled ?: (registration.descriptor.enabledSetting?.default ?: true),
                    server = config?.server ?: registration.descriptor.server?.default,
                    credential = credential,
                    signedIn = signedIn,
                    identity = identity.takeIf { signedIn && config?.enabled == true && identityConfig == config },
                    serverCheck = checks[registration.id],
                    checkingServer = registration.id in checking,
                )
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())
        summary = combine(accounts, localName, localEnabled, I18n.languageFlow) { accounts, localName, localEnabled, _ ->
            accountsSummaryLine(
                accounts.map { account ->
                    AccountSummaryEntry(
                        providerName = account.provider.displayName,
                        enabled = account.enabled,
                        signedIn = account.signedIn,
                        accountName = account.identity?.name,
                    )
                },
                localName,
                localEnabled,
            )
        }.stateIn(scope, SharingStarted.Eagerly, "")
        reload()
    }

    /**
     * Re-reads the switches, addresses, local account and view preference from settings. The
     * accounts page calls it on opening, the settings page after importing a backup; the local
     * account's switch is re-read for everything that shows its library, not only this page.
     */
    fun reload() {
        scope.launch {
            try {
                reloadFromSettings()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _message.value = strings.settingsLoadFailed
            }
        }
    }

    internal suspend fun reloadFromSettings() {
        settings.awaitLoaded()
        configs.value = registrations.all.associate { registration ->
            registration.id to Config(
                enabled = registration.isEnabled(settings),
                server = registration.descriptor.server?.let { settings.getStringAsync(it.key, it.default) },
            )
        }
        storedLocalName.value = localAccount.storedName()
        localAccount.reload()
        _aggregationMode.value = LibraryAggregationMode.fromWireValueOrDefault(
            settings.getStringAsync(SettingKeys.LIBRARY_AGGREGATION_MODE, ""),
        )
        _mergeSameSongs.value = settings.getBooleanAsync(
            SettingKeys.MERGE_SAME_SONGS,
            SettingKeys.MERGE_SAME_SONGS_DEFAULT,
        )
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun setEnabled(provider: MusicProviderId, enabled: Boolean) {
        val registration = registrations[provider] ?: return
        val setting = registration.descriptor.enabledSetting ?: return
        val slot = registration.credentialSlot as? SettingsCredentialSlot ?: return
        persist(
            write = { slot.setEnabled(setting.key, setting.default, enabled).getOrThrow() },
            onPersisted = { updateConfig(provider) { it.copy(enabled = enabled) } },
        )
    }

    fun saveServer(provider: MusicProviderId, raw: String) {
        val registration = registrations[provider] ?: return
        val setting = registration.descriptor.server ?: return
        val slot = registration.credentialSlot as? SettingsCredentialSlot ?: return
        val address = runCatching { setting.normalize(raw) }.getOrElse {
            _message.value = strings.serverAddressInvalid
            return
        }
        persist(
            write = { slot.saveServer(setting.key, setting.default, address).getOrThrow() },
            onPersisted = {
                updateConfig(provider) { it.copy(server = address) }
                cancelServerCheck(provider)
                _message.value = strings.serverSavedAppliesWhen(setting.appliesWhen)
            },
        )
    }

    /** Checks the address in the field, whether or not it has been saved. */
    fun checkServer(provider: MusicProviderId, raw: String) {
        val setting = registrations[provider]?.descriptor?.server ?: return
        val check = setting.check ?: return
        cancelServerCheck(provider)
        val address = runCatching { setting.normalize(raw) }.getOrElse {
            checks.update { it + (provider to ServerCheckResult(false, strings.serverAddressInvalid)) }
            return
        }
        checking.update { it + provider }
        checks.update { it - provider }
        serverCheckJobs[provider] = scope.launch {
            val result = try {
                check(address)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ServerCheckResult(false, strings.serverAddressUnreachable)
            }
            currentCoroutineContext().ensureActive()
            checks.update { it + (provider to result) }
            checking.update { it - provider }
        }
    }

    fun saveCredential(provider: MusicProviderId, raw: String) {
        val registration = registrations[provider] ?: return
        val method = registration.loginMethods
            .filterIsInstance<CredentialTextLoginMethod>()
            .firstOrNull()
            ?.takeIf { registration.canSignIn }
            ?: return
        method.normalize(raw)
            .onSuccess { normalized ->
                scope.launch {
                    try {
                        registration.credentialSlot.write(normalized).getOrThrow()
                        _message.value = if (normalized.isEmpty()) {
                            strings.providerCredentialCleared(provider.displayName)
                        } else {
                            strings.credentialSaved(provider.displayName)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Preferences and other stores can include the entire value in an error.
                        _message.value = strings.credentialSaveFailed
                    }
                }
            }
            .onFailure { failure ->
                _message.value = (failure as? LoginMethodException)?.message ?: strings.credentialNotRecognized
            }
    }

    fun signOut(provider: MusicProviderId) {
        val slot = registrations[provider]?.credentialSlot ?: return
        scope.launch {
            try {
                slot.clear().getOrThrow()
                _message.value = strings.signedOutOfProvider(provider.displayName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _message.value = strings.signOutFailed(strings.credentialSaveFailed)
            }
        }
    }

    fun renameLocal(name: String) {
        settingsCommits.submit {
            localAccount.rename(name)
                .onSuccess {
                    storedLocalName.value = localAccount.storedName()
                    _message.value = strings.localAccountRenamed
                }
                .onFailure { failure -> _message.value = strings.saveFailedWithError(failure.message ?: strings.unknownError) }
        }
    }

    /** Switches the local account on or off; its playlists and favourites are kept either way. */
    fun setLocalEnabled(enabled: Boolean) {
        settingsCommits.submit {
            localAccount.setEnabled(enabled)
                .onFailure { failure -> _message.value = strings.settingSaveFailed }
        }
    }

    fun setAggregationMode(mode: LibraryAggregationMode) {
        persist(
            write = { settings.setString(SettingKeys.LIBRARY_AGGREGATION_MODE, mode.wireValue) },
            onPersisted = { _aggregationMode.value = mode },
        )
    }

    fun setMergeSameSongs(merge: Boolean) {
        persist(
            write = { settings.setBoolean(SettingKeys.MERGE_SAME_SONGS, merge) },
            onPersisted = { _mergeSameSongs.value = merge },
        )
    }

    private fun updateConfig(provider: MusicProviderId, change: (Config) -> Config) {
        configs.update { current ->
            val registration = registrations[provider] ?: return@update current
            val existing = current[provider] ?: Config(
                enabled = registration.descriptor.enabledSetting?.default ?: true,
                server = registration.descriptor.server?.default,
            )
            current + (provider to change(existing))
        }
    }

    /** Writes, flushes, and on failure re-reads what is stored. */
    private fun persist(write: suspend () -> Unit, onPersisted: () -> Unit) {
        settingsCommits.submit {
            try {
                settings.awaitLoaded()
                write()
                settings.flush()
                onPersisted()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reload()
                _message.value = strings.settingSaveFailed
            }
        }
    }
}

/** One provider's line in the settings summary. */
internal data class AccountSummaryEntry(
    val providerName: String,
    val enabled: Boolean,
    val signedIn: Boolean,
    val accountName: String?,
)

/**
 * Who is signed in where, in registration order, then the local account:
 * "网易云音乐：昵称；QQ音乐：未启用；本地账号", or "…；本地账号：未启用" while it is switched off.
 */
internal fun accountsSummaryLine(
    entries: List<AccountSummaryEntry>,
    localName: String,
    localEnabled: Boolean,
): String =
    (
        entries.map { entry ->
            val state = when {
                !entry.enabled -> strings.providerStateOff
                entry.signedIn -> entry.accountName?.takeIf(String::isNotBlank) ?: strings.signedIn
                else -> strings.notSignedIn
            }
            strings.labelValue(entry.providerName, state)
        } + if (localEnabled) localName else strings.labelValue(localName, strings.providerStateOff)
        ).joinToString(strings.clauseSeparator)
