package dev.streamdroplet.engine

import dev.streamdroplet.domain.EngineVersion
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GitHubReleasesTest {
    private val version = checkNotNull(EngineVersion.parse("2026.12.06"))
    private val tag = "https://github.com/yt-dlp/yt-dlp/releases/tag/2026.12.06"
    private val asset = "https://release-assets.githubusercontent.com/github-production-release-asset/307260205/0a1b-2c3d"
    private val requests = mutableListOf<String>()

    private fun releases(vararg responses: Response): GitHubReleases {
        val queue = ArrayDeque(responses.toList())
        return GitHubReleases { uri ->
            requests += uri.toString()
            FakeConnection(uri.toURL(), queue.removeFirst())
        }
    }

    @Test
    fun readsTheLatestTagFromTheRedirect() {
        assertEquals(version, releases(Response(302, location = tag)).latest())
        assertEquals(listOf("https://github.com/yt-dlp/yt-dlp/releases/latest"), requests)
    }

    @Test
    fun rateLimitsAreReportedAsThrottled() {
        listOf(403, 429).forEach { code ->
            assertThrows(ReleaseSource.Throttled::class.java) { releases(Response(code)).latest() }
            assertThrows(ReleaseSource.Throttled::class.java) {
                releases(Response(code)).fetch(version, ReleaseAsset.SUMS) { it.readBytes() }
            }
        }
    }

    @Test
    fun rejectsAnUnexpectedLatestResponse() {
        listOf(
            Response(200),
            Response(302, location = "https://github.com/yt-dlp/yt-dlp/releases/tag/nightly"),
            Response(302, location = "https://example.com/yt-dlp/yt-dlp/releases/tag/2026.12.06"),
            Response(302),
        ).forEach { response ->
            assertThrows(IllegalStateException::class.java) { releases(response).latest() }
        }
    }

    @Test
    fun followsTheAssetRedirectToTheReleaseHost() {
        val body = releases(Response(302, location = asset), Response(200, body = "sums".toByteArray()))
            .fetch(version, ReleaseAsset.SUMS) { String(it.readBytes()) }

        assertEquals("sums", body)
        assertEquals(listOf("https://github.com/yt-dlp/yt-dlp/releases/download/2026.12.06/SHA2-256SUMS", asset), requests)
    }

    @Test
    fun rejectsAssetRedirectsOffTheReleaseHost() {
        listOf(
            "http://release-assets.githubusercontent.com/github-production-release-asset/307260205/0a1b",
            "https://example.com/github-production-release-asset/307260205/0a1b",
            "https://release-assets.githubusercontent.com/github-production-release-asset/1/0a1b",
            "https://release-assets.githubusercontent.com:8443/github-production-release-asset/307260205/0a1b",
        ).forEach { target ->
            assertThrows(IllegalStateException::class.java) {
                releases(Response(302, location = target)).fetch(version, ReleaseAsset.EXECUTABLE) { it.readBytes() }
            }
        }
    }

    @Test
    fun stopsAfterFiveRedirects() {
        val loop = Array(6) { Response(302, location = asset) }
        assertThrows(IllegalStateException::class.java) {
            releases(*loop).fetch(version, ReleaseAsset.EXECUTABLE) { it.readBytes() }
        }
        assertEquals(6, requests.size)
    }

    private class Response(val code: Int, val location: String? = null, val body: ByteArray = ByteArray(0))

    private class FakeConnection(url: URL, private val response: Response) : HttpURLConnection(url) {
        override fun getResponseCode() = response.code
        override fun getHeaderField(name: String?): String? = if (name == "Location") response.location else null
        override fun getInputStream(): InputStream = ByteArrayInputStream(response.body)
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }
}
