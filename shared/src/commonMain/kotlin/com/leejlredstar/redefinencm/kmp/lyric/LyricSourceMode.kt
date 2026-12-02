package com.leejlredstar.redefinencm.kmp.lyric

import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import com.leejlredstar.redefinencm.kmp.util.getStringAsync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LyricSource {
    AMLL_TTML,
    NCM_BACKEND,
}

/**
 * Persisted lyric-source policy.
 *
 * [wireValue] is kept independent from the enum name so future source additions do not turn a
 * Kotlin refactor into a settings migration.
 */
enum class LyricSourceMode(
    val wireValue: String,
    val sourceOrder: List<LyricSource>,
) {
    TTML_PREFERRED(
        wireValue = "ttml_preferred",
        sourceOrder = listOf(LyricSource.AMLL_TTML, LyricSource.NCM_BACKEND),
    ),
    BACKEND_PREFERRED(
        wireValue = "backend_preferred",
        sourceOrder = listOf(LyricSource.NCM_BACKEND, LyricSource.AMLL_TTML),
    ),
    TTML_ONLY(
        wireValue = "ttml_only",
        sourceOrder = listOf(LyricSource.AMLL_TTML),
    ),
    BACKEND_ONLY(
        wireValue = "backend_only",
        sourceOrder = listOf(LyricSource.NCM_BACKEND),
    );

    val displayName: String
        get() = when (this) {
            TTML_PREFERRED -> strings.lyricSourceTtmlPreferred
            BACKEND_PREFERRED -> strings.lyricSourceBackendPreferred
            TTML_ONLY -> strings.lyricSourceTtmlOnly
            BACKEND_ONLY -> strings.lyricSourceBackendOnly
        }

    override fun toString(): String = displayName

    companion object {
        val DEFAULT = TTML_PREFERRED

        fun fromWireValueOrNull(value: String?): LyricSourceMode? =
            entries.firstOrNull { it.wireValue == value }

        fun fromWireValue(value: String?): LyricSourceMode =
            fromWireValueOrNull(value) ?: DEFAULT

        /**
         * Decodes an already-read persisted value. Callers pass [DEFAULT]'s wire value as the
         * storage getter default, so an unknown non-empty value means corrupt or newer state and
         * must fail closed without contacting a third-party source.
         */
        fun fromStoredWireValue(value: String?): LyricSourceMode =
            fromWireValueOrNull(value) ?: BACKEND_ONLY
    }
}

/**
 * Holds lyric-source selection until the persisted value is known.
 *
 * A restored player can expose its current song before asynchronous settings have loaded. Waiting
 * on this gate prevents the default TTML-first policy from leaking a song ID when the persisted
 * policy is [LyricSourceMode.BACKEND_ONLY]. An explicit update made while loading wins over the
 * older persisted snapshot.
 */
class LyricSourceModeGate internal constructor(
    initialMode: LyricSourceMode = LyricSourceMode.DEFAULT,
) {
    private val ready = CompletableDeferred<Unit>()
    private val mutableMode = MutableStateFlow(initialMode)
    private var explicitUpdateCount = 0L
    private val loadMutex = Mutex()

    /** May run on an I/O worker immediately before starting an external read or publishing. */
    fun allows(source: LyricSource): Boolean = currentModeOrNull()?.sourceOrder?.contains(source) == true

    val mode: StateFlow<LyricSourceMode> = mutableMode.asStateFlow()

    fun completeInitialLoad(storedMode: LyricSourceMode) {
        if (!ready.isCompleted && explicitUpdateCount == 0L) {
            mutableMode.value = storedMode
        }
        ready.complete(Unit)
    }

    fun failInitialLoad() {
        completeInitialLoad(LyricSourceMode.BACKEND_ONLY)
    }

    fun update(mode: LyricSourceMode): Boolean {
        explicitUpdateCount += 1
        if (mutableMode.value == mode) return false
        mutableMode.value = mode
        return true
    }

    internal suspend fun initialize(settings: PlatformSettings) = loadMutex.withLock {
        if (!ready.isCompleted) {
            val stored = try {
                LyricSourceMode.fromStoredWireValue(
                    settings.getStringAsync(SettingKeys.LYRIC_SOURCE_MODE, LyricSourceMode.DEFAULT.wireValue),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                LyricSourceMode.BACKEND_ONLY
            }
            withContext(Dispatchers.Main) { completeInitialLoad(stored) }
        }
    }

    suspend fun awaitMode(): LyricSourceMode {
        ready.await()
        return mutableMode.value
    }

    /**
     * Returns the selected mode only after the persisted privacy choice is known.
     *
     * Callers use this synchronous snapshot to reuse an in-memory lyric without briefly clearing
     * the current surface. Returning null while loading prevents the default TTML-first value from
     * being treated as the user's persisted choice.
     */
    fun currentModeOrNull(): LyricSourceMode? =
        mutableMode.value.takeIf { ready.isCompleted }
}
