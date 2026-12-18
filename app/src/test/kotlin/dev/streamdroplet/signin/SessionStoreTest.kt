package dev.streamdroplet.signin

import dev.streamdroplet.data.SessionRows
import dev.streamdroplet.data.SiteSessionEntity
import dev.streamdroplet.domain.Cookies
import dev.streamdroplet.domain.NetscapeCookie
import dev.streamdroplet.domain.SessionState
import java.io.File
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val rows = FakeRows()
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = SessionCipher { key }
    private val store by lazy { SessionStore(rows, noBackup, cipher, clock = { 1_000L }) }
    private val master get() = File(noBackup, "credentials/youtube.com/default.enc")

    @Test
    fun signInWritesTheMasterFileAndStartsARevision() = runBlocking {
        val cookies = login("first")

        assertTrue(store.signIn(cookies))

        assertFalse(master.readText().contains("fake-sapisid"))
        assertEquals(Cookies.write(cookies), store.withAttemptCookies { it?.readText() })
        assertEquals(SessionState.SignedIn(revision = 1, signedInAt = 1_000), store.state.first())
        assertEquals("youtube.com/default.enc", rows.row.value?.cookieFile)
    }

    @Test
    fun signingInAgainReplacesTheFileAndBumpsTheRevision() = runBlocking {
        store.signIn(login("first"))

        store.signIn(login("second"))

        assertEquals(Cookies.write(login("second")), store.withAttemptCookies { it?.readText() })
        assertEquals(2L, store.state.first().revision)
        assertFalse(File(master.parentFile, "default.enc.tmp").exists())
    }

    @Test
    fun cookiesWithoutALoginChangeNothing() = runBlocking {
        val partial = listOf(cookie("LOGIN_INFO", "fake"), cookie("SID", "fake"))

        assertFalse(store.signIn(partial))

        assertFalse(master.exists())
        assertEquals(SessionState.Initial, store.state.first())
    }

    @Test
    fun signedOutRunsGetNoCookies() = runBlocking {
        val cookies = store.withAttemptCookies { it }

        assertNull(cookies)
        assertFalse(File(noBackup, "attempts").exists())
    }

    @Test
    fun eachRunGetsItsOwnCopyAndTheMasterNeverChanges() = runBlocking {
        store.signIn(login("first"))
        val encrypted = master.readBytes()

        val copies = List(2) {
            store.withAttemptCookies { cookies ->
                checkNotNull(cookies)
                assertEquals(Cookies.write(login("first")), cookies.readText())
                assertEquals(File(noBackup, "attempts"), checkNotNull(cookies.parentFile).parentFile)
                cookies.appendText("rotated\n")
                cookies
            }
        }

        assertTrue(copies[0] != copies[1])
        assertTrue(copies.none { it.exists() || checkNotNull(it.parentFile).exists() })
        assertTrue(encrypted.contentEquals(master.readBytes()))
    }

    @Test
    fun theCopyIsDeletedWhenTheRunFails() = runBlocking {
        store.signIn(login("first"))
        var copy: File? = null

        val failure = runCatching { store.withAttemptCookies { cookies -> copy = cookies; error("yt-dlp failed") } }

        assertTrue(failure.isFailure)
        assertFalse(checkNotNull(copy).exists())
    }

    @Test
    fun signOutDeletesTheMasterAndEndsTheRevision() = runBlocking {
        store.signIn(login("first"))
        val orphanDir = File(noBackup, "attempts/crashed").apply { mkdirs() }
        File(orphanDir, "cookies.txt").writeText("old")
        val interrupted = File(master.path + ".tmp").apply { writeText("old") }

        store.signOut()

        assertFalse(master.exists())
        assertFalse(orphanDir.exists())
        assertFalse(interrupted.exists())
        assertEquals(SessionState.SignedOut(revision = 2), store.state.first())
        assertNull(store.withAttemptCookies { it })
    }

    @Test
    fun signingOutTwiceIsOneSignOut() = runBlocking {
        store.signIn(login("first"))

        store.signOut()
        store.signOut()

        assertEquals(SessionState.SignedOut(revision = 2), store.state.first())
    }

    @Test
    fun signOutRemovesTheRunningCopyImmediately() = runBlocking {
        store.signIn(login("first"))

        val copy = store.withAttemptCookies { cookies ->
            store.signOut()
            assertFalse(checkNotNull(cookies).exists())
            cookies
        }

        assertFalse(copy.exists())
        assertFalse(master.exists())
    }

    @Test
    fun aSessionWithoutItsMasterFileEnds() = runBlocking {
        store.signIn(login("first"))
        master.delete()

        val cookies = store.withAttemptCookies { it }

        assertNull(cookies)
        assertEquals(SessionState.SignedOut(revision = 2), store.state.first())
    }

    @Test
    fun tamperedSessionEndsBeforeAnyCredentialsAreProvided() = runBlocking {
        store.signIn(login("first"))
        master.writeBytes(master.readBytes().also { it[it.lastIndex]++ })
        assertNull(store.withAttemptCookies { it })
        assertFalse(master.exists())
        assertEquals(SessionState.SignedOut(2), store.state.first())
    }

    @Test
    fun olderCiphertextCannotReplaceTheCurrentSession() = runBlocking {
        store.signIn(login("first"))
        val old = master.readBytes()
        store.signIn(login("second"))
        master.writeBytes(old)
        assertNull(store.withAttemptCookies { it })
        assertEquals(SessionState.SignedOut(3), store.state.first())
    }

    @Test
    fun lostKeyEndsTheSession() = runBlocking {
        store.signIn(login("first"))
        val replacement = KeyGenerator.getInstance("AES").generateKey()
        val restarted = SessionStore(rows, noBackup, SessionCipher { replacement })
        assertNull(restarted.withAttemptCookies { it })
        assertFalse(master.exists())
    }

    @Test
    fun startupClearsStaleAttemptsAndRejectsLegacyPlaintext() = runBlocking {
        store.signIn(login("first"))
        master.delete()
        val legacy = File(master.parentFile, "default.txt").apply { writeText("legacy") }
        val pending = File(legacy.path + ".tmp").apply { writeText("pending") }
        val stale = File(noBackup, "attempts/old/cookies.txt").apply {
            parentFile.mkdirs()
            writeText("stale")
        }
        val restarted = SessionStore(rows, noBackup, cipher)
        assertEquals(SessionState.SignedOut(2), restarted.state.first())
        assertFalse(legacy.exists() || pending.exists() || stale.exists())
    }

    private fun login(value: String) = listOf(cookie("LOGIN_INFO", value), cookie("SAPISID", "fake-sapisid"))

    private fun cookie(name: String, value: String) = NetscapeCookie(".youtube.com", "/", true, true, 0, name, value)
}

internal class FakeRows : SessionRows {
    val row = MutableStateFlow<SiteSessionEntity?>(null)

    override fun observe(siteKey: String, accountId: String) = row

    override suspend fun upsert(row: SiteSessionEntity) {
        this.row.value = row
    }
}
