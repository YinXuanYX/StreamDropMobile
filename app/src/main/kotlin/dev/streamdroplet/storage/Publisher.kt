package dev.streamdroplet.storage

import android.app.RecoverableSecurityException
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import dev.streamdroplet.data.JobEntity
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.domain.SavedFolder
import dev.streamdroplet.domain.mediaKind
import dev.streamdroplet.domain.mimeType
import dev.streamdroplet.domain.relativePath
import dev.streamdroplet.queue.JobRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun savedFirstPlaylistItem(workDir: File): Boolean = try {
    File(workDir, "playlist-index.txt").useLines { lines -> lines.lastOrNull()?.trim()?.toIntOrNull() == 1 }
} catch (_: IOException) {
    false
}

internal data class PublishedFile(
    val uri: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val relativePath: String,
    val mediaKind: MediaKind,
    val firstPlaylistItem: Boolean,
)

/** Where a publish starts, from the work file and the MediaStore row that `pending_uri` names. Section 3.8 of the plan. */
internal enum class PublishStep {
    /** The work file is gone. Delete the pending row and queue the job again. */
    REQUEUE,

    /** No row yet, or the row is gone. Insert a pending row, then copy. */
    INSERT,

    /** The row exists but is pending or incomplete. Copy into it again, which truncates it first. */
    COPY,

    /** The row is visible with the work file's size. Only the commit is left. */
    COMMIT,
}

internal data class RowState(val isPending: Boolean, val sizeBytes: Long)

internal fun publishStep(sourceBytes: Long?, row: RowState?): PublishStep = when {
    sourceBytes == null -> PublishStep.REQUEUE
    row == null -> PublishStep.INSERT
    !row.isPending && row.sizeBytes == sourceBytes -> PublishStep.COMMIT
    else -> PublishStep.COPY
}

internal sealed interface PublishResult {
    data class Saved(val file: PublishedFile) : PublishResult
    data object RequeuedMissingWork : PublishResult
}

internal interface DeletePrompt

internal class SystemDeletePrompt(val sender: IntentSender) : DeletePrompt

internal data class BatchDeleteResult(
    val deletedUris: Set<String>,
    val failedUris: Set<String>,
    val consentUris: List<String> = emptyList(),
    val prompt: DeletePrompt? = null
)

internal interface LibraryMediaStore {
    suspend fun isMissing(uri: String): Boolean
    suspend fun deleteAll(uris: List<String>, approved: Boolean): BatchDeleteResult
}

internal interface MediaDeleteBackend {
    val supportsBatchDeleteRequest: Boolean
    fun delete(uri: String): Int
    fun isMissing(uri: String): Boolean
    fun isRecoverable(error: SecurityException): Boolean
    fun recoverablePrompt(error: SecurityException): DeletePrompt
    fun createBatchDeletePrompt(uris: List<String>): DeletePrompt
    fun logFailure(error: Throwable)
}

internal fun deleteMediaUris(
    backend: MediaDeleteBackend,
    uris: List<String>,
    approved: Boolean
): BatchDeleteResult {
    val uniqueUris = uris.distinct()
    if (uniqueUris.isEmpty()) return BatchDeleteResult(emptySet(), emptySet())
    // createDeleteRequest performs the deletion. Android 10 only grants permission to retry.
    if (approved && backend.supportsBatchDeleteRequest) {
        return BatchDeleteResult(deletedUris = uniqueUris.toSet(), failedUris = emptySet())
    }
    val deleted = mutableSetOf<String>()
    val failed = mutableSetOf<String>()
    val blocked = mutableListOf<Pair<String, SecurityException>>()
    for (uri in uniqueUris) {
        try {
            if (backend.delete(uri) > 0 || backend.isMissing(uri)) deleted += uri else failed += uri
        } catch (error: SecurityException) {
            // MediaProvider.delete() throws a plain SecurityException on Android 10+ when a row
            // was already removed outside this app (e.g. from another gallery), because ownership
            // cannot be verified for a nonexistent row. Only ask for OS consent when the error is
            // recoverable or the item is still visible to this app.
            if (!backend.isRecoverable(error) && backend.isMissing(uri)) {
                deleted += uri
            } else if (approved) {
                backend.logFailure(error)
                failed += uri
            } else {
                blocked += uri to error
            }
        } catch (error: RuntimeException) {
            if (backend.isMissing(uri)) {
                deleted += uri
            } else {
                backend.logFailure(error)
                failed += uri
            }
        }
    }
    if (blocked.isEmpty()) return BatchDeleteResult(deleted, failed)
    if (backend.supportsBatchDeleteRequest) {
        val consentUris = blocked.map { it.first }
        return try {
            val prompt = backend.createBatchDeletePrompt(consentUris)
            BatchDeleteResult(deleted, failed, consentUris = consentUris, prompt = prompt)
        } catch (error: RuntimeException) {
            backend.logFailure(error)
            failed += consentUris
            BatchDeleteResult(deleted, failed)
        }
    }
    val (recoverable, nonRecoverable) = blocked.partition { backend.isRecoverable(it.second) }
    for ((uri, error) in nonRecoverable) {
        backend.logFailure(error)
        failed += uri
    }
    for ((uri, error) in recoverable) {
        try {
            val prompt = backend.recoverablePrompt(error)
            return BatchDeleteResult(deleted, failed, consentUris = listOf(uri), prompt = prompt)
        } catch (failure: RuntimeException) {
            backend.logFailure(failure)
            failed += uri
        }
    }
    return BatchDeleteResult(deleted, failed)
}

