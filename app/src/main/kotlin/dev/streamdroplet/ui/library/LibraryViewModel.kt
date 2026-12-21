package dev.streamdroplet.ui.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.streamdroplet.data.SavedFileDao
import dev.streamdroplet.data.SavedFileEntity
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.ParsedText
import dev.streamdroplet.domain.SavedFolder
import dev.streamdroplet.domain.Sizes
import dev.streamdroplet.domain.libraryDisplayTitle
import dev.streamdroplet.domain.savedFolderForPath
import dev.streamdroplet.storage.DeletePrompt
import dev.streamdroplet.storage.LibraryMediaStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class LibraryRow(
    val id: Long,
    val uri: String,
    val mimeType: String,
    val title: String,
    val uploader: String?,
    val kind: MediaKind,
    val durationSec: Double?,
    val thumbnailUrl: String?,
    val formatLabel: String,
    val sizeBytes: Long,
    val sizeLabel: String,
    val folder: SavedFolder,
    val sourceUrl: String
)

internal data class LibraryResults(val rows: List<LibraryRow>, val isFiltered: Boolean)

internal sealed interface Deletion {
    data class Confirming(val rows: List<LibraryRow>) : Deletion
    data object Deleting : Deletion
    data class NeedsConsent(
        val consentRows: List<LibraryRow>,
        val deferredRows: List<LibraryRow>,
        val failedCount: Int,
        val prompt: DeletePrompt
    ) : Deletion
    data class AwaitingConsent(
        val consentRows: List<LibraryRow>,
        val deferredRows: List<LibraryRow>,
        val failedCount: Int
    ) : Deletion
    data class Failed(val count: Int) : Deletion
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class LibraryViewModel(
    private val dao: SavedFileDao,
    private val media: LibraryMediaStore,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {
    var query by mutableStateOf("")
        private set
    var kind by mutableStateOf<MediaKind?>(null)
        private set
    var results by mutableStateOf<LibraryResults?>(null)
        private set
    var missing by mutableStateOf(emptySet<Long>())
        private set
    var selectedIds by mutableStateOf(emptySet<Long>())
        private set
    val isSelecting: Boolean
        get() = selectedIds.isNotEmpty()
    val selectedCount: Int
        get() = selectedIds.size
    val allVisibleSelected: Boolean
        get() = results?.rows?.let { it.isNotEmpty() && it.all { row -> row.id in selectedIds } } ?: false
    var deletion by mutableStateOf<Deletion?>(null)
        private set
    var draft by mutableStateOf<ParsedText?>(null)
        private set

    private val filter = MutableStateFlow<Pair<String, MediaKind?>>("" to null)

    init {
        viewModelScope.launch {
            filter
                .flatMapLatest { (query, kind) ->
                    dao.search(query, kind).map { files -> LibraryResults(files.map(::row), query.isNotEmpty() || kind != null) }
                }
                .flowOn(computeDispatcher)
                .collect { next ->
                    results = next
                    if (selectedIds.isNotEmpty()) {
                        selectedIds = selectedIds.intersect(next.rows.mapTo(mutableSetOf()) { it.id })
                    }
                }
        }
    }

    fun onQueryChange(value: String) {
        query = value
        filter.value = value.trim() to kind
    }

    fun onKindChange(value: MediaKind?) {
        kind = value
        filter.value = query.trim() to value
    }

    suspend fun checkFile(row: LibraryRow) {
        val isMissing = media.isMissing(row.uri)
        missing = if (isMissing) missing + row.id else missing - row.id
    }

    fun downloadAgain(row: LibraryRow) {
        draft = Links.parse(row.sourceUrl)
    }

    fun onSheetDismiss() {
        draft = null
    }

    fun startSelection(row: LibraryRow) {
        if (deletion == null) selectedIds = selectedIds + row.id
    }

    fun toggleSelection(row: LibraryRow) {
        if (deletion == null) {
            selectedIds = if (row.id in selectedIds) selectedIds - row.id else selectedIds + row.id
        }
    }

    fun toggleSelectAll() {
        if (deletion != null) return
        val visible = results?.rows.orEmpty().mapTo(mutableSetOf()) { it.id }
        if (visible.isEmpty()) return
        selectedIds = if (visible.all { it in selectedIds }) emptySet() else visible
    }

    fun clearSelection() {
        selectedIds = emptySet()
    }

    fun askToDelete(row: LibraryRow) {
        if (deletion == null) deletion = Deletion.Confirming(listOf(row))
    }

    fun askToDeleteSelected() {
        if (deletion != null) return
        val chosen = results?.rows.orEmpty().filter { it.id in selectedIds }
        if (chosen.isNotEmpty()) deletion = Deletion.Confirming(chosen)
    }

    fun onDeletionDismiss() {
        deletion = null
    }

    fun confirmDelete() {
        val confirming = deletion as? Deletion.Confirming ?: return
        runDelete(confirming.rows, deferredRows = emptyList(), failedSoFar = 0, approved = false)
    }

    fun onConsentShown() {
        val needed = deletion as? Deletion.NeedsConsent ?: return
        deletion = Deletion.AwaitingConsent(needed.consentRows, needed.deferredRows, needed.failedCount)
    }

    fun onConsentResult(approved: Boolean) {
        val awaiting = deletion as? Deletion.AwaitingConsent ?: return
        if (approved) {
            runDelete(awaiting.consentRows, awaiting.deferredRows, awaiting.failedCount, approved = true)
        } else {
            deletion = if (awaiting.failedCount > 0) Deletion.Failed(awaiting.failedCount) else null
        }
    }

    fun onConsentLaunchFailed() {
        val awaiting = deletion as? Deletion.AwaitingConsent ?: return
        deletion = Deletion.Failed(awaiting.failedCount + awaiting.consentRows.size)
    }

    private fun runDelete(
        rows: List<LibraryRow>,
        deferredRows: List<LibraryRow>,
        failedSoFar: Int,
        approved: Boolean
    ) {
        deletion = Deletion.Deleting
        viewModelScope.launch {
            var current = rows
            var deferred = deferredRows
            var totalFailed = failedSoFar
            var isApproved = approved
            while (current.isNotEmpty()) {
                val result = media.deleteAll(current.map { it.uri }, isApproved)
                val deletedRows = current.filter { it.uri in result.deletedUris }
                val failedRows = current.filter { it.uri in result.failedUris }
                if (deletedRows.isNotEmpty()) {
                    val deletedIds = deletedRows.map { it.id }
                    deletedIds.chunked(500).forEach { dao.deleteAll(it) }
                    val deletedIdSet = deletedIds.toSet()
                    missing = missing - deletedIdSet
                    selectedIds = selectedIds - deletedIdSet
                }
                totalFailed += failedRows.size
                val prompt = result.prompt
                if (prompt != null && result.consentUris.isNotEmpty()) {
                    val consentSet = result.consentUris.toSet()
                    val consentRows = current.filter { it.uri in consentSet }
                    val remainingFromBatch = current.filter {
                        it.uri !in result.deletedUris && it.uri !in result.failedUris && it.uri !in consentSet
                    }
                    if (consentRows.isNotEmpty()) {
                        deletion = Deletion.NeedsConsent(consentRows, remainingFromBatch + deferred, totalFailed, prompt)
                        return@launch
                    }
                }
                current = deferred
                deferred = emptyList()
                isApproved = false
            }
            deletion = if (totalFailed > 0) Deletion.Failed(totalFailed) else null
        }
    }

    private fun row(file: SavedFileEntity) = LibraryRow(
        id = file.id,
        uri = file.uri,
        mimeType = file.mimeType,
        title = libraryDisplayTitle(file.title, file.displayName),
        uploader = file.uploader,
        kind = file.mediaKind,
        durationSec = file.durationSec,
        thumbnailUrl = file.thumbnailUrl,
        formatLabel = file.formatLabel,
        sizeBytes = file.sizeBytes,
        sizeLabel = Sizes.label(file.sizeBytes),
        folder = savedFolderForPath(file.relativePath),
        sourceUrl = file.sourceUrl
    )
}
