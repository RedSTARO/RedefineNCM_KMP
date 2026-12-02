package com.leejlredstar.redefinencm.kmp.util

import com.leejlredstar.redefinencm.kmp.data.MetadataCache
import com.leejlredstar.redefinencm.kmp.data.local.LocalLibraryDocument
import com.leejlredstar.redefinencm.kmp.data.local.LocalLibraryStore
import com.leejlredstar.redefinencm.kmp.data.auth.CredentialStore
import com.leejlredstar.redefinencm.kmp.data.auth.SettingsCredentialSlot
import com.leejlredstar.redefinencm.kmp.data.auth.normalizeServerAddress
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderId
import com.leejlredstar.redefinencm.kmp.di.DEFAULT_NCM_SERVER
import com.leejlredstar.redefinencm.kmp.data.local.LocalPlaylist
import com.leejlredstar.redefinencm.kmp.data.provider.LibraryAggregationMode
import com.leejlredstar.redefinencm.kmp.i18n.LanguageSetting
import com.leejlredstar.redefinencm.kmp.getPlatform
import com.leejlredstar.redefinencm.kmp.lyric.LyricSourceMode
import com.leejlredstar.redefinencm.kmp.notification.LyricSurfaceAlignment
import com.leejlredstar.redefinencm.kmp.notification.OptionalLyricSurface
import com.leejlredstar.redefinencm.kmp.notification.lyricSurface
import com.leejlredstar.redefinencm.kmp.transition.DEFAULT_CROSSFADE_SECONDS
import com.leejlredstar.redefinencm.kmp.transition.SongTransitionMode
import com.leejlredstar.redefinencm.kmp.transition.normalizeCrossfadeSeconds
import com.leejlredstar.redefinencm.kmp.ui.theme.ThemeMode
import com.leejlredstar.redefinencm.kmp.ui.theme.dynamicColorSupported
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Serializable snapshot of user-configurable settings used for export / import. */
@Serializable
data class SettingsBackupData(
    /** Kept only so older exported files decode; auth cookies are never exported or imported. */
    val cookie: String = "",
    val server: String = "",
    // The QQ backend address and view preference travel with a backup the way `server` does.
    // Its cookie deliberately does not, by the same rule as `cookie` above.
    /** Null keeps the current choice when importing a backup made before multi-provider support. */
    val qqEnabled: Boolean? = null,
    val qqServer: String = "",
    /** Null keeps the current choice when importing a backup made before multi-provider support. */
    val libraryAggregationMode: String? = null,
    /** The device-local account's name; null keeps the current one for an older backup. */
    val localAccountName: String? = null,
    /** Whether the local account is switched on; null keeps the current choice for an older backup. */
    val localAccountEnabled: Boolean? = null,
    /** Null keeps the current choice when importing a backup made before the setting existed. */
    val mergeSameSongs: Boolean? = null,
    /**
     * The local account's playlists and favourites. They are user data rather than a setting,
     * carried so a reinstall does not lose them, and carried while the account is switched off
     * too. Null in a backup made before the local library existed.
     */
    val localLibrary: List<LocalPlaylist>? = null,
    // Older exporters omitted their defaults. An absent value cannot distinguish an explicit
    // STANDARD choice from an unset setting, so keep the destination's choice in that case.
    // New exports always provide both values, including defaults, for older importers as well.
    /** The pre-network-aware value. New imports use it for either network class it lacks. */
    val onlinePlayQuality: String? = null,
    val onlinePlayQualityWifi: String? = null,
    val onlinePlayQualityCellular: String? = null,
    val downloadQuality: String? = null,
    /** Missing in older files; keep the destination's cache budget in that case. */
    val metadataCacheLimitMiB: Long? = null,
    // The switches below are null in a file that does not carry them: an older exporter omitted
    // values equal to its defaults, and some of those defaults have changed since, so a missing
    // value says nothing about the user's choice. A switch only one platform has is written only
    // from that platform. Either way the destination keeps its own value.
    val replacePlaylist: Boolean? = null,
    val checkUpdate: Boolean? = null,
    val searchPrediction: Boolean? = null,
    val showDownloadStatus: Boolean? = null,
    /** The extra lyric surface (Android's notification, the desktop window); null elsewhere. */
    val adaptOriginalAndroidLyric: Boolean? = null,
    /** The desktop lyric window's lock; null from a platform without that window. */
    val desktopLyricLocked: Boolean? = null,
    /** Null keeps the current choice when importing a backup made before the window had one. */
    val desktopLyricAlignment: String? = null,
    /** Desktop only; null from any other platform. */
    val desktopCloseToTray: Boolean? = null,
    val showTranslatedLyric: Boolean? = null,
    val showRomanLyric: Boolean? = null,
    /** Null keeps the current choice when importing a backup made before lyric-source support. */
    val lyricSourceMode: String? = null,
    val useDynamicCover: Boolean? = null,
    /** Null keeps the current choice when importing a backup made before the theme setting. */
    val themeMode: String? = null,
    /** Wallpaper colours; null from a platform that has none. */
    val dynamicColor: Boolean? = null,
    /** Null keeps the current choice when importing a backup made before song transitions. */
    val songTransitionMode: String? = null,
    val songTransitionCrossfadeSeconds: Long? = null,
    /** Null keeps the current choice when importing a backup made before the language setting. */
    val appLanguage: String? = null,
)

