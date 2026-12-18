package dev.streamdroplet.ui.sheet

import android.Manifest
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.streamdroplet.R
import dev.streamdroplet.data.appSettings
import dev.streamdroplet.domain.Durations
import dev.streamdroplet.domain.Failure
import dev.streamdroplet.domain.NextAction
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.ParsedText
import dev.streamdroplet.domain.SourceRef
import dev.streamdroplet.queue.Notifications
import dev.streamdroplet.ui.common.ErrorMessages
import dev.streamdroplet.ui.common.FailureSource
import dev.streamdroplet.ui.common.LocalFailureActions
import dev.streamdroplet.ui.components.BannerTone
import dev.streamdroplet.ui.components.MonoPillBadge
import dev.streamdroplet.ui.components.PillTone
import dev.streamdroplet.ui.components.SdStatusBanner
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.components.ShimmerBlock
import dev.streamdroplet.ui.components.SourceHostPill
import dev.streamdroplet.ui.components.mediaFallback
import dev.streamdroplet.ui.components.shimmer
import dev.streamdroplet.ui.theme.StreamDropletTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
internal fun DownloadSheet(
    parsed: ParsedText,
    draft: DraftViewModel,
    onDismiss: () -> Unit,
    onAdded: () -> Unit,
    onOpenCollection: ((SourceRef) -> Unit)? = null
) {
    val single = parsed.links.singleOrNull()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var askingNotifications by remember { mutableStateOf(false) }
    fun hide(then: () -> Unit = {}) {
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            then()
            onDismiss()
        }
    }
    val proceed = { draft.download { hide(onAdded) } }
    val askForNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        askingNotifications = false
        proceed()
    }

    LaunchedEffect(single?.key) {
        if (single != null) draft.open(single, context.appSettings.first().downloads) else draft.close()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        dragHandle = { BottomSheetDefaults.DragHandle(color = MaterialTheme.colorScheme.outline) }
    ) {
        val state = single?.let { draft.state.takeIf { draft.key == single.key } ?: DraftState.Loading(preparingEngine = false) }
        Column(Modifier.semantics { testTagsAsResourceId = true }.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .animateContentSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (single != null && state != null) {
                val actions = LocalFailureActions.current
                Draft(
                    single,
                    state,
                    draft,
                    onCancel = { hide() },
                    onOpenCollection = onOpenCollection?.let { open -> { hide { open(single) } } },
                    onFailureAction = { action ->
                        when (actions.shown(action)) {
                            NextAction.RETRY, NextAction.CHOOSE_QUALITY -> draft.retry()
                            NextAction.NONE -> Unit
                            // The sheet stays open, so the draft checks the link again after the sign-in.
                            NextAction.SIGN_IN, NextAction.SIGN_IN_AGAIN -> actions.run(action, single.input)
                            else -> hide { actions.run(action, single.input) }
                        }
                    }
                )
            } else {
                Heading(R.string.sheet_download)
                Text(stringResource(R.string.share_no_link), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("sheet-message"))
            }
        }
        if (state is DraftState.Ready) {
            DownloadButton(enabled = state.streams != null) {
                if (askingNotifications) return@DownloadButton
                if (Notifications.needsNotificationPrompt(context)) {
                    askingNotifications = true
                    Notifications.markNotificationPrompted(context)
                    askForNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    proceed()
                }
            }
        }
        }
    }
}

@Composable
private fun DownloadButton(enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
        modifier = Modifier
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp)
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .testTag("download-button")
    ) {
        Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.sheet_download), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
    }
}

@Composable
private fun Heading(@StringRes text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
}