/**
 * Moves a finished download from its work directory into MediaStore, and deletes saved files.
 * A publish that dies at any step can run again.
 */
internal class Publisher(context: Context, private val repository: JobRepository) : LibraryMediaStore {
    private val resolver = context.contentResolver
    private val deleteBackend = object : MediaDeleteBackend {
        override val supportsBatchDeleteRequest: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        override fun delete(uri: String): Int = resolver.delete(Uri.parse(uri), null, null)

        override fun isMissing(uri: String): Boolean = isMissingSync(Uri.parse(uri))

        override fun isRecoverable(error: SecurityException): Boolean = error is RecoverableSecurityException

        override fun recoverablePrompt(error: SecurityException): DeletePrompt =
            SystemDeletePrompt((error as RecoverableSecurityException).userAction.actionIntent.intentSender)

        override fun createBatchDeletePrompt(uris: List<String>): DeletePrompt {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            return SystemDeletePrompt(MediaStore.createDeleteRequest(resolver, uris.map(Uri::parse)).intentSender)
        }

        override fun logFailure(error: Throwable) {
            Log.i("StreamDroplet", "saved file not deleted: ${error.javaClass.name}")
        }
    }

    fun requireOutput(workDir: File): File = checkNotNull(findOutput(workDir)) {
        "yt-dlp reported an output that is not a non-empty file in the work directory"
    }

    suspend fun publish(job: JobEntity, request: DownloadRequest, workDir: File, isRecovery: Boolean): PublishResult {
        val source = if (isRecovery) findOutput(workDir) else requireOutput(workDir)
        val existing = if (source == null) null else job.pendingUri?.let { readRow(Uri.parse(it)) }
        val step = publishStep(source?.length(), existing?.let { RowState(it.isPending, it.sizeBytes) })
        if (isRecovery) Log.i("StreamDroplet", "publish recovery job=${job.jobId} step=$step")
        if (source == null) {
            job.pendingUri?.let(::deleteRow)
            repository.requeueFromPublishing(job.jobId, job.attempt)
            return PublishResult.RequeuedMissingWork
        }

        if (job.pendingUri != null && existing == null) repository.setPendingUri(job.jobId, job.attempt, null)
        val row = if (step == PublishStep.COMMIT) {
            checkNotNull(existing)
        } else {
            val uri = existing?.uri ?: insertPending(job, request.output, source.name)
            copy(source, uri)
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            checkNotNull(readRow(uri)?.takeUnless { it.isPending }) { "MediaStore did not make the saved file visible" }
        }

        val published = PublishedFile(
            uri = row.uri.toString(),
            displayName = row.displayName ?: source.name,
            mimeType = row.mimeType ?: request.output.mimeType,
            sizeBytes = row.sizeBytes.takeIf { it > 0 } ?: source.length(),
            relativePath = (row.relativePath ?: insertedPath(row.uri, request.output)).trimEnd('/'),
            mediaKind = request.output.mediaKind,
            firstPlaylistItem = job.groupId != null && savedFirstPlaylistItem(workDir)
        )
        check(repository.commitSaved(job, published, Requests.formatLabel(request.output))) { "The job changed while its file was saved" }
        workDir.deleteRecursively()
        Log.i("StreamDroplet", "published job=${job.jobId} path=${published.relativePath}/${published.displayName} bytes=${published.sizeBytes}")
        return PublishResult.Saved(published)
    }