private val backupJson = Json { ignoreUnknownKeys = true; coerceInputValues = true }

/**
 * Reads current settings, and the local library when given, and returns a JSON string ready to
 * write to a file.
 */
fun encodeSettingsBackup(
    settings: PlatformSettings,
    localLibrary: LocalLibraryDocument? = null,
): String = encodeSettingsBackup(
    getString = settings::getString,
    getBoolean = settings::getBoolean,
    getLong = settings::getLong,
    localLibrary = localLibrary,
    platform = BackupPlatform.current(),
)

/** Which platform-only switches the exporting platform has, so it exports only those. */
internal data class BackupPlatform(
    val desktopWindows: Boolean,
    val extraLyricSurface: Boolean,
    val dynamicColor: Boolean,
) {
    companion object {
        val Everything = BackupPlatform(desktopWindows = true, extraLyricSurface = true, dynamicColor = true)

        fun current() = BackupPlatform(
            desktopWindows = getPlatform().isDesktop,
            extraLyricSurface = lyricSurface is OptionalLyricSurface,
            dynamicColor = dynamicColorSupported,
        )
    }
}

internal fun encodeSettingsBackup(
    getString: (key: String, default: String) -> String,
    getBoolean: (key: String, default: Boolean) -> Boolean,
    getLong: (key: String, default: Long) -> Long = { _, default -> default },
    localLibrary: LocalLibraryDocument? = null,
    platform: BackupPlatform = BackupPlatform.Everything,
): String {
    val wifiQuality = getString(
        SettingKeys.ONLINE_PLAY_QUALITY_WIFI,
        getString(
            SettingKeys.ONLINE_PLAY_QUALITY,
            SettingKeys.ONLINE_PLAY_QUALITY_WIFI_DEFAULT.name,
        ),
    )
    val cellularQuality = getString(
        SettingKeys.ONLINE_PLAY_QUALITY_CELLULAR,
        getString(
            SettingKeys.ONLINE_PLAY_QUALITY,
            SettingKeys.ONLINE_PLAY_QUALITY_CELLULAR_DEFAULT.name,
        ),
    )
    return backupJson.encodeToString(
        SettingsBackupData(
            cookie = "",
            server = serverAddressForBackup(getString(SettingKeys.SERVER, "")),
            qqEnabled = getBoolean(SettingKeys.QQ_ENABLED, false),
            qqServer = serverAddressForBackup(getString(SettingKeys.QQ_SERVER, SettingKeys.QQ_SERVER_DEFAULT)),
            libraryAggregationMode = LibraryAggregationMode.fromWireValueOrDefault(
                getString(SettingKeys.LIBRARY_AGGREGATION_MODE, ""),
            ).wireValue,
            localAccountName = getString(SettingKeys.LOCAL_ACCOUNT_NAME, ""),
            localAccountEnabled = getBoolean(
                SettingKeys.LOCAL_ACCOUNT_ENABLED,
                SettingKeys.LOCAL_ACCOUNT_ENABLED_DEFAULT,
            ),
            mergeSameSongs = getBoolean(SettingKeys.MERGE_SAME_SONGS, SettingKeys.MERGE_SAME_SONGS_DEFAULT),
            localLibrary = localLibrary?.playlists,
            // Older importers only understand this one. Mirror the Wi-Fi choice for them.
            onlinePlayQuality = wifiQuality,
            onlinePlayQualityWifi = wifiQuality,
            onlinePlayQualityCellular = cellularQuality,
            downloadQuality = getString(SettingKeys.DOWNLOAD_QUALITY, SettingKeys.DOWNLOAD_QUALITY_DEFAULT.name),
            metadataCacheLimitMiB = MetadataCache.normalizeLimit(
                getLong(SettingKeys.METADATA_CACHE_LIMIT_MIB, MetadataCache.DefaultLimitMib),
            ),
            replacePlaylist = getBoolean(SettingKeys.REPLACE_PLAYLIST, SettingKeys.REPLACE_PLAYLIST_DEFAULT),
            checkUpdate = getBoolean(SettingKeys.CHECK_UPDATE, false),
            searchPrediction = getBoolean(SettingKeys.SEARCH_PREDICTION, true),
            showDownloadStatus = getBoolean(SettingKeys.SHOW_DOWNLOAD_STATUS, SettingKeys.SHOW_DOWNLOAD_STATUS_DEFAULT),
            adaptOriginalAndroidLyric = getBoolean(SettingKeys.ENABLE_EXTRA_LYRIC_SURFACE, false)
                .takeIf { platform.extraLyricSurface },
            desktopLyricLocked = getBoolean(SettingKeys.DESKTOP_LYRIC_LOCKED, false)
                .takeIf { platform.desktopWindows },
            desktopLyricAlignment = LyricSurfaceAlignment.fromWireValueOrDefault(
                getString(SettingKeys.DESKTOP_LYRIC_ALIGNMENT, ""),
            ).wireValue,
            desktopCloseToTray = getBoolean(
                SettingKeys.DESKTOP_CLOSE_TO_TRAY,
                SettingKeys.DESKTOP_CLOSE_TO_TRAY_DEFAULT,
            ).takeIf { platform.desktopWindows },
            showTranslatedLyric = getBoolean(SettingKeys.SHOW_TRANSLATED_LYRIC, SettingKeys.SHOW_TRANSLATED_LYRIC_DEFAULT),
            showRomanLyric = getBoolean(SettingKeys.SHOW_ROMAN_LYRIC, false),
            lyricSourceMode = LyricSourceMode.fromStoredWireValue(
                getString(SettingKeys.LYRIC_SOURCE_MODE, LyricSourceMode.DEFAULT.wireValue),
            ).wireValue,
            useDynamicCover = getBoolean(SettingKeys.USE_DYNAMIC_COVER, false),
            themeMode = ThemeMode.fromWireValue(getString(SettingKeys.THEME_MODE, "")).wireValue,
            dynamicColor = getBoolean(SettingKeys.DYNAMIC_COLOR, false).takeIf { platform.dynamicColor },
            songTransitionMode = SongTransitionMode.fromWireValue(
                getString(SettingKeys.SONG_TRANSITION_MODE, SongTransitionMode.DEFAULT.wireValue),
            ).wireValue,
            songTransitionCrossfadeSeconds = normalizeCrossfadeSeconds(
                getLong(SettingKeys.SONG_TRANSITION_CROSSFADE_SECONDS, DEFAULT_CROSSFADE_SECONDS),
            ),
            appLanguage = LanguageSetting.fromWireValue(getString(SettingKeys.APP_LANGUAGE, "")).wireValue,
        ),
    )
}

