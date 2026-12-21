package dev.streamdroplet.engine

import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.domain.MediaInfo
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtractionCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val dir by lazy { temp.newFolder("extractions") }
    private var now = 1_000L
    private val cache by lazy { ExtractionCache(dir) { now } }
    private val version = requireNotNull(EngineVersion.parse("2026.12.01"))

    private fun archive(source: String, name: String = "yt_dlp/version.py"): File = temp.newFile().also { file ->
        file.outputStream().use { output ->
            output.write("#!/usr/bin/env python3\n".toByteArray())
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(source.toByteArray())
            }
        }
    }

    private fun entry(key: String, file: File? = null) = CachedExtraction(
        key, "https://example.test/$key", version, now, now + 2_000,
        MediaInfo(key, "Test", null, null, null, null, null, null, emptyList()), emptyMap(), file
    )

    @Test fun readsSingleAndDoubleQuotedVersionsFromZipapp() {
        assertEquals(version, readVersionFromZip(archive("# generated\n__version__ = '2026.12.01'\n")))
        assertEquals("2026.12.01.2", readVersionFromZip(archive("__version__=\"2026.12.01.2\""))?.value)
    }

    @Test fun invalidArchivesOrAssignmentsRequireARealProbe() {
        assertNull(readVersionFromZip(temp.newFile().apply { writeText("broken") }))
        assertNull(readVersionFromZip(archive("__version__ = '2026.12.01'", "other/version.py")))
        assertNull(readVersionFromZip(archive("__version__ = 'v2026.12.01'")))
        assertNull(readVersionFromZip(archive("# __version__ = '2026.12.01'")))
        assertNull(readVersionFromZip(archive("__version__ = '2026.12.01\"")))
    }

    @Test fun extractsOnlyDirectHttpFormatsAndEarliestExpiry() {
        val (streams, expiry) = parseYtDlpDirectStreams(
            """{"http_headers":{"User-Agent":"default","Referer":"site"},"formats":[
                {"format_id":"v","url":"https://cdn.test/v?expire=2000","protocol":"https","ext":"mp4",
                 "filesize":1357,"vcodec":"avc1","acodec":"none","http_headers":{"User-Agent":"specific"}},
                {"format_id":"a","url":"http://cdn.test/a?t=1&expire=1500","protocol":"http","ext":"m4a",
                 "filesize":"123","vcodec":"none","acodec":"mp4a.40.2"},
                {"format_id":"hls","url":"https://cdn.test/manifest?expire=300","protocol":"m3u8_native"},
                {"format_id":"dash","url":"https://cdn.test/d","protocol":"http_dash_segments"},
                {"format_id":"drm","url":"https://cdn.test/r","has_drm":true},
                {"format_id":"file","url":"file:///bad","protocol":"http"},
                {"format_id":"missing"}
            ]}""", now
        )
        assertEquals(setOf("v", "a"), streams.keys)
        with(streams.getValue("v")) {
            assertEquals("mp4", ext)
            assertEquals("avc1", vcodec)
            assertNull(acodec)
            assertEquals(1357L, contentLength)
            assertEquals(mapOf("User-Agent" to "specific", "Referer" to "site"), headers)
            assertTrue(isDirectHttp)
        }
        with(streams.getValue("a")) {
            assertNull(vcodec)
            assertEquals("mp4a.40.2", acodec)
            assertEquals(123L, contentLength)
        }
        assertEquals(1_380_000L, expiry)
    }

    @Test fun absentOrMalformedExpiryUsesDefaultLifetime() {
        val (streams, expiry) = parseYtDlpDirectStreams(
            """{"formats":[{"format_id":"1","url":"https://cdn.test/file?expire=no"}]}""", now
        )
        assertTrue(streams.getValue("1").isDirectHttp)
        assertEquals(now + 25 * 60_000L, expiry)
        assertTrue(parseYtDlpDirectStreams("{}").first.isEmpty())
    }

    @Test fun expiresAtExactBoundaryAndRemovesDiskCopy() {
        val file = requireNotNull(cache.saveInfoJson("a", "{}"))
        val value = entry("a", file)
        cache.put(value)
        now = value.expiresAtMs - 1
        assertSame(value, cache.get("a"))
        now++
        assertNull(cache.get("a"))
        assertFalse(file.exists())
    }

    @Test fun versionMustMatchWhenBothSidesAreKnown() {
        val value = entry("a")
        cache.put(value)
        assertSame(value, cache.get("a"))
        assertSame(value, cache.get("a", version))
        assertNull(cache.get("a", EngineVersion.parse("2026.12.02")))
        val fast = value.copy(engineVersion = null)
        cache.put(fast)
        assertSame(fast, cache.get("a", version))
    }

    @Test fun diskAndMemoryFollowAccessOrder() {
        val files = (1..24).map {
            val key = it.toString()
            requireNotNull(cache.saveInfoJson(key, "{}")).also { file -> cache.put(entry(key, file)) }
        }
        assertEquals("1", cache.get("1")?.sourceKey)
        cache.put(entry("25", requireNotNull(cache.saveInfoJson("25", "{}"))))
        assertEquals("1", cache.get("1")?.sourceKey)
        assertTrue(files.first().isFile)
        assertFalse(files[1].exists())
        assertNull(cache.get("2"))
        assertEquals(24, dir.listFiles()?.size)
        cache.put(entry("26"))
        assertNull(cache.get("3"))
        assertFalse(files[2].exists())
    }

    @Test fun savesReplaceAtomicallyAndPruneOrphanedFiles() {
        val key = "https://example.test/path?secret"
        val file = requireNotNull(cache.saveInfoJson(key, "first"))
        assertTrue(file.name.matches(Regex("[0-9a-f]+\\.json")))
        assertEquals(file, cache.saveInfoJson(key, "second"))
        assertEquals("second", file.readText())
        repeat(30) { cache.saveInfoJson("key$it", "{}") }
        assertEquals(24, dir.listFiles()?.size)
        assertTrue(dir.listFiles().orEmpty().all { it.extension == "json" })
    }

    @Test fun invalidationReplacementAndClearRemoveFilesAndMissingFilesMiss() {
        fun save(key: String) = requireNotNull(cache.saveInfoJson(key, "{}")).also { cache.put(entry(key, it)) }
        val a = save("a")
        cache.invalidate("a")
        assertNull(cache.get("a"))
        assertFalse(a.exists())
        val b = save("b")
        cache.put(entry("b"))
        assertFalse(b.exists())
        save("c").delete()
        assertNull(cache.get("c"))
        save("d")
        cache.saveInfoJson("orphan", "{}")
        cache.clear()
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertNull(cache.get("d"))
        assertNull(cache.get("b"))
    }

    @Test fun parsesYtDlpTikTokCookiesWithQuotesEscapesAndScoping() {
        val nowMs = 1_700_000_000_000L
        val raw = listOf(
            "ttwid=1%7Cabc; Domain=.tiktok.com; Path=/; Secure; Expires=1828666207",
            "tt_csrf_token=abc; Domain=.tiktok.com; Path=/; Secure",
            """tt_chain_token="S3qtktb3gfMOhljwbJSWXg=="; Domain=.tiktok.com; Path=/; Secure; Expires=1813114207"""
        ).joinToString("; ")
        val cookies = parseYtDlpCookies(raw, nowMs)
        assertEquals(listOf("ttwid", "tt_csrf_token", "tt_chain_token"), cookies.map { it.name })
        assertEquals("1%7Cabc", cookies[0].value)
        assertEquals(1_828_666_207_000L, cookies[0].expiresAt)
        assertEquals("abc", cookies[1].value)
        assertFalse(cookies[1].persistent)
        assertEquals("S3qtktb3gfMOhljwbJSWXg==", cookies[2].value)
        assertEquals(1_813_114_207_000L, cookies[2].expiresAt)

        val cdnUrl = "https://v16-webapp-prime.tiktok.com/video/tos/clip.mp4".toHttpUrl()
        val insecureUrl = "http://v16-webapp-prime.tiktok.com/video/tos/clip.mp4".toHttpUrl()
        val foreignUrl = "https://cdn.other.test/video/clip.mp4".toHttpUrl()
        assertTrue(cookies.all { !it.hostOnly && it.domain == "tiktok.com" && it.path == "/" && it.secure })
        assertTrue(cookies.all { it.matches(cdnUrl) })
        assertTrue(cookies.none { it.matches(insecureUrl) })
        assertTrue(cookies.none { it.matches(foreignUrl) })
    }

    @Test fun unquotesEscapesHandlesAttributesExpiryHostOnlyAndSkipsMalformedCookies() {
        val nowMs = 1_700_000_000_000L
        val raw = listOf(
            """quoted="a;b\"c\\d\073e"; dOmAiN=.example.test; pAtH=/v; hTtPoNlY; SameSite=None; Comment=note; Version=1""",
            "hostonly=1; Domain=media.example.test; Path=relative",
            "maxage=ok; Domain=.example.test; Max-Age=60; Expires=1",
            "expired_epoch=no; Domain=.example.test; Expires=1700000000",
            "expired_zero_age=no; Domain=.example.test; Max-Age=0; Expires=1900000000",
            "expired_neg_age=no; Domain=.example.test; Max-Age=-5",
            "unscoped=no; Path=/; Secure",
            "=blankname; Domain=.example.test",
            "baddomain=no; Domain=..."
        ).joinToString("; ")
        val cookies = parseYtDlpCookies(raw, nowMs).associateBy { it.name }
        assertEquals(setOf("quoted", "hostonly", "maxage"), cookies.keys)

        val quoted = cookies.getValue("quoted")
        assertEquals("""a;b"c\d;e""", quoted.value)
        assertEquals("example.test", quoted.domain)
        assertEquals("/v", quoted.path)
        assertTrue(quoted.httpOnly)
        assertFalse(quoted.secure)
        assertFalse(quoted.hostOnly)

        val hostOnly = cookies.getValue("hostonly")
        assertEquals("media.example.test", hostOnly.domain)
        assertEquals("/", hostOnly.path)
        assertTrue(hostOnly.hostOnly)
        assertTrue(hostOnly.matches("https://media.example.test/x".toHttpUrl()))
        assertFalse(hostOnly.matches("https://sub.media.example.test/x".toHttpUrl()))

        val maxAge = cookies.getValue("maxage")
        assertEquals(nowMs + 60_000L, maxAge.expiresAt)

        assertTrue(parseYtDlpCookies(null, nowMs).isEmpty())
        assertTrue(parseYtDlpCookies("   ", nowMs).isEmpty())
    }

    @Test fun directStreamsStripCookieHeadersAndMergeFormatCookiesOverRoot() {
        val nowMs = 1_700_000_000_000L
        val (streams, _) = parseYtDlpDirectStreams(
            """{
                "http_headers":{"User-Agent":"ua","Cookie":"unscoped=root"},
                "cookies":"ttwid=root; Domain=.tiktok.com; Path=/; Secure; keep=1; Domain=.tiktok.com; Path=/; Secure",
                "formats":[{
                    "format_id":"v",
                    "url":"https://v16.tiktok.com/video.mp4",
                    "protocol":"https",
                    "ext":"mp4",
                    "filesize":100,
                    "vcodec":"h264",
                    "http_headers":{"cookie":"unscoped=fmt","Referer":"https://www.tiktok.com/"},
                    "cookies":"ttwid=fmt; Domain=.tiktok.com; Path=/; Secure; extra=2; Domain=.tiktok.com; Path=/v; Secure"
                }]
            }""",
            nowMs
        )
        val stream = streams.getValue("v")
        assertEquals(mapOf("User-Agent" to "ua", "Referer" to "https://www.tiktok.com/"), stream.headers)
        assertTrue(stream.headers.keys.none { it.equals("Cookie", ignoreCase = true) })
        val byName = stream.cookies.associateBy { it.name }
        assertEquals(setOf("ttwid", "keep", "extra"), byName.keys)
        assertEquals("fmt", byName.getValue("ttwid").value)
        assertEquals("1", byName.getValue("keep").value)
        assertEquals("2", byName.getValue("extra").value)
        assertEquals("/v", byName.getValue("extra").path)
    }

    @Test fun infersH264VcodecForArchiveOrgFormatsWithoutVcodec() {
        val (streams, _) = parseYtDlpDirectStreams(
            """{"formats":[
                {"format_id":"archive-mp4","url":"https://archive.org/download/item/video.mp4","protocol":"https",
                 "ext":"mp4","format":"h.264","filesize":5242880},
                {"format_id":"archive-null","url":"https://archive.org/download/item/video2.mp4","protocol":"https",
                 "ext":"mp4","format":"H.264","vcodec":null},
                {"format_id":"audio-only","url":"https://archive.org/download/item/audio.m4a","protocol":"https",
                 "ext":"m4a","format":"h.264","vcodec":"none","acodec":"mp4a.40.2"},
                {"format_id":"explicit-codec","url":"https://archive.org/download/item/vp9.webm","protocol":"https",
                 "ext":"webm","format":"h.264","vcodec":"vp9"},
                {"format_id":"unknown-format","url":"https://archive.org/download/item/other.mp4","protocol":"https",
                 "ext":"mp4","format":"MPEG4"}
            ]}""",
            now
        )
        assertEquals("h264", streams.getValue("archive-mp4").vcodec)
        assertEquals("h264", streams.getValue("archive-null").vcodec)
        assertNull(streams.getValue("audio-only").vcodec)
        assertEquals("vp9", streams.getValue("explicit-codec").vcodec)
        assertNull(streams.getValue("unknown-format").vcodec)
    }
}
