package dev.streamdroplet.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadDefaults
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

internal enum class ThemeMode { SYSTEM, LIGHT, DARK }

internal data class AppSettings(
    val downloads: DownloadDefaults = DownloadDefaults(),
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = false,
    val wifiOnly: Boolean = false,
)

internal val mp3Bitrates = listOf(128, 192, 256, 320)
internal val m4aBitrates = listOf(128, 192, 256)

private val Context.settingsStore by preferencesDataStore(
    name = "settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

private val defaults = AppSettings()

internal val Context.appSettings: Flow<AppSettings>
    get() = settingsStore.appSettings

internal val DataStore<Preferences>.appSettings: Flow<AppSettings>
    get() = data
        .map(Preferences::toAppSettings)
        .retryWhen { error, attempt ->
            if (error !is IOException) return@retryWhen false
            if (attempt == 0L) Log.w("StreamDroplet", "Could not read settings", error)
            emit(defaults)
            delay(1_000)
            true
        }
        .distinctUntilChanged()

internal suspend fun Context.updateAppSettings(update: (AppSettings) -> AppSettings) =
    settingsStore.updateAppSettings(update)

internal suspend fun DataStore<Preferences>.updateAppSettings(update: (AppSettings) -> AppSettings) {
    edit { preferences ->
        val settings = update(preferences.toAppSettings())
        val downloads = settings.downloads
        preferences.setOrRemove(Keys.media, downloads.mode?.name)
        preferences.setOrRemove(Keys.container, downloads.videoContainer?.name)
        preferences.setOrRemove(Keys.quality, downloads.videoQuality?.name)
        preferences.setOrRemove(Keys.audioFormat, downloads.audioFormat?.name)
        preferences[Keys.mp3Bitrate] = downloads.mp3Bitrate
        preferences.setOrRemove(Keys.m4aBitrate, downloads.m4aBitrate)
        preferences[Keys.embedCover] = downloads.embedCoverAudio
        preferences[Keys.theme] = settings.theme.name
        preferences[Keys.dynamicColor] = settings.dynamicColor
        preferences[Keys.wifiOnly] = settings.wifiOnly
    }
}

private object Keys {
    val media = stringPreferencesKey("default_media")
    val container = stringPreferencesKey("video_container")
    val quality = stringPreferencesKey("video_quality")
    val audioFormat = stringPreferencesKey("audio_format")
    val mp3Bitrate = intPreferencesKey("mp3_bitrate")
    val m4aBitrate = intPreferencesKey("m4a_bitrate")
    val embedCover = booleanPreferencesKey("embed_cover_audio")
    val theme = stringPreferencesKey("theme")
    val dynamicColor = booleanPreferencesKey("dynamic_color")
    val wifiOnly = booleanPreferencesKey("wifi_only")
}

private fun Preferences.toAppSettings(): AppSettings = AppSettings(
    downloads = DownloadDefaults(
        mode = enumPreference<MediaKind>(Keys.media),
        videoContainer = enumPreference<VideoContainer>(Keys.container),
        videoQuality = enumPreference<VideoQuality>(Keys.quality),
        audioFormat = enumPreference<AudioFormat>(Keys.audioFormat),
        mp3Bitrate = value(Keys.mp3Bitrate)?.takeIf { it in mp3Bitrates } ?: defaults.downloads.mp3Bitrate,
        m4aBitrate = value(Keys.m4aBitrate)?.takeIf { it in m4aBitrates },
        embedCoverAudio = value(Keys.embedCover) ?: defaults.downloads.embedCoverAudio,
    ),
    theme = enumPreference<ThemeMode>(Keys.theme) ?: defaults.theme,
    dynamicColor = value(Keys.dynamicColor) ?: defaults.dynamicColor,
    wifiOnly = value(Keys.wifiOnly) ?: defaults.wifiOnly,
)

private inline fun <reified T : Enum<T>> Preferences.enumPreference(key: Preferences.Key<String>): T? {
    val name = value(key) ?: return null
    return enumValues<T>().firstOrNull { it.name == name }
}

private inline fun <reified T> Preferences.value(key: Preferences.Key<T>): T? = asMap()[key] as? T

private fun <T> MutablePreferences.setOrRemove(key: Preferences.Key<T>, value: T?) {
    if (value == null) remove(key) else this[key] = value
}
