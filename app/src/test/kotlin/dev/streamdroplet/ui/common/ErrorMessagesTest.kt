package dev.streamdroplet.ui.common

import dev.streamdroplet.R
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.Failures
import dev.streamdroplet.domain.NextAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorMessagesTest {
    @Test
    fun anOfflineCheckReadsDifferentlyFromALostDownload() {
        assertEquals(R.string.failure_network_analysis, ErrorMessages.message(FailureKind.NETWORK, FailureSource.ANALYSIS))
        assertEquals(R.string.failure_network, ErrorMessages.message(FailureKind.NETWORK, FailureSource.DOWNLOAD))
    }

    @Test
    fun everyKindHasOneSentenceAndAtMostOneButton() {
        FailureKind.entries.forEach { kind ->
            FailureSource.entries.forEach { ErrorMessages.message(kind, it) }
            val action = Failures.action(kind, signedIn = false)
            assertEquals(kind.name, action == NextAction.NONE, ErrorMessages.label(action) == null)
        }
    }

    @Test
    fun unbuiltScreensShowRetry() {
        val actions = FailureActions()
        assertEquals(NextAction.RETRY, actions.shown(NextAction.SIGN_IN))
        assertEquals(NextAction.RETRY, actions.shown(NextAction.SIGN_IN_AGAIN))
        assertEquals(NextAction.RETRY, actions.shown(NextAction.UPDATE_ENGINE))
        assertEquals(NextAction.RETRY, actions.shown(NextAction.EDIT_LINK))
        assertEquals(NextAction.CHOOSE_QUALITY, actions.shown(NextAction.CHOOSE_QUALITY))
        assertEquals(NextAction.NONE, actions.shown(NextAction.NONE))
        assertFalse(actions.run(NextAction.SIGN_IN, "https://youtu.be/x"))
    }

    @Test
    fun wiredScreensRunTheirAction() {
        var signedInFrom = 0
        var edited: String? = null
        val actions = FailureActions(signIn = { signedInFrom++ }, editLink = { edited = it })
        assertEquals(NextAction.SIGN_IN, actions.shown(NextAction.SIGN_IN))
        assertTrue(actions.run(NextAction.SIGN_IN, "x"))
        assertTrue(actions.run(NextAction.EDIT_LINK, "https://example.com/v"))
        assertFalse(actions.run(NextAction.RETRY, "x"))
        assertEquals(1, signedInFrom)
        assertEquals("https://example.com/v", edited)
        assertNull(ErrorMessages.label(NextAction.NONE))
    }

    @Test
    fun updateEngineRunsTheEngineCheck() {
        var checks = 0
        val actions = FailureActions(updateEngine = { checks++ })
        val extractor = Failures.action(FailureKind.EXTRACTOR, signedIn = false)
        assertEquals(NextAction.UPDATE_ENGINE, actions.shown(extractor))
        assertTrue(actions.run(extractor, "https://youtu.be/x"))
        assertEquals(1, checks)
    }
}
