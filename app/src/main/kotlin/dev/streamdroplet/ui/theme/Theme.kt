package dev.streamdroplet.ui.theme

import android.graphics.Color
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import dev.streamdroplet.data.AppSettings
import dev.streamdroplet.data.ThemeMode
import dev.streamdroplet.data.appSettings

private val LocalStreamDropletColors = staticCompositionLocalOf { DarkColors }
private val LocalMonoStyles = staticCompositionLocalOf { StreamDropletMono }
private val LocalAppSettings = compositionLocalOf<AppSettings?> { null }

@Composable
fun StreamDropletTheme(dynamicColor: Boolean? = null, content: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val settings by remember(context) { context.appSettings }.collectAsState(initial = null)
    val dark = when (settings?.theme ?: ThemeMode.SYSTEM) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val brand = if (dark) DarkColors else LightColors
    val dynamic = (dynamicColor ?: settings?.dynamicColor ?: false) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val scheme = when {
        dynamic -> if (dark) dynamicDarkColorScheme(LocalContext.current) else dynamicLightColorScheme(LocalContext.current)
        dark -> DarkScheme
        else -> LightScheme
    }
    val colors = if (!dynamic) brand else brand.copy(
        hairline = scheme.outlineVariant,
        heroBorder = scheme.primary.copy(alpha = 0.45f),
        logo = if (dark) scheme.onBackground else scheme.primary,
    )

    SystemBars(dark)
    CompositionLocalProvider(
        LocalStreamDropletColors provides colors,
        LocalMonoStyles provides StreamDropletMono,
        LocalAppSettings provides settings,
    ) {
        MaterialTheme(colorScheme = scheme, typography = StreamDropletTypography, content = content)
    }
}

object StreamDropletTheme {
    internal val settings: AppSettings?
        @Composable @ReadOnlyComposable get() = LocalAppSettings.current

    val colors: StreamDropletColors
        @Composable @ReadOnlyComposable get() = LocalStreamDropletColors.current

    val mono: MonoStyles
        @Composable @ReadOnlyComposable get() = LocalMonoStyles.current
}

@Composable
private fun SystemBars(dark: Boolean) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    DisposableEffect(activity, dark) {
        val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
        activity.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        onDispose {}
    }
}
