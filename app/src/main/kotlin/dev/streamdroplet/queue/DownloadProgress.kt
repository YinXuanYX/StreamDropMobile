package dev.streamdroplet.queue

import dev.streamdroplet.domain.TransferProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal object DownloadProgress {
    private val _active = MutableStateFlow<Map<String, TransferProgress>>(emptyMap())
    val active: StateFlow<Map<String, TransferProgress>> = _active.asStateFlow()

    fun update(jobId: String, progress: TransferProgress) = _active.update { it + (jobId to progress) }

    fun clear(jobId: String) = _active.update { it - jobId }
}
