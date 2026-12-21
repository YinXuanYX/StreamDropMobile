package dev.streamdroplet.ui.library

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.streamdroplet.R
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.Sizes
import dev.streamdroplet.storage.SystemDeletePrompt
import dev.streamdroplet.ui.common.FileActions
import dev.streamdroplet.ui.components.EmptyBadge
import dev.streamdroplet.ui.components.MonoPillBadge
import dev.streamdroplet.ui.components.SdEmptyStateCard
import dev.streamdroplet.ui.sheet.DownloadSheet
import dev.streamdroplet.ui.sheet.DraftViewModel
import dev.streamdroplet.ui.theme.StreamDropletTheme

@Composable
internal fun LibraryScreen(model: LibraryViewModel, draft: DraftViewModel, onMessage: (String) -> Unit, modifier: Modifier = Modifier) {
    DeleteFlow(model, onMessage)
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

    val results = model.results ?: return
    if (results.rows.isEmpty() && !results.isFiltered) {
        Box(modifier.verticalScroll(rememberScrollState()).padding(16.dp), contentAlignment = Alignment.Center) {
            SdEmptyStateCard(R.string.library_empty, tag = "library-empty", subtitle = R.string.library_empty_subtitle, badge = EmptyBadge.Folder)
        }
        return
    }
    Column(modifier) {
        LibraryFilters(model)
        if (results.rows.isEmpty()) {
            Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), contentAlignment = Alignment.Center) {
                SdEmptyStateCard(R.string.library_no_match, tag = "library-no-match", badge = EmptyBadge.Search)
            }
        } else {
            LibraryRows(results.rows, model, onMessage)
        }
    }
}

@Composable
private fun LibraryRows(rows: List<LibraryRow>, model: LibraryViewModel, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val noApp = stringResource(R.string.library_no_app)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(rows, key = { it.id }) { row ->
            LaunchedEffect(row.uri, lifecycle) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { model.checkFile(row) }
            }
            LibraryRowCard(
                row = row,
                isMissing = row.id in model.missing,
                isSelected = row.id in model.selectedIds,
                isSelecting = model.isSelecting,
                onOpen = { if (!FileActions.open(context, row.uri, row.mimeType)) onMessage(noApp) },
                onShare = { if (!FileActions.share(context, row.uri, row.mimeType, row.title)) onMessage(noApp) },
                onDelete = { model.askToDelete(row) },
                onDownloadAgain = { model.downloadAgain(row) },
                onLongClick = { model.startSelection(row) },
                onToggleSelect = { model.toggleSelection(row) }
            )
        }
    }
}

