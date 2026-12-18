package dev.streamdroplet.engine

import dev.streamdroplet.domain.EngineRelease
import dev.streamdroplet.domain.EngineVersion
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

internal enum class ReleaseAsset(val filename: String) { SUMS("SHA2-256SUMS"), EXECUTABLE("yt-dlp") }

/** Where engine releases come from. Only the pinned yt-dlp repository in production. */
internal interface ReleaseSource {
    /** GitHub answered 403 or 429. */
    class Throttled : IOException("Release host is rate limiting")

    fun latest(): EngineVersion

    fun <T> fetch(version: EngineVersion, asset: ReleaseAsset, read: (InputStream) -> T): T
}

/** Reads the tag redirect and two release assets over HTTPS. The REST API is never called. */
internal class GitHubReleases(
    private val open: (URI) -> HttpURLConnection = { it.toURL().openConnection() as HttpURLConnection },
) : ReleaseSource {
    override fun latest(): EngineVersion {
        val connection = connect(URI("$RELEASES/latest"), "HEAD")
        try {
            val status = responseCode(connection)
            check(status == 301 || status == 302) { "Unexpected release redirect status" }
            val location = checkNotNull(connection.getHeaderField("Location"))
            return checkNotNull(EngineRelease.fromRedirect(location)) { "Unexpected release redirect target" }
        } finally {
            connection.disconnect()
        }
    }

    override fun <T> fetch(version: EngineVersion, asset: ReleaseAsset, read: (InputStream) -> T): T {
        var url = URI("$RELEASES/download/${version.value}/${asset.filename}")
        repeat(MAX_REDIRECTS + 1) { redirects ->
            val connection = connect(url, "GET")
            try {
                val status = responseCode(connection)
                if (status == 200) return connection.inputStream.use(read)
                check(status in REDIRECT_CODES && redirects < MAX_REDIRECTS) { "Unexpected asset response" }

                val target = URI(checkNotNull(connection.getHeaderField("Location")))
                check(target.scheme == "https" && target.host == "release-assets.githubusercontent.com" &&
                    target.port == -1 && target.rawUserInfo == null && target.rawFragment == null &&
                    ASSET_PATH.matches(target.rawPath)
                ) { "Unexpected asset redirect target" }
                url = target
            } finally {
                connection.disconnect()
            }
        }
        error("Too many asset redirects")
    }

    private fun responseCode(connection: HttpURLConnection): Int {
        val code = connection.responseCode
        if (code == 403 || code == 429) throw ReleaseSource.Throttled()
        return code
    }

    private fun connect(url: URI, method: String) = open(url).apply {
        instanceFollowRedirects = false
        requestMethod = method
        connectTimeout = 15_000
        readTimeout = 15_000
        useCaches = false
    }

    private companion object {
        const val RELEASES = "https://github.com/yt-dlp/yt-dlp/releases"
        const val MAX_REDIRECTS = 5
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        val ASSET_PATH = Regex("/github-production-release-asset/307260205/[0-9a-f-]+")
    }
}
