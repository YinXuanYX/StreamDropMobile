package dev.streamdroplet.ui.home

import android.content.ClipboardManager
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.streamdroplet.R
import dev.streamdroplet.data.SavedFileEntity
import dev.streamdroplet.domain.Durations
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.SavedFolder
import dev.streamdroplet.domain.Sizes
import dev.streamdroplet.domain.libraryDisplayTitle
import dev.streamdroplet.domain.savedFolderForPath
import dev.streamdroplet.ui.common.FileActions
import dev.streamdroplet.ui.components.CardEmphasis
import dev.streamdroplet.ui.components.MonoPillBadge
import dev.streamdroplet.ui.components.PillTone
import dev.streamdroplet.ui.components.SdEmptyStateCard
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.components.SourceHostPill
import dev.streamdroplet.ui.components.mediaFallback
import dev.streamdroplet.ui.downloads.JobRow
import dev.streamdroplet.ui.downloads.JobRowItem
import dev.streamdroplet.ui.sheet.DownloadSheet
import dev.streamdroplet.ui.sheet.DraftViewModel
import dev.streamdroplet.ui.theme.StreamDropletTheme

@Composable
internal fun HomeScreen(
    model: HomeViewModel,
    draft: DraftViewModel,
    active: JobRow?,
    onAdded: () -> Unit,
    onMessage: (String) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenLibrary: () -> Unit,
    modifier: Modifier = Modifier
) {
    val recentItems by model.recent.collectAsState(initial = emptyList())
    val stacked = LocalDensity.current.fontScale >= 1.6f

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        IntakeHeroCard(model, stacked)
        if (active != null) {
            ActiveTransferCard(active, onOpenDownloads)
        }
        if (recentItems.isNotEmpty()) {
            RecentDownloads(recentItems, stacked, onSeeAll = onOpenLibrary, onMessage = onMessage)
        }
        if (active == null && recentItems.isEmpty()) {
            SdEmptyStateCard(R.string.home_empty, tag = "home-empty", subtitle = R.string.home_empty_subtitle)
        }
    }

    model.draft?.let { parsed ->
        DownloadSheet(
            parsed,
            draft,
            onDismiss = {
                model.onSheetDismiss()
                draft.close()
            },
            onAdded = onAdded,
            onOpenCollection = model::openCollection
        )
    }
}

@Composable
private fun IntakeHeroCard(model: HomeViewModel, stacked: Boolean) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    SdSurfaceCard(shape = RoundedCornerShape(24.dp), emphasis = CardEmphasis.Hero, contentPadding = PaddingValues(16.dp)) {
        LinkField(model.text, model::onTextChange, model::onClear)
        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = StreamDropletTheme.colors.hairline)
        model.message?.let { message ->
            Text(
                text = stringResource(message.text),
                style = MaterialTheme.typography.bodyMedium,
                color = StreamDropletTheme.colors.error.text,
                modifier = Modifier
                    .padding(bottom = 12.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("home-message")
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            maxItemsInEachRow = if (stacked) 1 else 2
        ) {
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    val clip = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                    Log.i("StreamDroplet", "clipboard read chars=${clip?.length ?: 0}")
                    model.onPasted(clip)
                },
                colors = ButtonDefaults.outlinedButtonColors(containerColor = scheme.surfaceContainerHigh, contentColor = scheme.onSurface),
                border = BorderStroke(1.dp, scheme.outline),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("paste-button")
            ) {
                Icon(painterResource(R.drawable.ic_paste), contentDescription = null, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.home_paste), Modifier.padding(start = 8.dp))
            }
            Button(
                onClick = model::onContinue,
                enabled = model.text.isNotBlank(),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("continue-button")
            ) {
                Text(stringResource(R.string.home_continue), Modifier.padding(end = 8.dp))
                Icon(painterResource(R.drawable.ic_arrow_forward), contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun LinkField(text: String, onChange: (String) -> Unit, onClear: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge
    Row(verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value = text,
            onValueChange = onChange,
            textStyle = style.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri
            ),
            maxLines = 5,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("link-field"),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (text.isEmpty()) {
                        Text(stringResource(R.string.home_link_placeholder), style = style, color = scheme.onSurfaceVariant)
                    }
                    field()
                }
            }
        )
        if (text.isNotEmpty()) {
            IconButton(onClick = onClear, modifier = Modifier.testTag("clear-link")) {
                Icon(painterResource(R.drawable.ic_clear), stringResource(R.string.home_clear), tint = scheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ActiveTransferCard(row: JobRow, onOpen: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(18.dp),
        color = scheme.primaryContainer.copy(alpha = 0.35f),
        contentColor = scheme.onSurface,
        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth().testTag("home-active-card")
    ) {
        JobRowItem(row, Modifier.padding(12.dp), barHeight = 4.dp)
    }
}

@Composable
private fun RecentDownloads(items: List<SavedFileEntity>, stacked: Boolean, onSeeAll: () -> Unit, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val noApp = stringResource(R.string.library_no_app)
    val cards: @Composable (Modifier) -> Unit = { width ->
        items.forEach { file ->
            RecentCard(file, width) {
                if (!FileActions.open(context, file.uri, file.mimeType)) onMessage(noApp)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.home_recent_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() }
                    .testTag("home-recent-heading")
            )
            TextButton(onClick = onSeeAll, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.home_see_all))
            }
        }
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { cards(Modifier.fillMaxWidth()) }
        } else {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()).height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) { cards(Modifier.width(188.dp).fillMaxHeight()) }
        }
    }
}

@Composable
private fun RecentCard(file: SavedFileEntity, modifier: Modifier, onOpen: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val folder = savedFolderForPath(file.relativePath)
    SdSurfaceCard(modifier = modifier.testTag("home-recent-row"), onClick = onOpen, contentPadding = PaddingValues(8.dp)) {
        RecentArtwork(file)
        Column(Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = libraryDisplayTitle(file.title, file.displayName),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("home-recent-title")
            )
            file.uploader?.let { uploader ->
                Text(uploader, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                text = "${file.formatLabel} · ${Sizes.label(file.sizeBytes)} · ${stringResource(folder.label)}",
                style = StreamDropletTheme.mono.medium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp).testTag("home-recent-meta")
            )
        }
    }
}

@Composable
private fun RecentArtwork(file: SavedFileEntity) {
    val icon = if (file.mediaKind == MediaKind.VIDEO) R.drawable.ic_video else R.drawable.ic_music_note
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(14.dp))
            .background(mediaFallback(file.mediaKind))
            .testTag("home-recent-thumb"),
        contentAlignment = Alignment.Center
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = StreamDropletTheme.colors.onOverlay, modifier = Modifier.size(32.dp))
        AsyncImage(model = file.thumbnailUrl, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        file.durationSec?.let { seconds ->
            MonoPillBadge(Durations.label(seconds), Modifier.align(Alignment.BottomStart).padding(6.dp), PillTone.Overlay)
        }
        SourceHostPill(file.sourceUrl, Modifier.align(Alignment.BottomEnd).padding(6.dp), PillTone.Overlay)
    }
}

private val SavedFolder.label: Int
    @StringRes get() = when (this) {
        SavedFolder.MOVIES -> R.string.folder_movies
        SavedFolder.MUSIC -> R.string.folder_music
        SavedFolder.DOWNLOADS -> R.string.folder_downloads
    }
