package dev.streamdroplet.engine

import android.system.Os
import android.system.OsConstants.O_RDONLY
import android.util.Log
import dev.streamdroplet.domain.EngineBackup
import dev.streamdroplet.domain.EngineJournal
import dev.streamdroplet.domain.EngineRelease
import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.domain.Sha256
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestInputStream
import java.security.MessageDigest

internal sealed interface EngineCheck {
    val version: EngineVersion?

    data class Updated(override val version: EngineVersion) : EngineCheck
    data class UpToDate(override val version: EngineVersion) : EngineCheck
    data class CheckUnavailable(override val version: EngineVersion) : EngineCheck
    data class Kept(override val version: EngineVersion) : EngineCheck
    data class RolledBack(override val version: EngineVersion) : EngineCheck
    data class RollbackFailed(override val version: EngineVersion) : EngineCheck
    data object EngineUnavailable : EngineCheck { override val version = null }
}

/** The engine side of an update: its probe and the lock that running jobs hold. */
internal interface EngineHost {
    /** Initializes the engine if needed, which runs [EngineUpdater.recover], and probes the live version. */
    fun start(): EngineVersion

    /** Runs `yt-dlp --version` on the live file. */
    fun probe(): EngineVersion

    /** Runs [action] under the engine write lock. [onWait] runs first when running jobs hold the lock. */
    fun <T> exclusive(onWait: () -> Unit, action: () -> T): T
}

/** A fault armed by a debug build. Each hook runs once, inside one update transaction. */
internal interface UpdateFault {
    fun downloaded(digest: Sha256): Sha256 = digest
    fun renamed() {}
    fun probedAfterSwap(version: EngineVersion?): EngineVersion? = version
}

/** Debug builds arm a fault here. Release builds never set it. */
internal object EngineFaultHook {
    @Volatile var armed: UpdateFault? = null

    fun take(): UpdateFault? = synchronized(this) { armed.also { armed = null } }
}

