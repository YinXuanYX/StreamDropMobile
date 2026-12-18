package dev.streamdroplet.domain

import java.net.URI
import kotlin.math.roundToInt
import kotlin.math.roundToLong

object FormatSelector {
    private val tiers = VideoQuality.entries.mapNotNull { quality -> quality.tier?.let { quality to it } }
    private val codecOrder = mapOf(
        VideoContainer.MP4 to listOf("H.264", "HEVC", "VP9", "AV1"),
        VideoContainer.WEBM to listOf("AV1", "VP9", "VP8"),
        VideoContainer.MKV to listOf("AV1", "VP9", "HEVC", "H.264")
    )
    private val webmAudio = setOf("opus", "vorbis")
    private val losslessCodecs = setOf("flac", "alac", "wav", "aiff", "ape", "wv", "wavpack", "tta", "tak", "mlp", "truehd")

    fun options(info: MediaInfo): OutputOptions {
        val formats = info.formats.filter {
            !it.hasDrm && it.formatNote != "storyboard" && it.ext != "mhtml" && (it.vcodec != null || it.acodec != null)
        }
        val video = formats.filter { it.vcodec != null }
        val audioOnly = formats.filter { it.vcodec == null }
        val audioSources = audioOnly.ifEmpty { formats.filter { it.acodec != null } }
        val allowLossless = !isYouTube(info)
        val duration = info.durationSec
        val videoMap = VideoContainer.entries.associateWith { videoOptions(it, video, audioOnly, duration, allowLossless) }
        val audioMap = audioOptions(audioSources, duration, allowLossless)
        val formatsById = formats.associateBy { it.id }
        val hasLossless = allowLossless && audioSources.any { isLosslessCodec(it.acodec) }
        return OutputOptions(
            video = videoMap,
            audio = audioMap,
            recommendedVideo = recommendVideo(info, videoMap, formatsById),
            recommendedAudio = recommendAudio(info, audioSources, audioMap),
            hasLosslessAudioSource = hasLossless
        )
    }

    fun defaultChoice(options: OutputOptions): OutputChoice =
        options.recommended?.choice
            ?: defaultQuality(options.video[VideoContainer.MP4].orEmpty())?.let { OutputChoice.Video(VideoContainer.MP4, it) }
            ?: OutputChoice.Audio(AudioFormat.MP3, 320)

    fun defaultQuality(options: List<VideoOption>): VideoQuality? {
        val qualities = options.map { it.quality }
        return VideoQuality.BEST.takeIf { it in qualities }
            ?: qualities.maxByOrNull { it.tier ?: 0 }
    }

    private fun recommendVideo(
        info: MediaInfo,
        videoMap: Map<VideoContainer, List<VideoOption>>,
        formatsById: Map<String, MediaFormat>
    ): Recommendation? {
        data class Candidate(
            val container: VideoContainer,
            val option: VideoOption,
            val video: MediaFormat?,
            val audio: MediaFormat?
        )

        val candidates = VideoContainer.entries.mapNotNull { container ->
            val list = videoMap[container].orEmpty()
            val option = list.firstOrNull { it.quality == VideoQuality.BEST } ?: list.firstOrNull() ?: return@mapNotNull null
            val video = option.pick.videoId?.let(formatsById::get)
            val audio = option.pick.audioId?.let(formatsById::get) ?: video?.takeIf { it.acodec != null }
            Candidate(container, option, video, audio)
        }
        val allowLossless = !isYouTube(info)
        val winner = candidates.minWithOrNull(
            compareByDescending<Candidate> { it.video?.let(::shortEdge) ?: 0 }
                .thenByDescending { it.video?.fps ?: 0.0 }
                .thenByDescending { it.video?.let(::isHdr) == true }
                .thenByDescending { !it.option.pick.encodeAudioToAac }
                .thenByDescending { allowLossless && it.audio != null && isLosslessCodec(it.audio.acodec) }
                .thenByDescending { it.audio?.channels ?: 0 }
                .thenBy { containerOrder(it.container) }
        ) ?: return null
        val reason = if (winner.container == VideoContainer.MP4 && !winner.option.pick.encodeAudioToAac) {
            RecommendationReason.BEST_VIDEO_COMPATIBLE
        } else {
            RecommendationReason.BEST_VIDEO_NATIVE
        }
        return Recommendation(OutputChoice.Video(winner.container, winner.option.quality), reason)
    }

