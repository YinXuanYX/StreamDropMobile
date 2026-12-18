package dev.streamdroplet.ui.downloads

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.streamdroplet.R
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.NextAction
import dev.streamdroplet.ui.common.FileActions
import dev.streamdroplet.ui.common.LocalFailureActions
import dev.streamdroplet.ui.components.CardEmphasis
import dev.streamdroplet.ui.components.EmptyBadge
import dev.streamdroplet.ui.components.SdEmptyStateCard
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.components.StageBadge
import dev.streamdroplet.ui.components.stageLabel
import dev.streamdroplet.ui.sheet.DownloadSheet
import dev.streamdroplet.ui.sheet.DraftViewModel
import dev.streamdroplet.ui.theme.StreamDropletTheme
import kotlinx.coroutines.launch

@Composable
internal fun DownloadsScreen(
    model: DownloadsViewModel,
    draft: DraftViewModel,
    onMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val added = stringResource(R.string.added_to_downloads)
    model.draft?.let { parsed ->
        DownloadSheet(
            parsed,
            draft,
            onDismiss = {
                model.onSheetDismiss()
                draft.close()
            },
            onAdded = { onMessage(added) }
        )
    }
    val rows = model.rows ?: return
    val groups by model.groups.collectAsState(initial = emptyMap())
    val collapsed = rememberSaveable { mutableStateListOf<String>() }
    if (rows.isEmpty()) {
        Box(modifier.verticalScroll(rememberScrollState()).padding(16.dp), contentAlignment = Alignment.Center) {
            SdEmptyStateCard(R.string.downloads_empty, tag = "downloads-empty", subtitle = R.string.downloads_empty_subtitle, badge = EmptyBadge.Download)
        }
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val missingMessage = stringResource(R.string.downloads_file_missing)
    val noAppMessage = stringResource(R.string.library_no_app)
    val alreadyQueued = stringResource(R.string.retry_already_queued)
    val actions = LocalFailureActions.current
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        downloadItems(rows, groups, collapsed) { row ->
            val active = row.showProgress
            val saved = row.stage == JobStage.SAVED
            SdSurfaceCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(if (active) 20.dp else 16.dp),
                emphasis = when {
                    active -> CardEmphasis.Hero
                    row.stage == JobStage.FAILED -> CardEmphasis.Error
                    else -> CardEmphasis.Rest
                },
                onClick = if (saved) {
                    {
                        scope.launch {
                            val target = model.openTarget(row)
                            if (target == null) {
                                onMessage(missingMessage)
                            } else if (!FileActions.open(context, target.uri, target.mimeType)) {
                                onMessage(noAppMessage)
                            }
                        }
                    }
                } else {
                    null
                },
                contentPadding = PaddingValues(if (active) 14.dp else 12.dp)
            ) {
                val failure = row.failureKind
                fun retry() {
                    scope.launch { if (!model.retry(row)) onMessage(alreadyQueued) }
                }
                JobRowItem(
                    row = row,
                    // A saved card is clickable and already reads as one item; the others merge here.
                    modifier = if (saved) Modifier else Modifier.semantics(mergeDescendants = true) {},
                    onCancel = if (row.canCancel) ({ model.cancel(row) }) else null,
                    showSavedIndicator = saved,
                    menu = if (failure != null) ({ JobMenu(row.failureDetail) }) else null,
                    footer = when {
                        failure != null -> {
                            {
                                JobFailure(failure) { action ->
                                    when (actions.shown(action)) {
                                        NextAction.CHOOSE_QUALITY -> model.chooseQuality(row)
                                        NextAction.NONE -> Unit
                                        NextAction.RETRY -> retry()
                                        else -> actions.run(action, row.sourceUrl)
                                    }
                                }
                            }
                        }
                        row.stage == JobStage.CANCELED -> {
                            { RetryButton(::retry) }
                        }
                        else -> null
                    },
                )
            }
        }
    }
}

@Composable
internal fun JobRowItem(
    row: JobRow,
    modifier: Modifier = Modifier,
    barHeight: Dp = 6.dp,
    onCancel: (() -> Unit)? = null,
    showSavedIndicator: Boolean = false,
    menu: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    val stacked = LocalDensity.current.fontScale >= 1.6f
    val trailing: (@Composable () -> Unit)? = when {
        menu != null -> menu
        onCancel != null -> {
            {
                OutlinedIconButton(
                    onClick = onCancel,
                    border = BorderStroke(1.dp, StreamDropletTheme.colors.hairline),
                    colors = IconButtonDefaults.outlinedIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier.testTag("job-cancel"),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_clear),
                        contentDescription = stringResource(R.string.downloads_cancel),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        showSavedIndicator -> {
            {
                Icon(
                    painter = painterResource(R.drawable.ic_check_circle),
                    contentDescription = null,
                    tint = StreamDropletTheme.colors.success.text,
                    modifier = Modifier.padding(end = 4.dp).size(22.dp).testTag("job-saved-indicator"),
                )
            }
        }
        else -> null
    }

    Column(modifier.fillMaxWidth().testTag("job-row"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (stacked) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                JobThumb(row)
                Spacer(Modifier.weight(1f))
                trailing?.invoke()
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                JobTitle(row)
                JobStatus(row)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                JobThumb(row)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    JobTitle(row)
                    JobStatus(row)
                }
                trailing?.invoke()
            }
        }
        if (row.showProgress) {
            JobProgress(row.fraction, barHeight)
        }
        if (row.firstPlaylistItem && row.stage == JobStage.SAVED) {
            Text(
                stringResource(R.string.batch_first_item),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("job-first-playlist-item")
            )
        }
        if (row.metrics != null) {
            Text(
                text = row.metrics,
                style = StreamDropletTheme.mono.medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("job-metrics")
            )
        }
        footer?.invoke()
    }
}

@Composable
private fun JobThumb(row: JobRow) {
    Box(
        Modifier
            .size(88.dp, 50.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .testTag("job-thumb")
    ) {
        AsyncImage(model = row.thumbnailUrl, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
    }
}

@Composable
private fun JobTitle(row: JobRow) {
    Text(
        text = row.title,
        style = MaterialTheme.typography.titleSmall,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag("job-title")
    )
}

/** The badge shows the stage, so job-status shows only the format but still reads "<format> · <stage>". */
@Composable
private fun JobStatus(row: JobRow) {
    val stage = stageLabel(row.stage)
    val status = row.format?.let { stringResource(R.string.job_status, it, stage) } ?: stage
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically
    ) {
        if (row.format != null) {
            StageBadge(row.stage, Modifier.clearAndSetSemantics {})
        }
        Text(
            text = row.format ?: stage,
            style = StreamDropletTheme.mono.medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("job-status").clearAndSetSemantics { text = AnnotatedString(status) }
        )
    }
}

@Composable
private fun JobProgress(fraction: Float?, height: Dp) {
    val bar = Modifier.fillMaxWidth().height(height).testTag("job-progress")
    val track = MaterialTheme.colorScheme.surfaceContainerHigh
    if (fraction == null) {
        LinearProgressIndicator(bar, trackColor = track, strokeCap = StrokeCap.Round)
    } else {
        val shown by animateFloatAsState(fraction, label = "progress")
        LinearProgressIndicator(progress = { shown }, modifier = bar, trackColor = track, strokeCap = StrokeCap.Round, drawStopIndicator = {})
    }
}
