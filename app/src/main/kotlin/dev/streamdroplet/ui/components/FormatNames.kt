package dev.streamdroplet.ui.components

import androidx.annotation.StringRes
import dev.streamdroplet.R
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.VideoContainer

internal val VideoContainer.nameRes: Int
    @StringRes get() = when (this) {
        VideoContainer.MP4 -> R.string.format_mp4
        VideoContainer.MKV -> R.string.format_mkv
        VideoContainer.WEBM -> R.string.format_webm
    }

internal val AudioFormat.nameRes: Int
    @StringRes get() = when (this) {
        AudioFormat.MP3 -> R.string.format_mp3
        AudioFormat.M4A -> R.string.format_m4a
        AudioFormat.OPUS -> R.string.format_opus
        AudioFormat.FLAC -> R.string.format_flac
        AudioFormat.WAV -> R.string.format_wav
    }
