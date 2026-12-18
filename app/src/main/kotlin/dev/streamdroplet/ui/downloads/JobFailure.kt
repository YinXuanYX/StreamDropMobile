package dev.streamdroplet.ui.downloads

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.Failures
import dev.streamdroplet.domain.NextAction
import dev.streamdroplet.ui.common.ErrorMessages
import dev.streamdroplet.ui.common.FailureSource
import dev.streamdroplet.ui.common.LocalFailureActions
import dev.streamdroplet.ui.theme.StreamDropletTheme

/** The failure sentence under a failed row, its recovery action, and Retry. */
@Composable
internal fun JobFailure(kind: FailureKind, onAction: (NextAction) -> Unit) {
    val actions = LocalFailureActions.current
    val action = Failures.action(kind, actions.signedIn)
    val shown = actions.shown(action)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(ErrorMessages.message(kind, FailureSource.DOWNLOAD)),
            style = MaterialTheme.typography.bodyMedium,
            color = StreamDropletTheme.colors.error.text,
            modifier = Modifier.testTag("job-error")
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (shown != NextAction.RETRY && shown != NextAction.NONE) {
                ErrorMessages.label(shown)?.let { label ->
                    Button(
                        onClick = { onAction(action) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("job-action")
                    ) { Text(stringResource(label)) }
                }
            }
            // A failed job can always run again. Retry on a permanent failure fails again with the same text.
            RetryButton { onAction(NextAction.RETRY) }
        }
    }
}

@Composable
internal fun RetryButton(onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.heightIn(min = 48.dp).testTag("job-retry")
    ) { Text(stringResource(R.string.action_retry)) }
}

/** The row menu of a failed job. Its only item opens the redacted engine output. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun JobMenu(detail: String?) {
    var open by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("job-menu")) {
            Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.job_menu), tint = scheme.onSurfaceVariant)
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
            DropdownMenuItem(
                text = { Text(stringResource(R.string.job_details)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_info), contentDescription = null) },
                onClick = {
                    open = false
                    showDetails = true
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("job-details")
            )
        }
    }
    if (showDetails) DetailsDialog(detail, onDismiss = { showDetails = false })
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DetailsDialog(detail: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val appName = stringResource(R.string.app_name)
    var copied by remember { mutableStateOf(false) }
    val log = detail?.takeIf { it.isNotBlank() }
    val shape = RoundedCornerShape(12.dp)
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        title = { Text(stringResource(R.string.details_title)) },
        text = {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, shape)
                    .border(1.dp, StreamDropletTheme.colors.hairline, shape)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp)
            ) {
                Text(
                    text = log ?: stringResource(R.string.details_empty),
                    style = StreamDropletTheme.mono.medium,
                    modifier = Modifier.testTag("details-log")
                )
            }
        },
        confirmButton = {
            if (log != null) {
                TextButton(
                    onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText(appName, log))
                        copied = true
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("details-copy")
                ) { Text(stringResource(if (copied) R.string.details_copied else R.string.details_copy)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("details-close")) {
                Text(stringResource(R.string.details_close))
            }
        }
    )
}