    /** True when the file was deleted or moved to the trash, or when this app lost access to it. */
    override suspend fun isMissing(uri: String): Boolean = withContext(Dispatchers.IO) {
        isMissingSync(Uri.parse(uri))
    }

    override suspend fun deleteAll(uris: List<String>, approved: Boolean): BatchDeleteResult = withContext(Dispatchers.IO) {
        deleteMediaUris(deleteBackend, uris, approved)
    }

    private fun isMissingSync(uri: Uri): Boolean = try {
        isGone(uri)
    } catch (_: SecurityException) {
        true
    } catch (error: RuntimeException) {
        Log.i("StreamDroplet", "saved file not checked: ${error.javaClass.name}")
        false
    }

    private fun isGone(uri: Uri): Boolean {
        // A query for one URI also returns a trashed file. Android 10 has no trash and rejects the column.
        val notTrashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "${MediaStore.MediaColumns.IS_TRASHED} = 0" else null
        return resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), notTrashed, null, null)?.use { !it.moveToFirst() } ?: false
    }

    private fun findOutput(workDir: File): File? {
        val listing = File(workDir, "outputs.txt").takeIf { it.isFile } ?: return null
        val path = listing.readLines().lastOrNull { it.isNotBlank() } ?: return null
        val work = workDir.canonicalPath + File.separator
        return File(path).canonicalFile.takeIf { it.path.startsWith(work) && it.isFile && it.length() > 0 }
    }

    private suspend fun insertPending(job: JobEntity, output: OutputChoice, displayName: String): Uri {
        fun values(relativePath: String) = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, output.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (output.mediaKind == MediaKind.VIDEO) put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
        }

        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val collection = when (output.mediaKind) {
            MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(volume)
            MediaKind.AUDIO -> MediaStore.Audio.Media.getContentUri(volume)
        }
        val inserted = try {
            resolver.insert(collection, values(output.relativePath))
        } catch (error: IllegalArgumentException) {
            // MediaStore throws this when the collection refuses the MIME type. Downloads takes any type.
            Log.i("StreamDroplet", "job=${job.jobId} type=${output.mimeType} refused, using MediaStore.Downloads: ${error.javaClass.name}")
            resolver.insert(MediaStore.Downloads.getContentUri(volume), values(SavedFolder.DOWNLOADS.relativePath))
        }
        val uri = checkNotNull(inserted) { "MediaStore did not create a row for the file" }
        check(repository.setPendingUri(job.jobId, job.attempt, uri.toString())) { "The job changed before its file was copied" }
        return uri
    }

    /** The folder insertPending asked for. Only a Downloads row has a URI such as content://media/external_primary/downloads/7. */
    private fun insertedPath(uri: Uri, output: OutputChoice): String =
        if (uri.pathSegments.getOrNull(1) == "downloads") SavedFolder.DOWNLOADS.relativePath else output.relativePath

    private suspend fun copy(source: File, uri: Uri) {
        val output = checkNotNull(resolver.openOutputStream(uri, "wt")) { "MediaStore did not open the file for writing" }
        val copied = output.use {
            source.inputStream().use { input ->
                val buffer = ByteArray(1 shl 20)
                var total = 0L
                while (true) {
                    // onTimeout cancels the runner, and a large file would otherwise keep copying past the grace period.
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    total += read
                }
                total
            }
        }
        check(copied == source.length()) { "Copied $copied of ${source.length()} bytes" }
    }

    private fun deleteRow(uri: String) {
        try {
            resolver.delete(Uri.parse(uri), null, null)
        } catch (error: RuntimeException) {
            // MediaStore drops pending rows after a week, so a failed delete must not block the new attempt.
            Log.i("StreamDroplet", "pending row not deleted: ${error.javaClass.name}")
        }
    }

    // MediaStore hides pending rows unless the query asks for them. The replacement for this call needs API 30, and minSdk is 29.
    @Suppress("DEPRECATION")
    private fun readRow(uri: Uri): Row? {
        val columns = arrayOf(
            MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.MIME_TYPE
        )
        return resolver.query(MediaStore.setIncludePending(uri), columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            Row(uri, cursor.getInt(0) == 1, cursor.getString(1), cursor.getLong(2), cursor.getString(3), cursor.getString(4))
        }
    }

    private class Row(
        val uri: Uri,
        val isPending: Boolean,
        val displayName: String?,
        val sizeBytes: Long,
        val relativePath: String?,
        val mimeType: String?
    )
}
