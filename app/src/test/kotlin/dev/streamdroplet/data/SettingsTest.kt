package dev.streamdroplet.data

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.streamdroplet.domain.Analysis
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadDefaults
import dev.streamdroplet.domain.FormatSelector
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.MediaInfoParser
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import dev.streamdroplet.ui.sheet.DraftState
import dev.streamdroplet.ui.sheet.request
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsTest {
    @get:Rule val folder = TemporaryFolder()

    private suspend fun withStore(block: suspend DataStore<Preferences>.() -> Unit) {
        val job = SupervisorJob()
        val file = folder.root.toOkioPath() / "settings.preferences_pb"
        val store = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file },
            scope = CoroutineScope(Dispatchers.IO + job)
        )
        try {
            store.block()
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun reopenedSettingsSelectFlacAndLaterEditsOnlyAffectNewDrafts() = runBlocking {
        val saved = AppSettings(
            downloads = DownloadDefaults(
                mode = MediaKind.AUDIO,
                videoContainer = VideoContainer.MKV,
                videoQuality = VideoQuality.P720,
                audioFormat = AudioFormat.FLAC,
                mp3Bitrate = 192,
                m4aBitrate = 128,
                embedCoverAudio = false
            ),
            theme = ThemeMode.DARK,
            dynamicColor = true,
            wifiOnly = true
        )
        withStore { updateAppSettings { saved } }
        withStore {
            val json = """{"id":"test","extractor_key":"Generic","formats":[
                {"format_id":"av","vcodec":"avc1","acodec":"aac","height":720,"width":1280}
            ]}"""
            val source = Links.parse("https://example.com/video").links.single()
            val info = (MediaInfoParser.parse(json) as Analysis.Item).info
            val options = FormatSelector.options(info)
            val restored = appSettings.first()
            assertEquals(saved, restored)
            val draft = DraftState.Ready(info, options, restored.downloads)
            val confirmed = checkNotNull(draft.request(source))
            assertEquals(OutputChoice.Audio(AudioFormat.FLAC, null), confirmed.output)
            assertFalse(confirmed.embedCover)
            val queued = Requests.encode(confirmed)

            updateAppSettings { it.copy(downloads = it.downloads.copy(mode = MediaKind.VIDEO)) }
            val next = DraftState.Ready(info, options, appSettings.first().downloads)
            assertEquals(OutputChoice.Video(VideoContainer.MKV, VideoQuality.P720), next.choice)
            assertEquals(queued, Requests.encode(checkNotNull(draft.request(source))))
            assertEquals(confirmed, Requests.decode(queued))
        }
    }

    @Test
    fun invalidValuesFallBackWithoutLosingOtherPreferences() = runBlocking {
        withStore {
            edit {
                it[stringPreferencesKey("audio_format")] = "FLAC"
                it[stringPreferencesKey("theme")] = "obsolete"
                it[intPreferencesKey("mp3_bitrate")] = 999
                it[stringPreferencesKey("dynamic_color")] = "wrong type"
                it[stringPreferencesKey("wifi_only")] = "wrong type"
            }
            assertEquals(AppSettings(downloads = DownloadDefaults(audioFormat = AudioFormat.FLAC)), appSettings.first())
            updateAppSettings { AppSettings() }
            assertEquals(AppSettings(), appSettings.first())
        }
    }
}
