package dev.streamdroplet.domain

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** One row of a Netscape cookie file. A domain that starts with `.` also matches its subdomains. */
data class NetscapeCookie(
    val domain: String,
    val path: String,
    val secure: Boolean,
    val httpOnly: Boolean,
    val expiresEpochSec: Long,
    val name: String,
    val value: String,
) {
    val includesSubdomains: Boolean get() = domain.startsWith(".")
}

object Cookies {
    const val HEADER = "# Netscape HTTP Cookie File"

    /** Reads one cookie in `Set-Cookie` form, as `CookieManagerCompat.getCookieInfo` returns it for a page on [host]. */
    fun parseSetCookie(host: String, line: String, nowEpochSec: Long): NetscapeCookie? {
        val parts = line.split(';').map(String::trim)
        val (name, value) = nameValue(parts.first()) ?: return null
        val attributes = parts.drop(1).filter(String::isNotEmpty).associate { attribute ->
            val key = attribute.substringBefore('=').trim().lowercase()
            key to attribute.substringAfter('=', "").trim()
        }
        val expires = expiry(attributes, nowEpochSec) ?: return null
        val domain = attributes["domain"]?.trimStart('.')?.lowercase()?.takeIf(String::isNotEmpty)?.let { ".$it" }
            ?: host.lowercase()
        val path = attributes["path"]?.takeIf { it.startsWith("/") } ?: "/"
        return cookie(domain, path, "secure" in attributes, "httponly" in attributes, expires, name, value)
    }

    /** Reads a `Cookie` request header. Without attributes, each cookie becomes a host-only secure session row for [host]. */
    fun parseCookieHeader(host: String, header: String): List<NetscapeCookie> =
        header.split(';').mapNotNull { pair ->
            val (name, value) = nameValue(pair.trim()) ?: return@mapNotNull null
            cookie(host.lowercase(), "/", secure = true, httpOnly = false, expiresEpochSec = 0, name = name, value = value)
        }

    /** Writes the file yt-dlp reads with `--cookies`. The first row for each `(domain, path, name)` wins. */
    fun write(cookies: List<NetscapeCookie>): String = buildString {
        appendLine(HEADER)
        cookies.distinctBy { Triple(it.domain, it.path, it.name) }.forEach { cookie ->
            val domain = if (cookie.httpOnly) "#HttpOnly_${cookie.domain}" else cookie.domain
            val fields = listOf(
                domain,
                flag(cookie.includesSubdomains),
                cookie.path,
                flag(cookie.secure),
                cookie.expiresEpochSec.toString(),
                cookie.name,
                cookie.value,
            )
            appendLine(fields.joinToString("\t"))
        }
    }

    /** A signed-in YouTube session needs `LOGIN_INFO` and one of the `SAPISID` variants. */
    /**
     * A signed-in YouTube session: a SAPISID variant, which yt-dlp signs requests with, and a session ID. The mobile
     * site the WebView lands on sets SID and its Secure variants but never LOGIN_INFO, so any of them counts.
     */
    fun hasYouTubeLogin(cookies: List<NetscapeCookie>): Boolean {
        val names = cookies.mapTo(HashSet()) { it.name }
        return names.any { it in sapisidNames } && names.any { it in sessionNames }
    }

    private val sapisidNames = setOf("SAPISID", "__Secure-3PAPISID")
    private val sessionNames = setOf("LOGIN_INFO", "SID", "__Secure-1PSID", "__Secure-3PSID")

    private fun nameValue(pair: String): Pair<String, String>? {
        val separator = pair.indexOf('=')
        if (separator <= 0) return null
        return pair.substring(0, separator).trim() to pair.substring(separator + 1).trim()
    }

    // Max-Age wins over Expires. A cookie that is already expired is dropped. An unreadable date keeps the cookie for the session.
    private fun expiry(attributes: Map<String, String>, nowEpochSec: Long): Long? {
        attributes["max-age"]?.toLongOrNull()?.let { maxAge -> return if (maxAge <= 0) null else nowEpochSec + maxAge }
        val expires = attributes["expires"] ?: return 0
        val epochSec = runCatching {
            ZonedDateTime.parse(expires.replace('-', ' '), DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()
        }.getOrNull() ?: return 0
        return epochSec.takeIf { it > nowEpochSec }
    }

    private fun cookie(
        domain: String,
        path: String,
        secure: Boolean,
        httpOnly: Boolean,
        expiresEpochSec: Long,
        name: String,
        value: String,
    ): NetscapeCookie? {
        if (listOf(domain, path, name, value).any { field -> field.any { it == '\t' || it == '\r' || it == '\n' } }) return null
        return NetscapeCookie(domain, path, secure, httpOnly, expiresEpochSec, name, value)
    }

    private fun flag(value: Boolean): String = if (value) "TRUE" else "FALSE"
}
