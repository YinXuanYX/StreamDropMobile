package dev.streamdroplet.ui.review

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.streamdroplet.R
import dev.streamdroplet.domain.Durations
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.PlaylistReviewState
import dev.streamdroplet.domain.PlaylistRow
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.queue.Notifications
import dev.streamdroplet.ui.components.BannerTone
import dev.streamdroplet.ui.components.CardEmphasis
import dev.streamdroplet.ui.components.MonoPillBadge
import dev.streamdroplet.ui.components.PillTone
import dev.streamdroplet.ui.components.SdStatusBanner
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.components.mediaFallback
import dev.streamdroplet.ui.theme.StreamDropletTheme

private val PlaylistBarText = ReviewBarText(
    R.string.playlist_review_download,
    R.string.playlist_review_enqueue_failed,
    R.string.playlist_review_start_failed,
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PlaylistReview(page: PlaylistPage, review: ReviewViewModel, onBack: () -> Unit) {
    val active by review.activeKeys.collectAsState(initial = null)
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { review.proceed() }
    val loaded = page as? PlaylistPage.Loaded
    val counts = loaded?.let {
        val count = it.state.rows.size
        pluralStringResource(R.plurals.playlist_review_loaded, count, count)
    } ?: page.source.site?.value.orEmpty()

    Scaffold(
        modifier = Modifier.testTag("playlist-review").semantics { testTagsAsResourceId = true },
        topBar = { ReviewTopBar(stringResource(R.string.playlist_review_title), counts, onBack) },
        bottomBar = {
            if (loaded != null) {
                val pending = remember(loaded.state, active) { loaded.state.pending(active.orEmpty()).size }
                ReviewBottomBar(pending, loaded.state.output, active != null, review.submission, PlaylistBarText) {
                    val ask: (() -> Unit)? = if (Notifications.needsNotificationPrompt(context)) {
                        {
                            Notifications.markNotificationPrompted(context)
                            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    } else null
                    review.confirm(active.orEmpty(), ask)
                }
            }
        },
    ) { padding ->
        val content = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).safeDrawingPadding()
        when (page) {
            is PlaylistPage.Loading -> Column(content.padding(16.dp)) { Checking() }
            is PlaylistPage.Failed -> Column(content.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SdStatusBanner(stringResource(R.string.playlist_review_failed), BannerTone.Error, Modifier.testTag("playlist-error").semantics { liveRegion = LiveRegionMode.Polite })
                FilledTonalButton(
                    onClick = review::retry,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("playlist-retry"),
                ) { Text(stringResource(R.string.playlist_review_retry)) }
            }
            is PlaylistPage.Loaded -> Entries(page, active, review, content)
        }
    }
}

@Composable
private fun Checking() {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.5.dp)
        Text(
            stringResource(R.string.sheet_checking),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("playlist-loading"),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Entries(page: PlaylistPage.Loaded, active: Set<String>?, review: ReviewViewModel, modifier: Modifier) {
    val state = page.state
    val activeIndexes = remember(state, active) {
        val keys = active.orEmpty()
        state.items.filter { Requests.activeKey(state.request(it)) in keys }.mapTo(mutableSetOf()) { it.index }
    }
    BoxWithConstraints(modifier) {
        val minHeightForPinnedPicker = 300.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val outputPicker: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(vertical = 4.dp)) {
                ReviewOutputPicker(state.output, state.defaults, review::select)
                Text(
                    stringResource(R.string.playlist_review_sizes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp).testTag("playlist-sizes"),
                )
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag("playlist-rows"),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "playlist-header") { Header(state) }
            if (maxHeight >= minHeightForPinnedPicker) {
                stickyHeader(key = "playlist-output") { outputPicker() }
            } else {
                item(key = "playlist-output") { outputPicker() }
            }
            if (state.rows.isEmpty()) {
                item(key = "playlist-empty") {
                    SdStatusBanner(stringResource(R.string.playlist_review_empty), BannerTone.Info, Modifier.testTag("playlist-empty"))
                }
            }
            if (state.items.isNotEmpty()) {
                item(key = "playlist-select-all") {
                    CheckRow(state.allSelected, Modifier.testTag("playlist-select-all"), review::toggleAll) {
                        Text(stringResource(R.string.playlist_review_select_all), style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
            items(state.rows, key = { it.index }) { row ->
                EntryRow(row, row.index in state.selected, row.index in activeIndexes, review)
            }
            if (state.hasMore) {
                item(key = "playlist-more") { More(page.more, review::loadMore) }
            }
        }
    }
}

@Composable
private fun Header(state: PlaylistReviewState) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        Text(
            state.title ?: state.source.input,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("playlist-title"),
        )
        state.uploader?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EntryRow(row: PlaylistRow, selected: Boolean, active: Boolean, review: ReviewViewModel) {
    val title = row.title ?: stringResource(R.string.playlist_review_untitled, row.index)
    when (row) {
        is PlaylistRow.Item -> CheckRow(selected, Modifier.testTag("playlist-item-${row.index}"), { review.toggle(row.index) }) {
            Entry(row.index, title, row.thumbnailUrl, row.durationSec) {
                if (active) {
                    Text(
                        stringResource(R.string.batch_already_active),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("playlist-already-active"),
                    )
                }
            }
        }
        is PlaylistRow.Nested -> SdSurfaceCard(
            modifier = Modifier.fillMaxWidth().testTag("playlist-nested-${row.index}"),
            onClick = { review.openNested(row) },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Entry(row.index, title, null, null, Modifier.weight(1f)) {}
                MonoPillBadge(stringResource(R.string.playlist_review_nested), tone = PillTone.Primary)
                Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, modifier = Modifier.size(20.dp))
            }
        }
        is PlaylistRow.Unavailable -> SdSurfaceCard(
            modifier = Modifier.fillMaxWidth().alpha(0.5f).semantics(mergeDescendants = true) {}.testTag("playlist-unavailable-${row.index}"),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Entry(row.index, title, null, null) {
                Text(
                    stringResource(R.string.playlist_review_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CheckRow(checked: Boolean, modifier: Modifier, onToggle: () -> Unit, content: @Composable () -> Unit) {
    SdSurfaceCard(
        modifier = modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() }),
        emphasis = if (checked) CardEmphasis.Selected else CardEmphasis.Rest,
        contentPadding = PaddingValues(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { content() }
            Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.size(48.dp))
        }
    }
}

@Composable
private fun Entry(
    index: Int,
    title: String,
    thumbnailUrl: String?,
    durationSec: Double?,
    modifier: Modifier = Modifier,
    extra: @Composable () -> Unit,
) {
    val number = @Composable {
        Text(index.toString().padStart(2, '0'), style = StreamDropletTheme.mono.small, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val hasThumbnail = thumbnailUrl != null || durationSec != null
    val details = @Composable { detailsModifier: Modifier ->
        Column(detailsModifier) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            extra()
        }
    }
    // At large font sizes the title moves under a wider thumbnail so the duration badge fits.
    if (hasThumbnail && LocalDensity.current.fontScale >= 1.6f) {
        Column(modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                number()
                Thumbnail(thumbnailUrl, durationSec, width = 160.dp)
            }
            details(Modifier.fillMaxWidth())
        }
    } else {
        Row(modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            number()
            if (hasThumbnail) Thumbnail(thumbnailUrl, durationSec, width = 80.dp)
            details(Modifier.weight(1f))
        }
    }
}

@Composable
private fun Thumbnail(url: String?, durationSec: Double?, width: Dp) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.width(width).aspectRatio(16f / 9f)
            .clip(shape)
            .background(mediaFallback(MediaKind.VIDEO))
            .border(1.dp, StreamDropletTheme.colors.hairline, shape)
    ) {
        AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        durationSec?.let {
            MonoPillBadge(Durations.label(it), tone = PillTone.Overlay, modifier = Modifier.align(Alignment.BottomEnd).padding(2.dp))
        }
    }
}

@Composable
private fun More(more: PlaylistPage.More, onLoad: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (more == PlaylistPage.More.Failed) {
            Text(
                stringResource(R.string.playlist_review_load_more_failed),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("playlist-more-error"),
            )
        }
        if (more == PlaylistPage.More.Loading) {
            CircularProgressIndicator(Modifier.size(24.dp).testTag("playlist-more-loading"), strokeWidth = 2.5.dp)
        } else {
            FilledTonalButton(
                onClick = onLoad,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("playlist-load-more"),
            ) { Text(stringResource(R.string.playlist_review_load_more)) }
        }
    }
}
