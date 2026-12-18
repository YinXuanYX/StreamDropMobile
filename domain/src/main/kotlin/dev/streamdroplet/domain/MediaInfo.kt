package dev.streamdroplet.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal const val UNKNOWN_VIDEO_CODEC = "unknown"

data class MediaFormat(
    val id: String,
    val ext: String?,
    val vcodec: String?,
    val acodec: String?,
    val width: Int?,
    val height: Int?,
    val fps: Double?,
    val tbr: Double?,
    val abr: Double?,
    val asr: Int?,
    val channels: Int?,
    val filesize: Long?,
    val filesizeApprox: Long?,
    val protocol: String?,
    val dynamicRange: String?,
    val languagePreference: Int?,
    val formatNote: String?,
    val hasDrm: Boolean,
    val isDrc: Boolean
)

data class MediaInfo(
    val id: String,
    val extractorKey: String,
    val title: String?,
    val uploader: String?,
    val durationSec: Double?,
    val thumbnailUrl: String?,
    val liveStatus: String?,
    val webpageUrl: String?,
    val formats: List<MediaFormat>
)

data class CollectionEntry(
    val index: Int,
    val id: String?,
    val url: String?,
    val title: String?,
    val durationSec: Double?,
    val isCollection: Boolean,
    val thumbnailUrl: String? = null,
    val extractorKey: String? = null,
    val availability: String? = null
)

data class CollectionInfo(
    val id: String?,
    val title: String?,
    val uploader: String?,
    val entries: List<CollectionEntry>,
    val loadedThrough: Int,
    val extractorKey: String? = null,
    val totalCount: Int? = null
)

sealed interface Analysis {
    data class Item(val info: MediaInfo) : Analysis
    data class Collection(val info: CollectionInfo) : Analysis
}

object MediaInfoParser {
    /** [firstIndex] is the playlist index of the first entry when yt-dlp omits `requested_entries`. */
    fun parse(json: String, firstIndex: Int = 1): Analysis {
        val root = Json.parseToJsonElement(json)
        require(root is JsonObject) { "yt-dlp output is not a JSON object" }
        return if (root.string("_type") == "playlist") Analysis.Collection(collection(root, firstIndex)) else Analysis.Item(item(root))
    }

    private fun item(root: JsonObject) = MediaInfo(
        id = requireNotNull(root.string("id")) { "yt-dlp output has no id" },
        extractorKey = requireNotNull(root.string("extractor_key")) { "yt-dlp output has no extractor_key" },
        title = root.string("title"),
        uploader = root.string("uploader") ?: root.string("channel"),
        durationSec = root.double("duration"),
        thumbnailUrl = root.string("thumbnail"),
        liveStatus = root.string("live_status"),
        webpageUrl = root.string("webpage_url"),
        formats = root.objects("formats").mapNotNull(::format)
    )

    private fun format(json: JsonObject): MediaFormat? {
        val id = json.string("format_id") ?: return null
        val width = json.int("width")
        val height = json.int("height")
        val vcodec = when (json["vcodec"]) {
            null, JsonNull -> when {
                json.string("format").equals("h.264", ignoreCase = true) -> "h264"
                (width ?: 0) > 0 && (height ?: 0) > 0 && !json.codec("video_ext").isNullOrBlank() -> UNKNOWN_VIDEO_CODEC
                else -> null
            }
            else -> json.codec("vcodec")
        }
        return MediaFormat(
            id = id,
            ext = json.string("ext"),
            vcodec = vcodec,
            acodec = json.codec("acodec"),
            width = width,
            height = height,
            fps = json.double("fps"),
            tbr = json.double("tbr"),
            abr = json.double("abr"),
            asr = json.int("asr"),
            channels = json.int("audio_channels"),
            filesize = json.long("filesize"),
            filesizeApprox = json.long("filesize_approx"),
            protocol = json.string("protocol"),
            dynamicRange = json.string("dynamic_range"),
            languagePreference = json.int("language_preference"),
            formatNote = json.string("format_note"),
            hasDrm = json.literal("has_drm")?.booleanOrNull == true,
            isDrc = "-drc" in id
        )
    }

    private fun collection(root: JsonObject, firstIndex: Int): CollectionInfo {
        val requested = (root["requested_entries"] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.intOrNull }
        val entries = (root["entries"] as? JsonArray).orEmpty().mapIndexed { position, element ->
            val json = element as? JsonObject ?: JsonObject(emptyMap())
            val url = json.string("url")
            CollectionEntry(
                index = requested.getOrNull(position) ?: (firstIndex + position),
                id = json.string("id"),
                url = url,
                title = json.string("title"),
                durationSec = json.double("duration"),
                isCollection = json.string("_type") == "playlist" ||
                    url != null && Links.parse(url).links.singleOrNull()?.kind == SourceKind.COLLECTION,
                thumbnailUrl = json.string("thumbnail") ?: thumbnail(json.objects("thumbnails")),
                extractorKey = json.string("ie_key") ?: json.string("extractor_key"),
                availability = json.string("availability")
            )
        }
        return CollectionInfo(
            id = root.string("id"),
            title = root.string("title"),
            uploader = root.string("uploader") ?: root.string("channel"),
            entries = entries,
            loadedThrough = entries.maxOfOrNull { it.index } ?: (firstIndex - 1),
            extractorKey = root.string("extractor_key"),
            totalCount = root.int("playlist_count")
        )
    }

    // A review row shows an 80 dp thumbnail, so the smallest one at least 160 px wide is enough.
    private fun thumbnail(thumbnails: List<JsonObject>): String? {
        val sized = thumbnails.filter { it.string("url") != null }
        return (sized.filter { (it.int("width") ?: 0) >= 160 }.minByOrNull { it.int("width") ?: 0 } ?: sized.lastOrNull())
            ?.string("url")
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.literal(key: String): JsonPrimitive? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }

    private fun JsonObject.int(key: String): Int? = literal(key)?.intOrNull

    private fun JsonObject.long(key: String): Long? = literal(key)?.longOrNull

    private fun JsonObject.double(key: String): Double? = literal(key)?.doubleOrNull

    private fun JsonObject.codec(key: String): String? = string(key)?.takeUnless { it == "none" }

    private fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
}
