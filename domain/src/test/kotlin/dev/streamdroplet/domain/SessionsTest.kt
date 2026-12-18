package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionsTest {
    @Test
    fun everySignInStartsANewRevision() {
        val first = SessionState.Initial.signIn(at = 10)
        val again = first.signIn(at = 20)

        assertEquals(SessionState.SignedIn(revision = 1, signedInAt = 10), first)
        assertEquals(SessionState.SignedIn(revision = 2, signedInAt = 20), again)
    }

    @Test
    fun signOutEndsTheSessionOnce() {
        val signedOut = SessionState.Initial.signIn(at = 10).signOut()

        assertEquals(SessionState.SignedOut(revision = 2), signedOut)
        assertEquals(signedOut, signedOut.signOut())
    }
}
