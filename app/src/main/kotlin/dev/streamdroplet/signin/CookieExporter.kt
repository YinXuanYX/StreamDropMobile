package dev.streamdroplet.signin

import android.net.Uri
import android.webkit.CookieManager
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import dev.streamdroplet.domain.Cookies
import dev.streamdroplet.domain.NetscapeCookie

internal object CookieExporter {
    private val urls = listOf(
        "https://www.youtube.com",
        "https://youtube.com",
        "https://m.youtube.com",
        "https://accounts.google.com",
        "https://www.google.com",
        "https://google.com",
    )

    /** Reads the WebView's cookies for the YouTube and Google hosts the session uses. */
    fun export(manager: CookieManager, nowEpochSec: Long): List<NetscapeCookie> {
        val withAttributes = WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)
        return urls.flatMap { url ->
            val host = checkNotNull(Uri.parse(url).host)
            if (withAttributes) {
                CookieManagerCompat.getCookieInfo(manager, url).mapNotNull { Cookies.parseSetCookie(host, it, nowEpochSec) }
            } else {
                Cookies.parseCookieHeader(host, manager.getCookie(url).orEmpty())
            }
        }
    }

    fun hasYouTubeLogin(manager: CookieManager): Boolean =
        Cookies.hasYouTubeLogin(Cookies.parseCookieHeader("www.youtube.com", manager.getCookie(urls.first()).orEmpty()))
}
