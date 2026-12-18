package dev.streamdroplet.domain

data class DownloadDefaults(
    val mode: MediaKind? = null,
    val videoContainer: VideoContainer? = null,
    val videoQuality: VideoQuality? = null,
    val audioFormat: AudioFormat? = null,
    val mp3Bitrate: Int = 320,
    val m4aBitrate: Int? = null,
    val embedCoverAudio: Boolean = true
) {
    fun choice(options: OutputOptions, kind: MediaKind? = mode): OutputChoice {
        val automatic = FormatSelector.defaultChoice(options)
        val selected = when (kind ?: automatic.mediaKind) {
            MediaKind.VIDEO -> video(options) ?: audio(options)
            MediaKind.AUDIO -> audio(options) ?: video(options)
        }
        return selected ?: automatic
    }

    /** The output a review of many links starts with. It knows no link's formats, so unset preferences fall back to MP4 1080p and MP3. */
    fun reviewChoice(kind: MediaKind? = mode): OutputChoice = when (kind) {
        MediaKind.AUDIO -> (audioFormat ?: AudioFormat.MP3).let { OutputChoice.Audio(it, bitrate(it)) }
        MediaKind.VIDEO, null -> OutputChoice.Video(videoContainer ?: VideoContainer.MP4, videoQuality ?: VideoQuality.P1080)
    }

    /** Whether a download with [output] embeds its cover. Only audio does, and only when the setting allows it. */
    fun embedCover(output: OutputChoice): Boolean = output is OutputChoice.Audio && embedCoverAudio

    private fun bitrate(format: AudioFormat): Int? = when (format) {
        AudioFormat.MP3 -> mp3Bitrate
        AudioFormat.M4A -> m4aBitrate
        else -> null
    }

    private fun video(options: OutputOptions): OutputChoice.Video? {
        val recommended = options.recommendedVideo?.choice as? OutputChoice.Video
        val container = videoContainer?.takeIf { options.video[it].orEmpty().isNotEmpty() }
            ?: recommended?.container
            ?: VideoContainer.entries.firstOrNull { options.video[it].orEmpty().isNotEmpty() }
            ?: return null
        val rows = options.video[container].orEmpty()
        val target = videoQuality?.tier
        val tier = target?.let {
            val available = rows.map { it.quality }.filter { it.tier != null }.sortedByDescending { it.tier }
            available.firstOrNull { (it.tier ?: 0) <= target } ?: available.lastOrNull()
        }
        val quality = tier ?: FormatSelector.defaultQuality(rows) ?: return null
        return OutputChoice.Video(container, quality)
    }

    fun audio(options: OutputOptions, format: AudioFormat? = audioFormat): OutputChoice.Audio? {
        val recommended = options.recommendedAudio?.choice as? OutputChoice.Audio
        val selected = format?.takeIf { options.audio[it].orEmpty().isNotEmpty() }
            ?: recommended?.format
            ?: AudioFormat.entries.firstOrNull { options.audio[it].orEmpty().isNotEmpty() }
            ?: return null
        val bitrate = bitrate(selected)
        val rows = options.audio[selected].orEmpty()
        val row = rows.firstOrNull { it.bitrateKbps == bitrate }
            ?: rows.maxByOrNull { it.bitrateKbps ?: 0 }
            ?: return null
        return OutputChoice.Audio(selected, row.bitrateKbps)
    }
}
