package dev.streamdroplet.ui.settings

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.streamdroplet.R
import dev.streamdroplet.data.AppSettings
import dev.streamdroplet.data.ThemeMode
import dev.streamdroplet.data.m4aBitrates
import dev.streamdroplet.data.mp3Bitrates
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadDefaults
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import dev.streamdroplet.ui.components.MonoPillBadge
import dev.streamdroplet.ui.components.SdSurfaceCard
import dev.streamdroplet.ui.components.SegmentOption
import dev.streamdroplet.ui.components.SegmentedPillToggle
import dev.streamdroplet.ui.components.nameRes
import dev.streamdroplet.ui.theme.StreamDropletTheme

@Composable
internal fun SettingsSection(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(title),
            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.8.sp),
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() },
        )
        content()
    }
}

@Composable
internal fun DownloadDefaultsSection(
    defaults: DownloadDefaults,
    enabled: Boolean,
    onUpdate: ((DownloadDefaults) -> DownloadDefaults) -> Unit,
) {
    SettingsSection(R.string.settings_section_download_defaults) {
        SettingsCard {
            SegmentedSetting(
                title = R.string.settings_default_mode,
                tag = "default-mode",
                choices = listOf(null to R.string.settings_auto, MediaKind.VIDEO to R.string.mode_video, MediaKind.AUDIO to R.string.mode_audio),
                current = defaults.mode,
                enabled = enabled,
                onSelect = { choice -> onUpdate { it.copy(mode = choice) } },
            )
            ChoiceSetting(
                title = R.string.settings_video_format,
                tag = "default-video-format",
                choices = listOf(null) + VideoContainer.entries,
                current = defaults.videoContainer,
                enabled = enabled,
                label = { stringResource(it?.nameRes ?: R.string.settings_automatic) },
                onSelect = { choice -> onUpdate { it.copy(videoContainer = choice) } },
            )
            ChoiceSetting(
                title = R.string.settings_video_quality,
                tag = "default-video-quality",
                choices = listOf(null) + VideoQuality.entries,
                current = defaults.videoQuality,
                enabled = enabled,
                label = { quality ->
                    val resolution = quality?.tier
                    when {
                        resolution != null -> stringResource(R.string.settings_quality_resolution, resolution)
                        quality == null -> stringResource(R.string.settings_automatic)
                        else -> stringResource(R.string.settings_quality_best)
                    }
                },
                onSelect = { choice -> onUpdate { it.copy(videoQuality = choice) } },
            )
            ChoiceSetting(
                title = R.string.settings_audio_format,
                tag = "default-audio-format",
                choices = listOf(null) + AudioFormat.entries,
                current = defaults.audioFormat,
                enabled = enabled,
                label = { stringResource(it?.nameRes ?: R.string.settings_automatic) },
                onSelect = { choice -> onUpdate { it.copy(audioFormat = choice) } },
            )
            ChoiceSetting(
                title = R.string.settings_mp3_bitrate,
                tag = "default-mp3-bitrate",
                choices = mp3Bitrates,
                current = defaults.mp3Bitrate,
                enabled = enabled,
                label = { stringResource(R.string.audio_kbps, it) },
                onSelect = { choice -> onUpdate { it.copy(mp3Bitrate = choice) } },
            )
            ChoiceSetting(
                title = R.string.settings_m4a_bitrate,
                tag = "default-m4a-bitrate",
                choices = listOf(null) + m4aBitrates,
                current = defaults.m4aBitrate,
                enabled = enabled,
                key = { it?.toString() ?: "original" },
                label = { if (it == null) stringResource(R.string.audio_original) else stringResource(R.string.audio_kbps, it) },
                onSelect = { choice -> onUpdate { it.copy(m4aBitrate = choice) } },
            )
            SwitchSetting(R.string.settings_embed_cover_audio, "embed-cover-audio", defaults.embedCoverAudio, enabled) { checked ->
                onUpdate { it.copy(embedCoverAudio = checked) }
            }
        }
    }
}

@Composable
internal fun AppearanceSection(settings: AppSettings, enabled: Boolean, onUpdate: ((AppSettings) -> AppSettings) -> Unit) {
    SettingsSection(R.string.settings_section_appearance) {
        SettingsCard {
            WifiOnlySetting(settings.wifiOnly, enabled) { checked -> onUpdate { it.copy(wifiOnly = checked) } }
            SegmentedSetting(
                title = R.string.settings_theme,
                tag = "theme",
                choices = listOf(
                    ThemeMode.SYSTEM to R.string.settings_theme_system,
                    ThemeMode.LIGHT to R.string.settings_theme_light,
                    ThemeMode.DARK to R.string.settings_theme_dark,
                ),
                current = settings.theme,
                enabled = enabled,
                onSelect = { choice -> onUpdate { it.copy(theme = choice) } },
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SwitchSetting(R.string.settings_dynamic_color, "dynamic-color", settings.dynamicColor, enabled) { checked ->
                    onUpdate { it.copy(dynamicColor = checked) }
                }
            }
        }
    }
}

@Composable
private fun WifiOnlySetting(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) =
    SwitchSetting(R.string.settings_wifi_only, "wifi-only", checked, enabled, onChange)

@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    SdSurfaceCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        content = content,
    )
}

@Composable
private fun <T> SegmentedSetting(
    @StringRes title: Int,
    tag: String,
    choices: List<Pair<T, Int>>,
    current: T,
    enabled: Boolean,
    onSelect: (T) -> Unit,
) {
    Column(
        modifier = Modifier.padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(title), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 4.dp))
        SegmentedPillToggle(
            options = choices.map { (value, label) ->
                SegmentOption(value, stringResource(label), icon = null, tag = "$tag-${optionKey(value)}", enabled = enabled)
            },
            selected = current,
            onSelect = onSelect,
            modifier = Modifier.testTag(tag),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun <T> ChoiceSetting(
    @StringRes title: Int,
    tag: String,
    choices: List<T>,
    current: T,
    enabled: Boolean,
    key: (T) -> String = ::optionKey,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme

    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        Row(
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = enabled)
                .semantics(mergeDescendants = true) {}
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag(tag)
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            MonoPillBadge(label(current), Modifier.testTag("$tag-value"))
            Icon(
                painter = painterResource(R.drawable.ic_chevron_down),
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.rotate(if (expanded) 180f else 0f),
            )
        }
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = RoundedCornerShape(16.dp),
            containerColor = scheme.surfaceContainerHigh,
            tonalElevation = 0.dp,
            border = BorderStroke(1.dp, StreamDropletTheme.colors.hairline),
            modifier = Modifier.selectableGroup().semantics { testTagsAsResourceId = true },
        ) {
            choices.forEach { choice ->
                val checked = choice == current
                DropdownMenuItem(
                    text = { Text(label(choice)) },
                    trailingIcon = { RadioButton(selected = checked, onClick = null) },
                    onClick = {
                        expanded = false
                        onSelect(choice)
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("$tag-${key(choice)}")
                        .semantics {
                            selected = checked
                            role = Role.RadioButton
                        },
                )
            }
        }
    }
}

@Composable
private fun SwitchSetting(@StringRes title: Int, tag: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .testTag(tag)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(title), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

private fun optionKey(value: Any?): String = value?.toString()?.lowercase() ?: "automatic"
