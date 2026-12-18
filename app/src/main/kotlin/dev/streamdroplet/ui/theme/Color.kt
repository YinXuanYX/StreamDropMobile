package dev.streamdroplet.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

@Immutable
data class Accent(val bg: Color, val text: Color, val border: Color, val solid: Color)

@Immutable
data class StreamDropletColors(
    val success: Accent,
    val warning: Accent,
    val error: Accent,
    val info: Accent,
    val hairline: Color,
    val heroBorder: Color,
    val logo: Color,
    val badge: Color,
    val onBadge: Color,
    val overlay: Color,
    val onOverlay: Color,
)

internal val DarkScheme = darkColorScheme(
    background = Color(0xFF080A10),
    onBackground = Color(0xFFF8FAFC),
    surface = Color(0xFF10131E),
    onSurface = Color(0xFFF8FAFC),
    surfaceContainerLowest = Color(0xFF080A10),
    surfaceContainerLow = Color(0xFF0C0F18),
    surfaceContainer = Color(0xFF121624),
    surfaceContainerHigh = Color(0xFF181D2E),
    surfaceContainerHighest = Color(0xFF1E2438),
    surfaceVariant = Color(0xFF151827),
    onSurfaceVariant = Color(0xFF94A3B8),
    primary = Color(0xFF0EA5E9),
    onPrimary = Color(0xFF041E2B),
    primaryContainer = Color(0xFF0C2D48),
    onPrimaryContainer = Color(0xFF7DD3FC),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF041E2B),
    secondaryContainer = Color(0xFF0C4A6E),
    onSecondaryContainer = Color(0xFFE0F2FE),
    outline = Color(0xFF263045),
    outlineVariant = Color(0xFF1A2234),
    error = Color(0xFFFDA4AF),
    onError = Color(0xFF4C0519),
    errorContainer = Color(0xFF2A1218),
    onErrorContainer = Color(0xFFFDA4AF),
    inverseSurface = Color(0xFFE2E8F0),
    inverseOnSurface = Color(0xFF10131E),
    inversePrimary = Color(0xFF0369A1),
)

internal val LightScheme = lightColorScheme(
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF090A0F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF090A0F),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF1F5F9),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFE2E8F0),
    surfaceContainerHighest = Color(0xFFCBD5E1),
    surfaceVariant = Color(0xFFF1F5F9),
    onSurfaceVariant = Color(0xFF475569),
    primary = Color(0xFF0369A1),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF0369A1),
    secondary = Color(0xFF0284C7),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFBAE6FD),
    onSecondaryContainer = Color(0xFF0C4A6E),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFE2E8F0),
    error = Color(0xFFBE123C),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFF1F2),
    onErrorContainer = Color(0xFFBE123C),
    inverseSurface = Color(0xFF1E293B),
    inverseOnSurface = Color(0xFFF1F5F9),
    inversePrimary = Color(0xFF7DD3FC),
)

internal val DarkColors = StreamDropletColors(
    success = Accent(bg = Color(0xFF062E24), text = Color(0xFF34D399), border = Color(0xFF064E3B), solid = Color(0xFF10B981)),
    warning = Accent(bg = Color(0xFF2C2008), text = Color(0xFFFBBF24), border = Color(0xFF78350F), solid = Color(0xFFF59E0B)),
    error = Accent(bg = Color(0xFF2A1218), text = Color(0xFFFDA4AF), border = Color(0xFF881337), solid = Color(0xFFF43F5E)),
    info = Accent(bg = Color(0xFF0C2D48), text = Color(0xFF7DD3FC), border = Color(0xFF0C4A6E), solid = Color(0xFF0EA5E9)),
    hairline = DarkScheme.outlineVariant,
    heroBorder = DarkScheme.primary.copy(alpha = 0.45f),
    logo = DarkScheme.onBackground,
    badge = Color(0xFF38BDF8),
    onBadge = Color(0xFF041E2B),
    overlay = Color(0xCC080A10),
    onOverlay = Color(0xFFF8FAFC),
)

internal val LightColors = StreamDropletColors(
    success = Accent(bg = Color(0xFFECFDF5), text = Color(0xFF047857), border = Color(0xFFA7F3D0), solid = Color(0xFF10B981)),
    warning = Accent(bg = Color(0xFFFFFBEB), text = Color(0xFFB45309), border = Color(0xFFFDE68A), solid = Color(0xFFD97706)),
    error = Accent(bg = Color(0xFFFFF1F2), text = Color(0xFFBE123C), border = Color(0xFFFECDD3), solid = Color(0xFFE11D48)),
    info = Accent(bg = Color(0xFFE0F2FE), text = Color(0xFF0369A1), border = Color(0xFFBAE6FD), solid = Color(0xFF0284C7)),
    hairline = LightScheme.outlineVariant,
    heroBorder = LightScheme.primary.copy(alpha = 0.45f),
    logo = LightScheme.primary,
    badge = Color(0xFF38BDF8),
    onBadge = Color(0xFF041E2B),
    overlay = Color(0xCC080A10),
    onOverlay = Color(0xFFF8FAFC),
)
