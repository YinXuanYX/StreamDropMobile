package dev.streamdroplet.ui.downloads

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.data.GroupEntity
import dev.streamdroplet.data.GroupKind
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.ui.theme.StreamDropletTheme

internal fun LazyListScope.downloadItems(
    rows: List<JobRow>,
    groups: Map<String, GroupEntity>,
    collapsed: MutableList<String>,
    content: @Composable LazyItemScope.(JobRow) -> Unit
) {
    val sections = rows.groupBy { it.groupId ?: it.jobId }
    for ((id, members) in sections) {
        if (members.first().groupId != null) {
            val expanded = id !in collapsed
            item(key = "group-$id") {
                GroupHeader(groups[id], members.count { it.stage == JobStage.SAVED }, members.size, expanded) {
                    if (expanded) collapsed.add(id) else collapsed.remove(id)
                }
            }
            if (!expanded) continue
        }
        items(members.sortedBy { it.queueOrder }, key = { it.jobId }, itemContent = content)
    }
}

@Composable
private fun GroupHeader(group: GroupEntity?, saved: Int, total: Int, expanded: Boolean, toggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = toggle,
        modifier = Modifier.fillMaxWidth().testTag("download-group"),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, scheme.outlineVariant)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(painterResource(R.drawable.ic_folder), contentDescription = null)
                Column(Modifier.weight(1f)) {
                    val fallback = if (group?.kind == GroupKind.PLAYLIST) R.string.playlist_group_title else R.string.batch_title
                    Text(group?.title ?: stringResource(fallback), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.batch_saved, saved, total),
                        style = StreamDropletTheme.mono.badge,
                        modifier = Modifier.testTag("download-group-count")
                    )
                }
                Icon(
                    painterResource(if (expanded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right),
                    contentDescription = stringResource(if (expanded) R.string.batch_collapse else R.string.batch_expand)
                )
            }
            LinearProgressIndicator(
                progress = { saved.toFloat() / total },
                modifier = Modifier.fillMaxWidth().height(4.dp),
                drawStopIndicator = {}
            )
        }
    }
}
