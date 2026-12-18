package dev.streamdroplet.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.streamdroplet.R

private val Outfit = FontFamily(
    Font(R.font.outfit_semibold, FontWeight.SemiBold),
    Font(R.font.outfit_bold, FontWeight.Bold),
)

private val Jakarta = FontFamily(
    Font(R.font.plus_jakarta_sans_regular, FontWeight.Normal),
    Font(R.font.plus_jakarta_sans_medium, FontWeight.Medium),
    Font(R.font.plus_jakarta_sans_semibold, FontWeight.SemiBold),
)

private val JetBrainsMono = FontFamily(
    Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    Font(R.font.jetbrains_mono_semibold, FontWeight.SemiBold),
)

private val Base = Typography()

internal val StreamDropletTypography = Typography(
    displayLarge = Base.displayLarge.copy(fontFamily = Outfit, fontWeight = FontWeight.Bold),
    displayMedium = Base.displayMedium.copy(fontFamily = Outfit, fontWeight = FontWeight.Bold),
    displaySmall = Base.displaySmall.copy(fontFamily = Outfit, fontWeight = FontWeight.Bold),
    headlineLarge = Base.headlineLarge.copy(fontFamily = Outfit, fontWeight = FontWeight.Bold),
    headlineMedium = Base.headlineMedium.copy(fontFamily = Outfit, fontWeight = FontWeight.Bold, fontSize = 24.sp, letterSpacing = (-0.3).sp),
    headlineSmall = Base.headlineSmall.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold),
    titleLarge = Base.titleLarge.copy(fontFamily = Outfit, fontWeight = FontWeight.Bold, fontSize = 20.sp),
    titleMedium = Base.titleMedium.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold, fontSize = 17.sp),
    titleSmall = Base.titleSmall.copy(fontFamily = Jakarta, fontWeight = FontWeight.SemiBold),
    bodyLarge = Base.bodyLarge.copy(fontFamily = Jakarta, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 22.sp),
    bodyMedium = Base.bodyMedium.copy(fontFamily = Jakarta, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = Base.bodySmall.copy(fontFamily = Jakarta),
    labelLarge = Base.labelLarge.copy(fontFamily = Outfit, fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
    labelMedium = Base.labelMedium.copy(fontFamily = Jakarta, fontWeight = FontWeight.SemiBold, fontSize = 12.sp),
    labelSmall = Base.labelSmall.copy(fontFamily = Jakarta, fontWeight = FontWeight.Medium),
)

@Immutable
data class MonoStyles(val small: TextStyle, val medium: TextStyle, val large: TextStyle, val badge: TextStyle)

private fun mono(size: TextUnit, lineHeight: TextUnit, weight: FontWeight = FontWeight.Medium) = TextStyle(
    fontFamily = JetBrainsMono,
    fontWeight = weight,
    fontSize = size,
    lineHeight = lineHeight,
    fontFeatureSettings = "tnum",
)

internal val StreamDropletMono = MonoStyles(
    small = mono(11.sp, 16.sp),
    medium = mono(12.sp, 16.sp),
    large = mono(13.sp, 18.sp),
    badge = mono(13.sp, 18.sp, FontWeight.SemiBold),
)
