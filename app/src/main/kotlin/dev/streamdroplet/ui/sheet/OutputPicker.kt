package dev.streamdroplet.ui.sheet

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.SizeEstimate
import dev.streamdroplet.domain.Sizes
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoOption
import dev.streamdroplet.domain.mediaKind
import dev.streamdroplet.ui.components.BannerTone
import dev.streamdroplet.ui.components.MonoPillBadge
import dev.streamdroplet.ui.components.SdSelectableRowCard
import dev.streamdroplet.ui.components.SdStatusBanner
import dev.streamdroplet.ui.components.SegmentOption
import dev.streamdroplet.ui.components.SegmentedPillToggle
import dev.streamdroplet.ui.theme.StreamDropletTheme

@Composable
internal fun OutputPicker(state: DraftState.Ready, draft: DraftViewModel) {
    val choice = state.choice
    val recommendation = when (choice) {
        is OutputChoice.Video -> state.options.recommendedVideo
        is OutputChoice.Audio -> state.options.recommendedAudio
    }

    SegmentedPillToggle(
        options = listOf(
            SegmentOption(MediaKind.VIDEO, stringResource(R.string.mode_video), R.drawable.ic_video, "mode-video", state.options.video.values.any { it.isNotEmpty() }),
            SegmentOption(MediaKind.AUDIO, stringResource(R.string.mode_audio), R.drawable.ic_headphones, "mode-audio", state.options.audio.isNotEmpty()),
        ),
        selected = choice.mediaKind,
        onSelect = draft::selectKind
    )
    recommendation?.let { RecommendationBanner(state, it, draft::applyRecommendation) }
    FormatMenu(state, recommendation, draft)
    when (choice) {
        is OutputChoice.Video -> VideoChoices(state, choice, draft)
        is OutputChoice.Audio -> AudioChoices(state, choice)
    }
    MoreOptions(state, draft)
}

@Composable
private fun VideoChoices(state: DraftState.Ready, choice: OutputChoice.Video, draft: DraftViewModel) {
    val options = state.options.video[choice.container].orEmpty()
    val webm = choice.container == VideoContainer.WEBM
    if (options.isEmpty()) {
        if (webm) Note(R.string.webm_unavailable, "webm-unavailable")
        return
    }
    val recommended = state.options.recommendedVideo?.choice as? OutputChoice.Video
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            QualityRow(
                option = option,
                selected = option.quality == choice.quality,
                recommended = recommended?.container == choice.container && recommended.quality == option.quality,
                onClick = { draft.selectQuality(option.quality) }
            )
        }
    }
    if (webm) Note(R.string.cover_note_webm, "cover-note")
}

@Composable
private fun QualityRow(option: VideoOption, selected: Boolean, recommended: Boolean, onClick: () -> Unit) {
    val size = sizeText(option.size)
    val line = stringResource(R.string.option_line, option.label, size)
    val stacked = LocalDensity.current.fontScale >= 1.6f
    val sizeLabel = @Composable {
        Text(size, style = StreamDropletTheme.mono.large, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SdSelectableRowCard(selected, onClick, Modifier.testTag("quality-" + (option.quality.tier?.toString() ?: "best"))) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.clearAndSetSemantics { text = AnnotatedString(line) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(option.heading, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold))
                        if (option.codec.isNotEmpty()) MonoPillBadge(option.codec)
                    }
                    option.note?.let { note ->
                        Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (stacked) sizeLabel()
                }
                if (!stacked) sizeLabel()
            }
            if (recommended) {
                val label = stringResource(R.string.recommended_badge)
                RecommendedPill(Modifier.clearAndSetSemantics {
                    testTag = "recommended-badge"
                    contentDescription = label
                })
            }
        }
    }
}

@Composable
internal fun RecommendedPill(modifier: Modifier = Modifier) {
    val accent = StreamDropletTheme.colors.success
    val shape = RoundedCornerShape(50)
    Text(
        text = stringResource(R.string.recommended_badge),
        style = MaterialTheme.typography.labelMedium,
        color = accent.text,
        modifier = modifier
            .clip(shape)
            .background(accent.bg)
            .border(1.dp, accent.border, shape)
            .padding(horizontal = 8.dp, vertical = 2.dp)
    )
}

