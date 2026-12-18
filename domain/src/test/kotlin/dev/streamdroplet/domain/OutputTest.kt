package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class OutputTest {
    private val mp4 = OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080)
    private val mkv = OutputChoice.Video(VideoContainer.MKV, VideoQuality.BEST)
    private val mp3 = OutputChoice.Audio(AudioFormat.MP3, 320)
    private val opus = OutputChoice.Audio(AudioFormat.OPUS, null)

    @Test
    fun videoIsSavedInMoviesWithTheContainerMimeType() {
        assertEquals(MediaKind.VIDEO, mp4.mediaKind)
        assertEquals("video/mp4", mp4.mimeType)
        assertEquals("video/x-matroska", mkv.mimeType)
        assertEquals("Movies/StreamDroplet", mp4.relativePath)
        assertEquals("Movies/StreamDroplet", mkv.relativePath)
    }

    @Test
    fun audioIsSavedInMusicWithTheFormatMimeType() {
        assertEquals(MediaKind.AUDIO, mp3.mediaKind)
        assertEquals("audio/mpeg", mp3.mimeType)
        assertEquals("audio/ogg", opus.mimeType)
        assertEquals("Music/StreamDroplet", mp3.relativePath)
        assertEquals("Music/StreamDroplet", opus.relativePath)
    }

    @Test
    fun savedFolderComesFromTheTopFolderWithOrWithoutATrailingSlash() {
        assertEquals(SavedFolder.MOVIES, savedFolderForPath("Movies/StreamDroplet/"))
        assertEquals(SavedFolder.MOVIES, savedFolderForPath("Movies/StreamDroplet"))
        assertEquals(SavedFolder.MUSIC, savedFolderForPath("Music/StreamDroplet/"))
        assertEquals(SavedFolder.MUSIC, savedFolderForPath("music/StreamDroplet"))
        assertEquals(SavedFolder.DOWNLOADS, savedFolderForPath("Download/StreamDroplet/"))
        assertEquals(SavedFolder.MOVIES, savedFolderForPath("Movies/"))
    }

    @Test
    fun anUnknownTopFolderCountsAsDownloads() {
        assertEquals(SavedFolder.DOWNLOADS, savedFolderForPath("MoviesOld/StreamDroplet/"))
        assertEquals(SavedFolder.DOWNLOADS, savedFolderForPath("DCIM/Movies/"))
        assertEquals(SavedFolder.DOWNLOADS, savedFolderForPath(""))
    }

    @Test
    fun theLibraryShowsTheTitleWhenTheFileKeptItsName() {
        assertEquals("Clip", libraryDisplayTitle("Clip", "Clip.mp4"))
        assertEquals("A: B", libraryDisplayTitle("A: B", "A_ B.mp4"))
        assertEquals("Clip (2020)", libraryDisplayTitle("Clip (2020)", "Clip (2020).mp4"))
        assertEquals("A: B (2020)", libraryDisplayTitle("A: B (2020)", "A_ B (2020).mp4"))
    }

    @Test
    fun theLibraryShowsTheFileNameWhenMediaStoreRenamedTheFile() {
        assertEquals("Clip (1)", libraryDisplayTitle("Clip", "Clip (1).mp4"))
        assertEquals("A_ B (2)", libraryDisplayTitle("A: B", "A_ B (2).mp4"))
        assertEquals("Clip (1) (1)", libraryDisplayTitle("Clip (1)", "Clip (1) (1).mp4"))
        assertEquals("A_ B (2020) (1)", libraryDisplayTitle("A: B (2020)", "A_ B (2020) (1).mp4"))
    }

    @Test
    fun theLibraryShowsTheFileNameWhenTheTitleIsBlank() {
        assertEquals("Clip", libraryDisplayTitle("", "Clip.mp4"))
        assertEquals("Clip", libraryDisplayTitle("  ", "Clip"))
        assertEquals(".mp4", libraryDisplayTitle("", ".mp4"))
    }
}