    private fun recommendAudio(
        info: MediaInfo,
        audioSources: List<MediaFormat>,
        audioMap: Map<AudioFormat, List<AudioOption>>
    ): Recommendation? {
        if (audioMap.isEmpty()) return null
        val allowLossless = !isYouTube(info)
        val pool = if (allowLossless) audioSources else audioSources.filterNot { isLosslessCodec(it.acodec) }.ifEmpty { audioSources }
        val best = best(pool, allowLossless) ?: return null
        return when {
            allowLossless && isLosslessCodec(best.acodec) && audioMap[AudioFormat.FLAC].orEmpty().isNotEmpty() ->
                Recommendation(OutputChoice.Audio(AudioFormat.FLAC, null), RecommendationReason.AUDIO_LOSSLESS)
            isAac(best) && audioMap[AudioFormat.M4A].orEmpty().any { it.bitrateKbps == null } ->
                Recommendation(OutputChoice.Audio(AudioFormat.M4A, null), RecommendationReason.AUDIO_ORIGINAL)
            best.acodec.equals("opus", ignoreCase = true) && audioMap[AudioFormat.OPUS].orEmpty().isNotEmpty() ->
                Recommendation(OutputChoice.Audio(AudioFormat.OPUS, null), RecommendationReason.AUDIO_ORIGINAL)
            best.acodec.equals("mp3", ignoreCase = true) && audioMap[AudioFormat.MP3].orEmpty().isNotEmpty() ->
                Recommendation(OutputChoice.Audio(AudioFormat.MP3, 320), RecommendationReason.AUDIO_ORIGINAL)
            audioMap[AudioFormat.M4A].orEmpty().any { it.bitrateKbps == 256 } ->
                Recommendation(OutputChoice.Audio(AudioFormat.M4A, 256), RecommendationReason.AUDIO_HIGH_BITRATE)
            else ->
                Recommendation(OutputChoice.Audio(AudioFormat.MP3, 320), RecommendationReason.AUDIO_HIGH_BITRATE)
        }
    }

    private fun containerOrder(container: VideoContainer): Int = when (container) {
        VideoContainer.MP4 -> 0
        VideoContainer.MKV -> 1
        VideoContainer.WEBM -> 2
    }

    private fun videoOptions(
        container: VideoContainer,
        video: List<MediaFormat>,
        audio: List<MediaFormat>,
        duration: Double?,
        allowLossless: Boolean
    ): List<VideoOption> {
        val sounds = if (container == VideoContainer.WEBM) audio.filter(::fitsWebm) else audio
        val silent = audio.isEmpty() && video.none { it.acodec != null }
        val ranked = video.filter {
            when (container) {
                VideoContainer.WEBM -> fitsWebm(it) && (it.acodec != null || sounds.isNotEmpty() || silent)
                VideoContainer.MP4 -> it.vcodec != UNKNOWN_VIDEO_CODEC || it.ext == container.ext
                VideoContainer.MKV -> true
            }
        }.sortedWith(videoRank(container))
        return VideoQuality.entries.mapNotNull { quality ->
            ranked.firstOrNull { quality == VideoQuality.BEST || tier(it) == quality }
                ?.let { videoOption(container, quality, it, sounds, duration, allowLossless) }
        }
    }

    private fun videoOption(
        container: VideoContainer,
        quality: VideoQuality,
        video: MediaFormat,
        audio: List<MediaFormat>,
        duration: Double?,
        allowLossless: Boolean
    ): VideoOption {
        val sound = when {
            video.acodec != null -> null
            container == VideoContainer.MP4 -> best(audio.filter(::isAac), allowLossless = false) ?: best(audio, allowLossless)
            else -> best(audio, allowLossless)
        }
        val encode = container == VideoContainer.MP4 && sound != null && !isAac(sound)
        val soundSize = when {
            sound == null -> null
            encode -> bitrate(192.0, duration)
            else -> part(sound, duration)
        }
        return VideoOption(
            quality = quality,
            pick = StreamPick(video.id, sound?.id, encode),
            resolution = quality.tier ?: tier(video)?.tier ?: video.height,
            codec = codecName(video.vcodec),
            size = total(listOfNotNull(part(video, duration), soundSize))
        )
    }

