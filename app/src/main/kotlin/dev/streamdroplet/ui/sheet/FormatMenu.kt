package dev.streamdroplet.ui.sheet

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.Recommendation
import dev.streamdroplet.domain.RecommendationReason
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.ui.components.nameRes
import dev.streamdroplet.ui.theme.StreamDropletTheme

private class FormatItem(
    @StringRes val name: Int,
    val tag: String,
    val available: Boolean,
    val recommended: Boolean,
    val select: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
internal fun FormatMenu(state: DraftState.Ready, recommendation: Recommendation?, draft: DraftViewModel) {
    var expanded by remember { mutableStateOf(false) }
    val (current, items) = when (val choice = state.choice) {
        is OutputChoice.Video -> {
            val recommended = (recommendation?.choice as? OutputChoice.Video)?.container
            choice.container.nameRes to VideoContainer.entries.map { container ->
                FormatItem(
                    name = container.nameRes,
                    tag = "format-" + container.ext,
                    available = state.options.video[container].orEmpty().isNotEmpty(),
                    recommended = container == recommended
                ) {
                    draft.selectContainer(container)
                }
            }
        }
        is OutputChoice.Audio -> {
            val recommended = (recommendation?.choice as? OutputChoice.Audio)?.format
            choice.format.nameRes to AudioFormat.entries.map { format ->
                FormatItem(
                    name = format.nameRes,
                    tag = "format-" + format.ext,
                    available = state.options.audio[format].orEmpty().isNotEmpty(),
                    recommended = format == recommended
                ) {
                    draft.selectAudioFormat(format)
                }
            }
        }
    }
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, label = "format-chevron")

    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        Row(
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .semantics(mergeDescendants = true) {}
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(shape)
                .background(scheme.surfaceContainerHigh)
                .border(1.dp, scheme.outline, shape)
                .testTag("format-menu")
                .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.format_label),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringResource(current),
                style = StreamDropletTheme.mono.badge,
                color = scheme.onPrimaryContainer,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(scheme.primaryContainer)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
            Icon(
                painter = painterResource(R.drawable.ic_chevron_down),
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.rotate(chevron)
            )
        }
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = RoundedCornerShape(16.dp),
            containerColor = scheme.surfaceContainerHigh,
            tonalElevation = 0.dp,
            border = BorderStroke(1.dp, StreamDropletTheme.colors.hairline),
            modifier = Modifier.semantics { testTagsAsResourceId = true }
        ) {
            val unavailable = MenuDefaults.itemColors(textColor = scheme.onSurface.copy(alpha = 0.38f))
            items.forEach { item ->
                DropdownMenuItem(
                    text = { Text(stringResource(item.name), style = StreamDropletTheme.mono.badge) },
                    trailingIcon = if (item.recommended) {
                        { RecommendedPill() }
                    } else null,
                    onClick = {
                        item.select()
                        expanded = false
                    },
                    colors = if (item.available) MenuDefaults.itemColors() else unavailable,
                    modifier = Modifier
                        .testTag(item.tag)
                        .then(if (item.available) Modifier else Modifier.semantics { disabled() })
                )
            }
        }
    }
}

@Composable
internal fun RecommendationBanner(state: DraftState.Ready, recommendation: Recommendation, onUse: (OutputChoice) -> Unit) {
    val active = state.choice == recommendation.choice
    val scheme = MaterialTheme.colorScheme
    val accent = StreamDropletTheme.colors.success
    val shape = RoundedCornerShape(14.dp)
    val content = if (active) accent.text else scheme.onSurfaceVariant
    val text = @Composable { modifier: Modifier ->
        Text(
            text = if (active) {
                stringResource(R.string.recommended_line, stringResource(recommendation.reason.labelRes))
            } else {
                stringResource(R.string.recommended_switch, recommendationLabel(state, recommendation.choice))
            },
            style = MaterialTheme.typography.bodyMedium,
            color = content,
            modifier = modifier.testTag("recommendation-text")
        )
    }
    val icon = @Composable {
        Icon(
            painter = painterResource(if (active) R.drawable.ic_check_circle else R.drawable.ic_info),
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(18.dp)
        )
    }
    val use = @Composable {
        FilledTonalButton(
            onClick = { onUse(recommendation.choice) },
            contentPadding = PaddingValues(horizontal = 16.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("use-recommended")
        ) {
            Text(stringResource(R.string.recommended_use))
        }
    }
    val frame = Modifier
        .fillMaxWidth()
        .clip(shape)
        .background(if (active) accent.bg else scheme.surfaceContainerHigh)
        .border(1.dp, if (active) accent.border else StreamDropletTheme.colors.hairline, shape)
        .testTag("recommendation-banner")
        .padding(start = 12.dp, end = if (active) 12.dp else 6.dp, top = 6.dp, bottom = 6.dp)
    if (!active && LocalDensity.current.fontScale >= 1.6f) {
        Column(frame, horizontalAlignment = Alignment.End) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                icon()
                text(Modifier.weight(1f).padding(vertical = 8.dp))
            }
            use()
        }
    } else {
        Row(frame.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            icon()
            text(Modifier.weight(1f))
            if (!active) use()
        }
    }
}

private fun recommendationLabel(state: DraftState.Ready, choice: OutputChoice): String = when (choice) {
    is OutputChoice.Audio -> if (state.audioOption(choice)?.copiedKbps != null) {
        "${choice.format.name} · Original"
    } else {
        Requests.formatLabel(choice)
    }
    is OutputChoice.Video -> Requests.formatLabel(choice)
}

private val RecommendationReason.labelRes: Int
    @StringRes get() = when (this) {
        RecommendationReason.BEST_VIDEO_COMPATIBLE -> R.string.recommend_video_compatible
        RecommendationReason.BEST_VIDEO_NATIVE -> R.string.recommend_video_native
        RecommendationReason.AUDIO_LOSSLESS -> R.string.recommend_audio_lossless
        RecommendationReason.AUDIO_ORIGINAL -> R.string.recommend_audio_original
        RecommendationReason.AUDIO_HIGH_BITRATE -> R.string.recommend_audio_high_bitrate
    }
