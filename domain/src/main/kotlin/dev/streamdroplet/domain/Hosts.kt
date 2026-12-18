package dev.streamdroplet.domain

import java.net.URI
import java.net.URISyntaxException

private val hostLabels = listOf(
    "youtube.com" to "YouTube",
    "youtu.be" to "YouTube",
    "soundcloud.com" to "SoundCloud",
    "tiktok.com" to "TikTok",
    "vimeo.com" to "Vimeo",
    "archive.org" to "Archive",
)

fun hostLabel(url: String): String? {
    val host = try {
        URI(url.trim()).host
    } catch (error: URISyntaxException) {
        null
    }?.lowercase()?.removePrefix("www.")?.takeIf { it.isNotEmpty() } ?: return null
    return hostLabels.firstOrNull { (domain, _) -> host == domain || host.endsWith(".$domain") }?.second ?: host
}
