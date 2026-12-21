package dev.streamdroplet.ui.library

import dev.streamdroplet.data.SavedFileDao
import dev.streamdroplet.data.SavedFileEntity
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.storage.BatchDeleteResult
import dev.streamdroplet.storage.DeletePrompt
import dev.streamdroplet.storage.LibraryMediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun startSelectionAndToggleSelectionManageSelectionMode() {
        val dao = FakeSavedFileDao(listOf(entity(1, "Alpha"), entity(2, "Beta")))
        val model = createModel(dao, FakeLibraryMediaStore())
        val rows = checkNotNull(model.results).rows

        assertFalse(model.isSelecting)
        assertEquals(0, model.selectedCount)
        assertFalse(model.allVisibleSelected)

        model.startSelection(rows[0])
        assertTrue(model.isSelecting)
        assertEquals(1, model.selectedCount)
        assertEquals(setOf(1L), model.selectedIds)
        assertFalse(model.allVisibleSelected)

        model.toggleSelection(rows[1])
        assertEquals(2, model.selectedCount)
        assertEquals(setOf(1L, 2L), model.selectedIds)
        assertTrue(model.allVisibleSelected)

        model.toggleSelection(rows[0])
        assertTrue(model.isSelecting)
        assertEquals(setOf(2L), model.selectedIds)

        model.toggleSelection(rows[1])
        assertFalse(model.isSelecting)
        assertEquals(0, model.selectedCount)
        assertTrue(model.selectedIds.isEmpty())
    }

    @Test
    fun toggleSelectAllSelectsVisibleFilteredRowsAndClearsWhenAllVisibleSelected() {
        val dao = FakeSavedFileDao(
            listOf(
                entity(1, "Video One", MediaKind.VIDEO),
                entity(2, "Video Two", MediaKind.VIDEO),
                entity(3, "Track Three", MediaKind.AUDIO)
            )
        )
        val model = createModel(dao, FakeLibraryMediaStore())

        model.onKindChange(MediaKind.VIDEO)
        dispatcher.scheduler.advanceUntilIdle()
        val visible = checkNotNull(model.results).rows
        assertEquals(listOf(1L, 2L), visible.map { it.id })

        model.startSelection(visible.first())
        assertFalse(model.allVisibleSelected)

        model.toggleSelectAll()
        assertTrue(model.allVisibleSelected)
        assertEquals(setOf(1L, 2L), model.selectedIds)

        model.toggleSelectAll()
        assertFalse(model.isSelecting)
        assertFalse(model.allVisibleSelected)
        assertTrue(model.selectedIds.isEmpty())
    }

    @Test
    fun changingQueryOrKindPrunesHiddenSelectionBeforeBatchDelete() {
        val dao = FakeSavedFileDao(
            listOf(
                entity(1, "Alpha Clip", MediaKind.VIDEO),
                entity(2, "Beta Clip", MediaKind.VIDEO),
                entity(3, "Alpha Song", MediaKind.AUDIO)
            )
        )
        val media = FakeLibraryMediaStore()
        val model = createModel(dao, media)

        model.toggleSelectAll()
        assertEquals(setOf(1L, 2L, 3L), model.selectedIds)

        model.onKindChange(MediaKind.VIDEO)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(setOf(1L, 2L), model.selectedIds)

        model.onQueryChange("Alpha")
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(setOf(1L), model.selectedIds)

        model.askToDeleteSelected()
        val confirming = model.deletion as Deletion.Confirming
        assertEquals(listOf(1L), confirming.rows.map { it.id })

        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()
        assertNull(model.deletion)
        assertFalse(model.isSelecting)
        assertEquals(listOf(listOf(1L)), dao.deletedChunks)
        assertEquals(listOf(2L, 3L), dao.currentIds())
    }

    @Test
    fun batchDeleteRemovesSelectedIdsClearsMissingAndExitsSelectionMode() {
        val dao = FakeSavedFileDao(
            listOf(
                entity(1, "First", sizeBytes = 4_000_000),
                entity(2, "Second", sizeBytes = 6_000_000),
                entity(3, "Third", sizeBytes = 8_000_000)
            )
        )
        val media = FakeLibraryMediaStore(missingUris = setOf("content://media/2"))
        val model = createModel(dao, media)
        val rows = checkNotNull(model.results).rows

        runBlocking { model.checkFile(rows[1]) }
        assertTrue(2L in model.missing)

        model.startSelection(rows[0])
        model.toggleSelection(rows[1])
        model.askToDeleteSelected()

        val confirming = model.deletion as Deletion.Confirming
        assertEquals(listOf(1L, 2L), confirming.rows.map { it.id })
        assertEquals(10_000_000L, confirming.rows.sumOf { it.sizeBytes })

        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(model.deletion)
        assertFalse(model.isSelecting)
        assertTrue(model.selectedIds.isEmpty())
        assertFalse(2L in model.missing)
        assertEquals(listOf(listOf(1L, 2L)), dao.deletedChunks)
        assertEquals(listOf(3L), dao.currentIds())
        assertEquals(listOf(3L), checkNotNull(model.results).rows.map { it.id })
    }

    @Test
    fun batchDeleteChunksMoreThan500IdsForSqliteLimit() {
        val entities = (1L..1001L).map { id -> entity(id, "File $id") }
        val dao = FakeSavedFileDao(entities)
        val model = createModel(dao, FakeLibraryMediaStore())

        model.toggleSelectAll()
        assertEquals(1001, model.selectedCount)

        model.askToDeleteSelected()
        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(500, 500, 1), dao.deletedChunks.map { it.size })
        assertTrue(dao.currentIds().isEmpty())
        assertFalse(model.isSelecting)
        assertNull(model.deletion)
    }

    @Test
    fun singleRowDeleteWorksThroughUnifiedStateMachineWithoutSelectionMode() {
        val dao = FakeSavedFileDao(listOf(entity(1, "Keep"), entity(2, "Remove")))
        val media = FakeLibraryMediaStore(missingUris = setOf("content://media/2"))
        val model = createModel(dao, media)
        val rows = checkNotNull(model.results).rows

        runBlocking { model.checkFile(rows[1]) }
        assertTrue(2L in model.missing)
        assertFalse(model.isSelecting)

        model.askToDelete(rows[1])
        val confirming = model.deletion as Deletion.Confirming
        assertEquals(listOf(2L), confirming.rows.map { it.id })

        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(model.deletion)
        assertFalse(model.isSelecting)
        assertFalse(2L in model.missing)
        assertEquals(listOf(listOf(2L)), dao.deletedChunks)
        assertEquals(listOf(1L), dao.currentIds())
    }

    @Test
    fun partialConsentDeletesOwnedImmediatelyAndApprovingDeletesRemaining() {
        val prompt = FakeDeletePrompt()
        val dao = FakeSavedFileDao(listOf(entity(1, "Owned"), entity(2, "Foreign A"), entity(3, "Foreign B")))
        val media = FakeLibraryMediaStore { uris, approved ->
            if (!approved) {
                BatchDeleteResult(
                    deletedUris = setOf("content://media/1"),
                    failedUris = emptySet(),
                    consentUris = listOf("content://media/2", "content://media/3"),
                    prompt = prompt
                )
            } else {
                BatchDeleteResult(deletedUris = uris.toSet(), failedUris = emptySet())
            }
        }
        val model = createModel(dao, media)

        model.toggleSelectAll()
        model.askToDeleteSelected()
        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(listOf(1L)), dao.deletedChunks)
        assertEquals(listOf(2L, 3L), dao.currentIds())
        assertEquals(setOf(2L, 3L), model.selectedIds)

        val consent = model.deletion as Deletion.NeedsConsent
        assertEquals(listOf(2L, 3L), consent.consentRows.map { it.id })
        assertTrue(consent.deferredRows.isEmpty())
        assertEquals(0, consent.failedCount)
        assertSame(prompt, consent.prompt)

        model.onConsentShown()
        val awaiting = model.deletion as Deletion.AwaitingConsent
        assertEquals(listOf(2L, 3L), awaiting.consentRows.map { it.id })

        model.onConsentResult(approved = true)
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(model.deletion)
        assertFalse(model.isSelecting)
        assertTrue(dao.currentIds().isEmpty())
        assertEquals(listOf(listOf(1L), listOf(2L, 3L)), dao.deletedChunks)
        assertEquals(
            listOf(
                listOf("content://media/1", "content://media/2", "content://media/3") to false,
                listOf("content://media/2", "content://media/3") to true
            ),
            media.deleteCalls
        )
    }

    @Test
    fun partialConsentDenialKeepsBlockedRowsAndReportsPriorFailures() {
        val prompt = FakeDeletePrompt()
        val dao = FakeSavedFileDao(listOf(entity(1, "Owned"), entity(2, "Broken"), entity(3, "Blocked")))
        val media = FakeLibraryMediaStore { _, _ ->
            BatchDeleteResult(
                deletedUris = setOf("content://media/1"),
                failedUris = setOf("content://media/2"),
                consentUris = listOf("content://media/3"),
                prompt = prompt
            )
        }
        val model = createModel(dao, media)

        model.toggleSelectAll()
        model.askToDeleteSelected()
        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()

        val consent = model.deletion as Deletion.NeedsConsent
        assertEquals(listOf(3L), consent.consentRows.map { it.id })
        assertEquals(1, consent.failedCount)
        assertSame(prompt, consent.prompt)

        model.onConsentShown()
        model.onConsentResult(approved = false)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(Deletion.Failed(1), model.deletion)
        assertEquals(listOf(2L, 3L), dao.currentIds())

        val cleanDao = FakeSavedFileDao(listOf(entity(1, "Blocked")))
        val cleanMedia = FakeLibraryMediaStore { _, _ ->
            BatchDeleteResult(emptySet(), emptySet(), listOf("content://media/1"), prompt)
        }
        val cleanModel = createModel(cleanDao, cleanMedia)
        cleanModel.toggleSelectAll()
        cleanModel.askToDeleteSelected()
        cleanModel.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()
        cleanModel.onConsentShown()
        cleanModel.onConsentResult(approved = false)
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(cleanModel.deletion)
        assertEquals(listOf(1L), cleanDao.currentIds())
    }

    @Test
    fun sequentialConsentPromptsForRemainingBlockedUrisOneByOne() {
        val firstPrompt = FakeDeletePrompt()
        val secondPrompt = FakeDeletePrompt()
        val dao = FakeSavedFileDao(listOf(entity(1, "Owned"), entity(2, "Blocked One"), entity(3, "Blocked Two")))
        val media = FakeLibraryMediaStore { uris, approved ->
            when {
                !approved && uris == listOf("content://media/1", "content://media/2", "content://media/3") -> BatchDeleteResult(
                    deletedUris = setOf("content://media/1"),
                    failedUris = emptySet(),
                    consentUris = listOf("content://media/2"),
                    prompt = firstPrompt
                )
                approved && uris == listOf("content://media/2") -> BatchDeleteResult(
                    deletedUris = setOf("content://media/2"),
                    failedUris = emptySet()
                )
                !approved && uris == listOf("content://media/3") -> BatchDeleteResult(
                    deletedUris = emptySet(),
                    failedUris = emptySet(),
                    consentUris = listOf("content://media/3"),
                    prompt = secondPrompt
                )
                approved && uris == listOf("content://media/3") -> BatchDeleteResult(
                    deletedUris = setOf("content://media/3"),
                    failedUris = emptySet()
                )
                else -> error("Unexpected deleteAll($uris, approved=$approved)")
            }
        }
        val model = createModel(dao, media)

        model.toggleSelectAll()
        model.askToDeleteSelected()
        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()

        val firstConsent = model.deletion as Deletion.NeedsConsent
        assertEquals(listOf(2L), firstConsent.consentRows.map { it.id })
        assertEquals(listOf(3L), firstConsent.deferredRows.map { it.id })
        assertSame(firstPrompt, firstConsent.prompt)
        assertEquals(listOf(2L, 3L), dao.currentIds())

        model.onConsentShown()
        model.onConsentResult(approved = true)
        dispatcher.scheduler.advanceUntilIdle()

        val secondConsent = model.deletion as Deletion.NeedsConsent
        assertEquals(listOf(3L), secondConsent.consentRows.map { it.id })
        assertTrue(secondConsent.deferredRows.isEmpty())
        assertSame(secondPrompt, secondConsent.prompt)
        assertEquals(listOf(3L), dao.currentIds())

        model.onConsentShown()
        model.onConsentResult(approved = true)
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(model.deletion)
        assertFalse(model.isSelecting)
        assertTrue(dao.currentIds().isEmpty())
        assertEquals(listOf(listOf(1L), listOf(2L), listOf(3L)), dao.deletedChunks)
    }

    @Test
    fun partialFailureRemovesSucceededItemsAndReportsFailedCount() {
        val dao = FakeSavedFileDao(listOf(entity(1, "Deleted"), entity(2, "Failed A"), entity(3, "Failed B")))
        val media = FakeLibraryMediaStore(missingUris = setOf("content://media/1")) { _, _ ->
            BatchDeleteResult(
                deletedUris = setOf("content://media/1"),
                failedUris = setOf("content://media/2", "content://media/3")
            )
        }
        val model = createModel(dao, media)
        val rows = checkNotNull(model.results).rows

        runBlocking { model.checkFile(rows[0]) }
        assertTrue(1L in model.missing)

        model.toggleSelectAll()
        model.askToDeleteSelected()
        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(Deletion.Failed(2), model.deletion)
        assertFalse(1L in model.missing)
        assertEquals(setOf(2L, 3L), model.selectedIds)
        assertEquals(listOf(listOf(1L)), dao.deletedChunks)
        assertEquals(listOf(2L, 3L), dao.currentIds())

        model.onDeletionDismiss()
        assertNull(model.deletion)
    }

    @Test
    fun consentLaunchFailureTransitionsOutOfAwaitingConsentToFailed() {
        val prompt = FakeDeletePrompt()
        val dao = FakeSavedFileDao(listOf(entity(1, "Broken"), entity(2, "Blocked")))
        val media = FakeLibraryMediaStore { _, _ ->
            BatchDeleteResult(
                deletedUris = emptySet(),
                failedUris = setOf("content://media/1"),
                consentUris = listOf("content://media/2"),
                prompt = prompt
            )
        }
        val model = createModel(dao, media)

        model.toggleSelectAll()
        model.askToDeleteSelected()
        model.confirmDelete()
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(model.deletion is Deletion.NeedsConsent)
        model.onConsentShown()
        assertTrue(model.deletion is Deletion.AwaitingConsent)

        model.onConsentLaunchFailed()
        assertEquals(Deletion.Failed(2), model.deletion)

        model.onDeletionDismiss()
        assertNull(model.deletion)
    }

    private fun createModel(dao: FakeSavedFileDao, media: FakeLibraryMediaStore): LibraryViewModel {
        val model = LibraryViewModel(dao, media, computeDispatcher = dispatcher)
        dispatcher.scheduler.advanceUntilIdle()
        return model
    }

    private fun entity(
        id: Long,
        title: String,
        kind: MediaKind = MediaKind.VIDEO,
        sizeBytes: Long = 10_000_000L
    ) = SavedFileEntity(
        id = id,
        jobId = "job-$id",
        uri = "content://media/$id",
        displayName = "$title.mp4",
        mimeType = if (kind == MediaKind.VIDEO) "video/mp4" else "audio/mpeg",
        sizeBytes = sizeBytes,
        relativePath = if (kind == MediaKind.VIDEO) "Movies/StreamDroplet" else "Music/StreamDroplet",
        mediaKind = kind,
        title = title,
        uploader = "Creator $id",
        sourceUrl = "https://example.com/$id",
        formatLabel = if (kind == MediaKind.VIDEO) "MP4 · 1080p" else "MP3 · 192 kbps",
        durationSec = 60.0,
        thumbnailUrl = null,
        savedAt = 1_000L + id
    )

    private class FakeDeletePrompt : DeletePrompt

    private class FakeSavedFileDao(initial: List<SavedFileEntity>) : SavedFileDao {
        private val items = MutableStateFlow(initial)
        val deletedChunks = mutableListOf<List<Long>>()

        fun currentIds(): List<Long> = items.value.map { it.id }

        override fun observeRecent(): Flow<List<SavedFileEntity>> = items.map { it.take(5) }

        override suspend fun insert(file: SavedFileEntity): Long {
            items.value = items.value + file
            return file.id
        }

        override suspend fun findByJobId(jobId: String): SavedFileEntity? = items.value.firstOrNull { it.jobId == jobId }

        override fun searchLike(escapedQuery: String, kind: MediaKind?): Flow<List<SavedFileEntity>> {
            val term = escapedQuery.replace("""\\""", """\""").replace("""\%""", "%").replace("""\_""", "_")
            return items.map { list ->
                list.filter { item ->
                    (kind == null || item.mediaKind == kind) &&
                        (term.isEmpty() || item.title.contains(term, ignoreCase = true) ||
                            item.uploader?.contains(term, ignoreCase = true) == true)
                }
            }
        }

        override suspend fun deleteAll(ids: List<Long>) {
            deletedChunks += ids
            val removed = ids.toSet()
            items.value = items.value.filterNot { it.id in removed }
        }
    }

    private class FakeLibraryMediaStore(
        private val missingUris: Set<String> = emptySet(),
        private val onDelete: (uris: List<String>, approved: Boolean) -> BatchDeleteResult = { uris, _ ->
            BatchDeleteResult(deletedUris = uris.toSet(), failedUris = emptySet())
        }
    ) : LibraryMediaStore {
        val deleteCalls = mutableListOf<Pair<List<String>, Boolean>>()

        override suspend fun isMissing(uri: String): Boolean = uri in missingUris

        override suspend fun deleteAll(uris: List<String>, approved: Boolean): BatchDeleteResult {
            deleteCalls += uris to approved
            return onDelete(uris, approved)
        }
    }
}
