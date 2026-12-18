package dev.streamdroplet.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.hostLabel
import dev.streamdroplet.ui.theme.StreamDropletTheme

enum class PillTone { Neutral, Primary, Success, Warning, Error, Overlay }

private data class PillColors(val fill: Color, val content: Color)

@Composable
private fun PillTone.colors(): PillColors {
    val scheme = MaterialTheme.colorScheme
    val brand = StreamDropletTheme.colors
    return when (this) {
        PillTone.Neutral -> PillColors(scheme.surfaceContainerHigh, scheme.onSurfaceVariant)
        PillTone.Primary -> PillColors(scheme.primaryContainer, scheme.onPrimaryContainer)
        PillTone.Success -> PillColors(brand.success.bg, brand.success.text)
        PillTone.Warning -> PillColors(brand.warning.bg, brand.warning.text)
        PillTone.Error -> PillColors(brand.error.bg, brand.error.text)
        PillTone.Overlay -> PillColors(brand.overlay, brand.onOverlay)
    }
}

private val PillShape = RoundedCornerShape(50)

@Composable
private fun Pill(text: String, tone: PillTone, style: TextStyle, modifier: Modifier) {
    val colors = tone.colors()
    Text(
        text = text,
        style = style,
        color = colors.content,
        modifier = modifier.clip(PillShape).background(colors.fill).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@Composable
fun MonoPillBadge(text: String, modifier: Modifier = Modifier, tone: PillTone = PillTone.Neutral) =
    Pill(text, tone, StreamDropletTheme.mono.medium, modifier)

@Composable
fun SourceHostPill(sourceUrl: String, modifier: Modifier = Modifier, tone: PillTone = PillTone.Neutral) {
    val label = hostLabel(sourceUrl) ?: return
    Pill(label, tone, MaterialTheme.typography.labelMedium, modifier)
}

/** With Wi-Fi only on, a waiting job waits for an unmetered network whether it is offline or on mobile data. */
@StringRes
internal fun JobStage.labelFor(wifiOnly: Boolean): Int =
    if (this == JobStage.WAITING_FOR_NETWORK && wifiOnly) R.string.stage_waiting_for_wifi else label

@Composable
internal fun stageLabel(stage: JobStage): String = stringResource(stage.labelFor(StreamDropletTheme.settings?.wifiOnly == true))

internal val JobStage.label: Int
    @StringRes get() = when (this) {
        JobStage.QUEUED -> R.string.stage_queued
        JobStage.WAITING_FOR_NETWORK -> R.string.stage_waiting_for_network
        JobStage.FETCHING -> R.string.stage_fetching
        JobStage.DOWNLOADING -> R.string.stage_downloading
        JobStage.PROCESSING -> R.string.stage_processing
        JobStage.PUBLISHING -> R.string.stage_publishing
        JobStage.CANCELING -> R.string.stage_canceling
        JobStage.SAVED -> R.string.stage_saved
        JobStage.FAILED -> R.string.stage_failed
        JobStage.CANCELED -> R.string.stage_canceled
    }

private val JobStage.tone: PillTone
    get() = when (this) {
        JobStage.FETCHING, JobStage.DOWNLOADING, JobStage.PROCESSING, JobStage.PUBLISHING -> PillTone.Primary
        JobStage.WAITING_FOR_NETWORK -> PillTone.Warning
        JobStage.SAVED -> PillTone.Success
        JobStage.FAILED -> PillTone.Error
        JobStage.QUEUED, JobStage.CANCELING, JobStage.CANCELED -> PillTone.Neutral
    }

@Composable
fun StageBadge(stage: JobStage, modifier: Modifier = Modifier) {
    val colors = stage.tone.colors()
    Row(
        modifier = modifier.clip(PillShape).background(colors.fill).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(colors.content))
        Text(stageLabel(stage), style = MaterialTheme.typography.labelMedium, color = colors.content)
    }
}
