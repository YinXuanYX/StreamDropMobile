package dev.streamdroplet.ui.library

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.streamdroplet.R
import dev.streamdroplet.domain.Durations
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.SavedFolder
import dev.streamdroplet.ui.components.CardEmphasis
import dev.streamdroplet.ui.components.MonoPillBadge
import dev.streamdroplet.ui.components.PillTone
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.components.mediaFallback
import dev.streamdroplet.ui.theme.StreamDropletTheme

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LibraryRowCard(
    row: LibraryRow,
    isMissing: Boolean,
    isSelected: Boolean,
    isSelecting: Boolean,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onDownloadAgain: () -> Unit,
    onLongClick: () -> Unit,
    onToggleSelect: () -> Unit
) {
    val stacked = LocalDensity.current.fontScale >= 1.6f
    val haptics = LocalHapticFeedback.current
    val selectLabel = stringResource(R.string.library_select)
    val trailing: @Composable () -> Unit = if (isSelecting) {
        { Checkbox(checked = isSelected, onCheckedChange = null, modifier = Modifier.size(48.dp).testTag("library-checkbox")) }
    } else {
        { RowMenu(onShare = onShare.takeUnless { isMissing }, onDelete = onDelete) }
    }
    val interaction = if (isSelecting) {
        Modifier.fillMaxWidth()
            .toggleable(value = isSelected, role = Role.Checkbox, onValueChange = { onToggleSelect() })
            .testTag("library-row")
    } else {
        Modifier.fillMaxWidth()
            .combinedClickable(
                onClick = if (isMissing) ({}) else onOpen,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                },
                onLongClickLabel = selectLabel
            )
            .testTag("library-row")
    }
    SdSurfaceCard(
        modifier = Modifier.fillMaxWidth(),
        emphasis = if (isSelecting && isSelected) CardEmphasis.Selected else CardEmphasis.Rest,
        contentPadding = PaddingValues(0.dp)
    ) {
        Column(interaction.padding(12.dp)) {
            if (stacked) {
                Row {
                    Artwork(row, isMissing, width = 160.dp)
                    Spacer(Modifier.weight(1f))
                    trailing()
                }
                Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Titles(row)
                    Meta(row, isMissing, isSelecting, onDownloadAgain)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Artwork(row, isMissing, width = 96.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row {
                            Titles(row, Modifier.weight(1f))
                            trailing()
                        }
                        Meta(row, isMissing, isSelecting, onDownloadAgain)
                    }
                }
            }
        }
    }
}

@Composable
private fun Titles(row: LibraryRow, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = row.title,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("library-title")
        )
        row.uploader?.let { uploader ->
            Text(
                text = uploader,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun Meta(row: LibraryRow, isMissing: Boolean, isSelecting: Boolean, onDownloadAgain: () -> Unit) {
    MonoPillBadge(row.metaText(), Modifier.testTag("library-meta"))
    if (isMissing) MissingActions(showDownloadAgain = !isSelecting, onDownloadAgain = onDownloadAgain)
}

@Composable
private fun MissingActions(showDownloadAgain: Boolean, onDownloadAgain: () -> Unit) {
    val warning = StreamDropletTheme.colors.warning
    val pill = RoundedCornerShape(50)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.library_missing),
            style = MaterialTheme.typography.labelMedium,
            color = warning.text,
            modifier = Modifier
                .testTag("library-missing")
                .clip(pill)
                .background(warning.bg)
                .border(1.dp, warning.border, pill)
                .padding(horizontal = 10.dp, vertical = 4.dp)
        )
        if (showDownloadAgain) {
            FilledTonalButton(
                onClick = onDownloadAgain,
                contentPadding = PaddingValues(horizontal = 16.dp),
                modifier = Modifier.heightIn(min = 48.dp).testTag("library-download-again")
            ) {
                Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.library_download_again))
            }
        }
    }
}

@Composable
private fun Artwork(row: LibraryRow, isMissing: Boolean, width: Dp) {
    val video = row.kind == MediaKind.VIDEO
    val shape = RoundedCornerShape(if (video) 10.dp else 12.dp)
    Box(
        modifier = Modifier
            .width(if (video) width else width * 7 / 12)
            .aspectRatio(if (video) 16f / 9f else 1f)
            .alpha(if (isMissing) 0.4f else 1f)
            .clip(shape)
            .background(mediaFallback(row.kind))
            .testTag("library-thumb"),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(if (video) R.drawable.ic_video else R.drawable.ic_music_note),
            contentDescription = null,
            tint = StreamDropletTheme.colors.onOverlay.copy(alpha = 0.7f),
            modifier = Modifier.size(22.dp)
        )
        AsyncImage(model = row.thumbnailUrl, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        if (video) {
            row.durationSec?.let { seconds ->
                MonoPillBadge(Durations.label(seconds), Modifier.align(Alignment.BottomEnd).padding(3.dp), tone = PillTone.Overlay)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RowMenu(onShare: (() -> Unit)?, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val danger = StreamDropletTheme.colors.error.text
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("library-menu")) {
            Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.library_more), tint = scheme.onSurfaceVariant)
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(14.dp),
            containerColor = scheme.surfaceContainerHigh,
            tonalElevation = 0.dp,
            border = BorderStroke(1.dp, StreamDropletTheme.colors.hairline),
            modifier = Modifier.semantics { testTagsAsResourceId = true }
        ) {
            if (onShare != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.library_share)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_share), contentDescription = null) },
                    onClick = {
                        open = false
                        onShare()
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("library-share")
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_delete)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
                colors = MenuDefaults.itemColors(textColor = danger, leadingIconColor = danger),
                onClick = {
                    open = false
                    onDelete()
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("library-delete")
            )
        }
    }
}

@Composable
internal fun LibraryRow.metaText(): String = "$formatLabel · $sizeLabel · ${stringResource(folder.label)}"

private val SavedFolder.label: Int
    @StringRes get() = when (this) {
        SavedFolder.MOVIES -> R.string.folder_movies
        SavedFolder.MUSIC -> R.string.folder_music
        SavedFolder.DOWNLOADS -> R.string.folder_downloads
    }