/** A shared file must not carry credentials embedded in a backend URL. Invalid legacy base
 * addresses (including query tokens) are omitted, so the export remains importable. */
private fun serverAddressForBackup(address: String): String = runCatching {
    val normalized = normalizeServerAddress(address, stripLegacyUserInfo = true)
    // Preserve existing files' valid spelling, but never copy URL credentials.
    if ('@' in address.substringAfter("://").substringBefore('/')) normalized else address
}.getOrDefault("")

/**
 * The local playlists a backup carries: null when it carries none, a failure when its library
 * section is not one this build reads exactly. The section is decoded as strictly as the stored
 * library, so a hand-edited or newer file cannot empty a playlist (tracks: null) or turn an
 * unknown kind into a plain playlist by being imported. Importing them is the local library
 * store's job: it replaces playlists with the same id and keeps the rest.
 */
fun decodeBackupLocalLibrary(json: String): Result<List<LocalPlaylist>?> = runCatching {
    val section = backupJson.parseToJsonElement(json).jsonObject["localLibrary"]
    if (section == null || section is JsonNull) {
        null
    } else {
        LocalLibraryStore.LibraryJson.decodeFromJsonElement(ListSerializer(LocalPlaylist.serializer()), section)
    }
}

/** Validate all preferences first, then apply them. Address and switch writes share the slot lock
 * with login and renewal. Native NetEase still stores the Web setting without touching its cookie. */
