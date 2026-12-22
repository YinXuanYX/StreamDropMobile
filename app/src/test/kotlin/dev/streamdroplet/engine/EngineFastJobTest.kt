package dev.streamdroplet.engine

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineFastJobTest {
    @Test fun normalCompletionCompletesChildJobWithoutDeadlockingParentContext() = runBlocking {
        val lock = EngineLock()
        val activeJobs = ConcurrentHashMap<String, Job>()
        val ran = AtomicBoolean(false)

        val result = withTimeout(2_000) {
            withContext(Dispatchers.IO) {
                runCancellableUnderReadLock(lock, activeJobs, "job-ok") {
                    assertFalse(lock.lock.writeLock().tryLock())
                    assertTrue(activeJobs.containsKey("job-ok"))
                    ran.set(true)
                }
                "done"
            }
        }

        assertEquals("done", result)
        assertTrue(ran.get())
        assertTrue(activeJobs.isEmpty())
        assertTrue(lock.lock.writeLock().tryLock())
        lock.lock.writeLock().unlock()
    }

    @Test fun externalCancelThrowsCancellationWithoutCancelingParentScope() = runBlocking {
        val lock = EngineLock()
        val activeJobs = ConcurrentHashMap<String, Job>()
        val started = CountDownLatch(1)
        val parentActiveAfterCatch = AtomicBoolean(false)
        val caughtCancellation = AtomicBoolean(false)

        val runner = launch(Dispatchers.IO) {
            withContext(Dispatchers.IO) {
                try {
                    runCancellableUnderReadLock(lock, activeJobs, "job-cancel") {
                        started.countDown()
                        awaitCancellation()
                    }
                } catch (_: CancellationException) {
                    caughtCancellation.set(true)
                    parentActiveAfterCatch.set(isActive)
                }
            }
        }

        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertFalse(lock.lock.writeLock().tryLock())
        val job = requireNotNull(activeJobs.remove("job-cancel"))
        job.cancel()

        withTimeout(2_000) { runner.join() }
        assertTrue(caughtCancellation.get())
        assertTrue(parentActiveAfterCatch.get())
        assertTrue(activeJobs.isEmpty())
        assertTrue(lock.lock.writeLock().tryLock())
        lock.lock.writeLock().unlock()
    }

    @Test fun nonCancellationErrorAfterExternalCancelBecomesCancellation() = runBlocking {
        val lock = EngineLock()
        val activeJobs = ConcurrentHashMap<String, Job>()
        val started = CountDownLatch(1)
        val caughtCancellation = AtomicBoolean(false)
        val parentActiveAfterCatch = AtomicBoolean(false)

        val runner = launch(Dispatchers.IO) {
            withContext(Dispatchers.IO) {
                try {
                    runCancellableUnderReadLock(lock, activeJobs, "job-io-on-cancel") {
                        started.countDown()
                        try {
                            awaitCancellation()
                        } catch (_: CancellationException) {
                            throw IOException("socket closed")
                        }
                    }
                } catch (_: CancellationException) {
                    caughtCancellation.set(true)
                    parentActiveAfterCatch.set(isActive)
                }
            }
        }

        assertTrue(started.await(2, TimeUnit.SECONDS))
        requireNotNull(activeJobs["job-io-on-cancel"]).cancel()

        withTimeout(2_000) { runner.join() }
        assertTrue(caughtCancellation.get())
        assertTrue(parentActiveAfterCatch.get())
        assertTrue(activeJobs.isEmpty())
        assertTrue(lock.lock.writeLock().tryLock())
        lock.lock.writeLock().unlock()
    }

    @Test fun recoverableFailureLeavesParentActiveAndCompletesChildWithoutDeadlock() = runBlocking {
        val lock = EngineLock()
        val activeJobs = ConcurrentHashMap<String, Job>()
        val parentActiveAfterCatch = AtomicBoolean(false)
        val fallbackMessage = withTimeout(2_000) {
            withContext(Dispatchers.IO) {
                try {
                    runCancellableUnderReadLock(lock, activeJobs, "job-fallback") {
                        throw FastFallbackException("HTTP 403")
                    }
                    null
                } catch (error: FastFallbackException) {
                    parentActiveAfterCatch.set(isActive)
                    error.message
                }
            }
        }

        assertEquals("HTTP 403", fallbackMessage)
        assertTrue(parentActiveAfterCatch.get())
        assertTrue(activeJobs.isEmpty())
        assertTrue(lock.lock.writeLock().tryLock())
        lock.lock.writeLock().unlock()
    }

    @Test fun parentCancellationCancelsBlockAndReleasesReadLock() = runBlocking {
        val lock = EngineLock()
        val activeJobs = ConcurrentHashMap<String, Job>()
        val started = CountDownLatch(1)
        val canceled = AtomicBoolean(false)

        val parent = launch(Dispatchers.IO) {
            runCancellableUnderReadLock(lock, activeJobs, "job-parent-cancel") {
                started.countDown()
                try {
                    awaitCancellation()
                } catch (error: CancellationException) {
                    canceled.set(true)
                    throw error
                }
            }
        }

        assertTrue(started.await(2, TimeUnit.SECONDS))
        withTimeout(2_000) { parent.cancelAndJoin() }
        assertTrue(canceled.get())
        assertTrue(activeJobs.isEmpty())
        assertTrue(lock.lock.writeLock().tryLock())
        lock.lock.writeLock().unlock()
    }

    @Test fun alreadyCanceledParentSkipsBlockWithoutAcquiringReadLock() = runBlocking {
        val lock = EngineLock()
        val activeJobs = ConcurrentHashMap<String, Job>()
        val ran = AtomicBoolean(false)
        val caught = AtomicBoolean(false)

        lock.write {
            val runner = launch(Dispatchers.IO) {
                coroutineContext.cancel()
                try {
                    runCancellableUnderReadLock(lock, activeJobs, "job-precanceled") {
                        ran.set(true)
                    }
                } catch (_: CancellationException) {
                    caught.set(true)
                }
            }
            withTimeout(2_000) { runner.join() }
        }

        assertTrue(caught.get())
        assertFalse(ran.get())
        assertTrue(activeJobs.isEmpty())
    }

    @Test fun stalledContentLengthProbeInsideReadLockCancelsViaActiveJobs() = runBlocking {
        val lock = EngineLock()
        val activeJobs = ConcurrentHashMap<String, Job>()
        val accepted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val caughtCancellation = AtomicBoolean(false)

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptThread = Thread {
                try {
                    server.accept().use {
                        accepted.countDown()
                        release.await(8, TimeUnit.SECONDS)
                    }
                } catch (_: IOException) {
                }
            }.apply { start() }
            try {
                val downloader = FastDownloader("unused", "")
                val stream = DirectStream(
                    formatId = "137",
                    url = "http://127.0.0.1:${server.localPort}/stalled",
                    ext = "mp4",
                    vcodec = "avc1",
                    acodec = null,
                    contentLength = null,
                    headers = emptyMap(),
                    isDirectHttp = true
                )
                val runner = launch(Dispatchers.IO) {
                    try {
                        runCancellableUnderReadLock(lock, activeJobs, "job-probe-cancel") {
                            downloader.probeContentLength(stream)
                        }
                    } catch (_: CancellationException) {
                        caughtCancellation.set(true)
                    }
                }
                assertTrue(accepted.await(3, TimeUnit.SECONDS))
                requireNotNull(activeJobs["job-probe-cancel"]).cancel()
                withTimeout(2_000) { runner.join() }
                assertTrue(caughtCancellation.get())
                assertTrue(activeJobs.isEmpty())
            } finally {
                release.countDown()
                acceptThread.join(2_000)
            }
        }
    }
}
