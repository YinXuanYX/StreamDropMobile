package dev.streamdroplet.ui.sheet

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.streamdroplet.domain.Analysis
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.AudioOption
import dev.streamdroplet.domain.CollectionInfo
import dev.streamdroplet.domain.DownloadDefaults
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.Failure
import dev.streamdroplet.domain.FormatSelector
import dev.streamdroplet.domain.MediaInfo
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.OutputOptions
import dev.streamdroplet.domain.SessionState
import dev.streamdroplet.domain.SizeEstimate
import dev.streamdroplet.domain.SourceKey
import dev.streamdroplet.domain.SourceRef
import dev.streamdroplet.domain.StreamPick
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoOption
import dev.streamdroplet.domain.VideoQuality
import dev.streamdroplet.domain.mediaKind
import dev.streamdroplet.engine.Engine
import dev.streamdroplet.engine.failureOf
import dev.streamdroplet.queue.JobRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface DraftState {
    data class Loading(val preparingEngine: Boolean) : DraftState
    data class Ready(
        val info: MediaInfo,
        val options: OutputOptions,
        val defaults: DownloadDefaults,
        val choice: OutputChoice = defaults.choice(options),
        val embedCover: Boolean = choice.mediaKind == MediaKind.AUDIO && defaults.embedCoverAudio
    ) : DraftState
    data class Collection(val info: CollectionInfo) : DraftState
    data class Failed(val failure: Failure) : DraftState
}

private fun DraftState.Ready.videoOption(choice: OutputChoice.Video): VideoOption? =
    options.video[choice.container].orEmpty().firstOrNull { it.quality == choice.quality }

internal fun DraftState.Ready.audioOption(choice: OutputChoice.Audio): AudioOption? =
    options.audio[choice.format].orEmpty().firstOrNull { it.bitrateKbps == choice.bitrateKbps }

internal val DraftState.Ready.streams: StreamPick?
    get() = when (val choice = choice) {
        is OutputChoice.Video -> videoOption(choice)?.pick
        is OutputChoice.Audio -> audioOption(choice)?.let { StreamPick(null, it.sourceId, false) }
    }

internal fun DraftState.Ready.request(source: SourceRef): DownloadRequest? {
    val pick = streams ?: return null
    val output = when (val selected = choice) {
        is OutputChoice.Video -> selected
        is OutputChoice.Audio -> audioOption(selected)?.copiedKbps?.let { selected.copy(bitrateKbps = it) } ?: selected
    }
    return DownloadRequest(source = source, output = output, streams = pick, embedCover = embedCover)
}

// An audio option's size is the converted file, not the bytes to download, and its one stream reports its own total.
private val DraftState.Ready.expectedBytes: Long?
    get() = when (val size = (choice as? OutputChoice.Video)?.let(::videoOption)?.size) {
        is SizeEstimate.Exact -> size.bytes
        is SizeEstimate.About -> size.bytes
        SizeEstimate.Unknown, null -> null
    }

internal class DraftViewModel(
    private val engine: Engine,
    private val jobs: JobRepository,
    private val sessions: Flow<SessionState>,
    private val startDownloads: () -> Unit
) : ViewModel() {
    var key by mutableStateOf<SourceKey?>(null)
        private set
    private var source: SourceRef? = null
    private var defaults: DownloadDefaults? = null
    var state by mutableStateOf<DraftState?>(null)
        private set
    private var job: Job? = null
    private var enqueue: Job? = null

    // The session revision the open draft was analyzed under. A sign-in or sign-out makes the analysis stale.
    private var analyzedRevision: Long? = null

    init {
        viewModelScope.launch {
            sessions.map { it.revision }.distinctUntilChanged().collect { revision ->
                val source = source ?: return@collect
                val defaults = defaults ?: return@collect
                if (enqueue == null && analyzedRevision != null && analyzedRevision != revision) analyze(source, defaults)
            }
        }
    }

    fun open(source: SourceRef, defaults: DownloadDefaults) {
        if (source.key == key && state !is DraftState.Failed) return
        analyze(source, defaults)
    }

    private fun analyze(source: SourceRef, defaults: DownloadDefaults) {
        job?.cancel()
        key = source.key
        this.source = source
        this.defaults = defaults
        analyzedRevision = null
        state = DraftState.Loading(preparingEngine = !engine.isInitialized)
        job = viewModelScope.launch {
            val session = sessions.first()
            analyzedRevision = session.revision
            val result = try {
                when (val analysis = engine.analyze(source.input)) {
                    is Analysis.Item -> withContext(Dispatchers.Default) {
                        DraftState.Ready(analysis.info, FormatSelector.options(analysis.info), defaults)
                    }
                    is Analysis.Collection -> DraftState.Collection(analysis.info)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                DraftState.Failed(engine.failureOf(error, signedIn = session is SessionState.SignedIn))
            }
            if (key == source.key) state = result
        }
    }

    /** Checks the same link again after a failure. */
    fun retry() {
        if (state !is DraftState.Failed) return
        open(source ?: return, defaults ?: return)
    }

    fun close() {
        job?.cancel()
        job = null
        key = null
        source = null
        defaults = null
        analyzedRevision = null
        state = null
        enqueue = null
    }

    fun download(onDone: () -> Unit) {
        val ready = state as? DraftState.Ready ?: return
        val source = source ?: return
        if (enqueue != null) return
        val request = ready.request(source) ?: return
        enqueue = viewModelScope.launch {
            jobs.enqueue(request, ready.info, ready.expectedBytes)
            startDownloads()
            onDone()
        }
    }

    fun selectKind(kind: MediaKind) = update { ready ->
        if (ready.choice.mediaKind == kind) return@update ready
        val choice = ready.defaults.choice(ready.options, kind)
        if (choice.mediaKind != kind) return@update ready
        ready.copy(choice = choice, embedCover = kind == MediaKind.AUDIO && ready.defaults.embedCoverAudio)
    }

    fun applyRecommendation(choice: OutputChoice) = update { ready ->
        ready.copy(choice = choice)
    }

    fun selectContainer(container: VideoContainer) = update { ready ->
        val choice = ready.choice as? OutputChoice.Video ?: return@update ready
        val options = ready.options.video[container].orEmpty()
        val quality = choice.quality.takeIf { quality -> options.any { it.quality == quality } }
            ?: FormatSelector.defaultQuality(options)
            ?: choice.quality
        ready.copy(choice = OutputChoice.Video(container, quality))
    }

    fun selectQuality(quality: VideoQuality) = update { ready ->
        val choice = ready.choice as? OutputChoice.Video ?: return@update ready
        ready.copy(choice = choice.copy(quality = quality))
    }

    fun selectAudioFormat(format: AudioFormat) = update { ready ->
        if (ready.choice !is OutputChoice.Audio) return@update ready
        val choice = ready.defaults.audio(ready.options, format) ?: return@update ready
        ready.copy(choice = choice)
    }

    fun selectBitrate(bitrateKbps: Int?) = update { ready ->
        val choice = ready.choice as? OutputChoice.Audio ?: return@update ready
        ready.copy(choice = choice.copy(bitrateKbps = bitrateKbps))
    }

    fun setEmbedCover(embed: Boolean) = update { it.copy(embedCover = embed) }

    private inline fun update(transform: (DraftState.Ready) -> DraftState.Ready) {
        val ready = state as? DraftState.Ready ?: return
        state = transform(ready)
    }
}
