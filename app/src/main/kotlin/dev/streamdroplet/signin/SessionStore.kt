package dev.streamdroplet.signin

import android.content.Context
import dev.streamdroplet.data.AppDatabase
import dev.streamdroplet.data.SessionRows
import dev.streamdroplet.data.SessionStatus
import dev.streamdroplet.data.SiteSessionEntity
import dev.streamdroplet.domain.Cookies
import dev.streamdroplet.domain.NetscapeCookie
import dev.streamdroplet.domain.SessionState
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns the YouTube master cookie file and its `site_sessions` row. Only this class writes either. */
internal class SessionStore(
    private val rows: SessionRows,
    noBackupDir: File,
    private val cipher: SessionCipher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val master = File(noBackupDir, "credentials/$COOKIE_FILE")
    private val pending = File(master.path + ".tmp")
    private val attempts = File(noBackupDir, "attempts")
    private var initialized = false

    private val stored = rows.observe(SITE_KEY, ACCOUNT_ID)
        .map { row -> row?.toState() ?: SessionState.Initial }
        .distinctUntilChanged()
    val state: Flow<SessionState> = stored.onStart { mutex.withLock { initializeLocked() } }

    private suspend fun initializeLocked() {
        if (initialized) return
        val session = stored.first()
        val valid = withContext(Dispatchers.IO) {
            attempts.deleteRecursively()
            pending.delete()
            val legacy = File(master.parentFile, "$ACCOUNT_ID.txt")
            legacy.delete()
            File(legacy.path + ".tmp").delete()
            if (session !is SessionState.SignedIn) master.delete()
            master.isFile
        }
        if (!valid && session is SessionState.SignedIn) rows.upsert(session.signOut().toRow())
        initialized = true
    }

    /** Stores [cookies] as the master file. Returns false, and changes nothing, when they hold no YouTube login. */
    suspend fun signIn(cookies: List<NetscapeCookie>): Boolean = mutex.withLock {
        if (!Cookies.hasYouTubeLogin(cookies)) return false
        initializeLocked()
        val next = stored.first().signIn(clock())
        withContext(NonCancellable + Dispatchers.IO) {
            writeMaster(cipher.seal(Cookies.write(cookies).toByteArray(), next.revision))
            try {
                rows.upsert(next.toRow())
            } catch (error: Exception) {
                master.delete()
                throw error
            }
        }
        true
    }

    suspend fun signOut() = mutex.withLock {
        initializeLocked()
        signOutLocked()
    }

    /**
     * Runs [block] with a fresh copy of the master for one engine run, or with null while signed out.
     * yt-dlp writes cookies back into the copy, so the master never changes. The copy is deleted when [block] ends.
     */
    suspend fun <T> withAttemptCookies(block: suspend (cookies: File?) -> T): T {
        val folder = File(attempts, UUID.randomUUID().toString())
        try {
            val cookies = mutex.withLock {
                initializeLocked()
                val session = stored.first() as? SessionState.SignedIn ?: return@withLock null
                startAttemptLocked(folder, session.revision)
            }
            return block(cookies)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { folder.deleteRecursively() }
        }
    }

    private suspend fun startAttemptLocked(folder: File, revision: Long): File? {
        val copy = withContext(Dispatchers.IO) {
            if (!master.isFile) return@withContext null
            val bytes = try {
                cipher.open(master.readBytes(), revision)
            } catch (_: GeneralSecurityException) {
                return@withContext null
            }
            try {
                check(folder.mkdirs())
                File(folder, ATTEMPT_FILE).apply { writeBytes(bytes) }
            } finally {
                bytes.fill(0)
            }
        }
        if (copy == null) signOutLocked()
        return copy
    }

    private suspend fun signOutLocked() = withContext(NonCancellable + Dispatchers.IO) {
        master.delete()
        pending.delete()
        attempts.deleteRecursively()
        val current = stored.first()
        val next = current.signOut()
        if (next != current) rows.upsert(next.toRow())
    }

    private fun writeMaster(data: ByteArray) {
        checkNotNull(master.parentFile).mkdirs()
        try {
            pending.writeBytes(data)
            Files.move(pending.toPath(), master.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }

    private fun SiteSessionEntity.toState(): SessionState = when (status) {
        SessionStatus.SIGNED_IN -> SessionState.SignedIn(revision, signedInAt ?: 0)
        SessionStatus.SIGNED_OUT -> SessionState.SignedOut(revision)
    }

    private fun SessionState.toRow(): SiteSessionEntity = when (this) {
        is SessionState.SignedIn -> SiteSessionEntity(SITE_KEY, ACCOUNT_ID, SessionStatus.SIGNED_IN, revision, signedInAt, COOKIE_FILE)
        is SessionState.SignedOut -> SiteSessionEntity(SITE_KEY, ACCOUNT_ID, SessionStatus.SIGNED_OUT, revision, null, COOKIE_FILE)
    }

    companion object {
        private const val SITE_KEY = "youtube.com"
        private const val ACCOUNT_ID = "default"
        private const val COOKIE_FILE = "$SITE_KEY/$ACCOUNT_ID.enc"
        private const val ATTEMPT_FILE = "cookies.txt"

        @Volatile private var instance: SessionStore? = null

        fun get(context: Context): SessionStore = instance ?: synchronized(this) {
            instance ?: SessionStore(AppDatabase.get(context).sessions(), context.applicationContext.noBackupFilesDir, SessionCipher.android())
                .also { instance = it }
        }
    }
}
