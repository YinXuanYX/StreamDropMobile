package dev.streamdroplet.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.streamdroplet.ui.theme.StreamDropletTheme

data class SegmentOption<T>(
    val value: T,
    val label: String,
    @DrawableRes val icon: Int?,
    val tag: String,
    val enabled: Boolean = true,
)

private val SegmentShape = RoundedCornerShape(50)

@Composable
fun <T> SegmentedPillToggle(
    options: List<SegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(SegmentShape)
            .background(scheme.surfaceContainerHigh)
            .border(1.dp, StreamDropletTheme.colors.hairline, SegmentShape)
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { option ->
            val isSelected = option.value == selected
            val content = if (isSelected) scheme.onPrimary else scheme.onSurfaceVariant
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .alpha(if (option.enabled) 1f else 0.38f)
                    .clip(SegmentShape)
                    .background(if (isSelected) scheme.primary else Color.Transparent)
                    .selectable(selected = isSelected, enabled = option.enabled, role = Role.RadioButton, onClick = { onSelect(option.value) })
                    .testTag(option.tag)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (option.icon != null) {
                    Icon(painterResource(option.icon), contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
                }
                Text(option.label, style = MaterialTheme.typography.labelLarge, color = content, textAlign = TextAlign.Center)
            }
        }
    }
}
