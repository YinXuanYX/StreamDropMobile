package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineReleaseTest {
    private val prefix = "https://github.com/yt-dlp/yt-dlp/releases/tag/"
    private val version = checkNotNull(EngineVersion.parse("2026.12.06"))
    private val digest = "0123456789abcdef".repeat(4)

    @Test
    fun readsStableReleaseTagWithOptionalRevision() {
        assertEquals(version, EngineRelease.fromRedirect("${prefix}2026.12.06"))
        assertEquals("2026.12.06.10", EngineRelease.fromRedirect("${prefix}2026.12.06.10")?.value)
    }

    @Test
    fun rejectsNoncanonicalRedirectsAndTags() {
        val locations = listOf(
            "http://github.com/yt-dlp/yt-dlp/releases/tag/2026.12.06",
            "https://github.com.example.com/yt-dlp/yt-dlp/releases/tag/2026.12.06",
            "https://github.com/yt-dlp/yt-dlp-nightly-builds/releases/tag/2026.12.06",
            "https://github.com/yt-dlp/yt-dlp/releases/latest",
            "${prefix}2026.12.06?ref=latest",
            "${prefix}2026.12.06/asset",
            "${prefix}2026.12.6",
            "${prefix}2026.12.06-nightly"
        )
        locations.forEach { assertNull(it, EngineRelease.fromRedirect(it)) }
    }

    @Test
    fun comparesDatesAndRevisionsNumericallyWithoutOverflow() {
        val ordered = listOf(
            "2025.12.31.99",
            "2026.01.01",
            "2026.01.01.2",
            "2026.01.01.10",
            "2026.01.01.184467440737095516160",
            "2026.01.02"
        ).map { checkNotNull(EngineVersion.parse(it)) }

        assertTrue(ordered.zipWithNext().all { (older, newer) -> older < newer })
        assertEquals(0, version.compareTo(checkNotNull(EngineVersion.parse("2026.12.06.000"))))
    }

    @Test
    fun selectsAndNormalizesTheExactAssetDigest() {
        val manifest = "$digest  yt-dlp.exe\r\n${digest.uppercase()}  yt-dlp\r\n$digest  SHA2-512SUMS\r\n"
        val release = EngineRelease.fromManifest(version, manifest)

        assertEquals(version, release?.version)
        assertEquals(digest, release?.digest?.value)
    }

    @Test
    fun rejectsAnAbsentOrMalformedAssetDigest() {
        val invalid = listOf(
            "$digest  yt-dlp.exe",
            "$digest  YT-DLP",
            "${digest.dropLast(1)}  yt-dlp",
            "${digest.dropLast(1)}g  yt-dlp",
            "$digest yt-dlp",
            "$digest *yt-dlp",
            "$digest  yt-dlp "
        )
        invalid.forEach { assertNull(it, EngineRelease.fromManifest(version, it)) }
    }

    @Test
    fun rejectsDuplicateEntriesEvenWhenOneIsMalformed() {
        assertNull(EngineRelease.fromManifest(version, "$digest  yt-dlp\n$digest  yt-dlp"))
        assertNull(EngineRelease.fromManifest(version, "$digest  yt-dlp\nbad-hash  yt-dlp"))
    }

    @Test
    fun journalStatesRoundTrip() {
        val release = EngineRelease(version, checkNotNull(Sha256.parse(digest)))
        val prior = EngineBackup(checkNotNull(Sha256.parse("f".repeat(64))), EngineVersion.parse("2025.11.12"))
        listOf(
            EngineJournal.Idle(),
            EngineJournal.Idle(prior),
            EngineJournal.Staged(release),
            EngineJournal.Staged(release, prior),
            EngineJournal.Swapped(release, prior),
        ).forEach { assertEquals(it, EngineJournal.decode(it.encode())) }
    }

    @Test
    fun readsJournalsWrittenBeforePriorTags() {
        assertEquals(EngineJournal.Idle(), EngineJournal.decode("""{"state":"IDLE"}"""))
        val staged = EngineJournal.decode("""{"state":"STAGED","tag":"2026.12.06","sha256":"$digest","priorSha256":"$digest"}""")
        assertEquals(EngineJournal.Staged(EngineRelease(version, checkNotNull(Sha256.parse(digest))),
            EngineBackup(checkNotNull(Sha256.parse(digest)), null)), staged)
    }

    @Test
    fun rejectsUnreadableJournals() {
        listOf(
            "",
            "{\"state\":",
            """{"state":"SWAPPED","tag":"2026.12.06","sha256":"$digest"}""",
            """{"state":"STAGED","tag":"latest","sha256":"$digest"}""",
            """{"state":"IDLE","priorSha256":"short"}""",
            """{"state":"DONE"}""",
        ).forEach { assertNull(it, EngineJournal.decode(it)) }
    }
}
