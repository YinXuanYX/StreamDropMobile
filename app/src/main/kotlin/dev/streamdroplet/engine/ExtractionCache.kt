package dev.streamdroplet.engine

import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.MediaInfo
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class DirectStream(
    val formatId: String,
    val url: String,
    val ext: String?,
    val vcodec: String?,
    val acodec: String?,
    val contentLength: Long?,
    val headers: Map<String, String>,
    val isDirectHttp: Boolean,
    val cookies: List<Cookie> = emptyList()
)

internal data class CachedExtraction(
    val sourceKey: String,
    val sourceUrl: String,
    val engineVersion: EngineVersion?,
    val extractedAtMs: Long,
    val expiresAtMs: Long,
    val info: MediaInfo,
    val streamsById: Map<String, DirectStream>,
    val infoJsonFile: File?
)

internal fun extractionSourceKey(url: String): String = Links.parse(url).links.singleOrNull()?.key?.value ?: url

private const val MAX_ENTRIES = 24

internal class ExtractionCache(private val dir: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val entries = LinkedHashMap<String, CachedExtraction>(MAX_ENTRIES, 0.75f, true)

    @Synchronized
    fun get(sourceKey: String, engineVersion: EngineVersion? = null): CachedExtraction? {
        val entry = entries[sourceKey] ?: return null
        if (clock() >= entry.expiresAtMs || entry.infoJsonFile?.isFile == false ||
            (engineVersion != null && entry.engineVersion != null && engineVersion != entry.engineVersion)
        ) {
            invalidate(sourceKey)
            return null
        }
        return entry
    }

    @Synchronized
    fun put(entry: CachedExtraction) {
        val old = entries.put(entry.sourceKey, entry)
        if (old?.infoJsonFile != entry.infoJsonFile) old?.infoJsonFile?.delete()
        if (entries.size > MAX_ENTRIES) invalidate(entries.keys.first())
    }

    @Synchronized
    fun saveInfoJson(sourceKey: String, json: String): File? {
        val name = MessageDigest.getInstance("SHA-256").digest(sourceKey.toByteArray()).toHexString(0, 16)
        val file = File(dir, "$name.json")
        try {
            dir.mkdirs()
            val temp = File.createTempFile(name, ".tmp", dir)
            try {
                temp.writeText(json)
                Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        } catch (_: IOException) {
            return null
        }
        pruneDiskFiles(keep = file)
        return file
    }

    private fun pruneDiskFiles(keep: File) {
        val candidates = dir.listFiles().orEmpty().filter { it.extension == "json" && it != keep }
        if (candidates.size < MAX_ENTRIES) return
        val tracked = entries.values.mapNotNull { it.infoJsonFile }
        val orphaned = candidates.filterNot { it in tracked }.sortedBy { it.lastModified() }
        (orphaned + tracked).take(candidates.size - MAX_ENTRIES + 1).forEach { it.delete() }
    }

    @Synchronized
    fun invalidate(sourceKey: String) {
        entries.remove(sourceKey)?.infoJsonFile?.delete()
    }

    @Synchronized
    fun clear() {
        entries.clear()
        dir.listFiles()?.forEach { it.delete() }
    }
}

internal fun JsonObject.field(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

internal fun streamExpiryMs(url: String): Long? = url.toHttpUrlOrNull()?.queryParameter("expire")
    ?.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.let { it * 1000 - 120_000 }

private fun JsonObject.headers(): Map<String, String> = buildMap {
    (this@headers["http_headers"] as? JsonObject)?.forEach { (name, value) ->
        if (value is JsonPrimitive && value.isString && !name.equals("Cookie", ignoreCase = true)) {
            put(name, value.content)
        }
    }
}

private val cookieReservedAttributes = setOf(
    "domain", "path", "expires", "max-age", "secure", "httponly", "comment", "version", "samesite"
)

private fun splitCookieSegments(raw: String): List<String> = buildList {
    var start = 0
    var inQuotes = false
    var escaped = false
    for (i in raw.indices) {
        val c = raw[i]
        if (inQuotes) {
            if (escaped) {
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                inQuotes = false
            }
        } else {
            if (c == '"') {
                inQuotes = true
            } else if (c == ';') {
                add(raw.substring(start, i))
                start = i + 1
            }
        }
    }
    add(raw.substring(start))
}

private fun unquoteCookieValue(raw: String): String {
    if (raw.length < 2 || raw.first() != '"' || raw.last() != '"') return raw
    val inner = raw.substring(1, raw.length - 1)
    if ('\\' !in inner) return inner
    return buildString(inner.length) {
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length) {
                if (i + 3 < inner.length && inner[i + 1] in '0'..'3' && inner[i + 2] in '0'..'7' && inner[i + 3] in '0'..'7') {
                    val code = ((inner[i + 1] - '0') shl 6) or ((inner[i + 2] - '0') shl 3) or (inner[i + 3] - '0')
                    append(code.toChar())
                    i += 4
                } else {
                    append(inner[i + 1])
                    i += 2
                }
            } else {
                append(c)
                i++
            }
        }
    }
}

