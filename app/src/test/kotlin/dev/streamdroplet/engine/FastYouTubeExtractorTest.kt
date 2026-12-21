package dev.streamdroplet.engine

import dev.streamdroplet.domain.FormatSelector
import dev.streamdroplet.domain.StreamPick
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FastYouTubeExtractorTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = "aBcDeF_gH-1"
    private val source = "https://youtu.be/$id?t=15"
    private val video = """{"itag":137,"url":"https://cdn.test/v","width":1920,"height":1080,"fps":60,
        "mimeType":"video/mp4; codecs=\"avc1.64002A\"","averageBitrate":4200000,"bitrate":5000000}"""
    private val audio = """{"itag":140,"url":"https://cdn.test/a","mimeType":"audio/mp4; codecs=\"mp4a.40.2\"",
        "contentLength":"4100000","audioChannels":2,"audioSampleRate":"44100","bitrate":128000}"""
    private val progressive = """{"itag":18,"url":"https://cdn.test/p","height":360,
        "mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\""}"""

    private fun response(
        adaptive: String = "$video,$audio",
        combined: String = "",
        details: String = "",
        status: String = """"status":"OK"""",
        lifetime: Long = 3600
    ) = """{
        "playabilityStatus":{$status},
        "videoDetails":{"videoId":"$id","title":"Test","author":"Creator","lengthSeconds":"42.5",
            "thumbnail":{"thumbnails":[{"width":1280,"url":"large"},{"width":480,"url":"small"}]}$details},
        "streamingData":{"expiresInSeconds":"$lifetime","adaptiveFormats":[$adaptive],"formats":[$combined]}
    }"""

    private fun parse(json: String) = parsePlayerResponse(id, source, json, "test-agent", 1_000_000)

    private fun fakeClient(reply: (Request) -> String) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(reply(request).toResponseBody()).build()
    }.build()

    @Test fun concurrentExtractionsShareOneVisitorAndReuseItAcrossInstances() = runBlocking {
        val requests = CopyOnWriteArrayList<Request>()
        val client = fakeClient { request ->
            requests += request
            if (request.url.encodedPath.endsWith("visitor_id")) {
                """{"responseContext":{"visitorData":"CgExampleVisitor"}}"""
            } else response()
        }
        val extractor = FastYouTubeExtractor(temp.root, client)
        val results = List(5) { async { extractor.extract(source) } }.awaitAll()
        assertTrue(results.all { it?.info?.id == id })
        assertEquals(id, FastYouTubeExtractor(temp.root, client).extract(source)?.info?.id)
        assertEquals(7, requests.size)
        assertTrue(requests.first().url.encodedPath.endsWith("visitor_id"))
        for (request in requests.drop(1)) {
            assertEquals("POST", request.method)
            assertEquals("/youtubei/v1/player", request.url.encodedPath)
            assertEquals("101", request.header("X-YouTube-Client-Name"))
            assertEquals("1.02", request.header("X-YouTube-Client-Version"))
            assertEquals("CgExampleVisitor", request.header("X-Goog-Visitor-Id"))
        }
    }

    @Test fun refreshesRejectedVisitorAndRetriesOnlyOnce() = runBlocking {
        File(temp.root, "yt-visitor.txt").writeText("${System.currentTimeMillis()}\nCgOldVisitor")
        val visitors = CopyOnWriteArrayList<String?>()
        val client = fakeClient { request ->
            visitors += request.header("X-Goog-Visitor-Id")
            if (request.url.encodedPath.endsWith("visitor_id")) {
                """{"responseContext":{"visitorData":"CgNewVisitor"}}"""
            } else response(status = """"status":"LOGIN_REQUIRED","reason":"Confirm you are not a bot"""")
        }
        assertNull(FastYouTubeExtractor(temp.root, client).extract(source))
        assertEquals(listOf("CgOldVisitor", null, "CgNewVisitor"), visitors.toList())
    }

    @Test fun refreshVisitorDiscardsValidCachedVisitorMintsPersistsAndUsesFreshOne() = runBlocking {
        val visitorFile = File(temp.root, "yt-visitor.txt")
        visitorFile.writeText("${System.currentTimeMillis()}\nCgStaleVisitor")
        val requests = CopyOnWriteArrayList<Request>()
        var mintCount = 0
        val client = fakeClient { request ->
            requests += request
            if (request.url.encodedPath.endsWith("visitor_id")) {
                mintCount++
                """{"responseContext":{"visitorData":"CgFreshVisitor$mintCount"}}"""
            } else response()
        }

        val extractor = FastYouTubeExtractor(temp.root, client)
        val refreshed = requireNotNull(extractor.extract(source, refreshVisitor = true))
        assertEquals(id, refreshed.info.id)
        assertEquals(listOf("visitor_id", "player"), requests.map { it.url.pathSegments.last() })
        assertEquals("CgFreshVisitor1", requests.last().header("X-Goog-Visitor-Id"))
        assertEquals("CgFreshVisitor1", visitorFile.readLines()[1])

        val reused = requireNotNull(FastYouTubeExtractor(temp.root, client).extract(source))
        assertEquals(id, reused.info.id)
        assertEquals(listOf("visitor_id", "player", "player"), requests.map { it.url.pathSegments.last() })
        assertEquals("CgFreshVisitor1", requests.last().header("X-Goog-Visitor-Id"))

        val refreshedFromMemory = requireNotNull(extractor.extract(source, refreshVisitor = true))
        assertEquals(id, refreshedFromMemory.info.id)
        assertEquals(listOf("visitor_id", "player", "player", "visitor_id", "player"), requests.map { it.url.pathSegments.last() })
        assertEquals("CgFreshVisitor2", requests.last().header("X-Goog-Visitor-Id"))
        assertEquals("CgFreshVisitor2", visitorFile.readLines()[1])
        assertTrue(requests.none { it.header("X-Goog-Visitor-Id") == "CgStaleVisitor" })
    }

    @Test fun expiredVisitorFallsBackToServiceWorkerAndAgeCheckIsNotRetried() = runBlocking {
        File(temp.root, "yt-visitor.txt").writeText("${System.currentTimeMillis() - 21_600_000}\nCgOldVisitor")
        val requests = CopyOnWriteArrayList<Request>()
        val client = fakeClient { request ->
            requests += request
            when (request.url.pathSegments.last()) {
                "visitor_id" -> "{}"
                "sw.js_data" -> """["CgFallbackVisitor"]"""
                else -> response(status = """"status":"LOGIN_REQUIRED","reason":"Confirm your age"""")
            }
        }
        assertNull(FastYouTubeExtractor(temp.root, client).extract(source))
        assertEquals(listOf("visitor_id", "sw.js_data", "player"), requests.map { it.url.pathSegments.last() })
        assertEquals("GET", requests[1].method)
        assertEquals("CgFallbackVisitor", requests.last().header("X-Goog-Visitor-Id"))
    }

    @Test fun acceptsCanonicalYouTubeItemsOnly() {
        listOf(
            source, "https://www.youtube.com/watch?v=$id&list=list", "https://youtube.com/shorts/$id",
            "https://m.youtube.com/watch?v=$id"
        ).forEach { assertEquals(id, extractYoutubeVideoId(it)) }
        listOf(
            "https://www.youtube.com/playlist?list=abc", "https://youtube.com/channel/123",
            "https://youtube.com/@creator", "https://www.tiktok.com/@user/video/$id",
            "https://youtu.be/short", "$source https://youtu.be/12345678901"
        ).forEach { assertNull(extractYoutubeVideoId(it)) }
    }

    @Test fun mapsPlayerMetadataAndChoosesCompatibleStreams() {
        val extra = """
            {"itag":313,"url":"https://cdn.test/vp9","width":3840,"height":2160,"fps":60,
             "mimeType":"video/webm; codecs=\"vp9\"","colorInfo":{"transferCharacteristics":"COLOR_TRANSFER_CHARACTERISTICS_SMPTEST2084"}},
            {"itag":401,"url":"https://cdn.test/av1","width":3840,"height":2160,"fps":60,
             "mimeType":"video/mp4; codecs=\"av01.0.12M.10\"","colorInfo":{"transferCharacteristics":"COLOR_TRANSFER_CHARACTERISTICS_ARIB_STD_B67"}},
            {"itag":251,"url":"https://cdn.test/opus","mimeType":"audio/webm; codecs=\"opus\"","bitrate":160000},
            {"itag":140,"url":"https://cdn.test/drc","mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","isDrc":true,"bitrate":192000}
        """
        val entry = requireNotNull(parse(response("$video,$audio,$extra", progressive)))
        assertEquals("youtube:$id", entry.sourceKey)
        assertEquals(source, entry.sourceUrl)
        assertNull(entry.infoJsonFile)
        assertNull(entry.engineVersion)
        val info = entry.info
        assertEquals("Youtube", info.extractorKey)
        assertEquals("https://www.youtube.com/watch?v=$id", info.webpageUrl)
        assertEquals("Test", info.title)
        assertEquals("Creator", info.uploader)
        assertEquals(42.5, info.durationSec)
        assertEquals("large", info.thumbnailUrl)
        val formats = info.formats.associateBy { it.id }
        assertEquals(7, formats.size)
        assertEquals(formats.keys, entry.streamsById.keys)
        assertTrue(entry.streamsById.values.all { it.isDirectHttp && it.headers == mapOf("User-Agent" to "test-agent") })
        with(formats.getValue("137")) {
            assertEquals("avc1.64002A", vcodec)
            assertNull(acodec)
            assertEquals(60.0, fps)
            assertEquals(4200.0, tbr)
            assertEquals("SDR", dynamicRange)
            assertFalse(hasDrm)
        }
        with(formats.getValue("140")) {
            assertNull(vcodec)
            assertEquals("mp4a.40.2", acodec)
            assertEquals("m4a", ext)
            assertEquals(128.0, abr)
            assertEquals(44100, asr)
            assertEquals(2, channels)
            assertNull(languagePreference)
            assertEquals(4100000L, entry.streamsById.getValue(id).contentLength)
        }
        assertEquals("HDR10", formats.getValue("313").dynamicRange)
        assertEquals("HLG", formats.getValue("401").dynamicRange)
        assertTrue(formats.getValue("140-drc").isDrc)
        val options = FormatSelector.options(info)
        val mp4 = options.video.getValue(VideoContainer.MP4)
        assertEquals(StreamPick("137", "140", false), mp4.single { it.quality == VideoQuality.P1080 }.pick)
        assertEquals(StreamPick("313", "251", false), options.video.getValue(VideoContainer.WEBM).first().pick)
    }

    @Test fun progressiveAloneIsPlayableAndDoesNotOfferSilentVariants() {
        val cached = requireNotNull(parse(response(video, progressive)))
        assertEquals("mp4a.40.2", cached.info.formats.single().acodec)
        assertEquals("avc1.42001E", cached.info.formats.single().vcodec)
        assertEquals(setOf("18"), cached.streamsById.keys)
    }

    @Test fun rejectsLiveUpcomingLoginAndMalformedResponses() {
        for (key in listOf("isLive", "isLiveContent", "isUpcoming")) {
            assertNull(parse(response(details = ""","$key":true""")))
        }
        assertNull(parse(response(status = """"status":"OK","liveStreamability":{}""")))
        assertNull(parse(response(status = """"status":"LOGIN_REQUIRED","reason":"Private video"""")))
        assertNull(parse("{"))
        assertNull(parse("{}"))
    }

    @Test fun requiresDirectUnprotectedVideoAndAudio() {
        assertNull(parse(response(video)))
        assertNull(parse(response(audio)))
        assertNull(parse(response(video.replace("url", "signatureCipher") + "," + audio)))
        assertNull(parse(response(video.replace("https://cdn.test/v", " ") + "," + audio)))
        assertNull(parse(response(video.replaceFirst("{", """{"drmFamilies":["WIDEVINE"],""") + "," + audio)))
    }

    @Test fun defaultTrackKeepsItagEvenWhenDubsComeFirst() {
        fun track(language: String, default: Boolean) = audio.replaceFirst(
            "{", """{"audioTrack":{"id":"$language.4","audioIsDefault":$default},"""
        ).replace("cdn.test/a", "cdn.test/$language")
        val tracks = listOf(track("de", false), track("fr", false), track("en", true))
        val entry = requireNotNull(parse(response((tracks + video).joinToString(","))))
        assertEquals(4, entry.streamsById.size)
        assertEquals("https://cdn.test/en", entry.streamsById.getValue("140").url)
        val sounds = entry.info.formats.filter { it.acodec != null }
        assertEquals(listOf(-1, -1, 10), sounds.map { it.languagePreference })
        assertEquals("140", FormatSelector.options(entry.info).video.getValue(VideoContainer.MP4).first().pick.audioId)
    }

    @Test fun boundsLifetimeAndUsesEarliestSignedExpiryWithMargin() {
        assertEquals(4_480_000L, parse(response())?.expiresAtMs)
        assertEquals(18_880_000L, parse(response(lifetime = 50_000))?.expiresAtMs)
        val signed = response().replace("test/v", "test/v?expire=1800").replace("test/a", "test/a?a=1&expire=1400")
        assertEquals(1_280_000L, parse(signed)?.expiresAtMs)
        assertNull(parse(response(lifetime = 90)))
    }
}
