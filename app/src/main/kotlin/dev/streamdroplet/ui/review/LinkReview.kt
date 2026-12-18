package dev.streamdroplet.ui.review

import android.Manifest
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadDefaults
import dev.streamdroplet.domain.LinkReviewState
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.ParsedLine
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.domain.SourceKey
import dev.streamdroplet.domain.SourceKind
import dev.streamdroplet.domain.SourceRef
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import dev.streamdroplet.domain.mediaKind
import dev.streamdroplet.queue.Notifications
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.components.SegmentOption
import dev.streamdroplet.ui.components.SegmentedPillToggle
import dev.streamdroplet.ui.components.nameRes
import dev.streamdroplet.ui.theme.StreamDropletTheme
import java.util.UUID

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun LinkReview(
    state: LinkReviewState,
    review: ReviewViewModel,
    onBack: () -> Unit,
) {
    val active by review.activeKeys.collectAsState(initial = null)
    val pending = remember(state, active) { state.pending(active.orEmpty()).mapTo(mutableSetOf()) { it.source.key } }
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { review.proceed() }
    val count = state.sources.size
    val links = pluralStringResource(R.plurals.sheet_links, count, count)
    val otherCounts = listOf(
        R.plurals.sheet_repeats to state.repeats,
        R.plurals.sheet_not_links to state.notLinks,
        R.plurals.link_review_playlists to state.playlists,
    ).filter { (_, quantity) -> quantity > 0 }
        .map { (id, quantity) -> pluralStringResource(id, quantity, quantity) }
    val counts = (listOf(links) + otherCounts).joinToString(", ")

    Scaffold(
        modifier = Modifier.testTag("link-review").semantics { testTagsAsResourceId = true },
        topBar = { ReviewTopBar(stringResource(R.string.link_review_title), counts, onBack) },
        bottomBar = {
            ReviewBottomBar(pending.size, state.output, active != null, review.submission, LinkBarText) {
                val ask: (() -> Unit)? = if (Notifications.needsNotificationPrompt(context)) {
                    {
                        Notifications.markNotificationPrompted(context)
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                } else null
                review.confirm(active.orEmpty(), ask)
            }
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).safeDrawingPadding()) {
            val minHeightForPinnedPicker = 260.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val outputPicker: @Composable () -> Unit = {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(vertical = 4.dp)) {
                    ReviewOutputPicker(state.output, state.defaults, review::select)
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("review-rows"),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (maxHeight >= minHeightForPinnedPicker) {
                    stickyHeader(key = "review-output") { outputPicker() }
                } else {
                    item(key = "review-output") { outputPicker() }
                }
                itemsIndexed(state.rows, key = { index, row ->
                    if (row is ParsedLine.Link) row.source.key.value else "skipped:$index"
                }) { _, row ->
                    when (row) {
                        is ParsedLine.Link -> if (row.source.kind == SourceKind.COLLECTION) {
                            SkippedCard(stringResource(R.string.link_review_playlist), "review-playlist")
                        } else {
                            LinkCard(row.source, row.source.key !in pending, review::remove)
                        }
                        is ParsedLine.Duplicate -> SkippedCard(
                            stringResource(R.string.link_review_repeat, row.firstLine),
                            "review-repeat",
                        )
                        is ParsedLine.NotALink -> SkippedCard(
                            stringResource(R.string.link_review_not_a_link),
                            "review-not-link",
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReviewTopBar(title: String, counts: String, onBack: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth()
            .background(scheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .heightIn(min = 64.dp)
            .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp).testTag("review-back")) {
            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.navigate_up), tint = scheme.onBackground)
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = scheme.onBackground,
                modifier = Modifier.testTag("review-title").semantics { heading() },
            )
            Text(
                text = counts,
                modifier = Modifier.testTag("sheet-counts"),
                color = scheme.onSurfaceVariant,
                style = StreamDropletTheme.mono.small,
            )
        }
    }
}

internal data class ReviewBarText(@StringRes val add: Int, @StringRes val insertFailed: Int, @StringRes val startFailed: Int)

private val LinkBarText = ReviewBarText(R.string.batch_add, R.string.batch_enqueue_failed, R.string.batch_start_failed)

@Composable
internal fun ReviewBottomBar(
    count: Int,
    output: OutputChoice,
    loaded: Boolean,
    submission: Submission,
    text: ReviewBarText,
    onAdd: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val retryStart = submission == Submission.StartFailed
    val error = when (submission) {
        Submission.InsertFailed -> stringResource(text.insertFailed)
        Submission.StartFailed -> stringResource(text.startFailed)
        else -> null
    }
    val canAdd = loaded && count > 0 && (submission == Submission.Ready || submission == Submission.InsertFailed)
    Column(Modifier.fillMaxWidth().background(scheme.surfaceContainer)) {
        HorizontalDivider(thickness = 1.dp, color = StreamDropletTheme.colors.hairline)
        Column(
            modifier = Modifier.fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .navigationBarsPadding()
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = error ?: Requests.formatLabel(output),
                modifier = Modifier.testTag("review-selection").then(
                    if (error != null) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
                ),
                style = StreamDropletTheme.mono.medium,
                color = if (error != null) scheme.error else scheme.onSurface,
            )
            Button(
                onClick = onAdd,
                enabled = canAdd || retryStart,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("review-add"),
            ) {
                val label = if (retryStart) stringResource(R.string.batch_start) else stringResource(text.add, count)
                Text(label, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

internal fun SourceKey.reviewAddress(): Pair<String, String> {
    if (value.startsWith("youtube:")) return "youtube.com" to "/watch?v=${value.removePrefix("youtube:")}"
    val address = value.substringAfter("://").substringBefore('?')
    val authority = address.substringBefore('/')
    return authority.substringAfterLast('@') to address.removePrefix(authority)
}

@Composable
private fun LinkCard(source: SourceRef, active: Boolean, onRemove: (SourceKey) -> Unit) {
    val (host, path) = remember(source.key) { source.key.reviewAddress() }
    val tagId = remember(source.key) { UUID.nameUUIDFromBytes(source.key.value.toByteArray()).toString() }
    val removeLabel = stringResource(R.string.link_review_remove, host + path)
    val scheme = MaterialTheme.colorScheme
    SdSurfaceCard(
        modifier = Modifier.fillMaxWidth().testTag("review-link-$tagId"),
        contentPadding = PaddingValues(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}.padding(vertical = 4.dp)) {
                Text(host, style = StreamDropletTheme.mono.medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (active) {
                    Text(
                        stringResource(R.string.batch_already_active),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.primary,
                        modifier = Modifier.testTag("review-already-active")
                    )
                }
                if (path.isNotEmpty()) {
                    Text(
                        text = path,
                        color = scheme.onSurfaceVariant,
                        style = StreamDropletTheme.mono.small,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = { onRemove(source.key) }, modifier = Modifier.size(48.dp).testTag("review-remove-$tagId")) {
                Icon(
                    painterResource(R.drawable.ic_clear),
                    contentDescription = removeLabel,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun SkippedCard(label: String, tag: String) {
    SdSurfaceCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
        Text(
            text = label,
            modifier = Modifier.testTag(tag),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
internal fun ReviewOutputPicker(output: OutputChoice, defaults: DownloadDefaults, onOutput: (OutputChoice) -> Unit) {
    SdSurfaceCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SegmentedPillToggle(
                options = listOf(
                    SegmentOption(MediaKind.VIDEO, stringResource(R.string.mode_video), R.drawable.ic_video, "mode-video"),
                    SegmentOption(MediaKind.AUDIO, stringResource(R.string.mode_audio), R.drawable.ic_headphones, "mode-audio"),
                ),
                selected = output.mediaKind,
                onSelect = { kind ->
                    if (kind != output.mediaKind) onOutput(defaults.reviewChoice(kind))
                },
            )
            when (output) {
                is OutputChoice.Video -> {
                    ReviewMenu(
                        title = stringResource(R.string.format_label),
                        tag = "format-menu",
                        value = output.container,
                        options = VideoContainer.entries,
                        label = { stringResource(it.nameRes) },
                        optionTag = { "format-${it.ext}" },
                        onSelect = { onOutput(output.copy(container = it)) },
                    )
                    ReviewMenu(
                        title = stringResource(R.string.link_review_quality),
                        tag = "quality-menu",
                        value = output.quality,
                        options = VideoQuality.entries,
                        label = { quality ->
                            quality.tier?.let { stringResource(R.string.link_review_resolution, it) }
                                ?: stringResource(R.string.link_review_best)
                        },
                        optionTag = { "quality-${it.tier ?: "best"}" },
                        onSelect = { onOutput(output.copy(quality = it)) },
                    )
                }
                is OutputChoice.Audio -> {
                    ReviewMenu(
                        title = stringResource(R.string.format_label),
                        tag = "format-menu",
                        value = output.format,
                        options = AudioFormat.entries,
                        label = { stringResource(it.nameRes) },
                        optionTag = { "format-${it.ext}" },
                        onSelect = { onOutput(OutputChoice.Audio(it, it.reviewBitrates.last())) },
                    )
                    val bitrates = output.format.reviewBitrates
                    if (bitrates.size > 1) {
                        ReviewMenu(
                            title = stringResource(R.string.link_review_bitrate),
                            tag = "bitrate-menu",
                            value = output.bitrateKbps,
                            options = bitrates,
                            label = { bitrate ->
                                bitrate?.let { stringResource(R.string.audio_kbps, it) }
                                    ?: stringResource(R.string.audio_original)
                            },
                            optionTag = { "bitrate-${it ?: "original"}" },
                            onSelect = { onOutput(output.copy(bitrateKbps = it)) },
                        )
                    }
                }
            }
        }
    }
}

private val AudioFormat.reviewBitrates: List<Int?>
    get() = when (this) {
        AudioFormat.MP3 -> listOf(128, 192, 256, 320)
        AudioFormat.M4A -> listOf(null, 128, 192, 256)
        AudioFormat.OPUS, AudioFormat.FLAC, AudioFormat.WAV -> listOf(null)
    }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun <T> ReviewMenu(
    title: String,
    tag: String,
    value: T,
    options: List<T>,
    label: @Composable (T) -> String,
    optionTag: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        Row(
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .semantics(mergeDescendants = true) {}
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(scheme.surfaceContainerHigh)
                .border(1.dp, StreamDropletTheme.colors.hairline, shape)
                .testTag(tag)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, Modifier.weight(1f), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            Text(label(value), color = scheme.onSurface, style = StreamDropletTheme.mono.badge)
            Icon(
                painterResource(R.drawable.ic_chevron_down),
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.semantics { testTagsAsResourceId = true },
        ) {
            options.forEach { option ->
                val chosen = option == value
                DropdownMenuItem(
                    text = { Text(label(option)) },
                    onClick = {
                        expanded = false
                        if (!chosen) onSelect(option)
                    },
                    trailingIcon = if (chosen) {
                        { Icon(painterResource(R.drawable.ic_check), contentDescription = null) }
                    } else null,
                    modifier = Modifier.testTag(optionTag(option)).semantics { selected = chosen },
                )
            }
        }
    }
}