@Composable
private fun AudioChoices(state: DraftState.Ready, choice: OutputChoice.Audio) {
    val lossless = choice.format == AudioFormat.FLAC || choice.format == AudioFormat.WAV
    state.audioOption(choice)?.let { option ->
        val bitrate = option.bitrateKbps
        val copied = option.copiedKbps
        val quality = when {
            copied != null -> stringResource(R.string.audio_source_kbps, copied)
            bitrate != null -> stringResource(R.string.audio_kbps, bitrate)
            lossless -> stringResource(R.string.audio_lossless)
            else -> stringResource(R.string.audio_original)
        }
        AudioSummary(quality, sizeText(option.size))
    }
    if (lossless) {
        val trueLossless = state.options.hasLosslessAudioSource
        Note(
            text = if (trueLossless) R.string.lossless_note_true else R.string.lossless_note_lossy,
            tag = "lossless-note",
            tone = if (trueLossless) BannerTone.Info else BannerTone.Warning
        )
    }
    if (choice.format == AudioFormat.WAV) Note(R.string.cover_note_wav, "cover-note")
}

@Composable
private fun AudioSummary(quality: String, size: String) {
    val line = stringResource(R.string.option_line, quality, size)
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(shape)
            .background(scheme.surfaceContainerHigh)
            .border(1.dp, StreamDropletTheme.colors.hairline, shape)
            .clearAndSetSemantics {
                testTag = "audio-summary"
                text = AnnotatedString(line)
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(painterResource(R.drawable.ic_headphones), contentDescription = null, tint = scheme.primary, modifier = Modifier.size(20.dp))
        Text(quality, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
        Text(size, style = StreamDropletTheme.mono.large, color = scheme.onSurfaceVariant)
    }
}

@Composable
private fun MoreOptions(state: DraftState.Ready, draft: DraftViewModel) {
    var open by rememberSaveable { mutableStateOf(false) }
    val chevron by animateFloatAsState(if (open) 180f else 0f, label = "more-options-chevron")
    val scheme = MaterialTheme.colorScheme
    val openState = stringResource(if (open) R.string.state_expanded else R.string.state_collapsed)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button) { open = !open }
            .semantics { stateDescription = openState }
            .testTag("more-options")
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.more_options), style = MaterialTheme.typography.labelLarge, color = scheme.primary, modifier = Modifier.weight(1f))
        Icon(painterResource(R.drawable.ic_chevron_down), contentDescription = null, tint = scheme.primary, modifier = Modifier.rotate(chevron))
    }
    AnimatedVisibility(visible = open, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        val reveal = remember { BringIntoViewRequester() }
        val shown = transition.currentState == EnterExitState.Visible && transition.targetState == EnterExitState.Visible
        LaunchedEffect(shown) { if (shown) reveal.bringIntoView() }
        Column(Modifier.bringIntoViewRequester(reveal), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CoverSwitch(state, draft)
            Bitrates(state, draft)
        }
    }
}

@Composable
private fun CoverSwitch(state: DraftState.Ready, draft: DraftViewModel) {
    val supported = when (val choice = state.choice) {
        is OutputChoice.Video -> choice.container.holdsCover
        is OutputChoice.Audio -> choice.format.holdsCover
    }
    val checked = state.embedCover && supported
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, StreamDropletTheme.colors.hairline, shape)
            .toggleable(value = checked, enabled = supported, role = Role.Switch, onValueChange = draft::setEmbedCover)
            .testTag("cover-switch")
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.embed_cover),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (supported) 1f else 0.38f),
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = null, enabled = supported)
    }
}

@Composable
private fun Bitrates(state: DraftState.Ready, draft: DraftViewModel) {
    val choice = state.choice as? OutputChoice.Audio ?: return
    if (choice.format != AudioFormat.MP3 && choice.format != AudioFormat.M4A) return
    if (state.audioOption(choice)?.copiedKbps != null) return
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        state.options.audio[choice.format].orEmpty().forEach { option ->
            val bitrate = option.bitrateKbps
            SdSelectableRowCard(
                selected = bitrate == choice.bitrateKbps,
                onClick = { draft.selectBitrate(bitrate) },
                modifier = Modifier.testTag("bitrate-" + (bitrate?.toString() ?: "original"))
            ) {
                Text(
                    text = if (bitrate != null) stringResource(R.string.audio_kbps, bitrate) else stringResource(R.string.bitrate_original),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun Note(@StringRes text: Int, tag: String, tone: BannerTone = BannerTone.Warning) {
    SdStatusBanner(stringResource(text), tone, Modifier.testTag(tag))
}

@Composable
private fun sizeText(size: SizeEstimate): String = when (size) {
    is SizeEstimate.Exact -> Sizes.label(size.bytes)
    is SizeEstimate.About -> stringResource(R.string.size_about, Sizes.label(size.bytes))
    SizeEstimate.Unknown -> stringResource(R.string.size_unknown)
}