    private fun audioOptions(audio: List<MediaFormat>, duration: Double?, allowLossless: Boolean): Map<AudioFormat, List<AudioOption>> {
        val best = best(audio, allowLossless) ?: return emptyMap()
        val aac = best(audio.filter(::isAac), allowLossless = false)
        val opus = best(audio.filter { it.acodec == "opus" }, allowLossless = false)

        fun option(format: AudioFormat, kbps: Int?, source: MediaFormat, size: SizeEstimate) =
            AudioOption(format, kbps, source.id, size, format.holdsCover)

        fun encoded(format: AudioFormat, kbps: Int): AudioOption {
            if (format == AudioFormat.MP3 && best.acodec == "mp3") {
                val rate = (best.abr ?: best.tbr?.takeIf { best.vcodec == null })?.roundToInt()?.takeIf { it > 0 }
                return option(format, kbps, best, part(best, duration)).copy(copiedKbps = rate)
            }
            return option(format, kbps, best, bitrate(kbps.toDouble(), duration))
        }

        fun lossless(format: AudioFormat, ratio: Double): AudioOption {
            val size = duration?.let { SizeEstimate.About(((best.asr ?: 48000) * (best.channels ?: 2) * 2 * it * ratio).roundToLong()) }
            return option(format, null, best, size ?: SizeEstimate.Unknown)
        }

        return mapOf(
            AudioFormat.MP3 to listOf(128, 192, 256, 320).map { encoded(AudioFormat.MP3, it) },
            AudioFormat.M4A to listOfNotNull(aac?.let { option(AudioFormat.M4A, null, it, part(it, duration)) }) +
                listOf(128, 192, 256).map { encoded(AudioFormat.M4A, it) },
            AudioFormat.OPUS to listOf(
                if (opus != null) option(AudioFormat.OPUS, null, opus, part(opus, duration))
                else option(AudioFormat.OPUS, null, best, bitrate(best.abr, duration))
            ),
            AudioFormat.FLAC to listOf(lossless(AudioFormat.FLAC, 0.55)),
            AudioFormat.WAV to listOf(lossless(AudioFormat.WAV, 1.0))
        )
    }

    private fun videoRank(container: VideoContainer): Comparator<MediaFormat> {
        val order = codecOrder.getValue(container)
        return compareByDescending<MediaFormat> { shortEdge(it) }
            .thenByDescending { it.fps ?: 0.0 }
            .thenBy { format ->
                val index = order.indexOf(codecName(format.vcodec)).let { if (it < 0) order.size else it }
                if (container == VideoContainer.MP4 && isHdr(format)) index + order.size + 1 else index
            }
            .thenBy { it.protocol?.startsWith("m3u8") == true }
            .thenByDescending { it.tbr ?: 0.0 }
    }

    private fun audioRank(allowLossless: Boolean): Comparator<MediaFormat> =
        compareByDescending<MediaFormat> { it.languagePreference ?: -1 }
            .thenBy { it.isDrc }
            .thenByDescending { it.channels ?: 0 }
            .thenByDescending { allowLossless && isLosslessCodec(it.acodec) }
            .thenByDescending { it.abr ?: it.tbr ?: 0.0 }

    private fun tier(format: MediaFormat): VideoQuality? {
        val edges = listOfNotNull(format.width, format.height)
        val short = edges.minOrNull() ?: return null
        val long = edges.max()
        return tiers.firstOrNull { (_, t) -> short >= 0.9 * t || long >= 0.98 * t * 16 / 9 }?.first
    }

    private fun shortEdge(format: MediaFormat): Int = listOfNotNull(format.width, format.height).minOrNull() ?: 0

    private fun isHdr(format: MediaFormat): Boolean = format.dynamicRange?.equals("SDR", ignoreCase = true) == false

    private fun isAac(format: MediaFormat): Boolean = format.acodec?.startsWith("mp4a") == true || format.acodec == "aac"

    private fun isLosslessCodec(codec: String?): Boolean {
        val base = codec?.lowercase()?.substringBefore('.') ?: return false
        return base in losslessCodecs || base.startsWith("pcm")
    }

    private fun isYouTube(info: MediaInfo): Boolean {
        if (info.extractorKey.startsWith("youtube", ignoreCase = true)) return true
        val host = info.webpageUrl?.let { runCatching { URI(it).host }.getOrNull() }?.lowercase() ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")
    }

    private fun fitsWebm(format: MediaFormat): Boolean = format.ext == "webm" &&
        (format.vcodec == null || codecName(format.vcodec) in codecOrder.getValue(VideoContainer.WEBM)) &&
        (format.acodec == null || format.acodec in webmAudio)

    private fun best(audio: List<MediaFormat>, allowLossless: Boolean): MediaFormat? =
        audio.minWithOrNull(audioRank(allowLossless))

    private fun part(format: MediaFormat, duration: Double?): SizeEstimate =
        format.filesize?.let { SizeEstimate.Exact(it) }
            ?: format.filesizeApprox?.let { SizeEstimate.About(it) }
            ?: bitrate(format.tbr, duration)

    private fun bitrate(kbps: Double?, duration: Double?): SizeEstimate =
        if (kbps == null || duration == null) SizeEstimate.Unknown else SizeEstimate.About((kbps * duration * 125).roundToLong())

    private fun total(parts: List<SizeEstimate>): SizeEstimate {
        val bytes = parts.sumOf {
            when (it) {
                is SizeEstimate.Exact -> it.bytes
                is SizeEstimate.About -> it.bytes
                SizeEstimate.Unknown -> 0L
            }
        }
        return when {
            parts.any { it == SizeEstimate.Unknown } -> SizeEstimate.Unknown
            parts.all { it is SizeEstimate.Exact } -> SizeEstimate.Exact(bytes)
            else -> SizeEstimate.About(bytes)
        }
    }
}
