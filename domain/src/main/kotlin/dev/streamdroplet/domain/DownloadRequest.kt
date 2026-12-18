package dev.streamdroplet.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class DownloadRequest(
    val version: Int = 1,
    val source: SourceRef,
    val output: OutputChoice,
    val streams: StreamPick?,
    val embedCover: Boolean,
    val embedMetadata: Boolean = true,
)

object Requests {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        classDiscriminator = "type"
    }

    fun encode(request: DownloadRequest): String = json.encodeToString(request)

    fun decode(text: String): DownloadRequest = json.decodeFromString(text)

    fun outputSignature(output: OutputChoice): String = when (output) {
        is OutputChoice.Video -> "video/${output.container.ext}/${output.quality.tier ?: "best"}"
        is OutputChoice.Audio -> "audio/${output.format.ext}/${output.bitrateKbps ?: "original"}"
    }

    fun activeKey(request: DownloadRequest): String = "${request.source.key.value}|${outputSignature(request.output)}"

    fun formatLabel(output: OutputChoice): String = when (output) {
        is OutputChoice.Video -> "${output.container.label} · ${output.quality.tier?.let { "${it}p" } ?: "Best"}"
        is OutputChoice.Audio -> when (output.format) {
            AudioFormat.FLAC, AudioFormat.WAV -> output.format.label
            else -> "${output.format.label} · ${output.bitrateKbps?.let { "$it kbps" } ?: "Original"}"
        }
    }

    private val VideoContainer.label: String
        get() = when (this) {
            VideoContainer.MP4 -> "MP4"
            VideoContainer.MKV -> "MKV"
            VideoContainer.WEBM -> "WebM"
        }

    private val AudioFormat.label: String
        get() = when (this) {
            AudioFormat.MP3 -> "MP3"
            AudioFormat.M4A -> "M4A"
            AudioFormat.OPUS -> "Opus"
            AudioFormat.FLAC -> "FLAC"
            AudioFormat.WAV -> "WAV"
        }
}