internal fun parseYtDlpCookies(raw: String?, nowMs: Long = System.currentTimeMillis()): List<Cookie> {
    if (raw.isNullOrBlank()) return emptyList()
    val result = mutableListOf<Cookie>()
    var name: String? = null
    var value = ""
    var domain: String? = null
    var path: String? = null
    var expires: String? = null
    var maxAge: String? = null
    var secure = false
    var httpOnly = false

    fun flush() {
        val cookieName = name ?: return
        val rawDomain = domain?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val cleanDomain = rawDomain.trimStart('.')
        if (cleanDomain.isEmpty()) return
        val maxAgeSeconds = maxAge?.toLongOrNull()
        val expiresAt: Long? = if (maxAgeSeconds != null) {
            if (maxAgeSeconds <= 0L) return
            if (maxAgeSeconds > (Long.MAX_VALUE - nowMs) / 1000L) Long.MAX_VALUE else nowMs + maxAgeSeconds * 1000L
        } else {
            val expiresEpochSec = expires?.toLongOrNull()
            if (expiresEpochSec != null) {
                val ms = when {
                    expiresEpochSec > Long.MAX_VALUE / 1000L -> Long.MAX_VALUE
                    expiresEpochSec < Long.MIN_VALUE / 1000L -> Long.MIN_VALUE
                    else -> expiresEpochSec * 1000L
                }
                if (ms <= nowMs) return
                ms
            } else {
                null
            }
        }
        val cookie = runCatching {
            val builder = Cookie.Builder().name(cookieName).value(value)
            if (rawDomain.startsWith('.')) builder.domain(cleanDomain) else builder.hostOnlyDomain(rawDomain)
            builder.path(path?.takeIf { it.startsWith("/") } ?: "/")
            if (secure) builder.secure()
            if (httpOnly) builder.httpOnly()
            if (expiresAt != null) builder.expiresAt(expiresAt)
            builder.build()
        }.getOrNull()
        if (cookie != null) result.add(cookie)
    }

    for (segment in splitCookieSegments(raw)) {
        val eq = segment.indexOf('=')
        if (eq == -1) {
            if (name == null) continue
            when (segment.trim().lowercase(Locale.ROOT)) {
                "secure" -> secure = true
                "httponly" -> httpOnly = true
            }
            continue
        }
        val key = segment.substring(0, eq).trim()
        val lower = key.lowercase(Locale.ROOT)
        val parsedValue = unquoteCookieValue(segment.substring(eq + 1).trim())
        if (lower in cookieReservedAttributes) {
            if (name == null) continue
            when (lower) {
                "domain" -> domain = parsedValue
                "path" -> path = parsedValue
                "expires" -> expires = parsedValue
                "max-age" -> maxAge = parsedValue
                "secure" -> secure = true
                "httponly" -> httpOnly = true
            }
        } else {
            flush()
            name = key.takeIf { it.isNotEmpty() }
            value = parsedValue
            domain = null
            path = null
            expires = null
            maxAge = null
            secure = false
            httpOnly = false
        }
    }
    flush()
    return result
}

private fun mergeCookies(base: List<Cookie>, override: List<Cookie>): List<Cookie> {
    if (override.isEmpty()) return base
    if (base.isEmpty()) return override
    return buildMap {
        for (cookie in base) put(Triple(cookie.name, cookie.domain, cookie.path), cookie)
        for (cookie in override) put(Triple(cookie.name, cookie.domain, cookie.path), cookie)
    }.values.toList()
}

internal fun parseYtDlpDirectStreams(
    json: String,
    nowMs: Long = System.currentTimeMillis()
): Pair<Map<String, DirectStream>, Long> {
    val root = Json.parseToJsonElement(json) as? JsonObject
    val headers = root?.headers().orEmpty()
    val rootCookies = parseYtDlpCookies(root?.field("cookies"), nowMs)
    val streams = mutableMapOf<String, DirectStream>()
    for (format in root?.objects("formats").orEmpty()) {
        val id = format.field("format_id") ?: continue
        val url = format.field("url") ?: continue
        val httpUrl = url.toHttpUrlOrNull() ?: continue
        val protocol = format.field("protocol") ?: httpUrl.scheme
        if (protocol != "https" && protocol != "http" || format.field("has_drm") == "true" ||
            httpUrl.encodedPath.endsWith(".m3u8", true) || httpUrl.encodedPath.endsWith(".mpd", true)
        ) continue
        val cookies = mergeCookies(rootCookies, parseYtDlpCookies(format.field("cookies"), nowMs))
        val vcodec = when (format["vcodec"]) {
            null, JsonNull -> if (format.field("format").equals("h.264", ignoreCase = true)) "h264" else null
            else -> format.field("vcodec")?.takeUnless { it == "none" }
        }
        streams[id] = DirectStream(
            id, url, format.field("ext"), vcodec,
            format.field("acodec")?.takeUnless { it == "none" }, format.field("filesize")?.toLongOrNull(),
            headers + format.headers(), isDirectHttp = true, cookies = cookies
        )
    }
    val expiresAtMs = streams.values.mapNotNull { streamExpiryMs(it.url) }.minOrNull() ?: (nowMs + 25 * 60_000L)
    return streams to expiresAtMs
}
