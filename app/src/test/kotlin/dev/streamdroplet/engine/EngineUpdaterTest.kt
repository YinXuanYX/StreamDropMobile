package dev.streamdroplet.engine

import dev.streamdroplet.domain.EngineBackup
import dev.streamdroplet.domain.EngineJournal
import dev.streamdroplet.domain.EngineRelease
import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.domain.Sha256
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineUpdaterTest {
    @get:Rule val folder = TemporaryFolder()

    private val bundled = version("2025.11.12")
    private val latest = version("2026.12.06")
    private val root by lazy { folder.root }
    private val engineDir by lazy { File(root, "youtubedl-android/yt-dlp").apply { mkdirs() } }
    private val live by lazy { File(engineDir, "yt-dlp") }
    private val previous by lazy { File(engineDir, "yt-dlp.prev") }
    private val candidate by lazy { File(engineDir, "yt-dlp.new") }
    private val journal by lazy { File(root, "engine/journal.json") }
    private val cache by lazy { File(root, "ytdlp-cache") }
    private val source = FakeSource()

    /** A fake engine file holds its version, which the fake probe reads back. */
    private fun engineBytes(version: EngineVersion) = "${version.value}\n".toByteArray()

    private fun process(fault: UpdateFault? = null, maxEngineBytes: Long = EngineUpdater.MAX_ENGINE_BYTES): App {
        val host = FakeHost(live)
        val updater = EngineUpdater(
            root, host, source,
            faults = { fault },
            syncDirectory = {},
            log = {},
            maxEngineBytes = maxEngineBytes,
        )
        host.updater = updater
        return App(host, updater)
    }

    private class App(val host: FakeHost, val updater: EngineUpdater)

    private fun installBundled() {
        live.writeBytes(engineBytes(bundled))
        cache.mkdirs()
        File(cache, "youtube-nsig.json").writeText("{}")
    }

    @Test
    fun updatesToTheNewerReleaseAndKeepsThePreviousFile() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        val app = process()

        assertEquals(EngineCheck.Updated(latest), app.updater.check())

        assertArrayEquals(engineBytes(latest), live.readBytes())
        assertArrayEquals(engineBytes(bundled), previous.readBytes())
        assertEquals(bundled, app.updater.previousVersion())
        assertEquals(EngineJournal.Idle(EngineBackup(sha(engineBytes(bundled)), bundled)), readJournal())
        assertFalse(cache.exists())
        assertNoTemporaryFiles()
    }

    @Test
    fun theSameOrAnOlderReleaseIsUpToDate() {
        installBundled()
        source.publish(bundled, engineBytes(bundled))

        assertEquals(EngineCheck.UpToDate(bundled), process().updater.check())
        assertEquals(emptyList<ReleaseAsset>(), source.fetched)
        assertFalse(journal.exists())
    }

    @Test
    fun throttledChecksChangeNothing() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        source.throttleLatest = true

        assertEquals(EngineCheck.CheckUnavailable(bundled), process().updater.check())
        assertArrayEquals(engineBytes(bundled), live.readBytes())
        assertFalse(journal.exists())
        assertTrue(cache.exists())
    }

    @Test
    fun aThrottledDownloadCannotCheckAndLeavesNoCandidate() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        source.throttleExecutable = true

        assertEquals(EngineCheck.CheckUnavailable(bundled), process().updater.check())
        assertArrayEquals(engineBytes(bundled), live.readBytes())
        assertNoTemporaryFiles()
    }

    @Test
    fun aManifestWithoutExactlyOneEngineLineIsRejected() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        val line = "${sha(engineBytes(latest)).value}  yt-dlp"
        listOf("", "$line\n$line\n").forEach { manifest ->
            source.manifest = manifest
            assertEquals(EngineCheck.CheckUnavailable(bundled), process().updater.check())
        }
        assertArrayEquals(engineBytes(bundled), live.readBytes())
    }

    @Test
    fun aDownloadThatDoesNotMatchItsDigestKeepsTheEngine() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        source.served = "tampered\n".toByteArray()

        assertEquals(EngineCheck.Kept(bundled), process().updater.check())
        assertArrayEquals(engineBytes(bundled), live.readBytes())
        assertFalse(journal.exists())
        assertNoTemporaryFiles()
    }

    @Test
    fun anOversizedDownloadIsCutOff() {
        installBundled()
        val large = ByteArray(4096) { 'x'.code.toByte() }
        source.publish(latest, large)

        assertEquals(EngineCheck.Kept(bundled), process(maxEngineBytes = 1024).updater.check())
        assertArrayEquals(engineBytes(bundled), live.readBytes())
        assertNoTemporaryFiles()
    }

    @Test
    fun hashMismatchFaultKeepsAWorkingEngine() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        val app = process(fault = object : UpdateFault {
            override fun downloaded(digest: Sha256) = sha("other".toByteArray())
        })

        assertEquals(EngineCheck.Kept(bundled), app.updater.check())
        assertEquals(bundled, process().host.start())
        assertNoTemporaryFiles()
    }

    @Test
    fun badProbeFaultRestoresThePreviousEngine() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        val app = process(fault = object : UpdateFault {
            override fun probedAfterSwap(version: EngineVersion?): EngineVersion? = null
        })

        assertEquals(EngineCheck.Kept(bundled), app.updater.check())
        assertArrayEquals(engineBytes(bundled), live.readBytes())
        assertFalse(previous.exists())
        assertNull(app.updater.previousVersion())
        assertEquals(EngineJournal.Idle(), readJournal())
        assertEquals(bundled, process().host.start())
    }

    @Test
    fun aBrokenReleaseIsRolledBackAfterItsProbe() {
        installBundled()
        source.publish(latest, "not an engine\n".toByteArray())

        assertEquals(EngineCheck.Kept(bundled), process().updater.check())
        assertArrayEquals(engineBytes(bundled), live.readBytes())
    }

    @Test
    fun aKillAfterTheRenameFinishesTheUpdateAtTheNextStart() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        killMidSwap()
        assertTrue(readJournal() is EngineJournal.Staged)

        val next = process()
        assertEquals(latest, next.host.start())
        assertEquals(EngineJournal.Idle(EngineBackup(sha(engineBytes(bundled)), bundled)), readJournal())
        assertEquals(bundled, next.updater.previousVersion())
        assertNoTemporaryFiles()
    }

    @Test
    fun aKillAfterTheRenameOfABrokenReleaseRestoresAtTheNextStart() {
        installBundled()
        source.publish(latest, "not an engine\n".toByteArray())
        killMidSwap()

        assertEquals(bundled, process().host.start())
        assertArrayEquals(engineBytes(bundled), live.readBytes())
        assertEquals(EngineJournal.Idle(), readJournal())
    }

    @Test
    fun aSwappedJournalWithACorruptLiveFileRestoresThePrevious() {
        val old = engineBytes(bundled)
        live.writeBytes("half written".toByteArray())
        previous.writeBytes(old)
        val release = EngineRelease(latest, sha(engineBytes(latest)))
        writeJournal(EngineJournal.Swapped(release, EngineBackup(sha(old), bundled)))

        assertEquals(bundled, process().host.start())
        assertArrayEquals(old, live.readBytes())
    }

    @Test
    fun aStagedJournalWithTheOldFileLiveDiscardsTheCandidate() {
        installBundled()
        candidate.writeBytes(engineBytes(latest))
        previous.writeBytes(engineBytes(bundled))
        val release = EngineRelease(latest, sha(engineBytes(latest)))
        writeJournal(EngineJournal.Staged(release, EngineBackup(sha(engineBytes(bundled)), bundled)))

        assertEquals(bundled, process().host.start())
        assertEquals(EngineJournal.Idle(), readJournal())
        assertNoTemporaryFiles()
        assertFalse(previous.exists())
    }

    @Test
    fun anUnreadableJournalKeepsTheLiveEngine() {
        installBundled()
        journal.parentFile!!.mkdirs()
        journal.writeText("{\"state\":")

        assertEquals(bundled, process().host.start())
    }

    @Test
    fun usePreviousSwapsBackAndACheckMovesForwardAgain() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        val app = process()
        app.updater.check()

        assertEquals(EngineCheck.RolledBack(bundled), app.updater.rollback())
        assertArrayEquals(engineBytes(bundled), live.readBytes())
        assertEquals(latest, app.updater.previousVersion())

        assertEquals(EngineCheck.Updated(latest), app.updater.check())
        assertEquals(bundled, app.updater.previousVersion())
        assertNoTemporaryFiles()
    }

    @Test
    fun usePreviousWithoutAPreviousFileFails() {
        installBundled()
        assertEquals(EngineCheck.RollbackFailed(bundled), process().updater.rollback())
    }

    @Test
    fun aPreviousRecordedWithoutItsVersionOffersNoRollback() {
        installBundled()
        previous.writeBytes(engineBytes(bundled))
        writeJournal(EngineJournal.Idle(EngineBackup(sha(engineBytes(bundled)), null)))

        assertNull(process().updater.previousVersion())
    }

    @Test
    fun aTamperedPreviousFileIsNotActivated() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        val app = process()
        app.updater.check()
        previous.writeBytes("2024.01.01\n".toByteArray())

        assertEquals(EngineCheck.RollbackFailed(latest), app.updater.rollback())
        assertArrayEquals(engineBytes(latest), live.readBytes())
        assertNoTemporaryFiles()
    }

    @Test
    fun aRollbackThatFailsItsProbeKeepsTheCurrentEngine() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        process().updater.check()
        val app = process(fault = object : UpdateFault {
            override fun probedAfterSwap(version: EngineVersion?): EngineVersion? = null
        })

        assertEquals(EngineCheck.RollbackFailed(latest), app.updater.rollback())
        assertArrayEquals(engineBytes(latest), live.readBytes())
        assertEquals(latest, process().host.start())
    }

    @Test
    fun anUpdateWaitsForRunningJobsThenApplies() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        val app = process()
        app.host.start()

        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val job = thread {
            app.host.lock.read {
                holding.countDown()
                release.await()
            }
        }
        holding.await()
        var result: EngineCheck? = null
        val check = thread { result = app.updater.check(onWait = { waiting.countDown() }) }

        assertTrue(waiting.await(5, TimeUnit.SECONDS))
        assertArrayEquals(engineBytes(bundled), live.readBytes())
        release.countDown()
        job.join()
        check.join(5_000)
        assertEquals(EngineCheck.Updated(latest), result)
        assertArrayEquals(engineBytes(latest), live.readBytes())
    }

    @Test
    fun anUpdateWithNoRunningJobsDoesNotWait() {
        installBundled()
        source.publish(latest, engineBytes(latest))
        var waited = false

        assertEquals(EngineCheck.Updated(latest), process().updater.check(onWait = { waited = true }))
        assertFalse(waited)
    }

    private fun killMidSwap() {
        val app = process(fault = object : UpdateFault {
            override fun renamed() = throw ProcessDeath()
        })
        try {
            app.updater.check()
            fail("The fault should stop the process")
        } catch (expected: ProcessDeath) {
        }
    }

    private class ProcessDeath : Error()

    private fun assertNoTemporaryFiles() {
        assertFalse(candidate.exists())
        assertFalse(File(engineDir, "yt-dlp.tmp").exists())
        assertFalse(File(root, "engine/journal.json.tmp").exists())
    }

    private fun readJournal(): EngineJournal? = EngineJournal.decode(journal.readText())

    private fun writeJournal(state: EngineJournal) {
        journal.parentFile!!.mkdirs()
        journal.writeText(state.encode())
    }

    private class FakeHost(private val live: File) : EngineHost {
        lateinit var updater: EngineUpdater
        val lock = EngineLock()
        private var initialized = false

        override fun start(): EngineVersion {
            if (!initialized) lock.write {
                updater.recover()
                initialized = true
            }
            return lock.read { probe() }
        }

        override fun probe(): EngineVersion = checkNotNull(EngineVersion.parse(live.readText().trim())) { "Engine did not start" }

        override fun <T> exclusive(onWait: () -> Unit, action: () -> T): T = lock.write(onWait) {
            try {
                action()
            } catch (error: Exception) {
                initialized = false
                throw error
            }
        }
    }

    private class FakeSource : ReleaseSource {
        var latest: EngineVersion? = null
        var manifest: String? = null
        var served: ByteArray? = null
        var throttleLatest = false
        var throttleExecutable = false
        val fetched = mutableListOf<ReleaseAsset>()

        fun publish(version: EngineVersion, bytes: ByteArray) {
            latest = version
            served = bytes
            manifest = "${sha("windows".toByteArray()).value}  yt-dlp.exe\n${sha(bytes).value}  yt-dlp\n"
        }

        override fun latest(): EngineVersion {
            if (throttleLatest) throw ReleaseSource.Throttled()
            return checkNotNull(latest)
        }

        override fun <T> fetch(version: EngineVersion, asset: ReleaseAsset, read: (InputStream) -> T): T {
            check(version == latest)
            fetched += asset
            return when (asset) {
                ReleaseAsset.SUMS -> checkNotNull(manifest).byteInputStream().use(read)
                ReleaseAsset.EXECUTABLE -> {
                    if (throttleExecutable) throw ReleaseSource.Throttled()
                    checkNotNull(served).inputStream().use(read)
                }
            }
        }
    }

    private companion object {
        fun version(value: String) = checkNotNull(EngineVersion.parse(value))

        fun sha(bytes: ByteArray): Sha256 =
            checkNotNull(Sha256.parse(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }))
    }
}
