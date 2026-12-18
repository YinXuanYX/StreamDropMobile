package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FailuresTest {
    private fun kind(output: String, signedIn: Boolean = false) = Failures.classify(output, signedIn).kind

    // The four rejection fixtures recorded by T00 on the phone.
    @Test
    fun classifiesTheRecordedFixtures() {
        assertEquals(FailureKind.UNSUPPORTED, kind("ERROR: Unsupported URL: [url]"))
        assertEquals(FailureKind.REMOVED, kind("ERROR: [youtube] EaaXBJr7fkY: This video is unavailable"))
        assertEquals(
            FailureKind.PRIVATE,
            kind(
                "ERROR: [youtube] pWRVE8P9npM: Private video. If the owner of this video has granted you access, please sign in. " +
                    "Use --cookies-from-browser or --cookies for the authentication."
            )
        )
        assertEquals(
            FailureKind.AGE,
            kind(
                "ERROR: [youtube] 6cUT0U1nBXE: Sign in to confirm your age. This video may be inappropriate for some users. " +
                    "Use --cookies-from-browser or --cookies for the authentication."
            )
        )
    }

    // Spike case c13: the stderr of a download that lost the network.
    @Test
    fun classifiesANetworkDropDuringDownload() {
        val stderr = "WARNING: Unknown codec iamf.001.001.Opus\n" +
            "ERROR: \r[download] Got error: [Errno 101] Network is unreachable. Giving up after 10 retries\n" +
            "ERROR: \r[download] Got error: [Errno 101] Network is unreachable. Giving up after 10 retries\n"
        assertEquals(FailureKind.NETWORK, kind(stderr))
        assertEquals(NextAction.RETRY, Failures.classify(stderr, signedIn = false).action)
    }

    @Test
    fun classifiesAnOfflineAnalysis() {
        assertEquals(
            FailureKind.NETWORK,
            kind(
                "ERROR: [youtube] aqz-KE-bpKQ: Unable to download API page: <urlopen error [Errno 7] No address associated with hostname> " +
                    "(caused by TransportError('<urlopen error [Errno 7] No address associated with hostname>'))"
            )
        )
        assertEquals(FailureKind.NETWORK, kind("ERROR: Unable to download webpage: <urlopen error timed out>"))
        assertEquals(FailureKind.UNKNOWN, kind("ERROR: Unable to download webpage: HTTP Error 404: Not Found"))
    }

    @Test
    fun anExplicitBotCheckWinsOverHttp403() {
        val stderr = "ERROR: unable to download video data: HTTP Error 403: Forbidden\n" +
            "ERROR: [youtube] aqz-KE-bpKQ: Sign in to confirm you’re not a bot. Use --cookies-from-browser or --cookies for the authentication."
        assertEquals(FailureKind.BOT_CHECK, kind(stderr))
        assertEquals(FailureKind.UNKNOWN, kind("ERROR: unable to download video data: HTTP Error 403: Forbidden"))
    }

    @Test
    fun classifiesRateLimits() {
        assertEquals(FailureKind.RATE_LIMIT, kind("ERROR: [youtube] x: HTTP Error 429: Too Many Requests"))
        assertEquals(NextAction.RETRY, Failures.action(FailureKind.RATE_LIMIT, signedIn = false))
    }

    @Test
    fun classifiesExtractorBreakage() {
        assertEquals(FailureKind.EXTRACTOR, kind("ERROR: [youtube] x: nsig extraction failed: You may experience throttling"))
        assertEquals(FailureKind.EXTRACTOR, kind("ERROR: [youtube] x: Unable to extract yt initial data; please report this issue on GitHub"))
        assertEquals(NextAction.UPDATE_ENGINE, Failures.action(FailureKind.EXTRACTOR, signedIn = false))
    }

    @Test
    fun aPoTokenWarningIsNeverTheFailure() {
        val stderr = "WARNING: [youtube] x: Some formats require a GVS PO Token which was not provided. They will be skipped. " +
            "Sign in to confirm you're not a bot\n" +
            "ERROR: Unsupported URL: [url]"
        assertEquals(FailureKind.UNSUPPORTED, kind(stderr))
        assertEquals(FailureKind.UNKNOWN, kind("WARNING: [youtube] x: Some formats require a GVS PO Token which was not provided"))
    }

    @Test
    fun anUpcomingLiveEventIsUpcoming() {
        assertEquals(FailureKind.UPCOMING, kind("ERROR: [youtube] x: This live event will begin in 3 hours."))
        assertEquals(FailureKind.LIVE, kind("ERROR: [youtube] x: This live event has ended."))
    }

    @Test
    fun theOtherKindsMatchTheirEvidence() {
        val cases = mapOf(
            "ERROR: [youtube] x: The provided YouTube account cookies are no longer valid." to FailureKind.SESSION_EXPIRED,
            "ERROR: [youtube] x: Join this channel to get access to members-only content" to FailureKind.MEMBERS_ONLY,
            "ERROR: [youtube] x: Premieres in 2 days" to FailureKind.UPCOMING,
            "ERROR: [youtube] x: The uploader has not made this video available in your country" to FailureKind.GEO,
            "ERROR: [youtube] x: This video is not available in your country" to FailureKind.GEO,
            "ERROR: [x] y: This video is DRM protected" to FailureKind.DRM,
            "ERROR: [vimeo] y: This video requires login. Use --cookies or --username" to FailureKind.LOGIN_REQUIRED,
            "ERROR: [youtube] x: This video has been removed by the uploader" to FailureKind.REMOVED,
            "ERROR: [youtube] x: Requested format is not available. Use --list-formats" to FailureKind.FORMAT_UNAVAILABLE,
            "ERROR: unable to write data: [Errno 28] No space left on device" to FailureKind.NO_SPACE,
            "ERROR: Postprocessing: Conversion failed!" to FailureKind.CONVERSION,
            "java.io.IOException: Cannot run program \"libpython.so\": error=13, Permission denied" to FailureKind.ENGINE_UNAVAILABLE,
            "something odd happened" to FailureKind.UNKNOWN,
        )
        cases.forEach { (stderr, expected) -> assertEquals(stderr, expected, kind(stderr)) }
    }

    @Test
    fun contentUnavailableNeedsSignInOnlyWhileSignedOut() {
        val stderr = "ERROR: [instagram] x: This content isn't available"
        assertEquals(FailureKind.LOGIN_REQUIRED, kind(stderr, signedIn = false))
        assertEquals(FailureKind.UNKNOWN, kind(stderr, signedIn = true))
    }

    @Test
    fun privateAndMembersOnlyOfferSignInOnlyWhileSignedOut() {
        listOf(FailureKind.PRIVATE, FailureKind.MEMBERS_ONLY).forEach {
            assertEquals(NextAction.SIGN_IN, Failures.action(it, signedIn = false))
            assertEquals(NextAction.NONE, Failures.action(it, signedIn = true))
        }
        assertEquals(NextAction.SIGN_IN_AGAIN, Failures.action(FailureKind.SESSION_EXPIRED, signedIn = true))
    }

    @Test
    fun everyKindHasOneAction() {
        FailureKind.entries.forEach { Failures.action(it, signedIn = false) }
        assertEquals(NextAction.EDIT_LINK, Failures.action(FailureKind.UNSUPPORTED, signedIn = false))
        assertEquals(NextAction.CHOOSE_QUALITY, Failures.action(FailureKind.FORMAT_UNAVAILABLE, signedIn = false))
    }

    @Test
    fun detailIsRedacted() {
        val stderr = """
            [download] Destination: /data/user/0/dev.streamdroplet/files/work/abc/video.f137.mp4
            ERROR: unable to download https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1&id=o-AB&itag=137&pot=secret&sig=AOq0QJ8w
            ERROR: from /storage/emulated/0/Android/data/dev.streamdroplet/files/work/abc
            Cookie: SID=topsecret; HSID=alsosecret
            ERROR: https://example.com/watch?v=1&token=abc123
        """.trimIndent()
        val detail = Failures.classify(stderr, signedIn = false).detail
        assertFalse(detail, detail.contains("sig="))
        assertFalse(detail, detail.contains("/data/user/0"))
        assertFalse(detail, detail.contains("/storage/emulated"))
        assertFalse(detail, detail.contains("topsecret"))
        assertFalse(detail, detail.contains("secret"))
        assertFalse(detail, detail.contains("abc123"))
        assertTrue(detail, detail.contains("<app>/files/work/abc/video.f137.mp4"))
        assertTrue(detail, detail.contains("googlevideo.com/videoplayback?<redacted>"))
    }

    @Test
    fun detailKeepsTheLast20Lines() {
        val stderr = (1..30).joinToString("\n") { "line $it" }
        val detail = Failures.classify(stderr, signedIn = false).detail.lines()
        assertEquals(Failures.DETAIL_LINES, detail.size)
        assertEquals("line 11", detail.first())
        assertEquals("line 30", detail.last())
    }

    @Test
    fun appFoundFailuresKeepTheirKind() {
        val failure = Failures.of(FailureKind.NO_SPACE, "Free 1 bytes, need 2", signedIn = false)
        assertEquals(FailureKind.NO_SPACE, failure.kind)
        assertEquals(NextAction.RETRY, failure.action)
    }

    @Test
    fun onlyYouTubeFailuresThatAskedForSignInRetryAfterSigningIn() {
        val youtube = Links.parse("https://www.youtube.com/watch?v=6cUT0U1nBXE").links.single()
        val other = Links.parse("https://soundcloud.com/artist/track").links.single()
        val retried = FailureKind.entries.filter { Failures.retriesAfterSignIn(it, youtube) }.toSet()
        assertEquals(
            setOf(FailureKind.BOT_CHECK, FailureKind.AGE, FailureKind.PRIVATE, FailureKind.MEMBERS_ONLY, FailureKind.SESSION_EXPIRED),
            retried
        )
        assertTrue(FailureKind.entries.none { Failures.retriesAfterSignIn(it, other) })
    }

    @Test
    fun anItemWithNoFormatsIsClassifiedFromItsWarnings() {
        fun kindOf(stderr: String, liveStatus: String? = null) =
            Failures.classify(Failures.noFormatsOutput(stderr, liveStatus), signedIn = false).kind

        val botCheck = "WARNING: [youtube] No title found in player responses\n" +
            "WARNING: [youtube] EaaXBJr7fkY: Sign in to confirm you’re not a bot. Use --cookies for the authentication."
        assertEquals(FailureKind.BOT_CHECK, kindOf(botCheck))
        assertEquals(NextAction.SIGN_IN, Failures.classify(Failures.noFormatsOutput(botCheck, null), signedIn = false).action)
        assertEquals(FailureKind.UPCOMING, kindOf("", liveStatus = "is_upcoming"))
        assertEquals(FailureKind.DRM, kindOf("WARNING: [Foo] 123: This video is DRM protected"))
        // A PO Token notice alone names no failure, so the item fails as unknown with Retry.
        assertEquals(FailureKind.UNKNOWN, kindOf("WARNING: [youtube] abc: Some formats require a GVS PO Token"))
    }
}
