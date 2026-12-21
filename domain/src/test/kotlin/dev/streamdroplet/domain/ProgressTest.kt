package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressTest {
    private val videoBytes = 282_209_171L
    private val audioBytes = 30_767_611L

    private val recorded: List<ProgressLine> = checkNotNull(javaClass.getResource("/progress/t09-299-258.log")).readText()
        .lines().filter { it.isNotBlank() }.map { checkNotNull(Progress.parse(it)) { it } }

    private fun replay(expectedTotalBytes: Long?): List<Pair<ProgressLine, TransferProgress>> {
        val aggregator = ProgressAggregator(expectedTotalBytes)
        return recorded.map { it to aggregator.onLine(it) }
    }

    private fun List<Pair<ProgressLine, TransferProgress>>.finished(formatId: String): TransferProgress =
        single { (line, _) -> line is ProgressLine.Download && line.status == "finished" && line.formatId == formatId }.second

    private fun assertNeverDrops(samples: List<Pair<ProgressLine, TransferProgress>>) {
        val fractions = samples.filter { it.first is ProgressLine.Download }.map { checkNotNull(it.second.fraction) }
        fractions.zipWithNext().forEachIndexed { index, (before, after) -> assertTrue("line $index: $before -> $after", after >= before) }
    }

    private fun download(done: Long, total: Long? = null, estimate: Long? = null, speed: Double? = null, eta: Long? = null, id: String? = "18") =
        ProgressLine.Download("downloading", done, total, estimate, speed, eta, id)

    @Test
    fun parsesDownloadLines() {
        assertEquals(
            ProgressLine.Download("downloading", 10081431, videoBytes, null, 311915.1247427921, 877, "299"),
            Progress.parse("[sd] downloading 10081431 282209171 NA 311915.1247427921 877 299")
        )
        assertEquals(
            ProgressLine.Download("finished", videoBytes, videoBytes, null, 10274306.962187022, null, "299"),
            Progress.parse("  [sd] finished 282209171 282209171 NA 10274306.962187022 NA 299\r\n")
        )
        assertEquals(
            ProgressLine.Download("downloading", 2048, null, 1234567, null, 12, null),
            Progress.parse("[sd] downloading 2048.0 NA 1234567.89 None 12.7 NA")
        )
    }

    @Test
    fun parsesPostprocessLines() {
        assertEquals(ProgressLine.Postprocess("Merger", "started"), Progress.parse("[sdpp] Merger started"))
        assertEquals(ProgressLine.Postprocess("Metadata", "finished"), Progress.parse(" [sdpp] Metadata finished "))
    }

    @Test
    fun ignoresEveryOtherLine() {
        listOf(
            "",
            "[info] aqz-KE-bpKQ: Downloading 1 format(s): 299+258",
            "[Merger] Merging formats into \"video.mp4\"",
            "[download] Destination: video.f299.mp4",
            "[sd]",
            "[sd] downloading 1024",
            "[sdpp] Merger"
        ).forEach { assertNull(it, Progress.parse(it)) }
    }

    @Test
    fun recordedDownloadNeverDropsWithTheAnalysisSize() {
        val samples = replay(videoBytes + audioBytes)
        assertNeverDrops(samples)
        assertEquals(0.9017f, checkNotNull(samples.finished("299").fraction), 0.0001f)
        assertEquals(1f, checkNotNull(samples.finished("258").fraction), 0f)
        assertEquals(videoBytes + audioBytes, samples.finished("258").bytesDone)
    }

    @Test
    fun recordedDownloadNeverDropsWithoutTheAnalysisSize() {
        val samples = replay(null)
        assertNeverDrops(samples)
        assertEquals(videoBytes, samples.finished("299").bytesTotal)
        assertEquals(videoBytes + audioBytes, samples.finished("258").bytesTotal)
    }

    @Test
    fun postprocessingIsIndeterminateAndKeepsTheBytes() {
        val postprocess = replay(null).filter { it.first is ProgressLine.Postprocess }.map { it.second }
        assertEquals(8, postprocess.size)
        postprocess.forEach {
            assertTrue(it.indeterminate)
            assertEquals(TransferProgress(bytesDone = videoBytes + audioBytes, bytesTotal = videoBytes + audioBytes), it)
        }
    }

    @Test
    fun aDownloadAfterPostprocessingIsDeterminateAgain() {
        val aggregator = ProgressAggregator()
        assertEquals(TransferProgress(), aggregator.onLine(ProgressLine.Postprocess("ThumbnailsConvertor", "finished")))
        assertEquals(0.25f, checkNotNull(aggregator.onLine(download(25, total = 100)).fraction), 0f)
    }

    @Test
    fun aMissingSpeedKeepsTheLastOneUntilPostprocessing() {
        val aggregator = ProgressAggregator()
        aggregator.onLine(download(100, total = 1000, speed = 100.0))
        assertEquals(100.0, checkNotNull(aggregator.onLine(download(200, total = 1000)).speedBytesPerSec), 0.0)
        aggregator.onLine(ProgressLine.Postprocess("Merger", "started"))
        assertNull(aggregator.onLine(download(300, total = 1000)).speedBytesPerSec)

        val speeds = replay(null).filter { it.first is ProgressLine.Download }.map { it.second.speedBytesPerSec }
        speeds.forEach { assertNotNull(it) }
    }

    @Test
    fun timeLeftCoversTheStreamsThatHaveNotStarted() {
        assertEquals(19L, ProgressAggregator(2000).onLine(download(100, total = 1000, speed = 100.0, eta = 9)).etaSeconds)
        assertEquals(9L, ProgressAggregator(1000).onLine(download(100, eta = 9)).etaSeconds)
        assertNull(ProgressAggregator(1000).onLine(download(1000, total = 1000, speed = 100.0, eta = 0)).etaSeconds)
    }

    @Test
    fun anUnknownTotalIsIndeterminateButKeepsSpeedAndBytes() {
        val progress = ProgressAggregator().onLine(download(5000, speed = 2500.0))
        assertTrue(progress.indeterminate)
        assertEquals(TransferProgress(bytesDone = 5000, speedBytesPerSec = 2500.0), progress)
        assertEquals("3 KB/s", Progress.formatMetrics(progress))
    }

    @Test
    fun anEstimateMakesTheBarDeterminateAndAGrowingEstimateDoesNotPullItBack() {
        val aggregator = ProgressAggregator()
        assertFalse(aggregator.onLine(download(500, estimate = 1000)).indeterminate)
        assertEquals(0.5f, checkNotNull(aggregator.onLine(download(600, estimate = 3000)).fraction), 0f)
    }

    @Test
    fun aDownloadLargerThanExpectedStopsAtTheRealTotal() {
        val progress = ProgressAggregator(1000).onLine(download(1000, total = 4000))
        assertEquals(4000L, progress.bytesTotal)
        assertEquals(0.25f, checkNotNull(progress.fraction), 0f)
    }

    @Test
    fun aRestartedStreamKeepsItsHighestByteCount() {
        val aggregator = ProgressAggregator()
        aggregator.onLine(download(800, total = 1000))
        assertEquals(800L, aggregator.onLine(download(100, total = 1000)).bytesDone)
    }

    @Test
    fun resetClearsPriorAttemptProgressForFallbackTransfer() {
        val aggregator = ProgressAggregator(expectedTotalBytes = 1000)
        val completed = aggregator.onLine(download(1000, total = 1000, speed = 500.0))
        assertEquals(1f, checkNotNull(completed.fraction), 0f)

        val reset = aggregator.reset()
        assertEquals(TransferProgress(bytesTotal = 1000), reset)
        assertTrue(reset.indeterminate)

        val restarted = aggregator.onLine(download(200, total = 1000, speed = 250.0))
        assertEquals(200L, restarted.bytesDone)
        assertEquals(0.2f, checkNotNull(restarted.fraction), 0.0001f)
    }

    @Test
    fun formatsSpeed() {
        assertEquals("3.2 MB/s", Progress.formatSpeed(3_200_000.0))
        assertEquals("1.0 MB/s", Progress.formatSpeed(1_000_000.0))
        assertEquals("312 KB/s", Progress.formatSpeed(311_915.12))
        assertEquals("1 KB/s", Progress.formatSpeed(1_000.0))
        assertEquals("999 B/s", Progress.formatSpeed(999.0))
        assertEquals("0 B/s", Progress.formatSpeed(-5.0))
    }

    @Test
    fun formatsTimeLeft() {
        mapOf(
            0L to "1 sec left",
            59L to "59 sec left",
            60L to "1 min left",
            89L to "1 min left",
            90L to "2 min left",
            3_569L to "59 min left",
            3_599L to "1 hr left",
            3_600L to "1 hr left",
            3_900L to "1 hr 5 min left",
            7_199L to "2 hr left"
        ).forEach { (seconds, text) -> assertEquals(text, Progress.formatEta(seconds)) }
    }

    @Test
    fun formatsMetricsFromTheKnownParts() {
        assertEquals(
            "45% · 3.2 MB/s · 1 min left",
            Progress.formatMetrics(TransferProgress(45, 100, 0.45f, 3_200_000.0, 60))
        )
        assertEquals("100%", Progress.formatMetrics(TransferProgress(100, 100, 1f, 0.0, 0)))
        assertNull(Progress.formatMetrics(TransferProgress()))
    }
}
