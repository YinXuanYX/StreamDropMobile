package dev.streamdroplet.ui.components

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.streamdroplet.R
import dev.streamdroplet.ui.theme.Accent
import dev.streamdroplet.ui.theme.StreamDropletTheme

enum class CardEmphasis { Rest, Hero, Selected, Error }

@Composable
private fun CardEmphasis.border(): BorderStroke = when (this) {
    CardEmphasis.Rest -> BorderStroke(1.dp, StreamDropletTheme.colors.hairline)
    CardEmphasis.Hero -> BorderStroke(1.2.dp, StreamDropletTheme.colors.heroBorder)
    CardEmphasis.Selected -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    CardEmphasis.Error -> BorderStroke(1.2.dp, StreamDropletTheme.colors.error.border)
}

@Composable
private fun CardEmphasis.fill(): Color =
    if (this == CardEmphasis.Selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface

@Composable
fun SdSurfaceCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(16.dp),
    emphasis: CardEmphasis = CardEmphasis.Rest,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(12.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val body = @Composable { Column(Modifier.padding(contentPadding), content = content) }
    if (onClick == null) {
        Surface(modifier, shape = shape, color = emphasis.fill(), border = emphasis.border(), content = body)
    } else {
        Surface(onClick, modifier, shape = shape, color = emphasis.fill(), border = emphasis.border(), content = body)
    }
}

@Composable
fun SdSelectableRowCard(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val emphasis = if (selected) CardEmphasis.Selected else CardEmphasis.Rest
    val shape = RoundedCornerShape(14.dp)
    val border = emphasis.border()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(shape)
            .background(emphasis.fill())
            .border(border.width, border.brush, shape)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CheckCircle(selected)
        content()
    }
}

@Composable
private fun CheckCircle(selected: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val mark = Modifier.size(22.dp).clip(CircleShape)
    if (selected) {
        Box(mark.background(scheme.primary), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = scheme.onPrimary, modifier = Modifier.size(16.dp))
        }
    } else {
        Box(mark.border(1.5.dp, scheme.onSurfaceVariant, CircleShape))
    }
}

enum class BannerTone(@DrawableRes val icon: Int) {
    Info(R.drawable.ic_info),
    Warning(R.drawable.ic_warning),
    Error(R.drawable.ic_error),
}

@Composable
private fun BannerTone.accent(): Accent = when (this) {
    BannerTone.Info -> StreamDropletTheme.colors.info
    BannerTone.Warning -> StreamDropletTheme.colors.warning
    BannerTone.Error -> StreamDropletTheme.colors.error
}

@Composable
fun SdStatusBanner(
    text: String,
    tone: BannerTone,
    modifier: Modifier = Modifier,
    icon: Painter = painterResource(tone.icon),
) {
    val accent = tone.accent()
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(accent.bg)
            .border(1.dp, accent.border, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, contentDescription = null, tint = accent.text, modifier = Modifier.padding(top = 1.dp).size(18.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = accent.text, modifier = Modifier.weight(1f))
    }
}

enum class EmptyBadge { Droplet, Download, Folder, Search }

@Composable
private fun EmptyBadge.painter(): Painter = when (this) {
    EmptyBadge.Droplet -> rememberVectorPainter(DropletLogo)
    EmptyBadge.Download -> painterResource(R.drawable.ic_download)
    EmptyBadge.Folder -> painterResource(R.drawable.ic_folder)
    EmptyBadge.Search -> painterResource(R.drawable.ic_search)
}

@Composable
fun SdEmptyStateCard(
    @StringRes headline: Int,
    tag: String,
    modifier: Modifier = Modifier,
    @StringRes subtitle: Int? = null,
    badge: EmptyBadge = EmptyBadge.Droplet,
) {
    val scheme = MaterialTheme.colorScheme
    SdSurfaceCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 24.dp),
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(52.dp).clip(CircleShape).background(scheme.primaryContainer), contentAlignment = Alignment.Center) {
                Icon(badge.painter(), contentDescription = null, tint = scheme.onPrimaryContainer, modifier = Modifier.size(28.dp))
            }
            Text(
                text = stringResource(headline),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag(tag),
            )
            if (subtitle != null) {
                Text(
                    text = stringResource(subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
