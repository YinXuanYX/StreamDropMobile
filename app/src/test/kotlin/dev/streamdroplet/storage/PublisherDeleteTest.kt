package dev.streamdroplet.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PublisherDeleteTest {
    @Test
    fun ownedFileDeletesDirectlyWithoutCheckingMissingOrAskingConsent() {
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            onDelete = { 1 }
        )

        val result = deleteMediaUris(backend, listOf("content://media/external_primary/video/media/1"), approved = false)

        assertEquals(setOf("content://media/external_primary/video/media/1"), result.deletedUris)
        assertTrue(result.failedUris.isEmpty())
        assertTrue(result.consentUris.isEmpty())
        assertNull(result.prompt)
        assertTrue(backend.missingChecks.isEmpty())
        assertTrue(backend.batchPromptCalls.isEmpty())
    }

    @Test
    fun externallyDeletedFileThrowingSecurityExceptionMarksDeletedWithoutConsentOnApi30Plus() {
        val uri = "content://media/external_primary/video/media/81520"
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            missingUris = setOf(uri),
            onDelete = { throw SecurityException("dev.streamdroplet has no access to $it") }
        )

        val result = deleteMediaUris(backend, listOf(uri), approved = false)

        assertEquals(setOf(uri), result.deletedUris)
        assertTrue(result.failedUris.isEmpty())
        assertTrue(result.consentUris.isEmpty())
        assertNull(result.prompt)
        assertEquals(listOf(uri), backend.missingChecks)
        assertTrue(backend.batchPromptCalls.isEmpty())
    }

    @Test
    fun externallyDeletedFileThrowingSecurityExceptionMarksDeletedWithoutConsentOnApi29() {
        val uri = "content://media/external_primary/video/media/81520"
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = false,
            missingUris = setOf(uri),
            onDelete = { throw SecurityException("dev.streamdroplet has no access to $it") }
        )

        val result = deleteMediaUris(backend, listOf(uri), approved = false)

        assertEquals(setOf(uri), result.deletedUris)
        assertTrue(result.failedUris.isEmpty())
        assertTrue(result.consentUris.isEmpty())
        assertNull(result.prompt)
        assertTrue(backend.loggedErrors.isEmpty())
    }

    @Test
    fun externallyDeletedFileReturningZeroMarksDeletedWhenMissing() {
        val uri = "content://media/external_primary/downloads/7"
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            missingUris = setOf(uri),
            onDelete = { 0 }
        )

        val result = deleteMediaUris(backend, listOf(uri), approved = false)

        assertEquals(setOf(uri), result.deletedUris)
        assertTrue(result.failedUris.isEmpty())
    }

    @Test
    fun externallyDeletedFileThrowingRuntimeExceptionMarksDeletedWhenMissing() {
        val uri = "content://media/external_primary/video/media/99"
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            missingUris = setOf(uri),
            onDelete = { throw IllegalArgumentException("Unknown URL $it") }
        )

        val result = deleteMediaUris(backend, listOf(uri), approved = false)

        assertEquals(setOf(uri), result.deletedUris)
        assertTrue(result.failedUris.isEmpty())
        assertTrue(backend.loggedErrors.isEmpty())
    }

    @Test
    fun deleteReturningZeroWhenFileNotConfirmedMissingFailsWithoutRemovingRow() {
        val uri = "content://media/external_primary/video/media/42"
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            missingUris = emptySet(),
            onDelete = { 0 }
        )

        val result = deleteMediaUris(backend, listOf(uri), approved = false)

        assertTrue(result.deletedUris.isEmpty())
        assertEquals(setOf(uri), result.failedUris)
    }

    @Test
    fun runtimeFailureWhenFileStillVisibleFailsWithoutRemovingRow() {
        val uri = "content://media/external_primary/video/media/42"
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            missingUris = emptySet(),
            onDelete = { throw IllegalStateException("storage busy") }
        )

        val result = deleteMediaUris(backend, listOf(uri), approved = false)

        assertTrue(result.deletedUris.isEmpty())
        assertEquals(setOf(uri), result.failedUris)
        assertEquals(1, backend.loggedErrors.size)
    }

    @Test
    fun recoverableSecurityExceptionStillRequestsSystemConsentOnApi30Plus() {
        val uri = "content://media/external_primary/video/media/50"
        val recoverable = FakeRecoverableSecurityException()
        val batchPrompt = FakePrompt()
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            missingUris = setOf(uri),
            onDelete = { throw recoverable },
            batchPrompt = batchPrompt
        )

        val result = deleteMediaUris(backend, listOf(uri), approved = false)

        assertTrue(result.deletedUris.isEmpty())
        assertTrue(result.failedUris.isEmpty())
        assertEquals(listOf(uri), result.consentUris)
        assertSame(batchPrompt, result.prompt)
        assertTrue(backend.missingChecks.isEmpty())
        assertEquals(listOf(listOf(uri)), backend.batchPromptCalls)
    }

    @Test
    fun plainSecurityExceptionWhenFileStillVisibleRequestsConsentOnApi30Plus() {
        val uri = "content://media/external_primary/video/media/51"
        val batchPrompt = FakePrompt()
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            missingUris = emptySet(),
            onDelete = { throw SecurityException("still exists") },
            batchPrompt = batchPrompt
        )

        val result = deleteMediaUris(backend, listOf(uri), approved = false)

        assertTrue(result.deletedUris.isEmpty())
        assertTrue(result.failedUris.isEmpty())
        assertEquals(listOf(uri), result.consentUris)
        assertSame(batchPrompt, result.prompt)
        assertEquals(listOf(uri), backend.missingChecks)
    }

    @Test
    fun mixedBatchDeletesOwnedAndMissingAndPromptsOnlyForRecoverable() {
        val owned = "content://media/external_primary/video/media/1"
        val deletedInAves = "content://media/external_primary/video/media/2"
        val foreign = "content://media/external_primary/video/media/3"
        val batchPrompt = FakePrompt()
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            missingUris = setOf(deletedInAves),
            onDelete = { uri ->
                when (uri) {
                    owned -> 1
                    deletedInAves -> throw SecurityException("dev.streamdroplet has no access to $uri")
                    foreign -> throw FakeRecoverableSecurityException()
                    else -> error("unexpected $uri")
                }
            },
            batchPrompt = batchPrompt
        )

        val result = deleteMediaUris(backend, listOf(owned, deletedInAves, foreign, deletedInAves), approved = false)

        assertEquals(setOf(owned, deletedInAves), result.deletedUris)
        assertTrue(result.failedUris.isEmpty())
        assertEquals(listOf(foreign), result.consentUris)
        assertSame(batchPrompt, result.prompt)
        assertEquals(listOf(listOf(foreign)), backend.batchPromptCalls)
    }

    @Test
    fun approvedBatchOnApi30PlusMarksAllUniqueUrisDeletedWithoutCallingDelete() {
        val uri1 = "content://media/external_primary/video/media/1"
        val uri2 = "content://media/external_primary/video/media/2"
        val backend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = true,
            onDelete = { error("delete should not be called after createDeleteRequest approval") }
        )

        val result = deleteMediaUris(backend, listOf(uri1, uri2, uri1), approved = true)

        assertEquals(setOf(uri1, uri2), result.deletedUris)
        assertTrue(result.failedUris.isEmpty())
        assertNull(result.prompt)
    }

    @Test
    fun api29RecoverablePromptAndApprovedRetryBehavior() {
        val uri = "content://media/external_primary/video/media/60"
        val recoverablePrompt = FakePrompt()
        val firstBackend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = false,
            onDelete = { throw FakeRecoverableSecurityException() },
            singlePrompt = recoverablePrompt
        )

        val firstResult = deleteMediaUris(firstBackend, listOf(uri), approved = false)
        assertEquals(listOf(uri), firstResult.consentUris)
        assertSame(recoverablePrompt, firstResult.prompt)

        val retryBackend = FakeMediaDeleteBackend(
            supportsBatchDeleteRequest = false,
            onDelete = { throw FakeRecoverableSecurityException() }
        )
        val retryResult = deleteMediaUris(retryBackend, listOf(uri), approved = true)
        assertTrue(retryResult.deletedUris.isEmpty())
        assertEquals(setOf(uri), retryResult.failedUris)
        assertNull(retryResult.prompt)
    }

    private class FakePrompt : DeletePrompt

    private class FakeRecoverableSecurityException : SecurityException("recoverable")

    private class FakeMediaDeleteBackend(
        override val supportsBatchDeleteRequest: Boolean,
        private val missingUris: Set<String> = emptySet(),
        private val onDelete: (String) -> Int,
        private val batchPrompt: DeletePrompt = FakePrompt(),
        private val singlePrompt: DeletePrompt = FakePrompt()
    ) : MediaDeleteBackend {
        val missingChecks = mutableListOf<String>()
        val batchPromptCalls = mutableListOf<List<String>>()
        val loggedErrors = mutableListOf<Throwable>()

        override fun delete(uri: String): Int = onDelete(uri)

        override fun isMissing(uri: String): Boolean {
            missingChecks += uri
            return uri in missingUris
        }

        override fun isRecoverable(error: SecurityException): Boolean = error is FakeRecoverableSecurityException

        override fun recoverablePrompt(error: SecurityException): DeletePrompt = singlePrompt

        override fun createBatchDeletePrompt(uris: List<String>): DeletePrompt {
            batchPromptCalls += uris
            return batchPrompt
        }

        override fun logFailure(error: Throwable) {
            loggedErrors += error
        }
    }
}
