package dev.streamdroplet.engine

import android.util.Log
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.MediaFormat
import dev.streamdroplet.domain.MediaInfo
import dev.streamdroplet.domain.SourceKind
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal fun extractYoutubeVideoId(url: String): String? {
    val source = Links.parse(url).links.singleOrNull() ?: return null
    if (source.kind != SourceKind.ITEM || !source.key.value.startsWith("youtube:")) return null
    return source.key.value.removePrefix("youtube:").takeIf { it.length == 11 }
}

private fun parseObject(json: String): JsonObject? = try {
    Json.parseToJsonElement(json) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

internal fun parsePlayerResponse(
    videoId: String,
    sourceUrl: String,
    json: String,
    userAgent: String,
    nowMs: Long = System.currentTimeMillis()
): CachedExtraction? {
    return parsePlayerResponse(videoId, sourceUrl, parseObject(json) ?: return null, userAgent, nowMs)
}

private fun parsePlayerResponse(
    videoId: String,
    sourceUrl: String,
    root: JsonObject,
    userAgent: String,
    nowMs: Long
): CachedExtraction? {
    val status = root["playabilityStatus"] as? JsonObject ?: return null
    val details = root["videoDetails"] as? JsonObject ?: return null
    if (status.field("status") != "OK" || (status["liveStreamability"] ?: JsonNull) != JsonNull ||
        details.field("isLiveContent") == "true" || details.field("isLive") == "true" ||
        details.field("isUpcoming") == "true" || details.field("videoId")?.let { it != videoId } == true
    ) return null
    val data = root["streamingData"] as? JsonObject ?: return null
    val lifetime = data.field("expiresInSeconds")?.toLongOrNull()?.coerceIn(0, 18_000) ?: 18_000L
    var expiry = nowMs + lifetime * 1000 - 120_000
    val headers = mapOf("User-Agent" to userAgent)
    val formats = mutableListOf<MediaFormat>()
    val streams = mutableMapOf<String, DirectStream>()
    for (raw in data.objects("adaptiveFormats") + data.objects("formats")) {
        val url = raw.field("url") ?: continue
        if (url.toHttpUrlOrNull() == null || (raw["drmFamilies"] ?: JsonNull) != JsonNull) continue
        val format = raw.mediaFormat(streams.keys) ?: continue
        formats += format
        streams[format.id] = DirectStream(
            format.id, url, format.ext, format.vcodec, format.acodec, format.filesize, headers, isDirectHttp = true
        )
        streamExpiryMs(url)?.let { expiry = minOf(expiry, it) }
    }

    dropVideoOnlyWithoutSeparateAudio(formats, streams)
    if (expiry <= nowMs || formats.none { it.vcodec != null }) return null
    val thumbnail = (details["thumbnail"] as? JsonObject)?.objects("thumbnails")
        ?.filter { !it.field("url").isNullOrBlank() }?.maxByOrNull { it.field("width")?.toIntOrNull() ?: 0 }
    val info = MediaInfo(
        id = videoId, extractorKey = "Youtube", title = details.field("title"), uploader = details.field("author"),
        durationSec = details.field("lengthSeconds")?.toDoubleOrNull(), thumbnailUrl = thumbnail?.field("url"),
        liveStatus = "not_live", webpageUrl = "https://www.youtube.com/watch?v=$videoId", formats = formats
    )
    return CachedExtraction(extractionSourceKey(sourceUrl), sourceUrl, null, nowMs, expiry, info, streams, null)
}

private fun dropVideoOnlyWithoutSeparateAudio(formats: MutableList<MediaFormat>, streams: MutableMap<String, DirectStream>) {
    if (formats.any { it.vcodec == null && it.acodec != null }) return
    formats.removeAll { it.acodec == null }
    streams.keys.retainAll(formats.map { it.id }.toSet())
}

private val codecPattern = Regex("""codecs\s*=\s*"([^"]+)"""")
private val unsafeTrackChars = Regex("[^A-Za-z0-9_-]")

private fun JsonObject.mediaFormat(existing: Set<String>): MediaFormat? {
    val mime = field("mimeType") ?: return null
    val ext = when (mime.substringBefore(';').trim()) {
        "video/mp4" -> "mp4"
        "audio/mp4" -> "m4a"
        "audio/webm", "video/webm" -> "webm"
        else -> return null
    }
    val codecs = codecPattern.find(mime)?.groupValues?.get(1)?.split(',')?.map { it.trim() } ?: return null
    val audioOnly = mime.startsWith("audio/")
    val first = codecs.first().takeIf { it.isNotEmpty() } ?: return null
    val track = this["audioTrack"] as? JsonObject
    val preference = when {
        track == null -> null
        track.field("audioIsDefault") == "true" -> 10
        else -> -1
    }
    val drc = field("isDrc") == "true"
    val itag = field("itag")?.toIntOrNull() ?: return null
    val base = itag.toString() + if (drc) "-drc" else ""
    val suffix = track?.field("id")?.replace(unsafeTrackChars, "_")?.takeIf { it.isNotBlank() } ?: "track"
    var id = if (preference == -1) "$base-$suffix" else base
    var index = 1
    while (id in existing) id = "$base-$suffix-${index++}"
    val bitrate = (field("averageBitrate") ?: field("bitrate"))?.toDoubleOrNull()?.div(1000.0)
    val range = when ((this["colorInfo"] as? JsonObject)?.field("transferCharacteristics")) {
        "COLOR_TRANSFER_CHARACTERISTICS_SMPTEST2084" -> "HDR10"
        "COLOR_TRANSFER_CHARACTERISTICS_ARIB_STD_B67", "ARIB_STD_B67" -> "HLG"
        else -> "SDR"
    }
    return MediaFormat(
        id = id, ext = ext, vcodec = first.takeUnless { audioOnly },
        acodec = if (audioOnly) first else codecs.getOrNull(1)?.takeIf { it.isNotBlank() },
        width = field("width")?.toIntOrNull(), height = field("height")?.toIntOrNull(),
        fps = field("fps")?.toDoubleOrNull(), tbr = bitrate, abr = bitrate.takeIf { audioOnly },
        asr = field("audioSampleRate")?.toIntOrNull(), channels = field("audioChannels")?.toIntOrNull(),
        filesize = field("contentLength")?.toLongOrNull(), filesizeApprox = null, protocol = "https",
        dynamicRange = range, languagePreference = preference, formatNote = field("qualityLabel"),
        hasDrm = false, isDrc = drc
    )
}

internal class FastYouTubeExtractor(cacheDir: File, private val client: OkHttpClient = sharedClient) {
    private val visitorFile = File(cacheDir, "yt-visitor.txt")
    private val visitorLock = Mutex()
    private var visitor: Visitor? = null

    private data class Visitor(val timestamp: Long, val data: String)

    suspend fun extract(url: String, refreshVisitor: Boolean = false): CachedExtraction? {
        val videoId = extractYoutubeVideoId(url) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val initial = if (refreshVisitor) visitorData(currentVisitor()) else visitorData()
                val first = player(videoId, initial)
                val result = if (first.requiresNewVisitor()) player(videoId, visitorData(initial)) else first
                parsePlayerResponse(videoId, url, result, USER_AGENT, System.currentTimeMillis())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.i("StreamDroplet", "fast youtube extract skipped: ${error.javaClass.simpleName}")
                null
            }
        }
    }

    private suspend fun currentVisitor(): Visitor? = visitorLock.withLock {
        (visitor ?: readVisitor())?.also { visitor = it }
    }

    private fun JsonObject.requiresNewVisitor(): Boolean {
        val status = this["playabilityStatus"] as? JsonObject ?: return false
        if (status.field("status") != "LOGIN_REQUIRED") return false
        val reason = status.field("reason").orEmpty().lowercase()
        return "bot" in reason || ("age" !in reason && "private" !in reason && "confirm" in reason)
    }

    private suspend fun player(id: String, visitor: Visitor): JsonObject =
        checkNotNull(parseObject(post("player", id, visitor.data)))

    private suspend fun visitorData(rejected: Visitor? = null): Visitor = visitorLock.withLock {
        val current = visitor ?: readVisitor()
        if (current != null && current !== rejected && System.currentTimeMillis() - current.timestamp in 0 until VISITOR_TTL) {
            visitor = current
            return current
        }
        val fromApi = try {
            val context = parseObject(post("visitor_id"))?.get("responseContext") as? JsonObject
            context?.field("visitorData")?.takeIf { VISITOR.matches(it) }
        } catch (_: IOException) {
            null
        }
        val data = fromApi ?: run {
            val request = Request.Builder().url("$ORIGIN/sw.js_data").header("User-Agent", USER_AGENT).build()
            checkNotNull(SW_VISITOR.find(fetch(request))?.groupValues?.get(1))
        }
        val fresh = Visitor(System.currentTimeMillis(), data)
        visitor = fresh
        persistVisitorBestEffort(fresh)
        fresh
    }

    private fun persistVisitorBestEffort(fresh: Visitor) {
        val _ = runCatching {
            visitorFile.parentFile?.mkdirs()
            visitorFile.writeText("${fresh.timestamp}\n${fresh.data}")
        }
    }

    private fun readVisitor(): Visitor? {
        if (!visitorFile.isFile) return null
        val lines = try {
            visitorFile.readLines()
        } catch (_: IOException) {
            return null
        }
        if (lines.size != 2 || !VISITOR.matches(lines[1])) return null
        return Visitor(lines[0].toLongOrNull() ?: return null, lines[1])
    }

    private suspend fun post(endpoint: String, id: String? = null, visitorData: String? = null): String {
        val payload = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "VISIONOS")
                    put("clientVersion", VERSION)
                    put("deviceMake", "Apple")
                    put("deviceModel", "RealityDevice17,1")
                    put("userAgent", USER_AGENT)
                    put("osName", "visionOS")
                    put("osVersion", "26.5.23O471")
                    put("hl", "en")
                    put("gl", "US")
                    if (visitorData != null) put("visitorData", visitorData)
                }
            }
            if (id != null) {
                put("videoId", id)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }
        }
        val request = Request.Builder()
            .url("$ORIGIN/youtubei/v1/$endpoint?prettyPrint=false")
            .header("User-Agent", USER_AGENT)
            .header("Origin", ORIGIN)
            .header("X-YouTube-Client-Name", "101")
            .header("X-YouTube-Client-Version", VERSION)
            .apply { if (visitorData != null) header("X-Goog-Visitor-Id", visitorData) }
            .post(payload.toString().toByteArray().toRequestBody("application/json".toMediaType()))
            .build()
        return fetch(request)
    }

    private suspend fun fetch(request: Request): String = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching {
                    response.use {
                        if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                        it.body?.string() ?: throw IOException("Missing body")
                    }
                })
            }
        })
    }

    private companion object {
        const val ORIGIN = "https://www.youtube.com"
        const val VERSION = "1.02"
        const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        const val VISITOR_TTL = 6 * 60 * 60_000L
        val VISITOR = Regex("[a-zA-Z0-9_%=-]{10,}")
        val SW_VISITOR = Regex(""""(Cg[a-zA-Z0-9_%-]{10,})"""")
        val sharedClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