internal suspend fun applySettingsBackup(
    json: String,
    settings: PlatformSettings,
    credentials: CredentialStore,
    onPreferencesApplied: () -> Unit = {},
): Boolean {
    val operations = withContext(Dispatchers.Default) {
        val plan = mutableListOf<BackupWrite>()
        if (!applySettingsBackup(
                json,
                setString = { key, value -> plan += BackupWrite(key, value) },
                setBoolean = { key, value -> plan += BackupWrite(key, value) },
                setLong = { key, value -> plan += BackupWrite(key, value) },
            )) null else plan
    } ?: return false
    val addressKeys = setOf(SettingKeys.SERVER, SettingKeys.QQ_SERVER, SettingKeys.QQ_ENABLED)
    try {
        for ((key, value) in operations.filterNot { it.key in addressKeys }) {
            when (value) {
                is String -> settings.setString(key, value)
                is Boolean -> settings.setBoolean(key, value)
                is Long -> settings.setLong(key, value)
            }
        }
    } finally {
        onPreferencesApplied()
    }
    for ((key, value) in operations.filter { it.key in addressKeys }) {
        when (key) {
            SettingKeys.QQ_SERVER -> (credentials.require(MusicProviderId.QQ) as SettingsCredentialSlot)
                .saveServer(key, SettingKeys.QQ_SERVER_DEFAULT, value as String).getOrThrow()
            SettingKeys.QQ_ENABLED -> (credentials.require(MusicProviderId.QQ) as SettingsCredentialSlot)
                .setEnabled(key, false, value as Boolean).getOrThrow()
            SettingKeys.SERVER -> if (getPlatform().canSendCookieHeader) {
                settings.setString(key, value as String)
            } else {
                (credentials.require(MusicProviderId.NETEASE) as SettingsCredentialSlot)
                    .saveServer(key, DEFAULT_NCM_SERVER, value as String).getOrThrow()
            }
            else -> when (value) {
                is String -> settings.setString(key, value)
                is Boolean -> settings.setBoolean(key, value)
                is Long -> settings.setLong(key, value)
            }
        }
    }
    return true
}

private data class BackupWrite(val key: String, val value: Any)