@Composable
private fun LibraryFilters(model: LibraryViewModel) {
    val focus = LocalFocusManager.current
    val scheme = MaterialTheme.colorScheme
    val hairline = StreamDropletTheme.colors.hairline
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = model.query,
            onValueChange = model::onQueryChange,
            placeholder = { Text(stringResource(R.string.library_search)) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
            trailingIcon = if (model.query.isEmpty()) null else {
                {
                    IconButton(onClick = { model.onQueryChange("") }, modifier = Modifier.testTag("library-search-clear")) {
                        Icon(painterResource(R.drawable.ic_clear), stringResource(R.string.home_clear))
                    }
                }
            },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            singleLine = true,
            shape = RoundedCornerShape(50),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = scheme.surfaceContainerHigh,
                unfocusedContainerColor = scheme.surfaceContainerHigh,
                focusedBorderColor = scheme.primary,
                unfocusedBorderColor = hairline
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("library-search")
        )
        FlowRow(
            modifier = Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            (listOf(null) + MediaKind.entries).forEach { kind ->
                val selected = model.kind == kind
                FilterChip(
                    selected = selected,
                    onClick = { model.onKindChange(kind) },
                    label = { Text(stringResource(kind.filterLabel)) },
                    leadingIcon = kind?.let { { Icon(painterResource(it.icon), contentDescription = null, modifier = Modifier.size(18.dp)) } },
                    shape = RoundedCornerShape(50),
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = scheme.surfaceContainerHigh,
                        labelColor = scheme.onSurfaceVariant,
                        iconColor = scheme.onSurfaceVariant,
                        selectedContainerColor = scheme.primaryContainer,
                        selectedLabelColor = scheme.onPrimaryContainer,
                        selectedLeadingIconColor = scheme.onPrimaryContainer
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = hairline,
                        selectedBorderColor = scheme.primary,
                        selectedBorderWidth = 1.dp
                    ),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("filter-" + (kind?.name?.lowercase() ?: "all"))
                )
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DeleteFlow(model: LibraryViewModel, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val failedSingle = stringResource(R.string.library_delete_failed)
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val count = (model.deletion as? Deletion.AwaitingConsent)?.consentRows?.size ?: 1
        model.onConsentResult(approved = result.resultCode == Activity.RESULT_OK)
        if (result.data?.hasExtra(ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true) {
            val message = if (count == 1) failedSingle else context.resources.getQuantityString(R.plurals.library_delete_many_failed, count, count)
            onMessage(message)
        }
    }
    val deletion = model.deletion
    val failedMessage = (deletion as? Deletion.Failed)?.let {
        if (it.count == 1) failedSingle else pluralStringResource(R.plurals.library_delete_many_failed, it.count, it.count)
    }
    LaunchedEffect(deletion) {
        when (deletion) {
            is Deletion.NeedsConsent -> {
                model.onConsentShown()
                val sender = (deletion.prompt as? SystemDeletePrompt)?.sender
                if (sender != null) {
                    try {
                        consent.launch(IntentSenderRequest.Builder(sender).build())
                    } catch (_: RuntimeException) {
                        model.onConsentLaunchFailed()
                    }
                } else {
                    model.onConsentResult(approved = false)
                }
            }
            is Deletion.Failed -> {
                model.onDeletionDismiss()
                onMessage(failedMessage ?: failedSingle)
            }
            else -> Unit
        }
    }

    if (deletion !is Deletion.Confirming) return
    val danger = StreamDropletTheme.colors.error.text
    val rows = deletion.rows
    AlertDialog(
        onDismissRequest = model::onDeletionDismiss,
        icon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null, tint = danger) },
        title = {
            val titleText = if (rows.size == 1) {
                stringResource(R.string.library_delete_title)
            } else {
                pluralStringResource(R.plurals.library_delete_many_title, rows.size, rows.size)
            }
            Text(titleText)
        },
        text = {
            if (rows.size == 1) {
                val row = rows.single()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = row.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("library-delete-name")
                    )
                    MonoPillBadge(row.metaText())
                }
            } else {
                val preview = rows.take(3)
                val remaining = rows.size - preview.size
                val totalBytes = rows.sumOf { it.sizeBytes }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.testTag("library-delete-name")
                    ) {
                        preview.forEach { row ->
                            Text(
                                text = row.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (remaining > 0) {
                            Text(
                                text = stringResource(R.string.library_delete_many_more, remaining),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    MonoPillBadge(pluralStringResource(R.plurals.library_delete_many_meta, rows.size, rows.size, Sizes.label(totalBytes)))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = model::confirmDelete,
                colors = ButtonDefaults.textButtonColors(contentColor = danger),
                modifier = Modifier.heightIn(min = 48.dp).testTag("library-delete-confirm")
            ) {
                Text(stringResource(R.string.library_delete_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = model::onDeletionDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("library-delete-cancel")) {
                Text(stringResource(R.string.library_delete_cancel))
            }
        },
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 0.dp,
        modifier = Modifier.semantics { testTagsAsResourceId = true }
    )
}

private val MediaKind?.filterLabel: Int
    @StringRes get() = when (this) {
        null -> R.string.library_filter_all
        MediaKind.VIDEO -> R.string.mode_video
        MediaKind.AUDIO -> R.string.mode_audio
    }

private val MediaKind.icon: Int
    @DrawableRes get() = when (this) {
        MediaKind.VIDEO -> R.drawable.ic_video
        MediaKind.AUDIO -> R.drawable.ic_headphones
    }
