package dev.streamdroplet.domain

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json

object Argv {
    private val utc = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC)
    private val signedParameter = Regex("([?&](?:sig|lsig|expire|signature|token)=)[^&\\s'\"]+", RegexOption.IGNORE_CASE)
    private val cookieHeader = Regex("((?:set-)?cookie:\\s*)[^\\r\\n]+", RegexOption.IGNORE_CASE)

    /** Analysis reads at most this many collection entries, and each Load more reads the next window of this size. */
    const val PAGE_SIZE = 200

    fun analysis(cacheDir: String, cookies: String? = null): List<String> =
        shared(cacheDir, cookies) +
            listOf("-J", "--no-playlist", "--flat-playlist", "--lazy-playlist", "-I", "1:$PAGE_SIZE", "--ignore-no-formats-error", "--")

    fun loadMore(cacheDir: String, window: IntRange, cookies: String? = null): List<String> {
        require(window.first >= 1 && !window.isEmpty()) { "Load more needs a window of playlist indexes from 1" }
        return shared(cacheDir, cookies) +
            listOf("-J", "--yes-playlist", "--flat-playlist", "--lazy-playlist", "-I", "${window.first}:${window.last}", "--")
    }

    fun download(
        request: DownloadRequest,
        cacheDir: String,
        workDir: String,
        claimedAtUtc: String,
        cookies: String? = null
    ): List<String> = shared(cacheDir, cookies) + base(workDir.trimEnd('/'), request.embedMetadata) + output(request, claimedAtUtc) + "--"

    fun formatUtc(epochMs: Long): String = utc.format(Instant.ofEpochMilli(epochMs))

    fun redact(text: String, appRoots: List<String> = emptyList()): String {
        val roots = appRoots.map { it.trimEnd('/') }.filter { it.isNotBlank() }.sortedByDescending { it.length }
        return roots.fold(text) { redacted, root -> redacted.replace(root, "<app>") }
            .replace(signedParameter, "$1<redacted>")
            .replace(cookieHeader, "$1<redacted>")
    }

    fun redact(args: List<String>, appRoots: List<String> = emptyList()): List<String> = args.map { redact(it, appRoots) }

    fun formatArgvLogLine(args: List<String>, appRoots: List<String> = emptyList()): String =
        "argv=" + Json.encodeToString(redact(args, appRoots))

    fun cookies(path: String): List<String> = listOf("--cookies", path)

    private fun shared(cacheDir: String, cookies: String?): List<String> =
        listOf("--ignore-config", "--cache-dir", cacheDir) + if (cookies == null) emptyList() else cookies(cookies)

    private fun base(work: String, embedMetadata: Boolean): List<String> = buildList {
        addAll(listOf("--no-playlist", "-I", "1"))
        addAll(listOf("--no-mtime", "--newline", "--part", "--continue", "-N", "4"))
        addAll(listOf("--retries", "30", "--fragment-retries", "30"))
        addAll(listOf("--retry-sleep", "http:exp=1:20", "--retry-sleep", "fragment:exp=1:20"))
        add("--abort-on-unavailable-fragments")
        if (embedMetadata) add("--embed-metadata")
        add("--progress-template")
        add(
            "download:[sd] %(progress.status)s %(progress.downloaded_bytes)s %(progress.total_bytes)s " +
                "%(progress.total_bytes_estimate)s %(progress.speed)s %(progress.eta)s %(info.format_id)s"
        )
        addAll(listOf("--progress-template", "postprocess:[sdpp] %(progress.postprocessor)s %(progress.status)s"))
        addAll(listOf("-P", "home:$work", "-P", "temp:$work/tmp"))
        addAll(listOf("-o", "%(title,id).150B.%(ext)s"))
        addAll(listOf("--print-to-file", "after_move:filepath", "$work/outputs.txt"))
        addAll(listOf("--print-to-file", "after_move:%(playlist_index|NA)d", "$work/playlist-index.txt"))
    }

    private fun output(request: DownloadRequest, claimedAtUtc: String): List<String> = when (val output = request.output) {
        is OutputChoice.Video -> video(request, output, claimedAtUtc)
        is OutputChoice.Audio -> audio(request, output)
    }

    private fun video(request: DownloadRequest, output: OutputChoice.Video, claimedAtUtc: String): List<String> = buildList {
        val container = output.container
        val fallback = when (container) {
            VideoContainer.MP4 -> "bv*+ba[acodec^=mp4a]/bv*+ba/b"
            VideoContainer.MKV -> "bv*+ba/b"
            VideoContainer.WEBM -> "bv*[ext=webm]+ba[ext=webm]/b[ext=webm]"
        }
        val codecs = when (container) {
            VideoContainer.MP4 -> ",vcodec:h264,acodec:aac"
            VideoContainer.MKV, VideoContainer.WEBM -> ""
        }
        val resolution = output.quality.tier?.let { "res:$it" } ?: "res"
        addAll(listOf("-f", listOfNotNull(pickedIds(request.streams), fallback).joinToString("/")))
        addAll(listOf("-S", resolution + codecs))
        addAll(listOf("--merge-output-format", container.ext, "--remux-video", container.ext))
        if (container == VideoContainer.MP4) {
            val encodeAudio = if (request.streams?.encodeAudioToAac == true) "-c:v copy -c:a aac -b:a 192k " else ""
            addAll(listOf("--postprocessor-args", "Merger+ffmpeg_o:$encodeAudio-metadata creation_time=$claimedAtUtc"))
            // ffmpeg drops creation_time when it copies a file, so the tag pass after the merge must set it again.
            addAll(listOf("--postprocessor-args", "Metadata+ffmpeg_o:-metadata creation_time=$claimedAtUtc"))
        }
        addAll(cover(request, container.holdsCover))
    }

    private fun audio(request: DownloadRequest, output: OutputChoice.Audio): List<String> = buildList {
        val format = output.format
        val bitrate = output.bitrateKbps
        val fallback = when (format) {
            AudioFormat.MP3, AudioFormat.FLAC, AudioFormat.WAV -> "ba/b"
            AudioFormat.M4A -> if (bitrate == null) "ba[acodec^=mp4a]/ba/b" else "ba/b"
            AudioFormat.OPUS -> "ba[acodec=opus]/ba/b"
        }
        when (format) {
            AudioFormat.MP3 -> require(bitrate != null) { "MP3 needs a bitrate" }
            AudioFormat.M4A -> Unit
            AudioFormat.OPUS, AudioFormat.FLAC, AudioFormat.WAV -> require(bitrate == null) { "$format takes no bitrate" }
        }
        addAll(listOf("-f", listOfNotNull(request.streams?.audioId, fallback).joinToString("/")))
        addAll(listOf("-x", "--audio-format", format.ext))
        if (bitrate != null) addAll(listOf("--audio-quality", "${bitrate}K"))
        if (format == AudioFormat.M4A && bitrate != null) {
            addAll(listOf("--postprocessor-args", "ExtractAudio+ffmpeg_o:-c:a aac -b:a ${bitrate}k"))
            // yt-dlp leaves an AAC file named .m4a as it is and ignores the bitrate. Under the name .mp4 it encodes the same file once.
            addAll(listOf("--replace-in-metadata", "video:ext", "^m4a$", "mp4"))
        }
        addAll(cover(request, format.holdsCover))
    }

    private fun cover(request: DownloadRequest, holdsCover: Boolean): List<String> =
        if (request.embedCover && holdsCover) listOf("--embed-thumbnail", "--convert-thumbnails", "jpg") else emptyList()

    private fun pickedIds(streams: StreamPick?): String? {
        val videoId = streams?.videoId ?: return null
        return listOfNotNull(videoId, streams.audioId).joinToString("+")
    }
}