internal fun applySettingsBackup(
    json: String,
    setString: (key: String, value: String) -> Unit,
    setBoolean: (key: String, value: Boolean) -> Unit,
    setLong: (key: String, value: Long) -> Unit = { _, _ -> },
): Boolean = try {
    val document = backupJson.parseToJsonElement(json).jsonObject
    val data = backupJson.decodeFromJsonElement(SettingsBackupData.serializer(), JsonObject(document - "localLibrary"))
    if (data.metadataCacheLimitMiB != null && data.metadataCacheLimitMiB !in MetadataCache.LimitChoicesMib) return false
    // Validate before writing anything, while retaining the older file's valid address spelling.
    val server = data.server.takeIf(String::isNotEmpty)?.trim()?.also { normalizeServerAddress(it) }
    val qqServer = data.qqServer.takeIf(String::isNotEmpty)?.trim()?.also { normalizeServerAddress(it) }
    val lyricSourceMode = data.lyricSourceMode?.let { stored ->
        LyricSourceMode.fromWireValueOrNull(stored) ?: return false
    }
    val desktopLyricAlignment = data.desktopLyricAlignment?.let { stored ->
        LyricSurfaceAlignment.fromWireValueOrNull(stored) ?: return false
    }
    val songTransitionMode = data.songTransitionMode?.let { stored ->
        SongTransitionMode.fromWireValueOrNull(stored) ?: return false
    }
    lyricSourceMode?.let { setString(SettingKeys.LYRIC_SOURCE_MODE, it.wireValue) }
    data.libraryAggregationMode?.let { setString(SettingKeys.LIBRARY_AGGREGATION_MODE, it) }
    data.localAccountName?.let { setString(SettingKeys.LOCAL_ACCOUNT_NAME, it.trim()) }
    data.localAccountEnabled?.let { setBoolean(SettingKeys.LOCAL_ACCOUNT_ENABLED, it) }
    data.mergeSameSongs?.let { setBoolean(SettingKeys.MERGE_SAME_SONGS, it) }
    val wifiQuality = data.onlinePlayQualityWifi ?: data.onlinePlayQuality
    val cellularQuality = data.onlinePlayQualityCellular ?: data.onlinePlayQuality
    wifiQuality?.let { setString(SettingKeys.ONLINE_PLAY_QUALITY_WIFI, it) }
    cellularQuality?.let { setString(SettingKeys.ONLINE_PLAY_QUALITY_CELLULAR, it) }
    // Keep the legacy value in sync for installs that later downgrade or export through an older build.
    data.onlinePlayQuality?.let { setString(SettingKeys.ONLINE_PLAY_QUALITY, it) }
    data.downloadQuality?.let { setString(SettingKeys.DOWNLOAD_QUALITY, it) }
    data.metadataCacheLimitMiB?.let { setLong(SettingKeys.METADATA_CACHE_LIMIT_MIB, it) }
    data.replacePlaylist?.let { setBoolean(SettingKeys.REPLACE_PLAYLIST, it) }
    data.checkUpdate?.let { setBoolean(SettingKeys.CHECK_UPDATE, it) }
    data.searchPrediction?.let { setBoolean(SettingKeys.SEARCH_PREDICTION, it) }
    data.showDownloadStatus?.let { setBoolean(SettingKeys.SHOW_DOWNLOAD_STATUS, it) }
    data.adaptOriginalAndroidLyric?.let { setBoolean(SettingKeys.ENABLE_EXTRA_LYRIC_SURFACE, it) }
    data.desktopLyricLocked?.let { setBoolean(SettingKeys.DESKTOP_LYRIC_LOCKED, it) }
    desktopLyricAlignment?.let { setString(SettingKeys.DESKTOP_LYRIC_ALIGNMENT, it.wireValue) }
    data.desktopCloseToTray?.let { setBoolean(SettingKeys.DESKTOP_CLOSE_TO_TRAY, it) }
    data.showTranslatedLyric?.let { setBoolean(SettingKeys.SHOW_TRANSLATED_LYRIC, it) }
    data.showRomanLyric?.let { setBoolean(SettingKeys.SHOW_ROMAN_LYRIC, it) }
    data.useDynamicCover?.let { setBoolean(SettingKeys.USE_DYNAMIC_COVER, it) }
    data.themeMode?.let { setString(SettingKeys.THEME_MODE, ThemeMode.fromWireValue(it).wireValue) }
    data.dynamicColor?.let { setBoolean(SettingKeys.DYNAMIC_COLOR, it) }
    songTransitionMode?.let { setString(SettingKeys.SONG_TRANSITION_MODE, it.wireValue) }
    data.songTransitionCrossfadeSeconds?.let {
        setLong(SettingKeys.SONG_TRANSITION_CROSSFADE_SECONDS, normalizeCrossfadeSeconds(it))
    }
    data.appLanguage?.let { setString(SettingKeys.APP_LANGUAGE, LanguageSetting.fromWireValue(it).wireValue) }
    server?.let { setString(SettingKeys.SERVER, it) }
    qqServer?.let { setString(SettingKeys.QQ_SERVER, it) }
    data.qqEnabled?.let { setBoolean(SettingKeys.QQ_ENABLED, it) }
    true
} catch (_: Exception) {
    false
}
