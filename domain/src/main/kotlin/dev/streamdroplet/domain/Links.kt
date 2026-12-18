package dev.streamdroplet.domain

import java.net.IDN
import kotlinx.serialization.Serializable

@Serializable
enum class SourceKind { ITEM, COLLECTION }

@Serializable
data class SourceRef(val input: String, val key: SourceKey, val kind: SourceKind, val site: SiteKey?)

sealed interface ParsedLine {
    data class Link(val source: SourceRef) : ParsedLine
    data class Duplicate(val source: SourceRef, val firstLine: Int) : ParsedLine
    data class NotALink(val text: String) : ParsedLine
}

data class ParsedText(val lines: List<ParsedLine>) {
    val links: List<SourceRef> = lines.filterIsInstance<ParsedLine.Link>().map { it.source }
    val repeats: Int = lines.count { it is ParsedLine.Duplicate }
    val notLinks: Int = lines.count { it is ParsedLine.NotALink }
    val needsReview: Boolean get() = links.size + repeats >= 2

    /** Several links open Link review, and one playlist or channel link opens Playlist review. Anything else opens the sheet. */
    val opensReview: Boolean get() = needsReview || links.singleOrNull()?.kind == SourceKind.COLLECTION

    companion object {
        /** One link that analysis showed to be a collection, though its address looked like one item. */
        fun collection(source: SourceRef) = ParsedText(listOf(ParsedLine.Link(source.copy(kind = SourceKind.COLLECTION))))
    }
}

object Links {
    private val token = Regex("""(?i)https?://\S+|(?<![^\s(\[{<"'])www\.\S+""")
    private const val trailing = ".,;:!?'\""
    private val openers = mapOf(')' to '(', ']' to '[', '}' to '{', '>' to '<')
    private val youtubeHosts = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be", "www.youtube-nocookie.com"
    )
    val youtubeSite = SiteKey("youtube.com")
    private val videoId = Regex("[A-Za-z0-9_-]{11}")
    private val videoPaths = setOf("shorts", "live", "embed", "v")
    private val channelPaths = mapOf("channel" to "", "c" to "c/", "user" to "user/")
    private val rootTabs = setOf("featured", "videos")

    fun parse(text: String): ParsedText {
        val firstLines = mutableMapOf<SourceKey, Int>()
        return ParsedText(buildList {
            text.lines().forEachIndexed { index, line ->
                if (line.isBlank()) return@forEachIndexed
                val sources = token.findAll(line).mapNotNull { source(it.value) }.toList()
                if (sources.isEmpty()) add(ParsedLine.NotALink(line.trim()))
                sources.forEach { source ->
                    val firstLine = firstLines.putIfAbsent(source.key, index + 1)
                    add(if (firstLine == null) ParsedLine.Link(source) else ParsedLine.Duplicate(source, firstLine))
                }
            }
        })
    }

    private fun source(token: String): SourceRef? {
        val text = trim(token).let { if (it.startsWith("www.", ignoreCase = true)) "https://$it" else it }
        val url = Url.parse(text) ?: return null
        if (url.host !in youtubeHosts) {
            return SourceRef(text, SourceKey(url.key), SourceKind.ITEM, SiteKey(url.host.removePrefix("www.")))
        }
        return youtube(url) ?: SourceRef(text, SourceKey(url.key), SourceKind.ITEM, youtubeSite)
    }

    private tailrec fun trim(token: String): String {
        val last = token.lastOrNull() ?: return token
        val opener = openers[last]
        val unmatched = opener != null && token.count { it == last } > token.count { it == opener }
        return if (last in trailing || unmatched) trim(token.dropLast(1)) else token
    }

    private fun youtube(url: Url): SourceRef? {
        val segments = url.segments
        return when {
            url.host == "youtu.be" -> segments.singleOrNull()?.let { video(url, it) }
            segments == listOf("watch") -> url.param("v")?.let { video(url, it) }
            segments.size == 2 && segments[0] in videoPaths -> video(url, segments[1])
            segments == listOf("playlist") -> url.param("list")?.let { collection(url.text, "youtube-list:$it") }
            else -> channel(url)
        }
    }

    private fun video(url: Url, id: String): SourceRef? =
        if (videoId.matches(id)) SourceRef(url.text, SourceKey("youtube:$id"), SourceKind.ITEM, youtubeSite) else null

    private fun channel(url: Url): SourceRef? {
        val segments = url.segments
        val head = segments.firstOrNull() ?: return null
        val (base, name) = when {
            head.length > 1 && head.startsWith("@") -> listOf(head) to head.lowercase()
            head in channelPaths && segments.size > 1 && segments[1].isNotEmpty() ->
                segments.take(2) to channelPaths.getValue(head) + segments[1]
            else -> return null
        }
        val tab = segments.drop(base.size)
        if (tab.size > 1) return null
        val key = "youtube-channel:$name"
        val other = tab.singleOrNull()?.takeUnless { it in rootTabs }
        return if (other == null) collection(url.withSegments(base + "videos"), key) else collection(url.text, "$key/$other")
    }

    private fun collection(input: String, key: String) = SourceRef(input, SourceKey(key), SourceKind.COLLECTION, youtubeSite)
}

private class Url(
    val text: String,
    val host: String,
    val key: String,
    val segments: List<String>,
    private val params: List<String>,
    private val origin: String,
    private val rest: String
) {
    fun param(name: String): String? = params.firstOrNull { it.startsWith("$name=") }?.removePrefix("$name=")?.ifEmpty { null }

    fun withSegments(segments: List<String>): String = origin + segments.joinToString("/", prefix = "/") + rest

    companion object {
        private val defaultPorts = mapOf("http" to "80", "https" to "443")
        private val tracking = setOf("si", "fbclid", "igshid")

        fun parse(text: String): Url? {
            val authorityStart = text.indexOf("://") + 3
            val pathStart = text.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).takeIf { it >= 0 } ?: text.length
            val pathEnd = text.indexOfAny(charArrayOf('?', '#'), pathStart).takeIf { it >= 0 } ?: text.length
            val queryEnd = text.indexOf('#', pathEnd).takeIf { it >= 0 } ?: text.length

            val scheme = text.substring(0, authorityStart - 3).lowercase()
            val authority = text.substring(authorityStart, pathStart)
            val path = text.substring(pathStart, pathEnd).removeSuffix("/")
            val params = text.substring(pathEnd, queryEnd).removePrefix("?").split('&').filter { it.isNotEmpty() }

            val hostPort = authority.substringAfterLast('@')
            val colon = hostPort.lastIndexOf(':').takeIf { it > hostPort.lastIndexOf(']') }
            val rawHost = if (colon == null) hostPort else hostPort.substring(0, colon)
            val port = colon?.let { hostPort.substring(it + 1) }?.takeUnless { it.isEmpty() || it == defaultPorts[scheme] }
            if (rawHost.isEmpty()) return null
            val host = try {
                IDN.toASCII(rawHost).lowercase()
            } catch (error: IllegalArgumentException) {
                return null
            }

            val query = params.filterNot { param -> param.substringBefore('=').let { it.startsWith("utm_") || it in tracking } }
            val key = buildString {
                append(scheme).append("://").append(authority.take(authority.lastIndexOf('@') + 1)).append(host)
                if (port != null) append(':').append(port)
                append(path)
                if (query.isNotEmpty()) append(query.joinToString("&", prefix = "?"))
            }
            return Url(text, host, key, path.split('/').drop(1), params, text.substring(0, pathStart), text.substring(pathEnd))
        }
    }
}
