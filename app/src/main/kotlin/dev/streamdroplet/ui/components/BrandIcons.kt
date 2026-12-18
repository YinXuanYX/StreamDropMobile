package dev.streamdroplet.ui.components

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import dev.streamdroplet.domain.MediaKind

private const val DROPLET_PATH =
    "M12,2.5C9.8,5.4 4.5,10.4 4.5,14.5A7.5,7.5 0,0 0,19.5 14.5C19.5,10.4 14.2,5.4 12,2.5Z" +
        "M10.9,9.6H13.1V13.4H15.6L12,17.6L8.4,13.4H10.9Z"

val DropletLogo: ImageVector = ImageVector.Builder(
    name = "DropletLogo",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).addPath(
    pathData = addPathNodes(DROPLET_PATH),
    pathFillType = PathFillType.EvenOdd,
    fill = SolidColor(Color.Black),
).build()

private val VideoFallback = Brush.linearGradient(listOf(Color(0xFF0C4A6E), Color(0xFF1E293B)))
private val AudioFallback = Brush.linearGradient(listOf(Color(0xFF7C3AED), Color(0xFF06B6D4)))

fun mediaFallback(kind: MediaKind): Brush = when (kind) {
    MediaKind.VIDEO -> VideoFallback
    MediaKind.AUDIO -> AudioFallback
}
