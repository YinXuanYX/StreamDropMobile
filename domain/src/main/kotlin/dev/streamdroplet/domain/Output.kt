package dev.streamdroplet.domain

import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class MediaKind { VIDEO, AUDIO }

@Serializable
enum class VideoContainer(val ext: String, val mime: String, val holdsCover: Boolean) {
    MP4("mp4", "video/mp4", true),
    MKV("mkv", "video/x-matroska", true),
    WEBM("webm", "video/webm", false)
}

@Serializable
enum class VideoQuality(val tier: Int?) { BEST(null), P2160(2160), P1440(1440), P1080(1080), P720(720), P480(480), P360(360) }

@Serializable
enum class AudioFormat(val ext: String, val mime: String, val holdsCover: Boolean) {
    MP3("mp3", "audio/mpeg", true),
    M4A("m4a", "audio/mp4", true),
    OPUS("opus", "audio/ogg", true),
    FLAC("flac", "audio/flac", true),
    WAV("wav", "audio/x-wav", false)
}

@Serializable
sealed interface OutputChoice {
    @Serializable
    @SerialName("video")
    data class Video(val container: VideoContainer, val quality: VideoQuality) : OutputChoice

    @Serializable
    @SerialName("audio")
    data class Audio(val format: AudioFormat, val bitrateKbps: Int?) : OutputChoice
}

val OutputChoice.mediaKind: MediaKind
    get() = when (this) {
        is OutputChoice.Video -> MediaKind.VIDEO
        is OutputChoice.Audio -> MediaKind.AUDIO
    }

val OutputChoice.mimeType: String
    get() = when (this) {
        is OutputChoice.Video -> container.mime
        is OutputChoice.Audio -> format.mime
    }

enum class SavedFolder(val relativePath: String) {
    MOVIES("Movies/StreamDroplet"),
    MUSIC("Music/StreamDroplet"),
    DOWNLOADS("Download/StreamDroplet")
}

val OutputChoice.relativePath: String
    get() = when (mediaKind) {
        MediaKind.VIDEO -> SavedFolder.MOVIES
        MediaKind.AUDIO -> SavedFolder.MUSIC
    }.relativePath

fun savedFolderForPath(relativePath: String): SavedFolder {
    val top = relativePath.substringBefore('/')
    return SavedFolder.entries.firstOrNull { it.relativePath.substringBefore('/').equals(top, ignoreCase = true) } ?: SavedFolder.DOWNLOADS
}

private val collisionSuffix = Regex(""" \(\d+\)$""")

/** MediaStore renames a file whose name is taken, such as to "Clip (1).mp4". The Library then shows the new name. */
fun libraryDisplayTitle(title: String, displayName: String): String {
    val base = displayName.substringBeforeLast('.').ifBlank { displayName }
    if (title.isBlank()) return base
    val suffix = collisionSuffix.find(base)?.value
    val renamed = (base != title && base.startsWith(title)) || (suffix != null && !title.endsWith(suffix))
    return if (renamed) base else title
}

@Serializable
data class StreamPick(val videoId: String?, val audioId: String?, val encodeAudioToAac: Boolean)

sealed interface SizeEstimate {
    data class Exact(val bytes: Long) : SizeEstimate
    data class About(val bytes: Long) : SizeEstimate
    data object Unknown : SizeEstimate
}

data class VideoOption(
    val quality: VideoQuality,
    val pick: StreamPick,
    val resolution: Int?,
    val codec: String,
    val size: SizeEstimate
) {
    val heading: String
        get() = listOfNotNull("Best".takeIf { quality == VideoQuality.BEST }, resolution?.let { "${it}p" }).joinToString(" · ")

    val note: String?
        get() = "audio converted to AAC".takeIf { pick.encodeAudioToAac }

    val label: String
        get() = listOfNotNull(heading, codec.ifEmpty { null }, note).joinToString(" · ")
}

data class AudioOption(
    val format: AudioFormat,
    val bitrateKbps: Int?,
    val sourceId: String,
    val size: SizeEstimate,
    val coverSupported: Boolean,
    val copiedKbps: Int? = null
)

enum class RecommendationReason {
    BEST_VIDEO_COMPATIBLE,
    BEST_VIDEO_NATIVE,
    AUDIO_LOSSLESS,
    AUDIO_ORIGINAL,
    AUDIO_HIGH_BITRATE
}

data class Recommendation(val choice: OutputChoice, val reason: RecommendationReason)

data class OutputOptions(
    val video: Map<VideoContainer, List<VideoOption>>,
    val audio: Map<AudioFormat, List<AudioOption>>,
    val recommendedVideo: Recommendation? = null,
    val recommendedAudio: Recommendation? = null,
    val hasLosslessAudioSource: Boolean = false
) {
    val recommended: Recommendation?
        get() = recommendedVideo ?: recommendedAudio
}

object Sizes {
    fun label(bytes: Long): String {
        if (bytes < 1_000_000_000) return "${maxOf(1, (bytes + 500_000) / 1_000_000)} MB"
        val tenths = (bytes + 50_000_000) / 100_000_000
        return String.format(Locale.ROOT, "%d.%d GB", tenths / 10, tenths % 10)
    }
}

object Durations {
    fun label(seconds: Double): String {
        val total = seconds.toLong()
        val hours = total / 3600
        val minutes = total % 3600 / 60
        val rest = total % 60
        return if (hours == 0L) {
            String.format(Locale.ROOT, "%d:%02d", minutes, rest)
        } else {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, rest)
        }
    }
}

fun codecName(codec: String?): String {
    val lower = codec?.lowercase() ?: return ""
    return when {
        lower == UNKNOWN_VIDEO_CODEC -> ""
        lower == "h264" || lower.startsWith("avc1") -> "H.264"
        lower == "h265" || lower == "bytevc1" || lower.startsWith("hev1") || lower.startsWith("hvc1") -> "HEVC"
        lower.startsWith("vp9") || lower.startsWith("vp09") -> "VP9"
        lower.startsWith("av01") -> "AV1"
        lower.startsWith("vp8") -> "VP8"
        else -> codec.substringBefore('.').uppercase(Locale.ROOT)
    }
}
