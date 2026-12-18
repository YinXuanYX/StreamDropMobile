package dev.streamdroplet.ui.review

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.streamdroplet.data.GroupKind
import dev.streamdroplet.domain.Analysis
import dev.streamdroplet.domain.CollectionInfo
import dev.streamdroplet.domain.DownloadDefaults
import dev.streamdroplet.domain.LinkReviewState
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.ParsedText
import dev.streamdroplet.domain.PlaylistReviewState
import dev.streamdroplet.domain.PlaylistRow
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.domain.SourceKey
import dev.streamdroplet.domain.SourceRef
import dev.streamdroplet.queue.GroupItem
import dev.streamdroplet.queue.GroupSpec
import dev.streamdroplet.queue.JobLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

internal sealed interface Submission {
    data object Ready : Submission
    data class AwaitingPermission(val group: GroupSpec, val items: List<GroupItem>) : Submission
    data object Adding : Submission
    data object Added : Submission
    data object InsertFailed : Submission
    data object StartFailed : Submission
}

internal sealed interface Review {
    data class Links(val state: LinkReviewState) : Review

    /** Opened playlists, outermost first. A nested playlist pushes a page and Back pops it. */
    data class Playlist(val pages: List<PlaylistPage>) : Review {
        val top: PlaylistPage get() = pages.last()
    }
}

internal sealed interface PlaylistPage {
    val source: SourceRef

    data class Loading(override val source: SourceRef) : PlaylistPage
    data class Failed(override val source: SourceRef) : PlaylistPage
    data class Loaded(val state: PlaylistReviewState, val more: More = More.Idle) : PlaylistPage {
        override val source: SourceRef get() = state.source
    }

    enum class More { Idle, Loading, Failed }
}