/** The update transaction in PLAN section 3.6, and the rollback that reuses it. */
internal class EngineUpdater(
    noBackupDir: File,
    private val host: EngineHost,
    private val source: ReleaseSource = GitHubReleases(),
    private val faults: () -> UpdateFault? = EngineFaultHook::take,
    private val syncDirectory: (File) -> Unit = ::fsyncDirectory,
    private val log: (String) -> Unit = { Log.w("StreamDroplet", it) },
    private val maxEngineBytes: Long = MAX_ENGINE_BYTES,
) {
    private val transactions = Any()
    private val engineDir = File(noBackupDir, "youtubedl-android/yt-dlp")
    private val live = File(engineDir, "yt-dlp")
    private val candidate = File(engineDir, "yt-dlp.new")
    private val previous = File(engineDir, "yt-dlp.prev")
    private val copyTemp = File(engineDir, "yt-dlp.tmp")
    private val cache = File(noBackupDir, "ytdlp-cache")
    private val journalDir = File(noBackupDir, "engine")
    private val journal = File(journalDir, "journal.json")
    private val journalTemp = File(journalDir, "journal.json.tmp")

    private sealed interface Outcome {
        val version: EngineVersion

        data class Activated(override val version: EngineVersion) : Outcome
        data class Restored(override val version: EngineVersion) : Outcome
        data class Current(override val version: EngineVersion) : Outcome
    }

    fun check(onWait: () -> Unit = {}): EngineCheck = synchronized(transactions) {
        val fault = faults()
        val active = try {
            host.start()
        } catch (error: Exception) {
            logFailure("Could not start the engine", error)
            return EngineCheck.EngineUnavailable
        }

        val release = try {
            val latest = source.latest()
            if (latest <= active) return EngineCheck.UpToDate(active)
            val manifest = source.fetch(latest, ReleaseAsset.SUMS) { input ->
                val output = ByteArrayOutputStream()
                copyBounded(input, output, MAX_MANIFEST_BYTES)
                output.toString(Charsets.UTF_8.name())
            }
            checkNotNull(EngineRelease.fromManifest(latest, manifest)) { "Release digest is invalid" }
        } catch (error: Exception) {
            logFailure("Could not check for updates", error)
            return EngineCheck.CheckUnavailable(active)
        }

        try {
            val written = source.fetch(release.version, ReleaseAsset.EXECUTABLE) { input ->
                writeSynced(candidate) { output -> digestOf(input, output, maxEngineBytes) }
            }
            val digest = fault?.downloaded(written) ?: written
            check(digest == release.digest) { "Downloaded engine digest does not match the release" }
        } catch (error: Exception) {
            logFailure("Could not download the update", error)
            Files.deleteIfExists(candidate.toPath())
            return if (error is ReleaseSource.Throttled) EngineCheck.CheckUnavailable(active) else EngineCheck.Kept(active)
        }

        return when (val outcome = transaction(release.version, onWait) { activate(release, fault, newerOnly = true) }) {
            is Outcome.Activated -> EngineCheck.Updated(outcome.version)
            is Outcome.Restored -> EngineCheck.Kept(outcome.version)
            is Outcome.Current -> EngineCheck.UpToDate(outcome.version)
            null -> EngineCheck.EngineUnavailable
        }
    }

    /** Swaps `yt-dlp` and `yt-dlp.prev` through the same journaled transaction as an update. */
    fun rollback(onWait: () -> Unit = {}): EngineCheck = synchronized(transactions) {
        val fault = faults()
        val active = try {
            host.start()
        } catch (error: Exception) {
            logFailure("Could not start the engine", error)
            return EngineCheck.EngineUnavailable
        }
        val target = previousBackup() ?: return EngineCheck.RollbackFailed(active)
        val release = EngineRelease(checkNotNull(target.version), target.digest)

        val outcome = transaction(release.version, onWait) {
            val staged = copyEngine(previous, candidate)
            check(staged == release.digest) { "Previous engine digest does not match the journal" }
            activate(release, fault, newerOnly = false)
        }
        return when (outcome) {
            is Outcome.Activated -> EngineCheck.RolledBack(outcome.version)
            is Outcome.Restored, is Outcome.Current -> EngineCheck.RollbackFailed(outcome.version)
            null -> EngineCheck.EngineUnavailable
        }
    }

    /** The version kept in `yt-dlp.prev`, when one exists and its version is recorded. */
    fun previousVersion(): EngineVersion? = previousBackup()?.version

    private fun previousBackup(): EngineBackup? {
        val backup = (readJournal() as? EngineJournal.Idle)?.previous ?: return null
        return backup.takeIf { it.version != null && previous.isFile }
    }

    private fun transaction(target: EngineVersion, onWait: () -> Unit, action: () -> Outcome): Outcome? = try {
        host.exclusive(onWait, action)
    } catch (error: Exception) {
        logFailure("Could not activate the engine", error)
        try {
            // The host starts again, and its recovery finishes or undoes the swap from the journal.
            val recovered = host.start()
            if (recovered == target) Outcome.Activated(recovered) else Outcome.Restored(recovered)
        } catch (recoveryError: Exception) {
            logFailure("Could not recover the engine", recoveryError)
            null
        }
    }

    private fun activate(release: EngineRelease, fault: UpdateFault?, newerOnly: Boolean): Outcome {
        val active = host.probe()
        if (newerOnly && release.version <= active) {
            removeTemporaryFiles()
            return Outcome.Current(active)
        }

        persist(EngineJournal.Staged(release))
        val prior = EngineBackup(copyEngine(live, copyTemp), active)
        replace(copyTemp, previous)
        persist(EngineJournal.Staged(release, prior))

        replace(candidate, live)
        fault?.renamed()
        persist(EngineJournal.Swapped(release, prior))
        val probed = probeOrNull().let { if (fault != null) fault.probedAfterSwap(it) else it }
        if (probed != release.version) return Outcome.Restored(restore(prior, null))

        finishActivation(prior)
        return Outcome.Activated(release.version)
    }

    /** Runs at engine start, under the write lock, before the first probe. */
    fun recover() {
        when (val state = readJournal()) {
            is EngineJournal.Idle -> removeTemporaryFiles()
            is EngineJournal.Staged -> {
                val prior = state.prior
                val activeDigest = if (prior == null) null else liveDigest()
                // Without a backup, or with the old file still live, the rename never landed.
                if (prior == null || activeDigest == prior.digest) discardTransaction()
                else recoverSwap(state.release, prior, activeDigest)
            }
            is EngineJournal.Swapped -> recoverSwap(state.release, state.prior, liveDigest())
        }
    }

    private fun recoverSwap(release: EngineRelease, prior: EngineBackup, activeDigest: Sha256?) {
        if (activeDigest == release.digest && probeOrNull() == release.version) finishActivation(prior)
        else restore(prior, activeDigest)
    }

    private fun restore(prior: EngineBackup, activeDigest: Sha256?): EngineVersion {
        if (activeDigest != prior.digest) {
            check(copyEngine(previous, copyTemp) == prior.digest) { "Previous engine digest does not match the journal" }
            replace(copyTemp, live)
        }
        val version = host.probe()
        // yt-dlp.prev now matches the live file, so it no longer offers a rollback.
        finishActivation(null)
        return version
    }

    private fun probeOrNull(): EngineVersion? = try {
        host.probe()
    } catch (error: Exception) {
        logFailure("Engine version probe failed", error)
        null
    }

    private fun finishActivation(previousFile: EngineBackup?) {
        check(!cache.exists() || cache.deleteRecursively()) { "Could not clear the engine cache" }
        if (previousFile == null) Files.deleteIfExists(previous.toPath())
        removeTemporaryFiles()
        persist(EngineJournal.Idle(previousFile))
    }

    private fun discardTransaction() {
        // yt-dlp.prev may already hold a copy of the live file, which is no rollback target.
        Files.deleteIfExists(previous.toPath())
        removeTemporaryFiles()
        persist(EngineJournal.Idle())
    }

    private fun removeTemporaryFiles() {
        Files.deleteIfExists(candidate.toPath())
        Files.deleteIfExists(copyTemp.toPath())
        Files.deleteIfExists(journalTemp.toPath())
    }

    private fun copyEngine(source: File, target: File): Sha256 = source.inputStream().use { input ->
        writeSynced(target) { output -> digestOf(input, output) }
    }

    private fun liveDigest(): Sha256? = if (live.isFile) live.inputStream().use { digestOf(it) } else null

    private fun readJournal(): EngineJournal {
        if (!journal.exists()) return EngineJournal.Idle()
        return EngineJournal.decode(journal.readText()) ?: EngineJournal.Idle().also {
            log("Engine update journal is unreadable")
        }
    }

    private fun persist(state: EngineJournal) {
        Files.createDirectories(journalDir.toPath())
        syncDirectory(journalDir.parentFile!!)
        writeSynced(journalTemp) { it.write(state.encode().toByteArray(Charsets.UTF_8)) }
        replace(journalTemp, journal)
    }

    private fun digestOf(input: InputStream, output: OutputStream? = null, maxBytes: Long = Long.MAX_VALUE): Sha256 {
        val digest = MessageDigest.getInstance("SHA-256")
        copyBounded(DigestInputStream(input, digest), output, maxBytes)
        return checkNotNull(Sha256.parse(digest.digest().toHexString()))
    }

    private fun <T> writeSynced(file: File, write: (FileOutputStream) -> T): T = FileOutputStream(file).use { output ->
        val result = write(output)
        output.fd.sync()
        result
    }

    private fun replace(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        syncDirectory(to.parentFile!!)
    }

    private fun logFailure(message: String, error: Exception) {
        log("$message (${error.javaClass.simpleName})")
    }

    companion object {
        const val MAX_MANIFEST_BYTES = 64L * 1024
        const val MAX_ENGINE_BYTES = 50L * 1024 * 1024
    }
}

internal fun copyBounded(input: InputStream, output: OutputStream?, maxBytes: Long) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var remaining = maxBytes
    while (true) {
        val read = input.read(buffer)
        if (read == -1) return
        if (read > remaining) throw IOException("Engine release file exceeds its size limit")

        output?.write(buffer, 0, read)
        remaining -= read
    }
}

private fun fsyncDirectory(directory: File) {
    val descriptor = Os.open(directory.path, O_RDONLY, 0)
    try {
        Os.fsync(descriptor)
    } finally {
        Os.close(descriptor)
    }
}
