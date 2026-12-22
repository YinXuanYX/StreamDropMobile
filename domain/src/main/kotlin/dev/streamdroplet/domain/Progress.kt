package dev.streamdroplet.domain

import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

sealed interface ProgressLine {
    data class Download(
        val status: String,
        val downloadedBytes: Long?,
        val totalBytes: Long?,
        val totalBytesEstimate: Long?,
        val speedBytesPerSec: Double?,
        val etaSeconds: Long?,
        val formatId: String?
    ) : ProgressLine

    data class Postprocess(val postprocessor: String, val status: String) : ProgressLine
}

data class TransferProgress(
    val bytesDone: Long? = null,
    val bytesTotal: Long? = null,
    val fraction: Float? = null,
    val speedBytesPerSec: Double? = null,
    val etaSeconds: Long? = null
) {
    val indeterminate: Boolean get() = fraction == null
    val percent: Int? get() = fraction?.let { (it * 100f).roundToInt().coerceIn(0, 100) }
}

object Progress {
    private val whitespace = Regex("\\s+")

    fun parse(line: String): ProgressLine? {
        val fields = line.trim().split(whitespace)
        return when {
            fields[0] == "[sd]" && fields.size == 8 -> ProgressLine.Download(
                status = fields[1],
                downloadedBytes = fields[2].toDoubleOrNull()?.toLong(),
                totalBytes = fields[3].toDoubleOrNull()?.toLong(),
                totalBytesEstimate = fields[4].toDoubleOrNull()?.toLong(),
                speedBytesPerSec = fields[5].toDoubleOrNull(),
                etaSeconds = fields[6].toDoubleOrNull()?.toLong(),
                formatId = fields[7].takeUnless { it == "NA" || it == "None" }
            )
            fields[0] == "[sdpp]" && fields.size == 3 -> ProgressLine.Postprocess(fields[1], fields[2])
            else -> null
        }
    }

    fun formatSpeed(bytesPerSec: Double): String = when {
        bytesPerSec >= 1_000_000.0 -> String.format(Locale.ROOT, "%.1f MB/s", bytesPerSec / 1_000_000.0)
        bytesPerSec >= 1_000.0 -> "${(bytesPerSec / 1_000.0).roundToLong()} KB/s"
        else -> "${bytesPerSec.roundToLong().coerceAtLeast(0)} B/s"
    }

    fun formatEta(seconds: Long): String {
        if (seconds < 60) return "${maxOf(1, seconds)} sec left"
        val minutes = (seconds + 30) / 60
        return when {
            minutes < 60 -> "$minutes min left"
            minutes % 60 == 0L -> "${minutes / 60} hr left"
            else -> "${minutes / 60} hr ${minutes % 60} min left"
        }
    }

    fun formatMetrics(progress: TransferProgress): String? = listOfNotNull(
        progress.percent?.let { "$it%" },
        progress.speedBytesPerSec?.takeIf { it > 0.0 }?.let(::formatSpeed),
        progress.etaSeconds?.takeIf { it > 0L }?.let(::formatEta)
    ).joinToString(" · ").ifEmpty { null }
}

class ProgressAggregator(private val expectedTotalBytes: Long? = null) {
    private class Stream(val done: Long, val total: Long?)

    private val streams = HashMap<String, Stream>()
    private var maxFraction = 0f
    private var lastSpeed: Double? = null

    fun reset(): TransferProgress {
        streams.clear()
        maxFraction = 0f
        lastSpeed = null
        return TransferProgress(bytesTotal = expectedTotalBytes?.takeIf { it > 0L })
    }

    fun onLine(line: ProgressLine): TransferProgress = when (line) {
        is ProgressLine.Download -> onDownload(line)
        is ProgressLine.Postprocess -> {
            lastSpeed = null
            val done = done()
            TransferProgress(bytesDone = done.takeIf { it > 0L }, bytesTotal = total(done))
        }
    }

    private fun onDownload(line: ProgressLine.Download): TransferProgress {
        val key = line.formatId.orEmpty()
        val known = streams[key]
        streams[key] = Stream(
            done = maxOf(known?.done ?: 0L, line.downloadedBytes ?: 0L),
            total = line.totalBytes ?: line.totalBytesEstimate ?: known?.total
        )
        lastSpeed = line.speedBytesPerSec ?: lastSpeed

        val done = done()
        val total = total(done)
        if (total != null) maxFraction = maxOf(maxFraction, (done.toDouble() / total).toFloat().coerceIn(0f, 1f))
        val speed = lastSpeed
        val eta = if (total != null && speed != null && speed > 0.0) ((total - done) / speed).toLong() else line.etaSeconds
        return TransferProgress(
            bytesDone = done,
            bytesTotal = total,
            fraction = if (total != null) maxFraction else null,
            speedBytesPerSec = speed,
            etaSeconds = eta?.takeIf { it > 0L }
        )
    }

    private fun done(): Long = streams.values.sumOf { it.done }

    private fun total(done: Long): Long? {
        val totals = streams.values.map { it.total }
        val streamTotal = if (null in totals) null else totals.filterNotNull().sum()
        return when {
            expectedTotalBytes != null -> maxOf(expectedTotalBytes, done, streamTotal ?: 0L)
            else -> streamTotal?.let { maxOf(it, done) }
        }?.takeIf { it > 0L }
    }
}