internal class ReviewViewModel(
    val activeKeys: Flow<Set<String>>,
    private val enqueue: suspend (GroupSpec, List<GroupItem>) -> Unit,
    private val startDownloads: () -> Unit,
    private val analyze: suspend (SourceRef) -> Analysis,
    private val defaults: suspend () -> DownloadDefaults,
    private val readWindow: suspend (SourceRef, IntRange) -> CollectionInfo
) : ViewModel() {
    var screen by mutableStateOf<Review?>(null)
        private set
    var submission by mutableStateOf<Submission>(Submission.Ready)
        private set

    /** Changes whenever the visible review is replaced, so late results for an older one are dropped. */
    private var generation = 0
    private var fetch: Job? = null

    /** The saved preferences, read once per opened review and shared by its nested playlists. */
    private var snapshot: Deferred<DownloadDefaults>? = null

    // Nothing is edited or confirmed before the snapshot is in the review, so it never overwrites a choice.
    private val editable
        get() = snapshot?.isCompleted == true && (submission == Submission.Ready || submission == Submission.InsertFailed)

    /** Several links open Link review. One link opens Playlist review. */
    fun open(parsed: ParsedText) {
        close()
        screen = if (parsed.needsReview) {
            Review.Links(LinkReviewState(parsed))
        } else {
            Review.Playlist(listOf(PlaylistPage.Loading(parsed.links.singleOrNull() ?: return)))
        }
        snapshot = viewModelScope.async {
            val saved = readDefaults()
            (screen as? Review.Links)?.let { screen = Review.Links(LinkReviewState(parsed, saved)) }
            saved
        }
        if (screen is Review.Playlist) fetchTop()
    }

    private suspend fun readDefaults(): DownloadDefaults = try {
        defaults()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        DownloadDefaults()
    }

    fun remove(key: SourceKey) = updateLinks { it.remove(key) }

    fun select(output: OutputChoice) {
        updateLinks { it.copy(output = output) }
        updatePlaylist { it.copy(output = output) }
    }

    fun toggle(index: Int) = updatePlaylist { it.toggle(index) }

    fun toggleAll() = updatePlaylist { it.toggleAll() }

    fun openNested(row: PlaylistRow.Nested) {
        val playlist = screen as? Review.Playlist ?: return
        if (!editable || playlist.top !is PlaylistPage.Loaded) return
        replace(Review.Playlist(playlist.pages.map(::settled) + PlaylistPage.Loading(row.source)))
        fetchTop()
    }

    /** Leaves a nested playlist for its parent. Returns false at the outermost review, which the caller closes. */
    fun pop(): Boolean {
        val playlist = screen as? Review.Playlist ?: return false
        if (playlist.pages.size < 2) return false
        replace(Review.Playlist(playlist.pages.dropLast(1).map(::settled)))
        return true
    }

    fun retry() {
        val playlist = screen as? Review.Playlist ?: return
        val failed = playlist.top as? PlaylistPage.Failed ?: return
        screen = Review.Playlist(playlist.pages.dropLast(1) + PlaylistPage.Loading(failed.source))
        fetchTop()
    }

    fun loadMore() {
        val page = (screen as? Review.Playlist)?.top as? PlaylistPage.Loaded ?: return
        if (!editable || page.more == PlaylistPage.More.Loading) return
        val window = page.state.nextWindow ?: return
        val source = page.source
        setTop(page.copy(more = PlaylistPage.More.Loading))
        val started = generation
        fetch = viewModelScope.launch {
            val next = try {
                readWindow(source, window)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            val current = (screen as? Review.Playlist)?.top as? PlaylistPage.Loaded ?: return@launch
            if (generation != started) return@launch
            setTop(
                if (next == null) current.copy(more = PlaylistPage.More.Failed)
                else PlaylistPage.Loaded(current.state.append(next))
            )
        }
    }

    fun confirm(active: Set<String>, askPermission: (() -> Unit)?) {
        if (submission == Submission.StartFailed) return start(generation)
        if (!editable) return
        val (group, items) = pending(active) ?: return
        if (items.isEmpty()) return
        submission = Submission.AwaitingPermission(group, items)
        if (askPermission == null) proceed() else askPermission()
    }

    fun proceed() {
        val pending = submission as? Submission.AwaitingPermission ?: return
        val started = generation
        submission = Submission.Adding
        viewModelScope.launch {
            try {
                enqueue(pending.group, pending.items)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (generation == started) submission = Submission.InsertFailed
                return@launch
            }
            start(started)
        }
    }

    private fun start(started: Int) {
        val result = try {
            startDownloads()
            Submission.Added
        } catch (_: RuntimeException) {
            Submission.StartFailed
        }
        if (generation == started) submission = result
    }

    fun close() {
        snapshot?.cancel()
        snapshot = null
        replace(null)
    }

    private fun pending(active: Set<String>): Pair<GroupSpec, List<GroupItem>>? = when (val review = screen) {
        is Review.Links -> GroupSpec(GroupKind.BATCH) to review.state.pending(active).map(::GroupItem)
        is Review.Playlist -> (review.top as? PlaylistPage.Loaded)?.state?.let { state ->
            val items = state.selectedItems.map { GroupItem(state.request(it), JobLabel(it.title, null, it.thumbnailUrl, it.durationSec)) }
            GroupSpec(GroupKind.PLAYLIST, state.title, state.source.input) to items.filterNot { Requests.activeKey(it.request) in active }
        }
        null -> null
    }

    private fun fetchTop() {
        val source = (screen as? Review.Playlist)?.top?.source ?: return
        val saved = snapshot ?: return
        val started = generation
        fetch = viewModelScope.launch {
            val page = try {
                when (val analysis = analyze(source)) {
                    is Analysis.Collection -> PlaylistPage.Loaded(PlaylistReviewState.of(source, analysis.info, saved.await()))
                    is Analysis.Item -> PlaylistPage.Failed(source)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                PlaylistPage.Failed(source)
            }
            if (generation == started) setTop(page)
        }
    }

    private fun replace(review: Review?) {
        fetch?.cancel()
        fetch = null
        generation++
        screen = review
        submission = Submission.Ready
    }

    // A canceled Load more leaves its page ready to try again.
    private fun settled(page: PlaylistPage): PlaylistPage =
        if (page is PlaylistPage.Loaded && page.more == PlaylistPage.More.Loading) page.copy(more = PlaylistPage.More.Idle) else page

    private fun setTop(page: PlaylistPage) {
        val playlist = screen as? Review.Playlist ?: return
        screen = Review.Playlist(playlist.pages.dropLast(1) + page)
    }

    private inline fun updateLinks(transform: (LinkReviewState) -> LinkReviewState) {
        val links = screen as? Review.Links ?: return
        if (editable) screen = Review.Links(transform(links.state))
    }

    private inline fun updatePlaylist(transform: (PlaylistReviewState) -> PlaylistReviewState) {
        val page = (screen as? Review.Playlist)?.top as? PlaylistPage.Loaded ?: return
        if (editable) setTop(page.copy(state = transform(page.state)))
    }
}
