package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class LinksTest {
    private val youtube = SiteKey("youtube.com")

    private fun single(text: String): SourceRef {
        val lines = Links.parse(text).lines
        assertEquals(text, 1, lines.size)
        return (lines.single() as ParsedLine.Link).source
    }

    private fun item(input: String, key: String, site: String) = SourceRef(input, SourceKey(key), SourceKind.ITEM, SiteKey(site))

    @Test
    fun readsTheSharedClipAndKeepsEveryParameterInInput() {
        val parsed = Links.parse("Watch this https://youtu.be/aqz-KE-bpKQ?si=abc")

        val expected = SourceRef("https://youtu.be/aqz-KE-bpKQ?si=abc", SourceKey("youtube:aqz-KE-bpKQ"), SourceKind.ITEM, youtube)
        assertEquals(listOf(ParsedLine.Link(expected)), parsed.lines)
    }

    @Test
    fun countsTheProofBatch() {
        val batch = """
            https://www.youtube.com/watch?v=sO_lhW8av3U
            https://www.youtube.com/shorts/ljj8nhLYt6A
            https://archive.org/details/BigBuckBunny_124
            https://www.youtube.com/watch?v=aqz-KE-bpKQ
            https://youtu.be/sO_lhW8av3U
            This line has no link.
        """.trimIndent() + "\n"

        val parsed = Links.parse(batch)

        assertEquals(
            listOf("youtube:sO_lhW8av3U", "youtube:ljj8nhLYt6A", "https://archive.org/details/BigBuckBunny_124", "youtube:aqz-KE-bpKQ"),
            parsed.links.map { it.key.value }
        )
        assertEquals(4, parsed.links.size)
        assertEquals(1, parsed.repeats)
        assertEquals(1, parsed.notLinks)
        val repeat = parsed.lines[4] as ParsedLine.Duplicate
        assertEquals(1, repeat.firstLine)
        assertEquals("https://youtu.be/sO_lhW8av3U", repeat.source.input)
        assertEquals(ParsedLine.NotALink("This line has no link."), parsed.lines[5])
    }

    @Test
    fun trimsTrailingPunctuationAndUnmatchedClosers() {
        assertEquals(item("https://example.com/a", "https://example.com/a", "example.com"), single("(see https://example.com/a)."))
        assertEquals("https://example.com/a", single("[https://example.com/a]").input)
        assertEquals("https://example.com/a", single("<https://example.com/a>,").input)
        assertEquals("https://example.com/a", single("\"https://example.com/a\"!?").input)
        assertEquals("https://example.com/{a}", single("{https://example.com/{a}}").input)
        assertEquals("https://en.wikipedia.org/wiki/Foo_(bar)", single("https://en.wikipedia.org/wiki/Foo_(bar)").input)
        assertEquals("https://en.wikipedia.org/wiki/Foo_(bar)", single("(https://en.wikipedia.org/wiki/Foo_(bar)).").input)
    }

    @Test
    fun prefixesBareWwwTokensButNotWwwInsideAnotherUrl() {
        assertEquals(item("https://www.example.com/page", "https://www.example.com/page", "example.com"), single("go to www.example.com/page"))
        assertEquals("https://www.example.com", single("(www.example.com)").input)
        assertEquals("https://www.example.com", single("'www.example.com'").input)
        assertEquals("https://www.example.com/a/www.other.com", single("https://www.example.com/a/www.other.com").input)
        assertEquals(listOf(ParsedLine.NotALink("xwww.example.com")), Links.parse("xwww.example.com").lines)
    }

    @Test
    fun matchesTheSchemeCaseInsensitivelyAndLowercasesSchemeAndHost() {
        assertEquals(item("HTTP://EXAMPLE.com/A", "http://example.com/A", "example.com"), single("HTTP://EXAMPLE.com/A"))
        assertEquals("https://www.example.com/A", single("hTtPs://WWW.Example.COM/A/").key.value)
    }

    @Test
    fun encodesInternationalHosts() {
        assertEquals(item("https://bücher.example/x", "https://xn--bcher-kva.example/x", "xn--bcher-kva.example"), single("https://bücher.example/x"))
    }

    @Test
    fun dropsDefaultPortFragmentTrailingSlashAndTrackingParams() {
        assertEquals(
            "https://example.com/Path?id=7&b=2",
            single("https://Example.com:443/Path/?utm_source=a&id=7&si=x&fbclid=y&utm_medium=b&igshid=z&b=2#top").key.value
        )
        assertEquals("http://example.com/a", single("http://example.com:80/a").key.value)
        assertEquals("https://example.com", single("https://example.com/?utm_source=a&si=b#frag").key.value)
        assertEquals("https://example.com/a?sid=1&si_x=2", single("https://example.com/a?sid=1&si_x=2").key.value)
        assertEquals("https://example.com:8443/a", single("https://example.com:8443/a").key.value)
        assertEquals("http://example.com:443", single("http://example.com:443/").key.value)
        assertEquals("https://example.com/a?utm_source=a#top", single("https://example.com/a?utm_source=a#top").input)
    }

    @Test
    fun keysEveryYoutubeVideoAliasById() {
        val aliases = listOf(
            "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
            "https://youtube.com/watch?v=aqz-KE-bpKQ",
            "https://m.youtube.com/watch?v=aqz-KE-bpKQ&feature=share",
            "https://music.youtube.com/watch?v=aqz-KE-bpKQ",
            "https://youtu.be/aqz-KE-bpKQ",
            "https://www.youtube.com/shorts/aqz-KE-bpKQ",
            "https://www.youtube.com/live/aqz-KE-bpKQ",
            "https://www.youtube.com/embed/aqz-KE-bpKQ",
            "https://www.youtube-nocookie.com/embed/aqz-KE-bpKQ",
            "https://www.youtube.com/v/aqz-KE-bpKQ",
            "https://www.youtube.com/watch?feature=share&v=aqz-KE-bpKQ"
        )
        aliases.forEach { url ->
            assertEquals(url, SourceRef(url, SourceKey("youtube:aqz-KE-bpKQ"), SourceKind.ITEM, youtube), single(url))
        }
    }

    @Test
    fun keysAWatchLinkWithAListByVideo() {
        val url = "https://www.youtube.com/watch?v=aqz-KE-bpKQ&list=UUSHSMOQeBJ2RAnuFungnQOxLg"
        assertEquals(SourceRef(url, SourceKey("youtube:aqz-KE-bpKQ"), SourceKind.ITEM, youtube), single(url))
    }

    @Test
    fun fallsBackToTheGenericKeyForAnInvalidVideoId() {
        val invalid = mapOf(
            "https://www.youtube.com/watch?v=aqz-KE-bp+Q" to "https://www.youtube.com/watch?v=aqz-KE-bp+Q",
            "https://youtu.be/aqz-KE-bpK" to "https://youtu.be/aqz-KE-bpK",
            "https://youtu.be/aqz-KE-bpKQQ" to "https://youtu.be/aqz-KE-bpKQQ",
            "https://m.youtube.com/shorts/aqz-KE-bp%Q" to "https://m.youtube.com/shorts/aqz-KE-bp%Q"
        )
        invalid.forEach { (url, key) ->
            assertEquals(url, SourceRef(url, SourceKey(key), SourceKind.ITEM, youtube), single(url))
        }
    }

    @Test
    fun usesTheGenericKeyForOtherYoutubePaths() {
        val url = "https://www.youtube.com/feed/subscriptions?utm_source=x"
        assertEquals(SourceRef(url, SourceKey("https://www.youtube.com/feed/subscriptions"), SourceKind.ITEM, youtube), single(url))
    }

    @Test
    fun keysPlaylistsAsCollections() {
        val url = "https://www.youtube.com/playlist?list=UUSHSMOQeBJ2RAnuFungnQOxLg&si=x"
        assertEquals(
            SourceRef(url, SourceKey("youtube-list:UUSHSMOQeBJ2RAnuFungnQOxLg"), SourceKind.COLLECTION, youtube),
            single(url)
        )
    }

    @Test
    fun pointsChannelRootsAndFeaturedAtTheVideosTab() {
        val channels = mapOf(
            "https://www.youtube.com/@BlenderOfficial" to "https://www.youtube.com/@BlenderOfficial/videos",
            "https://www.youtube.com/@BlenderOfficial/" to "https://www.youtube.com/@BlenderOfficial/videos",
            "https://www.youtube.com/@BlenderOfficial/featured?view=0" to "https://www.youtube.com/@BlenderOfficial/videos?view=0",
            "https://m.youtube.com/@BlenderOfficial/videos" to "https://m.youtube.com/@BlenderOfficial/videos"
        )
        channels.forEach { (url, input) ->
            assertEquals(url, SourceRef(input, SourceKey("youtube-channel:@blenderofficial"), SourceKind.COLLECTION, youtube), single(url))
        }
        assertEquals(
            SourceRef(
                "https://www.youtube.com/channel/UCSMOQeBJ2RAnuFungnQOxLg/videos",
                SourceKey("youtube-channel:UCSMOQeBJ2RAnuFungnQOxLg"),
                SourceKind.COLLECTION,
                youtube
            ),
            single("https://www.youtube.com/channel/UCSMOQeBJ2RAnuFungnQOxLg")
        )
        assertEquals("youtube-channel:c/BlenderFoundation", single("https://www.youtube.com/c/BlenderFoundation/featured").key.value)
        assertEquals("https://www.youtube.com/c/BlenderFoundation/videos", single("https://www.youtube.com/c/BlenderFoundation/featured").input)
        assertEquals("youtube-channel:user/BlenderFoundation", single("https://www.youtube.com/user/BlenderFoundation").key.value)
    }

    @Test
    fun keysOtherChannelTabsSeparately() {
        val shorts = "https://www.youtube.com/@BlenderOfficial/shorts"
        assertEquals(
            SourceRef(shorts, SourceKey("youtube-channel:@blenderofficial/shorts"), SourceKind.COLLECTION, youtube),
            single(shorts)
        )
        assertEquals("youtube-channel:UCSMOQeBJ2RAnuFungnQOxLg/streams", single("https://www.youtube.com/channel/UCSMOQeBJ2RAnuFungnQOxLg/streams").key.value)

        val parsed = Links.parse("https://www.youtube.com/@BlenderOfficial\nhttps://www.youtube.com/@BlenderOfficial/shorts")
        assertEquals(2, parsed.links.size)
        assertEquals(0, parsed.repeats)
    }

    @Test
    fun keepsEveryLinkOnALineAndDropsTheProse() {
        val parsed = Links.parse("first https://a.example/1 then www.b.example/2, and https://youtu.be/aqz-KE-bpKQ https://youtu.be/aqz-KE-bpKQ")

        assertEquals(
            listOf("https://a.example/1", "https://www.b.example/2", "youtube:aqz-KE-bpKQ"),
            parsed.links.map { it.key.value }
        )
        assertEquals(1, (parsed.lines[3] as ParsedLine.Duplicate).firstLine)
        assertEquals(0, parsed.notLinks)
    }

    @Test
    fun treatsTokensWithoutAValidHostAsProse() {
        val longLabel = "a".repeat(64)
        val lines = listOf("https://", "see https:///path", "https://user@:8080/x", "https://$longLabel.example/x")
        lines.forEach { line ->
            assertEquals(line, listOf(ParsedLine.NotALink(line)), Links.parse(line).lines)
        }
        assertEquals(listOf("https://a.example"), Links.parse("https:// and https://a.example").links.map { it.input })
    }

    @Test
    fun trimsProseLinesAndIgnoresBlankLines() {
        val parsed = Links.parse("\n   \n  This line has no link.  \r\n\t\nhttps://youtu.be/aqz-KE-bpKQ\n\nhttps://www.youtube.com/watch?v=aqz-KE-bpKQ\n")

        assertEquals(3, parsed.lines.size)
        assertEquals(ParsedLine.NotALink("This line has no link."), parsed.lines[0])
        assertEquals("youtube:aqz-KE-bpKQ", parsed.links.single().key.value)
        assertEquals(5, (parsed.lines[2] as ParsedLine.Duplicate).firstLine)
        assertEquals(ParsedText(emptyList()), Links.parse(" \n\n"))
    }
}