@Composable
private fun Draft(
    source: SourceRef,
    state: DraftState,
    draft: DraftViewModel,
    onCancel: () -> Unit,
    onOpenCollection: (() -> Unit)?,
    onFailureAction: (NextAction) -> Unit,
) {
    when (state) {
        is DraftState.Loading -> Loading(state.preparingEngine, onCancel)
        is DraftState.Ready -> {
            MediaHeader(state, source)
            OutputPicker(state, draft)
        }
        is DraftState.Collection -> SdSurfaceCard(Modifier.fillMaxWidth()) {
            val count = state.info.entries.size
            Text(state.info.title ?: source.input, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("sheet-title"))
            Text(
                text = pluralStringResource(R.plurals.sheet_items, count, count),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp).testTag("sheet-collection-count")
            )
            if (onOpenCollection != null) {
                FilledTonalButton(
                    onClick = onOpenCollection,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.padding(top = 12.dp).fillMaxWidth().heightIn(min = 48.dp).testTag("sheet-choose-items")
                ) {
                    Text(stringResource(R.string.playlist_review_choose))
                }
            }
        }
        is DraftState.Failed -> FailureNotice(state.failure, onFailureAction)
    }
}

@Composable
private fun FailureNotice(failure: Failure, onAction: (NextAction) -> Unit) {
    val action = LocalFailureActions.current.shown(failure.action)
    SdStatusBanner(
        stringResource(ErrorMessages.message(failure.kind, FailureSource.ANALYSIS)),
        BannerTone.Error,
        Modifier.testTag("sheet-error").semantics { liveRegion = LiveRegionMode.Polite }
    )
    ErrorMessages.label(action)?.let { label ->
        Button(
            onClick = { onAction(failure.action) },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sheet-error-action")
        ) {
            Text(stringResource(label))
        }
    }
}

@Composable
private fun Loading(preparingEngine: Boolean, onCancel: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        ShimmerBlock(124.dp, 70.dp, shape = RoundedCornerShape(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp)).shimmer())
            Box(Modifier.fillMaxWidth(0.55f).height(12.dp).clip(RoundedCornerShape(6.dp)).shimmer())
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.5.dp)
        Text(
            text = stringResource(if (preparingEngine) R.string.sheet_preparing_engine else R.string.sheet_checking),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).testTag("sheet-loading")
        )
    }
    FilledTonalButton(
        onClick = onCancel,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sheet-cancel")
    ) {
        Text(stringResource(R.string.sheet_cancel))
    }
}

@Composable
private fun MediaHeader(state: DraftState.Ready, source: SourceRef) {
    val info = state.info
    val kind = if (state.options.video.values.any { it.isNotEmpty() }) MediaKind.VIDEO else MediaKind.AUDIO
    val duration = info.durationSec?.let(Durations::label) ?: stringResource(R.string.sheet_length_unknown)
    val details = @Composable { modifier: Modifier ->
        Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SourceHostPill(info.webpageUrl ?: source.input)
            Text(
                text = info.title ?: source.input,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("sheet-title")
            )
            info.uploader?.let { uploader ->
                Text(
                    text = uploader,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("sheet-uploader")
                )
            }
        }
    }
    if (LocalDensity.current.fontScale >= 1.6f) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Thumbnail(info.thumbnailUrl, kind, duration, Modifier.fillMaxWidth())
            details(Modifier.fillMaxWidth())
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Thumbnail(info.thumbnailUrl, kind, duration, Modifier.width(124.dp))
            details(Modifier.weight(1f))
        }
    }
}

@Composable
private fun Thumbnail(url: String?, kind: MediaKind, duration: String, modifier: Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .aspectRatio(16f / 9f)
            .clip(shape)
            .background(mediaFallback(kind))
            .border(1.dp, StreamDropletTheme.colors.hairline, shape)
            .testTag("sheet-thumbnail"),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(if (kind == MediaKind.VIDEO) R.drawable.ic_video else R.drawable.ic_music_note),
            contentDescription = null,
            tint = StreamDropletTheme.colors.onOverlay.copy(alpha = 0.7f),
            modifier = Modifier.size(28.dp)
        )
        AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        MonoPillBadge(
            text = duration,
            tone = PillTone.Overlay,
            modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).testTag("sheet-duration")
        )
    }
}
